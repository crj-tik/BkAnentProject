package com.bkanent.rag.retrieval;

import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.bkanent.common.rag.RagStage;
import com.bkanent.rag.security.http.RagHttpDeadline;

import java.util.List;
import java.util.concurrent.*;

/** 按计划逐批调度双路。调用线程负责协调，工作池内的任务绝不等待同池的其他任务。 */
final class RagListingDispatcher {
    private static final long MAX_ADMISSION_NANOS = TimeUnit.MILLISECONDS.toNanos(50);
    record Limits(int perRequest, int sharedSlots, int waiters, long maxAdmissionNanos) { }

    Limits limits() {
        int workersCount = workers.getMaximumPoolSize();
        return new Limits(Math.min(workersCount - 1, 2), workersCount - 1, workersCount, MAX_ADMISSION_NANOS);
    }
    record Timed<T>(T value, long millis) { }
    record Recall(Timed<List<RecallHit>> keywords, Timed<List<RecallHit>> vectors) { }

    private final ThreadPoolExecutor workers;
    private final Semaphore slots;
    private final Semaphore waiting;

    RagListingDispatcher(ThreadPoolExecutor workers) {
        this.workers = workers;
        // 所有试点请求共享上限，至少留一个工作线程给其他空间。
        slots = new Semaphore(workers.getMaximumPoolSize() - 1, true);
        waiting = new Semaphore(workers.getMaximumPoolSize());
    }

    Recall recall(RagListingBudget budget, Callable<List<RecallHit>> keyword, Callable<List<RecallHit>> vector) {
        long deadline = budget.recall();
        if (workers.getMaximumPoolSize() == 2) {
            return new Recall(one(budget, RagStage.KEYWORD, deadline, keyword),
                    one(budget, RagStage.VECTOR, deadline, vector));
        }
        var completed = new LinkedBlockingQueue<Job<List<RecallHit>>>();
        // KI-429 两路一起取得名额，避免临时只剩一个名额时先派发再丢弃关键词结果。
        long queued = acquire(budget, deadline, 2);
        Job<List<RecallHit>> k = null;
        Job<List<RecallHit>> v = null;
        try {
            k = submit(budget, RagStage.KEYWORD, deadline, keyword, completed, queued);
            v = submit(budget, RagStage.VECTOR, deadline, vector, completed, System.nanoTime());
            // 先处理已完成的一路，避免慢关键词路掩盖向量路的权限或依赖错误。
            var first = take(budget, deadline, completed);
            var firstResult = first.result();
            var secondResult = take(budget, deadline, completed).result();
            return first == k ? new Recall(firstResult, secondResult) : new Recall(secondResult, firstResult);
        } catch (RuntimeException | Error failure) {
            budget.stop();
            abort(k, budget);
            abort(v, budget);
            throw failure;
        }
    }

    <T> Timed<T> one(RagListingBudget budget, RagStage stage, long deadline, Callable<T> action) {
        var completed = new LinkedBlockingQueue<Job<T>>();
        long queued = acquire(budget, deadline, 1);
        Job<T> task = null;
        try {
            task = submit(budget, stage, deadline, action, completed, queued);
            return take(budget, deadline, completed).result();
        } catch (RuntimeException | Error failure) {
            budget.stop();
            abort(task, budget);
            throw failure;
        }
    }

    private long acquire(RagListingBudget budget, long deadline, int count) {
        budget.remaining(deadline);
        long queued = System.nanoTime();
        try {
            // 仅协调线程等待。限时、限人数，已排队的双路请求不被后来的单任务抢占。
            if (slots.tryAcquire(count, 0, TimeUnit.NANOSECONDS)) return queued;
            if (!waiting.tryAcquire()) throw rejected(budget);
            try {
                long wait = Math.min(MAX_ADMISSION_NANOS, budget.remaining(deadline));
                if (slots.tryAcquire(count, wait, TimeUnit.NANOSECONDS)) return queued;
                budget.remaining(deadline);
                throw rejected(budget);
            } finally {
                waiting.release();
            }
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new RagException(RagErrorCode.TIMEOUT);
        }
    }

    private void abort(Job<?> task, RagListingBudget budget) {
        // 只有提交成功才转交名额。未提交的由协调线程归还，运行中的仍等实际退出。
        if (task == null) slots.release();
        else task.abort(budget);
    }

    private <T> Job<T> submit(RagListingBudget budget, RagStage stage, long deadline, Callable<T> action,
                              BlockingQueue<Job<T>> completed, long enqueued) {
        budget.remaining(deadline);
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
        try {
            workers.execute(job);
            return job;
        } catch (RejectedExecutionException failure) {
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
