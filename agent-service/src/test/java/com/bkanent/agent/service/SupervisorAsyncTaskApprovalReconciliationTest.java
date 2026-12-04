package com.bkanent.agent.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.bkanent.agent.config.DistributedAgentProperties;
import com.bkanent.agent.entity.AgentAsyncTaskEntity;
import com.bkanent.agent.graph.official.SupervisorDurableRunProjection;
import com.bkanent.agent.graph.official.SupervisorDurableRunProjection.DurableCurrent;
import com.bkanent.agent.mapper.AgentAsyncTaskMapper;
import com.bkanent.agent.model.distributed.SupervisorTaskResponse;
import com.bkanent.agent.orchestration.SupervisorToolLoopRunner;
import com.bkanent.agent.registry.AgentRegistry;
import com.bkanent.agent.stream.SessionStreamService;
import com.bkanent.common.agent.SessionStreamEvent;
import com.bkanent.common.agent.SessionStreamEventTypes;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class SupervisorAsyncTaskApprovalReconciliationTest {
    private static final String ASYNC = "async-1";
    private static final String RUN = "run-1";
    private static final String SESSION = "session-1";
    private static final String OWNER = "42";
    private static final String TRACE = "trace-1";
    private static final String MODE = "LOCAL_WORKFLOW";
    private static final String WAITING = "WAITING_USER_APPROVAL";
    private static final long VERSION = 12L;

    @BeforeAll
    static void initializeMybatisMetadata() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "task-approval-reconcile"),
                AgentAsyncTaskEntity.class);
    }

    @ParameterizedTest
    @CsvSource({"COMPLETED,completed", "FAILED,failed", "CANCELED,cancelled", "CANCELLED,cancelled"})
    void terminalGraphOutcomeUpdatesLedgerAndPublishesOnce(String status, String suffix) throws Exception {
        var fixture = new Fixture();
        var result = fixture.project(status, true);
        when(fixture.mapper.update(isNull(), any(LambdaUpdateWrapper.class))).thenAnswer(invocation -> {
            LambdaUpdateWrapper<?> update = invocation.getArgument(1);
            assertThat(update.getSqlSegment()).contains("id =", "async_task_id =", "task_id =", "session_id =",
                    "user_id =", "mode =", "status =", "lease_until_ms IS NULL", "r.lease_owner IS NULL",
                    "c.checkpoint_version =", "newer.checkpoint_version >");
            assertThat(update.getParamNameValuePairs().values()).contains(1L, ASYNC, RUN, SESSION, OWNER, MODE,
                    WAITING, VERSION);
            assertThat(setValue(update, "status")).isEqualTo(status);
            assertThat(setValue(update, "error_message")).isNull();
            assertThat(setValue(update, "lease_owner")).isNull();
            assertThat(setValue(update, "finished_at_ms"))
                    .isInstanceOfSatisfying(Long.class, value -> assertThat(value).isPositive());
            var row = task(status);
            row.setResultJson((String) setValue(update, "result_json"));
            row.setFinishedAtMs((Long) setValue(update, "finished_at_ms"));
            row.setLeaseOwner(null);
            assertThat(fixture.json.readValue(row.getResultJson(), SupervisorTaskResponse.class)).isEqualTo(result);
            fixture.persisted = row;
            return 1;
        });

        var response = fixture.service.queryStatus(ASYNC, OWNER);
        var repeat = fixture.service.queryStatus(ASYNC, OWNER);

        assertThat(response.status()).isEqualTo(status);
        assertThat(response.result()).isEqualTo(result);
        assertThat(repeat).isEqualTo(response);
        var order = inOrder(fixture.permissions, fixture.projection, fixture.mapper, fixture.stream, fixture.metrics);
        order.verify(fixture.permissions).assertCanManageAsyncResource(OWNER, OWNER, SESSION, RUN, TRACE, "async task query");
        order.verify(fixture.projection).current(RUN, OWNER, SESSION);
        order.verify(fixture.mapper).update(isNull(), any(LambdaUpdateWrapper.class));
        var event = org.mockito.ArgumentCaptor.forClass(SessionStreamEvent.class);
        order.verify(fixture.stream).publish(event.capture());
        order.verify(fixture.metrics).recordAsyncTask(eq(MODE), eq(status), anyLong());
        assertThat(event.getValue().eventType()).isEqualTo("supervisor.async." + suffix);
        assertThat(SessionStreamEventTypes.isTerminal(event.getValue().eventType())).isTrue();
        assertThat(event.getValue().sessionId()).isEqualTo(SESSION);
        assertThat(event.getValue().taskId()).isEqualTo(RUN);
        assertThat(event.getValue().metadata()).containsEntry("asyncTaskId", ASYNC).containsEntry("status", status)
                .doesNotContainValue(result.finalAnswer());
        verify(fixture.stream).publish(any());
        verify(fixture.mapper).update(isNull(), any(LambdaUpdateWrapper.class));
        verifyNoInteractions(fixture.runner, fixture.taskService);
    }

    @ParameterizedTest
    @CsvSource({"RUNNING,WAITING_USER_APPROVAL", "WAITING_USER_APPROVAL,WAITING_USER_APPROVAL",
            "WAITING_USER_INPUT,WAITING_USER_INPUT", "FAILED,WAITING_USER_APPROVAL"})
    void declinedProjectionDoesNotUpdateLedger(String projected, String visible) {
        var fixture = new Fixture();
        fixture.project(projected, false);

        var response = fixture.service.queryStatus(ASYNC, OWNER);

        assertThat(response.status()).isEqualTo(visible);
        assertThat(fixture.persisted.getStatus()).isEqualTo(WAITING);
        assertThat(fixture.persisted.getFinishedAtMs()).isNull();
        if (!projected.equals(visible)) {
            assertThat(response.result()).isNull();
        }
        fixture.verifyNoWriteOrEvent();
    }

    @ParameterizedTest
    @CsvSource({"ACCEPTED,COMPLETED", "RUNNING,COMPLETED", "WAITING_USER_INPUT,COMPLETED",
            "CANCELED,CANCELED", "FAILED,FAILED"})
    void terminalProjectionDoesNotChangeOtherOuterRows(String outerStatus, String visible) {
        var fixture = new Fixture();
        fixture.persisted.setStatus(outerStatus);
        fixture.project("COMPLETED", true);

        assertThat(fixture.service.queryStatus(ASYNC, OWNER).status()).isEqualTo(visible);
        assertThat(fixture.persisted.getStatus()).isEqualTo(outerStatus);
        fixture.verifyNoWriteOrEvent();
    }

    @Test
    void unsettledOuterLeaseAndDiagnosticsDoNotReconcile() {
        var fixture = new Fixture();
        fixture.project("COMPLETED", true);

        var view = fixture.service.queryView(ASYNC, OWNER);

        assertThat(view.status()).isEqualTo(WAITING);
        assertThat(view.errorMessage()).isEqualTo("ASYNC_RESULT_UNAVAILABLE");
        assertThat(fixture.persisted.getStatus()).isEqualTo(WAITING);
        assertThat(fixture.persisted.getFinishedAtMs()).isNull();
        fixture.persisted.setLeaseUntilMs(System.currentTimeMillis() + 60_000L);
        assertThat(fixture.service.queryStatus(ASYNC, OWNER).status()).isEqualTo(WAITING);
        fixture.verifyNoWriteOrEvent();
    }

    @Test
    void unusableProjectionDoesNotFallbackToHistoricalPayload() throws Exception {
        var fixture = new Fixture();
        fixture.persisted.setResultJson(fixture.json.writeValueAsString(result(WAITING)));
        when(fixture.projection.current(RUN, OWNER, SESSION)).thenReturn(new DurableCurrent(VERSION, null, false));

        var response = fixture.service.queryStatus(ASYNC, OWNER);

        assertThat(response.status()).isEqualTo(WAITING);
        assertThat(response.result()).isNull();
        assertThat(response.errorMessage()).isEqualTo("ASYNC_RESULT_UNAVAILABLE");
        fixture.verifyNoWriteOrEvent();
    }

    @Test
    void deniedOwnerCannotReadProjectionOrChangeTheLedger() {
        var fixture = new Fixture();
        doThrow(new IllegalStateException("permission denied"))
                .when(fixture.permissions).assertCanManageAsyncResource("43", OWNER, SESSION, RUN, TRACE, "async task query");

        assertThatThrownBy(() -> fixture.service.queryStatus(ASYNC, "43"))
                .isInstanceOf(IllegalStateException.class).hasMessage("permission denied");
        verifyNoInteractions(fixture.projection);
        fixture.verifyNoWriteOrEvent();
    }

    @Test
    void losingCasReturnsPersistedWinnerWithoutPublishing() {
        var fixture = new Fixture();
        fixture.project("COMPLETED", true);
        when(fixture.mapper.update(isNull(), any(LambdaUpdateWrapper.class))).thenAnswer(invocation -> {
            fixture.persisted = task("CANCELED");
            return 0;
        });

        var response = fixture.service.queryStatus(ASYNC, OWNER);

        assertThat(response.status()).isEqualTo("CANCELED");
        assertThat(response.result()).isNull();
        verify(fixture.mapper).update(isNull(), any(LambdaUpdateWrapper.class));
        verifyNoInteractions(fixture.stream, fixture.metrics);
    }

    @Test
    void failedTelemetryDoesNotUndoCommittedStatusOrRetryPublication() {
        var fixture = new Fixture();
        fixture.project("COMPLETED", true);
        when(fixture.mapper.update(isNull(), any(LambdaUpdateWrapper.class))).thenAnswer(invocation -> {
            fixture.persisted = task("COMPLETED");
            return 1;
        });
        doThrow(new IllegalStateException("stream unavailable")).when(fixture.stream).publish(any());
        doThrow(new IllegalStateException("metrics unavailable"))
                .when(fixture.metrics).recordAsyncTask(eq(MODE), eq("COMPLETED"), anyLong());

        assertThat(fixture.service.queryStatus(ASYNC, OWNER).status()).isEqualTo("COMPLETED");
        assertThat(fixture.service.queryStatus(ASYNC, OWNER).status()).isEqualTo("COMPLETED");
        verify(fixture.stream).publish(any());
        verify(fixture.metrics).recordAsyncTask(eq(MODE), eq("COMPLETED"), anyLong());
    }

    private static Object setValue(LambdaUpdateWrapper<?> update, String column) {
        var matcher = Pattern.compile("(?:^|,)" + column + "=#\\{ew\\.paramNameValuePairs\\.(\\w+)[^}]*}")
                .matcher(update.getSqlSet());
        assertThat(matcher.find()).as("update sets %s", column).isTrue();
        assertThat(update.getParamNameValuePairs()).containsKey(matcher.group(1));
        return update.getParamNameValuePairs().get(matcher.group(1));
    }

    private static AgentAsyncTaskEntity task(String status) {
        var entity = new AgentAsyncTaskEntity();
        entity.setId(1L);
        entity.setAsyncTaskId(ASYNC);
        entity.setTaskId(RUN);
        entity.setSessionId(SESSION);
        entity.setUserId(OWNER);
        entity.setTraceId(TRACE);
        entity.setMode(MODE);
        entity.setSelectedAgentId("supervisor-agent");
        entity.setStatus(status);
        entity.setLeaseOwner("old-worker-token");
        return entity;
    }

    private static SupervisorTaskResponse result(String status) {
        return new SupervisorTaskResponse(SESSION, RUN, status, "graph payload is private", List.of(), TRACE,
                "supervisor-agent", Map.of());
    }

    private static final class Fixture {
        final ObjectMapper json = new ObjectMapper();
        final AgentAsyncTaskMapper mapper = mock(AgentAsyncTaskMapper.class);
        final SupervisorDurableRunProjection projection = mock(SupervisorDurableRunProjection.class);
        final SessionStreamService stream = mock(SessionStreamService.class);
        final AgentMetricsService metrics = mock(AgentMetricsService.class);
        final AgentPermissionService permissions = mock(AgentPermissionService.class);
        final SupervisorTaskService taskService = mock(SupervisorTaskService.class);
        final SupervisorToolLoopRunner runner = mock(SupervisorToolLoopRunner.class);
        final SupervisorAsyncTaskService service = new SupervisorAsyncTaskService(mock(AgentRegistry.class),
                mock(A2aExecutionService.class), taskService, stream, metrics, mock(SupervisorGovernanceService.class),
                permissions, mapper, json, new DistributedAgentProperties(), mock(ThreadPoolTaskExecutor.class));
        AgentAsyncTaskEntity persisted = task(WAITING);

        Fixture() {
            service.setToolLoopRunner(runner);
            service.setDurableRunProjection(projection);
            when(mapper.selectOne(any(LambdaQueryWrapper.class))).thenAnswer(call -> persisted);
            when(projection.fenceTerminal(any(), eq(RUN), eq(OWNER), eq(SESSION), any(DurableCurrent.class)))
                    .thenCallRealMethod();
        }

        SupervisorTaskResponse project(String status, boolean terminal) {
            var result = result(status);
            when(projection.current(RUN, OWNER, SESSION)).thenReturn(new DurableCurrent(VERSION, result, terminal));
            return result;
        }

        void verifyNoWriteOrEvent() {
            verify(mapper, never()).update(any(), any());
            verifyNoInteractions(stream, metrics, runner, taskService);
        }
    }
}
