"""从 r01 内网通过真实 Agent 接口核对开发组。只允许已验证的千问候选和封存题面。"""
import argparse
import http.client
import math
from decimal import Decimal
import json
from pathlib import Path
import re
import runpy
import time
import uuid

C = runpy.run_path(str(Path(__file__).with_name("r01_compose.py")))
P, L, R, RUN, LOG = (C[k] for k in ("P", "LIVE", "R", "RUN", "LOG"))
docker, require, digest = (P[k] for k in ("docker", "require", "fingerprint"))
EVAL = P["BASE"] / "verified/evaluation"
TARGET = "rag_qwen37_b64_2560_v1_98e10b8bf48b47c55e569658cb391787e7572a8f1a1a74ac65bea82504bb5ab8"
SPACE = "listing.knowledge"


def action(name, data=b""):
    require(name in ("PROBE", "LOAD", "SEARCH", "CLOSE") and not data, "ACTION")
    row, = json.loads(docker("inspect", C["container"]("rag-service")))
    env = dict(x.split("=", 1) for x in row["Config"]["Env"])
    require(row["Image"] == C["load"]("build.json")["image"] and row["State"]["Health"]["Status"] == "healthy"
            and env["T05_EXTENSION"] == digest((C["ASSETS"] / "live.jar").read_bytes())
            and env["T05_TARGET"] == TARGET and time.time() < C["DEADLINE"], "CONTAINER")
    started = time.monotonic()
    reply = docker("exec", "-i", row["Id"], "java", "-cp", "/run/t05/live.jar", "R01Socket",
                   data=name.encode(), timeout=1600).decode()
    require(re.fullmatch(r"OK [0-9]+|BLOCKED", reply), "CONTROL_REPLY")
    R["record"](RUN / f"action-{name}-{time.time_ns()}.json",
                dict(action=name, result=reply, container=row["Id"], elapsed=time.monotonic()-started))
    require(reply.startswith("OK "), "ACTION_BLOCKED")


def watermark(cid):
    fixtures = L["fixtures"](P["BASE"] / "verified")
    history, routes, fields = fixtures
    rows = []
    require(L["database"](fixtures, rows)["snapshot"] == C["load"]("before.json")["snapshot"], "BUSINESS")
    raw = P["admin"](b"""SELECT space_id,document_id,latest_event_id,latest_revision,latest_hash,tombstone,
        state,keyword_applied_revision,vector_applied_revision,vector_error,listing_binding_sha256,listing_vector_sha256
        FROM bk_rag_t05_qwen.rag_document_state ORDER BY document_id;
        SELECT COUNT(*) FROM bk_rag_t05_qwen.rag_index_event;""")
    records = raw.decode().splitlines()
    require(len(records) == 121 and records.pop() == "140", "LEDGER_SIZE")
    by_id = {r["documentId"]: r for r in routes}
    bindings = set()
    for line in records:
        space, doc, event, version, sha, deleted, state, es, mv, error, binding, vector = line.split("\t")
        last = history[doc][-1]
        route = by_id.pop(doc)
        expected = {"STALE": ("ACCEPTED", "1", "1"), "LAG": ("RETRY_PENDING", "2", "0")}.get(
            route["state"], ("APPLIED", version, version))
        require(space == SPACE and event == last["eventId"] and int(version) == last["revision"]
                and sha == last["contentHash"] and int(deleted) == (last["operation"] == "DELETE")
                and (state, es, mv) == expected and error == ("DEPENDENCY_UNAVAILABLE" if route["state"] == "LAG" else "NULL"),
                "WATERMARK_" + doc)
        if route["state"] == "VISIBLE":
            require(re.fullmatch("[0-9a-f]{64}", vector), "VECTOR_DIGEST")
        bindings.add(binding)
    require(not by_id and len(bindings) == 1 and re.fullmatch("[0-9a-f]{64}", next(iter(bindings))), "BINDING")
    es = json.loads(L["internal"](cid, "elasticsearch:9200/" + TARGET + "/_search?size=121&track_total_hits=true"))
    mv = json.loads(L["internal"](cid, "milvus:19530/v2/vectordb/entities/query", dict(
        collectionName=TARGET, filter="", limit=121, consistencyLevel="Strong", outputFields=["doc_id", "content", "metadata"])))
    require(es["hits"]["total"] == {"relation": "eq", "value": 110}
            and not es["timed_out"] and not es["_shards"]["failed"] and mv["code"] == 0, "PHYSICAL")
    return dict(ledger=digest(raw), es=L["check_store"](history, routes, es["hits"]["hits"], "es"),
                milvus=L["check_store"](history, routes, mv["data"], "milvus"), targets=120, events=140,
                binding=next(iter(bindings)), target=TARGET)


