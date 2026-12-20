package com.bkanent.rag.evaluation;

import com.bkanent.common.rag.*;
import com.bkanent.rag.evaluation.RagDataset.Query;
import com.bkanent.rag.evaluation.RagOfflineScore.*;
import com.bkanent.rag.rerank.RerankValidator;
import com.bkanent.rag.retrieval.RagRetrievalService;
import com.bkanent.rag.retrieval.RecallHit;

import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/** 单请求一次采集。仅使用合成开发组；实际模型、鉴权和 MySQL 性能需另行实测。 */
final class RagLocalReplay {
    enum Fault { NONE, TRANSIENT_KEYWORD, VECTOR_DOWN, LEDGER_DOWN, RERANK_TIMEOUT }

    record Rank(String id, long revision, Double keyword, Double vector, Double fusion, Double rawRerank,
                Double relevance, RagScoreKind scoreKind, String version) {
        static Rank of(RagCandidate c) {
            return new Rank(c.documentId(), c.projectionVersion(), c.keywordScore(), c.vectorScore(),
                    c.fusionScore(), c.rawRerankScore(), c.relevanceScore(), c.scoreKind(), c.scoringVersion());
        }
    }

    record Trace(String requestId, RagSearchMode requested, RagSearchMode effective, String strategy,
                 int keywordCalls, int vectorCalls, int rerankCalls, long ledgerReads,
                 List<RagStageFailure> failures, List<Rank> ranking, Map<Stage, Outcome> outcomes) { }

    record Sample(Trace trace, List<RagStageStats> stages, long elapsedNanos) { }

    private static final List<RagFilter> ACTIVE = List.of(new RagFilter("active", RagFilterOperator.EQ, RagValue.bool(true)));
    private final RagReplayFixture fixture;
    private final Fault fault;
    private final AtomicInteger keywordCalls = new AtomicInteger();
    private final AtomicInteger vectorCalls = new AtomicInteger();
    private final AtomicInteger rerankCalls = new AtomicInteger();
    private boolean started;
    private List<RagCandidate> fused = List.of();
    private List<RagCandidate> reranked = List.of();

    RagLocalReplay(RagReplayFixture fixture, Fault fault) {
        this.fixture = fixture;
        this.fault = fault;
    }

