package com.bkanent.rag.evaluation;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static com.bkanent.rag.evaluation.RagDataset.*;
import static org.junit.jupiter.api.Assertions.*;

/** 普通回归覆盖故障与恢复。完整三轮只由本地 T22 运行器按冻结次序启动。 */
public class RagLocalLoadTest {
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
        int round = Integer.parseInt(args[1]);
        if (round < 1 || round > 3 || !Set.of("A", "gap").contains(args[0])) throw new IllegalArgumentException();
        Path root = Path.of(args[2]);
        if (!Files.exists(root)) RagDataset.main(new String[]{root.toString(), "dev"});
        Path load = root.resolve("dev/load-" + round + ".json");
        var steps = List.of(JSON.readValue(load.toFile(), Step[].class));
        assertEquals(1000, steps.size());
        var output = args.length == 5 && args[4].equals("memory-only")
                ? List.of() : mixed(root, args[0].equals("gap"), steps);
        JSON.writeValue(Path.of(args[3]).toFile(), Map.of("label", args[0], "round", round,
                "input", RagDataset.digest(load), "samples", output, "memoryOnly", memoryOnly(root, args[0].equals("gap"))));
    }

    private static List<Map<String, Object>> mixed(Path root, boolean enhanced, List<Step> steps) throws Exception {
        var output = new ArrayList<Map<String, Object>>();
        for (boolean versioned : List.of(false, true)) {
            try (var session = new RagLoadSession(root, enhanced, versioned)) {
                // 预热覆盖并发阶梯，使用独立序号且不写入结果。
                session.run(steps.stream().filter(s -> s.injection().equals("none")).limit(520).toList());
                var traces = session.run(steps);
                for (int i = 0; i < steps.size(); i++) {
                    var step = steps.get(i);
                    var trace = traces.get(i);
                    assertOutcome(trace);
                    output.add(Map.of("sequence", step.sequence(), "versioned", versioned,
                            "concurrency", step.concurrency(), "space", step.requestId().equals("private") ? "memory" : "listing",
                            "fault", step.injection(), "outcome", trace.outcome,
                            "strategy", trace.strategy, "metrics", trace.counters));
                }
            }
        }
        return output;
    }

    private static List<Map<String, Object>> memoryOnly(Path root, boolean enhanced) throws Exception {
        // 串行对照在两种混合负载结束后执行，或在全新进程单独执行，结果始终分开计数。
        var isolated = new ArrayList<Map<String, Object>>();
        for (boolean versioned : List.of(false, true)) {
            try (var session = new RagLoadSession(root, enhanced, versioned)) {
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
