package com.bkanent.media.model;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.model.MediaGenerateTaskRequest;
import com.bkanent.common.model.MediaImageFact;
import com.bkanent.common.model.MediaTaskResultDTO;
import com.bkanent.media.model.MediaImageItemResult.Attempt;
import com.bkanent.media.model.MediaImageItemResult.Outcome;
import com.bkanent.media.model.MediaImageItemResult.Status;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Batch state and transitions. Durable stores restore a snapshot inside a locked transaction. */
public class MediaTaskContext {
    private static final int MAX_ATTEMPTS = 4; // Initial attempt plus three automatic retries.

    private final MediaGenerateTaskRequest request;
    private final MediaBackgroundPermit permit;
    private final Clock clock;
    private final boolean boundBatch;
    private final RegenerationSource regenerationSource;
    private final long admittedAtMillis;
    private final List<MediaImageItemResult> items = new ArrayList<>();
    private volatile MediaTaskResultDTO result;

    public MediaTaskContext(String taskId, MediaGenerateTaskRequest request, MediaBackgroundPermit permit, Clock clock,
                            boolean boundBatch) {
        this(taskId, request, permit, clock, boundBatch, null);
    }

    public MediaTaskContext(String taskId, MediaGenerateTaskRequest request, MediaBackgroundPermit permit, Clock clock,
                            boolean boundBatch, RegenerationSource regenerationSource) {
        this.request = request;
        this.permit = permit;
        this.clock = clock;
        this.boundBatch = boundBatch;
        this.regenerationSource = regenerationSource;
        Instant admittedAt = clock.instant();
        this.admittedAtMillis = admittedAt.toEpochMilli();
        for (String angle : request.angles()) {
            UUID imageUuid;
            do {
                imageUuid = UUID.randomUUID();
            } while (regenerationSource != null && imageUuid.equals(regenerationSource.imageUuid()));
            items.add(new MediaImageItemResult(items.size(), angle, UUID.randomUUID(), imageUuid, 1,
                    Status.PENDING, null, null, List.of()));
        }
        this.result = new MediaTaskResultDTO(taskId, request.listingId(), request.contentId(), request.callerService(),
                request.taskType(), MediaTaskStatusEnum.QUEUED.name(), List.of(), null, null,
                "任务已入队，等待 Worker 消费", LocalDateTime.ofInstant(admittedAt, clock.getZone()), null);
    }

    public MediaTaskContext(MediaGenerateTaskRequest request, MediaBackgroundPermit permit, Clock clock,
                            boolean boundBatch, RegenerationSource regenerationSource, long admittedAtMillis,
                            MediaTaskResultDTO result, List<MediaImageItemResult> items) {
        this.request = request;
        this.permit = permit;
        this.clock = clock;
        this.boundBatch = boundBatch;
        this.regenerationSource = regenerationSource;
        this.admittedAtMillis = admittedAtMillis;
        this.result = result;
        this.items.addAll(items);
    }

    public boolean isBoundBatch() {
        return boundBatch;
    }

    public long getAdmittedAtMillis() {
        return admittedAtMillis;
    }

    public List<MediaImageFact> getSuccessfulImages() {
        return getItems().stream()
                .filter(item -> item.status() == Status.SUCCEEDED)
                .map(item -> new MediaImageFact(item.itemId().toString(), item.imageUuid().toString(),
                        item.version(), item.sha256()))
                .toList();
    }

    public MediaGenerateTaskRequest getRequest() {
        return request;
    }

    public MediaBackgroundPermit getPermit() {
        return permit;
    }

    public MediaTaskResultDTO getResult() {
        return result;
    }

    public synchronized List<MediaImageItemResult> getItems() {
        return List.copyOf(items);
    }

    public RegenerationSource getRegenerationSource() {
        return regenerationSource;
    }

