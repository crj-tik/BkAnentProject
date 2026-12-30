package com.bkanent.agent.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.bkanent.agent.config.DistributedAgentProperties;
import com.bkanent.agent.entity.AgentAsyncWorkflowEntity;
import com.bkanent.agent.graph.official.SupervisorDurableRunProjection;
import com.bkanent.agent.graph.official.SupervisorDurableRunProjection.DurableCurrent;
import com.bkanent.agent.mapper.AgentAsyncWorkflowMapper;
import com.bkanent.agent.model.distributed.SupervisorAsyncWorkflowCreateResponse;
import com.bkanent.agent.model.distributed.SupervisorAsyncWorkflowStatusResponse;
import com.bkanent.agent.model.distributed.SupervisorAsyncWorkflowView;
import com.bkanent.agent.model.distributed.SupervisorTaskRequest;
import com.bkanent.agent.model.distributed.SupervisorTaskResponse;
import com.bkanent.agent.orchestration.AsyncRunStatus;
import com.bkanent.agent.stream.SessionStreamService;
import com.bkanent.common.agent.SessionStreamEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;

@Service
public class SupervisorAsyncWorkflowService {
    private com.bkanent.agent.workflow.AgentHrScopeAdmission hrAdmission;
    @Autowired(required=false)
    void bindHrScopeAdmission(com.bkanent.agent.workflow.AgentHrScopeAdmission scope){hrAdmission=scope;}
    private static final Logger LOGGER = LoggerFactory.getLogger(SupervisorAsyncWorkflowService.class);
    private static final String WAITING_USER_APPROVAL = "WAITING_USER_APPROVAL";
    private SupervisorDurableRunProjection durableRunProjection;
    private com.bkanent.agent.orchestration.SupervisorToolLoopRunner toolLoopRunner;
    @org.springframework.beans.factory.annotation.Autowired
    public void setToolLoopRunner(com.bkanent.agent.orchestration.SupervisorToolLoopRunner runner) { this.toolLoopRunner = runner; }
    private com.bkanent.agent.security.AgentRagCredentialLeaseStore ragCredentials;
    @org.springframework.beans.factory.annotation.Autowired
    public void setRagCredentials(com.bkanent.agent.security.AgentRagCredentialLeaseStore credentials) { ragCredentials = credentials; }
    private final SupervisorWorkflowService supervisorWorkflowService;
    private final SessionStreamService sessionStreamService;
    private final AgentMetricsService agentMetricsService;
    private final SupervisorGovernanceService supervisorGovernanceService;
    private final AgentPermissionService agentPermissionService;
    private final AgentAsyncWorkflowMapper agentAsyncWorkflowMapper;
    private final ObjectMapper objectMapper;
    private final DistributedAgentProperties distributedAgentProperties;
    private final ThreadPoolTaskExecutor executor;

    public SupervisorAsyncWorkflowService(SupervisorWorkflowService supervisorWorkflowService,
                                          SessionStreamService sessionStreamService,
                                          AgentMetricsService agentMetricsService,
                                          SupervisorGovernanceService supervisorGovernanceService,
                                          AgentPermissionService agentPermissionService,
                                          AgentAsyncWorkflowMapper agentAsyncWorkflowMapper,
                                          ObjectMapper objectMapper,
                                          DistributedAgentProperties distributedAgentProperties,
                                          ThreadPoolTaskExecutor supervisorAsyncExecutor) {
        this.supervisorWorkflowService = supervisorWorkflowService;
        this.sessionStreamService = sessionStreamService;
        this.agentMetricsService = agentMetricsService;
        this.supervisorGovernanceService = supervisorGovernanceService;
        this.agentPermissionService = agentPermissionService;
        this.agentAsyncWorkflowMapper = agentAsyncWorkflowMapper;
        this.objectMapper = objectMapper;
        this.distributedAgentProperties = distributedAgentProperties;
        this.executor = supervisorAsyncExecutor;
    }

    @Autowired(required=false)
    private com.bkanent.agent.studio.StudioMarketingGenerationReadGuard marketingGenerationGuard;

    private SupervisorAsyncWorkflowStatusResponse authorizedProjection(String actor,SupervisorAsyncWorkflowStatusResponse response){
        if(response==null||marketingGenerationGuard==null||marketingGenerationGuard.visibleRun(actor,response.taskId()))return response;
        return new SupervisorAsyncWorkflowStatusResponse(response.sessionId(),response.taskId(),response.asyncWorkflowId(),response.status(),null,
                com.bkanent.agent.studio.StudioMarketingGenerationReadGuard.HIDDEN,response.traceId());
    }

    @Autowired
    public void setDurableRunProjection(SupervisorDurableRunProjection projection) {
        this.durableRunProjection = projection;
    }

