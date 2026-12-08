package com.bkanent.media.mq;

import com.bkanent.media.client.GeneratedMediaFile;
import com.bkanent.media.client.MediaImageGenerationClient;
import com.bkanent.media.client.MediaImageGenerationClient.ProviderFailure;
import com.bkanent.media.client.MediaObjectStorageClient;
import com.bkanent.media.config.MediaMinioProperties;
import com.bkanent.media.model.MediaGenerateTaskMessage;
import com.bkanent.media.model.MediaImageItemResult;
import com.bkanent.media.model.MediaImageItemResult.Outcome;
import com.bkanent.media.service.MediaGenerationTaskService;
import com.bkanent.media.service.MediaTaskStoreService;
import com.bkanent.media.service.MediaTaskStoreService.WorkerClaim;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

/** Executes the existing signed worker claim once, processing its image slots in order. */
@Component
@RocketMQMessageListener(
        topic = "${media.rocketmq.generate-topic:media_generate_task}",
        consumerGroup = "${media.rocketmq.consumer-group:media-worker-consumer-group}"
)
public class MediaGenerateTaskConsumer implements RocketMQListener<MediaGenerateTaskMessage> {
    private static final Logger log = LoggerFactory.getLogger(MediaGenerateTaskConsumer.class);

    private final MediaImageGenerationClient mediaImageGenerationClient;
    private final MediaObjectStorageClient mediaObjectStorageClient;
    private final MediaTaskStoreService mediaTaskStoreService;
    private final MediaGenerationTaskService mediaGenerationTaskService;
    private final MediaMinioProperties mediaMinioProperties;

    public MediaGenerateTaskConsumer(MediaImageGenerationClient mediaImageGenerationClient,
                                     MediaObjectStorageClient mediaObjectStorageClient,
                                     MediaTaskStoreService mediaTaskStoreService,
                                     MediaGenerationTaskService mediaGenerationTaskService,
                                     MediaMinioProperties mediaMinioProperties) {
        this.mediaImageGenerationClient = mediaImageGenerationClient;
        this.mediaObjectStorageClient = mediaObjectStorageClient;
        this.mediaTaskStoreService = mediaTaskStoreService;
        this.mediaGenerationTaskService = mediaGenerationTaskService;
        this.mediaMinioProperties = mediaMinioProperties;
    }

    @Override
    public void onMessage(MediaGenerateTaskMessage message) {
        WorkerClaim claim = mediaGenerationTaskService.claimTaskForWorker(message.taskId(), message.permit());
        if (claim == null) return;
        try {
            for (MediaImageItemResult item : claim.snapshot().getItems()) {
                generateItem(claim, item);
            }
        } finally {
            // Also keeps earlier successes if an unexpected worker error stops the batch.
            var result = mediaTaskStoreService.finishTask(claim);
            log.info("RocketMQ 媒体任务结束，taskId={}，status={}，assetCount={}，bucket={}",
                    message.taskId(), result.status(), result.assetUrls().size(), mediaMinioProperties.getBucket());
        }
    }

    private void generateItem(WorkerClaim claim, MediaImageItemResult item) {
        var request = claim.snapshot().getRequest();
        String objectPath = request.listingId() + "/" + claim.taskId() + "/"
                + item.imageUuid() + "/v" + item.version() + ".png";
        MediaImageItemResult.Attempt attempt;
        while ((attempt = mediaTaskStoreService.startAttempt(claim, item.index())) != null) {
            int number = attempt.number();
            List<GeneratedMediaFile> files;
            try {
                files = mediaImageGenerationClient.generateListingImages(request.listingId(), request.prompt(),
                        List.of(item.angle()));
            } catch (ProviderFailure failure) {
                mediaTaskStoreService.finishAttempt(claim, item.index(), number, Outcome.PROVIDER_FAILURE, null, null);
                continue;
            } catch (RuntimeException unconfirmed) {
                mediaTaskStoreService.finishAttempt(claim, item.index(), number, Outcome.OUTCOME_UNCERTAIN, null, null);
                return;
            }
            if (files == null || files.size() != 1 || files.get(0) == null || files.get(0).content() == null
                    || files.get(0).content().length == 0) {
                mediaTaskStoreService.finishAttempt(claim, item.index(), number, Outcome.INVALID_PROVIDER_RESULT,
                        null, null);
                continue;
            }
            byte[] content = files.get(0).content();
            String sha256 = sha256(content);
            if (!mediaTaskStoreService.canUpload(claim, item.index(), number)) return;
            String url;
            try {
                url = mediaObjectStorageClient.upload(objectPath, content);
            } catch (RuntimeException failure) {
                // A failed response does not prove the object was not written. Do not regenerate or upload again.
                log.warn("媒体素材上传结果未确认，taskId={}，itemId={}，error={}", claim.taskId(),
                        item.itemId(), failure.getClass().getSimpleName());
                url = null;
            }
            if (url == null || url.isBlank()) {
                mediaTaskStoreService.finishAttempt(claim, item.index(), number, Outcome.UPLOAD_UNCONFIRMED, null, null);
            } else {
                mediaTaskStoreService.finishAttempt(claim, item.index(), number, Outcome.SUCCEEDED, url, sha256);
            }
            return;
        }
    }

    private static String sha256(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 is unavailable", failure);
        }
    }
}
