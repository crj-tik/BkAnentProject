"""只读重算 r01 传输、故障和两请求窗口。退出 2 表示证据有效但预算未获核定。"""
import argparse
from collections import Counter, defaultdict
import csv
import io
from itertools import combinations, groupby
import json
from pathlib import Path
import runpy
import sys
import uuid

T = runpy.run_path(str(Path(__file__).with_name("r01_transport.py")))
A, F, N, C, D, P, L, APPS, require, h, read, digest = (T[k] for k in
    ("A","F","N","C","D","P","L","APPS","require","h","read","digest"))
ROOT = T["BASE"]/"run01"
REFERENCE = F["ROOT"]/"docs/rag-t05-transport-evidence.json"
TABLE = F["ROOT"]/"docs/rag-t05-transport-requests.csv"
LOG = F["ROOT"]/"runtime-logs/sessions/2026-12-31/transport"
PORTS = {443:"model",3306:"mysql",6380:"redis",9200:"es",19530:"milvus",
         20881:"dubbo",20884:"dubbo",20891:"dubbo",20898:"dubbo"}


def tcp_sample(lines, app):
    rows = {}
    for line in lines:
        cookie, local, remote, *data = map(int,line.split())
        require(cookie > 0 and 0 < local < 65536 and remote in PORTS and len(data) == 6
                and min(data) >= 0 and (app,cookie) not in rows, "CONNECTION")
        rows[app,cookie] = (local,remote,data)
    return rows


def diff(before, after):
    # 仅对同一进程和同一内核连接作差，关闭、重连、重置分别保留。
    rows = []
    for key,(local,remote,end) in after.items():
        require(key not in before or before[key][:2] == (local,remote), "PORT_CHANGED")
        values = [A["delta"](a,b) for a,b in zip(before[key][2] if key in before else [0]*6,end,strict=True)]
        if not any(values):
            continue
        sent,received,retrans,segments,outgoing,incoming = values
        rows.append(dict(service=key[0],cookie=key[1],created=key not in before,
                         local=local,remote=remote,tx=sent,rx=received,retrans=retrans,
                         retransSegments=segments,outSegments=outgoing,inSegments=incoming))
    return rows, len(before.keys()-after.keys())


def db_match(rows, sent, received):
    # 业务线程的两向 JFR 总量必须唯一对应到一组连接。若有歧义就不分配。
    if not sent and not received:
        return []
    require(len(rows) <= 16, "POOL")
    found = [group for n in range(1,len(rows)+1) for group in combinations(rows,n)
             if sum(r["tx"] for r in group)==sent and sum(r["rx"] for r in group)==received]
    return list(found[0]) if len(found) == 1 else None


