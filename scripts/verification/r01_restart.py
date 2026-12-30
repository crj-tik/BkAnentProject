"""r01 千问带数据重启。受核定的只读负例快照，禁止建库、装载或补偿。"""
import json
import re
import runpy
import struct
import subprocess
import sys
import time
from datetime import datetime
from pathlib import Path

HERE = Path(__file__).resolve().parent
C = runpy.run_path(str(HERE / "r01_compose.py"))
D = runpy.run_path(str(HERE / "r01_live_probe.py"))
R, P, L, h, docker, require = (C[k] for k in ("R", "P", "LIVE", "digest", "docker", "require"))
ROOT = C["ROOT"]
WORK = C["ASSETS"].parent.with_name("qwen-restart")
RUN = C["RUN"].with_name("qwen-restart")
LOG = C["LOG"].parent.with_name("qwen-restart") / "qwen"
DEADLINE = int(datetime.fromisoformat("2026-12-30T18:00:00+08:00").timestamp())
SEAL = "30d68720052c783d91b7db6b15ca2521cbde9874c8185adf1a7c897578aa0d0d"
APPS = (*C["APPS"], "gateway")
RAG = "rag-service"


def audit(cid):
    sql = (ROOT / "rag-service/src/main/resources/t05-snapshot.sql").read_bytes()
    expected = (C["LOG"] / "calls.log").read_bytes()
    require(h(expected) == "e75c137b0d6359a07e8fe2d12c897ec5992d87b88562b982795418aef67eccb3", "HISTORY")
    vectors = {v[2]: v[-1] for v in (line.split() for line in expected.decode().splitlines())
               if v[1] == "INDEX" and v[3] == "APPLIED" and v[4] == "1"}
    raw = P["admin"](b"USE bk_rag_t05_qwen;" + sql + b";").decode().splitlines()
    require(len(raw) == 260 and len(vectors) == 120, "SIZE")
    mv = json.loads(L["internal"](cid, "milvus:19530/v2/vectordb/entities/query", dict(
        collectionName=D["TARGET"], filter="", limit=121, consistencyLevel="Strong", outputFields=["metadata", "embedding"])))
    observed = {json.loads(row["metadata"])["documentId"]: h(struct.pack(">2560f", *row["embedding"])) for row in mv["data"]}
    require(len(observed) == len(mv["data"]) == 110 and all(vectors[k] == v for k, v in observed.items()), "VECTORS")
    lag = {r["documentId"]: vectors[r["documentId"]] for r in L["fixtures"](P["BASE"] / "verified")[1]
           if r["state"] in ("STALE", "LAG")}
    seal = h(("".join(raw) + "".join(k + "=" + lag[k] + "\n" for k in sorted(lag))).encode())
    require(seal == SEAL and len(lag) == 10, "SEAL")
    return dict(seal=seal, watermark=D["watermark"](cid), vectors=observed)


def build(review):
    require(review.isalnum() and review.startswith("review"), "NAME")
    src = WORK / review
    rev = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT).decode().strip()
    require(not subprocess.check_output(["git", "status", "--porcelain"], cwd=ROOT), "DIRTY")
    inv = L["TOOLS"]["inventory"](src)
    require(inv == json.loads((src / "inventory.json").read_bytes()) and not inv["authorized"], "INPUT")
    for path, sha in inv["adapters"].items():
        require(h((ROOT / path).read_bytes().replace(b"\r\n", b"\n")) ==
                h((src / path).read_bytes().replace(b"\r\n", b"\n")), "DRIFT_" + path)
    require(not docker("image", "ls", "--quiet", "--filter", "reference=bk-rag-live:" + rev).strip(), "EXISTS")
    gw = (src / "gateway/target" / C["jar"]("gateway")).read_bytes()
    result = C["package"](src, inv, rev)
    result.update(review=review, gateway=h(gw), seal=SEAL)
    R["record"](RUN / (review + ".json"), result)


def inventory(review):
    require(review.isalnum() and review.startswith("review"), "NAME")
    result = json.loads((RUN / (review + ".json")).read_bytes())
    image, = json.loads(docker("image", "inspect", "bk-rag-live:" + result["revision"]))
    require(image["Id"] == result["image"] and image["Config"]["Labels"]["com.bkanent.rag.source"] == result["source"]
            and result["seal"] == SEAL and result["review"] == review, "IMAGE_DRIFT")
    return result


