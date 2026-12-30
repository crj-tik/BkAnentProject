"""按独占请求窗口复核 SQL、Dubbo 双端帧、队列、重试、JFR 和模型关联。"""
from collections import Counter, defaultdict
import argparse
import csv
from dataclasses import dataclass
import io
import json
import math
from pathlib import Path
import runpy
import sys
import uuid

F = runpy.run_path(str(Path(__file__).with_name("r01_physical.py")))
N, C, D, P, L, APPS, require, h = (F[k] for k in ("N","C","D","P","L","APPS","require","h"))
REFERENCE = F["ROOT"] / "docs/rag-t05-physical-evidence.json"
TABLE = F["ROOT"] / "docs/rag-t05-physical-requests.csv"
LOGS = F["ROOT"] / "runtime-logs/sessions/2026-12-30/physical"


@dataclass(frozen=True)
class Event:
    service: str
    op: str
    thread: int
    at: int
    ns: int
    value: int
    key: int
    flag: int

    @property
    def end(self):
        return self.at + self.ns

    def holds(self, other):
        return self.service == other.service and self.thread == other.thread and self.at <= other.at and self.end >= other.end


def read(folder, label):
    scope = json.loads((folder / ("scope-" + label + ".json")).read_bytes())
    token = scope["id"]
    require(str(uuid.UUID(token)) == token and scope["start"] < scope["end"], "SCOPE")
    events = []
    for service in APPS:
        file = folder/"events"/(service+"."+token+".tsv")
        require(all(file.with_suffix(ext).is_file() for ext in (".on",".off")), "MISSING_ACK")
        rows = []
        for line in file.read_text().splitlines():
            key, *fields = line.split()
            row = Event(service, key, *map(int, fields))
            require(row.ns >= 0 and row.at > 0 and row.thread > 0, "CLOCK")
            rows.append(row)
        count = int(file.with_suffix(".count").read_text())
        require(count == sum(e.op not in ("RX","TX") for e in rows), "INCOMPLETE")
        events.extend(rows)
    return scope, events


def peak(spans):
    points = [(start,1) for start,end in spans if end > start] + [(end,-1) for start,end in spans if end > start]
    result = busy = 0
    for _, delta in sorted(points):
        busy += delta
        result = max(result,busy)
    require(busy == 0, "UNBALANCED")
    return result


def pair_rpc(events):
    frames = defaultdict(dict)
    for e in events:
        if e.op in ("REQUEST","REQUEST_IN","RESPONSE_IN"):
            pair = frames[e.value, e.key]
            require(e.op not in pair, "DUPLICATE_FRAME")
            pair[e.op] = e
    pairs = []
    for (ports, ident), pair in frames.items():
        require(len(pair) == 3, "INCOMPLETE_FRAME")
        out, remote, back = (pair[k] for k in ("REQUEST","REQUEST_IN","RESPONSE_IN"))
        require(out.service == back.service != remote.service and min(remote.flag,back.flag) >= 16
                and out.at <= remote.at <= back.at, "RPC_PAIR")
        pairs.append(dict(id=h(f"{ports}/{ident}".encode()), caller=out.service, provider=remote.service,
                          elapsedNs=back.at-out.at, sent=remote.flag, received=back.flag))
    return pairs


def stages(events):
    queues = {(e.op[7:],e.value):e for e in events if e.op.startswith("QUEUED_")}
    workers = [e for e in events if e.op.startswith("WORK_")]
    require(len(queues) == len(workers) == sum(e.op.startswith("QUEUED_") for e in events), "QUEUE_ORDER")
    rows, waiting, active = [], [], []
    for work in sorted(workers, key=lambda e:e.at):
        name = work.op[5:]
        item = queues.pop((name,work.value), None)
        require(item and item.service == work.service, "UNPAIRED_STAGE")
        attempts = [e for e in events if e.op == "APP_ATTEMPT" and work.holds(e)]
        require(item.at <= work.at and attempts and not item.flag and not work.flag, "QUEUE")
        waiting.append((item.at,work.at))
        active.append((work.at,work.end))
        rows.append(dict(name=name, queueNs=work.at-item.at, elapsedNs=work.ns, remainingNs=work.value-work.end,
                         attempts=len(attempts), retries=len(attempts)-1))
    require(not queues and sum(x["attempts"] for x in rows) == sum(e.op=="APP_ATTEMPT" for e in events), "WORK_ORDER")
    return dict(stages=rows, queuedPeak=peak(waiting), activePeak=peak(active))


