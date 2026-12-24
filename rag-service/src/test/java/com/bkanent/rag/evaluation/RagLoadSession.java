package com.bkanent.rag.evaluation;

import com.bkanent.common.rag.*;
import com.bkanent.rag.index.JdbcRagIndexRepository;
import com.bkanent.rag.index.RagIndexService;
import com.bkanent.rag.rerank.*;
import com.bkanent.rag.retrieval.RagRetrievalService;
import com.bkanent.rag.retrieval.RecallHit;
import com.bkanent.rag.storage.*;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static com.bkanent.rag.evaluation.RagDataset.*;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

/** T22 的旧版和增强版共用本地依赖、签名入口和合成开发库。 */
final class RagLoadSession implements AutoCloseable {
    private static final String PRIVATE = MemoryRagSpaceIds.spaceId(MemoryRagRecordType.PREFERENCE_HISTORY,
            "marketing", "marketing-agent");
    private final Map<String, RagSearchRequest> requests = new HashMap<>();
    private final Map<RagRecallMode, RecallHit> memory;
    private final RagReplayFixture fixture;
    private final RagLoadLedger ledgerSource;
    private final RagRetrievalService service;
    private final RagLoadTrace.Workers workers;
    private final boolean versioned;
    private final boolean enhanced;
    private final ExecutorService callers = Executors.newFixedThreadPool(4);
    private final AtomicInteger sequence = new AtomicInteger();
    private final CountDownLatch occupied = new CountDownLatch(6);
    private final CountDownLatch resume = new CountDownLatch(1);

    RagLoadSession(Path root, boolean enhanced, boolean versioned) throws Exception {
        this(root, enhanced, versioned, true);
    }

    RagLoadSession(Path root, boolean enhanced, boolean versioned, boolean pooled) throws Exception {
        this.versioned = versioned;
        this.enhanced = enhanced;
        for (var row : JSON.readValue(root.resolve("dev/queries.json").toFile(), Query[].class)) {
            requests.put(row.request().requestId(), row.request());
        }
        requests.put("private", RagSearchRequest.defaults("private", PRIVATE, "交通"));
        fixture = new RagReplayFixture(root);
        try {
            String hash = "a".repeat(64);
            memory = fixture.addMemory(PRIVATE, "mph-" + hash + "-000",
                    new RagDocument("memory_preference_history", "a", "偏好地铁", Map.of(
                            "ownerId", RagValue.string("7"), "domainId", RagValue.string("marketing"),
                            "agentId", RagValue.string("marketing-agent"), "active", RagValue.bool(true),
                            "sourceVersion", RagValue.number(1), "sourceHash", RagValue.string(hash),
                            "blockId", RagValue.string("a"), "dimensionId", RagValue.string("traffic"),
                            "fragmentIndex", RagValue.number(0), "fragmentCount", RagValue.number(1))));
            // 统计监听使用夹具连接安装，避免将监测自身计入被测数据源。
            new org.springframework.jdbc.core.JdbcTemplate(fixture.ledgerSource()).execute(
                    "SET DATABASE_EVENT_LISTENER '" + RagLoadTrace.LedgerStatements.class.getName() + "'");
            ledgerSource = new RagLoadLedger(fixture.ledgerSource(), pooled);
            try {
                service = create();
                workers = RagLoadTrace.Workers.install(service, enhanced);
            } catch (Exception | Error failure) {
                ledgerSource.close();
                throw failure;
            }
        } catch (Exception | Error failure) {
            fixture.close();
            throw failure;
        }
    }

