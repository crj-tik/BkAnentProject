"""在既有 r01 复核真实只读回查。默认只核业务库，显式授权后才登录一次并执行固定关键词探针。"""
import argparse
import datetime as dt
import ipaddress
import json
from pathlib import Path
import re
import runpy
import uuid

HERE = Path(__file__).resolve().parent
LIVE = runpy.run_path(str(HERE / "t05_live_reuse.py"))
LOCAL = runpy.run_path(str(HERE.parent / "deploy/r01-nacos-sync.py"))
ROOT = LIVE["ROOT"]
R01 = LIVE["R01"]
require = LIVE["require"]
ACK = "bb8d1e889a0425fe21e7c01b192d0deb0ebcbdc249a7f66a1dd84c09c0fff7d7"
CHECK = "9aba58878bfff4fa47a8a6417391818c4153aedc370cdbdcc2491245b3247297"


def reader(cid):
    # 绑定工作台当前地址。容器换址、授权扩大或来源冲突均需重新审查。
    net, = json.loads(R01["docker"]("network", "inspect", R01["NETWORK"]))
    address = ipaddress.ip_interface(net["Containers"][cid]["IPv4Address"]).ip
    require(address in ipaddress.ip_network("172.24.0.0/24") and 1 < address.packed[-1] < 255, "READER_SOURCE")
    data = (ROOT / "docker/mysql/checks/r01-t05-reader.sql").read_bytes().replace(b"\r", b"")
    require(LIVE["digest"](data) == CHECK, "READER_CHECK")
    sql = data.replace(b"{{HOST}}", str(address).encode()).replace(b"{{LOCKED}}", b"N")
    ok = R01["docker"]("exec", "-i", "bk-rag-dev-r01-mysql-1", "sh", "-c",
            'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql --no-defaults -uroot --protocol=socket '
            '--batch --skip-column-names', data=sql)
    require(ok.strip() == b"1", "READER_GRANTS")
    file = ROOT / ".secrets/t05-r01-reader-01/reader"
    LOCAL["private"](file)
    secret = file.read_text(encoding="ascii")
    require(re.fullmatch("[a-f0-9]{64}", secret), "READER_CONFIG")
    return dict(reader=secret, sourceIp=str(address))


def environment(previous, fixtures, rows=None):
    LOCAL["docker_pipe"]()
    cid = R01["workbench"]()
    check = LIVE["TOOLS"]["CHECK"]
    running = check["collect"](LIVE["PROJECT"], previous["original"]["jars"])
    # 限定已审查过关键词分支的运行制品。禁止把未核对的服务当作无模型路径。
    services = running["services"]
    require(set(services) == set(previous["original"]["services"]), "SERVICE_SET")
    for name, item in previous["original"]["services"].items():
        actual = services[name]
        require(actual["health"] == "healthy" and actual["oom"] == "false"
                and all(actual.get(k) == item.get(k) for k in ("image", "revision", "jar")), "SERVICE_DRIFT")
    configs = LIVE["health"](cid)
    require(all(c["equal"] and c["online"] == previous["configs"][k]["local"]
                for k, c in configs.items()), "NACOS_DRIFT")
    require(LIVE["endpoints"](cid) == previous["registrations"], "REGISTRATION_DRIFT")
    require(LIVE["database"](fixtures, rows) == previous["db"], "DB_DRIFT")
    return cid, services


def execute(cid, candidate, data, jars, settings, role):
    proc = LIVE["run_probe"](cid, candidate, data, jars, settings, role)
    lines = [s for s in proc.stdout.splitlines() if s.startswith(b"R01_READ ")]
    require(len(lines) == 1, "PROBE_OUTPUT")
    item = json.loads(lines[0][9:])
    if "error" in item:
        label = item["error"]
        raise ValueError(label if re.fullmatch("[A-Za-z0-9_]{1,90}", label) else "PROBE_FAILURE")
    require(proc.returncode == 0, "PROBE_EXIT")
    return item


def db_result(item, rows):
    expected = {r["id"] for r in rows if r["eligible"]}
    require(item["tls"] is True and item["revisions"] == len(rows)
            and all(type(v) is int for v in item["eligible"])
            and len(item["eligible"]) == len(expected) and set(item["eligible"]) == expected, "MAPPER_MISMATCH")
    return dict(tls=True, revisions=len(rows), eligible=len(expected),
                eligibleApplied=sum(bool(r["eligible"]) and r["state"] == "APPLIED" for r in rows))