def retries(events):
    # 只在同一个外层调用中计算额外尝试。并列的 RPC、补检和首次元数据交换不可当作重试。
    def layer(outer, attempt):
        parents = [e for e in events if e.op == outer]
        children = [e for e in events if e.op == attempt]
        counts = [sum(p.holds(c) for c in children) for p in parents]
        direct = sum(not any(p.holds(c) for p in parents) for c in children)
        require(sum(counts)+direct == len(children), "NESTING")
        return dict(logical=len(parents), attempts=len(children), outside=direct,
                    retries=sum(max(0,n-1) for n in counts))
    result = {name:layer(parent,child) for name,parent,child in (
        ("dubbo","RPC_LOGICAL","RPC_ATTEMPT"), ("milvus","MV_LOGICAL","MV_ATTEMPT"),
        ("http","HTTP_CALL","HTTP_ATTEMPT"), ("spring","SPRING_RETRY","SPRING_ATTEMPT"))}
    grpc = [e for e in events if e.op == "GRPC_STREAM"]
    result["grpc"] = dict(streams=len(grpc), retriesWithPriorAttempts=sum(e.value > 0 for e in grpc),
                          calls=sum(e.op=="GRPC_CALL" for e in events))
    # ES 8.18.1 的一次公共入口和一次私有节点派发同名；额外节点派发必须结合实际节点计数核验。
    es = [e for e in events if e.op == "ES_CLIENT"]
    outer = [e for e in es if not any(x is not e and x.holds(e) for x in es)]
    result["es"] = dict(methodEntries=len(es), outer=len(outer), nested=len(es)-len(outer))
    return result


def sql(events):
    result = {}
    for service in APPS:
        local = [e for e in events if e.service == service]
        business = [e for e in local if e.op in ("RPC_PROVIDER","AGENT_QUERY","AGENT_FILTERED","DOMAIN")
                    or e.op.startswith("WORK_")]
        all_sql = [e for e in local if e.op == "SQL"]
        selected = [e for e in all_sql if any(owner.holds(e) for owner in business)]
        leases = [e for e in local if e.op == "DB_LEASE" and any(owner.holds(e) for owner in business)]
        commands = [e for e in local if e.op == "MYSQL_CMD" and any(owner.holds(e) for owner in business)]
        threads = {e.thread for e in commands}
        io = [e for e in local if e.key == 3306 and e.thread in threads]
        result[service] = dict(sql=len(selected), elapsedNs=sum(e.ns for e in selected), failures=sum(e.flag for e in selected),
                               socketRx=sum(e.value for e in io if e.op=="RX"), socketTx=sum(e.value for e in io if e.op=="TX"),
                               peak=peak([(x.at,x.end) for x in selected]), otherSql=len(all_sql)-len(selected),
                               leases=len(leases), leaseNs=sum(x.ns for x in leases), mysqlCommands=len(commands),
                               commandNs=sum(x.ns for x in commands))
    return result


def network(events):
    # JFR 只累计窗口内完成的 socket 读写。过滤注册心跳。Dubbo 使用完整双端帧，避免把长连接心跳归给业务。
    result = {}
    for port, kind in ((3306,"mysql"),(9200,"es"),(19530,"milvus"),(443,"model"),(6380,"redis")):
        stream = [e for e in events if e.op in ("RX","TX") and e.key == port]
        result[kind] = {key:sum(e.value for e in stream if e.op==key) for key in ("RX","TX")}
    return result


def stats(rows):
    ordered = sorted(rows)
    require(ordered and ordered[0] >= 0, "METRIC")
    return {str(p):ordered[math.ceil(len(rows)*p/100)-1] for p in (50,95,99,100)}


