"""T19/T20 离线联调。只在临时目录构建冻结的客户端，不安装到本地 Maven 仓库。"""
import argparse
from datetime import date
import hashlib
import io
import os
from pathlib import Path
import shutil
import subprocess
import tarfile
import tempfile
import xml.etree.ElementTree as ET
import zipfile

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[4]
BASE = "b2b838bb7adfc2950cf6f6fca618a9c596b05bc8"
HISTORY = "sql/migrations/20261020_memory_preference_history.sql"
SUITES = {
    "agent-service": ["AgentRagConsumerTest", "AgentRagConsumerWiringTest"],
    "listing-master-service": ["ListingRagFacadeTest", "ListingRagIdentityTest",
                               "RagListingDomainRpcServiceTest", "ListingRagOutboxTest"],
    "memory-service": ["MemoryRagSearchFacadeTest", "MemoryRagSecurityTest",
                       "MemoryRagOutboxDispatcherTest", "MemoryV2RagProjectionServiceTest"],
}
SERVER = {"rag-service": ["RagListingFlowTest", "RagMemoryReplayTest", "RagRpcBoundaryTest"]}
MODULES = ["common", "common-memory", "common-a2a", "a2a-sdk-transport-patch",
           "common-config-manager", "common-skill", *SUITES]


def check(ok, reason):
    if not ok:
        raise RuntimeError(reason)


def build(root, suites, target):
    settings = str(ROOT / ".mvn-settings.xml")
    tests = ",".join(name for items in suites.values() for name in items)
    previous = {p: p.stat().st_mtime_ns for module in suites
                for p in (root / module / "target/surefire-reports").glob("TEST-*.xml")}
    subprocess.run([shutil.which("mvn"), "-o", "-B", "-ntp", "-gs", settings, "-s", settings,
                    "-pl", ",".join(suites), "-am", "-Dsurefire.failIfNoSpecifiedTests=false",
                    "-Dtest=" + tests, target], cwd=root, check=True, timeout=600)
    paths = []
    for module, names in suites.items():
        directory = root / module / "target"
        count = 0
        for name in names:
            reports = list((directory / "surefire-reports").glob("TEST-*." + name + ".xml"))
            check(len(reports) == 1, "缺少唯一测试报告 " + name)
            check(reports[0].stat().st_mtime_ns != previous.get(reports[0]), "测试报告未刷新 " + name)
            suite = ET.parse(reports[0]).getroot()
            check(int(suite.get("tests")) and all(suite.get(k) == "0" for k in ("skipped", "failures", "errors")),
                  "用例失败或跳过 " + name)
            count += int(suite.get("tests"))
            prop = suite.find("./properties/property[@name='java.class.path']")
            paths.extend(prop.get("value").split(os.pathsep))
        print(f"T19 tests module={module} passed={count}", flush=True)
    return list(dict.fromkeys(paths))


def archive(destination):
    data = subprocess.check_output(["git", "archive", BASE, "pom.xml", "*/pom.xml", *MODULES,
                                    "openspec/changes/align-listing-marketing-workflows/contracts",
                                    HISTORY, "nacos", "docker-compose.yml", ".env.example"], cwd=ROOT)
    with tarfile.open(fileobj=io.BytesIO(data)) as tar:
        tar.extractall(destination, filter="data")


def java_tools():
    info = subprocess.run(["java", "-XshowSettings:properties", "-version"], capture_output=True,
                          text=True, errors="replace", check=True)
    home = next(line.split(" = ", 1)[1] for line in info.stderr.splitlines() if "java.home = " in line)
    return Path(home) / "bin"


def java(tool, args, work):
    # 避免 Windows 命令行长度上限。参数文件只含本地路径和编译选项。
    argfile = work / (tool + ".args")
    with argfile.open("w", encoding="utf-8") as out:
        for arg in args:
            check('"' not in str(arg) and "\n" not in str(arg), "参数格式不符")
            out.write('"' + str(arg).replace("\\", "/") + '"\n')
    subprocess.run([str(java_tools() / tool), "@" + str(argfile)], cwd=ROOT / "rag-service",
                   timeout=150, check=True)


def replay(work, legacy, current, t20=False):
    # 旧服务的生产类直接取自冻结版可执行包。测试辅助类和三方依赖取自同一次离线构建。
    for module in SUITES:
        target = work / module / "target"
        jar = target / (module + "-1.0.0-SNAPSHOT.jar")
        with jar.open("rb") as artifact:
            digest = hashlib.file_digest(artifact, "sha256").hexdigest()
        print(f"T19 jar={module} sha256={digest}", flush=True)
        with zipfile.ZipFile(jar) as boot:
            for entry in boot.namelist():
                if entry.startswith("BOOT-INF/classes/"):
                    boot.extract(entry, target)
        unpacked = target / "BOOT-INF" / "classes"
        check(unpacked.is_dir(), "旧服务缺少生产类 " + module)
        legacy[legacy.index(str(target / "classes"))] = str(unpacked)
    legacy.append(str((work / HISTORY).parent))
    common = work / "common/target/common-1.0.0-SNAPSHOT.jar"
    check(str(common) in legacy and str(common) not in current, "公共契约未隔离")
    for name, paths, probe, extra in (("client", legacy, "LegacyConsumers", "LegacyMatrix"),
                                      ("server", current, "CurrentProvider", "ListingTrace")):
        classes = work / name
        classes.mkdir(exist_ok=True)
        java("javac", ["-proc:none", "--release", "17", "-encoding", "UTF-8", "-cp", os.pathsep.join(paths),
                       "-d", classes, HERE / "Wire.java", HERE / (probe + ".java"), HERE / (extra + ".java")], work)
        paths.insert(0, str(classes))
    pathfile = work / "client.paths"
    pathfile.write_text("\n".join(legacy), encoding="utf-8")
    java("java", ["-Dfile.encoding=UTF-8", "-cp", os.pathsep.join(current),
                  "com.bkanent.rag.evaluation.CurrentProvider", pathfile, work / "dev-only",
                  "t20" if t20 else "t19"], work)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--t20", action="store_true", help="先验证 T19 默认路径，再联调增强路径的本地兼容与权限矩阵")
    args = parser.parse_args()
    task = "T20" if args.t20 else "T19"
    day = ROOT / ".work" / date.today().isoformat()
    day.mkdir(parents=True, exist_ok=True)
    check(day.resolve() == day and day.is_relative_to(ROOT), "临时目录必须属于工作树")
    prefix = task.lower() + "-"
    with tempfile.TemporaryDirectory(prefix=prefix, dir=day) as folder:
        work = Path(folder).resolve()
        check(work.parent == day and work.name.startswith(prefix), "临时目录不符")
        print("T19 baseline=" + BASE, flush=True)
        archive(work)
        legacy = build(work, SUITES, "package")
        current = build(ROOT, SERVER, "test")
        replay(work, legacy, current, args.t20)
    print(task + " PASS", flush=True)


if __name__ == "__main__":
    main()
