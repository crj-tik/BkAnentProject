package com.bkanent.agent.workflow;

import com.bkanent.agent.authorization.LocalDraftBoundAuthorization;
import com.bkanent.agent.client.SupervisedWorkflowTransport;
import com.bkanent.agent.config.AgentAuthorizationProperties;
import com.bkanent.common.a2a.A2aBeaconAuthentication;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.core.env.StandardEnvironment;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static com.bkanent.agent.authorization.LocalDraftBoundAuthorization.AUTH_KEY_ID;
import static com.bkanent.agent.authorization.LocalDraftBoundAuthorization.CALLER_KEY_ID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 以网站之外的隔离 HTTPS 先取营销真实草稿，再委派房源复核和回查；不启动外发。 */
@EnabledIfSystemProperty(named = "localTradePreflightId", matches = "[A-Za-z0-9_-]{1,50}")
class SupervisedTradeSourceLocalRehearsalTest {
    private static final List<String> OPS = List.of("listing.read", "marketing.draft.write.own");

    @Test
    @Timeout(140)
    void signedPreflightReadsTwoProvidersAndRefusesStaleSource() throws Exception {
        String id = System.getProperty("localTradePreflightId");
        try (var processes = new LocalDraftProcesses()) {
            Files.createFile(processes.directory.resolve("trade-preflight-only"));
            processes.createTls();
            var generator = KeyPairGenerator.getInstance("Ed25519");
            processes.keys(generator.generateKeyPair(), generator.generateKeyPair());
            processes.provider("listing", "listing-master-service", id);
            processes.provider("marketing", "marketing-content-service", id);
            var agent = processes.runAgent(Driver.class.getName());
            boolean done = agent.waitFor(75, TimeUnit.SECONDS);
            assertThat(done && agent.exitValue() == 0)
                    .withFailMessage("交易草稿复核失败：%s%n%s%n%s", processes.log("agent"), processes.log("listing"), processes.log("marketing"))
                    .isTrue();
            assertThat(processes.log("agent")).contains("TRADE_PREFLIGHT_SIGNED_TWO_PROVIDERS_OK",
                    "TRADE_PENDING_REVIEW_SIGNED_READ_ONLY_OK", "TRADE_PENDING_IMAGE_SIGNED_READ_ONLY_OK",
                    "TRADE_CONVERSION_SIGNED_ORIGINAL_RUN_OK");
        }
    }

