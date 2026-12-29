package com.bkanent.agent.graph.node;

import com.bkanent.agent.workflow.TaskArtifactStore;
import com.bkanent.common.agent.AgentTaskInvokeResponse;
import com.bkanent.common.agent.SessionStreamEvent;
import com.bkanent.agent.stream.SessionStreamService;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Component
public class PersistArtifactsNode {

    private final TaskArtifactStore taskArtifactStore;
    private final SessionStreamService sessionStreamService;

    public PersistArtifactsNode(TaskArtifactStore taskArtifactStore,
                                SessionStreamService sessionStreamService) {
        this.taskArtifactStore = taskArtifactStore;
        this.sessionStreamService = sessionStreamService;
    }

    public List<String> persistSingle(String taskId,
                                      String sessionId,
                                      String agentId,
                                      String userId,
                                      String traceId,
                                      AgentTaskInvokeResponse response) {
        return persistSingle(taskId, sessionId, agentId, userId, traceId, response, Map.of());
    }

    public List<String> persistSingle(String taskId, String sessionId, String agentId, String userId,
                                      String traceId, AgentTaskInvokeResponse response, Map<String, Object> callMetadata) {
        List<String> baseArtifactIds = response == null || response.artifactIds() == null
                ? List.of()
                : List.copyOf(new LinkedHashSet<>(response.artifactIds()));
        if (response == null || response.structuredOutput() == null || response.structuredOutput().isEmpty()) {
            return baseArtifactIds;
        }
        String artifactType = response.structuredOutput().get("contentType") == null
                ? "agent_output"
                : String.valueOf(response.structuredOutput().get("contentType"));
        if("listing.recommendation".equals(artifactType)&&(!"listing-agent".equals(agentId)
                ||!Boolean.TRUE.equals(callMetadata.get("verifiedRecommendation"))))
            throw new IllegalArgumentException("UNVERIFIED_RECOMMENDATION_ARTIFACT");
        Integer versionNo = resolveArtifactVersion(response.structuredOutput());
        String sourceArtifactId = resolveSourceArtifactId(response, baseArtifactIds);
        Optional<String> existing = taskArtifactStore.findBySourceArtifactId(
                taskId, sessionId, agentId, sourceArtifactId);
        if (existing.isPresent()) {
            List<String> mergedExisting = new ArrayList<>(baseArtifactIds);
            mergedExisting.add(existing.get());
            mergedExisting.addAll(persistDerivedArtifacts(taskId, sessionId, agentId, userId, traceId,
                    artifactType, versionNo, response.structuredOutput(), response.summary(), sourceArtifactId, callMetadata));
            return List.copyOf(new LinkedHashSet<>(mergedExisting));
        }
        Map<String, Object> metadata = new LinkedHashMap<>(callMetadata);
        metadata.put("summary", response.summary() == null ? "" : response.summary());
        metadata.put("sourceArtifactId", sourceArtifactId);
        String artifactId = taskArtifactStore.save(
                taskId,
                sessionId,
                agentId,
                artifactType,
                versionNo,
                response.structuredOutput(),
                metadata,
                traceId
        );
        publishArtifactCreated(sessionId, taskId, agentId, userId, traceId, artifactId, artifactType, versionNo, callMetadata);
        List<String> merged = new ArrayList<>(baseArtifactIds);
        merged.add(artifactId);
        merged.addAll(persistDerivedArtifacts(
                taskId,
                sessionId,
                agentId,
                userId,
                traceId,
                artifactType,
                versionNo,
                response.structuredOutput(),
                response.summary(),
                sourceArtifactId,
                callMetadata
        ));
        return List.copyOf(merged);
    }

