package com.bkanent.agent.client;

import com.bkanent.agent.registry.RegisteredAgentDescriptor;
import com.bkanent.agent.config.AgentAuthorizationProperties;
import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.agent.A2aAsyncTaskCreateResponse;
import com.bkanent.common.agent.A2aAsyncTaskStatusResponse;
import com.bkanent.common.agent.AgentTaskInvokeRequest;
import com.bkanent.common.agent.AgentTaskInvokeResponse;
import com.bkanent.common.memory.MemoryExportReceipt;
import io.a2a.client.A2AClient;
import io.a2a.spec.A2AServerException;
import io.a2a.spec.Artifact;
import io.a2a.spec.EventKind;
import io.a2a.spec.GetTaskResponse;
import io.a2a.spec.Message;
import io.a2a.spec.MessageSendConfiguration;
import io.a2a.spec.MessageSendParams;
import io.a2a.spec.Part;
import io.a2a.spec.SendMessageResponse;
import io.a2a.spec.StreamingEventKind;
import io.a2a.spec.Task;
import io.a2a.spec.TaskArtifactUpdateEvent;
import io.a2a.spec.TaskState;
import io.a2a.spec.TaskStatusUpdateEvent;
import io.a2a.spec.TextPart;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.UUID;

/**
 * Alibaba 官方 A2A 客户端。
 *
 * <p>该客户端是 Supervisor 唯一的 A2A 网络出口。Supervisor 内部请求和响应
 * 通过 {@link OfficialA2aMetadataMapper} 映射为官方 Message/Task/Artifact，
 * 不会作为自定义 HTTP JSON 包络发送。</p>
 */
@Primary
@Component
public class OfficialA2aAgentClient implements A2aAgentClient {

    private final ConcurrentMap<String, ClientBinding> clients = new ConcurrentHashMap<>();
    private final ConcurrentMap<RemoteTaskKey, TaskBinding> taskBindings = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, TaskWatch> taskObservers = new ConcurrentHashMap<>();
    private final Set<RemoteTaskKey> activeResubscriptions = ConcurrentHashMap.newKeySet();
    private static final ThreadLocal<AtomicReference<CompletableFuture<Void>>> streamingTransport = new ThreadLocal<>();

    @Override
    public void watchAcceptedTasks(AgentTaskInvokeRequest request, Consumer<AcceptedA2aTask> observer) {
        taskObservers.entrySet().removeIf(entry -> entry.getValue().expiresAt() < System.currentTimeMillis());
        taskObservers.put(request.taskId(), new TaskWatch(observer, System.currentTimeMillis() + 30 * 60_000L));
    }
    @Override public void unwatchAcceptedTasks(AgentTaskInvokeRequest request) { taskObservers.remove(request.taskId()); }
    private record TaskWatch(Consumer<AcceptedA2aTask> observer, long expiresAt) {}
    private final OfficialA2aResponseNormalizer responseNormalizer;
    private final Function<String, A2AClient> clientFactory;
    private final AgentAuthorizationProperties authorizationProperties;
    private com.bkanent.agent.studio.StudioMarketingGenerationAdmission marketingGeneration;
    @Autowired(required=false)
    public void setStudioMarketingGeneration(com.bkanent.agent.studio.StudioMarketingGenerationAdmission generation){marketingGeneration=generation;}

    private com.bkanent.agent.security.AgentRagCredentialLeaseStore credentials;

    private static void observeSseTransport(CompletableFuture<Void> future) {
        var capture = streamingTransport.get();
        if (capture != null) capture.set(future);
    }
    private static final ThreadLocal<com.bkanent.common.a2a.BeaconA2aHttpClient.Identity> TRANSPORT_IDENTITY = new ThreadLocal<>();

    @Autowired
    public OfficialA2aAgentClient(OfficialA2aResponseNormalizer responseNormalizer,
            com.bkanent.agent.security.AgentRagCredentialLeaseStore credentials,
            com.bkanent.common.a2a.A2aBeaconAuthentication authentication,
            AgentAuthorizationProperties authorizationProperties) {
        this(responseNormalizer, url -> new A2AClient(new com.bkanent.common.a2a.BeaconA2aHttpClient(
                new io.a2a.http.JdkA2AHttpClient(java.net.http.HttpClient.Redirect.NEVER), authentication, () -> {
                    var identity = TRANSPORT_IDENTITY.get();
                    if (identity == null) throw new com.bkanent.common.rag.RagException(com.bkanent.common.rag.RagErrorCode.AUTHENTICATION_FAILED);
                    return identity;
                }, OfficialA2aAgentClient::observeSseTransport), url), authorizationProperties);
        this.credentials = credentials;
    }

    public OfficialA2aAgentClient(OfficialA2aResponseNormalizer responseNormalizer,
            com.bkanent.agent.security.AgentRagCredentialLeaseStore credentials,
            com.bkanent.common.a2a.A2aBeaconAuthentication authentication) {
        this(responseNormalizer, credentials, authentication, null);
    }

