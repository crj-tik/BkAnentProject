package com.bkanent.customer.rpc;

import com.bkanent.common.authz.*;
import com.bkanent.common.rag.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.customer.config.CustomerAuthorizationProperties;
import com.bkanent.customer.config.CustomerProfileVerifyProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ListingViewingAppointmentRpcTest {
    private static final String LISTING = "listing-master-service";
    private static final String KEY = "listing-fixture";
    private static final String AUTH = "authority-fixture";
    private static final byte[] SECRET = "fixture-listing-appointment-proof-not-a-live-key".getBytes(StandardCharsets.UTF_8);
    private static final String DIGEST = "a".repeat(64);
    private static final List<String> OPS = List.of(ListingViewingAppointmentRequest.OPERATION,
            ListingViewingAppointmentRequest.CUSTOMER_OPERATION, "customer.read");
    private ListingViewingAppointmentRpcServiceImpl rpc;
    private KeyPair keys;
    private org.springframework.jdbc.core.JdbcTemplate jdbc;

    @BeforeEach
    void setup() throws Exception {
        keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var caller = new CustomerProfileVerifyProperties.TrustedCaller();
        caller.setCallerService(LISTING);
        caller.setSecret(new String(SECRET, StandardCharsets.UTF_8));
        var trusted = new CustomerProfileVerifyProperties();
        trusted.setTrustedCallers(Map.of(KEY, caller));
        var authorization = new CustomerAuthorizationProperties();
        authorization.setAuthorityPublicKeys(Map.of(AUTH, ServiceIdentityCrypto.encodePublicKey(keys.getPublic())));
        var source = new org.springframework.jdbc.datasource.DriverManagerDataSource(
                "jdbc:h2:mem:" + java.util.UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new org.springframework.jdbc.core.JdbcTemplate(source);
        jdbc.execute("""
                CREATE TABLE customer_profile(id BIGINT PRIMARY KEY, profile_type VARCHAR(32), deleted INT,
                     owner_user_id BIGINT, broker_id BIGINT)
                """);
        jdbc.execute("""
                CREATE TABLE customer_listing_inquiry(id BIGINT PRIMARY KEY, customer_id BIGINT, listing_id BIGINT, deleted INT,
                     validation_state VARCHAR(32), checked_at TIMESTAMP, checked_listing_version VARCHAR(40),
                     owner_user_id BIGINT, broker_id BIGINT)
                """);
        jdbc.update("INSERT INTO customer_profile VALUES (9,'CUSTOMER',0,21,41)");
        jdbc.update("INSERT INTO customer_listing_inquiry VALUES (18,9,77,0,'CONFIRMED',CURRENT_TIMESTAMP,'v4',21,41)");
        rpc = new ListingViewingAppointmentRpcServiceImpl(new CustomerRpcIdentity(trusted, authorization), jdbc);
    }

    @Test
    void onlyCurrentlyOwnedFormalBuyerAndExactVerifiedInquiryReturnAReceipt() {
        var signed = evidence(OPS, LISTING);
        var req = request(signed, 77, 18);
        var envelope = envelope(req, SECRET);
        var result = rpc.confirmSource(req, envelope, signed);
        assertEquals(9, result.buyerId());
        assertEquals(RagCanonicalHash.requestHash(req), result.requestHash());
        assertEquals(envelope.expiresAtEpochSecond(), result.expiresAtEpochSecond());
        denied(signed, request(signed, 78, 18));
        denied(signed, request(signed, 77, 19));

        jdbc.update("UPDATE customer_listing_inquiry SET owner_user_id=22 WHERE id=18");
        denied(signed, req);
        jdbc.update("UPDATE customer_listing_inquiry SET owner_user_id=NULL,broker_id=41 WHERE id=18");
        jdbc.update("UPDATE customer_profile SET owner_user_id=22 WHERE id=9");
        denied(signed, req);
        jdbc.update("UPDATE customer_profile SET owner_user_id=NULL,broker_id=41 WHERE id=9");
        assertEquals(9, rpc.confirmSource(req, envelope, signed).buyerId());
        jdbc.update("UPDATE customer_profile SET profile_type='OWNER' WHERE id=9");
        denied(signed, req);
        jdbc.update("UPDATE customer_profile SET profile_type='CUSTOMER' WHERE id=9");
        jdbc.update("UPDATE customer_listing_inquiry SET checked_listing_version='' WHERE id=18");
        denied(signed, req);
    }

    @Test
    void changedResourceOrMissingExactPermissionsRejectEvenWithServiceCredentials() {
        var signed = evidence(OPS, LISTING);
        var req = request(signed, 77, 18);
        assertThrows(RagException.class, () -> rpc.confirmSource(request(signed, 78, 18), envelope(req, SECRET), signed));
        assertThrows(RagException.class, () -> rpc.confirmSource(req, envelope(req, new byte[32]), signed));
        for (var ops : List.of(List.of(OPS.get(0), OPS.get(2)), List.of(OPS.get(1), "customer.read.all"))) {
            var partial = evidence(ops, LISTING);
            denied(partial, request(partial, 77, 18));
        }
    }

    private void denied(AuthzResponse signed, ListingViewingAppointmentRequest req) {
        assertEquals(RagErrorCode.FORBIDDEN, assertThrows(RagException.class,
                () -> rpc.confirmSource(req, envelope(req, SECRET), signed)).code());
    }

    private AuthzResponse evidence(List<String> grants, String audience) {
        long now = Instant.now().getEpochSecond();
        var identities = Map.of("BROKER", 41L);
        String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot("21", 1, 1, true, grants, now + 30, identities,
                AuthzContract.ALGORITHM, AUTH, null), keys.getPrivate());
        String digest = AuthzCanonicalHash.snapshotHash(snapshot);
        var auth = AuthzSignature.sign(new AuthorizationContext("21", 1, 0, digest, AuthzOperationPolicy.contextOperations(grants),
                audience, "http-signing-test", null, null, DIGEST, DIGEST, nonce, now, now + 30, now + 80, identities,
                AuthzContract.ALGORITHM, AUTH, null), keys.getPrivate());
        var freshness = AuthzSignature.sign(new AuthzFreshness("21", 1, 0, AuthorizationStatus.ACTIVE, digest, now, now + 30,
                nonce, AuthzContract.ALGORITHM, AUTH, null), keys.getPrivate());
        return new AuthzResponse(snapshot, auth, freshness);
    }

    private static ListingViewingAppointmentRequest request(AuthzResponse auth, long listing, long inquiry) {
        return new ListingViewingAppointmentRequest(1, "rpc-appointment-test", "command-1", listing, 4, inquiry,
                1840000000000L, AuthzCanonicalHash.signedResponseHash(auth));
    }

    private static RagAuthEnvelope envelope(ListingViewingAppointmentRequest req, byte[] key) {
        long now = Instant.now().getEpochSecond();
        return RagRequestSigner.sign(new RagAuthEnvelope(1, KEY, "customer-service", LISTING, RagOperation.READ, req.requestId(),
                RagCanonicalHash.requestHash(req), RagActorMode.USER, "21", now, now + 15, null, null), key);
    }
}
