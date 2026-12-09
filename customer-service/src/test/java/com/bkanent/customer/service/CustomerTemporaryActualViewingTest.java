package com.bkanent.customer.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.ListingActualViewingRpcService;
import com.bkanent.common.rpc.ListingDirectActualViewingRpcService;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.customer.controller.CustomerTemporaryActualViewingController;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.*;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class CustomerTemporaryActualViewingTest {
    private static final String OWN = "10000000-0000-4000-8000-000000000001";
    private static final String OTHER = "10000000-0000-4000-8000-000000000002";
    private static final String SECOND = "10000000-0000-4000-8000-000000000003";
    private static final String SECRET = "synthetic-only-direct-viewing-proof-key";
    private static final String KEY = "customer-read-current";
    private static final String WRITE = CustomerActualViewingService.WRITE;
    private static final String TEMP = CustomerTemporaryBuyerService.READ;
    private static final List<String> WRITES = List.of(WRITE, TEMP, "listing.read");
    private static final List<String> READS = List.of(CustomerActualViewingService.READ, TEMP);
    private static final Instant EARLIER = Instant.parse("2026-12-01T09:00:00Z");
    private final ObjectMapper json = new ObjectMapper();
    private final AtomicInteger calls = new AtomicInteger();
    private EmbeddedDatabase database;
    private JdbcTemplate jdbc;
    private KeyPair keys;
    private MockMvc mvc;
    private volatile ListingDirectActualViewingRpcService source;

    @BeforeEach
    void setUp() throws Exception {
        database = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build();
        jdbc = new JdbcTemplate(database);
        jdbc.execute("SET MODE MySQL");
        for (String part : List.of("temporary_buyer", "temporary_actual_viewing")) {
            Path path = Path.of("sql/migrations/20261209_customer_" + part + ".sql");
            if (!Files.isRegularFile(path)) path = Path.of("..").resolve(path);
            new ResourceDatabasePopulator(new FileSystemResource(path)).execute(database);
        }
        for (var ref : List.of(OWN, OTHER, SECOND)) {
            byte[] lookup = new byte[32];
            lookup[0] = (byte) ref.charAt(ref.length() - 1);
            jdbc.update("INSERT INTO customer_temporary_buyer_person VALUES (?)", lookup);
            boolean other = OTHER.equals(ref);
            jdbc.update("INSERT INTO customer_temporary_buyer_owner VALUES (?,?,?,?,?)",
                    ref, lookup, other ? 22 : 21, other ? 42 : 41, 1L);
        }
        keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var client = new ListingDirectActualViewingClient(KEY, SECRET);
        source = (request, envelope, authorization) -> accepted(request, request.expectedListingVersion());
        org.springframework.test.util.ReflectionTestUtils.setField(client, "listings", (ListingDirectActualViewingRpcService)
                (request, envelope, authorization) -> {
                    calls.incrementAndGet();
                    assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                    RagRequestSigner.verify(envelope, RagCanonicalHash.requestHash(request), "listing-master-service",
                            RagOperation.READ, request.requestId(), null, new RagSigningKey(KEY, "customer-service",
                                    null, Set.of(RagOperation.READ), SECRET.getBytes(StandardCharsets.UTF_8)), Instant.now());
                    assertThat(authorization.context().audience()).isEqualTo("customer-service");
                    assertThat(envelope.actorId()).isEqualTo(authorization.context().actorId());
                    assertThat(authorization.context().runId()).isNull();
                    assertThat(request.authorizationEvidenceHash())
                            .isEqualTo(AuthzCanonicalHash.signedResponseHash(authorization));
                    return source.check(request, envelope, authorization);
                });
        var manager = new JdbcTransactionManager(database);
        var proxy = new ProxyFactory(new CustomerTemporaryActualViewingService(jdbc, client, manager));
        proxy.addAdvice(new TransactionInterceptor(manager, new AnnotationTransactionAttributeSource()));
        var filter = new AuthzIngressFilter("/customers", "customer-service", AuthzContract.MAX_BODY_BYTES,
                Map.of("f", ServiceIdentityCrypto.encodePublicKey(keys.getPublic())));
        mvc = MockMvcBuilders.standaloneSetup(new CustomerTemporaryActualViewingController(
                        (CustomerTemporaryActualViewingService) proxy.getProxy())).addFilters(filter)
                .setControllerAdvice(new AuthzRestExceptionHandler()).build();
    }

    @AfterEach
    void close() { if (database != null) database.shutdown(); }

    @Test
    void persistsMultiListingBeforeApprovalEvidenceAndRetainsExactReceiptWhenListingStops() throws Exception {
        String command = command("first", item(11, 5, EARLIER), item(12, 9, EARLIER));
        var created = mvc.perform(signed("POST", path(OWN), command, 21, 41, WRITES))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.items[1].verifiedListingVersion").value(9))
                .andExpect(jsonPath("$.data.items[0].timeBasis").value("BEFORE_SIGNING_APPROVAL")).andReturn();
        String trip = data(created).path("tripId").asText();
        assertThat(trip).matches("[a-f0-9-]{36}");
        assertThat(count("trip")).isOne();
        assertThat(count("item")).isEqualTo(2);
        int oldCalls = calls.get();
        source = (r, e, a) -> { throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE); };
        var again = mvc.perform(signed("POST", path(OWN), command, 21, 41, List.of(WRITE, TEMP)))
                .andExpect(status().isOk()).andReturn();
        assertThat(data(again)).isEqualTo(data(created));
        var read = mvc.perform(signed("GET", path(OWN) + "/" + trip, "", 21, 41, READS))
                .andExpect(status().isOk()).andReturn();
        assertThat(data(read)).isEqualTo(data(created));
        assertThat(calls.get()).isEqualTo(oldCalls);
        mvc.perform(signed("POST", path(OWN), command("first", item(11, 6, EARLIER)), 21, 41, WRITES))
                .andExpect(status().isConflict());
        mvc.perform(signed("POST", path(SECOND), command, 21, 41, WRITES)).andExpect(status().isConflict());
        mvc.perform(signed("GET", path(OWN) + "/" + trip, "", 22, 42, READS)).andExpect(status().isForbidden());
        mvc.perform(signed("GET", path(OWN) + "/" + trip, "", 21, 42, READS)).andExpect(status().isForbidden());
        mvc.perform(signed("POST", path(OWN), command("fresh", item(11, 5, EARLIER)), 21, 41, WRITES))
                .andExpect(status().isServiceUnavailable());
        assertThat(count("trip")).isOne();
    }

    @Test
    void wrongOwnerPermissionSourceVersionOrSecondPropertyLeavesNoRows() throws Exception {
        String form = command("reject", item(11, 5, EARLIER), item(12, 9, EARLIER));
        mvc.perform(signed("POST", path(OTHER), form, 21, 41, WRITES)).andExpect(status().isForbidden());
        mvc.perform(signed("POST", path(OWN), form, 21, 42, WRITES)).andExpect(status().isForbidden());
        for (List<String> rights : List.of(List.of(WRITE, "listing.read"), List.of(TEMP, "listing.read"))) {
            mvc.perform(signed("POST", path(OWN), form, 21, 41, rights)).andExpect(status().isForbidden());
        }
        assertThat(calls.get()).isZero();
        source = (r, e, a) -> {
            if (r.listingId() == 12) throw new RagException(RagErrorCode.SOURCE_VERSION_CONFLICT);
            return accepted(r, r.expectedListingVersion());
        };
        mvc.perform(signed("POST", path(OWN), form, 21, 41, WRITES)).andExpect(status().isConflict());
        source = (r, e, a) -> accepted(r, r.expectedListingVersion() + 1);
        mvc.perform(signed("POST", path(OWN), form, 21, 41, WRITES)).andExpect(status().isServiceUnavailable());
        mvc.perform(signed("POST", path(OWN), command("dup", item(11, 5, EARLIER), item(11, 5, EARLIER)),
                21, 41, WRITES)).andExpect(status().isBadRequest());
        assertThat(count("trip")).isZero();
        assertThat(count("item")).isZero();
    }

    @Test
    void firstConcurrentRetriesCreateOnlyOneTripAndUnchangedFeedback() throws Exception {
        var gate = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.Callable<String> both = () -> {
                var request = signed("POST", path(OWN), command("race", item(11, 5, EARLIER)), 21, 41, WRITES);
                gate.await(5, TimeUnit.SECONDS);
                return data(mvc.perform(request).andExpect(status().isOk()).andReturn()).path("tripId").asText();
            };
            var a = pool.submit(both);
            var b = pool.submit(both);
            assertThat(a.get(10, TimeUnit.SECONDS)).isEqualTo(b.get(10, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        assertThat(count("trip")).isOne();
        assertThat(count("item")).isOne();
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "actualViewingDubboRehearsal", matches = "true")
    void temporaryBuyerUsesNativeListingSourceWithoutFormalProfileOrInquiry(
            @org.junit.jupiter.api.io.TempDir Path work) throws Exception {
        jdbc.update("UPDATE customer_temporary_buyer_owner SET owner_user_id=123 WHERE buyer_ref=?", OWN);
        try (var authority = ActualViewingDubboRehearsal.startDirect(work, keys, SECRET)) {
            source = authority.rpc();
            Instant early = Instant.now().minusSeconds(30).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
            mvc.perform(signed("POST", path(SECOND), command("not-visible", item(11, 5, early)), 21, 41, WRITES))
                    .andExpect(status().isForbidden());
            mvc.perform(signed("POST", path(OWN), command("stale", item(11, 4, early)), 123, 41, WRITES))
                    .andExpect(status().isConflict());
            mvc.perform(signed("POST", path(OWN), command("pending", item(11, 5, early)), 123, 41, WRITES))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].timeBasis").value("ON_SALE_AT_CHECK"));
            var approved = Instant.ofEpochMilli(authority.step("approve", "approved"));
            mvc.perform(signed("POST", path(OWN), command("cutoff", item(12, 5, early), item(11, 5, approved)),
                    123, 41, WRITES)).andExpect(status().isConflict());
            assertThat(count("trip")).isOne();
            assertThat(authority.step("transfer", "transferred")).isOne();
            String form = command("late-entry", item(11, 5, early));
            var recorded = mvc.perform(signed("POST", path(OWN), form, 123, 41, WRITES))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].timeBasis").value("BEFORE_SIGNING_APPROVAL"))
                    .andReturn();
            String trip = data(recorded).path("tripId").asText();
            authority.stop();
            assertThat(data(mvc.perform(signed("POST", path(OWN), form, 123, 41, WRITES))
                    .andExpect(status().isOk()).andReturn())).isEqualTo(data(recorded));
            assertThat(data(mvc.perform(signed("GET", path(OWN) + "/" + trip, "", 123, 41, READS))
                    .andExpect(status().isOk()).andReturn())).isEqualTo(data(recorded));
            assertThat(count("trip")).isEqualTo(2);
        }
        System.out.println("TEMPORARY_ACTUAL_VIEWING_DUBBO_REHEARSAL_OK");
    }

    private static ListingActualViewingRpcService.Result accepted(ListingDirectActualViewingCheckRequest request, long version) {
        return new ListingActualViewingRpcService.Result(1, request.requestId(), request.listingId(), version,
                request.occurredMs(), ListingActualViewingRpcService.Disposition.BEFORE_SIGNING_APPROVAL);
    }

    private static String path(String buyer) { return "/customers/temporary-buyers/" + buyer + "/actual-viewings"; }

    private static Map<String, Object> item(long listing, long version, Instant occurred) {
        return Map.of("listingId", listing, "expectedListingVersion", version, "occurredAt", occurred.toString(),
                "intention", "considering");
    }

    @SafeVarargs
    private final String command(String id, Map<String, Object>... items) throws Exception {
        return json.writeValueAsString(Map.of("requestId", id, "items", List.of(items)));
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder signed(
            String method, String url, String body, long user, long broker, List<String> grants) {
        return CustomerSignedHttpFixture.signed(keys, method, url, body, user, broker, grants);
    }

    private com.fasterxml.jackson.databind.JsonNode data(MvcResult result) throws Exception {
        return json.readTree(result.getResponse().getContentAsByteArray()).path("data");
    }

    private int count(String suffix) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM customer_temporary_actual_viewing_" + suffix, Integer.class);
    }
}
