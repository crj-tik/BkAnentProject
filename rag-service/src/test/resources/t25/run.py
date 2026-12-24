"""T25 仅本地回切演练。复用 T24 留存的两份包，禁止据此批准环境变更。"""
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
T24 = runpy.run_path(str(HERE.parent / "t24/run.py"))
TOOLS, ART, CLIENTS = (T24[name] for name in ("TOOLS", "ART", "CLIENTS"))
GATE, ROOT, TARGET = (T24[name] for name in ("GATE", "ROOT", "TARGET"))
check, same, read, save, sha, tree = (T24[name] for name in ("check", "same", "read", "save", "sha", "tree"))
STAGES = {"switch": "candidate.jar", "rollback": "A.jar", "restore": "candidate.jar"}
JAVA = "com.bkanent.rag.evaluation."


def preflight(packet, expected, backup, manifest):
    prior, identity = T24["upstream"](packet, expected)
    details = T24["verify"](backup, manifest, prior, identity)
    closed = T24["decision"](details, prior["reasons"])
    check(same(closed, read(backup / "decision.json")) and closed["localChecksPassed"] is True
          and closed["outcome"] == "BLOCKED" and closed["t25Allowed"] is False, "T24_LOCAL_REQUIRED")
    return closed


def build(work, backup, details):
    T24["LOAD"]["original"](work)
    TOOLS["archive"](work)
    paths = {}
    for side, root in (("candidate", ROOT), ("A", work)):
        # 两次编译仅用于核实包内字节并取得测试依赖，不从编译目录运行生产代码。
        tests = TOOLS["build"](root, {"rag-service": [T24["PROBE"]]}, "test")
        artifact = backup / (side + ".jar")
        check(sha(artifact) == details["candidate" if side == "candidate" else "backup"], "JAR_CHANGED")
        paths[side] = ART["classpath"](artifact, root, work / side, tests)
    classes = work / "probe"
    TOOLS["java"]("javac", ["-proc:none", "--release", "17", "-encoding", "UTF-8", "-d", classes,
                             "-cp", os.pathsep.join(paths["candidate"]), *sorted(HERE.glob("*.java"))], work)
    return paths


def launch(work, backup, stage, paths):
    state = work / "state"
    if stage == "switch":
        state.mkdir()
    cp = os.pathsep.join([*paths, str(work / "probe")])
    TOOLS["java"]("java", ["-Dfile.encoding=UTF-8", "-cp", cp, JAVA + "SwitchProbe", paths[0], stage,
                           backup, state], work)
    result = read(state / (stage + ".json"))
    check(result["stage"] == stage, "STAGE_MISMATCH")
    print("T25", stage, "probe OK", flush=True)
    return result


def old_clients(work):
    legacy = CLIENTS["build"](work)
    jars = {m: work / m / "target" / (m + "-1.0.0-SNAPSHOT.jar") for m in CLIENTS["MODULES"]}
    return legacy, jars, {m: sha(file) for m, file in jars.items()}


def resume_clients(work, paths, stage, expected):
    # 重用首个 JVM 编译出的客户端和 RPC 桥。服务端只替换归档包的类路径。
    cp = os.pathsep.join([str(work / "server"), *paths])
    args = ("-Dfile.encoding=UTF-8", "-cp", cp, JAVA + "CurrentProvider",
            work / "client.paths", work / ("client-" + stage), "t19")
    file = work / "resume.args"
    check(all('"' not in str(v) and "\n" not in str(v) for v in args), "INVALID_PATH")
    file.write_text("".join('"' + str(v).replace("\\", "/") + '"\n' for v in args), encoding="utf-8")
    run = subprocess.run([str(TOOLS["java_tools"]() / "java"), "@" + str(file)], cwd=ROOT / "rag-service",
                         stdout=subprocess.PIPE, text=True, encoding="utf-8", errors="replace", timeout=150, check=True)
    records = [line for line in run.stdout.splitlines() if line.startswith(("T19 ", "T20 "))]
    check(records == expected, "CLIENT_REPLAY_DRIFT")
    print("T25", stage, "legacy RPC OK", flush=True)
    return records