def original(request):
    # 编号只能来自原题唯一的 EQ 条件，不能从答案清单加入。普通题只映射旧入口可表达的参数。
    filters = request["filters"]
    if any(x["field"] == "listingId" for x in filters):
        require(len(filters) == 1 and filters[0]["op"] == "EQ", "FILTER")
        return "query-filtered", request
    result = dict(query=request["query"], topK=request["candidateLimit"],
                  keywordTopK=request["recall"]["keywordCandidates"], vectorTopK=request["recall"]["vectorCandidates"])
    keys = {("layout", "EQ"): "layout", ("area", "GTE"): "minArea", ("area", "LTE"): "maxArea",
            ("totalPrice", "GTE"): "minTotalPrice", ("totalPrice", "LTE"): "maxTotalPrice",
            ("region", "CONTAINS_CI"): "region"}
    for f in filters:
        key = keys[(f["field"], f["op"])]
        require(key not in result, "DUPLICATE_FILTER")
        result[key] = f["value"]["scalar"]
    return "query", result


def ask(cid, request, token):
    endpoint, body = original(request)
    payload = json.dumps(body, ensure_ascii=False, separators=(",", ":")).encode()
    require(re.fullmatch(r"[A-Za-z0-9._~+/=-]{16,16384}", token), "AUTH_FORMAT")
    # 请求头仅经管道输入，不写入命令行、环境或回执。固定目标，无重定向和自动重发。
    start = time.monotonic_ns()
    raw = docker("exec", "-i", cid, "curl", "-q", "--noproxy", "*", "-sS", "--max-time", "40",
                 "-K", "-", "-H", "Content-Type: application/json", "--data-binary", payload.decode(),
                 "-w", "\n%{http_code}", "http://gateway:5010/agent/rag/listings/" + endpoint,
                 data=('header = "Authorization: Bearer ' + token + '"\n').encode(), timeout=45)
    spent = time.monotonic_ns() - start
    data, code = raw.rsplit(b"\n", 1)
    item = json.loads(data)
    trace = dict(question=request["requestId"], endpoint=endpoint, requestBytes=len(payload), responseBytes=len(data),
                 http=int(code), elapsedNs=spent, success=item.get("success") is True, code=item.get("code"))
    if not trace["success"]:
        return trace
    value = item["data"]
    retrieval = value["retrieval"]
    trace.update(matches=value["matches"], retrieval=retrieval, context=digest(value["assembledContext"].encode()))
    return trace


def domain_content(row):
    # 按真源字段重建 ListingKnowledgeDocumentAssembler 的正文。仅出站投影另有描述段，不能回填给用户。
    fields = (("房源标题", "title"), ("地址", "address"), ("户型", "layout"), ("面积", "area"),
              ("总价", "totalPrice"), ("状态", "status"), ("楼层", "floorLevel"), ("装修", "decoration"),
              ("学区", "schoolZone"), ("交通", "traffic"), ("核验状态", "verificationStatus"))
    return "；".join(label + ": " + ("null" if row[key] is None else str(row[key])) for label, key in fields)


