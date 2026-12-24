"""T23 只读复核。review 核对本地采集，rehearse 仅接受匿名合成的三份回执。"""
import argparse
from contextlib import redirect_stdout
from datetime import date
from hashlib import sha256
import io
import json
from pathlib import Path
import re
import runpy
import shutil
import tempfile

HERE = Path(__file__).resolve().parent
COLLECT = runpy.run_path(str(HERE / "collect.py"))
GATE = runpy.run_path(str(HERE / "gate.py"))
LOAD = runpy.run_path(str(HERE.parent / "t22/run.py"))
require, Invalid = GATE["require"], GATE["Invalid"]


def object_fields(pairs):
    obj = dict(pairs)
    require(len(pairs) == len(obj), "DUPLICATE_FIELD")
    return obj


def invalid_number(_):
    raise Invalid("NONFINITE_NUMBER")


def read(path, expected=None):
    require(path.is_file() and not path.is_symlink(), "MISSING_EVIDENCE")
    content = path.read_bytes()
    if expected is not None:
        require(sha256(content).hexdigest() == expected, "DIGEST_MISMATCH")
    return json.loads(content, object_pairs_hook=object_fields, parse_constant=invalid_number)


def matrix(receipt):
    checks = receipt["checks"]
    require(checks[0] == "T19 baseline=" + GATE["BASE"] and checks[-1] == "T20 PASS", "T20_BASELINE")
    for module in (*LOAD["TOOLS"]["SUITES"], "rag-service"):
        require(sum(bool(re.fullmatch("T19 tests module=" + module + r" passed=[1-9][0-9]*", line))
                    for line in checks) == 1, "T20_SUITE")
        if module != "rag-service":
            require(sum(bool(re.fullmatch("T19 jar=" + module + " sha256=[a-f0-9]{64}", line))
                        for line in checks) == 1, "T20_CLIENT")
    for versioned, service in (("false", "rag-service"), ("true", "listing-master-service")):
        require(checks.count(f"T19 versioned={versioned} strategy=rrf-v1 listingCalls=2 privateRanks=1 "
                             "admin=inspect,provision,replay PASS") == 1, "T19_INCOMPLETE")
        require(checks.count(f"T20 versioned={versioned} modes=12 rejectedBeforeRecall=4 gapRequests=6 "
                             f"faults=6 revokedAt={service} PASS") == 1, "T20_INCOMPLETE")
    require(len(checks) == 13, "T20_UNEXPECTED_RECORD")


def replay(folder, receipt):
    require(set(receipt["raw"]) == set(COLLECT["RAW"]), "T22_INCOMPLETE")
    # 在临时副本重算，原始报告不覆盖。超线也保留各空间的原始判定。
    day = COLLECT["ROOT"] / ".work" / date.today().isoformat()
    day.mkdir(parents=True, exist_ok=True)
    require(day.resolve() == day, "WORKSPACE_INVALID")
    with tempfile.TemporaryDirectory(prefix="t23-", dir=day) as tmp:
        scratch = Path(tmp)
        for name in COLLECT["RAW"]:
            src = folder / "load" / name
            require(src.resolve() == folder / "load" / name and src.is_file(), "T22_FILE_INVALID")
            dst = scratch / name
            shutil.copyfile(src, dst)
            require(COLLECT["sha"](dst) == receipt["raw"][name], "T22_HASH_MISMATCH")
        report = scratch / "summary.json"
        saved = read(report)
        require(saved["baseline"] == GATE["BASE"] and saved["cpu"]["mode"] == "system", "T22_BASELINE")
        report.unlink()
        ok = True
        try:
            with redirect_stdout(io.StringIO()):
                LOAD["report"](scratch, cycles=10)
        except RuntimeError:
            ok = False
        require(report.exists() and GATE["same"](saved, read(report)), "T22_RECOMPUTE_MISMATCH")
        for space in GATE["LIMITS"]:
            old, new = (saved["combined"][side + "-" + space] for side in ("A", "gap"))
            if (new["n"] != old["n"] or any(new[key] > old[key] for key in
                    ("rejectedRate", "errorRate", "timeoutRate"))):
                ok = False
        return ok and receipt["complete"] is True and receipt["exitCode"] == 0, saved["reference"]