    @PostConstruct
    public void reconcilePendingWorkflows() {
        // 关闭异步执行时，启动不得复位任务；只读回退不需要数据库写权限。
        if (!distributedAgentProperties.getAsyncRuntime().isEnabled()) {
            return;
        }
        long now = System.currentTimeMillis();
        agentAsyncWorkflowMapper.update(
                null,
                new LambdaUpdateWrapper<AgentAsyncWorkflowEntity>()
                        .eq(AgentAsyncWorkflowEntity::getStatus, "RUNNING")
                        .and(wrapper -> wrapper.isNull(AgentAsyncWorkflowEntity::getLeaseUntilMs)
                                .or().le(AgentAsyncWorkflowEntity::getLeaseUntilMs, now))
                        .set(AgentAsyncWorkflowEntity::getStatus, "ACCEPTED")
                        .set(AgentAsyncWorkflowEntity::getErrorMessage, "RECOVERED_AFTER_WORKER_RESTART")
                        .set(AgentAsyncWorkflowEntity::getLeaseOwner, null)
                        .set(AgentAsyncWorkflowEntity::getLeaseUntilMs, null)
                        .set(AgentAsyncWorkflowEntity::getNextAttemptAtMs, now)
                        .set(AgentAsyncWorkflowEntity::getFinishedAtMs, null)
        );
    }

    public SupervisorAsyncWorkflowCreateResponse submitWorkflow(SupervisorTaskRequest request) {
        String message = request.userMessage() == null ? "" : request.userMessage().trim();
        if (message.isBlank()) {
            throw new IllegalArgumentException("userMessage must not be blank");
        }

        String sessionId = StringUtils.hasText(request.sessionId()) ? request.sessionId() : UUID.randomUUID().toString();
        String taskId = StringUtils.hasText(request.requestId()) ? request.requestId() : UUID.randomUUID().toString();
        String traceId = StringUtils.hasText(request.traceId()) ? request.traceId() : taskId;
        String asyncWorkflowId = UUID.randomUUID().toString();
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

        AgentAsyncWorkflowEntity entity = new AgentAsyncWorkflowEntity();
        entity.setAsyncWorkflowId(asyncWorkflowId);
        entity.setSessionId(sessionId);
        entity.setTaskId(StringUtils.hasText(request.continueRunId()) ? request.continueRunId() : taskId);
        entity.setTraceId(traceId);
        entity.setUserId(normalizedRequest.userId());
        entity.setStatus("ACCEPTED");
        entity.setOriginalRequestJson(writeJson(normalizedRequest));
        entity.setCancelRequested(0);
        entity.setAttemptCount(0);
        entity.setNextAttemptAtMs(System.currentTimeMillis());
        java.util.function.Supplier<Integer> insert=()->{
            if(ragCredentials!=null)ragCredentials.capture(entity.getTaskId(),entity.getUserId());
            return agentAsyncWorkflowMapper.insert(entity);
        };
        if(hrAdmission==null)insert.get();
        else hrAdmission.create(com.bkanent.agent.workflow.AgentHrScopeAdmission.Kind.ASYNC_WORKFLOW,asyncWorkflowId,entity.getUserId(),insert);
        publish(sessionId, taskId, "supervisor-agent", "supervisor.workflow_async.accepted", withGovernanceMetadata(Map.of(
                "asyncWorkflowId", asyncWorkflowId,
                "status", entity.getStatus(),
                "userId", request.userId() == null ? "" : request.userId(),
                "stage", "async_workflow",
                "durationMs", 0L
        ), normalizedRequest.context()), traceId);
        return toCreateResponse(entity);
    }

    public SupervisorAsyncWorkflowStatusResponse queryStatus(String asyncWorkflowId, String userId) {
        AgentAsyncWorkflowEntity entity = findEntity(asyncWorkflowId);
        if (entity == null) {
            return null;
        }
        return authorizedProjection(userId,queryAuthorizedStatus(entity, userId, "async workflow query"));
    }

    public SupervisorAsyncWorkflowView queryView(String asyncWorkflowId, String userId) {
        AgentAsyncWorkflowEntity entity = findEntity(asyncWorkflowId);
        if (entity == null) {
            return null;
        }
        assertCanQuery(entity, userId, "async workflow view");
        var status = authorizedProjection(userId,toStatusResponse(entity));
        return new SupervisorAsyncWorkflowView(
                status.sessionId(),
                status.taskId(),
                status.asyncWorkflowId(),
                status.status(),
                status.errorMessage(),
                status.traceId()
        );
    }

