package com.bkanent.agent.workflow;

import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.agent.client.SupervisedWorkflowTransport;
import com.bkanent.agent.orchestration.OrchestrationStore;
import com.bkanent.agent.stream.SessionStreamService;
import com.bkanent.common.authz.AuthorizationContext;
import com.bkanent.common.authz.AuthorizationSession;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.ExecutionBinding;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SupervisedDraftCoordinatorTest {
    private static final String WRITE = "marketing.draft.write.own";
    private static final String ACTOR = "42";
    private static final String RUN = "draft-run";
    private static final String SESSION = "draft-session";
    private static final String LISTING_READ = "listing.read";
    private final ObjectMapper json = new ObjectMapper();
    private final SupervisedWorkflowTransport transport = mock(SupervisedWorkflowTransport.class);
    private final SessionStreamService stream = mock(SessionStreamService.class);
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-03T09:00:00Z"), ZoneOffset.UTC);

    @Test
    void recoversSameLogicalMessageWithNewPhysicalTaskAndDurableReceipt() throws Exception {
        var db = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2)
                .addScript("classpath:workflow/supervised-draft-fixture.sql").build();
        try {
            var jdbc = new JdbcTemplate(db);
            var store = new SupervisedDraftStore(jdbc, json, new DataSourceTransactionManager(db));
            var hashes = new OrchestrationStore(jdbc, json);
            when(transport.configured()).thenReturn(true);
            var firstMessage = new AtomicReference<JsonNode>();
            var firstTask = new AtomicReference<String>();
            when(transport.exchange(anyString(), anyString(), anyString(), eq(SESSION), any())).thenAnswer(call -> {
                String target = call.getArgument(0);
                JsonNode outbound = call.getArgument(4);
                String task = call.getArgument(2);
                var response = json.createObjectNode().put("schemaVersion", "1.0").put("contractVersion", "1.0")
                        .put("kind", "RESULT").put("messageId", "reply-" + outbound.path("messageId").asText())
                        .put("workflowId", RUN).put("inReplyTo", outbound.path("messageId").asText())
                        .put("sentAt", clock.instant().toString()).put("sourceAgent", target).put("targetAgent", "supervisor")
                        .put("action", outbound.path("action").asText());
                if ("marketing-agent".equals(target) && "REQUEST".equals(outbound.path("kind").asText())) {
                    if (firstMessage.compareAndSet(null, outbound)) {
                        firstTask.set(task);
                        throw new SupervisedWorkflowTransport.TransportException();
                    }
                    assertThat(outbound).isEqualTo(firstMessage.get());
                    assertThat(task).isNotEqualTo(firstTask.get());
                    response.put("status", "WAITING_DOMAIN").putObject("payload").put("dependencyId", "listing-dependency")
                            .put("targetAgent", "listing-agent").put("action", "listing.snapshot.read").put("contractVersion", "1.0")
                            .putObject("request").put("purpose", "MARKETING_DRAFT_CREATE").set("listingRef", outbound.at("/payload/listingRef"));
                } else if ("listing-agent".equals(target)) {
                    assertThat(call.getArgument(1, String.class)).isEqualTo(LISTING_READ);
                    response.put("status", "SUCCEEDED").putObject("payload").put("status", "UNAVAILABLE");
                } else {
                    assertThat(outbound.at("/payload/agentTaskId")).isEqualTo(firstMessage.get().path("messageId"));
                    response.put("status", "FAILED").putObject("payload").put("code", "DRAFT_LISTING_UNAVAILABLE")
                            .put("message", "Not available").put("recovery", "NONE");
                }
                return response;
            });
            var save = json.readTree("""
                    {"type":"SAVE","title":"Title","body":"Body","listingRef":{"sourceSystem":"legacy-local","sourceId":"21"}}
                    """);
            var first = new SupervisedDraftCoordinator(store, hashes, json, transport, stream, clock);
            assertThat(command(first, hashes, "save-1", save).path("status").asText()).isEqualTo("RECOVERY_REQUIRED");
            verifyNoInteractions(stream);
            var restarted = new SupervisedDraftCoordinator(store, hashes, json, transport, stream, clock);
            assertThat(view(restarted, ACTOR, WRITE, LISTING_READ).path("recoveryRequestId").textValue()).isEqualTo("save-1");
            assertThat(view(restarted, ACTOR, WRITE).has("recoveryRequestId")).isFalse();
            assertThat(view(restarted, ACTOR, "marketing.draft.review.own", LISTING_READ).has("recoveryRequestId")).isFalse();
            assertThat(view(restarted, "99", WRITE, LISTING_READ)).isNull();
            store.atomic(() -> {
                var row = store.find(ACTOR, RUN, true);
                long now = clock.millis();
                store.claim(row, "save-1", row.state(), "fixture-lease", now + 1000, now);
                return null;
            });
            assertThat(view(restarted, ACTOR, WRITE, LISTING_READ).has("recoveryRequestId")).isFalse();
            store.release(RUN, "fixture-lease");
            var recover = json.createObjectNode().put("type", "RECOVER");
            try (var ignored = AgentAuthorizationScope.open(reader(WRITE, LISTING_READ))) {
                assertThat(restarted.recoveryOperation(ACTOR, RUN, SESSION, "save-1")).isEqualTo(WRITE);
                assertThat(restarted.recoveryOperation(ACTOR, RUN, SESSION, "wrong-1")).isNull();
            }
            var recovered = command(restarted, hashes, "save-1", recover);
            assertThat(view(restarted, ACTOR, WRITE, LISTING_READ).has("recoveryRequestId")).isFalse();
            assertThat(recovered.at("/failure/code").textValue()).isEqualTo("DRAFT_LISTING_UNAVAILABLE");
            // Another retry can complete after preflight but before this caller reaches admission.
            assertThat(command(first, hashes, "save-1", recover)).isEqualTo(recovered);
            assertThat(command(restarted, hashes, "save-1", save)).isEqualTo(recovered);
            assertThatThrownBy(() -> command(restarted, hashes, "wrong-1", recover))
                    .hasMessage("DRAFT_NOT_IN_FLIGHT");
            var changedSave = (com.fasterxml.jackson.databind.node.ObjectNode) save.deepCopy();
            changedSave.put("title", "Different title");
            assertThatThrownBy(() -> command(restarted, hashes, "save-1", changedSave))
                    .hasMessage("DRAFT_REQUEST_CONFLICT");
            verify(transport, times(4)).exchange(anyString(), anyString(), anyString(), eq(SESSION), any());
            verify(stream).publish(argThat(event -> "supervisor.draft.failed".equals(event.eventType())));
        } finally {
            db.shutdown();
        }
    }

    @Test
    void replayCannotRestoreAnExpiredOrReplacedApproval() throws Exception {
        var db = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2)
                .addScript("classpath:workflow/supervised-draft-fixture.sql").build();
        try {
            var jdbc = new JdbcTemplate(db);
            var store = new SupervisedDraftStore(jdbc, json, new DataSourceTransactionManager(db));
            var hashes = new OrchestrationStore(jdbc, json);
            var coordinator = new SupervisedDraftCoordinator(store, hashes, json, transport, stream, clock);
            when(transport.configured()).thenReturn(true);
            var submit = json.readTree("""
                    {"type":"SUBMIT","draft":{"contentId":"mwd-1","revision":1,"contentHash":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"},"selectedAssets":[]}
                    """);
            var draft = json.createObjectNode().put("title", "Original revision");
            draft.set("ref", submit.path("draft"));
            var newerDraft = json.createObjectNode().put("title", "Newer revision");
            newerDraft.putObject("ref").put("revision", 2);
            var receipt = json.createObjectNode().put("runId", RUN).put("sessionId", SESSION)
                    .put("status", "WAITING_HUMAN").put("approvalId", "old-approval");
            receipt.set("draft", draft);
            var recover = json.createObjectNode().put("type", "RECOVER");
            long now = clock.millis();
            store.atomic(() -> {
                store.register(RUN, ACTOR, SESSION, now);
                var row = store.find(ACTOR, RUN, true);
                var state = new SupervisedDraftStore.State("WAITING_HUMAN", draft, null, null, null, null,
                        null, "old-approval", now - 1, null);
                store.insertReceipt(RUN, "submit-1", hashes.hash(hashes.json(submit)), WRITE);
                store.claim(row, "submit-1", state, "lease-1", now + 1000, now);
                store.finish(RUN, "submit-1", "lease-1", state, receipt, null, now);
                return null;
            });
            var expired = command(coordinator, hashes, "submit-1", recover);
            assertThat(expired.path("status").textValue()).isEqualTo("APPROVAL_EXPIRED");
            assertThat(expired.has("approvalId")).isFalse();
            assertThat(expired.path("draft")).isEqualTo(draft);
            String review = "marketing.draft.review.own";
            store.atomic(() -> {
                var row = store.find(ACTOR, RUN, true);
                var state = new SupervisedDraftStore.State("WAITING_HUMAN", newerDraft, null, null, null, null,
                        null, "new-approval", now + 1000, null);
                var newerReceipt = receipt.deepCopy().put("approvalId", "new-approval");
                newerReceipt.set("draft", newerDraft);
                store.insertReceipt(RUN, "decision-2", "a".repeat(64), review);
                store.claim(row, "decision-2", state, "lease-2", now + 1000, now);
                store.finish(RUN, "decision-2", "lease-2", state, newerReceipt, null, now);
                return null;
            });
            try (var ignored = AgentAuthorizationScope.open(reader(WRITE, LISTING_READ))) {
                assertThat(coordinator.recoveryOperation(ACTOR, RUN, SESSION, "submit-1")).isEqualTo(WRITE);
                assertThat(coordinator.recoveryOperation("99", RUN, SESSION, "submit-1")).isNull();
                assertThat(coordinator.recoveryOperation(ACTOR, RUN, "other-session", "submit-1")).isNull();
                assertThatThrownBy(() -> coordinator.recoveryOperation(ACTOR, RUN, SESSION, "decision-2"))
                        .isInstanceOfSatisfying(AuthzException.class, e -> assertThat(e.code()).isEqualTo(AuthzErrorCode.PERMISSION_DENIED));
            }
            assertThatThrownBy(() -> command(coordinator, hashes, "decision-2", recover))
                    .isInstanceOfSatisfying(AuthzException.class, e -> assertThat(e.code()).isEqualTo(AuthzErrorCode.PERMISSION_DENIED));
            var current = command(coordinator, hashes, "decision-2", recover, review);
            assertThat(current.path("approvalId").textValue()).isEqualTo("new-approval");
            var historical = command(coordinator, hashes, "submit-1", recover);
            assertThat(historical.path("status").textValue()).isEqualTo("FAILED");
            assertThat(historical.at("/failure/code").textValue()).isEqualTo("DRAFT_APPROVAL_NOT_CURRENT");
            assertThat(historical.has("approvalId")).isFalse();
            assertThat(historical.path("draft")).isEqualTo(draft);
            assertThat(command(coordinator, hashes, "submit-1", submit)).isEqualTo(historical);
            assertThat(view(coordinator, ACTOR, WRITE)).isEqualTo(current);
            verify(transport, never()).exchange(anyString(), anyString(), anyString(), anyString(), any());
            verifyNoInteractions(stream);
        } finally {
            db.shutdown();
        }
    }

    @Test
    void recentFiltersOwnerBeforePagingAndProjectsOnlySafeCurrentSummaries() throws Exception {
        var db = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2)
                .addScript("classpath:workflow/supervised-draft-fixture.sql").build();
        try {
            var jdbc = new JdbcTemplate(db);
            var store = new SupervisedDraftStore(jdbc, json, new DataSourceTransactionManager(db));
            var coordinator = new SupervisedDraftCoordinator(store, new OrchestrationStore(jdbc, json), json, transport, stream, clock);
            long now = clock.millis();
            var draft = json.readTree("""
                    {"title":"Saved title","body":"private text","ref":{"revision":2},"listingSnapshot":{"listingRef":{"sourceId":"21"}}}
                    """);
            store.atomic(() -> {
                store.register("foreign", "99", SESSION, now + 1000);
                store.register("run-z", ACTOR, SESSION, now);
                store.register("run-a", ACTOR, SESSION, now);
                store.register("older", ACTOR, SESSION, now - 1000);
                var row = store.find(ACTOR, "run-a", true);
                var state = new SupervisedDraftStore.State("WAITING_HUMAN", draft, null, null, null, null,
                        null, "private-approval", now - 1, null);
                store.insertReceipt("run-a", "private-request", "a".repeat(64), WRITE);
                store.claim(row, "private-request", state, "fixture-lease", now + 1000, now);
                store.finish("run-a", "private-request", "fixture-lease", state, json.createObjectNode(), null, now);
                return null;
            });
            try (var ignored = AgentAuthorizationScope.open(reader(WRITE))) {
                var first = coordinator.recent(ACTOR, 1, 2);
                assertThat(first).extracting(item -> item.path("runId").asText()).containsExactly("run-a", "run-z", "older");
                assertThat(first.get(0)).isEqualTo(json.createObjectNode().put("runId", "run-a")
                        .put("status", "APPROVAL_EXPIRED").put("updatedAt", clock.instant().toString())
                        .put("title", "Saved title").put("revision", 2));
                assertThat(coordinator.recent(ACTOR, 2, 2)).extracting(item -> item.path("runId").asText()).containsExactly("older");
            }
            try (var ignored = AgentAuthorizationScope.open(reader("marketing.draft.review.own"))) {
                assertThat(coordinator.recent("99", 1, 50)).extracting(item -> item.path("runId").asText()).containsExactly("foreign");
            }
            try (var ignored = AgentAuthorizationScope.open(reader(LISTING_READ))) {
                org.assertj.core.api.Assertions.assertThatThrownBy(() -> coordinator.recent(ACTOR, 1, 20))
                        .isInstanceOf(com.bkanent.common.authz.AuthzException.class);
            }
            verifyNoInteractions(transport, stream);
        } finally {
            db.shutdown();
        }
    }

    @Test
    void recoveryKeepsCommittedPriceRevisionEvenIfItsReviewHasExpired() throws Exception {
        var db = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2)
                .addScript("classpath:workflow/supervised-draft-fixture.sql").build();
        try {
            var jdbc = new JdbcTemplate(db);
            var store = new SupervisedDraftStore(jdbc, json, new DataSourceTransactionManager(db));
            var hashes = new OrchestrationStore(jdbc, json);
            var coordinator = new SupervisedDraftCoordinator(store, hashes, json, transport, stream, clock);
            when(transport.configured()).thenReturn(true);
            var oldDraft = json.readTree("""
                    {"ref":{"contentId":"mwd-1","revision":1,"contentHash":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"},
                     "listingSnapshot":{"listingRef":{"sourceSystem":"legacy-local","sourceId":"21"},"sourceRevision":"listing-v1",
                     "contentHash":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","status":"ON_SALE",
                     "askingPrice":{"amount":"3000000.00","currency":"CNY"},"observedAt":"2026-12-03T08:00:00Z"},
                     "title":"Before","body":"Previous price","assetRefs":[],"assetHash":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}
                    """);
            var newDraft = (com.fasterxml.jackson.databind.node.ObjectNode) oldDraft.deepCopy();
            newDraft.put("title", "Updated").put("body", "Updated price");
            ((com.fasterxml.jackson.databind.node.ObjectNode) newDraft.path("ref")).put("revision", 2).put("contentHash", "b".repeat(64));
            var decision = json.readTree("""
                    {"decision":"UPDATE_DRAFT_PRICE","answers":{"title":"Updated","body":"Updated price"}}
                    """);
            var root = json.createObjectNode().put("action", "marketing.draft.submit").put("messageId", "submit-old");
            var resume = json.readTree("""
                    {"schemaVersion":"1.0","contractVersion":"1.0","kind":"RESUME_DOMAIN","targetAgent":"marketing-agent",
                     "sourceAgent":"supervisor","action":"marketing.draft.submit","workflowId":"draft-run","messageId":"resume-old",
                     "inReplyTo":"wait-old","sentAt":"2026-12-03T08:00:00Z","payload":{"agentTaskId":"submit-old","dependencyId":"old-listing",
                     "outcome":{"messageId":"listing-result","status":"SUCCEEDED","payload":{"status":"AVAILABLE","snapshot":{
                     "listingId":"21","listingVersion":"listing-v2","contentHash":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                     "listingStatus":"ON_SALE","askingPriceYuan":"3200000.00","observedAt":"2026-12-03T08:00:00Z",
                     "facts":{"title":"House","layout":"Two bedrooms","areaSquareMetres":"80"}}}}}}
                    """);
            String fingerprint = new com.bkanent.common.a2a.workflow.WorkflowContractRegistry()
                    .fingerprint("marketing-agent", "marketing.draft.submit", "1.0");
            long now = clock.millis();
            store.atomic(() -> {
                store.register(RUN, ACTOR, SESSION, now);
                var row = store.find(ACTOR, RUN, true);
                var state = new SupervisedDraftStore.State("RECOVERY_REQUIRED", oldDraft, null,
                        new SupervisedDraftStore.Call(resume, null, decision), root, fingerprint, null, null, null, null);
                store.insertReceipt(RUN, "lost-decision", "a".repeat(64), "marketing.draft.review.own");
                store.claim(row, "lost-decision", state, "fixture-lease", now + 1000, now);
                store.release(RUN, "fixture-lease");
                return null;
            });
            when(transport.exchange(eq("marketing-agent"), anyString(), anyString(), eq(SESSION), any())).thenAnswer(call -> {
                JsonNode outgoing = call.getArgument(4);
                boolean replay = "RESUME_DOMAIN".equals(outgoing.path("kind").asText());
                if (replay) assertThat(outgoing).isEqualTo(resume);
                else assertThat(outgoing.at("/payload/draft")).isEqualTo(newDraft.path("ref"));
                var response = json.createObjectNode().put("schemaVersion", "1.0").put("contractVersion", "1.0")
                        .put("kind", "RESULT").put("messageId", replay ? "expired-review" : "fresh-review")
                        .put("workflowId", RUN).put("inReplyTo", outgoing.path("messageId").asText())
                        .put("sentAt", clock.instant().toString()).put("sourceAgent", "marketing-agent").put("targetAgent", "supervisor")
                        .put("action", "marketing.draft.submit").put("status", "WAITING_HUMAN");
                var payload = response.putObject("payload").put("challengeId", replay ? "old-challenge" : "new-challenge")
                        .put("humanAction", "marketing.review-draft").put("expiresAt", Instant.ofEpochMilli(now + (replay ? -1 : 1000)).toString());
                payload.putObject("subject").put("resourceType", "marketing-draft").put("resourceId", "mwd-1").put("revision", "2");
                payload.putArray("allowedDecisions").add("APPROVE");
                payload.putObject("view").set("draft", newDraft);
                return response;
            });
            var result = command(coordinator, hashes, "lost-decision", json.createObjectNode().put("type", "RECOVER"), "marketing.draft.review.own");
            assertThat(result.at("/failure/code").textValue()).isEqualTo("DRAFT_APPROVAL_EXPIRED");
            assertThat(result.at("/draft/ref/revision").intValue()).isEqualTo(2);
            assertThat(result.has("approvalId")).isFalse();
            assertThat(view(coordinator, ACTOR, WRITE).at("/draft/ref/revision").intValue()).isEqualTo(2);
            try (var ignored = AgentAuthorizationScope.open(reader(WRITE))) {
                assertThat(coordinator.recent(ACTOR, 1, 20).get(0).path("revision").intValue()).isEqualTo(2);
            }
            var submit = json.createObjectNode().put("type", "SUBMIT");
            submit.set("draft", newDraft.path("ref"));
            submit.putArray("selectedAssets");
            assertThat(command(coordinator, hashes, "submit-new", submit).path("status").textValue()).isEqualTo("WAITING_HUMAN");
        } finally {
            db.shutdown();
        }
    }

    private JsonNode view(SupervisedDraftCoordinator coordinator, String actor, String... operations) throws Exception {
        try (var ignored = AgentAuthorizationScope.open(reader(operations))) {
            return coordinator.get(actor, RUN);
        }
    }

    private AgentAuthorizationScope.Entry reader(String... operations) {
        var entry = mock(AgentAuthorizationScope.Entry.class);
        var session = mock(AuthorizationSession.class);
        var context = mock(AuthorizationContext.class);
        when(entry.session()).thenReturn(session);
        when(session.context()).thenReturn(context);
        when(context.allowedOperations()).thenReturn(List.of(operations));
        return entry;
    }

    private JsonNode command(SupervisedDraftCoordinator coordinator, OrchestrationStore hashes, String id, JsonNode command) throws Exception {
        return command(coordinator, hashes, id, command, WRITE);
    }

    private JsonNode command(SupervisedDraftCoordinator coordinator, OrchestrationStore hashes, String id, JsonNode command,
                             String operation) throws Exception {
        var entry = mock(AgentAuthorizationScope.Entry.class);
        var session = mock(AuthorizationSession.class);
        var context = mock(AuthorizationContext.class);
        var binding = mock(ExecutionBinding.class);
        when(entry.session()).thenReturn(session);
        when(session.context()).thenReturn(context);
        when(context.allowedOperations()).thenReturn(List.of(operation, LISTING_READ));
        when(context.runId()).thenReturn(RUN);
        when(context.sessionId()).thenReturn(SESSION);
        String digest = hashes.hash(hashes.json(Map.of("kind", "supervised-marketing-draft-command-v1", "actor", ACTOR,
                "runId", RUN, "sessionId", SESSION, "requestId", id, "command", command)));
        when(binding.executionHash()).thenReturn(digest);
        when(entry.executionBinding()).thenReturn(binding);
        try (var ignored = AgentAuthorizationScope.open(entry)) {
            return coordinator.command(ACTOR, RUN, SESSION, id, command);
        }
    }
}
