package com.bkanent.auth.authorization;

import static org.junit.jupiter.api.Assertions.*;
import static com.bkanent.common.authz.AuthzRpcOperation.CHECK_LISTING_REGISTRATION_STORE;
import static com.bkanent.common.authz.ListingRegistrationStoreReceipt.CALLER;
import static com.bkanent.common.authz.ListingRegistrationStoreReceipt.OPERATION;

import com.bkanent.common.authz.*;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.sql.Timestamp;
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

class ListingRegistrationStoreAdmissionTest {
    private JdbcTemplate jdbc;
    private AuthorizationRepository repository;
    private ListingRegistrationStoreAdmission admission;
    private KeyPair listing;
    private KeyPair auth;
    private KeyPair receiptKey;
    private final Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);

    @BeforeEach
    void setup() throws Exception {
        var fx = new AuthorizationRepositoryTest();
        fx.setup();
        jdbc = fx.jdbc;
        repository = new AuthorizationRepository(jdbc, new DataSourceTransactionManager(jdbc.getDataSource()), true);
        jdbc.update("INSERT INTO auth_permission(permission_code,domain,operation,active,version) VALUES ('listing.create','listing','create',1,1)");
        jdbc.update("INSERT INTO auth_role(id,role_code,role_name) VALUES (990,'FIXTURE_LISTING','房源登记测试')");
        jdbc.update("INSERT INTO auth_role_permission VALUES (990,'listing.create')");
        jdbc.update("INSERT INTO auth_user_role(user_id,role_id) VALUES (2,990)");
        var generator = KeyPairGenerator.getInstance("Ed25519");
        listing = generator.generateKeyPair();
        auth = generator.generateKeyPair();
        receiptKey = generator.generateKeyPair();
        admission = admission(Set.of(CHECK_LISTING_REGISTRATION_STORE));
        jdbc.update("""
                INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id,store_business_id) VALUES
                (100,'CO','本公司','COMPANY',NULL,NULL),(200,'OC','外公司','COMPANY',NULL,NULL),
                (102,'MKT','主部门','DEPARTMENT',100,NULL),
                (101,'STORE','首店','STORE',100,301),(103,'STORE_B','次店','STORE',100,303),
                (201,'OUT','外店','STORE',200,401)
                """);
        jdbc.update("INSERT INTO auth_org_membership(user_id,org_id,is_primary) VALUES (2,102,1),(2,101,0)");
        jdbc.update("INSERT INTO auth_user_business_identity(user_id,identity_type,identity_id) VALUES(2,'BROKER',902)");

    }

    @Test
    void uniquelyVerifiedStoreIsNotThePrimaryDepartmentAndOnlyBindsOriginalSignedCreate() throws Exception {
        var original = ingress("/listings", "fixture-original");
        var proof = service(original);
        var receipt = issue(original, proof);
        assertEquals(101, receipt.storeOrg());
        assertEquals(301, receipt.storeBusiness());
        assertEquals(100, receipt.company());
        assertEquals(902, receipt.broker());
        assertEquals(2, receipt.actor());
        assertEquals(now.plusSeconds(5).getEpochSecond(), receipt.expiresAt());
        receipt.verify(original.auth(), proof, Map.of("receipt", receiptKey.getPublic()), now);
        assertDenied(() -> receipt.verify(original.auth(), service(original), Map.of("receipt", receiptKey.getPublic()), now));
        assertDenied(() -> receipt.verify(original.auth(), proof, Map.of("receipt", auth.getPublic()), now));
        var other = ingress("/listings", "fixture-changed");
        assertDenied(() -> receipt.verify(other.auth(), service(other), Map.of("receipt", receiptKey.getPublic()), now));
        assertDenied(() -> admission.checkAndIssue(other.binding(), original.digest(), original.auth(),
                service(original), "receipt", receiptKey.getPrivate()));
        assertDenied(() -> issue(ingress("/listings/17", "fixture-other-route")));
        assertDenied(() -> issue(ingress("/listings", "fixture-no-signed-operation")));
        assertEquals(AuthzErrorCode.EXPIRED, assertThrows(AuthzException.class,
                () -> receipt.verify(original.auth(), proof, Map.of("receipt", receiptKey.getPublic()), now.plusSeconds(5))).code());
        assertEquals(AuthzErrorCode.REPLAY_DETECTED, assertThrows(AuthzException.class, () -> issue(original, proof)).code());
        assertDenied(() -> admission(Set.of()).checkAndIssue(original.binding(), original.digest(), original.auth(),
                service(original), "receipt", receiptKey.getPrivate()));
    }

    @Test
    void noCurrentStoreOrMultipleStoresNeverBindEvenWithLegacyOrPrimaryIdentity() {
        jdbc.update("INSERT INTO auth_user_store_identity(user_id,store_id) VALUES (2,301)");
        jdbc.update("INSERT INTO auth_org_membership(user_id,org_id,is_primary) VALUES (2,103,0)");
        assertDenied(() -> issue(ingress("/listings", "fixture-multiple")));
        jdbc.update("UPDATE auth_org_membership SET org_id=201 WHERE user_id=2 AND org_id=103");
        assertDenied(() -> issue(ingress("/listings", "fixture-cross-company-extra")));
        jdbc.update("DELETE FROM auth_org_membership WHERE user_id=2 AND org_id IN (101,201)");
        assertDenied(() -> issue(ingress("/listings", "fixture-legacy-only")));
        jdbc.update("INSERT INTO auth_org_membership(user_id,org_id,is_primary) VALUES (2,201,0)");
        assertDenied(() -> issue(ingress("/listings", "fixture-cross-company-only")));
    }

    @Test
    void boundaryAndRevocationShortenOrPreventReceipt() {
        jdbc.update("INSERT INTO auth_org_membership(user_id,org_id,is_primary,valid_from) VALUES(2,103,0,?)",
                Timestamp.from(now.plusSeconds(2)));
        var original = ingress("/listings", "fixture-short");
        assertEquals(now.plusSeconds(2).getEpochSecond(), issue(original).expiresAt());
        var stale = ingress("/listings", "fixture-revoked");
        repository.mutateUsers(List.of(2L), "FIXTURE_REMOVED", false,
                tx -> tx.update("DELETE FROM auth_user_business_identity WHERE user_id=2 AND identity_type='BROKER'"));
        assertDenied(() -> issue(stale));
        assertDenied(() -> issue(ingress("/listings", "fixture-no-current-broker")));
    }

    private ListingRegistrationStoreAdmission admission(Set<AuthzRpcOperation> acl) {
        return new ListingRegistrationStoreAdmission(repository, Map.of("auth", auth.getPublic()),
                Map.of("listing", listing.getPublic()), acl, Clock.fixed(now, ZoneOffset.UTC));
    }

    private void assertDenied(org.junit.jupiter.api.function.Executable action) {
        assertEquals(AuthzErrorCode.PERMISSION_DENIED, assertThrows(AuthzException.class, action).code());
    }

    private ListingRegistrationStoreReceipt issue(Original original) { return issue(original, service(original)); }

    private ListingRegistrationStoreReceipt issue(Original original, CallerProof proof) {
        return admission.checkAndIssue(original.binding(), original.digest(), original.auth(), proof, "receipt", receiptKey.getPrivate());
    }

    private CallerProof service(Original original) {
        long second = now.getEpochSecond();
        return AuthzSignature.sign(new CallerProof(CALLER, "auth-service", CHECK_LISTING_REGISTRATION_STORE,
                UUID.randomUUID().toString(), ListingRegistrationStoreReceipt.callerHash(original.auth()), nonce(),
                second, second + 20, AuthzContract.ALGORITHM, "listing", null), listing.getPrivate());
    }

    private Original ingress(String path, String material) {
        var current = repository.snapshot(2, now).orElseThrow();
        var identities = current.businessIdentities();
        var allowed = "fixture-no-signed-operation".equals(material) ? List.<String>of() : List.of(OPERATION);
        long second = now.getEpochSecond();
        String digest = AuthzCanonicalHash.credentialDigest("fixture-registration-token");
        String body = AuthzCanonicalHash.bodyHash(material.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        var binding = new RequestBinding("gateway", CALLER, "POST", path, path, List.of(), UUID.randomUUID().toString(),
                null, null, body, body, nonce(), second, second + 30);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot("2", current.permissionRevision(), 5,
                true, current.permissions(), null, identities, AuthzContract.ALGORITHM, "auth", null), auth.getPrivate());
        var hash = AuthzCanonicalHash.snapshotHash(snapshot);
        var context = AuthzSignature.sign(new AuthorizationContext("2", current.permissionRevision(), current.credentialEpoch(),
                hash, allowed, CALLER, binding.requestId(), null, null, body,
                AuthzCanonicalHash.resolveRequestHashFromDigest(digest, binding), binding.nonce(), second, second + 30,
                second + 30, identities, AuthzContract.ALGORITHM, "auth", null), auth.getPrivate());
        var fresh = AuthzSignature.sign(new AuthzFreshness("2", current.permissionRevision(), current.credentialEpoch(),
                AuthorizationStatus.ACTIVE, hash, second, second + 25, binding.nonce(), AuthzContract.ALGORITHM, "auth", null),
                auth.getPrivate());
        return new Original(binding, digest, new AuthzResponse(snapshot, context, fresh));
    }

    private static String nonce() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private record Original(RequestBinding binding, String digest, AuthzResponse auth) { }
}
