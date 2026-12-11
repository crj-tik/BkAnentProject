package com.bkanent.marketing.campaign;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.core.io.FileSystemResource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class PublicationImageUpdateTest {
    private static final String HASH = "a".repeat(64);
    private static final String NEW_HASH = "b".repeat(64);
    private static final String IMAGE = "3b648e15-ceb1-4d00-a375-14454bcfcc1b";
    private EmbeddedDatabase database;
    private JdbcTemplate jdbc;
    private DepartmentPublicationDeliveryLedger delivery;
    private TransactionTemplate transactions;

    @BeforeEach
    void setup() {
        database = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2)
                .addScripts("classpath:campaign/department-publication-authority-fixture.sql",
                        "classpath:campaign/publication-workflow-fixture.sql", "classpath:campaign/publication-image-update-fixture.sql")
                .build();
        jdbc = new JdbcTemplate(database);
        jdbc.execute("SET MODE MySQL");
        DepartmentPublicationDeliveryLedgerTest.loadSchema(database);
        jdbc.update("INSERT INTO marketing_draft_image_publication VALUES (?,1,?)", IMAGE, HASH);
        transactions = new TransactionTemplate(new DataSourceTransactionManager(database));
        delivery = new DepartmentPublicationDeliveryLedger(jdbc);
    }

    @AfterEach
    void close() {
        if (database != null) database.shutdown();
    }

    @Test
    void threeTargetsRemainIndependentAndLatePositiveVerificationOnlyRemindsActualPublisher() {
        target(7, 41, "sent");
        target(8, 42, "waiting");
        target(9, 43, "unknown");
        var sent = terminal("sent", 7, 41, DepartmentPublicationDeliveryLedger.Outcome.SUCCEEDED);
        var unknown = terminal("unknown", 9, 43, DepartmentPublicationDeliveryLedger.Outcome.OUTCOME_UNKNOWN);
        var failed = terminal("later-failed", 9, 43, DepartmentPublicationDeliveryLedger.Outcome.FAILED);
        var updates = new PublicationImageUpdates(jdbc);
        var notices = new PublicationImageNoticeScan(jdbc);
        var sender = mock(PublicationImageNoticeSender.class);
        when(sender.eligible(any())).thenReturn(true);
        var worker = new PublicationImageNoticeWorker(notices, sender);
        var next = new ObjectMapper().createObjectNode().put("contentId", "mwd-1").put("revision", 2).put("contentHash", NEW_HASH);
        worker.tick();
        verifyNoInteractions(sender);
        assertThatThrownBy(() -> updates.forPreparation("waiting", 42, 17, next)).isInstanceOf(CampaignDomainException.class);

        jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=2,image_hash=? WHERE image_uuid=?", NEW_HASH, IMAGE);
        jdbc.update("INSERT INTO marketing_publication_image_upgrade(image_uuid,image_revision,image_hash) VALUES (?,2,?)", IMAGE, NEW_HASH);
        assertThat(updates.forPreparation("waiting", 42, 17, next)).singleElement().satisfies(source -> {
            assertThat(source.item().accountId()).isEqualTo("8");
            assertThat(source.item().currentImageVersion()).isEqualTo(2L);
        });
        assertThatThrownBy(() -> updates.forPreparation("waiting", 41, 17, next)).isInstanceOf(CampaignDomainException.class);
        assertThatThrownBy(() -> updates.forPreparation("sent", 41, 17, next)).isInstanceOf(CampaignDomainException.class);
        assertThatThrownBy(() -> updates.forPreparation("unknown", 43, 17, next)).isInstanceOf(CampaignDomainException.class);
        worker.tick();
        worker.tick();
        verify(sender, times(1)).send(argThat(notice -> notice.recipient() == 41 && notice.attemptId().equals(sent.attemptId())), any());

        jdbc.update("INSERT INTO marketing_publication_delivery_verification VALUES (?,?,?,'OUTCOME_UNKNOWN')",
                "3b648e15-ceb1-4d00-a375-14454bcfcc1f", unknown.attemptId(), unknown.attemptVersion());
        worker.tick();
        worker.tick();
        new PublicationImageNoticeWorker(notices, sender).tick();
        verify(sender, times(1)).send(argThat(notice -> notice.recipient() == 43 && notice.attemptId().equals(unknown.attemptId())), any());
        verify(sender, times(2)).send(any(), any());
        assertThat(delivery.find(sent.key())).contains(sent);
        assertThat(delivery.find(unknown.key())).contains(unknown);
        assertThat(delivery.find(failed.key())).contains(failed);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_attempt", Integer.class)).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_image_notice", Integer.class)).isEqualTo(2);
    }

    @Test
    void queuePlanKeepsItsExactTargetButBothModesStopFollowingAfterAnyAttempt() {
        target(7, 42, "old-queue-plan");
        jdbc.update("UPDATE marketing_publication_plan_image_ref SET platform='PUBLICATION_MQ' WHERE task_id='old-queue-plan'");
        jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=2,image_hash=? WHERE image_uuid=?", NEW_HASH, IMAGE);
        jdbc.update("INSERT INTO marketing_publication_image_upgrade(image_uuid,image_revision,image_hash) VALUES (?,2,?)", IMAGE, NEW_HASH);
        var next = new ObjectMapper().createObjectNode().put("contentId", "mwd-1").put("revision", 2).put("contentHash", NEW_HASH);
        var updates = new PublicationImageUpdates(jdbc);
        assertThat(updates.forPreparation("old-queue-plan", 42, 17, next)).singleElement().satisfies(source -> {
            assertThat(source.mq()).isTrue();
            assertThat(source.item().platform()).isEqualTo("XIAOHONGSHU");
            assertThat(source.item().accountId()).isEqualTo("7");
            assertThat(source.currentImageHash()).isEqualTo(NEW_HASH);
        });
        assertThatThrownBy(() -> updates.forPreparation("old-queue-plan", 43, 17, next))
                .isInstanceOf(CampaignDomainException.class);
        var key = new DepartmentPublicationDeliveryLedger.Key("possibly-queued", "confirm");
        var use = new DepartmentPublicationDeliveryLedger.RightUse("fixture-right", IMAGE, 1, HASH, "SALES_PROMOTION");
        var facts = new DepartmentPublicationDeliveryLedger.Facts(42, 17, 7, 1, VerifiedPublicationPort.Queue.LEDGER_PLATFORM,
                "plan-possibly-queued", 1, HASH, "mwd-1", 1, HASH, List.of(use));
        transactions.executeWithoutResult(status -> {
            delivery.createOrRead(key, facts);
            var claim = delivery.claim(key, Duration.ofSeconds(30)).orElseThrow();
            assertThat(delivery.finalizeClaim(claim, DepartmentPublicationDeliveryLedger.Outcome.OUTCOME_UNKNOWN, null)).isTrue();
        });
        assertThatThrownBy(() -> updates.forPreparation("old-queue-plan", 42, 17, next))
                .isInstanceOf(CampaignDomainException.class);
        jdbc.update("UPDATE marketing_publication_plan_image_ref SET platform='XIAOHONGSHU' WHERE task_id='old-queue-plan'");
        assertThatThrownBy(() -> updates.forPreparation("old-queue-plan", 42, 17, next))
                .isInstanceOf(CampaignDomainException.class);
        assertThat(new PublicationImageNoticeScan(jdbc).after(new PublicationImageNoticeScan.Cursor("", ""), 20)).isEmpty();
    }

    @Test
    void lostNoticeResponseReusesTheSameIdAndLossOfGrantStopsFutureReminders() {
        target(7, 41, "sent");
        terminal("sent", 7, 41, DepartmentPublicationDeliveryLedger.Outcome.SUCCEEDED);
        jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=2,image_hash=? WHERE image_uuid=?", NEW_HASH, IMAGE);
        jdbc.update("INSERT INTO marketing_publication_image_upgrade(image_uuid,image_revision,image_hash) VALUES (?,2,?)", IMAGE, NEW_HASH);
        var notices = new PublicationImageNoticeScan(jdbc);
        var sender = mock(PublicationImageNoticeSender.class);
        var inbox = new java.util.HashSet<String>();
        when(sender.eligible(any())).thenReturn(true);
        doAnswer(call -> {
            PublicationImageNoticeScan.Notice notice = call.getArgument(0);
            if (inbox.add(notice.id())) throw new IllegalStateException("fixture loses the first reply after commit");
            return null;
        }).when(sender).send(any(), any());
        new PublicationImageNoticeWorker(notices, sender).tick();
        assertThat(inbox).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_image_notice", Integer.class)).isZero();
        new PublicationImageNoticeWorker(notices, sender).tick();
        verify(sender, times(2)).send(any(), any());
        assertThat(inbox).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_image_notice", Integer.class)).isOne();

        jdbc.update("UPDATE marketing_department_channel_grant SET active=0 WHERE account_id=? AND actor_user_id=?", 7, 41);
        jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=3 WHERE image_uuid=?", IMAGE);
        jdbc.update("INSERT INTO marketing_publication_image_upgrade(image_uuid,image_revision,image_hash) VALUES (?,3,?)", IMAGE, NEW_HASH);
        new PublicationImageNoticeWorker(notices, sender).tick();
        verify(sender, times(2)).send(any(), any());
    }

    @Test
    void withdrawalOnlyRemindsConfirmedPublishersAndKeepsTheIndependentUpgradeReminder() {
        var migration = Path.of("sql/migrations/20261207_marketing_publication_library_share_withdrawal.sql");
        if (!Files.isRegularFile(migration)) migration = Path.of("..").resolve(migration);
        new ResourceDatabasePopulator(new FileSystemResource(migration)).execute(database);
        target(7, 41, "sent");
        target(8, 42, "unsent");
        target(9, 43, "unknown");
        var sent = terminal("sent", 7, 41, DepartmentPublicationDeliveryLedger.Outcome.SUCCEEDED);
        var unknown = terminal("unknown", 9, 43, DepartmentPublicationDeliveryLedger.Outcome.OUTCOME_UNKNOWN);
        String event = java.util.UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO marketing_publication_library_share_withdrawal
                    (withdrawal_id,image_uuid,withdrawn_by,previous_scope,previous_scope_id)
                VALUES (?,?,3,'STORE',17)
                """, event, IMAGE);
        var withdrewAt = jdbc.queryForObject("SELECT withdrawn_at FROM marketing_publication_library_share_withdrawal WHERE withdrawal_id=?",
                Timestamp.class, event).toInstant();
        // A successful receipt may be persisted after the share change for an attempt already admitted.
        jdbc.update("UPDATE marketing_publication_delivery_attempt SET recorded_at=? WHERE attempt_id=?",
                Timestamp.from(withdrewAt.plusSeconds(1)), sent.attemptId());
        var recordedSent = delivery.find(sent.key()).orElseThrow();
        var later = terminal("post-withdrawal", 8, 42, DepartmentPublicationDeliveryLedger.Outcome.SUCCEEDED);
        jdbc.update("UPDATE marketing_publication_delivery_attempt SET created_at=?,recorded_at=? WHERE attempt_id=?",
                Timestamp.from(withdrewAt.plusSeconds(2)), Timestamp.from(withdrewAt.plusSeconds(3)), later.attemptId());
        jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=2,image_hash=? WHERE image_uuid=?", NEW_HASH, IMAGE);
        jdbc.update("INSERT INTO marketing_publication_image_upgrade(image_uuid,image_revision,image_hash) VALUES (?,2,?)", IMAGE, NEW_HASH);

        var sender = mock(PublicationImageNoticeSender.class);
        when(sender.eligible(any())).thenReturn(true);
        var scan = new PublicationImageNoticeScan(jdbc);
        var worker = new PublicationImageNoticeWorker(scan, sender, false, true);
        worker.tick();
        worker.tick();
        worker.tick();
        verify(sender, times(1)).send(argThat(n -> event.equals(n.withdrawalId()) && n.recipient() == 41
                && sent.attemptId().equals(n.attemptId()) && n.oldVersion() == 1), any());
        verify(sender, times(1)).send(any(), any());
        var first = new PublicationImageNoticeScan.Cursor("", "");
        assertThat(scan.afterWithdrawal(first, 20).get(0).id()).isNotEqualTo(scan.after(first, 20).get(0).id());

        jdbc.update("INSERT INTO marketing_publication_delivery_verification VALUES (?,?,?,'OUTCOME_UNKNOWN')",
                java.util.UUID.randomUUID().toString(), unknown.attemptId(), unknown.attemptVersion());
        new PublicationImageNoticeWorker(scan, sender, false, true).tick();
        verify(sender, times(1)).send(argThat(n -> event.equals(n.withdrawalId()) && n.recipient() == 43
                && unknown.attemptId().equals(n.attemptId())), any());
        verify(sender, times(2)).send(any(), any());
        assertThat(delivery.find(sent.key())).contains(recordedSent);
        assertThat(delivery.find(unknown.key())).contains(unknown);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_attempt", Integer.class)).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_image_notice", Integer.class)).isEqualTo(2);
    }

    private void target(long account, long actor, String task) {
        String external = "fixture-" + account;
        jdbc.update("INSERT INTO marketing_campaign_account VALUES (?,'XIAOHONGSHU',?,'REAL',1)", account, external);
        jdbc.update("INSERT INTO marketing_department_channel(account_id,department_id,external_user_id,endpoint_key,bound_by) VALUES (?,17,?,?,1)",
                account, external, "endpoint-" + account);
        jdbc.update("INSERT INTO marketing_department_channel_grant(account_id,actor_user_id,operation,binding_version,assigned_by) VALUES (?,?,'PUBLISH',1,1)",
                account, actor);
        jdbc.update("""
                INSERT INTO marketing_publication_plan_image_ref
                  (task_id,image_uuid,image_revision,image_hash,content_id,content_revision,content_hash,actor_user_id,
                   department_id,platform,account_id,binding_version,plan_id,plan_version,snapshot_hash)
                VALUES (?,?,1,?,'mwd-1',1,?,?,17,'XIAOHONGSHU',?,1,?,1,?)
                """, task, IMAGE, HASH, HASH, actor, account, "plan-" + task, HASH);
    }

    private DepartmentPublicationDeliveryLedger.Attempt terminal(String task, long account, long actor,
                                                                 DepartmentPublicationDeliveryLedger.Outcome outcome) {
        var key = new DepartmentPublicationDeliveryLedger.Key(task, "confirm");
        var use = new DepartmentPublicationDeliveryLedger.RightUse("fixture-right", IMAGE, 1, HASH, "SALES_PROMOTION");
        var facts = new DepartmentPublicationDeliveryLedger.Facts(actor, 17, account, 1, "XIAOHONGSHU", "plan-" + task,
                1, HASH, "mwd-1", 1, HASH, List.of(use));
        transactions.executeWithoutResult(status -> {
            delivery.createOrRead(key, facts);
            var claim = delivery.claim(key, Duration.ofSeconds(30)).orElseThrow();
            assertThat(delivery.finalizeClaim(claim, outcome, null)).isTrue();
        });
        return delivery.find(key).orElseThrow();
    }
}