    /** Projects the only request that may be issued for this exhausted slot. */
    public synchronized MediaGenerateTaskRequest regenerationRequest(UUID imageUuid) {
        var item = items.stream().filter(candidate -> candidate.imageUuid().equals(imageUuid)).findFirst()
                .orElseThrow(() -> new AuthzException(AuthzErrorCode.PERMISSION_DENIED));
        if (!boundBatch || item.status() != Status.FAILED_AWAITING_BROKER) {
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        // An old permit cannot run more work, but an already exhausted item can use a fresh permit.
        return new MediaGenerateTaskRequest(request.listingId(), request.contentId(), request.callerService(),
                request.taskType(), request.prompt(), List.of(item.angle()), 1);
    }

    public record RegenerationSource(String batchId, UUID imageUuid) { }

    public boolean isPermitActive() {
        return clock.instant().getEpochSecond() < permit.expiresAtEpochSecond();
    }

    public synchronized Attempt startAttempt(int itemIndex) {
        MediaImageItemResult item = items.get(itemIndex);
        if (!MediaTaskStatusEnum.RUNNING.name().equals(result.status()) || !item.status().canStartAttempt()
                || items.stream().anyMatch(other -> other.status() == Status.RUNNING)) {
            return null;
        }
        Instant startedAt = clock.instant();
        if (startedAt.getEpochSecond() >= permit.expiresAtEpochSecond()) {
            replace(item, Status.PERMIT_EXPIRED, null, null, item.attempts());
            return null;
        }
        List<Attempt> history = new ArrayList<>(item.attempts());
        Attempt attempt = new Attempt(history.size() + 1, startedAt, null, Outcome.RUNNING);
        history.add(attempt);
        replace(item, Status.RUNNING, null, null, history);
        return attempt;
    }

    public synchronized void finishAttempt(int itemIndex, int attemptNumber, Outcome outcome,
                                           String assetUrl, String sha256) {
        MediaImageItemResult item = items.get(itemIndex);
        if (item.status() != Status.RUNNING || item.attempts().size() != attemptNumber) {
            return; // Replayed or stale completion cannot append history or alter a successful upload.
        }
        Instant finishedAt = clock.instant();
        Status status = switch (outcome) {
            case SUCCEEDED -> {
                if (assetUrl == null || assetUrl.isBlank() || sha256 == null || !sha256.matches("[0-9a-f]{64}")) {
                    throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
                }
                yield Status.SUCCEEDED;
            }
            case PROVIDER_FAILURE, INVALID_PROVIDER_RESULT -> {
                if (finishedAt.getEpochSecond() >= permit.expiresAtEpochSecond()) yield Status.PERMIT_EXPIRED;
                yield attemptNumber < MAX_ATTEMPTS ? Status.FAILED_RETRYABLE : Status.FAILED_AWAITING_BROKER;
            }
            case UPLOAD_UNCONFIRMED -> Status.UPLOAD_UNCONFIRMED;
            case OUTCOME_UNCERTAIN -> Status.OUTCOME_UNCERTAIN;
            case PERMIT_EXPIRED -> Status.PERMIT_EXPIRED;
            case ABORTED -> Status.ABORTED;
            case RUNNING -> throw new IllegalArgumentException("Attempt outcome is not terminal");
        };
        List<Attempt> history = new ArrayList<>(item.attempts());
        Attempt started = history.get(attemptNumber - 1);
        history.set(attemptNumber - 1, new Attempt(attemptNumber, started.startedAt(), finishedAt, outcome));
        replace(item, status, status == Status.SUCCEEDED ? assetUrl : null,
                status == Status.SUCCEEDED ? sha256 : null, history);
    }

    /** The store checks permit identity before calling this atomic claim. */
    public synchronized boolean claim() {
        if (!MediaTaskStatusEnum.QUEUED.name().equals(result.status())) return false;
        if (!isPermitActive()) {
            transition(MediaTaskStatusEnum.FAILED, "媒体任务授权已过期，任务未执行");
            return false;
        }
        transition(MediaTaskStatusEnum.RUNNING, "Worker 正在处理消息");
        return true;
    }

    public synchronized void markDispatchFailed() {
        if (MediaTaskStatusEnum.QUEUED.name().equals(result.status())) {
            transition(MediaTaskStatusEnum.FAILED, "媒体任务入队失败");
        }
    }

    public synchronized boolean isAttemptRunning(int itemIndex, int attemptNumber) {
        MediaImageItemResult item = items.get(itemIndex);
        return item.status() == Status.RUNNING && item.attempts().size() == attemptNumber;
    }

    /** No replacement worker is allowed to resume this claim or replay an unconfirmed side effect. */
    public synchronized void expireIfActive() {
        if (isPermitActive()) return;
        if (MediaTaskStatusEnum.QUEUED.name().equals(result.status())) {
            claim(); // Records the expired, never-started task without granting a claim.
        } else if (MediaTaskStatusEnum.RUNNING.name().equals(result.status())) {
            finishBatch();
        }
    }

    public synchronized MediaTaskResultDTO finishBatch() {
        if (!MediaTaskStatusEnum.RUNNING.name().equals(result.status())) return result;
        long succeeded = items.stream().filter(item -> item.status() == Status.SUCCEEDED).count();
        if (succeeded == 0) {
            boolean uncertain = items.stream().anyMatch(item -> item.status() == Status.RUNNING
                    || item.status() == Status.OUTCOME_UNCERTAIN || item.status() == Status.UPLOAD_UNCONFIRMED);
            return transition(MediaTaskStatusEnum.FAILED, uncertain ? "媒体任务存在结果未确认的尝试；不会自动重跑"
                    : "媒体任务没有确认上传的素材");
        }
        if (succeeded < items.size()) {
            return transition(MediaTaskStatusEnum.PARTIAL_SUCCESS, "部分媒体素材生成完成；未完成项不会自动重跑");
        }
        return transition(MediaTaskStatusEnum.SUCCESS, "媒体素材生成完成并已上传到 MinIO");
    }

    private MediaTaskResultDTO transition(MediaTaskStatusEnum status, String message) {
        boolean finished = status != MediaTaskStatusEnum.RUNNING;
        if (finished) {
            boolean active = isPermitActive();
            for (MediaImageItemResult item : getItems()) {
                if (item.status() == Status.RUNNING) {
                    finishAttempt(item.index(), item.attempts().size(), Outcome.OUTCOME_UNCERTAIN, null, null);
                } else if (item.status().canStartAttempt()) {
                    replace(item, active ? Status.ABORTED : Status.PERMIT_EXPIRED, null, null, item.attempts());
                }
            }
        }
        List<String> urls = items.stream().filter(item -> item.status() == Status.SUCCEEDED)
                .map(MediaImageItemResult::assetUrl).toList();
        result = new MediaTaskResultDTO(result.taskId(), result.listingId(), result.contentId(),
                result.callerService(), result.taskType(), status.name(), urls, urls.isEmpty() ? null : urls.get(0),
                null, message, result.createdAt(), finished ? LocalDateTime.now(clock) : null);
        return result;
    }

    private void replace(MediaImageItemResult item, Status status, String assetUrl, String sha256,
                         List<Attempt> history) {
        items.set(item.index(), new MediaImageItemResult(item.index(), item.angle(), item.itemId(), item.imageUuid(),
                item.version(), status, assetUrl, sha256, history));
    }
}