def transport(root, ident, events, sql):
    def side(s):
        result = {}
        for app in APPS:
            p = root/"events"/f"{app}.{ident}.{s}"
            result.update(tcp_sample(p.read_text().splitlines(),app))
        return result
    rows, closed = diff(side("before"),side("after"))
    matched, other, unknown = [], [], []
    for app,s in sql.items():
        sockets = [v for v in rows if v["service"] == app and v["remote"] == 3306]
        picked = db_match(sockets,s["socketTx"],s["socketRx"])
        if picked is None:
            unknown.append(app)
        else:
            matched.extend(picked)
            other.extend(v for v in sockets if v not in picked)
    by_type = {key:[v for v in rows if PORTS[v["remote"]] == key] for key in set(PORTS.values())}
    by_type.update(sql=matched,otherSql=other)
    amounts = {k:{key:sum(v[key] for v in group) for key in ("tx","rx","retrans","retransSegments")}
               for k,group in by_type.items()}
    jfr = A["network"](events)
    offsets = {key:{k:amounts[key][k]-v[k.upper()] for k in ("tx","rx")} for key,v in jfr.items()}
    # 独立复核每条 Dubbo 连接对应的请求和响应完整帧，不能拿总数相等替代。
    clients = {(v["service"],(v["remote"] << 16) | v["local"]):v for v in by_type["dubbo"]}
    require(len(clients) == len(by_type["dubbo"]), "AMBIGUOUS_PORT")
    expected = defaultdict(lambda:[0,0])
    calls = {(e.value,e.key):e.service for e in events if e.op=="REQUEST"}
    for e in events:
        if e.op in ("REQUEST_IN","RESPONSE_IN"):
            caller = calls[e.value,e.key]
            expected[caller,e.value][int(e.op=="RESPONSE_IN")] += e.flag
    unmatched = 0
    transient = 0
    for k in expected.keys() | clients.keys():
        actual = clients.get(k,{"tx":0,"rx":0})
        unmatched += sum(abs(a-b) for a,b in zip(expected[k],(actual["tx"],actual["rx"])))
        if k not in clients:
            # 窗口内新建又关闭的连接没有内核终值，单独复核双方读写，不能据此填重传次数。
            caller,ports = k
            provider, = {e.service for e in events if e.op=="REQUEST_IN" and e.value==ports}
            for service,port,ops in ((caller,ports >> 16,("TX","RX")), (provider,ports & 65535,("RX","TX"))):
                sizes = Counter((e.op,e.value) for e in events if e.service==service and e.key==port)
                require(all(sizes[op,n] == 1 for op,n in zip(ops,expected[k])), "TRANSIENT")
            transient += sum(expected[k])
    return dict(connections=rows,closed=closed,totals=amounts,jfrDelta=offsets,
                unmatchedDubboBytes=unmatched,transientJfrBytes=transient,unboundDb=unknown)


def owner(events, ident):
    # 使用原签名请求号关联服务端 RPC，不依赖并发时的返回顺序。
    value = uuid.UUID(ident).int
    tag, = [e for e in events if e.op=="RAG_ID" and ((e.value << 64 | (e.key % (1<<64))) % (1<<128)) == value]
    parent = min((e for e in events if e.op=="RAG_RPC" and e.thread == tag.thread and e.at >= tag.at),
                 key=lambda e:e.at)
    keys = {(e.op[7:],e.value) for e in events if e.op.startswith("QUEUED_") and parent.holds(e)}
    work = [e for e in events if e.op.startswith("WORK_") and (e.op[5:],e.value) in keys]
    require(len(work) == len(keys) and work,"TASK_PAIR")
    return parent,work


def model_stream(events, dispatch):
    # 已建立的单连接上发送器串行运行。只按同一时钟内的先后顺序配对，拒绝交错、乱序及错线程。
    records = sorted((e for e in events if e.key == 443 and e.op in ("TX","RX")), key=lambda e:e.at)
    groups = [(op,thread,sum(e.value for e in data)) for (op,thread),data
              in groupby(records,key=lambda e:(e.op,e.thread))]
    require(len(groups) == 2*len(dispatch), "TLS_SEQUENCE")
    result = {}
    for i,guard in enumerate(dispatch):
        out,back = groups[2*i:2*i+2]
        require(out[:2] == ("TX",guard.thread) and back[:2] == ("RX",guard.thread)
                and guard.service == "rag-service" and min(out[2],back[2])>0,"TLS_THREAD")
        result[guard] = (out[2],back[2])
    return result


