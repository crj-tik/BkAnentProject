package com.bkanent.agent.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.bkanent.agent.config.DistributedAgentProperties;
import com.bkanent.agent.entity.AgentAsyncTaskEntity;
import com.bkanent.agent.graph.official.SupervisorDurableRunProjection;
import com.bkanent.agent.graph.official.SupervisorDurableRunProjection.DurableCurrent;
import com.bkanent.agent.mapper.AgentAsyncTaskMapper;
import com.bkanent.agent.model.distributed.SupervisorAsyncTaskCreateResponse;
import com.bkanent.agent.model.distributed.SupervisorAsyncTaskStatusResponse;
import com.bkanent.agent.model.distributed.SupervisorAsyncTaskView;
import com.bkanent.agent.model.distributed.SupervisorTaskRequest;
import com.bkanent.agent.model.distributed.SupervisorTaskResponse;
import com.bkanent.agent.orchestration.AsyncRunStatus;
import com.bkanent.agent.registry.AgentRegistry;
import com.bkanent.agent.registry.RegisteredAgentDescriptor;
import com.bkanent.agent.stream.SessionStreamService;
import com.bkanent.common.agent.A2aAsyncTaskStatusResponse;
import com.bkanent.common.agent.SessionStreamEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.util.StringUtils;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;

@Service
public class SupervisorAsyncTaskService {
    private com.bkanent.agent.workflow.AgentHrScopeAdmission hrAdmission;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindHrScopeAdmission(com.bkanent.agent.workflow.AgentHrScopeAdmission scope){hrAdmission=scope;}
    private static final Logger LOGGER = LoggerFactory.getLogger(SupervisorAsyncTaskService.class);
    private static final String LOCAL_WORKFLOW = "LOCAL_WORKFLOW";
    private static final String WAITING_USER_APPROVAL = "WAITING_USER_APPROVAL";

    private SupervisorDurableRunProjection durableRunProjection;
    @org.springframework.beans.factory.annotation.Autowired
    public void setDurableRunProjection(SupervisorDurableRunProjection projection) { durableRunProjection = projection; }
    private com.bkanent.agent.orchestration.SupervisorToolLoopRunner toolLoopRunner;
    @org.springframework.beans.factory.annotation.Autowired
    public void setToolLoopRunner(com.bkanent.agent.orchestration.SupervisorToolLoopRunner runner) { this.toolLoopRunner = runner; }
    private com.bkanent.agent.security.AgentRagCredentialLeaseStore ragCredentials;
    @org.springframework.beans.factory.annotation.Autowired
    public void setRagCredentials(com.bkanent.agent.security.AgentRagCredentialLeaseStore credentials) { ragCredentials = credentials; }
    private final AgentRegistry agentRegistry;
    private final A2aExecutionService a2aExecutionService;
    private final SupervisorTaskService supervisorTaskService;
    private final SessionStreamService sessionStreamService;
    private final AgentMetricsService agentMetricsService;
    private final SupervisorGovernanceService supervisorGovernanceService;
    private final AgentPermissionService agentPermissionService;
    private final AgentAsyncTaskMapper agentAsyncTaskMapper;
    private final ObjectMapper objectMapper;
    private final DistributedAgentProperties distributedAgentProperties;
    private final ThreadPoolTaskExecutor executor;

    public SupervisorAsyncTaskService(AgentRegistry agentRegistry,
                                      A2aExecutionService a2aExecutionService,
                                      SupervisorTaskService supervisorTaskService,
                                      SessionStreamService sessionStreamService,
                                      AgentMetricsService agentMetricsService,
                                      SupervisorGovernanceService supervisorGovernanceService,
                                      AgentPermissionService agentPermissionService,
                                      AgentAsyncTaskMapper agentAsyncTaskMapper,
                                      ObjectMapper objectMapper,
                                      DistributedAgentProperties distributedAgentProperties,
                                      ThreadPoolTaskExecutor supervisorAsyncExecutor) {
        this.agentRegistry = agentRegistry;
        this.a2aExecutionService = a2aExecutionService;
        this.supervisorTaskService = supervisorTaskService;
        this.sessionStreamService = sessionStreamService;
        this.agentMetricsService = agentMetricsService;
        this.supervisorGovernanceService = supervisorGovernanceService;
        this.agentPermissionService = agentPermissionService;
        this.agentAsyncTaskMapper = agentAsyncTaskMapper;
        this.objectMapper = objectMapper;
        this.distributedAgentProperties = distributedAgentProperties;
        this.executor = supervisorAsyncExecutor;
    }

