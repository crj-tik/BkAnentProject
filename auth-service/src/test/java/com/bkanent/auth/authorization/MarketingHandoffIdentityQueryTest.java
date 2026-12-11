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
