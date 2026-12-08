package com.bkanent.media.service.impl;

import com.bkanent.common.a2a.VerifiedDomainAuthorization;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.model.MediaGenerateTaskRequest;
import com.bkanent.common.model.MediaImageEvidence;
import com.bkanent.common.model.MediaImageFact;
import com.bkanent.common.model.MediaTaskResultDTO;
import com.bkanent.media.config.MediaRocketMqProperties;
import com.bkanent.media.config.MediaTaskProperties;
import com.bkanent.media.model.MediaGenerateTaskMessage;
import com.bkanent.media.model.MediaBackgroundPermit;
import com.bkanent.media.model.MediaTaskContext.RegenerationSource;
import com.bkanent.media.model.MediaTaskStatusEnum;
import com.bkanent.media.service.MediaBackgroundPermitSigner;
import com.bkanent.media.service.MediaGenerationTaskService;
import com.bkanent.media.service.MediaImageEvidenceSigner;
import com.bkanent.media.service.MediaListingAuthorizationClient;
import com.bkanent.media.service.MediaTaskStoreService;
import com.bkanent.media.service.MediaTaskStoreService.WorkerClaim;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;

/**
 * 媒体生成任务服务实现。
 */
@Service
public class MediaGenerationTaskServiceImpl implements MediaGenerationTaskService {

    private final RocketMQTemplate rocketMQTemplate;
    private final MediaRocketMqProperties mediaRocketMqProperties;
    private final MediaTaskProperties mediaTaskProperties;
    private final MediaTaskStoreService mediaTaskStoreService;
    private final MediaBackgroundPermitSigner permitSigner;
    private final MediaListingAuthorizationClient listingAuthorizationClient;
    private final MediaImageEvidenceSigner evidenceSigner;

    public MediaGenerationTaskServiceImpl(RocketMQTemplate rocketMQTemplate,
                                          MediaRocketMqProperties mediaRocketMqProperties,
                                          MediaTaskProperties mediaTaskProperties,
                                          MediaTaskStoreService mediaTaskStoreService,
                                          MediaBackgroundPermitSigner permitSigner,
                                          MediaListingAuthorizationClient listingAuthorizationClient,
                                          MediaImageEvidenceSigner evidenceSigner) {
        this.rocketMQTemplate = rocketMQTemplate;
        this.mediaRocketMqProperties = mediaRocketMqProperties;
        this.mediaTaskProperties = mediaTaskProperties;
        this.mediaTaskStoreService = mediaTaskStoreService;
        this.permitSigner = permitSigner;
        this.listingAuthorizationClient = listingAuthorizationClient;
        this.evidenceSigner = evidenceSigner;
    }

    @Override
    public List<String> generateAssetsSync(Long listingId, String prompt) {
        MediaGenerateTaskRequest request = new MediaGenerateTaskRequest(
                listingId,
                null,
                "agent-service",
                "LISTING_IMAGE",
                prompt,
                mediaTaskProperties.getDefaultAngles(),
                mediaTaskProperties.getDefaultAngles().size()
        );
        String taskId = submitTask(request);
        long deadline = System.currentTimeMillis() + mediaTaskProperties.getSyncWaitTimeoutMs();
        while (System.currentTimeMillis() < deadline) {
            MediaTaskResultDTO result = getTaskResult(taskId);
            if (MediaTaskStatusEnum.SUCCESS.name().equals(result.status())) {
                return result.assetUrls();
            }
            if (MediaTaskStatusEnum.PARTIAL_SUCCESS.name().equals(result.status())) {
                throw new IllegalStateException("同步生成房源素材部分成功，请按任务查询已生成素材，taskId=" + taskId);
            }
            if (MediaTaskStatusEnum.FAILED.name().equals(result.status())) {
                throw new IllegalStateException("同步生成房源素材失败: " + result.message());
            }
            sleepQuietly(mediaTaskProperties.getSyncPollIntervalMs());
        }
        throw new IllegalStateException("同步生成房源素材超时，taskId=" + taskId);
    }

