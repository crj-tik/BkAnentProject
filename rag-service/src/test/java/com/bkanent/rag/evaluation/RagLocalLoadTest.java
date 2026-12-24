package com.bkanent.rag.evaluation;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static com.bkanent.rag.evaluation.RagDataset.*;
import static org.junit.jupiter.api.Assertions.*;

/** 普通回归覆盖故障与恢复。完整三轮只由本地 T22 运行器按冻结次序启动。 */
public class RagLocalLoadTest {
    @Test
    void windowProbesRunBetweenWavesWithoutChangingTheWorkload(@TempDir Path temp) throws Exception {
        var root = temp.resolve("data");
        RagDataset.main(new String[]{root.toString(), "dev"});
        var steps = List.of(JSON.readValue(root.resolve("dev/load-2.json").toFile(), Step[].class));
        boolean enhanced = Boolean.parseBoolean(System.getProperty("t22.enhanced", "true"));
        try (var session = new RagLoadSession(root, enhanced, true, true)) {
            var windows = new WindowRecorder();
            var traces = session.run(Collections.nCopies(2, steps).stream().flatMap(List::stream).toList(), windows::finish);
            assertEquals(2000, traces.size());
            assertEquals(2, windows.rows.size());
            for (int i = 0; i < traces.size(); i++) {
                assertEquals(steps.get(i % 1000).injection(), traces.get(i).fault);
                assertOutcome(traces.get(i));
                if (traces.get(i).fault.equals("none")) assertEquals("OK", traces.get(i).outcome);
            }
            var first = windows.rows.get(0);
            var last = windows.rows.get(1);
            assertTrue(first.wallNs() > 0 && last.wallNs() > 0);
            assertEquals(first.afterNs(), last.beforeNs());
            assertTrue(first.beforeNs() > 0 && last.afterNs() > 0);
        }
    }

    @Test
    void poolReusesConnectionsWithoutSkippingEitherVisibilityCheck(@TempDir Path temp) throws Exception {
        var root = temp.resolve("data");
        RagDataset.main(new String[]{root.toString(), "dev"});
        boolean enhanced = Boolean.parseBoolean(System.getProperty("t22.enhanced", "true"));
        for (boolean pooled : List.of(true, false)) {
            try (var session = new RagLoadSession(root, enhanced, true, pooled)) {
                assertEquals(session.poolSize(), session.connections());
                session.warmLedger(8);
                long before = session.connections();
                var traces = session.run(Collections.nCopies(8, new Step(1, 4, "private", "none")));
                for (var trace : traces) {
                    assertEquals("OK", trace.outcome);
                    assertEquals(2, trace.get("sql"));
                    assertEquals(enhanced ? 1 : 2, trace.get("borrows"));
                    assertEquals(1, trace.get("permit"));
                    assertEquals(1, trace.get("rerank"));
                }
                assertEquals(pooled ? 0 : (enhanced ? 8 : 16), session.connections() - before);
            }
        }
    }

    @Test
    void dependencyFailuresStopAtTheirOwnStageAndRecover(@TempDir Path temp) throws Exception {
        var root = temp.resolve("data");
        RagDataset.main(new String[]{root.toString(), "dev"});
        for (boolean versioned : List.of(false, true)) {
            boolean enhanced = Boolean.parseBoolean(System.getProperty("t22.enhanced", "true"));
            try (var session = new RagLoadSession(root, enhanced, versioned)) {
                var steps = new ArrayList<Step>();
                for (String fault : List.of("es", "embed", "vector", "ledger", "rerank", "permit")) {
                    steps.add(new Step(steps.size() + 1, 1, fault.equals("permit") ? "private" : "dev-same-11", fault));
                    steps.add(new Step(steps.size() + 1, 2, "private", "none"));
                    steps.add(new Step(steps.size() + 1, 2, "dev-same-11", "none"));
                }
                var traces = session.run(steps);
                for (var trace : traces) {
                    assertOutcome(trace);
                    if (trace.fault.equals("none")) assertEquals("OK", trace.outcome);
                }
                if (enhanced) session.checkIsolation();
            }
        }
    }

