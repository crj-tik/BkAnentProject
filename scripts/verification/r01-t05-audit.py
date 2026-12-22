"""离线诊断原版 A 正常双路两轮的差异。只输出聚合统计，不能代替开发或正式准入。"""
import argparse
from collections import Counter, defaultdict
from hashlib import sha256
import json
import math
from pathlib import Path
import re


BASE = "b2b838bb7adfc2950cf6f6fca618a9c596b05bc8"
DEV = "56160bc5ce5edfed6eca5cd975408d8c3288302a089dd03b056287f8dba4d277"
STAGES = ("RECALL", "RERANK", "RETURN")
MODEL_EVIDENCE = "sha256-f32be-v1"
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


def model_evidence(obs, schema):
    if schema is None:
        # 旧轨迹没有逐题请求与向量摘要，不能从候选或分数推断向量一致。
        require("modelEvidence" not in obs, "UNDECLARED_MODEL_EVIDENCE")
        return None
    require(schema == MODEL_EVIDENCE, "UNKNOWN_MODEL_EVIDENCE")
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
    elif x["observed"]["input"] != y["observed"]["input"]:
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
    require(sorted(obs["input"], key=lambda h: h["documentId"]) ==
            sorted(obs["output"], key=lambda h: h["documentId"]), "RERANK_EVIDENCE")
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
                        and outcome["hits"] == pool, "TRACE_MISMATCH")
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
    for x, y in zip(*rounds):
        require(x["requestId"] == y["requestId"], "QUESTION_ORDER")
        left, right = verify_trace(x), verify_trace(y)
        identical = x["observed"]["input"] == y["observed"]["input"] and bool(left["RECALL"])
        if identical:
            same_input["questions"] += 1
        changes = {s: compare(left[s], right[s], field) for s, field in SCORES.items()}
        compare_models(models, schema, x, y, changes)
        for stage, (kind, delta) in changes.items():
            drift[stage][kind] += 1
            drift[stage]["score"] += int(delta > 0)
            max_delta[stage] = max(max_delta[stage], delta)
            if stage in STAGES and kind != "same":
                changed[stage][x["requestId"]] = ["RANK_ORDER" if kind == "order" else "CANDIDATES"]
            if identical and stage == "RERANK":
                same_input["score"] += int(delta > 0)
                same_input["rank"] += int(kind != "same")
            if identical and stage == "RETURN":
                same_input["return"] += int(kind != "same")
    for stage in STAGES:
        repeat = read(root / f"{mode}-{stage}-repeat.json")
        require(repeat["count"] == 120 and all(repeat[k] == 0 for k in (
                "firstFailures", "secondFailures", "firstViolations", "secondViolations")), "UNHEALTHY")
        require(changed[stage] == repeat["differences"], "REPEAT_MISMATCH")
    return dict(mode=mode, traces=len(wire), checks=checks, drift=drift, maxDelta=max_delta,
                sameRerankInput=same_input, modelEvidence=models, millis={k: timing(v) for k, v in times.items()})


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("reports", type=Path)
    parser.add_argument("mode", choices=["legacy", "versioned"])
    options = parser.parse_args()
    report = audit(options.reports, options.mode)
    print(json.dumps(report, indent=2))
    # 诊断能重现差异也不能放行。
    if any(report["drift"][stage]["same"] != 120 for stage in STAGES):
        raise SystemExit(2)