    @PostConstruct
    public void reconcilePendingLocalTasks() {
        // 关闭异步执行时，启动不得复位任务；只读回退不需要数据库写权限。
        if (!distributedAgentProperties.getAsyncRuntime().isEnabled()) {
            return;
        }
        long now = System.currentTimeMillis();
        agentAsyncTaskMapper.update(
                null,
                new LambdaUpdateWrapper<AgentAsyncTaskEntity>()
                        .ne(AgentAsyncTaskEntity::getMode, "CHILD_AGENT")
                        .eq(AgentAsyncTaskEntity::getStatus, "RUNNING")
                        .and(wrapper -> wrapper.isNull(AgentAsyncTaskEntity::getLeaseUntilMs)
                                .or().le(AgentAsyncTaskEntity::getLeaseUntilMs, now))
                        .set(AgentAsyncTaskEntity::getStatus, "ACCEPTED")
                        .set(AgentAsyncTaskEntity::getErrorMessage, "RECOVERED_AFTER_WORKER_RESTART")
                        .set(AgentAsyncTaskEntity::getLeaseOwner, null)
                        .set(AgentAsyncTaskEntity::getLeaseUntilMs, null)
                        .set(AgentAsyncTaskEntity::getNextAttemptAtMs, now)
                        .set(AgentAsyncTaskEntity::getFinishedAtMs, null)
        );
    }

    public SupervisorAsyncTaskCreateResponse submitTask(SupervisorTaskRequest request) {
        String message = request.userMessage() == null ? "" : request.userMessage().trim();
        if (message.isBlank()) {
            throw new IllegalArgumentException("userMessage must not be blank");
        }

        String sessionId = StringUtils.hasText(request.sessionId()) ? request.sessionId() : UUID.randomUUID().toString();
        String taskId = StringUtils.hasText(request.requestId()) ? request.requestId() : UUID.randomUUID().toString();
        String traceId = StringUtils.hasText(request.traceId()) ? request.traceId() : taskId;
        SupervisorTaskRequest normalizedRequest = new SupervisorTaskRequest(
                sessionId,
                request.userId(),
                taskId,
                traceId,
                request.userMessage(),
                com.bkanent.agent.security.AgentRagContextPolicy.normalize(request.context()),
                request.channel(),
                request.stream(), request.skill(), request.continueRunId(), request.allowMcp(), request.matterIntent()
        );
        // Async submission is a persistence/dispatch concern. Planning,
        // approval and Agent selection must happen once inside the official
        // Supervisor Graph when the worker claims this task. Keeping a
        // child-agent fast path here would plan twice and could bypass the
        // graph approval interrupt.
        return submitLocal(normalizedRequest, sessionId, taskId, traceId,
                "supervisor-agent", LOCAL_WORKFLOW);
    }

    public SupervisorAsyncTaskStatusResponse queryStatus(String asyncTaskId, String userId) {
        AgentAsyncTaskEntity entity = findEntity(asyncTaskId);
        if (entity == null) {
            return null;
        }
        assertCanRead(entity, userId, "async task query");
        if ("CHILD_AGENT".equals(entity.getMode())) {
            RegisteredAgentDescriptor descriptor = agentRegistry.getByAgentId(entity.getSelectedAgentId()).orElse(null);
            if (descriptor == null) {
                entity.setStatus("FAILED");
                entity.setErrorMessage("registered agent not found");
                entity.setFinishedAtMs(System.currentTimeMillis());
                agentAsyncTaskMapper.updateById(entity);
                publish(entity.getSessionId(), entity.getTaskId(), entity.getSelectedAgentId(), "supervisor.async.failed", Map.of(
                        "asyncTaskId", asyncTaskId,
                        "mode", entity.getMode(),
                        "errorMessage", entity.getErrorMessage(),
                        "userId", entity.getUserId() == null ? "" : entity.getUserId(),
                        "stage", "async_task",
                        "durationMs", elapsed(entity)
                ), entity.getTraceId());
                agentMetricsService.recordAsyncTask(entity.getMode(), "FAILED", elapsed(entity));
                return toStatusResponse(entity);
            }
            A2aAsyncTaskStatusResponse childStatus = a2aExecutionService.queryChildAsyncTaskStatus(
                    descriptor, entity.getChildAsyncTaskId());
            String previousStatus = entity.getStatus();
            entity.setStatus(childStatus.status());
            entity.setErrorMessage(childStatus.errorMessage());
            if (childStatus.result() != null) {
                entity.setResultJson(writeJson(mapResponse(childStatus.result(), entity.getSelectedAgentId())));
            }
            if (isTerminal(entity.getStatus())) {
                entity.setFinishedAtMs(System.currentTimeMillis());
            }
            agentAsyncTaskMapper.updateById(entity);
            if (!Objects.equals(previousStatus, entity.getStatus())) {
                publish(entity.getSessionId(), entity.getTaskId(), entity.getSelectedAgentId(), "supervisor.async.status", Map.of(
                        "asyncTaskId", asyncTaskId,
                        "childAsyncTaskId", entity.getChildAsyncTaskId(),
                        "mode", entity.getMode(),
                        "status", entity.getStatus(),
                        "userId", entity.getUserId() == null ? "" : entity.getUserId(),
                        "stage", "async_task",
                        "durationMs", elapsed(entity)
                ), entity.getTraceId());
                if (isTerminal(entity.getStatus())) {
                    agentMetricsService.recordAsyncTask(entity.getMode(), entity.getStatus(), elapsed(entity));
                }
            }
        }
        if (usesDurableProjection(entity)) {
            return queryLocalWorkflowStatus(entity, userId);
        }
        return toStatusResponse(entity);
    }

