package com.bkanent.listing.rag;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.listing.config.ListingDelistScopeProperties;
import com.bkanent.listing.config.ListingRagProperties;
import com.bkanent.listing.converter.ListingConverter;
import com.bkanent.listing.mapper.ListingMapper;
import com.bkanent.listing.mapper.ListingStatusRecordMapper;
import com.bkanent.listing.model.ListingDelistRequest;
import com.bkanent.listing.search.ListingKnowledgeDocumentAssembler;
import com.bkanent.listing.service.ListingCommandReceiptService;
import com.bkanent.listing.service.ListingDelistAuthorization;
import com.bkanent.listing.service.ListingDelistService;
import com.bkanent.listing.service.ListingMybatisH2Fixture;
import com.bkanent.listing.service.impl.ListingDomainServiceImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.apache.ibatis.mapping.Environment;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;

/** MyBatis, delist receipts, history and projections share the Spring-managed H2 data source. */
abstract class ListingDelistH2Fixture {
    static final String OWN = "listing.status.update.own";
    static final String ALL = "listing.status.update.all";
    static final ListingDelistRequest FIRST = new ListingDelistRequest("delist-01", 5L, "owner request");
    private ListingMybatisH2Fixture db;
    protected final ListingDelistScopeProperties delistScopes = new ListingDelistScopeProperties();
    JdbcTemplate jdbc;
    ListingDelistService service;
    ListingDomainServiceImpl domain;
    TransactionTemplate tx;
    ListingRagOutbox outbox;
    ListingStatusRecordMapper history;
    ListingMapper actualListings;
    ListingCommandReceiptService receipts;
    ObjectMapper json;

    @BeforeEach
    void setUp() {
        setUp(new ListingMybatisH2Fixture(java.nio.file.Files.isDirectory(java.nio.file.Path.of("sql/migrations"))
                ? java.nio.file.Path.of(".") : java.nio.file.Path.of(".."), false));
    }

    void setUp(java.nio.file.Path repositoryRoot) {
        setUp(new ListingMybatisH2Fixture(repositoryRoot, false));
    }

    void setUp(java.nio.file.Path repositoryRoot, org.h2.jdbcx.JdbcDataSource dataSource) {
        setUp(new ListingMybatisH2Fixture(repositoryRoot, false, dataSource));
    }

    private void setUp(ListingMybatisH2Fixture fixture) {
        db = fixture;
        jdbc = db.jdbc;
        var ds = jdbc.getDataSource();
        var cfg = new MybatisConfiguration();
        cfg.setEnvironment(new Environment("delist-h2", new SpringManagedTransactionFactory(), ds));
        cfg.addMapper(ListingMapper.class);
        cfg.addMapper(ListingStatusRecordMapper.class);
        var session = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(cfg));
        var listings = session.getMapper(ListingMapper.class);
        actualListings=listings;
        history = session.getMapper(ListingStatusRecordMapper.class);
        domain = new ListingDomainServiceImpl();
        ReflectionTestUtils.setField(domain, "baseMapper", listings);
        var tm = new DataSourceTransactionManager(ds);
        tx = new TransactionTemplate(tm);
        json = new ObjectMapper().registerModule(new JavaTimeModule());
        outbox = transactional(new ListingRagOutbox(jdbc, listings, json, new ListingConverter(),
                new ListingKnowledgeDocumentAssembler(), new ListingRagProperties()));
        receipts = transactional(new ListingCommandReceiptService(jdbc, json));
        service = transactional(new ListingDelistService(jdbc, listings, history, receipts, outbox,
                new ListingDelistAuthorization(delistScopes)));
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
                CREATE TABLE listing_owner_binding_change (id VARCHAR(36) PRIMARY KEY,actor_user_id BIGINT NOT NULL,
                  request_id VARCHAR(128) NOT NULL,listing_id BIGINT NOT NULL REFERENCES listing_info(id),
                  delist_record_id BIGINT REFERENCES listing_delist_snapshot(delist_record_id),
                  incomparable_delist_record_id BIGINT REFERENCES listing_status_record(id),
                  previous_owner_customer_id BIGINT,owner_customer_id BIGINT,listing_status VARCHAR(32) NOT NULL,
                  expected_version BIGINT NOT NULL,resulting_version BIGINT NOT NULL,decided_at TIMESTAMP NOT NULL,
                  UNIQUE(actor_user_id,request_id),UNIQUE(listing_id,resulting_version),
                  CHECK(listing_status IN ('PENDING_REVIEW','OFFLINE')
                    AND (delist_record_id IS NULL OR listing_status='OFFLINE')
                    AND expected_version>=0 AND resulting_version-1=expected_version
                    AND (owner_customer_id IS NULL OR owner_customer_id>0))
                )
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

    @SuppressWarnings("unchecked")
    <T> T transactional(T target) {
        var factory = new ProxyFactory(target);
        factory.setProxyTargetClass(true);
        factory.addAdvice(new TransactionInterceptor(tx.getTransactionManager(), new AnnotationTransactionAttributeSource()));
        return (T) factory.getProxy();
    }

    void insert(long id) {
        jdbc.update("""
                INSERT INTO listing_info (id,broker_id,owner_user_id,owner_customer_id,title,address,layout,
                  area,total_price,status,version,deleted,certificate_no,updated_at)
                VALUES (?,41,123,901,'original title','original address','2BR',88.50,320.25,'ON_SALE',5,0,'private-cert',CURRENT_TIMESTAMP)
                """, id);
        var identity=new com.bkanent.listing.model.ListingPhysicalAddress("440106","合成楼盘","合成楼盘路1号","1栋","无单元",Long.toString(id));
        jdbc.update("UPDATE listing_info SET district_code=?,project_name=?,project_address=?,building_no=?,unit_no=?,room_no=?,physical_identity_key=?,physical_address_guard_key=?,physical_identity_origin='NEW_REGISTRATION' WHERE id=?",identity.districtCode(),identity.projectName(),identity.projectAddress(),identity.buildingNo(),identity.unitNo(),identity.roomNo(),identity.key(),identity.addressGuardKey(),id);
    }

    @AfterEach void close() { db.close(); }

    static AuthzRequestScope.Scope scope(boolean admin, String... ops) {
        return ListingAuthzScopeFixture.open(admin, List.of(ops), List.of(ops), Map.of("BROKER", 41L, "STORE", 8L, "COMPANY", 100L));
    }

    long value(String sql) { return jdbc.queryForObject(sql, Long.class); }
}
