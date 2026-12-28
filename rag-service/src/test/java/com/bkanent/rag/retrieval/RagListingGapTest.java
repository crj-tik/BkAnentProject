package com.bkanent.rag.retrieval;

import com.bkanent.common.rag.*;
import com.bkanent.rag.index.RagIndexService;
import com.bkanent.rag.security.RagAccessControl.SearchAccess;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.bkanent.rag.retrieval.RagListingGap.Reason;
import static com.bkanent.rag.retrieval.RagListingQueryTest.query;
import static com.bkanent.rag.retrieval.RetrievalTestFixtures.ranked;
import static com.bkanent.rag.retrieval.RetrievalTestFixtures.registry;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RagListingGapTest {
    private static final String SAME = "云庭的交通、学区和装修";
    private static final String INDEPENDENT = "分别查甲的交通、乙的装修、丙的学区";
    private static final String FULL = "交通: 步行300米至地铁站；学区: 实验小学划片；装修: 木地板";
    private static final String MISSING = "交通: 步行300米至地铁站；学区: 暂无；装修: 木地板";
    private final RagIndexService ledger = mock(RagIndexService.class);
    private final RagFilter mandatory = new RagFilter("active", RagFilterOperator.EQ, RagValue.bool(true));

    private static RecallHit hit(String id, int revision, String title, String fields, RagRecallMode route) {
        String hash = "hash-" + id + revision;
        return new RecallHit(new RagCandidate(id, "listing", id, "房源标题: " + title + "；" + fields,
                revision, "schema-1", List.of(route), route == RagRecallMode.KEYWORD ? 0.7 : null,
                route == RagRecallMode.VECTOR ? 0.5 : null, null, null, null, null, null,
                Map.of("contentHash", RagValue.string(hash))), hash);
    }

    private static RagCandidate doc(String title, String fields) {
        return hit(title, 1, title, fields, RagRecallMode.KEYWORD).candidate();
    }

    private static RagListingGap decide(String text, int limit, RagCandidate... docs) {
        var plan = RagListingPlan.create(query(text, 100, 80, limit), RagListingPlan.Mode.GAP,
                TimeUnit.SECONDS.toNanos(1), 3);
        var pool = List.of(docs);
        return RagListingGap.decide(plan, pool, RagListingEvidence.assess(plan.intent(), pool), limit);
    }

    @Test
    void tightReturnCapacityEitherReservesBothRoutesOrNeither() {
        for (int spare = 0; spare <= 10; spare++) {
            var plan = RagListingPlan.create(query(SAME, 100, 100, 200 - spare), RagListingPlan.Mode.GAP,
                    TimeUnit.SECONDS.toNanos(1), 3);
            assertEquals(spare >= 2, plan.keywordReserve() > 0 && plan.vectorReserve() > 0);
            assertEquals(spare < 2 ? 0 : spare, plan.keywordReserve() + plan.vectorReserve());
        }
    }

    @Test
    void recheckCountersDistinguishRevisionsAndDoNotExposeIds() {
        var kept = doc("云庭", FULL);
        var old = hit("private", 1, "甲", MISSING, RagRecallMode.VECTOR).candidate();
        var current = hit("private", 2, "甲", FULL, RagRecallMode.VECTOR).candidate();
        var before = new RagListingRound.Pool(null, List.of(kept, old), null);
        var after = new RagListingRound.Pool(null, List.of(kept, current), null);
        assertEquals(new RagListingRound.Change(1, 1, 1), after.changeFrom(before));
        assertFalse(after.changeFrom(before).toString().contains("private"));
    }

    @Test
    void candidateShortageHasPriorityEvenWhenOneDocumentIsComplete() {
        var gap = decide(SAME, 2, doc("云庭", FULL));
        assertEquals(Reason.SHORTAGE, gap.reason());
        assertEquals(0, gap.stream());
        assertEquals(new RagListingPlan.Branch(SAME, 10, 8), gap.branch());
        assertEquals(Reason.NO_RESERVE, decide("交通和学区", 2, doc("云庭", MISSING)).reason());
    }

    @Test
    void bestCurrentDocumentCannotBorrowSupportingFactsFromAnother() {
        var a = doc("云庭·1栋", MISSING);
        var b = doc("云庭·2栋", "交通: 暂无；学区: 实验小学划片；装修: 暂无");
        var gap = decide(SAME, 2, a, b);
        assertEquals(Reason.FACTOR, gap.reason());
        assertEquals(2, gap.stream());
        assertEquals("云庭 划片学校", gap.branch().text());
        assertEquals(gap, decide(SAME, 2, b, a));
        assertFalse(gap.toString().contains("云庭"));
    }

    @Test
    void independentGapUsesItsOwnObjectAndSkipsConflict() {
        var a = doc("甲", "交通: 附近没有地铁；学区: 实验小学划片");
        var b = doc("乙", "装修: 暂无");
        var c = doc("丙", "学区: 暂无");
        var gap = decide(INDEPENDENT, 2, c, a, b);
        assertEquals("乙 装潢", gap.branch().text());
        assertEquals("丙 划片学校", decide(INDEPENDENT, 2, a, doc("乙", "装修: 木地板")).branch().text());
        assertEquals("甲 出行", decide(INDEPENDENT, 2, doc("甲", "交通: 未知"), c, b).branch().text());
    }

    @Test
    void completeUnsupportedOrUnanswerableGapsStopBeforeDispatch() {
        assertEquals(Reason.COVERED, decide(SAME, 1, doc("云庭", FULL)).reason());
        assertEquals(Reason.NO_FIELD, decide(SAME, 1,
                doc("云庭", "交通: 步行300米至地铁站；装修: 木地板")).reason());
        assertEquals(Reason.NO_EXPRESSION, decide("云庭的地铁信息、学区和装修", 1,
                doc("云庭", "交通: 暂无；学区: 实验小学划片；装修: 木地板")).reason());
        for (var traffic : List.of("附近没有地铁", "距离地铁站300米，同一站距离又记为2000米")) {
            assertEquals(Reason.BLOCKED, decide(SAME, 1,
                    doc("云庭", "交通: " + traffic + "；学区: 实验小学划片；装修: 木地板")).reason());
        }
    }

    private SearchAccess access() {
        long now = System.nanoTime();
        return new SearchAccess(List.of(mandatory), now, now + TimeUnit.SECONDS.toNanos(3));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void secondReviewRechecksEveryRawHitAndRemovesDeletedVersionsEvenWithEmptySupplement(boolean empty) {
        var q = query(SAME, 100, 80, 2);
        var reads = new AtomicInteger();
        var ranks = new AtomicInteger();
        var k = new ArrayList<Integer>();
        var v = new ArrayList<Integer>();
        when(ledger.visibleBatch(eq(q.spaceId()), anyList(), any(Runnable.class))).thenAnswer(call -> {
            call.getArgument(2, Runnable.class).run();
            List<RagCandidate> raw = call.getArgument(1);
            int pass = reads.incrementAndGet();
            assertEquals(pass == 1 || empty ? 16 : 18, raw.size());
            // 首轮两路同一文档只占一个候选。补检期间该房源被删除，另一房源的旧版始终不可见。
            return raw.stream().map(c -> pass == 1 ? c.documentId().equals("removed")
                    : c.documentId().equals("current") && c.projectionVersion() == 2).toList();
        });
        var service = new RagRetrievalService(registry(), refill(q, RagRecallMode.KEYWORD, k, empty),
                refill(q, RagRecallMode.VECTOR, v, empty), (text, pool, profile) -> {
                    ranks.incrementAndGet();
                    assertEquals(q.query(), text);
                    assertEquals(1, pool.size());
                    assertEquals("current", pool.get(0).documentId());
                    assertEquals(2, pool.get(0).projectionVersion());
                    return ranked(pool, profile);
                }, new RagHitVisibility(ledger, "batch-v1"), null, 3, "gap-v1");
        try {
            var response = service.searchAuthorized(q, access());
            assertEquals(2, reads.get());
            assertEquals(empty ? 0 : 1, ranks.get());
            assertEquals("listing-gap-v1", response.strategyVersion());
            assertEquals(empty ? 0 : 1, response.candidates().size());
            assertEquals(List.of(45, 15, 15, 15, 10), k);
            assertEquals(List.of(36, 12, 12, 12, 8), v);
            assertTrue(response.candidates().stream().allMatch(c -> c.metadata().isEmpty()));
        } finally {
            service.close();
        }
    }

    private RagRetrievalService.ScopedRecall refill(RagSearchRequest q, RagRecallMode route, List<Integer> limits,
                                                    boolean empty) {
        return (space, text, filters, n, remaining, excluded) -> {
            assertEquals(List.of(mandatory, q.filters().get(0)), filters);
            limits.add(n);
            if (limits.size() <= 4) {
                assertTrue(excluded.isEmpty());
                return List.of(hit("removed", 1, "云庭", MISSING, route), hit("current", 1, "云庭", FULL, route));
            }
            assertEquals(q.query(), text);
            assertEquals(Set.of("removed"), excluded);
            return empty ? List.of() : List.of(hit("current", 2, "云庭", FULL, route));
        };
    }

    @ParameterizedTest
    @ValueSource(strings = {"ledger", "branch", "success"})
    void targetedLookupUsesOneExtraPairAndNeverRetriesLedgerOrReopensOriginal(String outcome) {
        var q = query(SAME, 100, 100, 1);
        var reads = new AtomicInteger();
        var ranks = new AtomicInteger();
        var queries = new ArrayList<String>();
        when(ledger.visibleBatch(eq(q.spaceId()), anyList(), any(Runnable.class))).thenAnswer(call -> {
            call.getArgument(2, Runnable.class).run();
            if (reads.incrementAndGet() == 2 && outcome.equals("ledger")) throw new IllegalStateException();
            List<RagCandidate> all = call.getArgument(1);
            return all.stream().map(c -> true).toList();
        });
        RagRetrievalService.ScopedRecall keyword = (space, text, filters, n, remaining, excluded) -> {
            queries.add(text);
            assertTrue(excluded.isEmpty());
            if (queries.size() < 5) return List.of(hit("a", 1, "云庭", MISSING, RagRecallMode.KEYWORD));
            if (outcome.equals("branch")) throw new RagException(RagErrorCode.TIMEOUT);
            return List.of(hit("b", 1, "云庭", FULL, RagRecallMode.KEYWORD));
        };
        var service = new RagRetrievalService(registry(), keyword, (s, text, f, n, d, ids) -> List.of(),
                (text, pool, profile) -> {
                    ranks.incrementAndGet();
                    assertEquals(SAME, text);
                    assertEquals(List.of("a", "b"), pool.stream().map(RagCandidate::documentId).toList());
                    return ranked(pool, profile);
                }, new RagHitVisibility(ledger, "batch-v1"), null, 3, "gap-v1");
        try {
            if (outcome.equals("success")) {
                var response = service.searchAuthorized(q, access());
                assertEquals(1, response.candidates().size());
                assertEquals("a", response.candidates().get(0).documentId());
            } else {
                var failure = assertThrows(RagException.class, () -> service.searchAuthorized(q, access()));
                assertEquals(outcome.equals("ledger") ? RagErrorCode.DEPENDENCY_UNAVAILABLE : RagErrorCode.TIMEOUT,
                        failure.code());
            }
            assertEquals(List.of(SAME, "云庭 交通", "云庭 学区", "云庭 装修", "云庭 划片学校"), queries);
            assertEquals(outcome.equals("branch") ? 1 : 2, reads.get());
            assertEquals(outcome.equals("success") ? 1 : 0, ranks.get());
        } finally {
            service.close();
        }
    }
}