def observe(folder, label, calls):
    scope, events = read(folder, label)
    counts = Counter(e.op for e in events)
    require(not any(e.flag for e in events if e.op in ("RPC_PROVIDER","RPC_LOGICAL","RPC_ATTEMPT","MV_SEARCH",
            "MV_LOGICAL","ES_SEARCH","HTTP_CALL","RAG_RPC","DOMAIN","GRPC_STREAM","GRPC_CALL")), "ATTEMPT_FAILED")
    require(len(calls) == counts["GUARDED_HTTP"] and not any(x.flag for x in events if x.op == "HTTP_ATTEMPT"),
            "HTTP_COUNT")
    pairs = pair_rpc(events)
    require(len(pairs) == counts["RPC_ATTEMPT"], "UNPAIRED_RPC")
    queue = stages(events)
    require(all(e["remainingNs"] > 0 for e in queue["stages"]), "DEADLINE")
    # 核对逐项可见性检查与驱动实际执行的嵌套关系，单看两个总数相等仍可能错配。
    ledger = [v for v in events if v.op == "LEDGER"]
    executions = [v for v in events if v.op == "SQL" and v.service == "rag-service"]
    require(all(sum(v.holds(x) for x in executions) == 1 for v in ledger), "LEDGER_SQL")
    row = dict(scope=scope, sql=sql(events), rpc=pairs, workers=queue, retry=retries(events), socket=network(events),
               rpcNs=sum(p["elapsedNs"] for p in pairs), rpcBytes=sum(p["sent"]+p["received"] for p in pairs),
               sqlCount=0, sqlNs=0, dispatch=len(calls), dispatchNs=sum(v["ns"] for v in calls.values()),
               bodyBytes=sum(v["sent"]+v["received"] for v in calls.values()),
               ledger=counts["LEDGER"]+counts["LEDGER_BATCH"], es=counts["ES_SEARCH"], milvus=counts["MV_SEARCH"])
    for service in row["sql"].values():
        row["sqlCount"] += service["sql"]
        row["sqlNs"] += service["elapsedNs"]
    row["elapsedNs"] = {op:sum(e.ns for e in events if e.op==op) for op in ("SQL","ES_SEARCH","MV_SEARCH","MV_CALL",
        "AGENT_QUERY","AGENT_FILTERED","DOMAIN","RAG_RPC","RPC_PROVIDER","DB_LEASE","HTTP_LEASE")}
    row["captured"] = dict(counts)
    row["threads"] = {}
    for service in APPS:
        bound = [e for e in events if e.service == service and (e.op.startswith("WORK_")
                 or e.op in ("RPC_PROVIDER","RPC_LOGICAL","AGENT_QUERY","AGENT_FILTERED"))]
        # 同一线程上的嵌套跨度只计一次占用，不把等待下游的时间解释为 CPU 时间。
        outer = [e for e in bound if not any(x is not e and x.holds(e) for x in bound)]
        row["threads"][service] = dict(distinct=len({e.thread for e in outer}),
                occupiedNs=sum(e.ns for e in outer), peak=peak([(e.at,e.end) for e in outer]))
    row["guardedIds"] = [c["ref"] for c in calls.values()]
    row["model"] = {k: {key:item[key] for key in ("kind","key","ns","sent","received","candidates","ref")}
                    for k,item in calls.items()}
    return row


def window(folder):
    log = (folder/"qwen/calls.log").read_text().splitlines()
    lines = [row.split(" ",1)[1] for row in log]
    require(lines[-1] == "CLOSED" and (folder/"qwen/STOP").exists() and not list((folder/"events").glob("*.failed")),
            "NOT_CLOSED")
    known = json.loads((folder/"assets/prior.json").read_bytes())
    calls = N["correlate"](lines,known)
    require(all((folder/"events"/(name+".done")).exists() for name in APPS), "INCOMPLETE")
    return calls, {p[2]:int(p[0])*1000000 for p in map(str.split,log) if p[1]=="SEND"}


def delta(a,b):
    if a is None or b is None:
        return None
    require(b >= a, "RESET")
    return b-a


