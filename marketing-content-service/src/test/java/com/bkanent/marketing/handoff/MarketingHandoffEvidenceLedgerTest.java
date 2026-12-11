package com.bkanent.marketing.handoff;

import static com.bkanent.marketing.handoff.MarketingHandoffEvidenceLedger.*;
import static org.junit.jupiter.api.Assertions.*;

import com.bkanent.common.authz.*;
import java.nio.file.Files;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class MarketingHandoffEvidenceLedgerTest {
    private static final Instant NOW = Instant.parse("2026-12-11T10:45:00Z");
    private static final Instant START = NOW.minusSeconds(10);
    private static final Instant END = NOW.plusSeconds(30);
    private static final Subject ASSIGNMENT = new Subject(11, 41, 42, 142);
    private static final Subject DUTY = new Subject(11, 0, 42, 142);
    private final Key assignment = new Key(Kind.ASSIGNMENT, UUID.randomUUID());
    private final Key duty = new Key(Kind.DUTY, UUID.randomUUID());
    private EmbeddedDatabase database;
    private KeyPair issuer;
    private JdbcTemplate jdbc;
    private MarketingHandoffEvidenceLedger ledger;

    @BeforeEach
    void setup() throws Exception {
        issuer = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        database = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build();
        jdbc = new JdbcTemplate(database);
        jdbc.execute("SET MODE MySQL");
        Path path = Path.of("sql/migrations/20261211_marketing_handoff_evidence.sql");
        if (!Files.isRegularFile(path)) path = Path.of("..").resolve(path);
        new ResourceDatabasePopulator(new FileSystemResource(path)).execute(database);
        ledger = ledgerAt(NOW);
    }

    @AfterEach
    void close() {
        if (database != null) database.shutdown();
    }

    @Test
    void exactPairNeedsSeparateEvidenceAndMatchingCompanyBrokerAndReceiver() {
        put(assignment, ASSIGNMENT);
        assertFalse(match(ledger, 1, 1));
        put(duty, DUTY);
        assertTrue(match(ledgerAt(NOW), 1, 1));
        assertFalse(ledger.matchesCurrentPair(new Version(duty, 1), new Version(assignment, 1), ASSIGNMENT));
        assertFalse(ledger.matchesCurrentPair(new Version(assignment, 1), new Version(duty, 1),
                new Subject(12, 41, 42, 142)));
        assertFalse(ledger.matchesCurrentPair(new Version(assignment, 1), new Version(duty, 1),
                new Subject(11, 99, 42, 142)));
        for (var wrong : List.of(new Subject(12, 0, 42, 142), new Subject(11, 0, 43, 142), new Subject(11, 0, 42, 143))) {
            var otherDuty = new Key(Kind.DUTY, UUID.randomUUID());
            put(otherDuty, wrong);
            assertFalse(ledger.matchesCurrentPair(new Version(assignment, 1), new Version(otherDuty, 1), ASSIGNMENT));
        }
        assertFalse(match(ledgerAt(END), 1, 1));
        assertFalse(match(ledgerAt(NOW.minusNanos(1000)), 1, 1));
    }

    @Test
    void revokedDutyPreservesHistoryAndInvalidatesOnlyReferencesToIt() {
        put(assignment, ASSIGNMENT);
        put(duty, DUTY);
        ledger.record(duty, 1, DUTY, 98, "duty-rechecked", START, END);
        assertFalse(match(ledger, 1, 1));
        assertTrue(match(ledger, 1, 2));
        ledger.revoke(duty, 2, DUTY, 99, "duty-revoked");
        assertFalse(match(ledgerAt(NOW), 1, 1));
        assertFalse(match(ledgerAt(NOW), 1, 2));
        assertFalse(match(ledgerAt(NOW), 1, 3));
        assertEquals(1, ledger.latest(assignment).orElseThrow().version());
        assertTrue(ledger.latest(duty).orElseThrow().revoked());
        assertEquals(List.of("recorded", "duty-rechecked", "duty-revoked"), jdbc.queryForList("""
                SELECT evidence_code FROM marketing_handoff_evidence WHERE evidence_kind='DUTY' ORDER BY evidence_version
                """, String.class));
        assertThrows(Conflict.class, () -> ledger.record(duty, 3, DUTY, 99, "revive", START, END));
    }

    @Test
    void rejectsSelfRegistrationChangedSubjectFutureDutyAndStaleRevocation() {
        assertThrows(IllegalArgumentException.class, () -> ledger.record(assignment, 0, ASSIGNMENT, 42, "self", START, END));
        assertThrows(IllegalArgumentException.class, () -> ledger.record(duty, 0, DUTY, 42, "self", START, END));
        assertThrows(IllegalArgumentException.class, () -> ledger.record(duty, 0, DUTY, 99, "future", NOW.plusSeconds(1), END));
        assertThrows(IllegalArgumentException.class, () -> ledger.record(duty, 0, DUTY, 99, "expired", START, NOW));
        assertTrue(ledger.latest(assignment).isEmpty());
        assertTrue(ledger.latest(duty).isEmpty());
        put(assignment, ASSIGNMENT);
        put(duty, DUTY);
        assertThrows(Conflict.class, () -> ledger.record(assignment, 1, new Subject(11, 41, 43, 143), 99, "substitute", START, END));
        assertThrows(Conflict.class, () -> ledger.revoke(assignment, 0, ASSIGNMENT, 99, "stale"));
        assertTrue(match(ledger, 1, 1));
        ledger.revoke(assignment, 1, ASSIGNMENT, 99, "cancelled");
        assertFalse(match(ledger, 1, 1));
        assertFalse(match(ledger, 2, 1));
        assertFalse(ledger.latest(duty).orElseThrow().revoked());
    }

    @Test
    void concurrentWritesOnSameVersionCannotBothAppend() throws Exception {
        put(assignment, ASSIGNMENT);
        var ready = new CountDownLatch(2);
        var go = new CountDownLatch(1);
        Callable<Boolean> write = () -> {
            ready.countDown();
            if (!go.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("barrier timeout");
            try {
                ledger.record(assignment, 1, ASSIGNMENT, 99, "concurrent", START, END);
                return true;
            } catch (Conflict rejected) {
                return false;
            }
        };
        var pool = Executors.newFixedThreadPool(2);
        try {
            var one = pool.submit(write);
            var two = pool.submit(write);
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();
            assertNotEquals(one.get(10, TimeUnit.SECONDS), two.get(10, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        assertEquals(2, ledger.latest(assignment).orElseThrow().version());
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM marketing_handoff_evidence", Integer.class));
    }

    @Test
    void signedStationRequiresExactOperationCompanyAndTrustedIdentity() {
        var directory = Map.of(41L, new MarketingHandoffStation.Identity(41, 11, 141, false),
                42L, new MarketingHandoffStation.Identity(42, 11, 142, true),
                43L, new MarketingHandoffStation.Identity(43, 12, 143, true));
        var station = new MarketingHandoffStation(ledger, user -> Optional.ofNullable(directory.get(user)));
        assertThrows(AuthzException.class, () -> station.assign(41, 42, 0, "no-signature", START, END));
        try (var ignored = signed(99, Map.of("STORE", 11L), List.of(MarketingHandoffStation.ASSIGN), true)) {
            assertThrows(AuthzException.class, () -> station.assign(41, 42, 0, "no-company", START, END));
        }
        try (var ignored = signed(99, Map.of("COMPANY", 11L), List.of("marketing.handoff.assignment.all"), true)) {
            assertThrows(AuthzException.class, () -> station.assign(41, 42, 0, "admin-only", START, END));
        }
        try (var ignored = signed(42, Map.of("COMPANY", 11L), List.of(MarketingHandoffStation.VERIFY_DUTY), true)) {
            assertThrows(AuthzException.class, () -> station.verifyDuty(42, 0, "self", START, END));
        }
        try (var ignored = signed(99, Map.of("COMPANY", 11L), List.of(MarketingHandoffStation.ASSIGN), false)) {
            assertThrows(AuthzException.class, () -> station.assign(41, 43, 0, "cross-company", START, END));
            assertThrows(AuthzException.class, () -> station.assign(41, 71, 0, "unknown", START, END));
            assertThrows(AuthzException.class, () -> station.verifyDuty(42, 0, "wrong-operation", START, END));
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM marketing_handoff_evidence", Integer.class));
            station.assign(41, 42, 0, "assigned", START, END);
        }
        assertTrue(ledger.findCanonicalPair(11, 41).isEmpty());
        var unavailable = new MarketingHandoffStation(ledger, user -> { throw new IllegalStateException(); });
        try (var ignored = signed(99, Map.of("COMPANY", 11L), List.of(MarketingHandoffStation.VERIFY_DUTY), false)) {
            assertEquals(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE, assertThrows(AuthzException.class,
                    () -> unavailable.verifyDuty(42, 0, "dependency-down", START, END)).code());
            assertThrows(AuthzException.class, () -> station.verifyDuty(41, 0, "disabled", START, END));
            station.verifyDuty(42, 0, "verified", START, END);
        }
        assertEquals(ASSIGNMENT, ledger.findCanonicalPair(11, 41).orElseThrow().subject());
    }

    @Test
    void canonicalSlotStopsOldAssigneeAndIgnoresCallerChosenEvidenceReferences() {
        var directory = Map.of(41L, new MarketingHandoffStation.Identity(41, 11, 141, true),
                42L, new MarketingHandoffStation.Identity(42, 11, 142, true),
                43L, new MarketingHandoffStation.Identity(43, 11, 143, true));
        var station = new MarketingHandoffStation(ledger, user -> Optional.ofNullable(directory.get(user)));
        // 非正式引用不参与唯一现行指派的选择，即使其内容和有效期看似齐全。
        put(assignment, ASSIGNMENT);
        put(duty, DUTY);
        assertTrue(ledger.findCanonicalPair(11, 41).isEmpty());
        try (var ignored = signed(99, Map.of("COMPANY", 11L),
                List.of(MarketingHandoffStation.ASSIGN, MarketingHandoffStation.VERIFY_DUTY).stream().sorted().toList(), false)) {
            station.verifyDuty(42, 0, "duty-b", START, END);
            station.verifyDuty(43, 0, "duty-c", START, END);
            station.assign(41, 42, 0, "assign-b", START, END);
            var former = ledger.findCanonicalPair(11, 41).orElseThrow();
            assertThrows(Conflict.class, () -> station.assign(41, 43, 0, "stale-slot", START, END));
            station.assign(41, 43, 1, "assign-c", START, END);
            var current = ledger.findCanonicalPair(11, 41).orElseThrow();
            assertEquals(43, current.subject().receiver());
            assertEquals(former.assignment().key(), current.assignment().key());
            assertFalse(ledger.matchesCurrentPair(former.assignment(), former.duty(), former.subject()));

            station.revoke(Kind.DUTY, 43, 1, "left");
            assertTrue(ledger.findCanonicalPair(11, 41).isEmpty());
            assertFalse(ledger.matchesCurrentPair(former.assignment(), former.duty(), former.subject()));
            station.verifyDuty(43, 2, "reverified", START, END);
            assertEquals(3, ledger.findCanonicalPair(11, 41).orElseThrow().duty().version());
        }
    }

    private AuthzRequestScope.Scope signed(long user, Map<String, Long> identities, List<String> permissions, boolean admin) {
        String token = "synthetic-handoff-token";
        String audience = "marketing-content-service";
        String path = "/marketing/test-only-handoff";
        String kid = "handoff-test-signer";
        byte[] body = new byte[0];
        var clockNow = Instant.now();
        long now = clockNow.getEpochSecond();
        String actor = Long.toString(user);
        String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        String digest = AuthzCanonicalHash.bodyHash(body);
        var binding = new RequestBinding("gateway", audience, "POST", path, path, AuthzWireCodec.parseQuery(null), UUID.randomUUID().toString(),
                null, null, digest, digest, nonce, now, now + 60);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot(actor, 1, 1, admin, permissions, null, identities,
                AuthzContract.ALGORITHM, kid, null), issuer.getPrivate());
        String snapshotHash = AuthzCanonicalHash.snapshotHash(snapshot);
        var context = AuthzSignature.sign(new AuthorizationContext(actor, 1, 0, snapshotHash, permissions, audience,
                binding.requestId(), null, null, digest, AuthzCanonicalHash.resolveRequestHash(token, binding), nonce,
                now, now + 60, now + 300, identities, AuthzContract.ALGORITHM, kid, null), issuer.getPrivate());
        var freshness = AuthzSignature.sign(new AuthzFreshness(actor, 1, 0, AuthorizationStatus.ACTIVE, snapshotHash,
                now, now + 30, nonce, AuthzContract.ALGORITHM, kid, null), issuer.getPrivate());
        return AuthzRequestScope.verifyAndOpen(new AuthzResponse(snapshot, context, freshness), binding, token,
                audience, "POST", path, null, body, Map.of(kid, issuer.getPublic()), clockNow);
    }

    private boolean match(MarketingHandoffEvidenceLedger store, long a, long d) {
        return store.matchesCurrentPair(new Version(assignment, a), new Version(duty, d), ASSIGNMENT);
    }

    private void put(Key key, Subject subject) {
        ledger.record(key, 0, subject, 99, "recorded", START, END);
    }

    private MarketingHandoffEvidenceLedger ledgerAt(Instant time) {
        return new MarketingHandoffEvidenceLedger(jdbc, Clock.fixed(time, ZoneOffset.UTC));
    }
}
