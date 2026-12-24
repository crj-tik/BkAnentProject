"""T26 固定批次本地演练。仅读取 T23 至 T25 留存，绝不发布开关或签发试点许可。"""
import argparse
from datetime import date, datetime, timezone
import json
import os
from pathlib import Path
import runpy
import subprocess
import tempfile
import zipfile

HERE = Path(__file__).resolve().parent
MONITOR = runpy.run_path(str(HERE / "monitor.py"))
TIERS = MONITOR["TIERS"]
T25 = runpy.run_path(str(HERE.parent / "t25/run.py"))
TOOLS, CLIENTS, GATE, ROOT, TARGET = (T25[k] for k in ("TOOLS", "CLIENTS", "GATE", "ROOT", "TARGET"))
check, same, read, save, sha, tree = (T25[k] for k in ("check", "same", "read", "save", "sha", "tree"))


def tools_digest():
    return tree(HERE / "monitor.py", HERE / "run.py", HERE / "PilotScope.java", HERE / "PilotProbe.java")


def preflight(packet, backup, previous, t23, t24, t25):
    closed = T25["preflight"](packet, t23, backup, t24)
    receipt = T25["verify"](previous, t25, closed["evidence"])
    prior = T25["decision"](receipt, closed["reasons"])
    check(same(prior, read(previous / "decision.json")) and prior["localChecksPassed"] is True
          and prior["t26Allowed"] is False and prior["outcome"] == "BLOCKED", "T25_LOCAL_REQUIRED")
    return closed["evidence"], prior


def compile_probe(work, paths):
    probe = work / "probe"
    TOOLS["java"]("javac", ["-proc:none", "--release", "17", "-encoding", "UTF-8", "-d", probe,
                             "-cp", os.pathsep.join([*paths, str(probe)]), *sorted(HERE.glob("*.java"))], work)


def probe(work, backup, paths, percent, injection="none"):
    state = work / "state"
    if percent == 5:
        state.mkdir()
    cp = os.pathsep.join([*paths, str(work / "probe")])
    TOOLS["java"]("java", ["-Dfile.encoding=UTF-8", "-cp", cp, T25["JAVA"] + "PilotProbe",
                           paths[0], percent, backup, state, injection], work)
    result = read(state / f"stage-{percent}.json")
    print("T26 signed RPC", percent, "OK", flush=True)
    return result


def validate_recovery(stages, clients, details):
    check(set(stages) == {"closed", "rollback", "restore"} and set(clients) == set(CLIENTS["MODULES"]),
          "INCOMPLETE_RECOVERY")
    for digest in clients.values():
        GATE["digest"](digest)
    closed, old, new = (stages[name] for name in ("closed", "rollback", "restore"))
    CLIENTS["validate"](clients, closed["rpc"])
    watermarks = details["watermarks"]
    T25["check_auth"](closed["auth"], details["auth"])
    T25["check_index"](closed["index"], 2, 1, watermarks)
    check(closed["jar"] == details["candidate"], "WRONG_CLOSED_JAR")
    for stage, name, side in ((old, "rollback", "backup"), (new, "restore", "candidate")):
        check(stage["stage"] == name and stage["jar"] == details[side]
              and stage["dev"] == GATE["DEV"] and stage["watermarks"] == watermarks,
              "RECOVERY_DRIFT")
        check(stage["rpc"] == closed["rpc"][-2:], "OLD_CLIENT_DRIFT")
        T25["check_auth"](stage["closed"], details["auth"])
    T25["check_index"](old["received"], 2, 1, watermarks)
    T25["check_index"](old["applied"], 2, 2, watermarks)
    T25["check_index"](old["pendingDelete"], 3, 2, watermarks)
    T25["check_index"](new["received"], 3, 2, watermarks)
    T25["check_index"](new["applied"], 3, 3, watermarks)