    @Override
    public String submitTask(MediaGenerateTaskRequest request) {
        validateRequest(request);
        var verified = authorizeSubmission(request.listingId());
        String taskId = UUID.randomUUID().toString().replace("-", "");
        MediaGenerateTaskRequest normalizedRequest = normalizeRequest(request);
        MediaBackgroundPermit permit = permitSigner.create(taskId, normalizedRequest, verified);
        mediaTaskStoreService.createQueuedTask(taskId, normalizedRequest, permit);
        dispatch(taskId, permit);
        return taskId;
    }

    @Override
    public String submitBatch(String batchId, MediaGenerateTaskRequest request) {
        AuthzRequestScope.requireCurrent();
        requireCanonicalUuid(batchId);
        evidenceSigner.requireEnabled();
        MediaGenerateTaskRequest normalizedRequest;
        try {
            validateRequest(request);
            normalizedRequest = normalizeRequest(request);
        } catch (IllegalArgumentException invalid) {
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }
        authorizeSubmission(normalizedRequest.listingId());
        // The Listing call can take time; do not create a batch with an expired HTTP authorization.
        var verified = VerifiedDomainAuthorization.requireVerifiedContext();
        MediaBackgroundPermit permit = permitSigner.create(batchId, normalizedRequest, verified);
        if (mediaTaskStoreService.admitBoundBatch(batchId, normalizedRequest, permit)) {
            dispatch(batchId, permit);
        }
        return batchId;
    }

    @Override
    public String regenerateBatchItem(String originalBatchId, String imageUuid, String newBatchId,
                                      boolean userConfirmed) {
        String actorId = AuthzRequestScope.requireCurrent().context().actorId();
        requireSubmissionPermissions();
        requireCanonicalUuid(originalBatchId);
        UUID sourceImage = requireCanonicalUuid(imageUuid);
        requireCanonicalUuid(newBatchId);
        if (!userConfirmed || originalBatchId.equals(newBatchId)) {
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }
        evidenceSigner.requireEnabled();
        var original = mediaTaskStoreService.findOwnedBoundBatch(originalBatchId, actorId);
        var request = original.regenerationRequest(sourceImage);
        listingAuthorizationClient.requireAssetWrite(request.listingId());
        // Recheck request liveness after Listing; the original execution permit is not reused.
        var verified = VerifiedDomainAuthorization.requireVerifiedContext();
        var permit = permitSigner.create(newBatchId, request, verified);
        if (mediaTaskStoreService.admitRegeneration(newBatchId, new RegenerationSource(originalBatchId, sourceImage),
                request, permit)) {
            dispatch(newBatchId, permit);
        }
        return newBatchId;
    }

    @Override
    public List<BatchItem> getBatchItems(String batchId) {
        AuthzRequestScope.requireOperation("media.task.read.own");
        String actorId = AuthzRequestScope.requireCurrent().context().actorId();
        requireCanonicalUuid(batchId);
        evidenceSigner.requireEnabled();
        var task = mediaTaskStoreService.findOwnedBoundBatch(batchId, actorId);
        var items = task.getItems().stream().map(item -> new BatchItem(item.imageUuid().toString(), item.status().name(),
                item.angle(), item.attempts().size())).toList();
        AuthzRequestScope.requireCurrent();
        return items;
    }

    @Override
    public List<MediaImageEvidence> getBatchEvidence(String batchId) {
        AuthzRequestScope.requireOperation("media.task.read.own");
        String actorId = AuthzRequestScope.requireCurrent().context().actorId();
        requireCanonicalUuid(batchId);
        evidenceSigner.requireEnabled();
        var task = mediaTaskStoreService.findOwnedBoundBatch(batchId, actorId);
        var evidence = evidenceSigner.signSuccessfulImages(task);
        AuthzRequestScope.requireCurrent();
        return evidence;
    }

    private VerifiedDomainAuthorization.VerifiedContext authorizeSubmission(Long listingId) {
        requireSubmissionPermissions();
        var verified = VerifiedDomainAuthorization.requireVerifiedContext();
        listingAuthorizationClient.requireAssetWrite(listingId);
        return verified;
    }

    private static void requireSubmissionPermissions() {
        VerifiedDomainAuthorization.requireActorScope("media.task.submit.own", "media.task.submit.all");
        VerifiedDomainAuthorization.requirePermission(MediaBackgroundPermitSigner.BACKGROUND_OPERATION);
    }

