"""T23 本地判定。只计算建议，严禁以演练结果开启部署或扣减正式复验次数。"""
from datetime import datetime
from fractions import Fraction
from hashlib import sha256
import json
import random
import re

BASE = "b2b838bb7adfc2950cf6f6fca618a9c596b05bc8"
DEV = "56160bc5ce5edfed6eca5cd975408d8c3288302a089dd03b056287f8dba4d277"
SEALED = {"first": "2a3786b24ed314fe073ae867e021caa5d5414e7898bce9973091e4aa4aa572f6",
          "reserve": "761a655667e61d7266df4de566f1196bb2f916a5bdc7ce46c18b0ac10f1c2939"}
AUTH = ("legacy", "versioned")
TASKS = ("T20", "T21", "T22")
GROUPS = ("single", "filter", "same", "independent", "unclear", "access")
LIMITS = {"memory": 105, "listing": 110}
COSTS = ("calls", "bytes", "threads", "sql", "retries", "concurrency")
VIOLATIONS = ("unauthorized", "filter", "stale", "crossObject", "budget", "privateDisclosure")


class Invalid(ValueError):
    pass


def require(condition, reason):
    if not condition:
        raise Invalid(reason)


def count(value, minimum=0):
    require(type(value) is int and value >= minimum, "COUNT_INVALID")
    return value


def digest(value, size=64):
    require(isinstance(value, str) and re.fullmatch("[a-f0-9]{%d}" % size, value), "DIGEST_INVALID")


def token(value):
    require(isinstance(value, str) and re.fullmatch(r"[A-Za-z0-9._-]{1,96}", value), "ID_INVALID")


def budget_id(values):
    require(set(values) == set(COSTS), "T05_BUDGET_INCOMPLETE")
    limits = {name: count(values[name]) for name in COSTS}
    return sha256(json.dumps(limits, sort_keys=True, separators=(",", ":")).encode()).hexdigest()


def same(left, right):
    # Python 的布尔值与整数可相等，核对单号、轮次与版本时不能混用。
    if type(left) is not type(right):
        return False
    if isinstance(left, dict):
        return left.keys() == right.keys() and all(same(left[k], right[k]) for k in left)
    if isinstance(left, list):
        return len(left) == len(right) and all(same(a, b) for a, b in zip(left, right))
    return left == right


def binding(request, row, task):
    require(row["task"] == task and row["ticket"] == request["ticket"]
            and count(row["round"], 1) == count(request["round"], 1), task + "_ORDER_MISMATCH")
    require(same(row["requested"], request["identity"]) and same(row["actual"], request["identity"]),
            task + "_IDENTITY_MISMATCH")
    start, end = (datetime.fromisoformat(row[key]) for key in ("start", "end"))
    require(start.tzinfo and end.tzinfo and start < end, task + "_WINDOW_INVALID")
    return start, end


def decision(outcome, reasons):
    return dict(outcome=outcome, reasons=sorted(set(reasons)), formalT23Passed=False,
                t24Allowed=False, rolloutAllowed=False, formalRetriesConsumed=0)


def performance(space, old, new):
    # 直接用原始纳秒和计数比较，不用四舍五入的倍数或已标注的 PASS。
    n = count(old["requests"], 1)
    require(n == count(new["requests"], 1), "T22_DENOMINATOR")
    for side in (old, new):
        require(count(side["p95Ns"], 1) <= count(side["p99Ns"], 1)
                and count(side["timeouts"]) <= count(side["errors"]) <= n
                and count(side["rejected"]) <= n, "T22_SAMPLE_INVALID")
    failures = ["T22_" + space + "_" + metric for metric in ("p95Ns", "p99Ns")
                if new[metric] * 100 > old[metric] * LIMITS[space]]
    return failures + ["T22_" + space + "_" + key for key in ("timeouts", "errors", "rejected")
                       if new[key] > old[key]]


def no_violations(row):
    require(set(row) == set(VIOLATIONS), "VIOLATION_SET")
    return sum(count(row[k]) for k in VIOLATIONS) == 0


def rate(value):
    require(type(value) in (float, int) and 0 <= value <= 1, "T21_RATE_INVALID")
    return Fraction(str(value))


