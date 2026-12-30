package com.bkanent.agent.service;

import com.bkanent.agent.client.A2aAgentClient;
import com.bkanent.agent.client.ChildAgentStreamEvent;
import com.bkanent.agent.config.DistributedAgentProperties;
import com.bkanent.agent.registry.RegisteredAgentDescriptor;
import com.bkanent.agent.stream.SessionStreamService;
import com.bkanent.common.agent.A2aAsyncTaskCreateResponse;
import com.bkanent.common.agent.A2aAsyncTaskStatusResponse;
import com.bkanent.common.agent.AgentTaskInvokeRequest;
import com.bkanent.common.agent.AgentTaskInvokeResponse;
import com.bkanent.common.agent.SessionStreamEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

@Service
public class A2aExecutionService {

    private static final Logger LOGGER = LoggerFactory.getLogger(A2aExecutionService.class);
    private static final ThreadPoolExecutor A2A_REQUEST_EXECUTOR = new ThreadPoolExecutor(
            16, 16, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(256), daemonThreadFactory("a2a-request"),
            new ThreadPoolExecutor.AbortPolicy());
    private static final ThreadPoolExecutor STATUS_QUERY_EXECUTOR = new ThreadPoolExecutor(
            4, 4, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(128), daemonThreadFactory("a2a-status-poll"),
            new ThreadPoolExecutor.AbortPolicy());
    private static final Executor CANCELLATION_EXECUTOR = new ThreadPoolExecutor(
            1, 2, 30L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(64), daemonThreadFactory("a2a-task-cancel"),
            new ThreadPoolExecutor.DiscardPolicy());

    private com.bkanent.agent.security.AgentRagCredentialLeaseStore credentials;
    @org.springframework.beans.factory.annotation.Autowired
    public void setCredentials(com.bkanent.agent.security.AgentRagCredentialLeaseStore credentials) { this.credentials = credentials; }

    private final A2aAgentClient a2aAgentClient;
    private final SessionStreamService sessionStreamService;
    private final AgentPermissionService agentPermissionService;
    private final DistributedAgentProperties distributedAgentProperties;

    public A2aExecutionService(A2aAgentClient a2aAgentClient,
                               SessionStreamService sessionStreamService,
                               AgentPermissionService agentPermissionService,
                               DistributedAgentProperties distributedAgentProperties) {
        this.a2aAgentClient = a2aAgentClient;
        this.sessionStreamService = sessionStreamService;
        this.agentPermissionService = agentPermissionService;
        this.distributedAgentProperties = distributedAgentProperties;
    }

    public AgentTaskInvokeResponse execute(RegisteredAgentDescriptor descriptor,
                                           AgentTaskInvokeRequest request,
                                           String phase,
                                           Map<String, Object> metadata) {
        agentPermissionService.assertCanInvokeChildAgent(descriptor, request);
        publish(
                request.sessionId(),
                request.taskId(),
                descriptor.agentId(),
                "agent.started",
                "Child agent started",
                lifecycleMetadata(metadata, phase, request, false),
                request.traceId()
        );
        try {
            if (shouldUseStreaming(descriptor, request)) {
                return executeStreaming(descriptor, request, phase, metadata);
            }
            if (!shouldUseAsync(descriptor, request)) {
                AgentTaskInvokeResponse response = invokeWithin(descriptor, request, childTaskTimeoutMs());
                publish(
                        request.sessionId(), request.taskId(), descriptor.agentId(), terminalEventType(response),
                        terminalContent(response), terminalMetadata(metadata, phase, request, response), request.traceId()
                );
                return response;
            }
            return executeAsync(descriptor, request, phase, metadata);
        } catch (RuntimeException exception) {
            Map<String, Object> failureMetadata = lifecycleMetadata(metadata, phase, request, true);
            failureMetadata.put("error", exception.getClass().getSimpleName());
            failureMetadata.put("errorCode", AsyncRuntimePolicy.failureCode(exception));
            publish(
                    request.sessionId(), request.taskId(), descriptor.agentId(), "agent.failed",
                    exception.getMessage() == null ? "Child agent failed" : exception.getMessage(),
                    failureMetadata,
                    request.traceId()
            );
            throw exception;
        }
    }

