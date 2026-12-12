package com.bkanent.auth.authorization;

import static org.junit.jupiter.api.Assertions.*;
import static com.bkanent.common.authz.MarketingHandoffOperations.*;

import com.bkanent.common.authz.*;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

class MarketingHandoffIdentityQueryTest {
    private JdbcTemplate jdbc;
    private AuthorizationRepository repository;
    private MarketingHandoffIdentityQuery query;
    private KeyPair issuer;
    private Instant now;

    @BeforeEach
    void setup() throws Exception {
        var fx = new AuthorizationRepositoryTest();
        fx.setup();
        jdbc = fx.jdbc;
        repository = new AuthorizationRepository(jdbc, new DataSourceTransactionManager(jdbc.getDataSource()), true);
        issuer = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        now = Instant.now();
        query = new MarketingHandoffIdentityQuery(repository, Clock.fixed(now, ZoneOffset.UTC));
        jdbc.update("INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id) VALUES "
                + "(100,'CO','公司','COMPANY',NULL),(200,'OTHER','其他公司','COMPANY',NULL),"
                + "(101,'STORE','门店','STORE',100),(102,'MKT','营销','DEPARTMENT',100),"
                + "(201,'FAR','外部门店','STORE',200)");
        jdbc.update("INSERT INTO auth_org_membership(user_id,org_id,is_primary) VALUES(1,101,1),(2,101,1),(3,102,1)");
        jdbc.update("INSERT INTO auth_user_business_identity(user_id,identity_type,identity_id) VALUES(1,'BROKER',101),(2,'BROKER',102)");
        for (String code : List.of(ASSIGN, VERIFY_DUTY)) {
            jdbc.update("INSERT INTO auth_permission(permission_code,domain,operation,active,version) VALUES (?,'marketing',?,1,5)",
                    code, code.substring("marketing.".length()));
            jdbc.update("INSERT INTO auth_role_permission VALUES(20,?)", code);
        }
        jdbc.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES(3,20,1)");
    }

    @Test
    void verifiedExactOperationsReturnOnlySameCompanyBrokerFacts() throws Exception {
        assertThrows(AuthzException.class, () -> query.forDuty(2));
        try (var ignored = signed(ASSIGN, 100, "marketing-content-service", issuer)) {
            var pair = query.forAssignment(1, 2);
            assertEquals(new MarketingHandoffIdentityQuery.Identity(1, 100, 101, true), pair.outgoing());
            assertEquals(new MarketingHandoffIdentityQuery.Identity(2, 100, 102, true), pair.receiver());
            assertThrows(AuthzException.class, () -> query.forAssignment(1, 3));
            assertThrows(AuthzException.class, () -> query.forDuty(2));
        }
        try (var ignored = signed(VERIFY_DUTY, 100, "marketing-content-service", issuer)) {
            assertEquals(102, query.forDuty(2).broker());
            assertThrows(AuthzException.class, () -> query.forDuty(3));
            assertThrows(AuthzException.class, () -> query.forAssignment(1, 2));
        }
        try (var ignored = signed(VERIFY_DUTY, 200, "marketing-content-service", issuer)) {
            assertThrows(AuthzException.class, () -> query.forDuty(2));
        }
        try (var ignored = signed(VERIFY_DUTY, 100, "listing-master-service", issuer)) {
            assertThrows(AuthzException.class, () -> query.forDuty(2));
        }
        var other = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        assertThrows(AuthzException.class, () -> signed(VERIFY_DUTY, 100, "marketing-content-service", other));
    }

    @Test
    void assignmentAndDutyIdentityDoNotGrantReceiverAcceptance() throws Exception {
        // 同店、有效、已绑经纪号的人仍不从管理员的身份查询获得任何交接专项操作。
        try (var ignored = signed(ASSIGN, 100, "marketing-content-service", issuer)) {
            assertEquals(new MarketingHandoffIdentityQuery.Identity(2, 100, 102, true),
                    query.forAssignment(1, 2).receiver());
        }
        try (var ignored = signed(VERIFY_DUTY, 100, "marketing-content-service", issuer)) {
            assertEquals(102, query.forDuty(2).broker());
        }
        var recipient = repository.snapshot(2, now).orElseThrow();
        assertEquals("ACTIVE", recipient.status());
        assertEquals(102L, recipient.businessIdentities().get("BROKER"));
        assertEquals(List.of(), recipient.permissions().stream().filter(code -> code.startsWith("marketing.handoff.")).toList());
        assertEquals(Set.of(ASSIGN, VERIFY_DUTY), Set.copyOf(repository.snapshot(3, now).orElseThrow().permissions()
                .stream().filter(code -> code.startsWith("marketing.handoff.")).toList()));
    }

