package com.bkanent.marketing.handoff;

import static com.bkanent.marketing.handoff.MarketingHandoffEvidenceLedger.*;
import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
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
    private JdbcTemplate jdbc;
    private MarketingHandoffEvidenceLedger ledger;

    @BeforeEach
    void setup() {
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
