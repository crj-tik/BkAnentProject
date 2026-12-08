package com.bkanent.media.service.impl;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.model.MediaGenerateTaskRequest;
import com.bkanent.common.model.MediaImageFact;
import com.bkanent.common.model.MediaTaskResultDTO;
import com.bkanent.media.model.MediaBackgroundPermit;
import com.bkanent.media.model.MediaImageItemResult.Attempt;
import com.bkanent.media.model.MediaImageItemResult.Outcome;
import com.bkanent.media.model.MediaTaskContext;
import com.bkanent.media.model.MediaTaskContext.RegenerationSource;
import com.bkanent.media.service.MediaTaskStoreService;

import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Process-local compatibility ledger. Bound submissions require JDBC in the application. */
public class MediaTaskStoreServiceImpl implements MediaTaskStoreService {
    private final Map<String, MediaTaskContext> taskStore = new ConcurrentHashMap<>();
    private final Map<String, UUID> claims = new ConcurrentHashMap<>();
    // Guarded by admitRegeneration. The link lives on the new task, not in the source history.
    private final Map<RegenerationSource, String> regeneratedBatchIds = new HashMap<>();
    private final Clock clock;
    private final boolean allowBoundBatches;

    MediaTaskStoreServiceImpl() {
        this(Clock.systemDefaultZone());
    }

    MediaTaskStoreServiceImpl(Clock clock) {
        this(clock, true);
    }

    public MediaTaskStoreServiceImpl(Clock clock, boolean allowBoundBatches) {
        this.clock = clock;
        this.allowBoundBatches = allowBoundBatches;
    }

