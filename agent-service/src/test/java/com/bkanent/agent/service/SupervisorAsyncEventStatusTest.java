package com.bkanent.agent.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.bkanent.agent.config.DistributedAgentProperties;
import com.bkanent.agent.entity.AgentAsyncTaskEntity;
import com.bkanent.agent.entity.AgentAsyncWorkflowEntity;
import com.bkanent.agent.mapper.AgentAsyncTaskMapper;
import com.bkanent.agent.mapper.AgentAsyncWorkflowMapper;
import com.bkanent.agent.model.distributed.SupervisorTaskRequest;
import com.bkanent.agent.model.distributed.SupervisorTaskResponse;
import com.bkanent.agent.registry.AgentRegistry;
import com.bkanent.agent.stream.SessionStreamService;
import com.bkanent.common.agent.SessionStreamEvent;
import com.bkanent.common.agent.SessionStreamEventTypes;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class SupervisorAsyncEventStatusTest {
    private static final String RUN = "run-1";
    private static final String SESSION = "session-1";
    private static final String ASYNC_ID = "async-1";
    private static final String USER = "42";
    private static final String TRACE = "trace-1";
    private static final Pattern FINISHED_PARAM = Pattern.compile("finished_at_ms=#\\{ew\\.paramNameValuePairs\\.(\\w+)[^}]*}");
    private static final String WORKER = "async-event-status-test";

    @BeforeAll
    static void initializeMybatisMetadata() {
        var config = new MybatisConfiguration();
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(config, "async-event-task"),
                AgentAsyncTaskEntity.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(config, "async-event-workflow"),
                AgentAsyncWorkflowEntity.class);
    }

    @ParameterizedTest
    @CsvSource({
        "WAITING_USER_APPROVAL, status, false",
        "WAITING_USER_INPUT, status, false",
        "FAILED, failed, true",
        "CANCELED, cancelled, true",
        "COMPLETED, completed, true"
    })
    void taskDispatchPersistedOutcomeMatchesSessionEventAndStatusQuery(String status, String suffix, boolean terminal)
            throws Exception {
        var fixture = new Fixture(status, terminal);
        var entity = new AgentAsyncTaskEntity();
        entity.setId(1L);
        entity.setAsyncTaskId(ASYNC_ID);
        entity.setSessionId(SESSION);
        entity.setTaskId(RUN);
        entity.setTraceId(TRACE);
        entity.setUserId(USER);
        entity.setSelectedAgentId("supervisor-agent");
        entity.setMode("LOCAL_WORKFLOW");
        entity.setStatus("RUNNING");
        entity.setOriginalRequestJson(fixture.requestJson);

        var mapper = mock(AgentAsyncTaskMapper.class);
        when(mapper.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of(entity));
        when(mapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(entity);
        when(mapper.update(isNull(), any(LambdaUpdateWrapper.class))).thenAnswer(invocation -> {
            fixture.captureWrite(invocation.getArgument(1), entity::setLeaseOwner);
            return 1;
        });
        var supervisor = mock(SupervisorTaskService.class);
        when(supervisor.submitTask(any())).thenReturn(fixture.result);
        var service = new SupervisorAsyncTaskService(mock(AgentRegistry.class), mock(A2aExecutionService.class),
                supervisor, fixture.stream, fixture.metrics, mock(SupervisorGovernanceService.class),
                mock(AgentPermissionService.class), mapper, fixture.json, fixture.properties, fixture.executor);

        service.dispatchPendingLocalTasks(1);

        assertThat(service.queryStatus(ASYNC_ID, USER).status()).isEqualTo(status);
        assertThat(service.queryStatus(ASYNC_ID, USER).result()).isEqualTo(fixture.result);
        fixture.assertOutcome("supervisor.async", suffix);
    }

    @ParameterizedTest
    @CsvSource({
        "WAITING_USER_APPROVAL, status, false",
        "WAITING_USER_INPUT, status, false",
        "FAILED, failed, true",
        "CANCELLED, cancelled, true",
        "COMPLETED, completed, true"
    })
    void workflowDispatchPersistedOutcomeMatchesSessionEventAndStatusQuery(String status, String suffix, boolean terminal)
            throws Exception {
        var fixture = new Fixture(status, terminal);
        var entity = new AgentAsyncWorkflowEntity();
        entity.setId(2L);
        entity.setAsyncWorkflowId(ASYNC_ID);
        entity.setSessionId(SESSION);
        entity.setTaskId(RUN);
        entity.setTraceId(TRACE);
        entity.setUserId(USER);
        entity.setStatus("RUNNING");
        entity.setCancelRequested(0);
        entity.setOriginalRequestJson(fixture.requestJson);

        var mapper = mock(AgentAsyncWorkflowMapper.class);
        when(mapper.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of(entity));
        when(mapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(entity);
        when(mapper.update(isNull(), any(LambdaUpdateWrapper.class))).thenAnswer(invocation -> {
            fixture.captureWrite(invocation.getArgument(1), entity::setLeaseOwner);
            return 1;
        });
        var supervisor = mock(SupervisorWorkflowService.class);
        when(supervisor.startWorkflow(any())).thenReturn(fixture.result);
        var service = new SupervisorAsyncWorkflowService(supervisor, fixture.stream, fixture.metrics,
                mock(SupervisorGovernanceService.class), mock(AgentPermissionService.class), mapper, fixture.json,
                fixture.properties, fixture.executor);

        service.dispatchPendingWorkflows(1);

        assertThat(service.queryStatus(ASYNC_ID, USER).status()).isEqualTo(status);
        assertThat(service.queryStatus(ASYNC_ID, USER).result()).isEqualTo(fixture.result);
        fixture.assertOutcome("supervisor.workflow_async", suffix);
    }

    private static final class Fixture {
        final ObjectMapper json = new ObjectMapper();
        final DistributedAgentProperties properties = new DistributedAgentProperties();
        final ThreadPoolTaskExecutor executor = mock(ThreadPoolTaskExecutor.class);
        final AgentMetricsService metrics = mock(AgentMetricsService.class);
        final SessionStreamService stream = mock(SessionStreamService.class);
        final AtomicReference<SessionStreamEvent> outcomeEvent = new AtomicReference<>();
        final SupervisorTaskResponse result;
        final String requestJson;
        final boolean terminal;
        Map<String, Object> outcomeParams;
        String outcomeSqlSet;

        Fixture(String status, boolean terminal) throws Exception {
            this.terminal = terminal;
            properties.getAsyncRuntime().setWorkerId(WORKER);
            properties.getAsyncRuntime().setLeaseTimeoutSeconds(600L);
            result = new SupervisorTaskResponse(SESSION, RUN, status, "summary", List.of(), TRACE,
                    "supervisor-agent", Map.of());
            requestJson = json.writeValueAsString(new SupervisorTaskRequest(SESSION, USER, RUN, TRACE,
                    "run the task", Map.of(), "web", false));
            doAnswer(invocation -> {
                invocation.<Runnable>getArgument(0).run();
                return null;
            }).when(executor).execute(any(Runnable.class));
            doAnswer(invocation -> {
                SessionStreamEvent event = invocation.getArgument(0);
                if (!"RUNNING".equals(event.metadata().get("status"))) {
                    assertThat(outcomeParams).as("publish only after the fenced write").isNotNull();
                    assertThat(outcomeEvent.compareAndSet(null, event)).isTrue();
                }
                return null;
            }).when(stream).publish(any(SessionStreamEvent.class));
        }

        void captureWrite(LambdaUpdateWrapper<?> update, java.util.function.Consumer<String> lease) {
            String sql = update.getSqlSet();
            if (sql.contains("result_json=")) {
                outcomeSqlSet = sql;
                outcomeParams = update.getParamNameValuePairs();
            } else if (sql.contains("started_at_ms=")) {
                update.getParamNameValuePairs().values().stream()
                        .filter(String.class::isInstance).map(String.class::cast)
                        .filter(value -> value.startsWith(WORKER + "-")).findFirst().ifPresent(lease);
            }
        }

        void assertOutcome(String prefix, String suffix) {
            assertThat(outcomeParams).containsValue(result.status());
            var finished = FINISHED_PARAM.matcher(outcomeSqlSet);
            assertThat(finished.find()).as("the fenced write sets or clears finished_at_ms").isTrue();
            assertThat(outcomeParams).containsKey(finished.group(1));
            Object finishedAt = outcomeParams.get(finished.group(1));
            if (terminal) {
                assertThat(finishedAt).isInstanceOfSatisfying(Long.class, value -> assertThat(value).isPositive());
            } else {
                assertThat(finishedAt).isNull();
                verifyNoInteractions(metrics);
            }
            var event = outcomeEvent.get();
            assertThat(event).isNotNull();
            assertThat(event.eventType()).isEqualTo(prefix + "." + suffix);
            assertThat(SessionStreamEventTypes.isTerminal(event.eventType())).isEqualTo(terminal);
            assertThat(event.taskId()).isEqualTo(RUN);
            assertThat(event.metadata()).containsEntry("status", result.status());
        }
    }
}