def prepare(review):
    inv = inventory(review)
    src = WORK / review
    cid, values, _ = C["prepare"](qwen=True)
    require(audit(cid)["watermark"] == json.loads((RUN / "pre-restart.json").read_bytes())["watermark"], "WATERMARK")
    code = (src / RAG / "target" / C["jar"](RAG)).read_bytes()
    require(h(code) == inv["jars"][RAG], "JAR")
    addon = P["build_extension"](code, ["R01Live.java", "R01Resume.java", "R01Socket.java"])
    pool = runpy.run_path(str(HERE / "r01_pool.py"))
    _, seen = pool["prior"](reserve=False)
    prior = json.dumps(seen, sort_keys=True).encode()
    files = {p.name: p.read_bytes() for p in C["ASSETS"].glob("*.json")} | {"prior.json": prior, "live.jar": addon}
    assets = WORK / "assets"
    LOG.mkdir(parents=True, exist_ok=True)
    assets.mkdir(exist_ok=True)
    for name, data in files.items():
        if not (assets / name).exists():
            with (assets / name).open("xb") as out:
                out.write(data)
    require({p.name: p.read_bytes() for p in assets.iterdir()} == files, "ASSETS_CHANGED")
    values[RAG].update(RAG_QWEN_LEDGER_MODE="t05-snapshot", T05_LEDGER_SEAL=SEAL,
                       T05_EXTENSION=h(addon), T05_PRIOR=h(prior), T05_DEADLINE=str(DEADLINE),
                       RAG_INDEX_WORKER_ENABLED="false", SPRING_PROFILES_ACTIVE="distributed,t05-live-candidate")
    values["gateway"] = dict(GATEWAY_SHA=inv["gateway"])
    require(h((src / "gateway/target" / C["jar"]("gateway")).read_bytes()) == inv["gateway"], "GATEWAY")
    cfg = dict(revision=inv["revision"], review=src.as_posix())
    config = json.loads(C["compose"](values, ["config", "--format", "json"], snapshot=cfg))
    require(config["name"] == C["PROJECT"], "PROJECT")
    for name in APPS:
        service = config["services"][name]
        require(service["image"] == "bk-rag-live:" + inv["revision"] and not service.get("build")
                and all(service["environment"][k] == v for k, v in values[name].items()), "SERVICE_" + name)
    return cid, values, cfg, config, inv


def verify(review, *, metered=None):
    cid, _, _, config, inv = metered or prepare(review)
    rows = json.loads(docker("inspect", *(C["container"](name) for name in APPS)))
    apps = {name: C["runtime"](name, row, config["services"][name]["environment"], inv, revision=inv["revision"],
                              gateway_sha=inv["gateway"]) for name, row in zip(APPS, rows, strict=True)}
    result = C["check_registered"](cid, apps, inv["revision"])
    address = rows[-1]["NetworkSettings"]["Networks"][C["PROJECT"] + "_bk"]["IPAddress"]
    require(P["registration"](cid, "gateway") == [(address, 5010, True)]
            and docker("exec", cid, "getent", "hosts", "gateway").decode().split() == [address, "gateway"], "GW_ROUTE")
    url = P["NACOS"] + "providers:com.bkanent.common.rpc.RagIndexAuthorizationRpcService::"
    provider, = json.loads(L["internal"](cid, url))["hosts"]
    require(provider["ip"] == C["IPS"]["memory-service"] and provider["port"] == 20891 and provider["healthy"]
            and provider["enabled"] and provider["metadata"]["serialization"] == "fastjson2ctor", "INDEX_RPC")
    result.update(indexProvider=provider["ip"], qwen=audit(cid), times=C["starts"]())
    folder = LOG
    if metered:
        cfg = metered[2]
        folder = Path(cfg["closed_log"]) if "closed_log" in cfg else Path(cfg["meter"]) / "qwen"
    require((" READY " + SEAL) in (folder / "calls.log").read_text(), "RAG_NOT_READY")
    return result


def deploy(review):
    cid, values, cfg, config, inv = prepare(review)
    prior = json.loads(docker("inspect", *(C["container"](name) for name in APPS)))
    for item, name in zip(prior, APPS, strict=True):
        labels = item["Config"]["Labels"]
        require(labels["com.docker.compose.project"] == C["PROJECT"] and labels["com.docker.compose.service"] == name
                and item["Image"] in (C["load"]("build.json")["image"], inv["image"]), "UNEXPECTED_SERVICE")
    R["record"](RUN / f"deploy-{time.time_ns()}.json", dict(revision=inv["revision"], before=C["starts"](),
                old=[dict(image=v["Image"], id=v["Id"], config=C["hash_object"](v["Config"])) for v in prior],
                config=C["hash_object"](config), seal=SEAL))
    C["compose"](values, ["up", "-d", "--no-deps", "--no-build", "--pull", "never", *APPS], snapshot=cfg)


