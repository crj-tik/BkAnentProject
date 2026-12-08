package com.bkanent.media.service;

import com.bkanent.common.model.MediaGenerateTaskRequest;
import com.bkanent.common.model.MediaImageEvidence;
import com.bkanent.common.model.MediaImageFact;
import com.bkanent.common.model.MediaTaskResultDTO;
import com.bkanent.media.model.MediaBackgroundPermit;
import com.bkanent.media.service.MediaTaskStoreService.WorkerClaim;

import java.util.List;

/**
 * 媒体生成任务服务接口。
 */
public interface MediaGenerationTaskService {

    /**
     * 业务方法：generateAssetsSync。
     */
    List<String> generateAssetsSync(Long listingId, String prompt);

    /**
     * 业务方法：submitTask。
     */
    String submitTask(MediaGenerateTaskRequest request);

    /** Admits an HTTP-bound batch once; retries of the same owner and normalized request reuse it. */
    String submitBatch(String batchId, MediaGenerateTaskRequest request);

    /** Admits one explicitly confirmed successor of an exhausted item in an owned bound batch. */
    String regenerateBatchItem(String originalBatchId, String imageUuid, String newBatchId, boolean userConfirmed);

    /** Returns only owner-visible item progress, including IDs of exhausted items. */
    List<BatchItem> getBatchItems(String batchId);

    /** Returns signed generation facts for the exact batch owner, never object URLs. */
    List<MediaImageEvidence> getBatchEvidence(String batchId);

    record BatchItem(String imageUuid, String status, String angle, int attemptCount) { }

    /**
     * 业务方法：getTaskResult。
     */
    MediaTaskResultDTO getTaskResult(String taskId);

    /** Signed read of confirmed generated versions, not publication or review authority. */
    List<MediaImageFact> getTaskImages(String taskId);

    /** Claims one queued task only after its exact background permit and Auth signatures verify. */
    WorkerClaim claimTaskForWorker(String taskId, MediaBackgroundPermit permit);

    /**
     * 业务方法：consumeQueuedTasks。
     */
    void consumeQueuedTasks();
}
