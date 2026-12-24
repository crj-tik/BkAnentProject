package com.bkanent.common.a2a;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.streaming.StreamingOutput;
import com.bkanent.common.agent.DurableMemoryExportDirective;
import com.bkanent.common.memory.MemoryContextKey;
import com.bkanent.common.memory.MemoryExportReceipt;
import com.bkanent.common.memory.MemoryExportRef;
import com.bkanent.common.memory.MemoryIndexState;
import com.bkanent.common.memory.MemoryRevision;
import com.bkanent.common.memory.MemoryScope;
import com.bkanent.common.memory.MemoryShareGrant;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.a2a.server.agentexecution.RequestContext;
import io.a2a.server.events.EventQueue;
import io.a2a.spec.Artifact;
import io.a2a.spec.DataPart;
import io.a2a.spec.Event;
import io.a2a.spec.Message;
import io.a2a.spec.MessageSendConfiguration;
import io.a2a.spec.MessageSendParams;
import io.a2a.spec.TaskArtifactUpdateEvent;
import io.a2a.spec.TaskState;
import io.a2a.spec.TaskStatusUpdateEvent;
import io.a2a.spec.TextPart;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class OfficialA2aAgentExecutorTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final A2aOutputPolicy policy = A2aOutputPolicy.structured("listing");

    @Test
    void explicitSelectionOnOldExecutorFailsBeforeAnyModelInvocation() throws Exception {
        ReactAgent agent = mockAgent("{}");
        var executor = executor(agent, objectMapper, policy);
        EventQueue queue = EventQueue.create();
        executeAuthenticated(executor, context("unsupported", Map.of("supervisor", Map.of("skillSelection",
                Map.of("name", "find", "mode", "explicit"))), List.of("text")), queue);
        assertThat(drain(queue)).anySatisfy(event -> assertThat(event).isInstanceOfSatisfying(
                TaskStatusUpdateEvent.class, status -> {
                    assertThat(status.getStatus().state()).isEqualTo(TaskState.FAILED);
                    assertThat(status.getStatus().message().getMetadata()).containsEntry("errorCode", "EXPLICIT_SKILL_UNSUPPORTED");
                }));
        org.mockito.Mockito.verify(agent, org.mockito.Mockito.never()).invoke(anyString(), any());
        queue.close();
    }

    @Test
    void incompatibleExplicitVersionFailsWithoutHintFallback() throws Exception {
        ReactAgent agent = mockAgent("{}");
        var registry = mock(com.bkanent.common.skill.core.SkillRegistry.class);
        when(registry.getByName("find")).thenReturn(com.bkanent.common.skill.SkillDefinition.builder()
                .name("find").description("find").domain("listing").version("1")
                .tools(List.of("search")).build());
        var executor = new OfficialA2aAgentExecutor(agent, objectMapper, policy, registry, "listing", List.of(), 120_000, memoryHook());
        EventQueue queue = EventQueue.create();
        executeAuthenticated(executor, context("version-mismatch", Map.of("supervisor", Map.of("skillHint", "find",
                "skillSelection", Map.of("name", "find", "mode", "explicit", "version", "2"))), List.of("text")), queue);
        assertThat(drain(queue)).anySatisfy(event -> assertThat(event).isInstanceOfSatisfying(
                TaskStatusUpdateEvent.class, status -> assertThat(status.getStatus().message().getMetadata())
                        .containsEntry("errorCode", "SKILL_VERSION_MISMATCH")));
        org.mockito.Mockito.verify(agent, org.mockito.Mockito.never()).invoke(anyString(), any());
        queue.close();
    }

    @Test
    void blockingExecutionEmitsOneStructuredTerminalArtifact() throws Exception {
        ReactAgent agent = mockAgent("{\"decision\":\"SUCCESS\",\"listingCount\":1,"
                + "\"summary\":\"找到 1 套房源\",\"nextHints\":[]}");
        OfficialA2aAgentExecutor executor = executor(agent, objectMapper, policy);
        EventQueue queue = EventQueue.create();

        executeAuthenticated(executor, context("task-sync", Map.of(), List.of("text", "application/json")), queue);
        List<Event> events = drain(queue);

        List<TaskArtifactUpdateEvent> artifacts = events.stream()
                .filter(TaskArtifactUpdateEvent.class::isInstance)
                .map(TaskArtifactUpdateEvent.class::cast)
                .toList();
        assertThat(artifacts).hasSize(1);
        Artifact artifact = artifacts.get(0).getArtifact();
        assertThat(artifact.artifactId()).isEqualTo("listing-agent:task-sync:result");
        assertThat(artifact.parts()).hasSize(2);
        assertThat(artifact.parts().get(0)).isInstanceOf(DataPart.class);
        assertThat(((DataPart) artifact.parts().get(0)).getData())
                .containsEntry("contentType", "listing")
                .containsEntry("decision", "SUCCESS");
        assertThat(artifact.parts().get(1)).isInstanceOf(TextPart.class);
        assertThat(events).anySatisfy(event -> assertThat(event).isInstanceOfSatisfying(
                TaskStatusUpdateEvent.class,
                status -> assertThat(status.getStatus().state()).isEqualTo(TaskState.COMPLETED)));
        queue.close();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"WAITING_HUMAN", "WAITING_DOMAIN", "SUCCEEDED", "FAILED"})
    void deterministicBusinessResultMapsToDistinctOfficialTaskAndArtifactWithoutCallingModel(String businessStatus) throws Exception {
        var agent = mockAgent("{}");
        var handler = mock(A2aTerminalAction.class);
        var result = objectMapper.createObjectNode().put("kind", "RESULT").put("status", businessStatus);
        result.putObject("payload").put("code", "SAFE_FAILURE");
        when(handler.handle(any())).thenReturn(result);
        var executor = new OfficialA2aAgentExecutor(agent, objectMapper, policy, null, null, List.of(), 1_000, memoryHook(), handler);
        EventQueue queue = EventQueue.create();
        try {
            executeAuthenticated(executor, context("atomic-task", Map.of(), List.of("application/json")), queue);
            List<Event> events = drain(queue);
            boolean waiting = businessStatus.startsWith("WAITING_");
            String artifactName = waiting ? "business-wait" : "result";
            TaskState expected = waiting ? TaskState.INPUT_REQUIRED : "SUCCEEDED".equals(businessStatus)
                    ? TaskState.COMPLETED : TaskState.FAILED;
            assertThat(events).hasSize(2);
            assertThat(events.get(0)).isInstanceOfSatisfying(TaskArtifactUpdateEvent.class, event -> {
                Artifact artifact = event.getArtifact();
                assertThat(artifact.name()).isEqualTo(artifactName);
                assertThat(artifact.artifactId()).isEqualTo("listing-agent:atomic-task:" + artifactName);
                assertThat(artifact.metadata()).containsExactlyEntriesOf(Map.of("terminal", !waiting));
                assertThat(artifact.parts()).singleElement().isInstanceOfSatisfying(DataPart.class,
                        part -> assertThat(part.getData()).containsEntry("status", businessStatus));
            });
            assertThat(events.get(1)).isInstanceOfSatisfying(TaskStatusUpdateEvent.class, status -> {
                assertThat(status.getStatus().state()).isEqualTo(expected);
                assertThat(status.isFinal()).isEqualTo(!waiting);
            });
            org.mockito.Mockito.verify(agent, org.mockito.Mockito.never()).invoke(anyString(), any());
        } finally {
            queue.close();
        }
    }

    @Test
    void rejectsReusedStructuredSdkTaskBeforeExecutingTheDeterministicHandler() throws Exception {
        var agent = mockAgent("{}");
        var handler = mock(A2aTerminalAction.class);
        var executor = new OfficialA2aAgentExecutor(agent, objectMapper, policy, null, null, List.of(), 1_000, memoryHook(), handler);
        String taskId = "old-atomic-task", contextId = "context-old";
        var message = new Message.Builder().role(Message.Role.USER).taskId(taskId).contextId(contextId)
                .parts(List.of(new DataPart(Map.of("workflowId", "run-1")))).build();
        var params = new MessageSendParams(message,
                new MessageSendConfiguration(List.of("application/json"), 0, null, true), Map.of());
        var task = new io.a2a.spec.Task.Builder().id(taskId).contextId(contextId)
                .status(new io.a2a.spec.TaskStatus(TaskState.INPUT_REQUIRED)).build();
        var request = new RequestContext.Builder().setTaskId(taskId).setContextId(contextId).setParams(params)
                .setTask(task).build();
        EventQueue queue = EventQueue.create();
        try {
            executeAuthenticated(executor, request, queue);
            assertThat(drain(queue)).singleElement().isInstanceOfSatisfying(TaskStatusUpdateEvent.class, status -> {
                assertThat(status.getStatus().state()).isEqualTo(TaskState.FAILED);
                assertThat(status.getStatus().message().getMetadata()).containsEntry("errorCode", "INVALID_WORKFLOW_REQUEST");
            });
            org.mockito.Mockito.verifyNoInteractions(handler);
        } finally {
            queue.close();
        }
    }

    @Test
    void terminalArtifactCarriesTrustedReceiptMetadataWithoutChangingResultContent() throws Exception {
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        MemoryRevision version = new MemoryRevision(3, "a".repeat(64), "memory.export.v2");
        MemoryExportRef ref = new MemoryExportRef("export-1",
                new MemoryContextKey("7", "listing", "listing-agent", "conversation-1"), version);
        MemoryExportReceipt receipt = new MemoryExportReceipt(List.of(ref), "COMMITTED", version,
                MemoryIndexState.INDEX_PENDING);
        A2aMemoryAgentHook hook = org.mockito.Mockito.mock(A2aMemoryAgentHook.class);
        org.mockito.Mockito.when(hook.invocation(anyString(), anyString(), any())).thenReturn(null);
        org.mockito.Mockito.when(hook.publishExport(any(), any())).thenReturn(receipt);
        ReactAgent agent = mockAgent("{\"result\":\"房源已核实\",\"summary\":\"找到有效房源\"}");
        var executor = new OfficialA2aAgentExecutor(agent, mapper, policy, null, null, List.of(), 120_000, hook);
        EventQueue queue = EventQueue.create();
        try {
            executeAuthenticated(executor, context("task-memory-receipt", Map.of("supervisor", Map.of(
                    "memoryExport", exportDirective())), List.of("text", "application/json")), queue);

            Artifact artifact = drain(queue).stream().filter(TaskArtifactUpdateEvent.class::isInstance)
                    .map(TaskArtifactUpdateEvent.class::cast).map(TaskArtifactUpdateEvent::getArtifact)
                    .findFirst().orElseThrow();
            assertThat(artifact.metadata()).containsEntry("terminal", true).containsEntry("exportState", "COMMITTED")
                    .containsEntry("memoryRefs", List.of(ref)).containsEntry("memoryIndexState", "INDEX_PENDING");
            DataPart data = (DataPart) artifact.parts().get(0);
            assertThat(data.getData()).containsEntry("result", "房源已核实").doesNotContainKeys("memoryRefs", "exportState");
            assertThat(data.getMetadata()).containsEntry("exportState", "COMMITTED")
                    .containsEntry("memoryRefs", List.of(ref));
            assertThat(((TextPart) artifact.parts().get(1)).getText()).isEqualTo("找到有效房源");
        } finally {
            hook.finish(null);
            queue.close();
        }
    }

    @Test
    void slowMemoryExportDoesNotDelayProgressAndReturnsPendingIndexState() throws Exception {
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        MemoryRevision version = new MemoryRevision(3, "a".repeat(64), "memory.export.v2");
        MemoryExportRef ref = new MemoryExportRef("export-slow",
                new MemoryContextKey("7", "listing", "listing-agent", "conversation-1"), version);
        MemoryExportReceipt receipt = new MemoryExportReceipt(List.of(ref), "COMMITTED", version,
                MemoryIndexState.INDEX_PENDING);
        A2aMemoryAgentHook hook = org.mockito.Mockito.mock(A2aMemoryAgentHook.class);
        org.mockito.Mockito.when(hook.invocation(anyString(), anyString(), any())).thenReturn(null);
        EventQueue queue = EventQueue.create();
        CountDownLatch memoryExportStarted = new CountDownLatch(1);
        AtomicReference<List<Event>> eventsWhenMemoryStarted = new AtomicReference<>();
        org.mockito.Mockito.doAnswer(invocation -> {
            eventsWhenMemoryStarted.set(drain(queue));
            memoryExportStarted.countDown();
            Thread.sleep(2_000L);
            return receipt;
        }).when(hook).publishExport(any(), any());
        ReactAgent agent = mockAgent("{\"decision\":\"SUCCESS\",\"summary\":\"完成\"}");
        when(agent.stream(anyString(), any())).thenReturn(Flux.just(
                new StreamingOutput<>("{\"decision\":\"SUCCESS\",", "llm", "listing-agent", new OverAllState()),
                new StreamingOutput<>("\"summary\":\"完成\"}", "llm", "listing-agent", new OverAllState())));
        var executor = new OfficialA2aAgentExecutor(agent, mapper, policy, null, null, List.of(), 120_000, hook);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            Future<?> execution = worker.submit(() -> executeAuthenticated(executor,
                    context("task-slow-memory", Map.of("isStreaming", true,
                            "supervisor", Map.of("memoryExport", exportDirective())),
                            List.of("text", "application/json")), queue));

            assertThat(memoryExportStarted.await(1, TimeUnit.SECONDS)).isTrue();
            List<Event> beforeExportReturned = eventsWhenMemoryStarted.get();
            List<TaskArtifactUpdateEvent> progress = beforeExportReturned.stream()
                    .filter(TaskArtifactUpdateEvent.class::isInstance)
                    .map(TaskArtifactUpdateEvent.class::cast)
                    .toList();
            assertThat(progress).hasSize(2);
            assertThat(progress).allSatisfy(event -> assertThat(event.getArtifact().metadata())
                    .containsEntry("terminal", false));
            assertThat(beforeExportReturned).noneMatch(event -> event instanceof TaskArtifactUpdateEvent artifact
                    && "listing-agent:task-slow-memory:result".equals(artifact.getArtifact().artifactId()));

            execution.get(5, TimeUnit.SECONDS);
            Artifact terminal = drain(queue).stream()
                    .filter(TaskArtifactUpdateEvent.class::isInstance)
                    .map(TaskArtifactUpdateEvent.class::cast)
                    .map(TaskArtifactUpdateEvent::getArtifact)
                    .filter(artifact -> "listing-agent:task-slow-memory:result".equals(artifact.artifactId()))
                    .findFirst().orElseThrow();
            assertThat(terminal.metadata()).containsEntry("exportState", "COMMITTED")
                    .containsEntry("memoryIndexState", "INDEX_PENDING");
            org.mockito.Mockito.verify(hook, org.mockito.Mockito.times(1)).publishExport(any(), any());
        } finally {
            worker.shutdownNow();
            queue.close();
        }
    }

    @Test
    void streamingExecutionEmitsProgressAndSingleTerminalResult() throws Exception {
        ReactAgent agent = mockAgent("{\"decision\":\"SUCCESS\",\"summary\":\"流式完成\"}");
        when(agent.stream(anyString(), any())).thenReturn(Flux.just(
                new StreamingOutput<>("{\"decision\":\"SUCCESS\",", "llm", "listing-agent", new OverAllState()),
                new StreamingOutput<>("\"summary\":\"流式完成\"}", "llm", "listing-agent", new OverAllState())));
        OfficialA2aAgentExecutor executor = executor(agent, objectMapper, policy);
        EventQueue queue = EventQueue.create();

        executeAuthenticated(executor, context("task-stream", Map.of("isStreaming", true), List.of("text", "application/json")), queue);
        List<Event> events = drain(queue);

        List<TaskArtifactUpdateEvent> artifacts = events.stream()
                .filter(TaskArtifactUpdateEvent.class::isInstance)
                .map(TaskArtifactUpdateEvent.class::cast)
                .toList();
        assertThat(artifacts).as(artifacts.stream()
                        .map(event -> event.getArtifact().artifactId()).toList().toString())
                .hasSize(3);
        assertThat(artifacts.subList(0, 2).stream().map(event -> event.getArtifact().artifactId()))
                .containsExactly("listing-agent:task-stream:progress:1", "listing-agent:task-stream:progress:2");
        assertThat(artifacts.get(2).getArtifact().artifactId()).isEqualTo("listing-agent:task-stream:result");
        assertThat(artifacts.get(2).getArtifact().parts().get(0)).isInstanceOf(DataPart.class);
        assertThat(events).anySatisfy(event -> assertThat(event).isInstanceOfSatisfying(
                TaskStatusUpdateEvent.class,
                status -> assertThat(status.getStatus().state()).isEqualTo(TaskState.COMPLETED)));
        queue.close();
    }

    @Test
    void interviewStreamingEmitsFixedStageThenExactNormalizedTerminalOnly() throws Exception {
        ReactAgent agent = mockAgent("{}");
        when(agent.name()).thenReturn("interview-agent");
        when(agent.stream(anyString(), any())).thenReturn(Flux.just(
                new StreamingOutput<>("{\"status\":\"IN_PROGRESS\",", "llm", "interview-agent", new OverAllState()),
                new StreamingOutput<>("\"summary\":\"访谈入口已确认\"}", "llm", "interview-agent", new OverAllState())));
        var executor = executor(agent, objectMapper, A2aOutputPolicy.structured("interview"));
        var queue = EventQueue.create();

        executeAuthenticated(executor, context("interview-stream", Map.of("isStreaming", true),
                List.of("text", "application/json")), queue);
        var events = drain(queue);
        var statuses = events.stream().filter(TaskStatusUpdateEvent.class::isInstance)
                .map(TaskStatusUpdateEvent.class::cast).toList();
        assertThat(statuses).extracting(status -> status.getStatus().state())
                .containsExactly(TaskState.WORKING, TaskState.COMPLETED);
        assertThat(statuses.get(0).getStatus().message().getParts()).singleElement()
                .isInstanceOfSatisfying(TextPart.class, text -> assertThat(text.getText()).isEqualTo("访谈处理中"));
        var artifacts = events.stream().filter(TaskArtifactUpdateEvent.class::isInstance)
                .map(TaskArtifactUpdateEvent.class::cast).toList();
        assertThat(artifacts).singleElement().satisfies(event -> {
            assertThat(event.getArtifact().metadata()).containsEntry("terminal", true);
            assertThat(event.getArtifact().parts().get(0)).isInstanceOfSatisfying(DataPart.class,
                    part -> assertThat(part.getData()).containsEntry("status", "IN_PROGRESS")
                            .containsEntry("summary", "访谈入口已确认"));
        });
        queue.close();
    }

    @Test
    void interviewRevocationDoesNotEmitTerminalOrModelTextAfterFixedStage() throws Exception {
        var valid = new java.util.concurrent.atomic.AtomicBoolean(true);
        var agent = mockAgent("{}");
        when(agent.name()).thenReturn("interview-agent");
        when(agent.stream(anyString(), any())).thenReturn(Flux.defer(() -> {
            valid.set(false);
            return Flux.just(new StreamingOutput<>("合成访谈结果", "llm", "interview-agent", new OverAllState()));
        }));
        var executor = executor(agent, objectMapper, A2aOutputPolicy.structured("interview"));
        var queue = EventQueue.create();
        try (var ignored = A2aCredentialContext.open(testLease("interview-revoked", () -> {
            if (!valid.get()) throw new com.bkanent.common.rag.RagException(com.bkanent.common.rag.RagErrorCode.AUTHENTICATION_FAILED);
        }))) {
            executor.execute(context("interview-revoked", Map.of("isStreaming", true), List.of("text")), queue);
        }
        var events = drain(queue);
        assertThat(events).noneMatch(TaskArtifactUpdateEvent.class::isInstance);
        var statuses = events.stream().filter(TaskStatusUpdateEvent.class::isInstance)
                .map(TaskStatusUpdateEvent.class::cast).toList();
        assertThat(statuses).extracting(status -> status.getStatus().state())
                .containsExactly(TaskState.WORKING, TaskState.FAILED);
        assertThat(statuses.get(0).getStatus().message().getParts()).singleElement()
                .isInstanceOfSatisfying(TextPart.class, text -> assertThat(text.getText()).isEqualTo("访谈处理中"));
        assertThat(statuses.get(1).getStatus().message().getParts()).singleElement()
                .isInstanceOfSatisfying(TextPart.class, text -> assertThat(text.getText())
                        .isEqualTo("AUTHENTICATION_FAILED: Authentication is no longer valid"));
        queue.close();
    }

    @Test
    void invalidJsonFailsWithoutCompletedResult() throws Exception {
        ReactAgent agent = mockAgent("not-json");
        OfficialA2aAgentExecutor executor = executor(agent, objectMapper, policy);
        EventQueue queue = EventQueue.create();

        executeAuthenticated(executor, context("task-invalid", Map.of(), List.of("text", "application/json")), queue);
        List<Event> events = drain(queue);

        assertThat(events).noneMatch(TaskArtifactUpdateEvent.class::isInstance);
        assertThat(events).anySatisfy(event -> assertThat(event).isInstanceOfSatisfying(
                TaskStatusUpdateEvent.class,
                status -> assertThat(status.getStatus().state()).isEqualTo(TaskState.FAILED)));
        queue.close();
    }

    @Test
    void cancellationWinsOverLateAgentCompletion() throws Exception {
        ReactAgent agent = mockAgent("{\"decision\":\"SUCCESS\"}");
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            started.countDown();
            release.await(5, TimeUnit.SECONDS);
            return Optional.of(new OverAllState(Map.of("output", new org.springframework.ai.chat.messages.AssistantMessage(
                    "{\"decision\":\"SUCCESS\"}"))));
        }).when(agent).invoke(anyString(), any());
        OfficialA2aAgentExecutor executor = executor(agent, objectMapper, policy);
        EventQueue queue = EventQueue.create();
        RequestContext context = context("task-cancel", Map.of(), List.of("text", "application/json"));
        ExecutorService worker = Executors.newSingleThreadExecutor();
        Future<?> future = worker.submit(() -> executeAuthenticated(executor, context, queue));

        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        try (var ignored = A2aCredentialContext.open(testLease(context.getTaskId(), () -> { }))) {
            executor.cancel(context, queue);
        }
        release.countDown();
        future.get(5, TimeUnit.SECONDS);
        worker.shutdownNow();

        List<Event> events = drain(queue);
        assertThat(events).noneMatch(event -> event instanceof TaskStatusUpdateEvent status
                && status.getStatus().state() == TaskState.COMPLETED);
        assertThat(events).anySatisfy(event -> assertThat(event).isInstanceOfSatisfying(
                TaskStatusUpdateEvent.class,
                status -> assertThat(status.getStatus().state()).isEqualTo(TaskState.CANCELED)));
        queue.close();
    }

    @Test
    void neverEndingStreamTimesOutAndDisposesSubscription() throws Exception {
        ReactAgent agent = mockAgent("{}");
        var disposed = new java.util.concurrent.atomic.AtomicBoolean();
        when(agent.stream(anyString(), any())).thenReturn(Flux.<com.alibaba.cloud.ai.graph.NodeOutput>never().doOnCancel(() -> disposed.set(true)));
        var executor = new OfficialA2aAgentExecutor(agent, objectMapper, policy, null, null, List.of(), 30, memoryHook());
        EventQueue queue = EventQueue.create();
        executeAuthenticated(executor, context("stream-timeout", Map.of("isStreaming", true), List.of("text")), queue);
        assertThat(disposed).isTrue();
        List<Event> events = drain(queue);
        assertThat(events).filteredOn(event -> event instanceof TaskStatusUpdateEvent status && status.getStatus().state() == TaskState.FAILED)
                .singleElement().isInstanceOfSatisfying(TaskStatusUpdateEvent.class,
                        status -> assertThat(status.getStatus().message().getMetadata()).containsEntry("errorCode", "EXECUTION_TIMEOUT"));
        assertThat(events).noneMatch(event -> event instanceof TaskStatusUpdateEvent status && status.getStatus().state() == TaskState.COMPLETED);
        queue.close();
    }

    private static A2aCredentialContext.Lease testLease(String task, Runnable validator) {
        return new A2aCredentialContext.Lease(new com.bkanent.common.rag.A2aBeaconBinding(1, "rpc", "agent-service",
                "listing-master-service", "7", "message/send", "0".repeat(64), task),
                com.bkanent.common.rag.RagCredentialContext.beacon("opaque-test"),
                java.time.Instant.now().getEpochSecond() + 300, validator);
    }
    private void executeAuthenticated(OfficialA2aAgentExecutor executor, RequestContext context, EventQueue queue) {
        try (var ignored = A2aCredentialContext.open(testLease(context.getTaskId(), () -> { }))) {
            executor.execute(context, queue);
        }
    }

    private DurableMemoryExportDirective exportDirective() {
        var from = java.time.Instant.parse("2026-10-21T00:00:00Z");
        return new DurableMemoryExportDirective("grant-1",
                new MemoryScope(MemoryScope.Kind.SESSION_SHARED, null, null, "session-1"), null,
                "listing-review", List.of(new MemoryShareGrant.Participant("supervisor", "supervisor-agent", "conversation-1")),
                List.of(MemoryShareGrant.Projection.DURABLE_EXPORT), List.of("result"), false,
                from, from.plusSeconds(3600));
    }

    @Test
    void missingAuthenticationFailsBeforeModelOrTaskEvents() throws Exception {
        var agent = mockAgent("{}");
        var queue = EventQueue.create();
        var executor = executor(agent, objectMapper, policy);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> executor.execute(context("no-auth", Map.of(), List.of("text")), queue))
                .isInstanceOf(com.bkanent.common.rag.RagException.class);
        assertThat(drain(queue)).isEmpty();
        org.mockito.Mockito.verify(agent, org.mockito.Mockito.never()).invoke(anyString(), any());
        queue.close();
    }

    @Test
    void revokedCredentialsSuppressFinalResultAndKeepAuthenticationError() throws Exception {
        var valid = new java.util.concurrent.atomic.AtomicBoolean(true);
        var agent = mockAgent("{}");
        doAnswer(invocation -> {
            valid.set(false);
            return Optional.of(new OverAllState(Map.of("output", new org.springframework.ai.chat.messages.AssistantMessage("{}"))));
        }).when(agent).invoke(anyString(), any());
        var executor = executor(agent, objectMapper, policy);
        var queue = EventQueue.create();
        try (var ignored = A2aCredentialContext.open(testLease("revoked", () -> {
            if (!valid.get()) throw new com.bkanent.common.rag.RagException(com.bkanent.common.rag.RagErrorCode.AUTHENTICATION_FAILED);
        }))) {
            executor.execute(context("revoked", Map.of("threadId", "spoofed"), List.of("application/json")), queue);
        }
        var events = drain(queue);
        assertThat(events).noneMatch(TaskArtifactUpdateEvent.class::isInstance);
        List<TaskStatusUpdateEvent> statuses = events.stream().filter(TaskStatusUpdateEvent.class::isInstance)
                .map(TaskStatusUpdateEvent.class::cast).toList();
        assertThat(statuses).extracting(status -> status.getStatus().state())
                .containsExactly(TaskState.WORKING, TaskState.FAILED);
        assertThat(statuses.get(0).getStatus().message()).isNull();
        TaskStatusUpdateEvent failed = statuses.get(1);
        assertThat(failed.isFinal()).isTrue();
        assertThat(failed.getStatus().message()).isNotNull();
        assertThat(failed.getStatus().message().getMetadata()).containsEntry("errorCode", "AUTHENTICATION_FAILED");
        assertThat(failed.getStatus().message().getParts()).singleElement().isInstanceOfSatisfying(TextPart.class,
                text -> assertThat(text.getText()).isEqualTo("AUTHENTICATION_FAILED: Authentication is no longer valid")
                        .doesNotContain("{}", "opaque-test"));
        queue.close();
    }

    @Test
    void streamingRevocationKeepsAuthenticationErrorWithoutProgressOrFinalBody() throws Exception {
        var valid = new java.util.concurrent.atomic.AtomicBoolean(true);
        var agent = mockAgent("{}");
        when(agent.stream(anyString(), any())).thenReturn(Flux.defer(() -> {
            valid.set(false);
            return Flux.just(new StreamingOutput<>("private-model-body", "llm", "listing-agent", new OverAllState()));
        }));
        var executor = executor(agent, objectMapper, policy);
        var queue = EventQueue.create();
        try (var ignored = A2aCredentialContext.open(testLease("stream-revoked", () -> {
            if (!valid.get()) throw new com.bkanent.common.rag.RagException(com.bkanent.common.rag.RagErrorCode.AUTHENTICATION_FAILED);
        }))) {
            executor.execute(context("stream-revoked", Map.of("isStreaming", true), List.of("text")), queue);
        }
        var events = drain(queue);
        assertThat(events).noneMatch(TaskArtifactUpdateEvent.class::isInstance);
        List<TaskStatusUpdateEvent> statuses = events.stream().filter(TaskStatusUpdateEvent.class::isInstance)
                .map(TaskStatusUpdateEvent.class::cast).toList();
        assertThat(statuses).extracting(status -> status.getStatus().state()).containsExactly(TaskState.WORKING, TaskState.FAILED);
        var failed = statuses.get(1);
        assertThat(failed.isFinal()).isTrue();
        assertThat(failed.getStatus().message()).isNotNull();
        assertThat(failed.getStatus().message().getMetadata()).containsEntry("errorCode", "AUTHENTICATION_FAILED");
        assertThat(failed.getStatus().message().getParts()).singleElement().isInstanceOfSatisfying(TextPart.class,
                text -> assertThat(text.getText()).isEqualTo("AUTHENTICATION_FAILED: Authentication is no longer valid")
                        .doesNotContain("private-model-body", "opaque-test"));
        queue.close();
    }

    @Test
    void ordinaryStreamingFailureKeepsExecutionFailureWithoutProviderText() throws Exception {
        var agent = mockAgent("{}");
        when(agent.stream(anyString(), any())).thenReturn(Flux.error(new IllegalStateException("private-provider-body")));
        var executor = executor(agent, objectMapper, policy);
        var queue = EventQueue.create();
        executeAuthenticated(executor, context("stream-provider-error", Map.of("isStreaming", true), List.of("text")), queue);
        var events = drain(queue);
        assertThat(events).noneMatch(TaskArtifactUpdateEvent.class::isInstance);
        assertThat(events.stream().filter(TaskStatusUpdateEvent.class::isInstance).map(TaskStatusUpdateEvent.class::cast)
                .filter(status -> status.getStatus().state() == TaskState.FAILED).toList())
                .singleElement().satisfies(status -> {
                    assertThat(status.isFinal()).isTrue();
                    assertThat(status.getStatus().message().getMetadata()).containsEntry("errorCode", "EXECUTION_FAILED");
                    assertThat(status.getStatus().message().getParts()).singleElement().isInstanceOfSatisfying(TextPart.class,
                            text -> assertThat(text.getText()).doesNotContain("private-provider-body"));
                });
        queue.close();
    }

    private OfficialA2aAgentExecutor executor(ReactAgent agent, ObjectMapper mapper, A2aOutputPolicy outputPolicy) {
        return new OfficialA2aAgentExecutor(agent, mapper, outputPolicy, null, null, List.of(), 120_000, memoryHook());
    }

    private A2aMemoryAgentHook memoryHook() {
        A2aMemoryAgentHook hook = mock(A2aMemoryAgentHook.class);
        when(hook.invocation(anyString(), anyString(), any())).thenAnswer(call ->
                new A2aMemoryInvocation(call.getArgument(0), call.getArgument(1), call.getArgument(2)));
        return hook;
    }

    private ReactAgent mockAgent(String output) throws Exception {
        ReactAgent agent = mock(ReactAgent.class);
        when(agent.name()).thenReturn("listing-agent");
        when(agent.getOutputKey()).thenReturn("output");
        when(agent.invoke(anyString(), any())).thenReturn(Optional.of(new OverAllState(Map.of(
                "output", new org.springframework.ai.chat.messages.AssistantMessage(output)))));
        return agent;
    }

    private RequestContext context(String taskId, Map<String, Object> metadata,
                                   List<String> acceptedOutputModes) {
        Message message = new Message.Builder()
                .role(Message.Role.USER)
                .parts(List.of(new TextPart("查询房源")))
                .taskId(taskId)
                .contextId("context-" + taskId)
                .build();
        MessageSendParams params = new MessageSendParams(
                message,
                new MessageSendConfiguration(acceptedOutputModes, null, null, true),
                metadata);
        return new RequestContext.Builder()
                .setParams(params)
                .setTaskId(taskId)
                .setContextId("context-" + taskId)
                .build();
    }

    private List<Event> drain(EventQueue queue) throws Exception {
        List<Event> events = new ArrayList<>();
        Event event;
        while ((event = queue.dequeueEvent(0)) != null) {
            events.add(event);
        }
        return events;
    }
}
