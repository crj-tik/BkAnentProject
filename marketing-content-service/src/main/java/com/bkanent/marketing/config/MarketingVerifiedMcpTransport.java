package com.bkanent.marketing.config;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.mcp.authz.McpAuthorizationContract;
import com.bkanent.common.mcp.authz.McpAuthorizationScope;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.jackson.JacksonMcpJsonMapper;
import io.modelcontextprotocol.server.McpAsyncServerExchange;
import io.modelcontextprotocol.server.McpSyncServerExchange;
import io.modelcontextprotocol.server.transport.WebMvcStreamableServerTransportProvider;
import java.util.Map;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.mcp.server.common.autoconfigure.properties.McpServerStreamableHttpProperties;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.function.ServerRequest;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "mcp.authorization.server.enabled", havingValue = "true")
@ConditionalOnProperty(name = "spring.ai.mcp.server.protocol", havingValue = "STREAMABLE")
@ConditionalOnProperty(name = "spring.ai.mcp.server.enabled", havingValue = "true", matchIfMissing = true)
public class MarketingVerifiedMcpTransport {
    private static final String VERIFIED = MarketingVerifiedMcpTransport.class.getName() + ".verified";

    @Bean
    WebMvcStreamableServerTransportProvider marketingVerifiedStreamableTransport(
            @Qualifier("mcpServerObjectMapper") ObjectMapper mapper, McpServerStreamableHttpProperties properties) {
        return WebMvcStreamableServerTransportProvider.builder()
                .jsonMapper(new JacksonMcpJsonMapper(mapper))
                .mcpEndpoint(properties.getMcpEndpoint())
                .keepAliveInterval(properties.getKeepAliveInterval())
                .disallowDelete(properties.isDisallowDelete())
                .contextExtractor(MarketingVerifiedMcpTransport::extract)
                .build();
    }

    static McpTransportContext extract(ServerRequest request) {
        // 只携带校验器已建立的本次 Servlet 请求属性，不信任消息参数、客户端头或连接会话。
        Object verified = request.servletRequest().getAttribute(McpAuthorizationScope.REQUEST_ATTRIBUTE);
        return verified instanceof McpAuthorizationContract.Verified
                ? McpTransportContext.create(Map.of(VERIFIED, verified)) : McpTransportContext.EMPTY;
    }

    static ToolCallback bind(ToolCallback delegate) {
        String name = delegate.getToolDefinition().name();
        String op = switch (name) {
            case "createMarketingContentDraft" -> "marketing.content.create.own";
            case "getMarketingCampaignReceipt" -> "marketing.campaign.read";
            default -> null;
        };
        if (op == null) return delegate;
        return new ToolCallback() {
            @Override public ToolDefinition getToolDefinition() { return delegate.getToolDefinition(); }
            @Override public ToolMetadata getToolMetadata() { return delegate.getToolMetadata(); }
            @Override public String call(String input) { return call(input, null); }
            @Override public String call(String input, ToolContext context) {
                var exchange = context == null ? null : context.getContext().get("exchange");
                var transport = exchange instanceof McpAsyncServerExchange async ? async.transportContext()
                        : exchange instanceof McpSyncServerExchange sync ? sync.transportContext() : null;
                Object proof = transport == null ? null : transport.get(VERIFIED);
                if (!(proof instanceof McpAuthorizationContract.Verified verified)) {
                    throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
                }
                if (!name.equals(verified.toolName()) || !"agent-service".equals(verified.callerService())
                        || !"marketing-content-service".equals(verified.audience())) {
                    throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
                }
                // 回调可能换线程；只在本次确切工具内重建作用域，并重新核对操作和有效期。
                try (var ignored = McpAuthorizationScope.open(verified)) {
                    McpAuthorizationScope.requireOperation(op);
                    return delegate.call(input, context);
                } catch (RuntimeException failure) {
                    throw failure;
                } catch (Exception failure) {
                    throw new IllegalStateException("MCP request scope cleanup failed", failure);
                }
            }
        };
    }
}