def request_rows(events, calls, traces, indices):
    dispatch = sorted((e for e in events if e.op=="GUARDED_HTTP"),key=lambda e:e.at)
    # 发送器同步预扣，日志和实际 HTTP 执行端必须逐次一一对应。
    ordered = list(zip(dispatch,calls.values(),strict=True))
    tls = model_stream(events,dispatch)
    ledger_threads = set()
    results = []
    for trace,index in zip(traces,indices,strict=True):
        response = trace["retrieval"]
        parent,work = owner(events,response["requestId"])
        def owned(e):
            return any(w.holds(e) for w in work)
        es, = [e.value for e in events if e.op=="ES_SEARCH_RESULT" and owned(e)]
        mv, = [e.value for e in events if e.op=="MV_SEARCH_RESULT" and owned(e)]
        sql = [e for e in events if e.op=="SQL" and owned(e)]
        ledger = [e for e in events if e.op=="LEDGER" and owned(e)]
        require(len(ledger) == len(sql) and all(sum(v.holds(e) for e in sql)==1 for v in ledger), "LEDGER")
        threads = {e.thread for e in events if e.op=="MYSQL_CMD" and owned(e)}
        require(not (threads & ledger_threads),"SHARED_DB_THREAD")
        ledger_threads.update(threads)
        io_rows = [v for v in events if v.service=="rag-service" and v.key==3306 and v.thread in threads]
        models = [v for e,v in ordered if owned(e)]
        exchanges = [tls[e] for e,v in ordered if owned(e)]
        require([v["kind"] for v in models] == (["QUERY","RANK"] if trace["matches"] else ["QUERY"]), "MODEL")
        require(not parent.flag and not response["degraded"] and not response["failedStages"]
                and response["effectiveMode"] == "HYBRID_RERANK", "DEGRADED")
        results.append(dict(devIndex=index, gatewayNs=trace["elapsedNs"],ragNs=parent.ns,
                            ledgerTx=sum(e.value for e in io_rows if e.op=="TX"),
                            ledgerRx=sum(e.value for e in io_rows if e.op=="RX"),
                            queryTlsTx=exchanges[0][0],queryTlsRx=exchanges[0][1],
                            rankTlsTx=exchanges[1][0] if len(exchanges)>1 else None,
                            rankTlsRx=exchanges[1][1] if len(exchanges)>1 else None,
                            esHits=es,milvusHits=mv,ledgerSql=len(sql),modelCalls=len(models),
                            queryNs=models[0]["ns"],rankNs=models[1]["ns"] if len(models)>1 else None,
                            rankCandidates=sum(m["candidates"] or 0 for m in models if m["kind"]=="RANK"),
                            modelSent=sum(v["sent"] for v in models),modelReceived=sum(v["received"] for v in models),
                            returned=len(trace["matches"]),remainingNs=min(w.value-w.end for w in work)))
    require(sum(q["modelCalls"] for q in results) == len(calls)
            and sum(q["ledgerSql"] for q in results) == sum(e.op=="LEDGER" for e in events), "OWNERSHIP")
    return results


def fault_check(label, stamp, events, answer):
    attempts,failed,expected = {"FIRST":(2,1,"OK"), "ALWAYS":(2,2,"DEPENDENCY_UNAVAILABLE"),
                                "TIMEOUT":(1,1,"TIMEOUT")}[label]
    parent, work = owner(events,stamp["id"])
    stage, = [e for e in work if e.op=="WORK_KEYWORD"]
    require(sum(e.op=="FAULT_"+label and stage.holds(e) for e in events)==failed
            and sum(e.op=="APP_ATTEMPT" and stage.holds(e) for e in events)==attempts
            and sum(e.op=="ES_SEARCH" and stage.holds(e) and e.flag==1 for e in events)==failed, "FAULT")
    require(sum(e.op=="CANCELLED" for e in events) == int(label=="TIMEOUT"),"CANCEL")
    if label == "FIRST":
        require(not parent.flag and answer == "OK "+stamp["id"]+" 80 80", "RECOVERY")
    else:
        require(parent.flag and answer == "FAIL RagException "+expected
                and not any(e.op in ("DOMAIN","LEDGER","GUARDED_HTTP") for e in events), "EXIT")
    return dict(status=expected,attempts=attempts,failed=failed,rpcNs=parent.ns,
                cancel=label=="TIMEOUT",completionAfterDeadlineNs=max(0,stage.end-stage.value))