def truth(trace, request, fixtures):
    _, routes, fields = fixtures
    by_id = {r["listingId"]: r for r in routes}
    require(trace["http"] == 200 and trace["success"], "BUSINESS_ERROR_" + str(trace["code"])[:55])
    require(trace["question"] == request["requestId"] and trace["endpoint"] == original(request)[0], "REQUEST")
    report = trace["retrieval"]
    require(report["spaceId"] == SPACE and not report["failedStages"] and not report["degraded"]
            and str(uuid.UUID(report["requestId"])) == report["requestId"], "STAGES")
    ids = [item["listingId"] for item in trace["matches"]]
    require(len(ids) == len(set(ids)) <= request["candidateLimit"]
            and [str(i) for i in ids] == [x["sourceId"] for x in report["candidates"]], "ORDER")
    if trace["endpoint"] == "query-filtered":
        require(all(str(i) == request["filters"][0]["value"]["scalar"] for i in ids), "EXACT_ID")
    for match, candidate in zip(trace["matches"], report["candidates"], strict=True):
        lid = match["listingId"]
        row, src = by_id[lid], fields[lid]
        doc = row["documentId"]
        require(row["state"] == "VISIBLE" and row["status"] == "ON_SALE" and row["target"] == candidate["projectionVersion"]
                and doc == candidate["documentId"] and not candidate["metadata"]
                and all(src[k] == match[k] for k in ("title", "address", "layout"))
                and all(Decimal(str(src[k])) == Decimal(str(match[k])) for k in ("totalPrice", "area"))
                and match["content"] == candidate["content"] == domain_content(src), "DOMAIN")
    require(trace["context"] == digest("\n".join(domain_content(fields[i]) for i in ids).encode()), "CONTEXT")


def session_check():
    # 额外正例只从业务夹具选在售记录，不改变题目或读取标准答案。注销仅针对本次新签发的会话。
    cid, _, config = C["prepare"](qwen=True)
    C["gateway"](cid, config)
    fixtures = L["fixtures"](P["BASE"] / "verified")
    before = watermark(cid)
    lid = min(row["listingId"] for row in fixtures[1] if row["state"] == "VISIBLE")
    data = (EVAL / "dev/queries.json").read_bytes()
    require(digest(data) == "312fee720694157b5c63ebe7f9179ad0b691e20a41131fe3172d389e64fc7965", "DATA")
    questions = json.loads(data)
    request = questions[5]["request"]
    request.update(requestId="r01-" + str(uuid.uuid4()), query=questions[0]["request"]["query"])
    request["filters"][0]["value"]["scalar"] = str(lid)
    auth = {}
    try:
        require(L["identity"](auth, login=True)["user"] == "VERIFIED", "LOGIN")
        role = P["admin"](f"SELECT role_code FROM bk_auth.user_account WHERE id={int(auth['actor'])}".encode())
        require(role in (b"BROKER", b"ADMIN"), "ROLE")
        row = ask(cid, request, auth["token"])
        truth(row, request, fixtures)
        require([v["listingId"] for v in row["matches"]] == [lid], "POSITIVE")
        size = (LOG / "calls.log").stat().st_size
        conn = http.client.HTTPConnection("127.0.0.1", 9101, timeout=8)
        try:
            conn.request("POST", "/auth/logout", headers={"Authorization": "Bearer " + auth["token"]})
            result = conn.getresponse()
            require(result.status == 200 and json.loads(result.read(65536))["success"] is True, "LOGOUT")
        finally:
            conn.close()
        denied = ask(cid, request, auth["token"])
        require(not denied["success"] and denied["http"] in (401, 403)
                and (LOG / "calls.log").stat().st_size == size and watermark(cid) == before, "REVOKED")
        R["record"](RUN / f"session-{time.time_ns()}.json",
                    dict(role=role.decode(), positive=row, denied=denied, additionalCalls=0, authorized=False))
    finally:
        auth.clear()


