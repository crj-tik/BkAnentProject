package com.bkanent.agent.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.bkanent.agent.config.DistributedAgentProperties;
import com.bkanent.agent.entity.AgentAsyncWorkflowEntity;
import com.bkanent.agent.graph.official.SupervisorDurableRunProjection;
import com.bkanent.agent.graph.official.SupervisorDurableRunProjection.DurableCurrent;
import com.bkanent.agent.mapper.AgentAsyncWorkflowMapper;
import com.bkanent.agent.model.distributed.SupervisorTaskResponse;
import com.bkanent.agent.stream.SessionStreamService;
import com.bkanent.common.agent.SessionStreamEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SupervisorAsyncWorkflowResumeReconciliationTest {
    private static final String WORKFLOW = "workflow";
    private static final String RUN = "run";
    private static final String SESSION = "session";
    private static final String OWNER = "42";
    private static final String WAITING = "WAITING_USER_APPROVAL";
    private static final String ANSWER = "private projected answer";

    @BeforeAll
    static void initializeMybatisMetadata() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "workflow-resume"),
                AgentAsyncWorkflowEntity.class);
    }

    @ParameterizedTest
    @CsvSource({"COMPLETED, completed", "FAILED, failed", "CANCELED, cancelled"})
    void authenticatedPollWritesTerminalResultBeforePublishingOnce(String status, String suffix) throws Exception {
        var fixture = new Fixture();
        var row = fixture.waiting;
        var outcome = fixture.project(status, true);
        var originalJson = row.getResultJson();
        when(fixture.mapper.update(isNull(), any())).thenAnswer(invocation -> {
            LambdaUpdateWrapper<?> update = invocation.getArgument(1);
            assertThat(update.getSqlSet()).contains("result_json=", "finished_at_ms=", "next_attempt_at_ms=");
            assertThat(update.getSqlSegment()).contains("async_workflow_id =", "user_id =", "session_id =", "task_id =",
                    "status =", "lease_owner IS NULL", "lease_until_ms IS NULL", "cancel_requested =", "result_json =",
                    "attempt_count =");
            assertThat(update.getParamNameValuePairs()).containsValues(WORKFLOW, OWNER, RUN, SESSION, WAITING, originalJson,
                    fixture.json.writeValueAsString(outcome.response()));
            assertThat(update.getParamNameValuePairs().values()).anyMatch(value -> value instanceof Long time && time > 1L);
            return 1;
        });
        doAnswer(invocation -> {
            var event = invocation.<SessionStreamEvent>getArgument(0);
            assertThat(row.getStatus()).isEqualTo(status);
            assertThat(event.eventType()).isEqualTo("supervisor.workflow_async." + suffix);
            assertThat(event.sessionId()).isEqualTo(SESSION);
            assertThat(event.taskId()).isEqualTo(RUN);
            assertThat(event.metadata()).containsEntry("asyncWorkflowId", WORKFLOW).containsEntry("status", status);
            assertThat(fixture.json.writeValueAsString(event)).doesNotContain(ANSWER, "private-artifact");
            return null;
        }).when(fixture.stream).publish(any());

        assertThat(fixture.service.queryStatus(WORKFLOW, OWNER).result()).isEqualTo(outcome.response());
        assertThat(fixture.service.queryView(WORKFLOW, OWNER).status()).isEqualTo(status);
        assertThat(row.getFinishedAtMs()).isPositive();
        verify(fixture.mapper, times(1)).update(isNull(), any());
        verify(fixture.stream, times(1)).publish(any());
        verify(fixture.metrics, times(1)).recordAsyncWorkflow(eq(status), anyLong());
    }

    @Test
    void lostWriteReturnsConcurrentCancellationWithoutTheOldGraphOutput() throws Exception {
        var fixture = new Fixture();
        fixture.project("COMPLETED", true);
        var cancelled = fixture.newWaitingRow();
        cancelled.setStatus("CANCELLED");
        cancelled.setCancelRequested(1);
        cancelled.setErrorMessage("cancelled concurrently");
        when(fixture.mapper.selectOne(any())).thenReturn(fixture.waiting, cancelled);
        when(fixture.mapper.update(isNull(), any())).thenReturn(0);

        var status = fixture.service.queryStatus(WORKFLOW, OWNER);

        assertThat(status.status()).isEqualTo("CANCELLED");
        assertThat(status.errorMessage()).isEqualTo("cancelled concurrently");
        assertThat(status.result()).isNull();
        verify(fixture.projection, times(1)).current(RUN, OWNER, SESSION);
        verifyNoInteractions(fixture.stream, fixture.metrics);
    }

    @Test
    void staleTerminalProjectionCannotEscapeWhenFenceLosesToNewerGraphState() throws Exception {
        var fixture = new Fixture();
        when(fixture.projection.current(RUN, OWNER, SESSION)).thenReturn(
                new DurableCurrent(10, result("COMPLETED"), true), new DurableCurrent(11, result(WAITING), false));
        when(fixture.mapper.update(isNull(), any())).thenReturn(0);

        assertThat(fixture.service.queryStatus(WORKFLOW, OWNER).status()).isEqualTo(WAITING);
        verifyNoInteractions(fixture.stream, fixture.metrics);
    }

    @Test
    void foreignOwnerCannotReadGraphOrStartReconciliation() throws Exception {
        var fixture = new Fixture();
        doThrow(new IllegalStateException("permission denied")).when(fixture.permission)
                .assertCanManageAsyncResource("99", OWNER, SESSION, RUN, "trace", "async workflow query");

        assertThatThrownBy(() -> fixture.service.queryStatus(WORKFLOW, "99")).hasMessage("permission denied");
        verify(fixture.mapper, never()).update(any(), any());
        verifyNoInteractions(fixture.projection, fixture.stream, fixture.metrics);
    }

    @Test
    void deniedMemoryOrSessionProjectionDoesNotFallBackToStoredOutput() throws Exception {
        var fixture = new Fixture();
        when(fixture.projection.current(RUN, OWNER, SESSION)).thenReturn(new DurableCurrent(10, null, false));

        var result = fixture.service.queryStatus(WORKFLOW, OWNER);
        assertThat(result.status()).isEqualTo(WAITING);
        assertThat(result.result()).isNull();
        assertThat(result.errorMessage()).isEqualTo("ASYNC_RESULT_UNAVAILABLE");
        verify(fixture.mapper, never()).update(any(), any());
        verifyNoInteractions(fixture.stream, fixture.metrics);
    }

    @Test
    void nonterminalAndRecoverableGraphStatesDoNotMutateOuterRowOrPublish() throws Exception {
        var fixture = new Fixture();
        fixture.project("WAITING_USER_INPUT", false);
        assertThat(fixture.service.queryStatus(WORKFLOW, OWNER).status()).isEqualTo("WAITING_USER_INPUT");
        fixture.project("FAILED", false);
        assertThat(fixture.service.queryStatus(WORKFLOW, OWNER).status()).isEqualTo("FAILED");
        assertThat(fixture.waiting.getStatus()).isEqualTo(WAITING);
        verify(fixture.mapper, never()).update(any(), any());
        verifyNoInteractions(fixture.stream, fixture.metrics);
    }

    @Test
    void diagnosticViewAndInputWaitKeepReadOnlyGraphProjection() throws Exception {
        var fixture = new Fixture();
        fixture.project("COMPLETED", true);

        assertThat(fixture.service.queryView(WORKFLOW, OWNER).status()).isEqualTo("COMPLETED");
        assertThat(fixture.waiting.getStatus()).isEqualTo(WAITING);
        fixture.waiting.setStatus("WAITING_USER_INPUT");
        assertThat(fixture.service.queryStatus(WORKFLOW, OWNER).status()).isEqualTo("COMPLETED");
        assertThat(fixture.waiting.getStatus()).isEqualTo("WAITING_USER_INPUT");
        verify(fixture.mapper, never()).update(any(), any());
        verifyNoInteractions(fixture.stream, fixture.metrics);
    }

    @Test
    void sessionSubscriptionAloneDoesNotRepairTheWorkflow() throws Exception {
        var fixture = new Fixture();

        fixture.service.subscribeWorkflowStream(WORKFLOW, OWNER, "last", 8L);

        verify(fixture.stream).subscribe(SESSION, RUN, "last", 8L);
        verify(fixture.stream, never()).publish(any());
        verify(fixture.mapper, never()).update(any(), any());
        verifyNoInteractions(fixture.projection);
    }

    private static SupervisorTaskResponse result(String status) {
        return new SupervisorTaskResponse(SESSION, RUN, status, ANSWER, List.of("private-artifact"),
                "trace", null, Map.of());
    }

    private static final class Fixture {
        final ObjectMapper json = new ObjectMapper();
        final AgentAsyncWorkflowMapper mapper = mock(AgentAsyncWorkflowMapper.class);
        final SupervisorDurableRunProjection projection = mock(SupervisorDurableRunProjection.class);
        final AgentPermissionService permission = mock(AgentPermissionService.class);
        final SessionStreamService stream = mock(SessionStreamService.class);
        final AgentMetricsService metrics = mock(AgentMetricsService.class);
        final SupervisorAsyncWorkflowService service = new SupervisorAsyncWorkflowService(mock(SupervisorWorkflowService.class),
                stream, metrics, mock(SupervisorGovernanceService.class), permission, mapper, json,
                new DistributedAgentProperties(), mock(ThreadPoolTaskExecutor.class));
        final AgentAsyncWorkflowEntity waiting;

        Fixture() throws Exception {
            waiting = newWaitingRow();
            when(mapper.selectOne(any())).thenReturn(waiting);
            doAnswer(call -> call.getArgument(0)).when(projection).fenceTerminal(any(), eq(RUN), eq(OWNER), eq(SESSION), any());
            service.setDurableRunProjection(projection);
        }

        AgentAsyncWorkflowEntity newWaitingRow() throws Exception {
            var row = new AgentAsyncWorkflowEntity();
            row.setId(1L);
            row.setAsyncWorkflowId(WORKFLOW);
            row.setUserId(OWNER);
            row.setSessionId(SESSION);
            row.setTaskId(RUN);
            row.setTraceId("trace");
            row.setStatus(WAITING);
            row.setCancelRequested(0);
            row.setAttemptCount(1);
            row.setResultJson(json.writeValueAsString(result(WAITING)));
            return row;
        }

        DurableCurrent project(String status, boolean terminal) {
            var outcome = new DurableCurrent(10, result(status), terminal);
            when(projection.current(RUN, OWNER, SESSION)).thenReturn(outcome);
            return outcome;
        }
    }
}
