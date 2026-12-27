"""离线诊断原版 A 正常双路两轮的差异。只输出聚合统计，不能代替开发或正式准入。"""
import argparse
from collections import Counter, defaultdict, deque
from hashlib import sha256
import json
import math
from pathlib import Path
import re
import struct


BASE = "b2b838bb7adfc2950cf6f6fca618a9c596b05bc8"
DEV = "56160bc5ce5edfed6eca5cd975408d8c3288302a089dd03b056287f8dba4d277"
STAGES = ("RECALL", "RERANK", "RETURN")
MODEL_EVIDENCE = "sha256-f32be-v1"
CALL_EVIDENCE = "sha256-f32be-milvus-v2"
QWEN_EVIDENCE = "sha256-f32be-milvus-qwen-v3"
QWEN_EXECUTION = "505e0954be99c0991f370680b8eb319d3514d8c9152ef704dac934edd5954c87"
QWEN_TARGET = "rag_qwen37_v1_" + sha256(b"listing.knowledge").hexdigest()
BINARY_EVIDENCE = "sha256-f32be-milvus-qwen-b64-v4"
BINARY_EXECUTION = "08a5ca189128421c4149356eaa3c23031910b6bbf0bc395970edc184e78cc90e"
BINARY_TARGET = "rag_qwen37_b64_2560_v1_" + sha256(b"listing.knowledge").hexdigest()
CALL_SCHEMAS = (CALL_EVIDENCE, QWEN_EVIDENCE, BINARY_EVIDENCE)
SCORES = {"KEYWORD": "keyword", "VECTOR": "vector", "RECALL": "fusion",
          "RERANK": "rawRerank", "RETURN": "rawRerank"}


def require(ok, code):
    if not ok:
        raise ValueError(code)


def read(path):
    return json.loads(path.read_bytes())


def ids(pool):
    return [(r["id"], r["revision"]) for r in pool]


def compare(left, right, field):
    a, b = ids(left), ids(right)
    require(len(set(a)) == len(a) and len(set(b)) == len(b), "DUPLICATE")
    require(all(math.isfinite(r[field]) for r in left + right), "INVALID_SCORE")
    scores = {k: r[field] for k, r in zip(a, left)}
    delta = [abs(scores[k] - r[field]) for k, r in zip(b, right) if k in scores]
    return ("membership" if set(a) != set(b) else "order" if a != b else "same"), max(delta, default=0)


def hit_drift(first, second):
    # 与 RagOfflineScore.compareHits 一致。按文档出现顺序配对，修订改变不等于换人。
    remaining = defaultdict(deque)
    for hit in second:
        remaining[hit["documentId"]].append(hit)
    drift = set()
    for a in first:
        matches = remaining[a["documentId"]]
        if not matches:
            drift.add("CANDIDATES")
            continue
        b = matches.popleft()
        if a["revision"] != b["revision"]:
            drift.add("REVISION")
        if a["contentHash"] != b["contentHash"]:
            drift.add("CONTENT_HASH")
        if set(a["retained"]) != set(b["retained"]):
            drift.add("EVIDENCE")
    if len(first) != len(second):
        drift.add("CANDIDATES")
    elif "CANDIDATES" not in drift and any(a["documentId"] != b["documentId"] for a, b in zip(first, second)):
        drift.add("RANK_ORDER")
    return drift


def return_change(first, second, pool_drift):
    # 仅在完整重排池的文档、修订和证据相同时解释前五变动。换人时必须查前五以外的原分。
    if pool_drift - {"RANK_ORDER"}:
        return "poolChanged"
    a, b = ids(first)[:5], ids(second)[:5]
    left = {k: r["rawRerank"] for k, r in zip(ids(first), first)}
    right = {k: r["rawRerank"] for k, r in zip(ids(second), second)}
    if set(a) != set(b):
        kind = "membership"
        pairs = [(x, y) for x in set(a) - set(b) for y in set(b) - set(a)]
    else:
        kind = "order"
        pairs = [(x, y) for i, x in enumerate(a) for y in a[i + 1:] if b.index(x) > b.index(y)]
    require(pairs, "NO_POSITION_CHANGE")
    ties = sum(left[x] == left[y] or right[x] == right[y] for x, y in pairs)
    return kind + ("Tie" if ties == len(pairs) else "Mixed" if ties else "Crossing")