    public static final class Driver {
        public static void main(String[] args) throws Exception {
            var work = Path.of(args[0]);
            System.setProperty("javax.net.ssl.trustStore", work.resolve("trust.p12").toString());
            System.setProperty("javax.net.ssl.trustStorePassword", java.util.Objects.requireNonNull(System.getenv("LOCAL_DRAFT_TLS_SECRET")));
            System.setProperty("javax.net.ssl.trustStoreType", "PKCS12");
            var authPublic = Files.readString(work.resolve("authority.pub"));
            var keys = new KeyPair(ServiceIdentityCrypto.decodePublicKey(authPublic),
                    ServiceIdentityCrypto.loadPrivateKey(work.resolve("authority.pem")));
            var config = new AgentAuthorizationProperties();
            config.setEnabled(true);
            config.setKeyId(CALLER_KEY_ID);
            config.setPrivateKeyPath(work.resolve("caller.pem").toString());
            config.setPublicKey(Files.readString(work.resolve("caller.pub")));
            config.setAuthorityPublicKeys(Map.of(AUTH_KEY_ID, authPublic));
            config.validate();
            var env = new StandardEnvironment();
            env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
            var mapper = new ObjectMapper();
            var transport = new SupervisedWorkflowTransport(mapper, config, new A2aBeaconAuthentication(env),
                    LocalDraftProcesses.endpoint(work.resolve("listing")), LocalDraftProcesses.endpoint(work.resolve("marketing")));
            var stored = mapper.readTree(work.resolve("marketing/trade-draft-input.json").toFile());
            String draft = stored.path("draftId").textValue(), digest = stored.path("contentDigest").textValue();
            var actor = new LocalDraftBoundAuthorization(keys,"42","session-trade-source",OPS,Map.of("BROKER",41L));
            try (var ignored = actor.open("run-trade-current","request-current","a".repeat(64))) {
                var source = transport.checkTradeDraftSource(draft,1,digest);
                assertThat(source.at("/listingRef/sourceId").textValue()).isEqualTo("21");
                assertThat(source.path("listingVersion").textValue()).isEqualTo("listing-v5");
                assertThat(source.path("marketingUse").textValue()).isEqualTo("SHOWCASE");
            }
            var third = new LocalDraftBoundAuthorization(keys,"43","session-third",OPS,Map.of("BROKER",41L));
            try (var ignored = third.open("run-trade-other","request-other","b".repeat(64))) {
                assertThatThrownBy(() -> transport.checkTradeDraftSource(draft,1,digest))
                        .isInstanceOfSatisfying(AuthzException.class, ex -> assertThat(ex.code()).isEqualTo(AuthzErrorCode.PERMISSION_DENIED));
            }
            var reviewOps = List.of("listing.read", "marketing.draft.write.own", "marketing.draft.review.own");
            var reviewReader = new LocalDraftBoundAuthorization(keys, "42", "session-trade-review", reviewOps, Map.of("BROKER", 41L));
            var reviewTransport = new SupervisedWorkflowTransport(mapper, config, new A2aBeaconAuthentication(env),
                    "", LocalDraftProcesses.endpoint(work.resolve("marketing")));
            try (var ignored = reviewReader.open("run-trade-review", "request-review", "d".repeat(64))) {
                var readback = reviewTransport.readTradePendingReview(draft, 1, digest);
                assertThat(readback.path("state").asText()).isEqualTo("PENDING_REVIEW");
                assertThat(readback.path("reviewId")).isEqualTo(stored.path("reviewId"));
                assertThat(readback).isEqualTo(reviewTransport.readTradePendingReview(draft, 1, digest));
                // 在 Agent HTTP 边界使用测试签发的本人会话，再由实际传输验 Marketing。
                var entry = com.bkanent.agent.authorization.AgentAuthorizationScope.current();
                var binding = org.mockito.Mockito.mock(com.bkanent.agent.authorization.AgentExecutionBindingCoordinator.class);
                var ownership = org.mockito.Mockito.mock(com.bkanent.agent.service.SupervisorSessionOwnershipService.class);
                var gov = org.mockito.Mockito.mock(com.bkanent.agent.service.SupervisorGovernanceService.class);
                var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(
                        new com.bkanent.agent.controller.SupervisedTradeSourceController(reviewTransport, binding, ownership, gov, mapper)).build();
                String path = "/agent/supervisor/marketing-trade-drafts/" + draft + "/pending-review-check";
                String json = mapper.createObjectNode().put("sessionId", "session-trade-review").put("requestId", "review-check")
                        .put("revision", 1).put("contentDigest", digest).toString();
                var response = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path)
                        .contentType("application/json").content(json)
                        .requestAttr(com.bkanent.agent.authorization.AgentAuthorizationScope.VERIFIED_ATTRIBUTE, entry)
                        .requestAttr(com.bkanent.agent.authorization.AgentAuthorizationScope.RESPONSE_ATTRIBUTE, entry.response()))
                        .andReturn().getResponse();
                assertThat(response.getStatus()).isEqualTo(200);
                assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
                var data = mapper.readTree(response.getContentAsString()).path("data");
                assertThat(data.path("status").asText()).isEqualTo("PENDING_REVIEW");
                assertThat(data.path("reviewId")).isEqualTo(stored.path("reviewId"));
                assertThat(data.has("runId")).isFalse();
                org.mockito.Mockito.verify(ownership).assertOwned("session-trade-review", "42");
                String packet = stored.path("packetId").textValue();
                String preview = stored.path("previewSha256").textValue();
                String imagePath = path.replace("pending-review-check", "pending-image-review-check");
                String imageBody = ((com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree(json))
                        .put("packetId", packet).put("previewSha256", preview).toString();
                var imageResponse = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(imagePath)
                        .contentType("application/json").content(imageBody)
                        .requestAttr(com.bkanent.agent.authorization.AgentAuthorizationScope.VERIFIED_ATTRIBUTE, entry)
                        .requestAttr(com.bkanent.agent.authorization.AgentAuthorizationScope.RESPONSE_ATTRIBUTE, entry.response()))
                        .andReturn().getResponse();
                assertThat(imageResponse.getStatus()).isEqualTo(200);
                var imageData = mapper.readTree(imageResponse.getContentAsString()).path("data");
                assertThat(imageData.path("status").asText()).isEqualTo("PENDING_DEIDENTIFICATION_REVIEW");
                assertThat(imageData.path("packetId").asText()).isEqualTo(packet);
                assertThat(imageData.has("previewSha256")).isFalse();
                assertThat(imageData.has("reviewId")).isFalse();
                assertThatThrownBy(() -> reviewTransport.readTradePendingImage(draft, 1, digest, packet, "0".repeat(64)))
                        .isInstanceOfSatisfying(AuthzException.class, ex -> assertThat(ex.code()).isEqualTo(AuthzErrorCode.CONTEXT_CONFLICT));
                System.out.println("TRADE_PENDING_IMAGE_SIGNED_READ_ONLY_OK");
                assertThatThrownBy(() -> reviewTransport.readTradePendingReview(draft, 2, digest))
                        .isInstanceOfSatisfying(AuthzException.class, ex -> assertThat(ex.code()).isEqualTo(AuthzErrorCode.CONTEXT_CONFLICT));
            }
            var otherReviewer = new LocalDraftBoundAuthorization(keys, "43", "session-trade-review-other", reviewOps, Map.of("BROKER", 41L));
            try (var ignored = otherReviewer.open("run-trade-review-other", "request-review-other", "e".repeat(64))) {
                assertThatThrownBy(() -> reviewTransport.readTradePendingReview(draft, 1, digest))
                        .isInstanceOfSatisfying(AuthzException.class, ex -> assertThat(ex.code()).isEqualTo(AuthzErrorCode.PERMISSION_DENIED));
            }
            try (var ignored = actor.open("run-trade-review-revoked", "request-review-revoked", "f".repeat(64))) {
                assertThatThrownBy(() -> reviewTransport.readTradePendingReview(draft, 1, digest))
                        .isInstanceOf(AuthzException.class);
            }
            System.out.println("TRADE_PENDING_REVIEW_SIGNED_READ_ONLY_OK");
            checkOriginalRun(keys, mapper, stored, reviewTransport);
            Files.createFile(work.resolve("listing/first-reprice"));
            try (var ignored = actor.open("run-trade-stale","request-stale","c".repeat(64))) {
                assertThatThrownBy(() -> transport.checkTradeDraftSource(draft,1,digest))
                        .isInstanceOfSatisfying(AuthzException.class, ex -> assertThat(ex.code()).isEqualTo(AuthzErrorCode.CONTEXT_CONFLICT));
            }
            System.out.println("TRADE_PREFLIGHT_SIGNED_TWO_PROVIDERS_OK");
        }

        private static void checkOriginalRun(KeyPair keys, ObjectMapper mapper, com.fasterxml.jackson.databind.JsonNode stored,
                                             SupervisedWorkflowTransport transport) throws Exception {
            var db = new org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder().generateUniqueName(true)
                    .setType(org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType.H2)
                    .addScript("classpath:workflow/supervised-draft-fixture.sql").build();
            try {
                var jdbc = new org.springframework.jdbc.core.JdbcTemplate(db);
                var store = new SupervisedDraftStore(jdbc, mapper, new org.springframework.jdbc.datasource.DataSourceTransactionManager(db));
                var coordinator = new SupervisedDraftCoordinator(store, new com.bkanent.agent.orchestration.OrchestrationStore(jdbc, mapper),
                        mapper, transport, org.mockito.Mockito.mock(com.bkanent.agent.stream.SessionStreamService.class));
                String content = stored.path("originalContentId").textValue(), digest = stored.path("originalContentHash").textValue();
                String originalRun = "test-original-sale-work";
                String session = "test-original-sale-session";
                var oldDraft = mapper.createObjectNode();
                oldDraft.putObject("ref").put("contentId", content).put("revision", 1).put("contentHash", digest);
                var current = oldDraft.deepCopy();
                ((com.fasterxml.jackson.databind.node.ObjectNode) current.path("ref")).put("revision", 2).put("contentHash", "d".repeat(64));
                var history = mapper.createObjectNode().put("approvalId", "expired-test-approval");
                history.set("draft", oldDraft);
                long now = System.currentTimeMillis();
                store.register(originalRun, "42", session, now);
                var state = new SupervisedDraftStore.State("SAVED", current, null, null, null, null, null, null, null, null);
                store.insertReceipt(originalRun, "original-sale-save", "0".repeat(64), "marketing.draft.write.own");
                store.claim(store.find("42", originalRun, false), "original-sale-save", state, "token-original", now + 30_000, now);
                store.finish(originalRun, "original-sale-save", "token-original", state, history, null, now);
                var binding = org.mockito.Mockito.mock(com.bkanent.agent.authorization.AgentExecutionBindingCoordinator.class);
                var ownership = org.mockito.Mockito.mock(com.bkanent.agent.service.SupervisorSessionOwnershipService.class);
                var gov = org.mockito.Mockito.mock(com.bkanent.agent.service.SupervisorGovernanceService.class);
                var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(
                        new com.bkanent.agent.controller.SupervisedTradeConversionsController(coordinator, binding, ownership,
                                gov, transport, mapper)).build();
                var owner = new LocalDraftBoundAuthorization(keys,"42",session,OPS,Map.of("BROKER",41L));
                var other = new LocalDraftBoundAuthorization(keys,"43",session,OPS,Map.of("BROKER",41L));
                String route = "/agent/supervisor/marketing-draft-runs/" + originalRun + "/trade-conversions";
                String request = """
                        {"requestId":"read-conversions","sourceRequestId":"original-sale-save","page":1,"pageSize":1}
                        """;
                try (var ignored = owner.open("read-conversions", "read-conversions", "a".repeat(64))) {
                    var first = readConversion(mvc, route, request);
                    assertThat(first.getStatus()).isEqualTo(200);
                    var page = mapper.readTree(first.getContentAsString()).path("data");
                    assertThat(page.path("originalRunId").textValue()).isEqualTo(originalRun);
                    assertThat(page.path("originalRevision").longValue()).isEqualTo(1);
                    assertThat(page.at("/items/0/draftId")).isEqualTo(stored.path("draftId"));
                    assertThat(page.at("/items/0/tradeReviewId")).isEqualTo(stored.path("reviewId"));
                    assertThat(page.toString()).doesNotContain("approvalId", "decisionPath", "reason", digest);
                    assertThat(readConversion(mvc, route, request).getContentAsString()).isEqualTo(first.getContentAsString());
                    assertThat(readConversion(mvc, route, request.replace("original-sale-save", "not-in-this-work")).getStatus()).isEqualTo(404);
                    assertThat(readConversion(mvc, route, request.replace("\"page\":1", "\"contentHash\":\"forged\"")).getStatus()).isEqualTo(400);
                }
                try (var ignored = other.open("read-conversions-other", "read-other", "c".repeat(64))) {
                    assertThat(readConversion(mvc, route, request).getStatus()).isEqualTo(404);
                }
                org.mockito.Mockito.verify(binding, org.mockito.Mockito.times(2)).bindSupervisedDraft(
                        org.mockito.Mockito.eq("42"), org.mockito.Mockito.startsWith("trade-sale-read-"), org.mockito.Mockito.eq(session),
                        org.mockito.Mockito.eq("read-conversions"), org.mockito.Mockito.any(), org.mockito.Mockito.eq("marketing.draft.write.own"));
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_supervised_draft_command", Long.class)).isEqualTo(1L);
                assertThat(store.find("42", originalRun, false).state().draft()).isEqualTo(current);
                System.out.println("TRADE_CONVERSION_SIGNED_ORIGINAL_RUN_OK");
            } finally {
                db.shutdown();
            }
        }

        private static org.springframework.mock.web.MockHttpServletResponse readConversion(
                org.springframework.test.web.servlet.MockMvc mvc, String path, String body) throws Exception {
            var entry = com.bkanent.agent.authorization.AgentAuthorizationScope.current();
            return mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path)
                    .contentType("application/json").content(body)
                    .requestAttr(com.bkanent.agent.authorization.AgentAuthorizationScope.VERIFIED_ATTRIBUTE, entry)
                    .requestAttr(com.bkanent.agent.authorization.AgentAuthorizationScope.RESPONSE_ATTRIBUTE, entry.response()))
                    .andReturn().getResponse();
        }
    }
}