    @Test
    void readRechecksRevocationAndRejectsCrossCompanyOrMissingBroker() throws Exception {
        try (var ignored = signed(VERIFY_DUTY, 100, "marketing-content-service", issuer)) {
            assertEquals(2, query.forDuty(2).user());
            repository.mutateUsers(List.of(2L), "TEST_MOVED", false,
                    tx -> tx.update("UPDATE auth_org_membership SET org_id=201 WHERE user_id=2"));
            assertThrows(AuthzException.class, () -> query.forDuty(2));
            repository.mutateUsers(List.of(2L), "TEST_MOVED_BACK_NO_BROKER", false, tx -> {
                tx.update("UPDATE auth_org_membership SET org_id=101 WHERE user_id=2");
                tx.update("DELETE FROM auth_user_business_identity WHERE user_id=2");
            });
            assertThrows(AuthzException.class, () -> query.forDuty(2));
            repository.mutateUsers(List.of(3L), "TEST_REVOKED", false,
                    tx -> tx.update("UPDATE auth_user_role SET active=0 WHERE user_id=3"));
            // 原签名尚未到期，仍不得查询；旧管理员兼容标记也不恢复专项权限。
            assertThrows(AuthzException.class, () -> query.forDuty(1));
        }
        try (var ignored = signed(VERIFY_DUTY, 100, "marketing-content-service", issuer)) {
            assertThrows(AuthzException.class, () -> query.forDuty(1));
        }
    }

    @Test
    void disabledOutgoingCanBeIdentifiedButCannotBeTheReceiver() throws Exception {
        repository.mutateUsers(List.of(1L), "TEST_DISABLED", true,
                tx -> tx.update("UPDATE user_account SET account_status='DISABLED' WHERE id=1"));
        try (var ignored = signed(ASSIGN, 100, "marketing-content-service", issuer)) {
            assertFalse(query.forAssignment(1, 2).outgoing().accountActive());
            assertThrows(AuthzException.class, () -> query.forAssignment(2, 1));
        }
    }

    @Test
    void marketingCallerAndOriginalCommandMustBothMatchAndNonceCannotReplay() throws Exception {
        var marketing = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var other = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var admission = admission(marketing, Set.of(AuthzRpcOperation.CHECK_MARKETING_HANDOFF_IDENTITY), now);
        var command = new MarketingHandoffIdentityCommand(MarketingHandoffIdentityCommand.Action.ASSIGN,
                1, 2, 0, "fixture-reference", now, now.plusSeconds(300));
        var original = ingress(command);
        var foreign = service(command, original, other, "marketing-content-service", 20);
        assertThrows(AuthzException.class, () -> admission.check(command, original.binding(), original.digest(), original.auth(), foreign));
        var wrongService = service(command, original, marketing, "listing-master-service", 20);
        assertThrows(AuthzException.class, () -> admission.check(command, original.binding(), original.digest(), original.auth(), wrongService));
        var allowed = service(command, original, marketing, "marketing-content-service", 20);
        var noAcl = admission(marketing, Set.of(), now);
        assertThrows(AuthzException.class, () -> noAcl.check(command, original.binding(), original.digest(), original.auth(), allowed));

        var changed = new MarketingHandoffIdentityCommand(command.action(), 1, 3, command.expectedVersion(),
                command.evidenceCode(), command.validFrom(), command.expiresAt());
        var changedProof = service(changed, original, marketing, "marketing-content-service", 20);
        // 即使由正确营销服务为改过的人重新签名，仍不能改变 Auth 已签的原命令。
        assertThrows(AuthzException.class, () -> admission.check(changed, original.binding(), original.digest(), original.auth(), changedProof));
        var wrongAction = new MarketingHandoffIdentityCommand(MarketingHandoffIdentityCommand.Action.VERIFY_DUTY,
                0, 2, 0, "fixture-reference", now, now.plusSeconds(300));
        var wrongProof = service(wrongAction, original, marketing, "marketing-content-service", 20);
        assertThrows(AuthzException.class, () -> admission.check(wrongAction, original.binding(), original.digest(), original.auth(), wrongProof));
        assertThrows(AuthzException.class, () -> admission.check(command, original.binding(), "0".repeat(64), original.auth(), allowed));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM auth_authorization_nonce", Integer.class));

        var result = admission.check(command, original.binding(), original.digest(), original.auth(), allowed);
        assertEquals(101, result.outgoing().broker());
        assertEquals(102, result.receiver().broker());
        assertEquals(AuthzErrorCode.REPLAY_DETECTED, assertThrows(AuthzException.class,
                () -> admission.check(command, original.binding(), original.digest(), original.auth(), allowed)).code());
    }

