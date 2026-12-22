"""在已核验的 r01 工作台离线构建原版 A，只叠加评测测试源和业务契约。"""
import argparse
import io
import json
import os
from pathlib import Path
import re
import runpy
import subprocess
import tarfile
import time
import xml.etree.ElementTree as ET

bench = runpy.run_path(str(Path(__file__).with_name("r01-workbench.py")))
ROOT, docker, require = (bench[key] for key in ("ROOT", "docker", "require"))
BASE = "b2b838bb7adfc2950cf6f6fca618a9c596b05bc8"
EVAL = "rag-service/src/test/java/com/bkanent/rag/evaluation"
CONTRACT = "rag-service/src/test/resources/rag-contract"
TARGET = "/workspace/rag-service/target"
SUITE = ("RagBusinessContractTest", "RagLocalReplayTest", "RagMemoryReplayTest",
         "RagOfflineScoreTest", "RagBaselineFlowTest", "RagDatasetTest", "RagDevModelsTest")


def git(*args):
    return subprocess.check_output(["git", *args], cwd=ROOT)


def test_sources(sha):
    if sha:
        return git("archive", sha, EVAL, CONTRACT)
    tools = io.BytesIO()
    with tarfile.open(fileobj=tools, mode="w") as archive:
        for directory, pattern in ((EVAL, "*.java"), (CONTRACT, "*.json")):
            for path in sorted((ROOT / directory).glob(pattern)):
                require(path.is_file() and not path.is_symlink(), "Unexpected tool source")
                archive.add(path, arcname=path.relative_to(ROOT).as_posix())
    return tools.getvalue()


def build(cid, work, sha):
    # 不切换工作树，不覆盖工作台 common 缓存。只允许将评测代码放入测试源集。
    base = git("archive", BASE, "pom.xml", "*/pom.xml", "common/src/main", "rag-service/src/main",
               "nacos/rag-service.yaml", "sql/migrations/20261012_rag_control.sql")
    print("A=" + BASE, "directory=" + work, flush=True)
    for data in (base, test_sources(sha)):
        docker("exec", "-i", "-w", work, cid, "tar", "-xf", "-", data=data)
    cmd = ["docker", "exec", "-w", work, cid, "mvn", "-o", "-pl", "rag-service", "-am",
           "-Dsurefire.failIfNoSpecifiedTests=false", "-Dtest=" + ",".join(SUITE), "test"]
    subprocess.run(cmd, check=True, cwd=ROOT, timeout=300)
    total = 0
    module = work + "/rag-service"
    for test in SUITE:
        report = module + "/target/surefire-reports/TEST-com.bkanent.rag.evaluation." + test + ".xml"
        xml = ET.fromstring(docker("exec", cid, "cat", report))
        require(int(xml.get("tests")) > 0 and all(xml.get(k) == "0" for k in ("skipped", "failures", "errors")),
                "Incomplete suite: " + test)
        total += int(xml.get("tests"))
    cp = xml.find("./properties/property[@name='java.class.path']").get("value")
    paths = cp.split(":")
    require(all(work + "/" + p in paths for p in (
        "common/target/classes", "rag-service/target/classes", "rag-service/target/test-classes"))
        and not any("/com/bkanent/" in p for p in paths), "Unexpected baseline classpath")
    print("Original A offline tests=" + str(total), flush=True)
    return module, cp


def permit(record, sha, now):
    require(record.get("task") == "RAG-T05-001" and record.get("base") == BASE and record.get("tools") == sha
            and re.fullmatch(r"[0-9a-f]{40}", sha)
            and re.fullmatch(r"[A-Za-z0-9_-]{1,48}", record.get("window", "")), "Invalid T05 identity")
    require(all(record.get(key) is True for key in ("r01Exclusive", "restoreVerified", "index", "lag", "stale",
                                                   "devExport", "embedding", "rerank", "freeQuota", "twoModes")),
            "Missing T05 authorization")
    limit, end = record.get("maxAttempts"), record.get("expiresEpoch")
    require(type(limit) is int and 1 <= limit <= 1300 and type(end) is int and now < end <= now + 7200,
            "Invalid T05 budget or expiry")
    return ["RAG-T05-001", record["window"], sha, str(limit), str(end),
            "r01-exclusive+restore+index+lag+stale+dev-export+free-models"]