def inspect(root,label,indices,calls):
    stamp,events = A["read"](root,label)
    log = read(root/f"trace-{label}.json")
    require(log["formal"] is False and calls == N["correlate"](log["dispatch"],{}), "CORRELATION")
    c = Counter(e.op for e in events)
    require(c["GUARDED_HTTP"] == c["HTTP_ATTEMPT"] == len(calls), "MODEL_HTTP")
    rpc,work = A["pair_rpc"](events), A["stages"](events)
    sql, retry = A["sql"](events), A["retries"](events)
    wire = transport(root,stamp["id"],events,sql)
    require(not wire["closed"] and wire["unmatchedDubboBytes"] == wire["transientJfrBytes"], "COVERAGE")
    require(all(not any(wire["jfrDelta"][k].values()) for k in ("model","es","milvus","redis")), "SOCKET")
    if label != "baseline":
        require(not wire["unboundDb"] and not wire["unmatchedDubboBytes"],"TRANSPORT")
    # 预热窗口另有一条没有外层集群调用的短连接和两次非搜索 ES 派发。
    # 它们单独保留，不能当成业务重试，也不能让正常窗口继承这项例外。
    require(all(retry[k]["outside"] == int(label=="baseline" and k=="dubbo")
                for k in ("dubbo","milvus","spring","http")), "OUTSIDE")
    server = {key:{k:A["delta"](log["before"][key][k],v) for k,v in log["after"][key].items()}
              for key in ("es","mv")}
    require(retry["es"]["outer"] == retry["es"]["nested"] == c["ES_SEARCH"]+(2 if label=="baseline" else 0)
            and server["es"]["query_total"] == c["ES_SEARCH"] == c["ES_SEARCH_RESULT"], "ES")
    if label=="baseline":
        require(wire["transientJfrBytes"] == 1934 and wire["unboundDb"]==["listing-master-service"], "WARMUP")
    require(c["GRPC_CALL"] == c["MV_ATTEMPT"] == c["GRPC_STREAM"]
            and not retry["grpc"]["retriesWithPriorAttempts"], "STREAM")
    def peak(names):
        return A["peak"]([(v.at,v.end) for v in events if v.op in names])
    result = dict(label=label,wire=wire,stages=work,sdk=retry,sql=sql,server=server,rpcCount=len(rpc),
                  rpcBytes=sum(v["sent"]+v["received"] for v in rpc),sqlCount=sum(v["sql"] for v in sql.values()),
                  appRetries=sum(v["retries"] for v in work["stages"]),
                  sdkRetries=sum(retry[k]["retries"] for k in ("dubbo","milvus","spring","http")),
                  rpcPeak=peak({"RAG_RPC"}),agentPeak=peak({"AGENT_QUERY","AGENT_FILTERED"}),
                  modelPeak=peak({"HTTP_ATTEMPT"}),queries=[])
    if label == "probe" or label in T["CASES"]:
        require(all(v["kind"].startswith("PROBE_") for v in calls.values()),"PROBES")
        require(len(calls)=={"probe":4,"baseline":2}.get(label,0), "REFRESH")
        if label in ("FIRST","ALWAYS","TIMEOUT"):
            result["case"] = fault_check(label,stamp,events,log["value"])
        elif label != "probe":
            require(log["value"].startswith("OK ") and log["value"].endswith(" 80 80")
                    and c["DOMAIN"] == c["ES_SEARCH"] == 1, "HEALTHY")
        return result
    size = len(indices)
    require(size == c["RAG_RPC"] == c["RAG_ID"] == c["DOMAIN"] == c["MV_SEARCH_RESULT"] == c["MV_CALL"]
            == c["MV_SEARCH"] == c["ES_SEARCH"] == c["AGENT_QUERY"]+c["AGENT_FILTERED"], "FLOW")
    require(len(rpc)==c["RPC_PROVIDER"]==c["RPC_ATTEMPT"]==12*size and not any(v["failures"] for v in sql.values()),
            "PHYSICAL")
    result["overlapNs"] = overlap(events,"RAG_RPC")
    require(result["rpcPeak"] == result["agentPeak"] == size and result["modelPeak"] == 1
            and (size == 1 or result["overlapNs"]>0),"OVERLAP")
    require(server["mv"]["count"] == (None if label=="cold" else size)
            and server["mv"]["nq"] == size,"MV")
    result["queries"] = request_rows(events,calls,log["value"],indices)
    require(sum(v["remote"]==443 for v in wire["connections"])==1, "SHARED_TLS")
    for side in ("Tx","Rx"):
        require(sum(q["ledger"+side] for q in result["queries"])==sql["rag-service"]["socket"+side]
                and sum(q["queryTls"+side]+(q["rankTls"+side] or 0) for q in result["queries"])
                ==wire["totals"]["model"][side.lower()], "SPLIT")
    require(all(q["remainingNs"]>0 for q in result["queries"]),"DEADLINE")
    return result


