package com.bkanent.marketing.campaign;

import com.bkanent.common.a2a.workflow.WorkflowContractRegistry;
import com.bkanent.common.authz.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DepartmentPublicationWorkflowTest {
    private static final String HASH = "a".repeat(64);
    private static final String IMAGE = "3b648e15-ceb1-4d00-a375-14454bcfcc1b";
    private static final String ACTION = "marketing.publish.prepare";
    private static final Instant START = Instant.parse("2026-12-04T01:00:00Z");
    private final Clock clock = mock(Clock.class);
    private final ObjectMapper json = new ObjectMapper();
    private final VerifiedPublicationPort channelPort = mock(VerifiedPublicationPort.class);
    private final DepartmentPublicationAuthority authority = mock(DepartmentPublicationAuthority.class);
    private final DepartmentPublicationAuthority.Channel channel = new DepartmentPublicationAuthority.Channel(
            7L, 8L, "test-account", "fixture-endpoint", 1L, true);
    private EmbeddedDatabase database;
    private DepartmentPublicationWorkflow workflow;
    private DataSourceTransactionManager transactions;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setup() {
        database = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2)
                .addScript("classpath:campaign/publication-workflow-fixture.sql").build();
        var beans = new StaticListableBeanFactory(Map.of("channel", channelPort));
        when(clock.instant()).thenReturn(START);
        jdbc = new JdbcTemplate(database);
        jdbc.execute("SET MODE MySQL");
        jdbc.update("INSERT INTO marketing_draft_image_publication(image_uuid,image_revision,image_hash) VALUES (?,?,?)",
                IMAGE, 1, HASH);
        DepartmentPublicationDeliveryLedgerTest.loadSchema(database);
        var migration = java.nio.file.Path.of("sql/migrations/20261215_marketing_publication_prepare_origin.sql");
        if (!java.nio.file.Files.isRegularFile(migration)) migration = java.nio.file.Path.of("..").resolve(migration);
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                new org.springframework.core.io.FileSystemResource(migration),
                new org.springframework.core.io.FileSystemResource(migration.resolveSibling("20261215_marketing_publication_click_origin.sql")),
                new org.springframework.core.io.FileSystemResource(migration.resolveSibling("20261215_marketing_publication_login_origin.sql")))
                .execute(database);
        transactions = new DataSourceTransactionManager(database);
        workflow = workflow(beans.getBeanProvider(VerifiedPublicationPort.class));
    }

    @AfterEach
    void cleanup() { if (database != null) database.shutdown(); }

    @Test
    void loginCheckAnchorsExactlyOneOriginalWaitButNeverCreatesDelivery() {
        configureApprovedContent();
        when(channelPort.login(channel)).thenReturn(VerifiedPublicationPort.LoginState.SIGNED_OUT,VerifiedPublicationPort.LoginState.READY);
        givenQr(30);
        var publication=decision("publish-1",prepare(),"PUBLISH");
        var pending=workflow.apply(publication,42L,8L,"run","session",11L,()->{ });
        var check=decision("one-check",pending,"CHECK_LOGIN");
        var ready=workflow.apply(check,42L,8L,"run","session",11L,()->{ });
        assertThat(ready.at("/payload/humanAction").textValue()).isEqualTo("marketing.confirm-publish");
        assertThat(workflow.apply(check,42L,8L,"run","session",11L,()->{ })).isEqualTo(ready);
        assertThat(jdbc.queryForMap("""
                SELECT l.publish_message_id,l.wait_message_id,l.company_id,l.message_id
                 FROM marketing_publication_login_origin l
                 JOIN marketing_publication_click_origin c ON c.task_id=l.task_id AND c.message_id=l.publish_message_id
                 JOIN marketing_publication_workflow_receipt r ON r.task_id=l.task_id AND r.message_id=l.message_id
                     AND r.command_hash=l.command_hash
                 WHERE c.admission_kind='WAIT_LOGIN' AND c.attempt_id IS NULL
                """)).containsEntry("PUBLISH_MESSAGE_ID","publish-1").containsEntry("MESSAGE_ID","one-check")
                .containsEntry("WAIT_MESSAGE_ID",pending.path("messageId").textValue()).containsEntry("COMPANY_ID",11L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_attempt",Integer.class)).isZero();
    }

    @Test
    void explicitClickWaitsForLoginWithNoAttemptAndReplayKeepsSameOrigin() {
        configureApprovedContent();
        when(channelPort.login(channel)).thenReturn(VerifiedPublicationPort.LoginState.SIGNED_OUT);
        givenQr(30);
        var confirm=prepare();
        var request=decision("direct-publish",confirm,"PUBLISH");
        var result=workflow.apply(request,42L,8L,"run","session",11L,()->{ });
        assertThat(result.at("/payload/humanAction").textValue()).isEqualTo("marketing.restore-channel-login");
        assertThat(workflow.apply(request,42L,8L,"run","session",11L,()->{ })).isEqualTo(result);
        assertThat(jdbc.queryForMap("""
                SELECT o.admission_kind,o.company_id,o.wait_message_id,o.attempt_id,o.attempt_receipt_id
                  FROM marketing_publication_click_origin o
                  JOIN marketing_publication_workflow_receipt r
                    ON r.task_id=o.task_id AND r.message_id=o.message_id AND r.command_hash=o.command_hash
                """)).containsEntry("ADMISSION_KIND","WAIT_LOGIN").containsEntry("COMPANY_ID",11L)
                .containsEntry("WAIT_MESSAGE_ID",confirm.path("messageId").textValue())
                .containsEntry("ATTEMPT_ID",null).containsEntry("ATTEMPT_RECEIPT_ID",null);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_attempt",Integer.class)).isZero();
    }

    @Test
    void clickOriginFailureRollsBackClaimBeforeQueueAdapterCanRun() throws Exception {
        applyMqMigration();
        var producer=mock(VerifiedPublicationPort.Queue.class);
        configureApprovedContent(producer);
        configureQueue(producer);
        var confirm=prepare();
        var click=decision("rollback-click",confirm,"PUBLISH");
        jdbc.execute("ALTER TABLE marketing_publication_click_origin ADD CHECK(company_id<>11)");
        assertThatThrownBy(()->workflow.apply(click,42L,8L,"run","session",11L,()->{ }))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_attempt",Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT stage FROM marketing_publication_workflow",String.class)).isEqualTo("WAITING_CONFIRM");
        verify(producer,never()).enqueue(any(),any(),any());
    }

    @Test
    void prepareOriginJoinsActualReceiptWithoutBackfillingLegacyOrChangingOriginalPlan() {
        configureApprovedContent();
        var old = initialRequest("legacy");
        var legacy = send(old);
        assertThat(workflow.apply(old, 42L, 8L, "legacy", "session", 11L, () -> { })).isEqualTo(legacy);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_prepare_origin", Integer.class)).isZero();

        var request = initialRequest("run");
        var result = workflow.apply(request, 42L, 8L, "run", "session", 11L, () -> { });
        assertThat(result.path("status").asText()).isEqualTo("WAITING_HUMAN");
        var plan = result.at("/payload/view/ref");
        assertThat(jdbc.queryForMap("""
                SELECT o.company_id,o.department_id,o.actor_user_id,o.content_revision,o.content_hash,
                       o.plan_id,o.plan_version,o.snapshot_hash,o.result_message_id
                  FROM marketing_publication_prepare_origin o
                  JOIN marketing_publication_workflow_receipt r
                    ON r.task_id=o.task_id AND r.message_id=o.message_id AND r.command_hash=o.command_hash
                """)).containsEntry("COMPANY_ID",11L).containsEntry("DEPARTMENT_ID",8L)
                .containsEntry("ACTOR_USER_ID",42L).containsEntry("CONTENT_REVISION",1L)
                .containsEntry("CONTENT_HASH",HASH).containsEntry("PLAN_ID",plan.path("planId").textValue())
                .containsEntry("PLAN_VERSION",plan.path("planVersion").longValue())
                .containsEntry("SNAPSHOT_HASH",plan.path("snapshotHash").textValue())
                .containsEntry("RESULT_MESSAGE_ID",result.path("messageId").textValue());
        assertThat(workflow.apply(request, 42L, 8L, "run", "session", 11L, () -> { })).isEqualTo(result);
        request.withObject("/payload/approvedDraft").put("contentHash", "b".repeat(64));
        assertThatThrownBy(() -> workflow.apply(request, 42L, 8L, "run", "session", 11L, () -> { }))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(jdbc.queryForObject("SELECT company_id FROM marketing_publication_prepare_origin",Long.class)).isEqualTo(11L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_attempt",Integer.class)).isZero();
        verify(channelPort, never()).login(any());
    }

    @Test
    void originConstraintFailureRollsBackReceiptAndPlan() {
        configureApprovedContent();
        jdbc.execute("ALTER TABLE marketing_publication_prepare_origin ADD CHECK (company_id<>11)");
        assertThatThrownBy(() -> workflow.apply(initialRequest("run"), 42L, 8L, "run", "session", 11L, () -> { }))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_workflow_receipt",Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_workflow",Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_plan_image_ref",Integer.class)).isZero();
    }

    @Test
    void channelLoginCannotPublishAndReturnsSamePlanForFreshExplicitConfirmation() {
        configureApprovedContent();
        when(channelPort.login(channel)).thenReturn(VerifiedPublicationPort.LoginState.SIGNED_OUT, VerifiedPublicationPort.LoginState.READY);
        givenQr(30);
        var request = initialRequest("run");
        var confirm = send(request);
        assertThat(confirm.at("/payload/humanAction").textValue()).isEqualTo("marketing.confirm-publish");
        assertThat(send(request)).isEqualTo(confirm);
        var ref = confirm.at("/payload/view/ref");
        assertThat(jdbc.queryForMap("SELECT * FROM marketing_publication_plan_image_ref"))
                .containsEntry("TASK_ID", "request-1").containsEntry("IMAGE_UUID", IMAGE)
                .containsEntry("IMAGE_REVISION", 1L).containsEntry("IMAGE_HASH", HASH)
                .containsEntry("CONTENT_ID", "mwd-1").containsEntry("CONTENT_REVISION", 1L).containsEntry("CONTENT_HASH", HASH)
                .containsEntry("ACTOR_USER_ID", 42L).containsEntry("DEPARTMENT_ID", 8L)
                .containsEntry("PLATFORM", "XIAOHONGSHU").containsEntry("ACCOUNT_ID", 7L).containsEntry("BINDING_VERSION", 1L)
                .containsEntry("PLAN_ID", ref.path("planId").textValue()).containsEntry("PLAN_VERSION", ref.path("planVersion").longValue())
                .containsEntry("SNAPSHOT_HASH", ref.path("snapshotHash").textValue());
        verify(channelPort, never()).login(any());
        var login = send(decision("click-1", confirm, "PUBLISH"));
        assertThat(login.at("/payload/humanAction").textValue()).isEqualTo("marketing.restore-channel-login");
        assertThat(login.at("/payload/view/qrRef").textValue()).isEqualTo("opaque-qr");
        var check = decision("check-1", login, "CHECK_LOGIN");
        var fresh = send(check);
        assertThat(fresh.at("/payload/view")).isEqualTo(confirm.at("/payload/view"));
        assertThat(fresh.at("/payload/challengeId")).isNotEqualTo(confirm.at("/payload/challengeId"));
        assertThat(send(check)).isEqualTo(fresh);
        assertThatThrownBy(() -> send(decision("late", confirm, "PUBLISH"))).isInstanceOf(IllegalArgumentException.class);
        assertThat(send(decision("click-2", fresh, "PUBLISH")).at("/payload/code").textValue())
                .isEqualTo("PUBLICATION_DELIVERY_NOT_CONFIGURED");
    }

    @Test
    void unavailableApprovedContentWithoutAnImageUpgradeKeepsItsOriginalReason() {
        configureApprovedContent();
        var plan = prepare();
        when(channelPort.resolveApprovedContent(ref(), channel)).thenReturn(null);
        var click = decision("missing-content", plan, "PUBLISH");
        var rejected = send(click);
        assertThat(rejected.at("/payload/code").textValue()).isEqualTo("CONTENT_NOT_APPROVED");
        assertThat(send(click)).isEqualTo(rejected);
        verify(channelPort, never()).login(any());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_attempt", Integer.class)).isZero();
    }

    @Test
    void aReceiptWriteFailureRollsBackTheFrozenReferencesAndTask() {
        configureApprovedContent();
        jdbc.execute("ALTER TABLE marketing_publication_workflow_receipt ADD CHECK (message_id <> 'request-1')");
        assertThatThrownBy(this::prepare).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_plan_image_ref", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_workflow", Integer.class)).isZero();
    }

    @Test
    void frozenImagePreviewRequiresOwnedPlanAndExactSnapshot() {
        configureApprovedContent();
        when(channelPort.preview(eq(channel), any())).thenReturn(new byte[]{1, 2});
        var confirm = prepare();
        String snapshot = confirm.at("/payload/view/ref/snapshotHash").textValue();
        var context = mock(com.bkanent.common.authz.AuthorizationContext.class);
        when(context.actorId()).thenReturn("42");
        when(context.departmentId()).thenReturn(8L);
        var verified = mock(com.bkanent.common.a2a.VerifiedDomainAuthorization.VerifiedContext.class);
        when(verified.context()).thenReturn(context);
        try (var auth = mockStatic(com.bkanent.common.a2a.VerifiedDomainAuthorization.class)) {
            auth.when(com.bkanent.common.a2a.VerifiedDomainAuthorization::requireVerifiedContext).thenReturn(verified);
            assertThat(workflow.preview("run", snapshot, IMAGE)).containsExactly(1, 2);
            assertThat(workflow.preview("run", HASH, IMAGE)).isNull();
            when(context.departmentId()).thenReturn(99L);
            assertThat(workflow.preview("run", snapshot, IMAGE)).isNull();
            when(context.departmentId()).thenReturn(8L);
            when(context.actorId()).thenReturn("43");
            assertThat(workflow.preview("run", snapshot, IMAGE)).isNull();
        }
        verify(channelPort, times(1)).preview(eq(channel), any());
    }

    @Test
    void expiredQrCannotResumeEvenWhenTheFrozenPlanStillHasTime() {
        configureApprovedContent();
        when(channelPort.login(channel)).thenReturn(VerifiedPublicationPort.LoginState.SIGNED_OUT, VerifiedPublicationPort.LoginState.READY);
        givenQr(30);
        var confirm = prepare();
        var login = send(decision("click-1", confirm, "PUBLISH"));
        when(clock.instant()).thenReturn(START.plusSeconds(30));
        var check = decision("late-check", login, "CHECK_LOGIN");
        var failed = send(check);
        assertThat(failed.at("/payload/code").textValue()).isEqualTo("CONFIRMATION_EXPIRED");
        assertThat(send(check)).isEqualTo(failed);
        verify(channelPort, times(1)).login(channel);
    }

    @Test
    void loginCheckThatFinishesAfterItsDeadlineCannotCreateANewConfirmation() {
        configureApprovedContent();
        when(channelPort.login(channel)).thenReturn(VerifiedPublicationPort.LoginState.SIGNED_OUT).thenAnswer(invocation -> {
            when(clock.instant()).thenReturn(START.plusSeconds(30));
            return VerifiedPublicationPort.LoginState.READY;
        });
        givenQr(30);
        var confirm = prepare();
        var login = send(decision("click-1", confirm, "PUBLISH"));
        assertThat(send(decision("check-1", login, "CHECK_LOGIN")).at("/payload/code").textValue())
                .isEqualTo("CONFIRMATION_EXPIRED");
    }

    @Test
    void anotherDepartmentCannotResumeAndRevocationStopsBeforeLogin() {
        configureApprovedContent();
        var confirm = prepare();
        var click = decision("click-1", confirm, "PUBLISH");
        assertThatThrownBy(() -> workflow.apply(click, 42L, 9L,
                "run", "session", () -> { })).isInstanceOf(IllegalArgumentException.class);
        when(authority.requireRight(eq(channel), any())).thenThrow(CampaignDomainException.forbidden("right revoked"));
        assertThat(send(click).path("status").textValue()).isEqualTo("FAILED");
        verify(channelPort, never()).login(any());
    }

    @Test
    void onlyFreshPublishUsesDurableAttemptAndExactReplayDoesNotSendAgain() {
        var sender = configureSender();
        when(sender.login(channel)).thenReturn(VerifiedPublicationPort.LoginState.SIGNED_OUT, VerifiedPublicationPort.LoginState.READY);
        when(sender.loginReference(eq(channel), eq(42L), anyLong())).thenReturn(
                new VerifiedPublicationPort.LoginReference("opaque-qr", START.plusSeconds(30).toEpochMilli()));
        when(sender.publish(eq(channel), any(), any())).thenAnswer(call -> {
            var ledger = new DepartmentPublicationDeliveryLedger(new JdbcTemplate(database));
            assertThat(ledger.find(new DepartmentPublicationDeliveryLedger.Key("request-1", "click-2")))
                    .hasValueSatisfying(attempt -> assertThat(attempt.status())
                            .isEqualTo(DepartmentPublicationDeliveryLedger.Status.CLAIMED));
            return new VerifiedPublicationPort.DeliveryResult(VerifiedPublicationPort.DeliveryStatus.SUCCEEDED, null);
        });
        var first = prepare();
        var login = send(decision("click-1", first, "PUBLISH"));
        var fresh = send(decision("check-1", login, "CHECK_LOGIN"));
        verify(sender, never()).publish(any(), any(), any());
        var click = decision("click-2", fresh, "PUBLISH");
        var completed = send(click);
        assertThat(completed.at("/payload/status").asText()).isEqualTo("SUCCEEDED");
        assertThat(completed.at("/payload/attemptId").asText()).isNotEmpty();
        assertThat(completed.path("payload").has("externalPublishId")).isFalse();
        when(clock.instant()).thenReturn(START.plusSeconds(1800));
        assertThat(send(click)).isEqualTo(completed);
        assertThatThrownBy(() -> send(decision("extra-click", fresh, "PUBLISH"))).isInstanceOf(IllegalArgumentException.class);
        verify(sender, times(1)).publish(eq(channel), any(), any());
    }

    @Test
    void uncertainDeliveryPersistsUnknownAndDoesNotAutomaticallyRetry() {
        var sender = configureSender();
        when(sender.login(channel)).thenReturn(VerifiedPublicationPort.LoginState.READY);
        when(sender.publish(eq(channel), any(), any())).thenThrow(new IllegalStateException("test response lost"));
        var click = decision("click-1", prepare(), "PUBLISH");
        var result = send(click);
        assertThat(result.at("/payload/status").asText()).isEqualTo("OUTCOME_UNKNOWN");
        assertThat(send(click)).isEqualTo(result);
        verify(sender, times(1)).publish(eq(channel), any(), any());
    }

    @Test
    void interruptedWorkerLeavesCommittedClaimAndExpiredReplayReturnsUnknownWithoutSending() {
        var sender = configureSender();
        when(sender.login(channel)).thenReturn(VerifiedPublicationPort.LoginState.READY);
        when(sender.publish(eq(channel), any(), any())).thenThrow(new AssertionError("fixture interrupted after send"));
        var click = decision("click-1", prepare(), "PUBLISH");
        assertThatThrownBy(() -> send(click)).isInstanceOf(AssertionError.class).hasMessageContaining("fixture interrupted");
        assertThatThrownBy(() -> send(click)).isInstanceOf(IllegalStateException.class).hasMessage("PUBLICATION_ATTEMPT_PENDING");
        jdbc.update("UPDATE marketing_publication_delivery_attempt SET lease_expires_at=? WHERE task_id=? AND message_id=?",
                java.sql.Timestamp.from(Instant.EPOCH), "request-1", "click-1");
        when(clock.instant()).thenReturn(START.plusSeconds(1800));
        var recovered = send(click);
        assertThat(recovered.at("/payload/status").asText()).isEqualTo("OUTCOME_UNKNOWN");
        assertThat(send(click)).isEqualTo(recovered);
        verify(sender, times(1)).publish(eq(channel), any(), any());
    }

    @Test
    void earlierSuccessAndUnknownBlockOnlyTheirExactTargetsAfterLaterFailures() {
        var sender = configureSender();
        var unknown = new DepartmentPublicationAuthority.Channel(9L, 8L, "fixture-unknown", "fixture-endpoint", 1L, true);
        var untouched = new DepartmentPublicationAuthority.Channel(10L, 8L, "fixture-new", "fixture-endpoint", 1L, true);
        configureApprovedContent(sender, unknown);
        configureApprovedContent(sender, untouched);
        when(sender.login(any())).thenReturn(VerifiedPublicationPort.LoginState.READY);
        when(sender.publish(any(), any(), any())).thenReturn(
                new VerifiedPublicationPort.DeliveryResult(VerifiedPublicationPort.DeliveryStatus.SUCCEEDED, null));
        prior("earlier-success", 7L, "SUCCEEDED");
        prior("earlier-unknown", 9L, "OUTCOME_UNKNOWN");
        prior("later-failure-7", 7L, "FAILED");
        prior("later-failure-9", 9L, "FAILED");

        when(authority.selectForPublication()).thenReturn(channel);
        var success = send(decision("click-success", prepare(), "PUBLISH"));
        assertThat(success.at("/payload/code").asText()).isEqualTo("PUBLICATION_TARGET_ALREADY_SENT");
        when(authority.selectForPublication()).thenReturn(unknown);
        var unknownClick = decision("click-unknown", prepare("run-unknown"), "PUBLISH");
        var blocked = send(unknownClick);
        assertThat(blocked.at("/payload/code").asText()).isEqualTo("PUBLICATION_TARGET_NEEDS_REVIEW");
        assertThat(send(unknownClick)).isEqualTo(blocked);
        verify(sender, never()).publish(any(), any(), any());

        when(authority.selectForPublication()).thenReturn(untouched);
        var untouchedClick = decision("click-untouched", prepare("run-untouched"), "PUBLISH");
        var completed = send(untouchedClick);
        assertThat(completed.at("/payload/status").asText()).isEqualTo("SUCCEEDED");
        assertThat(send(untouchedClick)).isEqualTo(completed);
        verify(sender, times(1)).publish(eq(untouched), any(), any());
        assertThat(jdbc.queryForList("SELECT status FROM marketing_publication_delivery_attempt WHERE task_id=? ORDER BY message_id",
                String.class, "old-task")).containsExactly("SUCCEEDED", "OUTCOME_UNKNOWN", "FAILED", "FAILED");
    }

    @Test
    void concurrentRunsWithTheSameTargetCannotBothClaimDelivery() throws Exception {
        var sender = configureSender();
        var first = decision("first-click", prepare(), "PUBLISH");
        var second = decision("second-click", prepare("parallel"), "PUBLISH");
        var checkedLogin = new CountDownLatch(2);
        when(sender.login(channel)).thenAnswer(call -> {
            checkedLogin.countDown();
            assertThat(checkedLogin.await(5, TimeUnit.SECONDS)).isTrue();
            return VerifiedPublicationPort.LoginState.READY;
        });
        // Stand in for the real account row held through the claim transaction, not a JVM serialization primitive.
        jdbc.execute("CREATE TABLE fixture_account_fence (account_id BIGINT PRIMARY KEY)");
        jdbc.update("INSERT INTO fixture_account_fence VALUES (?)", channel.accountId());
        when(authority.requireForDispatch(channel.accountId())).thenAnswer(call -> {
            jdbc.queryForObject("SELECT account_id FROM fixture_account_fence WHERE account_id=? FOR UPDATE",
                    Long.class, channel.accountId());
            return channel;
        });
        when(sender.publish(eq(channel), any(), any())).thenReturn(
                new VerifiedPublicationPort.DeliveryResult(VerifiedPublicationPort.DeliveryStatus.SUCCEEDED, null));
        var workers = Executors.newFixedThreadPool(2);
        try {
            var result1 = workers.submit(() -> send(first));
            var result2 = workers.submit(() -> send(second));
            var results = List.of(result1.get(10, TimeUnit.SECONDS), result2.get(10, TimeUnit.SECONDS));
            assertThat(results).extracting(result -> result.path("status").asText())
                    .containsExactlyInAnyOrder("SUCCEEDED", "FAILED");
            assertThat(results.stream().filter(result -> "FAILED".equals(result.path("status").asText())).findFirst().orElseThrow()
                    .at("/payload/code").asText()).isIn("PUBLICATION_TARGET_ALREADY_SENT", "PUBLICATION_TARGET_NEEDS_REVIEW");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_attempt", Integer.class)).isEqualTo(1);
            verify(sender, times(1)).publish(eq(channel), any(), any());
        } finally {
            workers.shutdownNow();
        }
    }

    private void prior(String message, long account, String status) {
        var ledger = new DepartmentPublicationDeliveryLedger(jdbc);
        var key = new DepartmentPublicationDeliveryLedger.Key("old-task", message);
        var use = new DepartmentPublicationDeliveryLedger.RightUse("use-1", IMAGE, 1, HASH, "SALES_PROMOTION");
        var facts = new DepartmentPublicationDeliveryLedger.Facts(42, 8, account, 1, "XIAOHONGSHU",
                "old-plan", 1, HASH, "mwd-1", 1, HASH, List.of(use));
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            ledger.createOrRead(key, facts);
            var claim = ledger.claim(key, Duration.ofSeconds(30)).orElseThrow();
            assertThat(ledger.finalizeClaim(claim, DepartmentPublicationDeliveryLedger.Outcome.valueOf(status), null)).isTrue();
        });
    }

    @Test
    void newerImageBlocksTheOldPlanBeforeAnyAttemptEvenIfAdapterReturnsTheOldApproval() {
        var sender = configureSender();
        when(sender.login(channel)).thenReturn(VerifiedPublicationPort.LoginState.READY);
        var confirmation = prepare();
        jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=?,image_hash=? WHERE image_uuid=?",
                2, "b".repeat(64), IMAGE);
        var result = send(decision("click-1", confirmation, "PUBLISH"));
        assertThat(result.at("/payload/code").asText()).isEqualTo("PLAN_VERSION_CONFLICT");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_attempt", Integer.class)).isZero();
        verify(sender, never()).publish(any(), any(), any());
    }

    @Test
    void newerImageInvalidatesTheOldLoginWaitWithoutIssuingAnotherConfirmation() {
        configureApprovedContent();
        when(channelPort.login(channel)).thenReturn(VerifiedPublicationPort.LoginState.SIGNED_OUT);
        givenQr(30);
        var waitingLogin = send(decision("click-1", prepare(), "PUBLISH"));
        assertThat(waitingLogin.at("/payload/humanAction").asText()).isEqualTo("marketing.restore-channel-login");
        jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=?,image_hash=? WHERE image_uuid=?",
                2, "b".repeat(64), IMAGE);
        var restore = decision("check-1", waitingLogin, "CHECK_LOGIN");
        Integer priorReceipts = jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_workflow_receipt", Integer.class);
        var result = send(restore);
        assertThat(result.at("/payload/code").asText()).isEqualTo("PLAN_VERSION_CONFLICT");
        // 丢弃首个拒绝响应后，原键仅读拒绝回执，不重新检查登录、不发新的确认。
        assertThat(send(restore)).isEqualTo(result);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_workflow_receipt", Integer.class))
                .isEqualTo(priorReceipts + 1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_attempt", Integer.class)).isZero();
        verify(channelPort, times(1)).login(channel);
        verify(channelPort, times(1)).loginReference(eq(channel), eq(42L), anyLong());
    }

    @Test
    void lossOfFrozenRightAtDispatchBlocksTheSenderAfterConfirmation() {
        var sender = configureSender();
        when(sender.login(channel)).thenReturn(VerifiedPublicationPort.LoginState.READY);
        doThrow(CampaignDomainException.forbidden("right revoked")).when(authority)
                .requireExactRightForDispatch(eq(channel), any(), eq("use-1"));
        var result = send(decision("click-1", prepare(), "PUBLISH"));
        assertThat(result.at("/payload/status").asText()).isEqualTo("FAILED");
        verify(sender, never()).publish(any(), any(), any());
    }

    @Test
    void queueInventoryReadsTheFrozenWaitingPlanWithoutLoginSendOrExtendingIt() throws Exception {
        applyMqMigration();
        when(clock.instant()).thenReturn(Instant.now());
        var producer = mock(VerifiedPublicationPort.Queue.class);
        configureApprovedContent(producer);
        configureQueue(producer);
        var plan = prepare().at("/payload/view");
        var inventory = new PublicationWaitingQuery(jdbc, authority, json);
        var untouched = jdbc.queryForMap("SELECT * FROM marketing_publication_workflow WHERE task_id='request-1'");
        try (var scope = queueInventoryScope()) {
            var page = inventory.queueInventory(7, "", 1);
            assertThat(page.items()).hasSize(1);
            var item = page.items().get(0);
            assertThat(item.taskId()).isEqualTo("request-1");
            assertThat(item.planId()).isEqualTo(plan.at("/ref/planId").asText());
            assertThat(item.planVersion()).isEqualTo(plan.at("/ref/planVersion").asLong());
            assertThat(item.snapshotHash()).isEqualTo(plan.at("/ref/snapshotHash").asText());
            assertThat(item.contentId()).isEqualTo("mwd-1");
            assertThat(item.contentRevision()).isEqualTo(1);
            assertThat(item.expiresAt().toEpochMilli()).isEqualTo(untouched.get("EXPIRES_MS"));
            assertThat(item.status()).isEqualTo("WAITING_CONFIRM");
            assertThat(inventory.queueInventory(7, item.taskId(), 1).items()).isEmpty();
            assertThat(jdbc.queryForMap("SELECT * FROM marketing_publication_workflow WHERE task_id='request-1'"))
                    .isEqualTo(untouched);

            var use = new DepartmentPublicationAuthority.Use("mwd-1", 1, HASH, IMAGE, 1, HASH, "SALES_PROMOTION");
            when(authority.requireRight(channel, use)).thenReturn("new-right");
            assertThat(inventory.queueInventory(7, "", 1).items().get(0).status()).isEqualTo("RECHECK_REQUIRED");
            when(authority.requireRight(channel, use)).thenReturn("use-1");
            jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=2 WHERE image_uuid=?", IMAGE);
            assertThat(inventory.queueInventory(7, "", 1).items().get(0).status()).isEqualTo("RECHECK_REQUIRED");
            jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=1 WHERE image_uuid=?", IMAGE);
            jdbc.update("UPDATE marketing_publication_plan_image_ref SET plan_version=2 WHERE task_id='request-1'");
            assertThat(inventory.queueInventory(7, "", 1).items().get(0).status()).isEqualTo("RECHECK_REQUIRED");
            jdbc.update("UPDATE marketing_publication_plan_image_ref SET plan_version=1 WHERE task_id='request-1'");

            jdbc.update("UPDATE marketing_publication_workflow SET stage='DISPATCHING' WHERE task_id='request-1'");
            assertThat(inventory.queueInventory(7, "", 1).items()).isEmpty();
            jdbc.update("UPDATE marketing_publication_workflow SET stage='WAITING_CONFIRM',expires_ms=? WHERE task_id='request-1'",
                    Instant.now().minusSeconds(60).toEpochMilli());
            assertThat(inventory.queueInventory(7, "", 1).items()).isEmpty();
            jdbc.execute("ALTER TABLE marketing_publication_plan_image_ref RENAME TO fixture_unavailable_plan_ref");
            assertThatThrownBy(() -> inventory.queueInventory(7, "", 1))
                    .isInstanceOfSatisfying(AuthzException.class,
                            error -> assertThat(error.code()).isEqualTo(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE));
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_attempt", Integer.class)).isZero();
        verify(producer, never()).enqueue(any(), any(), any());
        verify(producer, never()).login(any());
    }

    @Test
    void mqAckCompletesTheOriginalConfirmationWithoutCallingLoginOrPretendingExternalPublication() throws Exception {
        applyMqMigration();
        for (String file : List.of("20261026_marketing_campaign_lifecycle.sql", "20261204_campaign_department_authority.sql")) {
            var path = java.nio.file.Path.of("sql/migrations", file);
            if (!java.nio.file.Files.isRegularFile(path)) path = java.nio.file.Path.of("..").resolve(path);
            new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                    new org.springframework.core.io.FileSystemResource(path)).execute(database);
        }
        jdbc.update("""
                INSERT INTO marketing_campaign_account(id,platform,external_account_ref,permission_code,data_mode,active)
                VALUES (7,'XIAOHONGSHU','test-account','isolated-workflow','REAL',1)
                """);
        jdbc.update("""
                INSERT INTO marketing_department_channel(account_id,department_id,external_user_id,endpoint_key,bound_by)
                VALUES (7,8,'test-account','fixture-endpoint',42)
                """);
        jdbc.update("""
                INSERT INTO marketing_publication_right(right_id,account_id,binding_version,content_id,content_revision,
                   content_hash,image_uuid,image_version,image_hash,purpose,approved_by,evidence_ref,approved_at)
                VALUES ('use-1',7,1,'mwd-1',1,?,?,1,?,'SALES_PROMOTION',42,'isolated-workflow-right',?)
                """, HASH, IMAGE, HASH, java.sql.Timestamp.from(Instant.now().minusSeconds(120)));
        var producer = mock(VerifiedPublicationPort.Queue.class);
        configureApprovedContent(producer);
        configureQueue(producer);
        when(producer.enqueue(any(), any(), any())).thenReturn(VerifiedPublicationPort.DeliveryStatus.ENQUEUED);

        when(clock.instant()).thenReturn(Instant.now());
        var plan = prepare();
        prepare("same-target-pending");
        assertThat(plan.at("/payload/view/deliveryMode").asText()).isEqualTo("ROCKETMQ");
        var command = decision("queue-once", plan, "PUBLISH");
        var result = send(command);
        assertThat(result.path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(result.at("/payload/status").asText()).isEqualTo("ENQUEUED");
        assertThat(result.at("/payload/queueMessageKey")).isEqualTo(result.at("/payload/attemptId"));
        assertThat(result.at("/payload/externalPublishId").isMissingNode()).isTrue();
        assertThat(send(command)).isEqualTo(result);
        assertThat(jdbc.queryForList("SELECT status FROM marketing_publication_delivery_attempt", String.class))
                .containsExactly("ENQUEUED");
        assertThat(jdbc.queryForList("SELECT platform FROM marketing_publication_delivery_attempt", String.class))
                .containsExactly(VerifiedPublicationPort.Queue.LEDGER_PLATFORM);
        assertThat(new PublicationRightsDispositionLedger(jdbc).findExactUse(result.at("/payload/attemptId").asText(), IMAGE)).isEmpty();
        when(authority.require(7, DepartmentPublicationAuthority.Operation.PUBLISH)).thenReturn(channel);
        try (var scope = queueInventoryScope()) {
            assertThat(new PublicationVerificationQuery(new PublicationTargetHistory(jdbc), authority)
                    .unresolvedQueue(7, "", 10).items()).isEmpty();
            assertThat(new PublicationWaitingQuery(jdbc, authority, json).queueInventory(7, "", 10).items()).isEmpty();
        }
        var snapshot = new TransactionTemplate(transactions);
        snapshot.setReadOnly(true);
        snapshot.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_SERIALIZABLE);
        // 用原工作流真正写入的冻结 JSON、用权、消息键及回执验证，而非从测试侧另造冻结格式。
        var unaffected = snapshot.execute(tx -> PublicationHandoffListingQueueLossLedger.read(jdbc, 42, 8, Instant.now()));
        assertThat(unaffected).isEmpty();
        var revoked = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        jdbc.update("UPDATE marketing_publication_right SET revoked_at=?,revoked_by=42 WHERE right_id='use-1'",
                java.sql.Timestamp.from(revoked));
        var affected = snapshot.execute(tx -> PublicationHandoffListingQueueLossLedger.read(jdbc, 42, 8, revoked));
        assertThat(affected).singleElement().satisfies(item -> {
            assertThat(item.queueMessageKey()).isEqualTo(result.at("/payload/attemptId").textValue());
            assertThat(item.receiptId()).isEqualTo(result.at("/payload/receiptId").textValue());
            assertThat(item.affectedImages()).singleElement().satisfies(image -> {
                assertThat(image.position()).isEqualTo(1);
                assertThat(image.endedAt()).isEqualTo(revoked);
            });
        });
        verify(producer, times(1)).enqueue(any(), any(), any());
        verify(producer, never()).login(any());
        verify(producer, never()).loginReference(any(), anyLong(), anyLong());
    }

    @Test
    void mqUnknownRejectsSuccessAndReplaysOriginalFailureWithoutSendingAgain() throws Exception {
        applyMqMigration();
        var producer = mock(VerifiedPublicationPort.Queue.class);
        configureApprovedContent(producer);
        configureQueue(producer);
        when(producer.enqueue(any(), any(), any())).thenReturn(VerifiedPublicationPort.DeliveryStatus.OUTCOME_UNKNOWN);

        when(clock.instant()).thenReturn(Instant.now());
        var plan = prepare();
        prepare("same-target-pending");
        var command = decision("queue-no-ack", plan, "PUBLISH");
        var failed = workflow.apply(command,42L,8L,"run","session",11L,()->{ });
        assertThat(jdbc.queryForMap("""
                SELECT o.admission_kind,o.company_id,o.attempt_id,o.attempt_receipt_id
                  FROM marketing_publication_click_origin o
                  JOIN marketing_publication_delivery_attempt a ON a.attempt_id=o.attempt_id
                     AND a.receipt_id=o.attempt_receipt_id AND a.task_id=o.task_id AND a.message_id=o.message_id
                  JOIN marketing_publication_workflow_receipt r
                     ON r.task_id=o.task_id AND r.message_id=o.message_id AND r.command_hash=o.command_hash
                """)).containsEntry("ADMISSION_KIND","ATTEMPT_CLAIM").containsEntry("COMPANY_ID",11L)
                .containsEntry("ATTEMPT_ID",failed.at("/payload/diagnosticId").textValue());
        assertThat(failed.path("status").asText()).isEqualTo("FAILED");
        assertThat(failed.at("/payload/code").asText()).isEqualTo("PUBLICATION_QUEUE_OUTCOME_UNKNOWN");
        assertThat(send(command)).isEqualTo(failed);
        assertThat(jdbc.queryForList("SELECT status FROM marketing_publication_delivery_attempt", String.class))
                .containsExactly("OUTCOME_UNKNOWN");
        when(authority.require(7, DepartmentPublicationAuthority.Operation.PUBLISH)).thenReturn(channel);
        var inventory = new PublicationVerificationQuery(new PublicationTargetHistory(jdbc), authority);
        var stored = jdbc.queryForMap("SELECT * FROM marketing_publication_delivery_attempt");
        try (var scope = queueInventoryScope()) {
            assertThat(new PublicationWaitingQuery(jdbc, authority, json).queueInventory(7, "", 10).items()).isEmpty();
            var page = inventory.unresolvedQueue(7, "", 1);
            assertThat(page.items()).hasSize(1);
            var item = page.items().get(0);
            assertThat(item.queueMessageKey()).isEqualTo(stored.get("ATTEMPT_ID"));
            assertThat(item.receiptId()).isEqualTo(stored.get("RECEIPT_ID"));
            assertThat(item.planId()).isEqualTo(stored.get("PLAN_ID"));
            assertThat(item.attemptVersion()).isEqualTo(3);
            assertThat(item.status()).isEqualTo("QUEUE_OUTCOME_UNKNOWN");
            assertThat(inventory.unresolvedQueue(7, "", 1)).isEqualTo(page);
            assertThat(jdbc.queryForMap("SELECT * FROM marketing_publication_delivery_attempt")).isEqualTo(stored);

            // 合成崩溃后遗留占用；只读接口不能调用清理器将同一尝试写成新版本。
            jdbc.update("""
                    UPDATE marketing_publication_delivery_attempt SET status='CLAIMED',attempt_version=2,
                      lease_token='fixture-expired',lease_expires_at=?,recorded_at=NULL
                    """, java.sql.Timestamp.from(Instant.now().minusSeconds(60)));
            var expired = inventory.unresolvedQueue(7, "", 1).items().get(0);
            assertThat(expired.queueMessageKey()).isEqualTo(item.queueMessageKey());
            assertThat(expired.attemptVersion()).isEqualTo(2);
            assertThat(expired.status()).isEqualTo("QUEUE_OUTCOME_UNKNOWN");
            assertThat(jdbc.queryForObject("SELECT status FROM marketing_publication_delivery_attempt", String.class))
                    .isEqualTo("CLAIMED");
            jdbc.update("UPDATE marketing_publication_delivery_attempt SET lease_expires_at=?",
                    java.sql.Timestamp.from(Instant.now().plusSeconds(60)));
            assertThat(inventory.unresolvedQueue(7, "", 1).items()).isEmpty();
        }
        verify(producer, times(1)).enqueue(any(), any(), any());
    }

    @Test
    void handoffQueueReadsOriginalAttemptAcrossCommittedClaimAndLostAck() throws Exception {
        applyMqMigration();
        jdbc.execute("CREATE TABLE marketing_publication_resend_origin (task_id VARCHAR(128) PRIMARY KEY)");
        when(clock.instant()).thenAnswer(call -> Instant.now());
        var producer = mock(VerifiedPublicationPort.Queue.class);
        configureApprovedContent(producer);
        configureQueue(producer);
        var entry = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        when(producer.enqueue(any(), any(), any())).thenAnswer(call -> {
            // 暂停在真实工作流已经提交占用、仍未收到投递结果的边界。
            entry.countDown();
            if (!finish.await(8, TimeUnit.SECONDS)) throw new AssertionError("未释放合成确认");
            return VerifiedPublicationPort.DeliveryStatus.OUTCOME_UNKNOWN;
        });
        var first = prepare();
        var alternate = prepare("handoff-alternate-plan");
        var waiting = new PublicationWaitingQuery(jdbc, authority, json);
        var unknown = new PublicationVerificationQuery(new PublicationTargetHistory(jdbc), authority);
        var command = decision("handoff-lose-ack", first, "PUBLISH");
        String attempts = "SELECT * FROM marketing_publication_delivery_attempt";
        String claimedKey;
        String originalReceipt;
        when(authority.require(7, DepartmentPublicationAuthority.Operation.PUBLISH)).thenReturn(channel);
        var independent = new DepartmentPublicationAuthority.Channel(9L, 8L, "fixture-other", "fixture", 1L, true);
        configureApprovedContent(producer, independent);
        when(authority.selectForPublication()).thenReturn(independent);
        prepare("handoff-other-account");
        when(authority.selectForPublication()).thenReturn(channel);
        var executor = Executors.newSingleThreadExecutor();
        try (var scope = queueInventoryScope()) {
            assertThat(waiting.queueInventory(7, "", 10).items()).extracting(PublicationWaitingQuery.QueueItem::taskId)
                    .containsExactlyInAnyOrder("request-1", "request-handoff-alternate-plan");
            assertThat(unknown.unresolvedQueue(7, "", 10).items()).isEmpty();
            var before = PublicationHandoffQueueLedger.read(jdbc, 42, 8, Instant.now());
            assertThat(before).hasSize(2);
            var firstTarget = before.get(0);
            assertThat(firstTarget.target().accountId()).isEqualTo(7);
            assertThat(firstTarget.state()).isEqualTo(PublicationHandoffQueueLedger.State.WAITING_RECHECK);
            assertThat(firstTarget.plans()).extracting(PublicationHandoffQueueLedger.Plan::taskId)
                    .containsExactly("request-1", "request-handoff-alternate-plan");
            var response = executor.submit(() -> send(command));
            assertThat(entry.await(6, TimeUnit.SECONDS)).isTrue();
            var claim = jdbc.queryForMap(attempts);
            assertThat(claim).containsEntry("STATUS", "CLAIMED");
            claimedKey = (String) claim.get("ATTEMPT_ID");
            originalReceipt = (String) claim.get("RECEIPT_ID");
            assertThat(originalReceipt).isNotBlank();
            assertThat(waiting.queueInventory(7, "", 10).items()).isEmpty();
            // 有效占用不是未知。两个本人视图都为空不能作为此时没有交接工作的证据。
            assertThat(unknown.unresolvedQueue(7, "", 10).items()).isEmpty();
            var live = PublicationHandoffQueueLedger.read(jdbc, 42, 8, Instant.now());
            assertThat(live.get(0).state()).isEqualTo(PublicationHandoffQueueLedger.State.DISPATCH_IN_PROGRESS);
            assertThat(live.get(0).attempt().messageKey()).isEqualTo(claimedKey);
            assertThat(live.get(0).attempt().receiptId()).isEqualTo(originalReceipt);
            assertThat(live.get(0).attempt().version()).isEqualTo(2);
            assertThat(live.get(0).plans()).extracting(PublicationHandoffQueueLedger.Plan::taskId)
                    .containsExactly("request-1");
            assertThat(live.get(1)).isEqualTo(before.get(1));
            finish.countDown();
            var failed = response.get(6, TimeUnit.SECONDS);
            assertThat(failed.at("/payload/code").textValue()).isEqualTo("PUBLICATION_QUEUE_OUTCOME_UNKNOWN");
            assertThat(failed.at("/payload/diagnosticId").textValue()).isEqualTo(claimedKey);
            assertThat(send(command)).isEqualTo(failed);
            assertThat(send(decision("handoff-retry-other-plan", alternate, "PUBLISH")).path("status").textValue())
                    .isEqualTo("FAILED");
            assertThat(waiting.queueInventory(7, "", 10).items()).isEmpty();
            var stored = jdbc.queryForMap(attempts);
            assertThat(unknown.unresolvedQueue(7, "", 10).items()).singleElement().satisfies(item -> {
                assertThat(item.queueMessageKey()).isEqualTo(claimedKey);
                assertThat(item.receiptId()).isEqualTo(originalReceipt);
                assertThat(item.planId()).isEqualTo(first.at("/payload/view/ref/planId").textValue());
                assertThat(item.planVersion()).isEqualTo(first.at("/payload/view/ref/planVersion").longValue());
                assertThat(item.attemptVersion()).isEqualTo(3);
            });
            assertThat(unknown.unresolvedQueue(9, "", 10).items()).isEmpty();
            assertThat(waiting.queueInventory(9, "", 10).items()).extracting(PublicationWaitingQuery.QueueItem::taskId)
                    .containsExactly("request-handoff-other-account");
            var terminal = PublicationHandoffQueueLedger.read(jdbc, 42, 8, Instant.now());
            assertThat(terminal.get(0).state()).isEqualTo(PublicationHandoffQueueLedger.State.QUEUE_OUTCOME_UNKNOWN);
            assertThat(terminal.get(0).attempt().messageKey()).isEqualTo(claimedKey);
            assertThat(terminal.get(0).attempt().receiptId()).isEqualTo(originalReceipt);
            assertThat(terminal.get(0).attempt().version()).isEqualTo(3);
            assertThat(terminal.get(0).plans()).isEqualTo(live.get(0).plans());
            assertThat(terminal.get(1)).isEqualTo(before.get(1));
            assertThat(PublicationHandoffQueueLedger.read(jdbc, 43, 8, Instant.now())).isEmpty();
            assertThat(PublicationHandoffQueueLedger.read(jdbc, 42, 9, Instant.now())).isEmpty();
            assertThat(jdbc.queryForMap(attempts)).isEqualTo(stored);
        } finally {
            finish.countDown();
            executor.shutdownNow();
        }
        verify(producer, times(1)).enqueue(any(), any(), any());
        verify(producer, never()).login(any());
    }

    @Test
    void realMqReadsTheSingleAcknowledgedMessageFromItsTopic() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(Boolean.getBoolean("publicationMqRehearsal"));
        applyMqMigration();
        String namesrv = System.getProperty("publicationMqTestNamesrv", "127.0.0.1:19876");
        String topic = System.getProperty("publicationMqTestTopic", "bk-marketing-publication-integration");
        var producer = new RocketMqPublicationConfiguration().publicationMqProducer(namesrv, "test-mkt-" + java.util.UUID.randomUUID());
        var consumer = new org.apache.rocketmq.client.consumer.DefaultMQPullConsumer("test-mkt-read-" + java.util.UUID.randomUUID());
        consumer.setNamesrvAddr(namesrv);
        consumer.setVipChannelEnabled(false);
        producer.start();
        try {
            consumer.start();
            var queue = consumer.fetchSubscribeMessageQueues(topic).iterator().next();
            long before = consumer.maxOffset(queue);
            configureApprovedContent();
            var reader = mock(ApprovedPublicationContent.class);
            var prepared = channelPort.resolveApprovedContent(ref(), channel);
            when(reader.find(any(), eq(channel))).thenReturn(prepared);
            var artifacts = mock(com.bkanent.marketing.draft.ReviewedImageArtifacts.class);
            when(artifacts.matchesManifest(anyString(), anyLong(), any())).thenReturn(true);
            when(artifacts.isCurrent(any())).thenReturn(true);
            when(artifacts.verifiedRenderedHashes(anyString(), anyLong(), any())).thenReturn(java.util.List.of("b".repeat(64)));
            var port = new RocketMqPublicationQueue(reader, artifacts, json, clock, topic, producer::send);
            configureQueue(port);

            var command = decision("queue-broker", prepare(), "PUBLISH");
            var result = send(command);
            assertThat(result.path("status").asText()).isEqualTo("SUCCEEDED");
            assertThat(result.at("/payload/status").asText()).isEqualTo("ENQUEUED");
            assertThat(send(command)).isEqualTo(result);
            var key = result.at("/payload/queueMessageKey").asText();
            var pulled = consumer.pullBlockIfNotFound(queue, "*", before, 10);
            assertThat(pulled.getMsgFoundList()).singleElement().satisfies(message -> {
                assertThat(message.getKeys()).isEqualTo(key);
                assertThat(message.getTopic()).isEqualTo(topic);
                var body = json.readTree(message.getBody());
                assertThat(body.path("messageKey").asText()).isEqualTo(key);
                assertThat(body.path("receiptId")).isEqualTo(result.at("/payload/receiptId"));
                assertThat(body.path("draft")).isEqualTo(ref());
                assertThat(body.at("/images/0/assetId").asText()).isEqualTo(IMAGE);
                assertThat(body.at("/images/0/version").asInt()).isEqualTo(1);
                assertThat(body.at("/images/0/contentHash").asText()).isEqualTo(HASH);
                assertThat(body.path("externalPublishId").isMissingNode()).isTrue();
                assertThat(body.at("/reviewedImageSha256s/0").asText()).isEqualTo("b".repeat(64));
            });
            assertThat(consumer.maxOffset(queue)).isEqualTo(before + 1);
            System.out.println("PUBLICATION_ROCKETMQ_ACK_READBACK_OK");
        } finally {
            consumer.shutdown();
            producer.shutdown();
        }
    }

    private static AuthzRequestScope.Scope queueInventoryScope() throws Exception {
        var key = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        long now = Instant.now().getEpochSecond();
        String audience = "marketing-content-service";
        String keyId = "queue-inventory-test";
        String actor = "42";
        String nonce = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        var operations = List.of(CampaignAuthorizationService.PLAN_CONFIRM);
        var identities = Map.of(AuthzContract.DEPARTMENT_IDENTITY, 8L);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot(actor, 1, 1, false,
                AuthzOperationPolicy.requiredPermissions(operations), null, identities, AuthzContract.ALGORITHM, keyId, null),
                key.getPrivate());
        var hash = AuthzCanonicalHash.snapshotHash(snapshot);
        var context = AuthzSignature.sign(new AuthorizationContext(actor, 1, 0, hash,
                AuthzOperationPolicy.contextOperations(operations), audience, "fixture-read", null, null, HASH, HASH,
                nonce, now, now + 60, now + 300, identities, AuthzContract.ALGORITHM, keyId, null), key.getPrivate());
        var freshness = AuthzSignature.sign(new AuthzFreshness(actor, 1, 0, AuthorizationStatus.ACTIVE, hash,
                now, now + 30, nonce, AuthzContract.ALGORITHM, keyId, null), key.getPrivate());
        return AuthzRequestScope.verifyAndOpenForwarded(new AuthzResponse(snapshot, context, freshness),
                audience, Map.of(keyId, key.getPublic()), Instant.now());
    }

    private void configureQueue(VerifiedPublicationPort.Queue producer) {
        var beans = new StaticListableBeanFactory(Map.of("publicationQueue", producer));
        workflow = workflow(beans.getBeanProvider(VerifiedPublicationPort.class));
    }

    private void applyMqMigration() {
        var migration = java.nio.file.Path.of("sql/migrations/20261211_marketing_publication_mq.sql");
        if (!java.nio.file.Files.isRegularFile(migration)) migration = java.nio.file.Path.of("..").resolve(migration);
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                new org.springframework.core.io.FileSystemResource(migration)).execute(database);
    }

    private VerifiedPublicationPort.Delivery configureSender() {
        var sender = mock(VerifiedPublicationPort.Delivery.class);
        configureApprovedContent(sender);
        var beans = new StaticListableBeanFactory(Map.of("sender", sender));
        workflow = workflow(beans.getBeanProvider(VerifiedPublicationPort.class));
        return sender;
    }

    private void configureApprovedContent() { configureApprovedContent(channelPort); }

    private void configureApprovedContent(VerifiedPublicationPort port) {
        when(authority.selectForPublication()).thenReturn(channel);
        configureApprovedContent(port, channel);
    }

    private void configureApprovedContent(VerifiedPublicationPort port, DepartmentPublicationAuthority.Channel target) {
        var use = new DepartmentPublicationAuthority.Use("mwd-1", 1, HASH, IMAGE, 1, HASH, "SALES_PROMOTION");
        when(authority.require(target.accountId(), DepartmentPublicationAuthority.Operation.PUBLISH)).thenReturn(target);
        when(authority.requireForDispatch(target.accountId())).thenReturn(target);
        when(authority.requireRight(target, use)).thenReturn("use-1");
        when(port.resolveApprovedContent(ref(), target)).thenReturn(new VerifiedPublicationPort.PreparedContent(approved(), List.of(use)));
    }

    private void givenQr(long seconds) {
        when(channelPort.loginReference(eq(channel), eq(42L), anyLong())).thenReturn(
                new VerifiedPublicationPort.LoginReference("opaque-qr", START.plusSeconds(seconds).toEpochMilli()));
    }

    private JsonNode prepare() {
        return prepare("run");
    }

    private static String taskId(String run) {
        return "run".equals(run) ? "request-1" : "request-" + run;
    }

    private JsonNode prepare(String run) {
        return send(initialRequest(run));
    }

    private ObjectNode initialRequest(String run) {
        String task = taskId(run);
        var prepare = envelope(task, "REQUEST").put("workflowId", run).put("idempotencyKey", task);
        prepare.putObject("payload").put("platform", "XIAOHONGSHU").set("approvedDraft", ref());
        return prepare;
    }

    private DepartmentPublicationWorkflow workflow(ObjectProvider<VerifiedPublicationPort> ports) {
        return new DepartmentPublicationWorkflow(jdbc, json, authority, ports,
                new DepartmentPublicationDeliveryLedger(jdbc), transactions, clock);
    }

    private JsonNode send(JsonNode message) {
        return workflow.apply(message, 42L, 8L, message.path("workflowId").textValue(), "session", () -> { });
    }

    private ObjectNode decision(String id, JsonNode wait, String choice) {
        var message = envelope(id, "RESUME_HUMAN").put("workflowId", wait.path("workflowId").textValue())
                .put("inReplyTo", wait.path("messageId").textValue());
        var payload = message.putObject("payload").put("agentTaskId", taskId(wait.path("workflowId").textValue()))
                .put("approvalId", "approval-" + id)
                .put("decisionId", "decision-" + id).put("challengeId", wait.at("/payload/challengeId").textValue())
                .put("humanAction", wait.at("/payload/humanAction").textValue()).put("decision", choice);
        payload.set("subject", wait.at("/payload/subject"));
        payload.putObject("answers");
        new WorkflowContractRegistry().validateResume("marketing-agent", ACTION, "1.0", wait, message);
        return message;
    }

    private ObjectNode envelope(String id, String kind) {
        return json.createObjectNode().put("schemaVersion", "1.0").put("contractVersion", "1.0")
                .put("sourceAgent", "supervisor").put("targetAgent", "marketing-agent").put("workflowId", "run")
                .put("action", ACTION).put("kind", kind).put("messageId", id).put("sentAt", Instant.now().toString());
    }

    private ObjectNode ref() { return json.createObjectNode().put("contentId", "mwd-1").put("revision", 1).put("contentHash", HASH); }

    private ObjectNode approved() {
        var approved = json.createObjectNode().put("approvalId", "draft-approval").put("approvedAt", Instant.now().toString());
        var draft = approved.putObject("draft").put("title", "Fixture").put("body", "Fixture copy").put("assetHash", HASH);
        draft.set("ref", ref());
        draft.putArray("assetRefs").addObject().put("assetId", IMAGE).put("version", 1).put("contentHash", HASH);
        var source = draft.putObject("listingSnapshot").put("sourceRevision", "v1").put("status", "ON_SALE")
                .put("contentHash", HASH).put("observedAt", Instant.now().toString());
        source.putObject("listingRef").put("sourceSystem", "legacy-local").put("sourceId", "21");
        source.putObject("askingPrice").put("amount", "3200000.00").put("currency", "CNY");
        return approved;
    }
}
