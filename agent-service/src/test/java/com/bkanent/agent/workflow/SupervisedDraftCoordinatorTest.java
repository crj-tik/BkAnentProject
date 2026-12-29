package com.bkanent.agent.workflow;

import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.agent.client.SupervisedWorkflowTransport;
import com.bkanent.agent.orchestration.OrchestrationStore;
import com.bkanent.agent.stream.SessionStreamService;
import com.bkanent.common.a2a.workflow.WorkflowContractRegistry;
import com.bkanent.common.authz.AuthorizationContext;
import com.bkanent.common.authz.AuthorizationSession;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.ExecutionBinding;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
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
    private static final String REVIEW = "marketing.draft.review.own";
    private static final String REFRESH = "marketing.draft.refresh-images";
    private static final String ACTOR = "42";
    private static final String RUN = "draft-run";
    private static final String SESSION = "draft-session";
    private static final String LISTING_READ = "listing.read";
    private final ObjectMapper json = new ObjectMapper();
    private final SupervisedWorkflowTransport transport = mock(SupervisedWorkflowTransport.class);
    private final SessionStreamService stream = mock(SessionStreamService.class);
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-03T09:00:00Z"), ZoneOffset.UTC);

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void publicationRecoveryUsesTheOriginalVersionAndKeepsListingOnLegacy(boolean startsOn2) throws Exception {
        var db = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2)
                .addScript("classpath:workflow/supervised-draft-fixture.sql").build();
        try {
            var jdbc = new JdbcTemplate(db);
            var store = new SupervisedDraftStore(jdbc, json, new DataSourceTransactionManager(db));
            var hashes = new OrchestrationStore(jdbc, json);
            var draft = draftFixture();
            seedImageDraft(store, "APPROVED", draft, null);
            when(transport.configured()).thenReturn(true);
            String version = startsOn2 ? "2.0" : "1.0";
            var original = new AtomicReference<JsonNode>();
            var originalTask = new AtomicReference<String>();
            when(transport.exchange(anyString(), anyString(), anyString(), eq(SESSION), any())).thenAnswer(call -> {
                String target=call.getArgument(0);
                JsonNode outbound=call.getArgument(4);
                var response=resultFor(outbound).put("contractVersion", outbound.path("contractVersion").textValue());
                if ("listing-agent".equals(target)) {
                    assertThat(outbound.path("contractVersion").textValue()).isEqualTo("1.0");
                    response.put("status","SUCCEEDED").putObject("payload").put("status","UNAVAILABLE");
                } else if ("REQUEST".equals(outbound.path("kind").textValue())) {
                    assertThat(outbound.path("contractVersion").textValue()).isEqualTo(version);
                    String ref=startsOn2?"reviewedDraft":"draft";
                    assertThat(outbound.path("payload").path(ref)).isEqualTo(draft.path("ref"));
                    assertThat(outbound.path("payload").has(startsOn2?"draft":"reviewedDraft")).isFalse();
                    if (original.compareAndSet(null,outbound.deepCopy())) {
                        originalTask.set(call.getArgument(2));
                        throw new SupervisedWorkflowTransport.TransportException();
                    }
                    assertThat(outbound).isEqualTo(original.get());
                    assertThat(call.getArgument(2,String.class)).isNotEqualTo(originalTask.get());
                    listingWait(response,draft.at("/listingSnapshot/listingRef"),"MARKETING_DRAFT_CONFIRM");
                } else {
                    assertThat(outbound.path("contractVersion").textValue()).isEqualTo(version);
                    assertThat(outbound.at("/payload/agentTaskId")).isEqualTo(original.get().path("messageId"));
                    response.put("status","FAILED").putObject("payload").put("code","DRAFT_LISTING_UNAVAILABLE")
                            .put("message","Not available").put("recovery","NONE");
                }
                return response;
            });
            var first=new SupervisedDraftCoordinator(store,hashes,json,transport,stream,clock);
            org.springframework.test.util.ReflectionTestUtils.setField(first,"publicationApplicationV2",true);
            org.springframework.test.util.ReflectionTestUtils.setField(first,"publicationContract2",startsOn2);
            var submit=json.createObjectNode().put("type","APPLY_PUBLICATION").put("channel","XIAOHONGSHU")
                    .put("targetRef","42a94e6d-6db3-46b6-88a4-6d7c2fc87c29");
            submit.set("draft",draft.path("ref"));
            assertThat(command(first,hashes,"same-application",submit).path("status").asText()).isEqualTo("RECOVERY_REQUIRED");
            var recovery=json.createObjectNode().put("type","RECOVER");
            if (startsOn2) {
                var disabled=new SupervisedDraftCoordinator(store,hashes,json,transport,stream,clock);
                assertThatThrownBy(()->command(disabled,hashes,"same-application",recovery))
                        .isInstanceOf(IllegalStateException.class).hasMessage("CAPABILITY_VERSION_CHANGED");
                verify(transport,times(1)).exchange(anyString(),anyString(),anyString(),eq(SESSION),any());
            }
            var restarted=new SupervisedDraftCoordinator(store,hashes,json,transport,stream,clock);
            org.springframework.test.util.ReflectionTestUtils.setField(restarted,"publicationContract2",true);
            var receipt=command(restarted,hashes,"same-application",recovery);
            assertThat(receipt.at("/failure/code").asText()).isEqualTo("DRAFT_LISTING_UNAVAILABLE");
            assertThat(command(restarted,hashes,"same-application",recovery)).isEqualTo(receipt);
            verify(transport,times(4)).exchange(anyString(),anyString(),anyString(),eq(SESSION),any());
        } finally {
            db.shutdown();
        }
    }

    @Test
    void publicationRightsReturnKeepsOriginalAssetsAndEmitsOnlyDurableSavedEvent() throws Exception {
        var db=new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2)
                .addScript("classpath:workflow/supervised-draft-fixture.sql").build();
        try{
            var jdbc=new JdbcTemplate(db);
            var store=new SupervisedDraftStore(jdbc,json,new DataSourceTransactionManager(db));
            var hashes=new OrchestrationStore(jdbc,json);
            var original=draftFixture();
            seedImageDraft(store,"APPROVED",original,null);
            var working=original.deepCopy();
            ((ObjectNode)working.path("ref")).put("revision",2).put("contentHash","b".repeat(64));
            String material="3b648e15-ceb1-4d00-a375-14454bcfcc1b";
            var bus=new com.bkanent.agent.stream.InMemorySessionEventBus();
            var audit=mock(com.bkanent.agent.stream.SessionEventAuditService.class);
            when(audit.recordAndEnrich(any())).thenAnswer(call->call.getArgument(0));
            var actualStream=new com.bkanent.agent.stream.InMemorySessionStreamService(
                    new com.bkanent.agent.stream.LocalSessionEventBus(bus),bus,audit);
            var events=new java.util.ArrayList<com.bkanent.common.agent.SessionStreamEvent>();
            var unrelated=new java.util.ArrayList<com.bkanent.common.agent.SessionStreamEvent>();
            bus.register(SESSION,"fixture-subscriber",events::add);
            bus.register("other-session","fixture-subscriber",unrelated::add);
            when(transport.configured()).thenReturn(true);
            when(transport.exchange(anyString(),anyString(),anyString(),eq(SESSION),any())).thenAnswer(call->{
                String target=call.getArgument(0);
                JsonNode outbound=call.getArgument(4);
                var response=resultFor(outbound).put("contractVersion",outbound.path("contractVersion").textValue());
                if("listing-agent".equals(target)){
                    response.put("status","SUCCEEDED").putObject("payload").put("status","UNAVAILABLE");
                }else if("REQUEST".equals(outbound.path("kind").textValue())){
                    assertThat(outbound.path("contractVersion").textValue()).isEqualTo("2.0");
                    assertThat(outbound.at("/payload/reviewedDraft")).isEqualTo(original.path("ref"));
                    listingWait(response,original.at("/listingSnapshot/listingRef"),"MARKETING_DRAFT_CONFIRM");
                }else{
                    var payload=response.put("status","SUCCEEDED").putObject("payload").put("state","RETURNED_TO_DRAFT");
                    payload.putArray("unauthorizedMaterialIds").add(material);
                    payload.set("workingDraft",working);
                }
                return response;
            });
            var coordinator=new SupervisedDraftCoordinator(store,hashes,json,transport,actualStream,clock);
            org.springframework.test.util.ReflectionTestUtils.setField(coordinator,"publicationApplicationV2",true);
            org.springframework.test.util.ReflectionTestUtils.setField(coordinator,"publicationContract2",true);
            var submit=json.createObjectNode().put("type","APPLY_PUBLICATION").put("channel","XIAOHONGSHU")
                    .put("targetRef","42a94e6d-6db3-46b6-88a4-6d7c2fc87c29");
            submit.set("draft",original.path("ref"));
            var receipt=command(coordinator,hashes,"returned-publication",submit);
            assertThat(receipt.path("status").asText()).isEqualTo("SAVED");
            assertThat(receipt.path("draft")).isEqualTo(working);
            assertThat(receipt.at("/publicationApplication/state").asText()).isEqualTo("RETURNED_TO_DRAFT");
            assertThat(receipt.at("/publicationApplication/unauthorizedMaterialIds/0").asText()).isEqualTo(material);
            assertThat(receipt.at("/publicationApplication/accepted").isMissingNode()).isTrue();
            assertThat(events).hasSize(1);
            var event=events.get(0);
            assertThat(event.eventType()).isEqualTo("supervisor.draft.saved");
            assertThat(event.metadata()).containsExactlyEntriesOf(Map.of("status","SAVED"));
            assertThat(event.terminal()).isTrue();
            assertThat(event.sessionId()).isEqualTo(SESSION);
            assertThat(event.taskId()).isEqualTo(RUN);
            assertThat(unrelated).isEmpty();
            var restarted=new SupervisedDraftCoordinator(store,hashes,json,transport,actualStream,clock);
            org.springframework.test.util.ReflectionTestUtils.setField(restarted,"publicationContract2",true);
            assertThat(command(restarted,hashes,"returned-publication",submit)).isEqualTo(receipt);
            assertThat(events).hasSize(1);
            verify(transport,times(3)).exchange(anyString(),anyString(),anyString(),eq(SESSION),any());
            verify(audit).recordAndEnrich(event);
            System.out.println("PUBLICATION_RIGHTS_RETURN_DURABLE_SAVED_LOCAL_STREAM_ONCE_OK");
        }finally{db.shutdown();}
    }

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
            try (var ignored = AgentAuthorizationScope.open(reader(WRITE, LISTING_READ))) {
                var expected = json.createObjectNode().put("runId", RUN).put("status", "RECOVERY_REQUIRED")
                        .put("updatedAt", clock.instant().toString());
                assertThat(restarted.recoverable(ACTOR, 1, 10)).containsExactly(expected);
                assertThat(restarted.recoverable(ACTOR, 1, 10)).containsExactly(expected);
            }
            try (var ignored = AgentAuthorizationScope.open(reader("marketing.draft.review.own", LISTING_READ))) {
                assertThat(restarted.recoverable(ACTOR, 1, 10)).isEmpty();
            }
            store.atomic(() -> {
                var row = store.find(ACTOR, RUN, true);
                long now = clock.millis();
                store.claim(row, "save-1", row.state(), "fixture-lease", now + 1000, now);
                return null;
            });
            assertThat(view(restarted, ACTOR, WRITE, LISTING_READ).has("recoveryRequestId")).isFalse();
            try (var ignored = AgentAuthorizationScope.open(reader(WRITE, LISTING_READ))) {
                assertThat(restarted.recoverable(ACTOR, 1, 10)).isEmpty();
            }
            store.release(RUN, "fixture-lease");
            var recover = json.createObjectNode().put("type", "RECOVER");
            try (var ignored = AgentAuthorizationScope.open(reader(WRITE, LISTING_READ))) {
                assertThat(restarted.recoveryOperation(ACTOR, RUN, SESSION, "save-1")).isEqualTo(WRITE);
                assertThat(restarted.recoveryOperation(ACTOR, RUN, SESSION, "wrong-1")).isNull();
            }
            var recovered = command(restarted, hashes, "save-1", recover);
            try (var ignored = AgentAuthorizationScope.open(reader(WRITE, LISTING_READ))) {
                assertThat(restarted.recoverable(ACTOR, 1, 10)).isEmpty();
            }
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

    @ParameterizedTest
    @CsvSource({"true,false,exact", "false,false,exact", "true,true,exact", "false,true,exact",
            "true,true,account", "true,true,binding", "true,true,missing"})
    void imageReviewOnlyAcceptsExactSelectedVersionsAndLicensedTarget(boolean matches, boolean licensed, String targetCase) throws Exception {
        var db = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2)
                .addScript("classpath:workflow/supervised-draft-fixture.sql").build();
        try {
            var jdbc = new JdbcTemplate(db);
            var store = new SupervisedDraftStore(jdbc, json, new DataSourceTransactionManager(db));
            var hashes = new OrchestrationStore(jdbc, json);
            var coordinator = new SupervisedDraftCoordinator(store, hashes, json, transport, stream, clock);
            var draft = draftFixture();
            long now = clock.millis();
            store.atomic(() -> {
                store.register(RUN, ACTOR, SESSION, now);
                var row = store.find(ACTOR, RUN, true);
                var state = new SupervisedDraftStore.State("SAVED", draft, null, null, null, null, null, null, null, null);
                store.insertReceipt(RUN, "fixture-save", "a".repeat(64), WRITE);
                store.claim(row, "fixture-save", state, "fixture-lease", now + 1000, now);
                store.finish(RUN, "fixture-save", "fixture-lease", state, json.createObjectNode(), null, now);
                return null;
            });
            var input = json.createObjectNode().put("type", licensed ? "SUBMIT_WITH_LICENSED_IMAGES" : "SUBMIT_WITH_IMAGES");
            input.set("draft", draft.path("ref"));
            input.putArray("selectedAssets").addObject().put("assetId", "3b648e15-ceb1-4d00-a375-14454bcfcc1b")
                    .put("version", 1).put("contentHash", "b".repeat(64));
            if (licensed) input.putObject("publicationTarget").put("accountId", "21").put("bindingVersion", 1);
            var frozen = draft.deepCopy();
            ((ObjectNode) frozen.path("ref")).put("revision", 2).put("contentHash", "c".repeat(64));
            frozen.set("assetRefs", input.path("selectedAssets").deepCopy());
            if (!matches) ((ObjectNode) frozen.at("/assetRefs/0")).put("version", 2);
            when(transport.configured()).thenReturn(true);
            when(transport.exchange(eq("marketing-agent"), eq(WRITE), anyString(), eq(SESSION), any())).thenAnswer(call -> {
                JsonNode outbound = call.getArgument(4);
                assertThat(outbound.path("action").textValue()).isEqualTo(licensed
                        ? "marketing.draft.submit-with-licensed-images" : "marketing.draft.submit-with-images");
                assertThat(outbound.at("/payload/publicationTarget")).isEqualTo(input.path("publicationTarget"));
                var response = resultFor(outbound);
                var view = reviewWait(response, frozen.path("ref"), "marketing.review-draft", "APPROVE");
                view.set("draft", frozen);
                if (licensed && !"missing".equals(targetCase)) {
                    var target = (ObjectNode) input.path("publicationTarget").deepCopy();
                    if ("account".equals(targetCase)) target.put("accountId", "22");
                    if ("binding".equals(targetCase)) target.put("bindingVersion", 2);
                    view.set("publicationTarget", target);
                }
                return response;
            });
            var result = command(coordinator, hashes, "submit-images", input);
            boolean accepted = matches && "exact".equals(targetCase);
            if (accepted) assertThat(result.path("status").asText()).isEqualTo("WAITING_HUMAN");
            else assertRecovery(result);
            assertThat(result.hasNonNull("approvalId")).isEqualTo(accepted);
            assertThat(result.path("draft")).isEqualTo(accepted ? frozen : draft);
        } finally {
            db.shutdown();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"source", "title", "version", "hash", "observedAt", "price", "unavailable"})
    void saveRecoveryRequiresMatchingPersistedListingProjection(String difference) throws Exception {
        var db = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2)
                .addScript("classpath:workflow/supervised-draft-fixture.sql").build();
        try {
            var jdbc = new JdbcTemplate(db);
            var store = new SupervisedDraftStore(jdbc, json, new DataSourceTransactionManager(db));
            var hashes = new OrchestrationStore(jdbc, json);
            var coordinator = new SupervisedDraftCoordinator(store, hashes, json, transport, stream, clock);
            var draft = draftFixture();
            var returned = draft.deepCopy();
            var snapshot = (ObjectNode) returned.path("listingSnapshot");
            switch (difference) {
                case "source" -> ((ObjectNode) snapshot.path("listingRef")).put("sourceId", "22");
                case "title" -> returned.put("title", "Uncorrelated title");
                case "version" -> snapshot.put("sourceRevision", "unrelated-version");
                case "hash" -> snapshot.put("contentHash", "f".repeat(64));
                case "observedAt" -> snapshot.put("observedAt", "2026-12-03T08:30:00Z");
                case "price" -> ((ObjectNode) snapshot.path("askingPrice")).put("amount", "1.00");
                case "unavailable" -> { }
                default -> throw new AssertionError(difference);
            }
            var resume = new AtomicReference<JsonNode>();
            when(transport.configured()).thenReturn(true);
            when(transport.exchange(anyString(), anyString(), anyString(), eq(SESSION), any())).thenAnswer(call -> {
                JsonNode outbound = call.getArgument(4);
                var response = resultFor(outbound);
                if ("listing-agent".equals(outbound.path("targetAgent").asText())) {
                    var outcome = response.put("status", "SUCCEEDED").putObject("payload");
                    if ("unavailable".equals(difference)) outcome.put("status", "UNAVAILABLE");
                    else outcome.put("status", "AVAILABLE").set("snapshot", listingFixture("listing-v1", "3000000"));
                } else if ("REQUEST".equals(outbound.path("kind").asText())) {
                    listingWait(response, draft.at("/listingSnapshot/listingRef"), "MARKETING_DRAFT_CREATE");
                } else {
                    assertThat(store.find(ACTOR, RUN, false).state().call().request()).isEqualTo(outbound);
                    if (resume.compareAndSet(null, outbound)) response.put("status", "SUCCEEDED").set("payload", returned);
                    else {
                        assertThat(outbound).isEqualTo(resume.get());
                        response.put("status", "SUCCEEDED").set("payload", draft);
                    }
                }
                return response;
            });
            var save = json.createObjectNode().put("type", "SAVE").put("title", "Before").put("body", "Previous price");
            save.set("listingRef", draft.at("/listingSnapshot/listingRef"));
            var result = command(coordinator, hashes, "save-projection", save);
            assertRecovery(result);
            assertThat(result.has("draft")).isFalse();
            assertThat(store.receipt(RUN, "save-projection").result()).isNull();
            verifyNoInteractions(stream);
            if (!"unavailable".equals(difference)) {
                var restarted = new SupervisedDraftCoordinator(store, hashes, json, transport, stream, clock);
                var recovered = command(restarted, hashes, "save-projection", json.createObjectNode().put("type", "RECOVER"));
                assertThat(recovered.path("status").asText()).isEqualTo("SAVED");
                assertThat(recovered.path("draft")).isEqualTo(draft);
                verify(transport, times(4)).exchange(anyString(), anyString(), anyString(), eq(SESSION), any());
                verify(stream).publish(argThat(event -> "supervisor.draft.saved".equals(event.eventType())));
            }
        } finally {
            db.shutdown();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"current-price", "draft-price", "mismatched-keep-version", "matching-keep-version"})
    void priceReviewAndKeepDecisionRequireCorrelatedListingEvidence(String scenario) throws Exception {
        var db = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2)
                .addScript("classpath:workflow/supervised-draft-fixture.sql").build();
        try {
            var jdbc = new JdbcTemplate(db);
            var store = new SupervisedDraftStore(jdbc, json, new DataSourceTransactionManager(db));
            var hashes = new OrchestrationStore(jdbc, json);
            var coordinator = new SupervisedDraftCoordinator(store, hashes, json, transport, stream, clock);
            var draft = draftFixture();
            JsonNode listingRef = draft.at("/listingSnapshot/listingRef");
            long now = clock.millis();
            store.atomic(() -> {
                store.register(RUN, ACTOR, SESSION, now);
                var row = store.find(ACTOR, RUN, true);
                var state = new SupervisedDraftStore.State("SAVED", draft, null, null, null, null, null, null, null, null);
                store.insertReceipt(RUN, "fixture-save", "a".repeat(64), WRITE);
                store.claim(row, "fixture-save", state, "fixture-lease", now + 1000, now);
                store.finish(RUN, "fixture-save", "fixture-lease", state, json.createObjectNode(), null, now);
                return null;
            });
            var originalApproval = new AtomicReference<String>();
            var keepSent = new AtomicReference<Boolean>(false);
            var notice = ((ObjectNode) draft.path("listingSnapshot")).deepCopy().put("sourceRevision", "listing-v2");
            ((ObjectNode) notice.path("askingPrice")).put("amount", "current-price".equals(scenario) ? "3300000.00" : "3200000.00");
            when(transport.configured()).thenReturn(true);
            when(transport.exchange(anyString(), anyString(), anyString(), eq(SESSION), any())).thenAnswer(call -> {
                JsonNode outbound = call.getArgument(4);
                var response = resultFor(outbound);
                if ("listing-agent".equals(outbound.path("targetAgent").asText())) {
                    String version = keepSent.get() && "mismatched-keep-version".equals(scenario) ? "listing-v3" : "listing-v2";
                    var listing = listingFixture(version, "3200000");
                    if (keepSent.get()) listing.put("observedAt", "2026-12-03T08:30:00Z");
                    response.put("status", "SUCCEEDED").putObject("payload").put("status", "AVAILABLE").set("snapshot", listing);
                } else if ("REQUEST".equals(outbound.path("kind").asText())) {
                    reviewWait(response, draft.path("ref"), "marketing.review-draft", "APPROVE").set("draft", draft);
                } else if ("RESUME_HUMAN".equals(outbound.path("kind").asText())) {
                    if ("KEEP_DRAFT_PRICE".equals(outbound.at("/payload/decision").asText())) {
                        keepSent.set(true);
                        assertThat(outbound.path("payload").has("noticedSnapshot")).isFalse();
                    } else originalApproval.set(outbound.at("/payload/approvalId").asText());
                    listingWait(response, listingRef, "MARKETING_DRAFT_CONFIRM");
                } else if (keepSent.get()) {
                    var decision = store.find(ACTOR, RUN, false).state().call().humanDecision();
                    assertThat(decision.path("noticedSnapshot")).isEqualTo(notice);
                    response.put("status", "SUCCEEDED").putObject("payload").put("approvalId", originalApproval.get())
                            .put("approvedAt", clock.instant().toString()).set("draft", draft);
                } else {
                    var view = reviewWait(response, draft.path("ref"), "marketing.resolve-draft-price", "KEEP_DRAFT_PRICE");
                    view.set("draft", draft.path("ref"));
                    view.putObject("draftPrice").put("currency", "CNY")
                            .put("amount", "draft-price".equals(scenario) ? "3100000" : "3000000");
                    view.set("currentListingSnapshot", notice);
                }
                return response;
            });
            var submit = json.createObjectNode().put("type", "SUBMIT");
            submit.set("draft", draft.path("ref"));
            submit.putArray("selectedAssets");
            var waiting = command(coordinator, hashes, "submit", submit);
            assertThat(waiting.path("status").asText()).isEqualTo("WAITING_HUMAN");
            clearInvocations(stream);
            var price = decide(coordinator, hashes, "approve", waiting, "APPROVE");
            if (scenario.endsWith("price")) {
                assertRecovery(price);
                assertThat(price.path("draft")).isEqualTo(draft);
                verifyNoInteractions(stream);
                return;
            }
            assertThat(price.path("status").asText()).isEqualTo("WAITING_HUMAN");
            clearInvocations(stream);
            var kept = decide(coordinator, hashes, "keep", price, "KEEP_DRAFT_PRICE");
            assertThat(kept.path("draft")).isEqualTo(draft);
            if ("matching-keep-version".equals(scenario)) {
                assertThat(kept.path("status").asText()).isEqualTo("APPROVED");
                verify(stream).publish(argThat(event -> "supervisor.draft.approved".equals(event.eventType())));
            } else {
                assertRecovery(kept);
                assertThat(store.receipt(RUN, "keep").result()).isNull();
                verifyNoInteractions(stream);
            }
        } finally {
            db.shutdown();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"matching", "projection", "notice", "legacy"})
    void recoveryKeepsCommittedPriceRevisionEvenIfItsReviewHasExpired(String correlation) throws Exception {
        var db = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2)
                .addScript("classpath:workflow/supervised-draft-fixture.sql").build();
        try {
            var jdbc = new JdbcTemplate(db);
            var store = new SupervisedDraftStore(jdbc, json, new DataSourceTransactionManager(db));
            var hashes = new OrchestrationStore(jdbc, json);
            var coordinator = new SupervisedDraftCoordinator(store, hashes, json, transport, stream, clock);
            when(transport.configured()).thenReturn(true);
            var oldDraft = draftFixture();
            var newDraft = oldDraft.deepCopy().put("title", "Updated").put("body", "Updated price");
            ((ObjectNode) newDraft.path("ref")).put("revision", 2).put("contentHash", "b".repeat(64));
            var snapshot = (ObjectNode) newDraft.path("listingSnapshot");
            snapshot.put("sourceRevision", "listing-v2");
            ((ObjectNode) snapshot.path("askingPrice")).put("amount", "3200000.0");
            var decision = json.createObjectNode().put("decision", "UPDATE_DRAFT_PRICE");
            decision.putObject("answers").put("title", "Updated").put("body", "Updated price");
            if (!"legacy".equals(correlation)) {
                var noticed = snapshot.deepCopy().put("observedAt", "2026-12-03T07:00:00Z");
                if ("notice".equals(correlation)) noticed.put("sourceRevision", "listing-v3");
                decision.set("noticedSnapshot", noticed);
            }
            if ("projection".equals(correlation)) ((ObjectNode) snapshot.path("askingPrice")).put("amount", "3300000");
            // 模拟实际持久的旧信封版本；旧价复核与过期的分支不是缺版本分支。
            var root = json.createObjectNode().put("action", "marketing.draft.submit").put("messageId", "submit-old")
                    .put("contractVersion", "1.0");
            var resume = json.readTree("""
                    {"schemaVersion":"1.0","contractVersion":"1.0","kind":"RESUME_DOMAIN","targetAgent":"marketing-agent",
                     "sourceAgent":"supervisor","action":"marketing.draft.submit","workflowId":"draft-run","messageId":"resume-old",
                     "inReplyTo":"wait-old","sentAt":"2026-12-03T08:00:00Z","payload":{"agentTaskId":"submit-old","dependencyId":"old-listing",
                     "outcome":{"messageId":"listing-result","status":"SUCCEEDED","payload":{"status":"AVAILABLE","snapshot":{
                     "listingId":"21","listingVersion":"listing-v2","contentHash":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                     "listingStatus":"ON_SALE","askingPriceYuan":"3200000.00","observedAt":"2026-12-03T08:00:00Z",
                     "facts":{"title":"House","layout":"Two bedrooms","areaSquareMetres":"80"}}}}}}
                    """);
            String fingerprint = new WorkflowContractRegistry().fingerprint("marketing-agent", "marketing.draft.submit", "1.0");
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
            if (!"matching".equals(correlation)) {
                assertRecovery(result);
                assertThat(result.path("draft")).isEqualTo(oldDraft);
                assertThat(store.receipt(RUN, "lost-decision").result()).isNull();
                verifyNoInteractions(stream);
                return;
            }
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

    @ParameterizedTest
    @ValueSource(strings = {"APPROVED", "WAITING_HUMAN", "SAVED"})
    void imageRefreshPreservesNoOpStateAndAdoptsAWorkingSuccessorWithoutRepeatingApproval(String status) throws Exception {
        var db = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2)
                .addScript("classpath:workflow/supervised-draft-fixture.sql").build();
        try {
            var jdbc = new JdbcTemplate(db);
            var store = new SupervisedDraftStore(jdbc, json, new DataSourceTransactionManager(db));
            var hashes = new OrchestrationStore(jdbc, json);
            var coordinator = new SupervisedDraftCoordinator(store, hashes, json, transport, stream, clock);
            var draft = draftFixture();
            var successor = imageSuccessor(draft);
            var input = refreshCommand(draft);
            var approval = "WAITING_HUMAN".equals(status) ? "old-approval" : null;
            seedImageDraft(store, status, draft, approval);
            var oldView = view(coordinator, ACTOR, WRITE);
            var outcome = new AtomicReference<>("refusal");
            when(transport.marketingConfigured()).thenReturn(true);
            when(transport.exchange(eq("marketing-agent"), eq(WRITE), anyString(), eq(SESSION), any())).thenAnswer(call -> {
                JsonNode sent = call.getArgument(4);
                assertThat(sent.path("action").textValue()).isEqualTo(REFRESH);
                assertThat(sent.path("kind").textValue()).isEqualTo("REQUEST");
                assertThat(sent.path("payload")).isEqualTo(json.createObjectNode().set("draft", draft.path("ref")));
                var response = resultFor(sent);
                if ("refusal".equals(outcome.get())) {
                    response.put("status", "FAILED").putObject("payload").put("code", "DRAFT_IMAGE_REFRESH_ACCESS_DENIED")
                            .put("message", "Cannot refresh").put("recovery", "NONE");
                } else response.put("status", "SUCCEEDED").set("payload", "no-op".equals(outcome.get()) ? draft : successor);
                return response;
            });
            if ("APPROVED".equals(status)) {
                var legacySave = json.createObjectNode().put("type", "SAVE");
                legacySave.set("expectedDraft", draft.path("ref"));
                assertThatThrownBy(() -> command(coordinator, hashes, "legacy-save", legacySave)).hasMessage("DRAFT_NOT_EDITABLE");
            }
            var denied = commandWithPermissions(coordinator, hashes, "refusal", input, WRITE);
            assertThat(denied.at("/failure/code").textValue()).isEqualTo("DRAFT_IMAGE_REFRESH_ACCESS_DENIED");
            assertThat(view(coordinator, ACTOR, WRITE)).isEqualTo(oldView);
            outcome.set("no-op");
            var sameRevision = commandWithPermissions(coordinator, hashes, "no-op", input, WRITE);
            assertThat(sameRevision).isEqualTo(oldView);
            assertThat(view(coordinator, ACTOR, WRITE)).isEqualTo(oldView);
            verifyNoInteractions(stream);
            outcome.set("advance");
            var result = commandWithPermissions(coordinator, hashes, "advance", input, WRITE);
            assertThat(result.path("status").textValue()).isEqualTo("SAVED");
            assertThat(result.path("draft")).isEqualTo(successor);
            assertThat(result.has("approvalId")).isFalse();
            assertThat(view(coordinator, ACTOR, WRITE)).isEqualTo(result);
            verify(stream).publish(argThat(event -> "supervisor.draft.saved".equals(event.eventType())));
            if (approval != null) {
                var late = json.createObjectNode().put("type", "DECIDE").put("approvalId", approval).put("decision", "APPROVE");
                late.putObject("subject");
                late.putObject("answers");
                assertThatThrownBy(() -> command(coordinator, hashes, "late-approval", late, REVIEW))
                        .hasMessage("DRAFT_APPROVAL_NOT_CURRENT");
                assertThat(commandWithPermissions(coordinator, hashes, "no-op", input, WRITE).has("approvalId")).isFalse();
            }
            when(transport.marketingConfigured()).thenReturn(false);
            assertThat(commandWithPermissions(coordinator, hashes, "advance", input, WRITE)).isEqualTo(result);
            assertThatThrownBy(() -> commandWithPermissions(coordinator, hashes, "advance", input, REVIEW))
                    .isInstanceOfSatisfying(AuthzException.class, e -> assertThat(e.code()).isEqualTo(AuthzErrorCode.PERMISSION_DENIED));
            assertThatThrownBy(() -> commandWithPermissions(coordinator, hashes, "stale-ref", input, WRITE))
                    .hasMessage("DRAFT_REVISION_CHANGED");
            assertThat(commandWithPermissions(coordinator, hashes, "refusal", input, WRITE)).isEqualTo(denied);
            verify(transport, times(3)).exchange(eq("marketing-agent"), eq(WRITE), anyString(), eq(SESSION), any());
            verify(transport, never()).exchange(eq("listing-agent"), anyString(), anyString(), anyString(), any());
            verifyNoMoreInteractions(stream);
        } finally {
            db.shutdown();
        }
    }

    @Test
    void reopenRequiresAnUnchangedSuccessorAndNeverReinstatesThePriorApproval() throws Exception {
        var db = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2)
                .addScript("classpath:workflow/supervised-draft-fixture.sql").build();
        try {
            var jdbc = new JdbcTemplate(db);
            var store = new SupervisedDraftStore(jdbc, json, new DataSourceTransactionManager(db));
            var hashes = new OrchestrationStore(jdbc, json);
            var coordinator = new SupervisedDraftCoordinator(store, hashes, json, transport, stream, clock);
            var draft = draftFixture();
            seedImageDraft(store, "APPROVED", draft, null);
            var successor = draft.deepCopy().put("assetHash", "c".repeat(64));
            ((ObjectNode) successor.path("ref")).put("revision", 2).put("contentHash", "b".repeat(64));
            var input = refreshCommand(draft).put("reopenForReview", true);
            var first = new AtomicReference<JsonNode>();
            when(transport.marketingConfigured()).thenReturn(true);
            when(transport.exchange(eq("marketing-agent"), eq(WRITE), anyString(), eq(SESSION), any())).thenAnswer(call -> {
                JsonNode sent = call.getArgument(4);
                assertThat(sent.at("/payload/reopenForReview").booleanValue()).isTrue();
                var response = resultFor(sent).put("status", "SUCCEEDED");
                if (first.compareAndSet(null, sent)) return response.set("payload", draft);
                assertThat(sent).isEqualTo(first.get());
                return response.set("payload", successor);
            });
            assertRecovery(commandWithPermissions(coordinator, hashes, "reopen", input, WRITE));
            var restarted = new SupervisedDraftCoordinator(store, hashes, json, transport, stream, clock);
            var saved = commandWithPermissions(restarted, hashes, "reopen", input, WRITE);
            assertThat(saved.path("status").textValue()).isEqualTo("SAVED");
            assertThat(saved.path("draft")).isEqualTo(successor);
            assertThat(saved.has("approvalId")).isFalse();
            assertThat(commandWithPermissions(restarted, hashes, "reopen", input, WRITE)).isEqualTo(saved);
            assertThatThrownBy(() -> commandWithPermissions(restarted, hashes, "not-approved",
                    refreshCommand(successor).put("reopenForReview", true), WRITE)).hasMessage("DRAFT_NOT_EDITABLE");
            verify(transport, times(2)).exchange(eq("marketing-agent"), eq(WRITE), anyString(), eq(SESSION), any());
            verify(transport, never()).exchange(eq("listing-agent"), anyString(), anyString(), anyString(), any());
        } finally {
            db.shutdown();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"transport", "wait", "different-id", "skip-revision", "same-ref", "copy", "listing", "image-identity"})
    void refreshRetainsOriginalCheckpointUntilAValidRetry(String corruption) throws Exception {
        var db = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2)
                .addScript("classpath:workflow/supervised-draft-fixture.sql").build();
        try {
            var jdbc = new JdbcTemplate(db);
            var store = new SupervisedDraftStore(jdbc, json, new DataSourceTransactionManager(db));
            var hashes = new OrchestrationStore(jdbc, json);
            var coordinator = new SupervisedDraftCoordinator(store, hashes, json, transport, stream, clock);
            var draft = draftFixture();
            var successor = imageSuccessor(draft);
            var invalid = successor.deepCopy();
            switch (corruption) {
                case "different-id" -> ((ObjectNode) invalid.path("ref")).put("contentId", "mwd-2");
                case "skip-revision" -> ((ObjectNode) invalid.path("ref")).put("revision", 3);
                case "same-ref" -> invalid.set("ref", draft.path("ref"));
                case "copy" -> invalid.put("body", "Changed body");
                case "listing" -> ((ObjectNode) invalid.path("listingSnapshot")).put("observedAt", "2026-12-04T08:00:00Z");
                case "image-identity" -> ((ObjectNode) invalid.at("/assetRefs/0")).put("assetId", "6b648e15-ceb1-4d00-a375-14454bcfcc1b");
                default -> { }
            }
            var original = new AtomicReference<JsonNode>();
            var firstTask = new AtomicReference<String>();
            seedImageDraft(store, "APPROVED", draft, null);
            when(transport.marketingConfigured()).thenReturn(true);
            when(transport.exchange(eq("marketing-agent"), eq(WRITE), anyString(), eq(SESSION), any())).thenAnswer(call -> {
                JsonNode sent = call.getArgument(4);
                String task = call.getArgument(2);
                var reply = resultFor(sent);
                if (original.compareAndSet(null, sent)) {
                    firstTask.set(task);
                    if ("transport".equals(corruption)) throw new SupervisedWorkflowTransport.TransportException();
                    if ("wait".equals(corruption)) listingWait(reply, draft.at("/listingSnapshot/listingRef"), "MARKETING_DRAFT_CONFIRM");
                    else reply.put("status", "SUCCEEDED").set("payload", invalid);
                } else {
                    assertThat(sent).isEqualTo(original.get());
                    assertThat(task).isNotEqualTo(firstTask.get());
                    reply.put("status", "SUCCEEDED").set("payload", successor);
                }
                return reply;
            });
            var input = refreshCommand(draft);
            var pending = commandWithPermissions(coordinator, hashes, "retry", input, WRITE);
            if ("transport".equals(corruption)) {
                assertThat(pending.path("status").textValue()).isEqualTo("RECOVERY_REQUIRED");
                assertThat(pending.at("/failure/code").textValue()).isEqualTo("DRAFT_TRANSPORT_UNKNOWN");
            } else assertRecovery(pending);
            assertThat(pending.path("draft")).isEqualTo(draft);
            assertThat(store.receipt(RUN, "retry").result()).isNull();
            verifyNoInteractions(stream);
            var restarted = new SupervisedDraftCoordinator(store, hashes, json, transport, stream, clock);
            var result = commandWithPermissions(restarted, hashes, "retry", input, WRITE);
            assertThat(result.path("status").textValue()).isEqualTo("SAVED");
            assertThat(result.path("draft")).isEqualTo(successor);
            verify(transport, times(2)).exchange(anyString(), anyString(), anyString(), eq(SESSION), any());
        } finally {
            db.shutdown();
        }
    }

    @Test
    void explicitReplacementRejectsAnotherImageAndRecoversWithTheSameBoundRequest() throws Exception {
        var db = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2)
                .addScript("classpath:workflow/supervised-draft-fixture.sql").build();
        try {
            var jdbc = new JdbcTemplate(db);
            var store = new SupervisedDraftStore(jdbc, json, new DataSourceTransactionManager(db));
            var hashes = new OrchestrationStore(jdbc, json);
            var coordinator = new SupervisedDraftCoordinator(store, hashes, json, transport, stream, clock);
            var draft = draftFixture();
            seedImageDraft(store, "APPROVED", draft, null);
            var working = draft.deepCopy();
            working.putArray("assetRefs");
            var successor = imageSuccessor(working);
            ((ObjectNode) successor.at("/assetRefs/0")).put("assetId", "6b648e15-ceb1-4d00-a375-14454bcfcc1b");
            var wrong = successor.deepCopy();
            ((ObjectNode) wrong.at("/assetRefs/0")).put("assetId", "8b648e15-ceb1-4d00-a375-14454bcfcc1b");
            var input = json.createObjectNode().put("type", "REPLACE_IMAGES");
            input.set("draft", draft.path("ref"));
            input.set("replacementAssets", successor.path("assetRefs"));
            var original = new AtomicReference<JsonNode>();
            when(transport.marketingConfigured()).thenReturn(true);
            when(transport.exchange(eq("marketing-agent"), eq(WRITE), anyString(), eq(SESSION), any())).thenAnswer(call -> {
                JsonNode sent = call.getArgument(4);
                assertThat(sent.path("action").asText()).isEqualTo("marketing.draft.replace-images");
                assertThat(sent.at("/payload/replacementAssets")).isEqualTo(input.path("replacementAssets"));
                var response = resultFor(sent).put("status", "SUCCEEDED");
                if (original.compareAndSet(null, sent)) return response.set("payload", wrong);
                assertThat(sent).isEqualTo(original.get());
                return response.set("payload", successor);
            });
            var pending = commandWithPermissions(coordinator, hashes, "replace", input, WRITE);
            assertRecovery(pending);
            assertThat(pending.path("draft")).isEqualTo(draft);
            var saved = commandWithPermissions(coordinator, hashes, "replace", input, WRITE);
            assertThat(saved.path("status").asText()).isEqualTo("SAVED");
            assertThat(saved.path("draft")).isEqualTo(successor);
            assertThat(saved.hasNonNull("approvalId")).isFalse();
            assertThat(commandWithPermissions(coordinator, hashes, "replace", input, WRITE)).isEqualTo(saved);
            var differentInput = input.deepCopy().set("replacementAssets", wrong.path("assetRefs"));
            assertThatThrownBy(() -> commandWithPermissions(coordinator, hashes, "replace", differentInput, WRITE))
                    .hasMessage("DRAFT_REQUEST_CONFLICT");
            verify(transport, times(2)).exchange(eq("marketing-agent"), eq(WRITE), anyString(), eq(SESSION), any());
            verify(transport, never()).exchange(eq("listing-agent"), anyString(), anyString(), anyString(), any());
        } finally {
            db.shutdown();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"DRAFT_RETURNED", "DRAFT_REVIEW_EXPIRED"})
    void returnReasonOnlyAppearsAfterAnAcceptedBoundDecisionAndSurvivesRecovery(String code) throws Exception {
        var db = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2)
                .addScript("classpath:workflow/supervised-draft-fixture.sql").build();
        try {
            var jdbc = new JdbcTemplate(db);
            var store = new SupervisedDraftStore(jdbc, json, new DataSourceTransactionManager(db));
            var hashes = new OrchestrationStore(jdbc, json);
            var coordinator = new SupervisedDraftCoordinator(store, hashes, json, transport, stream, clock);
            var draft = draftFixture();
            seedImageDraft(store, "SAVED", draft, null);
            var reviewed = draft.deepCopy();
            ((ObjectNode) reviewed.path("ref")).put("revision", 2).put("contentHash", "b".repeat(64));
            var submit = json.createObjectNode().put("type", "SUBMIT_WITH_IMAGES");
            submit.set("draft", draft.path("ref"));
            submit.set("selectedAssets", reviewed.path("assetRefs"));
            when(transport.configured()).thenReturn(true);
            when(transport.exchange(eq("marketing-agent"), eq(WRITE), anyString(), eq(SESSION), any())).thenAnswer(call -> {
                var response = resultFor(call.getArgument(4));
                reviewWait(response, reviewed.path("ref"), "marketing.review-draft", "RETURN_FOR_CHANGES").set("draft", reviewed);
                return response;
            });
            var waiting = command(coordinator, hashes, "submit", submit);
            assertThat(waiting.path("status").textValue()).isEqualTo("WAITING_HUMAN");
            var decision = json.createObjectNode().put("type", "DECIDE").put("decision", "RETURN_FOR_CHANGES")
                    .put("approvalId", waiting.path("approvalId").textValue());
            try (var scope = AgentAuthorizationScope.open(reader(REVIEW))) {
                decision.set("subject", coordinator.approval(ACTOR, waiting.path("approvalId").textValue()).path("subject"));
            }
            String reason = "请重写引导语";
            decision.putObject("answers").put("reason", reason);
            var first = new AtomicReference<JsonNode>();
            when(transport.exchange(eq("marketing-agent"), eq(REVIEW), anyString(), eq(SESSION), any())).thenAnswer(call -> {
                JsonNode outbound = call.getArgument(4);
                if (first.compareAndSet(null, outbound)) throw new SupervisedWorkflowTransport.TransportException();
                assertThat(outbound).isEqualTo(first.get());
                assertThat(outbound.at("/payload/answers/reason").textValue()).isEqualTo(reason);
                var response = resultFor(outbound);
                response.put("status", "FAILED").putObject("payload").put("code", code)
                        .put("message", "Provider message must not be exposed").put("recovery", "NONE");
                return response;
            });
            var uncertain = command(coordinator, hashes, "return", decision, REVIEW);
            assertThat(uncertain.path("status").textValue()).isEqualTo("RECOVERY_REQUIRED");
            assertThat(uncertain.at("/failure").has("returnReason")).isFalse();
            var restarted = new SupervisedDraftCoordinator(store, hashes, json, transport, stream, clock);
            var recovered = command(restarted, hashes, "return", json.createObjectNode().put("type", "RECOVER"), REVIEW);
            assertThat(recovered.path("status").textValue()).isEqualTo("FAILED");
            assertThat(recovered.at("/failure/code").textValue()).isEqualTo(code);
            assertThat(recovered.at("/failure/returnReason").textValue()).isEqualTo("DRAFT_RETURNED".equals(code) ? reason : null);
            assertThat(recovered.path("draft")).isEqualTo(reviewed);
            assertThat(recovered.has("approvalId")).isFalse();
            assertThat(recovered.toString()).doesNotContain("Provider message");
            assertThat(view(restarted, ACTOR, WRITE)).isEqualTo(recovered);
            assertThat(view(restarted, "99", WRITE)).isNull();
            assertThat(command(restarted, hashes, "return", decision, REVIEW)).isEqualTo(recovered);
            verify(transport, times(2)).exchange(eq("marketing-agent"), eq(REVIEW), anyString(), eq(SESSION), any());
            verify(stream).publish(argThat(event -> "supervisor.draft.failed".equals(event.eventType())
                    && !event.toString().contains(reason)));
        } finally {
            db.shutdown();
        }
    }

    private void seedImageDraft(SupervisedDraftStore store, String status, ObjectNode draft, String approval) {
        draft.withArray("assetRefs").addObject().put("assetId", "3b648e15-ceb1-4d00-a375-14454bcfcc1b")
                .put("version", 1).put("contentHash", "a".repeat(64));
        long now = clock.millis();
        var state = new SupervisedDraftStore.State(status, draft, null, null, null, null, null,
                approval, approval == null ? null : now + 1000, null);
        store.atomic(() -> {
            store.register(RUN, ACTOR, SESSION, now);
            store.insertReceipt(RUN, "fixture-draft", "a".repeat(64), WRITE);
            store.claim(store.find(ACTOR, RUN, true), "fixture-draft", state, "fixture-lease", now + 1000, now);
            store.finish(RUN, "fixture-draft", "fixture-lease", state, json.createObjectNode(), null, now);
            return null;
        });
    }

    private ObjectNode imageSuccessor(ObjectNode original) {
        var successor = original.deepCopy().put("assetHash", "c".repeat(64));
        ((ObjectNode) successor.path("ref")).put("revision", 2).put("contentHash", "b".repeat(64));
        successor.withArray("assetRefs").addObject().put("assetId", "3b648e15-ceb1-4d00-a375-14454bcfcc1b")
                .put("version", 2).put("contentHash", "b".repeat(64));
        return successor;
    }

    private ObjectNode refreshCommand(ObjectNode draft) {
        return json.createObjectNode().put("type", "REFRESH_IMAGES").set("draft", draft.path("ref"));
    }

    private ObjectNode draftFixture() throws Exception {
        return (ObjectNode) json.readTree("""
                {"ref":{"contentId":"mwd-1","revision":1,"contentHash":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"},
                 "listingSnapshot":{"listingRef":{"sourceSystem":"legacy-local","sourceId":"21"},"sourceRevision":"listing-v1",
                 "contentHash":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","status":"ON_SALE",
                 "askingPrice":{"amount":"3000000.00","currency":"CNY"},"observedAt":"2026-12-03T08:00:00Z"},
                 "title":"Before","body":"Previous price","assetRefs":[],"assetHash":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}
                """);
    }

    private ObjectNode listingFixture(String version, String amount) {
        var listing = json.createObjectNode().put("listingId", "21").put("listingVersion", version)
                .put("contentHash", "a".repeat(64)).put("listingStatus", "ON_SALE")
                .put("askingPriceYuan", amount).put("observedAt", "2026-12-03T08:00:00Z");
        listing.putObject("facts").put("title", "House").put("layout", "Two bedrooms").put("areaSquareMetres", "80");
        return listing;
    }

    private ObjectNode resultFor(JsonNode outbound) {
        String message = outbound.path("messageId").asText();
        return json.createObjectNode().put("schemaVersion", "1.0").put("contractVersion", "1.0")
                .put("kind", "RESULT").put("messageId", "reply-" + message).put("inReplyTo", message)
                .put("workflowId", RUN).put("sentAt", clock.instant().toString())
                .put("sourceAgent", outbound.path("targetAgent").asText()).put("targetAgent", "supervisor")
                .put("action", outbound.path("action").asText());
    }

    private static void listingWait(ObjectNode response, JsonNode listingRef, String purpose) {
        response.put("status", "WAITING_DOMAIN").putObject("payload")
                .put("dependencyId", response.path("messageId").asText()).put("targetAgent", "listing-agent")
                .put("action", "listing.snapshot.read").put("contractVersion", "1.0")
                .putObject("request").put("purpose", purpose).set("listingRef", listingRef);
    }

    private ObjectNode reviewWait(ObjectNode response, JsonNode ref, String humanAction, String allowedDecision) {
        var payload = response.put("status", "WAITING_HUMAN").putObject("payload")
                .put("challengeId", response.path("messageId").asText()).put("humanAction", humanAction)
                .put("expiresAt", clock.instant().plusSeconds(60).toString());
        payload.putObject("subject").put("resourceType", "marketing-draft").put("resourceId", ref.path("contentId").asText())
                .put("revision", ref.path("revision").asText());
        payload.putArray("allowedDecisions").add(allowedDecision);
        return payload.putObject("view");
    }

    private JsonNode decide(SupervisedDraftCoordinator coordinator, OrchestrationStore hashes, String request, JsonNode waiting,
                            String choice) throws Exception {
        String review = "marketing.draft.review.own";
        String approval = waiting.path("approvalId").asText();
        var input = json.createObjectNode().put("type", "DECIDE").put("approvalId", approval).put("decision", choice);
        try (var ignored = AgentAuthorizationScope.open(reader(review))) {
            input.set("subject", coordinator.approval(ACTOR, approval).path("subject"));
        }
        input.putObject("answers");
        return command(coordinator, hashes, request, input, review);
    }

    private static void assertRecovery(JsonNode result) {
        assertThat(result.path("status").asText()).isEqualTo("RECOVERY_REQUIRED");
        assertThat(result.at("/failure/code").asText()).isEqualTo("DRAFT_RESULT_INVALID");
        assertThat(result.has("approvalId")).isFalse();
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
        return commandWithPermissions(coordinator, hashes, id, command, operation, LISTING_READ);
    }

    private JsonNode commandWithPermissions(SupervisedDraftCoordinator coordinator, OrchestrationStore hashes, String id,
                                            JsonNode command, String... operations) throws Exception {
        var entry = mock(AgentAuthorizationScope.Entry.class);
        var session = mock(AuthorizationSession.class);
        var context = mock(AuthorizationContext.class);
        var binding = mock(ExecutionBinding.class);
        when(entry.session()).thenReturn(session);
        when(session.context()).thenReturn(context);
        when(context.allowedOperations()).thenReturn(List.of(operations));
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