    public SupervisorAsyncTaskView queryView(String asyncTaskId, String userId) {
        AgentAsyncTaskEntity entity = findEntity(asyncTaskId);
        if (entity == null) {
            return null;
        }
        assertCanRead(entity, userId, "async task view");
        var response = toStatusResponse(entity);
        return new SupervisorAsyncTaskView(
                entity.getSessionId(),
                entity.getTaskId(),
                entity.getAsyncTaskId(),
                response.status(),
                response.errorMessage(),
                entity.getTraceId(),
                entity.getSelectedAgentId(),
                entity.getMode()
        );
    }

    private SupervisorAsyncTaskCreateResponse submitLocal(SupervisorTaskRequest request,
                                                          String sessionId,
                                                          String taskId,
                                                          String traceId,
                                                          String selectedAgentId,
                                                          String mode) {
        String asyncTaskId = UUID.randomUUID().toString();
        AgentAsyncTaskEntity entity = new AgentAsyncTaskEntity();
        entity.setAsyncTaskId(asyncTaskId);
        entity.setSessionId(sessionId);
        entity.setTaskId(StringUtils.hasText(request.continueRunId()) ? request.continueRunId() : taskId);
        entity.setTraceId(traceId);
        entity.setUserId(request.userId());
        entity.setSelectedAgentId(selectedAgentId);
        entity.setMode(mode);
        entity.setStatus("ACCEPTED");
        entity.setOriginalRequestJson(writeJson(request));
        entity.setAttemptCount(0);
        entity.setNextAttemptAtMs(System.currentTimeMillis());
        java.util.function.Supplier<Integer> insert=()->{
            if(ragCredentials!=null)ragCredentials.capture(entity.getTaskId(),entity.getUserId());
            return agentAsyncTaskMapper.insert(entity);
        };
        if(hrAdmission==null)insert.get();
        else hrAdmission.create(com.bkanent.agent.workflow.AgentHrScopeAdmission.Kind.ASYNC_TASK,asyncTaskId,entity.getUserId(),insert);
        publish(sessionId, taskId, selectedAgentId, "supervisor.async.accepted", withGovernanceMetadata(Map.of(
                "asyncTaskId", asyncTaskId,
                "mode", mode,
                "status", entity.getStatus(),
                "userId", request.userId() == null ? "" : request.userId(),
                "stage", "async_task",
                "durationMs", 0L
        ), request.context()), traceId);
        return toCreateResponse(entity);
    }

