package com.bkanent.rag.evaluation;

import com.bkanent.common.rag.*;
import com.bkanent.rag.retrieval.PilotScope;
import com.bkanent.rag.retrieval.RagRetrievalService;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;

import static com.bkanent.rag.evaluation.RagDataset.*;
import static org.junit.jupiter.api.Assertions.*;

/** 分档只验证开发组的真实调用分支。重复探针的耗时和数量独立记录，禁止计入独立质量样本。 */
public final class PilotProbe {
    private final RagReplayFixture fixture;
    private final IndexContinuity index;
    private final Path template;
    private final Path dev;
    private final List<Query> queries;
    private final List<Map<String, Object>> observations = new ArrayList<>();

    private PilotProbe(RagReplayFixture fixture, IndexContinuity index, Path template, Path dev) throws Exception {
        this.fixture = fixture;
        this.index = index;
        this.template = template;
        this.dev = dev;
        queries = Arrays.asList(JSON.readValue(dev.resolve("dev/queries.json").toFile(), Query[].class));
    }

    private RagSearchRequest sample(String id) {
        return queries.stream().map(Query::request).filter(q -> q.requestId().equals("dev-" + id))
                .findFirst().orElseThrow();
    }

    private LocalInstance start(RagSearchRequest sample, boolean enabled) throws Exception {
        return new LocalInstance(fixture, index, sample, template, enabled);
    }

    private Map<String, Object> exercise(PilotScope scope, String group, int parity, boolean inject) throws Exception {
        var sample = sample(group + "-11");
        try (var original = start(sample, false); var pilot = start(sample, true)) {
            original.checkSwitch(false);
            pilot.checkSwitch(false);
            for (boolean versioned : List.of(false, true)) {
                var closed = original.client(versioned);
                var active = pilot.client(versioned);
                for (int slot = parity; slot < 100; slot += 2) {
                    boolean selected = scope.selected(slot, sample);
                    assertEquals(slot < scope.percent(), selected);
                    // 同一领域的两次签名调用共用会话分组。第二次只验证路由稳定性。
                    for (int attempt = 1; attempt <= 2; attempt++) {
                        var q = new RagSearchRequest(1, UUID.randomUUID().toString(), SPACE, sample.query(),
                                sample.filters(), sample.recall(), sample.fusion(), sample.semanticRerank(),
                                sample.rerankCandidates(), sample.candidateLimit(), sample.failurePolicy());
                        assertEquals(selected, scope.selected(slot, q));
                        long started = System.nanoTime();
                        var response = (selected ? active : closed).search(q);
                        long duration = System.nanoTime() - started;
                        assertEquals(q.requestId(), response.requestId());
                        assertEquals(q.requestedMode(), response.effectiveMode());
                        assertEquals(selected ? "listing-gap-v1" : "rrf-v1", response.strategyVersion());
                        assertFalse(response.degraded());
                        assertTrue(response.failedStages().isEmpty());
                        observations.add(Map.of("auth", versioned ? "versioned" : "legacy", "slot", slot,
                                "attempt", attempt, "group", group, "strategy", response.strategyVersion(),
                                "elapsedNs", duration, "orderedCandidates", digest(JSON.writeValueAsBytes(response.candidates()))));
                    }
                }
                // 同一会话中单路、不重排和允许降级的请求均旁路。
                for (var excluded : List.of(
                        RagReplayFixture.modeRequest(sample, RagSearchMode.KEYWORD_RERANK, RagFailurePolicy.STRICT),
                        RagReplayFixture.modeRequest(sample, RagSearchMode.HYBRID, RagFailurePolicy.STRICT),
                        RagReplayFixture.modeRequest(sample, RagSearchMode.HYBRID_RERANK, RagFailurePolicy.ALLOW_DEGRADED))) {
                    assertFalse(scope.selected(0, excluded));
                    assertEquals("rrf-v1", closed.search(excluded).strategyVersion());
                }
            }
            return inject ? timeout(pilot, original) : Map.of();
        }
    }

