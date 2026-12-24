package com.bkanent.rag.evaluation;

import com.bkanent.common.rag.*;
import com.bkanent.rag.index.RagIndexService;
import com.bkanent.rag.rerank.BgeRerankService;
import com.bkanent.rag.rerank.RerankValidator;
import com.bkanent.rag.retrieval.RagRetrievalService;
import com.bkanent.rag.retrieval.RecallHit;
import com.bkanent.rag.storage.ElasticsearchProjectionStore;
import com.bkanent.rag.storage.RagSpaceRegistry;
import com.bkanent.rag.storage.SpringAiMilvusDocumentStore;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static com.bkanent.rag.evaluation.RagDataset.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 每个实例仅在启动时读配置。签名、授权、派发、账本与检索均由制品实现。 */
final class LocalInstance implements AutoCloseable {
    private final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
    private final RagReplayFixture fixture;
    private final RagIndexService ledger;
    private final RagRetrievalService service;
    private final RagSearchRequest sample;
    private final boolean enhanced;
    private final Map<RagRecallMode, List<String>> calls = new EnumMap<>(RagRecallMode.class);
    private final RagDevCaller caller = new RagDevCaller();
    private final AtomicInteger ranks = new AtomicInteger();
    final ThreadPoolExecutor workers;
    final Semaphore slots;
    volatile DelayedBackend pending;

    static final class DelayedBackend {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch interrupted = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch exited = new CountDownLatch(1);

        void hold() throws InterruptedException {
            entered.countDown();
            // 模拟已收到取消但尚未退出的依赖。即使演练中止，也有独立退出上限。
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
            try {
                while (release.getCount() != 0) {
                    try {
                        assertTrue(release.await(end - System.nanoTime(), TimeUnit.NANOSECONDS));
                    } catch (InterruptedException cancel) {
                        interrupted.countDown();
                    }
                }
            } finally {
                exited.countDown();
            }
        }
    }

    LocalInstance(RagReplayFixture fixture, IndexContinuity index, RagSearchRequest sample,
                  Path template, boolean enhanced) throws Exception {
        this.fixture = fixture;
        this.sample = sample;
        this.enhanced = enhanced;
        this.ledger = index.ledger;
        for (var mode : RagRecallMode.values()) calls.put(mode, new CopyOnWriteArrayList<>());
        var env = new MockEnvironment();
        var loader = new YamlPropertySourceLoader();
        loader.load("jar", new ClassPathResource("application.yml")).forEach(env.getPropertySources()::addLast);
        loader.load("template", new FileSystemResource(template)).forEach(env.getPropertySources()::addFirst);
        RagClosedDeploymentTest.requireClosed(env);
        if (enhanced) {
            env.setProperty("rag.execution.listing-ledger", "batch-v1");
            env.setProperty("rag.execution.listing-dispatch", "gap-v1");
        }
        context.setEnvironment(env);
        context.registerBean(RagSpaceRegistry.class, () -> fixture, bean -> bean.setDestroyMethodName(""));
        context.registerBean(RagIndexService.class, () -> ledger);
        context.registerBean(ElasticsearchProjectionStore.class,
                () -> store(ElasticsearchProjectionStore.class, RagRecallMode.KEYWORD));
        context.registerBean(SpringAiMilvusDocumentStore.class,
                () -> store(SpringAiMilvusDocumentStore.class, RagRecallMode.VECTOR));
        context.registerBean(RagRetrievalService.CandidateAuthorizer.class, () -> (request, scope) -> {
            throw new AssertionError("房源请求不得触发私有许可");
        });
        var model = mock(BgeRerankService.class);
        when(model.rerank(eq(sample.query()), anyList(), eq(fixture.require(SPACE).rerankProfile()))).thenAnswer(call -> {
            ranks.incrementAndGet();
            List<RagCandidate> candidates = call.getArgument(1);
            var scores = IntStream.range(0, candidates.size()).mapToObj(i -> new RerankValidator.RankedIndex(i, .8)).toList();
            return new RerankValidator().apply(candidates, scores, call.getArgument(2));
        });
        context.registerBean(BgeRerankService.class, () -> model);
        context.register(RagRetrievalService.class);
        context.refresh();
        service = context.getBean(RagRetrievalService.class);
        workers = (ThreadPoolExecutor) ReflectionTestUtils.getField(service, "workers");
        if (enhanced) {
            Object dispatcher = Objects.requireNonNull(ReflectionTestUtils.getField(service, "dispatcher"));
            slots = (Semaphore) ReflectionTestUtils.getField(dispatcher, "slots");
        } else {
            slots = null;
        }
    }

