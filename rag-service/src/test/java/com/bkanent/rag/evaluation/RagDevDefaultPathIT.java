package com.bkanent.rag.evaluation;

import com.bkanent.common.rag.*;
import com.bkanent.rag.evaluation.RagBaselineFlow.Trace;
import com.bkanent.rag.evaluation.RagDataset.Query;
import com.bkanent.rag.evaluation.RagLocalReplay.Rank;
import com.bkanent.rag.index.IndexDocument;
import com.bkanent.rag.index.RagIndexService;
import com.bkanent.rag.rerank.BgeRerankService;
import com.bkanent.rag.rerank.RerankProfile;
import com.bkanent.rag.rerank.RerankValidator;
import com.bkanent.rag.retrieval.RagRetrievalService;
import com.bkanent.rag.retrieval.RecallHit;
import com.bkanent.rag.storage.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.mock.env.MockEnvironment;

import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static com.bkanent.rag.evaluation.RagDataset.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 显式运行的 T11 回归。固定 T05-DEV 的路内响应及模型原分，禁止从最终候选反推召回或直接返回。 */
class RagDevDefaultPathIT {
    private static final Map<String, String> TRACE_HASHES = Map.of(
            "legacy-1", "f5cbe415d3a062150acb5099193533949733a59a8aa18a6c040e415bb149d359",
            "legacy-2", "8b9d8a6d227f7d959ca522aad735b0be12d5f2466f041d77a5f138ade77f923d",
            "versioned-1", "b4875fd372e2b7d3cd8fd526f63341f6046ff6f31d7a08a9154528ebf91f004c",
            "versioned-2", "641fac092b7dcf594ba4896eb6fa126a5dbc72794d769fcdfebabfa1fda9b9da");
    private final Map<String, Listing> homes = new HashMap<>();
    private final AtomicInteger keywords = new AtomicInteger();
    private final AtomicInteger vectors = new AtomicInteger();
    private final AtomicInteger reranks = new AtomicInteger();
    private Trace trace;
    private Query query;

    @Test
    void compareAllRecordedRequests(@TempDir Path root) throws Exception {
        var path = Path.of(Objects.requireNonNull(System.getProperty("rag.t05.archive"), "需要千问第三次实测归档"));
        var reports = path.resolve("reports");
        assertEquals("1a492df349027df0a12d00996b5b2b2cb6027bd5c3ebbf15fc279813bf648cf2",
                digest(reports.resolve("conditions.json")));
        assertEquals("08a5ca189128421c4149356eaa3c23031910b6bbf0bc395970edc184e78cc90e",
                digest(path.resolve("execution.json")));
        Path data = root.resolve("data");
        RagDataset.main(new String[]{data.toString(), "dev"});
        var dev = data.resolve("dev");
        var mapping = JSON.readTree(path.resolve("execution.json").toFile());
        assertEquals(mapping.at("/manifests/dev").textValue(), digest(dev.resolve("manifest.json")));
        for (var home : JSON.readValue(dev.resolve("listings.json").toFile(), Listing[].class)) {
            assertNull(homes.put(home.documentId(), home));
        }
        var queries = JSON.readValue(dev.resolve("queries.json").toFile(), Query[].class);
        assertEquals(120, queries.length);
        try (var fixture = new RagReplayFixture(data)) {
            var registry = registry(fixture.require(SPACE), mapping.get("collection").asText());
            try (var defaults = context(fixture, registry, null, null);
                 var invalid = context(fixture, registry, "batch-v1", "incorrect");
                 var enabled = context(fixture, registry, "batch-v1", "gap-v1")) {
                var ids = new HashSet<String>();
                for (var entry : new TreeMap<>(TRACE_HASHES).entrySet()) {
                    var file = reports.resolve(entry.getKey()).resolve("traces.json");
                    assertEquals(entry.getValue(), digest(file));
                    var traces = JSON.readValue(file.toFile(), Trace[].class);
                    assertEquals(120, traces.length);
                    boolean versioned = entry.getKey().startsWith("versioned");
                    var caller = new RagDevCaller();
                    int skippedByPilot = 0;
                    for (var ctx : List.of(defaults, invalid, enabled)) {
                        var client = caller.client(registry, fixture.ledger,
                                ctx.getBean(RagRetrievalService.class), versioned, 7);
                        for (int i = 0; i < traces.length; i++) {
                            trace = traces[i];
                            query = queries[i];
                            assertEquals(query.request().requestId(), trace.requestId());
                            if (ctx == defaults) assertTrue(ids.add(trace.rpcRequestId()));
                            if (ctx == enabled) {
                                // 预先固定的两个多因素组不属于关闭态等价对照，其余四组必须逐题执行原路径。
                                if (trace.requestId().startsWith("dev-same-")
                                        || trace.requestId().startsWith("dev-independent-")) continue;
                                skippedByPilot++;
                            }
                            compare(client, fixture);
                        }
                    }
                    assertEquals(80, skippedByPilot);
                    System.out.println("T11 " + entry.getKey() + " default=120 invalid=120 unselected=80");
                }
                assertEquals(480, ids.size());
            }
        }
    }