    private SupervisorAsyncWorkflowStatusResponse queryAuthorizedStatus(AgentAsyncWorkflowEntity entity,
                                                                       String userId, String action) {
        assertCanQuery(entity, userId, action);
        DurableCurrent current = readCurrent(entity);
        if (current != null && current.terminal() && isApprovalSuspended(entity)) {
            if (persistResumedWorkflow(entity, current)) {
                return toStatusResponse(entity, current, true);
            }
            // A cancellation, worker, or concurrent poll won. Never return the lost projection.
            entity = findEntity(entity.getAsyncWorkflowId());
            if (entity == null) {
                return null;
            }
            assertCanQuery(entity, userId, action);
            return toStatusResponse(entity, readCurrent(entity), true);
        }
        return toStatusResponse(entity, current, WAITING_USER_APPROVAL.equals(entity.getStatus()));
    }

    private void assertCanQuery(AgentAsyncWorkflowEntity entity, String userId, String action) {
        agentPermissionService.assertCanManageAsyncResource(userId, entity.getUserId(), entity.getSessionId(),
                entity.getTaskId(), entity.getTraceId(), action);
    }

    private boolean isApprovalSuspended(AgentAsyncWorkflowEntity entity) {
        return WAITING_USER_APPROVAL.equals(entity.getStatus()) && !wasCancelled(entity)
                && entity.getLeaseOwner() == null && entity.getLeaseUntilMs() == null;
    }

    private boolean persistResumedWorkflow(AgentAsyncWorkflowEntity entity, DurableCurrent current) {
        String status = current.response().status();
        String resultJson = writeJson(current.response());
        long finishedAtMs = System.currentTimeMillis();
        String previousResult = entity.getResultJson();
        var update = new LambdaUpdateWrapper<AgentAsyncWorkflowEntity>()
                .eq(AgentAsyncWorkflowEntity::getId, entity.getId())
                .eq(AgentAsyncWorkflowEntity::getAsyncWorkflowId, entity.getAsyncWorkflowId())
                .eq(AgentAsyncWorkflowEntity::getTaskId, entity.getTaskId())
                .eq(AgentAsyncWorkflowEntity::getUserId, entity.getUserId())
                .eq(AgentAsyncWorkflowEntity::getSessionId, entity.getSessionId())
                .eq(AgentAsyncWorkflowEntity::getStatus, WAITING_USER_APPROVAL)
                .isNull(AgentAsyncWorkflowEntity::getLeaseOwner)
                .isNull(AgentAsyncWorkflowEntity::getLeaseUntilMs)
                .and(wrapper -> wrapper.isNull(AgentAsyncWorkflowEntity::getCancelRequested)
                        .or().eq(AgentAsyncWorkflowEntity::getCancelRequested, 0))
                .isNull(previousResult == null, AgentAsyncWorkflowEntity::getResultJson)
                .eq(previousResult != null, AgentAsyncWorkflowEntity::getResultJson, previousResult)
                .eq(entity.getAttemptCount() != null, AgentAsyncWorkflowEntity::getAttemptCount, entity.getAttemptCount())
                .eq(entity.getUpdatedAt() != null, AgentAsyncWorkflowEntity::getUpdatedAt, entity.getUpdatedAt())
                .set(AgentAsyncWorkflowEntity::getStatus, status)
                .set(AgentAsyncWorkflowEntity::getResultJson, resultJson)
                .set(AgentAsyncWorkflowEntity::getErrorMessage, null)
                .set(AgentAsyncWorkflowEntity::getFinishedAtMs, finishedAtMs)
                .set(AgentAsyncWorkflowEntity::getNextAttemptAtMs, null);
        if (agentAsyncWorkflowMapper.update(null, durableRunProjection.fenceTerminal(update,
                entity.getTaskId(), entity.getUserId(), entity.getSessionId(), current)) != 1) {
            return false;
        }
        entity.setStatus(status);
        entity.setResultJson(resultJson);
        entity.setErrorMessage(null);
        entity.setFinishedAtMs(finishedAtMs);
        // Subscribing alone does not reconcile. Owner polling records the terminal status and uses
        // the existing session audit/replay path; event delivery cannot undo the persisted outcome.
        try {
            publishWorkflowOutcome(entity);
        } catch (RuntimeException eventFailure) {
            LOGGER.warn("Could not publish reconciled async workflow outcome for {}", entity.getAsyncWorkflowId(), eventFailure);
        }
        return true;
    }

