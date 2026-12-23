package com.bkanent.agent.mcp;

import com.bkanent.agent.config.AgentAuthorizationProperties;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.mcp.DynamicMcpClientManager;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.Test;
import org.springframework.ai.mcp.client.common.autoconfigure.NamedClientMcpTransport;
import org.springframework.ai.mcp.client.common.autoconfigure.properties.McpStreamableHttpClientProperties;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AgentMarketingMcpWiringTest {
    private final AgentMcpAuthorizationConfiguration config = new AgentMcpAuthorizationConfiguration();

    @Test
    void onlyExplicitTypedLocalMarketingConnectionIsAdaptedAndMissingOrAmbiguousIsRejected() {
        var configured = client("marketing-mcp-server");
        var other = client("other-mcp-server");
        assertThat(config.approvedMarketingMcpClient(support(false), new StaticListableBeanFactory())).isEmpty();
        assertThat(config.approvedMarketingMcpClient(support(true), registry(List.of(configured, other),
                List.of(transport("marketing-mcp-server"), transport("other-mcp-server")))))
                .containsExactlyEntriesOf(Map.of("marketing-mcp-server", configured));

        for (var bad : List.of(registry(List.of(configured), List.of(transport("other-mcp-server"))),
                registry(List.of(other), List.of(transport("marketing-mcp-server"))),
                registry(List.of(configured, client("marketing-mcp-server")), List.of(transport("marketing-mcp-server"))),
                registry(List.of(configured), List.of(transport("marketing-mcp-server"), transport("marketing-mcp-server"))))) {
            assertThatThrownBy(() -> config.approvedMarketingMcpClient(support(true), bad))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void formalClientNeverListsOrInvokesLegacyPublicationWriteTools() {
        var sdk = client("marketing-mcp-server");
        List<String> legacy = List.of("prepareMarketingCampaign", "confirmMarketingCampaign",
                "reconcileMarketingCampaignAttempt");
        var listing = java.util.stream.Stream.concat(
                java.util.stream.Stream.of("createMarketingContentDraft", "getMarketingCampaignReceipt"), legacy.stream())
                .map(name -> McpSchema.Tool.builder().name(name).description(name)
                        .inputSchema(new McpSchema.JsonSchema("object", Map.of(), List.of(), false, null, null)).build()).toList();
        when(sdk.listTools()).thenReturn(new McpSchema.ListToolsResult(listing, null));
        var dynamic = mock(DynamicMcpClientManager.class);
        when(dynamic.dynamicClients()).thenReturn(Map.of());
        var client = new HttpAgentMcpClient(Map.of("marketing-mcp-server", sdk), new ObjectMapper(), dynamic);
        assertThat(client.listTools()).extracting(tool -> tool.toolName())
                .containsExactly("createMarketingContentDraft", "getMarketingCampaignReceipt");
        for (String tool : legacy) {
            assertThatThrownBy(() -> client.callTool("marketing-mcp-server", tool, Map.of()))
                    .isInstanceOfSatisfying(AuthzException.class,
                            denied -> assertThat(denied.code()).isEqualTo(AuthzErrorCode.PERMISSION_DENIED));
        }
        verify(sdk, never()).callTool(org.mockito.ArgumentMatchers.any());
    }

    private static AgentMcpAuthorizationSupport support(boolean allowed) {
        var authorization = new AgentAuthorizationProperties();
        authorization.setEnabled(true);
        var http = new McpStreamableHttpClientProperties();
        if (allowed) {
            authorization.setMcpTargetAudiences(Map.of("marketing-mcp-server", "marketing-content-service"));
            http.getConnections().put("marketing-mcp-server",
                    new McpStreamableHttpClientProperties.ConnectionParameters("http://127.0.0.1:9008", "/mcp"));
        }
        return new AgentMcpAuthorizationSupport(authorization, http);
    }

    private static StaticListableBeanFactory registry(List<McpSyncClient> clients, List<NamedClientMcpTransport> transports) {
        return new StaticListableBeanFactory(Map.of("mcpSyncClients", clients, "streamableHttpHttpClientTransports", transports));
    }

    private static NamedClientMcpTransport transport(String name) {
        return new NamedClientMcpTransport(name, mock(McpClientTransport.class));
    }

    private static McpSyncClient client(String localTitle) {
        var c = mock(McpSyncClient.class);
        when(c.getClientInfo()).thenReturn(new McpSchema.Implementation("local-sdk-" + localTitle, localTitle, "1.0"));
        return c;
    }
}
