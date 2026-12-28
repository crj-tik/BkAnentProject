package com.bkanent.rag.retrieval;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.bkanent.common.rag.*;
import com.bkanent.rag.index.RagIndexService;
import com.bkanent.rag.security.RagAccessControl.SearchAccess;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static com.bkanent.common.rag.RagRecallMode.KEYWORD;
import static com.bkanent.common.rag.RagRecallMode.VECTOR;
import static com.bkanent.rag.retrieval.RetrievalTestFixtures.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RagListingMergeTest {
    private static final String QUERY = "交通、学区和装修";
    private static final List<String> TEXTS = List.of(QUERY, "交通", "学区", "装修");
    private static final RagFilter SCOPE = new RagFilter("active", RagFilterOperator.EQ, RagValue.bool(true));
    private static final RagFilter REGION = new RagFilter("region", RagFilterOperator.EQ, RagValue.string("南区"));
    private final RagIndexService ledger = mock(RagIndexService.class);

    private RecallHit doc(String id, RagRecallMode route, double score) {
        String fields = switch (id) {
            case "甲" -> "交通: 2号线；装修: 木地板";
            case "丁" -> "交通: 2号线；学区: 云小学划片；装修: 木地板";
            default -> "学区: 云小学划片";
        };
        return new RecallHit(new RagCandidate(id, "listing", id, "房源标题: " + id + "；" + fields,
                2, "schema-1", List.of(route), route == KEYWORD ? score : null, route == VECTOR ? score : null,
                null, null, null, null, null, Map.of("region", REGION.value(), "ownerId", RagValue.string("private"),
                "contentHash", RagValue.string("hash-" + id))), "hash-" + id);
    }

    private RagRetrievalService.Recall route(RagRecallMode route, RagRecallMode first, List<CountDownLatch> gates) {
        var calls = new AtomicInteger();
        return (s, q, filters, n, time) -> {
            int i = calls.getAndIncrement();
            assertEquals(TEXTS.get(i), q);
            assertEquals(List.of(SCOPE, REGION), filters);
            assertEquals(i == 0 ? 45 : 15, n);
            var hits = route == KEYWORD ? switch (i) {
                case 0 -> List.of(doc("甲", route, 2));
                case 1 -> List.of(doc("甲", route, 90), doc("丁", route, 4), doc("戊", route, 6));
                case 2 -> List.of(doc("己", route, 3));
                default -> List.of(doc("庚", route, 7));
            } : switch (i) {
                case 0 -> List.of(doc("乙", route, .92));
                case 1 -> List.of(doc("戊", route, .85));
                case 2 -> List.of(doc("丁", route, .75));
                default -> List.of(doc("甲", route, -.1));
            };
            if (route == first) gates.get(i).countDown();
            else {
                try {
                    assertTrue(gates.get(i).await(1, TimeUnit.SECONDS));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    fail(interrupted);
                }
            }
            return hits;
        };
    }

    private List<RagCandidate> run(RagRecallMode first, int capacity, int limit) {
        var gates = IntStream.range(0, 4).mapToObj(i -> new CountDownLatch(1)).toList();
        var request = new RagSearchRequest(1, "test-merge", "listing.knowledge", QUERY, List.of(REGION),
                new RagRecallOptions(true, null, 100, 100), new RagFusionOptions(null, 17, 2.0, .5),
                true, capacity, limit, RagFailurePolicy.STRICT);
        var calls = new AtomicInteger();
        var service = new RagRetrievalService(registry(), route(KEYWORD, first, gates), route(VECTOR, first, gates),
                (query, pool, profile) -> {
                    calls.incrementAndGet();
                    assertEquals(QUERY, query);
                    // 关键词为甲丁己庚戊，向量为乙戊丁甲。甲的重复原分 90 不能取代原句分或多投一票。
                    assertEquals(List.of("甲", "丁", "戊", "己", "庚", "乙").subList(0, capacity),
                            pool.stream().map(RagCandidate::documentId).toList());
                    assertEquals(2.0 / 18 + .5 / 21, pool.get(0).fusionScore());
                    assertEquals(2.0, pool.get(0).keywordScore());
                    assertEquals(-.1, pool.get(0).vectorScore());
                    if (capacity == 1) return ranked(pool, profile);
                    assertEquals(2.0 / 19 + .5 / 20, pool.get(1).fusionScore());
                    assertEquals(2.0 / 22 + .5 / 19, pool.get(2).fusionScore());
                    return ranked(pool, profile, 5, 0, 3, 4, 2, 1);
                }, new RagHitVisibility(ledger, "batch-v1"), null, 3, "factors-v1");
        try {
            long now = System.nanoTime();
            var response = service.searchAuthorized(request, new SearchAccess(List.of(SCOPE), now,
                    now + TimeUnit.SECONDS.toNanos(5)));
            assertEquals(1, calls.get());
            assertEquals(RagListingPlan.VERSION, response.strategyVersion());
            assertEquals(List.of(5, 4, capacity, capacity),
                    response.stageStats().stream().map(RagStageStats::candidateCount).toList());
            assertEquals(limit, response.candidates().size());
            return response.candidates();
        } finally {
            service.close();
        }
    }

    @Test
    void oppositeCompletionOrdersKeepWeightedRanksScoresAndCoverageAfterProjection() {
        when(ledger.visibleBatch(anyString(), anyList(), any(Runnable.class))).thenAnswer(call -> {
            call.getArgument(2, Runnable.class).run();
            List<RagCandidate> hits = call.getArgument(1);
            assertEquals(10, hits.size());
            return hits.stream().map(hit -> true).toList();
        });
        var logger = (Logger) LoggerFactory.getLogger(RagRetrievalService.class);
        Level original = logger.getLevel();
        var records = new ListAppender<ILoggingEvent>();
        records.start();
        logger.addAppender(records);
        logger.setLevel(Level.DEBUG);
        try {
            var output = run(KEYWORD, 6, 5);
            assertEquals(output, run(VECTOR, 6, 5));
            assertEquals(List.of("乙", "甲", "己", "庚", "戊"), output.stream().map(RagCandidate::documentId).toList());
            assertEquals(List.of(VECTOR), output.get(0).sources());
            assertNull(output.get(0).keywordScore());
            assertEquals(.92, output.get(0).vectorScore());
            assertEquals(List.of(KEYWORD, VECTOR), output.get(1).sources());
            for (int i = 0; i < output.size(); i++) {
                var c = output.get(i);
                assertEquals(Map.of("region", REGION.value()), c.metadata());
                assertEquals(1.0 / (i + 1), c.rawRerankScore());
                assertEquals(c.rawRerankScore(), c.relevanceScore());
                assertEquals(RagScoreKind.SEMANTIC_NORMALIZED, c.scoreKind());
                assertEquals("semantic-1", c.scoringVersion());
            }
            // 再让融合上限先排除唯一完整文档，区分重排前与截断后丢失。
            run(VECTOR, 1, 1);
            verify(ledger, times(3)).visibleBatch(anyString(), anyList(), any(Runnable.class));
            verifyNoMoreInteractions(ledger);
            var evidence = records.list.stream().map(ILoggingEvent::getFormattedMessage)
                    .filter(line -> line.startsWith("listingEvidence ")).toList();
            assertEquals(3, evidence.size());
            for (int i = 0; i < evidence.size(); i++) {
                var line = evidence.get(i);
                assertTrue(line.contains("recalled=Coverage[covered=3, required=3"));
                assertTrue(line.contains("rerankPool=Coverage[covered=" + (i == 2 ? 2 : 3) + ", required=3"));
                assertTrue(line.contains("returned=Coverage[covered=2, required=3"));
                assertFalse(line.contains("丁") || line.contains(QUERY) || line.contains("private"));
            }
        } finally {
            logger.detachAppender(records);
            logger.setLevel(original);
            records.stop();
        }
    }

    @Test
    void branchAndCoverageDetailsStayOutOfTheRpcContract() {
        assertEquals(List.of("contractVersion", "requestId", "spaceId", "strategyVersion", "requestedMode",
                "effectiveMode", "degraded", "failedStages", "candidates", "stageStats"), fields(RagSearchResponse.class));
        assertEquals(List.of("documentId", "sourceType", "sourceId", "content", "projectionVersion", "schemaVersion",
                "sources", "keywordScore", "vectorScore", "fusionScore", "rawRerankScore", "relevanceScore",
                "scoreKind", "scoringVersion", "metadata"), fields(RagCandidate.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"drop", "duplicate", "replace", "score", "order", "unranked"})
    void invalidRerankCannotHideBehindTheReturnLimit(String fault) {
        var request = RagListingQueryTest.query(QUERY, 100, 100, 1);
        var calls = new AtomicInteger();
        when(ledger.visibleBatch(anyString(), anyList(), any(Runnable.class))).thenAnswer(call -> {
            call.getArgument(2, Runnable.class).run();
            return List.of(true, true);
        });
        var service = new RagRetrievalService(registry(),
                (s, q, f, n, d) -> QUERY.equals(q) ? List.of(doc("甲", KEYWORD, 2), doc("乙", KEYWORD, 1)) : List.of(),
                (s, q, f, n, d) -> List.of(), (q, pool, profile) -> {
                    calls.incrementAndGet();
                    var valid = ranked(pool, profile);
                    var a = valid.get(0);
                    var b = valid.get(1);
                    return switch (fault) {
                        case "drop" -> List.of(a);
                        case "duplicate" -> List.of(a, a);
                        case "replace" -> ranked(List.of(pool.get(0), doc("丁", KEYWORD, 1).candidate()), profile);
                        case "score" -> List.of(a, new RagCandidate(b.documentId(), b.sourceType(), b.sourceId(),
                                b.content(), b.projectionVersion(), b.schemaVersion(), b.sources(), 90.0, b.vectorScore(),
                                b.fusionScore(), b.rawRerankScore(), b.relevanceScore(), b.scoreKind(), b.scoringVersion(),
                                b.metadata()));
                        case "order" -> List.of(b, a);
                        default -> pool;
                    };
                }, new RagHitVisibility(ledger, "batch-v1"), null, 3, "factors-v1");
        try {
            long now = System.nanoTime();
            var access = new SearchAccess(List.of(SCOPE), now, now + TimeUnit.SECONDS.toNanos(5));
            assertEquals(RagErrorCode.RERANK_PROTOCOL_ERROR, assertThrows(RagException.class,
                    () -> service.searchAuthorized(request, access)).code());
            assertEquals(1, calls.get());
            verify(ledger).visibleBatch(anyString(), anyList(), any(Runnable.class));
            verifyNoMoreInteractions(ledger);
        } finally {
            service.close();
        }
    }

    private List<String> fields(Class<?> type) {
        return Arrays.stream(type.getRecordComponents()).map(RecordComponent::getName).toList();
    }
}