def check_auth(observed, reference, enabled=False):
    check(set(observed) == set(GATE["AUTH"]), "AUTH_COVERAGE")
    for mode, row in observed.items():
        GATE["digest"](row["orderedCandidates"])
        check(row["rejectedBeforeAndAfter"] is True, "AUTH_NOT_RECHECKED")
        check(row["strategy"] == ("listing-gap-v1" if enabled else "rrf-v1")
              and same(row["branchesPerRoute"], 5 if enabled else 1), "SWITCH_INEFFECTIVE")
        # 增强只核实接线，关闭后则须逐身份逐项回到 T24 的冻结结果。
        if not enabled:
            check(row["orderedCandidates"] == reference[mode]["orderedCandidates"], "CLOSED_RESULT_DRIFT")


def check_index(row, accepted, applied, watermarks):
    expected = dict(accepted=accepted, keyword=applied, vector=applied, watermarks=watermarks,
                    events=["t25-event-" + str(n) for n in range(1, accepted + 1)],
                    tombstone=accepted == 3, state="APPLIED" if accepted == applied else "ACCEPTED")
    check(same(row, expected), "INDEX_CONTINUITY")


def audit(stages, details, clients):
    check(list(stages) == list(STAGES), "STAGE_ORDER")
    check(set(clients) == set(CLIENTS["MODULES"]), "CLIENT_SET")
    for digest in clients.values():
        GATE["digest"](digest)
    watermarks = details["watermarks"]
    check(details["backup"] != details["candidate"], "SAME_ARTIFACT")
    for name, stage in stages.items():
        check(stage["stage"] == name and stage["jar"] == details["backup" if name == "rollback" else "candidate"],
              "WRONG_ARTIFACT")
        check(stage["watermarks"] == watermarks and stage["dev"] == GATE["DEV"], "DATA_DRIFT")
        check(stage["clients"] == clients, "CLIENT_DRIFT")
        if name == "switch":
            CLIENTS["validate"](clients, stage["rpc"])
        else:
            check(stage["rpc"] == stages["switch"]["rpc"][-2:], "RPC_DRIFT")
    switch, old, restored = stages.values()
    check_auth(switch["enabled"], details["auth"], enabled=True)
    for closed in (switch["initial"], switch["disabled"], old["closed"], restored["closed"]):
        check_auth(closed, details["auth"])
    check(same(switch["drain"], dict(error="TIMEOUT", cancelObserved=True, pendingAtStop=True, terminated=True,
                                      lateReranks=0, queued=0, returnedSlots=7)), "DRAIN_INCOMPLETE")
    check_index(switch["insert"], 1, 1, watermarks)
    for update in (switch["pendingUpdate"], switch["beforeRollback"], old["received"]):
        check_index(update, 2, 1, watermarks)
    check_index(old["applied"], 2, 2, watermarks)
    for delete in (old["pendingDelete"], restored["received"]):
        check_index(delete, 3, 2, watermarks)
    check_index(restored["applied"], 3, 3, watermarks)


def collect(work, folder, backup, details):
    tools = tree(HERE)
    source = T24["git"]("rev-parse", "HEAD")
    paths = build(work, backup, details)
    legacy, jars, frozen = old_clients(work)
    hashes = {}
    stages = {}
    for stage, artifact in STAGES.items():
        side = artifact.removesuffix(".jar")
        row = launch(work, backup, stage, paths[side])
        if stage == "switch":
            rpc = CLIENTS["replay"](work, legacy, paths[side], frozen)
        else:
            rpc = resume_clients(work, paths[side], stage, stages["switch"]["rpc"][-2:])
        current = {module: sha(path) for module, path in jars.items()}
        check(current == frozen, "CLIENT_DRIFT")
        previous = hashes[next(reversed(hashes))] if hashes else details["manifest"]
        stages[stage] = dict(**row, jar=sha(backup / artifact), clients=current, rpc=rpc, previous=previous)
        file = folder / (stage + ".json")
        save(file, stages[stage])
        hashes[stage] = sha(file)
    audit(stages, details, frozen)
    check(tree(HERE) == tools and T24["git"]("rev-parse", "HEAD") == source, "RUN_INPUT_DRIFT")
    save(folder / "manifest.json", dict(source=source, tools=tools, t24=details["manifest"],
                                       t23=details["t23Manifest"], clients=frozen, stages=hashes))
    return sha(folder / "manifest.json")


