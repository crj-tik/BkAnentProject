package com.bkanent.media.service.impl;

import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzFreshness;
import com.bkanent.common.authz.AuthorizationContext;
import com.bkanent.common.authz.AuthorizationStatus;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.model.MediaGenerateTaskRequest;
import com.bkanent.media.model.MediaBackgroundPermit;
import com.bkanent.media.model.MediaImageItemResult.Outcome;
import com.bkanent.media.model.MediaTaskContext.RegenerationSource;
import com.bkanent.media.model.MediaTaskStatusEnum;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaTaskStoreServiceImplTest {
    @Test
    void taskIdOnlyLocatesTaskAndOwnerMustMatchSignedPermit() {
        var store = new MediaTaskStoreServiceImpl();
        var request = new MediaGenerateTaskRequest(101L, null, "media-worker-service", "LISTING_IMAGE",
                "prompt", List.of("living-room"), 1);
        var permit = permit("task-73", 73L);
        store.createQueuedTask("task-73", request, permit);

        assertThat(store.getTaskResult("task-73", "73", false).status())
                .isEqualTo(MediaTaskStatusEnum.QUEUED.name());
        assertThatThrownBy(() -> store.getTaskResult("task-73", "74", false))
                .isInstanceOf(AuthzException.class);

        var claim = store.claimQueuedTask("task-73", permit);
        assertThat(claim.snapshot().getResult().status()).isEqualTo(MediaTaskStatusEnum.RUNNING.name());
        assertThat(store.claimQueuedTask("task-73", permit)).isNull();
        int attempt = store.startAttempt(claim, 0).number();
        store.finishAttempt(claim, 0, attempt, Outcome.SUCCEEDED, "asset", "a".repeat(64));
        assertThat(store.finishTask(claim).status()).isEqualTo(MediaTaskStatusEnum.SUCCESS.name());
    }

    @Test
    void repeatedAttemptCompletionCannotAppendOrOverwriteAnImage() {
        var store = new MediaTaskStoreServiceImpl();
        var request = new MediaGenerateTaskRequest(101L, null, "media-worker-service", "LISTING_IMAGE",
                "prompt", List.of("living-room"), 1);
        var permit = permit("task-73", 73L);
        store.createQueuedTask("task-73", request, permit);
        assertThatThrownBy(() -> store.createQueuedTask("task-73", request, permit)).isInstanceOf(AuthzException.class);
        var task = store.claimQueuedTask("task-73", permit);
        store.markDispatchFailed("task-73");

        int first = store.startAttempt(task, 0).number();
        assertThat(store.startAttempt(task, 0)).isNull();
        store.finishAttempt(task, 0, first, Outcome.PROVIDER_FAILURE, null, null);
        store.finishAttempt(task, 0, first, Outcome.PROVIDER_FAILURE, null, null);
        int second = store.startAttempt(task, 0).number();
        store.finishAttempt(task, 0, first, Outcome.SUCCEEDED, "stale", "b".repeat(64));
        store.finishAttempt(task, 0, second, Outcome.SUCCEEDED, "confirmed", "a".repeat(64));
        store.finishAttempt(task, 0, second, Outcome.SUCCEEDED, "duplicate", "b".repeat(64));

        assertThat(store.startAttempt(task, 0)).isNull();
        assertThat(first).isEqualTo(1);
        assertThat(second).isEqualTo(2);
        assertThat(task.snapshot().getItems().get(0).attempts()).hasSize(2);
        assertThat(store.finishTask(task).assetUrls()).containsExactly("confirmed");
    }

    @Test
    void expiredPermitFailsQueuedTaskWithoutGivingWorkerAClaim() {
        var store = new MediaTaskStoreServiceImpl();
        var request = new MediaGenerateTaskRequest(101L, null, "media-worker-service", "LISTING_IMAGE",
                "prompt", List.of("living-room"), 1);
        var expiredPermit = permit("task-expired", 73L, -1);
        store.createQueuedTask("task-expired", request, expiredPermit);

        assertThat(store.claimQueuedTask("task-expired", expiredPermit)).isNull();
        assertThat(store.getTaskResult("task-expired", "73", false).status())
                .isEqualTo(MediaTaskStatusEnum.FAILED.name());
        assertThat(store.findTaskContext("task-expired").getItems().get(0).attempts()).isEmpty();
    }

    @Test
    void concurrentExactRegenerationReplaysOnlyAdmitOneSuccessor() throws Exception {
        var store = new MediaTaskStoreServiceImpl();
        String originalId = UUID.randomUUID().toString();
        String newBatchId = UUID.randomUUID().toString();
        var request = new MediaGenerateTaskRequest(101L, null, "media-worker-service", "LISTING_IMAGE",
                "prompt", List.of("living-room"), 1);
        var originalPermit = permit(originalId, 73L);
        assertThat(store.admitBoundBatch(originalId, request, originalPermit)).isTrue();
        var original = store.claimQueuedTask(originalId, originalPermit);
        for (int i = 1; i <= 4; i++) {
            assertThat(store.startAttempt(original, 0).number()).isEqualTo(i);
            store.finishAttempt(original, 0, i, Outcome.PROVIDER_FAILURE, null, null);
        }
        store.finishTask(original);
        var source = new RegenerationSource(originalId, original.snapshot().getItems().get(0).imageUuid());
        var replacementPermit = permit(newBatchId, 73L);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var ready = new CountDownLatch(2);
            var start = new CountDownLatch(1);
            Callable<Boolean> click = () -> {
                ready.countDown();
                if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("test start timed out");
                return store.admitRegeneration(newBatchId, source, request, replacementPermit);
            };
            var first = executor.submit(click);
            var second = executor.submit(click);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(List.of(first.get(5, TimeUnit.SECONDS), second.get(5, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
            assertThat(store.findOwnedBoundBatch(newBatchId, "73").getRegenerationSource()).isEqualTo(source);
        } finally {
            executor.shutdownNow();
        }
    }

    private MediaBackgroundPermit permit(String taskId, long actorId) {
        return permit(taskId, actorId, 20);
    }

    private MediaBackgroundPermit permit(String taskId, long actorId, long permitLifetimeSeconds) {
        long now = Instant.now().getEpochSecond();
        String hash = "c".repeat(64);
        String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        var context = new AuthorizationContext(Long.toString(actorId), 1, 0, hash,
                List.of("listing.assets.bind.own", "media.generate.background", "media.task.submit.own"),
                "agent-service", "entry", "run", "session", hash, hash, nonce,
                now, now + 20, now + 20, Map.of("BROKER", 901L), AuthzContract.ALGORITHM, "auth-test", null);
        var freshness = new AuthzFreshness(Long.toString(actorId), 1, 0, AuthorizationStatus.ACTIVE, hash,
                now, now + 20, nonce, AuthzContract.ALGORITHM, "auth-test", null);
        return new MediaBackgroundPermit(taskId, "d".repeat(64), Long.toString(actorId), 901L, 101L,
                now + permitLifetimeSeconds, context, freshness, "media-test", "signature");
    }
}
