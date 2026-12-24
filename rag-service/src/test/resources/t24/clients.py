"""在独立进程复用 T19 的关闭路径。只把核对过的客户端摘要和两种授权的断言结果写入回执。"""
import io
import json
from pathlib import Path
import runpy
import subprocess
import sys
import tarfile

HERE = Path(__file__).resolve().parent
TOOLS = runpy.run_path(str(HERE.parent / "t19/run.py"))
AUTH = {"auth-service": ["AuthRagRpcPropertiesTest", "RagPrincipalRpcServiceImplTest"]}
MODULES = (*TOOLS["SUITES"], *AUTH)


def build(work):
    # Auth 自身单测独立运行，不把 Auth 的生产类混入旧消费者或新 RAG 的类路径。
    data = subprocess.check_output(["git", "archive", TOOLS["BASE"], "auth-service/src"], cwd=TOOLS["ROOT"])
    with tarfile.open(fileobj=io.BytesIO(data)) as archive:
        archive.extractall(work, filter="data")
    TOOLS["build"](work, AUTH, "package")
    return [p for p in TOOLS["build"](work, TOOLS["SUITES"], "package") if p]


def validate(frozen, records):
    expected = [f"T19 jar={module} sha256={frozen[module]}" for module in TOOLS["SUITES"]]
    expected += [f"T19 versioned={value} strategy=rrf-v1 listingCalls=2 privateRanks=1 admin=inspect,provision,replay PASS"
                 for value in ("false", "true")]
    TOOLS["check"](records == expected, "LEGACY_RPC_INCOMPLETE")


def replay(work, legacy, paths, frozen):
    # 子进程同时捕获 Java 断言输出，不能用退出码代替两组实际回执。
    (work / "classpath.json").write_text(json.dumps([legacy, paths]), encoding="utf-8")
    result = subprocess.run([sys.executable, "-I", "-B", str(HERE / "clients.py"), str(work)], cwd=TOOLS["ROOT"],
                            stdout=subprocess.PIPE, text=True, encoding="utf-8", errors="replace", timeout=500)
    records = [line for line in result.stdout.splitlines() if line.startswith(("T19 ", "T20 "))]
    TOOLS["check"](result.returncode == 0, "LEGACY_RPC_FAILED")
    validate(frozen, records)
    print(*records, sep="\n", flush=True)
    return records


if __name__ == "__main__":
    scratch = Path(sys.argv[1])
    client, server = json.loads((scratch / "classpath.json").read_text(encoding="utf-8"))
    TOOLS["replay"](scratch, client, server, t20=False)
