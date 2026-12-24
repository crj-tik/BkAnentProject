"""T26 固定批次监测。实际签名回放与虚拟观察窗口分别计量。"""
from collections import defaultdict
from pathlib import Path
import runpy

HERE = Path(__file__).resolve().parent
EXAMPLE = runpy.run_path(str(HERE.parent / "t23/example.py"))
RULES = EXAMPLE["RULES"]
require, same, count = (RULES[k] for k in ("require", "same", "count"))
TIERS = (5, 25, 100)
AUTH = RULES["AUTH"]
MINIMUM = 100
# 合成窗口用相对刻度表达一个完整开发工作日，不把机器运行几秒折成真实观测时长。
DAY = 1_000_000
SCENARIOS = ("timeout", "complete", "short", "memory-tail", "quality", "budget", "authorization")
BUDGET = dict.fromkeys(RULES["COSTS"], 1)


def distribution(values):
    ordered = sorted(count(value, 1) for value in values)
    n = count(len(ordered), 1)
    return {f"p{p}Ns": ordered[(n * p + 99) // 100 - 1] for p in (50, 95, 99)}


def signed(receipt, percent, reference):
    require(same(receipt["percent"], percent), "WRONG_TIER")
    seen = set()
    times = defaultdict(list)
    signatures = {}
    for row in receipt["observations"]:
        auth, slot, attempt = row["auth"], count(row["slot"]), count(row["attempt"])
        key = auth, slot, attempt
        require(auth in AUTH and slot < 100 and attempt in (1, 2) and key not in seen, "DUPLICATE_OR_INVALID_RPC")
        seen.add(key)
        active = slot < percent
        strategy = "listing-gap-v1" if active else "rrf-v1"
        group = "same" if slot % 2 == 0 else "independent"
        require(row["strategy"] == strategy and row["group"] == group, "ROUTING_DRIFT")
        digest = row["orderedCandidates"]
        RULES["digest"](digest)
        if not active and group == "same":
            require(digest == reference[auth]["orderedCandidates"], "CLOSED_CANDIDATE_DRIFT")
        require(signatures.setdefault((auth, slot), digest) == digest, "REPEATED_RESULT_DRIFT")
        times[(auth, strategy)].append(row["elapsedNs"])
    require(len(seen) == 400, "RPC_COVERAGE")
    fault = receipt["fault"]
    if not same(fault, {}):
        elapsed = count(fault["elapsedNs"], 1)
        require(same(fault, dict(error="TIMEOUT", elapsedNs=elapsed, cancelled=True, queued=0,
                                 terminated=True, lateReranks=0, returnedSlots=7)), "INCOMPLETE_DRAIN")
    measured = {}
    for (auth, strategy), rows in sorted(times.items()):
        # 注入的超时属于版本化授权的增强请求。保留在延迟、错误率和超时率的分母中。
        failed = int(bool(fault) and auth == "versioned" and strategy == "listing-gap-v1")
        if failed:
            rows.append(fault["elapsedNs"])
        measured[f"{auth}/{strategy}"] = dict(requests=len(rows), errors=failed, timeouts=failed,
                                              errorRate=failed / len(rows), timeoutRate=failed / len(rows),
                                              **distribution(rows))
    mixed = {}
    require(set(receipt["protected"]) == set(AUTH), "MISSING_MEMORY")
    for auth, rows in receipt["protected"].items():
        require(len(rows) == 100 and all(same([r["permit"], r["rerank"], r["sql"]], [1, 1, 2])
                                         for r in rows), "MEMORY_ISOLATION")
        mixed[auth] = {lane: distribution(r[lane + "Ns"] for r in rows) for lane in ("listing", "memory")}
    return dict(localTimings=measured, mixedTimings=mixed, signedCalls=len(seen) + int(bool(fault)), injectedFault=fault,
                independentQualitySamples=0, enhancedSessionsPerAuth=percent)


def fixture(percent, auth, scenario):
    """仅演练判定边界。每个虚拟会话独立生成，绝不从重复签名探针补造分母。"""
    require(scenario in SCENARIOS and auth in AUTH and percent in TIERS, "UNKNOWN_SCENARIO")
    start = TIERS.index(percent) * DAY
    # 两套身份和不同档位的会话编号不复用。余数给出固定分组，与请求编号无关。
    base = (2 * TIERS.index(percent) + AUTH.index(auth)) * 10_000
    rows = []
    selected = 0
    for i in range(2100):
        memory = i >= 2000
        active = not memory and i % 100 < percent
        if active:
            selected += 1
            if scenario == "short" and selected >= MINIMUM:
                continue
        ns = 100_000
        if scenario == "memory-tail" and i >= 2098:
            ns = 105_001
        # 每条为会话编号、空间、是否增强、原版和候选纳秒、两侧状态。
        rows.append([base + i, "memory" if memory else "listing", active, 100_000, ns, "ok", "ok"])
    quality = EXAMPLE["examples"]("T21")
    for key in ("same", "independent"):
        for family in quality["groups"][key]["families"]:
            family["id"] = f"{percent}-{auth}-" + family["id"]
    control = EXAMPLE["examples"]("T22")
    if scenario == "quality":
        quality["groups"]["independent"]["recall5"]["F"] = .7899
    if scenario == "budget":
        control["used"]["sql"] += 1
    if scenario == "authorization":
        control["violations"]["unauthorized"] = 1
    return dict(kind="SYNTHETIC", percent=percent, auth=auth, start=start, end=start + DAY,
                observations=rows, control=control, quality=quality)


def paired(rows, side):
    statuses = [row[side + 2] for row in rows]
    require(all(s in ("ok", "timeout", "error", "rejected") for s in statuses), "UNKNOWN_OUTCOME")
    return dict(requests=len(rows), timeouts=statuses.count("timeout"), errors=len(rows) - statuses.count("ok"),
                rejected=statuses.count("rejected"), **distribution(row[side] for row in rows))


def window(data, percent, auth):
    """从观测明细重算，不接受外部传入的达标标记。"""
    require(type(percent) is int and percent in TIERS and auth in AUTH and same(data["percent"], percent) and data["auth"] == auth
            and data["kind"] == "SYNTHETIC", "WINDOW_IDENTITY")
    start = TIERS.index(percent) * DAY
    require(same(data["start"], start) and start <= count(data["end"]) <= start + DAY, "WINDOW_TIME")
    base = (2 * TIERS.index(percent) + AUTH.index(auth)) * 10_000
    groups = defaultdict(list)
    seen = set()
    for row in data["observations"]:
        session, space, active, _, _, _, _ = row
        i = count(session) - base
        require(0 <= i < 2100 and i not in seen, "DUPLICATE_OR_FOREIGN_SESSION")
        seen.add(i)
        memory = i >= 2000
        require(space == ("memory" if memory else "listing") and active is (not memory and i % 100 < percent),
                "TRIAL_SCOPE")
        group = "pilot" if active else "memory" if memory else "bypass"
        groups[group].append(row)
    report = {}
    reasons = []
    for group, rows in sorted(groups.items()):
        old, new = paired(rows, 3), paired(rows, 4)
        # 未分入增强的房源同样受非试点 1.05 倍限制。拒绝、错误与超时分别核对。
        limit = "listing" if group == "pilot" else "memory"
        failures = RULES["performance"](limit, old, new)
        reasons.extend(group + "_" + f.split("_", 2)[-1] for f in failures)
        report[group] = dict(A=old, F=new)
    completed = data["end"] == start + DAY
    n = len(groups["pilot"])
    control = data["control"]
    quality = {}
    # 复用冻结 D7 的违规、预算、三轮对照和逐组质量判据，模拟预算绝不写入正式基线。
    reasons.extend(RULES["evaluate"]("T22", control, BUDGET, {}))
    if not RULES["no_violations"](data["quality"]["violations"]):
        reasons.append("T21_HARD_VIOLATION")
    if completed:
        if n < MINIMUM:
            reasons.append("INSUFFICIENT_SAMPLE")
        elif n != percent * 20:
            reasons.append("INCOMPLETE_BATCH")
        if len(groups["memory"]) != 100 or len(groups["bypass"]) != (100 - percent) * 20:
            reasons.append("CONTROL_COVERAGE")
        reasons.extend(RULES["evaluate"]("T21", data["quality"], BUDGET, quality))
    return dict(kind="SYNTHETIC", percent=percent, auth=auth, eligible=len(seen) - len(groups["memory"]),
                enhanced=n, windowClosed=completed, metrics=report, quality=quality, used=control["used"],
                deadlinesMet=control["deadlinesMet"], reasons=sorted(set(reasons)))


def assess(percent, data, measured):
    require(set(data) == set(AUTH), "AUTH_COVERAGE")
    reports = {auth: window(data[auth], percent, auth) for auth in AUTH}
    failures = [auth + "/" + code for auth, report in reports.items() for code in report["reasons"]]
    if measured["injectedFault"]:
        failures.append("SIGNED_TIMEOUT")
    if failures:
        action = "ROLLBACK"
    elif not all(r["windowClosed"] for r in reports.values()):
        action = "WAIT"
    else:
        action = "CLOSE_REHEARSAL" if percent == TIERS[-1] else "ADVANCE"
    return dict(percent=percent, action=action, reasons=failures, simulated=reports, probe=measured)


def drive(run_tier, recover):
    """档位只能按顺序运行。异常、回执不全及演练正常结束均不得留下开启实例。"""
    reports = []
    try:
        for percent in TIERS:
            report = run_tier(percent)
            require(same(report["percent"], percent), "TIER_ORDER")
            reports.append(report)
            require(report["action"] != "CLOSE_REHEARSAL" or percent == 100, "EARLY_CLOSE")
            if report["action"] in ("ROLLBACK", "CLOSE_REHEARSAL"):
                break
            # 一次运行只给一个窗口，未观察完整不得跳档或自动续期。
            require(report["action"] == "ADVANCE" and percent != 100, "WINDOW_INCOMPLETE")
    finally:
        restored = recover()
    return reports, restored
