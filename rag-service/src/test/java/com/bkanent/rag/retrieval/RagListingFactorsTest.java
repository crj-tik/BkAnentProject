package com.bkanent.rag.retrieval;

import com.bkanent.common.rag.*;
import com.bkanent.rag.index.RagIndexService;
import com.bkanent.rag.security.RagAccessControl.SearchAccess;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.bkanent.rag.retrieval.RetrievalTestFixtures.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RagListingFactorsTest {
    private final RagIndexService ledger = mock(RagIndexService.class);
    private final RagFilter mandatory = new RagFilter("active", RagFilterOperator.EQ, RagValue.bool(true));
    private final RagSearchRequest request = RagListingQueryTest.query("云庭的交通、学区和装修", 100, 80, 2);
    private final List<String> inputs = List.of(request.query(), "云庭 交通", "云庭 学区", "云庭 装修");

    private SearchAccess access() {
        long now = System.nanoTime();
        return new SearchAccess(List.of(mandatory), now, now + TimeUnit.SECONDS.toNanos(3));
    }

    private RagRetrievalService service(RagRetrievalService.Recall k, RagRetrievalService.Recall v,
                                        RagRetrievalService.Rerank rank) {
        return new RagRetrievalService(registry(), k, v, rank, new RagHitVisibility(ledger, "batch-v1"),
                null, 3, "factors-v1");
    }

    private RagRetrievalService.Recall route(RagRecallMode mode, List<Integer> limits) {
        return (s, text, filters, n, duration) -> {
            assertEquals(List.of(mandatory, request.filters().get(0)), filters);
            assertThrows(UnsupportedOperationException.class, () -> filters.add(mandatory));
            int branch = limits.size();
            assertEquals(inputs.get(branch), text);
            limits.add(n);
            return switch (branch) {
                case 0 -> List.of(hit("base", 0.2, mode), hit("late", 0.8, mode));
                case 1 -> List.of(hit("base", 0.99, mode), hit("one", 0.4, mode), hit("tail", 0.3, mode));
                case 2 -> List.of(hit("two", 0.9, mode), hit("one", 0.5, mode));
                default -> List.of(hit("late", 0.7, mode));
            };
        };
    }

    @Test
    void tooLittleTimeForRerankingSelectsOriginalBeforeAnyBranchIsSent() {
        var calls = new AtomicInteger();
        RagRetrievalService.Recall recall = (s, text, filters, n, time) -> {
            assertEquals(request.query(), text);
            assertTrue(n == 100 || n == 80);
            calls.incrementAndGet();
            return List.of();
        };
        var service = service(recall, recall, (text, pool, profile) -> fail("空池不应重排"));
        try {
            long now = System.nanoTime();
            var window = new SearchAccess(List.of(mandatory), now, now + TimeUnit.MILLISECONDS.toNanos(250));
            assertEquals("rrf-v1", service.searchAuthorized(request, window).strategyVersion());
            assertEquals(2, calls.get());
            verifyNoInteractions(ledger);
        } finally {
            service.close();
        }
    }

    @Test
    void batchBeforeDedupAndOneRerankOnFullPoolPreserveOriginalScopeAndScores() {
        var k = new ArrayList<Integer>();
        var v = new ArrayList<Integer>();
        var ranks = new AtomicInteger();
        when(ledger.visibleBatch(eq(request.spaceId()), anyList(), any(Runnable.class))).thenAnswer(call -> {
            call.getArgument(2, Runnable.class).run();
            List<RagCandidate> hits = call.getArgument(1);
            assertEquals(16, hits.size());
            // 原句和末支收到同 ID。原句命中未通过复核，末支的真实原分必须保留。
            return hits.stream().map(c -> !c.documentId().equals("late") || c == hits.get(14) || c == hits.get(15)).toList();
        });
        var service = service(route(RagRecallMode.KEYWORD, k), route(RagRecallMode.VECTOR, v), (query, pool, profile) -> {
            ranks.incrementAndGet();
            assertEquals(request.query(), query);
            assertEquals(List.of("base", "one", "two", "late", "tail"),
                    pool.stream().map(RagCandidate::documentId).toList());
            assertEquals(0.2, pool.get(0).keywordScore());
            assertEquals(0.4, pool.get(1).vectorScore());
            assertEquals(0.7, pool.get(3).keywordScore());
            assertEquals(0.7, pool.get(3).vectorScore());
            return List.of(pool.get(4), pool.get(2), pool.get(0), pool.get(1), pool.get(3));
        });
        try {
            var response = service.searchAuthorized(request, access());
            assertEquals(List.of(45, 15, 15, 15), k);
            assertEquals(List.of(36, 12, 12, 12), v);
            assertEquals(1, ranks.get());
            assertEquals(RagListingPlan.VERSION, response.strategyVersion());
            assertEquals(List.of("tail", "two"), response.candidates().stream().map(RagCandidate::documentId).toList());
            assertTrue(response.candidates().stream().allMatch(c -> c.metadata().isEmpty()));
            verify(ledger).visibleBatch(eq(request.spaceId()), anyList(), any(Runnable.class));
            verifyNoMoreInteractions(ledger);
        } finally {
            service.close();
        }
    }

    @Test
    void conflictingCopiesCannotHideBehindEarlierRank() {
        var first = hit("same", 0.1, RagRecallMode.KEYWORD);
        var later = new RecallHit(first.candidate(), "other");
        var a = new RagHitVisibility.Routes(List.of(first), List.of());
        var b = new RagHitVisibility.Routes(List.of(later), List.of());
        assertEquals(RagErrorCode.INDEX_CONFLICT, assertThrows(RagException.class,
                () -> RagListingMerge.merge(List.of(a, b))).code());
    }

    @Test
    void strictBranchFailureDoesNotReturnPartialResultsOrRestartOriginal() {
        var calls = new ArrayList<String>();
        var rank = mock(RagRetrievalService.Rerank.class);
        var service = service((s, q, f, n, d) -> {
            calls.add(q);
            if (!q.equals(request.query())) throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
            return List.of(hit("base", 1, RagRecallMode.KEYWORD));
        }, (s, q, f, n, d) -> List.of(), rank);
        try {
            assertEquals(RagErrorCode.DEPENDENCY_UNAVAILABLE, assertThrows(RagException.class,
                    () -> service.searchAuthorized(request, access())).code());
            assertEquals(List.of(request.query(), "云庭 交通", "云庭 交通"), calls);
            verifyNoInteractions(ledger, rank);
        } finally {
            service.close();
        }
    }
}
