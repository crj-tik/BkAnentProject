package com.bkanent.listing.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.bkanent.listing.mapper.ListingAssetMapper;
import com.bkanent.listing.mapper.ListingMapper;
import com.bkanent.listing.mapper.ListingPrivateInfoMapper;
import com.bkanent.listing.service.impl.ListingDomainServiceImpl;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.h2.jdbcx.JdbcDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.util.UUID;

/**
 * ListingMybatisH2Fixture H2 + MyBatis Plus 测试引导。
 * 以真实 SQL 执行素材/敏感资料/在售分页查询（含逻辑删除与 wrapper 条件），供 3.6/3.7/4.1 测试复用。
 */
public final class ListingMybatisH2Fixture implements AutoCloseable {

    /**
     * 字段：jdbc（直接 SQL 断言与造数）。
     */
    public final JdbcTemplate jdbc;
    /**
     * 字段：session（MyBatis 会话，需保持打开）。
     */
    private final SqlSession session;
    /**
     * 字段：listingMapper。
     */
    public final ListingMapper listingMapper;
    /**
     * 字段：assetMapper。
     */
    public final ListingAssetMapper assetMapper;
    /**
     * 字段：privateInfoMapper。
     */
    public final ListingPrivateInfoMapper privateInfoMapper;

    public ListingMybatisH2Fixture() {
        this(java.nio.file.Files.isDirectory(java.nio.file.Path.of("sql/migrations"))
                ? java.nio.file.Path.of(".") : java.nio.file.Path.of(".."));
    }

    public ListingMybatisH2Fixture(java.nio.file.Path root) {
        this(root, true);
    }

    public ListingMybatisH2Fixture(java.nio.file.Path root, boolean createRelistFacts) {
        this(root, createRelistFacts, memoryDataSource());
    }