def deployment(root):
    fixed = read(root/"inputs.json")
    deployed, closed = (read(root/(k+".json")) for k in ("verified","restored"))
    old = read(T["OLD"]/"restored.json")
    require(fixed["assets"] == F["files"](root/"assets") and fixed["jars"] == F["files"](root/"bin")
            and fixed["deadline"] == T["DEADLINE"] and fixed["seal"] == N["SEAL"], "BUILD")
    require(deployed["revision"]==closed["revision"]==fixed["revision"]==old["revision"] and
            all(deployed[k]==closed[k]==old[k] for k in ("qwen","config","matrix")), "CONFIG")
    for app in APPS:
        a,b = deployed["apps"][app], closed["apps"][app]
        require(a["id"] != b["id"] and a["jar"] == b["jar"] == old["apps"][app]["jar"]
                and a["image"] == b["image"] == fixed["image"] and a["healthy"] and b["healthy"],"VERSION")
    before,done = read(root/"before.json")["services"],read(root/"completed.json")
    require(len(closed["times"])==len(deployed["times"])==18 and before.keys()==done["before"].keys()
            and all(before[k]==v for k,v in done["before"].items() if k not in APPS)
            and done["raw"] == F["files"](root/"events"), "EVENT_DRIFT")
    require((root/"restored/STOP").exists()
            and [s.split(" ",1)[1] for s in (root/"restored/calls.log").read_text().splitlines()]==["READY "+N["SEAL"]],
            "NOT_CLOSED")
    hashes = {}
    for command in ("build","deploy","verify","arm","scenario","restore","restored"):
        file, = LOG.glob(root.name+"-"+command+"-*.log")
        raw = file.read_bytes()
        require(raw.decode("utf-16" if raw.startswith(b"\xff\xfe") else "utf-8").strip().endswith("exit=0"), "EXIT")
        hashes[file.name] = h(raw)
    return dict(revision=fixed["revision"],image=fixed["image"],seal=N["SEAL"],source=fixed["source"],
                jars=fixed["jars"],compose=fixed["compose"],launcher=fixed["assets"]["live.jar"],
                services={app:v["jar"] for app,v in closed["apps"].items()},logs=hashes,
                evidence=h(json.dumps(F["files"](root),sort_keys=True).encode()), manifests={k:digest(root/k) for k in (
                    "qwen/calls.log",
                    "completed.json","restored.json","restored/calls.log","../opened.json","../cold/agent-boot.json")})


