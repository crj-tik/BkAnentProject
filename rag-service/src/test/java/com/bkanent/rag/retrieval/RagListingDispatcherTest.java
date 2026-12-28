package com.bkanent.rag.retrieval;

import com.bkanent.common.rag.*;
import com.bkanent.rag.storage.RagSpaceDefinition.Limits;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static com.bkanent.rag.retrieval.RetrievalTestFixtures.hit;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(10)
class RagListingDispatcherTest {
    private final CountDownLatch firstCompleted = new CountDownLatch(1);
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(3, 3, 0, SECONDS, new ArrayBlockingQueue<>(2)) {
        @Override protected void afterExecute(Runnable task, Throwable failure) {
            // 等首个任务已把结果写入完成队列再放行另一侧，避免用睡眠推测到达顺序。
            firstCompleted.countDown();
        }
    };
    private final RagListingDispatcher dispatcher = new RagListingDispatcher(workers);
    private final AtomicLong now = new AtomicLong(System.nanoTime());
    private final long started = now.get();
    private final List<RecallHit> keyword = List.of(hit("k", 1, RagRecallMode.KEYWORD));
    private final List<RecallHit> vector = List.of(hit("v", .5, RagRecallMode.VECTOR));

    private RagListingBudget budget() {
        var limits = new Limits(100, 200, 5, 8192, 102400, 40960, 5000, 3000, 1000);
        return new RagListingBudget(now::get, limits, started, Long.MAX_VALUE, Long.MAX_VALUE, 2, 2, 4);
    }

    @AfterEach
    void close() throws InterruptedException {
        workers.shutdownNow();
        assertTrue(workers.awaitTermination(3, SECONDS));
    }

    @ParameterizedTest
    @EnumSource(RagRecallMode.class)
    void outOfOrderRoutesRetryOnlyFailedAdapterAndKeepOriginalIdentity(RagRecallMode first) {
        var budget = budget();
        budget.reserveBranch(2, 2);
        var attempts = new AtomicInteger();
        var result = dispatcher.recall(budget, () -> {
            if (first == RagRecallMode.VECTOR) assertTrue(firstCompleted.await(2, SECONDS));
            return keyword;
        }, () -> {
            if (first == RagRecallMode.KEYWORD) assertTrue(firstCompleted.await(2, SECONDS));
            if (attempts.incrementAndGet() == 1) throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
            return vector;
        });
        budget.acceptRecall(result.keywords().value().size(), result.vectors().value().size(), 12);
        assertEquals(keyword, result.keywords().value());
        assertEquals(vector, result.vectors().value());
        assertEquals(1, budget.stats().keywordAttempts());
        assertEquals(2, budget.stats().vectorAttempts());
        assertEquals(List.of(new RagListingBudget.BranchAttempts(0, false, 2, 2, 1, 2)), budget.stats().byBranch());
        assertEquals(RagErrorCode.DEPENDENCY_UNAVAILABLE, assertThrows(RagException.class,
                () -> dispatcher.one(budget, RagStage.LEDGER, budget.overall(), () -> {
                    budget.beforeRead();
                    throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
                })).code());
        assertEquals(1, budget.stats().ledgerReads());
    }

    @Test
    void lateSuccessAndExpiredRetryAreBothRejected() {
        var budget = budget();
        var error = assertThrows(RagException.class, () -> dispatcher.one(budget, RagStage.VECTOR, budget.recall(), () -> {
            now.set(budget.recall());
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        }));
        assertEquals(RagErrorCode.TIMEOUT, error.code());
        assertEquals(1, budget.stats().vectorAttempts());
        now.set(started);
        var later = budget();
        var late = assertThrows(RagException.class, () -> dispatcher.one(later, RagStage.RERANK, later.overall(), () -> {
            now.set(later.overall());
            return "late";
        }));
        assertEquals(RagErrorCode.TIMEOUT, late.code());
    }

    @Test
    void failedSiblingCancelsImmediatelyButLateWorkerKeepsItsPermit() throws Exception {
        var budget = budget();
        var entered = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try {
            var failure = assertThrows(RagException.class, () -> dispatcher.recall(budget, () -> {
                entered.countDown();
                try {
                    release.await();
                } catch (InterruptedException expected) {
                    // 模拟驱动收到中断后仍占用连接和线程。
                    interrupted.countDown();
                    release.await();
                }
                return keyword;
            }, () -> {
                assertTrue(entered.await(2, SECONDS));
                throw new RagException(RagErrorCode.FORBIDDEN);
            }));
            assertEquals(RagErrorCode.FORBIDDEN, failure.code());
            assertTrue(interrupted.await(2, SECONDS));
            assertEquals(1, budget.stats().cancelled());
            var next = budget();
            var partial = new AtomicInteger();
            assertEquals(RagErrorCode.DEPENDENCY_UNAVAILABLE, assertThrows(RagException.class,
                    () -> dispatcher.recall(next, () -> { partial.incrementAndGet(); return keyword; }, () -> vector)).code());
            assertEquals(1, next.stats().rejected());
            assertEquals(0, partial.get());
            assertEquals("other", workers.submit(() -> "other").get(2, SECONDS));
        } finally {
            release.countDown();
        }
    }

