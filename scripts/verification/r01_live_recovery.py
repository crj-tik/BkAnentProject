"""r01 候选重建核对、按客户端取证及一次 RAG 重启。默认不重启，不更换镜像。"""
import argparse
import json
from pathlib import Path
import runpy
import time
import re

P = runpy.run_path(str(Path(__file__).with_name("r01_live_services.py")))
ROOT, LIVE, LOCAL = P["ROOT"], P["LIVE"], P["K"]["LOCAL"]
require, docker = P["require"], P["docker"]
PREFIX = "providers:com.bkanent.common.rpc."
ANCHORS = {
    "auth-service": ("RagPrincipalRpcService", 20881),
    "agent-service": ("AgentRpcService", 20882),
    "listing-master-service": ("ListingMasterRpcService", 20884),
    "memory-service": ("MemoryRagRpcService", 20891),
    "rag-service": ("RagRetrievalRpcService", 20898),
}
MATRIX = {
    "RagRetrievalRpcService": ["agent-service", "listing-master-service", "memory-service"],
    "MemoryRagRetrievalRpcService": ["memory-service"],
    "RagIndexRpcService": ["listing-master-service", "memory-service"],
    "RagSpaceAdminRpcService": ["agent-service"],
}


def matrix(clients):
    # 同一工作台的三个 JVM 共用地址。必须在同一 Nacos 客户端上配对实际发布及订阅。
    consumers = {name: [] for name in MATRIX}
    seen = set()
    for published, subscribed in clients:
        matches = [app for app, anchor in ANCHORS.items() if anchor in published]
        if not matches:
            require(not set(MATRIX).intersection(subscribed), "UNKNOWN_SUBSCRIBER")
            continue
        require(len(matches) == 1 and matches[0] not in seen, "AMBIGUOUS_CLIENT")
        app = matches[0]
        seen.add(app)
        if app == "rag-service":
            require(all((rpc, 20898) in published for rpc in MATRIX), "MISSING_EXPORT")
            continue
        for rpc in MATRIX:
            if rpc in subscribed:
                consumers[rpc].append(app)
    result = {k: sorted(v) for k, v in consumers.items()}
    require(seen == set(ANCHORS) and result == MATRIX, "SUBSCRIPTION_DRIFT")
    return result


def subscriptions():
    pipe = LOCAL["docker_pipe"]()
    identity = LOCAL["target"](pipe)
    env, _ = LOCAL["settings"](pipe)
    api = LOCAL["pub"].Nacos(LOCAL["pub"].LOCAL)
    token = api.login(env["NACOS_ADMIN_USERNAME"], env["NACOS_ADMIN_PASSWORD"])
    api.require_namespace(token)

    def read(path, **params):
        result = json.loads(api._request("/nacos/v3/admin/ns/client/" + path, params, "GET", token))
        require(result["code"] == 0 and isinstance(result["data"], list), "NACOS_RESULT")
        return result["data"]

    def interfaces(path, key):
        for row in read(path, clientId=key):
            name = row["serviceName"]
            if (row["namespaceId"] == "BK-AGENT" and row["groupName"] == "DEFAULT_GROUP"
                    and name.startswith(PREFIX) and name.endswith("::")):
                yield name[len(PREFIX):-2], row

    keys = sorted(read("list"))
    require(0 < len(keys) <= 100 and len(set(keys)) == len(keys), "CLIENT_COUNT")
    records = []
    for key in keys:
        published = {(n, r["publisherInfo"]["port"]) for n, r in interfaces("publish/list", key)}
        subscribed = {n for n, _ in interfaces("subscribe/list", key)}
        records.append((published, subscribed))
    require(keys == sorted(read("list")) and identity == LOCAL["target"](pipe), "REGISTRY_DRIFT")
    return matrix(records)


def review(path, entry):
    require(path.resolve().is_relative_to(ROOT / ".work"), "CANDIDATE_ROOT")
    tools = LIVE["TOOLS"]
    built = tools["inventory"](path)
    original = P["artifacts"]()
    saved = LIVE["pinned"](P["ARCHIVE"], P["K"]["ACK"])
    require(saved["original"]["jars"] == tools["CHECK"]["local_jars"](P["BASE"] / "original")
            and built == json.loads((path / "inventory.json").read_bytes())
            and built["sourceDigest"] == original["sourceDigest"] == LIVE["CANDIDATE"]
            and built["parent"] == original["parent"] and built["authorized"] is False, "SOURCE_DRIFT")
    proof = json.loads(entry.read_bytes())
    require(proof["gate"] == "T05-LIVE-CANDIDATE" and proof["parent"] == built["parent"]
            and proof["queries"] == 120 and proof["scope"] == "OFFLINE_ENTRY" and proof["liveMemoryCallbacks"] == 0
            and proof["legacyStatus"] == "BLOCKED"
            and proof["sourceDigest"] == built["sourceDigest"] and proof["jars"] == built["jars"]
            and proof["candidateRepresentable"] == 120 and proof["signedInProcess"] == 100
            and proof["filteredSignedInProcess"] == 20 and proof["dispatched"] == 0
            and proof["authorized"] is False and proof["status"] == "REVIEW_REQUIRED", "ENTRY_DRIFT")
    entries = {}
    for service in ANCHORS:
        file = Path(service, "target", service + "-1.0.0-SNAPSHOT.jar")
        entries[service] = LIVE["payload"](path / file)
        require(entries[service] == LIVE["payload"](P["BASE"] / "review" / file), "JAR_DRIFT_" + service)
    return dict(parent=built["parent"], candidate=built["sourceDigest"], rebuilt=built["jars"],
                content=entries, originalCandidate=original["jars"], offlineQueries=120,
                manifest=tools["digest"](path / "inventory.json"), entry=tools["digest"](entry),
                baselineReplaced=False, authorized=False, status="REVIEW_REQUIRED")


