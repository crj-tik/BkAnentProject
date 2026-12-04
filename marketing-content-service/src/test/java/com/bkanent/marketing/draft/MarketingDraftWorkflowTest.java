package com.bkanent.marketing.draft;

import com.bkanent.common.a2a.A2aCredentialContext;
import com.bkanent.common.a2a.A2aInputException;
import com.bkanent.common.authz.AuthorizationContext;
import com.bkanent.common.rag.A2aBeaconBinding;
import com.bkanent.common.rag.RagCredentialContext;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.a2a.server.agentexecution.RequestContext;
import io.a2a.spec.DataPart;
import io.a2a.spec.Message;
import io.a2a.spec.MessageSendParams;
import io.a2a.spec.TextPart;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.bkanent.marketing.draft.MarketingDraftWorkflowHandler.REVIEW;
import static com.bkanent.marketing.draft.MarketingDraftWorkflowHandler.SAVE;
import static com.bkanent.marketing.draft.MarketingDraftWorkflowHandler.SUBMIT;
import static com.bkanent.marketing.draft.MarketingDraftWorkflowHandler.WRITE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

class MarketingDraftWorkflowTest {
    private static final String FACT_HASH = "0".repeat(64);
    private final ObjectMapper json = new ObjectMapper();
    private final MutableClock clock = new MutableClock();
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private MarketingDraftWorkflowService service;
    private MarketingDraftWorkflowHandler handler;

    @BeforeEach
    void database() {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        Path path = Path.of("sql/migrations/20261203_marketing_workflow_drafts.sql");
        if (!Files.exists(path)) path = Path.of("..").resolve(path);
        var populator = new ResourceDatabasePopulator(new FileSystemResource(path));
        populator.execute(ds);
        populator.execute(ds);
        jdbc = new JdbcTemplate(ds);
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        service = new MarketingDraftWorkflowService(new MarketingDraftJdbcStore(jdbc, json), json, clock);
        handler = new MarketingDraftWorkflowHandler(service, json);
    }

    @Test
    void reviewReadsNoSourceUntilApprovedAndFreezesExactlyDisplayedRevision() {
        var saved = save("3200000.00");
        var logical = submit(saved.path("ref"));
        var waiting = send(logical, WRITE);
        assertThat(waiting.path("status").asText()).isEqualTo("WAITING_HUMAN");
        assertThat(waiting.at("/payload/view/draft")).isEqualTo(saved);
        assertThat(waiting.at("/payload/subject/resourceType").textValue()).isEqualTo("marketing-draft");
        assertThat(Instant.parse(waiting.at("/payload/expiresAt").textValue())).isEqualTo(clock.now.plusSeconds(1800));
        assertThat(countWhere("audit", "event_kind='LISTING_OBSERVATION'")).isEqualTo(1);

        var approve = human(logical, waiting, "APPROVE", json.createObjectNode());
        var recheck = send(approve, REVIEW);
        assertThat(recheck.at("/payload/request/purpose").textValue()).isEqualTo("MARKETING_DRAFT_CONFIRM");
        assertThat(count("approval")).isZero();
        var verified = source(logical, recheck, available("21", "v1", "3200000", "2BR"));
        var approved = send(verified, REVIEW);
        assertThat(approved.at("/payload/draft")).isEqualTo(saved);
        assertThat(approved.at("/payload/approvalId")).isEqualTo(approve.at("/payload/approvalId"));
        assertThat(approved.at("/payload/approvalId")).isNotEqualTo(waiting.at("/payload/challengeId"));
        assertThat(send(approve, REVIEW)).isEqualTo(recheck);
        assertThat(send(verified, REVIEW)).isEqualTo(approved);
        assertThat(send(logical, WRITE)).isEqualTo(waiting);
        assertThat(count("approval")).isOne();
        assertThat(count("revision")).isOne();
        assertThat(count("receipt")).isEqualTo(5);
        assertThat(send(submit(saved.path("ref")), WRITE).at("/payload/code").asText()).isEqualTo("DRAFT_NOT_AVAILABLE");
    }

