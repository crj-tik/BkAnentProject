package com.bkanent.agent.workflow;

import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.agent.authorization.AgentExecutionBindingCoordinator;
import com.bkanent.agent.client.SupervisedWorkflowTransport;
import com.bkanent.agent.orchestration.OrchestrationStore;
import com.bkanent.common.authz.AuthorizationContext;
import com.bkanent.common.authz.AuthorizationSession;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.ExecutionBinding;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.function.Supplier;

import static com.bkanent.agent.client.SupervisedWorkflowTransport.PUBLICATION_PUBLISH;
import static com.bkanent.agent.client.SupervisedWorkflowTransport.PUBLICATION_RESEND;
import static com.bkanent.agent.workflow.SupervisedPublicationStore.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SupervisedPublicationResendTest {
    private static final String RUN = "resend-run";
    private static final String SESSION = "publisher-session";
    private static final String ACTOR = "42";
    private static final long DEPARTMENT = 17;
    private static final Instant START = Instant.parse("2026-12-05T09:00:00Z");
    private static final String HASH = "a".repeat(64);
    private static final String NEW_HASH = "b".repeat(64);

    private final ObjectMapper json = new ObjectMapper();
    private final SupervisedPublicationStore store = mock(SupervisedPublicationStore.class);
    private final OrchestrationStore hashes = new OrchestrationStore(null, json);
    private final SupervisedWorkflowTransport transport = mock(SupervisedWorkflowTransport.class);
    private final SupervisedPublicationCoordinator lane = new SupervisedPublicationCoordinator(store, hashes, json,
            transport, Clock.fixed(START, ZoneOffset.UTC));
    private Row row = new Row(RUN, SESSION, State.empty(), null, 0);

    @BeforeEach
    void setup() {
        when(store.atomic(any())).thenAnswer(call -> call.<Supplier<?>>getArgument(0).get());
        when(store.find(RUN, ACTOR, DEPARTMENT, true)).thenAnswer(call -> row);
        doAnswer(call -> {
            row = new Row(RUN, SESSION, call.getArgument(3), null, 0);
            return null;
        }).when(store).finish(eq(RUN), anyString(), anyString(), any(), any(), anyLong());
        when(transport.publicationConfigured()).thenReturn(true);
    }

    @Test
    void forwardsSignedRefAndRequiresFreshApprovalOfSameReplacementPlanAfterLogin() throws Exception {
        var input = prepareResend(true);
        var plan = plan(true);
        var correction = correction();
        when(transport.exchangePublication(eq(DEPARTMENT), eq(PUBLICATION_PUBLISH), anyString(), eq(SESSION), any()))
                .thenAnswer(call -> {
                    JsonNode outbound = call.getArgument(4);
                    assertThat(outbound.path("action").textValue()).isEqualTo(PUBLICATION_RESEND);
                    assertThat(outbound.path("payload")).isEqualTo(input.deepCopy().remove(List.of("type")));
                    return waitResult(outbound, "prepare", false, plan, correction);
                })
                .thenAnswer(call -> waitResult(call.getArgument(4), "qr", true, plan, correction))
                .thenAnswer(call -> waitResult(call.getArgument(4), "reconfirm", false, plan, correction))
                .thenAnswer(call -> {
                    JsonNode outbound = call.getArgument(4);
                    assertThat(outbound.at("/payload/decision").textValue()).isEqualTo("REPUBLISH");
                    var result = response(outbound, "sent", "SUCCEEDED");
                    result.putObject("payload").put("receiptId", "receipt-new").put("attemptId", "attempt-new")
                            .put("attemptVersion", 1).put("previousAttemptId", "attempt-old").put("status", "SUCCEEDED")
                            .put("recordedAt", START.toString()).set("plan", plan.path("ref"));
                    return result;
                });

        // The binding must cover the supplied ref, not merely the unchanged correctionId.
        assertThatThrownBy(() -> command("prepare", input, prepareResend(false)))
                .isInstanceOfSatisfying(AuthzException.class, error -> assertThat(error.code()).isEqualTo(AuthzErrorCode.CONTEXT_CONFLICT));
        verifyNoInteractions(store);
        var confirmation = command("prepare", input);
        assertThat(confirmation.path("status").textValue()).isEqualTo("WAITING_CONFIRMATION");
        assertThat(confirmation.at("/correction/plan/planId").textValue()).isEqualTo("plan-original");
        assertThat(confirmation.at("/approval/subject/resourceId").textValue()).isEqualTo("plan-replacement");
        var firstClick = decision("REPUBLISH", confirmation);
        var login = command("confirm", firstClick);
        assertThat(login.path("status").textValue()).isEqualTo("WAITING_LOGIN");
        var afterLogin = command("check", decision("CHECK_LOGIN", login));
        assertThat(afterLogin.path("status").textValue()).isEqualTo("WAITING_CONFIRMATION");
        assertThat(afterLogin.path("plan")).isEqualTo(confirmation.path("plan"));
        assertThat(afterLogin.at("/approval/approvalId")).isNotEqualTo(confirmation.at("/approval/approvalId"));
        assertThatThrownBy(() -> command("stale", firstClick)).hasMessage("PUBLICATION_APPROVAL_NOT_CURRENT");
        var result = command("reconfirm", decision("REPUBLISH", afterLogin));
        assertThat(result.path("status").textValue()).isEqualTo("SUCCEEDED");
        assertThat(result.at("/receipt/previousAttemptId").textValue()).isEqualTo("attempt-old");
    }

    @Test
    void omittedRefUsesTheOriginalPlanAndIsNotSynthesizedOnTheWire() throws Exception {
        var plan = plan(false);
        when(transport.exchangePublication(eq(DEPARTMENT), eq(PUBLICATION_PUBLISH), anyString(), eq(SESSION), any()))
                .thenAnswer(call -> {
                    JsonNode outbound = call.getArgument(4);
                    assertThat(outbound.path("payload")).isEqualTo(json.createObjectNode().put("correctionId", "correction-1"));
                    return waitResult(outbound, "prepare", false, plan, correction());
                });
        var confirmation = command("prepare", prepareResend(false));
        assertThat(confirmation.path("status").textValue()).isEqualTo("WAITING_CONFIRMATION");
        assertThat(confirmation.at("/plan/ref")).isEqualTo(confirmation.at("/correction/plan"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"correctionId", "contentId", "revision", "contentHash", "originalPlanId", "unexpectedReplacement"})
    void rejectsMismatchedWaitBeforeSavingOrIssuingApproval(String mismatch) throws Exception {
        var plan = plan(true);
        var correction = correction();
        var ref = (ObjectNode) plan.at("/approvedDraft/draft/ref");
        switch (mismatch) {
            case "correctionId" -> correction.put("correctionId", "other-correction");
            case "contentId" -> ref.put("contentId", "other-draft");
            case "revision" -> ref.put("revision", 3);
            case "contentHash" -> ref.put("contentHash", HASH);
            case "originalPlanId" -> ((ObjectNode) plan.path("ref")).put("planId", "plan-original");
            case "unexpectedReplacement" -> { /* Omit the ref while returning a new plan. */ }
            default -> throw new AssertionError(mismatch);
        }
        when(transport.exchangePublication(eq(DEPARTMENT), eq(PUBLICATION_PUBLISH), anyString(), eq(SESSION), any()))
                .thenAnswer(call -> waitResult(call.getArgument(4), "prepare", false, plan, correction));
        assertThatThrownBy(() -> command("prepare", prepareResend(!"unexpectedReplacement".equals(mismatch))))
                .hasMessage("PUBLICATION_RESULT_INVALID");
        verify(store, never()).finish(anyString(), anyString(), anyString(), any(), any(), anyLong());
    }

    private JsonNode command(String request, ObjectNode input) throws Exception {
        return command(request, input, input);
    }

    private JsonNode command(String request, ObjectNode input, ObjectNode signed) throws Exception {
        var entry = mock(AgentAuthorizationScope.Entry.class);
        var context = mock(AuthorizationContext.class);
        var session = mock(AuthorizationSession.class);
        var binding = mock(ExecutionBinding.class);
        when(binding.executionHash()).thenReturn(AgentExecutionBindingCoordinator.publicationExecutionHash(hashes, ACTOR,
                DEPARTMENT, RUN, SESSION, request, signed));
        when(entry.session()).thenReturn(session);
        when(entry.executionBinding()).thenReturn(binding);
        when(session.context()).thenReturn(context);
        when(context.departmentId()).thenReturn(DEPARTMENT);
        when(context.runId()).thenReturn(RUN);
        when(context.sessionId()).thenReturn(SESSION);
        when(context.allowedOperations()).thenReturn(List.of(PUBLICATION_PUBLISH));
        try (var ignored = AgentAuthorizationScope.open(entry)) {
            return lane.command(ACTOR, DEPARTMENT, RUN, SESSION, request, input);
        }
    }

    private ObjectNode prepareResend(boolean replacement) {
        var input = json.createObjectNode().put("type", "PREPARE_RESEND").put("correctionId", "correction-1");
        if (replacement) input.putObject("approvedDraft").put("contentId", "draft-1").put("revision", 4).put("contentHash", NEW_HASH);
        return input;
    }

    private ObjectNode decision(String type, JsonNode view) {
        return json.createObjectNode().put("type", type).put("approvalId", view.at("/approval/approvalId").textValue())
                .set("subject", view.at("/approval/subject"));
    }

    private ObjectNode plan(boolean replacement) throws Exception {
        return (ObjectNode) json.readTree("""
                {"ref":{"planId":"plan-%1$s","planVersion":1,"snapshotHash":"%2$s"},
                 "target":{"platform":"XIAOHONGSHU","departmentId":"17","accountId":"fixed-account","accountDisplayName":"Department account"},
                 "approvedDraft":{"approvalId":"draft-review","approvedAt":"2026-12-05T08:30:00Z","draft":{
                   "ref":{"contentId":"draft-1","revision":%3$d,"contentHash":"%2$s"},
                   "title":"Title","body":"Frozen copy","assetRefs":[],"assetHash":"%2$s",
                   "listingSnapshot":{"listingRef":{"sourceSystem":"legacy-local","sourceId":"21"},
                     "sourceRevision":"8","contentHash":"%2$s","status":"ON_SALE","askingPrice":{"amount":"1990000.25","currency":"CNY"},
                     "observedAt":"2026-12-05T08:29:00Z"}}}}
                """.formatted(replacement ? "replacement" : "original", replacement ? NEW_HASH : HASH, replacement ? 4 : 3));
    }

    private ObjectNode correction() throws Exception {
        return json.createObjectNode().put("correctionId", "correction-1").put("attemptId", "attempt-old").put("attemptVersion", 2)
                .put("previousStatus", "OUTCOME_UNKNOWN").put("decision", "NOT_PUBLISHED").put("reason", "Not published")
                .put("operatorUserId", ACTOR).put("recordedAt", START.toString()).set("plan", plan(false).path("ref"));
    }

    private ObjectNode waitResult(JsonNode outbound, String phase, boolean login, ObjectNode plan, ObjectNode correction) {
        var result = response(outbound, phase, "WAITING_HUMAN");
        var payload = result.putObject("payload").put("challengeId", "challenge-" + phase)
                .put("humanAction", login ? "marketing.restore-channel-login" : "marketing.confirm-republish")
                .put("expiresAt", START.plusSeconds(120).toString());
        payload.putArray("allowedDecisions").add(login ? "CHECK_LOGIN" : "REPUBLISH");
        payload.putObject("subject").put("resourceType", "marketing-publication")
                .put("resourceId", plan.at("/ref/planId").textValue()).put("revision", "1");
        var view = payload.putObject("view");
        if (login) {
            view.put("qrRef", "short-lived-qr").put("expiresAt", START.plusSeconds(90).toString());
            view.set("target", plan.path("target"));
            view.set("plan", plan.path("ref"));
        } else {
            view.set("plan", plan);
            view.set("correction", correction);
        }
        return result;
    }

    private ObjectNode response(JsonNode outbound, String phase, String status) {
        return json.createObjectNode().put("schemaVersion", "1.0").put("contractVersion", "1.0").put("kind", "RESULT")
                .put("workflowId", RUN).put("messageId", "reply-" + phase).put("inReplyTo", outbound.path("messageId").textValue())
                .put("sentAt", START.toString()).put("sourceAgent", "marketing-agent").put("targetAgent", "supervisor")
                .put("action", PUBLICATION_RESEND).put("status", status);
    }
}
