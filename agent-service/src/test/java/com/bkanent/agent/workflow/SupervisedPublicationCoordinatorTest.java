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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import static com.bkanent.agent.client.SupervisedWorkflowTransport.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SupervisedPublicationCoordinatorTest {
    private static final String RUN = "publication-run";
    private static final String SESSION = "publisher-session";
    private static final String ACTOR = "42";
    private static final long DEPARTMENT = 17;
    private static final Instant START = Instant.parse("2026-12-04T09:00:00Z");
    private static final String HASH = "a".repeat(64);
    private final ObjectMapper json = new ObjectMapper();
    private final SupervisedWorkflowTransport transport = mock(SupervisedWorkflowTransport.class);
    private EmbeddedDatabase database;
    private SupervisedPublicationStore store;
    private OrchestrationStore hashes;
    private SupervisedPublicationCoordinator lane;

    @BeforeEach
    void setup() {
        database = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build();
        var jdbc = new JdbcTemplate(database);
        jdbc.execute("""
                CREATE TABLE agent_supervised_publication_workflow (
                  run_id VARCHAR(128) PRIMARY KEY, actor_id VARCHAR(64) NOT NULL, department_id BIGINT NOT NULL,
                  session_id VARCHAR(128) NOT NULL, state_json CLOB NOT NULL, active_request_id VARCHAR(128),
                  lease_token CHAR(36), lease_until_ms BIGINT NOT NULL DEFAULT 0)
                """);
        jdbc.execute("""
                CREATE TABLE agent_supervised_publication_command (
                  run_id VARCHAR(128) REFERENCES agent_supervised_publication_workflow(run_id), request_id VARCHAR(128),
                  input_hash CHAR(64) NOT NULL, outbound_json CLOB NOT NULL, response_json CLOB,
                  prepare_company_id BIGINT, prepare_department_id BIGINT, prepare_actor_id VARCHAR(64),
                  prepare_operation VARCHAR(96), prepare_outbound_hash CHAR(64),
                  PRIMARY KEY(run_id,request_id))
                """);
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                new org.springframework.core.io.ClassPathResource("workflow/supervised-publication-click-fixture.sql"))
                .execute(database);
        store = new SupervisedPublicationStore(jdbc, json, new DataSourceTransactionManager(database));
        hashes = new OrchestrationStore(jdbc, json);
        lane = restart(START);
        when(transport.publicationConfigured()).thenReturn(true);
    }

    @Test
    void explicitPublishKeepsOriginalOriginAndUnknownReceiptWithoutBackfillingLegacy() throws Exception {
        var jdbc=new JdbcTemplate(database);
        when(transport.exchangePublication(eq(DEPARTMENT),anyString(),anyString(),eq(SESSION),any())).thenAnswer(call -> {
            JsonNode wire=call.getArgument(4);
            if ("REQUEST".equals(wire.path("kind").textValue())) return waitResult(wire,"original-click",false,plan(DEPARTMENT));
            return receipt(wire,"OUTCOME_UNKNOWN");
        });
        var prepared=command("prepare-1",prepare());
        var click=decision("PUBLISH",prepared);
        var published=command("click-1",click);
        assertThat(published.path("status").textValue()).isEqualTo("OUTCOME_UNKNOWN");
        var command=store.command(RUN,"click-1");
        assertThat(jdbc.queryForMap("SELECT company_id,department_id,actor_id,operation,outbound_hash,wait_message_id,"
                +"content_revision,plan_id,plan_version,snapshot_hash FROM agent_supervised_publication_click_origin"))
                .containsEntry("COMPANY_ID",11L).containsEntry("DEPARTMENT_ID",DEPARTMENT).containsEntry("ACTOR_ID",ACTOR)
                .containsEntry("OPERATION",PUBLICATION_PUBLISH).containsEntry("OUTBOUND_HASH",hashes.hash(command.outbound().toString()))
                .containsEntry("WAIT_MESSAGE_ID",command.outbound().path("inReplyTo").textValue())
                .containsEntry("CONTENT_REVISION",3L).containsEntry("PLAN_ID","plan-1").containsEntry("PLAN_VERSION",1L)
                .containsEntry("SNAPSHOT_HASH",HASH);
        assertThat(command("click-1",click)).isEqualTo(published);
        jdbc.update("DELETE FROM agent_supervised_publication_click_origin");
        assertThat(command("click-1",click)).isEqualTo(published);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_supervised_publication_click_origin",Integer.class)).isZero();
        verify(transport,times(2)).exchangePublication(eq(DEPARTMENT),anyString(),anyString(),eq(SESSION),any());
    }

    @Test
    void failedPublishOriginLeavesNoClickAndNeverCallsSender() throws Exception {
        var jdbc=new JdbcTemplate(database);
        jdbc.execute("ALTER TABLE agent_supervised_publication_click_origin ADD CHECK(company_id<>11)");
        when(transport.exchangePublication(eq(DEPARTMENT),anyString(),anyString(),eq(SESSION),any()))
                .thenAnswer(call->waitResult(call.getArgument(4),"original-click",false,plan(DEPARTMENT)));
        var prepared=command("prepare-1",prepare());
        assertThatThrownBy(()->command("click-1",decision("PUBLISH",prepared)))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThat(store.command(RUN,"click-1")).isNull();
        assertThat(store.find(RUN,ACTOR,DEPARTMENT,false).activeRequest()).isNull();
        verify(transport,times(1)).exchangePublication(eq(DEPARTMENT),anyString(),anyString(),eq(SESSION),any());
    }

    @AfterEach
    void cleanup() { if (database != null) database.shutdown(); }

    @Test
    void prepareKeepsOriginalAdmissionAndSavedPlanWithoutBackfillingLegacyReplay() throws Exception {
        var jdbc = new JdbcTemplate(database);
        when(transport.exchangePublication(eq(DEPARTMENT), anyString(), anyString(), eq(SESSION), any()))
                .thenAnswer(call -> waitResult(call.getArgument(4), "original", false, plan(DEPARTMENT)));
        var prepared = command("prepare-1", prepare());
        var original = store.command(RUN, "prepare-1");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_supervised_publication_command WHERE run_id=?"
                + " AND request_id=? AND prepare_company_id=11 AND prepare_department_id=? AND prepare_actor_id=?"
                + " AND prepare_operation=? AND prepare_outbound_hash=?",
                Integer.class, RUN, "prepare-1", DEPARTMENT, ACTOR, PUBLICATION_PREPARE,
                hashes.hash(original.outbound().toString()))).isEqualTo(1);
        assertThat(original.outbound().at("/payload/approvedDraft/revision").longValue()).isEqualTo(3L);
        assertThat(original.response()).isNotNull();
        lane = restart(START);
        assertThat(command("prepare-1", prepare())).isEqualTo(prepared);
        jdbc.update("UPDATE agent_supervised_publication_command SET prepare_company_id=NULL,prepare_department_id=NULL,"
                + "prepare_actor_id=NULL,prepare_operation=NULL,prepare_outbound_hash=NULL");
        assertThat(command("prepare-1", prepare())).isEqualTo(prepared);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_supervised_publication_command"
                + " WHERE prepare_company_id IS NOT NULL", Integer.class)).isZero();
    }

    @Test
    void nativePreparePersistsOriginalAdmissionAndPlan() throws Exception {
        String port = System.getenv("BK_PREPARE_ORIGIN_MYSQL_PORT");
        org.junit.jupiter.api.Assumptions.assumeTrue(port != null);
        assertThat(port).matches("[0-9]{1,5}");
        var nativeSource = new org.springframework.jdbc.datasource.DriverManagerDataSource(
                "jdbc:mysql://127.0.0.1:" + port + "/bk_agent?sslMode=DISABLED&allowPublicKeyRetrieval=true",
                "bk_prepare_origin_probe", System.getenv("BK_PREPARE_ORIGIN_MYSQL_SECRET"));
        var jdbc = new JdbcTemplate(nativeSource);
        assertThat(jdbc.queryForObject("SELECT nonce FROM bk_prepare_origin_fixture", String.class))
                .isEqualTo(System.getenv("BK_PREPARE_ORIGIN_FIXTURE"));
        store = new SupervisedPublicationStore(jdbc, json, new DataSourceTransactionManager(nativeSource));
        hashes = new OrchestrationStore(jdbc, json);
        lane = restart(START);
        when(transport.exchangePublication(eq(DEPARTMENT), anyString(), anyString(), eq(SESSION), any()))
                .thenAnswer(call -> waitResult(call.getArgument(4), "native", false, plan(DEPARTMENT)));
        var prepared = command("prepare-1", prepare());
        assertThat(prepared.path("status").asText()).isEqualTo("WAITING_CONFIRMATION");
        var original = store.command(RUN, "prepare-1");
        assertThat(jdbc.queryForObject("SELECT prepare_outbound_hash FROM agent_supervised_publication_command"
                + " WHERE run_id=? AND request_id=?", String.class, RUN, "prepare-1"))
                .isEqualTo(hashes.hash(original.outbound().toString()));
        lane = restart(START);
        assertThat(command("prepare-1", prepare())).isEqualTo(prepared);
        verify(transport, times(1)).exchangePublication(eq(DEPARTMENT), anyString(), anyString(), eq(SESSION), any());
    }

    @Test
    void prepareRollsBackWorkflowAndCommandIfAdmissionCannotBeSaved() {
        var jdbc = new JdbcTemplate(database);
        jdbc.execute("ALTER TABLE agent_supervised_publication_command ADD CONSTRAINT fixture_origin_failure"
                + " CHECK (prepare_company_id IS NULL)");
        assertThatThrownBy(() -> command("prepare-1", prepare())).isInstanceOf(RuntimeException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_supervised_publication_workflow", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_supervised_publication_command", Integer.class)).isZero();
    }

    @Test
    void persistsFrozenPlanAndRequiresFreshOriginalActorClickAfterLogin() throws Exception {
        List<String> sent = new ArrayList<>();
        when(transport.exchangePublication(eq(DEPARTMENT), anyString(), anyString(), eq(SESSION), any())).thenAnswer(invocation -> {
            JsonNode outbound = invocation.getArgument(4);
            String action = outbound.at("/payload/decision").asText("PREPARE");
            sent.add(action);
            assertThat(invocation.getArgument(1, String.class)).isEqualTo("PREPARE".equals(action) ? PUBLICATION_PREPARE : PUBLICATION_PUBLISH);
            if (!"PREPARE".equals(action)) assertThat(outbound.at("/payload/agentTaskId").textValue())
                    .isEqualTo(store.command(RUN, "prepare-1").outbound().path("messageId").textValue());
            return switch (sent.size()) {
                case 1 -> waitResult(outbound, "initial", false, plan(DEPARTMENT));
                case 2 -> waitResult(outbound, "qr", true, plan(DEPARTMENT));
                case 3 -> waitResult(outbound, "second", false, plan(DEPARTMENT));
                case 4 -> receipt(outbound, "SUCCEEDED");
                default -> throw new AssertionError("unexpected exchange");
            };
        });

        var prepared = command("prepare-1", prepare());
        assertThat(prepared.path("status").asText()).isEqualTo("WAITING_CONFIRMATION");
        assertThat(prepared.at("/plan/approvedDraft/draft/body").asText()).isEqualTo("Frozen copy");
        assertThat(prepared.has("receipt")).isFalse();
        lane = restart(START.plusSeconds(1));
        assertThat(read(ACTOR, DEPARTMENT)).isEqualTo(prepared);
        assertThat(sent).containsExactly("PREPARE");

        var first = decision("PUBLISH", prepared);
        assertThatThrownBy(() -> command("foreign-actor", first, "43", DEPARTMENT, List.of(PUBLICATION_PUBLISH)))
                .hasMessage("PUBLICATION_NOT_FOUND");
        assertThatThrownBy(() -> command("foreign-department", first, ACTOR, 18, List.of(PUBLICATION_PUBLISH)))
                .hasMessage("PUBLICATION_NOT_FOUND");
        assertThatThrownBy(() -> command("admin-only", first, ACTOR, DEPARTMENT, List.of("marketing.campaign.publish.manage")))
                .isInstanceOf(AuthzException.class);
        assertThat(read("43", DEPARTMENT)).isNull();
        assertThat(read(ACTOR, 18)).isNull();

        var waitingLogin = command("first-click", first);
        assertThat(waitingLogin.path("status").asText()).isEqualTo("WAITING_LOGIN");
        assertThat(waitingLogin.at("/login/qrRef").asText()).isEqualTo("short-lived-qr");
        assertThatThrownBy(() -> command("stale-click", first)).hasMessage("PUBLICATION_APPROVAL_NOT_CURRENT");
        assertThatThrownBy(() -> command("bad-login", decision("PUBLISH", waitingLogin)))
                .hasMessage("PUBLICATION_APPROVAL_NOT_CURRENT");
        lane = restart(START.plusSeconds(2));
        var afterLogin = command("checked", decision("CHECK_LOGIN", waitingLogin));
        assertThat(afterLogin.path("status").asText()).isEqualTo("WAITING_CONFIRMATION");
        assertThat(afterLogin.has("login")).isFalse();
        assertThat(afterLogin.has("receipt")).isFalse();
        assertThat(afterLogin.path("plan")).isEqualTo(prepared.path("plan"));
        assertThat(afterLogin.at("/approval/approvalId")).isNotEqualTo(prepared.at("/approval/approvalId"));
        assertThat(command("first-click", first).path("status").asText()).isEqualTo("COMMAND_RECORDED");
        assertThat(sent).containsExactly("PREPARE", "PUBLISH", "CHECK_LOGIN");
        assertThatThrownBy(() -> command("old-after-login", first)).hasMessage("PUBLICATION_APPROVAL_NOT_CURRENT");

        var second = decision("PUBLISH", afterLogin);
        var complete = command("second-click", second);
        assertThat(complete.path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(complete.at("/receipt/attemptId").asText()).isEqualTo("attempt-1");
        assertThat(command("second-click", second)).isEqualTo(complete);
        assertThatThrownBy(() -> command("third-click", second)).hasMessage("PUBLICATION_APPROVAL_NOT_CURRENT");
        assertThat(sent).containsExactly("PREPARE", "PUBLISH", "CHECK_LOGIN", "PUBLISH");
    }

    @Test
    void blocksExpiredPlanAndNeverAcceptsPublicationReceiptFromLoginCheck() throws Exception {
        when(transport.exchangePublication(eq(DEPARTMENT), anyString(), anyString(), eq(SESSION), any()))
                .thenAnswer(call -> waitResult(call.getArgument(4), "initial", false, plan(DEPARTMENT)))
                .thenAnswer(call -> waitResult(call.getArgument(4), "qr", true, plan(DEPARTMENT)))
                .thenAnswer(call -> receipt(call.getArgument(4), "SUCCEEDED"));
        var prepared = command("prepare-1", prepare());
        var first = decision("PUBLISH", prepared);
        lane = restart(START.plusSeconds(120));
        assertThat(read(ACTOR, DEPARTMENT).path("status").asText()).isEqualTo("APPROVAL_EXPIRED");
        assertThatThrownBy(() -> command("expired-click", first)).hasMessage("PUBLICATION_APPROVAL_NOT_CURRENT");
        verify(transport, times(1)).exchangePublication(eq(DEPARTMENT), anyString(), anyString(), eq(SESSION), any());

        lane = restart(START.plusSeconds(1));
        var qr = command("first-click", first);
        var check = decision("CHECK_LOGIN", qr);
        assertThatThrownBy(() -> command("checked", check)).hasMessage("PUBLICATION_RESULT_INVALID");
        assertThat(read(ACTOR, DEPARTMENT).path("status").asText()).isEqualTo("RECOVERY_REQUIRED");
        assertThat(read(ACTOR, DEPARTMENT).has("receipt")).isFalse();
    }

    @Test
    void retriesOnlyTheSameStoredMessageAndKeepsUnknownDistinctFromSuccess() throws Exception {
        List<JsonNode> resumes = new ArrayList<>();
        List<String> physical = new ArrayList<>();
        when(transport.exchangePublication(eq(DEPARTMENT), anyString(), anyString(), eq(SESSION), any())).thenAnswer(call -> {
            JsonNode outbound = call.getArgument(4);
            if ("REQUEST".equals(outbound.path("kind").asText())) return waitResult(outbound, "initial", false, plan(DEPARTMENT));
            resumes.add(outbound);
            physical.add(call.getArgument(2));
            if (resumes.size() == 1) throw new SupervisedWorkflowTransport.TransportException();
            return receipt(outbound, "OUTCOME_UNKNOWN");
        });
        var prepared = command("prepare-1", prepare());
        var click = decision("PUBLISH", prepared);
        assertThatThrownBy(() -> command("click-1", click)).isInstanceOf(SupervisedWorkflowTransport.TransportException.class);
        lane = restart(START.plusSeconds(121));
        assertThat(read(ACTOR, DEPARTMENT).path("recoveryRequestId").asText()).isEqualTo("click-1");
        assertThatThrownBy(() -> command("click-2", click)).hasMessage("PUBLICATION_COMMAND_BUSY");
        assertThatThrownBy(() -> command("click-1", click.deepCopy().put("approvalId", "other")))
                .hasMessage("PUBLICATION_REQUEST_CONFLICT");
        assertThat(command("click-1", click).path("status").asText()).isEqualTo("OUTCOME_UNKNOWN");
        assertThat(resumes).hasSize(2);
        assertThat(resumes.get(1)).isEqualTo(resumes.get(0));
        assertThat(physical).doesNotHaveDuplicates();
    }

    @Test
    void rejectsCrossDepartmentAndDriftedWaitsBeforeShowingFrozenData() throws Exception {
        when(transport.exchangePublication(eq(DEPARTMENT), anyString(), anyString(), eq(SESSION), any()))
                .thenAnswer(call -> waitResult(call.getArgument(4), "foreign", false, plan(99)))
                .thenAnswer(call -> waitResult(call.getArgument(4), "initial", false, plan(DEPARTMENT)))
                .thenAnswer(call -> waitResult(call.getArgument(4), "qr", true, plan(DEPARTMENT)))
                .thenAnswer(call -> {
                    var changed = plan(DEPARTMENT);
                    ((ObjectNode) changed.at("/approvedDraft/draft")).put("body", "Drifted text");
                    return waitResult(call.getArgument(4), "second", false, changed);
                })
                .thenAnswer(call -> waitResult(call.getArgument(4), "initial", false, plan(DEPARTMENT)));
        assertThatThrownBy(() -> command("prepare-1", prepare())).hasMessage("PUBLICATION_RESULT_INVALID");
        assertThat(read(ACTOR, DEPARTMENT).has("plan")).isFalse();
        var prepared = command("prepare-1", prepare());
        var qr = command("first-click", decision("PUBLISH", prepared));
        var check = decision("CHECK_LOGIN", qr);
        assertThatThrownBy(() -> command("checked", check)).hasMessage("PUBLICATION_RESULT_INVALID");
        // Even a correlated reply with unchanged display data must not resurrect the first challenge.
        assertThatThrownBy(() -> command("checked", check)).hasMessage("PUBLICATION_RESULT_INVALID");
        assertThat(read(ACTOR, DEPARTMENT).has("approval")).isFalse();
    }

    @Test
    void followUpPrepareBindsAndForwardsTheLocatorButRequiresTheExactNewDraftAndOwnDepartment() throws Exception {
        var input = prepare().put("followUpTaskId", "marketing:original-task.1");
        var expectedDraft = ((ObjectNode) input.path("approvedDraft")).put("revision", 4).put("contentHash", "b".repeat(64));
        var tampered = input.deepCopy().put("followUpTaskId", "another-original-task");
        var signed = mock(ExecutionBinding.class);
        when(signed.executionHash()).thenReturn(AgentExecutionBindingCoordinator.publicationExecutionHash(hashes, ACTOR,
                DEPARTMENT, RUN, SESSION, "follow-up", input));
        try (var ignored = AgentAuthorizationScope.open(entry(RUN, ACTOR, DEPARTMENT, List.of(PUBLICATION_PREPARE), signed))) {
            assertThatThrownBy(() -> lane.command(ACTOR, DEPARTMENT, RUN, SESSION, "follow-up", tampered))
                    .isInstanceOfSatisfying(AuthzException.class,
                            error -> assertThat(error.code()).isEqualTo(AuthzErrorCode.CONTEXT_CONFLICT));
        }
        verifyNoInteractions(transport);

        var correctPlan = plan(DEPARTMENT);
        ((ObjectNode) correctPlan.at("/approvedDraft/draft")).set("ref", expectedDraft);
        var foreignPlan = correctPlan.deepCopy();
        ((ObjectNode) foreignPlan.path("target")).put("departmentId", "99");
        var wrongHashPlan = correctPlan.deepCopy();
        ((ObjectNode) wrongHashPlan.at("/approvedDraft/draft/ref")).put("contentHash", HASH);
        when(transport.exchangePublication(eq(DEPARTMENT), eq(PUBLICATION_PREPARE), anyString(), eq(SESSION), any()))
                .thenAnswer(call -> waitResult(call.getArgument(4), "old-draft", false, plan(DEPARTMENT)))
                .thenAnswer(call -> waitResult(call.getArgument(4), "other-hash", false, wrongHashPlan))
                .thenAnswer(call -> waitResult(call.getArgument(4), "foreign", false, foreignPlan))
                .thenAnswer(call -> waitResult(call.getArgument(4), "new-draft", false, correctPlan));

        for (int i = 0; i < 3; i++) {
            assertThatThrownBy(() -> command("follow-up", input)).hasMessage("PUBLICATION_RESULT_INVALID");
            var view = read(ACTOR, DEPARTMENT);
            assertThat(view.path("status").asText()).isEqualTo("RECOVERY_REQUIRED");
            assertThat(view.has("plan") || view.has("approval")).isFalse();
        }
        assertThatThrownBy(() -> command("follow-up", tampered)).hasMessage("PUBLICATION_REQUEST_CONFLICT");
        var prepared = command("follow-up", input);
        assertThat(prepared.path("status").asText()).isEqualTo("WAITING_CONFIRMATION");
        assertThat(prepared.at("/plan/approvedDraft/draft/ref")).isEqualTo(expectedDraft);
        assertThat(prepared.has("followUpTaskId")).isFalse();
        assertThat(command("follow-up", input)).isEqualTo(prepared);

        var requests = org.mockito.ArgumentCaptor.forClass(JsonNode.class);
        verify(transport, times(4)).exchangePublication(eq(DEPARTMENT), eq(PUBLICATION_PREPARE), anyString(), eq(SESSION), requests.capture());
        var first = requests.getValue();
        assertThat(first.path("kind").textValue()).isEqualTo("REQUEST");
        assertThat(first.path("action").textValue()).isEqualTo(PUBLICATION);
        assertThat(first.path("payload")).isEqualTo(input.deepCopy().without("type"));
        assertThat(requests.getAllValues()).allMatch(first::equals);
    }

    @Test
    void prepareDoesNotRecoverAnInFlightRequestWithAnOldFingerprint() throws Exception {
        var input = prepare();
        when(transport.exchangePublication(eq(DEPARTMENT), eq(PUBLICATION_PREPARE), anyString(), eq(SESSION), any()))
                .thenThrow(new SupervisedWorkflowTransport.TransportException());
        assertThatThrownBy(() -> command("prepare-1", input)).isInstanceOf(SupervisedWorkflowTransport.TransportException.class);
        var saved = store.find(RUN, ACTOR, DEPARTMENT, false);
        var state = saved.state();
        var old = new SupervisedPublicationStore.State(state.rootMessage(), "f".repeat(64), state.approvedDraft(),
                state.plan(), state.outcome(), state.approvalId(), state.expiresMs(), state.planExpiresMs(), state.lastConfirmChallenge());
        long now = START.toEpochMilli();
        store.claim(RUN, "prepare-1", "legacy-token", old, now, now);
        lane = restart(START.plusSeconds(1));

        assertThatThrownBy(() -> command("prepare-1", input)).hasMessage("CAPABILITY_VERSION_CHANGED");
        assertThat(read(ACTOR, DEPARTMENT).path("recoveryRequestId").asText()).isEqualTo("prepare-1");
        verify(transport).exchangePublication(eq(DEPARTMENT), eq(PUBLICATION_PREPARE), anyString(), eq(SESSION), any());
    }

    @Test
    void positiveVerificationCompletesOnlyANewRunAndReplaysWithoutChangingTheOriginalReceipt() throws Exception {
        String verificationRun = "verification-run";
        when(transport.exchangePublication(eq(DEPARTMENT), eq(PUBLICATION_PREPARE), anyString(), eq(SESSION), any()))
                .thenAnswer(call -> waitResult(call.getArgument(4), "initial", false, plan(DEPARTMENT)));
        when(transport.exchangePublication(eq(DEPARTMENT), eq(PUBLICATION_PUBLISH), anyString(), eq(SESSION), any()))
                .thenAnswer(call -> receipt(call.getArgument(4), "OUTCOME_UNKNOWN"));
        when(transport.exchangePublication(eq(DEPARTMENT), eq(PUBLICATION_MANAGE), anyString(), eq(SESSION), any()))
                .thenAnswer(call -> {
                    JsonNode message = call.getArgument(4);
                    assertThat(message.path("kind").asText()).isEqualTo("REQUEST");
                    assertThat(message.path("action").asText()).isEqualTo(PUBLICATION_VERIFY);
                    assertThat(message.path("workflowId").asText()).isEqualTo(verificationRun);
                    assertThat(message.path("payload")).isEqualTo(verificationCommand("MANAGER_MARK_PUBLISHED").without("type"));
                    return verification(message);
                });
        var prepared = command("prepare-1", prepare());
        var original = command("publish-1", decision("PUBLISH", prepared));
        assertThat(original.path("status").asText()).isEqualTo("OUTCOME_UNKNOWN");
        var savedReceipt = store.command(RUN, "publish-1").response();
        var verify = verificationCommand("MANAGER_MARK_PUBLISHED");
        assertThatThrownBy(() -> command("same-run", verify, ACTOR, DEPARTMENT, List.of(PUBLICATION_MANAGE)))
                .hasMessage("PUBLICATION_ALREADY_PREPARED");
        assertThatThrownBy(() -> command(verificationRun, "verify-1", verify, ACTOR, DEPARTMENT, List.of(PUBLICATION_PUBLISH)))
                .isInstanceOf(AuthzException.class);
        assertThatThrownBy(() -> command(verificationRun, "verify-1", verify, ACTOR, DEPARTMENT, List.of(PUBLICATION_PUBLISH, PUBLICATION_MANAGE)))
                .isInstanceOf(AuthzException.class);

        var result = command(verificationRun, "verify-1", verify, ACTOR, DEPARTMENT, List.of(PUBLICATION_MANAGE));
        assertThat(result.path("status").asText()).isEqualTo("PUBLISHED_VERIFIED");
        assertThat(result.at("/verification/decision").asText()).isEqualTo("PUBLISHED");
        assertThat(result.at("/verification/previousStatus").asText()).isEqualTo("OUTCOME_UNKNOWN");
        assertThat(result.at("/verification/externalPublishId").asText()).isEqualTo("post-._1");
        assertThat(result.has("receipt") || result.has("correction") || result.has("approval")).isFalse();
        lane = restart(START.plusSeconds(1));
        assertThat(read(verificationRun, ACTOR, DEPARTMENT)).isEqualTo(result);
        assertThat(command(verificationRun, "verify-1", verify, ACTOR, DEPARTMENT, List.of(PUBLICATION_MANAGE))).isEqualTo(result);
        assertThatThrownBy(() -> command(verificationRun, "verify-1", verify.deepCopy().put("externalPublishId", "another-post"),
                ACTOR, DEPARTMENT, List.of(PUBLICATION_MANAGE))).hasMessage("PUBLICATION_REQUEST_CONFLICT");
        assertThat(read(ACTOR, DEPARTMENT)).isEqualTo(original);
        assertThat(store.command(RUN, "publish-1").response()).isEqualTo(savedReceipt);
        verify(transport).exchangePublication(eq(DEPARTMENT), eq(PUBLICATION_MANAGE), anyString(), eq(SESSION), any());
    }

    @Test
    void positiveVerificationRejectsMismatchedEvidenceAndRecoversOnlyTheExactRequest() throws Exception {
        List<JsonNode> sent = new ArrayList<>();
        when(transport.exchangePublication(eq(DEPARTMENT), eq(PUBLICATION_PUBLISH), anyString(), eq(SESSION), any()))
                .thenAnswer(call -> {
                    JsonNode outbound = call.getArgument(4);
                    sent.add(outbound);
                    var result = verification(outbound);
                    var payload = (ObjectNode) result.path("payload");
                    switch (sent.size()) {
                        case 1 -> payload.put("externalPublishId", "other-post");
                        case 2 -> payload.put("operatorUserId", "43");
                        case 3 -> payload.put("attemptId", "other-attempt");
                        case 4 -> payload.put("attemptVersion", 2);
                        case 5 -> payload.put("reason", "Changed evidence");
                    }
                    return result;
                });
        var verify = verificationCommand("MARK_PUBLISHED");
        for (int i = 0; i < 5; i++) {
            assertThatThrownBy(() -> command("verify-1", verify)).hasMessage("PUBLICATION_RESULT_INVALID");
            assertThat(read(ACTOR, DEPARTMENT).path("status").asText()).isEqualTo("RECOVERY_REQUIRED");
            assertThat(read(ACTOR, DEPARTMENT).has("verification")).isFalse();
        }
        assertThatThrownBy(() -> command("verify-2", verify)).hasMessage("PUBLICATION_COMMAND_BUSY");
        assertThat(command("verify-1", verify).path("status").asText()).isEqualTo("PUBLISHED_VERIFIED");
        assertThat(sent).hasSize(6).allMatch(sent.get(0)::equals);
    }

    private ObjectNode verificationCommand(String type) {
        return json.createObjectNode().put("type", type).put("attemptId", "attempt-1").put("expectedAttemptVersion", 1)
                .put("reason", "Saw original post").put("externalPublishId", "post-._1");
    }

    private ObjectNode verification(JsonNode outbound) throws Exception {
        var result = response(outbound, "verified").put("workflowId", outbound.path("workflowId").asText())
                .put("action", PUBLICATION_VERIFY).put("status", "SUCCEEDED");
        result.putObject("payload").put("verificationId", "verification-1").put("attemptId", "attempt-1").put("attemptVersion", 1)
                .put("previousStatus", "OUTCOME_UNKNOWN").put("decision", "PUBLISHED").put("reason", "Saw original post")
                .put("operatorUserId", ACTOR).put("recordedAt", START.toString()).put("externalPublishId", "post-._1")
                .set("plan", plan(DEPARTMENT).path("ref"));
        return result;
    }

    private SupervisedPublicationCoordinator restart(Instant now) {
        return new SupervisedPublicationCoordinator(store, hashes, json, transport, Clock.fixed(now, ZoneOffset.UTC));
    }

    private JsonNode command(String request, ObjectNode input) throws Exception {
        return command(request, input, ACTOR, DEPARTMENT, List.of("PREPARE".equals(input.path("type").asText())
                ? PUBLICATION_PREPARE : PUBLICATION_PUBLISH));
    }

    private JsonNode command(String request, ObjectNode input, String actor, long department, List<String> operations) throws Exception {
        return command(RUN, request, input, actor, department, operations);
    }

    private JsonNode command(String run, String request, ObjectNode input, String actor, long department, List<String> operations) throws Exception {
        var binding = mock(ExecutionBinding.class);
        when(binding.executionHash()).thenReturn(AgentExecutionBindingCoordinator.publicationExecutionHash(hashes, actor,
                department, run, SESSION, request, input));
        try (var ignored = AgentAuthorizationScope.open(entry(run, actor, department, operations, binding))) {
            return lane.command(actor, department, run, SESSION, request, input);
        }
    }

    private JsonNode read(String actor, long department) throws Exception {
        return read(RUN, actor, department);
    }

    private JsonNode read(String run, String actor, long department) throws Exception {
        try (var ignored = AgentAuthorizationScope.open(entry(run, actor, department, List.of(PUBLICATION_READ), null))) {
            return lane.get(actor, department, run);
        }
    }

    private AgentAuthorizationScope.Entry entry(String run, String actor, long department, List<String> operations, ExecutionBinding binding) {
        var entry = mock(AgentAuthorizationScope.Entry.class);
        var context = mock(AuthorizationContext.class);
        var session = mock(AuthorizationSession.class);
        when(entry.session()).thenReturn(session);
        when(entry.requireActor(any())).thenReturn(actor);
        when(entry.executionBinding()).thenReturn(binding);
        when(session.context()).thenReturn(context);
        when(context.departmentId()).thenReturn(department);
        when(context.companyId()).thenReturn(11L);
        when(context.runId()).thenReturn(run);
        when(context.sessionId()).thenReturn(SESSION);
        when(context.allowedOperations()).thenReturn(operations);
        return entry;
    }

    private ObjectNode prepare() {
        var input = json.createObjectNode().put("type", "PREPARE").put("platform", "XIAOHONGSHU");
        input.putObject("approvedDraft").put("contentId", "draft-other-owner").put("revision", 3).put("contentHash", HASH);
        return input;
    }

    private ObjectNode decision(String type, JsonNode view) {
        var input = json.createObjectNode().put("type", type).put("approvalId", view.at("/approval/approvalId").textValue());
        input.set("subject", view.at("/approval/subject"));
        return input;
    }

    private ObjectNode plan(long department) throws Exception {
        return (ObjectNode) json.readTree("""
                {"ref":{"planId":"plan-1","planVersion":1,"snapshotHash":"%1$s"},
                 "target":{"platform":"XIAOHONGSHU","departmentId":"%2$d","accountId":"pinned-account","accountDisplayName":"Department account"},
                 "approvedDraft":{"approvalId":"draft-review","approvedAt":"2026-12-04T08:30:00Z","draft":{
                   "ref":{"contentId":"draft-other-owner","revision":3,"contentHash":"%1$s"},
                   "title":"Title","body":"Frozen copy","assetRefs":[],"assetHash":"%1$s",
                   "listingSnapshot":{"listingRef":{"sourceSystem":"legacy-local","sourceId":"21"},
                     "sourceRevision":"8","contentHash":"%1$s","status":"ON_SALE", "askingPrice":{"amount":"1990000.25","currency":"CNY"},
                     "observedAt":"2026-12-04T08:29:00Z"}}}}
                """.formatted(HASH, department));
    }

    private ObjectNode waitResult(JsonNode outbound, String phase, boolean login, ObjectNode plan) {
        var result = response(outbound, phase).put("status", "WAITING_HUMAN");
        var payload = result.putObject("payload").put("challengeId", "challenge-" + phase)
                .put("humanAction", login ? "marketing.restore-channel-login" : "marketing.confirm-publish")
                .put("expiresAt", START.plusSeconds(120).toString());
        payload.putArray("allowedDecisions").add(login ? "CHECK_LOGIN" : "PUBLISH");
        payload.putObject("subject").put("resourceType", "marketing-publication").put("resourceId", "plan-1").put("revision", "1");
        if (login) {
            var view = payload.putObject("view").put("qrRef", "short-lived-qr").put("expiresAt", START.plusSeconds(90).toString());
            view.set("target", plan.path("target"));
            view.set("plan", plan.path("ref"));
        } else payload.set("view", plan);
        return result;
    }

    private ObjectNode receipt(JsonNode outbound, String status) throws Exception {
        var result = response(outbound, "receipt").put("status", "SUCCEEDED");
        result.putObject("payload").put("receiptId", "receipt-1").put("attemptId", "attempt-1").put("attemptVersion", 1)
                .put("status", status).put("recordedAt", START.plusSeconds(3).toString()).set("plan", plan(DEPARTMENT).path("ref"));
        return result;
    }

    private ObjectNode response(JsonNode outbound, String phase) {
        return json.createObjectNode().put("schemaVersion", "1.0").put("contractVersion", "1.0").put("kind", "RESULT")
                .put("workflowId", RUN).put("messageId", "reply-" + phase).put("inReplyTo", outbound.path("messageId").textValue())
                .put("sentAt", START.toString()).put("sourceAgent", "marketing-agent").put("targetAgent", "supervisor")
                .put("action", PUBLICATION);
    }
}
