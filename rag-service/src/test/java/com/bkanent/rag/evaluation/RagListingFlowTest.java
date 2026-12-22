package com.bkanent.rag.evaluation;

import com.bkanent.common.rag.*;
import com.bkanent.rag.index.RagIndexService;
import com.bkanent.rag.rerank.BgeRerankService;
import com.bkanent.rag.rerank.RerankEndpoint;
import com.bkanent.rag.retrieval.RagRetrievalService;
import com.bkanent.rag.storage.ElasticsearchProjectionStore;
import com.bkanent.rag.storage.RagSpaceRegistry;
import com.bkanent.rag.storage.SpringAiMilvusDocumentStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static com.bkanent.rag.evaluation.RagDataset.*;
import static com.bkanent.rag.rerank.BgeRerankService.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.ExpectedCount.manyTimes;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** 仅联调本地链路。检索路和模型响应为替身，绝不产生 T05 实测报告。 */
class RagListingFlowTest {
    private final AtomicInteger reranks = new AtomicInteger();
    private final AtomicInteger refillCalls = new AtomicInteger();
    private final RagDevCaller caller = new RagDevCaller();
    private final Map<String, RagDocument> visible = new HashMap<>();
    private final Set<String> allowedText = new HashSet<>();

    @Test
    void signedListingFlow(@TempDir Path temp) throws Exception {
        var root = temp.resolve("dev-only");
        RagDataset.main(new String[]{root.toString(), "dev"});
        var dev = root.resolve("dev");
        var homes = JSON.readValue(dev.resolve("listings.json").toFile(), Listing[].class);
        for (Listing home : homes) {
            if (!home.state().equals("VISIBLE")) continue;
            var doc = home.history().get(0).document();
            visible.put(home.documentId(), doc);
            allowedText.add(doc.content());
        }
        var queries = Arrays.stream(JSON.readValue(dev.resolve("queries.json").toFile(), Query[].class))
                .map(Query::request).toList();
        assertEquals(120, queries.size());
        var sample = queries.stream().filter(q -> q.requestId().equals("dev-same-11")).findFirst().orElseThrow();
        try (var fixture = new RagReplayFixture(root);
             var original = context(fixture, null, null);
             var batched = context(fixture, "batch-v1", null);
             var scheduled = context(fixture, "batch-v1", "fixed-v1");
             var expanded = context(fixture, "batch-v1", "factors-v1");
             var closedLoop = context(fixture, "batch-v1", "gap-v1");
             var unknown = context(fixture, "typo", "fixed-v1")) {
            var single = queries.stream().filter(q -> q.requestId().equals("dev-single-1")).findFirst().orElseThrow();
            verifyModelChain(fixture, homes, single, "fixed-v1", List.of(single.query()), List.of(100));
            String place = sample.query().substring(1, sample.query().indexOf("同一套房"));
            verifyModelChain(fixture, homes, sample, "factors-v1",
                    List.of(sample.query(), place + " 交通", place + " 学区", place + " 装修"), List.of(45, 15, 15, 15));
            // 只允许一个现行房源。候选数足够，学区为暂无，补检必须保持同一对象和显式过滤。
            var home = visible.values().stream().filter(doc -> doc.attributes().get("title").scalar()
                    .equals(place + "·2栋")).findFirst().orElseThrow();
            var id = new RagFilter("listingId", RagFilterOperator.EQ, home.attributes().get("listingId"));
            var missing = new RagSearchRequest(1, "local-gap", SPACE, sample.query(), List.of(id), sample.recall(),
                    sample.fusion(), true, sample.rerankCandidates(), 1, RagFailurePolicy.STRICT);
            verifyModelChain(fixture, homes, missing, "gap-v1",
                    List.of(sample.query(), place + " 交通", place + " 学区", place + " 装修", place + " 划片学校"),
                    List.of(45, 15, 15, 15, 10));
            for (boolean versioned : List.of(false, true)) {
                var reference = client(fixture, original, versioned);
                var selected = client(fixture, batched, versioned);
                var fixed = client(fixture, scheduled, versioned);
                var factors = client(fixture, expanded, versioned);
                var gaps = client(fixture, closedLoop, versioned);
                var fallback = client(fixture, unknown, versioned);
                long singleReads = 0, batchReads = 0, scheduledReads = 0;
                int nonempty = 0, same = 0, independent = 0, rechecked = 0;
                int refillStart = refillCalls.get();
                for (var query : queries) {
                    var before = run(fixture, reference, query);
                    var after = run(fixture, selected, query);
                    var dispatched = run(fixture, fixed, query);
                    assertEquals(after, dispatched, query.requestId());
                    var planned = run(fixture, factors, query);
                    var reviewed = run(fixture, gaps, query);
                    if (query.requestId().startsWith("dev-same-") || query.requestId().startsWith("dev-independent-")) {
                        assertEquals("listing-factors-v1", planned.strategy(), query.requestId());
                        assertEquals("listing-gap-v1", reviewed.strategy(), query.requestId());
                        assertTrue(reviewed.reads() >= planned.reads() && reviewed.reads() <= 2);
                        if (reviewed.reads() == 2) rechecked++;
                        if (query.requestId().startsWith("dev-same-")) same++;
                        else independent++;
                        assertTrue(planned.reads() <= 1);
                    } else {
                        assertEquals(dispatched, planned, query.requestId());
                        assertEquals(dispatched, reviewed, query.requestId());
                    }
                    scheduledReads += dispatched.reads();
                    // 对照的是同一组模拟返回下的业务等价性，不设检索分数或相关性门槛。
                    assertEquals(before.candidates(), after.candidates(), query.requestId());
                    assertEquals(before.reads() == 0 ? 0 : 1, after.reads(), query.requestId());
                    singleReads += before.reads();
                    batchReads += after.reads();
                    if (!after.candidates().isEmpty()) nonempty++;
                }
                assertTrue(nonempty > 0 && nonempty < queries.size());
                assertTrue(batchReads > 0 && batchReads < singleReads);
                assertEquals(20, same);
                assertEquals(20, independent);
                assertTrue(rechecked > 0 && rechecked <= 20);
                int refills = refillCalls.get() - refillStart;
                assertTrue(refills > 0 && refills <= rechecked * 2 && refills % 2 == 0);
                System.out.printf("LOCAL_GAP versioned=%s queries=%d rechecked=%d refills=%d%n",
                        versioned, queries.size(), rechecked, refills / 2);
                System.out.printf("LOCAL_FACTORS versioned=%s queries=%d same=%d independent=%d%n",
                        versioned, queries.size(), same, independent);
                int modes = 0;
                for (var mode : RagSearchMode.values()) {
                    for (var policy : RagFailurePolicy.values()) {
                        var request = RagReplayFixture.modeRequest(sample, mode, policy);
                        var before = run(fixture, reference, request);
                        var after = run(fixture, selected, request);
                        assertEquals(after, run(fixture, fixed, request));
                        assertFalse(after.candidates().isEmpty());
                        assertEquals(before, run(fixture, fallback, request));
                        assertEquals(before.candidates(), after.candidates());
                        boolean eligible = mode == RagSearchMode.HYBRID_RERANK && policy == RagFailurePolicy.STRICT;
                        var result = run(fixture, factors, request);
                        if (eligible) assertEquals("listing-factors-v1", result.strategy());
                        else assertEquals(before, result);
                        var reviewed = run(fixture, gaps, request);
                        if (eligible) assertEquals("listing-gap-v1", reviewed.strategy());
                        else assertEquals(before, reviewed);
                        assertEquals(eligible ? 1 : before.reads(), after.reads());
                        modes++;
                    }
                }
                assertEquals(12, modes);
                System.out.printf("LOCAL_FIXTURE versioned=%s queries=%d nonempty=%d modes=%d singleReads=%d batchReads=%d fixedReads=%d%n",
                        versioned, queries.size(), nonempty, modes, singleReads, batchReads, scheduledReads);
            }
        }
    }