    public void dispatchPendingLocalTasks(int batchSize) {
        reclaimExpiredTaskLeases();
        List<AgentAsyncTaskEntity> pending = agentAsyncTaskMapper.selectList(
                new LambdaQueryWrapper<AgentAsyncTaskEntity>()
                        .ne(AgentAsyncTaskEntity::getMode, "CHILD_AGENT")
                        .eq(AgentAsyncTaskEntity::getStatus, "ACCEPTED")
                        .and(wrapper -> wrapper.isNull(AgentAsyncTaskEntity::getNextAttemptAtMs)
                                .or().le(AgentAsyncTaskEntity::getNextAttemptAtMs, System.currentTimeMillis()))
                        .orderByAsc(AgentAsyncTaskEntity::getCreatedAt)
                        .last("limit " + Math.max(1, batchSize))
        );
        for (AgentAsyncTaskEntity pendingEntity : pending) {
            String leaseOwner = distributedAgentProperties.getAsyncRuntime().createLeaseOwner();
            if (!claimTask(pendingEntity.getId(), leaseOwner)) {
                continue;
            }
            AsyncRuntimeLeaseHeartbeat.LeaseHeartbeat heartbeat = startLeaseHeartbeat(pendingEntity, leaseOwner);
            try {
                executor.execute(() -> {
                    try (heartbeat) {
                        runClaimedLocal(pendingEntity.getAsyncTaskId(), leaseOwner);
                    }
                });
            } catch (RejectedExecutionException exception) {
                heartbeat.close();
                releaseClaim(pendingEntity.getId(), leaseOwner);
            }
        }
    }

    private void runClaimedLocal(String asyncTaskId, String leaseOwner) {
        AgentAsyncTaskEntity entity = findEntity(asyncTaskId);
        if (entity == null || !"RUNNING".equalsIgnoreCase(entity.getStatus())
                || !leaseOwner.equals(entity.getLeaseOwner())) {
            return;
        }
        processClaimedLocal(entity, leaseOwner);
    }

    private void processClaimedLocal(AgentAsyncTaskEntity entity, String leaseOwner) {
        publish(entity.getSessionId(), entity.getTaskId(), entity.getSelectedAgentId(), "supervisor.async.status", Map.of(
                "asyncTaskId", entity.getAsyncTaskId(),
                "mode", entity.getMode(),
                "status", entity.getStatus(),
                "userId", entity.getUserId() == null ? "" : entity.getUserId(),
                "stage", "async_task",
                "durationMs", elapsed(entity)
        ), entity.getTraceId());
        try {
            SupervisorTaskResponse result;
            try (var authorization = ragCredentials == null ? (AutoCloseable) () -> { }
                    : ragCredentials.openLease(entity.getTaskId(), entity.getUserId())) {
                if (ragCredentials != null) ragCredentials.credentials(entity.getUserId());
                SupervisorTaskRequest request = readRequest(entity.getOriginalRequestJson());
                result = supervisorTaskService.submitTask(request);
            }
            entity.setResultJson(writeJson(result));
            entity.setStatus(result.status());
            boolean terminal = AsyncRunStatus.terminal(result.status());
            entity.setFinishedAtMs(terminal ? System.currentTimeMillis() : null);
            entity.setErrorMessage(null);
            entity.setLeaseOwner(null);
            entity.setLeaseUntilMs(null);
            if (!completeTask(entity, leaseOwner)) {
                return;
            }
            publish(entity.getSessionId(), entity.getTaskId(), entity.getSelectedAgentId(), "supervisor.async"
                    + AsyncRunStatus.resultEventSuffix(entity.getStatus()), Map.of(
                    "asyncTaskId", entity.getAsyncTaskId(),
                    "mode", entity.getMode(),
                    "status", entity.getStatus(),
                    "userId", entity.getUserId() == null ? "" : entity.getUserId(),
                    "stage", "async_task",
                    "durationMs", elapsed(entity)
            ), entity.getTraceId());
            if (terminal) {
                agentMetricsService.recordAsyncTask(entity.getMode(), entity.getStatus(), elapsed(entity));
            }
        } catch (Exception exception) {
            if (!retryOrFail(entity, exception, leaseOwner)) {
                return;
            }
            boolean retry = "ACCEPTED".equalsIgnoreCase(entity.getStatus());
            String eventType = retry ? "supervisor.async.retry_scheduled" : "supervisor.async.failed";
            publish(entity.getSessionId(), entity.getTaskId(), entity.getSelectedAgentId(), eventType, Map.of(
                    "asyncTaskId", entity.getAsyncTaskId(),
                    "mode", entity.getMode(),
                    "status", entity.getStatus(),
                    "errorMessage", entity.getErrorMessage(),
                    "userId", entity.getUserId() == null ? "" : entity.getUserId(),
                    "stage", "async_task",
                    "durationMs", elapsed(entity)
            ), entity.getTraceId());
            if (!retry) {
                agentMetricsService.recordAsyncTask(entity.getMode(), "FAILED", elapsed(entity));
            }
        }
    }