def recover(work, backup, paths, legacy, clients, details):
    # 关闭后不再运行 T25 的开启步骤。保留已有待办，在原文件账本上接续旧包与恢复包。
    current = paths["candidate"]
    closed = probe(work, backup, current, 0)
    T25["check_auth"](closed["auth"], details["auth"])
    T25["check_index"](closed["index"], 2, 1, details["watermarks"])
    rpc = CLIENTS["replay"](work, legacy, current, clients)
    stages = {"closed": dict(**closed, rpc=rpc, jar=sha(backup / "candidate.jar"))}
    for stage, artifact in (("rollback", "A.jar"), ("restore", "candidate.jar")):
        cp = paths[artifact.removesuffix(".jar")]
        row = T25["launch"](work, backup, stage, cp)
        receipts = T25["resume_clients"](work, cp, stage, rpc[-2:])
        stages[stage] = dict(**row, rpc=receipts, jar=sha(backup / artifact))
    validate_recovery(stages, clients, details)
    return stages


def evaluate(percent, scenario, row, details):
    observation = row["signed"]
    T25["check_index"](observation["index"], 2, 1, details["watermarks"])
    measured = MONITOR["signed"](observation, percent, details["auth"])
    check(bool(measured["injectedFault"]) == (scenario == "timeout"), "FAULT_MISMATCH")
    windows = {mode: MONITOR["fixture"](percent, mode, scenario) for mode in GATE["AUTH"]}
    report = MONITOR["assess"](percent, windows, measured)
    check(same(row["candidate"], details["candidate"]), "CANDIDATE_CHANGED")
    return report


def collect(work, folder, backup, details, ticket):
    paths = T25["build"](work, backup, details)
    current = paths["candidate"]
    compile_probe(work, current)
    legacy, jars, clients = T25["old_clients"](work)
    hashes = {}
    previous = ticket["t25"]

    def record(name, row):
        nonlocal previous
        file = folder / (name + ".json")
        save(file, dict(**row, previous=previous))
        previous = hashes[name] = sha(file)

    def run_tier(percent):
        scenario = ticket["scenario"] if percent == ticket["at"] else "complete"
        observed = probe(work, backup, current, percent, scenario)
        row = dict(signed=observed, candidate=sha(backup / "candidate.jar"))
        report = evaluate(percent, scenario, row, details)
        record(str(percent), dict(**row, report=report))
        print("T26", percent, report["action"], report["reasons"], flush=True)
        return report

    def restore():
        stages = recover(work, backup, paths, legacy, clients, details)
        record("recovery", stages)
        return stages

    MONITOR["drive"](run_tier, restore)
    check(all(sha(file) == clients[key] for key, file in jars.items()), "CLIENT_CHANGED")
    check(ticket["tools"] == tools_digest() and ticket["source"] == T25["T24"]["git"]("rev-parse", "HEAD"),
          "INPUT_DRIFT")
    save(folder / "manifest.json", dict(ticket=ticket, hashes=hashes, clients=clients))
    return sha(folder / "manifest.json")


def audit(folder, expected, details, t25):
    GATE["digest"](expected)
    manifest = read(folder / "manifest.json", expected)
    ticket, hashes = manifest["ticket"], manifest["hashes"]
    check(ticket["mode"] == "LOCAL_ONLY" and ticket["t25"] == t25 and ticket["tools"] == tools_digest()
          and ticket["scenario"] in MONITOR["SCENARIOS"] and type(ticket["at"]) is int
          and ticket["at"] in TIERS, "TICKET_DRIFT")
    GATE["digest"](ticket["source"], 40)
    previous = t25
    consumed = set()

    def load(name):
        nonlocal previous
        check(name in hashes and name not in consumed, "MISSING_STAGE")
        GATE["digest"](hashes[name])
        row = read(folder / (name + ".json"), hashes[name])
        check(row.pop("previous") == previous, "STAGE_SPLICE")
        previous = hashes[name]
        consumed.add(name)
        return row

    reports = []
    for percent in TIERS:
        row = load(str(percent))
        scenario = ticket["scenario"] if percent == ticket["at"] else "complete"
        report = evaluate(percent, scenario, row, details)
        check(same(report, row["report"]), "MONITOR_DRIFT")
        reports.append(report)
        if report["action"] != "ADVANCE":
            break
    result = reports[-1]
    complete = ticket["scenario"] == "complete"
    check(result["percent"] == (100 if complete else ticket["at"])
          and result["action"] == ("CLOSE_REHEARSAL" if complete else "ROLLBACK"), "UNEXPECTED_STOP")
    recovery = load("recovery")
    check(consumed == set(hashes), "UNEXPECTED_STAGE")
    validate_recovery(recovery, manifest["clients"], details)
    return dict(manifest=expected, ticket=ticket, stages=[dict(percent=r["percent"], action=r["action"],
                reasons=r["reasons"], signedCalls=r["probe"]["signedCalls"]) for r in reports],
                finalIndex=recovery["restore"]["applied"], recovered=True, finalStrategy="rrf-v1",
                independentQualitySamples=0)