    private <T> T store(Class<T> type, RagRecallMode mode) {
        // 原版不含补检方法，按实际调用分派，避免加载新包的生产接口。
        return mock(type, call -> {
            var name = call.getMethod().getName();
            if (!name.equals("search") && !name.equals("searchExcluding")) return RETURNS_DEFAULTS.answer(call);
            String text = call.getArgument(1);
            List<RagFilter> filters = call.getArgument(2);
            assertTrue(filters.contains(new RagFilter("active", RagFilterOperator.EQ, RagValue.bool(true))));
            calls.get(mode).add(text);
            var barrier = pending;
            if (mode == RagRecallMode.KEYWORD && barrier != null) barrier.hold();
            int limit = call.getArgument(3);
            Set<String> excluded = name.equals("search") ? Set.of() : call.getArgument(call.getArguments().length - 1);
            List<RecallHit> hits = fixture.recall(mode, text, filters, 500);
            return hits.stream().filter(h -> !excluded.contains(h.candidate().documentId())).limit(limit).toList();
        });
    }

    void checkSwitch(boolean original) {
        if (original) {
            assertFalse(enhanced);
            assertThrows(NoSuchFieldException.class, () -> RagRetrievalService.class.getDeclaredField("dispatcher"));
        } else {
            assertEquals(enhanced ? "GAP" : "LEGACY", String.valueOf(ReflectionTestUtils.getField(service, "listingMode")));
            assertEquals(enhanced, ReflectionTestUtils.getField(service, "dispatcher") != null);
            var visibility = Objects.requireNonNull(ReflectionTestUtils.getField(service, "visibility"));
            assertEquals(enhanced, ReflectionTestUtils.getField(visibility, "batch") != null);
        }
    }

    RagBaselineClient client(boolean versioned) {
        return caller.client(fixture, ledger, service, versioned, 7);
    }

    private RagSearchRequest request() {
        return new RagSearchRequest(1, UUID.randomUUID().toString(), SPACE, sample.query(), sample.filters(),
                sample.recall(), sample.fusion(), true, sample.rerankCandidates(), sample.candidateLimit(), RagFailurePolicy.STRICT);
    }

    int ranks() { return ranks.get(); }

    RagSearchResponse search(boolean versioned) {
        return client(versioned).search(request());
    }

    Map<String, Object> dualAuth() throws Exception {
        var results = new TreeMap<String, Object>();
        for (boolean versioned : List.of(false, true)) {
            calls.values().forEach(List::clear);
            int before = ranks();
            var response = search(versioned);
            assertEquals(enhanced ? "listing-gap-v1" : "rrf-v1", response.strategyVersion());
            assertEquals(RagSearchMode.HYBRID_RERANK, response.effectiveMode());
            assertTrue(response.failedStages().isEmpty());
            assertFalse(response.degraded());
            assertFalse(response.candidates().isEmpty());
            var keywords = calls.get(RagRecallMode.KEYWORD);
            assertEquals(keywords, calls.get(RagRecallMode.VECTOR));
            assertEquals(sample.query(), keywords.get(0));
            // 冻结样本 dev-same-11 有三项需求，首轮四个分支后应恰好追加一次补检。
            assertEquals(enhanced ? 5 : 1, keywords.size());
            assertEquals(1, ranks() - before);
            int branches = keywords.size();
            String hash = digest(JSON.writeValueAsBytes(response.candidates()));
            // 先拒绝错绑主体，再在已执行检索之后使调用方的第二次身份复核失效。
            var wrong = caller.client(fixture, ledger, service, versioned, 8);
            assertEquals(RagErrorCode.FORBIDDEN, assertThrows(RagException.class, () -> wrong.search(request())).code());
            assertEquals(1, ranks() - before);
            for (var route : calls.values()) assertEquals(branches, route.size());
            revokeAtReturn(versioned);
            assertEquals(2, ranks() - before);
            for (var route : calls.values()) assertEquals(branches * 2, route.size());
            results.put(versioned ? "versioned" : "legacy", Map.of("strategy", response.strategyVersion(),
                    "branchesPerRoute", branches, "orderedCandidates", hash, "rejectedBeforeAndAfter", true));
        }
        return results;
    }

    private void revokeAtReturn(boolean versioned) {
        var reader = (RagBaselineClient.Reader) Objects.requireNonNull(ReflectionTestUtils.getField(client(versioned), "reader"));
        var checks = new AtomicInteger();
        var expired = new RagBaselineClient.Reader((token, signature) -> {
            if (checks.incrementAndGet() == 2) throw new RagException(RagErrorCode.FORBIDDEN);
            return reader.auth().resolveRagPrincipal(token, signature);
        }, reader.search(), reader.authKey(), reader.credentials(), reader.actor(), versioned);
        var client = new RagBaselineClient(null, "listing-current",
                com.bkanent.rag.config.RagSecurityProperties.bytes(caller.key), expired);
        assertEquals(RagErrorCode.FORBIDDEN, assertThrows(RagException.class, () -> client.search(request())).code());
        assertEquals(2, checks.get());
    }

    void stop() { context.close(); }

    @Override public void close() throws Exception {
        stop();
        assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
        assertTrue(workers.getQueue().isEmpty());
    }
}