    @Test
    void proofCannotExtendOriginalDeadlineAndExpiredProofConsumesNothing() throws Exception {
        var marketing = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var command = new MarketingHandoffIdentityCommand(MarketingHandoffIdentityCommand.Action.VERIFY_DUTY,
                0, 2, 0, "fixture-reference", now, now.plusSeconds(300));
        var original = ingress(command);
        var acl = Set.of(AuthzRpcOperation.CHECK_MARKETING_HANDOFF_IDENTITY);
        var longProof = service(command, original, marketing, "marketing-content-service", 31);
        var admission = admission(marketing, acl, now);
        assertThrows(AuthzException.class, () -> admission.check(command, original.binding(), original.digest(), original.auth(), longProof));
        var shortProof = service(command, original, marketing, "marketing-content-service", 10);
        var late = admission(marketing, acl, now.plusSeconds(10));
        assertThrows(AuthzException.class, () -> late.check(command, original.binding(), original.digest(), original.auth(), shortProof));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM auth_authorization_nonce", Integer.class));
        var result = admission.check(command, original.binding(), original.digest(), original.auth(), shortProof);
        assertNull(result.outgoing());
        assertEquals(102, result.receiver().broker());
    }

    private MarketingHandoffIdentityAdmission admission(KeyPair marketing, Set<AuthzRpcOperation> acl, Instant time) {
        return new MarketingHandoffIdentityAdmission(repository, Map.of("test-handoff-signer", issuer.getPublic()),
                Map.of("test-marketing-service", marketing.getPublic()), acl, Clock.fixed(time, ZoneOffset.UTC));
    }

    private CallerProof service(MarketingHandoffIdentityCommand command, Original original, KeyPair marketing,
                                String caller, long duration) {
        long sec = now.getEpochSecond();
        return AuthzSignature.sign(new CallerProof(caller, "auth-service", AuthzRpcOperation.CHECK_MARKETING_HANDOFF_IDENTITY,
                UUID.randomUUID().toString(), command.callerRequestHash(original.auth()), nonce(),
                sec, sec + duration, AuthzContract.ALGORITHM, "test-marketing-service", null), marketing.getPrivate());
    }

