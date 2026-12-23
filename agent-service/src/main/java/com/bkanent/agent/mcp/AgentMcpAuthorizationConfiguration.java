package com.bkanent.agent.mcp;

import com.bkanent.agent.config.AgentAuthorizationProperties;
import io.modelcontextprotocol.client.McpSyncClient;
import org.springframework.ai.mcp.client.common.autoconfigure.NamedClientMcpTransport;
import org.springframework.beans.factory.BeanFactory;
import java.util.List;
import java.util.Map;
import org.springframework.ai.mcp.client.common.autoconfigure.properties.McpStreamableHttpClientProperties;
import org.springframework.ai.mcp.customizer.McpSyncClientCustomizer;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

@Configuration(proxyBeanMethods = false)
public class AgentMcpAuthorizationConfiguration {
    @Bean
    @ConditionalOnProperty(prefix = "agent.authorization", name = "enabled", havingValue = "true")
    public AgentMcpAuthorizationSupport agentMcpAuthorizationSupport(
            AgentAuthorizationProperties authorization, McpStreamableHttpClientProperties connections) {
        return new AgentMcpAuthorizationSupport(authorization, connections);
    }

    @Bean("mcpClientsByName")
    @ConditionalOnProperty(prefix = "agent.authorization", name = "enabled", havingValue = "true")
    public Map<String, McpSyncClient> approvedMarketingMcpClient(AgentMcpAuthorizationSupport support, BeanFactory beans) {
        String name = AgentMcpNames.MARKETING_SERVER;
        if (support.target(name) == null) return Map.of();

        // 只接已声明的本地 HTTP 流式连接；不相信远端报告的服务名，也不接同名动态或其他协议客户端。
        var transports = sdkList(beans, "streamableHttpHttpClientTransports", NamedClientMcpTransport.class);
        var clients = sdkList(beans, "mcpSyncClients", McpSyncClient.class);
        var matching = clients.stream().filter(client -> name.equals(client.getClientInfo().title())).toList();
        if (transports.stream().filter(transport -> name.equals(transport.name())).count() != 1 || matching.size() != 1) {
            throw new IllegalStateException("Expected exactly one configured Marketing streamable HTTP MCP client");
        }
        return Map.of(name, matching.get(0));
    }

    private static <T> List<T> sdkList(BeanFactory beans, String beanName, Class<T> elementType) {
        if (!beans.containsBean(beanName)) return List.of();
        if (!(beans.getBean(beanName) instanceof List<?> values)) {
            throw new IllegalStateException("Unexpected MCP SDK registration");
        }
        return values.stream().map(elementType::cast).toList();
    }

    @Bean
    @ConditionalOnProperty(prefix = "agent.authorization", name = "enabled", havingValue = "true")
    public AgentMcpAuthorizationTransportCustomizer agentMcpAuthorizationTransportCustomizer(
            AgentAuthorizationProperties authorization, AgentMcpAuthorizationSupport support) {
        return new AgentMcpAuthorizationTransportCustomizer(authorization, support, Clock.systemUTC());
    }
}