    @Test
    void changedPriceIsRecheckedKeepRecordsBothPricesAndIgnoresStaleChallenge() {
        var saved = save("100");
        var logical = submit(saved.path("ref"));
        var review = send(logical, WRITE);
        var approve = human(logical, review, "APPROVE", json.createObjectNode());
        var confirm = send(approve, REVIEW);
        var priceWait = send(source(logical, confirm, available("21", "v2", "200", "2BR")), REVIEW);
        assertThat(priceWait.at("/payload/humanAction").asText()).isEqualTo("marketing.resolve-draft-price");
        assertThat(priceWait.at("/payload/view/draftPrice/amount").asText()).isEqualTo("100");
        var keep = human(logical, priceWait, "KEEP_DRAFT_PRICE", json.createObjectNode());
        var keepCheck = send(keep, REVIEW);
        var newerWait = send(source(logical, keepCheck, available("21", "v3", "300", "2BR")), REVIEW);
        assertThat(newerWait.at("/payload/challengeId")).isNotEqualTo(priceWait.at("/payload/challengeId"));
        assertThat(newerWait.at("/payload/view/currentListingSnapshot/askingPrice/amount").asText()).isEqualTo("300");
        assertThatThrownBy(() -> send(human(logical, priceWait, "KEEP_DRAFT_PRICE", json.createObjectNode()), REVIEW))
                .isInstanceOf(A2aInputException.class);
        var newestCheck = send(human(logical, newerWait, "KEEP_DRAFT_PRICE", json.createObjectNode()), REVIEW);
        var approved = send(source(logical, newestCheck, available("21", "v3", "300.00", "2BR")), REVIEW);
        assertThat(approved.at("/payload/draft")).isEqualTo(saved);
        assertThat(approved.at("/payload/approvalId")).isEqualTo(approve.at("/payload/approvalId"));
        assertThat(countWhere("audit", "event_kind='PRICE_NOTICE'")).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT details_json FROM marketing_workflow_draft_audit WHERE event_kind='PRICE_RETAINED'", String.class))
                .contains("\"amount\":\"100\"", "\"amount\":\"300.00\"", "KEEP_DRAFT_PRICE");
    }

    @Test
    void updateCreatesImmutableRevisionAndRequiresNewApprovalWhileReturnKeepsRefEditable() {
        var initial = save("100");
        var logical = submit(initial.path("ref"));
        var review = send(logical, WRITE);
        var approvalSource = send(human(logical, review, "APPROVE", json.createObjectNode()), REVIEW);
        var price = send(source(logical, approvalSource, available("21", "v2", "200", "2BR")), REVIEW);
        var updated = json.createObjectNode().put("title", "Updated title").put("body", "Price now 200 CNY");
        var recheck = send(human(logical, price, "UPDATE_DRAFT_PRICE", updated), REVIEW);
        var rereview = send(source(logical, recheck, available("21", "v2", "200", "2BR")), REVIEW);
        assertThat(rereview.path("status").asText()).isEqualTo("WAITING_HUMAN");
        assertThat(rereview.at("/payload/view/draft/title").asText()).isEqualTo("Updated title");
        assertThat(rereview.at("/payload/view/draft/ref/revision").asLong()).isEqualTo(2);
        assertThat(rereview.at("/payload/view/draft/ref/contentId")).isEqualTo(initial.at("/ref/contentId"));
        assertThat(rereview.at("/payload/view/draft/ref/contentHash")).isNotEqualTo(initial.at("/ref/contentHash"));
        assertThat(count("approval")).isZero();
        var returned = send(human(logical, rereview, "RETURN_FOR_CHANGES", json.createObjectNode().put("reason", "Revise copy")), REVIEW);
        assertThat(returned.at("/payload/code").asText()).isEqualTo("DRAFT_RETURNED");
        assertThat(count("revision")).isEqualTo(2);
        assertThat(send(submit(rereview.at("/payload/view/draft/ref")), WRITE).path("status").asText()).isEqualTo("WAITING_HUMAN");
        assertThat(send(submit(initial.path("ref")), WRITE).at("/payload/code").asText()).isEqualTo("DRAFT_NOT_AVAILABLE");
    }