    public SupervisorAsyncWorkflowStatusResponse cancelWorkflow(String asyncWorkflowId, String userId) {
        AgentAsyncWorkflowEntity entity = findEntity(asyncWorkflowId);
        if (entity == null) {
            return null;
        }
        agentPermissionService.assertCanManageAsyncResource(
                userId,
                entity.getUserId(),
                entity.getSessionId(),
                entity.getTaskId(),
                entity.getTraceId(),
                "async workflow cancel"
        );
        if (isTerminal(entity.getStatus())) {
            return authorizedProjection(userId,toStatusResponse(entity));
        }
        boolean versioned = com.bkanent.agent.authorization.AgentAuthorizationScope.current() != null;
        if (versioned && (toolLoopRunner == null || !toolLoopRunner.hasRun(entity.getTaskId())))
            throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.CONTEXT_CONFLICT);
        if (toolLoopRunner != null && toolLoopRunner.hasRun(entity.getTaskId())) {
            if (versioned) toolLoopRunner.assertOriginalControlSession(entity.getTaskId(), userId, entity.getSessionId());
            var original = toolLoopRunner.cancel(entity.getTaskId(), userId);
            if (versioned && ("COMPLETED".equals(original.status()) || "FAILED".equals(original.status()))) {
                var current = readCurrent(entity);
                if (current == null || !current.terminal())
                    throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.CONTEXT_CONFLICT);
                return authorizedProjection(userId,queryAuthorizedStatus(entity, userId, "original async workflow cancel completed"));
            }
        }
        long now = System.currentTimeMillis();
        int updated = agentAsyncWorkflowMapper.update(
                null,
                new LambdaUpdateWrapper<AgentAsyncWorkflowEntity>()
                        .eq(AgentAsyncWorkflowEntity::getId, entity.getId())
                        .in(AgentAsyncWorkflowEntity::getStatus, "ACCEPTED", "RUNNING", "WAITING_USER_INPUT", "WAITING_USER_APPROVAL")
                        .set(AgentAsyncWorkflowEntity::getCancelRequested, 1)
                        .set(AgentAsyncWorkflowEntity::getStatus, "CANCELLED")
                        .set(AgentAsyncWorkflowEntity::getErrorMessage, "workflow cancelled by user")
                        .set(AgentAsyncWorkflowEntity::getFinishedAtMs, now)
                        .set(AgentAsyncWorkflowEntity::getLeaseOwner, null)
                        .set(AgentAsyncWorkflowEntity::getLeaseUntilMs, null)
        );
        if (updated == 0) {
            entity = findEntity(asyncWorkflowId);
            return entity == null ? null : authorizedProjection(userId,toStatusResponse(entity));
        }
        entity.setCancelRequested(1);
        entity.setStatus("CANCELLED");
        entity.setErrorMessage("workflow cancelled by user");
        entity.setFinishedAtMs(now);
        publish(entity.getSessionId(), entity.getTaskId(), "supervisor-agent", "supervisor.workflow_async.cancelled", Map.of(
                "asyncWorkflowId", entity.getAsyncWorkflowId(),
                "status", entity.getStatus(),
                "userId", entity.getUserId() == null ? "" : entity.getUserId(),
                "stage", "async_workflow",
                "durationMs", elapsed(entity)
        ), entity.getTraceId());
        agentMetricsService.recordAsyncWorkflow("CANCELLED", elapsed(entity));
        return authorizedProjection(userId,toStatusResponse(entity));
    }

    public SupervisorAsyncWorkflowCreateResponse retryWorkflow(String asyncWorkflowId, String userId) {
        AgentAsyncWorkflowEntity entity = findEntity(asyncWorkflowId);
        if (entity == null) {
            return null;
        }
        agentPermissionService.assertCanManageAsyncResource(
                userId,
                entity.getUserId(),
                entity.getSessionId(),
                entity.getTaskId(),
                entity.getTraceId(),
                "async workflow retry"
        );
        if (!isTerminal(entity.getStatus())) {
            throw new IllegalStateException("async workflow is still running");
        }
        if (toolLoopRunner != null && toolLoopRunner.hasRun(entity.getTaskId()))
            throw new IllegalStateException("通用 run 通过原任务恢复或对账，不创建替代 run；新请求请使用新的 requestId");
        SupervisorTaskRequest originalRequest = readRequest(entity.getOriginalRequestJson());
        SupervisorTaskRequest replayRequest = new SupervisorTaskRequest(
                originalRequest.sessionId(),
                originalRequest.userId(),
                null,
                null,
                originalRequest.userMessage(),
                originalRequest.context(),
                originalRequest.channel(),
                originalRequest.stream(), originalRequest.skill(), originalRequest.continueRunId(), originalRequest.allowMcp(), originalRequest.matterIntent()
        );
        publish(entity.getSessionId(), entity.getTaskId(), "supervisor-agent", "supervisor.workflow_async.retry_requested", Map.of(
                "asyncWorkflowId", entity.getAsyncWorkflowId(),
                "status", entity.getStatus(),
                "userId", entity.getUserId() == null ? "" : entity.getUserId(),
                "stage", "async_workflow",
                "durationMs", elapsed(entity)
        ), entity.getTraceId());
        return submitWorkflow(replayRequest);
    }

    public SseEmitter subscribeWorkflowStream(String asyncWorkflowId, String userId) {
        return subscribeWorkflowStream(asyncWorkflowId, userId, null, null);
    }

    public SseEmitter subscribeWorkflowStream(String asyncWorkflowId,
                                              String userId,
                                              String afterEventId,
                                              Long afterSequence) {
        AgentAsyncWorkflowEntity entity = findEntity(asyncWorkflowId);
        if (entity == null) {
            SseEmitter emitter = new SseEmitter(0L);
            emitter.completeWithError(new IllegalArgumentException("async workflow not found"));
            return emitter;
        }
        agentPermissionService.assertCanManageAsyncResource(
                userId,
                entity.getUserId(),
                entity.getSessionId(),
                entity.getTaskId(),
                entity.getTraceId(),
                "async workflow stream subscribe"
        );
        if(marketingGenerationGuard!=null&&!marketingGenerationGuard.visibleRun(userId,entity.getTaskId()))
            throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.PERMISSION_DENIED);
        return sessionStreamService.subscribe(entity.getSessionId(), entity.getTaskId(), afterEventId, afterSequence);
    }

    public void dispatchPendingWorkflows(int batchSize) {
        reclaimExpiredWorkflowLeases();
        java.util.List<AgentAsyncWorkflowEntity> pending = agentAsyncWorkflowMapper.selectList(
                new LambdaQueryWrapper<AgentAsyncWorkflowEntity>()
                        .eq(AgentAsyncWorkflowEntity::getStatus, "ACCEPTED")
                        .and(wrapper -> wrapper.isNull(AgentAsyncWorkflowEntity::getCancelRequested)
                                .or().eq(AgentAsyncWorkflowEntity::getCancelRequested, 0))
                        .and(wrapper -> wrapper.isNull(AgentAsyncWorkflowEntity::getNextAttemptAtMs)
                                .or().le(AgentAsyncWorkflowEntity::getNextAttemptAtMs, System.currentTimeMillis()))
                        .orderByAsc(AgentAsyncWorkflowEntity::getCreatedAt)
                        .last("limit " + Math.max(1, batchSize))
        );
        for (AgentAsyncWorkflowEntity pendingEntity : pending) {
            String leaseOwner = distributedAgentProperties.getAsyncRuntime().createLeaseOwner();
            if (!claimWorkflow(pendingEntity.getId(), leaseOwner)) {
                continue;
            }
            AsyncRuntimeLeaseHeartbeat.LeaseHeartbeat heartbeat = startLeaseHeartbeat(pendingEntity, leaseOwner);
            try {
                executor.execute(() -> {
                    try (heartbeat) {
                        runClaimedWorkflow(pendingEntity.getAsyncWorkflowId(), leaseOwner);
                    }
                });
            } catch (RejectedExecutionException exception) {
                heartbeat.close();
                releaseClaim(pendingEntity.getId(), leaseOwner);
            }
        }
    }

    private void runClaimedWorkflow(String asyncWorkflowId, String leaseOwner) {
        AgentAsyncWorkflowEntity entity = findEntity(asyncWorkflowId);
        if (entity == null || Integer.valueOf(1).equals(entity.getCancelRequested())) {
            return;
        }
        if (!"RUNNING".equalsIgnoreCase(entity.getStatus())
                || !leaseOwner.equals(entity.getLeaseOwner())) {
            return;
        }
        processClaimedWorkflow(asyncWorkflowId, entity, leaseOwner);
    }

    private void processClaimedWorkflow(String asyncWorkflowId,
                                        AgentAsyncWorkflowEntity entity,
                                        String leaseOwner) {
        publish(entity.getSessionId(), entity.getTaskId(), "supervisor-agent", "supervisor.workflow_async.status", Map.of(
                "asyncWorkflowId", entity.getAsyncWorkflowId(),
                "status", entity.getStatus(),
                "userId", entity.getUserId() == null ? "" : entity.getUserId(),
                "stage", "async_workflow",
                "durationMs", elapsed(entity)
        ), entity.getTraceId());
        try {
            SupervisorTaskResponse result;
            try (var authorization = ragCredentials == null ? (AutoCloseable) () -> { }
                    : ragCredentials.openLease(entity.getTaskId(), entity.getUserId())) {
                if (ragCredentials != null) ragCredentials.credentials(entity.getUserId());
                SupervisorTaskRequest request = readRequest(entity.getOriginalRequestJson());
                result = supervisorWorkflowService.startWorkflow(request);
            }
            entity = findEntity(asyncWorkflowId);
            if (entity == null || Integer.valueOf(1).equals(entity.getCancelRequested())
                    || !leaseOwner.equals(entity.getLeaseOwner())
                    || !"RUNNING".equalsIgnoreCase(entity.getStatus())) {
                return;
            }
            entity.setResultJson(writeJson(result));
            entity.setStatus(result.status());
            boolean terminal = AsyncRunStatus.terminal(result.status());
            entity.setFinishedAtMs(terminal ? System.currentTimeMillis() : null);
            entity.setErrorMessage(null);
            entity.setLeaseOwner(null);
            entity.setLeaseUntilMs(null);
            if (!completeWorkflow(entity, leaseOwner)) {
                return;
            }
            publishWorkflowOutcome(entity);
        } catch (Exception exception) {
            entity = findEntity(asyncWorkflowId);
            if (entity == null || Integer.valueOf(1).equals(entity.getCancelRequested())
                    || !leaseOwner.equals(entity.getLeaseOwner())
                    || !"RUNNING".equalsIgnoreCase(entity.getStatus())) {
                return;
            }
            if (!retryOrFail(entity, exception, leaseOwner)) {
                return;
            }
            boolean retry = "ACCEPTED".equalsIgnoreCase(entity.getStatus());
            String eventType = retry ? "supervisor.workflow_async.retry_scheduled" : "supervisor.workflow_async.failed";
            publish(entity.getSessionId(), entity.getTaskId(), "supervisor-agent", eventType, Map.of(
                    "asyncWorkflowId", entity.getAsyncWorkflowId(),
                    "status", entity.getStatus(),
                    "errorMessage", entity.getErrorMessage() == null ? "" : entity.getErrorMessage(),
                    "userId", entity.getUserId() == null ? "" : entity.getUserId(),
                    "stage", "async_workflow",
                    "durationMs", elapsed(entity)
            ), entity.getTraceId());
            if (!retry) {
                agentMetricsService.recordAsyncWorkflow("FAILED", elapsed(entity));
            }
        }
    }

    private boolean completeWorkflow(AgentAsyncWorkflowEntity entity, String leaseOwner) {
        return agentAsyncWorkflowMapper.update(
                null,
                new LambdaUpdateWrapper<AgentAsyncWorkflowEntity>()
                        .eq(AgentAsyncWorkflowEntity::getId, entity.getId())
                        .eq(AgentAsyncWorkflowEntity::getStatus, "RUNNING")
                        .eq(AgentAsyncWorkflowEntity::getLeaseOwner, leaseOwner)
                        .set(AgentAsyncWorkflowEntity::getStatus, entity.getStatus())
                        .set(AgentAsyncWorkflowEntity::getResultJson, entity.getResultJson())
                        .set(AgentAsyncWorkflowEntity::getErrorMessage, null)
                        .set(AgentAsyncWorkflowEntity::getFinishedAtMs, entity.getFinishedAtMs())
                        .set(AgentAsyncWorkflowEntity::getLeaseOwner, null)
                        .set(AgentAsyncWorkflowEntity::getLeaseUntilMs, null)
        ) > 0;
    }

    private boolean retryOrFail(AgentAsyncWorkflowEntity entity, Exception exception, String leaseOwner) {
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
        LambdaUpdateWrapper<AgentAsyncWorkflowEntity> update = new LambdaUpdateWrapper<AgentAsyncWorkflowEntity>()
                .eq(AgentAsyncWorkflowEntity::getId, entity.getId())
                .eq(AgentAsyncWorkflowEntity::getStatus, "RUNNING")
                .eq(AgentAsyncWorkflowEntity::getLeaseOwner, leaseOwner)
                .set(AgentAsyncWorkflowEntity::getStatus, entity.getStatus())
                .set(AgentAsyncWorkflowEntity::getErrorMessage, entity.getErrorMessage())
                .set(AgentAsyncWorkflowEntity::getFinishedAtMs, entity.getFinishedAtMs())
                .set(AgentAsyncWorkflowEntity::getLeaseOwner, null)
                .set(AgentAsyncWorkflowEntity::getLeaseUntilMs, null)
                .set(AgentAsyncWorkflowEntity::getNextAttemptAtMs, entity.getNextAttemptAtMs());
        return agentAsyncWorkflowMapper.update(null, update) > 0;
    }

    private void publishWorkflowOutcome(AgentAsyncWorkflowEntity entity) {
        long durationMs = elapsed(entity);
        publish(entity.getSessionId(), entity.getTaskId(), "supervisor-agent", "supervisor.workflow_async"
                + AsyncRunStatus.resultEventSuffix(entity.getStatus()), Map.of(
                "asyncWorkflowId", entity.getAsyncWorkflowId(),
                "status", entity.getStatus(),
                "userId", entity.getUserId() == null ? "" : entity.getUserId(),
                "stage", "async_workflow",
                "durationMs", durationMs
        ), entity.getTraceId());
        if (AsyncRunStatus.terminal(entity.getStatus())) {
            agentMetricsService.recordAsyncWorkflow(entity.getStatus(), durationMs);
        }
    }

    private long elapsed(AgentAsyncWorkflowEntity entity) {
        return entity.getStartedAtMs() == null ? 0L : Math.max(0L, System.currentTimeMillis() - entity.getStartedAtMs());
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

    private AgentAsyncWorkflowEntity findEntity(String asyncWorkflowId) {
        return agentAsyncWorkflowMapper.selectOne(
                new LambdaQueryWrapper<AgentAsyncWorkflowEntity>()
                        .eq(AgentAsyncWorkflowEntity::getAsyncWorkflowId, asyncWorkflowId)
                        .last("limit 1")
        );
    }

    private boolean claimWorkflow(Long id, String leaseOwner) {
        long now = System.currentTimeMillis();
        DistributedAgentProperties.AsyncRuntimeProperties properties = distributedAgentProperties.getAsyncRuntime();
        return agentAsyncWorkflowMapper.update(
                null,
                new LambdaUpdateWrapper<AgentAsyncWorkflowEntity>()
                        .eq(AgentAsyncWorkflowEntity::getId, id)
                        .eq(AgentAsyncWorkflowEntity::getStatus, "ACCEPTED")
                        .and(wrapper -> wrapper.isNull(AgentAsyncWorkflowEntity::getCancelRequested)
                                .or().eq(AgentAsyncWorkflowEntity::getCancelRequested, 0))
                        .and(wrapper -> wrapper.isNull(AgentAsyncWorkflowEntity::getNextAttemptAtMs)
                                .or().le(AgentAsyncWorkflowEntity::getNextAttemptAtMs, now))
                        .set(AgentAsyncWorkflowEntity::getStatus, "RUNNING")
                        .set(AgentAsyncWorkflowEntity::getStartedAtMs, now)
                        .set(AgentAsyncWorkflowEntity::getLeaseOwner, leaseOwner)
                        .set(AgentAsyncWorkflowEntity::getLeaseUntilMs,
                                now + Math.max(1L, properties.getLeaseTimeoutSeconds()) * 1000L)
                        .setSql("attempt_count = COALESCE(attempt_count, 0) + 1")
        ) > 0;
    }

    private void reclaimExpiredWorkflowLeases() {
        long now = System.currentTimeMillis();
        agentAsyncWorkflowMapper.update(
                null,
                new LambdaUpdateWrapper<AgentAsyncWorkflowEntity>()
                        .eq(AgentAsyncWorkflowEntity::getStatus, "RUNNING")
                        .and(wrapper -> wrapper.isNull(AgentAsyncWorkflowEntity::getLeaseUntilMs)
                                .or().le(AgentAsyncWorkflowEntity::getLeaseUntilMs, now))
                        .set(AgentAsyncWorkflowEntity::getStatus, "ACCEPTED")
                        .set(AgentAsyncWorkflowEntity::getErrorMessage, "RECOVERED_AFTER_WORKER_LEASE_EXPIRED")
                        .set(AgentAsyncWorkflowEntity::getLeaseOwner, null)
                        .set(AgentAsyncWorkflowEntity::getLeaseUntilMs, null)
                        .set(AgentAsyncWorkflowEntity::getNextAttemptAtMs, now)
                        .set(AgentAsyncWorkflowEntity::getFinishedAtMs, null)
        );
    }

    private void releaseClaim(Long id, String leaseOwner) {
        DistributedAgentProperties.AsyncRuntimeProperties properties = distributedAgentProperties.getAsyncRuntime();
        agentAsyncWorkflowMapper.update(
                null,
                new LambdaUpdateWrapper<AgentAsyncWorkflowEntity>()
                        .eq(AgentAsyncWorkflowEntity::getId, id)
                        .eq(AgentAsyncWorkflowEntity::getStatus, "RUNNING")
                        .eq(AgentAsyncWorkflowEntity::getLeaseOwner, leaseOwner)
                        .set(AgentAsyncWorkflowEntity::getStatus, "ACCEPTED")
                        .set(AgentAsyncWorkflowEntity::getLeaseOwner, null)
                        .set(AgentAsyncWorkflowEntity::getLeaseUntilMs, null)
                        .set(AgentAsyncWorkflowEntity::getNextAttemptAtMs, System.currentTimeMillis())
                        .setSql("attempt_count = GREATEST(COALESCE(attempt_count, 0) - 1, 0)")
        );
    }

    private AsyncRuntimeLeaseHeartbeat.LeaseHeartbeat startLeaseHeartbeat(AgentAsyncWorkflowEntity entity,
                                                                          String leaseOwner) {
        DistributedAgentProperties.AsyncRuntimeProperties properties = distributedAgentProperties.getAsyncRuntime();
        long leaseTimeoutSeconds = properties.getLeaseTimeoutSeconds();
        return AsyncRuntimeLeaseHeartbeat.start("workflow", entity.getAsyncWorkflowId(), leaseTimeoutSeconds, () -> {
            long now = System.currentTimeMillis();
            return agentAsyncWorkflowMapper.update(
                    null,
                    new LambdaUpdateWrapper<AgentAsyncWorkflowEntity>()
                            .eq(AgentAsyncWorkflowEntity::getId, entity.getId())
                            .eq(AgentAsyncWorkflowEntity::getStatus, "RUNNING")
                            .eq(AgentAsyncWorkflowEntity::getLeaseOwner, leaseOwner)
                            .set(AgentAsyncWorkflowEntity::getLeaseUntilMs,
                                    now + Math.max(1L, leaseTimeoutSeconds) * 1000L)
            ) > 0;
        });
    }

    private SupervisorAsyncWorkflowCreateResponse toCreateResponse(AgentAsyncWorkflowEntity entity) {
        return new SupervisorAsyncWorkflowCreateResponse(
                entity.getSessionId(),
                entity.getTaskId(),
                entity.getAsyncWorkflowId(),
                entity.getStatus(),
                entity.getTraceId()
        );
    }

    private DurableCurrent readCurrent(AgentAsyncWorkflowEntity entity) {
        return durableRunProjection == null || wasCancelled(entity) ? null
                : durableRunProjection.current(entity.getTaskId(), entity.getUserId(), entity.getSessionId());
    }

    private boolean wasCancelled(AgentAsyncWorkflowEntity entity) {
        return entity.getCancelRequested() != null && entity.getCancelRequested() != 0;
    }

    private SupervisorAsyncWorkflowStatusResponse toStatusResponse(AgentAsyncWorkflowEntity entity) {
        return toStatusResponse(entity, readCurrent(entity), false);
    }

    private SupervisorAsyncWorkflowStatusResponse toStatusResponse(AgentAsyncWorkflowEntity entity, DurableCurrent current,
                                                                   boolean requireFencedOutcome) {
        String status = entity.getStatus();
        String error = entity.getErrorMessage();
        SupervisorTaskResponse result = null;
        if (!wasCancelled(entity)) {
            if (current == null) {
                result = readResponse(entity.getResultJson());
                if (result != null && (!Objects.equals(entity.getTaskId(), result.taskId())
                        || !Objects.equals(entity.getSessionId(), result.sessionId()) || !Objects.equals(status, result.status())
                        || (result.governanceMetadata() != null && result.governanceMetadata().containsKey("runnerVersion")))) {
                    // Graph-backed output needs a current source authorization; do not expose its cached JSON.
                    result = null;
                }
            } else if (current.response() != null) {
                var projected = current.response();
                if (!requireFencedOutcome || Objects.equals(status, projected.status())
                        || (WAITING_USER_APPROVAL.equals(status) && entity.getLeaseOwner() == null && !current.terminal())) {
                    status = projected.status();
                    result = projected;
                }
            }
            if (result == null && (StringUtils.hasText(entity.getResultJson())
                    || current != null && current.response() == null) && !StringUtils.hasText(error)) {
                error = "ASYNC_RESULT_UNAVAILABLE";
            }
        }
        return new SupervisorAsyncWorkflowStatusResponse(entity.getSessionId(), entity.getTaskId(),
                entity.getAsyncWorkflowId(), status, result, error, entity.getTraceId());
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception exception) {
            throw new IllegalStateException("Failed to serialize async workflow payload", exception);
        }
    }

    private SupervisorTaskRequest readRequest(String json) {
        try {
            return objectMapper.readValue(json, SupervisorTaskRequest.class);
        } catch (Exception exception) {
            throw new IllegalStateException("Failed to deserialize async workflow request", exception);
        }
    }

    private SupervisorTaskResponse readResponse(String json) {
        if (!StringUtils.hasText(json)) {
            return null;
        }
        try {
            return objectMapper.readValue(json, SupervisorTaskResponse.class);
        } catch (Exception exception) {
            throw new IllegalStateException("Failed to deserialize async workflow response", exception);
        }
    }

    private boolean isTerminal(String status) {
        return AsyncRunStatus.terminal(status);
    }
}