    private List<RecallHit> recall(RagRecallMode mode, String query, List<RagFilter> filters, int limit) {
        boolean keyword = mode == RagRecallMode.KEYWORD;
        int count = (keyword ? keywordCalls : vectorCalls).incrementAndGet();
        if ((keyword && fault == Fault.TRANSIENT_KEYWORD && count == 1)
                || (!keyword && fault == Fault.VECTOR_DOWN)) {
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        return fixture.recall(mode, query, filters, limit);
    }

    private RagRetrievalService service() {
        return new RagRetrievalService(fixture,
                (space, q, filters, limit, time) -> recall(RagRecallMode.KEYWORD, q, filters, limit),
                (space, q, filters, limit, time) -> recall(RagRecallMode.VECTOR, q, filters, limit),
                (q, candidates, profile) -> {
                    rerankCalls.incrementAndGet();
                    fused = List.copyOf(candidates);
                    if (fault == Fault.RERANK_TIMEOUT) throw new RagException(RagErrorCode.TIMEOUT);
                    // 固定伪分只用输入序号，经过原版校验和归一化，不代表模型评分。
                    var scores = IntStream.range(0, candidates.size())
                            .mapToObj(i -> new RerankValidator.RankedIndex(i, 1.0 / (i + 1))).toList();
                    reranked = new RerankValidator().apply(candidates, scores, profile);
                    return reranked;
                },
                (space, candidate) -> {
                    if (fault == Fault.LEDGER_DOWN) throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
                    return fixture.ledger.visible(space, candidate);
                }, 2);
    }

    // 固定投影只有首行是结构化字段。地址门牌号、描述里的数字都不能替代面积或总价。
    static boolean supports(String content, RagDataset.Evidence fact) {
        String label = fact.factor().equals("小区") ? "房源标题" : fact.factor();
        String prefix = label + ": ";
        for (String field : content.split("\n", 2)[0].split("；")) {
            if (!field.startsWith(prefix)) continue;
            String value = field.substring(prefix.length());
            return switch (fact.factor()) {
                case "小区" -> value.startsWith(fact.value() + "·");
                case "总价" -> new BigDecimal(value).compareTo(new BigDecimal(fact.value())) == 0;
                default -> value.equals(fact.value());
            };
        }
        return false;
    }

    private static Hit evidence(Query query, RagCandidate actual, RagCandidate original) {
        if (original == null || actual.projectionVersion() != original.projectionVersion()
                || !actual.content().equals(original.content())) {
            throw new IllegalStateException("公开候选与采集版本不一致");
        }
        // 只在完成检索后用实际返回的正文核对标注，绝不把预期哈希填回缺失的命中。
        String hash = original.metadata().get("contentHash").scalar();
        Set<String> retained = new TreeSet<>();
        for (var fact : query.facts()) {
            if (!fact.verdict().equals("SUPPORT") || fact.value() == null) continue;
            if (fact.object().startsWith("listing:") && !actual.documentId().equals(fact.object())) continue;
            if (supports(actual.content(), fact)) retained.add(fact.factor());
        }
        return new Hit(actual.documentId(), Math.toIntExact(actual.projectionVersion()), hash, retained);
    }

    private Map<Stage, Outcome> capture(Query query, List<RagCandidate> output) {
        Map<String, RagCandidate> originals = fused.stream()
                .collect(Collectors.toMap(RagCandidate::documentId, Function.identity()));
        Map<Stage, Outcome> results = new EnumMap<>(Stage.class);
        // 开发组默认双路重排。RECALL 仅为可观测的重排输入池，不反推原始路内候选。
        Map.of(Stage.RECALL, fused, Stage.RERANK, reranked, Stage.RETURN, output).forEach((stage, pool) -> {
            List<Hit> hits = pool.stream().map(c -> evidence(query, c, originals.get(c.documentId()))).toList();
            results.put(stage, new Outcome(query.request().requestId(), null, hits, null));
        });
        return results;
    }

    Sample run(Query query) {
        return execute(query.request(), query, service -> service.search(query.request(), ACTIVE));
    }

    Sample mode(RagSearchRequest request) {
        return execute(request, null, service -> service.search(request, ACTIVE));
    }

    Sample authorized(RagSearchRequest request, RagReplayAuthorization auth, RagReplayAuthorization.Scenario scenario) {
        return execute(request, null, service -> auth.search(fixture, service, request, scenario));
    }

    private Sample execute(RagSearchRequest request, Query annotated,
                           Function<RagRetrievalService, RagSearchResponse> search) {
        if (started) throw new IllegalStateException("禁止跨请求复用采集器");
        started = true;
        long before = fixture.ledgerReads();
        RagRetrievalService service = service();
        try {
            long start = System.nanoTime();
            RagSearchResponse response = search.apply(service);
            long elapsed = System.nanoTime() - start;
            for (RagCandidate candidate : response.candidates()) {
                if (candidate.metadata().containsKey("contentHash")) throw new IllegalStateException("内部哈希外泄");
            }
            Map<Stage, Outcome> stages = annotated == null ? Map.of() : capture(annotated, response.candidates());
            Trace trace = new Trace(request.requestId(), response.requestedMode(), response.effectiveMode(),
                    response.strategyVersion(), keywordCalls.get(), vectorCalls.get(), rerankCalls.get(),
                    fixture.ledgerReads() - before, response.failedStages(),
                    response.candidates().stream().map(Rank::of).toList(), stages);
            return new Sample(trace, response.stageStats(), elapsed);
        } finally {
            service.close();
        }
    }
}
