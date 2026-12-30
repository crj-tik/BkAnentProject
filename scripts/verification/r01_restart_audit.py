"""只读核对千问快照、两路许可时序和实际计量。退出 2 表示证据一致但正式验收未放行。"""
import argparse
import json
import math
from pathlib import Path
import runpy
import sys

HERE = Path(__file__).resolve().parent
N = runpy.run_path(str(HERE / "r01_restart.py"))
U = runpy.run_path(str(HERE / "r01_pool.py"))
C, P, D, L, RUN, LOG, h, require = (N[k] for k in ("C", "P", "D", "L", "RUN", "LOG", "h", "require"))
REV = "6af7f08b23c5fd3b765caad74e4c5c31e288d214"
IMAGE = "sha256:1fa927ae12b5558ddcf68213659e2b88c35695cc8192278e2b0247cbd5cba3e1"
SOURCE = "c9ee5e3074d010ecd3e42800ea56a84cd9a795f1001b3fc1510b077ce9d45d00"
QUESTIONS = (0, 5, 1, 2, 11)
REFERENCE = C["ROOT"] / "docs/rag-t05-restart-evidence.json"


def percentile(values):
    ordered = sorted(values)
    require(len(ordered) > 0 and ordered[0] >= 0, "LATENCY")
    return {str(p): ordered[math.ceil(p * len(values) / 100) - 1] for p in (50, 95, 99, 100)}


def metrics(row, calls, times):
    a, b = row["before"], row["after"]
    ids = [n for n in times if a["at"] <= times[n] <= b["at"]]
    require(row["seal"] == N["SEAL"] and row["status"] == "PILOT" and row["authorized"] is False
            and row["model"] == json.loads(json.dumps({n: calls[n] for n in ids})), "MODEL_LINK")
    path = [calls[n]["kind"] for n in ids if not calls[n]["kind"].startswith("PROBE_")]
    require(path == (["QUERY", "RANK"] if row["trace"]["matches"] else ["QUERY"]), "CALL_SEQUENCE")
    def delta(section, key):
        return b[section][key] - a[section][key]
    prefix = "milvus_proxy_collection_sq_latency_"
    result = dict(modelIds=ids, queryId=h(row["trace"]["retrieval"]["requestId"].encode()),
                  returned=len(row["trace"]["matches"]), gatewayElapsedNs=row["trace"]["elapsedNs"],
                  requestBytes=row["trace"]["requestBytes"], responseBytes=row["trace"]["responseBytes"],
                  rerankCandidates=sum(calls[n]["candidates"] for n in ids if calls[n]["kind"] == "RANK"),
                  esQueries=delta("es", "query_total"), esQueryMs=delta("es", "query_time_in_millis"),
                  esFetches=delta("es", "fetch_total"), esFetchMs=delta("es", "fetch_time_in_millis"),
                  milvusNq=b["milvusNq"] - a["milvusNq"], milvusCount=b[prefix+"count"] - a[prefix+"count"],
                  milvusLatencySum=b[prefix+"sum"] - a[prefix+"sum"],
                  globalSelects=delta("mysqlGlobal", "Com_select"),
                  containerRxTx=sum(v[k]-a["network"][name][k] for name, v in b["network"].items() for k in ("rx", "tx")),
                  maxObservedThreads=max(v["threads"] for s in (a, b) for v in s["network"].values()))
    require(min(v for v in result.values() if isinstance(v, int)) >= 0 and result["esQueries"] > 0
            and result["milvusCount"] > 0 and result["milvusNq"] > 0, "COUNTER_RESET")
    result["model"] = [{k: calls[n][k] for k in ("kind", "sent", "received", "ns", "ref", "key")} for n in ids]
    return result