def quality(metrics):
    """仅接收匿名问题族的配对计数，不读取问题、正文、候选或封存答案。"""
    require(set(metrics["groups"]) == set(GROUPS), "T21_GROUPS")
    failures = []
    families = {}
    baseline_hits = 0
    for name in GROUPS:
        group = metrics["groups"][name]
        require(count(group["n"]) == 20 and count(group["failed"]) <= 20
                and count(group["answerable"]) <= 20, "T21_SAMPLE_INVALID")
        if name in ("same", "independent"):
            require(group["answerable"] == 20, "T21_DENOMINATOR")
        for key in ("recall5", "ndcg5"):
            scores = group[key]
            if scores is None:
                require(name in ("unclear", "access") and group["answerable"] == 0, "T21_MISSING_SCORE")
            else:
                require(group["answerable"] > 0, "T21_EMPTY_DENOMINATOR")
                if rate(scores["A"]) - rate(scores["F"]) > Fraction(1, 100):
                    failures.append("T21_" + name + "_" + key)
        if name not in ("same", "independent"):
            continue
        total = before = after = 0
        for family in group["families"]:
            key = family["id"]
            token(key)
            require(key not in families, "T21_DUPLICATE_FAMILY")
            n = count(family["n"], 1)
            a, f = count(family["A"]), count(family["F"])
            require(max(a, f) <= n, "T21_HIT_COUNT")
            families[key] = (n, f - a)
            total, before, after = total + n, before + a, after + f
        require(total == 20 and after + group["failed"] <= total, "T21_DENOMINATOR")
        baseline_hits += before
        if after < before:
            failures.append("T21_" + name + "_LOSS")
    # D7 两类共 40 题，按族成对重采样。只比较百分位下界与零的关系，分母始终为正。
    pairs = [families[k] for k in sorted(families)]
    gain = sum(delta for _, delta in pairs)
    if baseline_hits > 38:
        failures.append("T21_CEILING")
    if gain * 100 < 5 * 40:
        failures.append("T21_GAIN")
    rng = random.Random(53901)
    totals = []
    for _ in range(10_000):
        sample = rng.choices(pairs, k=len(pairs))
        totals.append(sum(d for _, d in sample) / sum(n for n, _ in sample))
    totals.sort()
    if totals[249] <= 0:
        failures.append("T21_CI_LOWER")
    return failures, dict(gain=gain / 40, lower95=totals[249], upper95=totals[9749])


def evaluate(task, data, budget, summary):
    failures = []
    if not no_violations(data["violations"]):
        failures.append(task + "_HARD_VIOLATION")
    if task == "T20":
        for key in ("closedEquivalent", "oldClients", "contracts", "degradation", "signature", "revocation",
                    "permitBeforeRerank", "domainChanges"):
            if data[key] is not True:
                failures.append("T20_" + key)
        require(count(data["modes"]) == 12, "T20_MATRIX_INCOMPLETE")
    elif task == "T21":
        require(data["strategies"] == list("ABCDEF") and data["k"] == 5, "T21_COMPARISON")
        for key in ("coverage", "falseComplete", "rankings", "attribution"):
            digest(data[key])
        if data["nonPilotEquivalent"] is not True:
            failures.append("T21_NON_PILOT")
        quality_failures, evidence = quality(data)
        summary.update(evidence)
        failures.extend(quality_failures)
    else:
        require(data["order"] == ["AF", "FA", "AF"] and data["warmupExcluded"] is True
                and data["sameInputs"] is True, "T22_COMPARISON")
        for key in ("es", "embedding", "milvus", "ledger", "rerank", "permit", "release", "isolation"):
            if data["faults"][key] is not True:
                failures.append("T22_" + key)
        digest(data["stages"])
        for space in LIMITS:
            group = data[space]
            n = 100 if space == "memory" else 900
            require(same(group["rounds"], [n] * 3) and group["A"]["requests"] == n * 3,
                    "T22_LOAD_INCOMPLETE")
            failures.extend(performance(space, group["A"], group["F"]))
        for key in COSTS:
            if count(data["used"][key]) > count(budget[key]):
                failures.append("T22_BUDGET_" + key)
        if data["deadlinesMet"] is not True:
            failures.append("T22_DEADLINE")
    return failures


