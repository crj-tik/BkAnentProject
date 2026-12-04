package com.bkanent.marketing.campaign;

import com.bkanent.common.marketing.campaign.CampaignDataMode;
import com.bkanent.common.marketing.campaign.CampaignErrorCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CampaignManualReviewTest {
    private EmbeddedDatabase database;
    private JdbcTemplate jdbc;
    private CampaignActorResolver actors;
    private CampaignJdbcRepository campaigns;
    private CampaignRuntimeProperties properties;
    private CampaignManualReviewService reviews;
    private TransactionTemplate transaction;

    @BeforeEach
    void prepare() {
        database = new EmbeddedDatabaseBuilder().setType(EmbeddedDatabaseType.H2).generateUniqueName(true)
                .addScript("classpath:campaign/manual-review-fixture.sql").build();
        jdbc = new JdbcTemplate(database);
        transaction = new TransactionTemplate(new DataSourceTransactionManager(database));
        campaigns = mock(CampaignJdbcRepository.class);
        actors = mock(CampaignActorResolver.class);
        when(actors.currentActorId()).thenReturn(42L);
        when(campaigns.findAttempt("attempt-a")).thenReturn(new CampaignAttemptData("attempt-a", "receipt-a", "plan-a", 0,
                "XIAOHONGSHU", 5L, "OUTCOME_UNKNOWN", CampaignDataMode.SIMULATED, null, "unknown", 7L, LocalDateTime.MIN));
        when(campaigns.findTargets("plan-a")).thenReturn(List.of(new CampaignTargetData(0, "XIAOHONGSHU", 5L,
                1, "fixture-account", "marketing.channel.xiaohongshu.publish", "fixture", Map.of())));
        when(campaigns.findAccount(5L)).thenReturn(new CampaignAccountData(5L, "XIAOHONGSHU", "fixture-account",
                "marketing.channel.xiaohongshu.publish", 1, CampaignDataMode.SIMULATED, true));
        when(campaigns.findPlan("plan-a")).thenReturn(new CampaignPlanData("plan-a", 42, 1, 1,
                "a".repeat(64), "a".repeat(64), "a".repeat(64), "fixture-rule", "b".repeat(64), 1,
                "CONFIRMED", CampaignDataMode.SIMULATED, LocalDateTime.MIN, "{}", "[]"));
        jdbc.update("INSERT INTO marketing_campaign_publish_attempt(attempt_id,attempt_version,status) VALUES(?,?,?)",
                "attempt-a", 7L, "OUTCOME_UNKNOWN");
        jdbc.update("INSERT INTO marketing_campaign_publish_request(receipt_id,plan_id,owner_user_id) VALUES(?,?,?)",
                "receipt-a", "plan-a", 42L);
        jdbc.update("INSERT INTO marketing_campaign_outbox(attempt_id,state) VALUES(?,?)", "attempt-a", "RECONCILE");
        properties = new CampaignRuntimeProperties();
        properties.setMode(CampaignRuntimeProperties.Mode.SIMULATED);
        reviews = new CampaignManualReviewService(jdbc, campaigns, actors, mock(CampaignAuthorizationService.class),
                properties, new ObjectMapper());
    }

    @AfterEach
    void close() {
        if (database != null) database.shutdown();
    }

    @Test
    void exactManualReviewPreservesOriginalAttemptAndDoesNotQueueDelivery() {
        var first = review("manual-once", 7, "Checked the fixture account");
        assertEquals("NOT_PUBLISHED", first.decision());
        assertEquals("OUTCOME_UNKNOWN", first.previousStatus());
        assertEquals(42L, first.operatorUserId());
        assertEquals(first, review("manual-once", 7, "Checked the fixture account"));
        assertError(CampaignErrorCode.REQUEST_ID_CONFLICT, "manual-once", 7, "Different evidence");
        assertEquals("COMPLETED", jdbc.queryForObject("SELECT state FROM marketing_campaign_outbox WHERE attempt_id=?", String.class, "attempt-a"));
        assertEquals("OUTCOME_UNKNOWN", jdbc.queryForObject("SELECT status FROM marketing_campaign_publish_attempt WHERE attempt_id=?", String.class, "attempt-a"));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM marketing_campaign_outbox", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM marketing_campaign_manual_review", Integer.class));
    }

    @Test
    void missingAuthorityStaleVersionAndActiveLeaseCannotRecordReview() {
        when(actors.currentActorId()).thenReturn(99L);
        assertError(CampaignErrorCode.ATTEMPT_NOT_FOUND, "manual-once", 7, "Checked account");
        when(actors.currentActorId()).thenReturn(42L);
        assertError(CampaignErrorCode.PLAN_VERSION_CONFLICT, "manual-once", 6, "Checked account");
        jdbc.update("UPDATE marketing_campaign_outbox SET state=? WHERE attempt_id=?", "LEASED", "attempt-a");
        assertError(CampaignErrorCode.PLAN_VERSION_CONFLICT, "manual-once", 7, "Checked account");
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM marketing_campaign_manual_review", Integer.class));
        assertEquals("LEASED", jdbc.queryForObject("SELECT state FROM marketing_campaign_outbox WHERE attempt_id=?", String.class, "attempt-a"));
    }

    @Test
    void realModeDoesNotAcceptSimulationReviewOrResend() {
        var correction = review("manual-once", 7, "Checked the fixture account");
        properties.setMode(CampaignRuntimeProperties.Mode.REAL);
        assertError(CampaignErrorCode.PROVIDER_NOT_CONFIGURED, "manual-once", 7, "Checked the fixture account");
        assertEquals(CampaignErrorCode.PROVIDER_NOT_CONFIGURED, assertThrows(CampaignDomainException.class,
                () -> transaction.execute(ignored -> reviews.confirmSimulatedResend(correction.correctionId(),
                        new CampaignManualReviewService.ResendRequest("resend-once", 1, "b".repeat(64))))).code());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM marketing_campaign_outbox WHERE state=?", Integer.class, "PENDING"));
    }

    @Test
    void expiredPlanDoesNotEnqueueAnotherAttempt() {
        var correction = review("manual-once", 7, "Checked the fixture account");
        when(campaigns.isPlanExpired("plan-a", properties.getPlanTtlSeconds())).thenReturn(true);
        assertEquals(CampaignErrorCode.CONFIRMATION_EXPIRED, assertThrows(CampaignDomainException.class,
                () -> transaction.execute(ignored -> reviews.confirmSimulatedResend(correction.correctionId(),
                        new CampaignManualReviewService.ResendRequest("resend-once", 1, "b".repeat(64))))).code());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM marketing_campaign_outbox WHERE state=?", Integer.class, "PENDING"));
    }

    @Test
    void separateSimulatedConfirmationQueuesOneLinkedAttempt() {
        var correction = review("manual-once", 7, "Checked the fixture account");
        var body = new CampaignManualReviewService.ResendRequest("resend-once", 1, "b".repeat(64));
        var result = transaction.execute(ignored -> reviews.confirmSimulatedResend(correction.correctionId(), body));
        assertEquals("attempt-a", result.previousAttemptId());
        assertEquals(CampaignDataMode.SIMULATED, result.dataMode());
        assertEquals(result, transaction.execute(ignored -> reviews.confirmSimulatedResend(correction.correctionId(), body)));
        assertThrows(CampaignDomainException.class, () -> transaction.execute(ignored -> reviews.confirmSimulatedResend(
                correction.correctionId(), new CampaignManualReviewService.ResendRequest("second-click", 1, "b".repeat(64)))));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM marketing_campaign_outbox WHERE state=?", Integer.class, "PENDING"));
        assertEquals("COMPLETED", jdbc.queryForObject("SELECT state FROM marketing_campaign_outbox WHERE attempt_id=?", String.class, "attempt-a"));
        assertEquals("OUTCOME_UNKNOWN", jdbc.queryForObject("SELECT status FROM marketing_campaign_publish_attempt WHERE attempt_id=?", String.class, "attempt-a"));
        assertEquals("ACCEPTED", jdbc.queryForObject("SELECT status FROM marketing_campaign_publish_receipt WHERE receipt_id=?", String.class, result.receiptId()));
    }

    private CampaignManualReviewService.Correction review(String requestId, long version, String reason) {
        return transaction.execute(ignored -> reviews.markNotPublished("attempt-a",
                new CampaignManualReviewService.ReviewRequest(requestId, version, reason)));
    }

    private void assertError(CampaignErrorCode code, String requestId, long version, String reason) {
        assertEquals(code, assertThrows(CampaignDomainException.class, () -> review(requestId, version, reason)).code());
    }
}