def review(folder, expected):
    folder = folder.resolve(strict=True)
    GATE["digest"](expected)
    hashes = read(folder / "manifest.json", expected)
    require(set(hashes) == {"request", "T20", "T22"} and not (folder / "T21.json").exists(),
            "LOCAL_REPORT_SET")
    for digest in hashes.values():
        GATE["digest"](digest)
    request = read(folder / "request.json", hashes["request"])
    ident = request["identity"]
    require(request["mode"] == "LOCAL_DEV" and ident["targetBranch"] == "dev-fix"
            and ident["branch"] == "codex/upgrade-isolated-rag-retrieval", "LOCAL_IDENTITY")
    GATE["token"](request["ticket"])
    for key in ("source", "target"):
        GATE["digest"](ident[key], 40)
    for key in ("config", "harness"):
        GATE["digest"](ident[key])
    rows = {}
    previous = None
    for task in ("T20", "T22"):
        row = read(folder / (task + ".json"), hashes[task])
        start, end = GATE["binding"](request, row, task)
        require(previous is None or previous <= start, "LOCAL_WINDOW_OVERLAP")
        previous = end
        require(row["mode"] == "LOCAL_DEV" and row["manifests"] == [GATE["DEV"]], task + "_DATASET")
        GATE["digest"](row["classes"])
        require(type(row["exitCode"]) is int, "EXIT_CODE")
        rows[task] = row
    require(rows["T20"]["classes"] == rows["T22"]["classes"], "CANDIDATE_MISMATCH")
    failures = []
    if rows["T20"]["exitCode"] == 0:
        matrix(rows["T20"])
    else:
        failures.append("T20_FAILED")
    ok, reference = replay(folder, rows["T22"])
    if not ok:
        failures.append("T22_FAILED")
    # 本地回放没有环境交接回执，也绝不接受补入的 T21 分数来解锁部署。
    missing = ["T05_DEV_NOT_ACCEPTED", "T05_LIVE_BUDGET_MISSING", "T13_T18_T19_FORMAL_MISSING",
               "T20_T22_SIMULATED", "T21_SEALED_MISSING", "ISOLATION_RECEIPT_MISSING"]
    result = GATE["decision"]("LOCAL_FAILED" if failures else "BLOCKED", failures + missing)
    return dict(**result, mode="LOCAL_DEV", ticket=request["ticket"], round=request["round"],
                source=ident["source"], target=ident["target"], manifest=expected,
                classes=rows["T20"]["classes"], localChecks={"T20": rows["T20"]["exitCode"] == 0,
                "T21": None, "T22": ok}, load=reference)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    local = sub.add_parser("review")
    local.add_argument("directory", type=Path)
    local.add_argument("--sha256", required=True, help="采集端单独提供的清单摘要")
    demo = sub.add_parser("rehearse")
    demo.add_argument("file", type=Path)
    args = parser.parse_args()
    try:
        if args.command == "review":
            result = review(args.directory, args.sha256)
        else:
            result = dict(mode="REHEARSAL", **GATE["rehearse"](read(args.file)))
    except Invalid as failure:
        result = GATE["decision"]("BLOCKED", [str(failure)])
    except (OSError, AttributeError, KeyError, IndexError, TypeError, ValueError, OverflowError, RecursionError):
        result = GATE["decision"]("BLOCKED", ["MALFORMED_OR_MISSING_EVIDENCE"])
    print(json.dumps(result, indent=2, sort_keys=True, allow_nan=False))
    return {"WOULD_ALLOW_T24": 0, "BLOCKED": 2, "CORRECT_ONCE": 3, "LOCAL_FAILED": 3, "STOP": 4}[result["outcome"]]


if __name__ == "__main__":
    raise SystemExit(main())
