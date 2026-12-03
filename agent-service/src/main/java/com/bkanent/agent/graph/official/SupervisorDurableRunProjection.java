package com.bkanent.agent.graph.official;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.bkanent.agent.entity.AgentWorkflowCheckpointEntity;
import com.bkanent.agent.mapper.AgentWorkflowCheckpointMapper;
import com.bkanent.agent.model.distributed.SupervisorTaskResponse;
import com.bkanent.agent.orchestration.AsyncRunStatus;
import com.bkanent.agent.orchestration.OrchestrationStore;
import com.bkanent.agent.orchestration.SupervisorToolLoopGraph;
import com.bkanent.agent.orchestration.ToolLoopState;
import com.bkanent.agent.security.AgentRagCredentialLeaseStore;
import com.bkanent.common.memory.MemoryException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

@Component
public class SupervisorDurableRunProjection {
    private final AgentWorkflowCheckpointMapper checkpoints;
    private final OrchestrationStore runs;
    private final SupervisorToolLoopGraph graph;
    private final AgentRagCredentialLeaseStore credentials;
    private final ObjectMapper mapper;

    public SupervisorDurableRunProjection(AgentWorkflowCheckpointMapper checkpoints, OrchestrationStore runs,
                                          SupervisorToolLoopGraph graph, AgentRagCredentialLeaseStore credentials,
                                          ObjectMapper mapper) {
        this.checkpoints = checkpoints;
        this.runs = runs;
        this.graph = graph;
        this.credentials = credentials;
        this.mapper = mapper;
    }

    /** Call after authenticating/authorizing the outer resource. Never use the runner's process-local cache. */
    public DurableCurrent current(String runId, String ownerId, String sessionId) {
        if (!StringUtils.hasText(runId) || !StringUtils.hasText(ownerId) || !StringUtils.hasText(sessionId)) {
            return new DurableCurrent(0, null, false);
        }
        var row = checkpoints.selectOne(new LambdaQueryWrapper<AgentWorkflowCheckpointEntity>()
                .eq(AgentWorkflowCheckpointEntity::getTaskId, runId)
                .orderByDesc(AgentWorkflowCheckpointEntity::getCheckpointVersion)
                .last("limit 1"));
        if (row == null) {
            return null;
        }
        long version = row.getCheckpointVersion() == null ? 0 : row.getCheckpointVersion();
        var unavailable = new DurableCurrent(version, null, false);
        if (version <= 0 || !runId.equals(row.getTaskId()) || !sessionId.equals(row.getSessionId())) {
            return unavailable;
        }
        var checkpoint = CheckpointEnvelopeReader.read(row.getSnapshotJson(), SupervisorToolLoopGraph.RUNNER_VERSION, mapper);
        if (checkpoint == null) {
            return unavailable;
        }
        ToolLoopState state;
        try {
            if (!sessionId.equals(runs.existingSession(runId, ownerId))) {
                return unavailable;
            }
            state = graph.stateOf(new OverAllState(checkpoint.getState()));
        } catch (IllegalArgumentException | IllegalStateException | java.util.NoSuchElementException invalidCheckpointOrOwner) {
            return unavailable;
        }
        if (!ownerId.equals(state.userId) || !runId.equals(state.runId) || !sessionId.equals(state.sessionId)
                || !StringUtils.hasText(state.status) || !state.status.equals(row.getWorkflowStatus())) {
            return unavailable;
        }
        credentials.credentials(ownerId);
        try {
            graph.assertMemoryOutput(state);
        } catch (MemoryException sourceUnavailable) {
            return unavailable;
        }
        boolean cancellation = isCancellation(state.status);
        boolean settled = StateGraph.END.equals(checkpoint.getNextNodeId())
                || (cancellation && "RUN_CANCELLED".equals(state.errorCode));
        boolean recoverable = "FAILED".equals(state.status) && ("OUTCOME_UNKNOWN".equals(state.errorCode)
                || (state.memoryResumeNode != null && state.errorCode != null && state.errorCode.startsWith("MEMORY_")));
        return new DurableCurrent(version, graph.responseOf(state), settled && !recoverable && AsyncRunStatus.terminal(state.status));
    }

    /** Fence the observed checkpoint and released graph run in the same SQL statement as the outer CAS. */
    public <T> LambdaUpdateWrapper<T> fenceTerminal(LambdaUpdateWrapper<T> update, String runId, String ownerId,
                                                     String sessionId, DurableCurrent projection) {
        var response = projection.response();
        if (!projection.terminal() || projection.version() <= 0 || response == null
                || !runId.equals(response.taskId()) || !sessionId.equals(response.sessionId())
                || !AsyncRunStatus.terminal(response.status())) {
            throw new IllegalArgumentException("a settled terminal graph projection is required");
        }
        String status = response.status();
        boolean requestedCancellation = isCancellation(status) && response.governanceMetadata() != null
                && "RUN_CANCELLED".equals(response.governanceMetadata().get("errorCode"));
        return update
                .apply("""
                        EXISTS (SELECT 1 FROM agent_orchestration_run r
                                WHERE r.run_id = {0} AND r.user_id = {1} AND r.lease_owner IS NULL
                                  AND (r.cancel_requested = 0 OR {2} = 1))
                        """, runId, ownerId, requestedCancellation ? 1 : 0)
                .apply("""
                        EXISTS (SELECT 1 FROM agent_workflow_checkpoint c
                                WHERE c.task_id = {0} AND c.checkpoint_version = {1}
                                  AND c.session_id = {2} AND c.workflow_status = {3} AND c.deleted = 0)
                        """, runId, projection.version(), sessionId, status)
                .apply("""
                        NOT EXISTS (SELECT 1 FROM agent_workflow_checkpoint newer
                                    WHERE newer.task_id = {0} AND newer.checkpoint_version > {1} AND newer.deleted = 0)
                        """, runId, projection.version());
    }

    private boolean isCancellation(String status) {
        return "CANCELED".equalsIgnoreCase(status) || "CANCELLED".equalsIgnoreCase(status);
    }

    /** Null response means a checkpoint exists but its result may not be exposed or persisted. */
    public record DurableCurrent(long version, SupervisorTaskResponse response, boolean terminal) { }
}
