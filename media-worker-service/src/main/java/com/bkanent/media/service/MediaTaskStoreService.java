package com.bkanent.media.service;

import com.bkanent.common.model.MediaGenerateTaskRequest;
import com.bkanent.common.model.MediaImageFact;
import com.bkanent.common.model.MediaTaskResultDTO;
import com.bkanent.media.model.MediaBackgroundPermit;
import com.bkanent.media.model.MediaImageItemResult.Attempt;
import com.bkanent.media.model.MediaImageItemResult.Outcome;
import com.bkanent.media.model.MediaTaskContext;

import java.util.List;
import java.util.UUID;

/**
 * 媒体任务结果存储服务接口。
 */
public interface MediaTaskStoreService {

    /**
     * 业务方法：createQueuedTask。
     */
    MediaTaskResultDTO createQueuedTask(String taskId, MediaGenerateTaskRequest request,
                                        MediaBackgroundPermit permit);

    /** True only for the caller that creates the bound batch and can dispatch it. */
    boolean admitBoundBatch(String batchId, MediaGenerateTaskRequest request, MediaBackgroundPermit permit);

    /** Atomically records a new bound batch and the failed source it replaces; exact replay is not dispatched. */
    boolean admitRegeneration(String newBatchId, MediaTaskContext.RegenerationSource source,
                              MediaGenerateTaskRequest request, MediaBackgroundPermit permit);

    /** Loads a bound batch only for its exact owner, without a business-wide override. */
    MediaTaskContext findOwnedBoundBatch(String batchId, String ownerActorId);

    /** The worker must return this opaque claim with every ledger mutation. */
    record WorkerClaim(String taskId, UUID token, MediaTaskContext snapshot) { }

    Attempt startAttempt(WorkerClaim claim, int itemIndex);

    boolean canUpload(WorkerClaim claim, int itemIndex, int attemptNumber);

    void finishAttempt(WorkerClaim claim, int itemIndex, int attemptNumber, Outcome outcome,
                       String assetUrl, String sha256);

    /** Finish the batch from its item ledger, retaining every confirmed upload. */
    MediaTaskResultDTO finishTask(WorkerClaim claim);

    /** A failed send cannot overwrite a task already claimed by a worker. */
    void markDispatchFailed(String taskId);

    MediaTaskResultDTO getTaskResult(String taskId, String ownerActorId, boolean businessWide);

    List<MediaImageFact> getTaskImages(String taskId, String ownerActorId, boolean businessWide);

    MediaTaskContext findTaskContext(String taskId);

    WorkerClaim claimQueuedTask(String taskId, MediaBackgroundPermit permit);

    /** An expired delivery can settle state but must never claim, even if worker and store clocks differ. */
    void settleExpiredDelivery(String taskId, MediaBackgroundPermit permit);
}
