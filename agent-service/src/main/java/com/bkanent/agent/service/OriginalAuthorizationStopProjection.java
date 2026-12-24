package com.bkanent.agent.service;

import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.agent.client.AcceptedA2aTask;
import com.bkanent.agent.graph.official.ApprovalResumeClaimStore;
import com.bkanent.agent.model.distributed.SupervisorWorkflowView;
import com.bkanent.agent.orchestration.OriginalAuthorizationStop;
import com.bkanent.agent.orchestration.OrchestrationStore;
import com.bkanent.agent.workflow.SupervisorWorkflowState;
import com.bkanent.common.agent.ApprovalStatus;
import com.bkanent.common.agent.CapabilityId;
import com.bkanent.common.authz.*;
import org.springframework.stereotype.Component;

import java.util.*;

/** 只读原执行停止投影。旧checkpoint、审批、原已接受任务及业务结果不改写。 */
@Component
public class OriginalAuthorizationStopProjection {
    private final OrchestrationStore store;
    private final ApprovalResumeClaimStore claims;

    public OriginalAuthorizationStopProjection(OrchestrationStore store, ApprovalResumeClaimStore claims) {
        this.store = store;
        this.claims = claims;
    }

    public SupervisorWorkflowView project(String actor, SupervisorWorkflowState state, SupervisorWorkflowView base) {
        if (!Set.of("RUNNING", "WAITING_USER_APPROVAL", "FAILED").contains(base.workflowStatus())) return base;
        var entry = AgentAuthorizationScope.current();
        if (entry == null) return base;
        // 诊断只在当前已验证的本人原工作查询中生成，不能从历史任务或错误记录补授权。
        entry.requireActor(actor);
        if (!Objects.equals(actor, state.userId())) throw conflict();
        var current = entry.session().snapshot();
        if (!Objects.equals(actor, current.actorId())) throw conflict();
        String session = store.existingSession(state.taskId(), actor);
        if (session == null) return base;
        if (!Objects.equals(session, state.sessionId())) throw conflict();

        var calls = store.invocations(state.taskId());
        var stops = new ArrayList<OriginalAuthorizationStop>();
        var candidates = new ArrayList<OrchestrationStore.Invocation>();
        for (var call : calls) {
            if (!"OUTCOME_UNKNOWN".equals(call.status()) || call.authorizationStop() == null) continue;
            var stop = store.read(call.authorizationStop(), OriginalAuthorizationStop.class);
            if (!Objects.equals(actor, stop.actorId()) || !Objects.equals(session, stop.sessionId())
                    || !Objects.equals(state.taskId(), stop.runId()) || call.result() != null
                    || !sameOriginalRemote(call, actor, session)) throw conflict();
            stops.add(stop); candidates.add(call);
        }
        if (stops.isEmpty()) return base;

        // 真正的后续待办不被旧调用错误覆盖；只隐藏有原审批准确证据、已获准派发的旧待办。
        var pending = state.pendingApproval();
        boolean approvalConfirmed = false;
        for (int i = 0; i < stops.size(); i++) {
            var stop = stops.get(i);
            if (confirmedApproval(state, stop) && (pending == null || originalPendingCall(state, stop, candidates.get(i))))
                approvalConfirmed = true;
        }
        if (pending != null && !approvalConfirmed) return base;

        var removed = new TreeSet<String>();
        var errors = new TreeSet<String>();
        for (var stop : stops) {
            errors.add(stop.errorCode());
            // 仅从当前真实签名快照与原有效作用域比较；没有更高修订时不能猜具体撤回权限。
            if (current.permissionRevision() > stop.permissionRevision())
                stop.priorPermissionCodes().stream().filter(code -> !current.permissions().contains(code))
                        .filter(code -> !AuthzOperationPolicy.isBaseline(code)).forEach(removed::add);
        }
        String description = removed.isEmpty()
                ? "原执行授权已失效，当前无法确证具体撤回权限。"
                : "原执行授权已失效，当前已不再具备原授权：" + String.join("、", removed) + "。";
        description += "原下游调用已受理，结果未知，未重新发送。";
        var metadata = new LinkedHashMap<>(base.orchestration());
        metadata.put("checkpointStatus", base.workflowStatus());
        metadata.put("errorCode", "OUTCOME_UNKNOWN");
        metadata.put("authorizationStop", Map.of("kind", "AUTHORIZATION_INVALIDATED",
                "approvalConfirmed", approvalConfirmed, "revokedPermissionCodes", List.copyOf(removed),
                "authorizationErrors", List.copyOf(errors), "originalCallOutcome", "OUTCOME_UNKNOWN"));
        // 这里只投影权威原调用状态；不读取或回显原参数、原远端关联、凭据或未知结果。
        metadata.put("calls", calls.stream().filter(call -> !"control:continue_input".equals(call.capabilityId()))
                .map(call -> Map.of("callId", call.callId(), "capabilityId", call.capabilityId(), "status", call.status())).toList());
        return new SupervisorWorkflowView(base.sessionId(), base.taskId(), base.traceId(), "FAILED",
                base.selectedAgentId(), base.handoffHistory(), base.artifactIds(), null,
                base.latestApprovalDecision(), base.latestAgentResponse(), description, metadata);
    }

