package com.bkanent.marketing.campaign;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.bkanent.marketing.campaign.PublicationApplicationAuthorization.*;
import static com.bkanent.marketing.campaign.PublicationWorkGrantLedger.CHANNEL;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PublicationApplicationLedgerTest {
    private static final Instant AT = Instant.parse("2026-12-14T08:00:00Z");
    private static final Scope SCOPE = new Scope(31, 12, CHANNEL, "target-2");
    private static final Draft DRAFT = new Draft("mwd-1", 7, "a".repeat(64));
    private static final Origin OWN = new Origin(OriginKind.INDEPENDENT_CREATION, null, null);
    private static final Origin EXTRACT = new Origin(OriginKind.BUSINESS_EXTRACT, "listing-1", 44L);
    private final Material body = new Material(Slot.BODY, UUID.randomUUID(), 7, "a".repeat(64), 12, OWN);
    private final Material first = new Material(Slot.IMAGE, UUID.randomUUID(), 9, "b".repeat(64), 19, EXTRACT);
    private final Material second = new Material(Slot.IMAGE, UUID.randomUUID(), 4, "c".repeat(64), 19, EXTRACT);
    private final Reviewed reviewed = new Reviewed(SCOPE, DRAFT, List.of(body, first, second));
    private final String prefix = UUID.randomUUID().toString();
    private EmbeddedDatabase h2;
    private JdbcTemplate jdbc;
    private DataSource db;
    private TestClock clock;
    private PublicationApplicationLedger applications;
    private PublicationWorkGrantLedger grants;

    @BeforeEach
    void initialize() {
        String nativeUrl = System.getenv("BK_V2_TEST_MYSQL_URL");
        if (nativeUrl == null) {
            h2 = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2)
                    .addScript("classpath:campaign/publication-work-grant-fixture.sql")
                    .addScript("classpath:campaign/publication-application-ledger-fixture.sql").build();
            db = h2;
            var fixture=new JdbcTemplate(db);
            fixture.execute("SET MODE MySQL");
            fixture.execute("""
                CREATE TABLE marketing_publication_work_grant_proof (
                  grant_id CHAR(36) PRIMARY KEY, company_id BIGINT NOT NULL, granted_by_user_id BIGINT NOT NULL,
                  request_uuid CHAR(36) NOT NULL, grant_authority_version BIGINT NOT NULL, grant_source_ref VARCHAR(80) NOT NULL,
                  revoked_at_ms BIGINT
                )
                """);
        } else {
            // 只接受验证脚本提供的独立回环数据库，不访问用户或部署环境。
            if (!nativeUrl.startsWith("jdbc:mysql://127.0.0.1:") || !nativeUrl.contains("/bk_marketing?")) {
                throw new IllegalArgumentException("原生 MySQL 回归必须使用专用回环营销库");
            }
            db = new DriverManagerDataSource(nativeUrl, System.getenv("BK_V2_TEST_MYSQL_USER"),
                    System.getenv("BK_V2_TEST_MYSQL_PASSWORD"));
        }
        jdbc = new JdbcTemplate(db);
        clock = new TestClock(AT);
        applications = new PublicationApplicationLedger(db, clock);
        grants = new PublicationWorkGrantLedger(jdbc);
    }

    @AfterEach
    void closeFixture() {
        if (h2 != null) {
            h2.shutdown();
        }
    }

    @Test
    void rejectsWholeApplicationWhenOneGrantExpiresAndReplaysOnlyRejection() {
        var key = input("expired");
        var expired = grant(second, AT);
        var firstRef = grant(first, AT.plusSeconds(90));
        var known = new HashMap<>(Map.of(first.workUuid(), firstRef, second.workUuid(), expired));
        assertThat(applications.accept(key, reviewed, known))
                .isEqualTo(new PublicationApplicationLedger.Returned(List.of(second.workUuid())));
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM marketing_v2_publication_application
                WHERE state='RETURNED_TO_DRAFT' AND outcome_json LIKE ?
                """, Long.class, "%" + second.workUuid() + "%")).isEqualTo(1);
        assertThat(jdbc.queryForObject("""
                SELECT outcome_json FROM marketing_v2_publication_application
                WHERE state='RETURNED_TO_DRAFT' AND outcome_json LIKE ?
                """, String.class, "%" + second.workUuid() + "%"))
                .doesNotContain(first.workUuid().toString(), "authorizations", "evidence");

        known.put(second.workUuid(), grant(second, null));
        assertThat(applications.accept(key, reviewed, known))
                .isEqualTo(new PublicationApplicationLedger.Returned(List.of(second.workUuid())));
        assertThat(applications.accept(input("new"), reviewed, known))
                .isInstanceOf(PublicationApplicationLedger.Accepted.class);
    }

    @Test
    void concurrentReplayUsesOneAcceptedSnapshotEvenAfterRevocation() throws Exception {
        var input = input("parallel");
        var firstRef = grant(first, AT.plusSeconds(1));
        var secondRef = grant(second, null);
        var known = Map.of(first.workUuid(), firstRef, second.workUuid(), secondRef);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var gate = new CountDownLatch(1);
            var firstCall = pool.submit(() -> { gate.await(); return applications.accept(input, reviewed, known); });
            var secondCall = pool.submit(() -> { gate.await(); return applications.accept(input, reviewed, known); });
            gate.countDown();
            var original = (PublicationApplicationLedger.Accepted) firstCall.get(15, TimeUnit.SECONDS);
            assertThat(secondCall.get(15, TimeUnit.SECONDS)).isEqualTo(original);
            assertThat(original.evidence().authorizations()).extracting(part -> part.material().version())
                    .containsExactly(7L, 9L, 4L);
            assertThat(original.evidence().warnings()).extracting(ExpiryWarning::materialId).containsExactly(first.workUuid());
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_v2_publication_application WHERE application_id=?",
                    Long.class, original.applicationId().toString())).isEqualTo(1);

            clock.now = AT.plusSeconds(2);
            assertThat(grants.revoke(secondRef, 31, 19, clock.now)).isTrue();
            assertThat(new PublicationApplicationLedger(db, clock).accept(input, reviewed, Map.of())).isEqualTo(original);
            assertThat(applications.accept(input("after-loss"), reviewed, known))
                    .isEqualTo(new PublicationApplicationLedger.Returned(List.of(first.workUuid(), second.workUuid())));

            var changed = new Material(Slot.IMAGE, second.workUuid(), 5, "d".repeat(64), 19, EXTRACT);
            assertThatThrownBy(() -> applications.accept(input, new Reviewed(SCOPE, DRAFT, List.of(body, first, changed)), known))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(applications.accept(input, reviewed, Map.of())).isEqualTo(original);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void validationFaultRollsBackReservationLeavingRequestReusable() {
        var candidate = new Input(prefix + "-rollback", DRAFT, CHANNEL, "wrong");
        var known = Map.of(first.workUuid(), grant(first, null), second.workUuid(), grant(second, null));
        long count = jdbc.queryForObject("SELECT COUNT(*) FROM marketing_v2_publication_application", Long.class);
        assertThatThrownBy(() -> applications.accept(candidate, reviewed, known)).isInstanceOf(IllegalArgumentException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_v2_publication_application", Long.class)).isEqualTo(count);
        assertThat(applications.accept(input("rollback"), reviewed, known)).isInstanceOf(PublicationApplicationLedger.Accepted.class);
    }

    @Test
    void contract2AddsOnlyExplicitNewFactAndSameKeyRejectsEitherDirectionOfDowngrade() {
        if (h2!=null) jdbc.execute("ALTER TABLE marketing_v2_publication_application ADD contract_version VARCHAR(8)");
        var same=new Reviewed(SCOPE,DRAFT,List.of(body,first,second),List.of(),new BusinessSource("76","44","c".repeat(64)),
                new TargetEvidence(892,1,1,50));
        var old=input("legacy-contract");
        var fresh=input("explicit-contract-2");
        var known=Map.of(first.workUuid(),grant(first,null),second.workUuid(),grant(second,null));
        var originals=(PublicationApplicationLedger.Accepted)applications.accept(old,same,known);
        assertThatThrownBy(()->applications.acceptVerified(old,same,known,"2.0",()->DRAFT))
                .isInstanceOf(IllegalArgumentException.class);
        var modern=(PublicationApplicationLedger.Accepted)applications.acceptVerified(fresh,same,known,"2.0",()->DRAFT);
        assertThat(applications.acceptVerified(fresh,same,Map.of(),"2.0",()->DRAFT)).isEqualTo(modern);
        assertThatThrownBy(()->applications.accept(fresh,same,known)).isInstanceOf(IllegalArgumentException.class);
        assertThat(applications.accept(old,same,Map.of())).isEqualTo(originals);
        assertThat(jdbc.queryForObject("SELECT contract_version FROM marketing_v2_publication_application WHERE application_id=?",
                String.class,originals.applicationId().toString())).isNull();
        assertThat(jdbc.queryForObject("SELECT contract_version FROM marketing_v2_publication_application WHERE application_id=?",
                String.class,modern.applicationId().toString())).isEqualTo("2.0");
    }

    private Input input(String suffix) {
        return new Input(prefix + "-" + suffix, DRAFT, CHANNEL, SCOPE.targetRef());
    }

    private UUID grant(Material material, Instant expiry) {
        var grant=grants.recordApproval(new PublicationWorkGrantLedger.Approval(31, 19, 12, material.workUuid(),
                CHANNEL, AT.minusSeconds(1), AT.minusSeconds(1), expiry, null));
        jdbc.update("""
            INSERT INTO marketing_publication_work_grant_proof(grant_id,company_id,granted_by_user_id,
                request_uuid,grant_authority_version,grant_source_ref) VALUES(?,31,19,?,1,'verified-fixture')
            """,grant.toString(),UUID.randomUUID().toString());
        return grant;
    }

    private static final class TestClock extends Clock {
        private volatile Instant now;

        private TestClock(Instant now) { this.now = now; }

        @Override public Instant instant() { return now; }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }

        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
    }
}
