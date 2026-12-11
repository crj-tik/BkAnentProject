package com.bkanent.agent.workflow;

import com.bkanent.agent.authorization.LocalDraftBoundAuthorization;
import com.bkanent.agent.client.SupervisedWorkflowTransport;
import com.bkanent.agent.config.AgentAuthorizationProperties;
import com.bkanent.common.a2a.A2aBeaconAuthentication;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.fasterxml.jackson.databind.JsonNode;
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
            processes.tradeAuthority();
            processes.provider("marketing", "marketing-content-service", id);
            var agent = processes.runAgent(Driver.class.getName());
            boolean done = agent.waitFor(75, TimeUnit.SECONDS);
            assertThat(done && agent.exitValue() == 0)
                    .withFailMessage("交易草稿复核失败：%s%n%s%n%s", processes.log("agent"), processes.log("listing"), processes.log("marketing"))
                    .isTrue();
            assertThat(processes.log("agent")).contains("TRADE_PREFLIGHT_SIGNED_TWO_PROVIDERS_OK",
                    "TRADE_PENDING_REVIEW_SIGNED_READ_ONLY_OK", "TRADE_PENDING_IMAGE_SIGNED_READ_ONLY_OK",
                    "TRADE_CONVERSION_SIGNED_ORIGINAL_RUN_OK", "TRADE_SHOWCASE_WRITE_FROM_ORIGINAL_RUN_OK",
                    "TRADE_ORIGINAL_RUN_TEXT_DECISION_OK", "TRADE_ORIGINAL_RUN_IMAGE_RETURN_OK",
                    "TRADE_ORIGINAL_RUN_IMAGE_CONFIRM_OK",
                    "TRADE_SUBMIT_SELECTED_CONVERSION_IMAGE_FROM_ORIGINAL_RUN_OK",
                    "TRADE_ORIGINAL_RUN_UNIFIED_PENDING_REVIEW_OK");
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
            writeShowcase(keys, mapper, work, reviewTransport);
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

        private static void writeShowcase(KeyPair keys, ObjectMapper json, Path work, SupervisedWorkflowTransport transport)
                throws Exception {
            var db = new org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder().generateUniqueName(true)
                    .setType(org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType.H2)
                    .addScript("classpath:workflow/supervised-draft-fixture.sql").build();
            try {
                var jdbc = new org.springframework.jdbc.core.JdbcTemplate(db);
                var tx = new org.springframework.jdbc.datasource.DataSourceTransactionManager(db);
                var store = new SupervisedDraftStore(jdbc, json, tx);
                var coordinator = new SupervisedDraftCoordinator(store, new com.bkanent.agent.orchestration.OrchestrationStore(jdbc, json),
                        json, transport, org.mockito.Mockito.mock(com.bkanent.agent.stream.SessionStreamService.class));
                String session = "sale-showcase-session";
                String sourceRequest = "original-approval-click";
                seedFailure(json, store, "signed-sale", session, sourceRequest, "33333333-3333-4333-8333-333333333333",
                        "c", "DRAFT_LISTING_UNAVAILABLE");
                seedFailure(json, store, "ordinary-delist", session, sourceRequest, "44444444-4444-4444-8444-444444444444",
                        "e", "DRAFT_LISTING_UNAVAILABLE");
                seedFailure(json, store, "same-house-other-copy", session, sourceRequest, "77777777-7777-4777-8777-777777777777",
                        "f", "DRAFT_LISTING_UNAVAILABLE");
                seedFailure(json, store, "source-failure", session, sourceRequest, "33333333-3333-4333-8333-333333333333",
                        "c", "DRAFT_LISTING_SOURCE_FAILED");
                var binding = org.mockito.Mockito.mock(com.bkanent.agent.authorization.AgentExecutionBindingCoordinator.class);
                var ownership = org.mockito.Mockito.mock(com.bkanent.agent.service.SupervisorSessionOwnershipService.class);
                var gov = org.mockito.Mockito.mock(com.bkanent.agent.service.SupervisorGovernanceService.class);
                var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(
                        new com.bkanent.agent.controller.SupervisedTradeConversionsController(coordinator, binding, ownership,
                                gov, transport, json)).build();
                var owner = new LocalDraftBoundAuthorization(keys, "123", session, OPS, Map.of("BROKER", 41L));
                var other = new LocalDraftBoundAuthorization(keys, "999", session, OPS, Map.of("BROKER", 41L));
                control(work, "/seed-ordinary-delist");
                String route = showcaseRoute("signed-sale");
                var explicit = json.createObjectNode().put("requestId", "choose-showcase").put("sourceRequestId", sourceRequest);
                try (var ignored = owner.open("showcase-before", "before", "a".repeat(64))) {
                    var waiting = explicit.deepCopy().put("requestId", "before-approval");
                    var noSigning = readConversion(mvc, route, waiting.toString());
                    assertThat(noSigning.getStatus()).isEqualTo(200);
                    assertThat(json.readTree(noSigning.getContentAsString()).at("/data/state").asText()).isEqualTo("NO_SHOWCASE");
                    var ordinary = readConversion(mvc, showcaseRoute("ordinary-delist"), waiting.toString());
                    assertThat(ordinary.getStatus()).isEqualTo(200);
                    var unavailable = json.readTree(ordinary.getContentAsString()).path("data");
                    assertThat(unavailable.path("state").asText()).isEqualTo("NO_SHOWCASE");
                    assertThat(unavailable.path("nextAction").asText()).isEqualTo("SELECT_REPLACEMENT_LISTING");
                    assertThat(unavailable.has("draft")).isFalse();
                    assertThat(readConversion(mvc, showcaseRoute("source-failure"), waiting.toString()).getStatus()).isEqualTo(404);
                    assertThat(readConversion(mvc, route, explicit.deepCopy().put("sourceRequestId", "not-in-this-run")
                            .toString()).getStatus()).isEqualTo(404);
                    assertThat(readConversion(mvc, route, explicit.deepCopy().put("body", "仍可购买")
                            .toString()).getStatus()).isEqualTo(400);
                }
                control(work, "/approve");
                String firstBody;
                String firstReview;
                String firstPacket;
                String firstDecision;
                String firstImageFinding;
                String firstImageConfirmation;
                com.fasterxml.jackson.databind.node.ObjectNode imageConfirmCommand;
                com.fasterxml.jackson.databind.node.ObjectNode imageReturnCommand;
                com.fasterxml.jackson.databind.node.ObjectNode returnCommand;
                com.fasterxml.jackson.databind.node.ObjectNode submit;
                com.fasterxml.jackson.databind.node.ObjectNode submitImage;
                String submitRoute = route.replace("/showcase", "/submit-review");
                String imageRoute = route.replace("/showcase", "/submit-image-review");
                String decisionRoute = route.replace("/showcase", "/decide-review");
                String imageReturnRoute = route.replace("/showcase", "/return-image-review");
                String imageConfirmRoute = route.replace("/showcase", "/confirm-image-review");
                String conversions = route.substring(0, route.length() - "/showcase".length());
                var currentQueue = json.createObjectNode().put("requestId", "read-combined-queue").put("sourceRequestId", sourceRequest)
                        .put("page", 1).put("pageSize", 20).put("includePendingReviews", true);
                try (var ignored = owner.open("showcase-after", "after", "b".repeat(64))) {
                    var saved = readConversion(mvc, route, explicit.toString());
                    assertThat(saved.getStatus()).as("save: %s", saved.getContentAsString()).isEqualTo(200);
                    firstBody = saved.getContentAsString();
                    var data = json.readTree(firstBody).path("data");
                    assertThat(data.path("state").asText()).isEqualTo("SHOWCASE_DRAFT_SAVED");
                    assertThat(data.path("nextAction").asText()).isEqualTo("SUBMIT_REVIEW");
                    assertThat(data.path("originalRunId").asText()).isEqualTo("signed-sale");
                    assertThat(data.at("/draft/draftId").asText()).startsWith("mtd-");
                    assertThat(data.at("/draft/revision").asInt()).isEqualTo(1);
                    assertThat(firstBody).doesNotContain("approvalId", "reviewId", "listingRef");
                    assertThat(readConversion(mvc, route, explicit.toString()).getContentAsString()).isEqualTo(firstBody);
                    var refresh = readConversion(mvc, route.substring(0, route.length() - "/showcase".length()),
                            json.createObjectNode().put("requestId", "read-new-showcase").put("sourceRequestId", sourceRequest)
                                    .put("page", 1).put("pageSize", 20).toString());
                    assertThat(refresh.getStatus()).isEqualTo(200);
                    var found = json.readTree(refresh.getContentAsString()).at("/data/items/0");
                    assertThat(found.path("draftId")).isEqualTo(data.at("/draft/draftId"));
                    assertThat(found.path("status").asText()).isEqualTo("DRAFT");
                    assertThat(found.has("tradeReviewId")).isFalse();
                    assertThat(readConversion(mvc, showcaseRoute("same-house-other-copy"), explicit.toString()).getStatus()).isEqualTo(409);
                    submit = ((com.fasterxml.jackson.databind.node.ObjectNode) data.path("draft")).deepCopy()
                            .put("requestId", "submit-selected-showcase").put("sourceRequestId", sourceRequest)
                            .put("confirmSubmit", true);
                    assertThat(readConversion(mvc, submitRoute, submit.deepCopy().put("confirmSubmit", false).toString())
                            .getStatus()).isEqualTo(400);
                    assertThat(readConversion(mvc, submitRoute.replace("signed-sale", "same-house-other-copy"), submit.toString())
                            .getStatus()).isEqualTo(403);
                    assertThat(readConversion(mvc, submitRoute, submit.deepCopy().put("revision", 2).toString())
                            .getStatus()).isEqualTo(409);
                    assertThat(readConversion(mvc, submitRoute, submit.deepCopy().put("contentDigest", "f".repeat(64)).toString())
                            .getStatus()).isEqualTo(409);
                    var submitted = readConversion(mvc, submitRoute, submit.toString());
                    assertThat(submitted.getStatus()).as("submit: %s", submitted.getContentAsString()).isEqualTo(200);
                    firstReview = submitted.getContentAsString();
                    var submittedView = json.readTree(firstReview).path("data");
                    assertThat(submittedView.path("state").asText()).isEqualTo("REVIEW_SUBMITTED");
                    assertThat(submittedView.path("originalRunId").asText()).isEqualTo("signed-sale");
                    assertThat(submittedView.path("reviewId").asText()).startsWith("mtr-");
                    assertThat(firstReview).doesNotContain("approvalId", "listingRef", "basisRef");
                    assertThat(readConversion(mvc, submitRoute, submit.toString()).getContentAsString()).isEqualTo(firstReview);
                    returnCommand = ((com.fasterxml.jackson.databind.node.ObjectNode) submittedView.path("draft")).deepCopy()
                            .put("requestId", "return-text-from-original").put("sourceRequestId", sourceRequest)
                            .put("reviewId", submittedView.path("reviewId").asText()).put("confirmDecision", true)
                            .put("decision", "REQUEST_CHANGES").put("reason", "请删除可定位信息");
                    assertThat(readConversion(mvc, decisionRoute, returnCommand.toString()).getStatus()).isEqualTo(403);
                    var afterSubmit = readConversion(mvc, route.substring(0, route.length() - "/showcase".length()),
                            json.createObjectNode().put("requestId", "read-submitted-showcase").put("sourceRequestId", sourceRequest)
                                    .put("page", 1).put("pageSize", 20).toString());
                    assertThat(afterSubmit.getStatus()).isEqualTo(200);
                    assertThat(json.readTree(afterSubmit.getContentAsString()).at("/data/items/0/status").asText())
                            .isEqualTo("PENDING_REVIEW");
                    assertThat(json.readTree(afterSubmit.getContentAsString()).at("/data/items/0/tradeReviewId"))
                            .isEqualTo(submittedView.path("reviewId"));
                    var extra = readConversion(mvc, route, explicit.deepCopy().put("requestId", "choose-graphic-showcase").toString());
                    assertThat(extra.getStatus()).isEqualTo(200);
                    var imageDraft = json.readTree(extra.getContentAsString()).at("/data/draft");
                    assertThat(imageDraft.path("draftId").asText()).isNotEqualTo(data.at("/draft/draftId").asText());
                    Files.writeString(work.resolve("trade-selected-test-image"), imageDraft.path("draftId").asText());
                    assertThat(readConversion(mvc, route, explicit.toString()).getStatus()).isEqualTo(200);
                    var seed = json.readTree(Files.readString(work.resolve("marketing/evidence.json")));
                    assertThat(seed.path("selectedPackets").asInt()).isZero();
                    assertThat(seed.path("selectedImage").isObject()).isTrue();
                    submitImage = ((com.fasterxml.jackson.databind.node.ObjectNode) imageDraft).deepCopy()
                            .put("requestId", "submit-selected-graphic").put("sourceRequestId", sourceRequest)
                            .put("confirmSubmit", true);
                    submitImage.set("image", seed.path("selectedImage"));
                    assertThat(readConversion(mvc, imageRoute, submitImage.deepCopy().put("confirmSubmit", false).toString())
                            .getStatus()).isEqualTo(400);
                    assertThat(readConversion(mvc, imageRoute.replace("signed-sale", "same-house-other-copy"),
                            submitImage.toString()).getStatus()).isEqualTo(403);
                    var oldImage = submitImage.deepCopy();
                    ((com.fasterxml.jackson.databind.node.ObjectNode) oldImage.path("image")).put("imageVersion", 2);
                    assertThat(readConversion(mvc, imageRoute, oldImage.toString()).getStatus()).isEqualTo(409);
                    var badPreview = submitImage.deepCopy();
                    ((com.fasterxml.jackson.databind.node.ObjectNode) badPreview.path("image")).put("previewSha256", "f".repeat(64));
                    assertThat(readConversion(mvc, imageRoute, badPreview.toString()).getStatus()).isEqualTo(409);
                    var sentImage = readConversion(mvc, imageRoute, submitImage.toString());
                    assertThat(sentImage.getStatus()).as("submit image: %s", sentImage.getContentAsString()).isEqualTo(200);
                    firstPacket = sentImage.getContentAsString();
                    var packetReceipt = json.readTree(firstPacket).path("data");
                    assertThat(packetReceipt.path("state").asText()).isEqualTo("IMAGE_REVIEW_SUBMITTED");
                    assertThat(packetReceipt.path("packetId").asText()).startsWith("mtp-");
                    assertThat(firstPacket).doesNotContain("approvalId", "reviewId", "listingRef");
                    imageReturnCommand = ((com.fasterxml.jackson.databind.node.ObjectNode) imageDraft).deepCopy()
                            .put("requestId", "return-image-from-original").put("sourceRequestId", sourceRequest)
                            .put("packetId", packetReceipt.path("packetId").asText()).put("confirmDecision", true)
                            .put("previewSha256", seed.at("/selectedImage/previewSha256").asText()).put("reason", "ADDRESS_OR_LOCATION");
                    assertThat(readConversion(mvc, imageReturnRoute, imageReturnCommand.toString()).getStatus()).isEqualTo(403);
                    assertThat(readConversion(mvc, imageRoute, submitImage.toString()).getContentAsString()).isEqualTo(firstPacket);
                    assertThat(readConversion(mvc, conversions, currentQueue.toString()).getStatus()).isEqualTo(403);
                    var oldList = readConversion(mvc, conversions,
                            currentQueue.deepCopy().put("includePendingReviews", false).toString());
                    assertThat(oldList.getStatus()).isEqualTo(200);
                    assertThat(oldList.getContentAsString()).doesNotContain("pendingReviews", packetReceipt.path("packetId").asText());
                    var reviewScope = new LocalDraftBoundAuthorization(keys, "123", session,
                            List.of("listing.read", "marketing.draft.write.own", "marketing.draft.review.own"), Map.of("BROKER", 41L));
                    try (var ignoredReview = reviewScope.open("read-selected-graphic", "read-pending-graphic", "f".repeat(64))) {
                        var imagePending = transport.readTradePendingImage(imageDraft.path("draftId").asText(), 1L,
                                imageDraft.path("contentDigest").asText(), packetReceipt.path("packetId").asText(),
                                seed.at("/selectedImage/previewSha256").asText());
                        assertThat(imagePending.path("state").asText()).isEqualTo("PENDING_DEIDENTIFICATION_REVIEW");
                        assertThat(imagePending.path("packetId")).isEqualTo(packetReceipt.path("packetId"));
                        var both = reviewQueue(mvc, json, conversions, currentQueue);
                        var savedText = matchingConversion(both, data.at("/draft/draftId").asText());
                        var savedImage = matchingConversion(both, imageDraft.path("draftId").asText());
                        assertThat(savedText.at("/pendingReviews/0/kind").asText()).isEqualTo("TEXT_REVIEW");
                        assertThat(savedText.at("/pendingReviews/0/reviewId")).isEqualTo(submittedView.path("reviewId"));
                        assertThat(savedImage.at("/pendingReviews/0/kind").asText()).isEqualTo("IMAGE_DEIDENTIFICATION_REVIEW");
                        assertThat(savedImage.at("/pendingReviews/0/packetId")).isEqualTo(packetReceipt.path("packetId"));
                        assertThat(both.toString()).doesNotContain("previewSha256", "imageHash", "reason", "basisRef", "approvalId");
                        var anotherRun = reviewQueue(mvc, json, conversions.replace("signed-sale", "same-house-other-copy"),
                                currentQueue);
                        assertThat(anotherRun.path("items").isEmpty()).isTrue();
                        for (var transition : List.of("STALE_IMAGE", "NEW_DRAFT_REVISION")) {
                            Files.writeString(work.resolve("trade-pending-read-transition"), transition);
                            reviewQueue(mvc, json, conversions, currentQueue);
                            var after = reviewQueue(mvc, json, conversions, currentQueue);
                            assertThat(matchingConversion(after, imageDraft.path("draftId").asText()).path("pendingReviews").isEmpty()).isTrue();
                            assertThat(matchingConversion(after, data.at("/draft/draftId").asText()).path("pendingReviews").size()).isEqualTo(1);
                            var refused = readConversion(mvc, imageReturnRoute, imageReturnCommand.toString());
                            assertThat(refused.getStatus()).as("%s: %s", transition, refused.getContentAsString()).isEqualTo(409);
                            String reset = "STALE_IMAGE".equals(transition) ? "RESTORE_IMAGE" : "RESTORE_DRAFT_REVISION";
                            Files.writeString(work.resolve("trade-pending-read-transition"), reset);
                            reviewQueue(mvc, json, conversions, currentQueue);
                            assertThat(matchingConversion(reviewQueue(mvc, json, conversions, currentQueue),
                                    imageDraft.path("draftId").asText()).path("pendingReviews").size()).isEqualTo(1);
                        }
                        var missingReason = returnCommand.deepCopy();
                        missingReason.remove("reason");
                        assertThat(readConversion(mvc, decisionRoute, missingReason.toString()).getStatus()).isEqualTo(400);
                        assertThat(readConversion(mvc, decisionRoute, returnCommand.deepCopy().put("reason", "　").toString())
                                .getStatus()).isEqualTo(400);
                        assertThat(readConversion(mvc, decisionRoute, returnCommand.deepCopy().put("confirmDecision", false).toString())
                                .getStatus()).isEqualTo(400);
                        assertThat(readConversion(mvc, decisionRoute.replace("signed-sale", "same-house-other-copy"),
                                returnCommand.toString()).getStatus()).isEqualTo(403);
                        assertThat(readConversion(mvc, decisionRoute,
                                returnCommand.deepCopy().put("contentDigest", "d".repeat(64)).toString()).getStatus()).isEqualTo(409);
                        assertThat(readConversion(mvc, decisionRoute, returnCommand.deepCopy()
                                .put("reviewId", "mtr-33333333-3333-4333-8333-333333333333").toString()).getStatus()).isEqualTo(409);
                        Files.writeString(work.resolve("trade-selected-test-text"), data.at("/draft/draftId").asText());
                        Files.writeString(work.resolve("trade-pending-read-transition"), "NEW_TEXT_DRAFT_REVISION");
                        reviewQueue(mvc, json, conversions, currentQueue);
                        assertThat(readConversion(mvc, decisionRoute, returnCommand.toString()).getStatus()).isEqualTo(409);
                        Files.writeString(work.resolve("trade-pending-read-transition"), "RESTORE_TEXT_DRAFT_REVISION");
                        reviewQueue(mvc, json, conversions, currentQueue);
                        var returned = readConversion(mvc, decisionRoute, returnCommand.toString());
                        assertThat(returned.getStatus()).as("decision: %s", returned.getContentAsString()).isEqualTo(200);
                        firstDecision = returned.getContentAsString();
                        var decision = json.readTree(firstDecision).path("data");
                        assertThat(decision.path("decision").asText()).isEqualTo("REQUEST_CHANGES");
                        assertThat(decision.path("decisionId").asText()).startsWith("mrc-");
                        assertThat(decision.path("reviewId")).isEqualTo(submittedView.path("reviewId"));
                        assertThat(decision.path("publishable").asBoolean()).isFalse();
                        assertThat(firstDecision).doesNotContain("reason", "listingRef", "approvalId");
                        assertThat(readConversion(mvc, decisionRoute, returnCommand.toString()).getContentAsString())
                                .isEqualTo(firstDecision);
                        assertThat(readConversion(mvc, decisionRoute,
                                returnCommand.deepCopy().put("reason", "不能覆盖原退回原因").toString()).getStatus()).isEqualTo(409);
                        var approveReturned = returnCommand.deepCopy().put("decision", "APPROVE_INTERNAL").put("requestId", "approve-closed");
                        approveReturned.remove("reason");
                        assertThat(readConversion(mvc, decisionRoute, approveReturned.toString()).getStatus()).isEqualTo(409);
                        assertThat(readConversion(mvc, imageReturnRoute.replace("signed-sale", "same-house-other-copy"),
                                imageReturnCommand.toString()).getStatus()).isEqualTo(403);
                        assertThat(readConversion(mvc, imageReturnRoute, imageReturnCommand.deepCopy().put("reason", "INVALID_REASON").toString())
                                .getStatus()).isEqualTo(400);
                        assertThat(readConversion(mvc, imageReturnRoute,
                                imageReturnCommand.deepCopy().put("confirmDecision", false).toString()).getStatus()).isEqualTo(400);
                        assertThat(readConversion(mvc, imageReturnRoute,
                                imageReturnCommand.deepCopy().put("previewSha256", "e".repeat(64)).toString()).getStatus()).isEqualTo(409);
                        assertThat(readConversion(mvc, imageReturnRoute,
                                imageReturnCommand.deepCopy().put("contentDigest", "d".repeat(64)).toString()).getStatus()).isEqualTo(409);
                        assertThat(readConversion(mvc, imageReturnRoute, imageReturnCommand.deepCopy()
                                .put("packetId", "mtp-33333333-3333-4333-8333-333333333333").toString()).getStatus()).isEqualTo(403);
                        var imageReturn = readConversion(mvc, imageReturnRoute, imageReturnCommand.toString());
                        assertThat(imageReturn.getStatus()).as("image return: %s", imageReturn.getContentAsString()).isEqualTo(200);
                        firstImageFinding = imageReturn.getContentAsString();
                        var imageFinding = json.readTree(firstImageFinding).path("data");
                        assertThat(imageFinding.path("findingId").asText()).startsWith("mtf-");
                        assertThat(imageFinding.path("packetId")).isEqualTo(packetReceipt.path("packetId"));
                        assertThat(imageFinding.path("state").asText()).isEqualTo("CHANGES_REQUESTED");
                        assertThat(imageFinding.path("reason").asText()).isEqualTo("ADDRESS_OR_LOCATION");
                        assertThat(imageFinding.path("publishable").asBoolean()).isFalse();
                        assertThat(firstImageFinding).doesNotContain("previewSha256", "imageHash", "approvalId");
                        assertThat(readConversion(mvc, imageReturnRoute, imageReturnCommand.toString()).getContentAsString())
                                .isEqualTo(firstImageFinding);
                        assertThat(readConversion(mvc, imageReturnRoute,
                                imageReturnCommand.deepCopy().put("reason", "FACE_OR_CONTACT").toString()).getStatus()).isEqualTo(409);
                        assertThat(readConversion(mvc, imageReturnRoute,
                                imageReturnCommand.deepCopy().put("requestId", "cannot-return-twice").toString()).getStatus()).isEqualTo(409);
                        var confirmReturned = imageReturnCommand.deepCopy().put("requestId", "cannot-confirm-returned")
                                .put("humanReviewedDeidentification", true);
                        confirmReturned.remove("reason");
                        assertThat(readConversion(mvc, imageConfirmRoute, confirmReturned.toString()).getStatus()).isEqualTo(409);
                        var closed = reviewQueue(mvc, json, conversions, currentQueue);
                        assertThat(matchingConversion(closed, data.at("/draft/draftId").asText()).path("status").asText())
                                .isEqualTo("REQUEST_CHANGES");
                        assertThat(matchingConversion(closed, data.at("/draft/draftId").asText()).path("pendingReviews").isEmpty()).isTrue();
                        assertThat(matchingConversion(closed, imageDraft.path("draftId").asText()).path("pendingReviews").isEmpty()).isTrue();
                        assertThat(closed.toString()).doesNotContain(packetReceipt.path("packetId").asText(), "reason", "confirmation");
                        var approvalDraftResponse = readConversion(mvc, route, explicit.deepCopy().put("requestId", "save-to-approve").toString());
                        assertThat(approvalDraftResponse.getStatus()).isEqualTo(200);
                        var approvalDraft = (com.fasterxml.jackson.databind.node.ObjectNode)
                                json.readTree(approvalDraftResponse.getContentAsString()).at("/data/draft");
                        var unsubmitted = approvalDraft.deepCopy().put("sourceRequestId", sourceRequest).put("confirmDecision", true)
                                .put("requestId", "try-before-submit").put("decision", "APPROVE_INTERNAL")
                                .put("reviewId", submittedView.path("reviewId").asText());
                        assertThat(readConversion(mvc, decisionRoute, unsubmitted.toString()).getStatus()).isEqualTo(403);
                        var approvalReview = readConversion(mvc, submitRoute, approvalDraft.deepCopy().put("sourceRequestId", sourceRequest)
                                .put("requestId", "submit-to-approve").put("confirmSubmit", true).toString());
                        assertThat(approvalReview.getStatus()).isEqualTo(200);
                        var approvalCommand = unsubmitted.deepCopy().put("requestId", "approve-own-text")
                                .put("reviewId", json.readTree(approvalReview.getContentAsString()).at("/data/reviewId").asText());
                        var approved = readConversion(mvc, decisionRoute, approvalCommand.toString());
                        assertThat(approved.getStatus()).as("approve: %s", approved.getContentAsString()).isEqualTo(200);
                        assertThat(json.readTree(approved.getContentAsString()).at("/data/decision").asText()).isEqualTo("APPROVE_INTERNAL");
                        assertThat(readConversion(mvc, decisionRoute, approvalCommand.toString()).getContentAsString())
                                .isEqualTo(approved.getContentAsString());
                        var afterApprove = matchingConversion(reviewQueue(mvc, json, conversions, currentQueue),
                                approvalDraft.path("draftId").asText());
                        assertThat(afterApprove.path("status").asText()).isEqualTo("APPROVE_INTERNAL");
                        assertThat(afterApprove.path("pendingReviews").isEmpty()).isTrue();

                        var confirmDraftResponse = readConversion(mvc, route, explicit.deepCopy().put("requestId", "save-graphic-to-confirm").toString());
                        assertThat(confirmDraftResponse.getStatus()).isEqualTo(200);
                        var confirmDraft = (com.fasterxml.jackson.databind.node.ObjectNode)
                                json.readTree(confirmDraftResponse.getContentAsString()).at("/data/draft");
                        Files.writeString(work.resolve("trade-selected-test-image"), confirmDraft.path("draftId").asText());
                        reviewQueue(mvc, json, conversions, currentQueue);
                        var confirmSeed = json.readTree(Files.readString(work.resolve("marketing/evidence.json"))).path("selectedImage");
                        var confirmSubmission = confirmDraft.deepCopy().put("requestId", "submit-graphic-to-confirm")
                                .put("sourceRequestId", sourceRequest).put("confirmSubmit", true);
                        confirmSubmission.set("image", confirmSeed);
                        var confirmPacketResponse = readConversion(mvc, imageRoute, confirmSubmission.toString());
                        assertThat(confirmPacketResponse.getStatus()).as("submit to confirm: %s", confirmPacketResponse.getContentAsString())
                                .isEqualTo(200);
                        var confirmPacket = json.readTree(confirmPacketResponse.getContentAsString()).at("/data/packetId").asText();
                        imageConfirmCommand = confirmDraft.deepCopy().put("requestId", "confirm-image-from-original")
                                .put("sourceRequestId", sourceRequest).put("confirmDecision", true).put("humanReviewedDeidentification", true)
                                .put("packetId", confirmPacket).put("previewSha256", confirmSeed.path("previewSha256").asText());
                        assertThat(matchingConversion(reviewQueue(mvc, json, conversions, currentQueue),
                                confirmDraft.path("draftId").asText()).at("/pendingReviews/0/packetId").asText()).isEqualTo(confirmPacket);
                        var noHuman = imageConfirmCommand.deepCopy();
                        noHuman.remove("humanReviewedDeidentification");
                        assertThat(readConversion(mvc, imageConfirmRoute, noHuman.toString()).getStatus()).isEqualTo(400);
                        assertThat(readConversion(mvc, imageConfirmRoute, imageConfirmCommand.deepCopy()
                                .put("humanReviewedDeidentification", false).toString()).getStatus()).isEqualTo(400);
                        assertThat(readConversion(mvc, imageConfirmRoute.replace("signed-sale", "same-house-other-copy"),
                                imageConfirmCommand.toString()).getStatus()).isEqualTo(403);
                        assertThat(readConversion(mvc, imageConfirmRoute, imageConfirmCommand.deepCopy()
                                .put("previewSha256", "c".repeat(64)).toString()).getStatus()).isEqualTo(409);
                        Files.writeString(work.resolve("trade-pending-read-transition"), "STALE_IMAGE");
                        reviewQueue(mvc, json, conversions, currentQueue);
                        assertThat(readConversion(mvc, imageConfirmRoute, imageConfirmCommand.toString()).getStatus()).isEqualTo(409);
                        Files.writeString(work.resolve("trade-pending-read-transition"), "RESTORE_IMAGE");
                        reviewQueue(mvc, json, conversions, currentQueue);
                        var confirmed = readConversion(mvc, imageConfirmRoute, imageConfirmCommand.toString());
                        assertThat(confirmed.getStatus()).as("image confirmation: %s", confirmed.getContentAsString()).isEqualTo(200);
                        firstImageConfirmation = confirmed.getContentAsString();
                        var confirmation = json.readTree(firstImageConfirmation).path("data");
                        assertThat(confirmation.path("packetId").asText()).isEqualTo(confirmPacket);
                        assertThat(confirmation.path("confirmationId").asText()).startsWith("mtv-");
                        assertThat(confirmation.path("state").asText()).isEqualTo("INTERNAL_DEIDENTIFICATION_CONFIRMED");
                        assertThat(confirmation.path("publishable").asBoolean()).isFalse();
                        assertThat(firstImageConfirmation).doesNotContain("approvalId", "publicationPlan", "previewSha256", "imageHash");
                        assertThat(readConversion(mvc, imageConfirmRoute, imageConfirmCommand.toString()).getContentAsString())
                                .isEqualTo(firstImageConfirmation);
                        assertThat(readConversion(mvc, imageConfirmRoute, imageConfirmCommand.deepCopy()
                                .put("requestId", "cannot-reconfirm").toString()).getStatus()).isEqualTo(409);
                        var returnConfirmed = imageConfirmCommand.deepCopy().put("requestId", "cannot-return-confirmed")
                                .put("reason", "ADDRESS_OR_LOCATION");
                        returnConfirmed.remove("humanReviewedDeidentification");
                        assertThat(readConversion(mvc, imageReturnRoute, returnConfirmed.toString()).getStatus()).isEqualTo(409);
                        assertThat(matchingConversion(reviewQueue(mvc, json, conversions, currentQueue),
                                confirmDraft.path("draftId").asText()).path("pendingReviews").isEmpty()).isTrue();
                    }
                    assertThat(readConversion(mvc, imageConfirmRoute, imageConfirmCommand.toString()).getStatus()).isEqualTo(403);
                    org.mockito.Mockito.verify(ownership, org.mockito.Mockito.atLeastOnce()).assertOwned(session, "123");
                }
                try (var ignored = other.open("showcase-other", "other", "c".repeat(64))) {
                    assertThat(readConversion(mvc, route, explicit.toString()).getStatus()).isEqualTo(404);
                    assertThat(readConversion(mvc, submitRoute, submit.toString()).getStatus()).isEqualTo(404);
                    assertThat(readConversion(mvc, imageRoute, submitImage.toString()).getStatus()).isEqualTo(404);
                    assertThatThrownBy(() -> transport.createSaleShowcase("signed-sale", "choose-showcase",
                            "mwd-33333333-3333-4333-8333-333333333333", 1, "c".repeat(64)))
                            .isInstanceOfSatisfying(AuthzException.class, ex -> assertThat(ex.code()).isEqualTo(AuthzErrorCode.PERMISSION_DENIED));
                }
                var foreignReviewer = new LocalDraftBoundAuthorization(keys, "999", session,
                        List.of("listing.read", "marketing.draft.write.own", "marketing.draft.review.own"), Map.of("BROKER", 41L));
                try (var ignored = foreignReviewer.open("read-foreign-queue", "foreign-queue", "e".repeat(64))) {
                    assertThat(readConversion(mvc, conversions, currentQueue.toString()).getStatus()).isEqualTo(404);
                    assertThat(readConversion(mvc, decisionRoute, returnCommand.toString()).getStatus()).isEqualTo(404);
                    assertThat(readConversion(mvc, imageReturnRoute, imageReturnCommand.toString()).getStatus()).isEqualTo(404);
                    assertThat(readConversion(mvc, imageConfirmRoute, imageConfirmCommand.toString()).getStatus()).isEqualTo(404);
                }
                var readOnly = new LocalDraftBoundAuthorization(keys, "123", session, List.of("listing.read"), Map.of("BROKER", 41L));
                try (var ignored = readOnly.open("showcase-read-only", "denied", "e".repeat(64))) {
                    assertThat(readConversion(mvc, route, explicit.toString()).getStatus()).isEqualTo(403);
                }
                control(work, "/stop");
                try (var ignored = owner.open("showcase-replay", "replay", "d".repeat(64))) {
                    assertThat(readConversion(mvc, submitRoute, submit.toString()).getContentAsString()).isEqualTo(firstReview);
                    assertThat(readConversion(mvc, imageRoute, submitImage.toString()).getContentAsString()).isEqualTo(firstPacket);
                    assertThat(readConversion(mvc, route, explicit.toString()).getContentAsString()).isEqualTo(firstBody);
                    var failure = readConversion(mvc, route, explicit.deepCopy().put("requestId", "fresh-write-source-down").toString());
                    assertThat(failure.getStatus()).isEqualTo(503);
                    assertThat(failure.getContentAsString()).doesNotContain("SHOWCASE_DRAFT_SAVED", "NO_SHOWCASE");
                }
                var replayReviewer = new LocalDraftBoundAuthorization(keys, "123", session,
                        List.of("listing.read", "marketing.draft.write.own", "marketing.draft.review.own"), Map.of("BROKER", 41L));
                try (var ignored = replayReviewer.open("replay-closed-text", "replay-closed-text", "c".repeat(64))) {
                    assertThat(readConversion(mvc, decisionRoute, returnCommand.toString()).getContentAsString()).isEqualTo(firstDecision);
                    assertThat(readConversion(mvc, imageReturnRoute, imageReturnCommand.toString()).getContentAsString()).isEqualTo(firstImageFinding);
                    assertThat(readConversion(mvc, imageConfirmRoute, imageConfirmCommand.toString()).getContentAsString())
                            .isEqualTo(firstImageConfirmation);
                }
                var evidence = json.readTree(Files.readString(work.resolve("marketing/evidence.json")));
                assertThat(evidence.path("showcaseWrites").intValue()).isEqualTo(4);
                assertThat(evidence.path("showcaseReturnReasons").toString()).isEqualTo("[\"请删除可定位信息\"]");
                assertThat(evidence.path("selectedPackets").asInt()).isEqualTo(1);
                var durableFindings = evidence.path("showcaseImageFindings");
                assertThat(durableFindings.size()).isEqualTo(1);
                assertThat(durableFindings.get(0).path("findingId")).isEqualTo(json.readTree(firstImageFinding).at("/data/findingId"));
                assertThat(durableFindings.get(0).path("reason").asText()).isEqualTo("ADDRESS_OR_LOCATION");
                var durableConfirmations = evidence.path("showcaseImageConfirmations");
                assertThat(durableConfirmations.size()).isEqualTo(1);
                assertThat(durableConfirmations.get(0).path("confirmationId"))
                        .isEqualTo(json.readTree(firstImageConfirmation).at("/data/confirmationId"));
                assertThat(durableConfirmations.get(0).path("packetId")).isNotEqualTo(json.readTree(firstImageFinding).at("/data/packetId"));
                assertThat(evidence.path("showcaseApprovals").intValue()).isEqualTo(2);
                assertThat(evidence.path("showcaseDecisions").intValue()).isEqualTo(2);
                assertThat(evidence.at("/showcases/0/body").asText()).contains("不作为在售房对外宣传")
                        .doesNotContain("这套房还在出售");
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_supervised_draft_command", Long.class)).isEqualTo(4L);
                assertThat(store.find("123", "signed-sale", false).state().failure().path("code").asText())
                        .isEqualTo("DRAFT_LISTING_UNAVAILABLE");
                System.out.println("TRADE_SHOWCASE_WRITE_FROM_ORIGINAL_RUN_OK");
                System.out.println("TRADE_SUBMIT_SELECTED_CONVERSION_FROM_ORIGINAL_RUN_OK");
                System.out.println("TRADE_SUBMIT_SELECTED_CONVERSION_IMAGE_FROM_ORIGINAL_RUN_OK");
                System.out.println("TRADE_ORIGINAL_RUN_UNIFIED_PENDING_REVIEW_OK");
                System.out.println("TRADE_ORIGINAL_RUN_TEXT_DECISION_OK");
                System.out.println("TRADE_ORIGINAL_RUN_IMAGE_RETURN_OK");
                System.out.println("TRADE_ORIGINAL_RUN_IMAGE_CONFIRM_OK");
            } finally {
                db.shutdown();
            }
        }

        private static void seedFailure(ObjectMapper mapper, SupervisedDraftStore store, String run, String session,
                                        String sourceRequest, String uuid, String digest, String reason) {
            var draft = mapper.createObjectNode();
            draft.putObject("ref").put("contentId", "mwd-" + uuid).put("revision", 1).put("contentHash", digest.repeat(64));
            var failed = mapper.createObjectNode().put("status", "FAILED");
            failed.set("draft", draft);
            failed.putObject("failure").put("code", reason);
            var state = new SupervisedDraftStore.State("FAILED", draft, failed.path("failure"), null, null, null, null, null, null, null);
            long now = System.currentTimeMillis();
            store.register(run, "123", session, now);
            store.insertReceipt(run, sourceRequest, "0".repeat(64), "marketing.draft.review.own");
            store.claim(store.find("123", run, false), sourceRequest, state, "seed-review", now + 30_000, now);
            store.finish(run, sourceRequest, "seed-review", state, failed, null, now);
        }

        private static JsonNode reviewQueue(org.springframework.test.web.servlet.MockMvc mvc, ObjectMapper json,
                                          String route, JsonNode input) throws Exception {
            var response = readConversion(mvc, route, input.toString());
            assertThat(response.getStatus()).as("unified pending read: %s", response.getContentAsString()).isEqualTo(200);
            return json.readTree(response.getContentAsString()).path("data");
        }

        private static JsonNode matchingConversion(JsonNode page, String id) {
            for (JsonNode item : page.path("items")) {
                if (id.equals(item.path("draftId").asText())) return item;
            }
            throw new AssertionError("Expected original work conversion missing");
        }

        private static String showcaseRoute(String run) {
            return "/agent/supervisor/marketing-draft-runs/" + run + "/trade-conversions/showcase";
        }

        private static void control(Path directory, String path) throws Exception {
            int port = Integer.parseInt(Files.readString(directory.resolve("trade-rpc-port")));
            var request = java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Trade-Rehearsal", Files.readString(directory.resolve("trade-rpc-fence")))
                    .timeout(java.time.Duration.ofSeconds(8))
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString("{}")).build();
            var response = java.net.http.HttpClient.newHttpClient().send(request, java.net.http.HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).as("fixture %s: %s", path, response.body()).isEqualTo(200);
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