    @Test
    void pairWaitUsesTheOriginalDeadlineAndReturnsBothPermitsBeforeSubmit() {
        var budget = budget();
        var entered = new AtomicInteger();
        // 只余一个名额。模拟等到另一个名额释放时请求已过期，不能再派发任一路。
        var slots = new Semaphore(1, true) {
            @Override public boolean tryAcquire(int permits, long timeout, TimeUnit unit) throws InterruptedException {
                assertEquals(2, permits);
                if (timeout > 0) {
                    assertTrue(unit.toMillis(timeout) <= 50);
                    now.set(budget.recall());
                    release();
                }
                return super.tryAcquire(permits, timeout, unit);
            }
        };
        ReflectionTestUtils.setField(dispatcher, "slots", slots);
        var error = assertThrows(RagException.class, () -> dispatcher.recall(budget,
                () -> { entered.incrementAndGet(); return keyword; }, () -> vector));
        assertEquals(RagErrorCode.TIMEOUT, error.code());
        assertEquals(0, entered.get());
        assertEquals(0, workers.getTaskCount());
        assertEquals(2, slots.availablePermits());
        assertEquals(0, budget.stats().rejected());
    }

    @Test
    void rejectingSecondSubmissionRollsBackOnlyTheUnstartedPair() throws Exception {
        var ready = new CountDownLatch(3);
        var release = new CountDownLatch(1);
        var slots = (Semaphore) ReflectionTestUtils.getField(dispatcher, "slots");
        try {
            for (int i = 0; i < 3; i++) workers.submit(() -> { ready.countDown(); release.await(); return null; });
            assertTrue(ready.await(2, SECONDS));
            // 队列只剩一个位置。首路已经提交，第二路被执行器拒绝，两者归还路径不同。
            var filler = workers.submit(() -> { });
            for (int i = 0; i < 2; i++) {
                var budget = budget();
                assertEquals(RagErrorCode.DEPENDENCY_UNAVAILABLE, assertThrows(RagException.class,
                        () -> dispatcher.recall(budget, () -> keyword, () -> vector)).code());
                assertEquals(1, budget.stats().cancelled());
                assertEquals(1, budget.stats().rejected());
                assertEquals(2, slots.availablePermits());
                assertEquals(1, workers.getQueue().size());
            }
            release.countDown();
            filler.get(2, SECONDS);
            assertEquals(vector, dispatcher.recall(budget(), () -> keyword, () -> vector).vectors().value());
        } finally {
            release.countDown();
        }
    }

    @Test
    void expiredQueuedTaskCannotTouchAdapterAndFullQueueReturnsPermit() throws Exception {
        var release = new CountDownLatch(1);
        var entered = new CountDownLatch(3);
        var coordinator = Executors.newSingleThreadExecutor();
        try {
            for (int i = 0; i < 3; i++) workers.submit(() -> { entered.countDown(); release.await(); return null; });
            assertTrue(entered.await(2, SECONDS));
            var queued = budget();
            var calls = new AtomicInteger();
            var pending = coordinator.submit(() -> dispatcher.one(queued, RagStage.KEYWORD, queued.recall(), calls::incrementAndGet));
            long until = System.nanoTime() + SECONDS.toNanos(2);
            while (workers.getQueue().isEmpty() && System.nanoTime() < until) Thread.onSpinWait();
            assertEquals(1, workers.getQueue().size());
            var filler = workers.submit(() -> { });
            for (int i = 0; i < 2; i++) {
                var rejected = budget();
                assertEquals(RagErrorCode.DEPENDENCY_UNAVAILABLE, assertThrows(RagException.class,
                        () -> dispatcher.one(rejected, RagStage.KEYWORD, rejected.recall(), calls::incrementAndGet)).code());
                assertEquals(1, rejected.stats().rejected());
            }
            now.set(queued.recall());
            release.countDown();
            var failure = assertThrows(ExecutionException.class, () -> pending.get(2, SECONDS));
            assertEquals(RagErrorCode.TIMEOUT, ((RagException) failure.getCause()).code());
            assertEquals(0, calls.get());
            filler.get(2, SECONDS);
            now.set(started);
            assertEquals(keyword, dispatcher.recall(budget(), () -> keyword, () -> vector).keywords().value());
        } finally {
            release.countDown();
            coordinator.shutdownNow();
        }
    }
}