def restart(review):
    before = json.loads(max(RUN.glob("verified-*.json")).read_bytes())
    entry = before["apps"][RAG]
    require(entry["image"] == inventory(review)["image"] and before["times"] == C["starts"]()
            and not (LOG / "opened").exists(), "EPOCH")
    require(before["qwen"] == audit(P["target"]()[0]), "BEFORE")
    start = time.monotonic_ns()
    docker("restart", "--time", "45", entry["id"], timeout=75)
    while True:
        state, = json.loads(docker("inspect", entry["id"]))
        elapsed = time.monotonic_ns() - start
        require(state["State"]["Running"] and elapsed < 180_000_000_000, "RAG_RESTART")
        if state["State"]["Health"]["Status"] == "healthy":
            break
        time.sleep(1)
    after = verify(review)
    changed = {name for name, t in after["times"].items() if before["times"][name] != t}
    require(changed == {RAG} and before["times"].keys() == after["times"].keys()
            and before["qwen"] == after["qwen"] and before["matrix"] == after["matrix"]
            and before["providers"] == after["providers"], "RECOVERY")
    for name in APPS:
        for key in ("id", "image", "jar", "env"):
            require(before["apps"][name][key] == after["apps"][name][key], "ARTIFACT")
    lines = (LOG / "calls.log").read_text().splitlines()
    require(len(lines) == 2 and all(x.endswith(" READY " + SEAL) for x in lines), "STARTUP_EGRESS")
    after.update(restartNs=elapsed, modelCallsAtStartup=0)
    R["record"](RUN / "restart.json", after)


def counters(cid):
    result = D["counters"](cid)
    metrics = L["internal"](cid, "milvus:9091/metrics").decode().splitlines()
    for suffix in ("count", "sum"):
        prefix = "milvus_proxy_collection_sq_latency_" + suffix
        rows = [x for x in metrics if x.startswith(prefix + "{") and 'query_type="search"' in x
                and 'collection_name="' + D["TARGET"] + '"' in x]
        require(len(rows) == 1, "MILVUS_METRIC")
        result[prefix] = int(float(rows[0].split()[-1]))
    return result


def correlate(lines, known):
    calls, refs = {}, set()
    for row in lines:
        op, *fields = row.split()
        require(op not in ("STOP", "BLOCKED", "ERROR", "CAUSE"), "MODEL_STOP")
        if op == "SEND":
            n, kind, key, sent, *tail = fields
            require(n not in calls and re.fullmatch("[0-9a-f]{64}", key) and int(sent) > 0, "DUPLICATE_SEND")
            calls[n] = dict(kind=kind, key=key, sent=int(sent), values={},
                            candidates=int(tail[0]) if tail and tail[0].isdigit() else None)
        elif op == "REPLY":
            n, status, received, elapsed, ref = fields
            require(status == "200" and int(received) > 0 and ref not in refs and re.fullmatch("[a-f0-9]{64}", ref)
                    and int(elapsed) > 0 and "ns" not in calls[n], "MISSING_RESPONSE")
            refs.add(ref)
            calls[n].update(received=int(received), ns=int(elapsed), ref=ref)
        elif op == "VALUE":
            n, pos, digest = fields
            require("ns" in calls[n] and int(pos) not in calls[n]["values"], "POSITION")
            calls[n]["values"][int(pos)] = digest
    for item in calls.values():
        count = dict(PROBE_VECTOR=3, PROBE_RANK=2, DOCUMENT=1, QUERY=1, RANK=item["candidates"] or 1)[item["kind"]]
        values = item["values"]
        require("ns" in item and set(values) == set(range(count)), "INCOMPLETE")
        raw = "{" + ", ".join(f"{k}={values[k]}" for k in sorted(values)) + "}"
        require(known.setdefault(item["key"], raw) == raw, "DRIFT")
    return calls


def closed():
    lines = [x.split(" ", 1)[1] for x in (LOG / "calls.log").read_text().splitlines()]
    require(lines[-1] == "CLOSED" and (LOG / "STOP").exists(), "NOT_CLOSED")
    known = json.loads((WORK / "assets/prior.json").read_bytes())
    calls = correlate(lines, known)
    require([int(x) for x in calls] == [1, 2, 3, 4, *range(1289, 1289 + len(calls) - 4)], "SEQUENCE")
    require(4 <= len(calls) <= 16 and [v["kind"] for v in list(calls.values())[:4]] ==
            ["PROBE_VECTOR", "PROBE_RANK"] * 2 and all(c["kind"] != "DOCUMENT" for c in calls.values()), "SCOPE")
    count = len(calls)
    for path in sorted(RUN.glob("pool-*.attempt")):
        private = path.read_text().splitlines()
        require(private[-1] in ("TEMPORARY_TARGETS_REMOVED", "REVOKED CLEANED"), "CLEANUP")
        extra = correlate(private, known)
        require([int(x) for x in extra] == list(range(1, len(extra) + 1)), "POOL_SEQUENCE")
        count += len(extra)
    require(count <= 60, "CAP")
    return count, known