def keyword_result(item, rows):
    # 仅核对真实候选及其顺序，禁止用答案清单补齐缺失候选或按预期重排。
    require(item["filteredVerified"] == 20 and item["memoryIdentity"] is True, "CALLER")
    pids = [item[k] for k in ("pid", "listingPid", "memoryPid")]
    require(all(type(v) is int and v > 0 for v in pids) and len(set(pids)) == 3, "JVM_BOUNDARY")
    request_id = str(uuid.UUID(item["requestId"]))
    require(request_id == item["requestId"] and re.fullmatch("[0-9a-f]{64}", item["requestHash"]), "TRACE")
    stats = item["stats"]
    require([s["stage"] for s in stats] == ["KEYWORD", "FUSION"] and
            all(set(s) == {"stage", "candidateCount", "elapsedMillis"} and
                all(type(s[k]) is int and s[k] >= 0 for k in ("candidateCount", "elapsedMillis"))
                for s in stats), "UNEXPECTED_STAGE")
    returned, accepted = item["returned"], item["readback"]
    require(0 < len(accepted) <= len(returned) <= 100 and len(returned) == stats[-1]["candidateCount"], "COUNTS")
    current = {r["id"]: r for r in rows}
    require(len({h["id"] for h in returned}) == len(returned), "DUPLICATE")
    for h in returned + accepted:
        require(set(h) == {"id", "rev"} and type(h["id"]) is int and type(h["rev"]) is int and
                h["id"] in current, "SCOPE")
        r = current[h["id"]]
        require(r["state"] == "APPLIED" and not r["tombstone"] and r["rev"] == h["rev"], "STALE")
    require(accepted == [h for h in returned if current[h["id"]]["eligible"]], "DOMAIN_MISMATCH")
    return dict(requestId=request_id, requestHash=item["requestHash"], stats=stats, returned=returned,
                readback=accepted, processes=3, memoryIdentity=True, filteredVerified=20, filteredDispatched=0,
                mode="KEYWORD", privateMemoryCallbacks=0, formalReplay=False)


def inspect(candidate, data, evidence, out, login=False):
    require(not out.exists() and out.parent.is_dir(), "NEW_OUTPUT_REQUIRED")
    previous = LIVE["pinned"](evidence, ACK)
    inventory = LIVE["TOOLS"]["inventory"](candidate)
    require(inventory["jars"] == previous["candidate"]["jars"]
            and inventory["sourceDigest"] == LIVE["CANDIDATE"] and not inventory["authorized"], "CANDIDATE")
    fixtures = LIVE["fixtures"](data)
    rows = []
    cid, services = environment(previous, fixtures, rows)
    settings = reader(cid)
    database = db_result(execute(cid, candidate, data, inventory["jars"], settings, "db"), rows)
    record = dict(status="BLOCKED", gate="R01_KEYWORD_READ", authorized=False, baselineReplaced=False,
                  parent=inventory["parent"], candidate=inventory["sourceDigest"], previous=ACK,
                  observedAt=dt.datetime.now(dt.UTC).isoformat(), snapshot=previous["db"]["snapshot"],
                  database=database, nacosMatched=5, modelCalls=0)
    if login:
        settings.update(LIVE["signing_settings"](data, True))
        require(R01["workbench"]() == cid and LIVE["endpoints"](cid) == previous["registrations"], "RPC_TARGET")
        verified = {}
        try:
            require(LIVE["identity"](verified, login=True)["user"] == "VERIFIED", "IDENTITY")
            result = execute(cid, candidate, data, inventory["jars"], {**settings, **verified}, "agent")
            require(db_result(result, rows) == database, "READBACK_DRIFT")
            record["business"] = keyword_result(result, rows)
        finally:
            verified.clear()
    require(environment(previous, fixtures) == (cid, services), "ENVIRONMENT_DRIFT")
    record["unchangedContainers"] = len(services)
    with out.open("x", encoding="utf-8") as stream:
        json.dump(record, stream, sort_keys=True, indent=2)
    return record


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    for name in ("candidate", "data", "evidence", "out"):
        parser.add_argument("--" + name, type=Path, required=True)
    parser.add_argument("--login-r01", action="store_true", dest="login")
    options = parser.parse_args()
    try:
        result = inspect(**vars(options))
    except (Exception, SystemExit) as error:
        label = str(error)
        raise SystemExit(label if re.fullmatch("[a-zA-Z0-9_]{2,100}", label) else "READ_CHECK_FAILED") from None
    print("KEYWORD_VERIFIED" if "business" in result else "DATABASE_VERIFIED", "LIVE_BLOCKED")
    raise SystemExit(2)
