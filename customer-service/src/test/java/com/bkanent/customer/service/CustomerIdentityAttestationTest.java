package com.bkanent.customer.service;

import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzIngressFilter;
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
    private KeyPair keys;

    @BeforeEach
    void setUp() throws Exception {
        database = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build();
        jdbc = new JdbcTemplate(database);
        jdbc.execute("SET MODE MySQL");
        jdbc.execute("""
                CREATE TABLE customer_profile(id BIGINT PRIMARY KEY,profile_type VARCHAR(32),name VARCHAR(64),
                  owner_user_id BIGINT,broker_id BIGINT,deleted INT,updated_at TIMESTAMP)
                """);
        jdbc.update("""
                INSERT INTO customer_profile VALUES
                  (9,'CUSTOMER','Synthetic Person',21,41,0,CURRENT_TIMESTAMP),
                  (10,'OWNER','Synthetic Person',21,41,0,CURRENT_TIMESTAMP),
                  (11,'CUSTOMER','Synthetic Person',22,42,0,CURRENT_TIMESTAMP)
                """);
        Path migration = Path.of("sql/migrations/20261209_customer_identity_attestation.sql");
        if (!Files.isRegularFile(migration)) migration = Path.of("..").resolve(migration);
        new ResourceDatabasePopulator(new FileSystemResource(migration)).execute(database);
        keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        mvc = mvc(fixtureKey());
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
        jdbc.update("UPDATE customer_profile SET profile_type='OWNER',updated_at=DATEADD('SECOND', 1, updated_at) WHERE id=9");
        mvc.perform(req("GET", P9, "", 21, READ)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("PROFILE_CHANGED"))
                .andExpect(jsonPath("$.data.attestationId").doesNotExist());
        mvc.perform(req("POST", P9, form(SYNTHETIC_DOC, true), 21, ATTEST)).andExpect(status().isConflict());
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

    private MockMvc mvc(String key) {
        var proxy = new ProxyFactory(new CustomerIdentityAttestationService(jdbc, key));
        proxy.addAdvice(new TransactionInterceptor(new JdbcTransactionManager(database), new AnnotationTransactionAttributeSource()));
        var filter = new AuthzIngressFilter("/customers", "customer-service", AuthzContract.MAX_BODY_BYTES,
                Map.of("f", ServiceIdentityCrypto.encodePublicKey(keys.getPublic())));
        return MockMvcBuilders.standaloneSetup(new CustomerIdentityAttestationController((CustomerIdentityAttestationService) proxy.getProxy()))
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
