package com.bkanent.agent.client;

import com.bkanent.agent.registry.AgentDescriptorSource;
import com.bkanent.agent.registry.AgentRuntimeType;
import com.bkanent.agent.registry.RegisteredAgentDescriptor;
import com.bkanent.common.agent.AgentCard;
import com.bkanent.common.agent.AgentTaskInvokeRequest;
import com.bkanent.common.agent.AgentTaskInvokeResponse;
import com.bkanent.common.agent.DurableMemoryExportDirective;
import com.bkanent.common.memory.MemoryContextKey;
import com.bkanent.common.memory.MemoryExportRef;
import com.bkanent.common.memory.MemoryIndexState;
import com.bkanent.common.memory.MemoryRevision;
import com.bkanent.common.memory.MemoryScope;
import com.bkanent.common.memory.MemoryShareGrant;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.a2a.client.A2AClient;
import io.a2a.spec.Artifact;
import io.a2a.spec.DataPart;
import io.a2a.spec.GetTaskResponse;
import io.a2a.spec.MessageSendParams;
import io.a2a.spec.SendMessageResponse;
import io.a2a.spec.Task;
import io.a2a.spec.TaskArtifactUpdateEvent;
import io.a2a.spec.TaskState;
import io.a2a.spec.TaskStatus;
import io.a2a.spec.TaskStatusUpdateEvent;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.never;
import org.mockito.ArgumentCaptor;

class OfficialA2aAgentClientTest {

    @Test
    void baselineA2aCapabilitiesResolveToSignedOperationsOnlyWhenExplicitlyRegistered() {
        var properties = new com.bkanent.agent.config.AgentAuthorizationProperties();
        assertThat(properties.operationForCapability("a2a:listing-agent")).isNull();
        assertThat(properties.operationForCapability("a2a:platform-operations-agent")).isNull();
        assertThat(properties.operationForCapability("a2a:interview-agent")).isNull();

        properties.setBaselineCapabilities(Set.of("a2a:listing-agent", "a2a:platform-operations-agent", "a2a:interview-agent"));

        assertThat(properties.operationForCapability("a2a:listing-agent")).isEqualTo("listing.read");
        assertThat(properties.operationForCapability("a2a:platform-operations-agent")).isEqualTo("agent.chat.use");
        assertThat(properties.permissionForCapability("a2a:listing-agent")).isNull();
        assertThat(properties.operationForCapability("a2a:interview-agent")).isEqualTo("interview.initiate");
        assertThat(properties.permissionForCapability("a2a:interview-agent")).isNull();
        assertThat(properties.operationForCapability("a2a:unregistered-agent")).isNull();
    }

    @Test
    void restrictedCapabilityStillResolvesOnlyFromItsExplicitPermissionMapping() {
        var properties = new com.bkanent.agent.config.AgentAuthorizationProperties();
        properties.setCapabilityPermissions(Map.of("local:milvusKnowledgeSearch", "agent.rag.search"));

        assertThat(properties.operationForCapability("local:milvusKnowledgeSearch")).isEqualTo("agent.rag.search");
        assertThat(properties.operationForCapability("local:unregisteredTool")).isNull();
    }

    @Test
    void platformCapabilityRequiresItsExactPermissionBeforeTransport() {
        var session = mock(com.bkanent.common.authz.AuthorizationSession.class);
        var request = new AgentTaskInvokeRequest("session", "task", "run", "trace", "supervisor-agent",
                "platform-operations-agent", null, null, "复盘", Map.of("platformCapability", "review"),
                List.of(), List.of(), "json", "call", false);
        org.mockito.Mockito.doThrow(new AuthzException(AuthzErrorCode.PERMISSION_DENIED))
                .when(session).requirePermission("agent.workflow.invoke.platform-operations.review");
        assertThatThrownBy(() -> OfficialA2aAgentClient.requirePlatformCapability(session, request))
                .isInstanceOf(AuthzException.class)
                .satisfies(failure -> assertThat(((AuthzException) failure).code()).isEqualTo(AuthzErrorCode.PERMISSION_DENIED));
        verify(session).requirePermission("agent.workflow.invoke.platform-operations.review");
    }

