package com.bkanent.agent.graph.official;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.bkanent.agent.entity.AgentAsyncWorkflowEntity;
import com.bkanent.agent.entity.AgentWorkflowCheckpointEntity;
import com.bkanent.agent.mapper.AgentWorkflowCheckpointMapper;
import com.bkanent.agent.model.distributed.SupervisorTaskResponse;
import com.bkanent.agent.orchestration.OrchestrationStore;
import com.bkanent.agent.orchestration.SupervisorToolLoopGraph;
import com.bkanent.agent.orchestration.ToolLoopState;
import com.bkanent.agent.security.AgentRagCredentialLeaseStore;
import com.bkanent.common.memory.MemoryErrorCode;
import com.bkanent.common.memory.MemoryException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class SupervisorDurableRunProjectionTest {
    private static final String RUN = "run";
    private static final String USER = "42";
    private static final String SESSION = "session";

    @BeforeAll
    static void initializeMybatisMetadata() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "run-projection"),
                AgentWorkflowCheckpointEntity.class);
    }

    @Test
    void readsLatestDurableVersionAgainAndFencesTheObservedIdentityAndVersion() throws Exception {
        var fixture = new Fixture();
        var pending = fixture.row(4, "WAITING_USER_APPROVAL", "ExecuteTool");
        var complete = fixture.row(8, "COMPLETED", StateGraph.END);
        when(fixture.checkpoints.selectOne(any())).thenAnswer(invocation -> {
            LambdaQueryWrapper<?> query = invocation.getArgument(0);
            assertThat(query.getSqlSegment()).contains("task_id =", "checkpoint_version DESC", "limit 1");
            return pending;
        }).thenReturn(complete);
        fixture.state.status = pending.getWorkflowStatus();
        assertThat(fixture.projection.current(RUN, USER, SESSION).terminal()).isFalse();
        fixture.state.status = complete.getWorkflowStatus();

        var current = fixture.projection.current(RUN, USER, SESSION);

        assertThat(current.terminal()).isTrue();
        assertThat(current.version()).isEqualTo(8L);
        assertThat(current.response().status()).isEqualTo("COMPLETED");
        var update = fixture.projection.fenceTerminal(new LambdaUpdateWrapper<AgentAsyncWorkflowEntity>(),
                RUN, USER, SESSION, current);
        assertThat(update.getSqlSegment()).contains("r.run_id =", "r.user_id =", "r.lease_owner IS NULL",
                "r.cancel_requested = 0", "c.checkpoint_version =", "c.session_id =", "c.workflow_status =",
                "newer.checkpoint_version >");
        assertThat(update.getParamNameValuePairs()).containsValues(RUN, USER, SESSION, 8L, "COMPLETED");
    }

    @ParameterizedTest
    @CsvSource({"OUTCOME_UNKNOWN, Model, __END__", "MEMORY_FORBIDDEN, Complete, __END__", "NONE, NONE, Complete"})
    void failedButRecoverableOrIntermediateCheckpointIsNotSettled(String error, String recoveryNode, String nextNode)
            throws Exception {
        var fixture = new Fixture();
        fixture.state.status = "FAILED";
        fixture.state.errorCode = "NONE".equals(error) ? null : error;
        fixture.state.memoryResumeNode = "NONE".equals(recoveryNode) ? null : recoveryNode;
        when(fixture.checkpoints.selectOne(any())).thenReturn(fixture.row(3, "FAILED", nextNode));

        var current = fixture.projection.current(RUN, USER, SESSION);

        assertThat(current.terminal()).isFalse();
        assertThat(current.response()).isNotNull();
    }

    @Test
    void rejectsForeignSessionAndOwnerBeforeCheckingOrProjectingOutput() throws Exception {
        var fixture = new Fixture();
        fixture.state.status = "COMPLETED";
        when(fixture.checkpoints.selectOne(any())).thenReturn(fixture.row(2, "COMPLETED", StateGraph.END));
        when(fixture.runs.existingSession(RUN, "99")).thenThrow(new IllegalStateException("CONTINUATION_OWNER_MISMATCH"));

        assertThat(fixture.projection.current(RUN, USER, "other-session").response()).isNull();
        assertThat(fixture.projection.current(RUN, "99", SESSION).response()).isNull();
        fixture.state.userId = "99";
        assertThat(fixture.projection.current(RUN, USER, SESSION).response()).isNull();
        verifyNoInteractions(fixture.credentials);
        verify(fixture.graph, never()).assertMemoryOutput(any());
        verify(fixture.graph, never()).responseOf(any());
    }

    @Test
    void unavailableMemoryOutputIsNeitherExposedNorEligibleForPersistence() throws Exception {
        var fixture = new Fixture();
        fixture.state.status = "COMPLETED";
        when(fixture.checkpoints.selectOne(any())).thenReturn(fixture.row(2, "COMPLETED", StateGraph.END));
        doThrow(new MemoryException(MemoryErrorCode.FORBIDDEN)).when(fixture.graph).assertMemoryOutput(fixture.state);

        var current = fixture.projection.current(RUN, USER, SESSION);

        assertThat(current.response()).isNull();
        assertThat(current.terminal()).isFalse();
        verify(fixture.credentials).credentials(USER);
        verify(fixture.graph, never()).responseOf(any());
    }

    private static final class Fixture {
        final AgentWorkflowCheckpointMapper checkpoints = mock(AgentWorkflowCheckpointMapper.class);
        final OrchestrationStore runs = mock(OrchestrationStore.class);
        final SupervisorToolLoopGraph graph = mock(SupervisorToolLoopGraph.class);
        final AgentRagCredentialLeaseStore credentials = mock(AgentRagCredentialLeaseStore.class);
        final ObjectMapper json = new ObjectMapper();
        final SupervisorDurableRunProjection projection = new SupervisorDurableRunProjection(checkpoints, runs, graph, credentials, json);
        final ToolLoopState state = new ToolLoopState();

        Fixture() {
            state.runId = RUN;
            state.userId = USER;
            state.sessionId = SESSION;
            when(runs.existingSession(RUN, USER)).thenReturn(SESSION);
            when(graph.stateOf(any(OverAllState.class))).thenReturn(state);
            when(graph.responseOf(state)).thenAnswer(invocation -> new SupervisorTaskResponse(SESSION, RUN, state.status,
                    "private answer", List.of(), "trace", null, Map.of()));
        }

        AgentWorkflowCheckpointEntity row(int version, String status, String nextNode) throws Exception {
            var row = new AgentWorkflowCheckpointEntity();
            row.setTaskId(RUN);
            row.setSessionId(SESSION);
            row.setWorkflowStatus(status);
            row.setCheckpointVersion(version);
            row.setSnapshotJson(json.writeValueAsString(Map.of("version", 1, "graphName", SupervisorToolLoopGraph.RUNNER_VERSION,
                    "id", "checkpoint-" + version, "nodeId", "Complete", "nextNodeId", nextNode, "state", Map.of("example", "state"))));
            return row;
        }
    }
}