def restore(review):
    pool = runpy.run_path(str(HERE / "r01_pool.py"))
    cid = P["target"]()[0]
    service = "memory-service"
    name = C["container"](service)
    row, = json.loads(docker("inspect", name))
    before = C["starts"]()
    require(before == json.loads((RUN / "restart.json").read_bytes())["times"]
            and row["Config"]["Labels"]["com.docker.compose.project"] == C["PROJECT"]
            and row["Image"] == inventory(review)["image"], "MEMORY_ID")

    def sessions():
        return set(P["admin"](b"SELECT id FROM information_schema.processlist WHERE user='r01_t05_memory'").splitlines())

    def cleaned():
        pool["normal"](C["IPS"][service])
        require(not any(pool["Q"]["stores"](cid).values()) and not pool["PENDING"].exists()
                and not pool["T"]["RECOVERY"].exists(), "CLEANUP")

    # MySQL 已建立的连接可能保留会话权限。只轮换本次 Memory 容器并复查旧连接全部离开。
    cleaned()
    old = sessions()
    docker("restart", "--time", "45", row["Id"], timeout=80)
    for _ in range(100):
        if docker("inspect", "--format", "{{.State.Health.Status}}", name).strip() == b"healthy" and P["registration"](
                cid, service) == [(C["IPS"][service], p, True) for p in P["PORTS"][service]]:
            break
        time.sleep(1)
    else:
        raise ValueError("RESTORE_TIMEOUT")
    after = C["starts"]()
    require({k for k in before if before[k] != after[k]} == {service} and not old.intersection(sessions()), "RESTORE")
    cleaned()
    R["record"](RUN / "memory-restored.json", dict(oldSessions=len(old), oldRemaining=0, before=before,
                after=after, revoke=True, temporaryTargets=0))


def pilot(review):
    before = json.loads((RUN / "restart.json").read_bytes())
    cid, _ = P["target"]()
    require(C["starts"]() == before["times"] and before["revision"] == inventory(review)["revision"]
            and audit(cid) == before["qwen"] and time.time() + 360 < DEADLINE, "RECOVERY")
    log = LOG / "calls.log"
    require(not (LOG / "opened").exists() and not (LOG / "STOP").exists()
            and len(log.read_text().splitlines()) == 2, "ONCE")
    def control(action):
        reply = docker("exec", "-i", before["apps"][RAG]["id"], "java", "-cp", "/run/t05/live.jar",
                       "R01Socket", data=action, timeout=70)
        require(reply == b"OK", "CONTROL")
    fixtures = L["fixtures"](P["BASE"] / "verified")
    data = (D["EVAL"] / "dev/queries.json").read_bytes()
    require(h(data) == "312fee720694157b5c63ebe7f9179ad0b691e20a41131fe3172d389e64fc7965", "DATA")
    auth = {}
    try:
        require(L["identity"](auth, login=True)["user"] == "VERIFIED", "LOGIN")
        control(b"OPEN")
        for index in (0, 5, 1, 2, 11):
            request = json.loads(data)[index]["request"]
            require(time.time() < DEADLINE and not (LOG / "STOP").exists(), "WINDOW")
            row = dict(status="PILOT", authorized=False, before=counters(cid), seal=SEAL)
            offset = len(log.read_text().splitlines())
            row["trace"] = D["ask"](cid, request, auth["token"])
            row["after"] = counters(cid)
            evidence = [x.split(" ", 1)[1] for x in log.read_text().splitlines()[offset:]]
            row["model"] = correlate(evidence, {})
            R["record"](RUN / f"domain-{index}.json", row)
            D["truth"](row["trace"], request, fixtures)
            print("DOMAIN", index, len(row["trace"]["matches"]), len(row["model"]), flush=True)
    finally:
        auth.clear()
        (LOG / "STOP").touch(exist_ok=True)
        control(b"CLOSE")
    require(audit(cid) == before["qwen"], "DRIFT")
    print("CLOSED", closed()[0])


if __name__ == "__main__":
    action, review = sys.argv[1:]
    if action == "verify":
        R["record"](RUN / f"verified-{time.time_ns()}.json", verify(review))
    else:
        {"build": build, "prepare": prepare, "deploy": deploy, "restart": restart, "pilot": pilot,
         "restore": restore}[action](review)
    print(action, "OK LIVE_BLOCKED")
