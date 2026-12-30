"""只读复核 2026-12-30 r01 联调，不登录业务账号、不下发模型请求、不能签发 READY。"""
import argparse
import json
import math
from pathlib import Path
import runpy
import sys

B = runpy.run_path(str(Path(__file__).with_name("r01_readback.py")))
D, U, C, P, RUN, LOG, docker, require, h = (B[k] for k in ("D","U","C","P","RUN","LOG","docker","require","h"))
SEAL = "bd96d5f53f91b0183aa2e1ec76db5367aa8fafc86ad901e32a6f70af44ddce85"
ORIGINAL = {
    "build.json": "e2c08d5a6011bd6135f7c0898146e13ed225fe979818e055ca334c0c058a6358",
    "recovery.json": "0ed7c74720ad03cfd6f557ce1cc13fc88280edbd6e32f8a393176e3d79bb0b55",
    "before.json": "f37c020cb7e47c44ae00c18d6f04aa6eba994da4e6313b0096cedcec548a3753",
    "containers-before.json": "7af5e9a16e3175933e8549b63c78e49b0bc4b77dbc1480a5c607737c4f23b648",
}


def check_files(directory, manifest):
    for name, sha in manifest.items():
        file = directory / name
        require(file.resolve().parent == directory.resolve() and file.is_file() and h(file.read_bytes()) == sha,
                "CHANGED_RECEIPT")


def percentiles(values):
    ordered = sorted(values)
    require(ordered and min(ordered) >= 0, "NO_SAMPLES")
    return {f"p{p}": ordered[math.ceil(p*len(ordered)/100)-1] for p in (50,95,99)} | {
        "samples":len(ordered), "max":ordered[-1]}


def model_counts(lines):
    # 计数点是受限 RestClient 拦截器，未观察 HTTP 栈内部的连接尝试。
    calls, refs = {}, set()
    for line in lines:
        kind, *rest = line.split()
        if kind == "SEND":
            n, op, _, sent, *_ = rest
            require(int(n) == len(calls)+1, "SEND_ORDER")
            calls[n] = dict(type=op, sent=int(sent))
        elif kind == "REPLY":
            n, code, received, ns, ref = rest
            require(n in calls and "elapsed" not in calls[n] and code == "200" and ref not in refs, "PHYSICAL_REPLY")
            refs.add(ref)
            calls[n].update(received=int(received), elapsed=int(ns))
    require(calls and len(calls) == len(refs), "UNPAIRED_CALL")
    totals = {}
    for op in sorted({v["type"] for v in calls.values()}):
        rows = [v for v in calls.values() if v["type"] == op]
        totals[op] = dict(ns=percentiles([v["elapsed"] for v in rows]),
                          sent=sum(v["sent"] for v in rows), received=sum(v["received"] for v in rows))
    return totals


def evidence():
    check_files(RUN, {"final-audit.json":SEAL})
    sealed = json.loads((RUN/"final-audit.json").read_bytes())
    check_files(C["DATA"], ORIGINAL)
    check_files(RUN, sealed["links"])

    def one(pattern):
        file, = RUN.glob(pattern)
        require(file.name in sealed["links"], "UNSEALED")
        return json.loads(file.read_bytes())

    require(sealed["status"] == "BLOCKED" and not sealed["approved"] and sealed["formalRuns"] == 0
            and not sealed["budgetFrozen"] and sealed["revision"] == C["REV"], "GATE")
    pilot = one("summary-*.json")
    # JSON 对象的数字键会转成字符串，比较前按相同写出规则规范化。
    require(json.loads(json.dumps(D["summary"]())) == pilot and not pilot["frozen"], "PILOT")
    session = one("session-*.json")
    require(session["role"] == "ADMIN" and session["denied"]["http"] == 401 and not session["additionalCalls"]
            and len(session["positive"]["matches"]) == 1 and not session["authorized"], "SESSION")
    readback = one("readback-*.json")
    require(readback["source"] in pilot["raw"].values() and readback["retrieval"] == "RECORDED_HINTS"
            and readback["ledger"] == sealed["watermark"]["ledger"], "READBACK")
    B["verify"](readback["results"])
    pool = one("pool-1*.json")
    attempt, = [RUN/name for name, sha in sealed["links"].items() if sha == pool["evidence"]]
    lines = attempt.read_text(encoding="ascii").splitlines()
    require(U["audit"](lines) == one("audited-pool.json")["report"]
            and pool["hashes"]["jar"] == sealed["apps"]["rag-service"]["jar"], "POOL")
    require(U["prior"](reserve=False)[0] == sealed["recorded"] + sealed["unassociatedReserve"] == 182, "COUNT")
    listing = [x.split(" ",1)[1] for x in (LOG/"calls.log").read_text().splitlines()]
    metrics = {"listing":model_counts(listing), "memory":model_counts(lines)}
    require(sum(item["ns"]["samples"] for by_op in metrics.values() for item in by_op.values()) == sealed["recorded"],
            "UNACCOUNTED")
    return sealed, dict(window=metrics, pilot=pilot["total"], pilotLatencySeconds=pilot["latency"],
        dispatches=sealed["recorded"], missingReserved=sealed["unassociatedReserve"], metricsFrozen=False,
        role=session["role"], stagesComplete=False, formalRuns=0, R04="PARTIAL", live="BLOCKED")


def check_runtime(sealed):
    current = C["verify"](qwen=True)
    for name in ("apps","config","matrix","providers","registrations","snapshot","storage"):
        require(current[name] == sealed[name], "RUNTIME_" + name)
    cid = P["target"]()[0]
    require(D["watermark"](cid) == sealed["watermark"], "WATERMARK")
    require(not any(U["Q"]["stores"](cid).values()) and not U["PENDING"].exists(), "PRIVATE_TARGET")
    require(P["admin"](b"SELECT COUNT(*) FROM bk_memory.memory_preference_block;"
                       b"SELECT COUNT(*) FROM bk_memory.memory_rag_projection;"
                       b"SELECT COUNT(*) FROM bk_memory.memory_rag_outbox;"
                       b"SELECT COUNT(*) FROM mysql.db WHERE User='r01_t05_memory' AND Lock_tables_priv='Y';")
            == b"0\n0\n0\n0", "RESTORE")
    expected = sealed["inventory"]
    require(C["starts"]() == {name:r["startedAt"] for name,r in expected.items()}, "STARTS")
    rows = json.loads(docker("inspect", *(C["container"](name) for name in expected)))
    for name, row in zip(expected, rows, strict=True):
        require(row["State"]["Health"]["Status"] == "healthy" and not row["State"]["OOMKilled"]
                and row["Id"] == expected[name]["id"] and row["Image"] == expected[name]["image"], "INSTANCE")
    return len(rows)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--runtime", action="store_true")
    args = parser.parse_args()
    try:
        sealed, result = evidence()
        if args.runtime:
            result["healthyContainers"] = check_runtime(sealed)
        print(json.dumps(result, indent=2, sort_keys=True))
    except (OSError, ValueError, KeyError, TypeError, IndexError) as exc:
        print("RECEIPT_CHECK_FAILED", type(exc).__name__, file=sys.stderr)
        sys.exit(1)
    sys.exit(2)  # 证据一致也只能给出阻塞判定。