    @Test
    void newSubmissionUsesTimeAfterWaitingForThePreviousReviewLock() {
        var saved = save("100");
        var original = submit(saved.path("ref"));
        var oldReview = send(original, WRITE);
        var oldDeadline = Instant.parse(oldReview.at("/payload/expiresAt").asText());
        clock.now = oldDeadline.minusSeconds(1);
        var replacementTime = oldDeadline.plusSeconds(4);
        var store = spy(new MarketingDraftJdbcStore(jdbc, json));
        doAnswer(call -> {
            var row = call.callRealMethod();
            clock.now = replacementTime;
            return row;
        }).when(store).lockDraft(saved.at("/ref/contentId").asText(), 17L);
        handler = new MarketingDraftWorkflowHandler(new MarketingDraftWorkflowService(store, json, clock), json);

        var replacement = submit(saved.path("ref"));
        var result = send(replacement, WRITE);
        assertThat(result.path("status").asText()).isEqualTo("WAITING_HUMAN");
        assertThat(result.at("/payload/view/draft")).isEqualTo(saved);
        assertThat(Instant.parse(result.at("/payload/expiresAt").asText())).isEqualTo(replacementTime.plusSeconds(1800));
        assertThat(send(replacement, WRITE)).isEqualTo(result);
        assertThat(jdbc.queryForObject("SELECT active_review_task_id FROM marketing_workflow_draft", String.class))
                .isEqualTo(replacement.path("messageId").asText());
        assertThat(count("revision")).isOne();
    }

    @Test
    void priceUpdateCannotOpenNewReviewWhenLeaseExpiresWhileLockingDraft() {
        var initial = save("100");
        var logical = submit(initial.path("ref"));
        var review = send(logical, WRITE);
        var approvalSource = send(human(logical, review, "APPROVE", json.createObjectNode()), REVIEW);
        var price = send(source(logical, approvalSource, available("21", "v2", "200", "2BR")), REVIEW);
        var updated = json.createObjectNode().put("title", "Updated title").put("body", "Price now 200 CNY");
        var recheck = send(human(logical, price, "UPDATE_DRAFT_PRICE", updated), REVIEW);
        var verified = source(logical, recheck, available("21", "v2", "200", "2BR"));
        var events = count("audit");

        var store = spy(new MarketingDraftJdbcStore(jdbc, json));
        doAnswer(call -> {
            var locked = (MarketingDraftJdbcStore.Draft) call.callRealMethod();
            // Model a lock wait that completes at the exact review deadline.
            clock.now = locked.reviewExpiresAt();
            return locked;
        }).doCallRealMethod().when(store).lockDraft(initial.at("/ref/contentId").asText(), 17L);
        handler = new MarketingDraftWorkflowHandler(new MarketingDraftWorkflowService(store, json, clock), json);

        var expired = send(verified, REVIEW);
        assertThat(expired.path("status").asText()).isEqualTo("FAILED");
        assertThat(expired.at("/payload/code").asText()).isEqualTo("DRAFT_NOT_AVAILABLE");
        assertThat(expired.at("/payload/recovery").asText()).isEqualTo("NONE");
        assertThat(count("revision")).isOne();
        assertThat(count("approval")).isZero();
        assertThat(count("audit")).isEqualTo(events);

        var successor = submit(initial.path("ref"));
        var current = send(successor, WRITE);
        assertThat(current.at("/payload/view/draft")).isEqualTo(initial);
        assertThat(current.at("/payload/challengeId")).isNotEqualTo(price.at("/payload/challengeId"));
        assertThat(send(verified, REVIEW)).isEqualTo(expired);
        assertThat(jdbc.queryForObject("SELECT active_review_task_id FROM marketing_workflow_draft", String.class))
                .isEqualTo(successor.path("messageId").asText());
    }

