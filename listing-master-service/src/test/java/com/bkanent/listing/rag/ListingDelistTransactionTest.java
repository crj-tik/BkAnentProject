package com.bkanent.listing.rag;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.rag.RagException;
import com.bkanent.listing.config.ListingRagProperties;
import com.bkanent.listing.converter.ListingConverter;
import com.bkanent.listing.mapper.ListingMapper;
import com.bkanent.listing.mapper.ListingStatusRecordMapper;
import com.bkanent.listing.model.ListingDelistRequest;
import com.bkanent.listing.search.ListingKnowledgeDocumentAssembler;
import com.bkanent.listing.service.ListingCommandReceiptService;
import com.bkanent.listing.service.ListingDelistConflict;
import com.bkanent.listing.service.ListingDelistService;
import com.bkanent.listing.service.ListingMybatisH2Fixture;
import com.bkanent.listing.service.impl.ListingDomainServiceImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.apache.ibatis.mapping.Environment;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;

/** No mocked persistence. MyBatis, receipts, projections and business rows share one Spring-managed H2 connection. */
class ListingDelistTransactionTest {
    private static final String OWN = "listing.status.update.own";
    private static final String ALL = "listing.status.update.all";
    private static final ListingDelistRequest FIRST = new ListingDelistRequest("delist-01", 5L, "owner request");
    private ListingMybatisH2Fixture db;
    private JdbcTemplate jdbc;
    private ListingDelistService service;
    private ListingDomainServiceImpl domain;
    private ListingRagOutbox outbox;
    private TransactionTemplate tx;
    private ObjectMapper json;

