"""T22 本地诊断。离线构建原版 A，同序驱动三个负载轮次，不连接部署环境。"""
import argparse
from collections import Counter
from contextlib import ExitStack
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
cpu_scope = runpy.run_path(str(HERE / "cpu_scope.py"))["cpu_scope"]
ROOT, BASE = TOOLS["ROOT"], TOOLS["BASE"]
MODULE = "rag-service"
EVAL = Path(MODULE) / "src/test/java/com/bkanent/rag/evaluation"
REPORT = "target/surefire-reports/TEST-com.bkanent.rag.evaluation.RagLocalLoadTest.xml"
STAGES = ("totalNs", "queueNs", "esNs", "vectorNs", "ledgerNs", "connectNs", "permitNs", "rerankNs")
POINT_WARMUP = 12_000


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


def ranks(values):
    if not values:
        return None
    values = sorted(values)
    return [values[math.ceil(len(values) * q / 100) - 1] for q in (50, 95, 99)]


def pct(values):
    return [round(ns / 1_000_000, 5) for ns in ranks(values)] if values else None


def reference(old, new, percent):
    # 纳秒原值交叉相乘。先转毫秒或四舍五入会漏掉临界超线值。
    require(len(old) == len(new) > 0 and min(old) > 0 and min(new) > 0, "耗时样本缺失或不可比较")
    pairs = list(zip(ranks(old)[1:], ranks(new)[1:]))
    status = "REVIEW" if any(b * 100 > a * percent for a, b in pairs) else "WITHIN_LOCAL_REFERENCE"
    ratios = [b / a for a, b in pairs]
    return dict(limit=percent / 100, p95=ratios[0], p99=ratios[1], status=status)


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


def verify_memory(rows):
    for row in rows:
        m = row["metrics"]
        require(row["outcome"] == "OK" and m.get("sql") == 2 and m.get("permit") == m.get("rerank") == 1,
                "私有记忆必须逐路复核、许可并重排")


def cycle_stats(rows):
    # 只做定位，不剔除整段或单条慢请求。所有分位数均从逐请求明细重算。
    result = {}
    for space in ("listing", "memory"):
        group = [r for r in rows if r["space"] == space]
        ns = [r["metrics"]["totalNs"] for r in group]
        result[space] = dict(n=len(ns), ms=pct(ns),
                             singleMs=pct([r["metrics"]["totalNs"] for r in group if r["concurrency"] == 1]),
                             stages={k: pct([r["metrics"][k] for r in group if k in r["metrics"]])
                                     for k in STAGES if k != "totalNs"})
    return result


def verify_windows(windows, cycles, processors):
    require(len(windows) == cycles, "千次窗口缺失")
    for index, sample in enumerate(windows):
        require(min(sample["wallNs"], sample["beforeNs"], sample["afterNs"], sample["processors"]) > 0,
                "缺少有效的独立计时")
        require(sample["processors"] == processors, "测量期间可用核心数变化")
        if index:
            require(windows[index - 1]["afterNs"] == sample["beforeNs"], "窗口边界漂移")


