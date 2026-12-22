package com.bkanent.rag.retrieval;

import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.bkanent.common.rag.RagStage;
import com.bkanent.rag.security.http.RagHttpDeadline;

import java.util.List;
import java.util.concurrent.*;

/** 按计划逐批调度双路。调用线程负责协调，工作池内的任务绝不等待同池的其他任务。 */
final class RagListingDispatcher {
    record Timed<T>(T value, long millis) { }
    record Recall(Timed<List<RecallHit>> keywords, Timed<List<RecallHit>> vectors) { }

    private final ThreadPoolExecutor workers;
    private final Semaphore slots;

    RagListingDispatcher(ThreadPoolExecutor workers) {
        this.workers = workers;
        // 所有试点请求共享上限，至少留一个工作线程给其他空间。
        slots = new Semaphore(workers.getMaximumPoolSize() - 1);
    }

    Recall recall(RagListingBudget budget, Callable<List<RecallHit>> keyword, Callable<List<RecallHit>> vector) {
        long deadline = budget.recall();
        if (workers.getMaximumPoolSize() == 2) {
            return new Recall(one(budget, RagStage.KEYWORD, deadline, keyword),
                    one(budget, RagStage.VECTOR, deadline, vector));
        }
        var completed = new LinkedBlockingQueue<Job<List<RecallHit>>>();
        var k = submit(budget, RagStage.KEYWORD, deadline, keyword, completed);
        Job<List<RecallHit>> v = null;
        try {
            v = submit(budget, RagStage.VECTOR, deadline, vector, completed);
            // 先处理已完成的一路，避免慢关键词路掩盖向量路的权限或依赖错误。
            var first = take(budget, deadline, completed);
            var firstResult = first.result();
            var secondResult = take(budget, deadline, completed).result();
            return first == k ? new Recall(firstResult, secondResult) : new Recall(secondResult, firstResult);
        } catch (RuntimeException failure) {
            budget.stop();
            k.abort(budget);
            if (v != null) v.abort(budget);
            throw failure;
        }
    }

    <T> Timed<T> one(RagListingBudget budget, RagStage stage, long deadline, Callable<T> action) {
        var completed = new LinkedBlockingQueue<Job<T>>();
        var task = submit(budget, stage, deadline, action, completed);
        try {
            return take(budget, deadline, completed).result();
        } catch (RuntimeException failure) {
            budget.stop();
            task.abort(budget);
            throw failure;
        }
    }

    private <T> Job<T> submit(RagListingBudget budget, RagStage stage, long deadline, Callable<T> action,
                              BlockingQueue<Job<T>> completed) {
        budget.remaining(deadline);
        long enqueued = System.nanoTime();
        var job = new Job<>(() -> {
            long start = System.nanoTime();
            try (var ignored = RagHttpDeadline.until(deadline, () -> budget.remaining(deadline))) {
                for (int attempt = 0; ; attempt++) {
                    budget.begin(stage, deadline, enqueued);
                    try {
                        T value = action.call();
                        budget.remaining(deadline);
                        return new Timed<>(value, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
                    } catch (Exception failure) {
                        var error = RagRetrievalService.classify(failure);
                        if (stage == RagStage.LEDGER || attempt != 0
                                || error.code() != RagErrorCode.DEPENDENCY_UNAVAILABLE) throw error;
                    }
                }
            }
        }, completed);
        if (!slots.tryAcquire()) throw rejected(budget);
        try {
            workers.execute(job);
            return job;
        } catch (RejectedExecutionException failure) {
            slots.release();
            throw rejected(budget);
        }
    }

    private static RagException rejected(RagListingBudget budget) {
        budget.rejected();
        return new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
    }

    private <T> Job<T> take(RagListingBudget budget, long deadline, BlockingQueue<Job<T>> completed) {
        try {
            var job = completed.poll(budget.remaining(deadline), TimeUnit.NANOSECONDS);
            budget.remaining(deadline);
            if (job == null) throw new RagException(RagErrorCode.TIMEOUT);
            return job;
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new RagException(RagErrorCode.TIMEOUT);
        }
    }

    private final class Job<T> extends FutureTask<Timed<T>> {
        private final BlockingQueue<Job<T>> completed;

        Job(Callable<Timed<T>> action, BlockingQueue<Job<T>> completed) {
            super(action);
            this.completed = completed;
        }

        @Override public void run() {
            try {
                super.run();
            } finally {
                // cancel(true) 可能先于后端真正停止。只有工作线程退出或排队任务被移除才归还许可。
                slots.release();
                if (!isCancelled()) completed.add(this);
            }
        }

        void abort(RagListingBudget budget) {
            if (cancel(true)) {
                budget.cancelled();
                if (workers.remove(this)) slots.release();
            }
        }

        Timed<T> result() {
            try {
                return get();
            } catch (ExecutionException failure) {
                throw RagRetrievalService.classify(failure.getCause());
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new RagException(RagErrorCode.TIMEOUT);
            }
        }
    }
}
