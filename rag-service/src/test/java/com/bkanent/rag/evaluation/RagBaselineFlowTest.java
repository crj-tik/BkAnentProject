package com.bkanent.rag.evaluation;

import com.bkanent.common.rag.*;
import com.bkanent.rag.evaluation.RagBaselineFlow.Step;
import com.bkanent.rag.evaluation.RagBaselineFlow.Stored;
import com.bkanent.rag.index.*;
import com.bkanent.rag.rerank.RerankValidator;
import com.bkanent.rag.retrieval.RagRetrievalService;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.stream.IntStream;

import static com.bkanent.rag.evaluation.RagDataset.*;
import static org.junit.jupiter.api.Assertions.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RagBaselineFlowTest {
    private final RagDevCaller caller = new RagDevCaller();
    private final Sink es = new Sink(IndexSink.Backend.KEYWORD);
    private final Sink vector = new Sink(IndexSink.Backend.VECTOR);
    private final RagBaselineFlow.Stores stores = route -> route == RagRecallMode.KEYWORD ? es.rows : vector.rows;
    private Path root;
    private RagRetrievalService retrieval;
    private RagReplayFixture fixture;
    private Connection lifetime;
    private RagIndexService ledger;
    private RagIndexWorker worker;

    private static final class Sink implements IndexSink {
        final Map<String, Stored> rows = new HashMap<>();
        final Backend backend;
        boolean blocked;
        Sink(Backend backend) { this.backend = backend; }
        @Override public Backend backend() { return backend; }
        @Override public void upsert(IndexDocument doc) {
            if (blocked) throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
            rows.put(doc.documentId(), new Stored(doc.revision(), doc.contentHash()));
        }
        @Override public void delete(IndexDocument doc) { rows.remove(doc.documentId()); }
        @Override public Optional<StoredRevision> inspect(String space, String id) {
            return Optional.ofNullable(rows.get(id)).map(s -> new StoredRevision(s.revision(), s.hash(), false));
        }
    }

    @BeforeAll
    void prepare(@TempDir Path temp) throws Exception {
        root = temp.resolve("data");
        RagDataset.main(new String[]{root.toString(), "dev"});
        fixture = new RagReplayFixture(root);
        // 独立空账本验证真实事件提交和两路写入，不复用离线夹具已填好的账本。
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:baseline_" + UUID.randomUUID() + ";MODE=MySQL");
        lifetime = db.getConnection();
        var jdbc = new JdbcTemplate(db);
        migrate(jdbc);
        var repo = new JdbcRagIndexRepository(db);
        ledger = new RagIndexService(repo);
        worker = new RagIndexWorker(repo, List.of(es, vector));
        retrieval = new RagRetrievalService(fixture,
                (s, q, f, l, t) -> fixture.recall(RagRecallMode.KEYWORD, q, f, l),
                (s, q, f, l, t) -> fixture.recall(RagRecallMode.VECTOR, q, f, l),
                (q, candidates, profile) -> new RerankValidator().apply(candidates, IntStream.range(0, candidates.size())
                        .mapToObj(i -> new RerankValidator.RankedIndex(i, 1.0 / (1 + i))).toList(), profile),
                ledger::visible, 2);

        var flow = new RagBaselineFlow(root, client(false, 7), stores);
        assertThrows(IllegalStateException.class, () -> flow.submit(Step.TOMBSTONES));
        assertEquals(120, flow.submit(Step.SEED));
        assertThrows(IllegalStateException.class, () -> flow.submit(Step.SEED));
        assertThrows(IllegalStateException.class, () -> flow.submit(Step.TOMBSTONES));
        drain();
        assertEquals(10, flow.submit(Step.TOMBSTONES));
        drain();
        assertEquals(5, flow.submit(Step.LAG));
        vector.blocked = true;
        drain();
        assertEquals(5, flow.submit(Step.STALE));
        vector.blocked = false;
    }

    private static void migrate(JdbcTemplate jdbc) throws IOException {
        String ddl = Files.readString(Path.of("../sql/migrations/20261012_rag_control.sql"))
                .replaceAll("(?m)^--.*$", "").replaceAll("CREATE DATABASE[^;]*;", "").replace("USE bk_rag;", "")
                .replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin", "");
        for (String statement : ddl.split(";")) if (!statement.isBlank()) jdbc.execute(statement);
    }

    @Test
    void twoIndependentRoundsPerModeWithAllStagesAndRealWorker(@TempDir Path output) throws Exception {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:dev_" + UUID.randomUUID() + ";MODE=MySQL");
        try (var keepAlive = db.getConnection()) {
            var jdbc = new JdbcTemplate(db);
            migrate(jdbc);
            var repo = new JdbcRagIndexRepository(db);
            var service = new RagIndexService(repo);
            var keyword = new Sink(IndexSink.Backend.KEYWORD);
            var milvus = new Sink(IndexSink.Backend.VECTOR);
            var models = new RagDevModels(root, output.resolve("calls"), 0, Clock.systemUTC(),
                    Instant.now().plusSeconds(60));
            var runner = new RagDevRun(root, output, models, fixture, service,
                    route -> route == RagRecallMode.KEYWORD ? keyword.rows : milvus.rows);
            runner.load(repo, keyword, milvus);
            assertEquals(140, jdbc.queryForObject("SELECT COUNT(*) FROM rag_index_event", Integer.class));
            assertEquals(es.rows, keyword.rows);
            assertEquals(vector.rows, milvus.rows);
            assertThrows(IllegalStateException.class, () -> runner.load(repo, keyword, milvus));
            Set<String> ids = new HashSet<>();
            for (boolean versioned : List.of(false, true)) {
                var capture = new RagDevCapture(models);
                var observed = capture.observe(fixture,
                        (s, q, f, l, t) -> fixture.recall(RagRecallMode.KEYWORD, q, f, l),
                        (s, q, f, l, t) -> fixture.recall(RagRecallMode.VECTOR, q, f, l),
                        (q, pool, profile) -> new RerankValidator().apply(pool, IntStream.range(0, pool.size())
                                .mapToObj(i -> new RerankValidator.RankedIndex(i, 1.0 / (i + 1))).toList(), profile),
                        service);
                try {
                    runner.replay(versioned, observed, capture, "OFFLINE_TEST");
                } finally {
                    observed.close();
                }
                String mode = versioned ? "versioned" : "legacy";
                assertEquals(12, JSON.readTree(output.resolve(mode + "-modes.json").toFile()).size());
                for (int i = 1; i <= 2; i++) {
                    Path dir = output.resolve(mode + "-" + i);
                    var traces = JSON.readTree(dir.resolve("traces.json").toFile());
                    assertEquals(120, traces.size());
                    for (var trace : traces) {
                        assertTrue(ids.add(trace.required("rpcRequestId").asText()));
                        assertEquals(2, trace.at("/observed/attempts").size());
                        assertTrue(trace.at("/observed/modelEvidence").isNull());
                    }
                    for (String stage : List.of("RECALL", "RERANK", "RETURN")) {
                        var run = JSON.readTree(dir.resolve(stage + ".json").toFile());
                        assertEquals(120, run.required("outcomes").size());
                        var check = JSON.readTree(output.resolve(mode + "-" + stage + "-repeat.json").toFile());
                        assertTrue(check.required("differences").isEmpty());
                    }
                    assertFalse(Files.exists(dir.resolve("DOMAIN.json")));
                }
            }
            assertEquals(480, ids.size());
            assertEquals(0, Files.size(output.resolve("calls")));
        }
    }

    private void drain() throws IOException {
        for (var home : JSON.readValue(root.resolve("dev/listings.json").toFile(), Listing[].class)) {
            worker.apply(SPACE, home.documentId());
        }
    }

    @AfterAll
    void close() throws Exception {
        if (retrieval != null) retrieval.close();
        if (worker != null) worker.close();
        if (lifetime != null) lifetime.close();
        if (fixture != null) fixture.close();
    }

    private RagBaselineClient client(boolean versioned, long actor) {
        return caller.client(fixture, ledger, retrieval, versioned, actor);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void signedReplayWithPhysicalChecksAndRedactedTraces(boolean versioned) throws Exception {
        var flow = new RagBaselineFlow(root, client(versioned, 7), stores);
        var result = flow.replay("test-round", "test-condition", versioned ? "versioned" : "legacy");
        assertEquals(new RagBaselineFlow.Watermark(120, 110, 110, 100, 10, 5, 5), result.before());
        assertEquals(result.before(), result.after());
        assertEquals(120, result.traces().size());
        assertEquals(120, result.traces().stream().map(RagBaselineFlow.Trace::rpcRequestId).distinct().count());
        assertTrue(result.traces().stream().allMatch(t -> t.error() == null && !t.stages().isEmpty()));
        assertTrue(result.traces().stream().anyMatch(t -> !t.ranks().isEmpty()));
        var report = new RagOfflineScore(root).report(result.run());
        assertEquals(0, report.groups().get("all").violations());
        assertEquals(0, report.groups().get("all").failed());
        assertEquals(80, report.groups().get("all").answerable());
        String output = JSON.writeValueAsString(result.traces());
        for (String forbidden : List.of("房源标题", "accessToken", "signature", caller.key, caller.requestSecret, caller.authSecret)) {
            assertFalse(output.contains(forbidden));
        }
    }

    @Test
    void refusesChangedWatermarksAndUnknownPhysicalRecords() throws IOException {
        var client = client(false, 7);
        var stale = new HashMap<>(vector.rows);
        stale.put("outside", new Stored(1, "a".repeat(64)));
        var flow = new RagBaselineFlow(root, client, route -> route == RagRecallMode.VECTOR ? stale : es.rows);
        assertThrows(IllegalStateException.class, () -> flow.replay("test", "env", "legacy"));
        stale.remove("outside");
        String id = stale.keySet().iterator().next();
        stale.put(id, new Stored(1, "0".repeat(64)));
        assertThrows(IllegalStateException.class, () -> flow.inspect(Step.VERIFY));
    }

    @Test
    void wrongSubjectDoesNotReceiveResults() {
        var request = RagSearchRequest.defaults("wrong-subject", SPACE, "开发组");
        assertEquals(RagErrorCode.FORBIDDEN, assertThrows(RagException.class, () -> client(true, 8).search(request)).code());
    }

    @Test
    void requiresIndependentPermissionsForEachStep() {
        Map<String, String> env = new HashMap<>();
        for (Step step : Step.values()) assertThrows(IllegalArgumentException.class, () -> RagBaselineIT.permit(step, env));
        env.put("T05_ISOLATED", "RAG-T05-001");
        env.put("T05_BASE_SHA", RagBaselineFlow.BASE);
        env.put("T05_APPROVED_STEP", "VERIFY");
        RagBaselineIT.permit(Step.VERIFY, env);
        assertThrows(IllegalArgumentException.class, () -> RagBaselineIT.permit(Step.SEED, env));
        env.put("T05_APPROVED_STEP", "LAG");
        env.put("T05_FREE_QUOTA_CONFIRMED", "true");
        env.put("T05_ALLOW_INDEX", "true");
        assertThrows(IllegalArgumentException.class, () -> RagBaselineIT.permit(Step.LAG, env));
        env.put("T05_FAULT_WINDOW", "true");
        RagBaselineIT.permit(Step.LAG, env);
        env.put("T05_APPROVED_STEP", "RETURN");
        assertThrows(IllegalArgumentException.class, () -> RagBaselineIT.permit(Step.RETURN, env));
    }

    @Test
    void refusesChangedContentAndAttributesEvenWithOriginalHash() throws IOException {
        var home = JSON.readValue(root.resolve("dev/listings.json").toFile(), Listing[].class)[0];
        var event = home.history().get(0);
        var doc = event.document();
        var meta = JSON.createObjectNode().put("projectionVersion", 1).put("schemaVersion", "1")
                .put("contentHash", event.contentHash()).put("tombstone", false);
        doc.attributes().forEach((key, value) -> meta.set(key, JSON.valueToTree(
                com.bkanent.rag.storage.ProjectionFilters.raw(value))));
        RagBaselineStores.verify(home, meta, doc.content());
        assertThrows(IOException.class, () -> RagBaselineStores.verify(home, meta, doc.content() + "x"));
        meta.put("active", false);
        assertThrows(IOException.class, () -> RagBaselineStores.verify(home, meta, doc.content()));
    }

    @Test
    void partialOrTruncatedKeywordResultsAreNotEmptyStores() throws IOException {
        var ok = JSON.readTree("""
                {"timed_out":false,"_shards":{"failed":0},"hits":{"total":{"relation":"eq","value":0},"hits":[]}}
                """);
        assertTrue(RagBaselineStores.decode(ok).isEmpty());
        var partial = ok.deepCopy();
        partial.withObject("/_shards").put("failed", 1);
        var truncated = ok.deepCopy();
        truncated.withObject("/hits/total").put("value", 1);
        for (var json : List.of(partial, truncated)) {
            assertThrows(IOException.class, () -> RagBaselineStores.decode(json));
        }
    }
}