def model_evidence(obs, schema):
    if schema is None:
        # 旧轨迹没有逐题请求与向量摘要，不能从候选或分数推断向量一致。
        require("modelEvidence" not in obs, "UNDECLARED_MODEL_EVIDENCE")
        return None
    require(schema == MODEL_EVIDENCE or schema in CALL_SCHEMAS, "UNKNOWN_MODEL_EVIDENCE")
    data = obs.get("modelEvidence")
    ranked = int(bool(obs["input"]))
    expected = dict(embeddingRequests=1, queryVectors=1, rerankRequests=ranked)
    require(isinstance(data, dict) and data.keys() == expected.keys(), "MODEL_EVIDENCE")
    for key, count in expected.items():
        values = data[key]
        require(isinstance(values, list) and len(values) == count and all(
            isinstance(v, str) and re.fullmatch("[0-9a-f]{64}", v) for v in values), "MODEL_DIGEST")
    # 总尝试可包含能力探针，不能据此把探针分配给本题。
    attempts = obs["modelAttempts"]
    require(attempts["embeddings"] >= 1 and attempts["reranks"] >= ranked, "MODEL_ATTEMPTS")
    return data


def valid_hash(value):
    return isinstance(value, str) and re.fullmatch("[0-9a-f]{64}", value)


def validate_exchange(call, line, qwen, binary=False):
    req = call["REQUEST"]
    purpose = req["purpose"]
    embedding = purpose.startswith("EMBED_")
    pair = ("qwen3.7-text-embedding", "qwen3.7-text-rerank") if qwen else ("BAAI/bge-m3", "BAAI/bge-reranker-v2-m3")
    require(purpose in {"EMBED_PROBE", "EMBED_DOCUMENT", "EMBED_QUERY", "RERANK_QUERY", "RERANK_PROBE"}
            and req["model"] == pair[0 if embedding else 1], "CALL_MODEL")
    require(line.split()[1:] == [purpose, str(req["requestBytes"])] and req["requestBytes"] > 0
            and valid_hash(req["requestSha256"]), "CALL_BUDGET")
    require(200 <= call["HTTP"]["httpStatus"] < 300 and call["HTTP"]["nanos"] >= 0, "HTTP_FAILURE")
    out = call["OUTPUT"]
    if qwen:
        require(req.get("clientRequestId") and req["clientRequestId"] == out.get("clientRequestId")
                and valid_hash(out.get("responseIdSha256")) and valid_hash(out.get("responseSha256")),
                "QWEN_RESPONSE")
    require(valid_hash(out.get("vectorSha256" if embedding else "scoresSha256")) and out["nanos"] >= 0
            and (out["size"] == (2560 if binary else 1024) if embedding else 1 <= out["size"] <= 200), "CALL_OUTPUT")
    if purpose.endswith("_QUERY"):
        require(req["rpcRequestId"], "UNBOUND_CALL")


def validate_call(call, line, qwen=False, binary=False):
    query = call["REQUEST"]["purpose"] == "EMBED_QUERY"
    phases = ["REQUEST", "HTTP", "OUTPUT"]
    if query:
        phases += ["MILVUS_REQUEST", "MILVUS_RESULT"]
    require(list(call) == phases, "INCOMPLETE_CALL")
    validate_exchange(call, line, qwen, binary)
    if query:
        out = call["OUTPUT"]
        sdk, result = call["MILVUS_REQUEST"], call["MILVUS_RESULT"]
        require(sdk["vectorSha256"] == out["vectorSha256"], "MILVUS_VECTOR")
        collection = QWEN_TARGET if qwen else "rag_listing_knowledge_sf_bge_m3_v1"
        if binary:
            collection = BINARY_TARGET
        require(sdk["database"] == "default" and sdk["collection"] == collection
                and sdk["field"] == "embedding" and sdk["metric"] == "COSINE" and sdk["topK"] == 100
                and sdk["consistency"] and all(sdk[k] is None or valid_hash(sdk[k])
                                              for k in ("paramsSha256", "filterSha256")), "MILVUS_SETTINGS")
        require(result["success"] is True and result["sdkStatus"] == 0
                and (result["serverCode"], result["errorCode"]) in ((0, 0), (None, None))
                and 0 <= result["hits"] <= sdk["topK"] and result["numQueries"] == 1 and result["nanos"] >= 0
                and valid_hash(result["idsSha256"]) and valid_hash(result["scoresSha256"]), "MILVUS_STATUS")


