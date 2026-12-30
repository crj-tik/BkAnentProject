package com.bkanent.customer.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.ListingActualViewingRpcService;
import com.bkanent.common.rpc.ListingDirectActualViewingRpcService;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.customer.controller.CustomerTemporaryActualViewingController;
import com.bkanent.customer.controller.CustomerTemporaryActualViewingFeedbackController;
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
    private static final String CONFIRM = CustomerActualViewingFeedbackService.CONFIRM_TEMPORARY;
    private static final String TEMP = CustomerTemporaryBuyerService.READ;
    private static final List<String> WRITES = List.of(WRITE, TEMP, "listing.read");
    private static final List<String> READS = List.of(CustomerActualViewingService.READ, TEMP);
    private static final List<String> FEEDBACK = List.of(CONFIRM, TEMP);
    private static final Instant EARLIER = Instant.parse("2026-12-01T09:00:00Z");
    private final ObjectMapper json = new ObjectMapper();
    private final AtomicInteger calls = new AtomicInteger();
    private EmbeddedDatabase database;
    private JdbcTemplate jdbc;
    private KeyPair keys;
    private MockMvc mvc;
    private StudioViewingHumanTestSupport studioHuman;
    private final ViewingFeedbackTestClock feedbackClock = new ViewingFeedbackTestClock();
    private volatile ListingDirectActualViewingRpcService source;

    static void temporaryViewingTimeBasisFixture(javax.sql.DataSource dataSource) throws java.io.IOException {
        Path timeBasis = Path.of("sql/migrations/20261214_customer_temporary_actual_viewing_time_basis.sql");
        if (!Files.isRegularFile(timeBasis)) timeBasis = Path.of("..").resolve(timeBasis);
        // MySQL 原子 ALTER 在 H2 夹具拆开，约束仍从同一受管迁移读取。
        String sql = Files.readString(timeBasis)
                .replace("MODIFY COLUMN time_basis VARCHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL",
                        "ALTER COLUMN time_basis VARCHAR(40) NOT NULL")
                .replace(",\n    ADD", ";\nALTER TABLE customer_temporary_actual_viewing_item ADD")
                .replace(",\n    DROP CHECK", ";\nALTER TABLE customer_temporary_actual_viewing_item DROP CONSTRAINT");
        new ResourceDatabasePopulator(new org.springframework.core.io.ByteArrayResource(
                sql.getBytes(java.nio.charset.StandardCharsets.UTF_8))).execute(dataSource);
    }

    @BeforeEach
    void setUp() throws Exception {
        database = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build();
        jdbc = new JdbcTemplate(database);
        jdbc.execute("SET MODE MySQL");
        jdbc.execute("CREATE TABLE customer_profile(id BIGINT PRIMARY KEY, owner_user_id BIGINT)");
        for (String migration : List.of("20261209_customer_temporary_buyer.sql", "20261209_customer_temporary_actual_viewing.sql",
                "20261209_customer_temporary_buyer_link.sql", "20261210_customer_temporary_actual_viewing_feedback.sql")) {
            Path path = Path.of("sql/migrations", migration);
            if (!Files.isRegularFile(path)) path = Path.of("..").resolve(path);
            new ResourceDatabasePopulator(new FileSystemResource(path)).execute(database);
        }
        temporaryViewingTimeBasisFixture(database);
        ViewingFeedbackFieldsFixture.install(database);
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
        var proxy = new ProxyFactory(new CustomerTemporaryActualViewingService(jdbc, client, manager, org.mockito.Mockito.mock(ViewingRegistrationMonthPolicy.class)));
        proxy.addAdvice(new TransactionInterceptor(manager, new AnnotationTransactionAttributeSource()));
        var lifecycle = new ViewingLifecycleService(jdbc,null,null,client,manager,feedbackClock);
        var feedback = new ProxyFactory(new CustomerActualViewingFeedbackService(jdbc,feedbackClock));
        feedback.addAdvice(new TransactionInterceptor(manager, new AnnotationTransactionAttributeSource()));
        var filter = new AuthzIngressFilter("/customers", "customer-service", AuthzContract.MAX_BODY_BYTES,
                Map.of("f", ServiceIdentityCrypto.encodePublicKey(keys.getPublic())));
        studioHuman=new StudioViewingHumanTestSupport(keys,null,(CustomerTemporaryActualViewingService)proxy.getProxy(),(CustomerActualViewingFeedbackService)feedback.getProxy());
        mvc = MockMvcBuilders.standaloneSetup(new CustomerTemporaryActualViewingController(
                        (CustomerTemporaryActualViewingService) proxy.getProxy()),
                        new CustomerTemporaryActualViewingFeedbackController((CustomerActualViewingFeedbackService) feedback.getProxy()),
                        new com.bkanent.customer.controller.ViewingLifecycleController(lifecycle))
                .addFilters(filter)
                .setMessageConverters(new org.springframework.http.converter.json.MappingJackson2HttpMessageConverter(
                        new ObjectMapper().findAndRegisterModules().disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)))
                .setControllerAdvice(new AuthzRestExceptionHandler()).build();
    }

    @AfterEach
    void close() { if (database != null) database.shutdown(); }

    @Test
    void studioTemporaryRegistrationAndFeedbackNeverPromotePendingReferenceOrAnotherKey()throws Exception{
        var ref=new com.bkanent.common.viewing.StudioViewingHuman.Ref(com.bkanent.common.viewing.StudioViewingHuman.Mode.ACTUAL,
            com.bkanent.common.viewing.StudioViewingHuman.Source.TEMPORARY,OWN,"11",11);
        var rights=List.of(CustomerActualViewingService.READ,WRITE,TEMP,"listing.read",CONFIRM);
        String key="v3-actual-"+"1".repeat(64),feedbackKey="v3-feedback-"+"2".repeat(64);
        var pending=studioHuman.read(ref,5L,null,null,null,21,41,rights);
        assertThat(pending.sourceVerified()).isFalse();assertThat(pending.occurredAtMs()).isNull();assertThat(pending.receiptId()).isNull();
        var saved=data(mvc.perform(signed("POST",path(OWN),command(key,item(11,5,EARLIER)),21,41,WRITES)).andExpect(status().isOk()).andReturn());
        var same=studioHuman.read(ref,5L,11L,"5",key,21,41,rights);
        assertThat(same.sourceVerified()).isTrue();assertThat(same.receiptId()).isEqualTo(saved.path("tripId").asText());assertThat(same.occurredAtMs()).isEqualTo(EARLIER.toEpochMilli());
        assertThat(studioHuman.read(ref,5L,11L,"5","v3-actual-"+"3".repeat(64),21,41,rights).receiptId()).isNull();
        org.junit.jupiter.api.Assertions.assertThrows(RagException.class,()->studioHuman.read(ref,6L,11L,"6",key,21,41,rights));
        var feedback=new com.bkanent.common.viewing.StudioViewingHuman.Ref(com.bkanent.common.viewing.StudioViewingHuman.Mode.FEEDBACK,ref.source(),OWN,same.receiptId(),11);
        var before=studioHuman.read(feedback,0L,null,null,null,21,41,rights);
        assertThat(before.canSubmit()).isTrue();assertThat(before.receiptId()).isNull();
        var submitted=data(mvc.perform(signed("POST",feedbackPath(OWN,same.receiptId(),11),
            json.writeValueAsString(Map.of("requestId",feedbackKey,"expectedVersion",0,"confirmed",true,"concerns","真实反馈")),21,41,FEEDBACK))
            .andExpect(status().isOk()).andReturn());
        var after=studioHuman.read(feedback,0L,11L,"0",feedbackKey,21,41,rights);
        assertThat(after.receiptId()).isEqualTo(submitted.path("revisionId").asText());assertThat(after.receiptVersion()).isEqualTo(1L);
        org.junit.jupiter.api.Assertions.assertThrows(RagException.class,()->studioHuman.read(feedback,0L,11L,"0",feedbackKey,22,42,rights));
        org.junit.jupiter.api.Assertions.assertThrows(RagException.class,()->studioHuman.read(feedback,0L,11L,"0",feedbackKey,21,41,List.of(CustomerActualViewingService.READ,CONFIRM)));
    }

    @Test
    void precheckUsesExactSignedSourceAndNeverCreatesViewing() throws Exception {
        String url = path(OWN) + "/anomaly-precheck";
        var cutoff = Instant.parse("2026-12-01T16:00:00Z");
        long cutoffMs = cutoff.toEpochMilli();
        source = (request, envelope, authorization) -> {
            assertThat(request.listingId()).isEqualTo(11);
            if (request.expectedListingVersion() != 5) throw new RagException(RagErrorCode.SOURCE_VERSION_CONFLICT);
            var basis = request.occurredMs() < cutoffMs
                    ? ListingActualViewingRpcService.Disposition.SIGNING_APPROVAL_DAY
                    : ListingActualViewingRpcService.Disposition.AFTER_SIGNING_APPROVAL_DAY_ANOMALY;
            return new ListingActualViewingRpcService.Result(1, request.requestId(), request.listingId(), 5,
                    request.occurredMs(), basis);
        };
        String after = precheckBody(11, 5, cutoff);
        mvc.perform(signed("POST", url, after, 22, 42, WRITES)).andExpect(status().isForbidden());
        mvc.perform(signed("POST", url, after, 21, 42, WRITES)).andExpect(status().isForbidden());
        mvc.perform(signed("POST", url, after, 21, 41, List.of(WRITE, "listing.read"))).andExpect(status().isForbidden());
        mvc.perform(signed("POST", url, after, 21, 41, List.of(TEMP, "listing.read"))).andExpect(status().isForbidden());
        mvc.perform(signed("POST", url, precheckBody(11, 5, cutoff.plusNanos(1)), 21, 41, WRITES))
                .andExpect(status().isBadRequest());
        assertThat(calls.get()).isZero();

        assertThat(data(mvc.perform(signed("POST", url, after, 21, 41, WRITES))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store")).andReturn()))
                .isEqualTo(json.readTree("{\"reasonStatus\":\"REASON_REQUIRED\",\"timeBasis\":\"AFTER_SIGNING_APPROVAL_DAY_ANOMALY\",\"businessCountEligible\":false}"));
        mvc.perform(signed("POST", url, precheckBody(11, 5, cutoff.minusMillis(1)), 21, 41, WRITES))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.reasonStatus").value("REASON_NOT_REQUIRED"))
                .andExpect(jsonPath("$.data.timeBasis").value("SIGNING_APPROVAL_DAY"))
                .andExpect(jsonPath("$.data.businessCountEligible").value(true));
        mvc.perform(signed("POST", url, precheckBody(11, 4, cutoff), 21, 41, WRITES)).andExpect(status().isConflict());

        source = (request, envelope, authorization) -> { throw new RagException(RagErrorCode.FORBIDDEN); };
        mvc.perform(signed("POST", url, after, 21, 41, WRITES)).andExpect(status().isForbidden());
        source = (request, envelope, authorization) -> accepted(request, 6);
        mvc.perform(signed("POST", url, after, 21, 41, WRITES))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.reasonStatus").value("UNDETERMINED"));
        source = (request, envelope, authorization) -> {
            jdbc.update("UPDATE customer_temporary_buyer_owner SET owner_user_id=23 WHERE buyer_ref=?", OWN);
            return accepted(request, 5);
        };
        mvc.perform(signed("POST", url, after, 21, 41, WRITES)).andExpect(status().isForbidden());
        assertThat(count("trip")).isZero();
        assertThat(count("item")).isZero();
    }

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
    void temporaryRatingIsOptionalIntegerAndBoundToExactReceipt() throws Exception {
        var withRating = new java.util.HashMap<>(item(11,5,EARLIER));
        withRating.put("rating",1);
        String form = command("rating-registration",withRating,item(12,6,EARLIER));
        var first = data(mvc.perform(signed("POST",path(OWN),form,21,41,WRITES))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].rating").value(1))
                .andExpect(jsonPath("$.data.items[1].rating").doesNotExist()).andReturn());
        assertThat(data(mvc.perform(signed("POST",path(OWN),form,21,41,WRITES))
                .andExpect(status().isOk()).andReturn())).isEqualTo(first);
        withRating.put("rating",5);
        mvc.perform(signed("POST",path(OWN),command("rating-registration",withRating,item(12,6,EARLIER)),
                21,41,WRITES)).andExpect(status().isConflict());
        for (Object bad : List.of(0,6,2.5,"4",true)) {
            withRating.put("rating",bad);
            mvc.perform(signed("POST",path(OWN),command("rating-invalid",withRating),21,41,WRITES))
                    .andExpect(status().isBadRequest());
        }
        assertThat(count("trip")).isOne();
        assertThat(count("item")).isEqualTo(2);
    }

    @Test
    void confirmedFeedbackKeepsOriginalAndRestrictedArchiveDoesNotGiveNewOwnerAccess() throws Exception {
        var registered = data(mvc.perform(signed("POST", path(OWN),
                command("feedback-trip", item(11, 5, EARLIER), item(12, 6, EARLIER)), 21, 41, WRITES))
                .andExpect(status().isOk()).andReturn());
        String trip = registered.path("tripId").asText();
        String item = feedbackPath(OWN, trip, 11);
        jdbc.update("INSERT INTO customer_profile VALUES (91,22)");
        jdbc.update("INSERT INTO customer_temporary_buyer_link VALUES (?,?,?,?,?,?,?)",
                OWN, 21, 41, 91, "10000000-0000-4000-8000-000000000091", 0, 999);
        String command = feedback("first", 0, "morning light");
        mvc.perform(signed("GET", item, "", 21, 41, READS))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.version").value(0));
        mvc.perform(signed("POST", item, command, 22, 42, FEEDBACK)).andExpect(status().isForbidden());
        mvc.perform(signed("GET", item, "", 22, 42, READS)).andExpect(status().isForbidden());
        mvc.perform(signed("POST", item, command, 22, 41, FEEDBACK)).andExpect(status().isForbidden());
        mvc.perform(signed("POST", item, command, 21, 42, FEEDBACK)).andExpect(status().isForbidden());
        mvc.perform(signed("POST", item, command, 21, 41, List.of(CONFIRM))).andExpect(status().isForbidden());
        mvc.perform(signed("POST", item, command, 21, 41,
                List.of(CustomerActualViewingFeedbackService.CONFIRM, TEMP))).andExpect(status().isForbidden());
        mvc.perform(signed("POST", feedbackPath(SECOND, trip, 11), command, 21, 41, FEEDBACK)).andExpect(status().isForbidden());
        mvc.perform(signed("POST", feedbackPath(OWN, trip, 99), command, 21, 41, FEEDBACK)).andExpect(status().isForbidden());
        assertThat(count("feedback")).isZero();
        var first = data(mvc.perform(signed("POST", item, command, 21, 41, FEEDBACK))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.buyerRef").value(OWN))
                .andExpect(jsonPath("$.data.confirmedByUserId").value(21))
                .andExpect(jsonPath("$.data.values.concerns").value("morning light"))
                .andExpect(jsonPath("$.data.values.intention").value("considering")).andReturn());
        var second = data(mvc.perform(signed("POST", item, feedback("second", 1, "intent advanced").replace("concerns","intention"), 21, 41, FEEDBACK))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.values.concerns").value("morning light"))
                .andExpect(jsonPath("$.data.values.intention").value("intent advanced")).andReturn());
        assertThat(first.path("occurredAt")).isEqualTo(registered.at("/items/0/occurredAt"));
        assertThat(data(mvc.perform(signed("POST", item, command, 21, 41, FEEDBACK))
                .andExpect(status().isOk()).andReturn())).isEqualTo(first);
        assertThat(withoutEditability(data(mvc.perform(signed("GET", item, "", 21, 41, READS))
                .andExpect(status().isOk()).andReturn()))).isEqualTo(withoutEditability(second));
        assertThat(data(mvc.perform(signed("GET", path(OWN) + "/" + trip, "", 21, 41, READS))
                .andExpect(status().isOk()).andReturn())).isEqualTo(registered);
        mvc.perform(signed("POST", feedbackPath(OWN, trip, 12), command, 21, 41, FEEDBACK))
                .andExpect(status().isConflict());
        assertThat(count("trip")).isOne();
        assertThat(count("item")).isEqualTo(2);
        mvc.perform(signed("GET", item + "/history", "", 22, 42, READS)).andExpect(status().isForbidden());
        mvc.perform(signed("GET", item + "/history", "", 21, 41, List.of(CustomerActualViewingService.READ)))
                .andExpect(status().isForbidden());
        var page = data(mvc.perform(signed("GET", item + "/history?limit=2", "", 21, 41, READS))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items.length()").value(2)).andReturn());
        assertThat(page.at("/items/0")).isEqualTo(second);
        assertThat(page.at("/items/1")).isEqualTo(first);
        mvc.perform(signed("GET", item + "/history?before=" + page.path("nextBefore").asText(), "", 21, 41, READS))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].version").value(0))
                .andExpect(jsonPath("$.data.items[0].values.intention").value("considering"))
                .andExpect(jsonPath("$.data.nextBefore").doesNotExist());
        assertThat(count("feedback")).isEqualTo(2);
    }

    @Test
    void temporaryThreeFieldsRespectSealAndRejectNewLegacyWrites() throws Exception {
        var initial=new java.util.HashMap<>(item(11,5,EARLIER));initial.put("rating",2);
        String form=command("temp-three",initial,item(12,5,EARLIER));
        var registered=data(mvc.perform(signed("POST",path(OWN),form,21,41,WRITES)).andExpect(status().isOk()).andReturn());
        String trip=registered.path("tripId").asText(), endpoint=feedbackPath(OWN,trip,11);
        var grants=List.of(CustomerActualViewingService.READ,TEMP,CONFIRM);
        mvc.perform(signed("GET",endpoint,"",21,41,grants)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.editability.canConfirm").value(true))
                .andExpect(jsonPath("$.data.editability.ratingAvailable").value(true));
        String first=json.writeValueAsString(Map.of("requestId","temp-rating","expectedVersion",0,"confirmed",true,"rating",5));
        mvc.perform(signed("POST",endpoint,first,21,41,FEEDBACK)).andExpect(status().isOk());
        var second=feedback("temp-concern",1,"保留顾虑");
        var saved=data(mvc.perform(signed("POST",endpoint,second,21,41,FEEDBACK)).andExpect(status().isOk()).andReturn());
        var mixed=json.writeValueAsString(Map.of("requestId","temp-mixed","expectedVersion",2,"confirmed",true,"rating",1,"intention","合成意向"));
        mvc.perform(signed("POST",endpoint,mixed,21,41,FEEDBACK)).andExpect(status().isConflict());
        mvc.perform(signed("POST",endpoint,feedback("temp-last",2,"合成意向").replace("concerns","intention"),21,41,FEEDBACK))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.values.rating").value(5))
                .andExpect(jsonPath("$.data.values.concerns").value("保留顾虑"));
        mvc.perform(signed("GET",endpoint,"",21,41,grants)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.editability.canConfirm").value(false));
        var legacy=new java.util.HashMap<>(initial);legacy.put("liked","旧字段不可新写");
        mvc.perform(signed("POST",path(OWN),command("temp-old",legacy),21,41,WRITES)).andExpect(status().isBadRequest());
        mvc.perform(signed("POST",endpoint,feedback("temp-old",3,"旧字段不可新写").replace("concerns","liked"),21,41,FEEDBACK))
                .andExpect(status().isBadRequest());
        feedbackClock.set(Instant.parse("2026-12-31T16:00:00Z"));
        String sibling=feedbackPath(OWN,trip,12);
        mvc.perform(signed("GET",sibling,"",21,41,grants)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.editability.sealed").value(true));
        mvc.perform(signed("POST",sibling,feedback("temp-sealed",0,"禁止修改"),21,41,FEEDBACK))
                .andExpect(status().isConflict());
        assertThat(data(mvc.perform(signed("POST",endpoint,second,21,41,FEEDBACK)).andExpect(status().isOk()).andReturn())).isEqualTo(saved);
        assertThat(count("trip")).isOne();assertThat(count("item")).isEqualTo(2);assertThat(count("feedback")).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT rating FROM customer_temporary_actual_viewing_item WHERE trip_id=? AND listing_id=11",Integer.class,trip)).isEqualTo(2);
    }

    private static String lifecyclePath(String buyer,String trip,long listing){
        return path(buyer)+"/"+trip+"/items/"+listing+"/lifecycle/v1";
    }

    private String lifecycleCorrection(String key,long version,Instant occurred,long listingVersion,String reason) throws Exception {
        return json.writeValueAsString(Map.of("requestId",key,"expectedVersion",version,"occurredAt",occurred.toString(),
                "expectedListingVersion",listingVersion,"reason",reason));
    }

    @Test
    void temporaryLifecycleRequiresExactListingVersionAndRetainsOriginalAndSealedNotes() throws Exception {
        feedbackClock.set(Instant.parse("2026-12-28T12:00:00Z"));
        String original=command("temp-life",item(11,5,EARLIER),item(12,6,EARLIER));
        var registered=data(mvc.perform(signed("POST",path(OWN),original,21,41,WRITES)).andExpect(status().isOk()).andReturn());
        String trip=registered.path("tripId").asText(), life=lifecyclePath(OWN,trip,11);
        var grants=List.of(CustomerActualViewingService.READ,WRITE,TEMP,"listing.read");
        mvc.perform(signed("GET",life,"",21,41,grants)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.canCorrect").value(true)).andExpect(jsonPath("$.data.verifiedListingVersion").value("5"));
        String change=lifecycleCorrection("tmp-correct",0,EARLIER.plusSeconds(3600),7,"最新房源版核实修正");
        // 由现行房源签名校验拒绝过期版本，而不是以旧实看版本永久限制更正。
        source=(request,envelope,auth)->accepted(request,7);
        mvc.perform(signed("POST",life+"/time-correction",lifecycleCorrection("stale-listing",0,EARLIER.plusSeconds(3600),5,"陈旧房源版"),21,41,WRITES))
                .andExpect(status().isServiceUnavailable());
        mvc.perform(signed("POST",life+"/time-correction",change,21,41,List.of(WRITE,TEMP))).andExpect(status().isForbidden());
        mvc.perform(signed("POST",life+"/time-correction",change,22,42,WRITES)).andExpect(status().isForbidden());
        var accepted=data(mvc.perform(signed("POST",life+"/time-correction",change,21,41,WRITES)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.buyerRef").value(OWN)).andExpect(jsonPath("$.data.version").value(1)).andReturn());
        assertThat(accepted.path("recordedAt")).isEqualTo(registered.path("recordedAt"));
        assertThat(data(mvc.perform(signed("POST",path(OWN),original,21,41,WRITES)).andExpect(status().isOk()).andReturn())).isEqualTo(registered);
        mvc.perform(signed("GET",path(OWN)+"/"+trip,"",21,41,READS)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].occurredAt").value(EARLIER.toString()))
                .andExpect(jsonPath("$.data.items[0].effectiveOccurredAt").value(EARLIER.plusSeconds(3600).toString()));
        feedbackClock.set(Instant.parse("2026-12-31T16:00:00Z"));
        source=(request,envelope,auth)->{throw new IllegalStateException("旧回执不得再调房源");};
        assertThat(data(mvc.perform(signed("POST",life+"/time-correction",change,21,41,WRITES)).andExpect(status().isOk()).andReturn())).isEqualTo(accepted);
        String issue=json.writeValueAsString(Map.of("requestId","tmp-problem","expectedVersion",1,"reason","合成问题说明"));
        mvc.perform(signed("POST",life+"/problem-notes",issue,21,41,List.of(WRITE,TEMP))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.version").value(1));
        mvc.perform(signed("POST",life+"/time-correction",lifecycleCorrection("after-seal",1,EARLIER.plusSeconds(7200),7,"不得新改"),21,41,WRITES))
                .andExpect(status().isConflict());
        mvc.perform(signed("GET",life+"/history","",22,42,READS)).andExpect(status().isForbidden());
        mvc.perform(signed("GET",life+"/history","",21,41,READS)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(2));
        assertThat(count("trip")).isOne();assertThat(count("item")).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_viewing_lifecycle_event",Integer.class)).isEqualTo(2);
    }

    @Test
    void simultaneousFeedbackForSameTemporaryItemAcceptsOneVersion() throws Exception {
        var registered = data(mvc.perform(signed("POST", path(OWN), command("race-trip", item(11, 5, EARLIER)),
                21, 41, WRITES)).andExpect(status().isOk()).andReturn());
        String item = feedbackPath(OWN, registered.path("tripId").asText(), 11);
        var barrier = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var results = new java.util.ArrayList<java.util.concurrent.Future<Integer>>();
            for (String request : List.of("left", "right")) {
                results.add(pool.submit(() -> {
                    var http = signed("POST", item, feedback(request, 0, request), 21, 41, FEEDBACK);
                    barrier.await(5, TimeUnit.SECONDS);
                    return mvc.perform(http).andReturn().getResponse().getStatus();
                }));
            }
            assertThat(List.of(results.get(0).get(10, TimeUnit.SECONDS), results.get(1).get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 409);
            assertThat(count("feedback")).isOne();
        } finally {
            pool.shutdownNow();
        }
    }

    private static com.fasterxml.jackson.databind.JsonNode withoutEditability(com.fasterxml.jackson.databind.JsonNode current) {
        var copy=(com.fasterxml.jackson.databind.node.ObjectNode)current.deepCopy();
        copy.remove("editability");
        return copy;
    }

    private static String feedbackPath(String buyer, String trip, long listing) {
        return path(buyer) + "/" + trip + "/items/" + listing + "/feedback/v1";
    }

    private String feedback(String request, long version, String concerns) throws Exception {
        return json.writeValueAsString(Map.of("requestId", request, "expectedVersion", version,
                "confirmed", true, "concerns", concerns));
    }

    @Test
    void temporarySigningDayAndAnomalyKeepFactsWithoutCountingTheAnomalyOrRewritingHistory() throws Exception {
        Instant occurred = Instant.parse("2026-11-30T15:59:59.999Z");
        var old = data(mvc.perform(signed("POST", path(OWN), command("old-no-class", item(12, 5, occurred)),
                21, 41, WRITES)).andExpect(status().isOk()).andReturn());
        String oldTrip = old.path("tripId").asText();
        jdbc.update("UPDATE customer_temporary_actual_viewing_item SET business_count_eligible=NULL WHERE trip_id=?", oldTrip);
        source = (request, envelope, auth) -> new com.bkanent.common.rpc.ListingActualViewingRpcService.Result(1,
                request.requestId(), request.listingId(), request.expectedListingVersion(), request.occurredMs(),
                request.listingId() == 11
                        ? ListingActualViewingRpcService.Disposition.SIGNING_APPROVAL_DAY
                        : ListingActualViewingRpcService.Disposition.AFTER_SIGNING_APPROVAL_DAY_ANOMALY);
        mvc.perform(signed("POST", path(OWN), command("no-reason", item(12, 5, occurred)), 21, 41, WRITES))
                .andExpect(status().isBadRequest());
        assertThat(count("trip")).isOne();
        var anomaly = new java.util.HashMap<>(item(12, 5, occurred.plusMillis(1)));
        anomaly.put("anomalyReason", "合成误按预约到场");
        String report = command("qualified-vs-abnormal", item(11, 5, occurred), anomaly);
        var saved = data(mvc.perform(signed("POST", path(OWN), report, 21, 41, WRITES))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].businessCountEligible").value(true))
                .andExpect(jsonPath("$.data.items[1].businessCountEligible").value(false))
                .andExpect(jsonPath("$.data.items[1].anomalyReason").value("合成误按预约到场")).andReturn());
        source = (request, envelope, auth) -> { throw new IllegalStateException("精确回放不访问 Listing"); };
        assertThat(data(mvc.perform(signed("POST", path(OWN), report, 21, 41, WRITES))
                .andExpect(status().isOk()).andReturn())).isEqualTo(saved);
        assertThat(data(mvc.perform(signed("GET", path(OWN) + "/" + saved.path("tripId").asText(), "", 21, 41, READS))
                .andExpect(status().isOk()).andReturn())).isEqualTo(saved);
        mvc.perform(signed("GET", path(OWN) + "/" + saved.path("tripId").asText(), "", 22, 42, READS))
                .andExpect(status().isForbidden());
        mvc.perform(signed("POST", path(OWN), report.replace("合成误按预约到场", "不同理由"), 21, 41, WRITES))
                .andExpect(status().isConflict());
        var historical = data(mvc.perform(signed("GET", path(OWN) + "/" + oldTrip, "", 21, 41, READS))
                .andExpect(status().isOk()).andReturn());
        assertThat(historical.at("/items/0/businessCountEligible").isNull()).isTrue();
        assertThat(historical.at("/items/0/timeBasis")).isEqualTo(old.at("/items/0/timeBasis"));
        String view = feedbackPath(OWN, saved.path("tripId").asText(), 12);
        var classified = data(mvc.perform(signed("GET", view, "", 21, 41, READS))
                .andExpect(status().isOk()).andReturn()).path("viewingContext");
        assertThat(classified.path("businessMonth").asText()).isEqualTo("2026-12");
        assertThat(classified.path("businessCountEligible").asBoolean()).isFalse();
        assertThat(classified.path("anomalyReason").asText()).isEqualTo("合成误按预约到场");
        var confirmed = data(mvc.perform(signed("POST", view, feedback("temporary-anomaly-feedback", 0, "临客反馈"),
                21, 41, FEEDBACK)).andExpect(status().isOk()).andReturn());
        assertThat(confirmed.path("viewingContext")).isEqualTo(classified);
        var oldFeedback = data(mvc.perform(signed("GET", feedbackPath(OWN, oldTrip, 12), "", 21, 41, READS))
                .andExpect(status().isOk()).andReturn()).path("viewingContext");
        assertThat(oldFeedback.path("businessMonth").asText()).isEqualTo("2026-11");
        assertThat(oldFeedback.path("businessCountEligible").isNull()).isTrue();
        mvc.perform(signed("GET", view, "", 22, 42, READS)).andExpect(status().isForbidden());
        assertThat(count("trip")).isEqualTo(2);
        assertThat(count("item")).isEqualTo(3);
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "actualViewingDubboRehearsal", matches = "true")
    void temporaryBuyerUsesNativeListingSourceWithoutFormalProfileOrInquiry(
            @org.junit.jupiter.api.io.TempDir Path work) throws Exception {
        feedbackClock.set(Instant.now());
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
                    123, 41, WRITES)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.items[1].timeBasis").value("SIGNING_APPROVAL_DAY"));
            assertThat(count("trip")).isEqualTo(2);
            assertThat(authority.step("transfer", "transferred")).isOne();
            String form = command("late-entry", item(11, 5, early));
            var recorded = mvc.perform(signed("POST", path(OWN), form, 123, 41, WRITES))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].timeBasis").value("BEFORE_SIGNING_APPROVAL"))
                    .andReturn();
            String trip = data(recorded).path("tripId").asText();
            mvc.perform(signed("POST",lifecyclePath(OWN,trip,11)+"/time-correction",
                    lifecycleCorrection("native-temp-life",0,early.minusMillis(10),5,"真实临客Dubbo复核"),123,41,WRITES))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.version").value(1));
            authority.stop();
            assertThat(data(mvc.perform(signed("POST", path(OWN), form, 123, 41, WRITES))
                    .andExpect(status().isOk()).andReturn())).isEqualTo(data(recorded));
            var currentActual=data(mvc.perform(signed("GET",path(OWN)+"/"+trip,"",123,41,READS))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].effectiveOccurredAt").value(early.minusMillis(10).toString())).andReturn());
            assertThat(currentActual.at("/items/0/occurredAt")).isEqualTo(data(recorded).at("/items/0/occurredAt"));
            String item = feedbackPath(OWN, trip, 11);
            var feedback = data(mvc.perform(signed("POST", item, feedback("historical-feedback", 0, "kept"),
                    123, 41, FEEDBACK)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.version").value(1)).andReturn());
            assertThat(feedback.path("occurredAt")).isEqualTo(data(recorded).at("/items/0/occurredAt"));
            assertThat(withoutEditability(data(mvc.perform(signed("GET", item, "", 123, 41, READS))
                    .andExpect(status().isOk()).andReturn()))).isEqualTo(withoutEditability(feedback));
            mvc.perform(signed("GET", item + "/history", "", 123, 41, READS))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].version").value(1))
                    .andExpect(jsonPath("$.data.items[1].version").value(0));
            assertThat(count("trip")).isEqualTo(3);
        }
        System.out.println("TEMPORARY_ACTUAL_VIEWING_DUBBO_REHEARSAL_OK");
        System.out.println("TEMPORARY_VIEWING_FEEDBACK_DUBBO_REHEARSAL_OK");
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="actualViewingDubboRehearsal",matches="true")
    void nativeBeijingBoundaryRequiresReasonAndDoesNotCountAnomaly(@org.junit.jupiter.api.io.TempDir Path work) throws Exception {
        feedbackClock.set(Instant.now());
        jdbc.update("UPDATE customer_temporary_buyer_owner SET owner_user_id=123 WHERE buyer_ref=?",OWN);
        try(var authority=ActualViewingDubboRehearsal.startDirect(work,keys,SECRET)){
            source=authority.rpc();
            var cutoff=Instant.ofEpochMilli(authority.step("approve-at-beijing-boundary","boundary"));
            String precheck=path(OWN)+"/anomaly-precheck";
            mvc.perform(signed("POST",precheck,precheckBody(11,5,cutoff.minusMillis(1)),123,41,WRITES))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.timeBasis").value("SIGNING_APPROVAL_DAY"))
                .andExpect(jsonPath("$.data.businessCountEligible").value(true));
            mvc.perform(signed("POST",precheck,precheckBody(11,5,cutoff),123,41,WRITES))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.reasonStatus").value("REASON_REQUIRED"))
                .andExpect(jsonPath("$.data.timeBasis").value("AFTER_SIGNING_APPROVAL_DAY_ANOMALY"))
                .andExpect(jsonPath("$.data.businessCountEligible").value(false));
            mvc.perform(signed("POST",path(OWN),command("native-missing-reason",item(11,5,cutoff)),123,41,WRITES))
                .andExpect(status().isBadRequest());
            var abnormal=new java.util.HashMap<>(item(11,5,cutoff));abnormal.put("anomalyReason","合成北京次日误到场");
            String body=command("native-boundary-item",abnormal,item(12,5,cutoff));
            var receipt=data(mvc.perform(signed("POST",path(OWN),body,123,41,WRITES)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].timeBasis").value("AFTER_SIGNING_APPROVAL_DAY_ANOMALY"))
                .andExpect(jsonPath("$.data.items[0].businessCountEligible").value(false))
                .andExpect(jsonPath("$.data.items[1].timeBasis").value("ON_SALE_AT_CHECK"))
                .andExpect(jsonPath("$.data.items[1].businessCountEligible").value(true)).andReturn());
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_temporary_actual_viewing_item WHERE business_count_eligible=1",Long.class)).isOne();
            // 实际 Listing 原批准终止后，无复挂牌时同一版本也不得登记新的发生时点。
            var ended=Instant.ofEpochMilli(authority.step("terminate","terminated"));
            mvc.perform(signed("POST",precheck,precheckBody(11,5,ended),123,41,WRITES)).andExpect(status().isConflict());
            var forbidden=new java.util.HashMap<>(item(11,5,ended));forbidden.put("anomalyReason","不能绕过复挂牌");
            mvc.perform(signed("POST",path(OWN),command("native-unrestored",forbidden),123,41,WRITES))
                .andExpect(status().isConflict());
            assertThat(count("trip")).isOne();
            assertThat(authority.step("relist","relisted")).isEqualTo(7);
            mvc.perform(signed("POST",precheck,precheckBody(11,5,ended),123,41,WRITES)).andExpect(status().isConflict());
            mvc.perform(signed("POST",precheck,precheckBody(11,7,ended),123,41,WRITES)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.timeBasis").value("RELISTED_GAP_VIEWING"))
                .andExpect(jsonPath("$.data.businessCountEligible").value(true))
                .andExpect(jsonPath("$.data.reasonStatus").value("REASON_NOT_REQUIRED"));
            String late=command("native-gap-after-relist",item(11,7,ended));
            var accepted=data(mvc.perform(signed("POST",path(OWN),late,123,41,WRITES)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].timeBasis").value("RELISTED_GAP_VIEWING"))
                .andExpect(jsonPath("$.data.items[0].businessCountEligible").value(true))
                .andExpect(jsonPath("$.data.items[0].occurredAt").value(ended.toString())).andReturn());
            mvc.perform(signed("POST",precheck,precheckBody(11,7,cutoff),123,41,WRITES)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.timeBasis").value("AFTER_SIGNING_APPROVAL_DAY_ANOMALY"));
            assertThat(data(mvc.perform(signed("GET",path(OWN)+"/"+receipt.path("tripId").asText(),"",123,41,READS))
                .andExpect(status().isOk()).andReturn())).isEqualTo(receipt);
            authority.stop();
            assertThat(data(mvc.perform(signed("POST",path(OWN),body,123,41,WRITES)).andExpect(status().isOk()).andReturn())).isEqualTo(receipt);
            assertThat(data(mvc.perform(signed("POST",path(OWN),late,123,41,WRITES)).andExpect(status().isOk()).andReturn())).isEqualTo(accepted);
            assertThat(count("trip")).isEqualTo(2);
            assertThat(count("item")).isEqualTo(3);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_temporary_actual_viewing_item WHERE business_count_eligible=1",Long.class)).isEqualTo(2);
        }
        System.out.println("BEIJING_ACTUAL_VIEWING_DUBBO_REHEARSAL_OK");
    }

    private static ListingActualViewingRpcService.Result accepted(ListingDirectActualViewingCheckRequest request, long version) {
        return new ListingActualViewingRpcService.Result(1, request.requestId(), request.listingId(), version,
                request.occurredMs(), ListingActualViewingRpcService.Disposition.BEFORE_SIGNING_APPROVAL);
    }

    private String precheckBody(long listing, long revision, Instant occurred) throws Exception {
        // 使用十进制字符串避免浏览器丢失大整数。
        return json.writeValueAsString(Map.of("listingId", Long.toString(listing), "expectedListingVersion",
                Long.toString(revision), "occurredAt", occurred.toString()));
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