    private Original ingress(MarketingHandoffIdentityCommand command) {
        var current = repository.snapshot(3, now).orElseThrow();
        long sec = now.getEpochSecond();
        var audience = "marketing-content-service";
        var operation = command.action().operation();
        String path = command.action().registrationPath();
        var company = Map.of("COMPANY", 100L);
        var policy = "f".repeat(64);
        String kid = "test-handoff-signer";
        var digest = AuthzCanonicalHash.credentialDigest("synthetic-handoff-ingress-token");
        var binding = new RequestBinding("gateway", audience, "POST", path, path, List.of(), UUID.randomUUID().toString(),
                null, null, AuthzCanonicalHash.bodyHash(command.ingressBody()), policy, nonce(), sec, sec + 60);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot("3", current.permissionRevision(), 5, true,
                List.of(operation), null, company, AuthzContract.ALGORITHM, kid, null), issuer.getPrivate());
        String hash = AuthzCanonicalHash.snapshotHash(snapshot);
        var context = AuthzSignature.sign(new AuthorizationContext("3", current.permissionRevision(), current.credentialEpoch(),
                hash, List.of(operation), audience, binding.requestId(), null, null, policy,
                AuthzCanonicalHash.resolveRequestHashFromDigest(digest, binding), binding.nonce(), sec, sec + 60, sec + 300,
                company, AuthzContract.ALGORITHM, kid, null), issuer.getPrivate());
        var freshness = AuthzSignature.sign(new AuthzFreshness("3", current.permissionRevision(), current.credentialEpoch(),
                AuthorizationStatus.ACTIVE, hash, sec, sec + 30, binding.nonce(), AuthzContract.ALGORITHM, kid, null), issuer.getPrivate());
        return new Original(binding, digest, new AuthzResponse(snapshot, context, freshness));
    }

    private static String nonce() {
        byte[] bytes = new byte[32];
        new java.security.SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    record Original(RequestBinding binding, String digest, AuthzResponse auth) { }

    AuthorizationRepository rehearsalRepository() { return repository; }

    KeyPair rehearsalIssuer() { return issuer; }

    Original rehearsalIngress(MarketingHandoffIdentityCommand command) {
        now = Instant.now();
        return ingress(command);
    }

    void prepareTradeReceiptFixture() {
        // 只在隔离目录夹具分配有名称的角色。接手人尚未赋操作，不能从同公司或在岗获得签收。
        jdbc.update("UPDATE auth_org_membership SET org_id=102 WHERE user_id=2");
        for (String code : List.of(AUTHORIZE_WORK_RECEIPT, ACCEPT_WORK_RECEIPT)) {
            jdbc.update("INSERT INTO auth_permission(permission_code,domain,operation,active,version) VALUES (?,'marketing',?,1,5)",
                    code, code.substring("marketing.".length()));
        }
        jdbc.update("INSERT INTO auth_role_permission VALUES(20,?)", AUTHORIZE_WORK_RECEIPT);
        jdbc.update("INSERT INTO auth_role(id,role_code,role_name,active,assignable,deleted) VALUES(61,'FIXTURE_HANDOFF','隔离签收',1,1,0)");
        jdbc.update("INSERT INTO auth_role_permission VALUES(61,?)", ACCEPT_WORK_RECEIPT);
    }

    void grantTradeReceiptFixture() {
        repository.mutateUsers(List.of(2L), "TEST_EXPLICIT_TRADE_RECEIPT", false,
                tx -> tx.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES(2,61,1)"));
    }

    Original rehearsalTradeProof(long user, String operation, byte[] body, String path) {
        if (user < 1 || user > 3 || body.length > 640
                || !(("/internal/marketing/handoff/work-receipt".equals(path)
                          && List.of(AUTHORIZE_WORK_RECEIPT, ACCEPT_WORK_RECEIPT).contains(operation))
                      || ("/internal-synthetic/handoff-cut".equals(path) && ASSIGN.equals(operation)))) {
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }
        var now = Instant.now();
        var current = repository.snapshot(user, now).orElseThrow();
        var identities = current.businessIdentities();
        var permissions = current.permissions().contains(operation) ? List.of(operation) : List.<String>of();
        String actor = Long.toString(user);
        String audience = "marketing-content-service";
        String key = "test-handoff-signer";
        String credential = AuthzCanonicalHash.credentialDigest("isolated-trade-handoff-session-" + user);
        String bodyHash = AuthzCanonicalHash.bodyHash(body);
        long sec = now.getEpochSecond();
        var binding = new RequestBinding("gateway", audience, "POST", path, path, List.of(), UUID.randomUUID().toString(),
                null, null, bodyHash, bodyHash, nonce(), sec, sec + 30);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot(actor, current.permissionRevision(), 5,
                true, permissions, null, identities, AuthzContract.ALGORITHM, key, null), issuer.getPrivate());
        var hash = AuthzCanonicalHash.snapshotHash(snapshot);
        var ctx = AuthzSignature.sign(new AuthorizationContext(actor, current.permissionRevision(), current.credentialEpoch(),
                hash, permissions, audience, binding.requestId(), null, null, bodyHash,
                AuthzCanonicalHash.resolveRequestHashFromDigest(credential, binding), binding.nonce(),
                sec, sec + 30, sec + 30, identities, AuthzContract.ALGORITHM, key, null), issuer.getPrivate());
        var fresh = AuthzSignature.sign(new AuthzFreshness(actor, current.permissionRevision(), current.credentialEpoch(),
                AuthorizationStatus.ACTIVE, hash, sec, sec + 25, binding.nonce(), AuthzContract.ALGORITHM, key, null), issuer.getPrivate());
        return new Original(binding, credential, new AuthzResponse(snapshot, ctx, fresh));
    }

    private AuthzRequestScope.Scope signed(String operation, long company, String audience, KeyPair keys) {
        String token = "synthetic-auth-handoff-token";
        String path = "/marketing/test-only-handoff";
        String kid = "test-handoff-signer";
        byte[] body = new byte[0];
        Instant signedAt = Instant.now();
        long sec = signedAt.getEpochSecond();
        var current = repository.snapshot(3, now).orElseThrow();
        var permissions = List.of(operation);
        var identities = Map.of("COMPANY", company);
        String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        String digest = AuthzCanonicalHash.bodyHash(body);
        var binding = new RequestBinding("gateway", audience, "POST", path, path, AuthzWireCodec.parseQuery(null),
                UUID.randomUUID().toString(), null, null, digest, digest, nonce, sec, sec + 60);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot("3", current.permissionRevision(), 5, true, permissions,
                null, identities, AuthzContract.ALGORITHM, kid, null), keys.getPrivate());
        String hash = AuthzCanonicalHash.snapshotHash(snapshot);
        var context = AuthzSignature.sign(new AuthorizationContext("3", current.permissionRevision(), current.credentialEpoch(),
                hash, permissions, audience, binding.requestId(), null, null, digest,
                AuthzCanonicalHash.resolveRequestHash(token, binding), nonce, sec, sec + 60, sec + 300,
                identities, AuthzContract.ALGORITHM, kid, null), keys.getPrivate());
        var freshness = AuthzSignature.sign(new AuthzFreshness("3", current.permissionRevision(), current.credentialEpoch(),
                AuthorizationStatus.ACTIVE, hash, sec, sec + 30, nonce, AuthzContract.ALGORITHM, kid, null), keys.getPrivate());
        return AuthzRequestScope.verifyAndOpen(new AuthzResponse(snapshot, context, freshness), binding, token,
                audience, "POST", path, null, body, Map.of(kid, issuer.getPublic()), signedAt);
    }
}