def verify(folder, expected, details):
    GATE["digest"](expected)
    manifest = read(folder / "manifest.json", expected)
    GATE["digest"](manifest["source"], 40)
    check(manifest["tools"] == tree(HERE) and manifest["t24"] == details["manifest"]
          and manifest["t23"] == details["t23Manifest"], "UPSTREAM_DRIFT")
    check(set(manifest["stages"]) == set(STAGES), "INCOMPLETE_STAGES")
    # 固定顺序串联前一阶段的原始摘要，不能从另一轮借用成功的恢复回执。
    stages = {}
    previous = details["manifest"]
    for name in STAGES:
        digest = manifest["stages"][name]
        GATE["digest"](digest)
        stages[name] = read(folder / (name + ".json"), digest)
        check(stages[name]["previous"] == previous, "BROKEN_SEQUENCE")
        previous = digest
    audit(stages, details, manifest["clients"])
    return dict(manifest=expected, source=manifest["source"], t24=manifest["t24"], watermarks=details["watermarks"],
                candidate=details["candidate"], backup=details["backup"], drain=stages["switch"]["drain"],
                finalIndex=stages["restore"]["applied"], finalStrategy="rrf-v1")


def decision(evidence, reasons):
    result = GATE["decision"]("BLOCKED", [*reasons, "T24_FORMAL_NOT_PASSED", "T25_LIVE_ROLLBACK_MISSING"])
    return dict(**result, mode="LOCAL_ROLLBACK", localChecksPassed=evidence is not None, evidence=evidence,
                formalT24Passed=False, formalT25Passed=False, t25Allowed=False, t26Allowed=False, deployed=False)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("packet", type=Path, help="T23 原始记录")
    parser.add_argument("backup", type=Path, help="T24 留存的制品、模板和原始记录")
    parser.add_argument("--t23", required=True, help="独立保存的 T23 清单摘要")
    parser.add_argument("--t24", required=True, help="独立保存的 T24 清单摘要")
    parser.add_argument("--verify", type=Path, help="只复核已有的 T25 回执")
    parser.add_argument("--manifest", help="独立保存的 T25 清单摘要")
    args = parser.parse_args()
    if (args.verify is None) != (args.manifest is None):
        parser.error("--verify 与 --manifest 须同时使用")
    try:
        packet, backup = args.packet.resolve(strict=True), args.backup.resolve(strict=True)
        prior = preflight(packet, args.t23, backup, args.t24)
        folder, expected = args.verify, args.manifest
        if folder is None:
            day = ROOT / ".work" / date.today().isoformat()
            day.mkdir(parents=True, exist_ok=True)
            folder = TARGET / "t25" / datetime.now(timezone.utc).strftime("local-%Y%m%d-%H%M%S-%f")
            check(day == day.resolve() and folder == folder.resolve(), "INVALID_WORKSPACE")
            folder.mkdir(parents=True)
            print("T25 output", folder, flush=True)
            with tempfile.TemporaryDirectory(prefix="t25-", dir=day) as work:
                expected = collect(Path(work), folder, backup, prior["evidence"])
            check(same(prior, preflight(packet, args.t23, backup, args.t24)), "UPSTREAM_CHANGED")
            print("T25 manifest", expected, flush=True)
        result = decision(verify(folder, expected, prior["evidence"]), prior["reasons"])
        if args.verify is None:
            save(folder / "decision.json", result)
        else:
            check(same(read(folder / "decision.json"), result), "DECISION_DRIFT")
    except (RuntimeError, GATE["Invalid"]) as error:
        result = decision(None, [str(error)])
    except (OSError, ValueError, KeyError, AttributeError, TypeError, IndexError, OverflowError, RecursionError,
            subprocess.SubprocessError, zipfile.BadZipFile):
        result = decision(None, ["BUILD_REPLAY_OR_EVIDENCE_INVALID"])
    print(json.dumps(result, indent=2, sort_keys=True, allow_nan=False))
    return 2 if result["localChecksPassed"] else 3


if __name__ == "__main__":
    raise SystemExit(main())