    private static void assertOutcome(RagLoadTrace trace) {
        if (trace.fault.equals("none")) {
            assertTrue(List.of("OK", "REJECTED").contains(trace.outcome), trace.outcome);
            return;
        }
        assertEquals(switch (trace.fault) {
            case "es", "embed" -> "TIMEOUT";
            case "vector", "permit", "ledger" -> "DEPENDENCY_UNAVAILABLE";
            case "rerank" -> "RERANK_PROTOCOL_ERROR";
            default -> throw new AssertionError(trace.fault);
        }, trace.outcome, trace.fault);
        assertEquals(trace.fault.equals("rerank") ? 1 : 0, trace.get("rerank"));
        switch (trace.fault) {
            case "es" -> assertEquals(1, trace.get("es"));
            case "embed" -> {
                assertEquals(1, trace.get("embed"));
                assertEquals(0, trace.get("milvus"));
            }
            case "vector" -> {
                assertEquals(2, trace.get("milvus"));
                assertEquals(1, trace.get("es"));
            }
            case "ledger" -> assertTrue(trace.get("ledgerNs") > 0);
            case "permit" -> assertEquals(1, trace.get("permit"));
        }
    }

    public static void main(String[] args) throws Exception {
        int processors = Integer.getInteger("t22.processors", 0);
        if (processors > 0) assertEquals(processors, Runtime.getRuntime().availableProcessors(), "进程可用核心数不符");
        int round = Integer.parseInt(args[1]);
        if (round < 1 || round > 3 || !Set.of("A", "gap").contains(args[0])) throw new IllegalArgumentException();
        Path root = Path.of(args[2]);
        if (!Files.exists(root)) RagDataset.main(new String[]{root.toString(), "dev"});
        Path load = root.resolve("dev/load-" + round + ".json");
        var steps = List.of(JSON.readValue(load.toFile(), Step[].class));
        assertEquals(1000, steps.size());
        boolean pooled = !Boolean.getBoolean("t22.direct");
        int preheat = Integer.getInteger("t22.pointWarmup", 0);
        int cycles = Boolean.getBoolean("t22.extended") ? 10 : 1;
        boolean isolated = args.length == 5 && args[4].equals("memory-only");
        if (!isolated) {
            for (int i = 0; i < 64; i++) WindowRecorder.control();
        }
        var startup = new ArrayList<Map<String, Object>>();
        if (!isolated && Boolean.getBoolean("t22.warmService")) {
            warmService(root, args[0].equals("gap"), steps, pooled, startup);
        }
        var ledger = new ArrayList<Map<String, Object>>();
        var output = isolated ? List.of() : mixed(root, args[0].equals("gap"), steps, pooled, preheat, cycles, ledger);
        JSON.writeValue(Path.of(args[3]).toFile(), Map.of("label", args[0], "round", round,
                "input", RagDataset.digest(load), "samples", output, "pooled", pooled, "ledger", ledger,
                "pointWarmup", preheat, "cycles", cycles, "startup", startup,
                "memoryOnly", memoryOnly(root, args[0].equals("gap"), pooled, preheat)));
    }

    private record Jvm(long compile, long gc, long elapsedNs, long processNs) {
        static Jvm sample() {
            var compiler = ManagementFactory.getCompilationMXBean();
            long compile = compiler != null && compiler.isCompilationTimeMonitoringSupported()
                    ? compiler.getTotalCompilationTime() : -1;
            long gc = ManagementFactory.getGarbageCollectorMXBeans().stream()
                    .mapToLong(bean -> Math.max(0, bean.getCollectionTime())).sum();
            long cpu = ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean os
                    ? os.getProcessCpuTime() : -1;
            return new Jvm(compile, gc, System.nanoTime(), cpu);
        }

        Map<String, Long> elapsed() {
            var end = sample();
            return Map.of("compilationMs", compile < 0 ? -1L : end.compile - compile, "gcMs", end.gc - gc,
                    "wallNs", end.elapsedNs - elapsedNs,
                    "processCpuNs", processNs < 0 || end.processNs < 0 ? -1L : end.processNs - processNs);
        }
    }

    private record Window(long startEpochMs, long wallNs, long processCpuNs, long compilationMs, long gcMs,
                          int processors, long beforeNs, long afterNs) { }

    /** KI-430 只在整千次请求之间计量独立工作量，不扣除停顿或据此改写任何延迟。 */
    private static final class WindowRecorder {
        private static volatile long sink;
        private final List<Window> rows = new ArrayList<>();
        private long before = control();
        private Jvm start = Jvm.sample();
        private long epoch = System.currentTimeMillis();

        private static long control() {
            // 固定计算不分配业务对象、不访问线程池或账本。保留中位数以降低单次抢占的影响。
            var samples = new long[5];
            for (int n = 0; n < samples.length; n++) {
                long begin = System.nanoTime();
                long value = 1531;
                for (int i = 1; i <= 200_000; i++) value = (value * 31L + i * 13L) ^ (value >>> 15);
                sink = value;
                samples[n] = System.nanoTime() - begin;
            }
            Arrays.sort(samples);
            return samples[2];
        }