    private boolean completeTask(AgentAsyncTaskEntity entity, String leaseOwner) {
        return agentAsyncTaskMapper.update(
                null,
                new LambdaUpdateWrapper<AgentAsyncTaskEntity>()
                        .eq(AgentAsyncTaskEntity::getId, entity.getId())
                        .eq(AgentAsyncTaskEntity::getStatus, "RUNNING")
                        .eq(AgentAsyncTaskEntity::getLeaseOwner, leaseOwner)
                        .set(AgentAsyncTaskEntity::getStatus, entity.getStatus())
                        .set(AgentAsyncTaskEntity::getResultJson, entity.getResultJson())
                        .set(AgentAsyncTaskEntity::getErrorMessage, null)
                        .set(AgentAsyncTaskEntity::getFinishedAtMs, entity.getFinishedAtMs())
                        .set(AgentAsyncTaskEntity::getLeaseUntilMs, null)
        ) > 0;
    }

    private boolean retryOrFail(AgentAsyncTaskEntity entity, Exception exception, String leaseOwner) {
        DistributedAgentProperties.AsyncRuntimeProperties properties = distributedAgentProperties.getAsyncRuntime();
        int attempts = entity.getAttemptCount() == null ? 1 : entity.getAttemptCount();
        boolean retry = AsyncRuntimePolicy.shouldRetry(attempts, properties.getMaxAttempts(), exception);
        long now = System.currentTimeMillis();
        entity.setStatus(retry ? "ACCEPTED" : "FAILED");
        entity.setErrorMessage(AsyncRuntimePolicy.failureCode(exception));
        entity.setFinishedAtMs(retry ? null : now);
        entity.setLeaseOwner(null);
        entity.setLeaseUntilMs(null);
        entity.setNextAttemptAtMs(retry ? now + Math.max(0L, properties.getRetryDelaySeconds()) * 1000L : null);
        LambdaUpdateWrapper<AgentAsyncTaskEntity> update = new LambdaUpdateWrapper<AgentAsyncTaskEntity>()
                .eq(AgentAsyncTaskEntity::getId, entity.getId())
                .eq(AgentAsyncTaskEntity::getStatus, "RUNNING")
                .eq(AgentAsyncTaskEntity::getLeaseOwner, leaseOwner)
                .set(AgentAsyncTaskEntity::getStatus, entity.getStatus())
                .set(AgentAsyncTaskEntity::getErrorMessage, entity.getErrorMessage())
                .set(AgentAsyncTaskEntity::getFinishedAtMs, entity.getFinishedAtMs())
                .set(AgentAsyncTaskEntity::getLeaseOwner, null)
                .set(AgentAsyncTaskEntity::getLeaseUntilMs, null)
                .set(AgentAsyncTaskEntity::getNextAttemptAtMs, entity.getNextAttemptAtMs());
        return agentAsyncTaskMapper.update(null, update) > 0;
    }

    private long elapsed(AgentAsyncTaskEntity entity) {
        return entity.getStartedAtMs() == null ? 0L : Math.max(0L, System.currentTimeMillis() - entity.getStartedAtMs());
    }

    private SupervisorTaskResponse mapResponse(com.bkanent.common.agent.AgentTaskInvokeResponse response, String selectedAgentId) {
        return new SupervisorTaskResponse(
                response.sessionId(),
                response.taskId(),
                response.status(),
                response.summary(),
                response.artifactIds(),
                response.traceId(),
                selectedAgentId,
                Map.of()
        );
    }

    private void publish(String sessionId,
                         String taskId,
                         String agentId,
                         String eventType,
                         Map<String, Object> metadata,
                         String traceId) {
        sessionStreamService.publish(new SessionStreamEvent(
                sessionId,
                taskId,
                agentId,
                eventType,
                eventType,
                metadata,
                traceId,
                System.currentTimeMillis()
        ));
    }

    private Map<String, Object> withGovernanceMetadata(Map<String, Object> metadata, Map<String, Object> context) {
        LinkedHashMap<String, Object> merged = new LinkedHashMap<>(metadata);
        merged.putAll(supervisorGovernanceService.extractGovernanceMetadata(context));
        return Map.copyOf(merged);
    }

    private AgentAsyncTaskEntity findEntity(String asyncTaskId) {
        return agentAsyncTaskMapper.selectOne(
                new LambdaQueryWrapper<AgentAsyncTaskEntity>()
                        .eq(AgentAsyncTaskEntity::getAsyncTaskId, asyncTaskId)
                        .last("limit 1")
        );
    }

