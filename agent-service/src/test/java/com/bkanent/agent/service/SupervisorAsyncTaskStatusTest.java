package com.bkanent.agent.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.bkanent.agent.config.DistributedAgentProperties;
import com.bkanent.agent.entity.AgentAsyncTaskEntity;
import com.bkanent.agent.mapper.AgentAsyncTaskMapper;
import com.bkanent.agent.model.distributed.SupervisorTaskResponse;
import com.bkanent.agent.orchestration.SupervisorToolLoopRunner;
import com.bkanent.agent.registry.AgentRegistry;
import com.bkanent.agent.stream.SessionStreamService;
import com.bkanent.common.memory.MemoryErrorCode;
import com.bkanent.common.memory.MemoryException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class SupervisorAsyncTaskStatusTest {
    private static final String TASK_ID = "task-1";
    private final AgentAsyncTaskMapper mapper = mock(AgentAsyncTaskMapper.class);
    private final AgentPermissionService permissions = mock(AgentPermissionService.class);

    @BeforeAll
    static void initializeMybatisMetadata() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "async-status-test"),
                AgentAsyncTaskEntity.class);
    }

    @Test
    void ownerCanReadCompletedStatusAndValidPersistedResult() throws Exception {
        var entity = completedEntity();
        var result = new SupervisorTaskResponse("session-1", TASK_ID, "COMPLETED", "done", List.of(),
                "trace-1", "supervisor-agent", Map.of());
        entity.setResultJson(new ObjectMapper().writeValueAsString(result));
        var service = service(entity);
        var response = service.queryStatus("async-1", "42");
        var view = service.queryView("async-1", "42");

        assertThat(response.status()).isEqualTo("COMPLETED");
        assertThat(response.result()).isEqualTo(result);
        assertThat(response.errorMessage()).isNull();
        assertThat(view.status()).isEqualTo(response.status());
        assertThat(view.errorMessage()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"{broken", "{\"taskId\":\"other-run\",\"status\":\"COMPLETED\"}"})
    void invalidPersistedResultSignalsUnavailabilityInStatusAndView(String resultJson) {
        var entity = completedEntity();
        entity.setResultJson(resultJson);
        var service = service(entity);

        var response = service.queryStatus("async-1", "42");
        var view = service.queryView("async-1", "42");

        assertThat(response.status()).isEqualTo("COMPLETED");
        assertThat(response.result()).isNull();
        assertThat(response.errorMessage()).isEqualTo("ASYNC_RESULT_UNAVAILABLE");
        assertThat(view.status()).isEqualTo(response.status());
        assertThat(view.errorMessage()).isEqualTo(response.errorMessage());
        verify(mapper, times(2)).selectOne(any(LambdaQueryWrapper.class));
        verifyNoMoreInteractions(mapper);
    }

    @Test
    void currentMemorySourceDenialKeepsStatusVisibleAndSuppressesStoredResult() throws Exception {
        var entity = completedEntity();
        entity.setErrorMessage("stale row error");
        entity.setResultJson(new ObjectMapper().writeValueAsString(new SupervisorTaskResponse(
                "session-1", TASK_ID, "COMPLETED", "private result", List.of(), "trace-1", "supervisor-agent", Map.of())));
        var runner = mock(SupervisorToolLoopRunner.class);
        when(runner.hasRun(TASK_ID)).thenReturn(true);
        when(runner.current(TASK_ID, "42")).thenThrow(new MemoryException(MemoryErrorCode.WITHDRAWN));
        var service = service(entity);
        service.setToolLoopRunner(runner);

        var response = service.queryStatus("async-1", "42");
        var view = service.queryView("async-1", "42");

        assertThat(response.status()).isEqualTo("COMPLETED");
        assertThat(response.result()).isNull();
        assertThat(response.errorMessage()).isEqualTo("ASYNC_RESULT_UNAVAILABLE");
        assertThat(view.status()).isEqualTo(response.status());
        assertThat(view.errorMessage()).isEqualTo(response.errorMessage());
        assertThat(entity.getErrorMessage()).isEqualTo("stale row error");
    }

    @Test
    void nonOwnerCannotReadResultForDiagnostics() {
        var service = service(completedEntity());
        var runner = mock(SupervisorToolLoopRunner.class);
        service.setToolLoopRunner(runner);
        doThrow(new IllegalStateException("permission denied for async task view"))
                .when(permissions).assertCanManageAsyncResource("43", "42", "session-1", TASK_ID, "trace-1",
                        "async task view");

        assertThatThrownBy(() -> service.queryView("async-1", "43"))
                .isInstanceOf(IllegalStateException.class).hasMessage("permission denied for async task view");
        verifyNoInteractions(runner);
        verify(mapper).selectOne(any(LambdaQueryWrapper.class));
        verifyNoMoreInteractions(mapper);
    }

    private SupervisorAsyncTaskService service(AgentAsyncTaskEntity entity) {
        when(mapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(entity);
        return new SupervisorAsyncTaskService(mock(AgentRegistry.class), mock(A2aExecutionService.class),
                mock(SupervisorTaskService.class), mock(SessionStreamService.class), mock(AgentMetricsService.class),
                mock(SupervisorGovernanceService.class), permissions, mapper,
                new ObjectMapper(), new DistributedAgentProperties(), mock(ThreadPoolTaskExecutor.class));
    }

    private AgentAsyncTaskEntity completedEntity() {
        var entity = new AgentAsyncTaskEntity();
        entity.setAsyncTaskId("async-1");
        entity.setSessionId("session-1");
        entity.setTaskId(TASK_ID);
        entity.setTraceId("trace-1");
        entity.setUserId("42");
        entity.setSelectedAgentId("supervisor-agent");
        entity.setMode("LOCAL_WORKFLOW");
        entity.setStatus("COMPLETED");
        return entity;
    }
}