def totals(rows):
    measurements = {}
    for key in ("gatewayNs","sqlCount","sqlNs","rpcBytes","rpcNs","bodyBytes","dispatch","dispatchNs",
                "ledger","es","milvus","rerankCandidates","returned"):
        measurements[key] = stats([x[key] for x in rows])
    measurements.update(rpcCount=stats([len(x["rpc"]) for x in rows]),
                        activePeak=stats([x["workers"]["activePeak"] for x in rows]),
                        queuedPeak=stats([x["workers"]["queuedPeak"] for x in rows]),
                        queueNs=stats([sum(y["queueNs"] for y in x["workers"]["stages"]) for x in rows]))
    return measurements


def validate_attempts(row):
    c, r = Counter(row["captured"]), row["retry"]
    require(c["AGENT_QUERY"] + c["AGENT_FILTERED"] == c["RAG_RPC"] == c["DOMAIN"] == 1, "BUSINESS")
    require(c["RPC_PROVIDER"] == len(row["rpc"]) == c["REQUEST_IN"] == c["RESPONSE_IN"], "PROVIDERS")
    require(c["GRPC_CALL"] == c["MV_ATTEMPT"] and c["MV_CALL"] == row["milvus"] == 1, "MV_LINK")
    require(r["grpc"]["streams"] == r["grpc"]["calls"] and r["grpc"]["retriesWithPriorAttempts"] == 0,
            "GRPC_REVIEW")
    require(c["HTTP_ATTEMPT"] == c["GUARDED_HTTP"] == row["dispatch"], "MODEL_HTTP")
    require(r["es"]["outer"] == r["es"]["nested"] == row["esServer"]["query_total"] == row["es"] == 1, "ES_REVIEW")
    require(row["ledger"] == row["sql"]["rag-service"]["sql"] and not any(
        service["failures"] for service in row["sql"].values()), "LEDGER")
    require(row["mvServer"]["count"] in (None,1) and row["mvServer"]["nq"] == 1, "MILVUS_REVIEW")
    require(all(r[k]["outside"] == 0 for k in ("dubbo","milvus","spring","http")), "UNBOUND_ATTEMPT")
    stages = {e["name"] for e in row["workers"]["stages"]}
    require({"KEYWORD","VECTOR","LEDGER"} <= stages and ("RERANK" in stages) == bool(row["rerankCandidates"]), "STAGES")
    require(all(v["RX"] > 0 and v["TX"] > 0 for v in row["socket"].values()), "NO_BYTES")
    row["appRetries"] = sum(x["retries"] for x in row["workers"]["stages"])
    row["sdkRetries"] = sum(r[k]["retries"] for k in ("dubbo","milvus","spring","http"))
    row["minRemainingNs"] = min(x["remainingNs"] for x in row["workers"]["stages"])
    row["wireSampleBytes"] = sum(x["RX"]+x["TX"] for x in row["socket"].values())
    row["rpcRoutes"] = dict(Counter(p["caller"]+"->"+p["provider"] for p in row["rpc"]))
    require(row["rpcRoutes"] == {"gateway->auth-service":1, "agent-service->auth-service":5,
            "listing-master-service->auth-service":2, "rag-service->auth-service":2,
            "agent-service->listing-master-service":1, "listing-master-service->rag-service":1}, "ROUTES")


def fingerprints(root):
    files = [root/"inputs.json",root/"verified.json",root/"before.json",root/"qwen/calls.log",
             root/"keyword.json",*root.glob("scope-*.json"),*root.glob("trace-*.json"),
             *root.glob("events/*.tsv"),*root.glob("events/*.hooks"),*root.glob("events/*.count")]
    return h("".join(path.relative_to(root).as_posix()+" "+F["digest"](path)+"\n" for path in sorted(files)).encode())