def model_key():
    # 禁止把 .env 或模型凭据交给 Maven、业务替身和普通预检。
    projection = {"services": {"probe": {"image": "scratch", "environment": {"key": "${SILICONFLOW_API_KEY:?}"}}}}
    result = subprocess.run(["docker", "compose", "--env-file", ".env", "-f", "-", "config", "--format", "json"],
                            cwd=ROOT, input=json.dumps(projection).encode(), capture_output=True, timeout=20,
                            env={k: v for k, v in os.environ.items() if k.upper() != "SILICONFLOW_API_KEY"})
    require(result.returncode == 0, "Missing SiliconFlow credentials")
    key = json.loads(result.stdout)["services"]["probe"]["environment"]["key"]
    require(key and key.split() == [key], "Invalid SiliconFlow credentials")
    return (key + "\n").encode()


def execute(cid, module, cp, approval, sha, verify_loaded):
    require(cid == bench["workbench"](), "Workbench changed")
    # 核对同一受限身份。只有完成构建的独立 Java 进程从标准输入接收凭据。
    secret = bench["password"]()
    probe = docker("exec", "-i", cid, "java", "-cp", "/home/ubuntu/.m2/repository/com/mysql/mysql-connector-j/8.4.0/*",
                   "scripts/verification/R01ControlProbe.java", data=secret)
    if verify_loaded:
        require(approval is None and b"rag_document_state rows=120\n" in probe
                and b"rag_index_event rows=140\n" in probe, "Expected the loaded dev ledger")
    else:
        require(probe.count(b" rows=0\n") == 2, "Expected an empty r01 ledger")
    args = ["VERIFY_LOADED" if verify_loaded else "PREFLIGHT"]
    if approval is not None:
        require(git("rev-parse", "HEAD").decode().strip() == sha and not git("status", "--porcelain"),
                "Tools changed during build")
        args = permit(approval, sha, int(time.time()))
        secret += model_key()
    cmd = ["docker", "exec", "-i", "-w", module, cid, "java", "-Xmx384m", "-cp", cp,
           "com.bkanent.rag.evaluation.RagDevBaseline", *args]
    result = subprocess.run(cmd, input=secret, cwd=ROOT, capture_output=True, timeout=7320 if approval else 120)
    for line in result.stdout.splitlines():
        if line.startswith(b"T05 "):
            print(line.decode())
    require(result.returncode == 0, "T05 failed, application logs withheld")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--approval", type=Path, help="仅获准实际写入与双模型回放时指定本次许可记录")
    mode.add_argument("--verify-loaded", action="store_true", help="只读复核已装载的开发组，不传模型凭据")
    args = parser.parse_args()
    path = args.approval
    approval = sha = None
    if path:
        approval = json.loads(path.read_text(encoding="utf-8"))
        sha = git("rev-parse", "HEAD").decode().strip()
        require(isinstance(approval, dict) and not git("status", "--porcelain"), "Expected approved clean tooling")
        permit(approval, sha, int(time.time()))
        bench["main"]()
    cid = bench["workbench"]()
    work = docker("exec", cid, "mktemp", "-d", TARGET + "/t05.XXXXXXXX").decode().strip()
    require(re.fullmatch(re.escape(TARGET) + r"/t05\.[A-Za-z0-9]{8}", work), "Unexpected build path")
    try:
        module, cp = build(cid, work, sha)
        execute(cid, module, cp, approval, sha, args.verify_loaded)
    finally:
        # 仅清理本次预检创建的容器内独立目录。实际窗口的报告和失败现场留供复核。
        if approval is None and docker("exec", cid, "realpath", work).decode().strip() == work:
            docker("exec", cid, "find", work, "-xdev", "-depth", "-delete")


if __name__ == "__main__":
    main()
