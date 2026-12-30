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
import static org.mockito.Mockito.verifyNoMoreInteractions;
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
    void existingMarketingDraftReadRoleAndExplicitSkillDoNotCreateMissingA2aCapability() throws Exception {
        var properties=new com.bkanent.agent.config.AgentAuthorizationProperties();
        properties.setEnabled(true);
        // 现行受管配置只有此 local 映射，即便启用其余已审基础 A2A 仍未登记营销委派。
        properties.setCapabilityPermissions(Map.of("local:milvusKnowledgeSearch","agent.rag.search"));
        properties.setBaselineCapabilities(Set.of("a2a:listing-agent","a2a:interview-agent","a2a:platform-operations-agent"));
        var descriptor=new RegisteredAgentDescriptor("marketing-agent","http://127.0.0.1:1",
                "/.well-known/agent.json","/a2a",AgentRuntimeType.ALIBABA_A2A,AgentDescriptorSource.DISCOVERED_CARD,null,Map.of());
        var role=new com.bkanent.agent.service.AgentPermissionService(null,null);
        role.setAuthorizationProperties(properties);
        var authority=java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var actual=new com.bkanent.agent.authorization.LocalDraftBoundAuthorization(authority,"123","marketing-read-only-session",
                List.of("listing.read","marketing.content.read.own"),Map.of("BROKER",41L,"ORG_STORE",8L,"COMPANY",50L));
        var client=new OfficialA2aAgentClient(null,url->{throw new AssertionError("marketing network must remain closed");},properties);
        var child=new AgentTaskInvokeRequest("marketing-read-only-session","child","run","trace","supervisor-agent","marketing-agent",null,null,
                "仅生成文案，不创建业务稿",Map.of("userId","123"),List.of(),List.of(),"json","request",false,
                new com.bkanent.common.agent.SkillSelection("marketing-draft","1",
                "41e1839c2c05f7da16443addb23531d690e2b39379ca270fa5dbfdd01b5ea195","marketing"));
        try(var ignored=actual.open("run","request","a".repeat(64))){
            assertThat(role.canInvokeChildAgent("123",descriptor)).isFalse();
            assertThatThrownBy(()->client.invoke(descriptor,child)).isInstanceOfSatisfying(
                com.bkanent.common.authz.AuthzException.class,e->assertThat(e.code()).isEqualTo(com.bkanent.common.authz.AuthzErrorCode.PERMISSION_DENIED));
        }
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

    @Test
    void restoreOriginalAcceptedAssociationDoesNotRepublishAndRejectsRealDifferences() throws Exception {
        A2AClient remote = mock(A2AClient.class);
        var working = new Task("old-task", "ctx", new TaskStatus(TaskState.WORKING),
                List.of(), List.of(), Map.of());
        when(remote.sendMessage(any())).thenReturn(new SendMessageResponse(null, working));
        when(remote.getTask("old-task")).thenReturn(new GetTaskResponse(null, working));
        var mapper = new ObjectMapper();
        var client = new OfficialA2aAgentClient(new OfficialA2aResponseNormalizer(mapper), ignored -> remote);
        var descriptor = descriptor();
        var request = request();
        List<AcceptedA2aTask> publications = new ArrayList<>();
        client.watchAcceptedTasks(request, publications::add);
        client.submitAsync(descriptor, request);
        assertThat(publications).hasSize(1);
        var accepted = mapper.readValue(mapper.writeValueAsString(publications.get(0)), AcceptedA2aTask.class);
        client.restoreAsyncTask(accepted.descriptor(), accepted.remoteTaskId(), accepted.request());
        assertThat(publications).containsExactly(new AcceptedA2aTask(descriptor, "old-task", request));
        assertThat(client.queryAsyncStatus(descriptor, "old-task").status()).isEqualTo("RUNNING");

        var changedJson = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.valueToTree(accepted.request());
        changedJson.put("instruction", "different original input");
        var changedRequest = mapper.treeToValue(changedJson, AgentTaskInvokeRequest.class);
        assertThatThrownBy(() -> client.restoreAsyncTask(descriptor, "old-task", changedRequest))
                .isInstanceOf(IllegalStateException.class).hasMessage("REMOTE_TASK_ASSOCIATION_CONFLICT");
        assertThatThrownBy(() -> client.restoreAsyncTask(
                withEndpointAndVersion("http://127.0.0.1:10000/a2a", "2"), "old-task", request))
                .isInstanceOf(IllegalStateException.class).hasMessage("REMOTE_TASK_ASSOCIATION_CONFLICT");
        assertThat(publications).hasSize(1);
        assertThat(client.queryAsyncStatus(descriptor, "old-task").taskId()).isEqualTo(request.taskId());
        verify(remote).sendMessage(any());
        verify(remote, org.mockito.Mockito.times(2)).getTask("old-task");

        // 冷启动时仅恢复已确认的绑定，即使同一发送观察器还在，也不生成第二份接受记录。
        var restarted = new OfficialA2aAgentClient(new OfficialA2aResponseNormalizer(mapper), ignored -> remote);
        restarted.watchAcceptedTasks(request, publications::add);
        restarted.restoreAsyncTask(accepted.descriptor(), accepted.remoteTaskId(), accepted.request());
        assertThat(publications).hasSize(1);
        assertThat(restarted.queryAsyncStatus(descriptor, "old-task").status()).isEqualTo("RUNNING");
        verify(remote).sendMessage(any());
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

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value = AuthzErrorCode.class, names = {"EXPIRED", "CONTEXT_CONFLICT"})
    void silentVersionedStreamStopsWhenItsOriginalScopeIsInvalidated(AuthzErrorCode code) throws Exception {
        A2AClient sdk = mock(A2AClient.class);
        var properties = mock(com.bkanent.agent.config.AgentAuthorizationProperties.class);
        when(properties.isEnabled()).thenReturn(true);
        when(properties.operationForCapability("a2a:listing-agent")).thenReturn("listing.read");
        when(properties.getCallerService()).thenReturn("agent-service");
        when(properties.getKeyId()).thenReturn("isolated-test");
        when(properties.signingKey()).thenReturn(java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair().getPrivate());
        var entry = mock(com.bkanent.agent.authorization.AgentAuthorizationScope.Entry.class);
        var authorization = mock(com.bkanent.common.authz.AuthorizationSession.class);
        var context = mock(com.bkanent.common.authz.AuthorizationContext.class);
        when(entry.session()).thenReturn(authorization);
        when(authorization.context()).thenReturn(context);
        when(context.actorId()).thenReturn("1");
        when(context.runHardDeadlineEpochSecond()).thenReturn(1800000000L);
        when(authorization.freshness()).thenReturn(mock(com.bkanent.common.authz.AuthzFreshness.class));
        var invalid = new java.util.concurrent.atomic.AtomicBoolean();
        var checks = new java.util.concurrent.atomic.AtomicInteger();
        var waiting = new java.util.concurrent.CountDownLatch(1);
        doAnswer(inv -> {
            if (invalid.get()) throw new AuthzException(code);
            // authenticate、当前事件验核、无后续事件时等待线程的第三次本地验核。
            if (checks.incrementAndGet() >= 3) waiting.countDown();
            return null;
        }).when(entry).requireRunAssociation();
        var late = new java.util.concurrent.atomic.AtomicReference<java.util.function.Consumer<io.a2a.spec.StreamingEventKind>>();
        doAnswer(inv -> {
            java.util.function.Consumer<io.a2a.spec.StreamingEventKind> consumer = inv.getArgument(1);
            late.set(consumer);
            consumer.accept(new Task("original-remote", "ctx", new TaskStatus(TaskState.WORKING),
                    List.of(), List.of(), Map.of()));
            // 受控SDK替身保留原任务工作事件，故意没有终态、错误或断连通知。
            return null;
        }).when(sdk).sendStreamingMessage(any(), any(), any(), any());
        var client = new OfficialA2aAgentClient(new OfficialA2aResponseNormalizer(new ObjectMapper()), ignored -> sdk, properties);
        var events = new java.util.concurrent.CopyOnWriteArrayList<ChildAgentStreamEvent>();
        var accepted = new java.util.concurrent.CopyOnWriteArrayList<AcceptedA2aTask>();
        var request = request();
        client.watchAcceptedTasks(request, accepted::add);
        var worker = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var original = worker.submit(() -> {
                try (var ignored = com.bkanent.agent.authorization.AgentAuthorizationScope.open(entry)) {
                    return client.stream(descriptor(), request, events::add);
                }
            });
            assertThat(waiting.await(3, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            invalid.set(true);
            assertThatThrownBy(() -> original.get(3, java.util.concurrent.TimeUnit.SECONDS))
                    .isInstanceOf(java.util.concurrent.ExecutionException.class).satisfies(failure ->
                            assertThat(failure.getCause()).isInstanceOfSatisfying(AuthzException.class,
                                    auth -> assertThat(auth.code()).isEqualTo(code)));
            // 失效后的迟到原事件不再产生正文、结果或第二份原接受记录。
            late.get().accept(new Task("original-remote", "ctx", new TaskStatus(TaskState.COMPLETED),
                    List.of(), List.of(), Map.of()));
            assertThat(accepted).containsExactly(new AcceptedA2aTask(descriptor(), "original-remote", request));
            assertThat(events).hasSize(1).allSatisfy(event -> assertThat(event.terminal()).isFalse());
            verify(sdk).sendStreamingMessage(any(), any(), any(), any());
            verifyNoMoreInteractions(sdk);
        } finally { worker.shutdownNow(); }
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

    @Test
    void resubscriptionUsesOnlyAcceptedTaskAndRejectsForeignEvent() throws Exception {
        A2AClient sdk = mock(A2AClient.class);
        OfficialA2aAgentClient client = new OfficialA2aAgentClient(new OfficialA2aResponseNormalizer(new ObjectMapper()), url -> sdk);
        var descriptor = descriptor(); var request = request();
        client.restoreAsyncTask(descriptor, "remote-task-1", request);
        doAnswer(call -> {
            @SuppressWarnings("unchecked")
            java.util.function.Consumer<io.a2a.spec.StreamingEventKind> events = call.getArgument(2);
            events.accept(new TaskStatusUpdateEvent("remote-task-1", new TaskStatus(TaskState.WORKING),
                    "context-1", false, Map.of()));
            return null;
        }).when(sdk).resubscribeToTask(any(), any(), any(), any(), any());
        assertThat(client.resubscribeAsyncTask(descriptor, "remote-task-1", 500)).isTrue();
        var params = ArgumentCaptor.forClass(io.a2a.spec.TaskIdParams.class);
        verify(sdk).resubscribeToTask(any(), params.capture(), any(), any(), any());
        assertThat(params.getValue().id()).isEqualTo("remote-task-1");
        verify(sdk, never()).sendMessage(any());
        verify(sdk, never()).sendStreamingMessage(any(), any(), any(), any());
        doAnswer(call -> {
            @SuppressWarnings("unchecked")
            java.util.function.Consumer<io.a2a.spec.StreamingEventKind> events = call.getArgument(2);
            events.accept(new TaskStatusUpdateEvent("unrelated", new TaskStatus(TaskState.WORKING),
                    "context-1", false, Map.of()));
            return null;
        }).when(sdk).resubscribeToTask(any(), any(), any(), any(), any());
        assertThatThrownBy(() -> client.resubscribeAsyncTask(descriptor, "remote-task-1", 500))
                .isInstanceOf(AuthzException.class);
        assertThatThrownBy(() -> client.resubscribeAsyncTask(descriptor, "missing", 500))
                .isInstanceOf(IllegalStateException.class);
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