    private void compare(RagBaselineClient client, RagReplayFixture fixture) {
        var q = query.request();
        var request = new RagSearchRequest(1, UUID.randomUUID().toString(), SPACE, q.query(), q.filters(), q.recall(),
                q.fusion(), q.semanticRerank(), q.rerankCandidates(), q.candidateLimit(), q.failurePolicy());
        keywords.set(0);
        vectors.set(0);
        reranks.set(0);
        long before = fixture.pointReads();
        var response = client.search(request);
        assertEquals(request.requestId(), response.requestId());
        assertEquals(trace.requested(), response.requestedMode());
        assertEquals(trace.effective(), response.effectiveMode());
        assertEquals(trace.strategy(), response.strategyVersion());
        assertFalse(response.degraded());
        assertTrue(response.failedStages().isEmpty());
        assertNull(trace.error());
        assertEquals(1, keywords.get());
        assertEquals(1, vectors.get());
        assertEquals(trace.observed().input().isEmpty() ? 0 : 1, reranks.get());
        assertEquals(trace.observed().visibilityChecks(), fixture.pointReads() - before);
        assertEquals(stages(trace.stages()), stages(response.stageStats()));
        assertEquals(trace.ranks(), response.candidates().stream().map(Rank::of).toList());
        for (var c : response.candidates()) {
            assertEquals(homes.get(c.documentId()).history().get((int) c.projectionVersion() - 1).document().content(),
                    c.content());
            assertTrue(fixture.require(SPACE).returnFields().containsAll(c.metadata().keySet()));
        }
    }

    private List<String> stages(List<RagStageStats> stats) {
        return stats.stream().map(s -> s.stage().name() + "/" + s.candidateCount()).toList();
    }

    private List<RecallHit> route(RagSpaceDefinition space, RagRecallMode mode, String text,
                                  List<RagFilter> filters, int limit) {
        assertEquals(query.request().query(), text);
        assertEquals(100, limit);
        var expected = new ArrayList<RagFilter>();
        expected.add(new RagFilter("active", RagFilterOperator.EQ, RagValue.bool(true)));
        expected.addAll(query.request().filters());
        assertEquals(expected, filters);
        assertEquals(1, (mode == RagRecallMode.KEYWORD ? keywords : vectors).incrementAndGet());
        var ranks = trace.observed().attempts().stream().filter(a -> a.route() == mode).findFirst().orElseThrow().ranks();
        var hits = new ArrayList<RecallHit>();
        for (var rank : ranks) {
            var home = homes.get(rank.id());
            int version = mode == RagRecallMode.KEYWORD ? home.esRevision() : home.vectorRevision();
            assertEquals(version, rank.revision());
            var source = home.history().get(version - 1);
            var event = new RagIndexEvent(1, source.eventId(), source.eventId(), SPACE, rank.id(), version,
                    space.schemaVersion(), source.operation(), source.contentHash(), source.document(),
                    Instant.parse(source.createdAt()));
            var metadata = ProjectionCodec.metadata(new IndexDocument(event, ""), space);
            var hit = ProjectionCodec.hit(ProjectionCodec.physicalId(rank.id()), source.document().content(), metadata,
                    mode == RagRecallMode.KEYWORD ? rank.keyword() : rank.vector(), mode, space);
            assertTrue(ProjectionFilters.matches(hit.candidate().metadata(), filters));
            hits.add(hit);
        }
        return hits;
    }