    private static JdbcDataSource memoryDataSource() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        return dataSource;
    }

    /** 隔离冷重启测试可显式提供全新的文件数据源，原测试仍使用内存。 */
    public ListingMybatisH2Fixture(java.nio.file.Path root, boolean createRelistFacts, JdbcDataSource dataSource) {
        jdbc = new JdbcTemplate(dataSource);
        createTables();
        if (createRelistFacts) {
            // 只读取的源夹具保留实际生命周期查询使用的字段；业务写入夹具自行创建完整结构。
            jdbc.execute("CREATE TABLE listing_status_record(id BIGINT PRIMARY KEY,listing_id BIGINT,action VARCHAR(32),from_status VARCHAR(32),to_status VARCHAR(32),operator_user_id BIGINT,request_id VARCHAR(128))");
            jdbc.execute("CREATE TABLE listing_application(application_id CHAR(36) PRIMARY KEY,listing_id BIGINT,type VARCHAR(16),status VARCHAR(24),delist_record_id BIGINT,submitted_version BIGINT)");
            jdbc.execute("CREATE TABLE listing_application_review(review_id CHAR(36) PRIMARY KEY,application_id CHAR(36),listing_id BIGINT,reviewed_submitted_version BIGINT,resulting_version BIGINT,decision VARCHAR(16),application_status VARCHAR(24),listing_status VARCHAR(32),status_record_id BIGINT,reviewer_user_id BIGINT,decided_at TIMESTAMP(6))");
        }
        applyTradeMarketingMigrations(dataSource, root);
        MybatisConfiguration configuration = new MybatisConfiguration();
        configuration.setEnvironment(new Environment("listing-h2-test", new JdbcTransactionFactory(), dataSource));
        configuration.addMapper(ListingMapper.class);
        configuration.addMapper(ListingAssetMapper.class);
        configuration.addMapper(ListingPrivateInfoMapper.class);
        SqlSessionFactory factory = new MybatisSqlSessionFactoryBuilder().build(configuration);
        session = factory.openSession(true);
        listingMapper = session.getMapper(ListingMapper.class);
        assetMapper = session.getMapper(ListingAssetMapper.class);
        privateInfoMapper = session.getMapper(ListingPrivateInfoMapper.class);
    }

    void clearMapperSessionCache() {
        session.clearCache();
    }

    public static void applyTradeMarketingMigrations(javax.sql.DataSource dataSource, java.nio.file.Path root) {
        // 真实迁移包含候选排除的相反决定表；两处签名 HTTP 夹具使用同一结构。
        for (String migration : java.util.List.of(
                "20261209_listing_primary_signing", "20261209_listing_signing_approval",
                "20261209_listing_signing_cancellation", "20261209_listing_transfer_submission",
                "20261209_listing_transfer_completion", "20261210_listing_transfer_return",
                "20261210_listing_transfer_termination", "20261216_listing_completed_transfer_void",
                "20261228_listing_transfer_private_material_and_void_effect")) {
            var path = root.resolve("sql/migrations/" + migration + ".sql");
            new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                    new org.springframework.core.io.FileSystemResource(path)).execute(dataSource);
        }
    }

    /**
     * 建表：listing_info / listing_asset / listing_private_info（与受管迁移结构一致）。
     */
    private void createTables() {
        jdbc.execute("CREATE TABLE listing_info ("
                + "id BIGINT PRIMARY KEY, broker_id BIGINT, owner_user_id BIGINT, owner_customer_id BIGINT, "
                + "title VARCHAR(255), description VARCHAR(4000), address VARCHAR(512), community_name VARCHAR(128), district_code VARCHAR(32), "
                + "layout VARCHAR(64), area DECIMAL(10,2), total_price DECIMAL(16,6), asking_price_yuan DECIMAL(16,2), "
                + "status VARCHAR(32), floor_level VARCHAR(64), decoration VARCHAR(64), school_zone VARCHAR(255), "
                + "traffic VARCHAR(255), owner_name VARCHAR(128), certificate_no VARCHAR(255), "
                + "property_certificate_url VARCHAR(512), contract_url VARCHAR(512), image_urls CLOB, "
                + "floor_plan_urls CLOB, video_urls CLOB, ocr_status VARCHAR(32), verification_status VARCHAR(32), "
                + "verification_source VARCHAR(64), verification_remark VARCHAR(512), version BIGINT, "
                + "project_name VARCHAR(128), project_address VARCHAR(255), building_no VARCHAR(64), unit_no VARCHAR(64), room_no VARCHAR(64), physical_identity_key VARCHAR(64) UNIQUE, physical_address_guard_key VARCHAR(64) UNIQUE, physical_identity_origin VARCHAR(32), seller_first_actor BIGINT, seller_first_broker BIGINT, seller_first_company BIGINT, seller_first_store BIGINT, seller_first_owner_source_id BIGINT, seller_first_attestation_ref VARCHAR(36), seller_first_source_revision BIGINT, seller_first_bound_ms BIGINT, seller_first_command_hash VARCHAR(64), "
                + "created_at TIMESTAMP NULL, updated_at TIMESTAMP NULL, deleted INT DEFAULT 0)");
        jdbc.execute("CREATE TABLE listing_asset ("
                + "id BIGINT NOT NULL AUTO_INCREMENT, listing_id BIGINT NOT NULL, asset_type VARCHAR(32) NOT NULL, "
                + "storage_key VARCHAR(512) NOT NULL, visibility VARCHAR(16) NOT NULL, sort_order INT NOT NULL DEFAULT 0, "
                + "status VARCHAR(16) NOT NULL, created_by BIGINT NOT NULL, created_at TIMESTAMP NULL, "
                + "updated_at TIMESTAMP NULL, deleted TINYINT NOT NULL DEFAULT 0, PRIMARY KEY (id))");
        jdbc.execute("CREATE TABLE listing_private_info ("
                + "listing_id BIGINT NOT NULL, certificate_no_ciphertext VARBINARY(1024) NULL, "
                + "certificate_key_id VARCHAR(128) NULL, created_at TIMESTAMP NULL, updated_at TIMESTAMP NULL, "
                + "PRIMARY KEY (listing_id))");
    }

    /**
     * 构造真实领域服务（注入 H2 会话 mapper）。
     */
    public ListingDomainServiceImpl newDomainService() {
        ListingDomainServiceImpl service = new ListingDomainServiceImpl();
        ReflectionTestUtils.setField(service, "baseMapper", listingMapper);
        return service;
    }

    /**
     * 造数：插入一条房源（其余列可后续 UPDATE 补充）。
     */
    public void insertListing(long id, long brokerId, String status, String updatedAt,
                              BigDecimal area, BigDecimal askingYuan, BigDecimal totalWan,
                              String districtCode, String communityName, String layout, int deleted) {
        jdbc.update("INSERT INTO listing_info (id, broker_id, status, updated_at, area, asking_price_yuan, "
                        + "total_price, district_code, community_name, layout, deleted, version, title, address) "
                        + "VALUES (?,?,?,?,?,?,?,?,?,?,?,0,'测试房源','测试地址')",
                id, brokerId, status, Timestamp.valueOf(updatedAt), area, askingYuan, totalWan,
                districtCode, communityName, layout, deleted);
    }

    @Override
    public void close() {
        session.close();
    }
}
