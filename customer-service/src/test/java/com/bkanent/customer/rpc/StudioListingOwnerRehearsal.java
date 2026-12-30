package com.bkanent.customer.rpc;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.bkanent.common.rpc.CustomerProfileVerifyRpcService;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.customer.config.CustomerAuthorizationProperties;
import com.bkanent.customer.config.CustomerProfileVerifyProperties;
import com.bkanent.customer.mapper.CustomerMapper;
import com.bkanent.customer.service.impl.CustomerDomainServiceImpl;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.*;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import java.security.PublicKey;
import java.util.Map;
import java.util.Objects;
import static com.bkanent.common.listing.StudioListingApplication.LISTING;

/** 隔离组合验收用真实 Customer Provider、Mapper、角色源和只读事务；仅测试本人源，不合成证件。 */
public final class StudioListingOwnerRehearsal implements AutoCloseable {
    private final EmbeddedDatabase db;
    private final CustomerProfileVerifyRpcService rpc;
    private final long owner;
    private StudioListingOwnerRehearsal(EmbeddedDatabase db, CustomerProfileVerifyRpcService rpc, long owner) {
        this.db = db; this.rpc = rpc; this.owner = owner;
    }
    public static StudioListingOwnerRehearsal open(String authorityKeyId, PublicKey authority, String listingKeyId,
            String sharedSecret, long ownerCustomerId, long ownerUserId, long brokerId, long revision) throws Exception {
        return open(Map.of(authorityKeyId, ServiceIdentityCrypto.encodePublicKey(authority)), listingKeyId,
                sharedSecret, ownerCustomerId, ownerUserId, brokerId, revision);
    }
    /** 对话经纪人与独立审核人的原入口分别使用其实际验签公钥。 */
    public static StudioListingOwnerRehearsal open(Map<String,String> encodedAuthorityKeys, String listingKeyId,
            String sharedSecret, long ownerCustomerId, long ownerUserId, long brokerId, long revision) throws Exception {
        var db = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build();
        try {
            var jdbc = new JdbcTemplate(db); jdbc.execute("SET MODE MySQL");
            jdbc.execute("CREATE TABLE customer_profile(id BIGINT PRIMARY KEY, profile_type VARCHAR(16), owner_user_id BIGINT, broker_id BIGINT, deleted INT, identity_revision BIGINT)");
            jdbc.execute("CREATE TABLE customer_profile_role(profile_id BIGINT PRIMARY KEY, role_code VARCHAR(16), owner_user_id BIGINT, broker_id BIGINT, role_version BIGINT)");
            jdbc.update("INSERT INTO customer_profile VALUES(?,'OWNER',?,?,0,?)",ownerCustomerId,ownerUserId,brokerId,revision);
            jdbc.update("INSERT INTO customer_profile_role VALUES(?,'OWNER',?,?,1)",ownerCustomerId,ownerUserId,brokerId);
            var config = new MybatisConfiguration(); config.setMapUnderscoreToCamelCase(true);
            var factory = new MybatisSqlSessionFactoryBean(); factory.setConfiguration(config); factory.setDataSource(db);
            var sessions = new SqlSessionTemplate(Objects.requireNonNull(factory.getObject())); config.addMapper(CustomerMapper.class);
            var domain = new CustomerDomainServiceImpl();
            ReflectionTestUtils.setField(domain, "baseMapper", sessions.getMapper(CustomerMapper.class));
            var roleStore = Class.forName("com.bkanent.customer.service.impl.CustomerProfileRoleStore").getDeclaredConstructor(JdbcTemplate.class);
            roleStore.setAccessible(true); ReflectionTestUtils.setField(domain, "profileRoles", roleStore.newInstance(jdbc));
            var transport = new CustomerProfileVerifyProperties();
            var peer = new CustomerProfileVerifyProperties.TrustedCaller(); peer.setCallerService(LISTING); peer.setSecret(sharedSecret);
            transport.setTrustedCallers(Map.of(listingKeyId, peer));
            var auth = new CustomerAuthorizationProperties(); auth.setEnabled(true);
            auth.setAuthorityPublicKeys(encodedAuthorityKeys);
            var identity = new CustomerRpcIdentity(transport, auth); identity.setStudioV3(true);
            var provider = new CustomerProfileVerifyRpcServiceImpl(identity, domain);
            var proxy = new ProxyFactory(provider);
            proxy.addAdvice(new TransactionInterceptor(new JdbcTransactionManager(db), new AnnotationTransactionAttributeSource()));
            return new StudioListingOwnerRehearsal(db, (CustomerProfileVerifyRpcService) proxy.getProxy(), ownerCustomerId);
        } catch (Exception | AssertionError error) { db.shutdown(); throw error; }
    }
    public CustomerProfileVerifyRpcService rpc() { return rpc; }
    public void changeSourceRevision(long revision) {
        new JdbcTemplate(db).update("UPDATE customer_profile SET identity_revision=? WHERE id=?",revision,owner);
    }
    public void removeSourceRole() {
        new JdbcTemplate(db).update("DELETE FROM customer_profile_role WHERE profile_id=?",owner);
    }
    @Override public void close() { db.shutdown(); }
}