    private List<RagCandidate> rank(String text, List<RagCandidate> pool, RerankProfile profile) {
        assertEquals(query.request().query(), text);
        assertEquals(1, reranks.incrementAndGet());
        var observed = trace.observed();
        assertEquals(observed.fused(), pool.stream().map(Rank::of).toList());
        assertEquals(observed.input(), pool.stream().map(c -> RagLocalReplay.evidence(query, c, c)).toList());
        var scores = new HashMap<String, Double>();
        for (var rank : observed.reranked()) assertNull(scores.put(rank.id(), rank.rawRerank()));
        var indexed = new ArrayList<RerankValidator.RankedIndex>();
        for (int i = 0; i < pool.size(); i++) {
            indexed.add(new RerankValidator.RankedIndex(i, scores.remove(pool.get(i).documentId())));
        }
        assertTrue(scores.isEmpty());
        var ranked = new RerankValidator().apply(pool, indexed, profile);
        assertEquals(observed.reranked(), ranked.stream().map(Rank::of).toList());
        assertEquals(observed.output(), ranked.stream().map(c -> RagLocalReplay.evidence(query, c, c)).toList());
        return ranked;
    }

    private AnnotationConfigApplicationContext context(RagReplayFixture fixture, RagSpaceRegistry registry,
                                                        String ledger, String dispatch) {
        var ctx = new AnnotationConfigApplicationContext();
        var environment = new MockEnvironment();
        if (ledger != null) environment.setProperty("rag.execution.listing-ledger", ledger);
        if (dispatch != null) environment.setProperty("rag.execution.listing-dispatch", dispatch);
        ctx.setEnvironment(environment);
        var es = mock(ElasticsearchProjectionStore.class);
        var milvus = mock(SpringAiMilvusDocumentStore.class);
        var rerank = mock(BgeRerankService.class);
        when(es.search(any(), anyString(), anyList(), anyInt(), any())).thenAnswer(c ->
                route(c.getArgument(0), RagRecallMode.KEYWORD, c.getArgument(1), c.getArgument(2), c.getArgument(3)));
        when(milvus.search(any(), anyString(), anyList(), anyInt())).thenAnswer(c ->
                route(c.getArgument(0), RagRecallMode.VECTOR, c.getArgument(1), c.getArgument(2), c.getArgument(3)));
        when(rerank.rerank(anyString(), anyList(), any())).thenAnswer(c ->
                rank(c.getArgument(0), c.getArgument(1), c.getArgument(2)));
        ctx.registerBean(RagSpaceRegistry.class, () -> registry);
        ctx.registerBean(RagIndexService.class, () -> fixture.ledger);
        ctx.registerBean(ElasticsearchProjectionStore.class, () -> es);
        ctx.registerBean(SpringAiMilvusDocumentStore.class, () -> milvus);
        ctx.registerBean(BgeRerankService.class, () -> rerank);
        ctx.registerBean(RagRetrievalService.CandidateAuthorizer.class, () -> (request, scope) -> {
            throw new AssertionError("房源不能请求记忆许可");
        });
        ctx.register(RagRetrievalService.class);
        ctx.refresh();
        return ctx;
    }

    private RagSpaceRegistry registry(RagSpaceDefinition s, String collection) {
        var old = s.vectorSchema();
        var schema = new RagSpaceDefinition.VectorSchema(old.database(), collection, "qwen3.7-text-embedding", 2560,
                old.idField(), old.contentField(), old.metadataField(), old.vectorField(), old.sourceTypeField(),
                old.sourceIdField(), old.metricType(), old.indexType(), old.indexParameters());
        var profile = new RerankProfile("qwen", "qwen3.7-text-rerank", "qwen3.7-text-rerank-relevance-v1",
                RerankProfile.Scale.BOUNDED_0_1);
        var selected = new RagSpaceDefinition(SPACE, s.ownerDomain(), s.policyVersion(), s.schemaVersion(), collection,
                schema, s.fields(), s.returnFields(), s.searchRoles(), s.adminRoles(), s.allowedClients(), s.limits(), profile);
        return new RagSpaceRegistry() {
            @Override public RagSpaceDefinition require(String id) { assertEquals(SPACE, id); return selected; }
            @Override public RagSpaceDefinition requireReady(String id) { return require(id); }
        };
    }
}
