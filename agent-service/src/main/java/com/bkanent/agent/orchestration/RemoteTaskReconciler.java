package com.bkanent.agent.orchestration;

import com.bkanent.agent.client.A2aAgentClient;
import com.bkanent.agent.client.AcceptedA2aTask;
import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.agent.service.AgentPermissionService;
import com.bkanent.agent.service.A2aExecutionService;
import com.bkanent.common.agent.A2aAsyncTaskStatusResponse;
import com.bkanent.common.agent.CapabilityId;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import org.springframework.stereotype.Component;
import java.util.Map;
import java.util.Objects;

/** Query/cancel/reconnect the accepted original task; never submits a replacement invocation. */
@Component
public class RemoteTaskReconciler {
    private final OrchestrationStore store;
    private final A2aAgentClient client;
    private final AgentPermissionService permissions;
    private final A2aExecutionService execution;
    public RemoteTaskReconciler(OrchestrationStore store, A2aAgentClient client,
                                AgentPermissionService permissions, A2aExecutionService execution) {
        this.store = store; this.client = client; this.permissions = permissions; this.execution = execution;
    }
    private com.bkanent.agent.security.AgentRagCredentialLeaseStore credentials;
    @org.springframework.beans.factory.annotation.Autowired
    public void setCredentials(com.bkanent.agent.security.AgentRagCredentialLeaseStore credentials) { this.credentials = credentials; }

    public OrchestrationStore.Invocation reconcile(String runId, String callId, String userId, boolean cancel) {
        return access(runId, callId, userId, cancel, false);
    }

    /** 活动原运行的连接恢复只观察原任务，不抢原 worker 的终态写入权。 */
    public void observe(String runId, String callId, String userId) {
        if (AgentAuthorizationScope.current() == null)
            throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        access(runId, callId, userId, false, true);
    }

    private OrchestrationStore.Invocation access(String runId, String callId, String userId,
                                                  boolean cancel, boolean observeOnly) {
        store.assertOwner(runId, userId);
        var entry = AgentAuthorizationScope.current();
        // 当前控制入口已独立绑定原 run；不能从进程旧缓存覆盖它，也不能恢复旧凭据。
        try (var ignored = credentials == null || entry != null ? (AutoCloseable) () -> { }
                : credentials.openLease(runId, userId)) {
            if (credentials != null) credentials.credentials(userId);
            var result = reconcileAuthenticated(runId, callId, userId, cancel, observeOnly);
            if (credentials != null) credentials.credentials(userId);
            return result;
        } catch (RuntimeException exception) { throw exception; }
        catch (Exception exception) { throw new IllegalStateException("credential scope cleanup failed"); }
    }

    private OrchestrationStore.Invocation reconcileAuthenticated(String runId, String callId, String userId,
                                                                 boolean cancel, boolean observeOnly) {
        var invocation = store.find(runId, callId);
        if (invocation == null) throw new IllegalArgumentException("call not found");
        if (java.util.Set.of("COMPLETED", "REJECTED").contains(invocation.status())
                || invocation.remoteAssociation() == null) return invocation;
        var accepted = store.read(invocation.remoteAssociation(), AcceptedA2aTask.class);
        if (!userId.equals(String.valueOf(accepted.request().structuredContext().get("userId"))))
            throw new IllegalStateException("remote call owner mismatch");
        boolean versioned = AgentAuthorizationScope.current() != null;
        if (versioned) requireOriginalAssociation(runId, callId, userId, invocation, accepted);
        permissions.assertCanInvokeChildAgent(accepted.descriptor(), accepted.request());
        client.restoreAsyncTask(accepted.descriptor(), accepted.remoteTaskId(), accepted.request());

        A2aAsyncTaskStatusResponse status;
        if (versioned) {
            // 首先取得真实原任务状态；原终态不允许被取消，恢复不发送新业务请求。
            status = checkedStatus(accepted);
            if (!terminal(status.status())) {
                if (cancel) status = execution.cancelOriginalTask(accepted.descriptor(), accepted.request(), accepted.remoteTaskId());
                else if (client.supportsStreaming(accepted.descriptor(), accepted.request()))
                    status = execution.reconnectOriginalTask(accepted.descriptor(), accepted.request(), accepted.remoteTaskId());
                requireStatusAssociation(accepted, status);
            }
        } else {
            if (cancel) client.cancelAsyncTask(accepted.descriptor(), accepted.remoteTaskId());
            status = execution.queryChildAsyncTaskStatus(accepted.descriptor(), accepted.remoteTaskId());
        }
        if (!observeOnly && terminal(status.status())) {
            String result = status.result() == null ? store.json(Map.of("status", status.status(),
                    "errorCode", status.errorCode() == null ? "" : status.errorCode(),
                    "errorMessage", status.errorMessage() == null ? "" : status.errorMessage())) : store.json(status.result());
            store.completeRemoteIfPending(runId, callId, invocation.remoteAssociation(), result);
        }
        return store.find(runId, callId);
    }