    private RagRetrievalService create() throws Exception {
        var es = new ElasticsearchProjectionStore(fixture, null, JSON, null) {
            @Override public List<RecallHit> search(RagSpaceDefinition space, String text, List<RagFilter> filters,
                                                    int limit, Duration remaining) {
                return searchExcluding(space, text, filters, limit, remaining, Set.of());
            }
            // 冻结原版没有排除接口，两边从同一份测试源编译。
            public List<RecallHit> searchExcluding(RagSpaceDefinition space, String text, List<RagFilter> filters,
                                                   int limit, Duration remaining, Set<String> excluded) {
                return recall(RagRecallMode.KEYWORD, space, text, filters, limit, excluded);
            }
        };
        var milvus = new SpringAiMilvusDocumentStore(fixture, null, null) {
            @Override public List<RecallHit> search(RagSpaceDefinition space, String text, List<RagFilter> filters, int limit) {
                return searchExcluding(space, text, filters, limit, Set.of());
            }
            public List<RecallHit> searchExcluding(RagSpaceDefinition space, String text, List<RagFilter> filters,
                                                   int limit, Set<String> excluded) {
                return recall(RagRecallMode.VECTOR, space, text, filters, limit, excluded);
            }
        };
        var rerank = new BgeRerankService(RestClient.builder(), null) {
            @Override public List<RagCandidate> rerank(String query, List<RagCandidate> candidates, RerankProfile profile) {
                var trace = RagLoadTrace.current();
                long start = System.nanoTime();
                trace.add("rerank", 1);
                trace.add("rerankDocs", candidates.size());
                trace.add("rerankBytes", bytes(query) + candidates.stream().mapToLong(c -> bytes(c.content())).sum());
                try {
                    if (trace.fault.equals("rerank")) throw new RagException(RagErrorCode.RERANK_PROTOCOL_ERROR);
                    var scores = IntStream.range(0, candidates.size())
                            .mapToObj(i -> new RerankValidator.RankedIndex(i, .8)).toList();
                    return new RerankValidator().apply(candidates, scores, profile);
                } finally {
                    trace.add("rerankNs", System.nanoTime() - start);
                }
            }
        };
        String key = UUID.randomUUID().toString();
        var permit = RagBusinessContract.memoryAuthorizer((request, proof, scope) -> {
            var trace = RagLoadTrace.current();
            long start = System.nanoTime();
            trace.add("permit", 1);
            try {
                RagBusinessContract.verifyCallback(request, proof, key);
                assertEquals("7", scope.ownerId());
                assertEquals(PRIVATE, request.search().spaceId());
                assertEquals(1, request.candidates().size());
                if (trace.fault.equals("permit")) throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
                var hit = memory.get(RagRecallMode.KEYWORD);
                var ref = request.candidates().get(0);
                assertEquals(hit.candidate().documentId(), ref.documentId());
                assertEquals(hit.contentHash(), ref.contentHash());
                return new RagCandidateAuthorizationResponse(1, request.search().requestId(), List.of(ref.documentId()));
            } finally {
                trace.add("permitNs", System.nanoTime() - start);
            }
        }, key);
        var ledger = new RagIndexService(new JdbcRagIndexRepository(RagLoadTrace.measured(ledgerSource.source)));
        // 只调用各版生产装配构造器，不能把当前代码关闭开关后标成原版 A。
        var constructor = Arrays.stream(RagRetrievalService.class.getConstructors())
                .filter(c -> c.getParameterTypes()[1] == ElasticsearchProjectionStore.class).findFirst().orElseThrow();
        assertEquals(enhanced ? 9 : 7, constructor.getParameterCount());
        return (RagRetrievalService) (enhanced
                ? constructor.newInstance(fixture, es, milvus, rerank, ledger, permit, 8, "batch-v1", "gap-v1")
                : constructor.newInstance(fixture, es, milvus, rerank, ledger, permit, 8));
    }

    private static int bytes(String text) { return text.getBytes(StandardCharsets.UTF_8).length; }

    private List<RecallHit> recall(RagRecallMode mode, RagSpaceDefinition space, String text,
                                    List<RagFilter> filters, int limit, Set<String> excluded) {
        var trace = RagLoadTrace.current();
        boolean vector = mode == RagRecallMode.VECTOR;
        String name = vector ? "embed" : "es";
        long start = trace.enter(name, limit);
        try {
            if (trace.fault.equals("hold")) hold();
            if (vector) {
                trace.add("embedBytes", bytes(text));
                if (trace.fault.equals("embed")) throw new RagException(RagErrorCode.TIMEOUT);
                trace.add("milvus", 1);
                if (trace.fault.equals("vector")) throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
            } else if (trace.fault.equals("es")) throw new RagException(RagErrorCode.TIMEOUT);
            List<RecallHit> hits;
            if (PRIVATE.equals(space.spaceId())) {
                var hit = memory.get(mode);
                assertTrue(ProjectionFilters.matches(hit.candidate().metadata(), filters));
                hits = List.of(hit);
            } else {
                assertEquals(SPACE, space.spaceId());
                hits = fixture.recall(mode, text, filters, 500).stream()
                        .filter(hit -> !excluded.contains(hit.candidate().documentId())).limit(limit).toList();
            }
            trace.add(name + "Hits", hits.size());
            trace.add("recallBytes", hits.stream().mapToLong(hit -> bytes(hit.candidate().content())).sum());
            return hits;
        } finally {
            trace.leave(vector ? "vector" : "es", start);
        }
    }

    private void hold() {
        occupied.countDown();
        try {
            assertTrue(resume.await(4, SECONDS));
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new RagException(RagErrorCode.TIMEOUT);
        }
    }

