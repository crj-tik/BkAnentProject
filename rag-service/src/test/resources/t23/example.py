"""打印纯合成的 T23 判定输入，不读取任何封存集。"""
import argparse
from copy import deepcopy
import json
from pathlib import Path
import runpy

RULES = runpy.run_path(str(Path(__file__).with_name("gate.py")))
HASH = "0" * 64


def examples(task):
    n = {"T20": 24, "T21": 120, "T22": 3000}[task]
    result = dict(selected=n, passed=n, skipped=0, failedTests=0, errors=0, notRun=0,
                  violations=dict.fromkeys(RULES["VIOLATIONS"], 0))
    if task == "T20":
        result.update(modes=12, closedEquivalent=True, oldClients=True, contracts=True, degradation=True,
                      signature=True, revocation=True, permitBeforeRerank=True, domainChanges=True)
    if task == "T21":
        result.update(strategies=list("ABCDEF"), k=5, coverage=HASH, falseComplete=HASH,
                      rankings=HASH, attribution=HASH, nonPilotEquivalent=True, groups={})
        for name in RULES["GROUPS"]:
            available = name not in ("access", "unclear")
            group = dict(n=20, failed=0, answerable=20 if available else 0,
                         recall5=dict(A=.8, F=.79) if available else None,
                         ndcg5=dict(A=.6, F=.6) if available else None)
            if name in ("same", "independent"):
                group["families"] = [dict(id=f"{name}-{i}", n=2, A=1, F=2 if i < 4 else 1)
                                     for i in range(10)]
            result["groups"][name] = group
    if task == "T22":
        result.update(order=["AF", "FA", "AF"], warmupExcluded=True, sameInputs=True, stages=HASH,
                      deadlinesMet=True, used=dict.fromkeys(RULES["COSTS"], 1),
                      faults=dict(es=True, embedding=True, milvus=True, ledger=True,
                                  rerank=True, permit=True, release=True, isolation=True))
        for space, limit in RULES["LIMITS"].items():
            n = 100 if space == "memory" else 900
            base = dict(requests=3*n, p95Ns=10000, p99Ns=20000, errors=0, timeouts=0, rejected=0)
            result[space] = dict(rounds=[n]*3, A=base, F=dict(base, p95Ns=limit*100, p99Ns=limit*200))
    return result


def bundle(retry=False):
    group = "reserve" if retry else "first"
    identity = dict(source=("c" if retry else "a")*40, branch="codex/upgrade-isolated-rag-retrieval",
                    target="b"*40, targetBranch="dev-fix", baseline=RULES["BASE"], auth=list(RULES["AUTH"]),
                    dataset=RULES["DEV"], artifact=("1" if retry else "2")*64, clients=HASH, config=HASH,
                    dictionary=HASH, models=HASH, scoring=HASH, watermarks=HASH,
                    budgetId=RULES["budget_id"](dict.fromkeys(RULES["COSTS"], 1)))
    request = dict(ticket="example-2" if retry else "example-1", round=1, mode="REHEARSAL",
                   parent="example-1" if retry else None, withinScope=True, group=group,
                   correctionsUsed=int(retry), identity=identity, budget=dict.fromkeys(RULES["COSTS"], 1),
                   prerequisites=dict.fromkeys(("T05-DEV", "T05-LIVE", "T13", "T18", "T19"), "PASS"))
    reports = []
    for i, task in enumerate(RULES["TASKS"]):
        hour = 4*int(retry) + i
        reports.append(dict(task=task, ticket=request["ticket"], mode="REHEARSAL", round=1, status="PASS",
                            requested=deepcopy(identity), actual=deepcopy(identity),
                            start=f"2026-01-01T0{hour}:00:00Z", end=f"2026-01-01T0{hour+1}:00:00Z",
                            environment=dict(resource="example", receipt=HASH, before=HASH, after=HASH,
                                             isolated=True, restored=True, contended=False),
                            manifest=RULES["SEALED"][group] if task == "T21" else RULES["DEV"],
                            results={auth: examples(task) for auth in RULES["AUTH"]}))
    return dict(request=request, reports=reports)


def scenario(name):
    first = bundle()
    if name == "pass":
        return [first]
    if name == "blocked":
        first["reports"].pop(1)
        return [first]
    first["reports"][2]["results"]["versioned"]["memory"]["F"]["p99Ns"] += 1
    if name == "correct":
        return [first]
    retry = bundle(True)
    if name == "stop":
        retry["reports"][1]["status"] = "INSUFFICIENT"
    return [first, retry]


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("case", choices=("pass", "blocked", "correct", "retry", "stop"))
    print(json.dumps(scenario(parser.parse_args().case), indent=2))
