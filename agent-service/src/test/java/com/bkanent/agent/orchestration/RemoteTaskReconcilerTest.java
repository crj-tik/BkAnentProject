package com.bkanent.agent.orchestration;

import com.bkanent.agent.client.A2aAgentClient;
import com.bkanent.agent.client.AcceptedA2aTask;
import com.bkanent.agent.model.distributed.SupervisorTaskRequest;
import com.bkanent.agent.registry.*;
import com.bkanent.agent.service.A2aExecutionService;
import com.bkanent.agent.service.AgentPermissionService;
import com.bkanent.common.agent.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class RemoteTaskReconcilerTest {
    @Test
    void persistedAssociationRestoresOriginalEndpointAndOnlyQueriesOrCancels() throws Exception {
        var store = OrchestrationStoreTest.database(new ObjectMapper());
        store.register("run", new SupervisorTaskRequest("session", "1", "run", "trace", "find", Map.of(), "api", false));
        store.prepare("run", "call", "a2a:listing-agent", "{}");
        store.claim("run", "call");
        var descriptor = new RegisteredAgentDescriptor("listing-agent", "http://old", "/card", "/a2a",
                AgentRuntimeType.ALIBABA_A2A, AgentDescriptorSource.STATIC_CONFIG, null, Map.of());
        var request = new AgentTaskInvokeRequest("session", "child", "run", "trace", "supervisor-agent", "listing-agent",
                null, null, "find", Map.of("userId", "1"), List.of(), List.of(), "json", "call", false);
        store.unknown("run", "call");
        // An accepted task can arrive after the caller's deadline. Keep that original association.
        store.remoteAccepted("run", "call", new AcceptedA2aTask(descriptor, "remote", request));
        var client = mock(A2aAgentClient.class);
        var execution = mock(A2aExecutionService.class);
        var permission = mock(AgentPermissionService.class);
        when(execution.queryChildAsyncTaskStatus(descriptor, "remote"))
                .thenReturn(new A2aAsyncTaskStatusResponse("session", "child", "listing-agent", "remote", "COMPLETED", null, null, null, "trace"));
        var restarted = new RemoteTaskReconciler(store, client, permission, execution);
        assertThat(restarted.reconcile("run", "call", "1", true).status()).isEqualTo("COMPLETED");
        verify(client).restoreAsyncTask(descriptor, "remote", request);
        verify(client).cancelAsyncTask(descriptor, "remote");
        verifyNoMoreInteractions(client);
        restarted.reconcile("run", "call", "1", false);
        verify(execution, times(1)).queryChildAsyncTaskStatus(descriptor, "remote");
        assertThatThrownBy(() -> restarted.reconcile("run", "call", "2", false)).hasMessage("CONTINUATION_OWNER_MISMATCH");
    }

    @Test
    void currentBoundOwnerObservesOnlyOriginalRemoteAndKeepsCompletedReceipt() throws Exception {
        var store = OrchestrationStoreTest.database(new ObjectMapper());
        store.register("run", new SupervisorTaskRequest("session", "1", "run", "trace", "find", Map.of(), "api", true));
        store.prepare("run", "call", "a2a:listing-agent", "{}"); store.claim("run", "call");
        String child = "call-" + java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest("run\u0000call".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        var descriptor = new RegisteredAgentDescriptor("listing-agent", "http://old", "/card", "/a2a",
                AgentRuntimeType.ALIBABA_A2A, AgentDescriptorSource.STATIC_CONFIG, null, Map.of());
        var request = new AgentTaskInvokeRequest("session", child, "run", "trace", "supervisor-agent", "listing-agent",
                null, null, "find", Map.of("userId", "1"), List.of(), List.of(), "json", "call", true);
        var accepted = new AcceptedA2aTask(descriptor, child, request);
        store.remoteAccepted("run", "call", accepted);
        var client = mock(A2aAgentClient.class); var execution = mock(A2aExecutionService.class);
        var permissions = mock(AgentPermissionService.class);
        var reconciler = new RemoteTaskReconciler(store, client, permissions, execution);
        var entry = mock(com.bkanent.agent.authorization.AgentAuthorizationScope.Entry.class);
        var session = mock(com.bkanent.common.authz.AuthorizationSession.class);
        var context = mock(com.bkanent.common.authz.AuthorizationContext.class);
        when(entry.session()).thenReturn(session); when(session.context()).thenReturn(context);
        when(context.runId()).thenReturn("run"); when(context.sessionId()).thenReturn("session");
        when(client.supportsStreaming(descriptor, request)).thenReturn(true);
        var running = new A2aAsyncTaskStatusResponse("session", child, "listing-agent", child, "RUNNING", null, null, null, "trace");
        var done = new A2aAsyncTaskStatusResponse("session", child, "listing-agent", child, "COMPLETED", null, null, null, "trace");
        when(execution.queryChildAsyncTaskStatus(descriptor, child)).thenReturn(running, done);
        when(execution.reconnectOriginalTask(descriptor, request, child)).thenReturn(running);
        try (var ignored = com.bkanent.agent.authorization.AgentAuthorizationScope.open(entry)) {
            reconciler.assertOriginalTarget("run", "call", "1");
            reconciler.observe("run", "call", "1");
            assertThat(store.find("run", "call").status()).isEqualTo("EXECUTING");
            verify(execution).reconnectOriginalTask(descriptor, request, child);
            reconciler.reconcile("run", "call", "1", true);
            assertThat(store.find("run", "call").status()).isEqualTo("COMPLETED");
            String original = store.find("run", "call").result();
            store.completeRemoteIfPending("run", "call", store.json(accepted), "late conflicting result");
            assertThat(store.find("run", "call").result()).isEqualTo(original);
            verify(execution, never()).cancelOriginalTask(any(), any(), anyString());
            verify(client, never()).submitAsync(any(), any());

            store.prepare("run", "other", "a2a:listing-agent", "{}"); store.claim("run", "other");
            store.remoteAccepted("run", "other", accepted);
            assertThatThrownBy(() -> reconciler.assertOriginalTarget("run", "other", "1"))
                    .isInstanceOf(com.bkanent.common.authz.AuthzException.class);
            verify(client, times(2)).restoreAsyncTask(descriptor, child, request);
        }
    }

    @Test
    void currentOriginalCancellationUsesSameRemoteAndOnlyItsConfirmedStatus() throws Exception {
        var store = OrchestrationStoreTest.database(new ObjectMapper());
        store.register("run", new SupervisorTaskRequest("session", "1", "run", "trace", "find", Map.of(), "api", true));
        store.prepare("run", "call", "a2a:listing-agent", "{}"); store.claim("run", "call");
        String child = "call-" + java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest("run\u0000call".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        var descriptor = new RegisteredAgentDescriptor("listing-agent", "http://old", "/card", "/a2a",
                AgentRuntimeType.ALIBABA_A2A, AgentDescriptorSource.STATIC_CONFIG, null, Map.of());
        var request = new AgentTaskInvokeRequest("session", child, "run", "trace", "supervisor-agent", "listing-agent",
                null, null, "find", Map.of("userId", "1"), List.of(), List.of(), "json", "call", true);
        store.remoteAccepted("run", "call", new AcceptedA2aTask(descriptor, child, request));
        var client = mock(A2aAgentClient.class); var execution = mock(A2aExecutionService.class);
        var entry = mock(com.bkanent.agent.authorization.AgentAuthorizationScope.Entry.class);
        var session = mock(com.bkanent.common.authz.AuthorizationSession.class);
        var context = mock(com.bkanent.common.authz.AuthorizationContext.class);
        when(entry.session()).thenReturn(session); when(session.context()).thenReturn(context);
        when(context.runId()).thenReturn("run"); when(context.sessionId()).thenReturn("session");
        when(execution.queryChildAsyncTaskStatus(descriptor, child))
                .thenReturn(new A2aAsyncTaskStatusResponse("session", child, "listing-agent", child, "RUNNING", null, null, null, "trace"));
        when(execution.cancelOriginalTask(descriptor, request, child))
                .thenReturn(new A2aAsyncTaskStatusResponse("session", child, "listing-agent", child, "CANCELLED", null, null, null, "trace"));
        var reconciler = new RemoteTaskReconciler(store, client, mock(AgentPermissionService.class), execution);
        try (var ignored = com.bkanent.agent.authorization.AgentAuthorizationScope.open(entry)) {
            assertThat(reconciler.reconcile("run", "call", "1", true).result()).contains("CANCELLED");
            reconciler.reconcile("run", "call", "1", true);
            verify(execution, times(1)).cancelOriginalTask(descriptor, request, child);
            verify(client, never()).submitAsync(any(), any());
        }
    }

    @Test
    void missingRemoteAssociationDoesNotSubmitOrGuessAnEndpoint() throws Exception {
        var store = OrchestrationStoreTest.database(new ObjectMapper());
        store.register("run", new SupervisorTaskRequest("session", "1", "run", "trace", "find", Map.of(), "api", false));
        store.prepare("run", "call", "a2a:listing-agent", "{}");
        store.unknown("run", "call");
        var client = mock(A2aAgentClient.class);
        var execution = mock(A2aExecutionService.class);
        var reconciler = new RemoteTaskReconciler(store, client, mock(AgentPermissionService.class), execution);
        assertThat(reconciler.reconcile("run", "call", "1", false).status()).isEqualTo("OUTCOME_UNKNOWN");
        verifyNoInteractions(client, execution);
    }
}
