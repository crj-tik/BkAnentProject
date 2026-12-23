package com.bkanent.marketing.config;

import com.bkanent.common.authz.AuthorizationContext;
import com.bkanent.common.authz.AuthorizationStatus;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzFreshness;
import com.bkanent.common.authz.DelegationBinding;
import com.bkanent.common.mcp.authz.McpAuthorizationContract;
import com.bkanent.common.mcp.authz.McpAuthorizationScope;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.server.McpAsyncServerExchange;
import io.modelcontextprotocol.server.McpSyncServerExchange;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.function.ServerRequest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MarketingVerifiedMcpTransportTest {
    private static final String DRAFT = "createMarketingContentDraft";
    private static final String RECEIPT = "getMarketingCampaignReceipt";
    private static final String CREATE = "marketing.content.create.own";
    private static final String READ = "marketing.campaign.read";

    @Test void twoRealWorkerThreadsUseOnlyTheVerifiedContextForTheirOwnToolAndClearIt() throws Exception {
        var concurrent = new CyclicBarrier(2);
        ToolCallback draft = MarketingVerifiedMcpTransport.bind(delegate(DRAFT, () -> {
            await(concurrent);
            return McpAuthorizationScope.requireActor();
        }));
        ToolCallback receipt = MarketingVerifiedMcpTransport.bind(delegate(RECEIPT, () -> {
            await(concurrent);
            return McpAuthorizationScope.requireActor();
        }));
        var workers = Executors.newFixedThreadPool(2);
        try {
            var a = workers.submit(() -> run(draft, exchange(proof("41", DRAFT, CREATE, 12), true)));
            var b = workers.submit(() -> run(receipt, exchange(proof("42", RECEIPT, READ, 12), false)));
            assertThat(a.get(5, TimeUnit.SECONDS)).isEqualTo("41");
            assertThat(b.get(5, TimeUnit.SECONDS)).isEqualTo("42");
            assertThat(McpAuthorizationScope.current()).isNull();
        } finally { workers.shutdownNow(); }
    }

    @Test void wrongToolWrongOperationAbsentProofAndExpiryAreDeniedWithoutTouchingTheDelegate() {
        ToolCallback guarded = MarketingVerifiedMcpTransport.bind(delegate(DRAFT, () -> {
            throw new AssertionError("must not call domain tool");
        }));
        deny(AuthzErrorCode.AUTHENTICATION_REQUIRED, guarded, null);
        deny(AuthzErrorCode.AUTHENTICATION_REQUIRED, guarded,
                new ToolContext(Map.of(McpAuthorizationScope.REQUEST_ATTRIBUTE, proof("41", DRAFT, CREATE, 12))));
        deny(AuthzErrorCode.AUTHENTICATION_REQUIRED, guarded, exchange("not-a-verified-object", true));
        deny(AuthzErrorCode.PERMISSION_DENIED, guarded, exchange(proof("41", RECEIPT, READ, 12), true));
        deny(AuthzErrorCode.PERMISSION_DENIED, guarded, exchange(proof("41", DRAFT, READ, 12), true));
        deny(AuthzErrorCode.EXPIRED, guarded, exchange(proof("41", DRAFT, CREATE, -1), true));
        var legacy = delegate("confirmMarketingCampaign", () -> "");
        assertThat(MarketingVerifiedMcpTransport.bind(legacy)).isSameAs(legacy);
    }

    @Test void failureAlsoClearsVerifiedContext() {
        ToolCallback guarded = MarketingVerifiedMcpTransport.bind(delegate(DRAFT, () -> {
            assertThat(McpAuthorizationScope.requireActor()).isEqualTo("41");
            throw new IllegalStateException("fixture-domain-refusal");
        }));
        assertThrows(IllegalStateException.class, () -> guarded.call("{}", exchange(proof("41", DRAFT, CREATE, 12), true)));
        assertThat(McpAuthorizationScope.current()).isNull();
    }

    private static ToolCallback delegate(String tool, java.util.function.Supplier<String> callback) {
        return new ToolCallback() {
            @Override public ToolDefinition getToolDefinition() {
                return ToolDefinition.builder().name(tool).description("test").inputSchema("{}").build();
            }
            @Override public String call(String input) { return callback.get(); }
            @Override public String call(String input, ToolContext context) { return callback.get(); }
        };
    }

    private static void await(CyclicBarrier barrier) {
        try { barrier.await(4, TimeUnit.SECONDS); }
        catch (Exception failure) { throw new IllegalStateException(failure); }
    }

    private static void deny(AuthzErrorCode code, ToolCallback tool, ToolContext ctx) {
        assertThat(assertThrows(AuthzException.class, () -> tool.call("{}", ctx)).code()).isEqualTo(code);
        assertThat(McpAuthorizationScope.current()).isNull();
    }

    private static String run(ToolCallback tool, ToolContext context) {
        assertThat(McpAuthorizationScope.current()).isNull();
        String result = tool.call("{}", context);
        assertThat(McpAuthorizationScope.current()).isNull();
        return result;
    }

    private static ToolContext exchange(Object proof, boolean async) {
        var req = new MockHttpServletRequest();
        req.setAttribute(McpAuthorizationScope.REQUEST_ATTRIBUTE, proof);
        var server = mock(ServerRequest.class);
        when(server.servletRequest()).thenReturn(req);
        McpTransportContext extracted = MarketingVerifiedMcpTransport.extract(server);
        req.removeAttribute(McpAuthorizationScope.REQUEST_ATTRIBUTE);
        if (async) {
            var sdk = mock(McpAsyncServerExchange.class);
            when(sdk.transportContext()).thenReturn(extracted);
            return new ToolContext(Map.of("exchange", sdk));
        }
        var sdk = mock(McpSyncServerExchange.class);
        when(sdk.transportContext()).thenReturn(extracted);
        return new ToolContext(Map.of("exchange", sdk));
    }

    private static McpAuthorizationContract.Verified proof(String actor, String tool, String op, int expiresIn) {
        long now = Instant.now().getEpochSecond();
        String hash = "0".repeat(64);
        String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        var context = new AuthorizationContext(actor, 1, 1, hash, List.of(op),
                "marketing-content-service", "request-1", "run-1", "session-1", hash, hash, nonce,
                now - 6, now + expiresIn, now + 30, Map.of("BROKER", 9L), "Ed25519", "auth-current", null);
        var freshness = new AuthzFreshness(actor, 1, 1, AuthorizationStatus.ACTIVE,
                hash, now - 6, now + expiresIn, nonce, "Ed25519", "auth-current", null);
        var binding = new DelegationBinding("agent-service", "marketing-content-service", actor,
                List.of(op), "run-1", null, "request-1", hash, hash, nonce, now - 6, now + expiresIn);
        return new McpAuthorizationContract.Verified(actor, "agent-service", "marketing-content-service",
                op, "request-1", tool, context, freshness, binding);
    }
}