def vector_check(req, out, first, binary=False):
    check = out.get("vectorCheck")
    field = "rawSha256" if binary else "decimalSha256"
    require(isinstance(check, dict) and valid_hash(check.get(field))
            and (binary or valid_hash(check.get("directFloatSha256")))
            and check.get("referenceSha256") == out["vectorSha256"],
            "QWEN_VECTOR_CHECK")
    initial = first.setdefault((req["purpose"], req["requestSha256"]), out)
    changed, delta = check.get("changedComponents"), check.get("maxAbsDelta")
    require(type(check.get("firstCallId")) is int and check["firstCallId"] == initial["callId"]
            and type(changed) is int and 0 <= changed <= (2560 if binary else 1024)
            and type(delta) in (int, float) and math.isfinite(delta) and delta >= 0
            and (changed > 0) == (out["vectorSha256"] != initial["vectorSha256"])
            and (changed > 0 or delta == 0), "QWEN_VECTOR_DELTA")
    raw_changed = check[field] != initial["vectorCheck"][field]
    if binary:
        require(raw_changed == (changed > 0), "BINARY_VECTOR_MISMATCH")
    return raw_changed


def read_calls(directory, budget):
    attempts = (directory / "models.log").read_text(encoding="utf-8").splitlines()
    require(0 < len(attempts) <= budget <= 1300, "CALL_LIMIT")
    calls = {}
    with (directory / "models.log.jsonl").open(encoding="utf-8") as stream:
        for line in stream:
            event = json.loads(line)
            key, phase = event["callId"], event["phase"]
            require(type(key) is int and 1 <= key <= len(attempts), "CALL_ID")
            if phase == "REQUEST":
                require(key == len(calls) + 1, "CALL_SEQUENCE")
                calls[key] = {}
            require(key in calls and phase not in calls[key], "CALL_PHASE")
            calls[key][phase] = event
            require(event["rpcRequestId"] == calls[key]["REQUEST"]["rpcRequestId"], "CALL_RPC")
    require(len(calls) == len(attempts), "CALL_COUNT")
    return attempts, calls


def call_log(directory, budget, qwen=False, verify_vectors=False, binary=False):
    attempts, calls = read_calls(directory, budget)
    by_rpc = defaultdict(list)
    # 同用途、相同实际请求字节分组。只打印聚合数量，平台追踪号留在本机。
    counts, groups = Counter(), defaultdict(lambda: defaultdict(list))
    clients, responses = set(), set()
    first, decimals, rounding = {}, Counter(), Counter()
    for call, line in zip(calls.values(), attempts):
        validate_call(call, line, qwen, binary)
        req, out = call["REQUEST"], call["OUTPUT"]
        if qwen:
            require(req["clientRequestId"] not in clients and out["responseIdSha256"] not in responses,
                    "QWEN_DUPLICATE_ID")
            clients.add(req["clientRequestId"])
            responses.add(out["responseIdSha256"])
        purpose = req["purpose"]
        if verify_vectors and purpose.startswith("EMBED_"):
            decimals[purpose] += int(vector_check(req, out, first, binary))
            if not binary:
                rounding[purpose] += int(out["vectorCheck"]["directFloatSha256"] != out["vectorSha256"])
        counts[purpose] += 1
        groups[purpose][req["requestSha256"]].append(out.get("vectorSha256") or out["scoresSha256"])
        if req["rpcRequestId"]:
            by_rpc[req["rpcRequestId"]].append(call)
    summary = {key: dict(attempts=counts[key], repeatedInputs=sum(len(v) > 1 for v in rows.values()),
                         changedOutputs=sum(len(set(v)) > 1 for v in rows.values())) for key, rows in groups.items()}
    for purpose in decimals:
        if binary:
            summary[purpose].update(binaryDifferences=decimals[purpose])
        else:
            summary[purpose].update(decimalDifferences=decimals[purpose], directFloatDifferences=rounding[purpose])
    return by_rpc, summary


