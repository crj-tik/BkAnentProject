package com.bkanent.customer.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.ListingActualViewingRpcService;
import com.bkanent.customer.controller.CustomerActualViewingController;
import com.bkanent.customer.controller.CustomerActualViewingFeedbackController;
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
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.bkanent.customer.service.CustomerActualViewingFeedbackService.CONFIRM;
import static com.bkanent.customer.service.CustomerActualViewingService.READ;
import static com.bkanent.customer.service.CustomerActualViewingService.WRITE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class CustomerActualViewingTest {
    private static final String PATH = "/customers/9/actual-viewings";
    private static final String SERVICE = "customer-service";
    private final ObjectMapper mapper = new ObjectMapper();
    private EmbeddedDatabase database;
    private JdbcTemplate jdbc;
    private KeyPair keys;
    private MockMvc mvc;
    private StudioViewingHumanTestSupport studioHuman;
    private final ViewingFeedbackTestClock feedbackClock = new ViewingFeedbackTestClock();
    private volatile ListingActualViewingRpcService listingSource;
    private static final String KEY = "customer-read-current";
    private static final String SECRET = "only-for-the-customer-viewing-rpc-test";
    private final java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();

    static void viewingTimeBasisFixture(javax.sql.DataSource db) throws Exception {
        Path path = Path.of("sql/migrations/20261214_customer_actual_viewing_time_basis.sql");
        if (!Files.isRegularFile(path)) path = Path.of("..").resolve(path);
        // H2 不接受 MySQL 的原子多动作 ALTER，夹具逐步执行相同约束。
        String sql = Files.readString(path)
                .replace(",\n    ADD COLUMN", ";\nALTER TABLE customer_actual_viewing_item ADD COLUMN")
                .replace(",\n    ADD CONSTRAINT", ";\nALTER TABLE customer_actual_viewing_item ADD CONSTRAINT");
        new ResourceDatabasePopulator(new org.springframework.core.io.ByteArrayResource(
                sql.getBytes(java.nio.charset.StandardCharsets.UTF_8))).execute(db);
    }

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
        for (String file : List.of("20261209_customer_actual_viewing.sql", "20261210_customer_actual_viewing_feedback.sql")) {
            Path migration = Path.of("sql/migrations", file);
            if (!Files.isRegularFile(migration)) migration = Path.of("..").resolve(migration);
            new ResourceDatabasePopulator(new FileSystemResource(migration)).execute(database);
        }
        viewingTimeBasisFixture(database);
        ViewingFeedbackFieldsFixture.install(database);
        jdbc.update("INSERT INTO customer_profile VALUES (9,'CUSTOMER',21,41,0),(10,'CUSTOMER',21,41,0)");
        jdbc.update("""
                INSERT INTO customer_listing_inquiry VALUES
                  (111,9,77,21,41,0,'CONFIRMED',CURRENT_TIMESTAMP,'3'),
                  (112,9,88,21,41,0,'CONFIRMED',CURRENT_TIMESTAMP,'6'),
                  (113,9,99,22,42,0,'CONFIRMED',CURRENT_TIMESTAMP,'2'),
                  (114,9,77,21,41,0,'CONFIRMED',CURRENT_TIMESTAMP,'4'),
                  (115,9,98,21,41,0,'NEEDS_RECHECK',CURRENT_TIMESTAMP,'9')
                """);
        var client = new ListingActualViewingClient(KEY, SECRET);
        listingSource = (request, envelope, auth) -> result(request, request.listingId());
        org.springframework.test.util.ReflectionTestUtils.setField(client, "listings", (ListingActualViewingRpcService)
                (request, envelope, auth) -> {
                    calls.incrementAndGet();
                    assertThat(org.springframework.transaction.support.TransactionSynchronizationManager
                            .isActualTransactionActive()).isFalse();
                    RagRequestSigner.verify(envelope, RagCanonicalHash.requestHash(request), "listing-master-service",
                            RagOperation.READ, request.requestId(), null,
                            new RagSigningKey(KEY, SERVICE, null, java.util.Set.of(RagOperation.READ),
                                    SECRET.getBytes(java.nio.charset.StandardCharsets.UTF_8)), Instant.now());
                    assertThat(request.authorizationEvidenceHash()).isEqualTo(AuthzCanonicalHash.signedResponseHash(auth));
                    assertThat(auth.context().audience()).isEqualTo(SERVICE);
                    assertThat(auth.context().runId()).isNull();
                    assertThat(envelope.actorId()).isEqualTo("21");
                    return listingSource.check(request, envelope, auth);
                });
        var manager = new JdbcTransactionManager(database);
        var proxy = new ProxyFactory(new CustomerActualViewingService(jdbc, client, manager, org.mockito.Mockito.mock(ViewingRegistrationMonthPolicy.class)));
        proxy.addAdvice(new TransactionInterceptor(manager, new AnnotationTransactionAttributeSource()));
        var lifecycle = new ViewingLifecycleService(jdbc,(CustomerActualViewingService)proxy.getProxy(),client,null,manager,feedbackClock);
        var feedback = new ProxyFactory(new CustomerActualViewingFeedbackService(jdbc,feedbackClock));
        feedback.addAdvice(new TransactionInterceptor(manager, new AnnotationTransactionAttributeSource()));
        keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        studioHuman=new StudioViewingHumanTestSupport(keys,(CustomerActualViewingService)proxy.getProxy(),null,(CustomerActualViewingFeedbackService)feedback.getProxy());
        var filter = new AuthzIngressFilter("/customers", SERVICE, AuthzContract.MAX_BODY_BYTES,
                Map.of("f", ServiceIdentityCrypto.encodePublicKey(keys.getPublic())));
        mvc = MockMvcBuilders.standaloneSetup(new CustomerActualViewingController((CustomerActualViewingService) proxy.getProxy()),
                        new CustomerActualViewingFeedbackController((CustomerActualViewingFeedbackService) feedback.getProxy()),
                        new com.bkanent.customer.controller.ViewingLifecycleController(lifecycle))
                .setMessageConverters(new org.springframework.http.converter.json.MappingJackson2HttpMessageConverter(
                        new ObjectMapper().findAndRegisterModules().disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)))
                .setControllerAdvice(new AuthzRestExceptionHandler()).addFilters(filter).build();
    }

    @AfterEach
    void tearDown() {
        if (database != null) database.shutdown();
    }

    @Test
    void studioFormalActualAndFeedbackRequireOwnExactOriginalRequestReceipts()throws Exception{
        var ref=new com.bkanent.common.viewing.StudioViewingHuman.Ref(com.bkanent.common.viewing.StudioViewingHuman.Mode.ACTUAL,
            com.bkanent.common.viewing.StudioViewingHuman.Source.FORMAL,"9","111",0);
        String key="v3-actual-"+"a".repeat(64),feedbackKey="v3-feedback-"+"b".repeat(64);
        var rights=List.of(READ,WRITE,CONFIRM);
        var pending=studioHuman.read(ref,null,null,null,null,21,41,rights);
        assertThat(pending.listingId()).isEqualTo(77);assertThat(pending.sourceVersion()).isEqualTo("3");
        assertThat(pending.receiptId()).isNull();assertThat(pending.occurredAtMs()).isNull();
        var saved=data(mvc.perform(signed("POST",PATH,payload(key,"111"),21,41,WRITE)).andExpect(status().isOk()).andReturn());
        var same=studioHuman.read(ref,null,77L,"3",key,21,41,rights);
        assertThat(same.receiptId()).isEqualTo(saved.path("tripId").asText());
        assertThat(same.occurredAtMs()).isEqualTo(Instant.parse("2026-12-01T09:00:00Z").toEpochMilli());
        assertThat(studioHuman.read(ref,null,77L,"3","v3-actual-"+"c".repeat(64),21,41,rights).receiptId()).isNull();
        var different=new com.bkanent.common.viewing.StudioViewingHuman.Ref(ref.mode(),ref.source(),"9","112",0);
        org.junit.jupiter.api.Assertions.assertThrows(RagException.class,()->studioHuman.read(different,null,88L,"4",key,21,41,rights));
        org.junit.jupiter.api.Assertions.assertThrows(RagException.class,()->studioHuman.read(ref,null,77L,"3",key,22,42,rights));
        var feedback=new com.bkanent.common.viewing.StudioViewingHuman.Ref(com.bkanent.common.viewing.StudioViewingHuman.Mode.FEEDBACK,ref.source(),"9",same.receiptId(),77);
        var before=studioHuman.read(feedback,0L,null,null,null,21,41,rights);
        assertThat(before.canSubmit()).isTrue();assertThat(before.receiptId()).isNull();
        var posted=data(mvc.perform(signed("POST",feedbackPath(same.receiptId(),77),feedback(feedbackKey,0,"本人实际顾虑"),21,41,CONFIRM))
            .andExpect(status().isOk()).andReturn());
        var confirmed=studioHuman.read(feedback,0L,77L,"0",feedbackKey,21,41,rights);
        assertThat(confirmed.receiptId()).isEqualTo(posted.path("revisionId").asText());assertThat(confirmed.receiptVersion()).isEqualTo(1L);
        org.junit.jupiter.api.Assertions.assertThrows(RagException.class,()->studioHuman.read(feedback,0L,77L,"0","v3-feedback-"+"c".repeat(64),21,41,rights));
        org.junit.jupiter.api.Assertions.assertThrows(RagException.class,()->studioHuman.read(feedback,0L,77L,"0",feedbackKey,21,41,List.of(CONFIRM)));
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
    void registrationRatingIsOptionalIntegerAndBoundToExactReceipt() throws Exception {
        String original = payload("rating-registration","111,112");
        String rated = original.replaceFirst("\"inquiryId\":111","\"rating\":5,\"inquiryId\":111");
        var first = data(mvc.perform(signed("POST", PATH, rated, 21, 41, WRITE))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].rating").value(5))
                .andExpect(jsonPath("$.data.items[1].rating").doesNotExist()).andReturn());
        assertThat(data(mvc.perform(signed("POST", PATH, rated, 21, 41, WRITE))
                .andExpect(status().isOk()).andReturn())).isEqualTo(first);
        mvc.perform(signed("POST", PATH, rated.replace("\"rating\":5","\"rating\":1"), 21, 41, WRITE))
                .andExpect(status().isConflict());
        for (String bad : List.of("0","6","1.5","\"4\"","true")) {
            mvc.perform(signed("POST", PATH, rated.replace("rating-registration","rating-invalid")
                    .replace("\"rating\":5","\"rating\":"+bad), 21, 41, WRITE)).andExpect(status().isBadRequest());
        }
        assertThat(count("trip")).isOne();
        assertThat(count("item")).isEqualTo(2);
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

    @Test
    void actualTimeMustPassEveryPropertyAndExactReplayDoesNotNeedListing() throws Exception {
        long cutoff = Instant.parse("2026-12-01T09:00:00Z").toEpochMilli();
        listingSource = (request, envelope, auth) -> {
            if (request.listingId() == 88 && request.occurredMs() >= cutoff) {
                throw new RagException(RagErrorCode.SOURCE_VERSION_CONFLICT);
            }
            return result(request, request.listingId());
        };
        mvc.perform(signed("POST", PATH, payload("cutoff", "111,112"), 21, 41, WRITE))
                .andExpect(status().isConflict());
        assertThat(count("trip")).isZero();
        assertThat(count("item")).isZero();
        String actual = payload("older", "111,112").replace("09:00:00Z", "08:59:59.999Z");
        String trip = id(mvc.perform(signed("POST", PATH, actual, 21, 41, WRITE))
                .andExpect(status().isOk()).andReturn());
        int originalCalls = calls.get();
        listingSource = (request, envelope, auth) -> { throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE); };
        assertThat(id(mvc.perform(signed("POST", PATH, actual, 21, 41, WRITE))
                .andExpect(status().isOk()).andReturn())).isEqualTo(trip);
        assertThat(calls.get()).isEqualTo(originalCalls);
        mvc.perform(signed("POST", PATH, payload("new-during-outage", "111"), 21, 41, WRITE))
                .andExpect(status().isServiceUnavailable());
        assertThat(count("trip")).isOne();
        assertThat(count("item")).isEqualTo(2);
    }

    @Test
    void anomalyPrecheckUsesExactOwnInquiryAndDoesNotReplaceWriteTimePolicy() throws Exception {
        String endpoint = PATH + "/anomaly-precheck";
        var occurred = Instant.parse("2026-11-30T16:00:00Z");
        String body = "{\"inquiryId\":111,\"occurredAt\":\"" + occurred + "\"}";
        mvc.perform(signed("POST", endpoint, body, 21, 41, READ)).andExpect(status().isForbidden());
        mvc.perform(signed("POST", endpoint, body, 22, 42, WRITE)).andExpect(status().isForbidden());
        for (String inquiry : List.of("113", "115")) {
            mvc.perform(signed("POST", endpoint, body.replace("111", inquiry), 21, 41, WRITE))
                    .andExpect(status().isForbidden());
        }
        mvc.perform(signed("POST", endpoint, body.replace(occurred.toString(), "2099-01-01T00:00:00Z"),
                21, 41, WRITE)).andExpect(status().isBadRequest());
        assertThat(calls.get()).isZero();
        var precheck = data(mvc.perform(signed("POST", endpoint, body, 21, 41, WRITE)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store")).andReturn());
        assertThat(precheck.size()).isEqualTo(3);
        assertThat(precheck.path("timeBasis").asText()).isEqualTo("BEFORE_SIGNING_APPROVAL");
        assertThat(precheck.path("businessCountEligible").asBoolean()).isTrue();
        assertThat(precheck.path("reasonStatus").asText()).isEqualTo("REASON_NOT_REQUIRED");
        listingSource = (request, envelope, auth) -> {
            assertThat(request.listingId()).isEqualTo(77);
            assertThat(request.occurredMs()).isIn(occurred.toEpochMilli(), occurred.toEpochMilli() - 1);
            var basis = request.occurredMs() < occurred.toEpochMilli()
                    ? ListingActualViewingRpcService.Disposition.SIGNING_APPROVAL_DAY
                    : ListingActualViewingRpcService.Disposition.AFTER_SIGNING_APPROVAL_DAY_ANOMALY;
            return new ListingActualViewingRpcService.Result(1, request.requestId(), request.listingId(), 99, request.occurredMs(), basis);
        };
        // 北京次日零点和前一毫秒使用各自确切观察，不接受前端补造时间分类。
        mvc.perform(signed("POST", endpoint, body.replace(occurred.toString(), occurred.minusMillis(1).toString()),
                21, 41, WRITE)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reasonStatus").value("REASON_NOT_REQUIRED"))
                .andExpect(jsonPath("$.data.timeBasis").value("SIGNING_APPROVAL_DAY"))
                .andExpect(jsonPath("$.data.businessCountEligible").value(true));
        // 预检后批准事实变化时，正式写入仍拒绝缺说明，且没有任何既存写入。
        mvc.perform(signed("POST", PATH, timed("fresh-policy", occurred, "111"), 21, 41, WRITE))
                .andExpect(status().isBadRequest());
        mvc.perform(signed("POST", endpoint, body, 21, 41, WRITE)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reasonStatus").value("REASON_REQUIRED"))
                .andExpect(jsonPath("$.data.timeBasis").value("AFTER_SIGNING_APPROVAL_DAY_ANOMALY"))
                .andExpect(jsonPath("$.data.businessCountEligible").value(false));
        // 已终止但尚未真正复挂牌的实际发生时点，预检和新写均不能转成一般/异常登记。
        listingSource = (request, envelope, auth) -> { throw new RagException(RagErrorCode.SOURCE_VERSION_CONFLICT); };
        mvc.perform(signed("POST", endpoint, body, 21, 41, WRITE)).andExpect(status().isConflict());
        mvc.perform(signed("POST", PATH, timed("unrestored-new-view", occurred, "111"), 21, 41, WRITE))
                .andExpect(status().isConflict());
        assertThat(count("trip")).isZero();
        listingSource = (request, envelope, auth) -> { throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE); };
        mvc.perform(signed("POST", endpoint, body, 21, 41, WRITE)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reasonStatus").value("UNDETERMINED"));
        mvc.perform(signed("POST", PATH, timed("unknown-not-authorized", occurred, "111"), 21, 41, WRITE))
                .andExpect(status().isServiceUnavailable());
        listingSource = (request, envelope, auth) -> {
            jdbc.update("UPDATE customer_listing_inquiry SET checked_listing_version='old-result' WHERE id=111");
            return result(request, request.listingId());
        };
        mvc.perform(signed("POST", endpoint, body, 21, 41, WRITE)).andExpect(status().isConflict());
        listingSource = (request, envelope, auth) -> {
            jdbc.update("UPDATE customer_profile SET owner_user_id=22 WHERE id=9");
            return result(request, request.listingId());
        };
        mvc.perform(signed("POST", endpoint, body, 21, 41, WRITE)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.data.reasonStatus").doesNotExist());
        assertThat(count("trip")).isZero();
        assertThat(count("item")).isZero();
    }

    @Test
    void relistedGapPreservesActualDateAndCountOnSignedWriteAndReplay() throws Exception {
        var at=Instant.parse("2026-12-01T09:00:00Z");
        listingSource=(request,envelope,auth)->new ListingActualViewingRpcService.Result(1,request.requestId(),
            request.listingId(),7,request.occurredMs(),ListingActualViewingRpcService.Disposition.RELISTED_GAP_VIEWING);
        var body=timed("formal-gap-after-relist",at,"111");
        var prior=data(mvc.perform(signed("POST",PATH,body,21,41,WRITE)).andExpect(status().isOk())
            .andExpect(jsonPath("$.data.items[0].timeBasis").value("RELISTED_GAP_VIEWING"))
            .andExpect(jsonPath("$.data.items[0].businessCountEligible").value(true))
            .andExpect(jsonPath("$.data.items[0].occurredAt").value(at.toString())).andReturn());
        listingSource=(r,e,a)->{throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);};
        assertThat(data(mvc.perform(signed("POST",PATH,body,21,41,WRITE)).andExpect(status().isOk()).andReturn())).isEqualTo(prior);
        assertThat(count("trip")).isOne();
        assertThat(count("item")).isOne();
    }

    @Test
    void classifiedActualViewingWithAnomalyReasonRemainsDurableAndReplayable() throws Exception {
        listingSource = (request, envelope, auth) -> new ListingActualViewingRpcService.Result(1, request.requestId(),
                request.listingId(), 99, request.occurredMs(), request.listingId() == 77
                    ? ListingActualViewingRpcService.Disposition.SIGNING_APPROVAL_DAY
                    : ListingActualViewingRpcService.Disposition.AFTER_SIGNING_APPROVAL_DAY_ANOMALY);
        Instant occurred = Instant.parse("2026-11-30T15:59:59.999Z");
        String noReason = timed("missing-anomaly-reason", occurred, "112");
        mvc.perform(signed("POST", PATH, noReason, 21, 41, WRITE)).andExpect(status().isBadRequest());
        assertThat(count("trip")).isZero();
        String body = """
                {"requestId":"same-and-following-day","items":[{"inquiryId":111,"occurredAt":"%s"},
                    {"inquiryId":112,"occurredAt":"%s","anomalyReason":"隔离测试：误按原行程到场"}]}
                """.formatted(occurred, occurred.plusMillis(1));
        var initial = mvc.perform(signed("POST", PATH, body, 21, 41, WRITE)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].timeBasis").value("SIGNING_APPROVAL_DAY"))
                .andExpect(jsonPath("$.data.items[0].businessCountEligible").value(true))
                .andExpect(jsonPath("$.data.items[1].timeBasis").value("AFTER_SIGNING_APPROVAL_DAY_ANOMALY"))
                .andExpect(jsonPath("$.data.items[1].businessCountEligible").value(false))
                .andExpect(jsonPath("$.data.items[1].anomalyReason").value("隔离测试：误按原行程到场")).andReturn();
        var id = id(initial);
        listingSource = (request, envelope, auth) -> { throw new IllegalStateException("回放不得访问房源服务"); };
        assertThat(data(mvc.perform(signed("POST", PATH, body, 21, 41, WRITE))
                .andExpect(status().isOk()).andReturn())).isEqualTo(data(initial));
        assertThat(data(mvc.perform(signed("GET", PATH + "/" + id, "", 21, 41, READ))
                .andExpect(status().isOk()).andReturn())).isEqualTo(data(initial));
        mvc.perform(signed("POST", PATH, body.replace("误按原行程到场", "不同原因"), 21, 41, WRITE))
                .andExpect(status().isConflict());
        var sameDay = data(mvc.perform(signed("GET", feedbackPath(id, 77), "", 21, 41, READ))
                .andExpect(status().isOk()).andReturn()).path("viewingContext");
        assertThat(sameDay.path("businessMonth").asText()).isEqualTo("2026-11");
        assertThat(sameDay.path("businessCountEligible").asBoolean()).isTrue();
        String anomalyFeedback = feedbackPath(id, 88);
        var abnormal = data(mvc.perform(signed("GET", anomalyFeedback, "", 21, 41, READ))
                .andExpect(status().isOk()).andReturn()).path("viewingContext");
        assertThat(abnormal.path("businessMonth").asText()).isEqualTo("2026-12");
        assertThat(abnormal.path("timeBasis").asText()).isEqualTo("AFTER_SIGNING_APPROVAL_DAY_ANOMALY");
        assertThat(abnormal.path("businessCountEligible").asBoolean()).isFalse();
        assertThat(abnormal.path("anomalyReason").asText()).isEqualTo("隔离测试：误按原行程到场");
        var confirmed = data(mvc.perform(signed("POST", anomalyFeedback, feedback("formal-anomaly-feedback", 0, "合成反馈"),
                21, 41, CONFIRM)).andExpect(status().isOk()).andReturn());
        assertThat(confirmed.path("version").asLong()).isEqualTo(1);
        assertThat(confirmed.path("viewingContext")).isEqualTo(abnormal);
        var history = data(mvc.perform(signed("GET", anomalyFeedback + "/history", "", 21, 41, READ))
                .andExpect(status().isOk()).andReturn()).path("items");
        assertThat(history.size()).isEqualTo(2);
        assertThat(history.get(0).path("viewingContext")).isEqualTo(abnormal);
        assertThat(history.get(1).path("viewingContext")).isEqualTo(abnormal);
        mvc.perform(signed("GET", anomalyFeedback, "", 22, 42, READ)).andExpect(status().isForbidden());
        assertThat(count("trip")).isOne();
        assertThat(count("item")).isEqualTo(2);
    }

    @Test
    void changedInquiryOrWrongRpcReceiptNeverPersistsAViewing() throws Exception {
        listingSource = (request, envelope, auth) -> result(request, request.listingId() + 1);
        mvc.perform(signed("POST", PATH, payload("wrong-property", "111"), 21, 41, WRITE))
                .andExpect(status().isServiceUnavailable());
        listingSource = (request, envelope, auth) -> {
            jdbc.update("UPDATE customer_listing_inquiry SET checked_listing_version='4' WHERE id=111");
            return result(request, request.listingId());
        };
        mvc.perform(signed("POST", PATH, payload("source-amended", "111"), 21, 41, WRITE))
                .andExpect(status().isConflict());
        assertThat(count("trip")).isZero();
        assertThat(count("item")).isZero();
    }

    @Test
    void confirmedFeedbackReadsLatestButOriginalAndExactReplayNeverChange() throws Exception {
        String registered = payload("feedback-trip", "111,112");
        var initial = data(mvc.perform(signed("POST", PATH, registered, 21, 41, WRITE))
                .andExpect(status().isOk()).andReturn());
        String trip = initial.path("tripId").asText();
        String item = feedbackPath(trip, 77);
        mvc.perform(signed("GET", item, "", 21, 41, READ))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.version").value(0))
                .andExpect(jsonPath("$.data.values.intention").value("considering"))
                .andExpect(jsonPath("$.data.confirmedByUserId").doesNotExist());
        String command = feedback("first", 0, "likes the light");
        int checkCalls = calls.get();
        var first = data(mvc.perform(signed("POST", item, command, 21, 41, CONFIRM))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.version").value(1))
                .andExpect(jsonPath("$.data.confirmedByUserId").value(21))
                .andExpect(jsonPath("$.data.values.concerns").value("likes the light"))
                .andExpect(jsonPath("$.data.values.nextStep").doesNotExist())
                .andExpect(jsonPath("$.data.values.intention").value("considering")).andReturn());
        assertThat(first.path("occurredAt")).isEqualTo(initial.at("/items/0/occurredAt"));
        var second = data(mvc.perform(signed("POST", item, feedback("second", 1, "  ").replace("\"concerns\":\"  \"","\"rating\":4"), 21, 41, CONFIRM))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.version").value(2))
                .andExpect(jsonPath("$.data.values.concerns").value("likes the light"))
                .andExpect(jsonPath("$.data.values.rating").value(4)).andReturn());
        assertThat(first.path("revisionId").asText()).isNotEqualTo(second.path("revisionId").asText());
        assertThat(withoutEditability(data(mvc.perform(signed("GET", item, "", 21, 41, READ))
                .andExpect(status().isOk()).andReturn()))).isEqualTo(withoutEditability(second));
        assertThat(data(mvc.perform(signed("POST", item, command, 21, 41, CONFIRM))
                .andExpect(status().isOk()).andReturn())).isEqualTo(first);
        assertThat(data(mvc.perform(signed("POST", PATH, registered, 21, 41, WRITE))
                .andExpect(status().isOk()).andReturn())).isEqualTo(initial);
        mvc.perform(signed("POST", item, feedback("first", 0, "changed"), 21, 41, CONFIRM))
                .andExpect(status().isConflict());
        mvc.perform(signed("POST", feedbackPath(trip, 88), command, 21, 41, CONFIRM))
                .andExpect(status().isConflict());
        assertThat(calls.get()).isEqualTo(checkCalls);
        assertThat(count("trip")).isOne();
        assertThat(count("item")).isEqualTo(2);
        assertThat(count("feedback")).isEqualTo(2);
    }

    @Test
    void feedbackHistoryUsesStableExclusivePagesAndRepeatsAuthorization() throws Exception {
        var trip = data(mvc.perform(signed("POST", PATH, payload("version-history", "111,112"), 21, 41, WRITE))
                .andExpect(status().isOk()).andReturn());
        String id = trip.path("tripId").asText();
        String item = feedbackPath(id, 77);
        String history = item + "/history";
        for (int i = 0; i < 2; i++) {
            mvc.perform(signed("POST", item, i==0?feedback("history-0",0,"revision 0"):feedback("history-1",1,"changed intention").replace("concerns","intention"), 21, 41, CONFIRM))
                    .andExpect(status().isOk());
        }
        var first = data(mvc.perform(signed("GET", history + "?limit=1", "", 21, 41, READ))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.items[0].version").value(2))
                .andExpect(jsonPath("$.data.items[0].confirmedByUserId").value(21)).andReturn());
        assertThat(first.path("recordedAt")).isEqualTo(trip.path("recordedAt"));
        assertThat(first.path("recordedByUserId").asLong()).isEqualTo(21);
        mvc.perform(signed("POST", item, feedback("newer",2,"later revision").replace("\"concerns\":\"later revision\"","\"rating\":3"), 21, 41, CONFIRM))
                .andExpect(status().isOk());
        String before = first.path("nextBefore").asText();
        var second = data(mvc.perform(signed("GET", history + "?limit=1&before=" + before, "", 21, 41, READ))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].version").value(1))
                .andExpect(jsonPath("$.data.items[0].values.concerns").value("revision 0")).andReturn());
        mvc.perform(signed("GET", history + "?limit=1&before=" + second.path("nextBefore").asText(), "", 21, 41, READ))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].version").value(0))
                .andExpect(jsonPath("$.data.items[0].values.intention").value("considering"))
                .andExpect(jsonPath("$.data.items[0].confirmedByUserId").doesNotExist())
                .andExpect(jsonPath("$.data.nextBefore").doesNotExist());
        mvc.perform(signed("GET", feedbackPath(id, 88) + "/history?before=" + before, "", 21, 41, READ))
                .andExpect(status().isBadRequest());
        mvc.perform(signed("GET", history + "?limit=26", "", 21, 41, READ)).andExpect(status().isBadRequest());
        jdbc.update("UPDATE customer_profile SET owner_user_id=22 WHERE id=9");
        mvc.perform(signed("GET", history + "?before=" + before, "", 21, 41, READ)).andExpect(status().isForbidden());
        mvc.perform(signed("GET", history, "", 22, 41, READ)).andExpect(status().isForbidden());
        assertThat(count("feedback")).isEqualTo(3);
    }

    @Test
    void threeIndependentFeedbackOpportunitiesAndBeijingMonthSealUseExactReceipt() throws Exception {
        // 原登记星级已给出，但每个字段仍有一次真正修改的机会。
        String registered=payload("three-fields","111,112").replaceFirst("\"inquiryId\":111","\"rating\":3,\"inquiryId\":111");
        String trip=id(mvc.perform(signed("POST",PATH,registered,21,41,WRITE)).andExpect(status().isOk()).andReturn());
        String item=feedbackPath(trip,77);
        var scope=List.of(READ,CONFIRM);
        mvc.perform(CustomerSignedHttpFixture.signed(keys,"GET",item,"",21,41,scope))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.editability.ratingAvailable").value(true))
                .andExpect(jsonPath("$.data.editability.intentionAvailable").value(true))
                .andExpect(jsonPath("$.data.editability.concernsAvailable").value(true))
                .andExpect(jsonPath("$.data.editability.likedAvailable").value(false));
        String first=feedback("rating-once",0,"four").replace("\"concerns\":\"four\"","\"rating\":4");
        var receipt=data(mvc.perform(signed("POST",item,first,21,41,CONFIRM)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.values.rating").value(4))
                .andExpect(jsonPath("$.data.values.intention").value("considering")).andReturn());
        mvc.perform(signed("POST",item,first.replace("rating-once","two-fields").replace("\"expectedVersion\":0","\"expectedVersion\":1")
                .replace("\"rating\":4","\"rating\":5,\"concerns\":\"合成顾虑\""),21,41,CONFIRM))
                .andExpect(status().isConflict());
        mvc.perform(signed("POST",item,feedback("null-does-not-clear",1," "),21,41,CONFIRM))
                .andExpect(status().isConflict());
        assertThat(count("feedback")).isOne();
        mvc.perform(CustomerSignedHttpFixture.signed(keys,"GET",item,"",21,41,scope)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.editability.ratingAvailable").value(false))
                .andExpect(jsonPath("$.data.editability.concernsAvailable").value(true));
        mvc.perform(signed("POST",item,feedback("new-intention",1,"confirmed intent").replace("concerns","intention"),21,41,CONFIRM))
                .andExpect(status().isOk());
        mvc.perform(signed("POST",item,feedback("new-concern",2,"合成顾虑"),21,41,CONFIRM))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.values.rating").value(4))
                .andExpect(jsonPath("$.data.values.intention").value("confirmed intent"));
        mvc.perform(CustomerSignedHttpFixture.signed(keys,"GET",item,"",21,41,scope)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.editability.canConfirm").value(false));
        // 同一行程另一套、不同真实复看仍分别具机会。
        String other=feedbackPath(trip,88);
        mvc.perform(CustomerSignedHttpFixture.signed(keys,"GET",other,"",21,41,scope)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.editability.concernsAvailable").value(true));
        // 北京月底前可补、月界一过即封，只读原收据仍可重放。
        feedbackClock.set(Instant.parse("2026-12-31T15:59:59.999Z"));
        String otherRequest=feedback("last-minute",0,"合成另房说明");
        var prior=data(mvc.perform(signed("POST",other,otherRequest,21,41,CONFIRM)).andExpect(status().isOk()).andReturn());
        feedbackClock.moveAfterNextRead(Instant.parse("2026-12-31T16:00:00Z"));
        mvc.perform(signed("POST",other,feedback("cross-at-save",1,"跨午夜的确认").replace("concerns","intention"),21,41,CONFIRM))
                .andExpect(status().isConflict());
        mvc.perform(CustomerSignedHttpFixture.signed(keys,"GET",other,"",21,41,scope)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.editability.sealed").value(true))
                .andExpect(jsonPath("$.data.editability.ratingAvailable").value(false));
        mvc.perform(signed("POST",other,feedback("after-seal",1,"changed").replace("concerns","intention"),21,41,CONFIRM))
                .andExpect(status().isConflict());
        assertThat(data(mvc.perform(signed("POST",other,otherRequest,21,41,CONFIRM)).andExpect(status().isOk()).andReturn())).isEqualTo(prior);
        assertThat(data(mvc.perform(signed("POST",item,first,21,41,CONFIRM)).andExpect(status().isOk()).andReturn())).isEqualTo(receipt);
        assertThat(count("trip")).isOne();assertThat(count("item")).isEqualTo(2);assertThat(count("feedback")).isEqualTo(4);
        assertThat(jdbc.queryForObject("SELECT rating FROM customer_actual_viewing_item WHERE trip_id=? AND listing_id=77",Integer.class,trip)).isEqualTo(3);
    }

    @Test
    void previousFullSnapshotConsumesChangedFieldAndLegacyTextStaysReadOnly() throws Exception {
        String registered=payload("legacy-original","111");
        String trip=id(mvc.perform(signed("POST",PATH,registered,21,41,WRITE)).andExpect(status().isOk()).andReturn());
        String item=feedbackPath(trip,77);
        // 合成旧版本完整快照，保留原始 liked、nextStep 与旧键，不在迁移中猜评价或重写历史。
        jdbc.update("UPDATE customer_actual_viewing_item SET liked='旧喜欢',next_step='旧下一步' WHERE trip_id=?",trip);
        String oldRevision=java.util.UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO customer_actual_viewing_feedback(revision_id,trip_id,listing_id,feedback_version,
                  confirmed_by_user_id,broker_id,confirmed_ms,request_id,intention,liked,concerns,next_step)
                VALUES (?,?,77,1,21,41,1000,'legacy-receipt','旧版意向','旧喜欢','旧顾虑','旧下一步')
                """,oldRevision,trip);
        String legacy="{\"requestId\":\"legacy-receipt\",\"expectedVersion\":0,\"confirmed\":true,\"intention\":\"旧版意向\",\"liked\":\"旧喜欢\",\"concerns\":\"旧顾虑\",\"nextStep\":\"旧下一步\"}";
        mvc.perform(signed("POST",item,legacy,21,41,CONFIRM)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.revisionId").value(oldRevision));
        mvc.perform(signed("POST",item,legacy.replace("legacy-receipt","new-legacy").replace("\"expectedVersion\":0","\"expectedVersion\":1"),21,41,CONFIRM))
                .andExpect(status().isBadRequest());
        mvc.perform(signed("POST",PATH,registered.replace("legacy-original","fresh-legacy").replace("\"inquiryId\":111","\"inquiryId\":111,\"nextStep\":\"非法旧写\""),21,41,WRITE))
                .andExpect(status().isBadRequest());
        var scope=List.of(READ,CONFIRM);
        mvc.perform(CustomerSignedHttpFixture.signed(keys,"GET",item,"",21,41,scope)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.editability.ratingAvailable").value(true))
                .andExpect(jsonPath("$.data.editability.intentionAvailable").value(false))
                .andExpect(jsonPath("$.data.editability.concernsAvailable").value(false));
        mvc.perform(signed("POST",item,feedback("second-intention",1,"try").replace("concerns","intention"),21,41,CONFIRM))
                .andExpect(status().isConflict());
        var rated=feedback("legacy-new-rating",1,"rate").replace("\"concerns\":\"rate\"","\"rating\":5");
        mvc.perform(signed("POST",item,rated,21,41,CONFIRM)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.values.rating").value(5))
                .andExpect(jsonPath("$.data.values.liked").value("旧喜欢"))
                .andExpect(jsonPath("$.data.values.nextStep").value("旧下一步"))
                .andExpect(jsonPath("$.data.values.intention").value("旧版意向"));
        assertThat(count("feedback")).isEqualTo(2);assertThat(count("trip")).isOne();
    }

    private static String lifecyclePath(String trip,long listing) {
        return PATH+"/"+trip+"/items/"+listing+"/lifecycle/v1";
    }

    private static String correction(String id,long version,String time,String reason) {
        return """
            {"requestId":"%s","expectedVersion":%d,"occurredAt":"%s","reason":"%s"}
            """.formatted(id,version,time,reason);
    }

    @Test
    void lifecycleCorrectionSealsAtBeijingMonthAndPreservesOriginalReceipt() throws Exception {
        feedbackClock.set(Instant.parse("2026-12-28T12:00:00Z"));
        String original=payload("lifecycle-register","111,112");
        var registered=data(mvc.perform(signed("POST",PATH,original,21,41,WRITE)).andExpect(status().isOk()).andReturn());
        String trip=registered.path("tripId").asText(), life=lifecyclePath(trip,77), sibling=lifecyclePath(trip,88);
        var grants=List.of(READ,WRITE);
        var initial=data(mvc.perform(CustomerSignedHttpFixture.signed(keys,"GET",life,"",21,41,grants))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.canCorrect").value(true))
                .andExpect(jsonPath("$.data.canAnnotate").value(false)).andReturn());
        mvc.perform(signed("GET",life,"",21,41,READ)).andExpect(status().isOk()).andExpect(jsonPath("$.data.canCorrect").value(false));
        String changed=correction("correct-once",0,"2026-12-02T09:00:00Z","合成日期修正");
        for(var permission:List.of(READ,CONFIRM))mvc.perform(signed("POST",life+"/time-correction",changed,21,41,permission)).andExpect(status().isForbidden());
        mvc.perform(signed("POST",life+"/time-correction",changed,22,41,WRITE)).andExpect(status().isForbidden());
        mvc.perform(signed("POST",life+"/time-correction",correction("wrong-month",0,"2026-11-30T15:00:00Z","跨月不得直接补正"),21,41,WRITE))
                .andExpect(status().isConflict());
        var first=data(mvc.perform(signed("POST",life+"/time-correction",changed,21,41,WRITE)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.version").value(1)).andExpect(jsonPath("$.data.kind").value("TIME_CORRECTION"))
                .andExpect(jsonPath("$.data.previousOccurredAt").value("2026-12-01T09:00:00Z")).andReturn());
        assertThat(first.path("recordedAt")).isEqualTo(registered.path("recordedAt"));
        assertThat(data(mvc.perform(signed("POST",PATH,original,21,41,WRITE)).andExpect(status().isOk()).andReturn())).isEqualTo(registered);
        assertThat(data(mvc.perform(signed("POST",life+"/time-correction",changed,21,41,WRITE)).andExpect(status().isOk()).andReturn())).isEqualTo(first);
        mvc.perform(signed("POST",life+"/time-correction",changed.replace("合成日期修正","异内容"),21,41,WRITE)).andExpect(status().isConflict());
        mvc.perform(signed("POST",life+"/time-correction",changed.replace("correct-once","stale-time"),21,41,WRITE)).andExpect(status().isConflict());
        mvc.perform(signed("GET",PATH+"/"+trip,"",21,41,READ)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].occurredAt").value("2026-12-01T09:00:00Z"))
                .andExpect(jsonPath("$.data.items[0].effectiveOccurredAt").value("2026-12-02T09:00:00Z"))
                .andExpect(jsonPath("$.data.items[1].effectiveOccurredAt").doesNotExist());
        mvc.perform(signed("GET",sibling,"",21,41,READ)).andExpect(status().isOk()).andExpect(jsonPath("$.data.version").value(0));
        // 现有权威 Listing 分类切换成次日异常时，须明确实际原因且有效统计资格随新证据改变。
        listingSource=(request,envelope,auth)->new ListingActualViewingRpcService.Result(1,request.requestId(),request.listingId(),99,
                request.occurredMs(),ListingActualViewingRpcService.Disposition.AFTER_SIGNING_APPROVAL_DAY_ANOMALY);
        String anomaly=correction("correct-anomaly",1,"2026-12-03T09:00:00Z","核对实际发生日期");
        mvc.perform(signed("POST",life+"/time-correction",anomaly,21,41,WRITE)).andExpect(status().isBadRequest());
        String classified=anomaly.replace("\"reason\":","\"anomalyReason\":\"合成次日到场\",\"reason\":");
        var second=data(mvc.perform(signed("POST",life+"/time-correction",classified,21,41,WRITE)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.businessCountEligible").value(false))
                .andExpect(jsonPath("$.data.timeBasis").value("AFTER_SIGNING_APPROVAL_DAY_ANOMALY")).andReturn());
        assertThat(second.path("version").asLong()).isEqualTo(2);
        mvc.perform(signed("GET",life,"",21,41,READ)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.originalOccurredAt").value("2026-12-01T09:00:00Z"))
                .andExpect(jsonPath("$.data.occurredAt").value("2026-12-03T09:00:00Z"));
        // Listing 返回前跨北京自然月，最终持锁复核失败，不会创建第3份修订。
        feedbackClock.set(Instant.parse("2026-12-31T15:59:59.999Z"));
        listingSource=(request,envelope,auth)->{
            feedbackClock.set(Instant.parse("2026-12-31T16:00:00Z"));
            return result(request,request.listingId());
        };
        mvc.perform(signed("POST",life+"/time-correction",correction("cross-in-proof",2,"2026-12-04T09:00:00Z","跨界复核"),21,41,WRITE))
                .andExpect(status().isConflict());
        mvc.perform(CustomerSignedHttpFixture.signed(keys,"GET",life,"",21,41,grants)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sealed").value(true)).andExpect(jsonPath("$.data.canCorrect").value(false))
                .andExpect(jsonPath("$.data.canAnnotate").value(true));
        String note="{\"requestId\":\"sealed-note\",\"expectedVersion\":2,\"reason\":\"发现合成问题仅留说明\"}";
        var noted=data(mvc.perform(signed("POST",life+"/problem-notes",note,21,41,WRITE)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.kind").value("PROBLEM_NOTE")).andExpect(jsonPath("$.data.version").value(2)).andReturn());
        assertThat(data(mvc.perform(signed("POST",life+"/problem-notes",note,21,41,WRITE)).andExpect(status().isOk()).andReturn())).isEqualTo(noted);
        assertThat(data(mvc.perform(signed("POST",life+"/time-correction",changed,21,41,WRITE)).andExpect(status().isOk()).andReturn())).isEqualTo(first);
        mvc.perform(signed("POST",life+"/time-correction",correction("sealed-change",2,"2026-12-04T09:00:00Z","过月不准"),21,41,WRITE)).andExpect(status().isConflict());
        mvc.perform(signed("DELETE",life,"",21,41,WRITE)).andExpect(status().isMethodNotAllowed());
        mvc.perform(signed("POST",feedbackPath(trip,77),feedback("sealed-time-feedback",0,"不能改封存反馈"),21,41,CONFIRM)).andExpect(status().isConflict());
        var page=data(mvc.perform(signed("GET",life+"/history?limit=2","",21,41,READ)).andExpect(status().isOk()).andReturn());
        assertThat(page.at("/items/0")).isEqualTo(noted);assertThat(page.at("/items/1")).isEqualTo(second);
        mvc.perform(signed("GET",sibling+"/history?before="+page.path("nextBefore").asText(),"",21,41,READ)).andExpect(status().isBadRequest());
        assertThat(data(mvc.perform(signed("GET",life+"/history?before="+page.path("nextBefore").asText(),"",21,41,READ)).andExpect(status().isOk()).andReturn()).at("/items/0")).isEqualTo(first);
        assertThat(count("trip")).isOne();assertThat(count("item")).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_viewing_lifecycle_event",Integer.class)).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT occurred_ms FROM customer_actual_viewing_item WHERE trip_id=? AND listing_id=77",Long.class,trip))
                .isEqualTo(Instant.parse("2026-12-01T09:00:00Z").toEpochMilli());
        jdbc.update("UPDATE customer_profile SET owner_user_id=22 WHERE id=9");
        mvc.perform(signed("GET",life+"/history","",21,41,READ)).andExpect(status().isForbidden());
        mvc.perform(signed("POST",life+"/problem-notes",note,21,41,WRITE)).andExpect(status().isForbidden());
    }

    @Test
    void lifecycleConcurrentTimeCorrectionsCannotBothRebaseSameItem() throws Exception {
        feedbackClock.set(Instant.parse("2026-12-28T12:00:00Z"));
        String trip=id(mvc.perform(signed("POST",PATH,payload("correction-race","111"),21,41,WRITE)).andExpect(status().isOk()).andReturn());
        String life=lifecyclePath(trip,77);
        var gate=new CyclicBarrier(2);
        listingSource=(request,envelope,auth)->{
            try {gate.await(5,TimeUnit.SECONDS);}catch(Exception e){throw new IllegalStateException(e);}
            return result(request,request.listingId());
        };
        var pool=Executors.newFixedThreadPool(2);
        try {
            var jobs=new java.util.ArrayList<java.util.concurrent.Future<Integer>>();
            for(int i=0;i<2;i++) {
                final int candidate=i;
                jobs.add(pool.submit(()->mvc.perform(signed("POST",life+"/time-correction",
                        correction("time-race-"+candidate,0,"2026-12-0"+(candidate+2)+"T09:00:00Z","竞争修订"),
                        21,41,WRITE)).andReturn().getResponse().getStatus()));
            }
            assertThat(List.of(jobs.get(0).get(10,TimeUnit.SECONDS),jobs.get(1).get(10,TimeUnit.SECONDS))).containsExactlyInAnyOrder(200,409);
        }finally{pool.shutdownNow();}
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_viewing_lifecycle_event",Integer.class)).isOne();
    }

    @Test
    void feedbackNeedsExplicitConfirmationExactOwnershipAndDedicatedGrant() throws Exception {
        String trip = id(mvc.perform(signed("POST", PATH, payload("ownership-trip", "111"), 21, 41, WRITE))
                .andExpect(status().isOk()).andReturn());
        String item = feedbackPath(trip, 77);
        String command = feedback("ownership", 0, "one");
        for (var grant : List.of(READ, WRITE)) {
            mvc.perform(signed("POST", item, command, 21, 41, grant)).andExpect(status().isForbidden());
        }
        mvc.perform(signed("GET", item, "", 21, 41, CONFIRM)).andExpect(status().isForbidden());
        mvc.perform(signed("POST", item, command, 22, 41, CONFIRM)).andExpect(status().isForbidden());
        mvc.perform(signed("POST", item, command, 21, 42, CONFIRM)).andExpect(status().isForbidden());
        mvc.perform(signed("POST", item.replace("/customers/9/", "/customers/10/"), command, 21, 41, CONFIRM))
                .andExpect(status().isForbidden());
        mvc.perform(signed("POST", feedbackPath(trip, 99), command, 21, 41, CONFIRM)).andExpect(status().isForbidden());
        mvc.perform(signed("POST", item, command.replace("true", "false"), 21, 41, CONFIRM)).andExpect(status().isBadRequest());
        mvc.perform(signed("POST", item, command.replace("\"expectedVersion\":0,", ""), 21, 41, CONFIRM))
                .andExpect(status().isBadRequest());
        assertThat(count("feedback")).isZero();
        mvc.perform(signed("POST", item, command, 21, 41, CONFIRM)).andExpect(status().isOk());
        jdbc.update("UPDATE customer_profile SET owner_user_id=22 WHERE id=9");
        mvc.perform(signed("POST", item, command, 21, 41, CONFIRM)).andExpect(status().isForbidden());
        mvc.perform(signed("GET", item, "", 21, 41, READ)).andExpect(status().isForbidden());
        mvc.perform(signed("GET", item, "", 22, 41, READ)).andExpect(status().isForbidden());
        assertThat(count("feedback")).isOne();
    }

    @Test
    void competingFeedbackVersionsHaveOneWinner() throws Exception {
        String trip = id(mvc.perform(signed("POST", PATH, payload("competing-trip", "111"), 21, 41, WRITE))
                .andExpect(status().isOk()).andReturn());
        String item = feedbackPath(trip, 77);
        var pool = Executors.newFixedThreadPool(2);
        var barrier = new CyclicBarrier(2);
        try {
            var attempts = new java.util.ArrayList<java.util.concurrent.Future<MvcResult>>();
            for (String request : List.of("candidate-a", "candidate-b")) {
                attempts.add(pool.submit(() -> {
                    var http = signed("POST", item, feedback(request, 0, request), 21, 41, CONFIRM);
                    barrier.await(5, TimeUnit.SECONDS);
                    return mvc.perform(http).andReturn();
                }));
            }
            var a = attempts.get(0).get(10, TimeUnit.SECONDS);
            var b = attempts.get(1).get(10, TimeUnit.SECONDS);
            assertThat(List.of(a.getResponse().getStatus(), b.getResponse().getStatus())).containsExactlyInAnyOrder(200, 409);
            var winner = a.getResponse().getStatus() == 200 ? a : b;
            assertThat(withoutEditability(data(mvc.perform(signed("GET", item, "", 21, 41, READ))
                    .andExpect(status().isOk()).andReturn()))).isEqualTo(withoutEditability(data(winner)));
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

    private static String feedbackPath(String tripId, long listingId) {
        return PATH + "/" + tripId + "/items/" + listingId + "/feedback/v1";
    }

    private static String feedback(String request, long version, String concerns) {
        return """
                {"requestId":"%s","expectedVersion":%d,"confirmed":true,"concerns":"%s"}
                """.formatted(request, version, concerns);
    }

    private static ListingActualViewingRpcService.Result result(ListingActualViewingCheckRequest request, long id) {
        return new ListingActualViewingRpcService.Result(1, request.requestId(), id, 99, request.occurredMs(),
                ListingActualViewingRpcService.Disposition.BEFORE_SIGNING_APPROVAL);
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "actualViewingDubboRehearsal", matches = "true")
    void signedCustomerWritesTravelAcrossNativeDubboAndObserveSigningAndTransfer(
            @org.junit.jupiter.api.io.TempDir Path work) throws Exception {
        feedbackClock.set(Instant.now());
        jdbc.update("UPDATE customer_listing_inquiry SET listing_id=11 WHERE id=111");
        jdbc.update("UPDATE customer_listing_inquiry SET listing_id=12 WHERE id=112");
        try (var authority = ActualViewingDubboRehearsal.start(work, keys, SECRET)) {
            listingSource = authority.rpc();
            Instant earlier = Instant.now().minusSeconds(30).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
            String first = timed("before-approval", earlier, "111");
            var actual = mvc.perform(signed("POST", PATH, first, 21, 41, WRITE))
                    .andExpect(status().isOk()).andReturn();
            String firstId = id(actual);
            var facts = data(actual);
            assertThat(data(mvc.perform(signed("GET", PATH + "/" + firstId, "", 21, 41, READ))
                    .andExpect(status().isOk()).andReturn())).isEqualTo(facts);
            long listing = facts.at("/items/0/listingId").asLong();
            long occurredMs = jdbc.queryForObject(
                    "SELECT occurred_ms FROM customer_actual_viewing_item WHERE trip_id=? AND listing_id=?",
                    Long.class, firstId, listing);
            assertThat(occurredMs).isEqualTo(earlier.toEpochMilli());
            String signingStart = "start-signing:" + facts.path("buyerId").asLong() + ":" + listing + ":" + occurredMs;
            var signingId = authority.receipt(signingStart, "started");
            Instant approved = Instant.ofEpochMilli(authority.step("approve", "approved"));
            assertThat(approved).isAfter(earlier);
            mvc.perform(signed("POST", PATH, timed("at-approval", approved, "112,111"), 21, 41, WRITE))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.items[1].timeBasis").value("SIGNING_APPROVAL_DAY"));
            assertThat(count("trip")).isEqualTo(2);
            assertThat(count("item")).isEqualTo(3);
            var completionId = authority.receipt("transfer", "transferred");
            assertThat(completionId).isNotEqualTo(signingId).isNotEqualTo(java.util.UUID.fromString(firstId));

            String historical = timed("historical", earlier.minusSeconds(5), "111,112");
            var saved = mvc.perform(signed("POST", PATH, historical, 21, 41, WRITE)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.items[0].listingId").value(11))
                    .andExpect(jsonPath("$.data.items[1].listingId").value(12)).andReturn();
            String historicalId = id(saved);
            mvc.perform(signed("POST", PATH, timed("same-day-after-approval", approved, "111"), 21, 41, WRITE))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.items[0].businessCountEligible").value(true));
            assertThat(count("trip")).isEqualTo(4);
            assertThat(count("item")).isEqualTo(6);

            var another=lifecyclePath(firstId,11);
            mvc.perform(signed("POST",another+"/time-correction",
                    correction("native-formal-correction",0,earlier.minusMillis(10).toString(),"真实Dubbo复核"),21,41,WRITE))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.version").value(1));
            authority.stop();
            assertThat(id(mvc.perform(signed("POST", PATH, first, 21, 41, WRITE))
                    .andExpect(status().isOk()).andReturn())).isEqualTo(firstId);
            assertThat(id(mvc.perform(signed("POST", PATH, historical, 21, 41, WRITE))
                    .andExpect(status().isOk()).andReturn())).isEqualTo(historicalId);
            var reloaded = mvc.perform(signed("GET", PATH + "/" + historicalId, "", 21, 41, READ))
                    .andExpect(status().isOk()).andReturn();
            assertThat(data(reloaded)).isEqualTo(data(saved));
            String item = feedbackPath(historicalId, 11);
            var corrected = data(mvc.perform(signed("POST", item, feedback("historical-feedback", 0, "same viewing"),
                    21, 41, CONFIRM)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.version").value(1)).andReturn());
            assertThat(corrected.path("occurredAt")).isEqualTo(data(saved).at("/items/0/occurredAt"));
            assertThat(withoutEditability(data(mvc.perform(signed("GET", item, "", 21, 41, READ))
                    .andExpect(status().isOk()).andReturn()))).isEqualTo(withoutEditability(corrected));
            assertThat(count("feedback")).isOne();
            mvc.perform(signed("POST", PATH, timed("not-written-on-outage", earlier, "111"), 21, 41, WRITE))
                    .andExpect(status().isServiceUnavailable());
            assertThat(count("trip")).isEqualTo(4);
        }
        System.out.println("ACTUAL_VIEWING_DUBBO_REHEARSAL_OK");
    }

    private static String timed(String id, Instant occurred, String sources) {
        return payload(id, sources).replace("2026-12-01T09:00:00Z", occurred.toString());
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
        return CustomerSignedHttpFixture.signed(keys, method, url, body, actor, broker, grant);
    }
}
