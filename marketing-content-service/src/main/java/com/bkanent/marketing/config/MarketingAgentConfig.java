package com.bkanent.marketing.config;

import com.bkanent.common.tool.McpTool;
import com.bkanent.marketing.tool.MarketingTools;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Arrays;
import java.util.List;

@Configuration
@EnableConfigurationProperties(MarketingAgentProperties.class)
public class MarketingAgentConfig {

    @Bean("marketingChatClient")
    public ChatClient marketingChatClient(ChatModel chatModel, MarketingTools marketingTools) {
        ToolCallbackProvider provider = MethodToolCallbackProvider.builder()
                .toolObjects(marketingTools)
                .build();
        return ChatClient.builder(chatModel)
                .defaultToolCallbacks(provider)
                .build();
    }

    @Bean("mcpToolCallbackProvider")
    public ToolCallbackProvider mcpToolCallbackProvider(List<McpTool> mcpTools) {
        if (mcpTools.isEmpty()) {
            return ToolCallbackProvider.from();
        }
        var provider = MethodToolCallbackProvider.builder().toolObjects(mcpTools.toArray()).build();
        return ToolCallbackProvider.from(Arrays.stream(provider.getToolCallbacks())
                .map(MarketingVerifiedMcpTransport::bind).toArray(ToolCallback[]::new));
    }
}
