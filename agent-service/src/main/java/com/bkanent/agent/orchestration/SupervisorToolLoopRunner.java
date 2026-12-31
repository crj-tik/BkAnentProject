package com.bkanent.agent.orchestration;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.state.StateSnapshot;
import com.bkanent.agent.graph.official.ApprovalResumeClaimStore;
import com.bkanent.agent.model.distributed.SupervisorTaskRequest;
import com.bkanent.agent.model.distributed.SupervisorTaskResponse;
import com.bkanent.common.agent.*;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import jakarta.annotation.PreDestroy;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;

import static com.bkanent.agent.graph.official.OfficialSupervisorGraphKeys.LATEST_APPROVAL_DECISION;
import static com.bkanent.agent.graph.official.OfficialSupervisorGraphKeys.APPROVAL_VERSION;
import static com.bkanent.agent.graph.official.OfficialSupervisorGraphKeys.APPROVAL_SUBJECT_HASH;

/** API normalization and durable lease ownership; all model and call decisions remain in Graph. */
@Component
public class SupervisorToolLoopRunner {
    private static final long LEASE_MS = 120_000;
    private final SupervisorToolLoopGraph factory;
    private final CompiledGraph graph;
    private final OrchestrationStore store;
    private final SupervisorOrchestrationProperties properties;
    private final ApprovalResumeClaimStore claims;
    private com.bkanent.agent.authorization.AgentExecutionBindingCoordinator executionBinding;
    @org.springframework.beans.factory.annotation.Autowired
    public void setExecutionBinding(com.bkanent.agent.authorization.AgentExecutionBindingCoordinator coordinator) { executionBinding = coordinator; }
    private com.bkanent.agent.security.AgentRagCredentialLeaseStore ragCredentials;
    @org.springframework.beans.factory.annotation.Autowired
    public void setRagCredentials(com.bkanent.agent.security.AgentRagCredentialLeaseStore credentials) { ragCredentials = credentials; }
    private final ScheduledExecutorService renewals = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "supervisor-lease"); thread.setDaemon(true); return thread;
    });

    @org.springframework.beans.factory.annotation.Autowired
    public SupervisorToolLoopRunner(SupervisorToolLoopGraph factory, OrchestrationStore store,
                                    SupervisorOrchestrationProperties properties, ApprovalResumeClaimStore claims) throws Exception {
        this(factory, factory.create(), store, properties, claims);
    }
    public SupervisorToolLoopRunner(SupervisorToolLoopGraph factory, CompiledGraph graph, OrchestrationStore store,
                                    SupervisorOrchestrationProperties properties, ApprovalResumeClaimStore claims) {
        this.factory = factory; this.graph = graph; this.store = store; this.properties = properties; this.claims = claims;
    }
    private com.bkanent.agent.config.AgentChatProperties chatProperties = new com.bkanent.agent.config.AgentChatProperties();
    @org.springframework.beans.factory.annotation.Autowired
    public void setChatProperties(com.bkanent.agent.config.AgentChatProperties value) { chatProperties = value; }

    public void assertChatIdentity(com.bkanent.agent.model.chat.AgentChatRequest request, String sessionId) {
        Map<String, Object> context = new LinkedHashMap<>();
        if (request.continueRunId() == null || request.collectionName() != null || request.topK() != null) {
            context.put("spaceId", com.bkanent.agent.rag.AgentRagCompatibility.space(request.collectionName(), "supervisor.knowledge"));
            context.put("topK", com.bkanent.agent.rag.AgentRagCompatibility.topK(request.topK(), chatProperties.getDefaultTopK()));
        }
        assertRequestIdentity(new SupervisorTaskRequest(sessionId, request.userId(), request.requestId(), null,
                request.message(), context, "chat", false, request.skill(), request.continueRunId(), request.allowMcp()));
    }

    public boolean hasRun(String runId) { return snapshot(runId) != null; }

    public String sessionIdForChat(String continueRunId, String requestId, String sessionId, String actorId) {
        if (!StringUtils.hasText(continueRunId)) {
            String originalSessionId = StringUtils.hasText(requestId) ? store.existingSession(requestId, actorId) : null;
            if (originalSessionId == null) return text(sessionId, UUID.randomUUID().toString());
            if (StringUtils.hasText(sessionId) && !originalSessionId.equals(sessionId)) throw new IllegalStateException("RUN_REQUEST_ID_CONFLICT");
            return originalSessionId;
        }
        store.assertOwner(continueRunId, actorId);
        String originalSessionId = store.originalRequest(continueRunId).sessionId();
        if (StringUtils.hasText(sessionId) && !originalSessionId.equals(sessionId))
            throw new IllegalArgumentException("CONTINUATION_SESSION_MISMATCH");
        return originalSessionId;
    }

    /** Read-only admission check so conflicts cannot claim a new session or consume rate-limit budget. */
    public void assertRequestIdentity(SupervisorTaskRequest request) {
        if (StringUtils.hasText(request.continueRunId())) {
            store.assertOwner(request.continueRunId(), request.userId());
            var existing = snapshot(request.continueRunId());
            if (existing == null) throw new IllegalArgumentException("CONTINUATION_NOT_FOUND");
            validateContinuation(factory.stateOf(existing.state()), request);
        } else if (StringUtils.hasText(request.requestId()) && store.existingSession(request.requestId(), request.userId()) != null) {
            store.assertOriginalRequest(request.requestId(), request);
        }
    }

    public SupervisorTaskResponse execute(SupervisorTaskRequest request) {
        if (request == null || !StringUtils.hasText(request.userMessage()) || !StringUtils.hasText(request.userId()))
            throw new IllegalArgumentException("userMessage and authenticated user required");
        com.bkanent.agent.security.AgentRagContextPolicy.normalize(request.context());
        if (StringUtils.hasText(request.continueRunId())) return continueRun(request);
        String runId = text(request.requestId(), UUID.randomUUID().toString());
        String persistedSessionId = store.existingSession(runId, request.userId());
        String sessionId = text(request.sessionId(), text(persistedSessionId, UUID.randomUUID().toString()));
        String traceId = text(request.traceId(), runId);
        var normalized = new SupervisorTaskRequest(sessionId, request.userId(), runId, traceId, request.userMessage(),
                com.bkanent.agent.security.AgentRagContextPolicy.normalize(request.context()), request.channel(), request.stream(), request.skill(), null, request.allowMcp(), request.matterIntent());
        if (!hasRun(runId) && !properties.isAccepting()) throw new IllegalStateException("SUPERVISOR_ACCEPTANCE_PAUSED");
        assertRequestIdentity(normalized);
        bindExecution(normalized);
        store.register(runId, normalized);
        if (ragCredentials != null) ragCredentials.capture(runId, normalized.userId());
        return leased(runId, token -> {
            StateSnapshot existing = snapshot(runId);
            if (existing != null) {
                var state = factory.stateOf(existing.state());
                if (!state.userId.equals(request.userId())) throw new IllegalStateException("CONTINUATION_OWNER_MISMATCH");
        // 固定匹配只接受实际原WAIT下已认证的结构确认，禁止落回普通模型续接。
        if (StringUtils.hasText(request.continueRunId()) && CustomerMatchRunProjection.requested(state.request))
            factory.requireMatchingInput(request);
                store.assertSameRequest(state.request, normalized);
                if ("FAILED".equals(state.status) && state.errorCode != null && state.errorCode.startsWith("MEMORY_")
                        && state.memoryResumeNode != null) {
                    validateContinuation(state, request);
                    if (!state.request.userMessage().equals(request.userMessage()) || !java.util.Objects.equals(state.request.matterIntent(), request.matterIntent())) throw new IllegalArgumentException("CONTINUATION_INPUT_CHANGED");
                    if (!Set.of("PrepareContext", "Model", "LoadSkill", "MemoryRecall", "WaitInput", "ApprovalGate", "Observe", "ExecuteTool", "Complete", "PrepareCustomerMatch")
                            .contains(state.memoryResumeNode)) throw new IllegalStateException("MEMORY_RECOVERY_INVALID");
                    state.leaseToken = token; state.status = "RUNNING"; state.errorCode = null;
                    state.finalAnswer = state.memoryPendingAnswer == null ? "" : state.memoryPendingAnswer;
                    String nextNode = state.memoryResumeNode; state.memoryResumeNode = null; state.memoryPendingAnswer = null;
                    Map<String,Object> restored = new LinkedHashMap<>(existing.state().data());
                    restored.putAll(factory.updates(state, "MemoryRecovery"));
                    var checkpoint = com.alibaba.cloud.ai.graph.checkpoint.Checkpoint.builder().state(restored).nodeId("MemoryRecovery").nextNodeId(nextNode).build();
                    var saver = graph.compileConfig.checkpointSaver().orElseThrow();
                    try { return invoke(Map.of(), saver.put(config(runId), checkpoint).withResume()); }
                    catch (Exception exception) { throw new IllegalStateException("memory requires checkpoint recovery", exception); }
                }
                if (!"RUNNING".equals(state.status)) return factory.responseOf(state);
                state.leaseToken = token;
                try { return invoke(Map.of(), graph.updateState(existing.config(), factory.updates(state, "Recovery")).withResume()); }
                catch (Exception exception) { throw new IllegalStateException(exception); }
            }
            ToolLoopState state = new ToolLoopState();
            state.request = normalized; state.runId = runId; state.sessionId = sessionId; state.traceId = traceId;
            state.userId = normalized.userId(); state.mode = OrchestrationMode.from(normalized.skill()).name();
            state.leaseToken = token;
            state.allowMcp = normalized.allowMcp() == null || normalized.allowMcp();
            state.maxRounds = Math.max(1, properties.getMaxRounds()); state.maxToolCalls = Math.max(1, properties.getMaxToolCalls());
            return invoke(factory.updates(state, "PrepareContext"), config(runId));
        });
    }

    private SupervisorTaskResponse continueRun(SupervisorTaskRequest request) {
        String runId = request.continueRunId();
        if (!StringUtils.hasText(request.requestId())) throw new IllegalArgumentException("continuation requestId required");
        store.assertOwner(runId, request.userId());
        assertRequestIdentity(request);
        bindExecution(request);
        if (ragCredentials != null) ragCredentials.capture(runId, request.userId());
        return leased(runId, token -> {
            StateSnapshot existing = snapshot(runId);
            if (existing == null) throw new IllegalArgumentException("CONTINUATION_NOT_FOUND");
            ToolLoopState state = factory.stateOf(existing.state());
            validateContinuation(state, request);
            String id = "input-" + store.hash(store.json(Map.of("requestId", request.requestId())));
            var previous = store.find(runId, id);
            Map<String,Object> input = new LinkedHashMap<>(); input.put("message",request.userMessage());
            if(request.matterIntent()!=null) input.put("matterIntent",request.matterIntent());
            if(CustomerMatchRunProjection.requested(state.request))
                input.put(CustomerMatchWaitStore.INPUT_REF,request.context().get(CustomerMatchWaitStore.INPUT_REF));
            if (previous != null) store.prepare(runId, id, "control:continue_input", store.json(input));
            if (previous != null && "COMPLETED".equals(previous.status()))
                return store.read(previous.result(), SupervisorTaskResponse.class);
            state.leaseToken = token;
            if (previous != null && id.equals(state.lastInputId)) {
                try {
                    var response = "RUNNING".equals(state.status)
                            ? invoke(Map.of(), graph.updateState(existing.config(), factory.updates(state, "Recovery")).withResume())
                            : factory.responseOf(state);
                    store.complete(runId, id, store.json(response));
                    return response;
                } catch (Exception exception) { throw new IllegalStateException("continuation requires checkpoint recovery", exception); }
            }
            if (!"WAITING_USER_INPUT".equals(state.status)) throw new IllegalStateException("CONTINUATION_STATE_INVALID");
            var invocation = store.prepare(runId, id, "control:continue_input", store.json(input));
            // Lease ownership proves an abandoned internal input claim can be recovered.
            // No external side effect precedes the checkpoint recording this input identity.
            if (!store.claim(runId, id) && !"EXECUTING".equals(invocation.status()))
                throw new IllegalStateException("CONTINUATION_ALREADY_PROCESSING");
            state.messages.add(StoredModelMessage.user(request.userMessage(),state.memoryMatterId,request.matterIntent()));
            state.lastInputId = id;
            state.status = "RUNNING"; state.question = null; state.missingFields = List.of(); state.finalAnswer = "";
            try {
                RunnableConfig resumed = graph.updateState(existing.config(), factory.updates(state, "PauseInput")).withResume();
                SupervisorTaskResponse response = invoke(Map.of(), resumed);
                store.complete(runId, id, store.json(response));
                return response;
            } catch (Exception exception) { throw new IllegalStateException("continuation requires checkpoint recovery", exception); }
        });
    }

    private void validateContinuation(ToolLoopState state, SupervisorTaskRequest request) {
        if (!state.userId.equals(request.userId())) throw new IllegalStateException("CONTINUATION_OWNER_MISMATCH");
        // 固定匹配只接受实际原WAIT下已认证的结构确认，禁止落回普通模型续接。
        if (StringUtils.hasText(request.continueRunId()) && CustomerMatchRunProjection.requested(state.request))
            factory.requireMatchingInput(request);
        if (StringUtils.hasText(request.sessionId()) && !state.sessionId.equals(request.sessionId()))
            throw new IllegalArgumentException("CONTINUATION_SESSION_MISMATCH");
        if (request.allowMcp() != null && request.allowMcp() != state.allowMcp)
            throw new IllegalArgumentException("CONTINUATION_POLICY_CHANGED");
        if (request.skill() != null) {
            var selection = request.skill(); var snapshot = state.skillSnapshot;
            if (snapshot == null || !snapshot.definition().name().equals(selection.name())
                    || selection.version() != null && !snapshot.definition().version().equals(selection.version())
                    || selection.contentHash() != null && !snapshot.contentHash().equals(selection.contentHash())
                    || selection.owner() != null && !snapshot.definition().owner().equals(selection.owner()))
                throw new IllegalArgumentException("SKILL_SELECTION_LOCKED");
        }
        Map<String, Object> supplied = new LinkedHashMap<>(request.context() == null ? Map.of() : request.context());
        supplied.remove("userId");
        if(CustomerMatchRunProjection.requested(state.request))supplied.remove(CustomerMatchWaitStore.INPUT_REF);
        Map<String, Object> original = new LinkedHashMap<>(state.request.context() == null ? Map.of() : state.request.context());
        original.remove("userId");
        if(CustomerMatchRunProjection.requested(state.request)||factory.v3Scope(state)){
            // 原可信 V3 Run 的持久请求与真实图 checkpoint 可将同一整数还原为 Integer/Long。
            // 仅规范 JSON 完整等值方可续接；缺省上下文也不能代替原非空业务条件，旧普通 V2 行为不变。
            if(!store.canonical(store.json(supplied)).equals(store.canonical(store.json(original))))
                throw new IllegalArgumentException("CONTINUATION_POLICY_CHANGED");
        }else if (!supplied.isEmpty() && !supplied.equals(original)) throw new IllegalArgumentException("CONTINUATION_POLICY_CHANGED");
    }

    public SupervisorTaskResponse resume(ApprovalCallbackRequest request) {
        if (request.status() == null || request.status() == ApprovalStatus.PENDING)
            throw new IllegalArgumentException("approval decision required");
        store.assertOwner(request.taskId(), request.reviewerId());
        var originalSnapshot=snapshot(request.taskId());
        FixedApproval original = fixedApproval(request, originalSnapshot);
        if (executionBinding != null) {
            // 授权始终绑定原待办事实，不能用稍后出现的待办解释旧决定。
            executionBinding.bindApproval(request.reviewerId(), request.taskId(), original.request().sessionId(),
                    Map.of("decisionHash", original.decisionHash(), "subjectHash", original.subjectHash(),
                           "subjectVersion", original.request().approvalVersion()));
            // 精确原图批准证据，仅 V3 已受理受限目标使用，不改变原有批准签名。
            var scopedEntry=com.bkanent.agent.authorization.AgentAuthorizationScope.current();
            var scopedState=factory.stateOf(originalSnapshot.state());
            if(scopedEntry!=null&&factory.scopedV3Action(scopedState)&&request.status()==ApprovalStatus.APPROVED){
                scopedEntry.captureScopedApproval(new com.bkanent.common.authz.StudioScopedAction.ApprovalAnchor(original.request().approvalId(),
                        original.subjectHash(),original.request().approvalVersion()),original.decisionHash());
            }
        } else requireNoUnboundEntry();
        if (ragCredentials != null) ragCredentials.capture(request.taskId(), request.reviewerId());
        return leased(request.taskId(), token -> {
            StateSnapshot existing = snapshot(request.taskId());
            FixedApproval approved = fixedApproval(request, existing);
            if (!original.equals(approved)) throw approvalConflict();
            var command = approved.request();
            // 已完成只读原 claim 回执，不读写后来的待办，也不再次提交调用。
            var receipt = claims.completed(command, approved.subjectHash(), approved.decisionHash());
            if (receipt != null) return receipt;

            ToolLoopState state = factory.stateOf(existing.state());
            state.leaseToken = token;
            ApprovalDecision previous = previousApproval(existing);
            if (previous != null && command.approvalId().equals(previous.approvalId())) {
                if (previous.status() != command.status()
                        || !Objects.equals(previous.feedback(), command.feedback())
                        || !Objects.equals(previous.reviewerId(), command.reviewerId())
                        || !Objects.equals(existing.state().value(APPROVAL_VERSION).orElse(null), command.approvalVersion())
                        || !Objects.equals(existing.state().value(APPROVAL_SUBJECT_HASH).orElse(null), approved.subjectHash())) {
                    throw approvalConflict();
                }
                boolean anotherPending = state.pendingApproval != null
                        && !command.approvalId().equals(state.pendingApproval.approvalId());
                try {
                    var response = anotherPending || AsyncRunStatus.terminal(state.status) || "WAITING_USER_INPUT".equals(state.status)
                            ? factory.responseOf(state)
                            : invoke(Map.of(), graph.updateState(existing.config(), factory.updates(state, "Recovery")).withResume());
                    claims.completeRecovered(command, approved.subjectHash(), approved.decisionHash(), response);
                    return response;
                } catch (Exception exception) { throw new IllegalStateException("approval requires checkpoint recovery", exception); }
            }

            var pending = state.pendingApproval;
            if (!"WAITING_USER_APPROVAL".equals(state.status) || pending == null
                    || !command.approvalId().equals(pending.approvalId())
                    || !Objects.equals(command.approvalVersion(), pending.subjectVersion())
                    || !approved.subjectHash().equals(pending.subjectId())) throw approvalConflict();
            var claim = claims.claim(command, approved.subjectHash(), approved.decisionHash());
            if (!claim.acquired()) return claim.replayedResponse();
            try {
                var decision = new ApprovalDecision(command.approvalId(), command.status(), command.reviewerId(),
                        command.feedback(), LocalDateTime.now(), command.traceId());
                Map<String, Object> update = new LinkedHashMap<>(factory.updates(state, "PauseApproval"));
                update.put(LATEST_APPROVAL_DECISION, decision);
                update.put(APPROVAL_VERSION, command.approvalVersion());
                update.put(APPROVAL_SUBJECT_HASH, approved.subjectHash());
                var resumed = graph.updateState(existing.config(), update).withResume();
                var response = invoke(Map.of(), resumed); claims.complete(command.approvalId(), response); return response;
            } catch (Exception exception) { claims.fail(command.approvalId(), exception); throw new IllegalStateException(exception); }
        });
    }

    public SupervisorTaskResponse current(String runId, String userId) {
        if (ragCredentials != null) ragCredentials.credentials(userId);
        store.assertOwner(runId, userId);
        var existing = snapshot(runId);
        if (existing == null) return null;
        var state = factory.stateOf(existing.state());
        factory.assertMemoryOutput(state);
        return factory.responseOf(state);
    }

    private boolean bindRunControl(String runId, String userId,
                                   com.bkanent.agent.authorization.AgentExecutionBindingCoordinator.RunControl action) {
        if (executionBinding != null) executionBinding.bindControl(userId, runId, action);
        else requireNoUnboundEntry();
        return com.bkanent.agent.authorization.AgentAuthorizationScope.current() != null;
    }

    /** 已有 async 外层必须与原持久 run 属于同一个人和会话。 */
    public void assertOriginalControlSession(String runId, String userId, String sessionId) {
        if (!Objects.equals(sessionId, store.existingSession(runId, userId)))
            throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.CONTEXT_CONFLICT);
        store.assertOwner(runId, userId);
    }

    public SupervisorTaskResponse cancel(String runId, String userId) {
        boolean versioned = bindRunControl(runId, userId,
                com.bkanent.agent.authorization.AgentExecutionBindingCoordinator.RunControl.CANCEL);
        if (ragCredentials != null) {
            ragCredentials.credentials(userId);
            if (!versioned) ragCredentials.capture(runId, userId);
        }
        var before = current(runId, userId);
        if (before == null) throw new IllegalArgumentException("RUN_NOT_FOUND");
        // 已办结的原事实只读回显，不能追加取消或撤销已经完成的业务。
        if (AsyncRunStatus.terminal(before.status())) return before;
        if (versioned) factory.assertOriginalControlTargets(runId, userId);
        store.cancel(runId, userId);
        factory.cancelRemoteTasks(runId, userId);
        try {
            return leased(runId, token -> {
                var existing = snapshot(runId);
                if (existing == null) throw new IllegalArgumentException("RUN_NOT_FOUND");
                var state = factory.stateOf(existing.state());
                if (!AsyncRunStatus.terminal(state.status)) {
                    // 停止信号已写入，但真实已提交调用尚有未知回执时不能宣称取消办结。
                    if (versioned && store.invocations(runId).stream().anyMatch(invocation ->
                            Set.of("EXECUTING", "OUTCOME_UNKNOWN").contains(invocation.status()))) {
                        var response = factory.responseOf(state);
                        return new SupervisorTaskResponse(response.sessionId(), response.taskId(), "CANCEL_REQUESTED",
                                response.finalAnswer(), response.artifactIds(), response.traceId(),
                                response.selectedAgentId(), response.governanceMetadata());
                    }
                    state.status = "CANCELED"; state.finalAnswer = "执行已取消。"; state.errorCode = "RUN_CANCELLED";
                    state.pendingApproval = null;
                    try { graph.updateState(existing.config(), factory.updates(state, "Cancelled")); }
                    catch (Exception exception) { throw new IllegalStateException(exception); }
                }
                return factory.responseOf(state);
            }, versioned);
        } catch (IllegalStateException exception) {
            if (!"run already being processed".equals(exception.getMessage())) throw exception;
            // 活动原 worker 保留原执行绑定；只向当前原运行发出持久取消信号并核实远端。
            var response = current(runId, userId);
            if (AsyncRunStatus.terminal(response.status())) return response;
            return new SupervisorTaskResponse(response.sessionId(), response.taskId(), "CANCEL_REQUESTED", response.finalAnswer(),
                    response.artifactIds(), response.traceId(), response.selectedAgentId(), response.governanceMetadata());
        }
    }

    public SupervisorTaskResponse reconcile(String runId, String userId) {
        boolean versioned = bindRunControl(runId, userId,
                com.bkanent.agent.authorization.AgentExecutionBindingCoordinator.RunControl.RECONCILE);
        store.assertOwner(runId, userId);
        if (versioned) {
            var existing = snapshot(runId);
            if (existing == null) throw new IllegalArgumentException("RUN_NOT_FOUND");
            var state = factory.stateOf(existing.state());
            if (!"OUTCOME_UNKNOWN".equals(state.errorCode)) {
                // 活动原任务只观察连接；不会抢占 worker 或另起 Graph。终态只读原事实。
                if (!AsyncRunStatus.terminal(state.status)) {
                    factory.assertOriginalControlTargets(runId, userId);
                    factory.observeRemoteTasks(runId, userId);
                }
                return current(runId, userId);
            }
            factory.assertOriginalControlTargets(runId, userId);
        } else if (ragCredentials != null) ragCredentials.capture(runId, userId);
        try {
            return leased(runId, token -> {
                var existing = snapshot(runId);
                if (existing == null) throw new IllegalArgumentException("RUN_NOT_FOUND");
                var state = factory.stateOf(existing.state());
                if (!"OUTCOME_UNKNOWN".equals(state.errorCode)) return factory.responseOf(state);
                state.leaseToken = token;
                if (!factory.reconcileResults(state)) return factory.responseOf(state);
                try {
                    // 原未知回执对账成功后沿原 Graph 检查点继续；不重发原调用。
                    var update = factory.updates(state, "Observe");
                    var saver = graph.compileConfig.checkpointSaver().orElseThrow();
                    Map<String, Object> restored = new LinkedHashMap<>(existing.state().data()); restored.putAll(update);
                    var checkpoint = com.alibaba.cloud.ai.graph.checkpoint.Checkpoint.builder().state(restored).nodeId("Observe").nextNodeId("Model").build();
                    var resumed = saver.put(config(runId), checkpoint).withResume();
                    return invoke(Map.of(), resumed);
                }
                catch (Exception exception) { throw new IllegalStateException(exception); }
            }, versioned);
        } catch (IllegalStateException exception) {
            if (!versioned || !"run already being processed".equals(exception.getMessage())) throw exception;
            factory.observeRemoteTasks(runId, userId);
            return current(runId, userId);
        }
    }

    private FixedApproval fixedApproval(ApprovalCallbackRequest request, StateSnapshot existing) {
        if (existing == null) throw approvalConflict();
        var state = factory.stateOf(existing.state());
        if (!Objects.equals(request.reviewerId(), state.userId)
                || !Objects.equals(request.taskId(), state.runId)
                || StringUtils.hasText(request.sessionId()) && !Objects.equals(state.sessionId, request.sessionId()))
            throw approvalConflict();
        var persisted = claims.binding(request.approvalId());
        Integer version;
        String subject;
        if (persisted != null) {
            // 旧行可能只有客户端传入的版本；缺任何绑定证据不能补写或重跑，只保留正常历史查询。
            if (!Objects.equals(state.runId, persisted.taskId()) || !Objects.equals(state.sessionId, persisted.sessionId())
                    || !isDigest(persisted.subjectHash()) || !isDigest(persisted.decisionHash())) throw approvalConflict();
            version = persisted.version();
            subject = persisted.subjectHash();
        } else {
            var pending = state.pendingApproval;
            // 尚未决定的旧待办仍可由本人按原冻结版显式办理，不把已做过的旧决定当新请求。
            var previous = previousApproval(existing);
            if (previous != null && request.approvalId().equals(previous.approvalId())
                    || !"WAITING_USER_APPROVAL".equals(state.status) || pending == null
                    || !request.approvalId().equals(pending.approvalId())
                    || !Objects.equals(state.runId, pending.taskId()) || !Objects.equals(state.sessionId, pending.sessionId())
                    || !"TOOL_BATCH".equals(pending.subjectType()) || !isDigest(pending.subjectId())) throw approvalConflict();
            version = pending.subjectVersion();
            subject = pending.subjectId();
        }
        if (version == null || version < 0
                || request.approvalVersion() != null && !request.approvalVersion().equals(version)) throw approvalConflict();
        // 旧调用省略版本仍兼容，但只以服务端原待办版本为准；trace 不参与业务决定。
        var normalized = new ApprovalCallbackRequest(request.approvalId(), state.runId, state.sessionId,
                request.status(), state.userId, request.feedback(), state.traceId, version);
        var fact = new LinkedHashMap<String, Object>();
        fact.put("kind", "supervisor-tool-approval-v1");
        fact.put("approvalId", normalized.approvalId());
        fact.put("taskId", normalized.taskId());
        fact.put("sessionId", normalized.sessionId());
        fact.put("actor", normalized.reviewerId());
        fact.put("status", normalized.status());
        fact.put("feedback", normalized.feedback());
        fact.put("subjectVersion", version);
        fact.put("subjectHash", subject);
        String digest = store.hash(store.json(fact));
        if (persisted != null && !digest.equals(persisted.decisionHash())) throw approvalConflict();
        return new FixedApproval(normalized, subject, digest);
    }

    private ApprovalDecision previousApproval(StateSnapshot snapshot) {
        return snapshot.state().value(LATEST_APPROVAL_DECISION)
                .map(value -> store.read(store.json(value), ApprovalDecision.class)).orElse(null);
    }

    private static boolean isDigest(String value) { return value != null && value.matches("[a-f0-9]{64}"); }

    private static IllegalArgumentException approvalConflict() {
        return new IllegalArgumentException("approval does not match current call or original receipt");
    }

    private record FixedApproval(ApprovalCallbackRequest request, String subjectHash, String decisionHash) {}

    private void bindExecution(SupervisorTaskRequest request) {
        if (executionBinding != null) executionBinding.bind(request);
        else requireNoUnboundEntry();
    }

    private void requireNoUnboundEntry() {
        var entry = com.bkanent.agent.authorization.AgentAuthorizationScope.current();
        if (entry != null) entry.requireRunAssociation();
    }

    private SupervisorTaskResponse leased(String runId, Function<String, SupervisorTaskResponse> operation) {
        return leased(runId, operation, false);
    }

    private SupervisorTaskResponse leased(String runId, Function<String, SupervisorTaskResponse> operation, boolean captureControl) {
        String token = UUID.randomUUID().toString();
        if (!store.lease(runId, token, LEASE_MS)) throw new IllegalStateException("run already being processed");
        Future<?> heartbeat = renewals.scheduleAtFixedRate(() -> store.renew(runId, token, LEASE_MS), LEASE_MS / 3, LEASE_MS / 3, TimeUnit.MILLISECONDS);
        try {
        String owner = store.originalRequest(runId).userId();
        // 仅取得排他原运行租约后，恢复所需的本次有效绑定才可替换旧缓存。
        if (captureControl && ragCredentials != null) ragCredentials.capture(runId, owner);
        try (var ignored = ragCredentials == null ? (AutoCloseable) () -> { } : ragCredentials.openLease(runId, owner)) {
            if (ragCredentials != null) ragCredentials.credentials(owner);
            var response = operation.apply(token);
            if (ragCredentials != null) ragCredentials.credentials(owner);
            var checked = snapshot(runId);
            if (checked != null) factory.assertMemoryOutput(factory.stateOf(checked.state()));
            factory.releaseMemory(runId);
            if (ragCredentials != null && AsyncRunStatus.terminal(response.status())) ragCredentials.discard(runId);
            return response;
        }
        catch (RuntimeException exception) { throw exception; }
        catch (Exception exception) { throw new IllegalStateException("credential scope cleanup failed"); }
        } finally { factory.releaseMemory(runId); heartbeat.cancel(false); store.release(runId, token); }
    }
    private SupervisorTaskResponse invoke(Map<String, Object> input, RunnableConfig config) {
        return factory.responseOf(factory.stateOf(graph.invoke(input, config)
                .orElseThrow(() -> new IllegalStateException("tool loop returned empty state"))));
    }
    private StateSnapshot snapshot(String runId) { return graph.lastStateOf(config(runId)).orElse(null); }
    private RunnableConfig config(String runId) { return RunnableConfig.builder().threadId(runId).build(); }
    private String text(String value, String fallback) { return StringUtils.hasText(value) ? value : fallback; }
    @PreDestroy public void close() { renewals.shutdownNow(); }
}