    private boolean sameOriginalRemote(OrchestrationStore.Invocation call, String actor, String session) {
        if (call.remoteAssociation() == null || !call.capabilityId().startsWith("a2a:")) return false;
        var original = store.read(call.remoteAssociation(), AcceptedA2aTask.class);
        var request = original.request();
        return request != null && request.structuredContext() != null && original.descriptor() != null
                && Objects.equals(actor, request.structuredContext().get("userId"))
                && Objects.equals(session, request.sessionId()) && Objects.equals(call.runId(), request.parentTaskId())
                && Objects.equals(call.callId(), request.idempotencyKey())
                && Objects.equals("supervisor-agent", request.sourceAgentId())
                && Objects.equals(original.descriptor().agentId(), request.targetAgentId())
                && Objects.equals(call.capabilityId(), CapabilityId.a2a(original.descriptor().agentId()).value())
                && Objects.equals(request.taskId(), original.remoteTaskId()) && original.remoteTaskId() != null;
    }

    private boolean confirmedApproval(SupervisorWorkflowState state, OriginalAuthorizationStop stop) {
        if (stop.approvalId() == null || stop.approvalVersion() == null || stop.approvalSubjectHash() == null)
            return false;
        var binding = claims.binding(stop.approvalId());
        if (binding == null || !Objects.equals(state.taskId(), binding.taskId())
                || !Objects.equals(state.sessionId(), binding.sessionId()) || !Objects.equals(stop.approvalVersion(), binding.version())
                || !Objects.equals(stop.approvalSubjectHash(), binding.subjectHash())
                || binding.decisionHash() == null || !binding.decisionHash().matches("[a-f0-9]{64}")) return false;
        var decision = state.latestApprovalDecision();
        // 捕获证据来自通过原版本/主体/决定校验后实际派发；旧快照不齐时不构造一份新的决定。
        return decision == null || Objects.equals(stop.approvalId(), decision.approvalId())
                && decision.status() == ApprovalStatus.APPROVED && Objects.equals(state.userId(), decision.reviewerId());
    }

    private boolean originalPendingCall(SupervisorWorkflowState state, OriginalAuthorizationStop stop,
                                        OrchestrationStore.Invocation call) {
        var pending = state.pendingApproval();
        if (!Objects.equals(stop.approvalId(), pending.approvalId())
                || !Objects.equals(stop.approvalVersion(), pending.subjectVersion())
                || !Objects.equals(stop.approvalSubjectHash(), pending.subjectId())
                || !Objects.equals(state.taskId(), pending.taskId()) || !Objects.equals(state.sessionId(), pending.sessionId())
                || pending.payload() == null || !(pending.payload().get("calls") instanceof List<?> facts)) return false;
        return facts.stream().filter(fact -> fact instanceof Map<?,?> item
                && Objects.equals(call.callId(), item.get("callId"))
                && Objects.equals(call.capabilityId(), item.get("capabilityId"))
                && Objects.equals(call.argumentsHash(), item.get("argumentsHash"))).count() == 1;
    }

    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }
}