    private boolean claimTask(Long id, String leaseOwner) {
        long now = System.currentTimeMillis();
        DistributedAgentProperties.AsyncRuntimeProperties properties = distributedAgentProperties.getAsyncRuntime();
        return agentAsyncTaskMapper.update(
                null,
                new LambdaUpdateWrapper<AgentAsyncTaskEntity>()
                        .eq(AgentAsyncTaskEntity::getId, id)
                        .eq(AgentAsyncTaskEntity::getStatus, "ACCEPTED")
                        .and(wrapper -> wrapper.isNull(AgentAsyncTaskEntity::getNextAttemptAtMs)
                                .or().le(AgentAsyncTaskEntity::getNextAttemptAtMs, now))
                        .set(AgentAsyncTaskEntity::getStatus, "RUNNING")
                        .set(AgentAsyncTaskEntity::getStartedAtMs, now)
                        .set(AgentAsyncTaskEntity::getLeaseOwner, leaseOwner)
                        .set(AgentAsyncTaskEntity::getLeaseUntilMs,
                                now + Math.max(1L, properties.getLeaseTimeoutSeconds()) * 1000L)
                        .setSql("attempt_count = COALESCE(attempt_count, 0) + 1")
        ) > 0;
    }

    private void reclaimExpiredTaskLeases() {
        long now = System.currentTimeMillis();
        agentAsyncTaskMapper.update(
                null,
                new LambdaUpdateWrapper<AgentAsyncTaskEntity>()
                        .ne(AgentAsyncTaskEntity::getMode, "CHILD_AGENT")
                        .eq(AgentAsyncTaskEntity::getStatus, "RUNNING")
                        .and(wrapper -> wrapper.isNull(AgentAsyncTaskEntity::getLeaseUntilMs)
                                .or().le(AgentAsyncTaskEntity::getLeaseUntilMs, now))
                        .set(AgentAsyncTaskEntity::getStatus, "ACCEPTED")
                        .set(AgentAsyncTaskEntity::getErrorMessage, "RECOVERED_AFTER_WORKER_LEASE_EXPIRED")
                        .set(AgentAsyncTaskEntity::getLeaseOwner, null)
                        .set(AgentAsyncTaskEntity::getLeaseUntilMs, null)
                        .set(AgentAsyncTaskEntity::getNextAttemptAtMs, now)
                        .set(AgentAsyncTaskEntity::getFinishedAtMs, null)
        );
    }

    private void releaseClaim(Long id, String leaseOwner) {
        DistributedAgentProperties.AsyncRuntimeProperties properties = distributedAgentProperties.getAsyncRuntime();
        agentAsyncTaskMapper.update(
                null,
                new LambdaUpdateWrapper<AgentAsyncTaskEntity>()
                        .eq(AgentAsyncTaskEntity::getId, id)
                        .eq(AgentAsyncTaskEntity::getStatus, "RUNNING")
                        .eq(AgentAsyncTaskEntity::getLeaseOwner, leaseOwner)
                        .set(AgentAsyncTaskEntity::getStatus, "ACCEPTED")
                        .set(AgentAsyncTaskEntity::getLeaseOwner, null)
                        .set(AgentAsyncTaskEntity::getLeaseUntilMs, null)
                        .set(AgentAsyncTaskEntity::getNextAttemptAtMs, System.currentTimeMillis())
                        .setSql("attempt_count = GREATEST(COALESCE(attempt_count, 0) - 1, 0)")
        );
    }

    private AsyncRuntimeLeaseHeartbeat.LeaseHeartbeat startLeaseHeartbeat(AgentAsyncTaskEntity entity,
                                                                          String leaseOwner) {
        DistributedAgentProperties.AsyncRuntimeProperties properties = distributedAgentProperties.getAsyncRuntime();
        long leaseTimeoutSeconds = properties.getLeaseTimeoutSeconds();
        return AsyncRuntimeLeaseHeartbeat.start("task", entity.getAsyncTaskId(), leaseTimeoutSeconds, () -> {
            long now = System.currentTimeMillis();
            return agentAsyncTaskMapper.update(
                    null,
                    new LambdaUpdateWrapper<AgentAsyncTaskEntity>()
                            .eq(AgentAsyncTaskEntity::getId, entity.getId())
                            .eq(AgentAsyncTaskEntity::getStatus, "RUNNING")
                            .eq(AgentAsyncTaskEntity::getLeaseOwner, leaseOwner)
                            .set(AgentAsyncTaskEntity::getLeaseUntilMs,
                                    now + Math.max(1L, leaseTimeoutSeconds) * 1000L)
            ) > 0;
        });
    }

