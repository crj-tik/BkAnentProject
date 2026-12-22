package com.bkanent.marketing.campaign;

import com.bkanent.common.marketing.campaign.CampaignErrorCode;
import com.bkanent.marketing.draft.TradeCaseGroupRightSubject;
import com.bkanent.marketing.campaign.DepartmentPublicationDeliveryLedger.Attempt;
import com.bkanent.marketing.campaign.DepartmentPublicationDeliveryLedger.Claim;
import com.bkanent.marketing.campaign.DepartmentPublicationDeliveryLedger.Facts;
import com.bkanent.marketing.campaign.DepartmentPublicationDeliveryLedger.Key;
import com.bkanent.marketing.campaign.DepartmentPublicationDeliveryLedger.Outcome;
import com.bkanent.marketing.campaign.DepartmentPublicationDeliveryLedger.RightUse;
import com.bkanent.marketing.campaign.DepartmentPublicationDeliveryLedger.Status;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DepartmentPublicationDeliveryLedgerTest {
    private static final Duration LEASE = Duration.ofSeconds(30);
    private static final Key KEY = new Key("task-A", "human-message-A");
    private static final RightUse FIRST = new RightUse("right-A", "11111111-1111-1111-1111-111111111111",
            5, "a".repeat(64), "SALES_PROMOTION");
    private static final RightUse SECOND = new RightUse("right-B", "22222222-2222-2222-2222-222222222222",
            9, "b".repeat(64), "SALES_PROMOTION");
    private static final Facts FACTS = facts(1, 42, "plan-A", List.of(FIRST, SECOND));

    private EmbeddedDatabase database;
    private JdbcTemplate jdbc;
    private JdbcTransactionManager manager;
    private TransactionTemplate transactions;
    private DepartmentPublicationDeliveryLedger ledger;

    @BeforeEach
    void setUp() {
        database = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build();
        jdbc = new JdbcTemplate(database);
        jdbc.execute("SET MODE MySQL");
        loadSchema(database);
        loadSchema(database);
        manager = new JdbcTransactionManager(database);
        transactions = new TransactionTemplate(manager);
        ledger = new DepartmentPublicationDeliveryLedger(jdbc);
    }

    static void loadSchema(DataSource database) {
        // Execute the production migration directly instead of maintaining a parallel H2 schema.
        Path migration = Path.of("sql/migrations/20261204_marketing_publication_delivery.sql");
        if (!Files.isRegularFile(migration)) migration = Path.of("..").resolve(migration);
        new ResourceDatabasePopulator(new FileSystemResource(migration)).execute(database);
    }

    @AfterEach
    void shutdown() {
        if (database != null) database.shutdown();
    }

    @Test
    void recordsOneFrozenAttemptAndReceiptAcrossExactReplaysAndRepositoryRestart() {
        Attempt created = tx(() -> ledger.createOrRead(KEY, facts(1, 42, "plan-A", List.of(SECOND, FIRST))));
        assertThat(created.status()).isEqualTo(Status.PENDING);
        assertThat(created.attemptVersion()).isEqualTo(1);
        assertThat(created.recordedAt()).isNull();
        assertThat(created.facts()).isEqualTo(FACTS);
        assertThat(tx(() -> ledger.createOrRead(KEY, FACTS))).isEqualTo(created);

        Claim claim = tx(() -> ledger.claim(KEY, LEASE)).orElseThrow();
        assertThat(claim.attemptVersion()).isEqualTo(2);
        assertThat(claim.expiresAt()).isAfter(Instant.now());
        assertThat(tx(() -> ledger.isCurrentClaim(claim, Duration.ofSeconds(1)))).isTrue();
        assertThat(tx(() -> ledger.isCurrentClaim(claim, LEASE))).isFalse();
        assertThat(tx(() -> ledger.claim(KEY, LEASE))).isEmpty();
        assertThat(tx(() -> ledger.expireClaim(KEY))).isFalse();
        assertThat(tx(() -> ledger.finalizeClaim(claim, Outcome.SUCCEEDED, "provider-post_12"))).isTrue();

        var restarted = new DepartmentPublicationDeliveryLedger(new JdbcTemplate(database));
        Attempt receipt = restarted.find(KEY).orElseThrow();
        assertThat(receipt.attemptId()).isEqualTo(created.attemptId());
        assertThat(receipt.receiptId()).isEqualTo(created.receiptId());
        assertThat(receipt.status()).isEqualTo(Status.SUCCEEDED);
        assertThat(receipt.attemptVersion()).isEqualTo(3);
        assertThat(receipt.externalId()).isEqualTo("provider-post_12");
        assertThat(receipt.recordedAt()).isNotNull();
        assertThat(receipt.facts()).isEqualTo(FACTS);
        assertThat(tx(() -> restarted.createOrRead(KEY, FACTS))).isEqualTo(receipt);
        assertThat(tx(() -> restarted.finalizeClaim(claim, Outcome.FAILED, null))).isFalse();
        assertThat(tx(() -> restarted.claim(KEY, LEASE))).isEmpty();
        assertThat(restarted.find(KEY)).contains(receipt);
        assertThat(attemptCount()).isEqualTo(1);
    }

    @Test
    void rejectsChangedFactsAndKeepsRightDependenciesAtPlanAndImageGranularity() {
        Attempt original = tx(() -> ledger.createOrRead(KEY, FACTS));
        var changed = List.of(facts(2, 42, "plan-A", List.of(FIRST, SECOND)),
                facts(1, 89, "plan-A", List.of(FIRST, SECOND)),
                facts(1, 42, "plan-B", List.of(FIRST, SECOND)),
                facts(1, 42, "plan-A", List.of(new RightUse("other-right", FIRST.imageUuid(),
                        FIRST.imageVersion(), FIRST.imageHash(), FIRST.purpose()), SECOND)),
                facts(1, 42, "plan-A", List.of(FIRST)));
        for (Facts different : changed) {
            var conflict = assertThrows(CampaignDomainException.class, () -> tx(() -> ledger.createOrRead(KEY, different)));
            assertThat(conflict.code()).isEqualTo(CampaignErrorCode.REQUEST_ID_CONFLICT);
        }
        assertThat(ledger.find(KEY)).contains(original);

        Key second = new Key(KEY.taskId(), "human-message-a");
        Facts otherPlan = facts(1, 42, "plan-B", List.of(FIRST));
        Attempt other = tx(() -> ledger.createOrRead(second, otherPlan));
        assertThat(other.attemptId()).isNotEqualTo(original.attemptId());
        assertThat(ledger.find(new Key("task-a", KEY.messageId()))).isEmpty();
        assertThat(jdbc.queryForList("""
                SELECT a.plan_id FROM marketing_publication_delivery_use u
                JOIN marketing_publication_delivery_attempt a ON a.attempt_id=u.attempt_id
                WHERE u.right_id=? AND u.image_uuid=? AND u.image_version=? ORDER BY a.plan_id
                """, String.class, FIRST.rightId(), FIRST.imageUuid(), FIRST.imageVersion())).containsExactly("plan-A", "plan-B");
    }

    @Test
    void rejectsWrongFenceAndResolvesExpiredOriginalToUnknownWithoutReclaim() {
        Claim claim = createAndClaim(KEY);
        var wrongToken = new Claim(KEY, "wrong-token", claim.attemptVersion(), claim.expiresAt());
        var wrongVersion = new Claim(KEY, claim.token(), claim.attemptVersion() - 1, claim.expiresAt());
        Claim other = createAndClaim(new Key("task-B", "human-message-A"));
        var wrongKey = new Claim(other.key(), claim.token(), claim.attemptVersion(), claim.expiresAt());
        for (Claim invalid : List.of(wrongToken, wrongVersion, wrongKey)) {
            assertThat(tx(() -> ledger.isCurrentClaim(invalid))).isFalse();
            assertThat(tx(() -> ledger.finalizeClaim(invalid, Outcome.SUCCEEDED, "late-post"))).isFalse();
        }
        forceExpiry(KEY);
        assertThat(tx(() -> ledger.isCurrentClaim(claim))).isFalse();
        assertThat(tx(() -> ledger.finalizeClaim(claim, Outcome.SUCCEEDED, "late-post"))).isFalse();
        assertThat(tx(() -> ledger.claim(KEY, LEASE))).isEmpty();
        assertThat(tx(() -> ledger.expireClaim(KEY))).isTrue();
        Attempt unknown = ledger.find(KEY).orElseThrow();
        assertThat(unknown.status()).isEqualTo(Status.OUTCOME_UNKNOWN);
        assertThat(unknown.attemptVersion()).isEqualTo(3);
        assertThat(unknown.recordedAt()).isNotNull();
        assertThat(unknown.externalId()).isNull();
        assertThat(tx(() -> ledger.finalizeClaim(claim, Outcome.FAILED, null))).isFalse();
        assertThat(tx(() -> ledger.expireClaim(KEY))).isFalse();
        assertThat(tx(() -> ledger.claim(KEY, LEASE))).isEmpty();
        assertThat(tx(() -> ledger.createOrRead(KEY, FACTS))).isEqualTo(unknown);
    }

    @Test
    void refusesChangedFirstSendAfterUnknownBrokerOutcomeAcrossRevisionAndMode() {
        String draft = "mtd-synthetic";
        Key caseKey = new Key("trade-case-mq:7:" + draft, "first-send");
        var originalFacts = new Facts(42, 17, 7, 1, VerifiedPublicationPort.Queue.LEDGER_PLATFORM,
                "old-double-decision", 1, "c".repeat(64), draft, 1, "d".repeat(64), List.of(FIRST, SECOND));
        Attempt first = tx(() -> ledger.createOrRead(caseKey, originalFacts));
        Claim claim = tx(() -> ledger.claim(caseKey, LEASE)).orElseThrow();
        assertThat(tx(() -> ledger.finalizeClaim(claim, Outcome.OUTCOME_UNKNOWN, null))).isTrue();

        var authority = mock(DepartmentPublicationAuthority.class);
        var group = new TradeCaseGroupRightSubject.Target(draft, 2, "group-new", "e".repeat(64), "submission-new", "confirmed-new");
        var groupRequest = new DepartmentPublicationAuthority.GroupPreparationRequest(1, "new-double-decision", group);
        long expiry = Instant.now().plusSeconds(60).getEpochSecond();
        var imageA = new DepartmentPublicationAuthority.GroupQueueImage(1, FIRST.imageUuid(), FIRST.imageVersion(),
                FIRST.imageHash(), "a".repeat(64), "new-right-A");
        var imageB = new DepartmentPublicationAuthority.GroupQueueImage(2, SECOND.imageUuid(), SECOND.imageVersion(),
                SECOND.imageHash(), "b".repeat(64), "new-right-B");
        when(authority.lockApprovedGroupQueueTarget(7, groupRequest))
                .thenReturn(new DepartmentPublicationAuthority.GroupQueueTarget(42, 17, 7, 1, groupRequest.decisionId(),
                        group, "f".repeat(64), "new-body-right", "c".repeat(64), List.of(imageA, imageB), expiry));
        var single = new DepartmentPublicationAuthority.CaseImageTarget(draft, "packet-new", 2, "a".repeat(64));
        var singleRequest = new DepartmentPublicationAuthority.CasePreparationRequest(1, "new-single-decision", single);
        when(authority.lockApprovedCaseQueueTarget(7, singleRequest)).thenReturn(new DepartmentPublicationAuthority.CaseQueueTarget(
                new DepartmentPublicationAuthority.CaseDispatchIdentity(7, 1, 42, draft, singleRequest.decisionId(),
                        "f".repeat(64), "single-body-right", "single-image-right"), 17, 2, single.packetId(),
                single.previewSha256(), FIRST.imageUuid(), FIRST.imageVersion(), FIRST.imageHash(), expiry));

        // 即使新修订或单图已有合法终审，未知首发也必须在查找队列提供方之前拦住。
        var noQueue = new StaticListableBeanFactory();
        var queue = new CasePublicationQueueWorkflow(authority, ledger, manager,
                noQueue.getBeanProvider(RocketMqPublicationQueue.class),
                noQueue.getBeanProvider(CasePublicationQueueWorkflow.RightsVerifier.class),
                new TradeCaseListingStatusClient(jdbc));
        var freshGroup = new CasePublicationQueueWorkflow.GroupCommand(1, groupRequest.decisionId(), group, "new-group", true);
        var freshSingle = new CaseFirstSendWorkflow.Command(1, singleRequest.decisionId(), single, "new-single", true);
        assertThat(assertThrows(CampaignDomainException.class, () -> queue.enqueueGroup(7, freshGroup)).code())
                .isEqualTo(CampaignErrorCode.REQUEST_ID_CONFLICT);
        assertThat(assertThrows(CampaignDomainException.class, () -> queue.enqueue(7, freshSingle)).code())
                .isEqualTo(CampaignErrorCode.REQUEST_ID_CONFLICT);
        Attempt remaining = ledger.find(caseKey).orElseThrow();
        assertThat(remaining.status()).isEqualTo(Status.OUTCOME_UNKNOWN);
        assertThat(remaining.attemptId()).isEqualTo(first.attemptId());
        assertThat(remaining.receiptId()).isEqualTo(first.receiptId());
        assertThat(attemptCount()).isEqualTo(1);
    }

    @Test
    void recordsDefiniteAndUnknownResultsWithoutInventingOrLeakingProviderIds() {
        for (Outcome outcome : List.of(Outcome.SUCCEEDED, Outcome.FAILED, Outcome.OUTCOME_UNKNOWN)) {
            Key key = new Key(KEY.taskId(), outcome.name());
            Claim claim = createAndClaim(key);
            String externalId = outcome == Outcome.SUCCEEDED ? null : "not-proof-of-a-post";
            assertThat(tx(() -> ledger.finalizeClaim(claim, outcome, externalId))).isTrue();
            assertThat(ledger.find(key).orElseThrow().status().name()).isEqualTo(outcome.name());
            assertThat(ledger.find(key).orElseThrow().externalId()).isNull();
        }
        Claim unsafe = createAndClaim(KEY);
        assertThat(tx(() -> ledger.finalizeClaim(unsafe, Outcome.SUCCEEDED, "https://example.invalid/?token=not-safe"))).isTrue();
        assertThat(ledger.find(KEY).orElseThrow().externalId()).isNull();
    }

    @Test
    void requiresMatchingWriteTransactionAndRollsBackAttemptRightsAndClaimTogether() {
        assertThatThrownBy(() -> ledger.createOrRead(KEY, FACTS)).isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> ledger.claim(KEY, LEASE)).isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> ledger.expireClaim(KEY)).isInstanceOf(IllegalTransactionStateException.class);
        var readOnly = new TransactionTemplate(manager);
        readOnly.setReadOnly(true);
        assertThatThrownBy(() -> readOnly.execute(status -> ledger.createOrRead(KEY, FACTS)))
                .isInstanceOf(IllegalTransactionStateException.class);

        Claim rolledBack = transactions.execute(status -> {
            ledger.createOrRead(KEY, FACTS);
            Claim claim = ledger.claim(KEY, LEASE).orElseThrow();
            status.setRollbackOnly();
            return claim;
        });
        assertThat(ledger.find(KEY)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_use", Integer.class)).isZero();
        Claim committed = createAndClaim(KEY);
        assertThat(committed.token()).isNotEqualTo(rolledBack.token());
        assertThat(tx(() -> ledger.finalizeClaim(rolledBack, Outcome.SUCCEEDED, "wrong-post"))).isFalse();
    }

    @Test
    void twoCallersRacingOnSameConfirmationShareAnAttemptAndOnlyOneCanSend() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        var start = new CountDownLatch(1);
        try {
            var left = pool.submit(() -> { await(start); return createAndTryClaim(); });
            var right = pool.submit(() -> { await(start); return createAndTryClaim(); });
            start.countDown();
            RaceResult first = left.get(8, TimeUnit.SECONDS);
            RaceResult second = right.get(8, TimeUnit.SECONDS);
            assertThat(first.attemptId()).isEqualTo(second.attemptId());
            assertThat(List.of(first.won(), second.won())).containsExactlyInAnyOrder(true, false);
            assertThat(attemptCount()).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_use", Integer.class)).isEqualTo(2);
        } finally {
            pool.shutdownNow();
        }
    }

    private RaceResult createAndTryClaim() {
        return tx(() -> new RaceResult(ledger.createOrRead(KEY, FACTS).attemptId(), ledger.claim(KEY, LEASE).isPresent()));
    }

    private Claim createAndClaim(Key key) {
        return tx(() -> {
            ledger.createOrRead(key, FACTS);
            return ledger.claim(key, LEASE).orElseThrow();
        });
    }

    private void forceExpiry(Key key) {
        jdbc.update("""
                UPDATE marketing_publication_delivery_attempt
                SET lease_expires_at=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP(6)) WHERE task_id=? AND message_id=?
                """, key.taskId(), key.messageId());
    }

    private int attemptCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_attempt", Integer.class);
    }

    private <T> T tx(Supplier<T> work) {
        return transactions.execute(status -> work.get());
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) throw new AssertionError("timed out starting concurrent writer");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    private static Facts facts(long actor, long account, String plan, List<RightUse> uses) {
        return new Facts(actor, 17, account, 2, "XIAOHONGSHU", plan, 3, "c".repeat(64), "mwd-4", 8,
                "d".repeat(64), uses);
    }

    private record RaceResult(String attemptId, boolean won) { }
}
