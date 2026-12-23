package com.bkanent.media.controller;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.model.ApiResponse;
import com.bkanent.common.model.HealthStatusDTO;
import com.bkanent.common.model.MediaGenerateTaskRequest;
import com.bkanent.common.model.MediaImageEvidence;
import com.bkanent.common.model.MediaImageFact;
import com.bkanent.common.model.MediaTaskResultDTO;
import com.bkanent.media.service.MediaGenerationTaskService;
import com.bkanent.media.service.MediaGenerationTaskService.BatchItem;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.List;

/**
 * Media generation task controller.
 */
@RestController
@RequestMapping("/media/tasks")
public class MediaWorkerController {

    private static final ObjectMapper REGENERATION_JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY, DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private final MediaGenerationTaskService mediaGenerationTaskService;

    public MediaWorkerController(MediaGenerationTaskService mediaGenerationTaskService) {
        this.mediaGenerationTaskService = mediaGenerationTaskService;
    }

    @PostMapping
    public ApiResponse<String> submit(@RequestBody MediaGenerateTaskRequest request) {
        return ApiResponse.ok(mediaGenerationTaskService.submitTask(request));
    }

    @PostMapping("/batches/{batchId}")
    public ApiResponse<String> submitBatch(@PathVariable(name = "batchId") String batchId,
                                           @RequestBody MediaGenerateTaskRequest request) {
        return ApiResponse.ok(mediaGenerationTaskService.submitBatch(batchId, request));
    }

    @GetMapping("/batches/{batchId}/items")
    public ResponseEntity<ApiResponse<List<BatchItem>>> items(@PathVariable(name = "batchId") String batchId) {
        // 只有通过本次本人批次权限核验的进度才可显示，不复用旧缓存。
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(mediaGenerationTaskService.getBatchItems(batchId)));
    }

    @PostMapping(path = "/batches/{batchId}/items/{imageUuid}/regenerate", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<String> regenerate(@PathVariable(name = "batchId") String batchId,
                                          @PathVariable(name = "imageUuid") String imageUuid,
                                          @RequestBody byte[] body) {
        // No coercion, duplicate keys, or inputs beyond the new Marketing batch ID and the explicit click.
        String newBatchId;
        try {
            var json = REGENERATION_JSON.readTree(body);
            if (json == null || !json.isObject() || json.size() != 2 || !json.path("newBatchId").isTextual()
                    || !json.path("userConfirmed").isBoolean() || !json.path("userConfirmed").booleanValue()) {
                throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
            }
            newBatchId = json.get("newBatchId").textValue();
        } catch (IOException invalid) {
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }
        return ApiResponse.ok(mediaGenerationTaskService.regenerateBatchItem(batchId, imageUuid, newBatchId, true));
    }

    @GetMapping("/batches/{batchId}/evidence")
    public ResponseEntity<ApiResponse<List<MediaImageEvidence>>> evidence(
            @PathVariable(name = "batchId") String batchId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(mediaGenerationTaskService.getBatchEvidence(batchId)));
    }

    @GetMapping("/{taskId}")
    public ApiResponse<MediaTaskResultDTO> detail(@PathVariable(name = "taskId") String taskId) {
        return ApiResponse.ok(mediaGenerationTaskService.getTaskResult(taskId));
    }

    @GetMapping("/{taskId}/images")
    public ApiResponse<List<MediaImageFact>> images(@PathVariable(name = "taskId") String taskId) {
        return ApiResponse.ok(mediaGenerationTaskService.getTaskImages(taskId));
    }

    @GetMapping("/health")
    public ApiResponse<HealthStatusDTO> health() {
        return ApiResponse.ok(new HealthStatusDTO("media-worker-service", "UP", "1.0.0-SNAPSHOT"));
    }
}
