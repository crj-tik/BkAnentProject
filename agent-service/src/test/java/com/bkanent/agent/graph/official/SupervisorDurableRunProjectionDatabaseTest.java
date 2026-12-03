package com.bkanent.agent.graph.official;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.bkanent.agent.entity.AgentAsyncWorkflowEntity;
import com.bkanent.agent.graph.official.SupervisorDurableRunProjection.DurableCurrent;
import com.bkanent.agent.mapper.AgentAsyncWorkflowMapper;
import com.bkanent.agent.mapper.AgentWorkflowCheckpointMapper;
import com.bkanent.agent.model.distributed.SupervisorTaskRequest;
import com.bkanent.agent.model.distributed.SupervisorTaskResponse;
import com.bkanent.agent.orchestration.OrchestrationStore;
import com.bkanent.agent.orchestration.SupervisorToolLoopGraph;
import com.bkanent.agent.orchestration.ToolLoopState;
import com.bkanent.agent.security.AgentRagCredentialLeaseStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SupervisorDurableRunProjectionDatabaseTest {
    // Quotes must be treated as literal identity characters in both reads and fenced writes.
    private static final String RUN = "run'OBrien";
    private static final String OWNER = "owner'OBrien";
    private static final String SESSION = "session'OBrien";
    private static final String WAITING = "WAITING_USER_APPROVAL";
    private static final String WAITING_RESULT = "{\"status\":\"WAITING_USER_APPROVAL\"}";
    private static final long WORKFLOW_ID = 1L;

    private final ObjectMapper json = new ObjectMapper();
    private Connection databaseLifetime;
    private JdbcTemplate jdbc;
    private OrchestrationStore runs;
    private AgentAsyncWorkflowMapper workflows;
    private SupervisorDurableRunProjection projection;

    @BeforeEach
    void setUpDatabase() throws Exception {
        var dataSource = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL", "sa", "");
        databaseLifetime = dataSource.getConnection();
        new ResourceDatabasePopulator(new ClassPathResource("workflow/supervisor-durable-run-fixture.sql"))
                .execute(dataSource);
        jdbc = new JdbcTemplate(dataSource);

        var configuration = new MybatisConfiguration();
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setConfiguration(configuration);
        var sessions = new SqlSessionTemplate(factory.getObject());
        configuration.addMapper(AgentWorkflowCheckpointMapper.class);
        configuration.addMapper(AgentAsyncWorkflowMapper.class);
        workflows = sessions.getMapper(AgentAsyncWorkflowMapper.class);
        runs = new OrchestrationStore(jdbc, json);
        runs.register(RUN, new SupervisorTaskRequest(SESSION, OWNER, RUN, "trace", "request", Map.of(), "api", false));
        jdbc.update("""
                INSERT INTO agent_async_workflow (id, async_workflow_id, task_id, session_id, trace_id, user_id,
                    status, result_json, original_request_json) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, WORKFLOW_ID, "workflow", RUN, SESSION, "trace", OWNER, WAITING, WAITING_RESULT, "{}");

        // Keep graph execution and credential services out of this database test. Build the response from the row read.
        var graph = mock(SupervisorToolLoopGraph.class);
        when(graph.stateOf(any(OverAllState.class))).thenAnswer(invocation -> {
            OverAllState state = invocation.getArgument(0);
            return json.convertValue(state.value(SupervisorToolLoopGraph.STATE_KEY).orElseThrow(), ToolLoopState.class);
        });
        when(graph.responseOf(any(ToolLoopState.class))).thenAnswer(invocation -> {
            ToolLoopState state = invocation.getArgument(0);
            return new SupervisorTaskResponse(state.sessionId, state.runId, state.status, state.finalAnswer,
                    List.of(), state.traceId, null,
                    state.errorCode == null ? Map.of() : Map.of("errorCode", state.errorCode));
        });
        projection = new SupervisorDurableRunProjection(sessions.getMapper(AgentWorkflowCheckpointMapper.class),
                runs, graph, mock(AgentRagCredentialLeaseStore.class), json);
    }

    @AfterEach
    void closeDatabase() throws SQLException {
        if (databaseLifetime != null) {
            databaseLifetime.close();
        }
    }

    @Test
    void newerActiveCheckpointFencesStaleObservationButDeletedVersionDoesNotPreventOneWinner() throws Exception {
        checkpoint(4, "COMPLETED", StateGraph.END, null, 0);
        var stale = current();
        assertThat(stale.terminal()).isTrue();
        assertThat(stale.version()).isEqualTo(4L);

        checkpoint(5, WAITING, "ExecuteTool", null, 0);
        assertThat(compareAndSet(stale, 10L)).isZero();
        assertWaiting();
        assertThat(current().version()).isEqualTo(5L);
        assertThat(current().terminal()).isFalse();

        checkpoint(6, "COMPLETED", StateGraph.END, null, 0);
        checkpoint(7, "COMPLETED", StateGraph.END, null, 1);
        var winner = current();
        var secondPoll = current();
        assertThat(winner.terminal()).isTrue();
        assertThat(winner.version()).isEqualTo(6L);
        assertThat(compareAndSet(winner, 20L)).isEqualTo(1);
        assertThat(compareAndSet(secondPoll, 30L)).isZero();

        var persisted = workflows.selectById(WORKFLOW_ID);
        assertThat(persisted.getStatus()).isEqualTo("COMPLETED");
        assertThat(persisted.getFinishedAtMs()).isEqualTo(20L);
        assertThat(json.readValue(persisted.getResultJson(), SupervisorTaskResponse.class)).isEqualTo(winner.response());
    }

    @Test
    void rejectsObservedCheckpointIfSoftDeletedBeforeWrite() throws Exception {
        checkpoint(4, "COMPLETED", StateGraph.END, null, 0);
        var observed = current();
        assertThat(observed.terminal()).isTrue();
        assertThat(jdbc.update("UPDATE agent_workflow_checkpoint SET deleted = 1 WHERE task_id = ? AND checkpoint_version = ?",
                RUN, observed.version())).isEqualTo(1);

        assertThat(compareAndSet(observed, 10L)).isZero();
        assertWaiting();
    }

    @Test
    void leaseAndCancellationFenceWritesButReleasedRunCanProjectItsRecordedCancellation() throws Exception {
        checkpoint(4, "COMPLETED", StateGraph.END, null, 0);
        var completed = current();
        assertThat(completed.terminal()).isTrue();
        assertThat(runs.lease(RUN, "worker", 60_000)).isTrue();
        assertThat(compareAndSet(completed, 10L)).isZero();
        assertWaiting();
        runs.release(RUN, "worker");

        runs.cancel(RUN, OWNER);
        assertThat(compareAndSet(completed, 20L)).isZero();
        assertWaiting();

        checkpoint(5, "CANCELED", StateGraph.END, null, 0);
        assertThat(compareAndSet(current(), 30L)).isZero();
        assertWaiting();

        checkpoint(6, "CANCELED", "ExecuteTool", "RUN_CANCELLED", 0);
        assertThat(compareAndSet(current(), 40L)).isEqualTo(1);
        var persisted = workflows.selectById(WORKFLOW_ID);
        assertThat(persisted.getStatus()).isEqualTo("CANCELED");
        assertThat(persisted.getFinishedAtMs()).isEqualTo(40L);
    }

    private void checkpoint(int version, String status, String nextNode, String errorCode, int deleted) throws Exception {
        var state = new ToolLoopState();
        state.runId = RUN;
        state.userId = OWNER;
        state.sessionId = SESSION;
        state.traceId = "trace";
        state.status = status;
        state.finalAnswer = "Result for " + version + " in " + SESSION;
        state.errorCode = errorCode;
        String snapshot = json.writeValueAsString(Map.of("version", 1, "graphName", SupervisorToolLoopGraph.RUNNER_VERSION,
                "id", "checkpoint-" + version, "nodeId", "Complete", "nextNodeId", nextNode,
                "state", Map.of(SupervisorToolLoopGraph.STATE_KEY, state)));
        jdbc.update("""
                INSERT INTO agent_workflow_checkpoint (task_id, session_id, trace_id, workflow_status,
                    checkpoint_version, snapshot_json, deleted) VALUES (?, ?, ?, ?, ?, ?, ?)
                """, RUN, SESSION, "trace", status, version, snapshot, deleted);
    }

    private DurableCurrent current() {
        return projection.current(RUN, OWNER, SESSION);
    }

    private int compareAndSet(DurableCurrent observed, long finishedAtMs) throws Exception {
        var update = new LambdaUpdateWrapper<AgentAsyncWorkflowEntity>()
                .eq(AgentAsyncWorkflowEntity::getId, WORKFLOW_ID)
                .eq(AgentAsyncWorkflowEntity::getTaskId, RUN)
                .eq(AgentAsyncWorkflowEntity::getUserId, OWNER)
                .eq(AgentAsyncWorkflowEntity::getSessionId, SESSION)
                .eq(AgentAsyncWorkflowEntity::getStatus, WAITING)
                .set(AgentAsyncWorkflowEntity::getStatus, observed.response().status())
                .set(AgentAsyncWorkflowEntity::getResultJson, json.writeValueAsString(observed.response()))
                .set(AgentAsyncWorkflowEntity::getFinishedAtMs, finishedAtMs);
        return workflows.update(null, projection.fenceTerminal(update, RUN, OWNER, SESSION, observed));
    }

    private void assertWaiting() {
        var workflow = workflows.selectById(WORKFLOW_ID);
        assertThat(workflow.getStatus()).isEqualTo(WAITING);
        assertThat(workflow.getResultJson()).isEqualTo(WAITING_RESULT);
        assertThat(workflow.getFinishedAtMs()).isNull();
    }
}
