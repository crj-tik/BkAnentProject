"""T22 本地诊断。离线构建原版 A，同序驱动三个负载轮次，不连接部署环境。"""
import argparse
from collections import Counter
from datetime import date, datetime
import hashlib
import io
import json
import math
import os
from pathlib import Path
import runpy
import shutil
import subprocess
import tarfile
import tempfile
import xml.etree.ElementTree as ET

HERE = Path(__file__).resolve().parent
TOOLS = runpy.run_path(str(HERE.parent / "t19/run.py"))
ROOT, BASE = TOOLS["ROOT"], TOOLS["BASE"]
MODULE = "rag-service"
EVAL = Path(MODULE) / "src/test/java/com/bkanent/rag/evaluation"
REPORT = "target/surefire-reports/TEST-com.bkanent.rag.evaluation.RagLocalLoadTest.xml"
STAGES = ("totalNs", "queueNs", "esNs", "vectorNs", "ledgerNs", "connectNs", "permitNs", "rerankNs")


def require(ok, detail):
    if not ok:
        raise RuntimeError(detail)


def original(work):
    # 与 T05 的离线构建范围一致，原版只叠加当前测试代码和合成契约。
    source = subprocess.check_output(["git", "archive", BASE, "pom.xml", "*/pom.xml", "common/src/main",
                                      "rag-service/src/main", "nacos/rag-service.yaml",
                                      "sql/migrations/20261012_rag_control.sql"], cwd=ROOT)
    with tarfile.open(fileobj=io.BytesIO(source)) as archive:
        archive.extractall(work, filter="data")
    for directory in (EVAL, Path(MODULE) / "src/test/resources/rag-contract"):
        shutil.copytree(ROOT / directory, work / directory)


def build(root, label):
    settings = str(ROOT / ".mvn-settings.xml")
    report = root / MODULE / REPORT
    before = report.stat().st_mtime_ns if report.exists() else None
    subprocess.run([shutil.which("mvn"), "-o", "-B", "-ntp", "-gs", settings, "-s", settings,
                    "-pl", MODULE, "-am", "-Dsurefire.failIfNoSpecifiedTests=false",
                    "-Dt22.enhanced=" + str(label == "gap").lower(), "-Dtest=RagLocalLoadTest", "test"],
                   cwd=root, check=True, timeout=420)
    suite = ET.parse(report).getroot()
    require(before != report.stat().st_mtime_ns and int(suite.get("tests")) > 0
            and all(suite.get(k) == "0" for k in ("skipped", "errors", "failures")), "故障回归未执行或未通过")
    cp = suite.find("./properties/property[@name='java.class.path']").get("value")
    for module in ("common", MODULE):
        require(str(root / module / "target/classes") in cp.split(os.pathsep), "制品目录与测试版本不符")
    return cp


def pct(values):
    if not values:
        return None
    values = sorted(values)
    return [round(values[math.ceil(len(values) * q / 100) - 1] / 1_000_000, 5) for q in (50, 95, 99)]


def summarize(rows):
    # 总体耗时包括失败请求。未触发的阶段不记作零耗时，另列正常流量，防止拒绝掩盖尾延迟。
    metrics = [row["metrics"] for row in rows]
    healthy = [row for row in rows if row["fault"] == "none"]
    outcomes = Counter(r["outcome"] for r in rows)
    totals = Counter()
    for m in metrics:
        totals.update({k: v for k, v in m.items() if not k.endswith("Ns") and k != "routePeak"})
    return dict(n=len(rows), outcomes=dict(outcomes), successful=sum(r["outcome"] == "OK" for r in healthy),
                unexpected=sum(r["outcome"] != "OK" for r in healthy),
                rejectedRate=outcomes["REJECTED"] / len(rows), timeoutRate=outcomes["TIMEOUT"] / len(rows),
                errorRate=(len(rows) - outcomes["OK"]) / len(rows), routePeak=max(m["routePeak"] for m in metrics),
                counts=dict(totals), stages={key: dict(n=sum(key in m for m in metrics),
                    ms=pct([m[key] for m in metrics if key in m])) for key in STAGES},
                normalMs=pct([r["metrics"]["totalNs"] for r in healthy if r["outcome"] == "OK"]))


