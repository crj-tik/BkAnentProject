package com.bkanent.rag.retrieval;

import com.bkanent.common.rag.*;
import com.bkanent.rag.storage.RagSpaceDefinition.Limits;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class RagListingBudgetTest {
    private static final long MS = 1_000_000;
    private final AtomicLong now = new AtomicLong(25 * MS);
    private final Limits limits = new Limits(100, 100, 5, 64, 300, 200, 120, 60, 30);
    private final RagListingBudget budget = new RagListingBudget(now::get, limits, 0, 110 * MS, 150 * MS, 2, 3, 4);

    @Test
    void admissionRechecksAfterParsingAndPublishesEffectiveBounds() {
        var shortWindow = new RagListingBudget(now::get, limits, 0, 110 * MS, 64 * MS, 4, 4, 5);
        assertEquals(4 * MS, shortWindow.expansionWindow());
        now.addAndGet(1);
        assertFalse(shortWindow.admitExpansion(4));
        assertEquals(0, shortWindow.stats().branches());
        assertTrue(shortWindow.admitExpansion(3));
        assertEquals(29 * MS, shortWindow.recall());
        shortWindow.reserveBranch(2, 2);
        var stats = shortWindow.stats();
        assertEquals(1, stats.branches());
        assertEquals(5, stats.rerankLimit());
        assertEquals(300, stats.recallByteLimit());
        assertEquals(200, stats.rerankByteLimit());
        assertEquals(29 * MS, stats.recallWindowNanos());
        assertEquals(30 * MS, stats.rerankWindowNanos());
        assertEquals(64 * MS, stats.totalWindowNanos());
        assertEquals(5 * MS, stats.returnReserveNanos());
        assertEquals(1, stats.retryLimit());
        assertEquals(4, stats.firstBranchLimit());
        now.set(29 * MS);
        assertEquals(RagErrorCode.TIMEOUT, assertThrows(RagException.class,
                () -> shortWindow.begin(RagStage.VECTOR, shortWindow.overall(), now.get())).code());
        assertThrows(RagException.class, shortWindow::beforeRead);
        assertEquals(0, shortWindow.stats().vectorAttempts());
        assertEquals(0, shortWindow.stats().ledgerReads());
        assertThrows(RagException.class, () -> budget.prepareRerank(1, -1));
    }

    @Test
    void noNewBranchAtByteLimitAndNoRankingInTheReturnReserve() {
        assertTrue(budget.admitExpansion(3));
        budget.reserveBranch(1, 1);
        budget.acceptRecall(1, 1, 300);
        assertEquals("recallTextBudget", assertThrows(RagException.class,
                () -> budget.reserveBranch(1, 1)).field());
        assertEquals(1, budget.stats().branches());
        now.set(105 * MS);
        assertEquals(RagErrorCode.TIMEOUT, assertThrows(RagException.class,
                () -> budget.prepareRerank(1, 1)).code());
        assertEquals(0, budget.stats().rerankCount());
    }

    @Test
    void initialChecksQueueAndRetryConsumeTheSameWindow() {
        assertEquals(35 * MS, budget.remaining(budget.recall()));
        budget.begin(RagStage.VECTOR, budget.recall(), 20 * MS);
        now.set(59 * MS);
        budget.begin(RagStage.VECTOR, budget.recall(), 20 * MS);
        assertEquals(MS, budget.remaining(budget.recall()));
        assertEquals(5 * MS, budget.stats().queuedNanos());
        assertEquals(2, budget.stats().vectorAttempts());
        assertEquals(RagErrorCode.DEPENDENCY_UNAVAILABLE, assertThrows(RagException.class,
                () -> budget.begin(RagStage.VECTOR, budget.recall(), 59 * MS)).code());
        now.set(60 * MS);
        assertEquals(RagErrorCode.TIMEOUT, assertThrows(RagException.class,
                () -> budget.begin(RagStage.KEYWORD, budget.recall(), 59 * MS)).code());
        assertEquals(0, budget.stats().keywordAttempts());
    }

    @Test
    void eachRouteHasItsOwnLimitAndTextCannotOverflow() {
        assertThrows(RagException.class, () -> budget.acceptRecall(3, 1, 60));
        assertThrows(RagException.class, () -> budget.acceptRecall(1, 4, 60));
        assertEquals("recallTextBudget", assertThrows(RagException.class, () -> budget.acceptRecall(2, 3, 301)).field());
        budget.acceptRecall(2, 3, 300);
        assertEquals(300, budget.stats().recallBytes());
        assertThrows(RagException.class, () -> budget.prepareRerank(5, 100));
        assertThrows(RagException.class, () -> budget.prepareRerank(4, 201));
        assertEquals(55 * MS, budget.prepareRerank(4, 200));
        assertThrows(RagException.class, () -> budget.prepareRerank(1, 50));
    }

    @Test
    void newBranchResetsOnlyRouteRetryAndDebitsEvenEmptyBatches() {
        budget.reserveBranch(1, 1);
        budget.begin(RagStage.KEYWORD, budget.recall(), now.get());
        budget.begin(RagStage.KEYWORD, budget.recall(), now.get());
        assertThrows(RagException.class, () -> budget.reserveBranch(1, 1));
        assertThrows(RagException.class, () -> budget.acceptRecall(2, 1, 50));
        budget.acceptRecall(1, 1, 240);
        budget.reserveBranch(1, 1);
        var queued = budget.stats().byBranch();
        budget.begin(RagStage.KEYWORD, budget.recall(), now.get());
        assertThrows(RagException.class, () -> budget.acceptRecall(1, 1, 61));
        assertEquals(List.of(new RagListingBudget.BranchAttempts(0, false, 1, 1, 2, 0),
                new RagListingBudget.BranchAttempts(1, false, 1, 1, 1, 0)), budget.stats().byBranch());
        assertEquals(0, queued.get(1).keywordAttempts());
        assertThrows(UnsupportedOperationException.class, queued::clear);
        budget.acceptRecall(0, 0, 0);
        assertEquals(3, budget.stats().keywordAttempts());
        assertEquals(2, budget.stats().reservedKeywords());
        assertEquals(1, budget.stats().keywordHits());
        assertEquals(240, budget.stats().recallBytes());
        assertThrows(RagException.class, () -> budget.reserveBranch(1, 1));
        assertThrows(RagException.class, () -> budget.acceptRecall(0, 0, 0));
    }

    @Test
    void optionalWindowReservesRerankTimeAndDoesNotRenewAuthorization() {
        var shortWindow = initialReview(55, 149);
        assertEquals(RagListingBudget.Admission.TIME, shortWindow.reserveSupplement(1, 1));
        assertEquals(3, shortWindow.stats().reservedKeywords());
        assertEquals(55 * MS, shortWindow.prepareRerank(1, 10));
        var noText = initialReview(110, 300);
        assertEquals(RagListingBudget.Admission.TEXT, noText.reserveSupplement(1, 1));
        var expired = initialReview(110, 100);
        now.set(61 * MS);
        assertEquals(RagListingBudget.Admission.TIME, expired.reserveSupplement(1, 1));
        now.set(110 * MS);
        assertEquals(RagErrorCode.AUTHENTICATION_EXPIRED, assertThrows(RagException.class,
                () -> expired.reserveSupplement(1, 1)).code());
    }

    @Test
    void onlyOneSupplementAuthorizesOneNewLedgerReview() {
        var request = initialReview(80, 297);
        assertThrows(RagException.class, () -> request.begin(RagStage.LEDGER, request.overall(), now.get()));
        assertEquals(RagListingBudget.Admission.CAPACITY, request.reserveSupplement(2, 1));
        assertEquals(RagListingBudget.Admission.RESERVED, request.reserveSupplement(1, 1));
        assertEquals(new RagListingBudget.BranchAttempts(3, true, 1, 1, 0, 0), request.stats().byBranch().get(3));
        assertEquals(45 * MS, request.recall());
        assertThrows(RagException.class, () -> request.reserveBranch(1, 1));
        assertThrows(RagException.class, () -> request.acceptRecall(1, 1, 4));
        request.acceptRecall(1, 1, 3);
        request.begin(RagStage.LEDGER, request.overall(), now.get());
        assertEquals(RagListingBudget.Admission.CAPACITY, request.reserveSupplement(1, 1));
        assertThrows(RagException.class, () -> request.begin(RagStage.LEDGER, request.overall(), now.get()));
        assertEquals(300, request.stats().recallBytes());
    }

    private RagListingBudget initialReview(long window, int bytes) {
        var request = new RagListingBudget(now::get, limits, 0, 120 * MS, window * MS, 4, 4, 4);
        for (int i = 0; i < 3; i++) {
            request.reserveBranch(1, 1);
            // 此夹具要走完三支再检验补检准入。首支就耗尽时由独立用例验证第二支被拒绝。
            request.acceptRecall(1, 0, i == 2 ? bytes : 0);
        }
        request.begin(RagStage.LEDGER, request.overall(), now.get());
        return request;
    }

    @Test
    void earlierUpstreamOrAuthorizationDeadlineStopsFurtherReadsAndRanking() {
        now.set(98 * MS);
        assertEquals(110 * MS, budget.prepareRerank(1, 10));
        var limited = new RagListingBudget(now::get, limits, 0, 110 * MS, 100 * MS, 2, 3, 4);
        limited.beforeRead();
        now.set(100 * MS);
        assertEquals(RagErrorCode.AUTHENTICATION_EXPIRED, assertThrows(RagException.class, limited::beforeRead).code());
        assertEquals(1, limited.stats().ledgerReads());
        assertThrows(RagException.class, () -> limited.prepareRerank(1, 10));
        budget.stop();
        assertThrows(RagException.class, budget::beforeRead);
    }
}