    private static UUID requireCanonicalUuid(String id) {
        try {
            if (id != null && id.length() == 36) {
                UUID uuid = UUID.fromString(id);
                if (uuid.toString().equals(id)) return uuid;
            }
        } catch (IllegalArgumentException invalid) {
            // Report malformed and noncanonical UUIDs identically.
        }
        throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
    }

    private void dispatch(String taskId, MediaBackgroundPermit permit) {
        try {
            rocketMQTemplate.convertAndSend(mediaRocketMqProperties.getGenerateTopic(),
                    new MediaGenerateTaskMessage(taskId, permit));
        } catch (RuntimeException failure) {
            mediaTaskStoreService.markDispatchFailed(taskId);
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    @Override
    public MediaTaskResultDTO getTaskResult(String taskId) {
        String ownerActorId = VerifiedDomainAuthorization.requireActorScope(
                "media.task.read.own", "media.task.read.all");
        boolean businessWide = ownerActorId == null;
        return mediaTaskStoreService.getTaskResult(taskId, ownerActorId, businessWide);
    }

    @Override
    public List<MediaImageFact> getTaskImages(String taskId) {
        String ownerActorId = VerifiedDomainAuthorization.requireActorScope(
                "media.task.read.own", "media.task.read.all");
        return mediaTaskStoreService.getTaskImages(taskId, ownerActorId, ownerActorId == null);
    }

    @Override
    public WorkerClaim claimTaskForWorker(String taskId, MediaBackgroundPermit permit) {
        var stored = mediaTaskStoreService.findTaskContext(taskId);
        if (!stored.getPermit().equals(permit)) throw new AuthzException(AuthzErrorCode.AUTHENTICATION_FAILED);
        if (!permitSigner.isExpired(permit)) {
            try {
                permitSigner.verify(permit, taskId, stored.getRequest());
                return mediaTaskStoreService.claimQueuedTask(taskId, permit);
            } catch (AuthzException failure) {
                if (!permitSigner.isExpired(permit)) throw failure;
            }
        }
        mediaTaskStoreService.settleExpiredDelivery(taskId, permit);
        return null;
    }

    @Override
    public void consumeQueuedTasks() {
        throw new UnsupportedOperationException("当前实现已切换为 RocketMQ 消费模式");
    }

    private MediaGenerateTaskRequest normalizeRequest(MediaGenerateTaskRequest request) {
        List<String> angles = request.angles() == null || request.angles().isEmpty()
                ? mediaTaskProperties.getDefaultAngles()
                : request.angles();
        if (angles == null || angles.isEmpty()) {
            throw new IllegalArgumentException("媒体生成角度不能为空");
        }
        Integer expectedAssetCount = request.expectedAssetCount() == null ? angles.size() : request.expectedAssetCount();
        if (expectedAssetCount != angles.size()) {
            throw new IllegalArgumentException("媒体素材数量必须与生成角度一致");
        }
        return new MediaGenerateTaskRequest(
                request.listingId(),
                null,
                "media-worker-service",
                "LISTING_IMAGE",
                request.prompt(),
                List.copyOf(angles),
                expectedAssetCount
        );
    }

    private void validateRequest(MediaGenerateTaskRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("媒体生成任务不能为空");
        }
        if (request.listingId() == null) {
            throw new IllegalArgumentException("房源ID不能为空");
        }
        if (request.prompt() == null || request.prompt().isBlank()) {
            throw new IllegalArgumentException("生成提示词不能为空");
        }
        if (request.listingId() <= 0 || request.contentId() != null
                || request.taskType() != null && !"LISTING_IMAGE".equals(request.taskType())
                || request.prompt().length() > 4000) {
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
        if (request.angles() != null && (request.angles().size() > 8
                || request.angles().stream().anyMatch(angle -> angle == null || angle.isBlank() || angle.length() > 100))) {
            throw new IllegalArgumentException("媒体生成角度无效");
        }
        if (request.expectedAssetCount() != null && (request.expectedAssetCount() < 1
                || request.expectedAssetCount() > 8)) {
            throw new IllegalArgumentException("媒体素材数量无效");
        }
    }

    private void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待媒体任务结果时被中断", exception);
        }
    }
}