def report(folder):
    summary = {"baseline": BASE, "percentiles": [50, 95, 99], "rounds": {}, "combined": {},
               "memoryOnly": {}, "reference": {}, "byConcurrency": {}}
    pooled = {"A": [], "gap": []}
    control = {"A": [], "gap": []}
    for number in range(1, 4):
        identities = []
        for label in pooled:
            batch = json.loads((folder / f"{label}-{number}.json").read_text(encoding="utf-8"))
            rows = batch["samples"]
            require((batch["label"], batch["round"]) == (label, number), "制品或轮次不匹配")
            require(len(rows) == 2000, "回放不完整")
            identities.append((batch["input"], [(r["sequence"], r["versioned"], r["fault"],
                                                r["space"], r["concurrency"]) for r in rows]))
            for auth in (False, True):
                group = [r for r in rows if r["versioned"] == auth]
                require([r["sequence"] for r in group] == list(range(1, 1001)), "缺少序号或顺序漂移")
                require(Counter(r["fault"] for r in group) == dict(none=997, es=1, vector=1, rerank=1), "故障配额不符")
                require(sum(r["space"] == "memory" for r in group) == 100, "私有请求配额不符")
                # 部分请求按设计保留旧策略，但每轮都必须实际进入增强路径，避免两边都跑了原版。
                strategies = Counter(r["strategy"] for r in group if r["space"] == "listing" and r["outcome"] == "OK")
                expected = {"rrf-v1"} if label == "A" else {"rrf-v1", "listing-gap-v1"}
                require(set(strategies) == expected, "房源策略未按预期执行")
                require(sum(r["versioned"] == auth for r in batch["memoryOnly"]) == 200, "串行对照缺失")
                summary["rounds"][f"{number}-{label}-{auth}"] = {
                    name: summarize([r for r in group if r["space"] == name]) for name in ("listing", "memory")}
                summary["rounds"][f"{number}-{label}-{auth}"]["listing"]["strategies"] = dict(strategies)
            pooled[label].extend(rows)
            control[label].extend(batch["memoryOnly"])
        require(identities[0] == identities[1], "对照轮次使用了不同输入")
    for label, rows in pooled.items():
        summary["memoryOnly"][label] = summarize(control[label])
        for space in ("listing", "memory"):
            result = summarize([r for r in rows if r["space"] == space])
            summary["combined"][label + "-" + space] = result
            summary["byConcurrency"][label + "-" + space] = {
                str(c): summarize([r for r in rows if r["space"] == space and r["concurrency"] == c])
                for c in (1, 2, 4)}
            print("T22", label, space, result["n"], result["outcomes"],
                  "p50/p95/p99(ms)", result["stages"]["totalNs"]["ms"], "sql", result["counts"]["sql"])
    # 本地代理耗时仅列参考线的差距，不能据此签发正式性能结论。
    for space, limit in (("listing", 1.10), ("memory", 1.05)):
        old, new = [summary["combined"][k + "-" + space] for k in ("A", "gap")]
        ratios = [new["stages"]["totalNs"]["ms"][i] / old["stages"]["totalNs"]["ms"][i] for i in (1, 2)]
        status = "REVIEW" if max(ratios) > limit else "WITHIN_LOCAL_REFERENCE"
        summary["reference"][space] = dict(limit=limit, p95=ratios[0], p99=ratios[1], status=status)
        print("T22", space, status, "P95/P99", *(round(v, 3) for v in ratios))
    (folder / "summary.json").write_text(json.dumps(summary, indent=2), encoding="utf-8")
    require(all(row["unexpected"] == 0 for row in summary["combined"].values()), "正常流量发生拒绝或故障")


def memory_report(folder):
    results = {}
    for label in ("A", "gap"):
        rows = []
        for number in range(1, 4):
            batch = json.loads((folder / f"{label}-{number}.json").read_text(encoding="utf-8"))
            require(not batch["samples"] and (batch["label"], batch["round"]) == (label, number), "独立对照混入其他流量")
            for auth in (True, False):
                require(sum(row["versioned"] == auth for row in batch["memoryOnly"]) == 200, "记忆样本缺失")
            rows.extend(batch["memoryOnly"])
        results[label] = summarize(rows)
        require(results[label]["unexpected"] == 0, "独立记忆请求失败")
        print("T22 isolated", label, results[label]["n"], results[label]["stages"]["totalNs"]["ms"])
    (folder / "isolated.json").write_text(json.dumps(results, indent=2), encoding="utf-8")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--memory-only", action="store_true", help="全新进程只跑记忆串行对照，避免房源负载改变预热状态")
    args = parser.parse_args()
    day = ROOT / ".work" / date.today().isoformat()
    day.mkdir(parents=True, exist_ok=True)
    require(day.resolve() == day and day.is_relative_to(ROOT), "临时目录越界")
    folder = ROOT / MODULE / "target/t22" / datetime.now().strftime("%Y%m%d-%H%M%S-%f")
    folder.mkdir(parents=True)
    print("T22 output", folder, flush=True)
    with tempfile.TemporaryDirectory(prefix="t22-", dir=day) as name:
        work = Path(name).resolve()
        require(work.parent == day and work.name.startswith("t22-"), "临时目录异常")
        original(work)
        paths = {"A": build(work, "A"), "gap": build(ROOT, "gap")}
        for number, order in enumerate((("A", "gap"), ("gap", "A"), ("A", "gap")), 1):
            for label in order:
                print("T22 run", label, number, flush=True)
                file = folder / f"{label}-{number}.json"
                # 相同工作目录和配置模板。每轮独立 JVM，只有经过审核的开发组输入在轮间复用。
                TOOLS["java"]("java", ["-Dfile.encoding=UTF-8", "-cp", paths[label],
                              "com.bkanent.rag.evaluation.RagLocalLoadTest", label, str(number),
                              work / "data", file, "memory-only" if args.memory_only else "mixed"], work)
                expected = hashlib.sha256((work / f"data/dev/load-{number}.json").read_bytes()).hexdigest()
                require(json.loads(file.read_text(encoding="utf-8"))["input"] == expected, "负载摘要漂移")
    if args.memory_only:
        memory_report(folder)
    else:
        report(folder)
    print("T22 LOCAL REPLAY COMPLETE")


if __name__ == "__main__":
    main()
