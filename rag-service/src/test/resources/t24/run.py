"""T24 默认关闭本地预检。需要已采集的 T23 开发组证据，不提供部署或开关操作。"""
import argparse
from datetime import date, datetime, timezone
import json
import os
from pathlib import Path
import runpy
import shutil
import subprocess
import tempfile
import zipfile

HERE = Path(__file__).resolve().parent
ART = runpy.run_path(str(HERE / "artifacts.py"))
CLIENTS = runpy.run_path(str(HERE / "clients.py"))
T23 = runpy.run_path(str(HERE.parent / "t23/run.py"))
COLLECT, GATE, LOAD = T23["COLLECT"], T23["GATE"], T23["LOAD"]
TOOLS, ROOT, TARGET = LOAD["TOOLS"], COLLECT["ROOT"], COLLECT["TARGET"]
sha, tree, save, git = (COLLECT[name] for name in ("sha", "tree", "save", "git"))
check, read, same = ART["check"], T23["read"], GATE["same"]
TEMPLATE = ROOT / "nacos/rag-service.yaml"
PRODUCTION = ("pom.xml", "rag-service/pom.xml", "common/pom.xml", "rag-service/src/main",
              "common/src/main", "nacos/rag-service.yaml", "sql/migrations/20261012_rag_control.sql")
PENDING = ("T23_FORMAL_NOT_PASSED", "T02_LIVE_MAPPING_AND_FIELDS", "T05_LIVE_LIMITS_AND_RETRIES",
           "ENV_BACKUP_AND_RAG_ONLY_CHANGE", "NACOS_RUNTIME_SOURCE_AND_OVERRIDES",
           "LIVE_RPC_CLIENTS_AND_AUTH", "LIVE_SPACE_ES_MILVUS_MODELS", "LIVE_READ_WRITE_WATERMARKS")
PROBE = "RagClosedDeploymentTest"


def upstream(packet, expected):
    # 重新核对 T20 与 T22，拒绝把合成演练或手填的通过结论作为入口。
    result = T23["review"](packet, expected)
    hashes = read(packet / "manifest.json", expected)
    identity = read(packet / "request.json", hashes["request"])["identity"]
    if (packet / "decision.json").exists():
        check(same(result, read(packet / "decision.json")), "T23_DECISION_DRIFT")
    check(result["mode"] == "LOCAL_DEV" and result["outcome"] == "BLOCKED"
          and result["formalT23Passed"] is False and result["t24Allowed"] is False
          and result["rolloutAllowed"] is False and result["formalRetriesConsumed"] == 0
          and same(result["localChecks"], {"T20": True, "T21": None, "T22": True}), "T23_LOCAL_NOT_VERIFIED")
    return result, identity


def snapshot(identity):
    check(not git("status", "--porcelain", "--untracked-files=all", "--", *PRODUCTION), "DIRTY_PRODUCTION")
    head = git("rev-parse", "HEAD")
    # 后续文档和测试提交单列，绝不改写 T23 单上的源版本。
    check(not git("diff", "--name-only", identity["source"], head, "--", *PRODUCTION), "SOURCE_DRIFT")
    actual = dict(branch=git("branch", "--show-current"), target=git("rev-parse", "refs/remotes/origin/dev-fix"),
                  config=tree(TEMPLATE, ROOT / "rag-service/src/main/resources"),
                  harness=tree(HERE.parent / "t19", HERE.parent / "t22", HERE.parent / "rag-contract",
                               HERE.parent / "t23/collect.py"))
    check(all(identity[k] == v for k, v in actual.items()), "T23_IDENTITY_DRIFT")
    return dict(**actual, head=head, tools=tree(HERE, ROOT / LOAD["EVAL"], HERE.parent / "t23"))