    public void assertOriginalTarget(String runId, String callId, String actor) {
        store.assertOwner(runId, actor);
        var invocation = store.find(runId, callId);
        if (invocation == null) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        if (java.util.Set.of("COMPLETED", "REJECTED").contains(invocation.status())) return;
        if (invocation.remoteAssociation() == null) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        var accepted = store.read(invocation.remoteAssociation(), AcceptedA2aTask.class);
        requireOriginalAssociation(runId, callId, actor, invocation, accepted);
        if (!actor.equals(String.valueOf(accepted.request().structuredContext().get("userId"))))
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        permissions.assertCanInvokeChildAgent(accepted.descriptor(), accepted.request());
    }

    private A2aAsyncTaskStatusResponse checkedStatus(AcceptedA2aTask accepted) {
        var status = execution.queryChildAsyncTaskStatus(accepted.descriptor(), accepted.remoteTaskId());
        requireStatusAssociation(accepted, status);
        return status;
    }

    private static boolean terminal(String status) {
        return AsyncRunStatus.terminal(status) || "REJECTED".equals(status);
    }

    private static void requireStatusAssociation(AcceptedA2aTask accepted, A2aAsyncTaskStatusResponse status) {
        var request = accepted.request();
        if (status == null || !Objects.equals(request.sessionId(), status.sessionId())
                || !Objects.equals(request.taskId(), status.taskId())
                || !Objects.equals(accepted.descriptor().agentId(), status.agentId())
                || !Objects.equals(accepted.remoteTaskId(), status.asyncTaskId()))
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
    }

    private void requireOriginalAssociation(String runId, String callId, String actor,
                                            OrchestrationStore.Invocation invocation, AcceptedA2aTask accepted) {
        var entry = AgentAuthorizationScope.current();
        entry.requireActor(actor);
        entry.requireRunAssociation();
        var original = store.originalRequest(runId);
        var request = accepted.request();
        var context = entry.session().context();
        String child;
        try {
            child = "call-" + java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest((runId + "\u0000" + callId).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
        // 原授权服务签名、持久调用、真实官方远端 ID 与本次控制必须是同一个原元组。
        if (!Objects.equals(runId, context.runId()) || !Objects.equals(original.sessionId(), context.sessionId())
                || !Objects.equals(actor, original.userId()) || !Objects.equals(runId, request.parentTaskId())
                || !Objects.equals(original.sessionId(), request.sessionId()) || !Objects.equals(child, request.taskId())
                || !Objects.equals(child, accepted.remoteTaskId()) || !Objects.equals(callId, request.idempotencyKey())
                || !Objects.equals("supervisor-agent", request.sourceAgentId())
                || !Objects.equals(accepted.descriptor().agentId(), request.targetAgentId())
                || !Objects.equals(invocation.capabilityId(), CapabilityId.a2a(accepted.descriptor().agentId()).value()))
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
    }
}
