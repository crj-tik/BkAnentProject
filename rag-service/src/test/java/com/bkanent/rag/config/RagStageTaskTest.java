package com.bkanent.rag.config;

import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RagStageTaskTest {
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void probeResultIsInvisibleUntilItsLeaseIsReleased(boolean authenticationFailure) throws Exception {
        var releasing = new CountDownLatch(1);
        var finishRelease = new CountDownLatch(1);
        var releases = new AtomicInteger();
        var refusal = new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        var task = new ManagedRagSpaceRegistry.StageTask(() -> {
            if (authenticationFailure) throw refusal;
            return null;
        }, () -> {
            releases.incrementAndGet();
            releasing.countDown();
            awaitWithoutInterrupt(finishRelease);
        });
        Thread worker = start(task);
        try {
            assertThat(releasing.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(task.isDone()).as("result cannot exit before lease cleanup").isFalse();
        } finally {
            finishRelease.countDown();
            worker.join(5000);
        }
        if (authenticationFailure) {
            assertThatThrownBy(() -> task.get(5, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class).hasCause(refusal);
        } else {
            assertThat(task.get(5, TimeUnit.SECONDS)).isNull();
        }
        assertThat(releases).hasValue(1);
    }

    @Test
    void cancellingActiveProbeRetainsLeaseUntilBackendCallExits() throws Exception {
        var entered = new CountDownLatch(1);
        var finishProbe = new CountDownLatch(1);
        var releases = new AtomicInteger();
        var task = new ManagedRagSpaceRegistry.StageTask(() -> {
            entered.countDown();
            awaitWithoutInterrupt(finishProbe);
            return null;
        }, releases::incrementAndGet);
        Thread worker = start(task);
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(task.cancel(true)).isTrue();
            assertThat(task.isCancelled()).isTrue();
            assertThat(releases).hasValue(0);
        } finally {
            finishProbe.countDown();
            worker.join(5000);
        }
        assertThat(worker.isAlive()).isFalse();
        assertThat(releases).hasValue(1);
    }

    @Test
    void cancellingQueuedProbeReleasesExactlyOnceAndNeverCallsBackend() {
        var invoked = new AtomicInteger();
        var releases = new AtomicInteger();
        var task = new ManagedRagSpaceRegistry.StageTask(() -> {
            invoked.incrementAndGet();
            return null;
        }, releases::incrementAndGet);
        assertThat(task.cancel(true)).isTrue();
        task.run();
        assertThat(task.cancel(true)).isFalse();
        assertThat(invoked).hasValue(0);
        assertThat(releases).hasValue(1);
    }

    private static Thread start(Runnable action) {
        Thread thread = new Thread(action);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static void awaitWithoutInterrupt(CountDownLatch latch) {
        boolean interrupted = false;
        try {
            for (;;) {
                try {
                    latch.await();
                    return;
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
}