def validate_probe(probe):
    for key in ("before", "after", "dev"):
        GATE["digest"](probe[key])
    check(probe["before"] == probe["after"] and probe["dev"] == GATE["DEV"], "WATERMARK_OR_DATA_DRIFT")
    check(same(probe["spaces"], 33) and probe["es"] == "rag_listing_knowledge_v1"
          and probe["collection"] == "rag_listing_knowledge_sf_bge_m3_v1"
          and probe["scoring"] == "siliconflow-bge-reranker-v2-m3-relevance-v1", "SPACE_DRIFT")
    check(set(probe["auth"]) == set(GATE["AUTH"]), "MISSING_AUTH")
    for row in probe["auth"].values():
        GATE["digest"](row["orderedCandidates"])
        check(row["strategy"] == "rrf-v1" and type(row["pointReads"]) is int
              and row["pointReads"] >= 2 and same(row["pointReads"], row["hits"]), "NOT_LEGACY")
        check(all(same(row[key], 1) for key in ("keywordCalls", "vectorCalls", "reranks")), "ROUTE_OR_RANK_DRIFT")


def probe(side, root, work, output, surefire):
    artifact = output / (side + ".jar")
    shutil.copyfile(root / "rag-service/target" / ART["RAG"], artifact)
    paths = ART["classpath"](artifact, root, work / side, surefire)
    result = output / (side + ".json")
    TOOLS["java"]("java", ["-Dfile.encoding=UTF-8", "-cp", os.pathsep.join(paths),
                          "com.bkanent.rag.evaluation." + PROBE, paths[0], result, work / ("dev-" + side),
                          output / (side + "-watermarks.json"), side], work)
    evidence = read(result)
    validate_probe(evidence)
    print("T24", side, "CLOSED", sha(artifact), flush=True)
    return paths, evidence


def collect(work, output, prior, identity):
    initial = snapshot(identity)
    LOAD["original"](work)
    TOOLS["archive"](work)
    # 同一份受管模板模拟部署前后环境。原版归档中的历史模板不代表目标环境实况。
    shutil.copyfile(TEMPLATE, output / "rag-service.yaml")
    old = TOOLS["build"](work, {"rag-service": [PROBE]}, "package")
    _, before = probe("A", work, work, output, old)
    backup = {name: sha(output / name) for name in ("A.jar", "A.json", "A-watermarks.json", "rag-service.yaml")}
    legacy = CLIENTS["build"](work)
    clients = {module: work / module / "target" / (module + "-1.0.0-SNAPSHOT.jar") for module in CLIENTS["MODULES"]}
    frozen = {module: sha(path) for module, path in clients.items()}
    current = TOOLS["build"](ROOT, {"rag-service": [PROBE, "NacosRagTemplateTest", "RagRpcBoundaryTest"]}, "package")
    classes = (TARGET / "classes", ROOT / "common/target/classes")
    check(tree(*classes) == prior["classes"], "T23_CLASSES_DRIFT")
    paths, after = probe("candidate", ROOT, work, output, current)
    check(same(before, after), "CLOSED_BEHAVIOR_DRIFT")
    check(sha(output / "candidate.jar") != backup["A.jar"], "CANDIDATE_MISSING")
    # 只走 T19 原客户端分支，当前版本化授权下四组 RPC 断言任何一处失败即中止。
    rpc = CLIENTS["replay"](work, legacy, paths, frozen)
    check(frozen == {module: sha(path) for module, path in clients.items()}, "CONSUMER_DRIFT")
    check(backup == {name: sha(output / name) for name in backup}, "BACKUP_DRIFT")
    check(sha(TEMPLATE) == backup["rag-service.yaml"] and tree(*classes) == prior["classes"]
          and sha(TARGET / ART["RAG"]) == sha(output / "candidate.jar")
          and same(initial, snapshot(identity)), "INPUT_DRIFT")
    save(output / "inputs.json", dict(**initial, base=TOOLS["BASE"], clients=frozen, rpc=rpc,
                                     t23=prior["manifest"], candidateClasses=prior["classes"]))
    hashes = {p.name: sha(p) for p in output.iterdir()}
    save(output / "manifest.json", hashes)
    return sha(output / "manifest.json")


