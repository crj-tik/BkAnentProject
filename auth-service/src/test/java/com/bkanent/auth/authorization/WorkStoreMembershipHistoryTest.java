package com.bkanent.auth.authorization;

import static org.junit.jupiter.api.Assertions.*;

import com.bkanent.auth.config.AuthTokenProperties;
import com.bkanent.auth.entity.UserAccountEntity;
import com.bkanent.auth.service.AuthTokenService;
import com.bkanent.auth.service.InMemoryTokenRevocationStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

class WorkStoreMembershipHistoryTest {
    private JdbcTemplate jdbc;
    private AuthorizationRepository repository;
    private OrganizationManagementService org;
    private ManualClock clock;
    private String admin;

    @BeforeEach void setup() throws Exception {
        var fixture = new AuthorizationRepositoryTest();
        fixture.setup();
        jdbc = fixture.jdbc;
        repository = new AuthorizationRepository(jdbc, new DataSourceTransactionManager(jdbc.getDataSource()), true);
        String migration = Files.readString(Path.of("../sql/migrations/20261215_auth_work_store_membership_event.sql"));
        jdbc.execute(migration.replace(" CHARACTER SET ascii COLLATE ascii_bin", "")
                .replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4", ""));
        jdbc.update("""
                INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id,store_business_id)
                VALUES (100,'CO','公司','COMPANY',NULL,NULL),(101,'A','甲店','STORE',100,501),
                   (102,'B','乙店','STORE',100,502),(103,'C','丙店','STORE',100,503),
                   (104,'D','未映射店','STORE',100,NULL)
                """);
        var properties = new AuthTokenProperties();
        properties.setSecret("isolated-organization-provenance-test-secret");
        var tokens = new AuthTokenService(properties, new InMemoryTokenRevocationStore());
        tokens.initialize();
        var account = new UserAccountEntity();
        account.setId(3L);
        admin = tokens.issueAccessToken(account);
        clock = new ManualClock(at("2026-12-15T09:00:00+08:00"));
        org = new OrganizationManagementService(tokens, repository, clock, true);
    }

    @Test void realMiddayAndSecondMoveFreezeBothSidesUnderTheActualSharedAuthEvent() {
        var start = clock.instant();
        var first = org.addPrimaryMember(admin, 101, 1);
        assertEquals(start, point(first.eventId(), "ADD_EFFECTIVE"));
        assertEquals(501L, repository.snapshot(1, start).orElseThrow().businessIdentities().get("STORE"));

        clock.set(at("2026-12-15T12:00:00+08:00"));
        var noon = org.movePrimaryMember(admin, 101, 1, 102);
        assertEquals(clock.instant(), point(noon.eventId(), "MOVE_OUT"));
        assertEquals(clock.instant(), point(noon.eventId(), "MOVE_IN"));
        assertEquals(List.of(501L, 502L), eventStoreIds(noon.eventId()));
        assertEquals(502L, repository.snapshot(1, clock.instant()).orElseThrow().businessIdentities().get("STORE"),
                "原任职留痕不会保留旧门店的实时权限");

        clock.set(at("2026-12-15T17:00:00+08:00"));
        var evening = org.movePrimaryMember(admin, 102, 1, 103);
        assertEquals(List.of(502L, 503L), eventStoreIds(evening.eventId()));
        assertEquals(clock.instant(), point(evening.eventId(), "MOVE_OUT"));

        clock.set(at("2026-12-16T00:00:00+08:00"));
        var end = org.endPrimaryMember(admin, 103, 1);
        assertEquals(clock.instant(), point(end.eventId(), "END"));
        assertNull(repository.snapshot(1, clock.instant()).orElseThrow().businessIdentities().get("STORE"));
        assertEquals(6, total());
        assertEquals(0, jdbc.queryForObject("""
                SELECT COUNT(*) FROM auth_work_store_membership_event x
                WHERE NOT EXISTS (SELECT 1 FROM auth_authorization_audit a
                    WHERE a.event_id=x.auth_event_id AND a.actor_id=x.operator_user_id AND a.target_id=x.user_id)
                """, Integer.class));
    }

    @Test void canceledFuturePlanHasNoEffectiveEndAndMappingChangesNeverReinterpretHistoricalCode() {
        var opening = org.addPrimaryMember(admin, 101, 1);
        var plannedFrom = at("2026-12-16T00:00:00+08:00");
        var scheduled = org.addMembership(admin, 102, new OrganizationManagementService.MembershipRequest(
                2L, true, plannedFrom, plannedFrom.plusSeconds(3600)));
        assertEquals(plannedFrom, jdbc.queryForObject("""
                SELECT valid_from FROM auth_work_store_membership_event WHERE auth_event_id=?
                """, Timestamp.class, scheduled.eventId()).toInstant());
        assertEquals(clock.instant(), point(scheduled.eventId(), "ADD_SCHEDULED"));
        clock.set(at("2026-12-15T18:00:00+08:00"));
        var cancel = org.endPrimaryMember(admin, 102, 2);
        assertEquals(clock.instant(), point(cancel.eventId(), "CANCEL"));
        assertNull(repository.snapshot(2, plannedFrom).orElseThrow().businessIdentities().get("STORE"));
        org.setStoreBusinessId(admin, 101, 601L);
        assertEquals(List.of(501L), eventStoreIds(opening.eventId()));
        var end = org.endPrimaryMember(admin, 101, 1);
        assertEquals(List.of(501L), eventStoreIds(end.eventId()));
        assertEquals(1L, jdbc.queryForObject("SELECT store_org_revision FROM auth_work_store_membership_event WHERE auth_event_id=?",
                Long.class, end.eventId()));
        assertEquals(2L, jdbc.queryForObject("SELECT revision FROM auth_org_unit WHERE id=101", Long.class));
    }

    @Test void missingOrLegacyMappingDoesNotBecomeHistoricalEvidenceAndInsertFailureRollsBack() {
        var now = clock.instant();
        jdbc.update("INSERT INTO auth_org_membership(user_id,org_id,is_primary,valid_from) VALUES (1,101,1,?)",
                Timestamp.from(now.minusSeconds(60)));
        var move = org.movePrimaryMember(admin, 101, 1, 102);
        assertEquals(List.of(502L), eventStoreIds(move.eventId()), "旧移出关系不得从现在店号补写");
        var unmapped = org.addPrimaryMember(admin, 104, 2);
        assertTrue(eventStoreIds(unmapped.eventId()).isEmpty());
        org.setStoreBusinessId(admin, 104, 504L);
        clock.set(now.plusSeconds(30));
        assertTrue(eventStoreIds(org.endPrimaryMember(admin, 104, 2).eventId()).isEmpty());
        jdbc.execute("ALTER TABLE auth_work_store_membership_event ADD CONSTRAINT fixture_history_fail CHECK (store_org_id<>103)");
        assertThrows(DataIntegrityViolationException.class, () -> org.addPrimaryMember(admin, 103, 2));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM auth_org_membership WHERE user_id=2 AND org_id=103", Integer.class));
        assertEquals(1, total());
    }

    private Instant point(String event, String action) {
        return jdbc.queryForObject("""
                SELECT event_at FROM auth_work_store_membership_event WHERE auth_event_id=? AND action_code=?
                """, Timestamp.class, event, action).toInstant();
    }

    private List<Long> eventStoreIds(String event) {
        return jdbc.queryForList("""
                SELECT store_business_id FROM auth_work_store_membership_event WHERE auth_event_id=? ORDER BY store_business_id
                """, Long.class, event);
    }

    private int total() { return jdbc.queryForObject("SELECT COUNT(*) FROM auth_work_store_membership_event", Integer.class); }

    private static Instant at(String time) { return OffsetDateTime.parse(time).toInstant(); }

    private static final class ManualClock extends Clock {
        private Instant instant;
        ManualClock(Instant instant) { this.instant = instant; }
        void set(Instant value) { instant = value; }
        @Override public Instant instant() { return instant; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant, zone); }
    }
}
