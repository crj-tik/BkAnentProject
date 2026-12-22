package com.bkanent.rag.security.http;

import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;

import java.time.Duration;

/** Absolute monotonic deadline. Open per stage; propagate explicitly to executor workers. */
public final class RagHttpDeadline implements AutoCloseable {
    private static final ThreadLocal<RagHttpDeadline> CURRENT = new ThreadLocal<>();
    private final RagHttpDeadline previous;
    private final long deadline;
    private final Runnable guard;

    private RagHttpDeadline(long deadline) {
        this(deadline, null);
    }

    private RagHttpDeadline(long deadline, Runnable guard) {
        previous = CURRENT.get();
        this.deadline = previous == null ? deadline : Math.min(previous.deadline, deadline);
        this.guard = guard;
        CURRENT.set(this);
    }

    public static RagHttpDeadline open(Duration budget) {
        if (budget == null || budget.isNegative() || budget.isZero() || budget.compareTo(Duration.ofSeconds(20)) > 0) {
            throw new RagException(RagErrorCode.INVALID_ARGUMENT, "deadline");
        }
        return new RagHttpDeadline(System.nanoTime() + budget.toNanos());
    }

    public static RagHttpDeadline until(long deadlineNanos) {
        return new RagHttpDeadline(deadlineNanos);
    }

    public static RagHttpDeadline until(long deadlineNanos, Runnable guard) {
        return new RagHttpDeadline(deadlineNanos, guard);
    }

    /** SDK 内部可能先完成向量化再发起检索，嵌套时仍需遵守外层请求的取消状态。 */
    public static void checkDispatch() {
        for (var scope = CURRENT.get(); scope != null; scope = scope.previous) {
            if (scope.guard != null) scope.guard.run();
        }
    }

    public static long capture(Duration maximum) {
        checkDispatch();
        long limit = System.nanoTime() + maximum.toNanos();
        var current = CURRENT.get();
        return current == null ? limit : Math.min(current.deadline, limit);
    }

    public static long remainingNanos(long deadlineNanos) {
        long remaining = deadlineNanos - System.nanoTime();
        if (remaining <= 0) {
            throw timeout();
        }
        return remaining;
    }

    static RagException timeout() {
        return new RagException(RagErrorCode.TIMEOUT);
    }

    @Override
    public void close() {
        if (previous == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(previous);
        }
    }
}
