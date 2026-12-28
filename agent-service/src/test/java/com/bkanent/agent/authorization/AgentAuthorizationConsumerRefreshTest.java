package com.bkanent.agent.authorization;

import com.bkanent.agent.config.AgentAuthorizationProperties;
import com.bkanent.agent.service.AgentPermissionService;
import com.bkanent.agent.service.PermissionAuditService;
import com.bkanent.common.authz.*;
import com.bkanent.common.rpc.AuthPermissionRpcService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AgentAuthorizationConsumerRefreshTest {
    private static final long NOW = 1_700_000_000L;
    private final MutableClock clock = new MutableClock(NOW);
    private KeyPair authorityKey;
    private KeyPair callerKey;
    private AgentAuthorizationProperties properties;
    private AuthAuthorizationRpcService auth;
    private AuthorizationVersionMonitor monitor;
    private AgentAuthorizationConsumer consumer;
    private AtomicReference<AuthzFreshness> head;
    private Path keyFile;
    private AgentAuthorizationScope.Entry entry;

    @BeforeEach
    void setUp() throws Exception {
        var generator = KeyPairGenerator.getInstance("Ed25519");
        authorityKey = generator.generateKeyPair();
        callerKey = generator.generateKeyPair();
        properties = new AgentAuthorizationProperties();
        properties.setEnabled(true);
        properties.setKeyId("agent-key");
        properties.setPublicKey(Base64.getEncoder().encodeToString(callerKey.getPublic().getEncoded()));
        keyFile = Files.createTempFile("agent-authz-refresh-", ".pem");
        Files.writeString(keyFile, "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getEncoder().encodeToString(callerKey.getPrivate().getEncoded())
                + "\n-----END PRIVATE KEY-----\n");
        properties.setPrivateKeyPath(keyFile.toString());
        properties.setAuthorityPublicKeys(Map.of("auth-key",
                Base64.getEncoder().encodeToString(authorityKey.getPublic().getEncoded())));
        properties.setCapabilityPermissions(Map.of("local:milvusKnowledgeSearch", "agent.rag.search"));
        properties.setBaselineCapabilities(Set.of("local:freeLocalTool"));
        auth = mock(AuthAuthorizationRpcService.class);
        head = new AtomicReference<>();
        monitor = new AuthorizationVersionMonitor(users -> {
            AuthzFreshness value = head.get();
            return value == null ? Map.of() : Map.of("42", value);
        }, properties.authorityKeys(), clock);
        consumer = new AgentAuthorizationConsumer(properties,
                new AuthorizationCache(20, 1_000_000, java.time.Duration.ofMinutes(5), 4),
                monitor, clock, auth);
        entry = admitEntry();
    }

    @AfterEach
    void cleanUp() throws Exception {
        if (keyFile != null) Files.deleteIfExists(keyFile);
    }

    @Test
    void unchangedHeadReusesTheRunSessionWithoutAuthRefresh() throws Exception {
        head.set(entry.session().freshness());
        try (var scope = AgentAuthorizationScope.open(entry)) {
            assertThat(consumer.checkPlanning(entry, "real-token")).isEqualTo(AuthorizationLocalState.VALID);
            entry.session().requirePermission("agent.workflow.read");
        }
        verifyNoInteractions(auth);
    }

    @Test
    void versionedPermissionChecksUseTheSignedActorAndLocalSessionOnly() throws Exception {
        AuthPermissionRpcService legacyAuth = mock(AuthPermissionRpcService.class);
        var permissions = new AgentPermissionService(legacyAuth, mock(PermissionAuditService.class));
        permissions.setAuthorizationProperties(properties);
        try (var scope = AgentAuthorizationScope.open(entry)) {
            assertThat(permissions.canUseLocalTool("42", "milvusKnowledgeSearch")).isTrue();
            assertThat(permissions.canUseLocalTool("42", "freeLocalTool")).isFalse();
            assertThat(permissions.canUseLocalTool("42", "unknownTool")).isFalse();
            assertThat(permissions.canInvokeMcpTool("42", "marketing-mcp-server", "createMarketingContentDraft")).isFalse();
            assertThatThrownBy(() -> permissions.canUseLocalTool("43", "milvusKnowledgeSearch"))
                    .isInstanceOf(AuthzException.class)
                    .extracting(failure -> ((AuthzException) failure).code())
                    .isEqualTo(AuthzErrorCode.AUTHENTICATION_FAILED);
            assertThatThrownBy(() -> permissions.canUseLocalTool("43", "freeLocalTool"))
                    .isInstanceOf(AuthzException.class)
                    .extracting(failure -> ((AuthzException) failure).code())
                    .isEqualTo(AuthzErrorCode.AUTHENTICATION_FAILED);
        }
        verifyNoInteractions(legacyAuth);
    }

    @Test
    void capturedWorkerContextRestoresSignedActorAndClearsBothThreadLocals() throws Exception {
        var beans = new org.springframework.beans.factory.support.DefaultListableBeanFactory();
        var credentials = new com.bkanent.agent.security.AgentRagCredentialLeaseStore(
                new com.bkanent.agent.config.AgentRagConsumerProperties(),
                beans.getBeanProvider(AuthPermissionRpcService.class), clock);
        AgentPermissionService permissions = new AgentPermissionService(
                mock(AuthPermissionRpcService.class), mock(PermissionAuditService.class));
        permissions.setAuthorizationProperties(properties);
        java.util.function.Supplier<AutoCloseable> captured;
        try (var scope = AgentAuthorizationScope.open(entry);
             var verifiedCredentials = credentials.openVerifiedAuthorization("real-token", entry)) {
            credentials.capture("run-1", "42");
            captured = credentials.snapshot();
        }

        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            worker.submit(() -> {
                try (var restored = captured.get()) {
                    assertThat(AgentAuthorizationScope.current()).isSameAs(entry);
                    assertThat(permissions.canUseLocalTool("42", "milvusKnowledgeSearch")).isTrue();
                    assertThat(credentials.credentials("42").accessToken()).isEqualTo("real-token");
                } catch (Exception failure) {
                    throw new AssertionError(failure);
                }
                assertThat(AgentAuthorizationScope.current()).isNull();
                assertThatThrownBy(() -> credentials.credentials("42"))
                        .hasMessage("AUTHENTICATION_REQUIRED");
            }).get();
        } finally {
            worker.shutdownNow();
        }
    }

    @Test
    void changedHeadRefreshesOnlyTheSameRunAndShrinksItsOriginalPolicy() throws Exception {
        clock.advance(1);
        head.set(freshness(2, AuthzCanonicalHash.snapshotHash(snapshot(2, List.of("agent.chat.use"))),
                clock.instant().getEpochSecond(), "head-nonce-2"));
        when(auth.refreshAuthorization(anyString(), any(), any(), any())).thenAnswer(call -> {
            String token = call.getArgument(0);
            AuthorizationContext original = call.getArgument(1);
            RequestBinding binding = call.getArgument(2);
            CallerProof proof = call.getArgument(3);
            String expectedHash = AuthzCanonicalHash.refreshRequestHash(token, original, binding);
            assertThat(token).isEqualTo("real-token");
            assertThat(binding.method()).isEqualTo("POST");
            assertThat(binding.originalPath()).isEqualTo("/authz/refresh");
            assertThat(binding.runId()).isEqualTo("run-1");
            assertThat(binding.sessionId()).isEqualTo("session-1");
            assertThat(binding.policyDigest()).isEqualTo(original.policyDigest());
            AuthzSignature.verifyRefreshBinding(original, binding, properties.authorityKeys(), clock.instant());
            AuthzSignature.verifyCallerProof(proof, "agent-service", "auth-service",
                    AuthzRpcOperation.REFRESH_AUTHORIZATION, binding.requestId(), expectedHash, binding.nonce(),
                    Set.of(AuthzRpcOperation.REFRESH_AUTHORIZATION), Map.of("agent-key", callerKey.getPublic()),
                    clock.instant());
            var refreshedSnapshot = snapshot(2, List.of("agent.chat.use"));
            String permissionHash = AuthzCanonicalHash.snapshotHash(refreshedSnapshot);
            var context = AuthzSignature.sign(new AuthorizationContext("42", 2, 0, permissionHash,
                    List.of("agent.chat.use"), "agent-service", binding.requestId(), binding.runId(),
                    binding.sessionId(), binding.policyDigest(), expectedHash, binding.nonce(),
                    clock.instant().getEpochSecond(), original.expiresAtEpochSecond(),
                    original.runHardDeadlineEpochSecond(), AuthzContract.ALGORITHM, "auth-key", null),
                    authorityKey.getPrivate());
            var newFreshness = freshness(2, permissionHash, clock.instant().getEpochSecond(), binding.nonce());
            return new AuthzResponse(refreshedSnapshot, context, newFreshness);
        });

        try (var scope = AgentAuthorizationScope.open(entry)) {
            assertThat(consumer.checkPlanning(entry, "real-token")).isEqualTo(AuthorizationLocalState.VALID);
            assertThat(entry.session().context().runId()).isEqualTo("run-1");
            assertThat(entry.session().context().sessionId()).isEqualTo("session-1");
            assertThat(entry.session().context().permissionRevision()).isEqualTo(2);
            entry.session().requirePermission("agent.chat.use");
            assertThatThrownBy(() -> entry.session().requirePermission("agent.workflow.read"))
                    .isInstanceOf(AuthzException.class)
                    .extracting(failure -> ((AuthzException) failure).code())
                    .isEqualTo(AuthzErrorCode.PERMISSION_DENIED);
        }
        verify(auth, times(1)).refreshAuthorization(anyString(), any(), any(), any());
    }

    @Test
    void signedStudioHttpProjectsCustomerWithoutWorkGrantAndDoesNotReturnWorkOrArtifactWithoutGrant() throws Exception {
        var principal=mock(com.bkanent.agent.security.AgentPrincipalContext.class);
        when(principal.userId()).thenReturn("42");
        var http=new org.springframework.mock.web.MockHttpServletRequest();
        http.addHeader("Authorization","Bearer real-token");
        var rpc=mock(com.bkanent.common.rpc.AuthPermissionRpcService.class);
        when(rpc.resolvePrincipal("real-token")).thenReturn(new com.bkanent.common.rpc.AuthenticatedPrincipal(42L));
        var identity=new com.bkanent.agent.studio.StudioIdentity(principal,rpc,http);
        var work=mock(com.bkanent.agent.studio.StudioWorkspaceService.class);
        var artifacts=mock(com.bkanent.agent.studio.StudioArtifactsService.class);
        var registry=mock(com.bkanent.agent.registry.AgentRegistry.class);
        var card=new com.bkanent.common.agent.AgentCard("customer-agent","客户","测试","1",List.of(),List.of("customer"),
             true,true,"http://localhost/a2a",List.of("text"),List.of("text"));
        when(registry.listDescriptors()).thenReturn(List.of(new com.bkanent.agent.registry.RegisteredAgentDescriptor("customer-agent","http://localhost",
              "/.well-known/agent.json","/a2a",com.bkanent.agent.registry.AgentRuntimeType.ALIBABA_A2A,
              com.bkanent.agent.registry.AgentDescriptorSource.STATIC_CONFIG,card,Map.of())));
        var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(new com.bkanent.agent.studio.StudioController(
             identity,work,artifacts,new com.bkanent.agent.studio.StudioCapabilityService(registry),null))
             .setControllerAdvice(new com.bkanent.agent.studio.StudioExceptionHandler()).build();
        String cap="/agent/studio/v1/capabilities";
        for(var grants:List.of(List.of("customer.read.all"),List.of("customer.entrust.expiring.read"),List.<String>of())) {
            try(var scope=AgentAuthorizationScope.open(admitEntry("GET",cap,grants))) {
                var response=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(cap))
                     .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
                var items=new com.fasterxml.jackson.databind.ObjectMapper().readTree(response.getContentAsByteArray()).get("data");
                var customer=java.util.stream.StreamSupport.stream(items.spliterator(),false).filter(x->x.get("id").asText().equals("customers")).findFirst().orElseThrow();
                assertThat(customer.get("directOperations").toString()).isEqualTo(grants.isEmpty()?"[]":
                     grants.contains("customer.read.all")?"[\"READ\"]":"[\"READ_ENTRUST\"]");
                assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
            }
        }
        String works="/agent/studio/v1/works";
        try(var scope=AgentAuthorizationScope.open(admitEntry("GET",works,List.of("customer.read.all")))) {
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(works))
                  .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isForbidden());
        }
        verifyNoInteractions(work,artifacts);
    }

    private AgentAuthorizationScope.Entry admitEntry() {
        return admitEntry("POST","/agent/probe",List.of("agent.chat.use","agent.workflow.read","agent.rag.search"));
    }

    private int studioRevision=1;

    private AgentAuthorizationScope.Entry admitEntry(String verb,String path,List<String> grants) {
        byte[] body = "GET".equals(verb)? new byte[0] : "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String nonce = nonce(verb+path+grants);
        String policyDigest = AuthzCanonicalHash.bodyHash(new byte[0]);
        var binding = new RequestBinding("gateway", "agent-service", verb, path, path,
                List.of(), "ingress-request", "run-1", "session-1", AuthzCanonicalHash.bodyHash(body),
                policyDigest, nonce, NOW, NOW + 60);
        int revision=path.equals("/agent/probe")?1:++studioRevision;
        var snapshot = snapshot(revision,grants);
        String permissionHash = AuthzCanonicalHash.snapshotHash(snapshot);
        String requestHash = AuthzCanonicalHash.resolveRequestHash("real-token", binding);
        var context = AuthzSignature.sign(new AuthorizationContext("42", revision, 0, permissionHash,
                snapshot.permissions(), "agent-service", binding.requestId(), binding.runId(), binding.sessionId(),
                binding.policyDigest(), requestHash, binding.nonce(), NOW, NOW + 300, NOW + 300,
                AuthzContract.ALGORITHM, "auth-key", null), authorityKey.getPrivate());
        var response = new AuthzResponse(snapshot, context,
                freshness(revision, permissionHash, NOW, binding.nonce()));
        return consumer.verify(response,binding,"real-token",verb,path,null,body);
    }

    private AuthorizationSnapshot snapshot(long revision, List<String> permissions) {
        return AuthzSignature.sign(new AuthorizationSnapshot("42", revision, 1, false, permissions, null,
                AuthzContract.ALGORITHM, "auth-key", null), authorityKey.getPrivate());
    }

    private AuthzFreshness freshness(long revision, String permissionHash, long checkedAt, String nonce) {
        return AuthzSignature.sign(new AuthzFreshness("42", revision, 0, AuthorizationStatus.ACTIVE,
                permissionHash, checkedAt, checkedAt + 30, nonce(nonce), AuthzContract.ALGORITHM, "auth-key", null),
                authorityKey.getPrivate());
    }

    private static String nonce(String value) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static final class MutableClock extends Clock {
        private final AtomicLong seconds;
        private MutableClock(long seconds) { this.seconds = new AtomicLong(seconds); }
        void advance(long amount) { seconds.addAndGet(amount); }
        @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
        @Override public Instant instant() { return Instant.ofEpochSecond(seconds.get()); }
    }
}