def service_times():
    old = LIVE["pinned"](P["ARCHIVE"], P["K"]["ACK"])["original"]["services"]
    ids = [v["container"] for v in old.values()]
    values = docker("inspect", "--format", "{{.State.StartedAt}}", *ids).decode().splitlines()
    require(len(values) == len(ids) and all(re.fullmatch(r"[0-9T:.Z-]+", v) for v in values), "TIMES")
    return dict(zip(old, values, strict=True))


def evidence(starts):
    cid, snapshot = P["snapshot"](starts=starts)
    history, routes, _ = LIVE["fixtures"](P["BASE"] / "verified")
    snapshot["storage"] = LIVE["stores"](cid, history, routes)
    snapshot["matrix"] = subscriptions()
    snapshot["config"] = LIVE["health"](cid)
    snapshot["workbench"] = docker("inspect", "--format", "{{.Id}} {{.State.StartedAt}}", cid).decode().strip()
    return snapshot


def idle(container):
    # 固定五条单路滞后和五条待重试为历史快照。只在调度关闭、队列稳定且没有处理中的请求时重启。
    data = (ROOT / "nacos/rag-service.yaml").read_text(encoding="utf8")
    import yaml
    require(yaml.safe_load(data)["rag"]["index"]["worker"]["enabled"] is False, "BACKGROUND_JOB")
    raw = P["admin"](b"""
SELECT state,COUNT(*) FROM bk_rag.rag_document_state GROUP BY state ORDER BY state;
SELECT COUNT(*) FROM information_schema.processlist WHERE db='bk_rag' AND command<>'Sleep';
SELECT COUNT(*) FROM bk_memory.memory_rag_outbox;
SELECT COUNT(*) FROM bk_listing.listing_rag_outbox;
""")
    require(raw.splitlines() == [b"ACCEPTED\t5", b"APPLIED\t110", b"RETRY_PENDING\t5", b"0", b"0", b"0"], "WORK_NOT_IDLE")
    docker("exec", container, "sh", "-ec", r"""
test "${RAG_INDEX_WORKER_ENABLED:-false}" = false
awk '$4=="01" && $2 ~ /:51A2$/ && $5!="00000000:00000000" {exit 1}' /proc/net/tcp /proc/net/tcp6
for f in /proc/1/task/*; do
  read -r name < "$f/comm" || continue
  case "$name" in DubboServerHan*|rag-retrieval*|rag-index*) grep -q futex "$f/wchan" || exit 61;; esac
done
""")


def resources(cid):
    raw = docker("exec", cid, "sh", "-ec",
                 "cd /sys/fs/cgroup; cat memory.current memory.peak memory.max; "
                 "awk '$1==\"usage_usec\"{print $2}' cpu.stat; awk '$1==\"oom_kill\"{print $2}' memory.events")
    memory, peak, limit, cpu, oom = map(int, raw.split())
    require(0 < memory <= peak <= limit and not oom, "RESOURCES")
    return dict(bytes=memory, peakBytes=peak, limitBytes=limit, cpuMicros=cpu, oomKills=oom)


def stable(before, after):
    require(set(before) == set(after), "REPORT_FIELDS")
    previous = before["existing"]["rag-service"]
    current = after["existing"]["rag-service"]
    require(current["startedAt"] > previous["startedAt"], "NOT_RESTARTED")
    expected = dict(before, existing=dict(before["existing"]))
    expected["existing"]["rag-service"] = dict(previous, startedAt=current["startedAt"])
    require(expected == after, "RECOVERY_DRIFT")