    private Map<String, Object> timeout(LocalInstance pilot, LocalInstance original) throws Exception {
        var slow = new LocalInstance.DelayedBackend();
        pilot.pending = slow;
        int before = pilot.ranks();
        long start = System.nanoTime();
        try {
            var error = assertThrows(RagException.class, () -> pilot.search(true));
            long elapsed = System.nanoTime() - start;
            assertEquals(RagErrorCode.TIMEOUT, error.code());
            assertEquals(0, slow.entered.getCount());
            assertTrue(slow.interrupted.await(2, TimeUnit.SECONDS));
            // 首个异常立即停止向增强实例分派。尚未退出的请求不能改走原路径重试。
            pilot.stop();
            assertEquals("rrf-v1", original.search(true).strategyVersion());
            assertEquals(1, slow.exited.getCount());
            assertFalse(pilot.workers.isTerminated());
            assertTrue(pilot.slots.availablePermits() < 7);
            slow.release.countDown();
            assertTrue(pilot.workers.awaitTermination(5, TimeUnit.SECONDS));
            assertEquals(7, pilot.slots.availablePermits());
            assertEquals(before, pilot.ranks());
            return Map.of("error", error.code(), "elapsedNs", elapsed, "cancelled", true,
                    "returnedSlots", pilot.slots.availablePermits(), "lateReranks", pilot.ranks() - before,
                    "queued", pilot.workers.getQueue().size(), "terminated", pilot.workers.isTerminated());
        } finally {
            slow.release.countDown();
        }
    }

    private Map<String, Object> protectedTraffic() throws Exception {
        // 单独复用 T22 的共享线程池与许可夹具，混合负载不进入档位的合格请求分母。
        var metrics = new TreeMap<String, Object>();
        var steps = new ArrayList<Step>();
        for (int i = 0; i < 100; i++) {
            steps.add(new Step(2 * i + 1, 2, "dev-same-11", "none"));
            steps.add(new Step(2 * i + 2, 2, "private", "none"));
        }
        for (boolean versioned : List.of(false, true)) {
            try (var session = new RagLoadSession(dev, true, versioned)) {
                var traces = session.run(steps);
                var rows = new ArrayList<Map<String, Object>>();
                for (int i = 0; i < traces.size(); i += 2) {
                    var listing = traces.get(i);
                    var memory = traces.get(i + 1);
                    assertEquals("OK", listing.outcome);
                    assertEquals("listing-gap-v1", listing.strategy);
                    assertEquals("OK", memory.outcome);
                    assertEquals("rrf-v1", memory.strategy);
                    rows.add(Map.of("listingNs", listing.get("totalNs"), "memoryNs", memory.get("totalNs"),
                            "permit", memory.get("permit"), "rerank", memory.get("rerank"), "sql", memory.get("sql")));
                }
                session.checkIsolation();
                metrics.put(versioned ? "versioned" : "legacy", rows);
            }
        }
        return metrics;
    }

    private Map<String, Object> run(int percent, boolean inject) throws Exception {
        var scope = new PilotScope(percent);
        var same = sample("same-11");
        try (var closed = start(same, false)) {
            closed.checkSwitch(false);
            if (percent == 5) {
                index.submit(closed.client(false), 1);
                index.apply();
                index.observe(closed.client(true), 1, 1);
                index.submit(closed.client(true), 2);
            }
            // 关闭入口只能创建原路径实例，不能复用会再次开启增强的完整 T25 切换脚本。
            if (percent == 0) {
                assertFalse(scope.selected(0, same));
                return Map.of("auth", closed.dualAuth(), "index", index.observe(closed.client(true), 2, 1));
            }
            assertFalse(scope.selected(0, sample("single-1")));
            var other = new RagSearchRequest(1, "other", "memory.preference", same.query(), same.filters(),
                    same.recall(), same.fusion(), true, same.rerankCandidates(), same.candidateLimit(), RagFailurePolicy.STRICT);
            assertFalse(scope.selected(0, other));
            exercise(scope, "independent", 1, false);
            var protectedMetrics = protectedTraffic();
            var fault = exercise(scope, "same", 0, inject);
            return Map.of("percent", percent, "observations", observations,
                    "fault", fault, "protected", protectedMetrics,
                    "index", index.observe(closed.client(false), 2, 1));
        }
    }

    public static void main(String[] args) throws Exception {
        var classes = Path.of(args[0]).toRealPath();
        assertEquals(classes, Path.of(RagRetrievalService.class.getProtectionDomain().getCodeSource()
                .getLocation().toURI()).toRealPath());
        int percent = Integer.parseInt(args[1]);
        Path backup = Path.of(args[2]), root = Path.of(args[3]), dev = root.resolve("dev-only");
        if (percent == 5) RagDataset.main(new String[]{dev.toString(), "dev"});
        Map<String, Object> result;
        try (var fixture = new RagReplayFixture(dev);
             var index = new IndexContinuity(root, percent == 5, backup.resolve("A-watermarks.json"))) {
            result = new PilotProbe(fixture, index, backup.resolve("rag-service.yaml"), dev)
                    .run(percent, args[4].equals("timeout"));
            index.watermarks();
        }
        JSON.writeValue(root.resolve("stage-" + percent + ".json").toFile(), result);
    }
}