def decision(evidence, reasons):
    blocked = GATE["decision"]("BLOCKED", [*reasons, "T25_FORMAL_NOT_PASSED", "T26_LIVE_WINDOWS_MISSING"])
    return dict(**blocked, mode="LOCAL_ONLY", localChecksPassed=evidence is not None, evidence=evidence,
                formalT24Passed=False, formalT25Passed=False, formalT26Passed=False, t25Allowed=False,
                t26Allowed=False, mergeAllowed=False, deployed=False)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for key in ("packet", "backup", "previous"):
        parser.add_argument(key, type=Path)
    for name in ("t23", "t24", "t25"):
        parser.add_argument("--" + name, required=True, help="采集端单独保存的清单摘要")
    parser.add_argument("--scenario", choices=MONITOR["SCENARIOS"])
    parser.add_argument("--at", type=int, choices=TIERS, help="注入异常的档位")
    parser.add_argument("--verify", type=Path, help="只读复核 T26 原始回执")
    parser.add_argument("--manifest", help="采集端单独保存的 T26 清单摘要")
    args = parser.parse_args()
    if (args.verify is None) != (args.manifest is None) or (args.verify and (args.scenario or args.at)):
        parser.error("复核时仅使用 --verify 与 --manifest，不得更换演练条件")
    try:
        inputs = tuple(p.resolve(strict=True) for p in (args.packet, args.backup, args.previous))
        prior = preflight(*inputs, args.t23, args.t24, args.t25)
        details, previous = prior
        folder, expected = args.verify, args.manifest
        if folder is None:
            day = ROOT / ".work" / date.today().isoformat()
            day.mkdir(parents=True, exist_ok=True)
            folder = TARGET / "t26" / datetime.now(timezone.utc).strftime("local-%Y%m%d-%H%M%S-%f")
            check(day == day.resolve() and folder == folder.resolve(), "INVALID_WORKSPACE")
            folder.mkdir(parents=True)
            print("T26 output", folder, flush=True)
            ticket = dict(mode="LOCAL_ONLY", t25=args.t25, scenario=args.scenario or "timeout", at=args.at or 100,
                          tools=tools_digest(), source=T25["T24"]["git"]("rev-parse", "HEAD"))
            with tempfile.TemporaryDirectory(prefix="t26-", dir=day) as scratch:
                expected = collect(Path(scratch), folder, inputs[1], details, ticket)
            check(same(prior, preflight(*inputs, args.t23, args.t24, args.t25)), "UPSTREAM_CHANGED")
            print("T26 manifest", expected, flush=True)
        result = decision(audit(folder, expected, details, args.t25), previous["reasons"])
        if args.verify is None:
            save(folder / "decision.json", result)
        else:
            check(same(result, read(folder / "decision.json")), "DECISION_DRIFT")
    except (RuntimeError, GATE["Invalid"]) as failure:
        result = decision(None, [str(failure)])
    except (OSError, ValueError, KeyError, AttributeError, TypeError, IndexError, OverflowError, RecursionError,
            subprocess.SubprocessError, zipfile.BadZipFile):
        result = decision(None, ["BUILD_PROBE_OR_EVIDENCE_INVALID"])
    print(json.dumps(result, indent=2, sort_keys=True, allow_nan=False))
    return 2 if result["localChecksPassed"] else 3


if __name__ == "__main__":
    raise SystemExit(main())