def verify(folder, expected, prior, identity):
    hashes = read(folder / "manifest.json", expected)
    check(set(hashes) == {"A.jar", "candidate.jar", "A.json", "candidate.json", "inputs.json", "rag-service.yaml",
                          "A-watermarks.json", "candidate-watermarks.json"},
          "INCOMPLETE_BACKUP")
    for name, digest in hashes.items():
        path = folder / name
        check(path.is_file() and not path.is_symlink() and sha(path) == digest, "EVIDENCE_DRIFT")
    data = read(folder / "inputs.json", hashes["inputs.json"])
    check(data["base"] == TOOLS["BASE"] and data["t23"] == prior["manifest"]
          and data["candidateClasses"] == prior["classes"] and hashes["rag-service.yaml"] == sha(TEMPLATE)
          and all(data[k] == identity[k] for k in ("config", "harness", "branch", "target")), "INPUT_MISMATCH")
    GATE["digest"](data["head"], 40)
    GATE["digest"](data["tools"])
    check(set(data["clients"]) == set(CLIENTS["MODULES"]), "MISSING_CONSUMER")
    for digest in data["clients"].values():
        GATE["digest"](digest)
    CLIENTS["validate"](data["clients"], data["rpc"])
    for name in ("A.jar", "candidate.jar"):
        with zipfile.ZipFile(folder / name) as jar:
            ART["inspect"](jar)
    check(hashes["A.jar"] != hashes["candidate.jar"], "CANDIDATE_MISSING")
    a, b = (read(folder / name, hashes[name]) for name in ("A.json", "candidate.json"))
    validate_probe(a)
    validate_probe(b)
    check(same(a, b), "CLOSED_BEHAVIOR_DRIFT")
    check(hashes["A-watermarks.json"] == a["before"] == hashes["candidate-watermarks.json"], "WATERMARK_DRIFT")
    rows = read(folder / "A-watermarks.json", a["before"])
    check(len(rows) == len({row["DOCUMENT_ID"] for row in rows}) == 120, "WATERMARK_COUNT")
    actual = snapshot(identity)
    check(actual["tools"] == data["tools"], "PROBE_DRIFT")
    return dict(t23Ticket=prior["ticket"], t23Source=prior["source"], t23Manifest=prior["manifest"],
                head=data["head"], target=data["target"], manifest=expected, watermarks=a["before"],
                candidate=hashes["candidate.jar"], backup=hashes["A.jar"], auth=a["auth"])


def decision(details, reasons):
    result = GATE["decision"]("BLOCKED", [*PENDING, *reasons])
    return dict(**result, mode="LOCAL_CLOSED", localChecksPassed=details is not None,
                formalT24Passed=False, t25Allowed=False, deployed=False, evidence=details)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("packet", type=Path, help="T23 本地原始证据目录")
    parser.add_argument("--sha256", required=True, help="T23 采集端清单摘要")
    parser.add_argument("--verify", type=Path, help="仅读取已采集的本地 T24 记录")
    parser.add_argument("--manifest", help="独立保留的 T24 清单摘要")
    args = parser.parse_args()
    if (args.verify is None) != (args.manifest is None):
        parser.error("--verify 与 --manifest 必须同时给出")
    try:
        prior, identity = upstream(args.packet.resolve(strict=True), args.sha256)
        folder, expected = args.verify, args.manifest
        if folder is None:
            day = ROOT / ".work" / date.today().isoformat()
            day.mkdir(parents=True, exist_ok=True)
            check(day.resolve() == day, "INVALID_WORKSPACE")
            folder = TARGET / "t24" / datetime.now(timezone.utc).strftime("local-%Y%m%d-%H%M%S-%f")
            folder.mkdir(parents=True)
            check(folder.resolve() == folder, "INVALID_OUTPUT")
            print("T24 output", folder, flush=True)
            with tempfile.TemporaryDirectory(prefix="t24-", dir=day) as scratch:
                expected = collect(Path(scratch), folder, prior, identity)
            print("T24 manifest", expected, flush=True)
        details = verify(folder, expected, prior, identity)
        result = decision(details, prior["reasons"])
        if args.verify is None:
            save(folder / "decision.json", result)
        elif (folder / "decision.json").exists():
            check(same(read(folder / "decision.json"), result), "T24_DECISION_DRIFT")
    except (RuntimeError, GATE["Invalid"]) as error:
        result = decision(None, [str(error)])
    except (OSError, ValueError, KeyError, AttributeError, TypeError, IndexError, OverflowError, RecursionError,
            subprocess.SubprocessError, zipfile.BadZipFile):
        result = decision(None, ["BUILD_PROBE_OR_EVIDENCE_INVALID"])
    print(json.dumps(result, indent=2, sort_keys=True, allow_nan=False))
    return 2 if result["localChecksPassed"] else 3


if __name__ == "__main__":
    raise SystemExit(main())