        private void finish() {
            var elapsed = start.elapsed();
            long after = control();
            rows.add(new Window(epoch, elapsed.get("wallNs"), elapsed.get("processCpuNs"),
                    elapsed.get("compilationMs"), elapsed.get("gcMs"),
                    Runtime.getRuntime().availableProcessors(), before, after));
            before = after;
            start = Jvm.sample();
            epoch = System.currentTimeMillis();
        }
    }

    private static void warmService(Path root, boolean enhanced, List<Step> steps, boolean pooled,
                                    List<Map<String, Object>> startup) throws Exception {
        // 两版固定执行相同的启动负载，保留每段统计，禁止按耗时挑选计分起点。测量另建会话。
        for (boolean versioned : List.of(false, true)) {
            try (var session = new RagLoadSession(root, enhanced, versioned, pooled)) {
                for (int cycle = 1; cycle <= 10; cycle++) {
                    var start = Jvm.sample();
                    var traces = session.run(steps);
                    var elapsed = start.elapsed();
                    var memory = new ArrayList<Long>();
                    for (int i = 0; i < traces.size(); i++) {
                        var trace = traces.get(i);
                        assertOutcome(trace);
                        if (trace.fault.equals("none")) assertEquals("OK", trace.outcome);
                        if (steps.get(i).requestId().equals("private")) memory.add(trace.get("totalNs"));
                    }
                    startup.add(Map.of("versioned", versioned, "cycle", cycle, "jvm", elapsed,
                            "requests", traces.size(), "memoryNs", memory));
                }
            }
        }
    }

    private static List<Map<String, Object>> mixed(Path root, boolean enhanced, List<Step> steps, boolean pooled,
                                                  int preheat, int cycles, List<Map<String, Object>> ledger) throws Exception {
        var output = new ArrayList<Map<String, Object>>();
        // 长样本按原顺序完整重复，故障和冷启动后的第一组数据都保留。
        var load = Collections.nCopies(cycles, steps).stream().flatMap(List::stream).toList();
        // 反序对照只交换混合测量块，保留 JVM 启动负载、每块顺序和串行对照。
        boolean first = Boolean.getBoolean("t22.versionedFirst");
        for (boolean versioned : List.of(first, !first)) {
            try (var session = new RagLoadSession(root, enhanced, versioned, pooled)) {
                session.warmLedger(preheat);
                long before = session.pointReads();
                // 预热覆盖并发阶梯，使用独立序号且不写入结果。
                session.run(steps.stream().filter(s -> s.injection().equals("none")).limit(520).toList());
                long start = session.pointReads();
                long opened = session.connections();
                var jvm = Jvm.sample();
                var windows = new WindowRecorder();
                var traces = session.run(load, windows::finish);
                assertEquals(cycles, windows.rows.size(), "千次边界不能落在并发批次中间");
                ledger.add(Map.of("versioned", versioned, "poolSize", session.poolSize(),
                        "jvm", jvm.elapsed(), "windows", windows.rows,
                        "loadWarmupPoints", start - before, "measuredPoints", session.pointReads() - start,
                        "physicalOpens", session.connections() - opened));
                for (int i = 0; i < load.size(); i++) {
                    var step = load.get(i);
                    var trace = traces.get(i);
                    assertOutcome(trace);
                    output.add(Map.of("sequence", step.sequence(), "cycle", 1 + i / steps.size(), "versioned", versioned,
                            "concurrency", step.concurrency(), "space", step.requestId().equals("private") ? "memory" : "listing",
                            "fault", step.injection(), "outcome", trace.outcome,
                            "strategy", trace.strategy, "metrics", trace.counters));
                }
            }
        }
        return output;
    }

    private static List<Map<String, Object>> memoryOnly(Path root, boolean enhanced, boolean pooled, int preheat) throws Exception {
        // 串行对照在两种混合负载结束后执行，或在全新进程单独执行，结果始终分开计数。
        var isolated = new ArrayList<Map<String, Object>>();
        for (boolean versioned : List.of(false, true)) {
            try (var session = new RagLoadSession(root, enhanced, versioned, pooled)) {
                session.warmLedger(preheat);
                var request = new Step(1, 1, "private", "none");
                session.run(Collections.nCopies(250, request));
                for (var trace : session.run(Collections.nCopies(200, request))) {
                    assertEquals("OK", trace.outcome);
                    isolated.add(Map.of("versioned", versioned, "fault", trace.fault,
                            "outcome", trace.outcome, "metrics", trace.counters));
                }
            }
        }
        return isolated;
    }
}
