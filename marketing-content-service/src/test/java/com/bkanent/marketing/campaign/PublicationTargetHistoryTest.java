package com.bkanent.marketing.campaign;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PublicationTargetHistoryTest {
    private static final String HASH = "a".repeat(64);
    private EmbeddedDatabase database;
    private JdbcTemplate jdbc;
    private PublicationTargetHistory history;

    @BeforeEach
    void setup() {
        database = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build();
        jdbc = new JdbcTemplate(database);
        jdbc.execute("SET MODE MySQL");
        DepartmentPublicationDeliveryLedgerTest.loadSchema(database);
        jdbc.execute("""
                CREATE TABLE marketing_publication_delivery_correction (
                    correction_id CHAR(36) PRIMARY KEY, attempt_id CHAR(36), attempt_version BIGINT,
                    previous_status VARCHAR(16), decision VARCHAR(16))
                """);
        jdbc.execute("""
                CREATE TABLE marketing_publication_delivery_verification (
                    verification_id CHAR(36) PRIMARY KEY, attempt_id CHAR(36), attempt_version BIGINT, previous_status VARCHAR(16))
                """);
        history = new PublicationTargetHistory(jdbc);
    }

    @AfterEach
    void close() {
        if (database != null) database.shutdown();
    }

    @Test
    void laterFailureCannotHideEarlierSuccessOrUnresolvedSendOnOneTarget() {
        insert("published", 7, 2, 12, "SUCCEEDED");
        insert("unknown", 7, 2, 13, "OUTCOME_UNKNOWN");
        insert("later-failed", 7, 2, 14, "FAILED");
        insert("other-account", 8, 2, 21, "FAILED");
        insert("other-binding", 7, 3, 88, "SUCCEEDED");
        var outcome = history.inspect(target(7, 2));
        assertThat(outcome.published()).extracting(PublicationTargetHistory.Attempt::actorId).containsExactly(12L);
        assertThat(outcome.unresolved()).extracting(PublicationTargetHistory.Attempt::actorId).containsExactly(13L);
        assertThat(outcome.mayReviewAsUndelivered()).isFalse();
        assertThat(history.inspect(target(8, 2)).mayReviewAsUndelivered()).isTrue();
        assertThat(history.inspect(target(9, 2)).mayReviewAsUndelivered()).isTrue();
    }

    @Test
    void requiresExactVersionAndStatusBeforeTreatingManualReviewAsUndelivered() {
        insert("unknown", 7, 2, 13, "OUTCOME_UNKNOWN");
        jdbc.update("INSERT INTO marketing_publication_delivery_correction VALUES (?,?,?,?,?)",
                "review", "unknown", 2, "OUTCOME_UNKNOWN", "NOT_PUBLISHED");
        assertThat(history.inspect(target(7, 2)).mayReviewAsUndelivered()).isFalse();
        jdbc.update("UPDATE marketing_publication_delivery_correction SET attempt_version=? WHERE correction_id=?", 3, "review");
        assertThat(history.inspect(target(7, 2)).mayReviewAsUndelivered()).isTrue();
        insert("separate-send", 7, 2, 14, "OUTCOME_UNKNOWN");
        assertThat(history.inspect(target(7, 2)).mayReviewAsUndelivered()).isFalse();
    }

    @Test
    void schemeHistorySurvivesAccountRebindingAndEveryPriorFailureRequiresReview() {
        insert("old-success", 7, 1, 12, "SUCCEEDED");
        insert("old-failure", 8, 1, 13, "FAILED");
        insert("recent-failure", 8, 2, 13, "FAILED");
        jdbc.update("INSERT INTO marketing_publication_delivery_correction VALUES (?,?,?,?,?)",
                "review-old", "old-failure", 3, "FAILED", "NOT_PUBLISHED");
        assertThatThrownBy(() -> history.requireSchemeUndelivered("mwd-1", "XIAOHONGSHU", 7, false))
                .isInstanceOfSatisfying(CampaignDomainException.class, error ->
                        assertThat(error.code().name()).isEqualTo("PUBLICATION_TARGET_ALREADY_SENT"));
        assertThatThrownBy(() -> history.requireSchemeUndelivered("mwd-1", "XIAOHONGSHU", 8, true))
                .isInstanceOfSatisfying(CampaignDomainException.class, error ->
                        assertThat(error.code().name()).isEqualTo("PUBLICATION_TARGET_NEEDS_REVIEW"));
        jdbc.update("INSERT INTO marketing_publication_delivery_correction VALUES (?,?,?,?,?)",
                "review-recent", "recent-failure", 3, "FAILED", "NOT_PUBLISHED");
        history.requireSchemeUndelivered("mwd-1", "XIAOHONGSHU", 8, true);
        history.requireSchemeUndelivered("mwd-1", "XIAOHONGSHU", 9, false);
    }

    @Test
    void verifiedUnknownIsPublishedForTheOriginalActorAndDoesNotEnableResend() {
        insert("unknown", 7, 2, 13, "OUTCOME_UNKNOWN");
        insert("later-failure", 7, 2, 14, "FAILED");
        jdbc.update("INSERT INTO marketing_publication_delivery_verification VALUES (?,?,?,?)",
                "verification", "unknown", 2L, "OUTCOME_UNKNOWN");
        assertThat(history.inspect(target(7, 2)).unresolved()).hasSize(1);
        jdbc.update("UPDATE marketing_publication_delivery_verification SET attempt_version=? WHERE verification_id=?",
                3L, "verification");
        var outcome = history.inspect(target(7, 2));
        assertThat(outcome.unresolved()).isEmpty();
        assertThat(outcome.published()).singleElement().satisfies(attempt -> {
            assertThat(attempt.actorId()).isEqualTo(13L);
            assertThat(attempt.status()).isEqualTo("OUTCOME_UNKNOWN");
            assertThat(attempt.verifiedPublished()).isTrue();
        });
        assertThatThrownBy(() -> history.requireSchemeUndelivered("mwd-1", "XIAOHONGSHU", 7, true))
                .isInstanceOfSatisfying(CampaignDomainException.class, error ->
                        assertThat(error.code().name()).isEqualTo("PUBLICATION_TARGET_ALREADY_SENT"));
        history.requireSchemeUndelivered("mwd-1", "XIAOHONGSHU", 8, false);
    }

    private PublicationTargetHistory.Target target(long account, long binding) {
        return new PublicationTargetHistory.Target("mwd-1", 1, HASH, "XIAOHONGSHU", account, binding);
    }

    private void insert(String id, long account, long binding, long actor, String status) {
        jdbc.update("""
                INSERT INTO marketing_publication_delivery_attempt
                    (attempt_id,receipt_id,task_id,message_id,actor_user_id,department_id,account_id,binding_version,
                     platform,plan_id,plan_version,snapshot_hash,content_id,content_revision,content_hash,status,
                     attempt_version,lease_expires_at,recorded_at)
                VALUES (?,?, 'task',?,?,1,?,?,'XIAOHONGSHU','plan',1,?,'mwd-1',1,?,?,3,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                """, id, "receipt-" + id, id, actor, account, binding, HASH, HASH, status);
    }
}
