package com.bkanent.agent.orchestration;

import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.agent.client.AcceptedA2aTask;
import com.bkanent.agent.graph.official.ApprovalResumeClaimStore;
import com.bkanent.agent.model.distributed.SupervisorTaskRequest;
import com.bkanent.agent.model.distributed.SupervisorWorkflowView;
import com.bkanent.agent.registry.*;
import com.bkanent.agent.service.OriginalAuthorizationStopProjection;
import com.bkanent.agent.workflow.SupervisorWorkflowState;
import com.bkanent.common.agent.*;
import com.bkanent.common.authz.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class OriginalAuthorizationStopProjectionTest {
    private static final String SUBJECT = "a".repeat(64);
    private static final String REMOVED = "interview.report.generate";
    private static final String KEPT = "interview.asset.submit";

    @Test
    void stoppedCurrentOwnerSeesExactMissingPermissionAndOnlyOriginalApprovedPendingIsCleared() throws Exception {
        var store = OrchestrationStoreTest.database(new ObjectMapper());
        var claims = mock(ApprovalResumeClaimStore.class);
        var projector = new OriginalAuthorizationStopProjection(store, claims);
        store.register("run", new SupervisorTaskRequest("session", "1", "run", "trace", "find", Map.of(), "api", true));
        store.prepare("run", "call", "a2a:interview-agent", "{}"); store.claim("run", "call");
        var request = new AgentTaskInvokeRequest("session", "remote", "run", "trace", "supervisor-agent",
                "interview-agent", null, null, "fixture", Map.of("userId","1"), List.of(), List.of(), "json", "call", true);
        var accepted = new AcceptedA2aTask(new RegisteredAgentDescriptor("interview-agent", "http://localhost",
                "/card", "/a2a", AgentRuntimeType.ALIBABA_A2A, AgentDescriptorSource.STATIC_CONFIG, null, Map.of()), "remote", request);
        store.remoteAccepted("run", "call", accepted);
        var pending = pending("approved", store.find("run","call").argumentsHash());
        var decision = new ApprovalDecision("approved", ApprovalStatus.APPROVED, "1", null, null, "trace");
        var previous = mock(AgentAuthorizationScope.Entry.class);
        var prior = mock(AuthorizationSession.class);
        var priorContext = mock(AuthorizationContext.class);
        var priorSnapshot = mock(AuthorizationSnapshot.class);
        when(previous.session()).thenReturn(prior);
        when(prior.state()).thenReturn(AuthorizationLocalState.DIRTY);
        when(prior.context()).thenReturn(priorContext); when(prior.snapshot()).thenReturn(priorSnapshot);
        when(priorContext.actorId()).thenReturn("1"); when(priorContext.runId()).thenReturn("run"); when(priorContext.sessionId()).thenReturn("session");
        when(priorContext.permissionRevision()).thenReturn(7L);
        when(priorSnapshot.actorId()).thenReturn("1"); when(priorSnapshot.permissionRevision()).thenReturn(7L);
        when(priorSnapshot.permissions()).thenReturn(List.of(REMOVED,KEPT));
        when(prior.allowedOperations()).thenReturn(List.of("interview.initiate", REMOVED, KEPT));
        try (var ignored = AgentAuthorizationScope.open(previous)) {
            var stop = OriginalAuthorizationStop.capture("1", "run", "session", pending, new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT));
            assertThat(stop).isNotNull();
            store.unknownAfterAuthorizationStop("run", "call", stop);
            assertThat(OriginalAuthorizationStop.capture("2", "run", "session", pending, new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT))).isNull();
            assertThat(OriginalAuthorizationStop.capture("1", "run", "session", pending, new IllegalStateException("unrelated failure"))).isNull();
        }
        when(claims.binding("approved")).thenReturn(new ApprovalResumeClaimStore.Binding("run","session",1,SUBJECT,"b".repeat(64)));
        var current = mock(AgentAuthorizationScope.Entry.class);
        var currentAuth = mock(AuthorizationSession.class);
        var currentSnapshot = mock(AuthorizationSnapshot.class);
        when(current.session()).thenReturn(currentAuth); when(currentAuth.snapshot()).thenReturn(currentSnapshot);
        when(currentSnapshot.actorId()).thenReturn("1"); when(currentSnapshot.permissionRevision()).thenReturn(8L);
        when(currentSnapshot.permissions()).thenReturn(List.of(KEPT));
        var state = state(pending, decision);
        var base = view(state);
        try (var ignored = AgentAuthorizationScope.open(current)) {
            var projected = projector.project("1", state, base);
            assertThat(projected.workflowStatus()).isEqualTo("FAILED");
            assertThat(projected.pendingApproval()).isNull();
            assertThat(projected.latestApprovalDecision()).isEqualTo(decision);
            assertThat(projected.finalAnswer()).contains(REMOVED, "结果未知").doesNotContain(KEPT);
            assertThat(projected.orchestration()).containsEntry("errorCode","OUTCOME_UNKNOWN").containsEntry("checkpointStatus","WAITING_USER_APPROVAL");
            var diagnosis = (Map<?,?>) projected.orchestration().get("authorizationStop");
            assertThat(diagnosis.get("approvalConfirmed")).isEqualTo(true);
            assertThat(diagnosis.get("revokedPermissionCodes")).isEqualTo(List.of(REMOVED));
            assertThat(diagnosis.get("originalCallOutcome")).isEqualTo("OUTCOME_UNKNOWN");
            assertThat(projected.orchestration().get("calls")).isEqualTo(List.of(Map.of("callId","call","capabilityId","a2a:interview-agent","status","OUTCOME_UNKNOWN")));
            var another = state(pending("new-pending",store.find("run","call").argumentsHash()), decision);
            assertThat(projector.project("1",another,view(another))).isEqualTo(view(another));
            assertThatThrownBy(() -> projector.project("2",state,base)).isInstanceOf(AuthzException.class);
            when(currentSnapshot.permissionRevision()).thenReturn(7L);
            assertThat(projector.project("1",state,base).finalAnswer()).contains("无法确证").doesNotContain(REMOVED);
            when(currentSnapshot.permissionRevision()).thenReturn(8L);
            when(currentSnapshot.permissions()).thenReturn(List.of(REMOVED,KEPT));
            assertThat(projector.project("1",state,base).finalAnswer()).contains("无法确证").doesNotContain(REMOVED);
        }
        assertThat(projector.project("1",state,base)).isEqualTo(base);
        assertThat(store.find("run","call").status()).isEqualTo("OUTCOME_UNKNOWN");
        assertThat(store.find("run","call").result()).isNull();
    }

    private static ApprovalRequest pending(String id, String hash) {
        return new ApprovalRequest(id, "run", "session", "TOOL_CALL", "TOOL_BATCH", SUBJECT, 1,
                "approval","fixture", Map.of("calls",List.of(Map.of("callId","call","capabilityId","a2a:interview-agent","argumentsHash",hash))),
                "ExecuteTool","Complete","Complete",0,0,"trace");
    }
    private static SupervisorWorkflowState state(ApprovalRequest pending, ApprovalDecision decision) {
        return new SupervisorWorkflowState("session","run","trace","1","fixture",WorkflowStatus.WAITING_USER_APPROVAL,
                null,Map.of(),List.of(),List.of(),null,pending,decision,"旧检查点");
    }
    private static SupervisorWorkflowView view(SupervisorWorkflowState state) {
        return new SupervisorWorkflowView(state.sessionId(),state.taskId(),state.traceId(),state.workflowStatus().name(),
                null,List.of(),List.of(),state.pendingApproval(),state.latestApprovalDecision(),null,state.finalAnswer(),Map.of());
    }
}
