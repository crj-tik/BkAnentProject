package com.bkanent.agent.client;

import com.bkanent.agent.registry.RegisteredAgentDescriptor;
import com.bkanent.common.agent.A2aAsyncTaskCreateResponse;
import com.bkanent.common.agent.A2aAsyncTaskStatusResponse;
import com.bkanent.common.agent.AgentTaskInvokeRequest;
import com.bkanent.common.agent.AgentTaskInvokeResponse;

import java.util.function.Consumer;

/**
 * A2aAgentClient A2A 调用客户端。
 */
public interface A2aAgentClient {

    default void watchAcceptedTasks(AgentTaskInvokeRequest request, Consumer<AcceptedA2aTask> observer) {}
    default void unwatchAcceptedTasks(AgentTaskInvokeRequest request) {}

    AgentTaskInvokeResponse invoke(RegisteredAgentDescriptor descriptor, AgentTaskInvokeRequest request);

    default boolean supportsStreaming(RegisteredAgentDescriptor descriptor, AgentTaskInvokeRequest request) {
        return false;
    }

    default AgentTaskInvokeResponse stream(RegisteredAgentDescriptor descriptor,
                                           AgentTaskInvokeRequest request,
                                           Consumer<ChildAgentStreamEvent> eventConsumer) {
        throw new UnsupportedOperationException("streaming is not supported by the child agent client");
    }

    A2aAsyncTaskCreateResponse submitAsync(RegisteredAgentDescriptor descriptor, AgentTaskInvokeRequest request);

    A2aAsyncTaskStatusResponse queryAsyncStatus(RegisteredAgentDescriptor descriptor, String asyncTaskId);

    default void restoreAsyncTask(RegisteredAgentDescriptor acceptedDescriptor, String asyncTaskId,
                                  AgentTaskInvokeRequest request) {
        throw new UnsupportedOperationException("remote task binding recovery is not supported");
    }

    default boolean resubscribeAsyncTask(RegisteredAgentDescriptor descriptor, String asyncTaskId, long timeoutMs) {
        throw new UnsupportedOperationException("original task resubscription is not supported");
    }

    default void cancelAsyncTask(RegisteredAgentDescriptor descriptor, String asyncTaskId) {
        // Optional for A2A clients that do not support task cancellation.
    }
}