def stopped_embedding(root, mode):
    # 仅解释同请求向量变化导致的最后一次阻断。完整执行仍按原路径要求每次向量查询有 SDK 证据。
    settings = read(root / "conditions.json")
    binary = settings["modelEvidence"] == BINARY_EVIDENCE
    require(settings["base"] == BASE and settings["modelEvidence"] in (QWEN_EVIDENCE, BINARY_EVIDENCE)
            and settings["execution"] == (BINARY_EXECUTION if binary else QWEN_EXECUTION), "QWEN_EXECUTION")
    attempts, calls = read_calls(root.parent, settings["budget"])
    last = len(calls)
    first, outputs, clients, responses = {}, {}, set(), set()
    for i, call in calls.items():
        req = call["REQUEST"]
        if i == last:
            require(req["purpose"] == "EMBED_QUERY" and list(call) == ["REQUEST", "HTTP", "OUTPUT"],
                    "EXPECTED_PRE_MILVUS_STOP")
            validate_exchange(call, attempts[i-1], True, binary)
        else:
            validate_call(call, attempts[i-1], True, binary)
        out = call["OUTPUT"]
        require(req["clientRequestId"] not in clients and out["responseIdSha256"] not in responses,
                "QWEN_DUPLICATE_ID")
        clients.add(req["clientRequestId"])
        responses.add(out["responseIdSha256"])
        if req["purpose"].startswith("EMBED_"):
            raw_changed = vector_check(req, out, first, binary)
        value = out.get("vectorSha256") or out["scoresSha256"]
        initial = outputs.setdefault((req["purpose"], req["requestSha256"]), value)
        require((value != initial) == (i == last), "UNEXPECTED_DRIFT_POSITION")

    folders = [root / f"{mode}-{i}" for i in (1, 2)]
    progress = [f / "progress.jsonl" for f in folders if (f / "progress.jsonl").is_file()]
    require(progress, "MISSING_PROGRESS")
    rows = progress[-1].read_text(encoding="utf-8").splitlines()
    require(rows, "MISSING_PROGRESS")
    end = json.loads(rows[-1])
    require(end["error"] == "ENDPOINT_POLICY_DENIED" and end["rpcRequestId"] == req["rpcRequestId"]
            and not end["ranks"], "STOP_RPC")
    check = out["vectorCheck"]
    return dict(status="STOPPED", mode=mode, round=len(progress), question=len(rows), requestId=end["requestId"],
                firstCall=check["firstCallId"], stoppedCall=last,
                **{("binaryChanged" if binary else "decimalChanged"): raw_changed},
                changedComponents=check["changedComponents"], maxAbsDelta=check["maxAbsDelta"],
                sentToMilvus=False)


def bind_calls(trace, calls):
    obs = trace["observed"]
    evidence = model_evidence(obs, CALL_EVIDENCE)
    counts = Counter(c["REQUEST"]["purpose"] for c in calls)
    require(counts["EMBED_QUERY"] == 1 and counts["RERANK_QUERY"] == int(bool(obs["input"]))
            and not counts["EMBED_DOCUMENT"] and obs["modelAttempts"] == dict(
                embeddings=1 + counts["EMBED_PROBE"], reranks=counts["RERANK_QUERY"] + counts["RERANK_PROBE"]),
            "CALL_ATTEMPTS")
    queries = {c["REQUEST"]["purpose"]: c for c in calls}
    embed = queries["EMBED_QUERY"]
    require(evidence["embeddingRequests"] == [embed["REQUEST"]["requestSha256"]]
            and evidence["queryVectors"] == [embed["OUTPUT"]["vectorSha256"]], "EMBED_BINDING")
    if obs["input"]:
        rerank = queries["RERANK_QUERY"]
        scores = dict(zip(ids(obs["reranked"]), (r["rawRerank"] for r in obs["reranked"])))
        packed = b"".join(struct.pack(">d", scores[key]) for key in ids(obs["fused"]))
        require(evidence["rerankRequests"] == [rerank["REQUEST"]["requestSha256"]]
                and rerank["OUTPUT"]["size"] == len(scores)
                and rerank["OUTPUT"]["scoresSha256"] == sha256(packed).hexdigest(), "RERANK_BINDING")
    return embed


