package com.bkanent.marketing.campaign;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class PublicationRightsReviewLedgerTest {
    @Test
    void advancesAcrossRevocationsAtTheSameTimeWithoutIncludingActiveGrants() {
        var database = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2)
                .addScript("classpath:campaign/rights-review-ledger-fixture.sql").build();
        try {
            var jdbc = new JdbcTemplate(database);
            Instant revoked = Instant.parse("2026-12-04T00:00:00Z");
            addRight(jdbc, "right-a", 1, Timestamp.from(revoked));
            addRight(jdbc, "right-b", 2, Timestamp.from(revoked));
            addRight(jdbc, "right-c", 3, null);
            var ledger = new PublicationRightsReviewLedger(jdbc);
            var first = ledger.readRevokedAfter(new PublicationRightsReviewLedger.Cursor(revoked, ""), 1);
            assertThat(first).extracting(PublicationRightsReviewLedger.RevokedUse::rightId).containsExactly("right-a");
            var next = ledger.readRevokedAfter(new PublicationRightsReviewLedger.Cursor(revoked, first.get(0).rightId()), 100);
            assertThat(next).extracting(PublicationRightsReviewLedger.RevokedUse::imageVersion).containsExactly(2L);
            assertThat(ledger.readRevokedAfter(new PublicationRightsReviewLedger.Cursor(revoked, "right-b"), 100)).isEmpty();
        } finally {
            database.shutdown();
        }
    }

    @Test
    void followsExactRightIntoSuccessfulAttemptsAndChecksIndependentCoverage() {
        var database = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2)
                .addScript("classpath:campaign/rights-review-ledger-fixture.sql").build();
        try {
            var jdbc = new JdbcTemplate(database);
            jdbc.execute("SET MODE MySQL");
            DepartmentPublicationDeliveryLedgerTest.loadSchema(database);
            var transactions = new TransactionTemplate(new DataSourceTransactionManager(database));
            var delivery = new DepartmentPublicationDeliveryLedger(jdbc);
            Instant lost = Instant.parse("2026-12-04T02:00:00Z");
            addRight(jdbc, "right-a", 1, Timestamp.from(lost));
            addRight(jdbc, "right-other-version", 2, null);
            var posted = addAttempt(transactions, delivery, "click-posted", "right-a", 1, 9,
                    DepartmentPublicationDeliveryLedger.Outcome.SUCCEEDED);
            var unaffected = addAttempt(transactions, delivery, "click-other", "right-other-version", 2, 11,
                    DepartmentPublicationDeliveryLedger.Outcome.SUCCEEDED);
            addAttempt(transactions, delivery, "click-unknown", "right-a", 1, 12,
                    DepartmentPublicationDeliveryLedger.Outcome.OUTCOME_UNKNOWN);
            var ledger = new PublicationRightsReviewLedger(jdbc);
            assertThat(ledger.findPublishedUses("right-other-version", "", 100)).isEmpty();
            assertThat(ledger.findPublishedUses("right-a", "", 100)).singleElement().satisfies(use -> {
                assertThat(use.attemptId()).isEqualTo(posted.attemptId()).isNotEqualTo(unaffected.attemptId());
                assertThat(use.actualActorId()).isEqualTo(9);
                assertThat(use.imageVersion()).isEqualTo(1);
                assertThat(use.rightRevokedAt()).isEqualTo(lost);
                assertThat(use.independentlyCoveredNow()).isFalse();
            });
            addRight(jdbc, "right-alternate", 1, null);
            assertThat(ledger.findPublishedUses("right-a", "", 1)).singleElement()
                    .satisfies(use -> assertThat(use.independentlyCoveredNow()).isTrue());
            assertThat(ledger.findPublishedUses("right-a", posted.attemptId(), 100)).isEmpty();
            Instant finalRevocation = lost.plusSeconds(3600);
            jdbc.update("UPDATE marketing_publication_right SET revoked_at=? WHERE right_id=?",
                    Timestamp.from(finalRevocation), "right-alternate");
            assertThat(ledger.findPublishedUses("right-alternate", "", 100)).singleElement().satisfies(use -> {
                assertThat(use.attemptId()).isEqualTo(posted.attemptId());
                assertThat(use.originalRightId()).isEqualTo("right-a");
                assertThat(use.rightRevokedAt()).isEqualTo(finalRevocation);
                assertThat(use.independentlyCoveredNow()).isFalse();
            });
        } finally {
            database.shutdown();
        }
    }

    private static DepartmentPublicationDeliveryLedger.Attempt addAttempt(TransactionTemplate transactions,
            DepartmentPublicationDeliveryLedger delivery, String message, String right, long version, long actor,
            DepartmentPublicationDeliveryLedger.Outcome outcome) {
        return transactions.execute(tx -> {
            var key = new DepartmentPublicationDeliveryLedger.Key("task-" + actor, message);
            var use = new DepartmentPublicationDeliveryLedger.RightUse(right, "3b648e15-ceb1-4d00-a375-14454bcfcc1b",
                    version, "a".repeat(64), "SALES_PROMOTION");
            var facts = new DepartmentPublicationDeliveryLedger.Facts(actor, 8, 42, 1, "XIAOHONGSHU", "plan-" + actor,
                    1, "a".repeat(64), "mwd-1", 1, "a".repeat(64), List.of(use));
            delivery.createOrRead(key, facts);
            assertThat(delivery.finalizeClaim(delivery.claim(key, Duration.ofSeconds(30)).orElseThrow(), outcome, null)).isTrue();
            return delivery.find(key).orElseThrow();
        });
    }

    private static void addRight(JdbcTemplate jdbc, String id, long version, Timestamp revokedAt) {
        jdbc.update("""
                INSERT INTO marketing_publication_right(right_id,account_id,binding_version,content_id,content_revision,image_uuid,image_version,revoked_at)
                VALUES(?,?,?,?,?,?,?,?)
                """, id, 42, 1, "mwd-1", 1, "3b648e15-ceb1-4d00-a375-14454bcfcc1b", version, revokedAt);
    }
}
