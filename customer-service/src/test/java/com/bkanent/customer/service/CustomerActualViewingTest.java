package com.bkanent.customer.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.customer.controller.CustomerActualViewingController;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.MediaType;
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

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.bkanent.customer.service.CustomerActualViewingService.READ;
import static com.bkanent.customer.service.CustomerActualViewingService.WRITE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class CustomerActualViewingTest {
    private static final String PATH = "/customers/9/actual-viewings";
    private static final String SERVICE = "customer-service";
    private final ObjectMapper mapper = new ObjectMapper();
    private EmbeddedDatabase database;
    private JdbcTemplate jdbc;
    private KeyPair keys;
    private MockMvc mvc;

    @BeforeEach
    void setUp() throws Exception {
        database = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build();
        jdbc = new JdbcTemplate(database);
        jdbc.execute("SET MODE MySQL");
        jdbc.execute("CREATE TABLE customer_profile(id BIGINT PRIMARY KEY, profile_type VARCHAR(32), owner_user_id BIGINT, broker_id BIGINT, deleted INT)");
        jdbc.execute("""
                CREATE TABLE customer_listing_inquiry(id BIGINT PRIMARY KEY, customer_id BIGINT, listing_id BIGINT, owner_user_id BIGINT,
                    broker_id BIGINT, deleted INT, validation_state VARCHAR(24), checked_at TIMESTAMP, checked_listing_version VARCHAR(255))
                """);
        Path migration = Path.of("sql/migrations/20261209_customer_actual_viewing.sql");
        if (!Files.isRegularFile(migration)) migration = Path.of("..").resolve(migration);
        new ResourceDatabasePopulator(new FileSystemResource(migration)).execute(database);
        jdbc.update("INSERT INTO customer_profile VALUES (9,'CUSTOMER',21,41,0),(10,'CUSTOMER',21,41,0)");
        jdbc.update("""
                INSERT INTO customer_listing_inquiry VALUES
                  (111,9,77,21,41,0,'CONFIRMED',CURRENT_TIMESTAMP,'3'),
                  (112,9,88,21,41,0,'CONFIRMED',CURRENT_TIMESTAMP,'6'),
                  (113,9,99,22,42,0,'CONFIRMED',CURRENT_TIMESTAMP,'2'),
                  (114,9,77,21,41,0,'CONFIRMED',CURRENT_TIMESTAMP,'4'),
                  (115,9,98,21,41,0,'NEEDS_RECHECK',CURRENT_TIMESTAMP,'9')
                """);
        var proxy = new ProxyFactory(new CustomerActualViewingService(jdbc));
        proxy.addAdvice(new TransactionInterceptor(new JdbcTransactionManager(database), new AnnotationTransactionAttributeSource()));
        keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var filter = new AuthzIngressFilter("/customers", SERVICE, AuthzContract.MAX_BODY_BYTES,
                Map.of("f", ServiceIdentityCrypto.encodePublicKey(keys.getPublic())));
        mvc = MockMvcBuilders.standaloneSetup(new CustomerActualViewingController((CustomerActualViewingService) proxy.getProxy()))
                .setControllerAdvice(new AuthzRestExceptionHandler()).addFilters(filter).build();
    }

    @AfterEach
    void tearDown() {
        if (database != null) database.shutdown();
    }

    @Test
    void persistsTwoActualPropertiesAndReadBackWithoutAppointmentOrInventedFeedback() throws Exception {
        String input = payload("round-1", "111,112");
        var created = mvc.perform(signed("POST", PATH, input, 21, 41, WRITE))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.items[0].listingId").value(77))
                .andExpect(jsonPath("$.data.items[1].listingId").value(88))
                .andExpect(jsonPath("$.data.items[1].nextStep").doesNotExist()).andReturn();
        String id = id(created);
        // A later edit to the source doesn't rewrite what the broker recorded.
        jdbc.update("UPDATE customer_listing_inquiry SET validation_state='NEEDS_RECHECK' WHERE id=112");
        var refreshed = mvc.perform(signed("GET", PATH + "/" + id, "", 21, 41, READ))
                .andExpect(status().isOk()).andReturn();
        assertThat(data(refreshed)).isEqualTo(data(created));
        assertThat(id(mvc.perform(signed("POST", PATH, input, 21, 41, WRITE))
                .andExpect(status().isOk()).andReturn())).isEqualTo(id);
        assertThat(id(mvc.perform(signed("POST", PATH, payload("round-2", "111"), 21, 41, WRITE))
                .andExpect(status().isOk()).andReturn())).isNotEqualTo(id);
        mvc.perform(signed("GET", PATH + "/" + id, "", 22, 41, READ)).andExpect(status().isForbidden());
        mvc.perform(signed("GET", PATH + "/" + id, "", 21, 41, WRITE)).andExpect(status().isForbidden());
        assertThat(count("trip")).isEqualTo(2);
        assertThat(count("item")).isEqualTo(3);
    }

    @Test
    void badSourcesRollBackEverythingAndInquiryOrReadRightDoesNotGrantViewingWrite() throws Exception {
        for (String sources : List.of("111,113", "111,115")) {
            mvc.perform(signed("POST", PATH, payload("invalid", sources), 21, 41, WRITE))
                    .andExpect(status().isForbidden());
            assertThat(count("trip")).isZero();
            assertThat(count("item")).isZero();
        }
        mvc.perform(signed("POST", PATH, payload("duplicate-listing", "111,114"), 21, 41, WRITE))
                .andExpect(status().isBadRequest());
        mvc.perform(signed("POST", PATH, payload("no-right", "111"), 21, 41, "customer.inquiry.write.own"))
                .andExpect(status().isForbidden());
        mvc.perform(signed("POST", PATH, payload("no-right", "111"), 21, 41, READ))
                .andExpect(status().isForbidden());
        mvc.perform(signed("POST", PATH, payload("no-owner", "111"), 22, 41, WRITE))
                .andExpect(status().isForbidden());
        mvc.perform(signed("POST", PATH, payload("future", "111").replace("2026-12-01", "2099-12-01"), 21, 41, WRITE))
                .andExpect(status().isBadRequest());
        jdbc.update("UPDATE customer_profile SET profile_type='OWNER' WHERE id=9");
        mvc.perform(signed("POST", PATH, payload("owner", "111"), 21, 41, WRITE)).andExpect(status().isForbidden());
        assertThat(count("trip")).isZero();
        assertThat(count("item")).isZero();
    }

    @Test
    void concurrentFirstClicksReturnTheSameIdAndDifferentPayloadConflicts() throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        var barrier = new CyclicBarrier(2);
        try {
            java.util.concurrent.Callable<MvcResult> click = () -> {
                var request = signed("POST", PATH, payload("race", "111,112"), 21, 41, WRITE);
                barrier.await(5, TimeUnit.SECONDS);
                return mvc.perform(request).andExpect(status().isOk()).andReturn();
            };
            var a = pool.submit(click);
            var b = pool.submit(click);
            assertThat(id(a.get(10, TimeUnit.SECONDS))).isEqualTo(id(b.get(10, TimeUnit.SECONDS)));
        } finally {
            pool.shutdownNow();
        }
        mvc.perform(signed("POST", PATH, payload("race", "111"), 21, 41, WRITE)).andExpect(status().isConflict());
        mvc.perform(signed("POST", "/customers/10/actual-viewings", payload("race", "111,112"), 21, 41, WRITE))
                .andExpect(status().isConflict());
        assertThat(count("trip")).isOne();
        assertThat(count("item")).isEqualTo(2);
    }

    @Test
    void ownerHistoryPagesStableTiesAndKeepsBothRoundsForTheSameListing() throws Exception {
        String a = id(mvc.perform(signed("POST", PATH, payload("history-a", "111,112"), 21, 41, WRITE))
                .andExpect(status().isOk()).andReturn());
        String b = id(mvc.perform(signed("POST", PATH, payload("history-b", "111"), 21, 41, WRITE))
                .andExpect(status().isOk()).andReturn());
        String other = id(mvc.perform(signed("POST", PATH, payload("previous-owner", "111"), 21, 41, WRITE))
                .andExpect(status().isOk()).andReturn());
        long tie = Instant.parse("2026-12-02T10:00:00Z").toEpochMilli();
        jdbc.update("UPDATE customer_actual_viewing_trip SET recorded_ms=? WHERE trip_id IN (?,?)", tie, a, b);
        jdbc.update("UPDATE customer_actual_viewing_trip SET owner_user_id=22,recorded_ms=? WHERE trip_id=?", tie + 100, other);
        jdbc.update("UPDATE customer_listing_inquiry SET validation_state='NEEDS_RECHECK' WHERE id IN (111,112)");

        var first = data(mvc.perform(signed("GET", PATH + "?limit=1", "", 21, 41, READ))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.items.length()").value(1)).andReturn());
        String firstId = a.compareTo(b) > 0 ? a : b;
        assertThat(first.at("/items/0/tripId").asText()).isEqualTo(firstId);
        assertThat(first.at("/items/0/items/0/listingId").asLong()).isEqualTo(77);
        String cursor = first.path("nextAfter").asText();
        assertThat(cursor).isEqualTo(tie + "~" + firstId);
        var second = data(mvc.perform(signed("GET", PATH + "?limit=1&after=" + cursor, "", 21, 41, READ))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items.length()").value(1)).andReturn());
        assertThat(second.at("/items/0/tripId").asText()).isEqualTo(firstId.equals(a) ? b : a);
        assertThat(second.at("/items/0/items/0/listingId").asLong()).isEqualTo(77);
        assertThat(second.at("/items/0/items/0/checkedListingVersion").asText()).isEqualTo("3");
        assertThat(second.path("nextAfter").isNull() || second.path("nextAfter").isMissingNode()).isTrue();
        var list = data(mvc.perform(signed("GET", PATH, "", 21, 41, READ)).andExpect(status().isOk()).andReturn());
        for (var trip : list.path("items")) {
            var single = data(mvc.perform(signed("GET", PATH + "/" + trip.path("tripId").asText(), "", 21, 41, READ))
                    .andExpect(status().isOk()).andReturn());
            assertThat(trip).isEqualTo(single);
        }

        String target = "/customers/10/actual-viewings?after=" + cursor;
        mvc.perform(signed("GET", target, "", 21, 41, READ))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items").isEmpty());
        mvc.perform(signed("GET", PATH + "?after=invalid", "", 21, 41, READ)).andExpect(status().isBadRequest());
        mvc.perform(signed("GET", PATH + "?limit=26", "", 21, 41, READ)).andExpect(status().isBadRequest());
        mvc.perform(signed("GET", PATH + "?after=" + cursor, "", 22, 41, READ)).andExpect(status().isForbidden());
        mvc.perform(signed("GET", PATH, "", 21, 41, WRITE)).andExpect(status().isForbidden());
        jdbc.update("UPDATE customer_profile SET owner_user_id=22 WHERE id=9");
        mvc.perform(signed("GET", PATH, "", 21, 41, READ)).andExpect(status().isForbidden());
        assertThat(count("trip")).isEqualTo(3);
        assertThat(count("item")).isEqualTo(4);
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM customer_actual_viewing_" + table, Integer.class);
    }

    private com.fasterxml.jackson.databind.JsonNode data(MvcResult result) throws Exception {
        return mapper.readTree(result.getResponse().getContentAsByteArray()).path("data");
    }

    private String id(MvcResult result) throws Exception {
        String id = data(result).path("tripId").asText();
        assertThat(id).matches("[0-9a-f-]{36}");
        return id;
    }

    private static String payload(String id, String sources) {
        String items = java.util.Arrays.stream(sources.split(","))
                .map(s -> "{\"inquiryId\":" + s + ",\"occurredAt\":\"2026-12-01T09:00:00Z\",\"intention\":\"considering\"}")
                .collect(java.util.stream.Collectors.joining(","));
        return "{\"requestId\":\"" + id + "\",\"items\":[" + items + "]}";
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder signed(
            String method, String url, String body, long actor, long broker, String grant) {
        var uri = java.net.URI.create(url);
        String path = uri.getPath();
        String token = "fixture-viewing";
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        byte[] noise = new byte[32];
        new java.security.SecureRandom().nextBytes(noise);
        String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(noise);
        long now = Instant.now().getEpochSecond();
        String bodyHash = AuthzCanonicalHash.bodyHash(bytes);
        var binding = new RequestBinding("gateway", SERVICE, method, path, path, AuthzWireCodec.parseQuery(uri.getRawQuery()), UUID.randomUUID().toString(),
                null, null, bodyHash, bodyHash, nonce, now, now + 60);
        Map<String, Long> identities = Map.of("BROKER", broker);
        String u = Long.toString(actor);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot(u, 1, 1, false,
                List.of(grant), null, identities, AuthzContract.ALGORITHM, "f", null), keys.getPrivate());
        String digest = AuthzCanonicalHash.snapshotHash(snapshot);
        var auth = AuthzSignature.sign(new AuthorizationContext(u, 1, 0, digest, AuthzOperationPolicy.contextOperations(List.of(grant)),
                SERVICE, binding.requestId(), null, null, bodyHash, AuthzCanonicalHash.resolveRequestHash(token, binding), nonce,
                now, now + 60, now + 300, identities, AuthzContract.ALGORITHM, "f", null), keys.getPrivate());
        var freshness = AuthzSignature.sign(new AuthzFreshness(u, 1, 0, AuthorizationStatus.ACTIVE, digest, now, now + 30, nonce,
                AuthzContract.ALGORITHM, "f", null), keys.getPrivate());
        var builder = "POST".equals(method) ? post(uri).contentType(MediaType.APPLICATION_JSON).content(bytes) : get(uri);
        return builder.header("Authorization", "Bearer " + token)
                .header(AuthzTransportHeaders.REQUEST_BINDING_HEADER, AuthzWireCodec.encodeBinding(binding))
                .header(AuthzTransportHeaders.RESPONSE_HEADER, AuthzWireCodec.encodeResponse(new AuthzResponse(snapshot, auth, freshness)));
    }
}