def compare_milvus(stats, left, right):
    a, b = left["MILVUS_REQUEST"], right["MILVUS_REQUEST"]
    ignore = {"rpcRequestId", "callId", "phase", "at", "vectorSha256"}
    options = [{k: v for k, v in row.items() if k not in ignore} for row in (a, b)]
    if options[0] != options[1]:
        group = "settingsChanged"
    else:
        group = "sameSettingsSameVector" if a["vectorSha256"] == b["vectorSha256"] else "sameSettingsChangedVector"
    row = stats.setdefault(group, Counter())
    x, y = left["MILVUS_RESULT"], right["MILVUS_RESULT"]
    row["questions"] += 1
    row["orderedIdsChanged"] += int(x["idsSha256"] != y["idsSha256"])
    row["orderedScoresChanged"] += int(x["scoresSha256"] != y["scoresSha256"])
    row["hitCountChanged"] += int(x["hits"] != y["hits"])


def compare_models(stats, schema, x, y, changes):
    a, b = (model_evidence(t["observed"], schema) for t in (x, y))
    if schema is None:
        return
    if a["embeddingRequests"] != b["embeddingRequests"]:
        group = "requestChanged"
    elif a["queryVectors"] != b["queryVectors"]:
        group = "sameRequestChangedVector"
    else:
        group = "sameRequestSameVector"
    vector = stats["embedding"].setdefault(group, Counter())
    vector["questions"] += 1
    vector["routeScoreChanged"] += int(changes["VECTOR"][1] > 0)
    vector["routeOrderOrMembersChanged"] += int(changes["VECTOR"][0] != "same")

    if not a["rerankRequests"] and not b["rerankRequests"]:
        return
    if not a["rerankRequests"] or not b["rerankRequests"]:
        group = "poolPresenceChanged"
    elif a["rerankRequests"] != b["rerankRequests"]:
        group = "requestChanged"
    elif hit_drift(x["observed"]["input"], y["observed"]["input"]):
        group = "sameRequestDifferentEvidence"
    else:
        group = "sameRequestSameEvidence"
    rerank = stats["rerank"].setdefault(group, Counter())
    rerank["questions"] += 1
    rerank["rawScoreChanged"] += int(changes["RERANK"][1] > 0)
    rerank["orderOrMembersChanged"] += int(changes["RERANK"][0] != "same")
    rerank["returnChanged"] += int(changes["RETURN"][0] != "same")


def verify_trace(trace):
    require(trace["error"] is None and trace["requested"] == trace["effective"] == "HYBRID_RERANK"
            and trace["strategy"] == "rrf-v1", "UNEXPECTED_MODE")
    obs = trace["observed"]
    attempts = obs["attempts"]
    # 该复算只接受无重试的正常样本，不能把一次失败的空池丢掉后当作单次成功。
    require(len(attempts) == 2 and {r["route"] for r in attempts} == {"KEYWORD", "VECTOR"}, "ROUTES")
    pools = {r["route"]: r["ranks"] for r in attempts}
    require(sum(map(len, pools.values())) == obs["visibilityChecks"], "LEDGER")
    fused, ranked = obs["fused"], obs["reranked"]
    require(set(ids(fused)) == set(ids(ranked)) and len(fused) == len(ranked), "POOL")
    for pool, evidence in [(fused, obs["input"]), (ranked, obs["output"])]:
        require(ids(pool) == [(h["documentId"], h["revision"]) for h in evidence], "EVIDENCE")
    require(not (hit_drift(obs["input"], obs["output"]) - {"RANK_ORDER"}), "RERANK_EVIDENCE")
    # 已过账本的候选集合取实际重排输入，不用答案标注推断授权。仅复核通过后的名次、原分和融合。
    totals = defaultdict(float)
    allowed = set(ids(fused))
    route_scores = {}
    for route, raw in pools.items():
        valid = [r for r in raw if (r["id"], r["revision"]) in allowed]
        field = SCORES[route]
        route_scores[field] = dict(zip(ids(valid), (r[field] for r in valid)))
        for rank, key in enumerate(ids(valid), 1):
            totals[key] += 1 / (60 + rank)
    require(sorted(totals, key=lambda k: (-totals[k], k)) == ids(fused), "FUSION_ORDER")
    for key, row in zip(ids(fused), fused):
        require(totals[key] == row["fusion"] and all(row[f] == scores.get(key)
                for f, scores in route_scores.items()), "FUSION_SCORE")
    require(all(0 <= r["rawRerank"] == r["relevance"] <= 1 for r in ranked), "NORMALIZATION")
    require(ranked == sorted(ranked, key=lambda r: (-r["rawRerank"], r["id"])), "RERANK_ORDER")
    require(trace["ranks"] == ranked[:5], "RETURN_PREFIX")
    return pools | {"RECALL": fused, "RERANK": ranked, "RETURN": trace["ranks"]}