    public AgentTaskInvokeResponse execute(RegisteredAgentDescriptor descriptor, AgentTaskInvokeRequest request,
                                           String phase, Map<String, Object> metadata,
                                           Consumer<com.bkanent.agent.client.AcceptedA2aTask> observer) {
        a2aAgentClient.watchAcceptedTasks(request, observer);
        boolean resolved = false;
        try {
            AgentTaskInvokeResponse response = execute(descriptor, request, phase, metadata);
            resolved = true;
            return response;
        } finally {
            // A late accepted response may still arrive after a caller timeout. Keep its observer
            // bounded by the client TTL so the original remote handle can reach the durable journal.
            if (resolved) a2aAgentClient.unwatchAcceptedTasks(request);
        }
    }

    private AgentTaskInvokeResponse executeStreaming(RegisteredAgentDescriptor descriptor,
                                                      AgentTaskInvokeRequest request,
                                                      String phase,
                                                      Map<String, Object> metadata) {
        AtomicReference<AgentTaskInvokeResponse> terminalResponse = new AtomicReference<>();
        AtomicBoolean terminalEventSeen = new AtomicBoolean();
        AtomicReference<String> remoteTaskId = new AtomicReference<>();
        AtomicReference<Long> rateWindowStartedAt = new AtomicReference<>(System.currentTimeMillis());
        AtomicReference<Integer> rateWindowCount = new AtomicReference<>(0);
        AgentTaskInvokeResponse response;
        try {
            response = streamWithin(descriptor, request, event -> {
                if (event == null) {
                    return;
                }
                String childTaskId = childTaskId(event.metadata());
                if (childTaskId != null) {
                    remoteTaskId.set(childTaskId);
                }
                if (event.result() != null) {
                    terminalResponse.set(event.result());
                }
                if (isRateLimited(event, rateWindowStartedAt, rateWindowCount)) {
                    return;
                }
                boolean terminalWithResult = event.terminal() && event.result() != null;
                if (terminalWithResult) {
                    terminalEventSeen.set(true);
                }
                Map<String, Object> eventMetadata = sanitizeMetadata(event.metadata());
                eventMetadata.putAll(terminalWithResult
                        ? terminalMetadata(metadata, phase, request, event.result())
                        : lifecycleMetadata(metadata, phase, request, false));
                String content = limitContent(event.content(), event.eventType());
                publish(
                        request.sessionId(),
                        request.taskId(),
                        descriptor.agentId(),
                        event.eventType(),
                        content,
                        eventMetadata,
                        request.traceId()
                );
            }, childTaskTimeoutMs(), remoteTaskId);
        } catch (UnsupportedOperationException exception) {
            return executeAsyncOrBlockingFallback(descriptor, request, phase, metadata);
        }
        AgentTaskInvokeResponse finalResponse = terminalResponse.get() == null ? response : terminalResponse.get();
        if (!terminalEventSeen.get()) {
            publish(
                    request.sessionId(), request.taskId(), descriptor.agentId(), terminalEventType(finalResponse),
                    terminalContent(finalResponse), terminalMetadata(metadata, phase, request, finalResponse), request.traceId()
            );
        }
        return finalResponse;
    }

    private AgentTaskInvokeResponse executeAsyncOrBlockingFallback(RegisteredAgentDescriptor descriptor,
                                                                    AgentTaskInvokeRequest request,
                                                                    String phase,
                                                                    Map<String, Object> metadata) {
        if (shouldUseAsync(descriptor, request)) {
            return executeAsync(descriptor, request, phase, metadata);
        }
        AgentTaskInvokeResponse response = invokeWithin(descriptor, request, childTaskTimeoutMs());
        publish(
                request.sessionId(), request.taskId(), descriptor.agentId(), terminalEventType(response),
                terminalContent(response), terminalMetadata(metadata, phase, request, response), request.traceId()
        );
        return response;
    }