    void checkIsolation() throws Exception {
        assertTrue(enhanced);
        var blocked = new ArrayList<Future<RagLoadTrace>>();
        try {
            for (int i = 0; i < 3; i++) {
                blocked.add(callers.submit(() -> execute(new Step(1, 4, "dev-same-11", "hold"))));
            }
            assertTrue(occupied.await(2, SECONDS));
            // 三对慢请求占六个线程。余下一个试点名额不能拆给新请求，私有记忆仍能走完许可和重排。
            var denied = execute(new Step(2, 4, "dev-same-11", "none"));
            assertEquals("REJECTED", denied.outcome);
            assertEquals(0, denied.get("es") + denied.get("embed") + denied.get("sql"));
            var other = execute(new Step(3, 4, "private", "none"));
            assertEquals("OK", other.outcome);
            assertEquals(1, other.get("permit"));
            assertEquals(1, other.get("rerank"));
            assertTrue(blocked.stream().noneMatch(Future::isDone));
        } finally {
            resume.countDown();
        }
        for (var call : blocked) assertEquals("OK", call.get(5, SECONDS).outcome);
        workers.drain();
        assertEquals("OK", execute(new Step(4, 1, "dev-same-11", "none")).outcome);
    }

    private RagLoadTrace execute(Step step) {
        var base = Objects.requireNonNull(requests.get(step.requestId()));
        boolean other = PRIVATE.equals(base.spaceId());
        var request = new RagSearchRequest(1, "local-" + sequence.incrementAndGet(), base.spaceId(), base.query(),
                base.filters(), base.recall(), base.fusion(), base.semanticRerank(), base.rerankCandidates(),
                base.candidateLimit(), base.failurePolicy());
        var auth = other ? RagReplayAuthorization.memory(versioned, 7, RagOperation.MEMORY_SEARCH)
                : new RagReplayAuthorization(versioned);
        var trace = new RagLoadTrace(step.injection());
        try {
            trace.add("keywordCap", request.recall().keywordCandidates());
            trace.add("vectorCap", request.recall().vectorCandidates());
            trace.add("rerankCap", request.rerankCandidates());
            var result = other ? auth.searchPrivate(fixture, service, request)
                    : auth.search(fixture, service, request, RagReplayAuthorization.Scenario.VALID);
            trace.strategy = result.strategyVersion();
            assertEquals(request.requestId(), result.requestId());
            assertFalse(result.degraded());
            if (other) {
                assertEquals(1, result.candidates().size());
                assertEquals(1, trace.get("permit"));
                assertEquals("rrf-v1", trace.strategy);
            } else {
                assertEquals(0, trace.get("permit"));
                if (!enhanced) assertEquals("rrf-v1", trace.strategy);
            }
        } catch (RagException failure) {
            trace.outcome = trace.reject(failure) ? "REJECTED" : failure.code().name();
        } finally {
            trace.end();
        }
        return trace;
    }

    int poolSize() { return ledgerSource.size(); }
    long connections() { return ledgerSource.opened(); }
    long pointReads() { return fixture.pointReads(); }

    void warmLedger(int reads) {
        // KI-430 批读让两版在相同请求数下触发的单查次数不同。两侧独立、等量预热同一条真实查询。
        long before = pointReads();
        long opened = connections();
        var ledger = new RagIndexService(new JdbcRagIndexRepository(ledgerSource.source));
        var candidate = memory.get(RagRecallMode.KEYWORD).candidate();
        for (int i = 0; i < reads; i++) assertTrue(ledger.visible(PRIVATE, candidate));
        assertEquals(reads, pointReads() - before);
        ledgerSource.check(opened, reads);
    }

    List<RagLoadTrace> run(List<Step> steps) throws Exception {
        return run(steps, null);
    }

    List<RagLoadTrace> run(List<Step> steps, Runnable afterWindow) throws Exception {
        var traces = new ArrayList<RagLoadTrace>();
        long before = fixture.ledgerReads();
        long connections = connections();
        for (int i = 0; i < steps.size();) {
            int concurrency = steps.get(i).concurrency();
            assertTrue(concurrency >= 1 && concurrency <= 4);
            var wave = new ArrayList<Future<RagLoadTrace>>();
            while (i < steps.size() && wave.size() < concurrency && steps.get(i).concurrency() == concurrency) {
                var step = steps.get(i++);
                wave.add(callers.submit(() -> execute(step)));
            }
            for (var result : wave) traces.add(result.get(25, SECONDS));
            // 千次边界位于完整并发批次之后。不得拆开同一批请求或在请求计时内做对照。
            if (afterWindow != null && i % 1000 == 0) afterWindow.run();
        }
        workers.drain();
        traces.forEach(RagLoadTrace::check);
        long reads = fixture.ledgerReads() - before;
        assertEquals(reads, traces.stream().mapToLong(t -> t.get("sql")).sum());
        ledgerSource.check(connections, traces.stream().mapToLong(t -> t.get("borrows")).sum());
        return traces;
    }

    @Override public void close() throws Exception {
        callers.shutdownNow();
        service.close();
        try {
            assertTrue(callers.awaitTermination(5, SECONDS));
            assertTrue(workers.awaitTermination(5, SECONDS));
            workers.drain();
        } finally {
            ledgerSource.close();
            fixture.close();
        }
    }
}