    @Test
    void consolidatedOperationsAgentUsesItsSingleServiceAudience() {
        var platform = new RegisteredAgentDescriptor("platform-operations-agent", "http://platform:9010",
                "/.well-known/agent.json", "/a2a", AgentRuntimeType.ALIBABA_A2A,
                AgentDescriptorSource.STATIC_CONFIG, null, Map.of());
        assertThat(OfficialA2aAgentClient.audienceFor(platform)).isEqualTo("platform-operations-service");
        var retired = new RegisteredAgentDescriptor("knowledge-agent", "http://old:9015",
                "/.well-known/agent.json", "/a2a", AgentRuntimeType.ALIBABA_A2A,
                AgentDescriptorSource.STATIC_CONFIG, null, Map.of());
        assertThatThrownBy(() -> OfficialA2aAgentClient.audienceFor(retired))
                .isInstanceOf(com.bkanent.common.rag.RagException.class);
    }

    @Test
    void versionedA2aDoesNotUseModelStructuredUserAsAnAuthenticationFallback() {
        A2AClient remote = mock(A2AClient.class);
        var properties = new com.bkanent.agent.config.AgentAuthorizationProperties();
        properties.setEnabled(true);
        OfficialA2aAgentClient client = new OfficialA2aAgentClient(
                new OfficialA2aResponseNormalizer(new ObjectMapper()), ignored -> remote, properties);
        AgentTaskInvokeRequest modelSuppliedIdentity = new AgentTaskInvokeRequest(
                "session-1", "task-1", "parent-1", "trace-1", "supervisor-agent", "listing-agent",
                "listing.search", "listing", "find listings", Map.of("userId", "999"),
                List.of(), List.of(), "json", "idem-1", true);

        assertThatThrownBy(() -> client.invoke(descriptor(), modelSuppliedIdentity))
                .isInstanceOf(AuthzException.class)
                .satisfies(failure -> assertThat(((AuthzException) failure).code())
                        .isEqualTo(AuthzErrorCode.AUTHENTICATION_REQUIRED));
        org.mockito.Mockito.verifyNoInteractions(remote);
    }

    @Test
    void acceptedTaskObserverReceivesOriginalIdentityAndEndpoint() throws Exception {
        A2AClient remote = mock(A2AClient.class);
        Task task = new Task("accepted", "ctx", new TaskStatus(TaskState.WORKING), List.of(), List.of(), Map.of());
        when(remote.sendMessage(any())).thenReturn(new SendMessageResponse(null, task));
        var client = new OfficialA2aAgentClient(new OfficialA2aResponseNormalizer(new ObjectMapper()), ignored -> remote);
        List<AcceptedA2aTask> facts = new ArrayList<>();
        client.watchAcceptedTasks(request(), facts::add);
        client.submitAsync(descriptor(), request());
        assertThat(facts).containsExactly(new AcceptedA2aTask(descriptor(), "accepted", request()));
        client.unwatchAcceptedTasks(request());
    }

    @Test
    void refreshesNewCallsButKeepsAcceptedTaskOnOriginalEndpoint() throws Exception {
        A2AClient original = mock(A2AClient.class);
        A2AClient updated = mock(A2AClient.class);
        Task accepted = new Task("remote-address", "ctx", new TaskStatus(TaskState.WORKING),
                List.of(), List.of(), Map.of());
        Task completed = new Task("remote-new", "ctx", new TaskStatus(TaskState.COMPLETED),
                List.of(), List.of(), Map.of());
        when(original.sendMessage(any())).thenReturn(new SendMessageResponse(null, accepted));
        when(original.getTask("remote-address")).thenReturn(new GetTaskResponse(null, accepted));
        when(updated.sendMessage(any())).thenReturn(new SendMessageResponse(null, completed));
        List<String> created = new ArrayList<>();
        OfficialA2aAgentClient client = new OfficialA2aAgentClient(
                new OfficialA2aResponseNormalizer(new ObjectMapper()), endpoint -> {
                    created.add(endpoint);
                    return endpoint.contains("9999") ? original : updated;
                });
        RegisteredAgentDescriptor changed = withEndpointAndVersion("http://localhost:10000/a2a", "2");

        client.submitAsync(descriptor(), request());
        client.invoke(changed, request());
        client.queryAsyncStatus(changed, "remote-address");
        client.cancelAsyncTask(changed, "remote-address");

        assertThat(created).containsExactly("http://127.0.0.1:9999/a2a", "http://localhost:10000/a2a");
        verify(original).getTask("remote-address");
        verify(original).cancelTask("remote-address");
        verify(updated, never()).getTask("remote-address");
    }