    @BeforeEach
    void setUp() {
        db = new ListingMybatisH2Fixture();
        jdbc = db.jdbc;
        var ds = jdbc.getDataSource();
        var cfg = new MybatisConfiguration();
        cfg.setEnvironment(new Environment("delist-h2", new SpringManagedTransactionFactory(), ds));
        cfg.addMapper(ListingMapper.class);
        cfg.addMapper(ListingStatusRecordMapper.class);
        var session = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(cfg));
        var listings = session.getMapper(ListingMapper.class);
        domain = new ListingDomainServiceImpl();
        ReflectionTestUtils.setField(domain, "baseMapper", listings);
        var tm = new DataSourceTransactionManager(ds);
        tx = new TransactionTemplate(tm);
        json = new ObjectMapper().registerModule(new JavaTimeModule());
        outbox = new ListingRagOutbox(jdbc, listings, json, new ListingConverter(),
                new ListingKnowledgeDocumentAssembler(), new ListingRagProperties());
        var target = new ListingDelistService(jdbc, listings, session.getMapper(ListingStatusRecordMapper.class),
                new ListingCommandReceiptService(jdbc, json), outbox);
        var factory = new ProxyFactory(target);
        factory.addAdvice(new TransactionInterceptor(tm, new AnnotationTransactionAttributeSource()));
        service = (ListingDelistService) factory.getProxy();
        jdbc.execute("""
                CREATE TABLE listing_status_record (id BIGINT AUTO_INCREMENT PRIMARY KEY, listing_id BIGINT NOT NULL,
                  from_status VARCHAR(32),to_status VARCHAR(32) NOT NULL,action VARCHAR(32) NOT NULL,reason VARCHAR(255),
                  operator_user_id BIGINT NOT NULL,request_id VARCHAR(128) NOT NULL,created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                  UNIQUE(listing_id,operator_user_id,request_id))
                """);
        jdbc.execute("""
                CREATE TABLE listing_delist_snapshot (delist_record_id BIGINT PRIMARY KEY REFERENCES listing_status_record(id),
                  listing_id BIGINT NOT NULL,listing_version BIGINT NOT NULL,owner_customer_id BIGINT,
                  title VARCHAR(128),address VARCHAR(255),layout VARCHAR(32),area DECIMAL(10,2),asking_price_yuan DECIMAL(16,2),
                  UNIQUE(listing_id,listing_version))
                """);
        jdbc.execute("""
                CREATE TABLE listing_command_receipt (actor_user_id BIGINT NOT NULL,operation VARCHAR(64),request_id VARCHAR(128),
                  request_hash BINARY(32) NOT NULL,listing_id BIGINT,status VARCHAR(16),PRIMARY KEY(actor_user_id,operation,request_id))
                """);
        jdbc.execute("""
                CREATE TABLE listing_rag_revision (listing_id BIGINT PRIMARY KEY,revision BIGINT DEFAULT 0,
                  tombstone BOOLEAN DEFAULT FALSE,content_hash VARCHAR(64),latest_event_id VARCHAR(64),updated_at TIMESTAMP)
                """);
        jdbc.execute("""
                CREATE TABLE listing_rag_outbox(event_id VARCHAR(64) PRIMARY KEY,listing_id BIGINT,revision BIGINT,
                  content_hash VARCHAR(64),payload CLOB,state VARCHAR(32),attempts INT,next_attempt_at TIMESTAMP,
                  created_at TIMESTAMP, UNIQUE(listing_id,revision))
                """);
        insert(11);
    }

    private void insert(long id) {
        jdbc.update("""
                INSERT INTO listing_info (id,broker_id,owner_user_id,owner_customer_id,title,address,layout,
                  area,total_price,status,version,deleted,certificate_no,updated_at)
                VALUES (?,41,123,901,'original title','original address','2BR',88.50,320.25,'ON_SALE',5,0,'private-cert',CURRENT_TIMESTAMP)
                """, id);
    }

    @AfterEach void close() { db.close(); }

    @Test
    void immutableFactsAndOriginalReceiptSurviveDraftEditsAndLaterSaleCycles() throws Exception {
        try (var ignored = scope(false, OWN, "listing.read")) {
            assertEquals(1, domain.searchOnSalePage(null).rows().size());
            var first = service.delist(11, FIRST);
            assertEquals(service.delist(11, FIRST), first);
            assertEquals(6L, first.resultingVersion());
            assertEquals(List.of("delistRecordId", "listingId", "requestId", "resultingVersion", "status"),
                    json.convertValue(first, Map.class).keySet().stream().sorted().toList());
            assertTrue(domain.searchOnSalePage(null).rows().isEmpty());
            assertCounts(1);
            assertEquals("OFFLINE", listingStatus());
            assertEquals(123L, value("SELECT owner_user_id FROM listing_info"));
            assertEquals(41L, value("SELECT broker_id FROM listing_info"));
            assertEquals(901L, value("SELECT owner_customer_id FROM listing_info"));
            assertEquals(first.delistRecordId(), value("SELECT id FROM listing_status_record"));
            assertEquals(first.delistRecordId(), value("SELECT delist_record_id FROM listing_delist_snapshot"));
            assertEquals(123L, value("SELECT operator_user_id FROM listing_status_record"));
            assertEquals("owner request", jdbc.queryForObject("SELECT reason FROM listing_status_record", String.class));
            var event = json.readTree(jdbc.queryForObject("SELECT payload FROM listing_rag_outbox", String.class));
            assertEquals("false", event.at("/document/attributes/active/scalar").asText());
            assertFalse(event.toString().contains("private-cert"));
            jdbc.update("UPDATE listing_info SET title='new title',owner_customer_id=902,asking_price_yuan=3100022.22,version=7 WHERE id=11");
            var snapshot = service.latestSnapshot(11);
            assertEquals("AVAILABLE", snapshot.status());
            assertEquals(first.delistRecordId(), snapshot.delistRecordId());
            assertEquals(5L, snapshot.listingVersion());
            assertEquals(new ListingDelistService.Facts(901L, "original title", "original address", "2BR",
                    new BigDecimal("88.50"), new BigDecimal("3202500.00")), snapshot.facts());
            jdbc.update("UPDATE listing_info SET status='ON_SALE',version=8 WHERE id=11");
            assertEquals(first, service.delist(11, FIRST));
            assertEquals("ON_SALE", listingStatus());
            assertConflict("LISTING_VERSION_CONFLICT", new ListingDelistRequest("late-request", 5L, null));
            assertCounts(1);
            var second = service.delist(11, new ListingDelistRequest("delist-02", 8L, null));
            assertNotEquals(first.delistRecordId(), second.delistRecordId());
            assertEquals(9L, second.resultingVersion());
            assertEquals(902L, service.latestSnapshot(11).facts().ownerCustomerId());
            assertEquals(new BigDecimal("3100022.22"), service.latestSnapshot(11).facts().askingPriceYuan());
            assertEquals(901L, value("SELECT owner_customer_id FROM listing_delist_snapshot WHERE listing_version=5"));
            assertEquals(first, service.delist(11, FIRST));
            assertCounts(2);
        }
    }

    @Test
    void sameKeyRejectsDifferentReasonVersionOrTargetAndDifferentKeyCannotDelistOffline() {
        try (var ignored = scope(false, OWN)) {
            insert(12);
            service.delist(11, FIRST);
            assertConflict("REQUEST_ID_CONFLICT", new ListingDelistRequest(FIRST.requestId(), 5L, "changed"));
            assertConflict("REQUEST_ID_CONFLICT", new ListingDelistRequest(FIRST.requestId(), 6L, FIRST.reason()));
            var differentTarget = assertThrows(ListingDelistConflict.Failure.class, () -> service.delist(12, FIRST));
            assertEquals("REQUEST_ID_CONFLICT", differentTarget.getMessage());
            assertConflict("LISTING_NOT_ON_SALE", new ListingDelistRequest("new", 6L, null));
            assertEquals("ON_SALE", jdbc.queryForObject("SELECT status FROM listing_info WHERE id=12", String.class));
            assertThrows(AuthzException.class, () -> service.latestSnapshot(11));
            assertCounts(1);
        }
    }

    @Test
    void outboxConstraintFailureRollsBackStatusVersionHistorySnapshotReceiptAndRevisionThenRetryWorks() {
        jdbc.execute("ALTER TABLE listing_rag_outbox ADD CONSTRAINT reject_event CHECK (state<>'PENDING')");
        try (var ignored = scope(false, OWN)) {
            var rejected = assertThrows(DataIntegrityViolationException.class, () -> service.delist(11, FIRST));
            assertTrue(rejected.getMostSpecificCause().getMessage().contains("REJECT_EVENT"),
                    "rollback must originate at the outbox CHECK after all preceding writes");
            assertEquals("ON_SALE", listingStatus());
            assertEquals(5L, value("SELECT version FROM listing_info"));
            assertEquals(1, domain.searchOnSalePage(null).rows().size());
            assertCounts(0);
            assertEquals(0L, value("SELECT COUNT(*) FROM listing_rag_revision"));
            jdbc.execute("ALTER TABLE listing_rag_outbox DROP CONSTRAINT reject_event");
            assertEquals(6L, service.delist(11, FIRST).resultingVersion());
            assertCounts(1);
        }
    }

    @Test
    void concurrentRetryWaitsForCommitThenReturnsSameResultWithoutSecondWrite() throws Exception {
        var locked = new CountDownLatch(1);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> tx.execute(s -> {
                try (var ignored = scope(false, OWN)) {
                    var receipt = service.delist(11, FIRST);
                    locked.countDown();
                    await(release);
                    return receipt;
                }
            }));
            await(locked);
            var second = pool.submit(() -> {
                try (var ignored = scope(false, OWN)) {
                    entered.countDown();
                    return service.delist(11, FIRST);
                }
            });
            await(entered);
            assertThrows(TimeoutException.class, () -> second.get(100, TimeUnit.MILLISECONDS));
            release.countDown();
            assertEquals(first.get(5, TimeUnit.SECONDS), second.get(5, TimeUnit.SECONDS));
            assertCounts(1);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void currentOwnerOrVerifiedLegacyFallbackOnlyEvenForAdminAndStoreMembers() {
        jdbc.update("UPDATE listing_info SET owner_user_id=124"); // broker mapping still matches 41
        assertThrows(AuthzException.class, () -> service.delist(11, FIRST));
        for (boolean admin : List.of(false, true)) {
            try (var ignored = scope(admin, OWN, ALL, "listing.read.all")) {
                assertThrows(AuthzException.class, () -> service.delist(11, FIRST));
                assertThrows(AuthzException.class, () -> service.latestSnapshot(11));
            }
        }
        jdbc.update("UPDATE listing_info SET owner_user_id=NULL");
        try (var ignored = ListingAuthzScopeFixture.open(false, List.of(OWN), List.of(OWN), Map.of("STORE", 41L))) {
            assertThrows(AuthzException.class, () -> service.delist(11, FIRST));
        }
        try (var ignored = scope(false, "listing.read")) {
            assertThrows(AuthzException.class, () -> service.delist(11, FIRST));
        }
        assertCounts(0);
        try (var ignored = scope(false, OWN)) {
            service.delist(11, FIRST);
            jdbc.update("UPDATE listing_info SET owner_user_id=124");
            assertThrows(AuthzException.class, () -> service.delist(11, FIRST)); // retry after losing ownership
            assertCounts(1);
        }
    }

    @Test
    void missingOrIncompleteLatestRealTransitionNeverFallsBackToOlderSnapshotOrCurrentDraft() {
        try (var ignored = scope(false, OWN, "listing.read")) {
            jdbc.update("UPDATE listing_info SET status='OFFLINE'");
            assertEquals("HISTORY_INSUFFICIENT", service.latestSnapshot(11).status());
            jdbc.update("INSERT INTO listing_status_record(listing_id,from_status,to_status,action,operator_user_id,request_id) "
                    + "VALUES(11,'PENDING_REVIEW','OFFLINE','DELIST',123,'legacy-pending')");
            assertEquals("NO_DELIST_RECORDED", service.latestSnapshot(11).status());
            jdbc.update("UPDATE listing_info SET status='ON_SALE',owner_customer_id=NULL");
            service.delist(11, FIRST);
            assertEquals("HISTORY_INSUFFICIENT", service.latestSnapshot(11).status());
            assertNull(service.latestSnapshot(11).facts().ownerCustomerId());
            jdbc.update("INSERT INTO listing_status_record(listing_id,from_status,to_status,action,operator_user_id,request_id) "
                    + "VALUES(11,'ON_SALE','OFFLINE','DELIST',123,'legacy-real')");
            var latest = service.latestSnapshot(11);
            assertEquals("HISTORY_INSUFFICIENT", latest.status());
            assertNull(latest.facts());
        }
    }

    @Test
    void commandRequiresStableKeyAndExpectedVersionAndDoesNotAcceptPendingAsDelisting() {
        try (var ignored = scope(false, OWN)) {
            for (var request : List.of(new ListingDelistRequest(null, 5L, null), new ListingDelistRequest("  ", 5L, null),
                    new ListingDelistRequest("req", null, null), new ListingDelistRequest("req", -1L, null))) {
                assertThrows(RagException.class, () -> service.delist(11, request));
            }
            jdbc.update("UPDATE listing_info SET status='PENDING_REVIEW'");
            assertConflict("LISTING_NOT_ON_SALE", FIRST);
            assertCounts(0);
        }
    }

    private static AuthzRequestScope.Scope scope(boolean admin, String... ops) {
        return ListingAuthzScopeFixture.open(admin, List.of(ops), List.of(ops), Map.of("BROKER", 41L, "STORE", 8L));
    }
    private static void await(CountDownLatch latch) {
        try { assertTrue(latch.await(5, TimeUnit.SECONDS)); }
        catch (InterruptedException ex) { Thread.currentThread().interrupt(); throw new AssertionError(ex); }
    }
    private void assertCounts(long expected) {
        for (String table : List.of("listing_command_receipt", "listing_status_record", "listing_delist_snapshot", "listing_rag_outbox")) {
            assertEquals(expected, value("SELECT COUNT(*) FROM " + table), table);
        }
    }
    private void assertConflict(String code, ListingDelistRequest request) {
        assertEquals(code, assertThrows(ListingDelistConflict.Failure.class, () -> service.delist(11, request)).getMessage());
    }
    private long value(String sql) { return jdbc.queryForObject(sql, Long.class); }
    private String listingStatus() { return jdbc.queryForObject("SELECT status FROM listing_info WHERE id=11", String.class); }
}