    private List<String> persistDerivedArtifacts(String taskId,
                                                 String sessionId,
                                                 String agentId,
                                                 String userId,
                                                 String traceId,
                                                 String artifactType,
                                                 Integer versionNo,
                                                 Map<String, Object> structuredOutput,
                                                 String summary,
                                                 String sourceArtifactId,
                                                 Map<String, Object> callMetadata) {
        List<String> derivedArtifactIds = new ArrayList<>();
        if ("publish_payload".equalsIgnoreCase(artifactType)) {
            Object payload = structuredOutput.get("publishPayload");
            if (payload instanceof Map<?, ?> payloadMap && !payloadMap.isEmpty()) {
                String artifactId = saveDerivedArtifact(
                        taskId,
                        sessionId,
                        agentId,
                        userId,
                        traceId,
                        "publish_payload_body",
                        versionNo,
                        payloadMap,
                        summary,
                        sourceArtifactId + ":publish_payload_body", callMetadata
                );
                derivedArtifactIds.add(artifactId);
            }
        }
        if ("video_task".equalsIgnoreCase(artifactType)) {
            Map<String, Object> mediaTaskDetail = extractMediaTaskDetail(structuredOutput);
            if (!mediaTaskDetail.isEmpty()) {
                String artifactId = saveDerivedArtifact(
                        taskId,
                        sessionId,
                        agentId,
                        userId,
                        traceId,
                        "media_task_detail",
                        versionNo,
                        mediaTaskDetail,
                        summary,
                        sourceArtifactId + ":media_task_detail", callMetadata
                );
                derivedArtifactIds.add(artifactId);
            }
        }
        if ("copy_draft".equalsIgnoreCase(artifactType)) {
            Object draftText = structuredOutput.get("draftText");
            if (draftText != null) {
                String artifactId = saveDerivedArtifact(
                        taskId,
                        sessionId,
                        agentId,
                        userId,
                        traceId,
                        "copy_draft_body",
                        versionNo,
                        Map.of(
                                "platform", structuredOutput.getOrDefault("platform", ""),
                                "draftText", draftText,
                                "appliedFeedback", structuredOutput.getOrDefault("appliedFeedback", "")
                        ),
                        summary,
                        sourceArtifactId + ":copy_draft_body", callMetadata
                );
                derivedArtifactIds.add(artifactId);
            }
        }
        if ("contract_summary".equalsIgnoreCase(artifactType)) {
            Map<String, Object> detail = new LinkedHashMap<>();
            copyIfPresent(structuredOutput, detail, "contractStatus");
            copyIfPresent(structuredOutput, detail, "attachmentCount");
            copyIfPresent(structuredOutput, detail, "risks");
            copyIfPresent(structuredOutput, detail, "clauses");
            if (!detail.isEmpty()) {
                String artifactId = saveDerivedArtifact(
                        taskId,
                        sessionId,
                        agentId,
                        userId,
                        traceId,
                        "contract_review_detail",
                        versionNo,
                        detail,
                        summary,
                        sourceArtifactId + ":contract_review_detail", callMetadata
                );
                derivedArtifactIds.add(artifactId);
            }
        }
        if ("settlement_summary".equalsIgnoreCase(artifactType)) {
            Map<String, Object> detail = new LinkedHashMap<>();
            copyIfPresent(structuredOutput, detail, "settlementStatus");
            copyIfPresent(structuredOutput, detail, "detail");
            copyIfPresent(structuredOutput, detail, "monthlySummary");
            copyIfPresent(structuredOutput, detail, "nextAction");
            if (!detail.isEmpty()) {
                String artifactId = saveDerivedArtifact(
                        taskId,
                        sessionId,
                        agentId,
                        userId,
                        traceId,
                        "settlement_detail_body",
                        versionNo,
                        detail,
                        summary,
                        sourceArtifactId + ":settlement_detail_body", callMetadata
                );
                derivedArtifactIds.add(artifactId);
            }
        }
        return derivedArtifactIds;
    }

    private String saveDerivedArtifact(String taskId,
                                       String sessionId,
                                       String agentId,
                                       String userId,
                                       String traceId,
                                       String artifactType,
                                       Integer versionNo,
                                       Object content,
                                       String summary,
                                       String sourceArtifactId,
                                       Map<String, Object> callMetadata) {
        Optional<String> existing = taskArtifactStore.findBySourceArtifactId(
                taskId, sessionId, agentId, sourceArtifactId);
        if (existing.isPresent()) {
            return existing.get();
        }
        Map<String, Object> metadata = new LinkedHashMap<>(callMetadata);
        metadata.put("summary", summary == null ? "" : summary);
        metadata.put("sourceArtifactId", sourceArtifactId);
        String artifactId = taskArtifactStore.save(
                taskId,
                sessionId,
                agentId,
                artifactType,
                versionNo,
                content,
                metadata,
                traceId
        );
        publishArtifactCreated(sessionId, taskId, agentId, userId, traceId, artifactId, artifactType, versionNo, callMetadata);
        return artifactId;
    }

    private String resolveSourceArtifactId(AgentTaskInvokeResponse response, List<String> artifactIds) {
        if (artifactIds != null && !artifactIds.isEmpty()) {
            return artifactIds.get(0);
        }
        if (response.taskId() != null && !response.taskId().isBlank()) {
            return "a2a-task:" + response.taskId();
        }
        return "response:" + Integer.toHexString(response.hashCode());
    }

    private Map<String, Object> extractMediaTaskDetail(Map<String, Object> structuredOutput) {
        Map<String, Object> detail = new LinkedHashMap<>();
        copyIfPresent(structuredOutput, detail, "mediaTaskId");
        copyIfPresent(structuredOutput, detail, "prompt");
        copyIfPresent(structuredOutput, detail, "status");
        copyIfPresent(structuredOutput, detail, "publishReady");
        copyIfPresent(structuredOutput, detail, "coverImageUrl");
        copyIfPresent(structuredOutput, detail, "videoUrl");
        copyIfPresent(structuredOutput, detail, "generatedAt");
        return detail;
    }

    private void copyIfPresent(Map<String, Object> source, Map<String, Object> target, String key) {
        Object value = source.get(key);
        if (value != null) {
            target.put(key, value);
        }
    }

    private Integer resolveArtifactVersion(Map<String, Object> structuredOutput) {
        Object version = structuredOutput.get("version");
        if (version instanceof Number number) {
            return number.intValue();
        }
        Object retryCount = structuredOutput.get("retryCount");
        if (retryCount instanceof Number number) {
            return number.intValue() + 1;
        }
        return 1;
    }

    private void publishArtifactCreated(String sessionId,
                                        String taskId,
                                        String agentId,
                                        String userId,
                                        String traceId,
                                        String artifactId,
                                        String artifactType,
                                        Integer versionNo,
                                        Map<String, Object> callMetadata) {
        Map<String, Object> metadata = new LinkedHashMap<>(callMetadata);
        metadata.put("artifactId", artifactId); metadata.put("artifactType", artifactType); metadata.put("version", versionNo);
        metadata.put("userId", userId == null ? "" : userId);
        try { sessionStreamService.publish(new SessionStreamEvent(
                sessionId,
                taskId,
                agentId,
                "artifact.created",
                "Artifact persisted",
                metadata,
                traceId,
                System.currentTimeMillis()
        )); } catch (RuntimeException exception) {
            org.slf4j.LoggerFactory.getLogger(getClass()).warn("Artifact event unavailable; durable artifact retained: {}", artifactId);
        }
    }
}