def summary():
    # 物理计数取自原始回执。全局指标含采集开销，不能由一次串行观察冻结上限。
    questions = json.loads((EVAL / "dev/queries.json").read_bytes())
    fixtures = L["fixtures"](P["BASE"] / "verified")
    rows, failures, hashes = {}, [], {}
    for file in sorted(RUN.glob("domain-*.json")):
        data = file.read_bytes()
        hashes[file.name] = digest(data)
        row = json.loads(data)
        i = int(file.name.split("-")[1])
        if not row["trace"]["success"]:
            failures.append(row["trace"]["code"])
            continue
        truth(row["trace"], questions[i]["request"], fixtures)
        require(i not in rows, "MULTIPLE_TRACES")
        rows[i] = row
    require(rows.keys() == {0, 1, 2, *range(5, 120, 6)}, "PILOT_INCOMPLETE")
    calls = {}
    lines = (LOG / "calls.log").read_bytes()
    for line in lines.decode().splitlines():
        stamp, kind, *rest = line.split()
        require(kind not in ("STOP", "BLOCKED"), "MODEL_STOP")
        if kind == "SEND":
            n, op, sha, size, count = rest
            require(int(n) == len(calls)+1, "SEQUENCE")
            calls[n] = dict(at=int(stamp), op=op, request=sha, sent=int(size), candidates=int(count))
        if kind == "REPLY":
            n, status, size, nanos, ref = rest
            require(status == "200" and re.fullmatch("[a-f0-9]{64}", ref) and "ref" not in calls[n], "REPLY")
            calls[n].update(ref=ref, received=int(size), ns=int(nanos))
    model = {}
    for op in sorted({v["op"] for v in calls.values()}):
        group = [v for v in calls.values() if v["op"] == op]
        model[op] = dict(count=len(group), **{k: sum(v[k] for v in group) for k in ("sent","received","ns","candidates")})
    observations = {}
    for i, row in rows.items():
        a, b = row["before"], row["after"]
        numbers = [n for n, v in calls.items() if a["at"] <= v["at"]*1000000 <= b["at"]]
        require([calls[n]["op"] for n in numbers if calls[n]["op"] != "PROBE_VECTOR" and calls[n]["op"] != "PROBE_RANK"]
                == (["QUERY", "RANK"] if i < 3 else ["QUERY"]), "CORRELATION")
        observations[i] = dict(seconds=row["trace"]["elapsedNs"]/1e9, result=len(row["trace"]["matches"]),
            modelNumbers=numbers, es=b["es"]["query_total"]-a["es"]["query_total"],
            esMs=b["es"]["query_time_in_millis"]-a["es"]["query_time_in_millis"],
            nq=b["milvusNq"]-a["milvusNq"], selects=b["mysqlGlobal"]["Com_select"]-a["mysqlGlobal"]["Com_select"],
            threads=max(v["threads"] for v in b["network"].values()),
            network=sum(v[k]-a["network"][name][k] for name, v in b["network"].items() for k in ("rx","tx")))
    times = sorted(v["seconds"] for v in observations.values())
    require(len({v["ref"] for v in calls.values()}) == len(calls) <= 1300, "PHYSICAL")
    return dict(pilot=observations, failures=failures, model=model, raw=hashes, calls=digest(lines), frozen=False,
                latency={str(p): times[math.ceil(p*len(times)/100)-1] for p in (50,95,99)},
                total={k: sum(v[k] for v in observations.values()) for k in ("result","es","esMs","nq","selects","network")})


