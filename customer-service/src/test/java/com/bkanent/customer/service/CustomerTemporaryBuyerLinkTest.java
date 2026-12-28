package com.bkanent.customer.service;

import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzIngressFilter;
import com.bkanent.common.authz.AuthzRestExceptionHandler;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.customer.controller.CustomerIdentityAttestationController;
import com.bkanent.customer.controller.CustomerActualViewingTimelineController;
import com.bkanent.customer.controller.CustomerTemporaryBuyerController;
import com.bkanent.customer.controller.CustomerTemporaryBuyerLinkController;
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
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;

import java.time.Instant;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class CustomerTemporaryBuyerLinkTest {
    private static final String PHONE = "+447700900123";
    private static final String NAME = "Synthetic Person";
    private static final String DOCUMENT = syntheticDocument(111);
    private static final String OTHER_DOCUMENT = syntheticDocument(112);
    private static final String UNKNOWN_DOCUMENT = syntheticDocument(113);
    private static final String BASE = "/customers/temporary-buyers";
    private static final String LINK = CustomerTemporaryBuyerLinkService.LINK;
    private static final List<String> GRANTS = List.of(LINK, CustomerTemporaryBuyerService.READ);
    private final ObjectMapper json = new ObjectMapper();
    private EmbeddedDatabase db;
    private JdbcTemplate jdbc;
    private KeyPair keys;
    private MockMvc mvc;
    private String own;
    private String other;
    private final ViewingFeedbackTestClock lifecycleClock=new ViewingFeedbackTestClock();
    private static final String TIMELINE = "/customers/9/actual-viewing-timeline/v1";
    private static final List<String> TIMELINE_GRANTS = List.of(CustomerActualViewingService.READ, CustomerTemporaryBuyerService.READ);
    private static final String TRIP = "11111111-1111-4111-8111-111111111111";

    private com.bkanent.common.rpc.ListingAppointmentHistoryRpcService appointmentRpc;
    private ListingAppointmentHistoryClient listingClient;
    private static final String APPOINTMENT_SECRET = "synthetic-appointment-history-signed-key";
    @BeforeEach
    void setUp() throws Exception {
        db = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build();
        jdbc = new JdbcTemplate(db);
        jdbc.execute("SET MODE MySQL");
        jdbc.execute("""
                CREATE TABLE customer_profile(id BIGINT PRIMARY KEY,profile_type VARCHAR(32),name VARCHAR(128),
                    owner_user_id BIGINT,broker_id BIGINT,deleted INT,identity_revision BIGINT)
                """);
        jdbc.update("""
                INSERT INTO customer_profile VALUES
                (9,'CUSTOMER','Synthetic Person',21,41,0,0),(10,'CUSTOMER','Synthetic Person',22,42,0,0)
                """);
        // 本测试的独立合成正式角色及原公司证据；MySQL 真源由既有受管角色迁移及实际建档写入。
        jdbc.execute("""
                CREATE TABLE customer_profile_role(profile_id BIGINT,role_code VARCHAR(16),owner_user_id BIGINT,
                    broker_id BIGINT,role_version BIGINT,PRIMARY KEY(profile_id,role_code))
                """);
        jdbc.update("INSERT INTO customer_profile_role VALUES (9,'CUSTOMER',21,41,1),(10,'CUSTOMER',22,42,1)");
        for (String suffix : List.of("creation_origin", "original_store")) {
            Path migration = Path.of("sql/migrations/20261216_customer_profile_" + suffix + ".sql");
            if (!Files.isRegularFile(migration)) migration = Path.of("..").resolve(migration);
            new ResourceDatabasePopulator(new FileSystemResource(migration)).execute(db);
        }
        jdbc.update("""
                INSERT INTO customer_profile_creation_origin(profile_id,company_id,actor_user_id,responsible_broker_id,
                    initial_identity_revision,created_ms,ingress_binding_sha256,signed_scope_sha256) VALUES(9,50,21,41,0,1,?,?)
                """, "a".repeat(64), "b".repeat(64));
        for (String suffix : List.of("identity_attestation", "temporary_buyer", "actual_viewing", "temporary_actual_viewing", "temporary_buyer_link")) {
            Path migration = Path.of("sql/migrations/20261209_customer_" + suffix + ".sql");
            if (!Files.isRegularFile(migration)) migration = Path.of("..").resolve(migration);
            new ResourceDatabasePopulator(new FileSystemResource(migration)).execute(db);
        }
        for (String table : List.of("actual_viewing_feedback","temporary_actual_viewing_feedback")) {
            Path migration=Path.of("sql/migrations/20261210_customer_"+table+".sql");
            if(!Files.isRegularFile(migration)) migration=Path.of("..").resolve(migration);
            new ResourceDatabasePopulator(new FileSystemResource(migration)).execute(db);
        }
        CustomerActualViewingTest.viewingTimeBasisFixture(db);
        CustomerTemporaryActualViewingTest.temporaryViewingTimeBasisFixture(db);
        ViewingFeedbackFieldsFixture.install(db);
        // Real MySQL applies the version trigger; H2 exercises the consumers with the resulting revision values.
        jdbc.execute("""
                CREATE TABLE customer_identity_attestation_history(attestation_id CHAR(36) PRIMARY KEY,profile_id BIGINT,
                    profile_fingerprint BINARY(32),verified_by_user_id BIGINT,verified_at_ms BIGINT,superseded_at_ms BIGINT)
                """);
        var tx = new JdbcTransactionManager(db);
        var feedback = proxy(new CustomerActualViewingFeedbackService(jdbc,new ViewingFeedbackTestClock()),tx,CustomerActualViewingFeedbackService.class);
        byte[] random = new byte[32];
        new SecureRandom().nextBytes(random);
        String key = Base64.getEncoder().encodeToString(random);
        var temp = proxy(new CustomerTemporaryBuyerService(jdbc, key), tx, CustomerTemporaryBuyerService.class);
        var official = proxy(new CustomerIdentityAttestationService(jdbc, key), tx, CustomerIdentityAttestationService.class);
        var links = proxy(new CustomerTemporaryBuyerLinkService(jdbc, temp, official), tx, CustomerTemporaryBuyerLinkService.class);
        var timeline = proxy(new CustomerActualViewingTimelineService(jdbc), tx, CustomerActualViewingTimelineService.class);
        // The old history endpoint still uses its existing source and response schema.
        var ordinary = proxy(new CustomerActualViewingService(jdbc, new ListingActualViewingClient("", ""), tx, org.mockito.Mockito.mock(ViewingRegistrationMonthPolicy.class)),
                tx, CustomerActualViewingService.class);
        var direct=new ListingDirectActualViewingClient("customer-read-current",APPOINTMENT_SECRET);
        org.springframework.test.util.ReflectionTestUtils.setField(direct,"listings",(com.bkanent.common.rpc.ListingDirectActualViewingRpcService)
                (request,envelope,authorization)-> {
            assertThat(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return new com.bkanent.common.rpc.ListingActualViewingRpcService.Result(1,request.requestId(),request.listingId(),
                    request.expectedListingVersion(),request.occurredMs(),
                    com.bkanent.common.rpc.ListingActualViewingRpcService.Disposition.AFTER_SIGNING_APPROVAL_DAY_ANOMALY);
        });
        var lifecycle=new ViewingLifecycleService(jdbc,ordinary,null,direct,tx,lifecycleClock);
        listingClient = new ListingAppointmentHistoryClient("customer-read-current", APPOINTMENT_SECRET);
        appointmentRpc = org.mockito.Mockito.mock(com.bkanent.common.rpc.ListingAppointmentHistoryRpcService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(listingClient, "listings", appointmentRpc);
        keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var filter = new AuthzIngressFilter("/customers", "customer-service", AuthzContract.MAX_BODY_BYTES,
                Map.of("f", ServiceIdentityCrypto.encodePublicKey(keys.getPublic())));
        mvc = MockMvcBuilders.standaloneSetup(new CustomerTemporaryBuyerLinkController(links),
                        new CustomerTemporaryBuyerController(temp), new CustomerIdentityAttestationController(official),
                        new CustomerActualViewingTimelineController(timeline),
                        new com.bkanent.customer.controller.CustomerOwnViewingMonthController(new CustomerOwnViewingMonthService(jdbc)),
                        new com.bkanent.customer.controller.CustomerActualViewingFeedbackController(feedback),
                        new com.bkanent.customer.controller.CustomerTemporaryActualViewingFeedbackController(feedback),
                        new com.bkanent.customer.controller.CustomerArchivedAppointmentController(timeline, listingClient),
                        new com.bkanent.customer.controller.CustomerArchivedTimelineController(
                                new CustomerArchivedTimelineService(timeline, listingClient)),
                        new com.bkanent.customer.controller.CustomerActualViewingController(ordinary),
                        new com.bkanent.customer.controller.ViewingLifecycleController(lifecycle))
                .setControllerAdvice(new AuthzRestExceptionHandler()).addFilters(filter).build();
        own = temporary(21, 41, "register");
        other = temporary(22, 42, "register");
        attest(9, 21, 41, DOCUMENT);
        attest(10, 22, 42, OTHER_DOCUMENT);
        jdbc.update("INSERT INTO customer_temporary_actual_viewing_trip VALUES (?,?,?,?,?,?,?)",
                TRIP, own, 21, 41, "actual-trip", new byte[32], 100L);
        jdbc.update("""
                INSERT INTO customer_temporary_actual_viewing_item
                (trip_id,ordinal_no,listing_id,verified_listing_version,occurred_ms,time_basis)
                VALUES (?,1,11,5,90,'ON_SALE_AT_CHECK')
                """, TRIP);
    }

    @AfterEach
    void close() { if (db != null) db.shutdown(); }

    @Test
    void ownCurrentDocumentLinksSamePersonAndLeavesTripAndProfileUnchanged() throws Exception {
        var first = link(own, form("link", NAME, PHONE, DOCUMENT, true, true), 21, 41, GRANTS)
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.formalBuyerId").value(9)).andReturn();
        String receipt = first.getResponse().getContentAsString();
        assertThat(receipt).doesNotContain(PHONE, DOCUMENT, NAME, "identityAttestation", "identityRevision");
        String replay = link(own, form("link", " Synthetic  Person ", "+44 (7700) 900-123", DOCUMENT, true, true),
                21, 41, GRANTS).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(replay).isEqualTo(receipt);
        String secondPhone = "+447700900124"; // A second reserved synthetic number.
        String secondRef = temporary(21, 41, "second-contact", secondPhone);
        link(secondRef, form("link", NAME, secondPhone, DOCUMENT, true, true), 21, 41, GRANTS)
                .andExpect(status().isConflict());
        assertThat(count("customer_temporary_buyer_link")).isOne();
        assertThat(count("customer_temporary_buyer_link_receipt")).isOne();
        assertThat(count("customer_profile")).isEqualTo(2);
        assertThat(jdbc.queryForMap("""
                SELECT temporary_buyer_ref, owner_user_id, recorded_ms FROM customer_temporary_actual_viewing_trip WHERE trip_id=?
                """, TRIP).values()).containsExactly(own, 21L, 100L);
        assertThat(jdbc.queryForObject("SELECT occurred_ms FROM customer_temporary_actual_viewing_item WHERE trip_id=?", Long.class, TRIP))
                .isEqualTo(90L);
    }

    @Test
    void scopesRejectAndOtherBrokerDocumentIsIndistinguishableFromNoMatch() throws Exception {
        link(other, form("wrong-owner", NAME, PHONE, DOCUMENT, true, true), 21, 41, GRANTS)
                .andExpect(status().isForbidden());
        link(own, form("wrong-broker", NAME, PHONE, DOCUMENT, true, true), 21, 42, GRANTS)
                .andExpect(status().isForbidden());
        link(own, form("no-right", NAME, PHONE, DOCUMENT, true, true), 21, 41, List.of(CustomerTemporaryBuyerService.READ))
                .andExpect(status().isForbidden());
        link(own, form("not-checked", NAME, PHONE, DOCUMENT, false, true), 21, 41, GRANTS)
                .andExpect(status().isBadRequest());
        link(own, form("not-checked", NAME, PHONE, DOCUMENT, true, false), 21, 41, GRANTS)
                .andExpect(status().isBadRequest());
        link(own, form("same-phone-wrong-name", "Different Person", PHONE, DOCUMENT, true, true), 21, 41, GRANTS)
                .andExpect(status().isConflict());
        String inaccessible = link(own, form("other-doc", NAME, PHONE, OTHER_DOCUMENT, true, true), 21, 41, GRANTS)
                .andExpect(status().isConflict()).andReturn().getResponse().getContentAsString();
        String notFound = link(own, form("unknown-doc", NAME, PHONE, UNKNOWN_DOCUMENT, true, true), 21, 41, GRANTS)
                .andExpect(status().isConflict()).andReturn().getResponse().getContentAsString();
        assertThat(inaccessible).isEqualTo(notFound);
        jdbc.update("UPDATE customer_profile SET identity_revision=2 WHERE id=9");
        link(own, form("stale", NAME, PHONE, DOCUMENT, true, true), 21, 41, GRANTS).andExpect(status().isConflict());
        assertThat(count("customer_temporary_buyer_link")).isZero();
        assertThat(count("customer_temporary_buyer_link_receipt")).isZero();
    }

    @Test
    void concurrentFirstLinkCreatesOneReceiptAndIdentityChangeCannotRewriteOldLink() throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        var barrier = new CyclicBarrier(2);
        try {
            java.util.concurrent.Callable<String> click = () -> {
                var body = form("race", NAME, PHONE, DOCUMENT, true, true);
                barrier.await(5, TimeUnit.SECONDS);
                return link(own, body, 21, 41, GRANTS).andExpect(status().isOk()).andReturn()
                        .getResponse().getContentAsString();
            };
            var a = pool.submit(click);
            var b = pool.submit(click);
            assertThat(a.get(12, TimeUnit.SECONDS)).isEqualTo(b.get(12, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        jdbc.update("UPDATE customer_profile SET identity_revision=5 WHERE id=9");
        attest(9, 21, 41, DOCUMENT);
        link(own, form("race", NAME, PHONE, DOCUMENT, true, true), 21, 41, GRANTS).andExpect(status().isConflict());
        assertThat(count("customer_temporary_buyer_link")).isOne();
        assertThat(count("customer_temporary_buyer_link_receipt")).isOne();
        assertThat(jdbc.queryForObject("SELECT identity_revision FROM customer_temporary_buyer_link", Long.class)).isZero();
    }

    @Test
    void ownMonthCountsExactFactsNotArchiveCopiesAndKeepsUnknownSeparate() throws Exception {
        var asOf = java.time.Instant.parse("2026-12-01T00:00:00Z");
        long midnight = java.time.Instant.parse("2026-11-30T16:00:00Z").toEpochMilli();
        long next = java.time.Instant.parse("2026-12-31T16:00:00Z").toEpochMilli();
        formalTrip(TRIP, "official-month", 21, 41, next);
        String foreign = "88888888-8888-4888-8888-888888888888";
        formalTrip(foreign, "different-month", 22, 42, midnight);
        jdbc.update("UPDATE customer_actual_viewing_item SET occurred_ms=?,time_basis='RELISTED_GAP_VIEWING' WHERE trip_id=?", midnight, TRIP);
        jdbc.update("UPDATE customer_actual_viewing_item SET occurred_ms=?,time_basis='SIGNING_APPROVAL_DAY' WHERE trip_id=?", midnight, foreign);
        jdbc.update("UPDATE customer_temporary_actual_viewing_item SET occurred_ms=?,business_count_eligible=1,time_basis='RELISTED_GAP_VIEWING' WHERE trip_id=?", midnight, TRIP);
        jdbc.update("""
                INSERT INTO customer_actual_viewing_item
                   (trip_id,ordinal_no,listing_id,source_inquiry_id,checked_listing_version,occurred_ms,time_basis)
                VALUES (?,2,81,52,'9',?,'BEFORE_SIGNING_APPROVAL'),(?,3,82,52,'9',?,'SIGNING_APPROVAL_DAY'),
                       (?,4,83,52,'9',?,'SIGNING_APPROVAL_DAY'),(?,5,84,52,'9',?,NULL)
                """, TRIP, midnight, TRIP, midnight-1, TRIP, next, TRIP, midnight);
        jdbc.update("""
                INSERT INTO customer_temporary_actual_viewing_item
                   (trip_id,ordinal_no,listing_id,verified_listing_version,occurred_ms,time_basis,business_count_eligible,anomaly_reason)
                VALUES (?,2,83,9,?,'AFTER_SIGNING_APPROVAL_DAY_ANOMALY',0,'次日异常'),
                       (?,3,84,9,?,'ON_SALE_AT_CHECK',NULL,NULL)
                """, TRIP, midnight, TRIP, midnight);
        var monthly = new CustomerOwnViewingMonthService(jdbc);
        var expected = new CustomerOwnViewingMonthService.Summary("2026-12", asOf, 2, 3, 1, 2);
        assertThat(monthly.summarize(asOf,21,41)).isEqualTo(expected);
        // 固定12月→1月边界：两条12月间隙补登记不计入次年1月，1月仅自身原有效逐套。
        var january=monthly.summarize(Instant.parse("2027-01-01T02:00:00Z"),21,41);
        assertThat(january.eligibleListings()).isOne();
        assertThat(january.anomalyListings()).isZero();
        // 真实反馈写入、幂等回放不参与行程或逐套计数；无登记复制。
        String first="/customers/9/actual-viewings/"+TRIP+"/items/12/feedback/v1";
        String second="/customers/temporary-buyers/"+own+"/actual-viewings/"+TRIP+"/items/11/feedback/v1";
        String feedbackBody="{\"requestId\":\"count-independent\",\"expectedVersion\":0,\"confirmed\":true,\"rating\":3}";
        for (var endpoint:List.of(first,second)) {
            var permissions=endpoint.equals(first)?List.of(CustomerActualViewingFeedbackService.CONFIRM):
                    List.of(CustomerActualViewingFeedbackService.CONFIRM_TEMPORARY,CustomerTemporaryBuyerService.READ);
            String body=feedbackBody.replace("count-independent",endpoint.equals(first)?"count-formal":"count-temp");
            var result=mvc.perform(CustomerSignedHttpFixture.signed(keys,"POST",endpoint,body,21,41,permissions))
                    .andExpect(status().isOk()).andReturn();
            assertThat(json.readTree(mvc.perform(CustomerSignedHttpFixture.signed(keys,"POST",endpoint,body,21,41,permissions))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray()).path("data"))
                    .isEqualTo(json.readTree(result.getResponse().getContentAsByteArray()).path("data"));
        }
        assertThat(monthly.summarize(asOf,21,41)).isEqualTo(expected);
        link(own, form("own-summary-link",NAME,PHONE,DOCUMENT,true,true),21,41,GRANTS).andExpect(status().isOk());
        assertThat(monthly.summarize(asOf,21,41)).isEqualTo(expected);
        assertThat(monthly.summarize(asOf,21,42).eligibleListings()).isZero();
        String path = "/customers/actual-viewing-summary/mine/current-month/v1";
        read(path,21,41,List.of(CustomerActualViewingService.READ)).andExpect(status().isForbidden());
        read(path,21,41,List.of(CustomerTemporaryBuyerService.READ)).andExpect(status().isForbidden());
        read(path,21,41,TIMELINE_GRANTS).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control","no-store"))
                .andExpect(jsonPath("$.data.businessMonth").isString())
                .andExpect(jsonPath("$.data.eligibleTrips").isNumber())
                .andExpect(jsonPath("$.data.tripId").doesNotExist());
    }

    @Test
    void effectiveTimeChangesCurrentMonthOnceAndSealedNotesDoNotChangeContribution() throws Exception {
        Instant original=Instant.parse("2026-12-01T09:00:00Z");
        Instant corrected=Instant.parse("2026-12-02T09:00:00Z");
        Instant asOf=Instant.parse("2026-12-23T00:00:00Z");
        lifecycleClock.set(asOf);
        jdbc.update("""
                UPDATE customer_temporary_actual_viewing_item SET occurred_ms=?,business_count_eligible=1
                WHERE trip_id=? AND listing_id=11
                """,original.toEpochMilli(),TRIP);
        var monthly=new CustomerOwnViewingMonthService(jdbc);
        assertThat(monthly.summarize(asOf,21,41).eligibleListings()).isOne();
        link(own,form("lifecycle-link",NAME,PHONE,DOCUMENT,true,true),21,41,GRANTS).andExpect(status().isOk());
        String path="/customers/temporary-buyers/"+own+"/actual-viewings/"+TRIP+"/items/11/lifecycle/v1";
        String command=json.createObjectNode().put("requestId","new-effective-time").put("expectedVersion",0)
                .put("expectedListingVersion",5).put("occurredAt",corrected.toString()).put("reason","合成时间纠正")
                .put("anomalyReason","合成违反自然日安排").toString();
        var rights=List.of(CustomerActualViewingService.WRITE,CustomerTemporaryBuyerService.READ,"listing.read");
        var accepted=mvc.perform(CustomerSignedHttpFixture.signed(keys,"POST",path+"/time-correction",command,21,41,rights))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.businessCountEligible").value(false)).andReturn();
        var correctedCount=monthly.summarize(asOf,21,41);
        assertThat(correctedCount.eligibleListings()).isZero();assertThat(correctedCount.eligibleTrips()).isZero();
        assertThat(correctedCount.anomalyListings()).isOne();
        var replay=mvc.perform(CustomerSignedHttpFixture.signed(keys,"POST",path+"/time-correction",command,21,41,rights))
                .andExpect(status().isOk()).andReturn();
        assertThat(json.readTree(replay.getResponse().getContentAsByteArray())).isEqualTo(json.readTree(accepted.getResponse().getContentAsByteArray()));
        var projected=read(TIMELINE,21,41,TIMELINE_GRANTS).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].items[0].timeVersion").value(1))
                .andExpect(jsonPath("$.data.items[0].items[0].businessCountEligible").value(false))
                .andExpect(jsonPath("$.data.items[0].items[0].originalBusinessCountEligible").value(true)).andReturn();
        var item=json.readTree(projected.getResponse().getContentAsByteArray()).at("/data/items/0/items/0");
        assertThat(item.path("occurredAt").decimalValue().longValue()).isEqualTo(corrected.getEpochSecond());
        assertThat(item.path("originalOccurredAt").decimalValue().longValue()).isEqualTo(original.getEpochSecond());
        lifecycleClock.set(Instant.parse("2026-12-31T16:00:00Z"));
        String note=json.createObjectNode().put("requestId","sealed-lifecycle-note").put("expectedVersion",1).put("reason","仅记录封存疑问").toString();
        mvc.perform(CustomerSignedHttpFixture.signed(keys,"POST",path+"/problem-notes",note,21,41,rights)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.version").value(1));
        assertThat(monthly.summarize(asOf,21,41)).isEqualTo(correctedCount);
        assertThat(monthly.summarize(Instant.parse("2027-01-01T02:00:00Z"),21,41).anomalyListings()).isZero();
        assertThat(count("customer_temporary_actual_viewing_item")).isOne();
        assertThat(count("customer_viewing_lifecycle_event")).isEqualTo(2);
    }

    @Test
    void linkedAndFormalTripsPageAcrossSameMillisecondWithoutCopyingOrInventingAnInquiry() throws Exception {
        // Deliberately collide IDs across authorities to prove that neither pagination nor items mix them.
        formalTrip(TRIP, "official", 21, 41, 100);
        read(TIMELINE, 21, 41, TIMELINE_GRANTS).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].origin").value("FORMAL"));
        link(own, form("history", NAME, PHONE, DOCUMENT, true, true), 21, 41, GRANTS).andExpect(status().isOk());
        var first = read(TIMELINE + "?limit=1", 21, 41, TIMELINE_GRANTS).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.items[0].tripId").value(TRIP))
                .andExpect(jsonPath("$.data.items[0].origin").value("LINKED_TEMPORARY"))
                .andExpect(jsonPath("$.data.items[0].items[0].listingId").value(11))
                .andExpect(jsonPath("$.data.items[0].items[0].sourceInquiryId").doesNotExist()).andReturn();
        var receipt = json.readTree(first.getResponse().getContentAsByteArray()).path("data");
        String cursor = receipt.path("nextAfter").asText();
        assertThat(cursor).isEqualTo("100~1~" + TRIP);
        read(TIMELINE + "?limit=1&after=" + cursor, 21, 41, TIMELINE_GRANTS).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].tripId").value(TRIP))
                .andExpect(jsonPath("$.data.items[0].origin").value("FORMAL"))
                .andExpect(jsonPath("$.data.items[0].items[0].sourceInquiryId").value(51))
                .andExpect(jsonPath("$.data.items[0].items[0].listingId").value(12))
                .andExpect(jsonPath("$.data.nextAfter").doesNotExist());
        read("/customers/9/actual-viewings", 21, 41, List.of(CustomerActualViewingService.READ))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].origin").doesNotExist());
        assertThat(count("customer_actual_viewing_trip")).isOne();
        assertThat(count("customer_temporary_actual_viewing_trip")).isOne();
        assertThat(first.getResponse().getContentAsString()).doesNotContain(PHONE, DOCUMENT, "attestation", "proof", own);
    }

    @Test
    void linkedTimelineKeepsTemporaryClassificationAndBeijingMonthWithoutInferringLegacyCounts() throws Exception {
        formalTrip(TRIP, "formal-context", 21, 41, 100);
        long lastMarch = java.time.Instant.parse("2026-03-31T15:59:59.999Z").toEpochMilli();
        jdbc.update("""
                UPDATE customer_actual_viewing_item SET occurred_ms=?,time_basis='SIGNING_APPROVAL_DAY' WHERE trip_id=?
                """, lastMarch, TRIP);
        jdbc.update("""
                INSERT INTO customer_temporary_actual_viewing_item
                    (trip_id,ordinal_no,listing_id,verified_listing_version,occurred_ms,time_basis,business_count_eligible,anomaly_reason)
                VALUES (?,2,12,5,?,'SIGNING_APPROVAL_DAY',TRUE,NULL),
                       (?,3,13,5,?,'AFTER_SIGNING_APPROVAL_DAY_ANOMALY',FALSE,'合成异常说明')
                """, TRIP, lastMarch, TRIP, lastMarch + 1);
        link(own, form("facts", NAME, PHONE, DOCUMENT, true, true), 21, 41, GRANTS).andExpect(status().isOk());

        var body = read(TIMELINE, 21, 41, TIMELINE_GRANTS).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.items[0].origin").value("LINKED_TEMPORARY"))
                .andExpect(jsonPath("$.data.items[0].items[0].viewingContext.timeBasis").value("ON_SALE_AT_CHECK"))
                .andExpect(jsonPath("$.data.items[0].items[0].viewingContext.businessCountEligible").doesNotExist())
                .andExpect(jsonPath("$.data.items[0].items[1].viewingContext.businessMonth").value("2026-03"))
                .andExpect(jsonPath("$.data.items[0].items[1].viewingContext.businessCountEligible").value(true))
                .andExpect(jsonPath("$.data.items[0].items[2].viewingContext.businessMonth").value("2026-04"))
                .andExpect(jsonPath("$.data.items[0].items[2].viewingContext.timeBasis").value("AFTER_SIGNING_APPROVAL_DAY_ANOMALY"))
                .andExpect(jsonPath("$.data.items[0].items[2].viewingContext.businessCountEligible").value(false))
                .andExpect(jsonPath("$.data.items[0].items[2].viewingContext.anomalyReason").value("合成异常说明"))
                .andExpect(jsonPath("$.data.items[0].items[2].businessCountEligible").value(false))
                .andExpect(jsonPath("$.data.items[0].items[2].sourceInquiryId").doesNotExist())
                .andExpect(jsonPath("$.data.items[1].origin").value("FORMAL"))
                .andExpect(jsonPath("$.data.items[1].items[0].viewingContext.businessMonth").value("2026-03"))
                .andReturn().getResponse().getContentAsString();
        assertThat(body).doesNotContain(PHONE, DOCUMENT, own);
        read(TIMELINE, 22, 42, TIMELINE_GRANTS).andExpect(status().isForbidden());
        jdbc.update("UPDATE customer_profile SET identity_revision=1 WHERE id=9");
        read(TIMELINE, 21, 41, TIMELINE_GRANTS).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].origin").value("FORMAL"));
        assertThat(count("customer_temporary_actual_viewing_trip")).isOne();
        assertThat(count("customer_temporary_actual_viewing_item")).isEqualTo(3);
    }

    @Test
    void timelineRechecksBothReadPermissionsOwnershipAndExactProofVersion() throws Exception {
        formalTrip(TRIP, "formal-only", 21, 41, 100);
        formalTrip("22222222-2222-4222-8222-222222222222", "former-owner", 22, 42, 200);
        link(own, form("scope", NAME, PHONE, DOCUMENT, true, true), 21, 41, GRANTS).andExpect(status().isOk());
        read(TIMELINE, 21, 41, TIMELINE_GRANTS).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(2));
        read(TIMELINE, 21, 41, GRANTS).andExpect(status().isForbidden());
        read(TIMELINE, 21, 41, List.of(CustomerActualViewingService.READ)).andExpect(status().isForbidden());
        read(TIMELINE, 22, 42, TIMELINE_GRANTS).andExpect(status().isForbidden());
        read(TIMELINE + "?after=not-a-cursor", 21, 41, TIMELINE_GRANTS).andExpect(status().isBadRequest());
        read(TIMELINE + "?limit=26", 21, 41, TIMELINE_GRANTS).andExpect(status().isBadRequest());
        read(TIMELINE, 21, 42, TIMELINE_GRANTS).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(1));
        jdbc.update("UPDATE customer_profile SET name='Different Person',identity_revision=1 WHERE id=9");
        jdbc.update("UPDATE customer_profile SET name='Synthetic Person',identity_revision=2 WHERE id=9");
        attest(9, 21, 41, DOCUMENT); // A new proof is not the proof approved by the old link.
        read(TIMELINE, 21, 41, TIMELINE_GRANTS).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].origin").value("FORMAL"));
        jdbc.update("UPDATE customer_profile SET owner_user_id=22 WHERE id=9");
        read(TIMELINE, 21, 41, TIMELINE_GRANTS).andExpect(status().isForbidden());
        read(TIMELINE, 22, 42, TIMELINE_GRANTS).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].recordedByUserId").value(22));
        assertThat(count("customer_temporary_actual_viewing_trip")).isOne();
        assertThat(count("customer_temporary_buyer_link")).isOne();
    }

    @Test
    void restrictedArchiveMatchesAnotherBrokerWithoutRevealingOrMovingHistory() throws Exception {
        String crossTrip = "33333333-3333-4333-8333-333333333333";
        jdbc.update("INSERT INTO customer_temporary_actual_viewing_trip VALUES (?,?,?,?,?,?,?)",
                crossTrip, other, 22, 42, "other-trip", new byte[32], 300);
        formalTrip(TRIP, "official", 21, 41, 150);
        var payload = form("archive", NAME, PHONE, DOCUMENT, true, true);
        archive(other, payload, 22, 42, GRANTS).andExpect(status().isForbidden());
        archive(other, payload, 21, 41, ARCHIVE_GRANTS).andExpect(status().isForbidden());
        archive(other, payload, 22, 41, ARCHIVE_GRANTS).andExpect(status().isForbidden());
        link(other, payload, 22, 42, GRANTS).andExpect(status().isConflict());
        archive(other, form("archive", "Wrong name", PHONE, DOCUMENT, true, true),
                22, 42, ARCHIVE_GRANTS).andExpect(status().isConflict());
        archive(other, form("archive", NAME, PHONE, DOCUMENT, true, false),
                22, 42, ARCHIVE_GRANTS).andExpect(status().isBadRequest());

        var created = archive(other, payload, 22, 42, ARCHIVE_GRANTS).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store")).andReturn().getResponse().getContentAsString();
        assertThat(json.readTree(created).path("data").size()).isEqualTo(3);
        assertThat(json.readTree(created).path("data").path("status").asText()).isEqualTo("IDENTITY_ARCHIVED");
        assertThat(created).doesNotContain("formalBuyerId", "profileId", "ownerUserId", "attestation", PHONE, DOCUMENT, crossTrip);
        assertThat(archive(other, payload, 22, 42, ARCHIVE_GRANTS).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).isEqualTo(created);
        archive(other, form("archive", NAME, PHONE, OTHER_DOCUMENT, true, true), 22, 42, ARCHIVE_GRANTS)
                .andExpect(status().isConflict()); // Same telephone/name is not the identity key.
        assertThat(jdbc.queryForObject("SELECT formal_profile_id FROM customer_temporary_buyer_link WHERE owner_user_id=22",
                Long.class)).isEqualTo(9L);
        assertThat(jdbc.queryForObject("SELECT owner_user_id FROM customer_profile WHERE id=9", Long.class)).isEqualTo(21L);
        assertThat(jdbc.queryForObject("SELECT recorded_ms FROM customer_temporary_actual_viewing_trip WHERE trip_id=? AND owner_user_id=22",
                Long.class, crossTrip)).isEqualTo(300L);
        assertThat(count("customer_profile")).isEqualTo(2);
        assertThat(count("customer_actual_viewing_trip")).isOne();
        assertThat(count("customer_temporary_actual_viewing_trip")).isEqualTo(2);
        assertThat(count("customer_temporary_buyer_link_receipt")).isOne();
        read(TIMELINE, 21, 41, TIMELINE_GRANTS).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].origin").value("FORMAL"));
        read(TIMELINE, 22, 42, TIMELINE_GRANTS).andExpect(status().isForbidden());

        jdbc.update("UPDATE customer_profile SET identity_revision=1 WHERE id=9");
        archive(other, payload, 22, 42, ARCHIVE_GRANTS).andExpect(status().isConflict());
        attest(9, 21, 41, DOCUMENT);
        archive(other, payload, 22, 42, ARCHIVE_GRANTS).andExpect(status().isConflict());
        assertThat(count("customer_temporary_buyer_link_receipt")).isOne();
    }

    @Test
    void archivedTimelineIsScopedToOriginalBrokerAndProofAndPagesOriginalTrips() throws Exception {
        String path = BASE + "/" + other + "/archived-viewing-timeline/v1";
        String highTrip = "33333333-3333-4333-8333-333333333333";
        String lowTrip = "22222222-2222-4222-8222-222222222222";
        for (String trip : List.of(lowTrip, highTrip)) {
            jdbc.update("INSERT INTO customer_temporary_actual_viewing_trip VALUES (?,?,?,?,?,?,?)",
                    trip, other, 22, 42, "archive-" + trip, new byte[32], 300L);
            jdbc.update("""
                    INSERT INTO customer_temporary_actual_viewing_item
                        (trip_id,ordinal_no,listing_id,verified_listing_version,occurred_ms,time_basis,liked)
                    VALUES (?,1,11,5,90,'ON_SALE_AT_CHECK','original feedback')
                    """, trip);
        }
        formalTrip(TRIP, "other-broker-formal", 21, 41, 400);
        read(path, 22, 42, TIMELINE_GRANTS).andExpect(status().isForbidden());
        archive(other, form("timeline-archive", NAME, PHONE, DOCUMENT, true, true), 22, 42, ARCHIVE_GRANTS)
                .andExpect(status().isOk());
        read(path, 21, 41, TIMELINE_GRANTS).andExpect(status().isForbidden());
        read(path, 22, 41, TIMELINE_GRANTS).andExpect(status().isForbidden());
        read(path, 22, 42, ARCHIVE_GRANTS).andExpect(status().isForbidden());
        var first = read(path + "?limit=1", 22, 42, TIMELINE_GRANTS).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.items[0].tripId").value(highTrip))
                .andExpect(jsonPath("$.data.items[0].recordedByUserId").value(22))
                .andExpect(jsonPath("$.data.items[0].items[0].occurredAt").value(0.09))
                .andExpect(jsonPath("$.data.items[0].items[0].liked").value("original feedback"))
                .andExpect(jsonPath("$.data.items[0].items[0].sourceInquiryId").doesNotExist())
                .andExpect(jsonPath("$.data.nextAfter").value("300~1~" + highTrip)).andReturn();
        assertThat(first.getResponse().getContentAsString()).doesNotContain("formalBuyerId", "profileId", "attestation", DOCUMENT, TRIP);
        read(path + "?limit=1&after=300~1~" + highTrip, 22, 42, TIMELINE_GRANTS).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].tripId").value(lowTrip))
                .andExpect(jsonPath("$.data.nextAfter").doesNotExist());
        read(path + "?after=300~0~" + highTrip, 22, 42, TIMELINE_GRANTS).andExpect(status().isBadRequest());
        read(TIMELINE, 21, 41, TIMELINE_GRANTS).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].tripId").value(TRIP));
        read(TIMELINE, 22, 42, TIMELINE_GRANTS).andExpect(status().isForbidden());
        jdbc.update("UPDATE customer_profile SET identity_revision=1 WHERE id=9");
        read(path, 22, 42, TIMELINE_GRANTS).andExpect(status().isForbidden());
        attest(9, 21, 41, DOCUMENT);
        read(path, 22, 42, TIMELINE_GRANTS).andExpect(status().isForbidden());
        assertThat(count("customer_actual_viewing_trip")).isOne();
        assertThat(count("customer_temporary_actual_viewing_trip")).isEqualTo(3);
    }

    @Test
    void archiveAppointmentHttpNeverHoldsTransactionAndRejectsMidReadProofChange() throws Exception {
        String path = BASE + "/" + other + "/archived-appointment-history/v1";
        var grants = List.of("listing.read", "listing.viewing.appointment.read.own",
                CustomerActualViewingService.READ, CustomerTemporaryBuyerService.READ);
        var changed = new java.util.concurrent.atomic.AtomicBoolean();
        org.mockito.Mockito.when(appointmentRpc.history(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any())).thenAnswer(call -> {
            assertThat(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            com.bkanent.common.rag.ListingAppointmentHistoryRequest request = call.getArgument(0);
            com.bkanent.common.rag.RagAuthEnvelope proof = call.getArgument(1);
            com.bkanent.common.authz.AuthzResponse auth = call.getArgument(2);
            String hash = com.bkanent.common.rag.RagCanonicalHash.requestHash(request);
            com.bkanent.common.rag.RagRequestSigner.verify(proof, hash, "listing-master-service",
                    com.bkanent.common.rag.RagOperation.READ, request.requestId(), null,
                    new com.bkanent.common.rag.RagSigningKey("customer-read-current", "customer-service", null,
                            java.util.Set.of(com.bkanent.common.rag.RagOperation.READ),
                            APPOINTMENT_SECRET.getBytes(java.nio.charset.StandardCharsets.UTF_8)), java.time.Instant.now());
            assertThat(request.temporaryBuyerRef()).isEqualTo(other);
            assertThat(proof.actorId()).isEqualTo("22");
            assertThat(request.authorizationEvidenceHash())
                    .isEqualTo(com.bkanent.common.authz.AuthzCanonicalHash.signedResponseHash(auth));
            if (changed.get()) jdbc.update("UPDATE customer_profile SET identity_revision=1 WHERE id=9");
            return new com.bkanent.common.rpc.ListingAppointmentHistoryRpcService.Result(1, request.requestId(), hash,
                    List.of(new com.bkanent.common.rpc.ListingAppointmentHistoryRpcService.Appointment(
                            "44444444-4444-4444-8444-444444444444", 11, "CANCELLED", 400, 100, 200L)), null);
        });
        read(path, 22, 42, grants).andExpect(status().isForbidden());
        archive(other, form("appointment-archive", NAME, PHONE, DOCUMENT, true, true), 22, 42, ARCHIVE_GRANTS)
                .andExpect(status().isOk());
        read(path, 21, 41, grants).andExpect(status().isForbidden());
        read(path, 22, 42, TIMELINE_GRANTS).andExpect(status().isForbidden());
        read(path, 22, 42, grants).andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.items[0].status").value("CANCELLED"))
                .andExpect(jsonPath("$.data.items[0].cancelledMs").value(200))
                .andExpect(jsonPath("$.data.items[0].formalBuyerId").doesNotExist());
        changed.set(true);
        read(path, 22, 42, grants).andExpect(status().isForbidden());
    }

    @Test
    void combinedTimelineKeepsUnconsumedSourceRowsAndNeverReturnsPartialFailure() throws Exception {
        String route = BASE + "/" + other + "/archived-timeline/v1";
        String actual = "50000000-0000-4000-8000-000000000001";
        String appointment = "90000000-0000-4000-8000-000000000001";
        addArchivedActual(actual);
        var grants = List.of("listing.read", "listing.viewing.appointment.read.own",
                CustomerActualViewingService.READ, CustomerTemporaryBuyerService.READ);
        var status = new java.util.concurrent.atomic.AtomicInteger();
        org.mockito.Mockito.when(appointmentRpc.history(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any())).thenAnswer(call -> {
            com.bkanent.common.rag.ListingAppointmentHistoryRequest request = call.getArgument(0);
            int mode = status.get();
            if (mode == 1) throw new IllegalStateException("synthetic remote unavailable");
            if (mode == 2) jdbc.update("UPDATE customer_profile SET identity_revision=1 WHERE id=9");
            var items = switch (request.after()) {
                case "", "101~00000000-0000-0000-0000-000000000000" -> List.of(
                        new com.bkanent.common.rpc.ListingAppointmentHistoryRpcService.Appointment(
                                appointment, 11, "CANCELLED", 900, 100, 200L));
                case "100~90000000-0000-4000-8000-000000000001" -> List.<com.bkanent.common.rpc.ListingAppointmentHistoryRpcService.Appointment>of();
                default -> throw new AssertionError(request.after());
            };
            return new com.bkanent.common.rpc.ListingAppointmentHistoryRpcService.Result(1, request.requestId(),
                    com.bkanent.common.rag.RagCanonicalHash.requestHash(request), items, null);
        });
        read(route, 22, 42, grants).andExpect(status().isForbidden());
        archive(other, form("combined", NAME, PHONE, DOCUMENT, true, true), 22, 42, ARCHIVE_GRANTS)
                .andExpect(status().isOk());
        read(route, 21, 41, grants).andExpect(status().isForbidden());
        var firstAfter = "v1~" + other + "~100~1~" + actual;
        read(route + "?limit=1", 22, 42, grants).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.items[0].kind").value("ACTUAL_VIEWING"))
                .andExpect(jsonPath("$.data.items[0].actualViewing.tripId").value(actual))
                .andExpect(jsonPath("$.data.items[0].appointment").doesNotExist())
                .andExpect(jsonPath("$.data.nextAfter").value(firstAfter));
        read(route + "?limit=1&after=" + firstAfter, 22, 42, grants).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].kind").value("APPOINTMENT"))
                .andExpect(jsonPath("$.data.items[0].appointment.status").value("CANCELLED"))
                .andExpect(jsonPath("$.data.items[0].actualViewing").doesNotExist())
                .andExpect(jsonPath("$.data.nextAfter").doesNotExist());
        read(route + "?limit=1&after=" + firstAfter.replace(other, own), 22, 42, grants).andExpect(status().isBadRequest());
        status.set(1);
        read(route, 22, 42, grants).andExpect(status().isServiceUnavailable());
        status.set(2);
        read(route, 22, 42, grants).andExpect(status().isForbidden());
        assertThat(count("customer_temporary_actual_viewing_trip")).isEqualTo(2);
    }

    private void addArchivedActual(String trip) {
        jdbc.update("INSERT INTO customer_temporary_actual_viewing_trip VALUES (?,?,?,?,?,?,?)",
                trip, other, 22, 42, "merged-" + trip, new byte[32], 100L);
        jdbc.update("""
                INSERT INTO customer_temporary_actual_viewing_item
                    (trip_id,ordinal_no,listing_id,verified_listing_version,occurred_ms,time_basis)
                VALUES (?,1,11,5,90,'ON_SALE_AT_CHECK')
                """, trip);
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "actualViewingDubboRehearsal", matches = "true")
    void archivedAppointmentHistoryTravelsAcrossNativeDubbo(@org.junit.jupiter.api.io.TempDir Path work) throws Exception {
        String base = BASE + "/" + other + "/archived-appointment-history/v1";
        var grants = List.of("listing.read", "listing.viewing.appointment.read.own",
                CustomerActualViewingService.READ, CustomerTemporaryBuyerService.READ);
        archive(other, form("native-archive", NAME, PHONE, DOCUMENT, true, true), 22, 42, ARCHIVE_GRANTS)
                .andExpect(status().isOk());
        String firstId = "90000000-0000-4000-8000-000000000001";
        try (var authority = ActualViewingDubboRehearsal.startAppointment(work, keys, APPOINTMENT_SECRET)) {
            org.springframework.test.util.ReflectionTestUtils.setField(listingClient, "listings", authority.rpc());
            authority.step("seed:" + other, "seeded");
            read(base, 21, 41, grants).andExpect(status().isForbidden());
            read(base, 22, 41, grants).andExpect(status().isForbidden());
            read(base + "?limit=1", 22, 42, grants).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.items[0].appointmentId").value(firstId))
                    .andExpect(jsonPath("$.data.items[0].status").value("CANCELLED"))
                    .andExpect(jsonPath("$.data.items[0].plannedMs").value(1000))
                    .andExpect(jsonPath("$.data.items[0].createdMs").value(100))
                    .andExpect(jsonPath("$.data.items[0].cancelledMs").isNumber())
                    .andExpect(jsonPath("$.data.nextAfter").value("100~" + firstId));
            read(base + "?limit=1&after=100~" + firstId, 22, 42, grants).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.items[0].listingId").value(12))
                    .andExpect(jsonPath("$.data.items[0].status").value("SCHEDULED"))
                    .andExpect(jsonPath("$.data.nextAfter").doesNotExist());
            String actual = "50000000-0000-4000-8000-000000000001";
            addArchivedActual(actual);
            String merged = BASE + "/" + other + "/archived-timeline/v1?limit=1";
            String actualCursor = "v1~" + other + "~100~1~" + actual;
            String appointmentCursor = "v1~" + other + "~100~0~" + firstId;
            read(merged, 22, 42, grants).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.items[0].kind").value("ACTUAL_VIEWING"))
                    .andExpect(jsonPath("$.data.nextAfter").value(actualCursor));
            read(merged + "&after=" + actualCursor, 22, 42, grants).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.items[0].appointment.appointmentId").value(firstId))
                    .andExpect(jsonPath("$.data.nextAfter").value(appointmentCursor));
            read(merged + "&after=" + appointmentCursor, 22, 42, grants).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.items[0].appointment.listingId").value(12))
                    .andExpect(jsonPath("$.data.nextAfter").doesNotExist());
            authority.step("revoke", "revoked");
            read(merged + "&after=" + appointmentCursor, 22, 42, grants).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.items.length()").value(0));

            read(base + "?limit=1&after=100~" + firstId, 22, 42, grants).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.items.length()").value(0));
            authority.stop();
            read(base, 22, 42, grants).andExpect(status().isServiceUnavailable());
        }
        assertThat(count("customer_actual_viewing_trip")).isZero();
        assertThat(count("customer_temporary_actual_viewing_trip")).isEqualTo(2);
        System.out.println("ARCHIVED_APPOINTMENT_HISTORY_DUBBO_REHEARSAL_OK");
        System.out.println("ARCHIVED_COMBINED_TIMELINE_DUBBO_REHEARSAL_OK");
    }

    private static final List<String> ARCHIVE_GRANTS = List.of(CustomerTemporaryBuyerLinkService.RESTRICTED_ARCHIVE,
            CustomerTemporaryBuyerService.READ);

    private org.springframework.test.web.servlet.ResultActions archive(String ref, String body, long user, long broker,
                                                                      List<String> grants) throws Exception {
        return archiveWithCompany(ref, body, user, broker, 50L, grants);
    }

    private org.springframework.test.web.servlet.ResultActions archiveWithCompany(String ref,String body,long user,long broker,
                                                                                  Long company,List<String> grants) throws Exception {
        var identities = new java.util.HashMap<String,Long>();
        identities.put("BROKER",broker);
        if (company != null) identities.put(AuthzContract.COMPANY_IDENTITY,company);
        return mvc.perform(CustomerSignedHttpFixture.signed(keys,"POST",BASE + "/" + ref + "/identity-archive",
                body,user,identities,grants));
    }

    @Test
    void archiveRequiresActualCurrentBuyerRoleAndMatchingCompanyWithoutRevealingIdentity() throws Exception {
        var payload = form("company-scope", NAME, PHONE, DOCUMENT, true, true);
        // 无签名公司、不同公司及后来失去可信原公司均不得建立跨经纪关联，统一拒绝回执。
        String noCompany=archiveWithCompany(other,payload,22,42,null,ARCHIVE_GRANTS)
                .andExpect(status().isConflict()).andReturn().getResponse().getContentAsString();
        assertThat(archiveWithCompany(other,payload,22,42,51L,ARCHIVE_GRANTS)
                .andExpect(status().isConflict()).andReturn().getResponse().getContentAsString()).isEqualTo(noCompany);
        jdbc.update("UPDATE customer_profile_creation_origin SET company_id=51 WHERE profile_id=9");
        assertThat(archive(other,payload,22,42,ARCHIVE_GRANTS).andExpect(status().isConflict())
                .andReturn().getResponse().getContentAsString()).isEqualTo(noCompany);
        jdbc.update("DELETE FROM customer_profile_creation_origin WHERE profile_id=9");
        assertThat(archive(other,payload,22,42,ARCHIVE_GRANTS).andExpect(status().isConflict())
                .andReturn().getResponse().getContentAsString()).isEqualTo(noCompany);
        jdbc.update("""
                INSERT INTO customer_profile_original_store(profile_id,profile_type,company_id,store_org_id,initial_owner_user_id,
                    initial_broker_id,initial_identity_revision,created_ms,ingress_binding_sha256,signed_scope_sha256)
                VALUES(9,'CUSTOMER',50,81,21,41,0,1,?,?)
                ""","c".repeat(64),"d".repeat(64));
        jdbc.update("""
                INSERT INTO customer_profile_creation_origin(profile_id,company_id,actor_user_id,responsible_broker_id,
                    initial_identity_revision,created_ms,ingress_binding_sha256,signed_scope_sha256)
                VALUES(9,51,21,41,0,1,?,?)
                ""","a".repeat(64),"b".repeat(64));
        archive(other,payload,22,42,ARCHIVE_GRANTS).andExpect(status().isConflict());
        jdbc.update("UPDATE customer_profile_creation_origin SET company_id=50 WHERE profile_id=9");
        jdbc.update("UPDATE customer_profile_role SET owner_user_id=22 WHERE profile_id=9");
        archive(other,payload,22,42,ARCHIVE_GRANTS).andExpect(status().isConflict());
        link(own,form("drift",NAME,PHONE,DOCUMENT,true,true),21,41,GRANTS).andExpect(status().isConflict());
        assertThat(count("customer_temporary_buyer_link")).isZero();
        assertThat(count("customer_temporary_buyer_link_receipt")).isZero();
        jdbc.update("UPDATE customer_profile_role SET owner_user_id=21 WHERE profile_id=9");
        archive(other,payload,22,42,ARCHIVE_GRANTS).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.formalBuyerId").doesNotExist());
        assertThat(count("customer_temporary_buyer_link")).isOne();
        assertThat(count("customer_temporary_buyer_link_receipt")).isOne();
    }

    private void formalTrip(String trip, String command, long owner, long broker, long recorded) {
        jdbc.update("INSERT INTO customer_actual_viewing_trip VALUES (?,?,?,?,?,?,?)",
                trip, 9L, owner, broker, command, new byte[32], recorded);
        jdbc.update("""
                INSERT INTO customer_actual_viewing_item
                (trip_id,ordinal_no,listing_id,source_inquiry_id,checked_listing_version,occurred_ms,liked)
                VALUES (?,1,12,51,'9',80,'synthetic formal feedback')
                """, trip);
    }

    private org.springframework.test.web.servlet.ResultActions read(String path, long actor, long broker, List<String> grants)
            throws Exception {
        return mvc.perform(CustomerSignedHttpFixture.signed(keys, "GET", path, "", actor, broker, grants));
    }

    private int count(String table) { return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class); }

    private String temporary(long actor, long broker, String id) throws Exception {
        return temporary(actor, broker, id, PHONE);
    }

    private String temporary(long actor, long broker, String id, String telephone) throws Exception {
        String payload = json.writeValueAsString(Map.of("requestId", id, "name", NAME, "telephone", telephone, "contactChecked", true));
        var reply = mvc.perform(signed(BASE, payload, actor, broker, List.of(CustomerTemporaryBuyerService.VERIFY)))
                .andExpect(status().isOk()).andReturn();
        return json.readTree(reply.getResponse().getContentAsByteArray()).at("/data/buyerRef").asText();
    }

    private void attest(long id, long actor, long broker, String doc) throws Exception {
        var body = json.writeValueAsString(Map.of("documentName", NAME, "documentNumber", doc, "originalChecked", true));
        mvc.perform(signed("/customers/" + id + "/identity-attestation", body, actor, broker,
                List.of(CustomerIdentityAttestationService.ATTEST))).andExpect(status().isOk());
    }

    private org.springframework.test.web.servlet.ResultActions link(String ref, String body, long user, long broker,
                                                                    List<String> grants) throws Exception {
        return mvc.perform(signed(BASE + "/" + ref + "/formal-link", body, user, broker, grants));
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder signed(
            String path, String body, long user, long broker, List<String> grants) {
        return CustomerSignedHttpFixture.signed(keys, "POST", path, body, user, broker, grants);
    }

    private String form(String id, String name, String phone, String doc, boolean contact, boolean document) throws Exception {
        return json.writeValueAsString(Map.of("requestId", id, "name", name, "telephone", phone, "documentNumber", doc,
                "contactRechecked", contact, "documentOriginalChecked", document));
    }

    private static <T> T proxy(T service, JdbcTransactionManager manager, Class<T> type) {
        var facade = new ProxyFactory(service);
        facade.addAdvice(new TransactionInterceptor(manager, new AnnotationTransactionAttributeSource()));
        return type.cast(facade.getProxy());
    }

    private static String syntheticDocument(int counter) {
        String prefix = "99999919900101" + counter; // Nonexistent issuing region, test only.
        int[] weights = {7, 9, 10, 5, 8, 4, 2, 1, 6, 3, 7, 9, 10, 5, 8, 4, 2};
        int sum = 0;
        for (int i = 0; i < weights.length; i++) sum += (prefix.charAt(i) - '0') * weights[i];
        return prefix + "10X98765432".charAt(sum % 11);
    }
}