def assess(bundle, reserve=False):
    """仅用于合成回执演练。单号轮次不等于使用备用组的次数。"""
    request = bundle["request"]
    token(request["ticket"])
    require(request["mode"] == "REHEARSAL" and request["group"] == ("reserve" if reserve else "first")
            and count(request["correctionsUsed"]) == int(reserve) and (reserve or request["parent"] is None),
            "ATTEMPT_MISMATCH")
    ident = request["identity"]
    require(ident["baseline"] == BASE and ident["targetBranch"] == "dev-fix"
            and ident["branch"] == "codex/upgrade-isolated-rag-retrieval"
            and ident["auth"] == list(AUTH) and ident["dataset"] == DEV, "IDENTITY_INVALID")
    for key in ("source", "target"):
        digest(ident[key], 40)
    for key in ("artifact", "clients", "config", "dictionary", "models", "scoring", "watermarks", "budgetId"):
        digest(ident[key])
    require(budget_id(request["budget"]) == ident["budgetId"], "T05_BUDGET_MISMATCH")
    receipts = bundle["reports"]
    require(type(receipts) is list and len(receipts) == len({r["task"] for r in receipts})
            and all(r["task"] in TASKS for r in receipts), "REPORT_SET_INVALID")
    blocked = [task + "_MISSING" for task in TASKS if not any(r["task"] == task for r in receipts)]
    blocked.extend(task + "_NOT_ACCEPTED" for task in ("T05-DEV", "T05-LIVE", "T13", "T18", "T19")
                   if request["prerequisites"].get(task) != "PASS")
    failures, windows, summary = [], [], {}
    for row in receipts:
        task = row["task"]
        start, end = binding(request, row, task)
        require(row["mode"] == "REHEARSAL", "MIXED_MODES")
        expected = SEALED[request["group"]] if task == "T21" else DEV
        require(row["manifest"] == expected, task + "_MANIFEST")
        env = row["environment"]
        token(env["resource"])
        digest(env["receipt"])
        digest(env["before"])
        digest(env["after"])
        if (env["isolated"] is not True or env["contended"] is not False
                or env["before"] != env["after"] or env["restored"] is not True):
            blocked.append(task + "_ENVIRONMENT")
        for resource, left, right, before in windows:
            if resource == env["resource"]:
                if start < right and left < end:
                    blocked.append("SHARED_WINDOW")
                if before != env["before"]:
                    blocked.append("INITIAL_STATE_CHANGED")
        windows.append((env["resource"], start, end, env["before"]))
        status = row["status"]
        require(status in ("PASS", "FAIL", "PARTIAL", "BLOCKED", "INSUFFICIENT"), "STATUS_INVALID")
        if status in ("PARTIAL", "BLOCKED", "INSUFFICIENT"):
            blocked.append(task + "_" + status)
            continue
        if status == "FAIL":
            failures.append(task + "_FAILED")
            continue
        results = row["results"]
        require(set(results) == set(AUTH), task + "_AUTH_INCOMPLETE")
        for auth in AUTH:
            data = results[auth]
            if count(data["selected"], 1) != count(data["passed"]) or any(
                    count(data[k]) for k in ("skipped", "failedTests", "errors", "notRun")):
                failures.append(task + "_EXECUTION_" + auth)
            require(count(data["selected"]) >= {"T20": 12, "T21": 120, "T22": 3000}[task],
                    task + "_COVERAGE_INCOMPLETE")
            details = {}
            failures.extend(reason + "_" + auth for reason in evaluate(task, data, request["budget"], details))
            if task == "T21":
                summary[auth] = details
    if blocked:
        outcome = "STOP" if reserve else "BLOCKED"
        summary.clear()
    elif any(reason.startswith("T21_CEILING_") for reason in failures):
        outcome = "STOP"
    elif failures:
        outcome = "STOP" if reserve or request["withinScope"] is not True else "CORRECT_ONCE"
    else:
        outcome = "WOULD_ALLOW_T24"
    return {**decision(outcome, blocked + failures), "quality": summary}


def rehearse(attempts):
    # 从首验记录重算剩余机会。只有可修正的首验失败能使用一次备用组，禁止换单重置或跨版拼接。
    if type(attempts) is not list or len(attempts) not in (1, 2):
        return decision("STOP", ["ATTEMPT_LIMIT"])
    try:
        first = assess(attempts[0])
        if len(attempts) == 1:
            return first
        original, retry = (item["request"] for item in attempts)
        require(first["outcome"] == "CORRECT_ONCE" and retry["withinScope"] is True
                and retry["parent"] == original["ticket"] and retry["ticket"] != original["ticket"],
                "RETRY_NOT_AUTHORIZED")
        for field in ("budget", "prerequisites"):
            require(same(original[field], retry[field]), "RETRY_FREEZE_CHANGED")
        for field in ("baseline", "target", "models", "scoring", "clients", "dataset", "auth", "budgetId"):
            require(same(original["identity"][field], retry["identity"][field]), "RETRY_FREEZE_CHANGED")
        require(min(datetime.fromisoformat(r["start"]) for r in attempts[1]["reports"])
                >= max(datetime.fromisoformat(r["end"]) for r in attempts[0]["reports"]), "RETRY_WINDOW_INVALID")
        return {**assess(attempts[1], True), "firstReasons": first["reasons"]}
    except Invalid as error:
        reason = str(error)
    except (AttributeError, TypeError, KeyError, ValueError, OverflowError):
        reason = "MALFORMED_EVIDENCE"
    return decision("STOP" if len(attempts) > 1 else "BLOCKED", [reason])