def evidence(root):
    current = json.loads((F["BASE"]/"continuation.json").read_bytes())
    require(current["name"] == root.name and current["deadline"] == F["DEADLINE"]
            and (current["reserved"],current["priorSends"],current["processCap"],current["cap"]) == (6,6,48,60), "CAP")
    require(json.loads((root/"assets/prior.json").read_bytes()) == F["unspent"](), "HISTORY")
    prior, _ = window(F["BASE"]/"run05")
    _, early = read(F["BASE"]/"run02", "keyword")
    require(sum(e.op == "HTTP_ATTEMPT" for e in early) == 2 and network(early)["model"]["TX"] > 0
            and all(" SEND " not in (F["BASE"]/n/"qwen/calls.log").read_text() for n in ("run01","run02")),
            "EARLY_UNCORRELATED")
    for stage, count in (("probe",4), ("keyword",2)):
        _, events = read(F["BASE"]/"run05", stage)
        require(sum(e.op == "GUARDED_HTTP" for e in events) == count, "PILOT_HTTP")
    calls, times = window(root)
    offset = 1300 - current["processCap"]
    require(len(prior) == 6 and len(calls) <= 48 and len(calls) >= 4 and
            list(map(int,calls)) == [1,2,3,4,*range(offset+5,offset+len(calls)+1)], "SEQUENCE")
    require(len({x["ref"] for x in (*prior.values(), *calls.values())}) == len(prior)+len(calls)
            and max(times.values()) < F["DEADLINE"]*1000000000, "CALL_IDS")
    accounted, ids = [], set()
    questions = json.loads((D["EVAL"]/"dev/queries.json").read_bytes())
    fixtures = L["fixtures"](P["BASE"]/"verified")
    rounds, diagnostics, original = [], {}, {}
    last = 0
    for label in ("probe","keyword", *(f"{r}-{i:02}" for r in range(2) for i in F["STAGES"])):
        stamp = json.loads((root/f"scope-{label}.json").read_bytes())
        require(stamp["start"] > last and stamp["id"] not in ids, "OVERLAP")
        last = stamp["end"]
        ids.add(stamp["id"])
        here = {n:calls[n] for n,at in times.items() if stamp["start"] <= at <= stamp["end"]}
        accounted.extend(here)
        observation = observe(root,label,here)
        observation["modelIds"] = list(here)
        if label in ("probe","keyword"):
            require(len(here) == (4 if label == "probe" else 2)
                    and all(c["kind"].startswith("PROBE_") for c in here.values()), "PROBE_EGRESS")
            diagnostics[label] = observation
            continue
        record = json.loads((root/f"trace-{label}.json").read_bytes())
        trace = record["trace"]
        i = record["index"]
        require(f'{record["iteration"]}-{i:02}' == label and record["formal"] is False and record["seal"] == N["SEAL"]
                and here == N["correlate"](record["dispatch"],{}), "LINK")
        D["truth"](trace, questions[i]["request"], fixtures)
        require(trace["success"] and not trace["retrieval"]["failedStages"] and not trace["retrieval"]["degraded"]
                and trace["retrieval"]["effectiveMode"] == "HYBRID_RERANK", "DEGRADED")
        require([v["kind"] for v in here.values()] in (["QUERY"], ["QUERY","RANK"]), "MODEL_KIND")
        sequence = (trace["retrieval"]["candidates"],trace["matches"],trace["context"])
        require(original.setdefault(i,sequence) == sequence, "ORDER")
        require(trace["retrieval"]["requestId"] not in ids, "DUPLICATE_ID")
        ids.add(trace["retrieval"]["requestId"])
        before, after = record["before"], record["after"]
        for kind in ("es","mv"):
            observation[kind+"Server"] = {k:delta(before[kind][k],v) for k,v in after[kind].items()}
        observation.update(label=label, gatewayNs=trace["elapsedNs"],
                           httpBodyBytes=trace["requestBytes"]+trace["responseBytes"], returned=len(trace["matches"]),
                           rerankCandidates=sum(v["candidates"] for v in here.values() if v["kind"]=="RANK"))
        require(observation["rpc"] and observation["sqlCount"] and observation["es"] and observation["milvus"]
                and observation["workers"]["stages"], "MISSING_COMPONENT")
        validate_attempts(observation)
        rounds.append(observation)
    require(list(calls) == accounted and len(rounds) == len(F["STAGES"])*2, "COVERAGE")
    require(len({p["id"] for row in rounds for p in row["rpc"]}) == sum(len(row["rpc"]) for row in rounds), "REUSED_RPC")
    require([i for i,r in enumerate(rounds) if r["mvServer"]["count"] is None] == [0], "MISSING_METRIC")
    require(json.loads((root/"completed.json").read_bytes())["raw"] == F["files"](root/"events"), "EVENT_DRIFT")
    return dict(status="BLOCKED", budgetFrozen=False, formalRounds=0, release=False,
                fingerprint=fingerprints(root), pilotFingerprint=fingerprints(F["BASE"]/"run05"),
                missing=["BASELINE_REVIEW","R04_READY","BOTH_AUTHORIZATIONS_120X2","PRIVATE_MATRIX",
                         "FOUR_STAGES","WIRE_ATTRIBUTION","RETRY_FAILURE_COVERAGE","CONCURRENCY_LIMIT",
                         "FIRST_MILVUS_COUNTER","ROUTE_CANDIDATES","EARLY_PROBE_ACCOUNTING"],
                requests=rounds, observed=totals(rounds), diagnostics=diagnostics,
                model=dict(prior=len(prior),current=len(calls),reserved=6,earlyUncorrelatedAttempts=2,
                           earlyIncomplete=True,accountedWithReserve=len(prior)+len(calls)+6,cap=60))