def evidence(root):
    meta = deployment(root)
    info = read(T["BASE"]/"opened.json")
    require(info["cap"]==T["CAP"] and info["deadline"]==T["DEADLINE"] and info["parallel"]==2 and
            info["run"] == root.name and 0 < info["deadline"]*10**9-info["opened"] <= 7200*10**9, "LIMIT")
    require(read(root/"assets/prior.json")==T["history"](),"PRIOR")
    calls,times = A["window"](root)
    require(4 <= len(calls) <= info["cap"] and list(map(int,calls))==[1,2,3,4,*range(1257,1253+len(calls))]
            and info["opened"]<=min(times.values()) and max(times.values())<info["deadline"]*10**9, "CAP")
    questions = read(D["EVAL"]/"dev/queries.json")
    truth = L["fixtures"](P["BASE"]/"verified")
    result, covered, ids = [], [], set()
    last = 0
    for label in ("probe",*T["CASES"],*dict(T["GROUPS"])):
        stamp = read(root/f"scope-{label}.json")
        require(stamp["start"]>last and stamp["id"] not in ids, "DUPLICATE")
        ids.add(stamp["id"])
        last = stamp["end"]
        here = {k:calls[k] for k,v in times.items() if stamp["start"]<=v<=last}
        covered.extend(here)
        indices = dict(T["GROUPS"]).get(label)
        if indices:
            for trace,i in zip(read(root/f"trace-{label}.json")["value"],indices,strict=True):
                D["truth"](trace,questions[i]["request"],truth)
                old = read(T["OLD"]/f"trace-0-{i:02}.json")["trace"]
                require(trace["retrieval"]["requestId"] not in ids and old["retrieval"]["candidates"] ==
                        trace["retrieval"]["candidates"] and old["matches"]==trace["matches"]
                        and old["context"]==trace["context"],"DRIFT")
                ids.add(trace["retrieval"]["requestId"])
        result.append(inspect(root,label,indices,here))
    require(covered==list(calls),"COVERAGE")
    return dict(deployment=meta,attempts=len(calls),rows=result)


def overlap(events, name):
    spans = [e for e in events if e.op == name]
    if len(spans) != 2:
        return None
    return max(0,min(e.end for e in spans)-max(e.at for e in spans))


def reduce_group(group):
    requests = [q for row in group for q in row["queries"]]
    return dict(windows=len(group), requests=len(requests),
        gatewayNs=A["stats"]([q["gatewayNs"] for q in requests]),ragNs=A["stats"]([q["ragNs"] for q in requests]),
        sqlByService={app:sum(r["sql"][app]["sql"] for r in group) for app in APPS},
        sdk={name:{key:sum(r["sdk"][name][key] for r in group) for key in group[0]["sdk"][name]}
             for name in group[0]["sdk"]},
        totals={k:sum(r[k] for r in group) for k in ("appRetries","sdkRetries","rpcCount","rpcBytes","sqlCount")},
        counts={k:sum(q[k] or 0 for q in requests) for k in ("esHits","milvusHits","ledgerSql","modelCalls",
                 "rankCandidates","modelSent","modelReceived","returned","queryTlsTx","queryTlsRx","rankTlsTx",
                 "rankTlsRx","ledgerTx","ledgerRx")},
        peak={k:max(r[k] for r in group) for k in ("rpcPeak","agentPeak","modelPeak")},
        workerPeak=max(r["stages"]["activePeak"] for r in group),queuedPeak=max(r["stages"]["queuedPeak"] for r in group),
        queueNs=A["stats"]([t["queueNs"] for r in group for t in r["stages"]["stages"]]),
        sockets={name:{k:sum(r["wire"]["totals"][name][k] for r in group)
                       for k in ("tx","rx","retrans","retransSegments")}
                 for name in ("sql","otherSql","es","milvus","model","redis","dubbo")})


def table(results):
    # 双请求共享网络窗口的列不做均分，整体值另入回执。此表不含请求号、模型标识或连接信息。
    buf = io.StringIO()
    writer = None
    for row in results["rows"]:
        for q in row["queries"]:
            single = len(row["queries"]) == 1
            entry = dict(window=row["label"], **q)
            for key in ("rpcCount","rpcBytes","sqlCount","appRetries","sdkRetries"):
                entry[key] = row[key] if single else None
            for key in ("sql","es","milvus","model","redis","dubbo"):
                for metric in ("tx","rx","retrans","retransSegments"):
                    entry[key+"_"+metric] = row["wire"]["totals"][key][metric] if single else None
            if writer is None:
                writer = csv.DictWriter(buf,list(entry),lineterminator="\n")
                writer.writeheader()
            writer.writerow(entry)
    return buf.getvalue()