def evidence():
    raw = {}
    def read(file):
        data = file.read_bytes()
        raw[file.name] = h(data)
        return json.loads(data)
    deploy, = RUN.glob("deploy-*.json")
    require(read(deploy)["revision"] == REV, "DEPLOY")
    build = read(RUN / "review3.json")
    require(build["revision"] == REV and build["parent"].startswith("b2b838bb") and build["image"] == IMAGE
            and build["source"] == SOURCE and build["digests"] == ["bk-rag-live@" + IMAGE], "BUILD")
    pre = read(RUN / "pre-restart.json")
    start = read(RUN / "restart.json")
    clean = read(RUN / "memory-restored.json")
    snapshots = [read(p) for p in sorted(RUN.glob("verified-*.json"))]
    require(snapshots and clean["revoke"] and clean["oldRemaining"] == clean["temporaryTargets"] == 0
            and clean["before"] == start["times"] and clean["after"] == snapshots[-1]["times"], "RESTORE")
    def changed(a, b):
        require(a.keys() == b.keys() and len(a) == 18, "PROJECT")
        return {k for k in a if a[k] != b[k]}
    require(changed(snapshots[0]["times"], start["times"]) == {"rag-service"}
            and changed(clean["before"], clean["after"]) == {"memory-service"}, "RESTART")
    require(start["modelCallsAtStartup"] == 0 and pre["seal"] == N["SEAL"]
            and all(pre[k] == start["qwen"][k] for k in ("seal", "vectors", "watermark")), "WATERMARK")
    for proof in [*snapshots, start]:
        require(proof["revision"] == REV and proof["qwen"] == start["qwen"] and proof["matrix"] == start["matrix"]
                and proof["providers"] == start["providers"] and proof["indexProvider"] == C["IPS"]["memory-service"],
                "MATRIX")
        for app in N["APPS"]:
            v = proof["apps"][app]
            require(v["healthy"] and v["image"] == IMAGE and v["jar"] == build["jars"].get(app, build["gateway"])
                    and all(v[k] == start["apps"][app][k] for k in ("id", "env", "jar")), "RUNTIME")

    count, _ = N["closed"]()
    log = (LOG / "calls.log").read_bytes()
    raw["calls.log"] = h(log)
    # 只归档日志摘要，禁止将私有配置、原始令牌和业务应答纳入仓库。
    for pattern in ("maven-3", "build-3-*", "deploy-3-*", "restart-3-*", "pool-*", "pilot-3-*", "restore-3-*"):
        path, = LOG.parent.glob(pattern + ".log")
        data = path.read_bytes()
        require(data.decode("utf-16" if data.startswith(b"\xff\xfe") else "utf8", errors="replace").strip().endswith("exit=0"),
                "COMMAND_EXIT")
        raw[path.name] = h(data)
    lines = [x.split(" ", 1)[1] for x in log.decode().splitlines()]
    require(lines[:2] == ["READY " + N["SEAL"]] * 2, "START")
    calls = N["correlate"](lines, {})
    times = {x[2]: int(x[0])*1000000 for x in map(str.split, log.decode().splitlines()) if x[1] == "SEND"}
    questions = json.loads((D["EVAL"] / "dev/queries.json").read_bytes())
    fixtures = L["fixtures"](P["BASE"] / "verified")
    measured = {}
    accounted = []
    for index in QUESTIONS:
        entry = read(RUN / f"domain-{index}.json")
        trace = entry["trace"]
        D["truth"](trace, questions[index]["request"], fixtures)
        prior, = [r for path in C["RUN"].glob(f"domain-{index}-*.json") if (r := json.loads(path.read_bytes()))["trace"]["success"]]
        old = prior["trace"]
        require(old["matches"] == trace["matches"] and old["retrieval"]["candidates"] == trace["retrieval"]["candidates"],
                "ORDER_DRIFT")
        m = metrics(entry, calls, times)
        accounted.extend(m["modelIds"])
        measured[trace["question"]] = m
    require(accounted == list(calls)[4:] and len({r["queryId"] for r in measured.values()}) == len(QUESTIONS), "ATTRIBUTION")

    attempt, = RUN.glob("pool-*.attempt")
    receipt = read(attempt.with_suffix(".json"))
    raw[attempt.name] = h(attempt.read_bytes())
    private = attempt.read_text().splitlines()
    private_calls = N["correlate"](private, {})
    check = U["audit"](private)
    check["index"] = U["index_audit"](private)
    # 初次归档只记录了签发耗时，拒绝耗时从同一份原始记录单列复算。
    denial = check["index"].pop("denialNs")
    require(receipt["candidate"] == REV and receipt["initialCalls"] == len(calls)
            and receipt["modelCalls"] == len(private_calls) and receipt["evidence"] == raw[attempt.name]
            and receipt["audit"] == check, "PRIVATE")
    all_calls = [*calls.values(), *private_calls.values()]
    require(len(all_calls) == count == len({v["ref"] for v in all_calls}), "DUPLICATE_REPLY")
    totals = {}
    for name in sorted({x["kind"] for x in all_calls}):
        rows = [v for v in all_calls if v["kind"] == name]
        totals[name] = dict(count=len(rows), latencyNs=percentile([v["ns"] for v in rows]),
                            **{k: sum(v[k] for v in rows) for k in ("sent", "received", "ns")})
    report = dict(status="BLOCKED", authorized=False, r04="PARTIAL", frozen=False, formalRounds=0,
                  review="REVIEW_REQUIRED", parent=build["parent"], listingRows=pre["watermark"],
                  missing=["BASELINE_REVIEW", "R04_READY", "V2_REAL_CALLERS", "LIVE_REFILL", "ISOLATION_MATRIX",
                           "FOUR_STAGES", "REQUEST_SQL_RPC", "APPLICATION_SDK_NETWORK_RETRIES", "WIRE_BYTES",
                           "QUEUE_PEAK_DEADLINE", "REPLAY_WINDOW"],
                  source=SOURCE, revision=REV, image=IMAGE, seal=N["SEAL"], restartNs=start["restartNs"],
                  deployment={k: {field: v[field] for field in ("env", "jar")} for k, v in start["apps"].items()},
                  listing=measured, observedLatencyNs=percentile([x["gatewayElapsedNs"] for x in measured.values()]),
                  timeoutCount=0, poolCases=len(check["cases"]), indexAllowNs=check["index"]["rpcNs"],
                  indexDenyNs=denial, model=totals, modelSends=count, modelCap=60, evidence=raw)
    return report