def deployment(root):
    def load(name):
        return json.loads((root/(name+".json")).read_bytes())
    original, metered, closed = (load(k) for k in ("inputs","verified","restored"))
    require(original["jars"] == F["files"](root/"bin") and original["assets"] == F["files"](root/"assets")
            and original["seal"] == N["SEAL"] and original["deadline"] == F["DEADLINE"], "ASSETS")
    require(original["revision"] == metered["revision"] == closed["revision"]
            and metered["qwen"] == closed["qwen"] and closed["qwen"]["seal"] == N["SEAL"]
            and metered["matrix"] == closed["matrix"] and metered["config"] == closed["config"]
            and all(v["equal"] for v in closed["config"].values()), "RESTORE")
    before, done = load("before")["services"], load("completed")
    # 三个已退出的初始化容器仍属于项目，必须保留原身份，但不应当作常驻实例。
    init = {"config-init","volume-init","rocketmq-store-init"}
    require(before.keys() == done["before"].keys() and before.keys() - init == closed["times"].keys() == metered["times"].keys()
            and len(before) == 21 and all(before[k]["status"] == "exited" for k in init)
            and done["target"] and (root/"restored/STOP").is_file()
            and (root/"restored/calls.log").read_text().splitlines()[0].endswith(" READY "+N["SEAL"])
            and len((root/"restored/calls.log").read_text().splitlines()) == 1, "SEALED")
    for key in before:
        if key not in APPS:
            require(before[key] == done["before"][key] and (key in init or before[key]["started"] == closed["times"][key]), "INFRA")
            continue
        old, new = metered["apps"][key], closed["apps"][key]
        require(old["id"] == done["before"][key]["id"] != new["id"] and old["healthy"] and new["healthy"]
                and old["image"] == new["image"] == original["image"] and old["jar"] == new["jar"], "DEPLOYMENT")
    logs = {}
    for op in ("build","deploy","verify","scenario","restore","restored"):
        path, = LOGS.glob(f"{root.name}-{op}-*.log")
        data = path.read_bytes()
        require(data.decode("utf-16" if data.startswith(b"\xff\xfe") else "utf8").strip().endswith("exit=0"), "EXIT")
        logs[path.name] = h(data)
    return dict(candidate=original["revision"], image=original["image"], seal=N["SEAL"], meter=original["jars"],
                launcher=original["assets"]["live.jar"], source=original["source"], compose=original["compose"],
                business={k:v["jar"] for k,v in closed["apps"].items()}, config={k:v["online"] for k,v in closed["config"].items()},
                receipts={k:F["digest"](root/k) for k in ("completed.json","restored.json","restored/calls.log")},
                commandLogs=logs)


