package com.bkanent.customer.service;

import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzIngressFilter;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRestExceptionHandler;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.customer.controller.CustomerIdentityAttestationController;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.bkanent.customer.service.CustomerIdentityAttestationService.ATTEST;
import static com.bkanent.customer.service.CustomerIdentityAttestationService.READ;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static com.bkanent.customer.service.CustomerIdentityAttestationService.SIGNING_CHECK;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class CustomerIdentityAttestationTest {
    private static final String P9 = "/customers/9/identity-attestation";
    private static final String P10 = "/customers/10/identity-attestation";
    // Nonexistent region 999999, used purely as a syntactically valid synthetic fixture.
    private static final String SYNTHETIC_DOC = synthetic(101);
    private final ObjectMapper json = new ObjectMapper();
    private EmbeddedDatabase database;
    private JdbcTemplate jdbc;
    private MockMvc mvc;
    private String key;
    private KeyPair keys;

    @BeforeEach
    void setUp() throws Exception {
        database = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build();
        jdbc = new JdbcTemplate(database);
        jdbc.execute("SET MODE MySQL");
        jdbc.execute("""
                CREATE TABLE customer_profile(id BIGINT PRIMARY KEY,profile_type VARCHAR(32),name VARCHAR(64),
                  owner_user_id BIGINT,broker_id BIGINT,deleted INT,updated_at TIMESTAMP,identity_revision BIGINT NOT NULL DEFAULT 0)
                """);
        jdbc.update("""
                INSERT INTO customer_profile(id,profile_type,name,owner_user_id,broker_id,deleted,updated_at) VALUES
                  (9,'CUSTOMER','Synthetic Person',21,41,0,CURRENT_TIMESTAMP),
                  (10,'OWNER','Synthetic Person',21,41,0,CURRENT_TIMESTAMP),
                  (11,'CUSTOMER','Synthetic Person',22,42,0,CURRENT_TIMESTAMP)
                """);
        Path migration = Path.of("sql/migrations/20261209_customer_identity_attestation.sql");
        if (!Files.isRegularFile(migration)) migration = Path.of("..").resolve(migration);
        new ResourceDatabasePopulator(new FileSystemResource(migration)).execute(database);
        // Trigger behavior is exercised by the real isolated MySQL job; H2 tests the consuming version contract.
        jdbc.execute("""
                CREATE TABLE customer_identity_attestation_history(attestation_id CHAR(36) PRIMARY KEY,profile_id BIGINT,
                    profile_fingerprint BINARY(32),verified_by_user_id BIGINT,verified_at_ms BIGINT,superseded_at_ms BIGINT)
                """);
        keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        key = fixtureKey();
        mvc = mvc(key);
    }

    @AfterEach
    void tearDown() { if (database != null) database.shutdown(); }

    @Test
    void checkRequiresScopedHumanAcknowledgementAndReturnsNoDocumentData() throws Exception {
        mvc.perform(req("GET", P9, "", 21, READ)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("NOT_CHECKED"));
        mvc.perform(req("POST", P9, form(SYNTHETIC_DOC, false), 21, ATTEST)).andExpect(status().isBadRequest());
        mvc.perform(req("POST", P9, form(SYNTHETIC_DOC, true).replace("Synthetic Person", "Other Person"), 21, ATTEST))
                .andExpect(status().isBadRequest());
        mvc.perform(req("POST", P9, form(SYNTHETIC_DOC, true), 21, READ)).andExpect(status().isForbidden());
        mvc.perform(req("POST", P9, form(SYNTHETIC_DOC, true), 22, ATTEST)).andExpect(status().isForbidden());
        String first = mvc.perform(req("POST", P9, form(SYNTHETIC_DOC, true), 21, ATTEST))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.status").value("DOCUMENT_CHECK_RECORDED"))
                .andExpect(jsonPath("$.data.profileRole").value("CUSTOMER"))
                .andExpect(jsonPath("$.data.checkedByUserId").value(21)).andReturn().getResponse().getContentAsString();
        assertThat(first).doesNotContain(SYNTHETIC_DOC, "Synthetic Person", "documentLookup", "profileFingerprint");
        String proof = json.readTree(first).at("/data/attestationId").asText();
        assertThat(proof).matches("[a-f0-9-]{36}");
        mvc.perform(req("POST", P9, form(SYNTHETIC_DOC.toLowerCase(java.util.Locale.ROOT), true), 21, ATTEST))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.attestationId").value(proof));
        mvc.perform(req("GET", P9, "", 21, READ)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.attestationId").value(proof));
        mvc.perform(req("GET", P9, "", 22, READ)).andExpect(status().isForbidden());
        mvc.perform(req("POST", P10, form(SYNTHETIC_DOC, true), 21, ATTEST)).andExpect(status().isConflict());
        mvc.perform(req("POST", P9, form(synthetic(102), true), 21, ATTEST)).andExpect(status().isConflict());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_identity_attestation", Integer.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT document_lookup_key FROM customer_identity_attestation", byte[].class)).hasSize(32);
        jdbc.update("UPDATE customer_profile SET profile_type='OWNER',identity_revision=identity_revision+1 WHERE id=9");
        mvc.perform(req("GET", P9, "", 21, READ)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("PROFILE_CHANGED"))
                .andExpect(jsonPath("$.data.attestationId").doesNotExist());
        var renewed = mvc.perform(req("POST", P9, form(SYNTHETIC_DOC, true), 21, ATTEST))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(json.readTree(renewed).at("/data/attestationId").asText()).isNotEqualTo(proof);
        assertThat(jdbc.queryForObject("SELECT attestation_id FROM customer_identity_attestation_history", String.class)).isEqualTo(proof);
    }

    @Test
    void absentOrChangedKeyFailsClosedRatherThanCreatingADuplicateIdentity() throws Exception {
        var missing = mvc("");
        missing.perform(req("POST", P9, form(SYNTHETIC_DOC, true), 21, ATTEST)).andExpect(status().isServiceUnavailable());
        mvc.perform(req("POST", P9, form(SYNTHETIC_DOC, true), 21, ATTEST)).andExpect(status().isOk());
        var changed = mvc(fixtureKey());
        changed.perform(req("POST", P10, form(SYNTHETIC_DOC, true), 21, ATTEST)).andExpect(status().isServiceUnavailable());
        changed.perform(req("GET", P9, "", 21, READ)).andExpect(status().isServiceUnavailable());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_identity_attestation", Integer.class)).isOne();
    }

    @Test
    void simultaneousAttestationsOnDifferentProfilesCannotClaimTheSameDocument() throws Exception {
        var rendezvous = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var a = pool.submit(() -> {
                rendezvous.await(5, TimeUnit.SECONDS);
                return mvc.perform(req("POST", P9, form(SYNTHETIC_DOC, true), 21, ATTEST)).andReturn().getResponse().getStatus();
            });
            var b = pool.submit(() -> {
                rendezvous.await(5, TimeUnit.SECONDS);
                return mvc.perform(req("POST", P10, form(SYNTHETIC_DOC, true), 21, ATTEST)).andReturn().getResponse().getStatus();
            });
            assertThat(java.util.List.of(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 409);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_identity_attestation", Integer.class)).isOne();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void simultaneousSameSourceAttestationReturnsTheOneOriginalProof() throws Exception {
        var rendezvous = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first=pool.submit(() -> {
                rendezvous.await(5,TimeUnit.SECONDS);
                return mvc.perform(req("POST",P9,form(SYNTHETIC_DOC,true),21,ATTEST))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            });
            var second=pool.submit(() -> {
                rendezvous.await(5,TimeUnit.SECONDS);
                return mvc.perform(req("POST",P9,form(SYNTHETIC_DOC,true),21,ATTEST))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            });
            assertThat(json.readTree(first.get(10,TimeUnit.SECONDS)).get("data"))
                    .isEqualTo(json.readTree(second.get(10,TimeUnit.SECONDS)).get("data"));
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_identity_attestation",Integer.class)).isOne();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_identity_attestation_history",Integer.class)).isZero();
        } finally { pool.shutdownNow(); }
    }

    @Test
    void signingPairChecksDistinctRolesOwnershipAndCurrentRevisionNotOnlyAnExistingReceipt() throws Exception {
        var customer = service(key);
        mvc.perform(req("POST", P9, form(SYNTHETIC_DOC, true), 21, ATTEST)).andExpect(status().isOk());
        try (var current = CustomerAuthzScopeFixture.openAs(21, false, java.util.List.of(SIGNING_CHECK),
                Map.of("BROKER", 41L), null, null)) {
            assertThatThrownBy(() -> customer.requireSigningPair(9, 10)).isInstanceOf(AuthzException.class);
        }
        mvc.perform(req("POST", P10, form(synthetic(102), true), 21, ATTEST)).andExpect(status().isOk());
        CustomerIdentityAttestationService.SigningPair first;
        try (var current = CustomerAuthzScopeFixture.openAs(21, false, java.util.List.of(SIGNING_CHECK),
                Map.of("BROKER", 41L), null, null)) {
            first = customer.requireSigningPair(9, 10);
            assertThat(first.buyer().profileId()).isEqualTo(9);
            assertThat(first.seller().profileId()).isEqualTo(10);
            assertThat(first.buyer().identityRevision()).isZero();
            assertThatThrownBy(() -> customer.requireSigningPair(10, 9)).isInstanceOf(AuthzException.class);
            assertThatThrownBy(() -> customer.requireSigningPair(9, 9)).isInstanceOf(AuthzException.class);
        }
        try (var other = CustomerAuthzScopeFixture.openAs(22, true, java.util.List.of(SIGNING_CHECK),
                Map.of("BROKER", 41L), null, null)) {
            assertThatThrownBy(() -> customer.requireSigningPair(9, 10)).isInstanceOf(AuthzException.class);
        }
        try (var readOnly = CustomerAuthzScopeFixture.openAs(21, false, java.util.List.of(READ),
                Map.of("BROKER", 41L), null, null)) {
            assertThatThrownBy(() -> customer.requireSigningPair(9, 10)).isInstanceOf(AuthzException.class);
        }
        // Restore identical type and timestamp; only the durable revision prevents old evidence from reviving.
        jdbc.update("UPDATE customer_profile SET profile_type='OWNER',identity_revision=1 WHERE id=9");
        jdbc.update("UPDATE customer_profile SET profile_type='CUSTOMER',identity_revision=2 WHERE id=9");
        try (var current = CustomerAuthzScopeFixture.openAs(21, false, java.util.List.of(SIGNING_CHECK),
                Map.of("BROKER", 41L), null, null)) {
            assertThatThrownBy(() -> customer.requireSigningPair(9, 10)).isInstanceOf(AuthzException.class);
        }
        mvc.perform(req("POST", P9, form(SYNTHETIC_DOC, true), 21, ATTEST)).andExpect(status().isOk());
        try (var current = CustomerAuthzScopeFixture.openAs(21, false, java.util.List.of(SIGNING_CHECK),
                Map.of("BROKER", 41L), null, null)) {
            var later = customer.requireSigningPair(9, 10);
            assertThat(later.buyer().identityRevision()).isEqualTo(2);
            assertThat(later.buyer().attestationId()).isNotEqualTo(first.buyer().attestationId());
            assertThat(later.seller()).isEqualTo(first.seller());
        }
    }

    @Test
    void collaborationBuyerRequiresFormalCurrentIdentityAndCanonicalOwner() throws Exception {
        var customer = service(key);
        assertThatThrownBy(() -> customer.requireOwnBuyerForVerifiedCollaboration(9, 21, 41L))
                .isInstanceOf(AuthzException.class);
        mvc.perform(req("POST", P9, form(SYNTHETIC_DOC, true), 21, ATTEST)).andExpect(status().isOk());
        mvc.perform(req("POST", P10, form(synthetic(102), true), 21, ATTEST)).andExpect(status().isOk());
        var buyer = customer.requireOwnBuyerForVerifiedCollaboration(9, 21, 41L);
        assertThat(buyer.profileId()).isEqualTo(9);
        assertThatThrownBy(() -> customer.requireOwnBuyerForVerifiedCollaboration(9, 22, 41L)).isInstanceOf(AuthzException.class);
        assertThatThrownBy(() -> customer.requireOwnBuyerForVerifiedCollaboration(9, 21, null)).isInstanceOf(AuthzException.class);
        assertThatThrownBy(() -> customer.requireOwnBuyerForVerifiedCollaboration(10, 21, 41L)).isInstanceOf(AuthzException.class);
        jdbc.update("UPDATE customer_profile SET identity_revision=identity_revision+1 WHERE id=9");
        assertThatThrownBy(() -> customer.requireOwnBuyerForVerifiedCollaboration(9, 21, 41L)).isInstanceOf(AuthzException.class);
        mvc.perform(req("POST", P9, form(SYNTHETIC_DOC, true), 21, ATTEST)).andExpect(status().isOk());
        assertThat(customer.requireOwnBuyerForVerifiedCollaboration(9, 21, 41L).identityRevision()).isEqualTo(1);
        jdbc.update("UPDATE customer_profile SET owner_user_id=NULL WHERE id=9");
        assertThatThrownBy(() -> customer.requireOwnBuyerForVerifiedCollaboration(9, 21, 41L)).isInstanceOf(AuthzException.class);
    }

    @Test
    void sellerCollaborationRequiresCurrentOwnOwnerNotBuyerOrFormerHandler() throws Exception {
        var customer = service(key);
        assertThatThrownBy(() -> customer.requireOwnSellerForVerifiedCollaboration(10, 21, 41L)).isInstanceOf(AuthzException.class);
        mvc.perform(req("POST", P9, form(SYNTHETIC_DOC, true), 21, ATTEST)).andExpect(status().isOk());
        mvc.perform(req("POST", P10, form(synthetic(102), true), 21, ATTEST)).andExpect(status().isOk());
        assertThat(customer.requireOwnSellerForVerifiedCollaboration(10, 21, 41L).profileId()).isEqualTo(10);
        assertThatThrownBy(() -> customer.requireOwnSellerForVerifiedCollaboration(9, 21, 41L)).isInstanceOf(AuthzException.class);
        assertThatThrownBy(() -> customer.requireOwnSellerForVerifiedCollaboration(10, 22, 41L)).isInstanceOf(AuthzException.class);
        jdbc.update("UPDATE customer_profile SET owner_user_id=22,identity_revision=identity_revision+1 WHERE id=10");
        assertThatThrownBy(() -> customer.requireOwnSellerForVerifiedCollaboration(10, 21, 41L)).isInstanceOf(AuthzException.class);
        assertThatThrownBy(() -> customer.requireOwnSellerForVerifiedCollaboration(10, 22, 42L)).isInstanceOf(AuthzException.class);
    }

    @Test
    void registrationRechecksBothFrozenProofsAndBuyerTransferDoesNotReuseHistory() throws Exception {
        var customer = service(key);
        String buyerPath = "/customers/11/identity-attestation";
        mvc.perform(req("POST", buyerPath, form(SYNTHETIC_DOC, true), 22, ATTEST)).andExpect(status().isOk());
        mvc.perform(req("POST", P10, form(synthetic(102), true), 21, ATTEST)).andExpect(status().isOk());
        var seller = customer.requireOwnSellerForVerifiedCollaboration(10, 21, 41L);
        var buyer = customer.requireOwnBuyerForVerifiedCollaboration(11, 22, 42L);
        var request = new com.bkanent.common.authz.SigningRegistrationQualification.Request(77, 5,
                "11111111-1111-4111-8111-111111111111", 1, 22, partyFor(seller), partyFor(buyer));
        customer.requireCurrentRegistrationQualification(request, 21, 41L, 42);
        jdbc.update("UPDATE customer_profile SET identity_revision=identity_revision+1 WHERE id=11");
        assertThatThrownBy(() -> customer.requireCurrentRegistrationQualification(request, 21, 41L, 42))
                .isInstanceOf(AuthzException.class);
        mvc.perform(req("POST", buyerPath, form(SYNTHETIC_DOC, true), 22, ATTEST)).andExpect(status().isOk());
        assertThatThrownBy(() -> customer.requireCurrentRegistrationQualification(request, 21, 41L, 42))
                .isInstanceOf(AuthzException.class);
        var renewed = new com.bkanent.common.authz.SigningRegistrationQualification.Request(77, 5,
                request.collaborationId(), 1, 22, partyFor(seller), partyFor(customer.requireOwnBuyerForVerifiedCollaboration(11, 22, 42L)));
        customer.requireCurrentRegistrationQualification(renewed, 21, 41L, 42);
        jdbc.update("UPDATE customer_profile SET owner_user_id=21 WHERE id=11");
        assertThatThrownBy(() -> customer.requireCurrentRegistrationQualification(renewed, 21, 41L, 42))
                .isInstanceOf(AuthzException.class);
    }

    private static com.bkanent.common.authz.SigningRegistrationQualification.PartyFact partyFor(
            CustomerIdentityAttestationService.SigningParty party) {
        return new com.bkanent.common.authz.SigningRegistrationQualification.PartyFact(
                party.profileId(), party.attestationId(), party.identityRevision());
    }

    @Test
    void twoSeparatelyVerifiedProfilesCannotSupplyASecondHandlerThroughTheExistingSigningProof() throws Exception {
        jdbc.update("UPDATE customer_profile SET owner_user_id=22, broker_id=42 WHERE id=10");
        mvc.perform(req("POST", P9, form(SYNTHETIC_DOC, true), 21, ATTEST)).andExpect(status().isOk());
        mvc.perform(CustomerSignedHttpFixture.signed(keys, "POST", P10, form(synthetic(102), true),
                22, 42, ATTEST)).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_identity_attestation", Integer.class))
                .isEqualTo(2);
        var customer = service(key);
        // STORE is only the current caller's authorization context; it is not a second party's attribution.
        try (var sameStore = CustomerAuthzScopeFixture.openAs(21, true, java.util.List.of(SIGNING_CHECK),
                Map.of("BROKER", 41L, "STORE", 8L), null, null)) {
            assertThatThrownBy(() -> customer.requireSigningPair(9, 10))
                    .isInstanceOfSatisfying(AuthzException.class, denied ->
                            assertThat(denied.code()).isEqualTo(com.bkanent.common.authz.AuthzErrorCode.PERMISSION_DENIED));
        }
        assertThatThrownBy(() -> customer.requirePairForVerifiedListing(9, 10, 21, 41L))
                .isInstanceOf(AuthzException.class);
        assertThatThrownBy(() -> customer.requirePairForVerifiedListing(9, 10, 22, 42L))
                .isInstanceOf(AuthzException.class);
    }

    private CustomerIdentityAttestationService service(String key) {
        var proxy = new ProxyFactory(new CustomerIdentityAttestationService(jdbc, key));
        proxy.addAdvice(new TransactionInterceptor(new JdbcTransactionManager(database), new AnnotationTransactionAttributeSource()));
        return (CustomerIdentityAttestationService) proxy.getProxy();
    }

    private MockMvc mvc(String key) {
        var filter = new AuthzIngressFilter("/customers", "customer-service", AuthzContract.MAX_BODY_BYTES,
                Map.of("f", ServiceIdentityCrypto.encodePublicKey(keys.getPublic())));
        return MockMvcBuilders.standaloneSetup(new CustomerIdentityAttestationController(service(key)))
                .setControllerAdvice(new AuthzRestExceptionHandler()).addFilters(filter).build();
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder req(
            String method, String path, String body, long actor, String op) {
        return CustomerSignedHttpFixture.signed(keys, method, path, body, actor, 41, op);
    }

    private static String fixtureKey() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return Base64.getEncoder().encodeToString(key);
    }

    private static String form(String document, boolean checked) {
        return "{\"documentName\":\"Synthetic Person\",\"documentNumber\":\"" + document
                + "\",\"originalChecked\":" + checked + "}";
    }

    private static String synthetic(int suffix) {
        String base = "99999919900101" + suffix;
        int[] weights = {7, 9, 10, 5, 8, 4, 2, 1, 6, 3, 7, 9, 10, 5, 8, 4, 2};
        int sum = 0;
        for (int i = 0; i < weights.length; i++) sum += weights[i] * Character.digit(base.charAt(i), 10);
        return base + "10X98765432".charAt(sum % 11);
    }
}
