package com.bkanent.customer.service;

import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzIngressFilter;
import com.bkanent.common.authz.AuthzRestExceptionHandler;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.customer.controller.CustomerTemporaryBuyerController;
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
import org.springframework.test.web.servlet.MvcResult;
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

import static com.bkanent.customer.service.CustomerTemporaryBuyerService.READ;
import static com.bkanent.customer.service.CustomerTemporaryBuyerService.VERIFY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class CustomerTemporaryBuyerTest {
    private static final String PATH = "/customers/temporary-buyers";
    private static final String PHONE = "+447700900123"; // Reserved UK drama number; never dialed.
    private final ObjectMapper json = new ObjectMapper();
    private EmbeddedDatabase db;
    private JdbcTemplate jdbc;
    private KeyPair keys;
    private MockMvc mvc;

    @BeforeEach
    void setUp() throws Exception {
        db = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build();
        jdbc = new JdbcTemplate(db);
        jdbc.execute("SET MODE MySQL");
        Path migration = Path.of("sql/migrations/20261209_customer_temporary_buyer.sql");
        if (!Files.isRegularFile(migration)) migration = Path.of("..").resolve(migration);
        new ResourceDatabasePopulator(new FileSystemResource(migration)).execute(db);
        keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        mvc = mvc(newKey());
    }

    @AfterEach
    void tearDown() { if (db != null) db.shutdown(); }

    @Test
    void normalizedContactReusesOwnReferenceButNeverSharesOwnershipOrLeaksFields() throws Exception {
        var first = mvc.perform(post("one", "  Cafe\u0301  Example ", "+44 (7700) 900-123", true, 21, 41, VERIFY))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.status").value("TEMPORARY_CONTACT_CHECKED")).andReturn();
        String ref = ref(first);
        assertThat(first.getResponse().getContentAsString()).doesNotContain("900123", "Example", "lookup", "ownerUserId");
        assertThat(mvc.perform(post("one", "Café Example", PHONE, true, 21, 41, VERIFY))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString())
                .isEqualTo(first.getResponse().getContentAsString());
        assertThat(ref(mvc.perform(post("two", "Café Example", PHONE, true, 21, 41, VERIFY))
                .andExpect(status().isOk()).andReturn())).isEqualTo(ref);

        String other = ref(mvc.perform(post("one", "Café Example", PHONE, true, 22, 42, VERIFY))
                .andExpect(status().isOk()).andReturn());
        assertThat(other).isNotEqualTo(ref);
        mvc.perform(req("GET", PATH + "/" + ref, "", 22, 42, READ)).andExpect(status().isForbidden());
        mvc.perform(req("GET", PATH + "/" + other, "", 21, 41, READ)).andExpect(status().isForbidden());
        mvc.perform(req("GET", PATH + "/" + ref, "", 21, 42, READ)).andExpect(status().isForbidden());
        mvc.perform(req("GET", PATH + "/" + ref, "", 21, 41, VERIFY)).andExpect(status().isForbidden());
        var refreshed = mvc.perform(req("GET", PATH + "/" + ref, "", 21, 41, READ)).andExpect(status().isOk()).andReturn();
        assertThat(data(refreshed)).isEqualTo(data(first));
        assertThat(count("person")).isOne();
        assertThat(count("owner")).isEqualTo(2);

        String sharedPhone = ref(mvc.perform(post("three", "Different Person", PHONE, true, 21, 41, VERIFY))
                .andExpect(status().isOk()).andReturn());
        assertThat(sharedPhone).isNotEqualTo(ref);
        assertThat(count("person")).isEqualTo(2);
    }

    @Test
    void rejectsMissingConfirmationCredentialsOrDifferentBodyForSameRequest() throws Exception {
        mvc.perform(post("bad", "Example", PHONE, false, 21, 41, VERIFY)).andExpect(status().isBadRequest());
        var malformed = mvc.perform(req("POST", PATH, "{\"name\":\"Synthetic Private Contact\",\"contactChecked\":troo}",
                21, 41, VERIFY)).andExpect(status().isBadRequest()).andReturn();
        assertThat(malformed.getResponse().getContentAsString()).doesNotContain("Synthetic Private Contact", "troo");
        mvc.perform(post("no-name", "   ", PHONE, true, 21, 41, VERIFY)).andExpect(status().isBadRequest());
        mvc.perform(post("no-phone", "Example", "555-0100", true, 21, 41, VERIFY)).andExpect(status().isBadRequest());
        mvc.perform(post("wrong-grant", "Example", PHONE, true, 21, 41, "customer.viewing.write.own"))
                .andExpect(status().isForbidden());
        mvc("").perform(post("no-key", "Example", PHONE, true, 21, 41, VERIFY))
                .andExpect(status().isServiceUnavailable());
        assertThat(count("person")).isZero();
        mvc.perform(post("reused", "Original", PHONE, true, 21, 41, VERIFY)).andExpect(status().isOk());
        mvc.perform(post("reused", "Different", PHONE, true, 21, 41, VERIFY)).andExpect(status().isConflict());
        mvc(newKey()).perform(post("changed-key", "Original", PHONE, true, 21, 41, VERIFY))
                .andExpect(status().isServiceUnavailable());
        assertThat(count("person")).isOne();
        assertThat(count("owner")).isOne();
        assertThat(count("receipt")).isOne();
    }

    @Test
    void concurrentFirstVerificationCreatesOneIdentityAndReceipt() throws Exception {
        var gate = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.Callable<String> click = () -> {
                var request = post("race", "Concurrent Example", PHONE, true, 21, 41, VERIFY);
                gate.await(5, TimeUnit.SECONDS);
                return ref(mvc.perform(request).andExpect(status().isOk()).andReturn());
            };
            var one = pool.submit(click);
            var two = pool.submit(click);
            assertThat(one.get(12, TimeUnit.SECONDS)).isEqualTo(two.get(12, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        assertThat(count("person")).isOne();
        assertThat(count("owner")).isOne();
        assertThat(count("receipt")).isOne();
    }

    private MockMvc mvc(String encoded) {
        var p = new ProxyFactory(new CustomerTemporaryBuyerService(jdbc, encoded));
        p.addAdvice(new TransactionInterceptor(new JdbcTransactionManager(db), new AnnotationTransactionAttributeSource()));
        var filter = new AuthzIngressFilter("/customers", "customer-service", AuthzContract.MAX_BODY_BYTES,
                Map.of("f", ServiceIdentityCrypto.encodePublicKey(keys.getPublic())));
        return MockMvcBuilders.standaloneSetup(new CustomerTemporaryBuyerController((CustomerTemporaryBuyerService) p.getProxy()))
                .setControllerAdvice(new AuthzRestExceptionHandler()).addFilters(filter).build();
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder post(
            String id, String name, String phone, boolean checked, long user, long broker, String operation) throws Exception {
        return req("POST", PATH, json.writeValueAsString(Map.of("requestId", id, "name", name,
                "telephone", phone, "contactChecked", checked)), user, broker, operation);
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder req(
            String method, String url, String body, long user, long broker, String operation) {
        return CustomerSignedHttpFixture.signed(keys, method, url, body, user, broker, operation);
    }

    private com.fasterxml.jackson.databind.JsonNode data(MvcResult r) throws Exception {
        return json.readTree(r.getResponse().getContentAsByteArray()).path("data");
    }

    private String ref(MvcResult r) throws Exception {
        String ref = data(r).path("buyerRef").asText();
        assertThat(ref).matches("[a-f0-9-]{36}");
        return ref;
    }

    private int count(String suffix) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM customer_temporary_buyer_" + suffix, Integer.class);
    }

    private static String newKey() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }
}