def report(folder, direct=False, preheat=POINT_WARMUP, cycles=1, warm_service=True, versioned_first=False):
    order = [versioned_first, not versioned_first]
    cpu = json.loads((folder / "cpu.json").read_text(encoding="utf-8"))
    processors = cpu["processors"]
    summary = {"baseline": BASE, "percentiles": [50, 95, 99], "rounds": {}, "combined": {},
               "memoryOnly": {}, "reference": {}, "byConcurrency": {}, "direct": direct, "pointWarmup": preheat,
               "cycles": cycles, "startup": {}, "authOrder": order, "byAuthorization": {}, "cpu": cpu}
    pooled = {"A": [], "gap": []}
    control = {"A": [], "gap": []}
    for number in range(1, 4):
        identities = []
        for label in pooled:
            batch = json.loads((folder / f"{label}-{number}.json").read_text(encoding="utf-8"))
            rows = batch["samples"]
            require((batch["label"], batch["round"]) == (label, number), "制品或轮次不匹配")
            require(batch["pooled"] == (not direct), "账本连接模式不符")
            require(batch["pointWarmup"] == preheat, "账本预热条件不一致")
            startup = batch["startup"]
            expected_startup = [(auth, i) for auth in (False, True) for i in range(1, 11)] if warm_service else []
            require([(s["versioned"], s["cycle"]) for s in startup] == expected_startup
                    and all(s["requests"] == 1000 and len(s["memoryNs"]) == 100 for s in startup),
                    "整链路启动负载不完整")
            summary["startup"][f"{number}-{label}"] = [
                dict(versioned=s["versioned"], cycle=s["cycle"], jvm=s["jvm"], memoryMs=pct(s["memoryNs"]))
                for s in startup]
            require([s["versioned"] for s in batch["ledger"]] == order, "账本连接统计或授权次序异常")
            require(batch["cycles"] == cycles and len(rows) == 2000 * cycles, "回放不完整")
            require(all(r["versioned"] == order[i // (1000 * cycles)] for i, r in enumerate(rows)), "回放授权次序异常")
            identities.append((batch["input"], [(r["sequence"], r["versioned"], r["fault"],
                                                r["space"], r["concurrency"]) for r in rows]))
            for index, auth in enumerate(order):
                group = [r for r in rows if r["versioned"] == auth]
                ledger = dict(batch["ledger"][index])
                timing = ledger.pop("windows")
                if not processors and timing:
                    processors = timing[0]["processors"]
                    cpu["processors"] = processors
                verify_windows(timing, cycles, processors)
                windows = []
                for cycle in range(cycles):
                    part = group[cycle * 1000:(cycle + 1) * 1000]
                    require(all(r["cycle"] == cycle + 1 for r in part)
                            and [r["sequence"] for r in part] == list(range(1, 1001)), "缺少序号或顺序漂移")
                    require(Counter(r["fault"] for r in part) == dict(none=997, es=1, vector=1, rerank=1), "故障配额不符")
                    require(sum(r["space"] == "memory" for r in part) == 100, "私有请求配额不符")
                    windows.append(dict(cycle=cycle + 1, timing=timing[cycle], **cycle_stats(part)))
                require(ledger["poolSize"] == (0 if direct else 10), "连接池大小不符")
                reads = sum(r["metrics"].get("sql", 0) for r in group)
                borrows = sum(r["metrics"].get("borrows", 0) for r in group)
                require(ledger["physicalOpens"] == (borrows if direct else 0), "账本建连计数不符")
                require(all(r["metrics"].get("borrows") == (2 if label == "A" else 1)
                            for r in group if r["space"] == "memory" and r["outcome"] == "OK"), "私有记忆连接借用次数不符")
                require(ledger["measuredPoints"] == (reads if label == "A" else 200 * cycles), "单查计数不符")
                # 部分请求按设计保留旧策略，但每轮都必须实际进入增强路径，避免两边都跑了原版。
                strategies = Counter(r["strategy"] for r in group if r["space"] == "listing" and r["outcome"] == "OK")
                expected = {"rrf-v1"} if label == "A" else {"rrf-v1", "listing-gap-v1"}
                require(set(strategies) == expected, "房源策略未按预期执行")
                require(sum(r["versioned"] == auth for r in batch["memoryOnly"]) == 200, "串行对照缺失")
                summary["rounds"][f"{number}-{label}-{auth}"] = {
                    name: summarize([r for r in group if r["space"] == name]) for name in ("listing", "memory")}
                summary["rounds"][f"{number}-{label}-{auth}"]["listing"]["strategies"] = dict(strategies)
                summary["rounds"][f"{number}-{label}-{auth}"]["ledger"] = ledger
                summary["rounds"][f"{number}-{label}-{auth}"]["windows"] = windows
                summary["rounds"][f"{number}-{label}-{auth}"]["serialMemory"] = summarize(
                    [r for r in batch["memoryOnly"] if r["versioned"] == auth])
            pooled[label].extend(rows)
            control[label].extend(batch["memoryOnly"])
        require(identities[0] == identities[1], "对照轮次使用了不同输入")
    for label, rows in pooled.items():
        verify_memory(control[label])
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
    for space, percent in (("listing", 110), ("memory", 105)):
        old, new = [[r["metrics"]["totalNs"] for r in pooled[k] if r["space"] == space] for k in ("A", "gap")]
        ref = reference(old, new, percent)
        summary["reference"][space] = ref
        for auth in order:
            a, b = [[r["metrics"]["totalNs"] for r in pooled[k] if r["space"] == space and r["versioned"] == auth]
                    for k in ("A", "gap")]
            split = reference(a, b, percent)
            summary["byAuthorization"][f"{space}-{auth}"] = dict(n=len(a), baselineMs=pct(a), enhancedMs=pct(b), **split)
            print("T22", space, "versioned", auth, split["status"], "P95/P99", round(split["p95"], 5), round(split["p99"], 5))
        print("T22", space, ref["status"], "P95/P99", round(ref["p95"], 5), round(ref["p99"], 5))
    (folder / "summary.json").write_text(json.dumps(summary, indent=2), encoding="utf-8")
    for rows in pooled.values():
        verify_memory(r for r in rows if r["space"] == "memory")
    require(all(row["unexpected"] == 0 for row in summary["combined"].values()), "正常流量发生拒绝或故障")
    require(all(row["status"] == "WITHIN_LOCAL_REFERENCE" for row in summary["reference"].values()),
            "混合负载延迟超线，保留明细并停止")


def memory_report(folder, direct, preheat):
    results = {}
    for label in ("A", "gap"):
        rows = []
        for number in range(1, 4):
            batch = json.loads((folder / f"{label}-{number}.json").read_text(encoding="utf-8"))
            require(not batch["samples"] and (batch["label"], batch["round"]) == (label, number), "独立对照混入其他流量")
            require(batch["pooled"] == (not direct) and batch["pointWarmup"] == preheat, "串行对照条件不符")
            for auth in (True, False):
                require(sum(row["versioned"] == auth for row in batch["memoryOnly"]) == 200, "记忆样本缺失")
            rows.extend(batch["memoryOnly"])
        verify_memory(rows)
        results[label] = summarize(rows)
        require(results[label]["unexpected"] == 0, "独立记忆请求失败")
        print("T22 isolated", label, results[label]["n"], results[label]["stages"]["totalNs"]["ms"])
    (folder / "isolated.json").write_text(json.dumps(results, indent=2), encoding="utf-8")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--same-class", action="store_true", help="Windows 仅在最高性能类别的可用核心上做独立对照")
    parser.add_argument("--direct", action="store_true", help="按旧夹具每次读账本新建 H2 连接")
    parser.add_argument("--startup", action="store_true", help="单独复查启动阶段，不先预热整条业务链")
    parser.add_argument("--versioned-first", action="store_true", help="仅交换两种授权的混合测量顺序")
    parser.add_argument("--no-point-warmup", action="store_true", help="仅保持原有 520 次请求预热，诊断单查预热影响")
    load = parser.add_mutually_exclusive_group()
    load.add_argument("--memory-only", action="store_true", help="全新进程只跑记忆串行对照，避免房源负载改变预热状态")
    load.add_argument("--extended", action="store_true", help="每份负载连续执行十遍，每版保留 6000 条记忆样本")
    args = parser.parse_args()
    if args.memory_only and (args.startup or args.versioned_first):
        parser.error("串行对照不执行混合负载")
    preheat = 0 if args.no_point_warmup else POINT_WARMUP
    day = ROOT / ".work" / date.today().isoformat()
    day.mkdir(parents=True, exist_ok=True)
    require(day.resolve() == day and day.is_relative_to(ROOT), "临时目录越界")
    folder = ROOT / MODULE / "target/t22" / datetime.now().strftime("%Y%m%d-%H%M%S-%f")
    folder.mkdir(parents=True)
    print("T22 output", folder, flush=True)
    with tempfile.TemporaryDirectory(prefix="t22-", dir=day) as name, ExitStack() as runtime:
        work = Path(name).resolve()
        require(work.parent == day and work.name.startswith("t22-"), "临时目录异常")
        original(work)
        paths = {"A": build(work, "A"), "gap": build(ROOT, "gap")}
        cpu = runtime.enter_context(cpu_scope(args.same_class))
        (folder / "cpu.json").write_text(json.dumps(cpu, indent=2), encoding="utf-8")
        print("T22 cpu", cpu, flush=True)
        for number, order in enumerate((("A", "gap"), ("gap", "A"), ("A", "gap")), 1):
            for label in order:
                print("T22 run", label, number, flush=True)
                file = folder / f"{label}-{number}.json"
                # 相同工作目录和配置模板。每轮独立 JVM，只有经过审核的开发组输入在轮间复用。
                TOOLS["java"]("java", ["-Dfile.encoding=UTF-8", "-Dt22.direct=" + str(args.direct).lower(),
                              "-Dt22.processors=" + str(cpu["processors"]),
                              "-Dt22.versionedFirst=" + str(args.versioned_first).lower(),
                              "-Dt22.warmService=" + str(not args.startup).lower(),
                              "-Dt22.extended=" + str(args.extended).lower(),
                              "-Dt22.pointWarmup=" + str(preheat), "-cp", paths[label],
                              "com.bkanent.rag.evaluation.RagLocalLoadTest", label, str(number),
                              work / "data", file, "memory-only" if args.memory_only else "mixed"], work)
                expected = hashlib.sha256((work / f"data/dev/load-{number}.json").read_bytes()).hexdigest()
                require(json.loads(file.read_text(encoding="utf-8"))["input"] == expected, "负载摘要漂移")
    if args.memory_only:
        memory_report(folder, args.direct, preheat)
    else:
        report(folder, args.direct, preheat, 10 if args.extended else 1, not args.startup, args.versioned_first)
    print("T22 LOCAL REPLAY COMPLETE")


if __name__ == "__main__":
    main()