    private AgentTaskInvokeResponse executeAsync(RegisteredAgentDescriptor descriptor,
                                                 AgentTaskInvokeRequest request,
                                                 String phase,
                                                 Map<String, Object> metadata) {
        A2aAsyncTaskCreateResponse accepted = submitAsyncWithin(descriptor, request,
                Math.max(1L, distributedAgentProperties.getAsyncRuntime().getChildTaskSubmitRequestTimeoutMs()));
        publish(
                request.sessionId(),
                request.taskId(),
                descriptor.agentId(),
                "a2a.async.accepted",
                "Child async task accepted",
                extend(metadata, Map.of(
                        "phase", phase,
                        "asyncTaskId", accepted.asyncTaskId(),
                        "status", accepted.status()
                )),
                request.traceId()
        );
        DistributedAgentProperties.AsyncRuntimeProperties polling = distributedAgentProperties.getAsyncRuntime();
        long timeoutMs = Math.max(1L, polling.getChildTaskTimeoutMs());
        long startedAtNanos = System.nanoTime();
        long timeoutNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        long pollIntervalMs = Math.max(1L, polling.getChildTaskInitialPollIntervalMs());
        long maxPollIntervalMs = Math.max(pollIntervalMs, polling.getChildTaskMaxPollIntervalMs());
        String lastStatus = accepted.status();
        int pollCount = 0;
        while (true) {
            long elapsedNanos = System.nanoTime() - startedAtNanos;
            long remainingNanos = timeoutNanos - elapsedNanos;
            if (remainingNanos <= 0) {
                throw deadlineExceeded(request, descriptor, phase, metadata, accepted.asyncTaskId(), lastStatus, timeoutMs);
            }
            long delayMs = jitterPollInterval(pollIntervalMs, polling.getChildTaskPollJitterPercent());
            long remainingMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos));
            sleepQuietly(Math.max(1L, Math.min(delayMs, remainingMs)));
            if (System.nanoTime() - startedAtNanos >= timeoutNanos) {
                throw deadlineExceeded(request, descriptor, phase, metadata, accepted.asyncTaskId(), lastStatus, timeoutMs);
            }