def public_report(root, result):
    rows = result["requests"]
    report = {k:v for k,v in result.items() if k not in ("requests","diagnostics")}
    report["deployment"] = deployment(root)
    report["earlyEvidence"] = {"run01Inputs":F["digest"](F["BASE"]/"run01/inputs.json"),
                                "run01Log":F["digest"](F["BASE"]/"run01/qwen/calls.log"),
                                "run02":fingerprints(F["BASE"]/"run02"),
                                "window":F["digest"](F["BASE"]/"window.json"),
                                "continuation":F["digest"](F["BASE"]/"continuation.json")}
    report["detailsSha256"] = h(json.dumps(result,sort_keys=True,indent=2).encode()+b"\n")
    report["requests"] = len(rows)
    report["total"] = {k:sum(r[k] for r in rows) for k in ("sqlCount","sqlNs","rpcBytes","rpcNs","bodyBytes",
        "dispatch","dispatchNs","ledger","es","milvus","rerankCandidates","returned","appRetries","sdkRetries")}
    report["routeCounts"] = dict(sum((Counter(r["rpcRoutes"]) for r in rows), Counter()))
    report["routeLatencyNs"] = {route:stats([p["elapsedNs"] for r in rows for p in r["rpc"]
            if p["caller"]+"->"+p["provider"] == route]) for route in report["routeCounts"]}
    report["rpcFrames"] = {k:sum(p[k] for r in rows for p in r["rpc"]) for k in ("sent","received")}
    report["sql"] = {s:{k:sum(r["sql"][s][k] for r in rows) for k in rows[0]["sql"][s] if k != "peak"} for s in APPS}
    report["socketSample"] = {s:{k:sum(r["socket"][s][k] for r in rows) for k in ("RX","TX")}
                              for s in rows[0]["socket"]}
    report["threadPeaks"] = {s:max(r["threads"][s]["peak"] for r in rows) for s in APPS}
    report["attempts"] = {s:{k:sum(r["retry"][s][k] for r in rows) for k in rows[0]["retry"][s]}
                          for s in rows[0]["retry"]}
    report["minRemainingNs"] = min(r["minRemainingNs"] for r in rows)
    report["stages"] = {}
    for name in ("KEYWORD","VECTOR","LEDGER","RERANK"):
        group = [v for r in rows for v in r["workers"]["stages"] if v["name"] == name]
        report["stages"][name] = dict(count=len(group), attempts=sum(v["attempts"] for v in group),
                elapsedNs=stats([v["elapsedNs"] for v in group]), queueNs=stats([v["queueNs"] for v in group]))
    report["clients"] = {op: stats([r["elapsedNs"][op] for r in rows])
                         for op in ("ES_SEARCH","MV_SEARCH","MV_CALL","DOMAIN")}
    report["sqlPerRequest"] = {s:{k:stats([r["sql"][s][k] for r in rows])
                                  for k in ("sql","elapsedNs","leaseNs","mysqlCommands")}
                              for s in APPS if report["sql"][s]["sql"]}
    report["modelBodies"] = {}
    for kind in ("QUERY","RANK"):
        group = [v for r in rows for v in r["model"].values() if v["kind"] == kind]
        report["modelBodies"][kind] = dict(count=len(group), elapsedNs=stats([v["ns"] for v in group]),
                sent=sum(v["sent"] for v in group), received=sum(v["received"] for v in group))
    report["sample"] = [dict(id=r["label"],elapsedNs=r["gatewayNs"],sql=r["sqlCount"],rpc=len(r["rpc"]),
            rpcBytes=r["rpcBytes"],activePeak=r["workers"]["activePeak"],queuedPeak=r["workers"]["queuedPeak"],
            milvusCountDelta=r["mvServer"]["count"],models=r["dispatch"],candidates=r["rerankCandidates"],
            returned=r["returned"]) for r in rows]
    return report


