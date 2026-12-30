package com.bkanent.agent.controller;

import com.bkanent.agent.authorization.AgentAuthorizationConsumer;
import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.agent.authorization.AgentExecutionBindingCoordinator;
import com.bkanent.agent.config.AgentAuthorizationProperties;
import com.bkanent.agent.config.AgentRagConsumerProperties;
import com.bkanent.agent.memory.MemoryStoreClient;
import com.bkanent.agent.orchestration.OrchestrationStore;
import com.bkanent.agent.security.AgentPrincipalContext;
import com.bkanent.agent.security.AgentRagCredentialFilter;
import com.bkanent.agent.security.AgentRagCredentialLeaseStore;
import com.bkanent.agent.service.SupervisorSessionOwnershipService;
import com.bkanent.agent.stream.InMemorySessionEventBus;
import com.bkanent.agent.stream.InMemorySessionStreamService;
import com.bkanent.agent.stream.LocalSessionEventBus;
import com.bkanent.agent.stream.SessionEventAuditService;
import com.bkanent.agent.workflow.SupervisedDraftCoordinator;
import com.bkanent.common.agent.SessionMemoryResponse;
import com.bkanent.common.agent.SessionStreamEvent;
import com.bkanent.common.agent.SessionStreamVisibility;
import com.bkanent.common.authz.*;
import com.bkanent.common.rpc.AuthPermissionRpcService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class SupervisedDraftHttpBoundaryTest {
    private static final String RUN = "/agent" + SupervisedDraftController.RUNS + "/run-1";
    private static final String COMMAND = RUN + "/commands";
    private static final String APPROVALS = "/agent" + SupervisedDraftController.APPROVALS;
    private static final String SSE = "/agent/supervisor/stream";
    private static final String WRITE = "marketing.draft.write.own";
    private static final String REVIEW = "marketing.draft.review.own";
    private static final String TOKEN = "signed-request-test-token";
    private static final long NOW = 1_700_000_000;
    private static final String SAVE = """
            {"type":"SAVE","sessionId":"session-1","requestId":"save-1",
             "listingRef":{"sourceSystem":"legacy-local","sourceId":"21"},"title":"Draft","body":"Draft body"}
            """;
    private static final String SUBMIT = """
            {"type":"SUBMIT","sessionId":"session-1","requestId":"submit-1",
             "draft":{"contentId":"draft-21","revision":1,"contentHash":"%s"},"selectedAssets":[]}
            """.formatted("0".repeat(64));
    private static final String REFRESH = """
            {"type":"REFRESH_IMAGES","sessionId":"session-1","requestId":"refresh-1",
             "draft":{"contentId":"draft-21","revision":1,"contentHash":"%s"}}
            """.formatted("0".repeat(64));
    private static final String DECIDE = """
            {"type":"DECIDE","sessionId":"session-1","requestId":"decide-1","approvalId":"approval-1",
             "subject":{"resourceType":"draft","resourceId":"draft-21","revision":"1"},
             "decision":"APPROVE","answers":{}}
            """;
    private static final String RECOVER = """
            {"type":"RECOVER","sessionId":"session-1","requestId":"decide-1"}
            """;

    @Test
    void reservedConversationRequestCannotReachOriginalWriteWhenV3IsDisabled() throws Exception {
        var f=new Fixture();
        String reserved=SAVE.replace("save-1","v3-marketing-"+"a".repeat(64));
        f.command(reserved,"42",List.of("listing.read",WRITE)).andExpect(status().isForbidden());
        verify(f.drafts,never()).command(anyString(),anyString(),anyString(),anyString(),any(JsonNode.class));
        verifyNoInteractions(f.auth,f.memory);
    }

    @Test
    void actualSaveWithWriteButWithoutListingReadNeverAdmitsTheCommand() throws Exception {
        var f=new Fixture();
        f.command(SAVE,"42",List.of(WRITE)).andExpect(status().isForbidden());
        verifyNoInteractions(f.auth, f.memory, f.drafts);
    }

    @Test
    void tradePreflightUsesSignedOwnSessionAndOnlyReturnsStatusForAnExactDraft() throws Exception {
        var f = new Fixture();
        f.ownsSession();
        String draft = "mtd-11111111-1111-4111-8111-111111111111", digest = "a".repeat(64);
        String route = "/agent/supervisor/marketing-trade-drafts/" + draft + "/source-check";
        String body = """
                {"sessionId":"session-1","requestId":"trade-source-1","revision":2,"contentDigest":"%s"}
                """.formatted(digest);
        when(f.tradeTransport.checkTradeDraftSource(draft,2,digest)).thenAnswer(c -> {
            var bound=AgentAuthorizationScope.current();
            assertThat(bound.requireActor(null)).isEqualTo("42");
            assertThat(bound.session().context().allowedOperations()).containsExactly("listing.read",WRITE);
            assertThat(bound.session().context().sessionId()).isEqualTo("session-1");
            assertThat(bound.session().context().runId()).startsWith("trade-source-");
            return f.json.createObjectNode().put("basisRef","cannot-leak").put("listingRef","private");
        });
        f.signed(post(route).contentType(MediaType.APPLICATION_JSON).content(body),"POST",route,body,"42",List.of("listing.read",WRITE))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"))
                .andExpect(jsonPath("$.data.draftId").value(draft)).andExpect(jsonPath("$.data.revision").value(2))
                .andExpect(jsonPath("$.data.status").value("SOURCE_VERIFIED")).andExpect(jsonPath("$.data.basisRef").doesNotExist());
        f.signed(post(route).contentType(MediaType.APPLICATION_JSON).content(body),"POST",route,body,"43",List.of("listing.read",WRITE))
                .andExpect(status().isNotFound());
        f.signed(post(route).contentType(MediaType.APPLICATION_JSON).content(body),"POST",route,body,"42",List.of("listing.read",REVIEW))
                .andExpect(status().isForbidden());
        String injected=body.strip().replaceFirst("}$",",\"source\":{}}");
        f.signed(post(route).contentType(MediaType.APPLICATION_JSON).content(injected),"POST",route,injected,"42",List.of("listing.read",WRITE))
                .andExpect(status().isBadRequest());
        verify(f.tradeTransport,times(1)).checkTradeDraftSource(draft,2,digest);
        verifyNoInteractions(f.drafts);
    }

    @Test
    void signedGeneratedSaveResolvesOnlyOwnedArtifactTextAndBindsExactSource() throws Exception {
        var f = new Fixture(true);
        f.ownsSession();
        String body = """
                {"type":"SAVE","sessionId":"session-1","requestId":"save-1",
                 "listingRef":{"sourceSystem":"legacy-local","sourceId":"21"},"title":"Draft",
                 "generatedDraft":{"taskId":"generated-task","artifactId":"generated-id","version":1}}
                """;
        when(f.queries.savedMarketingCopy("42", "session-1", "generated-task", "generated-id", 1))
                .thenReturn(Optional.of("生成正文"));
        when(f.drafts.command(eq("42"), eq("run-1"), eq("session-1"), eq("save-1"), any(JsonNode.class)))
                .thenAnswer(c -> {
                    var input = (JsonNode) c.getArgument(4);
                    var entry = AgentAuthorizationScope.current();
                    assertThat(entry.session().context().allowedOperations()).containsExactlyInAnyOrder(
                            "listing.read", WRITE, "agent.workflow.read", "agent.workflow.artifact.read");
                    assertThat(entry.executionBinding().executionHash()).isEqualTo(f.execution.supervisedDraftExecutionHash(
                            "42", "run-1", "session-1", "save-1", input));
                    assertThat(input.path("body").textValue()).isEqualTo("生成正文");
                    assertThat(input.at("/generatedDraft/artifactId").textValue()).isEqualTo("generated-id");
                    assertThat(input.at("/bodyProvenance/kind").textValue()).isEqualTo("AGENT_GENERATED");
                    assertThat(input.at("/bodyProvenance/generationVersion").asInt()).isEqualTo(1);
                    assertThat(input.at("/bodyProvenance/bodySha256").textValue())
                            .isEqualTo(com.bkanent.common.authz.AuthzCanonicalHash.bodyHash(
                                    "生成正文".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                    assertThat(input.at("/bodyProvenance/sourceSha256").textValue()).matches("[a-f0-9]{64}");
                    assertThat(input.at("/listingRef/sourceId").textValue()).isEqualTo("21");
                    return f.json.createObjectNode().put("status", "SAVED");
                });
        f.command(body, "42", List.of("listing.read", "agent.workflow.read", "agent.workflow.artifact.read", WRITE)).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("SAVED"));
        f.command(body, "43", List.of("listing.read", "agent.workflow.read", "agent.workflow.artifact.read", WRITE)).andExpect(status().isNotFound());
        f.command(body, "42", List.of("listing.read", "agent.workflow.read", "agent.workflow.artifact.read", REVIEW)).andExpect(status().isForbidden());
        f.command(body.replace("generated-id", "another-id"), "42", List.of("listing.read", "agent.workflow.read", "agent.workflow.artifact.read", WRITE))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("DRAFT_GENERATED_SOURCE_NOT_FOUND"));
        f.command(body.replace("\"title\":\"Draft\"", "\"title\":\"Draft\",\"body\":\"假正文\""), "42", List.of("listing.read", "agent.workflow.read", "agent.workflow.artifact.read", WRITE))
                .andExpect(status().isBadRequest());
        var forged=(com.fasterxml.jackson.databind.node.ObjectNode)f.json.readTree(body);
        forged.putObject("bodyProvenance").put("kind","AGENT_GENERATED");
        f.command(forged.toString(),"42",List.of("listing.read", "agent.workflow.read", "agent.workflow.artifact.read", WRITE)).andExpect(status().isBadRequest());
        verify(f.drafts, times(1)).command(anyString(), anyString(), anyString(), anyString(), any());
        verify(f.queries, never()).savedMarketingCopy(eq("43"), anyString(), anyString(), anyString(), anyInt());
    }

    @Test
    void commandsUseSignedActorAndBindNarrowRunSessionAndCommandBeforeUse() throws Exception {
        var f = new Fixture();
        when(f.drafts.existingSession("42", "run-1")).thenReturn(null, "session-1");
        when(f.drafts.recoveryOperation("42", "run-1", "session-1", "decide-1")).thenReturn(REVIEW);
        when(f.drafts.command(eq("42"), eq("run-1"), eq("session-1"), anyString(), any(JsonNode.class)))
                .thenAnswer(invocation -> {
                    var entry = AgentAuthorizationScope.current();
                    var binding = entry.executionBinding();
                    var context = entry.session().context();
                    assertThat(context.runId()).isEqualTo("run-1");
                    assertThat(context.sessionId()).isEqualTo("session-1");
                    String requestId = invocation.getArgument(3);
                    JsonNode command = invocation.getArgument(4);
                    assertThat(command.has("sessionId")).isFalse();
                    assertThat(command.has("requestId")).isFalse();
                    assertThat(binding.executionHash()).isEqualTo(f.execution.supervisedDraftExecutionHash(
                            "42", "run-1", "session-1", requestId, command));
                    String type = command.path("type").asText();
                    assertThat(context.allowedOperations()).containsExactly("listing.read",
                            "SAVE".equals(type) || "SUBMIT".equals(type) ? WRITE : REVIEW);
                    if ("RECOVER".equals(type)) assertThat(requestId).isEqualTo("decide-1");
                    return f.json.createObjectNode().put("runId", "run-1").put("sessionId", "session-1")
                            .put("status", "SAVED").put("privateCheckpoint", "must not leak");
                });
        for (var body : List.of(SAVE, SUBMIT, DECIDE, RECOVER)) {
            f.command(body, "42", List.of("listing.read", WRITE, REVIEW, "auth.users.manage"))
                    .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.data.runId").value("run-1"))
                    .andExpect(jsonPath("$.data.privateCheckpoint").doesNotExist());
        }
        verify(f.auth, times(4)).bindExecution(any(), any(), any());
        verify(f.memory).upsertSessionMemory(any());
        assertThat(AgentAuthorizationScope.current()).isNull();
    }

    @Test
    void refreshRequiresOnlyWriteAndBindsTheExactDraftOnAnExistingOwnedRun() throws Exception {
        var f = new Fixture();
        f.ownsSession();
        when(f.drafts.existingSession("42", "run-1")).thenReturn("session-1");
        var expected = f.json.createObjectNode().put("type", "REFRESH_IMAGES");
        expected.set("draft", f.json.readTree(REFRESH).path("draft"));
        when(f.drafts.command("42", "run-1", "session-1", "refresh-1", expected)).thenAnswer(invocation -> {
            var entry = AgentAuthorizationScope.current();
            assertThat(entry.session().context().allowedOperations()).containsExactly(WRITE);
            assertThat(entry.executionBinding().executionHash()).isEqualTo(f.execution.supervisedDraftExecutionHash(
                    "42", "run-1", "session-1", "refresh-1", expected));
            return f.json.createObjectNode().put("status", "SAVED").put("privateCheckpoint", "private");
        });
        f.command(REFRESH, "42", List.of(REVIEW)).andExpect(status().isForbidden());
        f.command(REFRESH, "99", List.of(WRITE)).andExpect(status().isNotFound());
        f.command(REFRESH.replace("\"draft\":", "\"scope\":{},\"draft\":"), "42", List.of(WRITE))
                .andExpect(status().isBadRequest());
        f.command(REFRESH.replace("\"revision\":1", "\"revision\":9223372036854775808"), "42", List.of(WRITE))
                .andExpect(status().isBadRequest());
        f.command(REFRESH, "42", List.of(WRITE)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.status").value("SAVED"))
                .andExpect(jsonPath("$.data.privateCheckpoint").doesNotExist());
        verify(f.auth).bindExecution(any(), any(), any());
        verify(f.drafts).command("42", "run-1", "session-1", "refresh-1", expected);
    }

    @Test
    void imageCommandsBindTheExactReplacementOrPublicationTarget() throws Exception {
        var f = new Fixture();
        f.ownsSession();
        when(f.drafts.existingSession("42", "run-1")).thenReturn("session-1");
        var replacement = f.json.createObjectNode().put("type", "REPLACE_IMAGES")
                .put("sessionId", "session-1").put("requestId", "replace-1");
        replacement.set("draft", f.json.readTree(REFRESH).path("draft"));
        replacement.putArray("replacementAssets").addObject().put("assetId", "6b648e15-ceb1-4d00-a375-14454bcfcc1b")
                .put("version", 1).put("contentHash", "e".repeat(64));
        var licensed = f.json.createObjectNode().put("type", "SUBMIT_WITH_LICENSED_IMAGES")
                .put("sessionId", "session-1").put("requestId", "submit-licensed-1");
        licensed.set("draft", replacement.path("draft"));
        licensed.set("selectedAssets", replacement.path("replacementAssets"));
        licensed.putObject("publicationTarget").put("accountId", "21").put("bindingVersion", 3);

        when(f.drafts.command(eq("42"), eq("run-1"), eq("session-1"), anyString(), any(JsonNode.class)))
                .thenAnswer(invocation -> {
                    var entry = AgentAuthorizationScope.current();
                    JsonNode input = invocation.getArgument(4);
                    boolean replacing = "REPLACE_IMAGES".equals(input.path("type").asText());
                    var expected = (replacing ? replacement : licensed).deepCopy();
                    expected.remove(List.of("sessionId", "requestId"));
                    assertThat(input).isEqualTo(expected);
                    assertThat(entry.session().context().allowedOperations())
                            .containsExactlyElementsOf(replacing ? List.of(WRITE) : List.of("listing.read", WRITE));
                    assertThat(entry.executionBinding().executionHash()).isEqualTo(f.execution.supervisedDraftExecutionHash(
                            "42", "run-1", "session-1", invocation.getArgument(3), input));
                    return f.json.createObjectNode().put("status", "SAVED");
                });
        var empty = replacement.deepCopy();
        empty.putArray("replacementAssets");
        f.command(empty.toString(), "42", List.of(WRITE)).andExpect(status().isBadRequest());
        var overlong = licensed.deepCopy();
        overlong.withObjectProperty("publicationTarget").put("accountId", "9223372036854775808");
        f.command(overlong.toString(), "42", List.of(WRITE, "listing.read")).andExpect(status().isBadRequest());
        var extra = licensed.deepCopy();
        extra.withObjectProperty("publicationTarget").put("purpose", "client-supplied");
        f.command(extra.toString(), "42", List.of(WRITE, "listing.read")).andExpect(status().isBadRequest());
        f.command(replacement.toString(), "42", List.of(WRITE)).andExpect(status().isOk());
        f.command(licensed.toString(), "42", List.of(WRITE, "listing.read")).andExpect(status().isOk());
        verify(f.auth, times(2)).bindExecution(any(), any(), any());
    }

    @Test
    void rejectsMissingScopeWrongPermissionForeignRunSessionAndBadShapesBeforeBinding() throws Exception {
        var f = new Fixture();
        f.mvc.perform(post(COMMAND).contentType(MediaType.APPLICATION_JSON).content(SAVE)
                        .header("X-Authenticated-User-Id", "42"))
                .andExpect(status().isUnauthorized());
        f.signed(post(COMMAND).contentType(MediaType.APPLICATION_JSON).content(SAVE.replace("Draft body", "tampered")),
                "POST", COMMAND, SAVE, "42", List.of("listing.read", WRITE)).andExpect(status().isConflict());
        f.command(SAVE, "42", List.of("listing.read", REVIEW)).andExpect(status().isForbidden());
        f.command(DECIDE, "42", List.of("listing.read", WRITE)).andExpect(status().isForbidden());
        f.command(SUBMIT, "99", List.of("listing.read", WRITE)).andExpect(status().isNotFound());
        when(f.drafts.existingSession("42", "run-1")).thenReturn("session-1");
        f.command(DECIDE.replace("session-1", "session-other"), "42", List.of("listing.read", REVIEW))
                .andExpect(status().isConflict());
        for (String bad : List.of(
                SAVE.replace("\"type\":\"SAVE\"", "\"type\":\"PUBLISH\""),
                SAVE.replace("\"type\":\"SAVE\"", "\"type\":\"SAVE\",\"actionId\":\"publish\""),
                SAVE.replace("\"type\":\"SAVE\"", "\"type\":\"RECOVER\",\"type\":\"SAVE\""),
                SAVE.replace("\"sourceId\":\"21\"", "\"sourceId\":21"),
                SAVE.replace("\"sourceId\":\"21\"", "\"sourceId\":\"21\",\"owner\":\"99\""),
                SAVE.replace("Draft body", "x".repeat(10_001)),
                SAVE + "{}",
                SUBMIT.replace("[]", "[\"asset-1\"]"),
                DECIDE.replace("\"answers\":{}", "\"answers\":{\"listingRef\":\"x\"}"))) {
            f.command(bad, "42", List.of("listing.read", WRITE, REVIEW)).andExpect(status().isBadRequest());
        }
        verifyNoInteractions(f.auth, f.memory);
        verify(f.drafts, never()).command(anyString(), anyString(), anyString(), anyString(), any());
    }

    @Test
    void textRestartRequiresExplicitTrueAndExactDraftReferenceOverSignedHttp() throws Exception {
        var f = new Fixture();
        var input = (com.fasterxml.jackson.databind.node.ObjectNode) f.json.readTree(SAVE);
        input.put("clearImages", true);
        f.command(input.toString(), "42", List.of("listing.read", WRITE)).andExpect(status().isBadRequest());
        input.set("expectedDraft", f.json.readTree(SUBMIT).path("draft"));
        input.put("clearImages", false);
        f.command(input.toString(), "42", List.of("listing.read", WRITE)).andExpect(status().isBadRequest());
        input.put("clearImages", "true");
        f.command(input.toString(), "42", List.of("listing.read", WRITE)).andExpect(status().isBadRequest());
        input.put("clearImages", true);
        f.command(input.toString(), "42", List.of("listing.read", WRITE)).andExpect(status().isNotFound());
        f.ownsSession();
        when(f.drafts.existingSession("42", "run-1")).thenReturn("session-1");
        when(f.drafts.command(eq("42"), eq("run-1"), eq("session-1"), eq("save-1"), any()))
                .thenAnswer(invocation -> {
                    JsonNode mapped = invocation.getArgument(4);
                    assertThat(mapped.path("clearImages").booleanValue()).isTrue();
                    assertThat(mapped.path("expectedDraft")).isEqualTo(input.path("expectedDraft"));
                    assertThat(AgentAuthorizationScope.current().executionBinding().executionHash())
                            .isEqualTo(f.execution.supervisedDraftExecutionHash("42", "run-1", "session-1", "save-1", mapped));
                    return f.json.createObjectNode().put("status", "SAVED");
                });
        f.command(input.toString(), "42", List.of("listing.read", WRITE)).andExpect(status().isOk());
    }

    @Test
    void reviewerAloneCanRecoverAReviewButNotAWriteAndWrongBoundRunCannotExecute() throws Exception {
        var f = new Fixture();
        when(f.drafts.existingSession("42", "run-1")).thenReturn("session-1");
        when(f.drafts.recoveryOperation("42", "run-1", "session-1", "submit-1")).thenReturn(WRITE);
        when(f.drafts.recoveryOperation("42", "run-1", "session-1", "decide-1")).thenReturn(REVIEW);
        f.command(RECOVER.replace("decide-1", "submit-1"), "42", List.of("listing.read", REVIEW)).andExpect(status().isForbidden());
        f.command(RECOVER.replace("decide-1", "unknown-1"), "42", List.of("listing.read", REVIEW))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DRAFT_NOT_IN_FLIGHT"));
        verifyNoInteractions(f.auth, f.memory);
        f.wrongBoundRun = true;
        f.command(RECOVER, "42", List.of("listing.read", REVIEW)).andExpect(status().isConflict());
        verify(f.auth).bindExecution(any(), any(), any());
        verifyNoInteractions(f.memory);
        verify(f.drafts, never()).command(anyString(), anyString(), anyString(), anyString(), any());
    }

    @Test
    void deniedSessionOwnershipStopsTheDurableCommand() throws Exception {
        var f = new Fixture();
        when(f.drafts.existingSession("42", "run-1")).thenReturn("session-1");
        f.session.set(new SessionMemoryResponse("session-1", "99", Map.of(), null, null, 1));
        f.command(SUBMIT, "42", List.of("listing.read", WRITE)).andExpect(status().isNotFound());
        verify(f.auth).bindExecution(any(), any(), any());
        verify(f.memory, never()).upsertSessionMemory(any());
        verify(f.drafts, never()).command(anyString(), anyString(), anyString(), anyString(), any());
    }

    @Test
    void studioReturnsOwnerScopedSummaryAndDetailAndDoesNotBindQueries() throws Exception {
        var f = new Fixture();
        JsonNode approval = f.json.readTree("""
                {"approvalId":"approval-1","runId":"run-1","sessionId":"session-1","humanAction":"marketing.review-draft",
                 "expiresAt":"2030-01-01T00:00:00Z","subject":{"resourceId":"draft-21"},"view":{"draft":{"title":"Text"}},
                 "allowedDecisions":["APPROVE"],"transportContext":"do not disclose"}
                """);
        when(f.drafts.pending("42", 1, 20)).thenReturn(List.of(approval));
        when(f.drafts.approval("42", "approval-1")).thenReturn(approval);
        when(f.drafts.get("42", "run-1")).thenReturn(f.json.createObjectNode().put("runId", "run-1")
                .put("recoveryRequestId", "resume-1").put("internalMessageId", "private-message"));
        f.read(APPROVALS, "42", List.of(REVIEW)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].approvalId").value("approval-1"))
                .andExpect(jsonPath("$.data.items[0].view").doesNotExist());
        f.read(APPROVALS + "/approval-1", "42", List.of(REVIEW)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.view.draft.title").value("Text"))
                .andExpect(jsonPath("$.data.transportContext").doesNotExist());
        f.read(APPROVALS + "/approval-1", "42", List.of(WRITE)).andExpect(status().isForbidden());
        f.read(APPROVALS + "/approval-1", "99", List.of(REVIEW)).andExpect(status().isNotFound());
        f.read(APPROVALS + "?pageSize=51", "42", List.of(REVIEW)).andExpect(status().isBadRequest());
        f.read(RUN, "42", List.of(REVIEW)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.recoveryRequestId").value("resume-1"))
                .andExpect(jsonPath("$.data.internalMessageId").doesNotExist());
        f.read(RUN, "99", List.of(WRITE)).andExpect(status().isNotFound());
        verifyNoInteractions(f.auth, f.memory);
    }

    @Test
    void reviewRevokedDuringAdmissionStopsBeforeBindingAndLeavesOriginalRunReadable() throws Exception {
        var f = new Fixture();
        f.ownsSession();
        when(f.drafts.get("42", "run-1")).thenReturn(f.json.createObjectNode()
                .put("runId", "run-1").put("status", "WAITING_HUMAN").put("approvalId", "approval-1"));
        when(f.drafts.existingSession("42", "run-1")).thenAnswer(call -> {
            var original = AgentAuthorizationScope.current().session().context();
            // 当前请求已验签；在执行签发前收到更新通知，旧审核授权不能继续使用。
            f.monitor.onNotification(new AuthorizationVersionMonitor.VersionNotification(
                    original.actorId(), original.permissionRevision() + 1, original.credentialEpoch()));
            return "session-1";
        });
        f.command(DECIDE, "42", List.of("listing.read", REVIEW)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONTEXT_CONFLICT"));
        f.read(RUN, "42", List.of("listing.read", WRITE)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("WAITING_HUMAN"));
        f.command(DECIDE, "42", List.of("listing.read", WRITE)).andExpect(status().isForbidden());
        verify(f.drafts, never()).command(anyString(), anyString(), anyString(), anyString(), any());
        verifyNoInteractions(f.auth, f.audit);
        assertThat(f.monitor.registry().sessionCount()).isZero();
    }

    @Test
    void recoveryInventoryNeedsListingAndDraftScopeAndNeverIncludesExecutionData() throws Exception {
        var f = new Fixture();
        String route = "/agent/studio/v1/marketing-draft-recovery";
        var row = f.json.createObjectNode().put("runId", "run-1").put("updatedAt", "2026-12-03T09:00:00Z")
                .put("status", "SAVED").put("recoveryRequestId", "hidden").put("sessionId", "hidden-session");
        when(f.drafts.recoverable("42", 1, 1)).thenReturn(List.of(row, f.json.createObjectNode().put("runId", "run-2")));
        f.read(route + "?pageSize=1", "42", List.of()).andExpect(status().isForbidden());
        f.read(route + "?pageSize=51", "42", List.of(WRITE, "listing.read")).andExpect(status().isBadRequest());
        f.read(route + "?pageSize=1", "42", List.of(WRITE, "listing.read")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.hasMore").value(true))
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].status").value("RECOVERY_REQUIRED"))
                .andExpect(jsonPath("$.data.items[0].runId").value("run-1"))
                .andExpect(jsonPath("$.data.items[0].recoveryRequestId").doesNotExist())
                .andExpect(jsonPath("$.data.items[0].sessionId").doesNotExist());
        verify(f.drafts).recoverable("42", 1, 1);
        verifyNoMoreInteractions(f.drafts);
        verifyNoInteractions(f.auth, f.memory);
    }

    @Test
    void recentRunsPageChecksExactPermissionAndNeverProjectsExecutionDetails() throws Exception {
        var f = new Fixture();
        String route = "/agent" + SupervisedDraftController.RUNS;
        JsonNode first = f.json.readTree("""
                {"runId":"run-1","status":"SAVED","title":"Saved draft","revision":2,"updatedAt":"2026-12-03T09:00:00Z",
                 "body":"private","sessionId":"private-session","approvalId":"private-approval","recoveryRequestId":"private-recovery"}
                """);
        when(f.drafts.recent("42", 1, 1)).thenReturn(List.of(first, f.json.createObjectNode().put("runId", "run-2")));
        when(f.drafts.recent("99", 1, 20)).thenReturn(List.of());
        f.read(route + "?pageSize=1", "42", List.of(WRITE)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.hasMore").value(true))
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].title").value("Saved draft"))
                .andExpect(jsonPath("$.data.items[0].body").doesNotExist())
                .andExpect(jsonPath("$.data.items[0].sessionId").doesNotExist())
                .andExpect(jsonPath("$.data.items[0].approvalId").doesNotExist())
                .andExpect(jsonPath("$.data.items[0].recoveryRequestId").doesNotExist());
        f.read(route, "99", List.of(REVIEW)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(0))
                .andExpect(jsonPath("$.data.hasMore").value(false));
        f.read(route, "42", List.of()).andExpect(status().isForbidden());
        f.read(route + "?pageSize=51", "42", List.of(WRITE)).andExpect(status().isBadRequest());
        verify(f.drafts, times(1)).recent("42", 1, 1);
        verify(f.drafts, times(1)).recent("99", 1, 20);
        verifyNoMoreInteractions(f.drafts);
        verifyNoInteractions(f.auth, f.memory);
    }

    @Test
    void ownerOnlySseProtectsLiveAndReplayEvenWithKnownRunAndEventIds() throws Exception {
        var f = new Fixture();
        f.ownsSession();
        var replayed = waiting("run-1", "event-2", 2L, "approval-1");
        var otherRun = waiting("other-run", "event-3", 3L, "other-approval");
        when(f.audit.sequenceForEventId("session-1", "event-1")).thenReturn(1L);
        when(f.audit.replay(eq("session-1"), eq("run-1"), isNull(), eq(1L), anyInt()))
                .thenReturn(List.of(replayed, otherRun));
        String path = SSE + "?sessionId=session-1&taskId=run-1";
        for (var accepted : List.of(new MediaType[]{MediaType.TEXT_EVENT_STREAM},
                new MediaType[]{MediaType.TEXT_EVENT_STREAM, MediaType.APPLICATION_JSON})) {
            f.signed(get(path).accept(accepted).header("Last-Event-ID", "event-1"),
                    "GET", path, null, "99", List.of(WRITE, REVIEW)).andExpect(status().isForbidden())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                    .andExpect(jsonPath("$.code").value("PERMISSION_DENIED"))
                    .andExpect(request().asyncNotStarted()).andExpect(content().string(org.hamcrest.Matchers.not(
                            org.hamcrest.Matchers.containsString("approval-1"))));
        }
        verifyNoInteractions(f.audit);
        var response = f.signed(get(path).accept(MediaType.TEXT_EVENT_STREAM).header("Last-Event-ID", "event-1"),
                "GET", path, null, "42", List.of(WRITE)).andExpect(status().isOk())
                .andExpect(request().asyncStarted()).andReturn().getResponse();
        assertThat(response.getContentType()).startsWith(MediaType.TEXT_EVENT_STREAM_VALUE);
        assertThat(response.getContentAsString()).contains("event:supervisor.draft.waiting_human", "id:event-2", "approval-1")
                .doesNotContain("other-approval");
        f.stream.publish(waiting("run-1", "event-4", 4L, "approval-live"));
        f.stream.publish(waiting("other-run", "event-5", 5L, "other-live"));
        assertThat(response.getContentAsString()).contains("id:event-4", "approval-live")
                .doesNotContain("other-live", "token", "answers", "listingRef", "draftBody");
        f.emitter.complete();
    }

    private static SessionStreamEvent waiting(String run, String event, long sequence, String approval) {
        return new SessionStreamEvent("session-1", run, "supervisor", "supervisor.draft.waiting_human", null,
                Map.of("status", "WAITING_HUMAN", "approvalId", approval), null, NOW * 1000,
                event, sequence, null, null, null, "WAITING_HUMAN", false, SessionStreamVisibility.USER);
    }

    private static final class Fixture {
        final Clock clock = Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC);
        final KeyPair authKey = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        final KeyPair agentKey = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        final ObjectMapper json = new ObjectMapper();
        final AuthAuthorizationRpcService auth = mock(AuthAuthorizationRpcService.class);
        final SupervisedDraftCoordinator drafts = mock(SupervisedDraftCoordinator.class);
        final MemoryStoreClient memory = mock(MemoryStoreClient.class);
        final SessionEventAuditService audit = mock(SessionEventAuditService.class);
        final AtomicReference<SessionMemoryResponse> session = new AtomicReference<>();
        final InMemorySessionStreamService stream;
        final AgentExecutionBindingCoordinator execution;
        final AuthorizationVersionMonitor monitor;
        final com.bkanent.agent.service.SupervisorWorkflowQueryService queries =
                mock(com.bkanent.agent.service.SupervisorWorkflowQueryService.class);
        final MockMvc mvc;
        final com.bkanent.agent.client.SupervisedWorkflowTransport tradeTransport = mock(com.bkanent.agent.client.SupervisedWorkflowTransport.class);
        SseEmitter emitter;
        long revision;
        boolean wrongBoundRun;

        Fixture() throws Exception { this(false); }

        Fixture(boolean v2Application) throws Exception {
            var props = new AgentAuthorizationProperties();
            props.setEnabled(true);
            props.setKeyId("agent-key");
            props.setAuthorityPublicKeys(Map.of("auth-key", Base64.getEncoder().encodeToString(authKey.getPublic().getEncoded())));
            var keys = Map.of("auth-key", authKey.getPublic());
            var beans = new DefaultListableBeanFactory();
            beans.registerSingleton("fakeAuth", auth);
            monitor = new AuthorizationVersionMonitor(ids -> Map.of(), keys, clock);
            var consumer = new AgentAuthorizationConsumer(props, new AuthorizationCache(20, 1_000_000, Duration.ofMinutes(5), 2),
                    monitor, clock);
            beans.registerSingleton("consumer", consumer);
            var leases = new AgentRagCredentialLeaseStore(new AgentRagConsumerProperties(),
                    beans.getBeanProvider(AuthPermissionRpcService.class), clock);
            execution = new AgentExecutionBindingCoordinator(props, beans.getBeanProvider(AuthAuthorizationRpcService.class),
                    beans.getBeanProvider(AgentAuthorizationConsumer.class), new OrchestrationStore(null, json), clock, agentKey.getPrivate());
            when(auth.bindExecution(any(), any(), any())).thenAnswer(call -> {
                AuthzResponse ingress = call.getArgument(0);
                ExecutionBinding binding = call.getArgument(1);
                CallerProof proof = call.getArgument(2);
                AuthzSignature.verifyCallerProof(proof, "agent-service", "auth-service", AuthzRpcOperation.BIND_EXECUTION,
                        binding.requestId(), AuthzCanonicalHash.executionBindingRequestHash(ingress, binding), binding.nonce(),
                        Set.of(AuthzRpcOperation.BIND_EXECUTION), Map.of("agent-key", agentKey.getPublic()), clock.instant());
                AuthzSignature.verifyExecutionBinding(ingress, binding, keys, clock.instant());
                return response(ingress.snapshot(), binding.operations(), binding.requestId(),
                        wrongBoundRun ? "wrong-run" : binding.runId(), binding.sessionId(), binding.policyDigest(),
                        proof.requestHash(), binding.nonce());
            });
            when(memory.getSessionMemory("session-1")).thenAnswer(call -> Optional.ofNullable(session.get()));
            doAnswer(call -> {
                ownsSession();
                return null;
            }).when(memory).upsertSessionMemory(any());
            var ownership = new SupervisorSessionOwnershipService(memory);
            var bus = new InMemorySessionEventBus();
            stream = spy(new InMemorySessionStreamService(new LocalSessionEventBus(bus), bus, audit));
            doAnswer(call -> {
                emitter = (SseEmitter) call.callRealMethod();
                return emitter;
            }).when(stream).subscribe(anyString(), nullable(String.class), nullable(String.class), nullable(Long.class));
            when(audit.recordAndEnrich(any())).thenAnswer(call -> call.getArgument(0));
            var principal = mock(AgentPrincipalContext.class);
            when(principal.userId()).thenAnswer(call -> AgentAuthorizationScope.current().requireActor(null));
            var oldController = new AgentController(null, null, null, null, null, null, null, null, null, null,
                    null, queries, null, null, null, null, stream, null, null, null, principal, ownership);
            var draftController = new SupervisedDraftController(drafts, execution, ownership,
                    mock(com.bkanent.agent.service.SupervisorGovernanceService.class), json, queries);
            org.springframework.test.util.ReflectionTestUtils.setField(draftController,"v2Application",v2Application);
            var tradeController = new SupervisedTradeSourceController(tradeTransport, execution, ownership,
                    mock(com.bkanent.agent.service.SupervisorGovernanceService.class), json);
            mvc = MockMvcBuilders.standaloneSetup(oldController, draftController, tradeController)
                    .setControllerAdvice(new AgentPrincipalExceptionHandler())
                    .addFilters(new AgentRagCredentialFilter(leases, props, beans.getBeanProvider(AgentAuthorizationConsumer.class),
                            beans.getBeanProvider(AuthAuthorizationRpcService.class), clock)).build();
        }

        void ownsSession() {
            session.set(new SessionMemoryResponse("session-1", "42", Map.of(), null, null, 1));
        }

        ResultActions command(String body, String actor, List<String> permissions) throws Exception {
            return signed(post(COMMAND).contentType(MediaType.APPLICATION_JSON).content(body), "POST", COMMAND, body, actor, permissions);
        }

        ResultActions read(String path, String actor, List<String> permissions) throws Exception {
            return signed(get(path), "GET", path, null, actor, permissions);
        }

        ResultActions signed(MockHttpServletRequestBuilder request, String method, String uri, String body,
                             String actor, List<String> permissions) throws Exception {
            String[] parts = uri.split("\\?", 2);
            byte[] bytes = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
            String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
            var binding = new RequestBinding("gateway", "agent-service", method, parts[0], parts[0],
                    AuthzWireCodec.parseQuery(parts.length == 1 ? null : parts[1]), UUID.randomUUID().toString(), null, null,
                    AuthzCanonicalHash.bodyHash(bytes), AuthzCanonicalHash.bodyHash(new byte[0]), nonce, NOW, NOW + 60);
            var snapshot = AuthzSignature.sign(new AuthorizationSnapshot(actor, ++revision, 1, false, permissions,
                    null, AuthzContract.ALGORITHM, "auth-key", null), authKey.getPrivate());
            var signed = response(snapshot, AuthzOperationPolicy.contextOperations(permissions), binding.requestId(), null, null,
                    binding.policyDigest(), AuthzCanonicalHash.resolveRequestHash(TOKEN, binding), binding.nonce());
            return mvc.perform(request.header("Authorization", "Bearer " + TOKEN)
                    .header(AuthzTransportHeaders.RESPONSE_HEADER, AuthzWireCodec.encodeResponse(signed))
                    .header(AuthzTransportHeaders.REQUEST_BINDING_HEADER, AuthzWireCodec.encodeBinding(binding)));
        }

        private AuthzResponse response(AuthorizationSnapshot snapshot, List<String> operations, String requestId,
                                       String run, String session, String policy, String requestHash, String nonce) {
            String hash = AuthzCanonicalHash.snapshotHash(snapshot);
            var context = AuthzSignature.sign(new AuthorizationContext(snapshot.actorId(), snapshot.permissionRevision(), 0, hash, operations,
                    "agent-service", requestId, run, session, policy, requestHash, nonce, NOW, NOW + 300, NOW + 300,
                    AuthzContract.ALGORITHM, "auth-key", null), authKey.getPrivate());
            var freshness = AuthzSignature.sign(new AuthzFreshness(snapshot.actorId(), snapshot.permissionRevision(), 0, AuthorizationStatus.ACTIVE,
                    hash, NOW, NOW + 30, nonce, AuthzContract.ALGORITHM, "auth-key", null), authKey.getPrivate());
            return new AuthzResponse(snapshot, context, freshness);
        }
    }
}