            A2aAsyncTaskStatusResponse status;
            try {
                long requestTimeoutMs = Math.max(1L, polling.getChildTaskPollRequestTimeoutMs());
                status = queryAsyncStatusWithin(
                        descriptor,
                        accepted.asyncTaskId(),
                        Math.max(1L, Math.min(requestTimeoutMs, remainingMs))
                );
            } catch (RuntimeException exception) {
                if (!AsyncRuntimePolicy.isRetryable(exception)) {
                    throw exception;
                }
                pollCount++;
                publish(
                        request.sessionId(), request.taskId(), descriptor.agentId(), "a2a.async.poll_retry",
                        "Temporary A2A status query failure; retrying within the task deadline",
                        extend(metadata, Map.of(
                                "phase", phase,
                                "asyncTaskId", accepted.asyncTaskId(),
                                "status", lastStatus == null ? "UNKNOWN" : lastStatus,
                                "pollCount", pollCount,
                                "errorType", exception.getClass().getSimpleName()
                        )),
                        request.traceId()
                );
                pollIntervalMs = nextPollInterval(pollIntervalMs, maxPollIntervalMs,
                        polling.getChildTaskPollBackoffMultiplier());
                continue;
            }
            if (System.nanoTime() - startedAtNanos >= timeoutNanos) {
                throw deadlineExceeded(request, descriptor, phase, metadata, accepted.asyncTaskId(), lastStatus, timeoutMs);
            }
            pollCount++;
            String currentStatus = status.status() == null ? "UNKNOWN" : status.status();
            if (!Objects.equals(lastStatus, currentStatus)) {
                publish(
                        request.sessionId(),
                        request.taskId(),
                        descriptor.agentId(),
                        "a2a.async.status",
                        "Child async task status updated",
                        extend(metadata, Map.of(
                                "phase", phase,
                                "asyncTaskId", accepted.asyncTaskId(),
                                "status", currentStatus,
                                "pollCount", pollCount
                        )),
                        request.traceId()
                );
                lastStatus = currentStatus;
            }
            if ("COMPLETED".equalsIgnoreCase(currentStatus)) {
                publish(
                        request.sessionId(),
                        request.taskId(),
                        descriptor.agentId(),
                        "a2a.async.completed",
                        "Child async task completed",
                        extend(metadata, Map.of(
                                "phase", phase,
                                "asyncTaskId", accepted.asyncTaskId(),
                                "status", currentStatus,
                                "pollCount", pollCount
                        )),
                        request.traceId()
                );
                if (status.result() == null) {
                    throw new IllegalStateException("async task completed without result");
                }
                publish(
                        request.sessionId(), request.taskId(), descriptor.agentId(), "agent.completed",
                        "Child async agent completed", terminalMetadata(metadata, phase, request, status.result()), request.traceId()
                );
                return status.result();
            }
            if (isTerminalStatus(currentStatus)) {
                publish(
                        request.sessionId(),
                        request.taskId(),
                        descriptor.agentId(),
                        "a2a.async.failed",
                        "Child async task failed",
                        extend(metadata, Map.of(
                                "phase", phase,
                                "asyncTaskId", accepted.asyncTaskId(),
                                "status", currentStatus,
                                "errorMessage", status.errorMessage() == null ? "" : status.errorMessage()
                        )),
                        request.traceId()
                );
                if (status.result() != null) {
                    publish(
                            request.sessionId(), request.taskId(), descriptor.agentId(), "agent.failed",
                            "Child async agent failed", terminalMetadata(metadata, phase, request, status.result()),
                            request.traceId()
                    );
                    return status.result();
                }
                throw new IllegalStateException(status.errorMessage() == null ? "async child task failed" : status.errorMessage());
            }
            pollIntervalMs = nextPollInterval(pollIntervalMs, maxPollIntervalMs,
                    polling.getChildTaskPollBackoffMultiplier());
        }
    }

    private A2aTaskDeadlineExceededException deadlineExceeded(AgentTaskInvokeRequest request,
                                                               RegisteredAgentDescriptor descriptor,
                                                               String phase,
                                                               Map<String, Object> metadata,
                                                               String asyncTaskId,
                                                               String lastStatus,
                                                               long timeoutMs) {
        requestCancellation(descriptor, asyncTaskId);
        publish(
                request.sessionId(), request.taskId(), descriptor.agentId(), "a2a.async.timed_out",
                "Child async task exceeded its configured deadline",
                extend(metadata, Map.of(
                        "phase", phase,
                        "asyncTaskId", asyncTaskId,
                        "status", lastStatus == null ? "UNKNOWN" : lastStatus,
                        "timeoutMs", timeoutMs,
                        "errorCode", "A2A_TASK_DEADLINE_EXCEEDED"
                )),
                request.traceId()
        );
        return new A2aTaskDeadlineExceededException(
                "A2A child task " + asyncTaskId + " exceeded its " + timeoutMs + "ms deadline");
    }

    private void requestCancellation(RegisteredAgentDescriptor descriptor, String asyncTaskId) {
        try {
            var snapshot = credentials == null ? (java.util.function.Supplier<AutoCloseable>) () -> () -> { } : credentials.snapshot();
            CANCELLATION_EXECUTOR.execute(() -> {
                try (var ignored = snapshot.get()) {
                    a2aAgentClient.cancelAsyncTask(descriptor, asyncTaskId);
                } catch (Exception exception) {
                    LOGGER.debug("Best-effort A2A task cancellation failed for {}", asyncTaskId, exception);
                }
            });
        } catch (RuntimeException exception) {
            LOGGER.debug("Unable to schedule best-effort A2A task cancellation for {}", asyncTaskId, exception);
        }
    }

    private A2aAsyncTaskStatusResponse queryAsyncStatusWithin(RegisteredAgentDescriptor descriptor,
                                                              String asyncTaskId,
                                                              long timeoutMs) {
        return executeA2aRequest(
                STATUS_QUERY_EXECUTOR,
                () -> a2aAgentClient.queryAsyncStatus(descriptor, asyncTaskId), timeoutMs, "A2A status query");
    }

    public A2aAsyncTaskStatusResponse queryChildAsyncTaskStatus(RegisteredAgentDescriptor descriptor,
                                                                String asyncTaskId) {
        long timeoutMs = Math.max(1L,
                distributedAgentProperties.getAsyncRuntime().getChildTaskPollRequestTimeoutMs());
        return queryAsyncStatusWithin(descriptor, asyncTaskId, timeoutMs);
    }

    public A2aAsyncTaskStatusResponse reconnectOriginalTask(RegisteredAgentDescriptor descriptor,
                                                           AgentTaskInvokeRequest request, String remoteTaskId) {
        long timeout = Math.max(1L, distributedAgentProperties.getAsyncRuntime().getChildTaskPollRequestTimeoutMs());
        var metadata = lifecycleMetadata(Map.of("asyncTaskId", remoteTaskId), "reconcile", request, false);
        publish(request.sessionId(), request.taskId(), descriptor.agentId(), "a2a.recovery.subscribing",
                "正在核对原远端任务连接", metadata, request.traceId());
        boolean observed = executeA2aRequest(A2A_REQUEST_EXECUTOR,
                () -> a2aAgentClient.resubscribeAsyncTask(descriptor, remoteTaskId, Math.max(1L, timeout - 100L)),
                timeout, "original A2A resubscription");
        // 真实订阅事件只证明连接恢复；业务终态始终经原任务的权威 GET 确认。
        var current = queryChildAsyncTaskStatus(descriptor, remoteTaskId);
        if (observed) publish(request.sessionId(), request.taskId(), descriptor.agentId(), "a2a.recovery.resubscribed",
                "原远端任务连接已核实", extend(metadata, Map.of("status", current.status())), request.traceId());
        return current;
    }

    public A2aAsyncTaskStatusResponse cancelOriginalTask(RegisteredAgentDescriptor descriptor,
                                                        AgentTaskInvokeRequest request, String remoteTaskId) {
        long timeout = Math.max(1L, distributedAgentProperties.getAsyncRuntime().getChildTaskPollRequestTimeoutMs());
        executeA2aRequest(A2A_REQUEST_EXECUTOR, () -> {
            a2aAgentClient.cancelAsyncTask(descriptor, remoteTaskId); return Boolean.TRUE;
        }, timeout, "original A2A cancellation");
        // 取消回执可能晚于已经完成的业务；不替远端猜测取消结果。
        var current = queryChildAsyncTaskStatus(descriptor, remoteTaskId);
        if ("CANCELED".equals(current.status()) || "CANCELLED".equals(current.status()))
            publish(request.sessionId(), request.taskId(), descriptor.agentId(), "a2a.recovery.cancelled",
                    "原远端任务已确认取消", lifecycleMetadata(Map.of("asyncTaskId", remoteTaskId,
                            "status", current.status()), "cancel", request, true), request.traceId());
        return current;
    }

    /** 原官方 SDK 与有界请求执行器复用；普通 A2A 目录不新增营销映射。客户端必须独立重核本次 V3 准入。 */
    public AgentTaskInvokeResponse invokeStudioMarketingGeneration(RegisteredAgentDescriptor descriptor,AgentTaskInvokeRequest request,
                              Consumer<com.bkanent.agent.client.AcceptedA2aTask> observer){
        var input=com.bkanent.common.marketing.StudioMarketingGeneration.verify(request);
        var entry=com.bkanent.agent.authorization.AgentAuthorizationScope.current();
        if(entry==null)throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.AUTHENTICATION_REQUIRED);
        entry.requireRunAssociation();
        var scope=entry.session().context();
        if(!input.runId().equals(scope.runId())||!input.sessionId().equals(scope.sessionId()))
            throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.CONTEXT_CONFLICT);
        entry.session().requirePermission(com.bkanent.common.marketing.StudioMarketingGeneration.OPERATION);
        entry.session().requirePermission("listing.read");
        if(observer!=null)a2aAgentClient.watchAcceptedTasks(request,observer);
        boolean resolved=false;
        try{var response=invokeWithin(descriptor,request,childTaskTimeoutMs());resolved=true;return response;}
        finally{if(resolved&&observer!=null)a2aAgentClient.unwatchAcceptedTasks(request);}
    }

    public AgentTaskInvokeResponse invokeChildSynchronously(RegisteredAgentDescriptor descriptor,
                                                            AgentTaskInvokeRequest request) {
        agentPermissionService.assertCanInvokeChildAgent(descriptor, request);
        return invokeWithin(descriptor, request, childTaskTimeoutMs());
    }

    private AgentTaskInvokeResponse invokeWithin(RegisteredAgentDescriptor descriptor,
                                                 AgentTaskInvokeRequest request,
                                                 long timeoutMs) {
        try {
            return executeA2aRequest(A2A_REQUEST_EXECUTOR,
                    () -> a2aAgentClient.invoke(descriptor, request), timeoutMs, "A2A child invocation");
        } catch (A2aStatusQueryTimeoutException exception) {
            throw new A2aTaskDeadlineExceededException(
                    "A2A child invocation exceeded its " + timeoutMs + "ms deadline", exception);
        }
    }

    private AgentTaskInvokeResponse streamWithin(RegisteredAgentDescriptor descriptor,
                                                 AgentTaskInvokeRequest request,
                                                 Consumer<ChildAgentStreamEvent> eventConsumer,
                                                 long timeoutMs,
                                                 AtomicReference<String> remoteTaskId) {
        AtomicBoolean active = new AtomicBoolean(true);
        try {
            return executeA2aRequest(A2A_REQUEST_EXECUTOR, () -> a2aAgentClient.stream(descriptor, request, event -> {
                if (!active.get() || event == null) {
                    return;
                }
                String taskId = childTaskId(event.metadata());
                if (taskId != null) {
                    remoteTaskId.set(taskId);
                }
                eventConsumer.accept(event);
            }), timeoutMs, "A2A child streaming invocation");
        } catch (A2aStatusQueryTimeoutException exception) {
            active.set(false);
            String taskId = remoteTaskId.get();
            if (taskId != null) {
                requestCancellation(descriptor, taskId);
            }
            throw new A2aTaskDeadlineExceededException(
                    "A2A child stream exceeded its " + timeoutMs + "ms deadline", exception);
        } finally {
            active.set(false);
        }
    }

    private String childTaskId(Map<String, Object> metadata) {
        if (metadata == null) {
            return null;
        }
        Object value = metadata.get("childTaskId");
        if (value == null) {
            value = metadata.get("taskId");
        }
        String taskId = value == null ? null : String.valueOf(value).trim();
        return taskId == null || taskId.isEmpty() ? null : taskId;
    }

    private long childTaskTimeoutMs() {
        return Math.max(1L, distributedAgentProperties.getAsyncRuntime().getChildTaskTimeoutMs());
    }

    private A2aAsyncTaskCreateResponse submitAsyncWithin(RegisteredAgentDescriptor descriptor,
                                                        AgentTaskInvokeRequest request,
                                                        long timeoutMs) {
        try {
            return executeA2aRequest(A2A_REQUEST_EXECUTOR,
                    () -> a2aAgentClient.submitAsync(descriptor, request),
                    timeoutMs, "A2A async submission");
        } catch (RuntimeException exception) {
            throw new A2aTaskSubmissionOutcomeUnknownException(
                    "A2A child task submission outcome is unknown; automatic resubmission is suppressed", exception);
        }
    }

    private <T> T executeA2aRequest(ThreadPoolExecutor executor,
                                    Callable<T> request,
                                    long timeoutMs,
                                    String operation) {
        var snapshot = credentials == null ? (java.util.function.Supplier<AutoCloseable>) () -> () -> { } : credentials.snapshot();
        Future<T> future = executor.submit(() -> { try (var ignored = snapshot.get()) { return request.call(); } });
        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException exception) {
            future.cancel(true);
            if (future instanceof Runnable runnable) {
                executor.remove(runnable);
            }
            throw new A2aStatusQueryTimeoutException(operation + " exceeded its " + timeoutMs + "ms request timeout");
        } catch (InterruptedException exception) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new IllegalStateException(operation + " interrupted", exception);
        } catch (ExecutionException exception) {
            Throwable cause = exception.getCause();
            if (cause instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException(operation + " failed", cause);
        }
    }

    private static ThreadFactory daemonThreadFactory(String name) {
        return runnable -> {
            Thread thread = new Thread(runnable, name);
            thread.setDaemon(true);
            return thread;
        };
    }

    private long jitterPollInterval(long intervalMs, int jitterPercent) {
        int boundedPercent = Math.max(0, Math.min(50, jitterPercent));
        if (boundedPercent == 0) {
            return intervalMs;
        }
        long jitterRange = Math.max(1L, intervalMs * boundedPercent / 100L);
        long minimum = Math.max(1L, intervalMs - jitterRange);
        long maximum = Math.max(minimum, intervalMs + jitterRange);
        return ThreadLocalRandom.current().nextLong(minimum, maximum + 1L);
    }

    private long nextPollInterval(long currentMs, long maximumMs, double multiplier) {
        double safeMultiplier = Double.isFinite(multiplier) ? Math.max(1.0d, multiplier) : 1.0d;
        double increased = currentMs * safeMultiplier;
        long next = increased >= Long.MAX_VALUE ? Long.MAX_VALUE : (long) Math.ceil(increased);
        return Math.min(maximumMs, Math.max(currentMs + 1L, next));
    }

    private boolean shouldUseStreaming(RegisteredAgentDescriptor descriptor, AgentTaskInvokeRequest request) {
        return Boolean.TRUE.equals(request.stream())
                && descriptor.agentCard() != null
                && Boolean.TRUE.equals(descriptor.agentCard().supportsStreaming())
                && distributedAgentProperties.getStreaming().isEnabled()
                && a2aAgentClient.supportsStreaming(descriptor, request);
    }

    private boolean shouldUseAsync(RegisteredAgentDescriptor descriptor, AgentTaskInvokeRequest request) {
        if (descriptor.agentCard() == null || !Boolean.TRUE.equals(descriptor.agentCard().supportsAsyncTask())) {
            return false;
        }
        if (Boolean.TRUE.equals(request.stream())) {
            return true;
        }
        if (request.structuredContext() == null) {
            return false;
        }
        return Boolean.TRUE.equals(request.structuredContext().get("forceAsyncA2a"))
                || Boolean.TRUE.equals(request.structuredContext().get("requestStream"));
    }

    private boolean isTerminalStatus(String status) {
        return "FAILED".equalsIgnoreCase(status)
                || "CANCELLED".equalsIgnoreCase(status)
                || "REJECTED".equalsIgnoreCase(status);
    }

    private String terminalEventType(AgentTaskInvokeResponse response) {
        return isSuccessfulResponse(response) ? "agent.completed" : "agent.failed";
    }

    private String terminalContent(AgentTaskInvokeResponse response) {
        return isSuccessfulResponse(response) ? "Child agent completed" : "Child agent failed";
    }

    private boolean isSuccessfulResponse(AgentTaskInvokeResponse response) {
        return response != null && ("COMPLETED".equalsIgnoreCase(response.status())
                || "SUCCESS".equalsIgnoreCase(response.status()));
    }

    private Map<String, Object> extend(Map<String, Object> metadata, Map<String, Object> addition) {
        Map<String, Object> merged = new LinkedHashMap<>(metadata == null ? Map.of() : metadata);
        merged.putAll(addition);
        return merged;
    }

    private boolean isRateLimited(ChildAgentStreamEvent event,
                                  AtomicReference<Long> rateWindowStartedAt,
                                  AtomicReference<Integer> rateWindowCount) {
        if (!"agent.delta".equals(event.eventType())) {
            return false;
        }
        long now = System.currentTimeMillis();
        long started = rateWindowStartedAt.get();
        if (now - started >= 1000L) {
            rateWindowStartedAt.set(now);
            rateWindowCount.set(0);
        }
        int count = rateWindowCount.updateAndGet(value -> value + 1);
        return count > Math.max(1, distributedAgentProperties.getStreaming().getMaxDeltaEventsPerSecond());
    }

    private String limitContent(String content, String eventType) {
        String normalized = com.bkanent.common.agent.AgentOutputSanitizer.sanitizeText(content == null ? "" : content);
        int limit = "agent.delta".equals(eventType)
                ? distributedAgentProperties.getStreaming().getMaxDeltaChars()
                : distributedAgentProperties.getStreaming().getMaxMetadataChars();
        if (limit <= 0 || normalized.length() <= limit) {
            return normalized;
        }
        return normalized.substring(0, limit) + "…";
    }

    private Map<String, Object> sanitizeMetadata(Map<String, Object> metadata) {
        if (metadata == null || metadata.isEmpty()) {
            return new LinkedHashMap<>();
        }
        Map<String, Object> sanitized = com.bkanent.common.agent.AgentOutputSanitizer.sanitizeMap(metadata);
        for (String key : java.util.List.of("phase", "terminal", "visibility", "parentTaskId", "childRunId",
                "branchId", "result", "memoryRefs", "exportState", "memoryVersion", "memoryIndexState")) {
            sanitized.remove(key);
        }
        return sanitized;
    }

    private Map<String, Object> lifecycleMetadata(Map<String, Object> metadata,
                                                  String phase,
                                                  AgentTaskInvokeRequest request,
                                                  boolean terminal) {
        Map<String, Object> lifecycle = extend(metadata, Map.of(
                "phase", phase == null ? "child_agent" : phase,
                "terminal", terminal,
                "visibility", "progress"
        ));
        addIfText(lifecycle, "childRunId", request.structuredContext(), "childRunId");
        lifecycle.remove("parentTaskId");
        addIfText(lifecycle, "parentTaskId", request.parentTaskId());
        addIfText(lifecycle, "branchId", request.structuredContext(), "branchId");
        return lifecycle;
    }

    private Map<String, Object> terminalMetadata(Map<String, Object> metadata,
                                                 String phase,
                                                 AgentTaskInvokeRequest request,
                                                 AgentTaskInvokeResponse response) {
        Map<String, Object> lifecycle = lifecycleMetadata(metadata, phase, request, true);
        if (response == null) {
            return lifecycle;
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", response.status());
        result.put("remoteTaskId", readRemoteTaskId(response));
        result.put("artifactIds", response.artifactIds() == null ? java.util.List.of() : response.artifactIds());
        result.put("structuredOutput", sanitizeResultValue(response.structuredOutput()));
        result.put("nextHints", response.nextHints() == null ? java.util.List.of() : response.nextHints());
        result.put("summary", response.summary() == null ? "" : response.summary());
        if (response.memoryExport() != null) {
            result.put("memoryRefs", response.memoryExport().memoryRefs());
            result.put("exportState", response.memoryExport().exportState());
            if (response.memoryExport().version() != null) result.put("memoryVersion", response.memoryExport().version());
            if (response.memoryExport().indexState() != null) {
                result.put("memoryIndexState", response.memoryExport().indexState().name());
            }
        }
        Object error = response.structuredOutput() == null ? null : response.structuredOutput().get("error");
        if (error != null) {
            result.put("error", error);
        }
        lifecycle.put("result", result);
        String remoteTaskId = readRemoteTaskId(response);
        if (remoteTaskId != null) {
            lifecycle.put("childTaskId", remoteTaskId);
        }
        return lifecycle;
    }

    private String readRemoteTaskId(AgentTaskInvokeResponse response) {
        if (response == null || response.structuredOutput() == null) {
            return null;
        }
        Object value = response.structuredOutput().get("remoteTaskId");
        return value == null || String.valueOf(value).isBlank() ? null : String.valueOf(value);
    }

    private Object sanitizeResultValue(Object value) {
        return com.bkanent.common.agent.AgentOutputSanitizer.sanitizeValue(value);
    }

    private void addIfText(Map<String, Object> metadata, String key, String value) {
        if (value != null && !value.isBlank()) {
            metadata.putIfAbsent(key, value);
        }
    }

    private void addIfText(Map<String, Object> metadata,
                           String key,
                           Map<String, Object> source,
                           String sourceKey) {
        if (source == null) {
            return;
        }
        Object value = source.get(sourceKey);
        if (value != null && !String.valueOf(value).isBlank()) {
            metadata.putIfAbsent(key, value);
        }
    }

    private void publish(String sessionId,
                         String taskId,
                         String agentId,
                         String eventType,
                         String content,
                         Map<String, Object> metadata,
                         String traceId) {
        sessionStreamService.publish(new SessionStreamEvent(
                sessionId,
                taskId,
                agentId,
                eventType,
                content,
                metadata,
                traceId,
                System.currentTimeMillis()
        ));
    }

    private void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("async child task polling interrupted", exception);
        }
    }
}
