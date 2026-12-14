package com.bkanent.marketing.campaign;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;

import java.time.Instant;
import java.util.UUID;
import java.util.function.Consumer;

import static com.bkanent.marketing.campaign.PublicationWorkGrantLedger.CHANNEL;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PublicationWorkGrantLedgerTest {
    private static final Instant APPROVED = Instant.parse("2026-12-14T08:00:00Z");
    private static final UUID WORK = UUID.fromString("f0c2cbf3-27b1-4c86-95e1-f208721ea63b");

    @Test
    void requiresIndependentApprovalAndExactUserWorkCompanyChannel() {
        withLedger(ledger -> {
            assertThat(ledger.findActive(UUID.randomUUID(), 31, 12, WORK, CHANNEL, APPROVED)).isEmpty();
            var id = ledger.recordApproval(approval(APPROVED, null, "仅供解释的一段用途说明"));
            for (long revision : new long[]{3L, 4L}) {
                assertThat(ledger.findActive(id, 31, 12, new WorkRevision(WORK, revision).uuid(), CHANNEL, APPROVED))
                        .hasValueSatisfying(grant -> {
                            assertThat(grant.grantVersion()).isEqualTo(1);
                            assertThat(grant.expiresAt()).isNull();
                        });
            }
            assertThat(ledger.findActive(id, 31, 13, WORK, CHANNEL, APPROVED)).isEmpty();
            assertThat(ledger.findActive(id, 32, 12, WORK, CHANNEL, APPROVED)).isEmpty();
            assertThat(ledger.findActive(id, 31, 12, UUID.randomUUID(), CHANNEL, APPROVED)).isEmpty();
            assertThat(ledger.findActive(id, 31, 12, WORK, "ON_SITE", APPROVED)).isEmpty();
        });
    }

    @Test
    void validityIncludesStartButNotExpiryAndPreservesFirstRevocation() {
        withLedger(ledger -> {
            var start = APPROVED.plusMillis(4);
            var expiry = start.plusMillis(2);
            var id = ledger.recordApproval(approval(start, expiry, null));
            assertThat(ledger.findActive(id, 31, 12, WORK, CHANNEL, start.minusMillis(1))).isEmpty();
            assertThat(ledger.findActive(id, 31, 12, WORK, CHANNEL, start)).isPresent();
            assertThat(ledger.findActive(id, 31, 12, WORK, CHANNEL, expiry.minusMillis(1))).isPresent();
            assertThat(ledger.findActive(id, 31, 12, WORK, CHANNEL, expiry)).isEmpty();

            assertThat(ledger.revoke(id, 31, 12, start)).isFalse();
            assertThat(ledger.revoke(id, 32, 11, start)).isFalse();
            assertThat(ledger.revoke(id, 31, 11, APPROVED.minusMillis(1))).isFalse();
            assertThat(ledger.revoke(id, 31, 11, start)).isTrue();
            assertThat(ledger.revoke(id, 31, 11, expiry)).isFalse();
            assertThat(ledger.findActive(id, 31, 12, WORK, CHANNEL, start)).isEmpty();

            var replacement = ledger.recordApproval(approval(start, null, null));
            assertThat(replacement).isNotEqualTo(id);
            assertThat(ledger.findActive(replacement, 31, 12, WORK, CHANNEL, expiry)).isPresent();
            assertThat(ledger.findActive(id, 31, 12, WORK, CHANNEL, expiry)).isEmpty();
        });
    }

    @Test
    void rejectsSelfGrantUnknownChannelAndInvalidWindow() {
        assertThatThrownBy(() -> new PublicationWorkGrantLedger.Approval(
                31, 12, 12, WORK, CHANNEL, APPROVED, APPROVED, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PublicationWorkGrantLedger.Approval(
                31, 11, 12, WORK, "ON_SITE", APPROVED, APPROVED, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> approval(APPROVED.minusMillis(1), null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> approval(APPROVED.plusNanos(1), null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> approval(APPROVED, APPROVED, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private record WorkRevision(UUID uuid, long revision) {
    }

    private static PublicationWorkGrantLedger.Approval approval(Instant from, Instant expiry, String purpose) {
        return new PublicationWorkGrantLedger.Approval(31, 11, 12, WORK, CHANNEL, APPROVED, from, expiry, purpose);
    }

    private static void withLedger(Consumer<PublicationWorkGrantLedger> test) {
        var database = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2)
                .addScript("classpath:campaign/publication-work-grant-fixture.sql").build();
        try {
            test.accept(new PublicationWorkGrantLedger(new JdbcTemplate(database)));
        } finally {
            database.shutdown();
        }
    }
}
