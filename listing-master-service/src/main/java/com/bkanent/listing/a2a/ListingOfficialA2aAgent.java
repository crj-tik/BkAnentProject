package com.bkanent.listing.a2a;

import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.bkanent.common.skill.core.SkillRegistry;
import com.bkanent.common.skill.runtime.SkillRoutingModelInterceptor;
import com.bkanent.common.skill.runtime.SkillTool;
import com.bkanent.common.a2a.A2aOutputPolicy;
import com.bkanent.common.a2a.A2aMemoryAgentHook;
import com.bkanent.common.a2a.A2aMemoryHookFactory;
import com.bkanent.common.a2a.OfficialA2aAgentExecutor;
import com.bkanent.listing.config.ListingAgentProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.a2a.server.agentexecution.AgentExecutor;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

@Component
public class ListingOfficialA2aAgent {

    private static final String OUTPUT_KEY = "output";
    private static final String DOMAIN = "listing";

    private final ReactAgent reactAgent;
    private final SkillRegistry skillRegistry;
    private final A2aMemoryAgentHook memoryHook;
    private List<ToolCallback> executionTools;

    public ListingOfficialA2aAgent(ChatModel chatModel,
                                   ListingAgentProperties properties,
                                   @Qualifier("listingToolCallbackProvider") ToolCallbackProvider toolCallbackProvider,
                                   SkillRegistry skillRegistry,
                                   A2aMemoryHookFactory memoryHookFactory) {
        this.skillRegistry = skillRegistry;
        this.memoryHook = memoryHookFactory.create("listing-master-service", DOMAIN, "listing-agent", chatModel);
        this.reactAgent = buildAgent(chatModel, properties, toolCallbackProvider, skillRegistry);
    }

    private ReactAgent buildAgent(ChatModel chatModel,
                                  ListingAgentProperties properties,
                                  ToolCallbackProvider toolCallbackProvider,
                                  SkillRegistry skillRegistry) {
        List<ToolCallback> tools = new ArrayList<>(Arrays.asList(toolCallbackProvider.getToolCallbacks()));
        tools.add(new SkillTool(skillRegistry, DOMAIN));
        executionTools = List.copyOf(tools);
        return ReactAgent.builder()
                .name("listing-agent")
                .description("Responsible for authorized property listing search, recommendation, version-bound comparison, and summary")
                .model(chatModel)
                .systemPrompt(properties.getSystemPrompt())
                .tools(tools)
                .hooks(memoryHook)
                .interceptors(new com.bkanent.common.a2a.A2aAuthenticationToolInterceptor(), new A2aSupervisorContextInterceptor(),
                        new SkillRoutingModelInterceptor(skillRegistry, DOMAIN),
                        new com.bkanent.common.skill.runtime.SkillRoutingToolInterceptor())
                .outputKey(OUTPUT_KEY)
                .build();
    }

    @Bean
    public ReactAgent listingReactAgent() {
        return reactAgent;
    }

    @Bean
    public io.a2a.spec.AgentCard listingPublishedAgentCard(
            com.alibaba.cloud.ai.a2a.autoconfigure.A2aServerProperties server,
            com.alibaba.cloud.ai.a2a.autoconfigure.A2aServerAgentCardProperties card) {
        var original = com.bkanent.common.a2a.SkillAgentCardPublisher.publish(
                new com.alibaba.cloud.ai.a2a.autoconfigure.server.A2aServerAgentCardAutoConfiguration()
                        .agentCard(reactAgent, server, card), skillRegistry, "listing");
        return ListingComparisonContractPublication.publish(original);
    }

    @Bean
    public AgentExecutor listingA2aAgentExecutor(ObjectMapper objectMapper,
                                                  com.bkanent.common.a2a.A2aExecutionProperties execution,
                                                  ListingSnapshotWorkflowHandler snapshotHandler) {
        return new OfficialA2aAgentExecutor(reactAgent, objectMapper, A2aOutputPolicy.structured("listing"),
                skillRegistry, DOMAIN, executionTools, execution.getStreamTimeoutMs(), memoryHook, snapshotHandler);
    }
}