    @Test
    void versionChangeRebuildsClientAndRestartCanRestoreAcceptedAddress() throws Exception {
        A2AClient remote = mock(A2AClient.class);
        Task task = new Task("old-task", "ctx", new TaskStatus(TaskState.WORKING),
                List.of(), List.of(), Map.of());
        when(remote.sendMessage(any())).thenReturn(new SendMessageResponse(null, task));
        when(remote.getTask("old-task")).thenReturn(new GetTaskResponse(null, task));
        List<String> created = new ArrayList<>();
        OfficialA2aAgentClient client = new OfficialA2aAgentClient(
                new OfficialA2aResponseNormalizer(new ObjectMapper()), endpoint -> {
                    created.add(endpoint);
                    return remote;
                });
        client.invoke(descriptor(), request());
        client.invoke(withEndpointAndVersion("http://127.0.0.1:9999/a2a", "2"), request());
        assertThat(created).hasSize(2);
        OfficialA2aAgentClient restarted = new OfficialA2aAgentClient(
                new OfficialA2aResponseNormalizer(new ObjectMapper()), ignored -> remote);
        restarted.restoreAsyncTask(descriptor(), "old-task", request());
        assertThat(restarted.queryAsyncStatus(withEndpointAndVersion("http://localhost:10000/a2a", "3"),
                "old-task").status()).isEqualTo("RUNNING");
    }

    private RegisteredAgentDescriptor withEndpointAndVersion(String endpoint, String version) {
        RegisteredAgentDescriptor old = descriptor();
        AgentCard card = old.agentCard();
        return new RegisteredAgentDescriptor(old.agentId(), old.baseUrl(), old.agentCardPath(), old.a2aPath(),
                old.runtimeType(), old.source(), new AgentCard(card.agentId(), card.name(), card.description(), version,
                card.supportedSkills(), card.supportedDomains(), card.supportsStreaming(), card.supportsAsyncTask(),
                endpoint, card.inputModes(), card.outputModes()), old.metadata());
    }

    @Test
    void requestsStructuredOutputFromOfficialSubAgent() throws Exception {
        A2AClient a2aClient = mock(A2AClient.class);
        Task task = new Task(
                "remote-task-modes", "context-1", new TaskStatus(TaskState.COMPLETED),
                List.of(), List.of(), Map.of());
        when(a2aClient.sendMessage(any())).thenReturn(new SendMessageResponse(null, task));
        OfficialA2aAgentClient client = new OfficialA2aAgentClient(
                new OfficialA2aResponseNormalizer(new ObjectMapper()), ignored -> a2aClient);

        client.invoke(descriptor(), request());

        ArgumentCaptor<MessageSendParams> captor = ArgumentCaptor.forClass(MessageSendParams.class);
        verify(a2aClient).sendMessage(captor.capture());
        assertThat(captor.getValue().configuration().acceptedOutputModes())
                .contains("text", "application/json");
    }

    @Test
    void sendsExportDirectiveInOfficialSupervisorTransportMetadata() throws Exception {
        A2AClient remote = mock(A2AClient.class);
        Task task = new Task("remote-task-export", "context-1", new TaskStatus(TaskState.WORKING),
                List.of(), List.of(), Map.of());
        when(remote.sendMessage(any())).thenReturn(new SendMessageResponse(null, task));
        OfficialA2aAgentClient client = new OfficialA2aAgentClient(
                new OfficialA2aResponseNormalizer(new ObjectMapper()), ignored -> remote);
        var from = java.time.Instant.parse("2026-10-21T00:00:00Z");
        DurableMemoryExportDirective directive = new DurableMemoryExportDirective("grant-1",
                new MemoryScope(MemoryScope.Kind.SESSION_SHARED, null, null, "session-1"), null,
                "listing-review", List.of(new MemoryShareGrant.Participant("listing", "listing-agent", "conversation-1")),
                List.of(MemoryShareGrant.Projection.DURABLE_EXPORT), List.of("result"), false,
                from, from.plusSeconds(3600));
        AgentTaskInvokeRequest original = request();
        AgentTaskInvokeRequest withDirective = new AgentTaskInvokeRequest(
                original.sessionId(), original.taskId(), original.parentTaskId(), original.traceId(),
                original.sourceAgentId(), original.targetAgentId(), original.intent(), original.domain(),
                original.instruction(), original.structuredContext(), original.artifactIds(), original.constraints(),
                original.expectedOutput(), original.idempotencyKey(), original.stream(), original.skillSelection(), directive);

        client.submitAsync(descriptor(), withDirective);

        ArgumentCaptor<MessageSendParams> captor = ArgumentCaptor.forClass(MessageSendParams.class);
        verify(remote).sendMessage(captor.capture());
        @SuppressWarnings("unchecked")
        Map<String, Object> supervisor = (Map<String, Object>) captor.getValue().metadata().get("supervisor");
        assertThat(supervisor.get("memoryExport")).isEqualTo(directive);
        assertThat(captor.getValue().metadata()).doesNotContainKey("memoryExport");
    }