def counters(cid):
    # 采集实际累积量。后台心跳也会计入，因此与单次逻辑调用分列，不把差值冒充请求专属物理预算。
    result = {"at": time.time_ns()}
    sql = P["admin"](b"SHOW GLOBAL STATUS WHERE Variable_name IN "
                     b"('Com_select','Com_update','Com_insert','Com_delete','Bytes_received','Bytes_sent','Threads_running')")
    result["mysqlGlobal"] = {k: int(v) for k, v in (x.split("\t") for x in sql.decode().splitlines())}
    stats = json.loads(L["internal"](cid, "elasticsearch:9200/" + TARGET + "/_stats/search"))["_all"]["total"]["search"]
    result["es"] = {k: stats[k] for k in ("query_total", "query_time_in_millis", "fetch_total", "fetch_time_in_millis")}
    metrics = L["internal"](cid, "milvus:9091/metrics").decode().splitlines()
    result["milvusNq"] = sum(int(float(x.split()[-1])) for x in metrics if x.startswith("milvus_proxy_received_nq{")
                             and TARGET in x and 'query_type="search"' in x)
    result["network"] = {}
    for name in ("gateway", *C["APPS"]):
        raw = docker("exec", C["container"](name), "sh", "-ec",
                     "cat /sys/class/net/eth0/statistics/rx_bytes /sys/class/net/eth0/statistics/tx_bytes; "
                     "grep '^Threads:' /proc/1/status")
        rx, tx, _, threads = raw.split()
        result["network"][name] = dict(rx=int(rx), tx=int(tx), threads=int(threads))
    return result


def pilot(indices):
    cid, _ = P["target"]()
    gateway, = json.loads(docker("inspect", C["container"]("gateway")))
    gateway_ip = gateway["NetworkSettings"]["Networks"]["bk-rag-dev-r01_bk"]["IPAddress"]
    require(gateway["Image"] == C["load"]("build.json")["image"] and gateway["State"]["Health"]["Status"] == "healthy"
            and docker("exec", cid, "getent", "hosts", "gateway").decode().split() == [gateway_ip, "gateway"]
            and P["registration"](cid, "gateway") == [(gateway_ip, 5010, True)], "GATEWAY")
    before = watermark(cid)
    fixtures = L["fixtures"](P["BASE"] / "verified")
    source = (EVAL / "dev/queries.json").read_bytes()
    require(digest(source) == "312fee720694157b5c63ebe7f9179ad0b691e20a41131fe3172d389e64fc7965", "DATASET")
    questions = json.loads(source)
    require(0 < len(indices) <= 24 and len(set(indices)) == len(indices)
            and all(0 <= i < 120 for i in indices), "PILOT_SCOPE")
    auth = {}
    try:
        require(L["identity"](auth, login=True)["user"] == "VERIFIED", "LOGIN")
        for index in indices:
            request = questions[index]["request"]
            require(time.time() < C["DEADLINE"] and not (LOG / "STOP").exists(), "WINDOW")
            receipt = dict(status="PILOT", authorized=False, before=counters(cid), ledger=before["ledger"])
            receipt["trace"] = ask(cid, request, auth["token"])
            receipt["after"] = counters(cid)
            R["record"](RUN / f"domain-{index}-{time.time_ns()}.json", receipt)
            truth(receipt["trace"], request, fixtures)
            print("DOMAIN", request["requestId"], len(receipt["trace"]["matches"]))
    finally:
        auth.clear()
    require(watermark(cid) == before, "WATERMARK_DRIFT")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("action", choices=["PROBE", "LOAD", "SEARCH", "CLOSE", "watermark", "pilot", "session", "summary"])
    parser.add_argument("indices", type=int, nargs="*")
    args = parser.parse_args()
    if args.action == "session":
        session_check()
    elif args.action == "summary":
        R["record"](RUN / f"summary-{time.time_ns()}.json", summary())
    elif args.action == "pilot":
        pilot(args.indices)
    elif args.action == "watermark":
        receipt = watermark(P["target"]()[0])
        R["record"](RUN / f"watermark-{time.time_ns()}.json", receipt)
        print("DUAL_PROJECTION_VERIFIED")
    else:
        action(args.action)