    private SupervisorAsyncTaskCreateResponse toCreateResponse(AgentAsyncTaskEntity entity) {
        return new SupervisorAsyncTaskCreateResponse(
                entity.getSessionId(),
                entity.getTaskId(),
                entity.getAsyncTaskId(),
                entity.getStatus(),
                entity.getTraceId(),
                entity.getSelectedAgentId(),
                entity.getMode()
        );
    }

    private void assertCanRead(AgentAsyncTaskEntity entity, String userId, String action) {
        agentPermissionService.assertCanManageAsyncResource(userId, entity.getUserId(), entity.getSessionId(),
                entity.getTaskId(), entity.getTraceId(), action);
    }

    private boolean usesDurableProjection(AgentAsyncTaskEntity entity) {
        return durableRunProjection != null && LOCAL_WORKFLOW.equals(entity.getMode());
    }

    private DurableCurrent currentProjection(AgentAsyncTaskEntity entity) {
        return durableRunProjection.current(entity.getTaskId(), entity.getUserId(), entity.getSessionId());
    }

    private SupervisorAsyncTaskStatusResponse queryLocalWorkflowStatus(AgentAsyncTaskEntity entity, String userId) {
        DurableCurrent projection = currentProjection(entity);
        if (!WAITING_USER_APPROVAL.equals(entity.getStatus()) || entity.getLeaseUntilMs() != null
                || projection == null || !projection.terminal()) {
            return toProjectedStatus(entity, projection);
        }

        SupervisorTaskResponse result = projection.response();
        long finishedAtMs = System.currentTimeMillis();
        // A worker may leave its former lease owner on a suspended row. Null expiry
        // and the expected suspended status fence the outer claim; the graph fence
        // rejects an advanced checkpoint or a run still being processed.
        var update = new LambdaUpdateWrapper<AgentAsyncTaskEntity>()
                .eq(AgentAsyncTaskEntity::getId, entity.getId())
                .eq(AgentAsyncTaskEntity::getAsyncTaskId, entity.getAsyncTaskId())
                .eq(AgentAsyncTaskEntity::getMode, LOCAL_WORKFLOW)
                .eq(AgentAsyncTaskEntity::getTaskId, entity.getTaskId())
                .eq(AgentAsyncTaskEntity::getSessionId, entity.getSessionId())
                .eq(AgentAsyncTaskEntity::getUserId, entity.getUserId())
                .eq(AgentAsyncTaskEntity::getStatus, WAITING_USER_APPROVAL)
                .isNull(AgentAsyncTaskEntity::getLeaseUntilMs)
                .set(AgentAsyncTaskEntity::getStatus, result.status())
                .set(AgentAsyncTaskEntity::getResultJson, writeJson(result))
                .set(AgentAsyncTaskEntity::getErrorMessage, null)
                .set(AgentAsyncTaskEntity::getFinishedAtMs, finishedAtMs)
                .set(AgentAsyncTaskEntity::getLeaseOwner, null)
                .set(AgentAsyncTaskEntity::getNextAttemptAtMs, null);
        if (agentAsyncTaskMapper.update(null, durableRunProjection.fenceTerminal(update, entity.getTaskId(),
                entity.getUserId(), entity.getSessionId(), projection)) != 1) {
            AgentAsyncTaskEntity persisted = findEntity(entity.getAsyncTaskId());
            if (persisted == null) {
                return null;
            }
            assertCanRead(persisted, userId, "async task query");
            return toStatusResponse(persisted);
        }

        long durationMs = elapsed(entity);
        try {
            publish(entity.getSessionId(), entity.getTaskId(), entity.getSelectedAgentId(),
                    "supervisor.async" + AsyncRunStatus.resultEventSuffix(result.status()), Map.of(
                            "asyncTaskId", entity.getAsyncTaskId(),
                            "mode", entity.getMode(),
                            "status", result.status(),
                            "userId", entity.getUserId(),
                            "stage", "async_task",
                            "durationMs", durationMs
                    ), entity.getTraceId());
        } catch (RuntimeException eventFailure) {
            LOGGER.warn("Could not publish reconciled async task outcome for {}", entity.getAsyncTaskId(), eventFailure);
        }
        try {
            agentMetricsService.recordAsyncTask(entity.getMode(), result.status(), durationMs);
        } catch (RuntimeException metricsFailure) {
            LOGGER.warn("Could not record reconciled async task metrics for {}", entity.getAsyncTaskId(), metricsFailure);
        }
        return statusResponse(entity, result.status(), result, null);
    }