    @Test
    void mismatchedSourceAndUnsignedWrongOperationOrWrongScopeCannotAdvance() {
        var save = saveRequest(null);
        assertInvalid(() -> send(save, REVIEW), "PERMISSION_DENIED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_workflow_draft_task", Integer.class)).isZero();
        var waiting = send(save, WRITE);
        var resume = source(save, waiting, available("21", "v1", "100", "2BR"));
        assertInvalid(() -> send(resume, REVIEW), "PERMISSION_DENIED");
        assertInvalid(() -> send(resume, WRITE, "18", "run", "session"), "INVALID_WORKFLOW_RESUME");
        assertInvalid(() -> send(resume, WRITE, "17", "other-run", "session"), "INVALID_WORKFLOW_RESUME");
        assertInvalid(() -> send(resume, WRITE, "17", "run", "other-session"), "INVALID_WORKFLOW_RESUME");
        assertInvalid(() -> send(resume.deepCopy().put("workflowId", "other-workflow"), WRITE), "INVALID_WORKFLOW_RESUME");
        assertInvalid(() -> send(source(save, waiting, available("22", "v1", "100", "2BR")), WRITE), "INVALID_WORKFLOW_RESUME");
        var legacy = new A2aCredentialContext.Lease(new A2aBeaconBinding(1, "legacy", "agent-service", "marketing-content-service",
                "17", "message/send", FACT_HASH, "sdk", Instant.now().getEpochSecond() + 60),
                RagCredentialContext.beacon("legacy"), Instant.now().getEpochSecond() + 60, null);
        try (var ignored = A2aCredentialContext.open(legacy)) {
            assertInvalid(() -> handler.handle(context(save)), "AUTHENTICATION_REQUIRED");
        }
        var draft = send(resume, WRITE).path("payload");
        var other = send(submit(draft.path("ref")), WRITE, "18", "run", "session");
        var guessed = send(submit(json.createObjectNode().put("contentId", "21").put("revision", 1).put("contentHash", FACT_HASH)), WRITE);
        assertThat(other.path("payload")).isEqualTo(guessed.path("payload"));
        var submission = submit(draft.path("ref"));
        assertInvalid(() -> send(submission, REVIEW), "PERMISSION_DENIED");
        var review = send(submission, WRITE);
        var approve = human(submission, review, "APPROVE", json.createObjectNode());
        assertInvalid(() -> send(approve, WRITE), "PERMISSION_DENIED");
        var sourceWait = send(approve, REVIEW);
        assertInvalid(() -> send(source(submission, sourceWait, available("21", "v1", "100", "2BR")), WRITE), "PERMISSION_DENIED");
        assertThat(count("approval")).isZero();
    }

    @Test
    void changedFactsUnavailableAndTransportFailureDoNotApprove() {
        var draft = save("100");
        var logical = submit(draft.path("ref"));
        var check = send(human(logical, send(logical, WRITE), "APPROVE", json.createObjectNode()), REVIEW);
        var changed = send(source(logical, check, available("21", "v2", "200", "3BR")), REVIEW);
        assertThat(changed.at("/payload/code").asText()).isEqualTo("DRAFT_FACTS_CHANGED");
        var next = submit(draft.path("ref"));
        var unavailable = send(source(next, send(human(next, send(next, WRITE), "APPROVE", json.createObjectNode()), REVIEW),
                json.createObjectNode().put("status", "UNAVAILABLE")), REVIEW);
        assertThat(unavailable.at("/payload/code").asText()).isEqualTo("DRAFT_LISTING_UNAVAILABLE");
        var third = submit(draft.path("ref"));
        var retryable = source(third, send(human(third, send(third, WRITE), "APPROVE", json.createObjectNode()), REVIEW),
                json.createObjectNode().put("code", "DEPENDENCY_UNAVAILABLE").put("message", "internal details").put("recovery", "SAFE_RETRY"));
        ((ObjectNode) retryable.at("/payload/outcome")).put("status", "FAILED");
        var unavailableSource = send(retryable, REVIEW);
        assertThat(unavailableSource.at("/payload/code").asText()).isEqualTo("DRAFT_LISTING_SOURCE_FAILED");
        assertThat(unavailableSource.at("/payload/recovery").asText()).isEqualTo("SAFE_RETRY");
        assertThat(unavailableSource.toString()).doesNotContain("internal details");
        assertThat(count("approval")).isZero();
        assertThat(count("revision")).isOne();
    }

    @Test
    void concurrentExactReplayCreatesOneRevisionAndMutationRollsBackOnFinalReauthorizationFailure() throws Exception {
        var initial = saveRequest(null);
        var wait = send(initial, WRITE);
        var resume = source(initial, wait, available("21", "v1", "100", "2BR"));
        int[] checks = {0};
        assertThatThrownBy(() -> tx.execute(status -> service.apply(resume,
                new MarketingDraftWorkflowService.Actor(17, "run", "session"), () -> {
                    if (++checks[0] == 2) throw new IllegalStateException("lost permission");
                }))).hasMessage("lost permission");
        assertThat(count("revision")).isZero();
        assertThat(count("audit")).isZero();
        assertThat(count("receipt")).isOne();
        var executor = Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(() -> send(resume, WRITE));
            var second = executor.submit(() -> send(resume, WRITE));
            assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(second.get(10, TimeUnit.SECONDS));
        } finally {
            executor.shutdownNow();
        }
        assertThat(count("revision")).isOne();
        assertThat(count("receipt")).isEqualTo(2);
        assertInvalid(() -> send(resume.deepCopy().put("sentAt", clock.now.plusSeconds(1).toString()), WRITE), "INVALID_WORKFLOW_RESUME");
        assertInvalid(() -> send(initial.deepCopy().put("messageId", "different-request"), WRITE), "INVALID_WORKFLOW_RESUME");
    }

    @Test
    void expiredReviewReleasesReservationAndCannotApproveReplacementOrNewRevision() {
        var saved = save("100");
        var original = submit(saved.path("ref"));
        var waiting = send(original, WRITE);
        assertThat(send(submit(saved.path("ref")), WRITE).at("/payload/code").asText()).isEqualTo("DRAFT_NOT_AVAILABLE");
        clock.now = clock.now.plusSeconds(1801);
        assertThat(send(original, WRITE)).isEqualTo(waiting);
        var successor = submit(saved.path("ref"));
        var current = send(successor, WRITE);
        assertThat(current.at("/payload/challengeId")).isNotEqualTo(waiting.at("/payload/challengeId"));
        var expiredDecision = human(original, waiting, "APPROVE", json.createObjectNode());
        var expiredResult = send(expiredDecision, REVIEW);
        assertThat(expiredResult.at("/payload/code").asText()).isEqualTo("DRAFT_REVIEW_EXPIRED");
        assertThat(send(expiredDecision, REVIEW)).isEqualTo(expiredResult);
        var edit = saveRequest(saved.path("ref"));
        var editResume = source(edit, send(edit, WRITE), available("21", "v2", "200", "2BR"));
        var edited = send(editResume, WRITE);
        assertThat(edited.at("/payload/ref/revision").asLong()).isEqualTo(2);
        assertThat(send(human(successor, current, "APPROVE", json.createObjectNode()), REVIEW).at("/payload/code").asText())
                .isEqualTo("DRAFT_NOT_AVAILABLE");
        assertThat(count("approval")).isZero();
    }

    @Test
    void workflowDataNeverFallsThroughToLegacyPromptHandling() {
        var request = saveRequest(null);
        var physical = context(request);
        var mixed = sdkContext(new DataPart(json.convertValue(request, new TypeReference<Map<String, Object>>() { })), new TextPart("legacy"));
        assertInvalid(() -> handler.handle(mixed), "INVALID_WORKFLOW_REQUEST");
        assertInvalid(() -> handler.handle(context(request.deepCopy().put("action", "marketing.publish.prepare"))), "INVALID_WORKFLOW_REQUEST");
        assertThat(handler.handle(sdkContext(new TextPart("legacy")))).isNull();
        assertThat(physical.getTaskId()).isNotEqualTo(request.path("messageId").textValue());
    }

    private JsonNode save(String price) {
        var initial = saveRequest(null);
        var wait = send(initial, WRITE);
        assertThat(wait.at("/payload/request/purpose").textValue()).isEqualTo("MARKETING_DRAFT_CREATE");
        var saved = send(source(initial, wait, available("21", "v1", price, "2BR")), WRITE).path("payload");
        assertThat(saved.path("assetRefs")).isEmpty();
        assertThat(saved.at("/ref/contentId").asText()).startsWith("mwd-");
        return saved;
    }

    private ObjectNode saveRequest(JsonNode expected) {
        var envelope = request(SAVE);
        var payload = envelope.putObject("payload").put("title", "Draft title").put("body", "Draft body");
        payload.putObject("listingRef").put("sourceSystem", "legacy-local").put("sourceId", "21");
        if (expected != null) payload.set("expectedDraft", expected);
        return envelope;
    }

    private ObjectNode submit(JsonNode ref) {
        var envelope = request(SUBMIT);
        var payload = envelope.putObject("payload");
        payload.set("draft", ref);
        payload.putArray("selectedAssets");
        return envelope;
    }

    private ObjectNode request(String action) {
        return envelope("REQUEST", action).put("idempotencyKey", UUID.randomUUID().toString());
    }

    private ObjectNode envelope(String kind, String action) {
        return json.createObjectNode().put("schemaVersion", "1.0").put("kind", kind).put("messageId", UUID.randomUUID().toString())
                .put("workflowId", "workflow").put("sourceAgent", "supervisor").put("targetAgent", "marketing-agent")
                .put("action", action).put("contractVersion", "1.0").put("sentAt", clock.now.toString());
    }

    private ObjectNode source(JsonNode original, JsonNode wait, JsonNode outcome) {
        var envelope = resume(original, wait, "RESUME_DOMAIN");
        envelope.withObjectProperty("payload").put("dependencyId", wait.at("/payload/dependencyId").textValue()).putObject("outcome")
                .put("messageId", UUID.randomUUID().toString()).put("status", "SUCCEEDED").set("payload", outcome);
        return envelope;
    }

    private ObjectNode human(JsonNode original, JsonNode wait, String choice, JsonNode answers) {
        var envelope = resume(original, wait, "RESUME_HUMAN");
        var payload = envelope.withObjectProperty("payload").put("challengeId", wait.at("/payload/challengeId").textValue())
                .put("approvalId", UUID.randomUUID().toString()).put("decisionId", UUID.randomUUID().toString())
                .put("humanAction", wait.at("/payload/humanAction").textValue()).put("decision", choice);
        payload.set("subject", wait.at("/payload/subject"));
        payload.set("answers", answers);
        return envelope;
    }

    private ObjectNode resume(JsonNode original, JsonNode wait, String kind) {
        var envelope = envelope(kind, original.path("action").textValue()).put("inReplyTo", wait.path("messageId").textValue());
        envelope.putObject("payload").put("agentTaskId", original.path("messageId").textValue());
        return envelope;
    }

    private ObjectNode available(String listingId, String version, String price, String layout) {
        var result = json.createObjectNode().put("status", "AVAILABLE");
        result.putObject("snapshot").put("listingId", listingId).put("listingVersion", version).put("contentHash", FACT_HASH)
                .put("observedAt", clock.now.toString()).put("askingPriceYuan", price).put("listingStatus", "ON_SALE")
                .putObject("facts").put("title", "Listing").put("layout", layout).put("areaSquareMetres", "90.25");
        return result;
    }

    private JsonNode send(JsonNode request, String operation) {
        return send(request, operation, "17", "run", "session");
    }

    private JsonNode send(JsonNode request, String operation, String actor, String run, String session) {
        var lease = mock(A2aCredentialContext.Lease.class);
        var auth = mock(AuthorizationContext.class);
        when(lease.requireDelegatedOperation()).thenReturn(operation);
        when(lease.authorizationContext()).thenReturn(auth);
        when(auth.actorId()).thenReturn(actor);
        when(auth.runId()).thenReturn(run);
        when(auth.sessionId()).thenReturn(session);
        when(auth.audience()).thenReturn("agent-service");
        when(auth.allowedOperations()).thenReturn(List.of(WRITE, REVIEW));
        try (var ignored = A2aCredentialContext.open(lease)) {
            return tx.execute(status -> handler.handle(context(request)));
        }
    }

    private RequestContext context(JsonNode request) {
        return sdkContext(new DataPart(json.convertValue(request, new TypeReference<Map<String, Object>>() { })));
    }

    private RequestContext sdkContext(io.a2a.spec.Part<?>... parts) {
        String taskId = "sdk-" + UUID.randomUUID();
        var message = new Message.Builder().role(Message.Role.USER).taskId(taskId).contextId(taskId)
                .messageId(UUID.randomUUID().toString()).parts(List.of(parts)).build();
        return new RequestContext.Builder().setParams(new MessageSendParams(message, null, Map.of())).setTaskId(taskId).setContextId(taskId).build();
    }

    private long count(String table) {
        return countWhere(table, "1=1");
    }

    private long countWhere(String table, String condition) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM marketing_workflow_draft_" + table + " WHERE " + condition, Long.class);
    }

    private static void assertInvalid(Runnable call, String code) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(A2aInputException.class, e -> assertThat(e.code()).isEqualTo(code));
    }

    private static final class MutableClock extends Clock {
        volatile Instant now = Instant.parse("2026-12-03T12:00:00Z");
        @Override public ZoneId getZone() { return ZoneId.of("UTC"); }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }
}