    @Test
    void syncStreamingAndAsyncResultsUseTheSameNormalizedContract() throws Exception {
        A2AClient a2aClient = mock(A2AClient.class);
        OfficialA2aAgentClient client = new OfficialA2aAgentClient(
                new OfficialA2aResponseNormalizer(new ObjectMapper()), ignored -> a2aClient);
        RegisteredAgentDescriptor descriptor = descriptor();
        AgentTaskInvokeRequest request = request();
        Artifact artifact = artifact();
        Task task = new Task(
                "remote-task-1", "context-1", new TaskStatus(TaskState.COMPLETED),
                List.of(artifact), List.of(), Map.of());
        when(a2aClient.sendMessage(any())).thenReturn(
                new SendMessageResponse(null, task),
                new SendMessageResponse(null, task));
        when(a2aClient.getTask("remote-task-1")).thenReturn(new GetTaskResponse(null, task));
        doAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            java.util.function.Consumer<io.a2a.spec.StreamingEventKind> consumer = invocation.getArgument(1);
            consumer.accept(new TaskArtifactUpdateEvent(
                    "remote-task-1", artifact, "context-1", false, true, Map.of()));
            consumer.accept(new TaskStatusUpdateEvent(
                    "remote-task-1", new TaskStatus(TaskState.COMPLETED), "context-1", true, Map.of()));
            return null;
        }).when(a2aClient).sendStreamingMessage(any(), any(), any(), any());

        AgentTaskInvokeResponse sync = client.invoke(descriptor, request);
        AgentTaskInvokeResponse streaming = client.stream(descriptor, request, ignored -> {
        });
        client.submitAsync(descriptor, request);
        AgentTaskInvokeResponse async = client.queryAsyncStatus(descriptor, "remote-task-1").result();

        assertThat(sync).isNotNull();
        assertThat(streaming).isNotNull();
        assertThat(async).isNotNull();
        assertThat(List.of(sync, streaming, async))
                .allSatisfy(response -> {
                    assertThat(response.taskId()).isEqualTo("task-1");
                    assertThat(response.status()).isEqualTo("COMPLETED");
                    assertThat(response.structuredOutput()).containsEntry("remoteTaskId", "remote-task-1");
                    assertThat(response.artifactIds()).containsExactly("remote-artifact-1");
                    assertThat(response.structuredOutput()).containsEntry("exportState", "COMMITTED")
                            .containsEntry("memoryIndexState", "INDEX_PENDING");
                    assertThat(response.memoryExport()).isNotNull();
                });
    }

    @Test
    void streamingTerminalResponseContainsStructuredDataAndRemoteTaskId() throws Exception {
        A2AClient a2aClient = mock(A2AClient.class);
        OfficialA2aAgentClient client = new OfficialA2aAgentClient(
                new OfficialA2aResponseNormalizer(new ObjectMapper()), ignored -> a2aClient);
        Artifact artifact = artifact();
        doAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            java.util.function.Consumer<io.a2a.spec.StreamingEventKind> consumer = invocation.getArgument(1);
            consumer.accept(new TaskArtifactUpdateEvent(
                    "remote-task-2", artifact, "context-1", false, true, Map.of()));
            consumer.accept(new TaskStatusUpdateEvent(
                    "remote-task-2", new TaskStatus(TaskState.COMPLETED), "context-1", true, Map.of()));
            return null;
        }).when(a2aClient).sendStreamingMessage(any(), any(), any(), any());

        List<ChildAgentStreamEvent> events = new ArrayList<>();
        AgentTaskInvokeResponse response = client.stream(descriptor(), request(), events::add);

        assertThat(response.structuredOutput()).containsEntry("remoteTaskId", "remote-task-2");
        assertThat(response.structuredOutput()).containsEntry("contentType", "listing");
        assertThat(events).anySatisfy(event -> {
            assertThat(event.terminal()).isTrue();
            assertThat(event.result()).isSameAs(response);
        });
    }

    @Test
    void interviewWorkingTaskAndStatusUseSameFixedStageWithoutRemoteStatusText() throws Exception {
        A2AClient a2aClient = mock(A2AClient.class);
        var client = new OfficialA2aAgentClient(new OfficialA2aResponseNormalizer(new ObjectMapper()), ignored -> a2aClient);
        var descriptor = new RegisteredAgentDescriptor("interview-agent", "http://127.0.0.1:9999",
                "/.well-known/agent.json", "/a2a", AgentRuntimeType.ALIBABA_A2A, AgentDescriptorSource.DISCOVERED_CARD,
                new AgentCard("interview-agent", "interview-agent", "interview", "1.0.0", List.of(),
                        List.of("interview"), true, true, "http://127.0.0.1:9999/a2a", List.of("text"),
                        List.of("text", "application/json")), Map.of());
        var request = new AgentTaskInvokeRequest("session-1", "task-1", "parent-1", "trace-1",
                "supervisor-agent", "interview-agent", "interview.initiate", "interview", "打开本人访谈",
                Map.of(), List.of(), List.of(), "json", "idem-1", true);
        var message = new io.a2a.spec.Message.Builder().role(io.a2a.spec.Message.Role.AGENT)
                .parts(List.of(new io.a2a.spec.TextPart("普通远端状态文本"))).build();
        var working = new TaskStatus(TaskState.WORKING, message, java.time.LocalDateTime.of(2026, 1, 1, 0, 0));
        var terminal = new Artifact("interview-result", "interview", "访谈结果",
                List.of(new DataPart(Map.of("contentType", "interview", "status", "IN_PROGRESS"))),
                Map.of("terminal", true));
        doAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            java.util.function.Consumer<io.a2a.spec.StreamingEventKind> consumer = invocation.getArgument(1);
            consumer.accept(new Task("interview-remote", "context-1", working, List.of(), List.of(), Map.of()));
            consumer.accept(new TaskStatusUpdateEvent("interview-remote", working, "context-1", false, Map.of()));
            consumer.accept(new TaskArtifactUpdateEvent("interview-remote", terminal, "context-1", false, true, Map.of()));
            consumer.accept(new TaskStatusUpdateEvent("interview-remote", new TaskStatus(TaskState.COMPLETED),
                    "context-1", true, Map.of()));
            return null;
        }).when(a2aClient).sendStreamingMessage(any(), any(), any(), any());

        var events = new ArrayList<ChildAgentStreamEvent>();
        var response = client.stream(descriptor, request, events::add);
        assertThat(events.stream().filter(event -> "agent.progress".equals(event.eventType())
                        && "RUNNING".equals(event.metadata().get("status"))).toList())
                .hasSize(2).allSatisfy(event -> assertThat(event.content()).isEqualTo("访谈处理中"));
        assertThat(events.stream().filter(event -> "agent.progress".equals(event.eventType())
                        && "COMPLETED".equals(event.metadata().get("status"))).toList())
                .singleElement().satisfies(event -> assertThat(event.content()).isNotEqualTo("访谈处理中"));
        assertThat(response.structuredOutput()).containsEntry("contentType", "interview")
                .containsEntry("status", "IN_PROGRESS");
        assertThat(events).anySatisfy(event -> {
            assertThat(event.terminal()).isTrue();
            assertThat(event.result()).isSameAs(response);
        });
    }

    private Artifact artifact() {
        MemoryRevision version = new MemoryRevision(3, "a".repeat(64), "memory.export.v2");
        MemoryExportRef ref = new MemoryExportRef("export-1",
                new MemoryContextKey("7", "listing", "listing-agent", "conversation-1"), version);
        return new Artifact(
                "remote-artifact-1", "listing", "listing result",
                List.of(new DataPart(Map.of("contentType", "listing", "listingCount", 2))),
                Map.of("terminal", true, "memoryRefs", List.of(ref), "exportState", "COMMITTED",
                        "memoryVersion", version, "memoryIndexState", MemoryIndexState.INDEX_PENDING.name()));
    }

    private RegisteredAgentDescriptor descriptor() {
        return new RegisteredAgentDescriptor(
                "listing-agent", "http://127.0.0.1:9999", "/.well-known/agent.json", "/a2a",
                AgentRuntimeType.ALIBABA_A2A, AgentDescriptorSource.DISCOVERED_CARD,
                new AgentCard("listing-agent", "listing-agent", "listing", "1.0.0", List.of(),
                        List.of("listing"), true, true, "http://127.0.0.1:9999/a2a",
                        List.of("text"), List.of("text", "application/json")), java.util.Map.of());
    }

    private AgentTaskInvokeRequest request() {
        return new AgentTaskInvokeRequest(
                "session-1", "task-1", "parent-1", "trace-1", "supervisor-agent", "listing-agent",
                "listing.search", "listing", "find listings", Map.of("keyword", "浦东"),
                List.of(), List.of(), "json", "idem-1", true);
    }
}