def runtime():
    cid = P["target"]()[0]
    clean = json.loads((RUN / "memory-restored.json").read_bytes())
    require(C["starts"]() == clean["after"] and N["audit"](cid) == json.loads((RUN / "restart.json").read_bytes())["qwen"],
            "RUNTIME")
    U["normal"](C["IPS"]["memory-service"])
    require(not U["PENDING"].exists() and not any(U["Q"]["stores"](cid).values()), "CLEANUP")
    ids = N["docker"]("ps", "-q", "--filter", "label=com.docker.compose.project=" + C["PROJECT"]).decode().split()
    services = json.loads(N["docker"]("inspect", *ids))
    require(len(services) == 18 and all(v["State"]["Health"]["Status"] == "healthy" and not v["State"]["OOMKilled"]
            for v in services), "HEALTH")
    settings = {v["Config"]["Labels"]["com.docker.compose.service"]: dict(x.split("=", 1) for x in v["Config"]["Env"])
                for v in services}
    require(all(settings["memory-service"][k] == "false" for k in ("MEMORY_RAG_DISPATCHER_ENABLED",
                "MEMORY_RAG_DOMAIN_PROJECTION_ENABLED", "MEMORY_RAG_DOMAIN_SEARCH_ENABLED"))
            and settings["rag-service"]["RAG_INDEX_WORKER_ENABLED"] == "false"
            and settings["rag-service"]["RAG_QWEN_LEDGER_MODE"] == "t05-snapshot", "SCOPE")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--runtime", action="store_true")
    args = parser.parse_args()
    try:
        result = evidence()
        require(json.loads(REFERENCE.read_bytes()) == result, "DRIFT")
        if args.runtime:
            runtime()
        print(json.dumps(result, indent=2, sort_keys=True))
    except (ValueError, OSError, TypeError, KeyError, IndexError) as exc:
        print("EVIDENCE_ERROR", type(exc).__name__, file=sys.stderr)
        sys.exit(1)
    sys.exit(2)