def request_table(rows):
    # 仅输出白名单数值列。按轮次与题库序号定位，绝不写入题面、业务标识、端口或凭据。
    out = io.StringIO()
    writer = None
    for row in rows:
        turn, index = map(int, row["label"].split("-"))
        entry = dict(iteration=turn, devIndex=index, gatewayNs=row["gatewayNs"], gatewayBodyBytes=row["httpBodyBytes"],
                     sql=row["sqlCount"], sqlNs=row["sqlNs"], rpc=len(row["rpc"]), rpcNs=row["rpcNs"],
                     rpcSentBytes=sum(v["sent"] for v in row["rpc"]), rpcReceivedBytes=sum(v["received"] for v in row["rpc"]),
                     appRetries=row["appRetries"], sdkRetries=row["sdkRetries"],
                     grpcSubstreams=row["retry"]["grpc"]["streams"],
                     grpcWithPrior=row["retry"]["grpc"]["retriesWithPriorAttempts"],
                     esSearches=row["es"], esNs=row["elapsedNs"]["ES_SEARCH"],
                     milvusSearches=row["milvus"], milvusClientNs=row["elapsedNs"]["MV_CALL"],
                     milvusServerDelta=row["mvServer"]["count"], modelCalls=row["dispatch"],
                     rerankCandidates=row["rerankCandidates"], returned=row["returned"],
                     queueNs=sum(v["queueNs"] for v in row["workers"]["stages"]),
                     queuedPeak=row["workers"]["queuedPeak"], activePeak=row["workers"]["activePeak"],
                     ragThreadsPeak=row["threads"]["rag-service"]["peak"], minRemainingNs=row["minRemainingNs"])
        for s, prefix in (("auth-service","auth"), ("listing-master-service","listing"), ("rag-service","ledger")):
            entry[prefix+"Sql"] = row["sql"][s]["sql"]
            entry[prefix+"LeaseNs"] = row["sql"][s]["leaseNs"]
        for layer in ("dubbo","http","milvus","spring"):
            entry[layer+"Attempts"] = row["retry"][layer]["attempts"]
            entry[layer+"Retries"] = row["retry"][layer]["retries"]
        for name in ("mysql","es","milvus","model","redis"):
            entry[name+"SocketRx"] = row["socket"][name]["RX"]
            entry[name+"SocketTx"] = row["socket"][name]["TX"]
        for kind in ("QUERY","RANK"):
            calls = [v for v in row["model"].values() if v["kind"] == kind]
            for metric in ("ns","sent","received"):
                entry[kind+"_"+metric] = sum(v[metric] for v in calls) if calls else None
        require(all(v is None or type(v) is int and v >= 0 for v in entry.values()), "TABLE")
        if writer is None:
            writer = csv.DictWriter(out, list(entry), lineterminator="\n")
            writer.writeheader()
        writer.writerow(entry)
    return out.getvalue()


def runtime(root):
    closed = json.loads((root/"restored.json").read_bytes())
    require(C["starts"]() == closed["times"] and N["audit"](P["target"]()[0]) == closed["qwen"], "RUNTIME")
    ids = N["docker"]("ps","-q","--filter","label=com.docker.compose.project="+C["PROJECT"]).decode().split()
    services = json.loads(N["docker"]("inspect", *ids))
    require(len(services) == 18 and all(v["State"]["Health"]["Status"] == "healthy"
            and not v["State"]["OOMKilled"] for v in services), "HEALTH")
    for v in services:
        name = v["Config"]["Labels"]["com.docker.compose.service"]
        if name in APPS:
            require(v["Id"] == closed["apps"][name]["id"] and v["Image"] == closed["apps"][name]["image"]
                    and not any("-javaagent:" in x for x in v["Config"]["Env"])
                    and not any(m["Destination"].startswith("/run/r01-") for m in v["Mounts"]), "CHANGED")
    require(C["starts"]() == closed["times"], "CHANGED")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("run", choices=("run06",))
    parser.add_argument("--runtime", action="store_true")
    parser.add_argument("--details", action="store_true")
    args = parser.parse_args()
    try:
        root = F["scope"](args.run)
        result = evidence(root)
        report = public_report(root,result)
        require(json.loads(REFERENCE.read_bytes()) == report, "DRIFT")
        require(TABLE.read_text(encoding="utf-8") == request_table(result["requests"]), "TABLE_DRIFT")
        if args.runtime:
            runtime(root)
        print(json.dumps(result if args.details else report, sort_keys=True, indent=2))
    except (ValueError, OSError, TypeError, KeyError, IndexError) as exc:
        print("EVIDENCE_ERROR", type(exc).__name__, file=sys.stderr)
        sys.exit(1)
    sys.exit(2)