    private void verifyModelChain(RagReplayFixture fixture, Listing[] homes, RagSearchRequest query, String dispatch,
                                  List<String> inputs, List<Integer> limits) throws Exception {
        var model = new RagVectorFlowFixture(fixture, homes, query, inputs, limits);
        try (var ctx = context(fixture, "batch-v1", dispatch, model.store())) {
            for (boolean versioned : List.of(false, true)) {
                var result = run(fixture, client(fixture, ctx, versioned), query);
                if (dispatch.equals("gap-v1")) assertEquals(2, result.reads());
                var hit = result.candidates().stream().filter(c -> c.documentId().equals(model.documentId()))
                        .findFirst().orElseThrow();
                assertNotNull(hit.keywordScore());
                assertEquals(0.75, hit.vectorScore(), 1e-6);
                assertNotNull(hit.fusionScore());
                assertNotNull(hit.rawRerankScore());
            }
            model.verify();
        }
    }

    private RagBaselineClient client(RagReplayFixture fixture, AnnotationConfigApplicationContext context,
                                     boolean versioned) {
        return caller.client(fixture, fixture.ledger, context.getBean(RagRetrievalService.class), versioned, 7);
    }

    private record Result(List<RagCandidate> candidates, long reads, String strategy) { }

    private Result run(RagReplayFixture fixture, RagBaselineClient client, RagSearchRequest q) {
        var request = new RagSearchRequest(1, UUID.randomUUID().toString(), SPACE, q.query(), q.filters(), q.recall(),
                q.fusion(), q.semanticRerank(), q.rerankCandidates(), q.candidateLimit(), q.failurePolicy());
        long reads = fixture.ledgerReads();
        int calls = reranks.get();
        var response = client.search(request);
        assertEquals(request.requestId(), response.requestId());
        assertEquals(request.requestedMode(), response.effectiveMode());
        assertFalse(response.degraded());
        assertTrue(response.failedStages().isEmpty());
        var pool = response.candidates();
        assertTrue(pool.size() <= request.candidateLimit());
        assertEquals(pool.size(), pool.stream().map(RagCandidate::documentId).distinct().count());
        assertEquals(request.semanticRerank() && !pool.isEmpty() ? 1 : 0, reranks.get() - calls);
        for (var c : pool) {
            var doc = visible.get(c.documentId());
            assertNotNull(doc);
            assertEquals(doc.content(), c.content());
            assertTrue(RagDatasetAudit.matches(doc, q.filters()));
            assertFalse(c.metadata().containsKey("contentHash"));
            assertEquals(request.semanticRerank(), c.rawRerankScore() != null);
            assertEquals(request.semanticRerank() ? SILICONFLOW_PROFILE.scoringVersion() : "rrf-v1", c.scoringVersion());
        }
        return new Result(pool, fixture.ledgerReads() - reads, response.strategyVersion());
    }

