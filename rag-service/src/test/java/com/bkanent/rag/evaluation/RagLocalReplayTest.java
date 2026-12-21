package com.bkanent.rag.evaluation;

import com.bkanent.common.rag.*;
import com.bkanent.rag.evaluation.RagDataset.Query;
import com.bkanent.rag.evaluation.RagLocalReplay.*;
import com.bkanent.rag.evaluation.RagOfflineScore.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RagLocalReplayTest {
    private RagReplayFixture fixture;
    private List<Query> queries;
    private RagOfflineScore scorer;
    private Set<String> cases;
    private String manifest;

    @BeforeAll
    void prepare(@TempDir Path dir) throws Exception {
        Path root = dir.resolve("data");
        RagDataset.main(new String[]{root.toString(), "dev"});
        scorer = new RagOfflineScore(root);
        manifest = RagDataset.digest(root.resolve("dev/manifest.json"));
        queries = List.of(RagDataset.JSON.readValue(root.resolve("dev/queries.json").toFile(), Query[].class));
        fixture = new RagReplayFixture(root);
        cases = new HashSet<>();
        for (var scenario : RagDataset.JSON.readValue(root.resolve("dev/compatibility.json").toFile(),
                RagDataset.Scenario[].class)) {
            assertTrue(cases.add(scenario.category() + "/" + scenario.key()));
        }
    }

    @AfterAll
    void close() throws Exception {
        if (fixture != null) fixture.close();
    }

    private List<Sample> round() {
        List<Sample> samples = new ArrayList<>();
        for (Query q : queries) {
            Sample sample = new RagLocalReplay(fixture, Fault.NONE).run(q);
            Trace trace = sample.trace();
            assertEquals(1, trace.keywordCalls());
            assertEquals(1, trace.vectorCalls());
            assertTrue(trace.failures().isEmpty());
            assertEquals(trace.ranking().isEmpty() ? 0 : 1, trace.rerankCalls());
            assertTrue(sample.elapsedNanos() > 0);
            assertEquals(trace.outcomes().get(Stage.RECALL).hits().size(), sample.stages().stream()
                    .filter(s -> s.stage() == RagStage.FUSION).findFirst().orElseThrow().candidateCount());
            assertTrue(trace.ranking().stream().allMatch(r -> r.scoreKind() == RagScoreKind.SEMANTIC_NORMALIZED));
            if (trace.requestId().startsWith("dev-access-")) assertTrue(trace.ranking().isEmpty());
            samples.add(sample);
        }
        return samples;
    }

    @Test
    void repeatDevelopmentGroupWithRealLedgerReads() throws IOException {
        List<Sample> first = round();
        List<Sample> second = round();
        assertEquals(120, first.size());
        // 耗时独立留证，不要求两轮时钟相等。
        List<Trace> traces = first.stream().map(Sample::trace).toList();
        assertEquals(traces, second.stream().map(Sample::trace).toList());
        long reads = traces.stream().mapToLong(Trace::ledgerReads).sum();
        assertTrue(reads > 0);
        // 只有显式传入已核对的生产源码版本才导出，普通单测的占位值不写入报告。
        String source = System.getProperty("rag.replay.sourceSha");
        Map<Stage, Run> runs = new EnumMap<>(Stage.class);
        Map<String, Object> summary = new TreeMap<>();
        Map<Stage, RepeatCheck> repeatChecks = new EnumMap<>(Stage.class);
        summary.put("evidence", "OFFLINE_ONLY");
        summary.put("manifest", manifest);
        summary.put("sourceSha", source);
        summary.put("rerankCallsPerRound", traces.stream().mapToInt(Trace::rerankCalls).sum());
        summary.put("sqlSelectsPerRound", reads);
        summary.put("deterministicRows", traces.size());
        for (Stage stage : List.of(Stage.RECALL, Stage.RERANK, Stage.RETURN)) {
            var outcomes = traces.stream().map(t -> t.outcomes().get(stage)).toList();
            var run = new Run("offline-" + stage, source == null ? "0".repeat(40) : source,
                    manifest, "fixed-adapters-h2-v1", "local-offline", stage, 5, outcomes);
            runs.put(stage, run);
            var repeated = new Run(run.runId() + "-r2", run.sourceSha(), run.dataset(), run.conditions(),
                    run.strategy(), stage, run.k(), second.stream().map(s -> s.trace().outcomes().get(stage)).toList());
            var check = scorer.repeat(run, repeated);
            assertEquals(120, check.count());
            assertTrue(check.differences().isEmpty());
            assertEquals(0, check.secondViolations());
            repeatChecks.put(stage, check);
            var report = scorer.report(run);
            assertEquals(0, report.groups().get("all").violations());
            assertEquals(80, report.groups().get("all").answerable());
            assertEquals(40, report.groups().get("target").answerable());
            summary.put(stage.name(), report.groups());
        }
        summary.put("repeatChecks", repeatChecks);
        if (source == null) return;
        Path target = Path.of("target", "rag-replay");
        Files.createDirectories(target);
        Path run = Files.createTempDirectory(target, "offline-");
        for (Run stage : runs.values()) {
            Path file = run.resolve(stage.runId() + ".json");
            RagDataset.write(file, stage);
            assertEquals(stage, RagDataset.JSON.readValue(file.toFile(), Run.class));
        }
        RagDataset.write(run.resolve("summary.json"), summary);
        RagDataset.write(run.resolve("round-1.json"), first);
        RagDataset.write(run.resolve("round-2.json"), second);
    }

    @Test
    void factorsMustMatchTheirOwnFields() {
        var price = new RagDataset.Evidence("listing:1", "总价", "350", "SUPPORT");
        var area = new RagDataset.Evidence("listing:1", "面积", "70", "SUPPORT");
        assertTrue(RagLocalReplay.supports("总价: 350.0000", price));
        assertFalse(RagLocalReplay.supports("总价: 350.0001", price));
        assertFalse(RagLocalReplay.supports("面积: 170；总价: 370\n房源描述：面积: 70", area));
    }

    @Test
    void threeFactorsCannotBeBorrowedFromOtherHomes() {
        var q = queries.stream().filter(item -> item.request().requestId().equals("dev-unclear-15"))
                .findFirst().orElseThrow();
        Trace trace = new RagLocalReplay(fixture, Fault.NONE).run(q).trace();
        Outcome output = trace.outcomes().get(Stage.RETURN);
        assertEquals(2, output.hits().size());
        assertEquals(3, output.hits().stream().flatMap(hit -> hit.retained().stream()).distinct().count());
        Score score = scorer.score(output, 5);
        assertEquals(2, score.supported());
        assertEquals(3, score.required());
        assertFalse(score.complete());
    }

    private RagSearchRequest request(RagSearchMode mode, RagFailurePolicy failure) {
        var q = queries.stream().filter(item -> item.request().requestId().equals("dev-same-11"))
                .findFirst().orElseThrow().request();
        boolean ranked = mode.name().endsWith("_RERANK");
        boolean keyword = !mode.name().startsWith("VECTOR");
        boolean vector = !mode.name().startsWith("KEYWORD");
        var recall = new RagRecallOptions(keyword && vector, keyword && vector ? null
                : keyword ? RagRecallMode.KEYWORD : RagRecallMode.VECTOR, keyword ? 100 : null, vector ? 100 : null);
        return new RagSearchRequest(1, q.requestId(), q.spaceId(), q.query(), q.filters(), recall,
                q.fusion(), ranked, ranked ? 100 : null, 5, failure).normalized();
    }

    @ParameterizedTest
    @EnumSource(RagSearchMode.class)
    void modesHonorRequestedRoutes(RagSearchMode mode) {
        for (var failure : RagFailurePolicy.values()) {
            var req = request(mode, failure);
            Trace trace = new RagLocalReplay(fixture, Fault.NONE).mode(req).trace();
            for (boolean versioned : List.of(false, true)) {
                String key = "mode/" + mode + "-" + failure + "-" + versioned;
                assertTrue(cases.contains(key), key);
                var auth = new RagReplayAuthorization(versioned);
                var rpc = new RagLocalReplay(fixture, Fault.NONE)
                        .authorized(req, auth, RagReplayAuthorization.Scenario.VALID);
                assertEquals(trace, rpc.trace(), key);
                assertEquals(versioned ? 0 : 2, auth.resolutions(), key);
            }
            assertEquals(mode, trace.requested());
            assertEquals(mode, trace.effective());
            assertEquals(req.recall().keywordCandidates() == null ? 0 : 1, trace.keywordCalls());
            assertEquals(req.recall().vectorCandidates() == null ? 0 : 1, trace.vectorCalls());
            assertEquals(req.semanticRerank() ? 1 : 0, trace.rerankCalls());
            RagScoreKind expected = req.semanticRerank() ? RagScoreKind.SEMANTIC_NORMALIZED
                    : req.recall().hybrid() ? RagScoreKind.RANK_FUSION : RagScoreKind.RANK_SINGLE;
            assertFalse(trace.ranking().isEmpty());
            assertTrue(trace.ranking().stream().allMatch(rank -> expected == rank.scoreKind()));
        }
    }

    @ParameterizedTest
    @EnumSource(value = RagReplayAuthorization.Scenario.class, names = {"TAMPER", "EXPIRED", "WITHDRAW"})
    void rejectInvalidAccessEvenWhenDegradationAllowed(RagReplayAuthorization.Scenario scenario) {
        assertTrue(cases.contains("auth/" + scenario.name().toLowerCase(Locale.ROOT)));
        var req = request(RagSearchMode.HYBRID_RERANK, RagFailurePolicy.ALLOW_DEGRADED);
        boolean withdraw = scenario == RagReplayAuthorization.Scenario.WITHDRAW;
        // 只有旧版需要二次访问身份服务，随请求的版本证明在本地复验。
        for (boolean versioned : withdraw ? List.of(false) : List.of(false, true)) {
            long before = fixture.ledgerReads();
            var auth = new RagReplayAuthorization(versioned);
            var replay = new RagLocalReplay(fixture, Fault.NONE);
            RagException failure = assertThrows(RagException.class, () -> replay.authorized(req, auth, scenario));
            assertEquals(scenario == RagReplayAuthorization.Scenario.EXPIRED
                    ? RagErrorCode.AUTHENTICATION_EXPIRED : RagErrorCode.AUTHENTICATION_FAILED, failure.code());
            assertEquals(withdraw ? 2 : 0, auth.resolutions());
            if (withdraw) assertTrue(fixture.ledgerReads() > before);
            else assertEquals(before, fixture.ledgerReads());
        }
    }

    @ParameterizedTest
    @CsvSource({"min,1,1,1", "max,500,500,200", "empty,100,100,5"})
    void acceptedBoundariesUseSignedSearch(String key, int recall, int pool, int limit) {
        assertTrue(cases.contains("mode/" + key));
        var q = request(RagSearchMode.HYBRID_RERANK, RagFailurePolicy.STRICT);
        boolean empty = "empty".equals(key);
        var req = new RagSearchRequest(1, "dev-mode-" + key, q.spaceId(), empty ? "开发组无此小区" : q.query(),
                q.filters(), new RagRecallOptions(true, null, recall, recall), q.fusion(), true, pool, limit,
                q.failurePolicy()).normalized();
        for (boolean versioned : List.of(false, true)) {
            var auth = new RagReplayAuthorization(versioned);
            var trace = new RagLocalReplay(fixture, Fault.NONE)
                    .authorized(req, auth, RagReplayAuthorization.Scenario.VALID).trace();
            assertEquals(1, trace.keywordCalls());
            assertEquals(1, trace.vectorCalls());
            assertEquals(empty ? 0 : 1, trace.rerankCalls());
            assertEquals(empty, trace.ranking().isEmpty());
            assertTrue(trace.ranking().size() <= limit);
            assertTrue(trace.failures().isEmpty());
            assertEquals(versioned ? 0 : 2, auth.resolutions());
            if (empty) assertEquals(0, trace.ledgerReads());
        }
    }

    @ParameterizedTest
    @CsvSource({"overflow,501,0,100,5", "overflow,0,501,100,5", "overflow,501,100,100,5",
            "overflow,100,501,100,5", "underflow,100,100,100,0", "pool,2,2,5,5"})
    void invalidCountsRejectedBeforeLedger(String key, int keywords, int vectors, int pool, int limit) {
        assertTrue(cases.contains("mode/" + key));
        var q = request(RagSearchMode.HYBRID_RERANK, RagFailurePolicy.STRICT);
        // 保留未规范化的越界参数，交给原版服务校验，避免测试在构造请求时就提前返回。
        boolean hybrid = keywords > 0 && vectors > 0;
        var routes = new RagRecallOptions(hybrid, hybrid ? null : keywords > 0 ? RagRecallMode.KEYWORD : RagRecallMode.VECTOR,
                keywords > 0 ? keywords : null, vectors > 0 ? vectors : null);
        var req = new RagSearchRequest(1, "dev-mode-" + key, q.spaceId(), q.query(), q.filters(),
                routes, q.fusion(), true, pool, limit, q.failurePolicy());
        long reads = fixture.ledgerReads();
        var replay = new RagLocalReplay(fixture, Fault.NONE);
        assertEquals(RagErrorCode.INVALID_ARGUMENT, assertThrows(RagException.class, () -> replay.mode(req)).code());
        assertEquals(reads, fixture.ledgerReads());
    }

    @Test
    void transientFailureRetriesOnlyTheAffectedRoute() {
        var strict = request(RagSearchMode.HYBRID_RERANK, RagFailurePolicy.STRICT);
        Trace trace = new RagLocalReplay(fixture, Fault.TRANSIENT_KEYWORD).mode(strict).trace();
        assertEquals(2, trace.keywordCalls());
        assertEquals(1, trace.vectorCalls());
        assertEquals(1, trace.rerankCalls());
        assertEquals(strict.requestedMode(), trace.effective());
    }

    @Test
    void strictFailureIsDistinctFromDegradedAndLedgerFailureCannotDegrade() {
        var strict = request(RagSearchMode.HYBRID_RERANK, RagFailurePolicy.STRICT);
        var allowed = request(RagSearchMode.HYBRID_RERANK, RagFailurePolicy.ALLOW_DEGRADED);
        assertEquals(RagErrorCode.DEPENDENCY_UNAVAILABLE, assertThrows(RagException.class,
                () -> new RagLocalReplay(fixture, Fault.VECTOR_DOWN).mode(strict)).code());
        Trace degraded = new RagLocalReplay(fixture, Fault.VECTOR_DOWN).mode(allowed).trace();
        assertEquals(2, degraded.vectorCalls());
        assertEquals(RagSearchMode.KEYWORD_RERANK, degraded.effective());
        assertEquals(RagStage.VECTOR, degraded.failures().get(0).stage());
        assertEquals(RagErrorCode.TIMEOUT, assertThrows(RagException.class,
                () -> new RagLocalReplay(fixture, Fault.RERANK_TIMEOUT).mode(strict)).code());
        Trace fused = new RagLocalReplay(fixture, Fault.RERANK_TIMEOUT).mode(allowed).trace();
        assertEquals(RagSearchMode.HYBRID, fused.effective());
        assertEquals(RagScoreKind.RANK_FUSION, fused.ranking().get(0).scoreKind());
        assertEquals(RagErrorCode.DEPENDENCY_UNAVAILABLE, assertThrows(RagException.class,
                () -> new RagLocalReplay(fixture, Fault.LEDGER_DOWN).mode(allowed)).code());
    }
}
