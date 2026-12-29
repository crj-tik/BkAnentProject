package com.bkanent.agent.service;

import com.bkanent.agent.memory.MemoryStoreClient;
import com.bkanent.agent.model.distributed.SupervisorWorkflowView;
import com.bkanent.agent.model.distributed.TaskArtifactView;
import com.bkanent.agent.workflow.GraphCheckpointStore;
import com.bkanent.agent.workflow.SupervisorWorkflowState;
import com.bkanent.common.agent.ArtifactQueryResponse;
import com.bkanent.common.agent.WorkflowStatus;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Optional;
import java.util.Objects;
import java.util.Set;

@Service
public class SupervisorWorkflowQueryService {

    private final GraphCheckpointStore checkpointStore;
    private final MemoryStoreClient memoryStoreClient;
    private final AgentPermissionService agentPermissionService;
    private final ObjectMapper objectMapper;
    private OriginalAuthorizationStopProjection authorizationStops;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.bkanent.agent.studio.StudioListingReader recommendationSources;
    @org.springframework.beans.factory.annotation.Autowired
    void setAuthorizationStops(OriginalAuthorizationStopProjection projection) { this.authorizationStops = projection; }

    public SupervisorWorkflowQueryService(GraphCheckpointStore checkpointStore,
                                          MemoryStoreClient memoryStoreClient,
                                          AgentPermissionService agentPermissionService,
                                          ObjectMapper objectMapper) {
        this.checkpointStore = checkpointStore;
        this.memoryStoreClient = memoryStoreClient;
        this.agentPermissionService = agentPermissionService;
        this.objectMapper = objectMapper;
    }

    public Optional<SupervisorWorkflowView> findWorkflow(String taskId) {
        return checkpointStore.load(taskId).map(this::toView);
    }

    public Optional<SupervisorWorkflowView> findWorkflow(String taskId, String userId) {
        return checkpointStore.load(taskId)
                .map(state -> {
                    agentPermissionService.assertCanReadWorkflow(userId, state.userId(), state.sessionId(), state.taskId(), state.traceId());
                    var view = toView(state);
                    return authorizationStops == null ? view : authorizationStops.project(userId, state, view);
                });
    }

    public List<TaskArtifactView> listArtifacts(String taskId, String userId) {
        agentPermissionService.assertCanReadTaskArtifacts(userId);
        return checkpointStore.load(taskId)
                .map(state -> {
                    agentPermissionService.assertCanReadWorkflow(userId, state.userId(), state.sessionId(), state.taskId(), state.traceId());
                    return state;
                })
                .map(state -> memoryStoreClient.listArtifactsByTask(taskId, state.sessionId()))
                .stream()
                .flatMap(List::stream)
                .filter(item->{
                    if(!"listing.recommendation".equals(item.meta().artifactType()))return true;
                    // 旧工作归属不自动授予推荐读取。
                    try{
                        if(!"listing-agent".equals(item.meta().agentId())||item.meta().metadata()==null
                                ||!Boolean.TRUE.equals(item.meta().metadata().get("verifiedRecommendation")))return false;
                        var content=objectMapper.valueToTree(item.content());
                        agentPermissionService.assertCanReadRecommendation(userId,content.has("customerMatchSource"));
                        if(content.has("customerMatchSource"))return true; // 仅原账指针，正文另核。
                        if(recommendationSources==null||!content.path("candidates").isArray())return false;
                        var refs=new java.util.ArrayList<com.bkanent.common.listing.ListingSourceVersionRef>();
                        for(var candidate:content.path("candidates")){
                            var ref=candidate.path("listingRef");
                            refs.add(new com.bkanent.common.listing.ListingSourceVersionRef(new com.bkanent.common.listing.ListingRef(
                                    ref.path("sourceSystem").asText(),ref.path("sourceId").asText()),candidate.path("listingVersion").textValue()));
                        }
                        return recommendationSources.recommendationVersionsCurrent(userId,refs);
                    }catch(RuntimeException denied){return false;}
                })
                .map(this::toView)
                .toList();
    }

    public Optional<String> savedMarketingCopy(String actor, String session, String task, String artifactId, int version) {
        var state = checkpointStore.load(task).orElse(null);
        // 只从本人、同一会话、已完成任务的确切产物读取，模型自报的业务稿号或发布状态不是凭证。
        if (state == null || !actor.equals(state.userId()) || !session.equals(state.sessionId())
                || !task.equals(state.taskId()) || state.workflowStatus() != WorkflowStatus.COMPLETED
                || state.artifactIds() == null || !state.artifactIds().contains(artifactId)) return Optional.empty();
        var artifact = memoryStoreClient.findTaskArtifact(task, session, artifactId).orElse(null);
        if (artifact == null || artifact.meta() == null) return Optional.empty();
        var meta = artifact.meta();
        if (!artifactId.equals(meta.artifactId()) || !task.equals(meta.taskId()) || !session.equals(meta.sessionId())
                || !Objects.equals(version, meta.version())
                || !"marketing-agent".equals(meta.agentId()) || meta.artifactType() == null
                || !Set.of("copy_draft", "copy_draft_body", "marketing_result").contains(meta.artifactType())) return Optional.empty();
        JsonNode content = objectMapper.valueToTree(artifact.content());
        if ("marketing_result".equals(meta.artifactType()) && !"generate_copy".equals(content.path("intent").textValue())) {
            return Optional.empty();
        }
        String text = content.path("draftText").textValue();
        return text == null || text.isBlank() || text.codePointCount(0, text.length()) > 10_000
                ? Optional.empty() : Optional.of(text);
    }

    private SupervisorWorkflowView toView(SupervisorWorkflowState state) {
        return new SupervisorWorkflowView(
                state.sessionId(),
                state.taskId(),
                state.traceId(),
                state.workflowStatus().name(),
                state.selectedAgentId(),
                state.handoffHistory(),
                state.artifactIds(),
                state.pendingApproval(),
                state.latestApprovalDecision(),
                state.latestAgentResponse(),
                state.finalAnswer(),
                state.sharedContext().get("orchestration") instanceof java.util.Map<?, ?> metadata
                        ? objectMapper.convertValue(metadata, java.util.Map.class) : java.util.Map.of()
        );
    }

    private TaskArtifactView toView(ArtifactQueryResponse response) {
        return new TaskArtifactView(
                response.meta().artifactId(),
                response.meta().taskId(),
                response.meta().sessionId(),
                response.meta().agentId(),
                response.meta().artifactType(),
                response.meta().version(),
                writeJson(response.content()),
                writeJson(response.meta().metadata()),
                response.meta().createdAt()
        );
    }

    private String writeJson(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Could not serialize task artifact", exception);
        }
    }
}