    private AnnotationConfigApplicationContext context(RagReplayFixture fixture, String mode, String dispatch) {
        var milvus = localStore(SpringAiMilvusDocumentStore.class, fixture, RagRecallMode.VECTOR);
        when(milvus.search(any(), anyString(), anyList(), anyInt())).thenAnswer(call ->
                fixture.recall(RagRecallMode.VECTOR, call.getArgument(1), call.getArgument(2), call.getArgument(3)));
        return context(fixture, mode, dispatch, milvus);
    }

    private <T> T localStore(Class<T> type, RagReplayFixture fixture, RagRecallMode route) {
        // 同一评测源集也要能对冻结原版编译。仅按新增方法名提供替身，不引用新版生产接口。
        return mock(type, invocation -> {
            if (!invocation.getMethod().getName().equals("searchExcluding")) return RETURNS_DEFAULTS.answer(invocation);
            Set<String> excluded = invocation.getArgument(invocation.getArguments().length - 1);
            assertFalse(excluded.isEmpty());
            refillCalls.incrementAndGet();
            int limit = invocation.getArgument(3);
            return fixture.recall(route, invocation.getArgument(1), invocation.getArgument(2), 500).stream()
                    .filter(h -> !excluded.contains(h.candidate().documentId())).limit(limit).toList();
        });
    }

    private AnnotationConfigApplicationContext context(RagReplayFixture fixture, String mode, String dispatch,
                                                       SpringAiMilvusDocumentStore milvus) {
        var ctx = new AnnotationConfigApplicationContext();
        // 不继承宿主环境的策略开关或服务地址，缺省分支直接验证构造器默认值。
        var environment = new MockEnvironment();
        if (mode != null) environment.setProperty("rag.execution.listing-ledger", mode);
        if (dispatch != null) environment.setProperty("rag.execution.listing-dispatch", dispatch);
        ctx.setEnvironment(environment);
        var es = localStore(ElasticsearchProjectionStore.class, fixture, RagRecallMode.KEYWORD);
        when(es.search(any(), anyString(), anyList(), anyInt(), any())).thenAnswer(call ->
                fixture.recall(RagRecallMode.KEYWORD, call.getArgument(1), call.getArgument(2), call.getArgument(3)));
        ctx.registerBean(RagSpaceRegistry.class, () -> fixture, bean -> bean.setDestroyMethodName(""));
        ctx.registerBean(RagIndexService.class, () -> fixture.ledger);
        ctx.registerBean(ElasticsearchProjectionStore.class, () -> es);
        ctx.registerBean(SpringAiMilvusDocumentStore.class, () -> milvus);
        ctx.registerBean(RagRetrievalService.CandidateAuthorizer.class, () -> (request, scope) -> {
            throw new AssertionError("房源调用不应触发私有记忆许可");
        });
        ctx.registerBean(BgeRerankService.class, this::reranker);
        ctx.register(RagRetrievalService.class);
        ctx.refresh();
        return ctx;
    }

    private BgeRerankService reranker() {
        var builder = RestClient.builder();
        // 覆盖真实客户端的请求与响应转换。请求在内存中终止，不获取外部密钥。
        var mock = MockRestServiceServer.bindTo(builder).build();
        mock.expect(manyTimes(), requestTo(SILICONFLOW_URI)).andRespond(request -> {
            var body = JSON.readTree(((MockClientHttpRequest) request).getBodyAsBytes());
            var docs = body.required("documents");
            assertTrue(docs.isArray() && !docs.isEmpty());
            assertEquals(docs.size(), body.required("top_n").asInt());
            for (var doc : docs) assertTrue(allowedText.contains(doc.asText()));
            reranks.incrementAndGet();
            var scores = IntStream.range(0, docs.size())
                    .mapToObj(i -> Map.of("index", i, "relevance_score", (i + 1.0) / docs.size())).toList();
            return withSuccess(JSON.writeValueAsBytes(Map.of("results", scores)), MediaType.APPLICATION_JSON)
                    .createResponse(request);
        });
        return new BgeRerankService(builder, new RerankEndpoint(SILICONFLOW_URI, UUID.randomUUID().toString(),
                SILICONFLOW_PROFILE.modelVersion(), RerankEndpoint.Protocol.SILICONFLOW));
    }
}