def timing(values):
    values = sorted(values)
    require(values and all(v >= 0 and math.isfinite(v) for v in values), "INVALID_TIME")
    return dict(n=len(values), **{name: round(values[math.ceil(len(values) * q) - 1], 3)
                                  for name, q in (("p50", .5), ("p95", .95), ("p99", .99), ("max", 1))})


def audit(root, mode):
    config = root / "conditions.json"
    settings = read(config)
    require(settings["base"] == BASE, "SOURCE")
    schema = settings.get("modelEvidence")
    models = dict(schema=schema, embedding={}, rerank={}) if schema is not None else None
    binary = schema == BINARY_EVIDENCE
    require(binary == (settings.get("execution") == BINARY_EXECUTION), "BINARY_EXECUTION")
    if schema in CALL_SCHEMAS:
        qwen = binary or settings.get("execution") == QWEN_EXECUTION
        require(schema != QWEN_EVIDENCE or qwen, "QWEN_EXECUTION")
        calls, models["window"] = call_log(root.parent, settings["budget"], qwen,
                                            schema in (QWEN_EVIDENCE, BINARY_EVIDENCE), binary)
        if qwen:
            models["numericDrift"] = {k: v["changedOutputs"] for k, v in models["window"].items()
                                      if v["changedOutputs"]}
        models["milvus"] = {}
    condition = sha256(config.read_bytes()).hexdigest() + "-" + mode
    loaded = read(root / "loaded.json")
    require(loaded == dict(documents=120, keywords=110, vectors=110, applied=100,
                           tombstones=10, lag=5, stale=5), "LOAD")
    require(sha256((root / "loaded.json").read_bytes()).hexdigest() == settings["watermark"], "LOAD_DIGEST")
    times = defaultdict(list)
    rounds, runs, wire = [], set(), set()
    checks = 0
    for i in (1, 2):
        folder = root / f"{mode}-{i}"
        require(read(folder / "watermarks.json") == [loaded, loaded], "WATERMARK")
        traces = read(folder / "traces.json")
        require(len(traces) == len({t["requestId"] for t in traces}) == 120, "QUESTIONS")
        run_ids = set()
        for stage in STAGES:
            run = read(folder / (stage + ".json"))
            require(run["stage"] == stage and run["sourceSha"] == BASE and run["strategy"] == "A"
                    and run["dataset"] == DEV and run["conditions"] == condition and run["k"] == 5, "IDENTITY")
            run_ids.add(run["runId"])
            require(len(run["outcomes"]) == 120, "INCOMPLETE")
            for t, outcome in zip(traces, run["outcomes"]):
                obs = t["observed"]
                pool = {"RECALL": obs["input"], "RERANK": obs["output"], "RETURN": obs["output"][:5]}[stage]
                require(t["requestId"] == outcome["requestId"] and outcome["error"] is None
                        and outcome["claimedComplete"] is None and outcome["hits"] == pool, "TRACE_MISMATCH")
        require(len(run_ids) == 1 and not runs & run_ids, "REUSED_RUN")
        runs.update(run_ids)
        for t in traces:
            require(t["rpcRequestId"] not in wire, "REUSED_RPC")
            wire.add(t["rpcRequestId"])
            checks += t["observed"]["visibilityChecks"]
            times["rpc"].append(t["elapsedNanos"] / 1e6)
            times["visibility"].append(t["observed"]["visibilityNanos"] / 1e6)
            for s in t["stages"]:
                require(s["stage"] in ("KEYWORD", "VECTOR", "FUSION", "RERANK"), "UNKNOWN_STAGE")
                times[s["stage"]].append(s["elapsedMillis"])
        rounds.append(traces)
    drift = {s: Counter() for s in SCORES}
    max_delta = defaultdict(float)
    same_input = Counter()
    changed = {s: {} for s in STAGES}
    return_changes = defaultdict(Counter)
    for x, y in zip(*rounds):
        require(x["requestId"] == y["requestId"], "QUESTION_ORDER")
        left, right = verify_trace(x), verify_trace(y)
        before, after = x["observed"], y["observed"]
        differences = {
            "RECALL": hit_drift(before["input"], after["input"]),
            "RERANK": hit_drift(before["output"], after["output"]),
            "RETURN": hit_drift(before["output"][:5], after["output"][:5]),
        }
        for stage, reasons in differences.items():
            if reasons:
                changed[stage][x["requestId"]] = reasons
        identical = not differences["RECALL"] and bool(left["RECALL"])
        if differences["RETURN"] & {"CANDIDATES", "RANK_ORDER"}:
            cause = return_change(left["RERANK"], right["RERANK"], differences["RERANK"])
            return_changes["sameInput" if identical else "changedInput"][cause] += 1
        if identical:
            same_input["questions"] += 1
        changes = {s: compare(left[s], right[s], field) for s, field in SCORES.items()}
        compare_models(models, schema, x, y, changes)
        if schema in CALL_SCHEMAS:
            sdk = [bind_calls(t, calls[t["rpcRequestId"]]) for t in (x, y)]
            compare_milvus(models["milvus"], *sdk)
            times["milvusSdk"].extend(c["MILVUS_RESULT"]["nanos"] / 1e6 for c in sdk)
        for stage, (kind, delta) in changes.items():
            drift[stage][kind] += 1
            drift[stage]["score"] += int(delta > 0)
            max_delta[stage] = max(max_delta[stage], delta)
            if identical and stage == "RERANK":
                same_input["score"] += int(delta > 0)
                same_input["rank"] += int(kind != "same")
            if identical and stage == "RETURN":
                same_input["return"] += int(kind != "same")
    summary = {}
    for stage in STAGES:
        repeat = read(root / f"{mode}-{stage}-repeat.json")
        require(repeat["count"] == 120 and all(repeat[k] == 0 for k in (
                "firstFailures", "secondFailures", "firstViolations", "secondViolations")), "UNHEALTHY")
        recorded, expected = repeat["differences"], changed[stage]
        require(expected.keys() == recorded.keys() and all(
            isinstance(recorded[k], list) and len(recorded[k]) == len(v) and set(recorded[k]) == v
            for k, v in expected.items()), "REPEAT_MISMATCH")
        reasons = Counter(reason for row in expected.values() for reason in sorted(row))
        summary[stage] = dict(questions=len(expected), reasons=reasons)
    return dict(mode=mode, traces=len(wire), checks=checks, drift=drift, maxDelta=max_delta,
                repeatDifferences=summary,
                returnChanges=return_changes, sameRerankInput=same_input, modelEvidence=models,
                millis={k: timing(v) for k, v in times.items()})


def exit_code(report):
    # 千问窗口另有同请求数值漂移即停的约束，原版候选计分仍单独报告。
    if (report.get("modelEvidence") or {}).get("numericDrift"):
        return 2
    # 即使有序 ID 和原分未变，正文或留存证据变化也必须阻止放行。
    return 2 if any(report["repeatDifferences"][stage]["questions"] for stage in STAGES) else 0


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("reports", type=Path)
    parser.add_argument("mode", choices=["legacy", "versioned"])
    parser.add_argument("--stopped-embedding", action="store_true", help="只核验查询向量漂移中止，固定拒绝放行")
    options = parser.parse_args()
    if options.stopped_embedding:
        print(json.dumps(stopped_embedding(options.reports, options.mode), indent=2))
        raise SystemExit(2)
    report = audit(options.reports, options.mode)
    print(json.dumps(report, indent=2))
    raise SystemExit(exit_code(report))