def encode(item):
    return (json.dumps(item,indent=2,sort_keys=True)+"\n").encode()


def report(result):
    rows = result["rows"]
    groups = {r["label"]:r for r in rows}
    serial = [r for r in rows if r["label"].startswith("s")]
    paired = [r for r in rows if len(r["queries"])==2]
    hybrid = [r for r in rows if r["queries"]]
    require(len(serial)==11 and len(paired)==2 and len(hybrid)==15, "GROUPS")
    baseline = groups["baseline"]["wire"]
    samples = [r for r in hybrid if len(r["queries"])==1]
    # 峰值只取完整单请求窗口，双请求共用的连接不归给某一道题。
    maxima = {key:max(r[key] for r in samples) for key in ("sqlCount","rpcCount","rpcBytes","sdkRetries","appRetries")}
    for key in ("esHits","milvusHits","modelCalls","rankCandidates","gatewayNs","ledgerSql"):
        maxima[key] = max(r["queries"][0][key] for r in samples)
    maxima["observedSocketBytes"] = max(sum(r["wire"]["totals"][k][d] for d in ("tx","rx")
            for k in ("sql","dubbo","milvus","es","model","redis")) for r in samples)
    return dict(status="BLOCKED",r04="PARTIAL",review="REVIEW_REQUIRED",budgetFrozen=False,formalRounds=0,release=False,
        missing=["CANDIDATE_REVIEW","R04_READY","BOTH_AUTHORIZATIONS","PRIVATE_MATRIX","FOUR_STAGES",
                 "SHARED_STREAM_BYTES","BIDIRECTIONAL_RETRANSMISSIONS","COLD_COUNTER","COVERAGE_AND_CAPACITY"],
        detailSha256=h(encode(result)),tableSha256=h(table(result).encode()),deployment=result["deployment"],
        sends=result["attempts"],cap=T["CAP"],closed=True,singleWindowMaxima=maxima,
        warmup=dict(transientJfrBytes=baseline["transientJfrBytes"],unboundDb=baseline["unboundDb"],
                    unclustered=groups["baseline"]["sdk"]["dubbo"]["outside"]),
        faults={r["label"]:dict(**r["case"],sdkRetries=r["sdkRetries"],appRetries=r["appRetries"],
                es=r["wire"]["totals"]["es"],esSearches=r["server"]["es"]["query_total"]) for r in rows if "case" in r},
        coldMilvusDelta=groups["cold"]["server"]["mv"]["count"],
        pairedWindows={r["label"]:dict(overlapNs=r["overlapNs"],sql=r["sqlCount"],rpc=r["rpcCount"],
            measuredBytes={k:v["tx"]+v["rx"] for k,v in r["wire"]["totals"].items() if k!="mysql"}) for r in paired},
        serial=reduce_group(serial),paired=reduce_group(paired),hybrid=reduce_group(hybrid))


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--runtime",action="store_true")
    parser.add_argument("--details",action="store_true")
    args = parser.parse_args()
    try:
        result = evidence(ROOT)
        public = report(result)
        require(read(REFERENCE)==public and TABLE.read_text(encoding="utf-8")==table(result),"REFERENCE")
        if args.runtime:
            A["runtime"](ROOT)
        print(json.dumps(result if args.details else public,sort_keys=True,indent=2))
    except (ValueError,KeyError,TypeError,IndexError,OSError) as failure:
        print("EVIDENCE_ERROR",type(failure).__name__,file=sys.stderr)
        sys.exit(1)
    sys.exit(2)
