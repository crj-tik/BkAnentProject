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
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.ReferenceConfig;
import org.apache.dubbo.config.RegistryConfig;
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
    private KeyPair marketing;
    private JdbcTemplate jdbc;
    private MarketingHandoffEvidenceLedger ledger;

    @BeforeEach
    void setup() throws Exception {
        issuer = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        marketing = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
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
    void stationRejectsMissingOrCrossCompanyAndRequiresSeparateEvidence() {
        var station = station(this::testReceipt, Clock.systemUTC());
        var assign = command(MarketingHandoffIdentityCommand.Action.ASSIGN, 41, 42, 0, "assigned");
        var duty = command(MarketingHandoffIdentityCommand.Action.VERIFY_DUTY, 0, 42, 0, "verified");
        var in = signed(assign, 99, Map.of("COMPANY", 11L), List.of(MarketingHandoffStation.ASSIGN));
        assertThrows(AuthzException.class, () -> station.register(assign, in.binding(), in.digest()));
        assertThrows(AuthzException.class, () -> register(station, assign, 99, Map.of("STORE", 11L),
                MarketingHandoffStation.ASSIGN));
        assertThrows(AuthzException.class, () -> register(station, assign, 99, Map.of("COMPANY", 11L),
                "marketing.handoff.assignment.all"));
        assertThrows(AuthzException.class, () -> register(station, duty, 42, Map.of("COMPANY", 11L),
                MarketingHandoffStation.VERIFY_DUTY));
        assertThrows(AuthzException.class, () -> register(station, assign, 99, Map.of("COMPANY", 12L),
                MarketingHandoffStation.ASSIGN));
        assertEquals(0, count());

        register(station, assign);
        assertTrue(ledger.findCanonicalPair(11, 41).isEmpty());
        register(station, duty);
        assertEquals(ASSIGNMENT, ledger.findCanonicalPair(11, 41).orElseThrow().subject());
        assertThrows(Conflict.class, () -> register(station, assign));
        assertThrows(Conflict.class, () -> register(station, duty));
        assertEquals(2, count());
    }

    @Test
    void effectiveMoveBindsASeparateCaseThroughTheSameSignedStationAndAtomicLedger() throws Exception {
        String migration=Files.readString(Path.of("../sql/migrations/20261217_marketing_handoff_move_case.sql"));
        jdbc.execute(migration.replace(" CHARACTER SET ascii COLLATE ascii_bin","")
                .replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin",""));
        var now=Instant.now();
        ledger=ledgerAt(now);
        var service=station(this::testReceipt,Clock.systemUTC());
        var cases=new MarketingHandoffMoveCase(ledger,Clock.systemUTC(),now.minusSeconds(100));
        var first=UUID.randomUUID(); var second=UUID.randomUUID(); var third=UUID.randomUUID();
        java.util.function.BiFunction<UUID,Long,MarketingHandoffIdentityCommand> duty=(event,previous)->new MarketingHandoffIdentityCommand(
                MarketingHandoffIdentityCommand.Action.VERIFY_DUTY,0,42,previous,
                com.bkanent.common.authz.MarketingHandoffEffectiveMove.dutyCode(event),now.minusSeconds(20),now.plusSeconds(100));
        java.util.function.BiFunction<UUID,Long,MarketingHandoffIdentityCommand> assignment=(event,previous)->new MarketingHandoffIdentityCommand(
                MarketingHandoffIdentityCommand.Action.ASSIGN,41,42,previous,
                com.bkanent.common.authz.MarketingHandoffEffectiveMove.assignmentCode(event,previous+1),now.minusSeconds(20),now.plusSeconds(100));
        MarketingHandoffStation.EffectiveMoveClient authority=(c,b,d,i,p)->{
            var identity=MarketingHandoffIdentityReceipt.issue(c,i,p,new MarketingHandoffIdentityReceipt.Identity(41,11,141,true),
                    new MarketingHandoffIdentityReceipt.Identity(42,11,142,true),"receipt",issuer.getPrivate(),Instant.now());
            var event=com.bkanent.common.authz.MarketingHandoffEffectiveMove.locator(c).event();
            var fact=new com.bkanent.common.authz.MarketingHandoffEffectiveMove.Fact(event,11,41,501,701,901,1,502,702,now.minusSeconds(4));
            return new com.bkanent.common.authz.MarketingHandoffEffectiveMove.VerifiedAssignment(identity,
                    com.bkanent.common.authz.MarketingHandoffEffectiveMove.issue(fact,c,identity,"receipt",issuer.getPrivate()));
        };
        java.util.function.Function<MarketingHandoffIdentityCommand,UUID> assign=cmd->{
            var i=signed(cmd,99,Map.of("COMPANY",11L),List.of(MarketingHandoffStation.ASSIGN));
            try (var ignored=open(i)) { return service.registerEffectiveMove(cmd,i.binding(),i.digest(),cases,authority); }
        };
        var command=assignment.apply(first,0L);
        assertThrows(AuthzException.class,()->register(service,command));
        assertThrows(AuthzException.class,()->assign.apply(command));
        assertEquals(0,count());
        register(service,duty.apply(first,0L));
        var ref=assign.apply(command);
        assertEquals(ref,assign.apply(command));
        assertEquals(2,count());
        assertEquals(99L,jdbc.queryForObject("SELECT assigner_user_id FROM marketing_handoff_move_case",Long.class));
        assertEquals(99L,jdbc.queryForObject("SELECT duty_verifier_user_id FROM marketing_handoff_move_case",Long.class));
        var earliest=jdbc.queryForList("SELECT * FROM marketing_handoff_move_case WHERE auth_event_id=?",first.toString());
        register(service,duty.apply(second,1L));
        assertThrows(AuthzException.class,()->assign.apply(command));
        assertNotEquals(ref,assign.apply(assignment.apply(second,1L)));
        assertEquals(earliest,jdbc.queryForList("SELECT * FROM marketing_handoff_move_case WHERE auth_event_id=?",first.toString()));
        assertEquals(2,jdbc.queryForObject("SELECT COUNT(*) FROM marketing_handoff_move_case",Integer.class));
        register(service,duty.apply(third,2L));
        jdbc.execute("ALTER TABLE marketing_handoff_move_case ADD CONSTRAINT synthetic_reject_next CHECK (assignment_version<3)");
        int before=count();
        assertThrows(AuthzException.class,()->assign.apply(assignment.apply(third,2L)));
        assertEquals(before,count(),"新案号落账失败必须回滚同事务新增的指派");
        assertEquals(2,jdbc.queryForObject("SELECT COUNT(*) FROM marketing_handoff_move_case",Integer.class));
    }

    @Test
    void canonicalSlotStopsOldAssigneeAndIgnoresNoncanonicalEvidence() {
        var station = station(this::testReceipt, Clock.systemUTC());
        var assign = MarketingHandoffIdentityCommand.Action.ASSIGN;
        var duty = MarketingHandoffIdentityCommand.Action.VERIFY_DUTY;
        put(assignment, ASSIGNMENT);
        put(this.duty, DUTY);
        assertTrue(ledger.findCanonicalPair(11, 41).isEmpty());
        register(station, command(duty, 0, 42, 0, "duty-b"));
        register(station, command(duty, 0, 43, 0, "duty-c"));
        register(station, command(assign, 41, 42, 0, "assign-b"));
        var former = ledger.findCanonicalPair(11, 41).orElseThrow();
        assertThrows(Conflict.class, () -> register(station, command(assign, 41, 43, 0, "stale-slot")));
        register(station, command(assign, 41, 43, 1, "assign-c"));
        var current = ledger.findCanonicalPair(11, 41).orElseThrow();
        assertEquals(43, current.subject().receiver());
        assertEquals(former.assignment().key(), current.assignment().key());
        assertFalse(ledger.matchesCurrentPair(former.assignment(), former.duty(), former.subject()));

        var owner = signed(command(duty, 0, 43, 0, "unused"), 99, Map.of("COMPANY", 11L),
                List.of(MarketingHandoffStation.VERIFY_DUTY));
        try (var ignored = open(owner)) {
            station.revoke(Kind.DUTY, 43, 1, "left");
        }
        assertTrue(ledger.findCanonicalPair(11, 41).isEmpty());
        register(station, command(duty, 0, 43, 2, "reverified"));
        assertEquals(3, ledger.findCanonicalPair(11, 41).orElseThrow().duty().version());
    }

    @Test
    void lostExpiredTamperedOrReusedAuthReceiptDoesNotWriteAndChangedCommandNeverLeavesMarketing() {
        var duty = MarketingHandoffIdentityCommand.Action.VERIFY_DUTY;
        var first = command(duty, 0, 42, 0, "original");
        var changed = command(duty, 0, 42, 0, "changed");
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var lost = station((c, b, d, i, p) -> { calls.incrementAndGet(); return null; }, Clock.systemUTC());
        var in = signed(first, 99, Map.of("COMPANY", 11L), List.of(first.action().operation()));
        try (var ignored = open(in)) {
            assertThrows(AuthzException.class, () -> lost.register(changed, in.binding(), in.digest()));
        }
        assertEquals(0, calls.get());
        assertEquals(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,
                assertThrows(AuthzException.class, () -> register(lost, first)).code());
        assertEquals(1, calls.get());

        var late = new java.util.concurrent.atomic.AtomicReference<Instant>();
        Clock slow = new Clock() {
            @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return late.get() == null ? Instant.now() : late.get(); }
        };
        var expired = station((c, b, d, i, p) -> {
            var receipt = testReceipt(c, b, d, i, p);
            late.set(Instant.ofEpochSecond(receipt.expiresAt()));
            return receipt;
        }, slow);
        assertEquals(AuthzErrorCode.EXPIRED, assertThrows(AuthzException.class, () -> register(expired, first)).code());

        var tampered = station((c, b, d, i, p) -> {
            var r = testReceipt(c, b, d, i, p);
            return new MarketingHandoffIdentityReceipt(r.requestHash(), r.callerProofHash(), r.keyId(), r.issuedAt(),
                    r.expiresAt(), null, new MarketingHandoffIdentityReceipt.Identity(42, 11, 9000, true), r.signature());
        }, Clock.systemUTC());
        assertThrows(AuthzException.class, () -> register(tampered, first));
        assertEquals(0, count());

        var seen = new java.util.concurrent.atomic.AtomicReference<MarketingHandoffIdentityReceipt>();
        var cached = station((c, b, d, i, p) -> seen.updateAndGet(r -> r == null ? testReceipt(c, b, d, i, p) : r),
                Clock.systemUTC());
        try (var ignored = open(in)) {
            cached.register(first, in.binding(), in.digest());
            // 原命令相同但服务证明是另一次查询，不能复用上一份回执。
            assertEquals(AuthzErrorCode.PERMISSION_DENIED,
                    assertThrows(AuthzException.class, () -> cached.register(first, in.binding(), in.digest())).code());
        }
        assertThrows(AuthzException.class, () -> register(cached, changed));
        assertEquals(1, count());
    }

    @Test
    @org.junit.jupiter.api.Timeout(35)
    void isolatedAuthAndMarketingProcessesRegisterSeparateEvidenceOnlyAfterAuthReceipt(
            @org.junit.jupiter.api.io.TempDir Path logs) throws Exception {
        String classpath = System.getenv("HANDOFF_AUTH_TEST_CLASSPATH");
        org.junit.jupiter.api.Assumptions.assumeTrue(classpath != null && !classpath.isBlank(),
                "需由 Auth 模块的 Surefire 测试类路径启动独立验收进程");
        var child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", classpath, "com.bkanent.auth.authorization.MarketingHandoffIdentityRehearsal",
                com.bkanent.common.security.ServiceIdentityCrypto.encodePublicKey(marketing.getPublic()))
                .redirectError(logs.resolve("auth-rehearsal.log").toFile()).start();
        try (var bridge = new AuthBridge(child)) {
            var station = new MarketingHandoffStation(ledger, bridge::check,
                    Map.of("auth-receipt-rehearsal", bridge.receiptKey), "marketing-rehearsal",
                    marketing.getPrivate(), Clock.systemUTC());
            var assign = command(MarketingHandoffIdentityCommand.Action.ASSIGN, 1, 2, 0, "designate");
            var duty = command(MarketingHandoffIdentityCommand.Action.VERIFY_DUTY, 0, 2, 0, "on-duty");
            var absent = command(MarketingHandoffIdentityCommand.Action.VERIFY_DUTY, 0, 9, 0, "no-directory");
            assertThrows(AuthzException.class, () -> bridge.register(station, absent));
            assertEquals(0, count());

            bridge.register(station, assign);
            assertEquals(1, count());
            assertTrue(ledger.findCanonicalPair(100, 1).isEmpty());
            assertThrows(Conflict.class, () -> bridge.register(station, assign));
            assertEquals(1, count());

            var dropping = new MarketingHandoffStation(ledger, (c, b, d, a, p) -> {
                bridge.check(c, b, d, a, p);
                return null;
            }, Map.of("auth-receipt-rehearsal", bridge.receiptKey), "marketing-rehearsal",
                    marketing.getPrivate(), Clock.systemUTC());
            assertEquals(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,
                    assertThrows(AuthzException.class, () -> bridge.register(dropping, duty)).code());
            assertEquals(1, count());
            bridge.register(station, duty);
            var confirmed = ledger.findCanonicalPair(100, 1).orElseThrow();
            assertEquals(new Subject(100, 1, 2, 102), confirmed.subject());
            assertEquals(List.of("designate", "on-duty"), jdbc.queryForList(
                    "SELECT evidence_code FROM marketing_handoff_evidence ORDER BY evidence_kind", String.class));

            var later = command(MarketingHandoffIdentityCommand.Action.VERIFY_DUTY, 0, 2, 1, "after-revoke");
            Input previous = bridge.ingress(later);
            assertTrue(bridge.call(Map.of("op", "revoke")).path("revoked").asBoolean());
            assertEquals(AuthzErrorCode.PERMISSION_DENIED,
                    assertThrows(AuthzException.class, () -> bridge.register(station, previous)).code());
            assertEquals(2, count());
            assertEquals(confirmed, ledger.findCanonicalPair(100, 1).orElseThrow());
        } finally {
            child.destroyForcibly();
            assertTrue(child.waitFor(5, TimeUnit.SECONDS));
        }
    }

    static final class AuthBridge implements AutoCloseable {
        private final com.fasterxml.jackson.databind.ObjectMapper json =
                new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
        private final java.io.BufferedReader output;
        private final java.io.BufferedWriter input;
        final java.security.PublicKey ingressKey;
        final java.security.PublicKey receiptKey;
        final String receiptKeyId;
        private final ReferenceConfig<MarketingHandoffIdentityRpc> reference;
        private final MarketingHandoffIdentityRpc remote;


        AuthBridge(Process child) throws java.io.IOException {
            this(child, false);
        }

        AuthBridge(Process child, boolean requireRemote) throws java.io.IOException {
            output = child.inputReader(java.nio.charset.StandardCharsets.UTF_8);
            input = child.outputWriter(java.nio.charset.StandardCharsets.UTF_8);
            var ready = read();
            ingressKey = com.bkanent.common.security.ServiceIdentityCrypto.decodePublicKey(ready.path("ingressKey").asText());
            receiptKey = com.bkanent.common.security.ServiceIdentityCrypto.decodePublicKey(ready.path("receiptKey").asText());
            int port = ready.path("rpcPort").asInt();
            if (requireRemote != (port > 0 && port <= 65535)) throw new java.io.IOException("演习服务通道不匹配");
            receiptKeyId = requireRemote ? "test-handoff-signer" : "auth-receipt-rehearsal";
            if (!requireRemote) {
                reference = null;
                remote = null;
                return;
            }
            var app = new ApplicationConfig("marketing-handoff-loopback-fixture");
            app.setQosEnable(false);
            app.setEnableFileCache(false);
            reference = new ReferenceConfig<>();
            reference.setApplication(app);
            reference.setRegistry(new RegistryConfig("N/A"));
            reference.setInterface(MarketingHandoffIdentityRpc.class);
            reference.setGroup("marketing-handoff-rehearsal");
            reference.setVersion("1.0");
            reference.setInjvm(false);
            reference.setUrl("dubbo://[::1]:" + port + "/" + MarketingHandoffIdentityRpc.class.getName());
            reference.setParameters(Map.of("serialization", "fastjson2ctor"));
            reference.setRetries(0);
            reference.setTimeout(2500);
            try {
                remote = reference.get();
            } catch (RuntimeException failed) {
                reference.destroy();
                throw failed;
            }
        }

        MarketingHandoffIdentityReceipt check(MarketingHandoffIdentityCommand c, RequestBinding b,
                String d, AuthzResponse a, CallerProof p) {
            // 环回模式必须走真实 RPC；网络异常不得退回标准流核验。
            if (remote != null) return remote.check(c, b, d, a, p);
            try {
                return json.treeToValue(call(Map.of("op", "check", "command", c, "binding", b, "digest", d,
                        "ingress", a, "proof", p)), MarketingHandoffIdentityReceipt.class);
            } catch (java.io.IOException failure) {
                throw new IllegalStateException("隔离 Auth 进程通信失败", failure);
            }
        }

        Input ingress(MarketingHandoffIdentityCommand c) throws java.io.IOException {
            var r = call(Map.of("op", "ingress", "command", c));
            return new Input(c, json.treeToValue(r.get("binding"), RequestBinding.class), r.path("digest").asText(),
                    json.treeToValue(r.get("auth"), AuthzResponse.class));
        }

        void register(MarketingHandoffStation station, MarketingHandoffIdentityCommand c) throws java.io.IOException {
            register(station, ingress(c));
        }

        void register(MarketingHandoffStation station, Input i) {
            try (var ignored = AuthzRequestScope.verifyAndOpen(i.ingress(), i.binding(), "synthetic-handoff-ingress-token",
                    "marketing-content-service", "POST", i.binding().originalPath(), null, i.command().ingressBody(),
                    Map.of("test-handoff-signer", ingressKey), Instant.now())) {
                station.register(i.command(), i.binding(), i.digest());
            }
        }

        com.fasterxml.jackson.databind.JsonNode call(Map<String, Object> message) throws java.io.IOException {
            input.write(json.writeValueAsString(message));
            input.newLine();
            input.flush();
            var response = read();
            if (response.has("error")) throw new AuthzException(AuthzErrorCode.valueOf(response.get("error").asText()));
            return response;
        }

        private com.fasterxml.jackson.databind.JsonNode read() throws java.io.IOException {
            var line = output.readLine();
            if (line == null) throw new java.io.EOFException("隔离 Auth 进程结束");
            return json.readTree(line);
        }

        @Override public void close() throws java.io.IOException {
            if (reference != null) reference.destroy();
            input.close();
            output.close();
        }
    }

    private MarketingHandoffIdentityReceipt testReceipt(MarketingHandoffIdentityCommand c, RequestBinding b,
            String d, AuthzResponse i, CallerProof p) {
        return MarketingHandoffIdentityReceipt.issue(c, i, p, c.outgoing() == 0 ? null :
                new MarketingHandoffIdentityReceipt.Identity(c.outgoing(), 11, c.outgoing() + 100, false),
                new MarketingHandoffIdentityReceipt.Identity(c.receiver(), 11, c.receiver() + 100, true),
                "receipt", issuer.getPrivate(), Instant.now());
    }

    private MarketingHandoffStation station(MarketingHandoffStation.AuthIdentityClient client, Clock clock) {
        return new MarketingHandoffStation(ledger, client, Map.of("receipt", issuer.getPublic()),
                "marketing", marketing.getPrivate(), clock);
    }

    private MarketingHandoffIdentityCommand command(MarketingHandoffIdentityCommand.Action action,
            long outgoing, long receiver, long version, String code) {
        return new MarketingHandoffIdentityCommand(action, outgoing, receiver, version, code, START, END);
    }

    private void register(MarketingHandoffStation station, MarketingHandoffIdentityCommand c) {
        register(station, c, 99, Map.of("COMPANY", 11L), c.action().operation());
    }

    private void register(MarketingHandoffStation station, MarketingHandoffIdentityCommand c, long actor,
            Map<String, Long> identities, String permission) {
        var input = signed(c, actor, identities, List.of(permission));
        try (var ignored = open(input)) {
            station.register(c, input.binding(), input.digest());
        }
    }

    private AuthzRequestScope.Scope open(Input i) {
        return AuthzRequestScope.verifyAndOpen(i.ingress(), i.binding(), TOKEN, "marketing-content-service", "POST",
                i.binding().originalPath(), null, i.command().ingressBody(), Map.of("handoff-test-signer", issuer.getPublic()),
                Instant.now());
    }

    private static final String TOKEN = "synthetic-handoff-token";

    private Input signed(MarketingHandoffIdentityCommand command, long user, Map<String, Long> identities,
                         List<String> permissions) {
        String audience = "marketing-content-service";
        String path = command.action().registrationPath();
        String kid = "handoff-test-signer";
        long now = Instant.now().getEpochSecond();
        String actor = Long.toString(user);
        String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        String digest = AuthzCanonicalHash.bodyHash(command.ingressBody());
        var binding = new RequestBinding("gateway", audience, "POST", path, path, List.of(), UUID.randomUUID().toString(),
                null, null, digest, digest, nonce, now, now + 60);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot(actor, 1, 1, true, permissions, null, identities,
                AuthzContract.ALGORITHM, kid, null), issuer.getPrivate());
        String snapshotHash = AuthzCanonicalHash.snapshotHash(snapshot);
        var context = AuthzSignature.sign(new AuthorizationContext(actor, 1, 0, snapshotHash, permissions, audience,
                binding.requestId(), null, null, digest, AuthzCanonicalHash.resolveRequestHash(TOKEN, binding), nonce,
                now, now + 60, now + 300, identities, AuthzContract.ALGORITHM, kid, null), issuer.getPrivate());
        var freshness = AuthzSignature.sign(new AuthzFreshness(actor, 1, 0, AuthorizationStatus.ACTIVE, snapshotHash,
                now, now + 30, nonce, AuthzContract.ALGORITHM, kid, null), issuer.getPrivate());
        return new Input(command, binding, AuthzCanonicalHash.credentialDigest(TOKEN),
                new AuthzResponse(snapshot, context, freshness));
    }

    private int count() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM marketing_handoff_evidence", Integer.class);
    }

    private record Input(MarketingHandoffIdentityCommand command, RequestBinding binding, String digest,
                         AuthzResponse ingress) { }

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