def correlate(content, before, recovery, callback, journal):
    # 常驻 RAG 复启与独立千问进程是两段实测，分别绑定原服务和封存候选，不能拼成整套部署。
    snapshot = recovery["snapshot"]
    stable(before["before"], snapshot)
    require(content["parent"] == snapshot["parent"] and
            content["candidate"] == snapshot["candidate"] == callback["candidate"] == LIVE["CANDIDATE"],
            "CANDIDATE_DRIFT")
    require(content["status"] == "REVIEW_REQUIRED" and content["baselineReplaced"] is False
            and all(row["authorized"] is False for row in (content, before, recovery, snapshot, callback))
            and all(row["status"] == "BLOCKED" for row in (snapshot, recovery, callback)), "GATE_DRIFT")
    require(snapshot["matrix"] == MATRIX and recovery["requestedRestarts"] == 1
            and recovery["samples"][-1]["health"] == "healthy" and recovery["final"]["oomKills"] == 0
            and 0 < recovery["recoverySeconds"] <= recovery["verifiedSeconds"], "RECOVERY_INCOMPLETE")
    jars = content["originalCandidate"]
    require(set(snapshot["services"]) == set(P["PORTS"])
            and all(row["jar"] == jars[name] for name, row in snapshot["services"].items())
            and jars["rag-service"] == callback["digests"]["jar"], "RUNTIME_JAR_DRIFT")
    probe = runpy.run_path(str(Path(__file__).with_name("r01_qwen_callback.py")))
    require(callback["automaticCallback"] is True and callback["cleanup"] is True
            and callback["existingUnchanged"] is True and callback["temporaryLedger"] == "H2"
            and callback["target"] == probe["DEST"] and callback["observed"] == {"es": 1, "milvus": 1}
            and callback["evidence"] == journal, "CALLBACK_INCOMPLETE")
    probe["validate"](journal, {"contentHash": callback["hash"]})


def audit(folder, candidate):
    # 仅在本机重算来源、制品和已归档的回执，不调用 Docker、注册中心或模型。
    def read(name):
        return json.loads((folder / name).read_bytes())

    content = read("content.json")
    require(review(candidate, folder / "candidate-entry.json") == content, "CONTENT_DRIFT")
    recovery = read("recovery.json")
    require(recovery["beforeSha"] == P["fingerprint"]((folder / "before-restart.json").read_bytes()),
            "BEFORE_DIGEST")
    correlate(content, read("before-restart.json"), recovery, read("automatic.json"),
              (folder / "automatic.attempt").read_text(encoding="ascii").splitlines())
    print("EVIDENCE_VERIFIED LIVE_BLOCKED")


def record(path, data):
    with path.open("x", encoding="utf8") as out:
        json.dump(data, out, sort_keys=True, indent=2)


def restart(folder, *, read_evidence=evidence, read_times=service_times):
    require(folder.resolve().is_relative_to(ROOT / "runtime-logs") and folder.is_dir(), "OUTPUT")
    permit = folder / "before-restart.json"
    receipt = folder / "recovery.json"
    require(not permit.exists() and not receipt.exists(), "ALREADY_ATTEMPTED")
    starts = read_times()
    before = read_evidence(starts)
    cid = before["existing"]["rag-service"]["container"]
    prior = resources(cid)
    for _ in range(3):
        idle(cid)
        time.sleep(1)
    require(read_times() == starts and subscriptions() == before["matrix"], "NOT_STABLE")
    # 在唯一一次重启之前独占落盘。即使超时或进程中断也不能自动重发。
    record(permit, dict(before=before, resources=prior, authorized=False))
    started = time.monotonic()
    docker("restart", "--time", "45", cid, timeout=90)
    samples = []
    new_time = None
    while time.monotonic() - started < 180:
        elapsed = round(time.monotonic() - started, 3)
        when, health, oom = docker("inspect", "--format",
                "{{.State.StartedAt}} {{.State.Health.Status}} {{.State.OOMKilled}}", cid).decode().split()
        new_time = new_time or when
        require(when == new_time and when != starts["rag-service"] and oom == "false", "UNEXPECTED_RESTART")
        samples.append(dict(seconds=elapsed, health=health, **resources(cid)))
        if health == "healthy":
            break
        time.sleep(1)
    require(samples and samples[-1]["health"] == "healthy", "TIMEOUT")
    times = dict(starts)
    times["rag-service"] = new_time
    after = read_evidence(times)
    stable(before, after)
    require(read_times() == times, "LATE_RESTART")
    record(receipt, dict(beforeSha=P["fingerprint"](permit.read_bytes()), snapshot=after, samples=samples,
                         final=resources(cid), requestedRestarts=1, recoverySeconds=samples[-1]["seconds"],
                         verifiedSeconds=round(time.monotonic() - started, 3), authorized=False, status="BLOCKED"))
    print("RAG_ONLY_RESTART_VERIFIED LIVE_BLOCKED")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("action", choices=("matrix", "review", "restart", "audit"))
    parser.add_argument("--out", type=Path)
    parser.add_argument("--archive", type=Path)
    parser.add_argument("--candidate", type=Path)
    parser.add_argument("--entry", type=Path)
    args = parser.parse_args()
    if args.action in ("review", "audit") and not args.candidate:
        parser.error("需指定 --candidate")
    if args.action != "audit" and not args.out:
        parser.error("需指定 --out")
    if args.action == "audit":
        if not args.archive:
            parser.error("需指定 --archive")
        audit(args.archive, args.candidate)
    elif args.action == "review":
        if not args.entry:
            parser.error("需指定 --entry")
        record(args.out, review(args.candidate, args.entry))
    elif args.action == "matrix":
        record(args.out, evidence(service_times()))
    else:
        restart(args.out)
    raise SystemExit(2)
