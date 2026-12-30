package com.bkanent.marketing.a2a;

import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.bkanent.common.skill.core.SkillRegistry;
import com.bkanent.common.skill.runtime.SkillTool;
import com.bkanent.common.skill.runtime.SkillRoutingModelInterceptor;
import com.bkanent.common.skill.runtime.SkillRoutingToolInterceptor;
import org.springframework.ai.tool.ToolCallback;
import java.util.List;
import java.util.ArrayList;
import java.util.Arrays;
import com.bkanent.common.a2a.A2aOutputPolicy;
import com.bkanent.common.a2a.OfficialA2aAgentExecutor;
import com.bkanent.marketing.config.MarketingAgentProperties;
import com.bkanent.marketing.draft.MarketingDraftWorkflowHandler;
import com.bkanent.marketing.tool.MarketingTools;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.a2a.server.agentexecution.AgentExecutor;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.stereotype.Component;

@Component
public class MarketingOfficialA2aAgent {

    private static final String OUTPUT_KEY = "output";

    private final ReactAgent reactAgent;
    private final SkillRegistry skillRegistry;
    private final List<ToolCallback> executionTools;
    private final com.bkanent.common.a2a.A2aMemoryAgentHook memoryHook;
    private final MarketingDraftWorkflowHandler workflowHandler;
    @org.springframework.beans.factory.annotation.Value("${marketing.studio.v3.generation-enabled:false}")
    private boolean studioGeneration;

    public MarketingOfficialA2aAgent(ChatModel chatModel,
                                     MarketingAgentProperties properties,
                                     MarketingTools marketingTools, SkillRegistry skillRegistry,
                                     com.bkanent.common.a2a.A2aMemoryHookFactory memoryHookFactory,
                                     MarketingDraftWorkflowHandler workflowHandler) {
        this.skillRegistry = skillRegistry;
        this.workflowHandler = workflowHandler;
        this.memoryHook = memoryHookFactory.create("marketing-content-service", "marketing", "marketing-agent", chatModel);
        List<ToolCallback> tools = new ArrayList<>(Arrays.asList(
                MethodToolCallbackProvider.builder().toolObjects(marketingTools).build().getToolCallbacks()));
        tools.add(new SkillTool(skillRegistry, "marketing"));
        this.executionTools = List.copyOf(tools);
        this.reactAgent = ReactAgent.builder()
                .name("marketing-agent")
                .description("Responsible for marketing copy generation, draft creation and authenticated campaign preparation")
                .model(chatModel)
                .systemPrompt(properties.getSystemPrompt())
                .tools(tools)
                .hooks(memoryHook)
                .interceptors(new com.bkanent.common.a2a.A2aAuthenticationToolInterceptor(), new A2aSupervisorContextInterceptor(),
                        new SkillRoutingModelInterceptor(skillRegistry, "marketing"), StudioMarketingGenerationFence.model(),
                        StudioMarketingGenerationFence.tools(),new SkillRoutingToolInterceptor())
                .outputKey(OUTPUT_KEY)
                .build();
    }

    @Bean
    public ReactAgent marketingReactAgent() {
        return reactAgent;
    }

    @Bean
    public io.a2a.spec.AgentCard marketingPublishedAgentCard(
            com.alibaba.cloud.ai.a2a.autoconfigure.A2aServerProperties server,
            com.alibaba.cloud.ai.a2a.autoconfigure.A2aServerAgentCardProperties card) {
        return com.bkanent.common.a2a.SkillAgentCardPublisher.publish(
                new com.alibaba.cloud.ai.a2a.autoconfigure.server.A2aServerAgentCardAutoConfiguration()
                        .agentCard(reactAgent, server, card), skillRegistry, "marketing");
    }

    @Bean
    public AgentExecutor marketingA2aAgentExecutor(ObjectMapper objectMapper, com.bkanent.common.a2a.A2aExecutionProperties execution) {
        return new OfficialA2aAgentExecutor(reactAgent, objectMapper, A2aOutputPolicy.structured("marketing"),
                skillRegistry, "marketing", executionTools, execution.getStreamTimeoutMs(), memoryHook, request->{
                    if(StudioMarketingGenerationFence.verify(request,skillRegistry,studioGeneration))return null;
                    return workflowHandler.handle(request);
                });
    }
}