    @Override
    public MediaTaskResultDTO createQueuedTask(String taskId, MediaGenerateTaskRequest request,
                                               MediaBackgroundPermit permit) {
        if (taskId == null || request == null || permit == null || !taskId.equals(permit.taskId())) {
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        MediaTaskContext context = taskStore.compute(taskId, (id, existing) -> {
            if (existing != null) throw new AuthzException(AuthzErrorCode.REPLAY_DETECTED);
            return new MediaTaskContext(id, request, permit, clock, false);
        });
        return context.getResult();
    }

    @Override
    public boolean admitBoundBatch(String batchId, MediaGenerateTaskRequest request, MediaBackgroundPermit permit) {
        requireBoundBatches();
        requireBoundPermit(batchId, request, permit);
        MediaTaskContext existing = taskStore.get(batchId);
        if (existing == null) {
            var admitted = new MediaTaskContext(batchId, request, permit, clock, true);
            existing = taskStore.putIfAbsent(batchId, admitted);
            if (existing == null) return true;
        }
        requireOwnedBoundBatch(existing, permit.ownerActorId());
        if (existing.getRegenerationSource() != null || !existing.getRequest().equals(request)) {
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        return false;
    }

    @Override
    public synchronized boolean admitRegeneration(String newBatchId, RegenerationSource source,
                                                  MediaGenerateTaskRequest request, MediaBackgroundPermit permit) {
        requireBoundBatches();
        requireBoundPermit(newBatchId, request, permit);
        if (source == null || newBatchId.equals(source.batchId())) {
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        if (clock.instant().getEpochSecond() >= permit.expiresAtEpochSecond()) {
            throw new AuthzException(AuthzErrorCode.EXPIRED);
        }
        var original = findOwnedBoundBatch(source.batchId(), permit.ownerActorId());
        if (!original.regenerationRequest(source.imageUuid()).equals(request)) {
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        String previous = regeneratedBatchIds.get(source);
        if (previous != null) {
            if (previous.equals(newBatchId)) return false;
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        var admitted = new MediaTaskContext(newBatchId, request, permit, clock, true, source);
        MediaTaskContext existing = taskStore.putIfAbsent(newBatchId, admitted);
        if (existing != null) {
            requireOwnedBoundBatch(existing, permit.ownerActorId());
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        regeneratedBatchIds.put(source, newBatchId);
        return true;
    }

    private void requireBoundBatches() {
        if (!allowBoundBatches) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }

    static void requireBoundPermit(String batchId, MediaGenerateTaskRequest request,
                                           MediaBackgroundPermit permit) {
        if (batchId == null || request == null || permit == null || !batchId.equals(permit.taskId())
                || permit.ownerActorId() == null || request.listingId() == null
                || !request.listingId().equals(permit.listingId())) {
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
    }

    @Override
    public MediaTaskContext findOwnedBoundBatch(String batchId, String ownerActorId) {
        MediaTaskContext context = requireTask(batchId);
        requireOwnedBoundBatch(context, ownerActorId);
        return context;
    }

    static void requireOwnedBoundBatch(MediaTaskContext task, String actorId) {
        if (!task.isBoundBatch() || actorId == null || !actorId.equals(task.getPermit().ownerActorId())) {
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
    }

    @Override
    public Attempt startAttempt(WorkerClaim claim, int itemIndex) {
        var task = requireTask(claim.taskId());
        synchronized (task) {
            return isClaimed(claim) ? task.startAttempt(itemIndex) : null;
        }
    }

    @Override
    public boolean canUpload(WorkerClaim claim, int itemIndex, int attemptNumber) {
        var task = requireTask(claim.taskId());
        synchronized (task) {
            if (!isClaimed(claim) || !task.isAttemptRunning(itemIndex, attemptNumber)) return false;
            if (task.isPermitActive()) return true;
            task.finishAttempt(itemIndex, attemptNumber, Outcome.PERMIT_EXPIRED, null, null);
            return false;
        }
    }

    @Override
    public void finishAttempt(WorkerClaim claim, int itemIndex, int attemptNumber, Outcome outcome,
                              String assetUrl, String sha256) {
        var task = requireTask(claim.taskId());
        synchronized (task) {
            if (isClaimed(claim)) task.finishAttempt(itemIndex, attemptNumber, outcome, assetUrl, sha256);
        }
    }

    @Override
    public MediaTaskResultDTO finishTask(WorkerClaim claim) {
        var task = requireTask(claim.taskId());
        synchronized (task) {
            return claims.remove(claim.taskId(), claim.token()) ? task.finishBatch() : task.getResult();
        }
    }

    private boolean isClaimed(WorkerClaim claim) {
        return claim.token().equals(claims.get(claim.taskId()));
    }

    @Override
    public void markDispatchFailed(String taskId) {
        requireTask(taskId).markDispatchFailed();
    }

    @Override
    public MediaTaskResultDTO getTaskResult(String taskId, String ownerActorId, boolean businessWide) {
        return requireReadableTask(taskId, ownerActorId, businessWide).getResult();
    }

    @Override
    public List<MediaImageFact> getTaskImages(String taskId, String ownerActorId, boolean businessWide) {
        return requireReadableTask(taskId, ownerActorId, businessWide).getSuccessfulImages();
    }

    private MediaTaskContext requireReadableTask(String taskId, String ownerActorId, boolean businessWide) {
        MediaTaskContext context = requireTask(taskId);
        if (!businessWide && (ownerActorId == null || !ownerActorId.equals(context.getPermit().ownerActorId()))) {
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
        return context;
    }

    @Override
    public MediaTaskContext findTaskContext(String taskId) {
        return requireTask(taskId);
    }

    @Override
    public WorkerClaim claimQueuedTask(String taskId, MediaBackgroundPermit permit) {
        MediaTaskContext context = requireTask(taskId);
        if (permit == null || !permit.equals(context.getPermit())) {
            throw new AuthzException(AuthzErrorCode.AUTHENTICATION_FAILED);
        }
        synchronized (context) {
            if (!context.claim()) return null;
            UUID token = UUID.randomUUID();
            claims.put(taskId, token);
            return new WorkerClaim(taskId, token, context);
        }
    }

    @Override
    public void settleExpiredDelivery(String taskId, MediaBackgroundPermit permit) {
        var task = requireTask(taskId);
        if (permit == null || !permit.equals(task.getPermit())) {
            throw new AuthzException(AuthzErrorCode.AUTHENTICATION_FAILED);
        }
        synchronized (task) {
            if (!task.isPermitActive()) {
                task.expireIfActive();
                claims.remove(taskId);
            }
        }
    }

    private MediaTaskContext requireTask(String taskId) {
        MediaTaskContext context = taskId == null ? null : taskStore.get(taskId);
        if (context == null) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        return context;
    }
}
