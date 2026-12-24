"""T23 本地采集。只运行已有离线用例，不获取封存数据或操作部署。"""
import argparse
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import re
import shutil
import subprocess
import sys

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[4]
TARGET = ROOT / "rag-service/target"
TOOLS = HERE.parent
RAW = ("cpu.json", "summary.json", *(f"{side}-{i}.json" for side in ("A", "gap") for i in (1, 2, 3)))


def sha(file):
    with file.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def save(file, value):
    with file.open("x", encoding="utf-8") as stream:
        json.dump(value, stream, indent=2, ensure_ascii=False, sort_keys=True, allow_nan=False)


def tree(*paths):
    # 摘要按相对路径与内容计算，排除 Maven 时间戳和绝对工作区名。
    digest = hashlib.sha256()
    for path in paths:
        files = [path] if path.is_file() else sorted(f for f in path.rglob("*") if f.is_file())
        if not files:
            raise RuntimeError("缺少本地制品或配置")
        for file in files:
            digest.update(file.relative_to(ROOT).as_posix().encode() + b"\0" + sha(file).encode())
    return digest.hexdigest()


def git(*args):
    return subprocess.check_output(["git", *args], cwd=ROOT, text=True).strip()


def snapshot():
    if git("status", "--porcelain", "--untracked-files=all", "--", "pom.xml", "common", "rag-service",
           "nacos/rag-service.yaml", ":(exclude)rag-service/src/test/resources/t23"):
        raise RuntimeError("被测源码或回放器与提交不一致")
    return dict(source=git("rev-parse", "HEAD"), branch=git("branch", "--show-current"),
                target=git("rev-parse", "refs/remotes/origin/dev-fix"), targetBranch="dev-fix",
                config=tree(ROOT / "nacos/rag-service.yaml", ROOT / "rag-service/src/main/resources"),
                harness=tree(TOOLS / "t19", TOOLS / "t22", TOOLS / "rag-contract", HERE / "collect.py"))


def run(task, folder, expected):
    if snapshot() != expected:
        raise RuntimeError("回放前版本已改变")
    started = datetime.now(timezone.utc)
    is_matrix = task == "T20"
    script, flag = ("t19", "--t20") if is_matrix else ("t22", "--extended")
    print(task, "START", started.isoformat(), flush=True)
    result = subprocess.run([sys.executable, "-I", "-B", str(TOOLS / script / "run.py"), flag],
                            cwd=ROOT, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, check=False)
    # 仅保存公开的测试计数及指纹，完整日志、请求和临时身份均不进入证据包。
    lines = result.stdout.decode("utf-8", errors="replace").splitlines()
    dev = sorted(set(line[4:] for line in lines if re.fullmatch(r"dev [0-9a-f]{64}", line)))
    receipt = dict(task=task, ticket=folder.name, round=1, requested=expected, actual=snapshot(),
                   start=started.isoformat(), end=datetime.now(timezone.utc).isoformat(),
                   exitCode=result.returncode, manifests=dev, mode="LOCAL_DEV",
                   classes=tree(TARGET / "classes", ROOT / "common/target/classes"))
    if is_matrix:
        receipt["checks"] = [line for line in lines if re.fullmatch(
            r"(?:T19|T20) (?:PASS|baseline=|jar=|tests module=|versioned=)[a-zA-Z0-9 ,=.-]*", line)]
    else:
        roots = [Path(line.removeprefix("T22 output ")) for line in lines if line.startswith("T22 output ")]
        receipt["raw"] = {}
        if len(roots) == 1 and roots[0].resolve().parent == (TARGET / "t22").resolve():
            raw = folder / "load"
            raw.mkdir()
            for name in RAW:
                src = roots[0] / name
                if src.is_file() and not src.is_symlink():
                    shutil.copyfile(src, raw / name)
                    receipt["raw"][name] = sha(raw / name)
        receipt["complete"] = lines.count("T22 LOCAL REPLAY COMPLETE") == 1
    save(folder / (task + ".json"), receipt)
    print(task, "EXIT", result.returncode, receipt["classes"], flush=True)
    return sha(folder / (task + ".json"))


def collect():
    expected = snapshot()
    ticket = "local-" + datetime.now(timezone.utc).strftime("%Y%m%d-%H%M%S-%f")
    folder = TARGET / "t23" / ticket
    folder.mkdir(parents=True)
    print("T23 output", folder, flush=True)
    save(folder / "request.json", dict(ticket=ticket, round=1, mode="LOCAL_DEV", identity=expected))
    # 不调用 T21。开发组与入口联调都不能证明封存质量或真实预算。
    hashes = {"request": sha(folder / "request.json")}
    for task in ("T20", "T22"):
        hashes[task] = run(task, folder, expected)
    save(folder / "manifest.json", hashes)
    print("T23 manifest", sha(folder / "manifest.json"), flush=True)
    return folder


if __name__ == "__main__":
    argparse.ArgumentParser(description=__doc__).parse_args()
    collect()