    private SupervisorAsyncTaskStatusResponse toProjectedStatus(AgentAsyncTaskEntity entity, DurableCurrent projection) {
        String status = entity.getStatus();
        SupervisorTaskResponse result;
        if (projection == null) {
            result = readResponse(entity.getResultJson(), entity.getTaskId());
            if (result != null && (!Objects.equals(entity.getSessionId(), result.sessionId())
                    || !Objects.equals(status, result.status())
                    || (result.governanceMetadata() != null && result.governanceMetadata().containsKey("runnerVersion")))) {
                // A graph-backed payload needs the current checkpoint's source authorization.
                result = null;
            }
        } else {
            result = projection.response();
            if (result != null && !Objects.equals(status, result.status())) {
                if (!AsyncRunStatus.terminal(status)
                        && (!WAITING_USER_APPROVAL.equals(status) || AsyncRunStatus.suspended(result.status()))) {
                    status = result.status();
                } else {
                    // Approval completion requires the fenced write; an existing
                    // terminal outer state must not regress on a status read.
                    result = null;
                }
            }
        }
        String errorMessage = entity.getErrorMessage();
        if (result == null && (projection != null || StringUtils.hasText(entity.getResultJson()))
                && !StringUtils.hasText(errorMessage)) {
            errorMessage = "ASYNC_RESULT_UNAVAILABLE";
        }
        return statusResponse(entity, status, result, errorMessage);
    }

    private SupervisorAsyncTaskStatusResponse toStatusResponse(AgentAsyncTaskEntity entity) {
        if (usesDurableProjection(entity)) {
            return toProjectedStatus(entity, currentProjection(entity));
        }
        SupervisorTaskResponse result = null;
        String errorMessage = entity.getErrorMessage();
        if (toolLoopRunner != null && toolLoopRunner.hasRun(entity.getTaskId())) {
            try {
                var current = toolLoopRunner.current(entity.getTaskId(), entity.getUserId());
                if (current != null) {
                    entity.setStatus(current.status());
                    entity.setResultJson(writeJson(current));
                    result = current;
                }
            } catch (com.bkanent.common.memory.MemoryException resultNoLongerAuthorized) {
                // Keep task status queryable, but never fall back to a stored result after a
                // current Memory source check has denied that output.
                errorMessage = "ASYNC_RESULT_UNAVAILABLE";
            }
        } else {
            result = readResponse(entity.getResultJson(), entity.getTaskId());
        }
        if (result == null && StringUtils.hasText(entity.getResultJson()) && !StringUtils.hasText(errorMessage)) {
            errorMessage = "ASYNC_RESULT_UNAVAILABLE";
        }
        return statusResponse(entity, entity.getStatus(), result, errorMessage);
    }

    private SupervisorAsyncTaskStatusResponse statusResponse(AgentAsyncTaskEntity entity, String status,
                                                             SupervisorTaskResponse result, String errorMessage) {
        return new SupervisorAsyncTaskStatusResponse(
                entity.getSessionId(),
                entity.getTaskId(),
                entity.getAsyncTaskId(),
                status,
                result,
                errorMessage,
                entity.getTraceId(),
                entity.getSelectedAgentId(),
                entity.getMode()
        );
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception exception) {
            throw new IllegalStateException("Failed to serialize async task payload", exception);
        }
    }

    private SupervisorTaskResponse readResponse(String json, String taskId) {
        if (!StringUtils.hasText(json)) {
            return null;
        }
        try {
            SupervisorTaskResponse response = objectMapper.readValue(json, SupervisorTaskResponse.class);
            if (response == null || !StringUtils.hasText(response.taskId()) || !StringUtils.hasText(response.status())) {
                return null;
            }
            if (!Objects.equals(taskId, response.taskId())) {
                return null;
            }
            return response;
        } catch (Exception exception) {
            // A damaged legacy/result row must not make the owner lose access to task status.
            // Never return the untrusted raw JSON as a fallback.
            return null;
        }
    }

    private SupervisorTaskRequest readRequest(String json) {
        try {
            return objectMapper.readValue(json, SupervisorTaskRequest.class);
        } catch (Exception exception) {
            throw new IllegalStateException("Failed to deserialize async task request", exception);
        }
    }

    private boolean isTerminal(String status) {
        return AsyncRunStatus.terminal(status);
    }
}