    private TransportScope authenticate(RegisteredAgentDescriptor descriptor, AgentTaskInvokeRequest request) {
        if (authorizationProperties != null && authorizationProperties.isEnabled()) {
            AgentAuthorizationScope.Entry entry = AgentAuthorizationScope.current();
            if (entry == null) throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
            entry.requireRunAssociation();
            if (request != null && request.targetAgentId() != null
                    && !request.targetAgentId().equals(descriptor.agentId()))
                throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            String audience = audienceFor(descriptor);
            String capability;
            try { capability = com.bkanent.common.agent.CapabilityId.a2a(descriptor.agentId()).value(); }
            catch (RuntimeException invalid) { throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
            String operation;
            if(com.bkanent.common.marketing.StudioMarketingGeneration.marked(request)){
                // 不是通用营销能力映射：必须命中本次真实 V3 目标、唯一原 skill、原请求和当前房源。
                if(marketingGeneration==null)throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
                marketingGeneration.verifyRequest(descriptor,request);operation=com.bkanent.common.marketing.StudioMarketingGeneration.OPERATION;
            }else operation = authorizationProperties.operationForCapability(capability);
            if (operation == null) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            if("listing-agent".equals(descriptor.agentId())&&"listing.read".equals(operation)){
                String comparison=ListingComparisonPurpose.operation(request==null?null:request.skillSelection(),request==null?null:request.structuredContext());
                var ops=entry.session().context().allowedOperations();
                String source=ops.contains("listing.read.all")?"listing.read.all":"listing.read";
                if(comparison!=null){entry.session().requirePermission(source);operation=comparison;}
                else if(!ops.contains("listing.read")&&ops.contains("listing.read.all"))operation=source;
            }
            entry.session().requirePermission(operation);
            if (com.bkanent.common.agent.PlatformCapability.AGENT_ID.equals(descriptor.agentId())) {
                requirePlatformCapability(entry.session(), request);
            }
            return new TransportScope(com.bkanent.common.a2a.BeaconA2aHttpClient.Identity.versioned(audience,
                    entry.session().context(), entry.session().freshness(), operation,
                    authorizationProperties.getCallerService(), authorizationProperties.getKeyId(),
                    authorizationProperties.signingKey()));
        }
        if(com.bkanent.common.marketing.StudioMarketingGeneration.marked(request))throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        if (credentials == null) return new TransportScope(null); // Test-only injected SDK factory.
        String actor = String.valueOf(request.structuredContext().get("userId"));
        String audience = audienceFor(descriptor);
        return new TransportScope(new com.bkanent.common.a2a.BeaconA2aHttpClient.Identity(actor, audience,
                credentials.credentials(actor), credentials.expiresAtEpochSecond(actor)));
    }
    static void requirePlatformCapability(com.bkanent.common.authz.AuthorizationSession session,
                                          AgentTaskInvokeRequest request) {
        Object selection = request == null || request.structuredContext() == null ? null
                : request.structuredContext().get(com.bkanent.common.agent.PlatformCapability.KEY);
        session.requirePermission(com.bkanent.common.agent.PlatformCapability.operation(selection));
    }
    private void verifyCurrent(AgentTaskInvokeRequest request) {
        if (authorizationProperties != null && authorizationProperties.isEnabled()) {
            AgentAuthorizationScope.Entry entry = AgentAuthorizationScope.current();
            if (entry == null) throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
            entry.requireRunAssociation();
            if(request!=null&&"listing-agent".equals(request.targetAgentId())){
                String comparison=ListingComparisonPurpose.operation(request.skillSelection(),request.structuredContext());
                if(comparison!=null){
                    entry.session().requirePermission(comparison);
                    entry.session().requirePermission(entry.session().context().allowedOperations().contains("listing.read.all")?"listing.read.all":"listing.read");
                }
            }
            return;
        }
        if (credentials != null) credentials.credentials(String.valueOf(request.structuredContext().get("userId")));
    }
    static String audienceFor(RegisteredAgentDescriptor descriptor) {
        return switch (descriptor.agentId()) {
            case "listing-agent" -> "listing-master-service";
            case "marketing-agent" -> "marketing-content-service";
            case "notification-agent" -> "notification-service";
            case "media-agent" -> "media-worker-service";
            case "interview-agent" -> "interview-service";
            case "platform-operations-agent" -> "platform-operations-service";
            default -> throw new com.bkanent.common.rag.RagException(com.bkanent.common.rag.RagErrorCode.FORBIDDEN);
        };
    }
    private java.util.function.Supplier<AutoCloseable> credentialSnapshot() {
        return credentials == null ? () -> () -> { } : credentials.snapshot();
    }
    private static final class TransportScope implements AutoCloseable {
        private final com.bkanent.common.a2a.BeaconA2aHttpClient.Identity previous = TRANSPORT_IDENTITY.get();
        TransportScope(com.bkanent.common.a2a.BeaconA2aHttpClient.Identity identity) {
            if (identity == null) TRANSPORT_IDENTITY.remove(); else TRANSPORT_IDENTITY.set(identity);
        }
        @Override public void close() { if (previous == null) TRANSPORT_IDENTITY.remove(); else TRANSPORT_IDENTITY.set(previous); }
    }

    OfficialA2aAgentClient(OfficialA2aResponseNormalizer responseNormalizer,
                           Function<String, A2AClient> clientFactory) {
        this(responseNormalizer, clientFactory, null);
    }

    OfficialA2aAgentClient(OfficialA2aResponseNormalizer responseNormalizer,
                           Function<String, A2AClient> clientFactory,
                           AgentAuthorizationProperties authorizationProperties) {
        this.responseNormalizer = responseNormalizer;
        this.clientFactory = clientFactory;
        this.authorizationProperties = authorizationProperties;
    }

    @Override
    public AgentTaskInvokeResponse invoke(RegisteredAgentDescriptor descriptor, AgentTaskInvokeRequest request) {
        try (var identity = authenticate(descriptor, request)) {
            A2AClient client = clientFor(descriptor);
            SendMessageResponse response = client.sendMessage(buildMessageSendParams(request, true));
            verifyCurrent(request);
            if(com.bkanent.common.marketing.StudioMarketingGeneration.marked(request)){
                if(marketingGeneration==null)throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
                marketingGeneration.verifyRequest(descriptor,request);
            }
            EventKind result = response.getResult();
            if (result instanceof Message message) {
                return responseNormalizer.normalize(descriptor, request, extractMessageText(message), "COMPLETED",
                        message.getTaskId(), Set.of(), null, message.getParts(),
                        responseNormalizer.memoryExportReceipt(message.getMetadata()));
            }
            if (result instanceof Task task) {
                rememberTask(descriptor, task.getId(), request, client);
                return responseFromTask(descriptor, request, task);
            }
            throw new IllegalStateException("official a2a invoke returned unsupported result for " + descriptor.agentId());
        } catch (A2AServerException exception) {
            throw new IllegalStateException("official a2a invoke failed for " + descriptor.agentId(), exception);
        }
    }

    @Override
    public boolean supportsStreaming(RegisteredAgentDescriptor descriptor, AgentTaskInvokeRequest request) {
        return descriptor != null
                && descriptor.agentCard() != null
                && Boolean.TRUE.equals(descriptor.agentCard().supportsStreaming());
    }

    @Override
    public AgentTaskInvokeResponse stream(RegisteredAgentDescriptor descriptor,
                                          AgentTaskInvokeRequest request,
                                          Consumer<ChildAgentStreamEvent> eventConsumer) {
        if (!supportsStreaming(descriptor, request)) {
            throw new UnsupportedOperationException("child agent does not advertise official A2A streaming: "
                    + (descriptor == null ? "unknown" : descriptor.agentId()));
        }
        CompletableFuture<AgentTaskInvokeResponse> result = new CompletableFuture<>();
        StringBuilder output = new StringBuilder();
        Set<String> artifactIds = new LinkedHashSet<>();
        List<Part<?>> responseParts = new ArrayList<>();
        AtomicReference<MemoryExportReceipt> memoryExport = new AtomicReference<>();
        AtomicBoolean completed = new AtomicBoolean();
        var snapshot = credentialSnapshot();
        boolean versioned = authorizationProperties != null && authorizationProperties.isEnabled();
        AtomicReference<CompletableFuture<Void>> transport = new AtomicReference<>();
        boolean returned = false;
        try {
            try (var identity = authenticate(descriptor, request)) {
                A2AClient client = clientFor(descriptor);
                if (versioned) streamingTransport.set(transport);
                try {
                    client.sendStreamingMessage(
                            buildMessageSendParams(request, false),
                            event -> {
                                if (completed.get()) return;
                                try (var ignored = snapshot.get()) {
                                    verifyCurrent(request);
                                    handleStreamingEvent(descriptor, request, eventConsumer, result, output,
                                            artifactIds, responseParts, completed, client, memoryExport, event);
                                } catch (Exception failure) {
                                    completed.set(true);
                                    result.completeExceptionally(failure);
                                }
                            },
                            error -> {
                                completed.set(true);
                                result.completeExceptionally(new IllegalStateException(
                                        "official a2a streaming error for " + descriptor.agentId()));
                            },
                            () -> {
                                completed.set(true);
                                result.completeExceptionally(new IllegalStateException(
                                        "official a2a streaming connection failed for " + descriptor.agentId()));
                            }
                    );
                } finally { if (versioned) streamingTransport.remove(); }
            } catch (A2AServerException exception) {
                completed.set(true);
                result.completeExceptionally(new IllegalStateException(
                        "official a2a streaming invoke failed for " + descriptor.agentId(), exception));
            }
            AgentTaskInvokeResponse response;
            if (versioned) {
                // 静默流不等于授权仍有效。等待原SDK终态时仅核本地原作用域，不向Auth续签、不重发远端任务；
                // 签名自然到期/撤销即以原错误失败，由上层保留已接受调用的未知原结果。
                while (true) {
                    verifyCurrent(request);
                    try {
                        response = result.get(200, java.util.concurrent.TimeUnit.MILLISECONDS);
                        break;
                    } catch (java.util.concurrent.TimeoutException ignored) { /* 继续核现行本地授权；外层原截止不变。 */ }
                }
            } else response = result.get();
            verifyCurrent(request);
            returned = true;
            return response;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("official a2a streaming invoke interrupted for " + descriptor.agentId(),
                    exception);
        } catch (ExecutionException exception) {
            Throwable cause = exception.getCause() == null ? exception : exception.getCause();
            if (cause instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw new IllegalStateException("official a2a streaming invoke failed", cause);
        } finally {
            completed.set(true);
            // 只终止本次本地流消费句柄；绝不替过期身份发远端取消，也不宣称远端业务已终结。
            if (!returned && versioned) {
                var future = transport.get();
                if (future != null) future.cancel(true);
            }
        }
    }

    private void handleStreamingEvent(RegisteredAgentDescriptor descriptor,
                                      AgentTaskInvokeRequest request,
                                      Consumer<ChildAgentStreamEvent> eventConsumer,
                                      CompletableFuture<AgentTaskInvokeResponse> result,
                                      StringBuilder output,
                                      Set<String> artifactIds,
                                      List<Part<?>> responseParts,
                                      AtomicBoolean completed,
                                      A2AClient client,
                                      AtomicReference<MemoryExportReceipt> memoryExport,
                                      StreamingEventKind event) {
        if (completed.get()) {
            return;
        }
        if (event instanceof Message message) {
            rememberTask(descriptor, message.getTaskId(), request, client);
            String text = extractMessageText(message);
            addParts(responseParts, message.getParts());
            appendOutput(output, text);
            emit(eventConsumer, "agent.delta", text, Map.of("source", "a2a.message"), false, null);
            return;
        }
        if (event instanceof TaskArtifactUpdateEvent artifactUpdate) {
            rememberTask(descriptor, artifactUpdate.getTaskId(), request, client);
            Artifact artifact = artifactUpdate.getArtifact();
            MemoryExportReceipt artifactReceipt = artifact == null ? null : responseNormalizer.memoryExportReceipt(artifact.metadata());
            if (artifactReceipt != null) memoryExport.set(artifactReceipt);
            if (artifact != null && StringUtils.hasText(artifact.artifactId())) {
                artifactIds.add(artifact.artifactId());
            }
            String text = extractArtifactText(artifact);
            if (Boolean.FALSE.equals(artifactUpdate.isAppend())) {
                output.setLength(0);
                responseParts.clear();
            }
            addParts(responseParts, artifact == null ? null : artifact.parts());
            appendOutput(output, text);
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("source", "a2a.artifact");
            if (artifact != null && StringUtils.hasText(artifact.artifactId())) {
                metadata.put("artifactId", artifact.artifactId());
            }
            if (artifactUpdate.isAppend() != null) {
                metadata.put("append", artifactUpdate.isAppend());
            }
            if (artifactUpdate.isLastChunk() != null) {
                metadata.put("lastChunk", artifactUpdate.isLastChunk());
            }
            emit(eventConsumer, "agent.delta", text, metadata, false, null);
            return;
        }
        if (event instanceof TaskStatusUpdateEvent statusUpdate) {
            rememberTask(descriptor, statusUpdate.getTaskId(), request, client);
            String status = mapTaskState(statusUpdate.getStatus() == null ? null : statusUpdate.getStatus().state());
            String statusText = statusUpdate.getStatus() == null
                    ? "Child agent status updated"
                    : extractMessageText(statusUpdate.getStatus().message());
            if (statusUpdate.getStatus() != null && statusUpdate.getStatus().message() != null) {
                addParts(responseParts, statusUpdate.getStatus().message().getParts());
            }
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("source", "a2a.status");
            metadata.put("childTaskId", statusUpdate.getTaskId());
            metadata.put("status", status);
            emit(eventConsumer, "agent.progress", progressText(descriptor, status, statusText), metadata, false, null);
            if (statusUpdate.isFinal()) {
                completeFromStatus(descriptor, request, eventConsumer, result, output, artifactIds, responseParts,
                        completed, status, statusUpdate.getTaskId(), statusText, memoryExport.get());
            }
            return;
        }
        if (event instanceof Task task) {
            rememberTask(descriptor, task.getId(), request, client);
            artifactIds.addAll(extractArtifactIds(task));
            addTaskParts(responseParts, task);
            MemoryExportReceipt taskReceipt = memoryExportReceipt(task);
            if (taskReceipt != null) memoryExport.set(taskReceipt);
            String taskOutput = extractTaskOutput(task);
            if (StringUtils.hasText(taskOutput)) {
                output.setLength(0);
                output.append(taskOutput);
            }
            String status = mapTaskState(task.getStatus() == null ? null : task.getStatus().state());
            emit(eventConsumer, "agent.progress", progressText(descriptor, status, "Child agent task update"), Map.of(
                    "source", "a2a.task", "childTaskId", task.getId(), "status", status), false, null);
            if (isTerminal(status)) {
                completeFromStatus(descriptor, request, eventConsumer, result, output, artifactIds, responseParts,
                        completed, status, task.getId(), extractMessageText(
                                task.getStatus() == null ? null : task.getStatus().message()), memoryExport.get());
            }
        }
    }

    private String progressText(RegisteredAgentDescriptor descriptor, String status, String original) {
        // 仅当前已验签的访谈运行状态统一为可信固定阶段，Task 快照与状态事件语义相同。
        // 不从远端任意正文推断阶段，也不改变非访谈或非运行状态的原语义。
        return "interview-agent".equals(descriptor.agentId()) && "RUNNING".equals(status)
                ? "访谈处理中" : original;
    }

    private void completeFromStatus(RegisteredAgentDescriptor descriptor,
                                    AgentTaskInvokeRequest request,
                                    Consumer<ChildAgentStreamEvent> eventConsumer,
                                    CompletableFuture<AgentTaskInvokeResponse> result,
                                    StringBuilder output,
                                    Set<String> artifactIds,
                                    List<Part<?>> responseParts,
                                    AtomicBoolean completed,
                                    String status,
                                    String remoteTaskId,
                                    String errorMessage,
                                    MemoryExportReceipt memoryExport) {
        if (!completed.compareAndSet(false, true)) {
            return;
        }
        if (!"COMPLETED".equalsIgnoreCase(status)) {
            AgentTaskInvokeResponse failedResponse = responseNormalizer.normalize(
                    descriptor, request, output.toString(), status, remoteTaskId, artifactIds, errorMessage, responseParts, memoryExport);
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("source", "a2a.status");
            metadata.put("status", status);
            if (StringUtils.hasText(errorMessage)) {
                metadata.put("errorMessage", errorMessage);
            }
            emit(eventConsumer, "agent.failed", "Child agent stream failed", metadata, true, failedResponse);
            result.complete(failedResponse);
            return;
        }
        AgentTaskInvokeResponse finalResponse = responseNormalizer.normalize(
                descriptor, request, output.toString(), status, remoteTaskId, artifactIds, null, responseParts, memoryExport);
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("source", "a2a.status");
        metadata.put("status", status);
        if (StringUtils.hasText(remoteTaskId)) {
            metadata.put("childTaskId", remoteTaskId);
        }
        emit(eventConsumer, "agent.completed", "Child agent stream completed", metadata, true, finalResponse);
        result.complete(finalResponse);
    }

    private void emit(Consumer<ChildAgentStreamEvent> eventConsumer,
                      String eventType,
                      String content,
                      Map<String, Object> metadata,
                      boolean terminal,
                      AgentTaskInvokeResponse result) {
        eventConsumer.accept(new ChildAgentStreamEvent(
                eventType,
                content == null ? "" : content,
                metadata == null ? Map.of() : Map.copyOf(metadata),
                terminal,
                result
        ));
    }

    private void appendOutput(StringBuilder output, String text) {
        if (StringUtils.hasText(text)) {
            output.append(text);
        }
    }

    private void addParts(List<Part<?>> target, List<Part<?>> parts) {
        if (target != null && parts != null && !parts.isEmpty()) {
            target.addAll(parts);
        }
    }

    private void addTaskParts(List<Part<?>> target, Task task) {
        if (task == null) {
            return;
        }
        if (task.getArtifacts() != null) {
            task.getArtifacts().forEach(artifact -> {
                if (artifact != null) {
                    addParts(target, artifact.parts());
                }
            });
        }
        if (task.getHistory() != null) {
            task.getHistory().forEach(message -> {
                if (message != null) {
                    addParts(target, message.getParts());
                }
            });
        }
    }

    private String extractArtifactText(Artifact artifact) {
        if (artifact == null || artifact.parts() == null) {
            return "";
        }
        List<String> parts = new ArrayList<>();
        artifact.parts().forEach(part -> {
            if (part instanceof TextPart textPart && StringUtils.hasText(textPart.getText())) {
                parts.add(textPart.getText());
            }
        });
        return String.join(System.lineSeparator(), parts);
    }

    @Override
    public A2aAsyncTaskCreateResponse submitAsync(RegisteredAgentDescriptor descriptor, AgentTaskInvokeRequest request) {
        try (var identity = authenticate(descriptor, request)) {
            A2AClient client = clientFor(descriptor);
            SendMessageResponse response = client.sendMessage(buildMessageSendParams(request, false));
            if (!(response.getResult() instanceof Task task)) {
                throw new IllegalStateException("official a2a async create did not return a task for "
                        + descriptor.agentId());
            }
            String asyncTaskId = task.getId();
            rememberTask(descriptor, asyncTaskId, request, client);
            verifyCurrent(request);
            return new A2aAsyncTaskCreateResponse(
                    request.sessionId(),
                    request.taskId(),
                    descriptor.agentId(),
                    asyncTaskId,
                    mapTaskState(task.getStatus() == null ? null : task.getStatus().state()),
                    request.traceId()
            );
        } catch (A2AServerException exception) {
            throw new IllegalStateException("official a2a async create failed for " + descriptor.agentId(), exception);
        }
    }

    @Override
    public A2aAsyncTaskStatusResponse queryAsyncStatus(RegisteredAgentDescriptor descriptor, String asyncTaskId) {
        TaskBinding binding = bindingFor(descriptor, asyncTaskId);
        try (var identity = authenticate(binding.descriptor(), binding.request())) {
            GetTaskResponse response = binding.client().getTask(asyncTaskId);
            verifyCurrent(binding.request());
            Task task = response.getResult();
            if (task == null) {
                throw new IllegalStateException("official a2a task not found: " + asyncTaskId);
            }
            AgentTaskInvokeRequest request = binding.request();
            String status = mapTaskState(task.getStatus() == null ? null : task.getStatus().state());
            AgentTaskInvokeResponse result = isTerminal(status)
                    ? responseFromTask(binding.descriptor(), request, task)
                    : null;
            String errorMessage = "FAILED".equalsIgnoreCase(status) && task.getStatus() != null
                    ? extractMessageText(task.getStatus().message()) : null;
            return new A2aAsyncTaskStatusResponse(
                    request == null ? null : request.sessionId(),
                    request == null ? null : request.taskId(),
                    descriptor.agentId(),
                    asyncTaskId,
                    status,
                    result,
                    "FAILED".equalsIgnoreCase(status) ? "OFFICIAL_A2A_TASK_FAILED" : null,
                    errorMessage,
                    request == null ? null : request.traceId()
            );
        } catch (A2AServerException exception) {
            throw new IllegalStateException("official a2a async status failed for " + descriptor.agentId(), exception);
        }
    }

    @Override
    public boolean resubscribeAsyncTask(RegisteredAgentDescriptor descriptor, String asyncTaskId, long timeoutMs) {
        TaskBinding binding = bindingFor(descriptor, asyncTaskId);
        AgentTaskInvokeRequest request = binding.request();
        if (!supportsStreaming(descriptor, request) || timeoutMs <= 0)
            throw new UnsupportedOperationException("original A2A task does not support resubscription");
        RemoteTaskKey remoteKey = new RemoteTaskKey(descriptor.agentId(), asyncTaskId);
        if (!activeResubscriptions.add(remoteKey))
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        CompletableFuture<Boolean> observed = new CompletableFuture<>();
        AtomicBoolean active = new AtomicBoolean(true);
        AtomicReference<CompletableFuture<Void>> transport = new AtomicReference<>();
        var snapshot = credentialSnapshot();
        try (var identity = authenticate(binding.descriptor(), request)) {
            // 仅当前受管 SDK 的原任务订阅，既不重发 Message，也不将远端事件当作新执行结果。
            streamingTransport.set(transport);
            try {
                binding.client().resubscribeToTask(UUID.randomUUID().toString(),
                        new io.a2a.spec.TaskIdParams(asyncTaskId), event -> {
                            if (!active.get()) return;
                            try (var ignored = snapshot.get()) {
                                verifyCurrent(request);
                                String taskId;
                                if (event instanceof Task task) taskId = task.getId();
                                else if (event instanceof TaskStatusUpdateEvent status) taskId = status.getTaskId();
                                else if (event instanceof TaskArtifactUpdateEvent artifact) taskId = artifact.getTaskId();
                                else if (event instanceof Message message) taskId = message.getTaskId();
                                else throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
                                if (!asyncTaskId.equals(taskId))
                                    throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
                                observed.complete(true);
                            } catch (Exception failure) { observed.completeExceptionally(failure); }
                        }, error -> observed.completeExceptionally(new IllegalStateException("original A2A resubscription rejected")),
                        () -> observed.completeExceptionally(new IllegalStateException("original A2A resubscription disconnected")));
            } finally { streamingTransport.remove(); }
            boolean received = observed.get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
            verifyCurrent(request);
            return received;
        } catch (java.util.concurrent.TimeoutException timeout) {
            verifyCurrent(request);
            return false;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("original A2A resubscription interrupted");
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof RuntimeException runtime) throw runtime;
            throw new IllegalStateException("original A2A resubscription failed");
        } catch (A2AServerException failure) {
            throw new IllegalStateException("original A2A resubscription failed");
        } finally {
            // 超时或观察完成后不消费迟到事件；取消本次 SDK 订阅句柄，而非取消业务任务。
            active.set(false);
            var future = transport.get();
            if (future != null) future.cancel(true);
            activeResubscriptions.remove(remoteKey);
        }
    }

    @Override
    public void cancelAsyncTask(RegisteredAgentDescriptor descriptor, String asyncTaskId) {
        TaskBinding binding = bindingFor(descriptor, asyncTaskId);
        try (var identity = authenticate(binding.descriptor(), binding.request())) {
            binding.client().cancelTask(asyncTaskId);
            verifyCurrent(binding.request());
        } catch (A2AServerException exception) {
            throw new IllegalStateException("official a2a async cancellation failed for " + descriptor.agentId(), exception);
        }
    }

    private A2AClient clientFor(RegisteredAgentDescriptor descriptor) {
        if (descriptor == null || !StringUtils.hasText(descriptor.agentId())) {
            throw new IllegalArgumentException("official A2A descriptor is required");
        }
        String endpoint = resolveEndpoint(descriptor);
        com.bkanent.common.agent.AgentCard card = descriptor.agentCard();
        String version = card == null ? null : card.version();
        Map<String, Object> capabilities = card == null ? Map.of() : card.capabilities();
        String transport = card == null ? null : card.preferredTransport();
        String protocolVersion = card == null ? null : card.protocolVersion();
        return clients.compute(descriptor.agentId(), (ignored, existing) -> {
            if (existing != null && existing.endpoint().equals(endpoint)
                    && java.util.Objects.equals(existing.version(), version)
                    && java.util.Objects.equals(existing.transport(), transport)
                    && java.util.Objects.equals(existing.protocolVersion(), protocolVersion)
                    && existing.capabilities().equals(capabilities)) {
                return existing;
            }
            return new ClientBinding(endpoint, version, transport, protocolVersion, capabilities,
                    clientFactory.apply(endpoint));
        }).client();
    }

    @Override
    public void restoreAsyncTask(RegisteredAgentDescriptor acceptedDescriptor, String asyncTaskId,
                                 AgentTaskInvokeRequest request) {
        if (request == null || !StringUtils.hasText(asyncTaskId)) {
            throw new IllegalArgumentException("accepted task identity and original request are required");
        }
        // 恢复使用已持久原关联，只重建本地 SDK 绑定，不通知原发送观察器或重写已确认的关联。
        // 已存在的绑定必须与原持久请求完整相等；不允许换目标、换请求或替换当前原连接。
        var key = new RemoteTaskKey(acceptedDescriptor.agentId(), asyncTaskId);
        var existing = taskBindings.get(key);
        if (existing == null) {
            existing = taskBindings.putIfAbsent(key,
                    new TaskBinding(acceptedDescriptor, request, clientFor(acceptedDescriptor)));
        }
        if (existing != null && !responseNormalizer.sameAcceptedAssociation(
                new AcceptedA2aTask(existing.descriptor(), asyncTaskId, existing.request()),
                new AcceptedA2aTask(acceptedDescriptor, asyncTaskId, request))) {
            throw new IllegalStateException("REMOTE_TASK_ASSOCIATION_CONFLICT");
        }
    }

    private void rememberTask(RegisteredAgentDescriptor descriptor, String taskId,
                              AgentTaskInvokeRequest request, A2AClient client) {
        if (StringUtils.hasText(taskId)) {
            TaskBinding previous = taskBindings.putIfAbsent(new RemoteTaskKey(descriptor.agentId(), taskId),
                    new TaskBinding(descriptor, request, client));
            if (previous != null && !java.util.Objects.equals(previous.request().taskId(), request.taskId()))
                throw new IllegalStateException("remote task id is associated with another invocation");
            TaskWatch watch = taskObservers.get(request.taskId());
            if (watch != null && watch.expiresAt() >= System.currentTimeMillis())
                watch.observer().accept(new AcceptedA2aTask(descriptor, taskId, request));
        }
    }

    private TaskBinding bindingFor(RegisteredAgentDescriptor descriptor, String taskId) {
        TaskBinding binding = descriptor == null ? null
                : taskBindings.get(new RemoteTaskKey(descriptor.agentId(), taskId));
        if (binding == null) {
            throw new IllegalStateException("remote task binding is missing; restore the accepted endpoint: " + taskId);
        }
        return binding;
    }

    private record ClientBinding(String endpoint, String version, String transport, String protocolVersion,
                                 Map<String, Object> capabilities, A2AClient client) {
    }

    private record RemoteTaskKey(String agentId, String taskId) {
    }

    private record TaskBinding(RegisteredAgentDescriptor descriptor, AgentTaskInvokeRequest request,
                               A2AClient client) {
    }

    private String resolveEndpoint(RegisteredAgentDescriptor descriptor) {
        if (descriptor.agentCard() != null && StringUtils.hasText(descriptor.agentCard().a2aEndpoint())) {
            return descriptor.agentCard().a2aEndpoint();
        }
        if (!StringUtils.hasText(descriptor.baseUrl()) || !StringUtils.hasText(descriptor.a2aPath())) {
            throw new IllegalArgumentException("official A2A endpoint is missing for " + descriptor.agentId());
        }
        return descriptor.baseUrl().endsWith("/") && descriptor.a2aPath().startsWith("/")
                ? descriptor.baseUrl().substring(0, descriptor.baseUrl().length() - 1) + descriptor.a2aPath()
                : descriptor.baseUrl() + descriptor.a2aPath();
    }

    private MessageSendParams buildMessageSendParams(AgentTaskInvokeRequest request, boolean blocking) {
        Map<String, Object> metadata = OfficialA2aMetadataMapper.toMetadata(request, !blocking,
                authorizationProperties != null && authorizationProperties.isEnabled());
        Message message = new Message(
                Message.Role.USER,
                List.of(new TextPart(resolveInstruction(request))),
                resolveMessageId(request),
                request.sessionId(),
                request.taskId(),
                List.of(),
                metadata
        );
        MessageSendConfiguration configuration = new MessageSendConfiguration(
                List.of("text", "application/json"), null, null, blocking);
        return new MessageSendParams(message, configuration, metadata);
    }

    private String resolveMessageId(AgentTaskInvokeRequest request) {
        if (StringUtils.hasText(request.idempotencyKey())) {
            return request.idempotencyKey();
        }
        if (StringUtils.hasText(request.taskId())) {
            return request.taskId();
        }
        return UUID.randomUUID().toString();
    }

    private String resolveInstruction(AgentTaskInvokeRequest request) {
        if (request != null && StringUtils.hasText(request.instruction())) {
            return request.instruction().trim();
        }
        if (request != null && request.structuredContext() != null) {
            Object keyword = request.structuredContext().get("keyword");
            if (keyword instanceof String text && StringUtils.hasText(text)) {
                return text.trim();
            }
        }
        return "";
    }

    private AgentTaskInvokeResponse responseFromTask(RegisteredAgentDescriptor descriptor,
                                                     AgentTaskInvokeRequest request,
                                                     Task task) {
        String status = mapTaskState(task.getStatus() == null ? null : task.getStatus().state());
        String output = extractTaskOutput(task);
        return responseNormalizer.normalize(
                descriptor,
                request,
                output,
                status,
                task == null ? null : task.getId(),
                extractArtifactIds(task),
                !"COMPLETED".equalsIgnoreCase(status) && task.getStatus() != null
                        ? extractMessageText(task.getStatus().message()) : null,
                extractTaskParts(task),
                memoryExportReceipt(task));
    }

    private MemoryExportReceipt memoryExportReceipt(Task task) {
        if (task == null || task.getArtifacts() == null) return null;
        for (int index = task.getArtifacts().size() - 1; index >= 0; index--) {
            Artifact artifact = task.getArtifacts().get(index);
            if (artifact == null) continue;
            MemoryExportReceipt receipt = responseNormalizer.memoryExportReceipt(artifact.metadata());
            if (receipt != null) return receipt;
        }
        return null;
    }

    private List<Part<?>> extractTaskParts(Task task) {
        List<Part<?>> parts = new ArrayList<>();
        addTaskParts(parts, task);
        return parts;
    }

    private Set<String> extractArtifactIds(Task task) {
        Set<String> ids = new LinkedHashSet<>();
        if (task != null && task.getArtifacts() != null) {
            task.getArtifacts().forEach(artifact -> {
                if (artifact != null && StringUtils.hasText(artifact.artifactId())) {
                    ids.add(artifact.artifactId());
                }
            });
        }
        return ids;
    }

    private String mapTaskState(TaskState state) {
        if (state == null) {
            return "UNKNOWN";
        }
        return switch (state) {
            case SUBMITTED -> "SUBMITTED";
            case WORKING -> "RUNNING";
            case INPUT_REQUIRED, AUTH_REQUIRED -> "WAITING";
            case COMPLETED -> "COMPLETED";
            case CANCELED -> "CANCELLED";
            case FAILED -> "FAILED";
            case REJECTED -> "REJECTED";
            case UNKNOWN -> "UNKNOWN";
        };
    }

    private boolean isTerminal(String status) {
        return "COMPLETED".equalsIgnoreCase(status)
                || "FAILED".equalsIgnoreCase(status)
                || "CANCELLED".equalsIgnoreCase(status)
                || "REJECTED".equalsIgnoreCase(status);
    }

    private String extractTaskOutput(Task task) {
        List<String> chunks = new ArrayList<>();
        if (task != null && task.getArtifacts() != null) {
            for (Artifact artifact : task.getArtifacts()) {
                String text = extractArtifactText(artifact);
                if (StringUtils.hasText(text)) {
                    chunks.add(text.trim());
                }
            }
        }
        if (!chunks.isEmpty()) {
            return String.join(System.lineSeparator(), chunks);
        }
        if (task != null && task.getHistory() != null && !task.getHistory().isEmpty()) {
            return extractMessageText(task.getHistory().get(task.getHistory().size() - 1));
        }
        return "";
    }

    private String extractMessageText(Message message) {
        if (message == null || message.getParts() == null) {
            return "";
        }
        List<String> parts = new ArrayList<>();
        message.getParts().forEach(part -> {
            if (part instanceof TextPart textPart && StringUtils.hasText(textPart.getText())) {
                parts.add(textPart.getText().trim());
            }
        });
        return String.join(System.lineSeparator(), parts);
    }
}
