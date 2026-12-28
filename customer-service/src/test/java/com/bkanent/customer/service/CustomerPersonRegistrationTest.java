package com.bkanent.customer.service;

import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.customer.model.CustomerRegistrationRequest;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.*;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.mock;

class CustomerPersonRegistrationTest {
    private EmbeddedDatabase database;
    private JdbcTemplate jdbc;
    private CustomerPersonRegistrationService registration;
    private CustomerIdentityAttestationService identity;
    private CustomerPersonStore people;
    private final String attest=CustomerIdentityAttestationService.ATTEST;

    @BeforeEach void setup(){
        database=new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build();
        jdbc=new JdbcTemplate(database);
        jdbc.execute("SET MODE MySQL");
        jdbc.execute("""
            CREATE TABLE customer_profile(id BIGINT PRIMARY KEY,profile_type VARCHAR(32),name VARCHAR(64),mobile VARCHAR(32),
             wechat_no VARCHAR(64),gender VARCHAR(16),owner_user_id BIGINT,broker_id BIGINT,deleted INT,identity_revision BIGINT)
            """);
        jdbc.update("""
            INSERT INTO customer_profile(id,profile_type,name,mobile,owner_user_id,broker_id,deleted,identity_revision) VALUES
            (1,'OWNER','Synthetic Person','+12025550155',21,41,0,0),
            (2,'CUSTOMER','Synthetic Person','+12025550155',22,42,0,0),
            (3,'CUSTOMER','Synthetic Person','+12025550155',23,43,0,0),
            (4,'CUSTOMER','Synthetic Other','+12025550155',21,41,0,0),
            (5,'CUSTOMER','Synthetic Person','+12025550155',22,42,0,0)
            """);
        jdbc.execute("CREATE TABLE customer_profile_role(profile_id BIGINT PRIMARY KEY,role_code VARCHAR(16),owner_user_id BIGINT,broker_id BIGINT,role_version BIGINT)");
        jdbc.update("INSERT INTO customer_profile_role SELECT id,profile_type,owner_user_id,broker_id,1 FROM customer_profile");
        jdbc.execute("CREATE TABLE customer_profile_original_store(profile_id BIGINT PRIMARY KEY,company_id BIGINT)");
        jdbc.execute("CREATE TABLE customer_profile_creation_origin(profile_id BIGINT PRIMARY KEY,company_id BIGINT)");
        jdbc.update("INSERT INTO customer_profile_original_store VALUES(1,51),(2,51),(3,52),(4,51)");
        jdbc.execute("CREATE TABLE customer_identity_key_guard(guard_id INT PRIMARY KEY,key_fingerprint BINARY(32))");
        jdbc.update("INSERT INTO customer_identity_key_guard VALUES(1,NULL)");
        jdbc.execute("""
            CREATE TABLE customer_identity_attestation(profile_id BIGINT PRIMARY KEY,attestation_id CHAR(36) UNIQUE,
             document_lookup_key BINARY(32) UNIQUE,profile_fingerprint BINARY(32),verified_by_user_id BIGINT,verified_at_ms BIGINT)
            """);
        jdbc.execute("CREATE TABLE customer_identity_attestation_history(attestation_id CHAR(36) PRIMARY KEY,profile_id BIGINT,profile_fingerprint BINARY(32),verified_by_user_id BIGINT,verified_at_ms BIGINT,superseded_at_ms BIGINT)");
        jdbc.execute("""
            CREATE TABLE customer_person(person_id CHAR(36) PRIMARY KEY,anchor_profile_id BIGINT UNIQUE,name VARCHAR(64),
             mobile VARCHAR(32),wechat_no VARCHAR(64),gender VARCHAR(16),person_version BIGINT DEFAULT 1,observed_ms BIGINT)
            """);
        jdbc.execute("""
            CREATE TABLE customer_person_source(profile_id BIGINT PRIMARY KEY,provisional_person_id CHAR(36) UNIQUE,
             person_id CHAR(36),role_code VARCHAR(16),archived_by_user_id BIGINT,archived_ms BIGINT,archive_attestation_id CHAR(36))
            """);
        jdbc.execute("CREATE TABLE customer_person_identity(person_id CHAR(36) PRIMARY KEY,canonical_profile_id BIGINT UNIQUE,current_attestation_id CHAR(36))");
        jdbc.execute("CREATE TABLE customer_owner_source_confirmation(profile_id BIGINT NOT NULL,identity_revision BIGINT NOT NULL,canonical_attestation_id VARCHAR(36) NOT NULL,person_id VARCHAR(36) NOT NULL,source_fingerprint BINARY(32) NOT NULL,verified_by_user_id BIGINT NOT NULL,verified_at_ms BIGINT NOT NULL,PRIMARY KEY(profile_id,identity_revision,canonical_attestation_id))");
        jdbc.execute("CREATE TABLE customer_buyer_source_confirmation(profile_id BIGINT NOT NULL,identity_revision BIGINT NOT NULL,canonical_attestation_id VARCHAR(36) NOT NULL,person_id VARCHAR(36) NOT NULL,source_fingerprint BINARY(32) NOT NULL,verified_by_user_id BIGINT NOT NULL,verified_at_ms BIGINT NOT NULL,PRIMARY KEY(profile_id,identity_revision,canonical_attestation_id))");
        jdbc.execute("""
            CREATE TABLE customer_person_registration_receipt(actor_user_id BIGINT,request_id VARCHAR(96),request_hash BINARY(32),
             role_code VARCHAR(16),mode_code VARCHAR(16),broker_id BIGINT,receipt_id CHAR(36) UNIQUE,result_state VARCHAR(32),
             source_profile_id BIGINT,temporary_buyer_ref CHAR(36),recorded_ms BIGINT,PRIMARY KEY(actor_user_id,request_id))
            """);
        byte[] key=new byte[32];new java.security.SecureRandom().nextBytes(key);
        // H2 专注服务投影视图；实际受管 SQL 另由隔离 MySQL 验收。
        jdbc.execute("""
            CREATE VIEW customer_person_role AS SELECT DISTINCT s.person_id,s.role_code
            FROM customer_person_source s JOIN customer_profile p ON p.id=s.profile_id AND p.deleted=0
            JOIN customer_profile_role r ON r.profile_id=p.id AND r.role_code=s.role_code
            WHERE s.role_code=p.profile_type AND r.owner_user_id=p.owner_user_id AND r.broker_id=p.broker_id AND r.role_version>=1
            """);
        identity=new CustomerIdentityAttestationService(jdbc,Base64.getEncoder().encodeToString(key));
        people=new CustomerPersonStore(jdbc);
        identity.bindPersonStore(people);
        var target=new CustomerPersonRegistrationService(jdbc,new ObjectMapper(),mock(CustomerManagementService.class),
                mock(CustomerTemporaryBuyerService.class),identity);
        var proxy=new ProxyFactory(target);
        proxy.addAdvice(new TransactionInterceptor(new JdbcTransactionManager(database),new AnnotationTransactionAttributeSource()));
        registration=(CustomerPersonRegistrationService)proxy.getProxy();
    }
    @AfterEach void close(){database.shutdown();}

    // 复用本域的真实正式档案核验和 Mapper，仅在隔离测试中向跨域验证夹具提供数据。
    OwnerTradeCustomerRehearsal ownerTradeBridge(String authorityKeyId, java.security.PublicKey authorityKey, String secret) throws Exception {
        jdbc.update("""
            INSERT INTO customer_profile(id,profile_type,name,mobile,owner_user_id,broker_id,deleted,identity_revision)
            VALUES(901,'OWNER','Synthetic Interview Owner','+12025550177',123,41,0,0)
            """);
        jdbc.update("INSERT INTO customer_profile_role(profile_id,role_code,owner_user_id,broker_id,role_version) VALUES(901,'OWNER',123,41,1)");
        jdbc.update("INSERT INTO customer_profile_original_store(profile_id,company_id) VALUES(901,101)");
        try(var owner=scope(123,41,101,attest)) {
            registration.register(check("interview-bridge-owner","OWNER",901,173,"Synthetic Interview Owner"));
        }
        var configuration=new com.baomidou.mybatisplus.core.MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        var factory=new com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean();
        factory.setConfiguration(configuration);factory.setDataSource(database);
        var sessions=new org.mybatis.spring.SqlSessionTemplate(java.util.Objects.requireNonNull(factory.getObject()));
        configuration.addMapper(com.bkanent.customer.mapper.CustomerMapper.class);
        var domain=new com.bkanent.customer.service.impl.CustomerDomainServiceImpl();
        org.springframework.test.util.ReflectionTestUtils.setField(domain,"baseMapper",sessions.getMapper(com.bkanent.customer.mapper.CustomerMapper.class));
        var roleCtor=Class.forName("com.bkanent.customer.service.impl.CustomerProfileRoleStore").getDeclaredConstructor(JdbcTemplate.class);
        roleCtor.setAccessible(true);
        org.springframework.test.util.ReflectionTestUtils.setField(domain,"profileRoles",roleCtor.newInstance(jdbc));
        var config=new com.bkanent.customer.config.CustomerProfileVerifyProperties();
        config.setOwnerTradeInterviewSecret(secret);
        var authorization=new com.bkanent.customer.config.CustomerAuthorizationProperties();
        authorization.setAuthorityPublicKeys(Map.of(authorityKeyId,com.bkanent.common.security.ServiceIdentityCrypto.encodePublicKey(authorityKey)));
        var rpc=new com.bkanent.customer.rpc.CustomerProfileVerifyRpcServiceImpl(new com.bkanent.customer.rpc.CustomerRpcIdentity(config,authorization),domain);
        org.springframework.test.util.ReflectionTestUtils.setField(rpc,"formalOwners",identity);
        var real=identity.currentFormalOwnerSourceEvidence(901,101);
        assertThat(real).isNotNull();
        return new OwnerTradeCustomerRehearsal(this,rpc,UUID.fromString(real.attestationRef()),real.identityRevision());
    }

    void invalidateOwnerTradeBridge() {
        assertThat(jdbc.update("UPDATE customer_profile SET identity_revision=identity_revision+1 WHERE id=901")).isOne();
    }

    @Test
    void signedOwnerTradeProviderUsesRealFormalCurrentOwnerSourceAndRejectsBuyerAndDrift() throws Exception {
        // 真实归档/核验、档案 mapper 与角色真源共用 H2；只构造合成签入用户和服务密钥。
        try(var owner=scope(21,41,51,attest)){registration.register(check("owner-trade-real-owner","OWNER",1,151,"Synthetic Person"));}
        try(var buyer=scope(22,42,51,attest)){registration.register(check("owner-trade-real-buyer","CUSTOMER",2,151,"Synthetic Person"));}
        var configuration=new com.baomidou.mybatisplus.core.MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        var factory=new com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean();
        factory.setConfiguration(configuration);factory.setDataSource(database);
        var sessions=new org.mybatis.spring.SqlSessionTemplate(java.util.Objects.requireNonNull(factory.getObject()));
        configuration.addMapper(com.bkanent.customer.mapper.CustomerMapper.class);
        var domain=new com.bkanent.customer.service.impl.CustomerDomainServiceImpl();
        org.springframework.test.util.ReflectionTestUtils.setField(domain,"baseMapper",sessions.getMapper(com.bkanent.customer.mapper.CustomerMapper.class));
        var roleCtor=Class.forName("com.bkanent.customer.service.impl.CustomerProfileRoleStore").getDeclaredConstructor(JdbcTemplate.class);
        roleCtor.setAccessible(true);
        org.springframework.test.util.ReflectionTestUtils.setField(domain,"profileRoles",roleCtor.newInstance(jdbc));
        var kp=java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        String key="formal-owner-trade-auth",secret="synthetic-interview-customer-provider-0123456789",callerKey="interview-owner-trade-current";
        var config=new com.bkanent.customer.config.CustomerProfileVerifyProperties();
        config.setOwnerTradeInterviewSecret(secret);
        var authorization=new com.bkanent.customer.config.CustomerAuthorizationProperties();
        authorization.setAuthorityPublicKeys(Map.of(key,com.bkanent.common.security.ServiceIdentityCrypto.encodePublicKey(kp.getPublic())));
        var rpc=new com.bkanent.customer.rpc.CustomerProfileVerifyRpcServiceImpl(new com.bkanent.customer.rpc.CustomerRpcIdentity(config,authorization),domain);
        org.springframework.test.util.ReflectionTestUtils.setField(rpc,"formalOwners",identity);
        var real=identity.currentFormalOwnerSourceEvidence(1,51);
        assertThat(real).isNotNull();
        var ops=List.of("interview.initiate","customer.read","listing.transfer.evidence.write.own");
        assertThat(ownerTradeRead(rpc,kp,key,secret,callerKey,21,41,51,1,real.attestationRef(),real.identityRevision(),ops)).isTrue();
        assertThat(ownerTradeRead(rpc,kp,key,secret,callerKey,22,42,51,2,real.attestationRef(),0,ops)).isFalse();
        assertThat(ownerTradeRead(rpc,kp,key,secret,callerKey,22,42,51,1,real.attestationRef(),real.identityRevision(),ops)).isFalse();
        assertThat(ownerTradeRead(rpc,kp,key,secret,callerKey,21,41,52,1,real.attestationRef(),real.identityRevision(),ops)).isFalse();
        assertThat(ownerTradeRead(rpc,kp,key,secret,callerKey,21,41,51,1,real.attestationRef(),real.identityRevision()+1,ops)).isFalse();
        assertThatThrownBy(()->ownerTradeRead(rpc,kp,key,secret,callerKey,21,41,51,1,real.attestationRef(),real.identityRevision(),List.of("customer.read","interview.initiate")))
                .isInstanceOf(com.bkanent.common.rag.RagException.class);
        jdbc.update("UPDATE customer_profile SET identity_revision=identity_revision+1 WHERE id=1");
        assertThat(ownerTradeRead(rpc,kp,key,secret,callerKey,21,41,51,1,real.attestationRef(),real.identityRevision(),ops)).isFalse();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_identity_attestation",Integer.class)).isOne();
    }

    private boolean ownerTradeRead(com.bkanent.customer.rpc.CustomerProfileVerifyRpcServiceImpl rpc,
          java.security.KeyPair keys,String signer,String keySecret,String callerKey,long actor,long broker,long company,
          long id,String attestation,long revision,List<String> ops){
        long n=java.time.Instant.now().getEpochSecond();
        String nonce=java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        String a=Long.toString(actor),hash="a".repeat(64);
        var ids=Map.of("BROKER",broker,AuthzContract.COMPANY_IDENTITY,company);
        var snap=com.bkanent.common.authz.AuthzSignature.sign(new com.bkanent.common.authz.AuthorizationSnapshot(a,1,1,false,ops,null,ids,
                AuthzContract.ALGORITHM,signer,null),keys.getPrivate());
        var ph=com.bkanent.common.authz.AuthzCanonicalHash.snapshotHash(snap);
        var ctx=com.bkanent.common.authz.AuthzSignature.sign(new com.bkanent.common.authz.AuthorizationContext(a,1,0,ph,ops,
                "interview-service",UUID.randomUUID().toString(),null,null,hash,hash,nonce,n,n+60,n+300,ids,
                AuthzContract.ALGORITHM,signer,null),keys.getPrivate());
        var fresh=com.bkanent.common.authz.AuthzSignature.sign(new com.bkanent.common.authz.AuthzFreshness(a,1,0,
                com.bkanent.common.authz.AuthorizationStatus.ACTIVE,ph,n,n+30,nonce,AuthzContract.ALGORITHM,signer,null),keys.getPrivate());
        var auth=new com.bkanent.common.authz.AuthzResponse(snap,ctx,fresh);
        var req=new com.bkanent.common.interview.OwnerTradeInterview.OwnerRequest(UUID.randomUUID().toString(),id,attestation,revision,
                company,"owner-trade:"+"b".repeat(64),com.bkanent.common.interview.OwnerTradeInterview.Purpose.OPEN,
                com.bkanent.common.authz.AuthzCanonicalHash.signedResponseHash(auth));
        byte[] secret=keySecret.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var wire=com.bkanent.common.rag.RagRequestSigner.sign(new com.bkanent.common.rag.RagAuthEnvelope(1,callerKey,"customer-service",
                "interview-service",com.bkanent.common.rag.RagOperation.READ,req.requestId(),req.hash(),
                com.bkanent.common.rag.RagActorMode.USER,a,n,n+8,null,null),secret);
        var reply=rpc.verifyOwnerTradeInterview(req,wire,auth);
        com.bkanent.common.rag.RagRequestSigner.verify(reply.proof(),com.bkanent.common.interview.OwnerTradeInterview.ownerProofHash(req.hash(),reply.verified()),
                "interview-service",com.bkanent.common.rag.RagOperation.READ,req.requestId(),null,
                new com.bkanent.common.rag.RagSigningKey(callerKey,"customer-service",null,Set.of(com.bkanent.common.rag.RagOperation.READ),secret),java.time.Instant.now());
        return reply.verified();
    }

    @Test void oneConfirmedPersonAcrossOwnSourcesDifferentRolesWithoutAnyNewBusinessPermission(){
        var owner=check("owner","OWNER",1,151,"Synthetic Person");
        var buyer=check("buyer","CUSTOMER",2,151,"Synthetic Person");
        CustomerPersonRegistrationService.Receipt original;
        try(var scope=scope(21,41,51,attest)){
            original=registration.register(owner);
            assertThat(original.status()).isEqualTo("IDENTITY_CONFIRMED");
            assertThat(registration.register(owner)).isEqualTo(original);
        }
        try(var scope=scope(22,42,51,attest)){
            var archive=registration.register(buyer);
            assertThat(archive.status()).isEqualTo("IDENTITY_ARCHIVED");
            assertThat(archive.sourceProfileId()).isEqualTo(2L);
            assertThat(registration.register(buyer)).isEqualTo(archive);
            assertThatThrownBy(()->registration.register(check("buyer","CUSTOMER",2,152,"Synthetic Person"))).isInstanceOf(AuthzException.class);
            assertThatThrownBy(()->registration.register(owner)).isInstanceOf(AuthzException.class);
            assertThatThrownBy(()->registration.register(check("unknown","CUSTOMER",5,151,"Synthetic Person"))).isInstanceOf(AuthzException.class);
        }
        try(var scope=scope(23,43,52,attest)){
            assertThatThrownBy(()->registration.register(check("foreign","CUSTOMER",3,151,"Synthetic Person"))).isInstanceOf(AuthzException.class);
        }
        try(var scope=scope(21,41,51,attest)){
            assertThatThrownBy(()->registration.register(check("name","CUSTOMER",4,151,"Synthetic Other"))).isInstanceOf(AuthzException.class);
        }
        try(var scope=scope(22,42,51,CustomerIdentityAttestationService.READ)){
            assertThatThrownBy(()->registration.register(buyer)).isInstanceOf(AuthzException.class);
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_identity_attestation",Integer.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_person_identity",Integer.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT COUNT(DISTINCT person_id) FROM customer_person_source",Integer.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_person_source WHERE person_id<>provisional_person_id AND archived_by_user_id=22",Integer.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_person_registration_receipt",Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_profile_role WHERE (profile_id=1 AND owner_user_id=21 AND role_code='OWNER') OR (profile_id=2 AND owner_user_id=22 AND role_code='CUSTOMER')",Integer.class)).isEqualTo(2);
    }

    @Test void ownBuyerProjectEvidenceRequiresCurrentExactConfirmedPersonSourceAndOperation() {
        try(var a=scope(21,41,51,attest)){
            registration.register(check("canonical-owner-project","OWNER",1,151,"Synthetic Person"));
        }
        try(var b=scope(22,42,51,"customer.inquiry.write.own")){
            assertThat(identity.currentOwnBuyerProjectSourceEvidence(2,51)).isNull();
        }
        try(var b=scope(22,42,51,attest)){
            assertThat(registration.register(check("own-buyer-project","CUSTOMER",2,151,"Synthetic Person")).status()).isEqualTo("IDENTITY_ARCHIVED");
        }
        CustomerIdentityAttestationService.BuyerProjectSourceEvidence proof;
        var signingBuyer=identity.requireOwnBuyerForVerifiedCollaboration(2,22,42L,51L);
        assertThat(signingBuyer.profileId()).isEqualTo(2L);
        assertThat(signingBuyer.attestationId()).isEqualTo(jdbc.queryForObject("SELECT attestation_id FROM customer_identity_attestation WHERE profile_id=1",String.class));
        assertThatThrownBy(()->identity.requireOwnBuyerForVerifiedCollaboration(2,21,41L,51L)).isInstanceOf(AuthzException.class);
        try(var b=scope(22,42,51,"customer.inquiry.write.own")){
            proof=identity.currentOwnBuyerProjectSourceEvidence(2,51);
            assertThat(proof).isNotNull();
            assertThat(proof.personId()).isEqualTo(jdbc.queryForObject("SELECT person_id FROM customer_person_source WHERE profile_id=1",String.class));
            assertThat(proof.attestationRef()).isEqualTo(jdbc.queryForObject("SELECT attestation_id FROM customer_identity_attestation WHERE profile_id=1",String.class));
        }
        try(var a=scope(21,41,51,"customer.inquiry.write.own")){
            assertThatThrownBy(()->identity.currentOwnBuyerProjectSourceEvidence(2,51)).isInstanceOf(AuthzException.class);
        }
        try(var b=scope(22,42,51,"customer.identity.read.own")){
            assertThatThrownBy(()->identity.currentOwnBuyerProjectSourceEvidence(2,51)).isInstanceOf(AuthzException.class);
        }
        jdbc.update("UPDATE customer_profile SET identity_revision=identity_revision+1 WHERE id=2");
        try(var b=scope(22,42,51,"customer.inquiry.write.own")){
            assertThat(identity.currentOwnBuyerProjectSourceEvidence(2,51)).isNull();
        }
        try(var b=scope(22,42,51,attest)){
            registration.register(check("own-buyer-project-reverified","CUSTOMER",2,151,"Synthetic Person"));
        }
        try(var b=scope(22,42,51,"customer.inquiry.write.own")){
            var current=identity.currentOwnBuyerProjectSourceEvidence(2,51);
            assertThat(current.personId()).isEqualTo(proof.personId());
            assertThat(current.identityRevision()).isEqualTo(proof.identityRevision()+1);
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_buyer_source_confirmation WHERE profile_id=2",Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_identity_attestation",Integer.class)).isOne();
    }

    @Test void archivedOwnerRequiresItsOwnCurrentVersionBeforeAttribution() {
        try(var b=scope(22,42,51,attest)){
            registration.register(check("canonical-buyer","CUSTOMER",2,151,"Synthetic Person"));
        }
        assertThat(identity.currentFormalOwnerEvidence(1,51)).isNull();
        try(var a=scope(21,41,51,attest)){
            assertThat(registration.register(check("own-owner-verified","OWNER",1,151,"Synthetic Person")).status()).isEqualTo("IDENTITY_ARCHIVED");
        }
        var proof=identity.currentFormalOwnerEvidence(1,51);
        assertThat(proof).isNotNull();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_identity_attestation",Integer.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_owner_source_confirmation WHERE profile_id=1",Integer.class)).isOne();
        // 当前源身份修订变化后旧核验证据只作为历史；不得由共同人员姓名替代当前核实。
        jdbc.update("UPDATE customer_profile SET identity_revision=identity_revision+1 WHERE id=1");
        assertThat(identity.currentFormalOwnerEvidence(1,51)).isNull();
        try(var a=scope(21,41,51,attest)){
            registration.register(check("own-owner-reverified","OWNER",1,151,"Synthetic Person"));
        }
        assertThat(identity.currentFormalOwnerEvidence(1,51)).isEqualTo(proof);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_owner_source_confirmation WHERE profile_id=1",Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_identity_attestation",Integer.class)).isOne();
    }

    @Test void onePersonTwoRolesMultipleSourceOwnersAndCurrentProofOnly(){
        try(var a=scope(21,41,51,attest)){
            registration.register(check("person-owner","OWNER",1,151,"Synthetic Person"));
        }
        try(var b=scope(22,42,51,attest)){
            registration.register(check("person-buyer","CUSTOMER",2,151,"Synthetic Person"));
        }
        try(var foreign=scope(23,43,52,attest)){
            registration.register(check("foreign-person","CUSTOMER",3,152,"Synthetic Person"));
        }
        jdbc.update("UPDATE customer_profile SET name='Synthetic Person' WHERE id=4");
        try(var a=scope(21,41,51,attest)){
            registration.register(check("person-second-buyer","CUSTOMER",4,151,"Synthetic Person"));
        }
        jdbc.update("UPDATE customer_profile SET mobile='+12025550156' WHERE id=2");
        jdbc.update("UPDATE customer_profile SET mobile='+12025550157' WHERE id=4");
        final String person=jdbc.queryForObject("SELECT person_id FROM customer_person_source WHERE profile_id=1",String.class);
        var dto=Map.of(1L,profile(1,"OWNER","+12025550155",41L),2L,profile(2,"CUSTOMER","+12025550156",42L),
                3L,profile(3,"CUSTOMER","+12025550155",43L),4L,profile(4,"CUSTOMER","+12025550157",41L),
                5L,profile(5,"CUSTOMER","+12025550155",42L));
        var manager=mock(CustomerManagementService.class);
        org.mockito.Mockito.when(manager.searchProfiles(org.mockito.ArgumentMatchers.any())).thenAnswer(invocation->{
            com.bkanent.customer.model.CustomerQueryRequest query=invocation.getArgument(0);
            // 即使存储替身返回多个候选，真实 Person 投影仍按各自当前来源授权。
            return dto.values().stream().filter(x->query.profileType().equals(x.profileType())).toList();
        });
        org.mockito.Mockito.when(manager.getProfileForRole(org.mockito.ArgumentMatchers.anyLong(),org.mockito.ArgumentMatchers.anyString()))
                .thenAnswer(invocation->dto.get((Long)invocation.getArgument(0)));
        var projections=new CustomerPersonRoleProjectionService(manager,people,identity);
        try(var a=scope(21,41,51,"customer.read")){
            var owner=projections.detail(person,"OWNER");
            var buyer=projections.detail(person,"CUSTOMER");
            assertThat(owner.personalBase().name()).isEqualTo("Synthetic Person");
            assertThat(owner.sources()).hasSize(1);
            assertThat(owner.sources().get(0).sourceProfileId()).isEqualTo(1L);
            assertThat(owner.sources().get(0).buyer()).isNull();
            assertThat(buyer.sources()).hasSize(1);
            assertThat(buyer.sources().get(0).sourceProfileId()).isEqualTo(4L);
            assertThat(buyer.sources().get(0).owner()).isNull();
            assertThat(buyer.sources().get(0).personal().mobile()).isEqualTo("+12025550157");
            assertThat(projections.list("CUSTOMER",null,null)).hasSize(1);
        }
        try(var b=scope(22,42,51,"customer.read")){
            assertThatThrownBy(()->projections.detail(person,"OWNER")).isInstanceOf(AuthzException.class);
            var own=projections.detail(person,"CUSTOMER");
            assertThat(own.sources()).hasSize(1);
            assertThat(own.sources().get(0).sourceProfileId()).isEqualTo(2L);
            assertThat(own.sources().get(0).personal().mobile()).isEqualTo("+12025550156");
        }
        try(var wide=scope(21,41,51,"customer.read.all")){
            assertThat(projections.detail(person,"CUSTOMER").sources()).extracting(
                    com.bkanent.customer.model.CustomerPersonRoleView.Source::sourceProfileId).containsExactlyInAnyOrder(2L,4L);
            assertThat(projections.list("CUSTOMER",null,null)).hasSize(1); // 异公司与未知跨负责人来源不泄漏
        }
        try(var no=scope(21,41,51,"customer.match.all")){
            assertThatThrownBy(()->projections.detail(person,"CUSTOMER")).isInstanceOf(AuthzException.class);
        }
        jdbc.update("UPDATE customer_profile SET identity_revision=identity_revision+1 WHERE id=1");
        try(var b=scope(22,42,51,"customer.read")){
            assertThat(projections.detail(person,"CUSTOMER").personalBase().name()).isNull();
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_person_role WHERE person_id=?",Integer.class,person)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_person_source WHERE person_id=?",Integer.class,person)).isEqualTo(3);
    }

    @Test void actualSharedContactChangesOnlyConfirmedProjectionAndExactVersionReceipt() {
        // 独立受控数据库型服务回归；原身份、角色、证据使用真实登记方法，远端仅测试替身。
        try(var a=scope(21,41,51,attest)){registration.register(check("contact-owner","OWNER",1,151,"Synthetic Person"));}
        try(var a=scope(22,42,51,attest)){registration.register(check("contact-buyer","CUSTOMER",2,151,"Synthetic Person"));}
        jdbc.update("INSERT INTO customer_profile(id,profile_type,name,mobile,owner_user_id,broker_id,deleted,identity_revision) VALUES(6,'OWNER','Synthetic Person','+12025550156',22,42,0,0)");
        jdbc.update("INSERT INTO customer_profile_role VALUES(6,'OWNER',22,42,1)");
        jdbc.update("INSERT INTO customer_profile_original_store VALUES(6,51)");
        try(var a=scope(22,42,51,attest)){registration.register(check("contact-owner-second","OWNER",6,151,"Synthetic Person"));}
        jdbc.execute("""
                CREATE TABLE customer_person_shared_contact(person_id VARCHAR(36) PRIMARY KEY,mobile VARCHAR(32),wechat_no VARCHAR(64),
                    confirmed_version BIGINT,confirmed_by_user_id BIGINT,confirmed_ms BIGINT)
                """);
        jdbc.execute("""
                CREATE TABLE customer_person_shared_contact_change(actor_user_id BIGINT,request_id VARCHAR(96),command_digest VARCHAR(64),
                  person_id VARCHAR(36),source_profile_id BIGINT,listing_id BIGINT,listing_version BIGINT,company_id BIGINT,binding_ref VARCHAR(64),
                  permission_revision BIGINT,prior_version BIGINT,resulting_version BIGINT,prior_confirmed BOOLEAN,prior_mobile VARCHAR(32),
                  prior_wechat_no VARCHAR(64),new_mobile VARCHAR(32),new_wechat_no VARCHAR(64),recorded_ms BIGINT,PRIMARY KEY(actor_user_id,request_id))
                """);
        var actualPerson=jdbc.queryForObject("SELECT person_id FROM customer_person_source WHERE profile_id=1",String.class);
        var before=jdbc.queryForList("SELECT id,profile_type,name,mobile,owner_user_id,broker_id,identity_revision FROM customer_profile ORDER BY id");
        var proofBefore=jdbc.queryForList("SELECT profile_id,attestation_id,verified_by_user_id,verified_at_ms FROM customer_identity_attestation");
        var readMock=mock(ListingInquiryVerifyClient.class);
        String op=com.bkanent.common.rag.ListingOwnerContactReadRequest.OWN;
        var proxy=new ProxyFactory(new CustomerOwnerContactService(jdbc,readMock,identity));
        proxy.addAdvice(new TransactionInterceptor(new JdbcTransactionManager(database),new AnnotationTransactionAttributeSource()));
        var service=(CustomerOwnerContactService)proxy.getProxy();
        org.mockito.Mockito.when(readMock.readOwnerContact(org.mockito.ArgumentMatchers.anyLong(),org.mockito.ArgumentMatchers.anyList(),org.mockito.ArgumentMatchers.anyBoolean()))
            .thenAnswer(call->{
                long listing=call.getArgument(0),actor=com.bkanent.common.authz.AuthzRequestScope.actorId();
                java.util.List<Long> sources=call.getArgument(1);
                if(actor!=22&&actor!=21)throw new AuthzException(com.bkanent.common.authz.AuthzErrorCode.PERMISSION_DENIED);
                long source=listing==100?1:6; // 同人两原OWNER源，当前房源经办不必是原档经办。
                long now=java.time.Instant.now().getEpochSecond();
                var auth=new com.bkanent.common.rag.RagAuthEnvelope(1,"fixture","customer-service","listing-master-service",
                    com.bkanent.common.rag.RagOperation.READ,"proof","a".repeat(64),com.bkanent.common.rag.RagActorMode.USER,
                    Long.toString(actor),now,now+20,null,null);
                var own=sources.isEmpty()?java.util.List.<com.bkanent.common.rpc.ListingOwnerContactReadReply.Owned>of():
                    java.util.List.of(new com.bkanent.common.rpc.ListingOwnerContactReadReply.Owned(listing,5,"Synthetic Listing","ON_SALE"));
                if(!sources.isEmpty())assertThat(sources).containsExactly(1L,6L);
                return new com.bkanent.common.rpc.ListingOwnerContactReadReply("proof",listing,5,source,51,actor,actor==22?42:41,true,
                    com.bkanent.common.authz.AuthzRequestScope.hasOperation(op),own,auth);
            });
        CustomerOwnerContactService.View initial;
        try(var b=scope(22,42,51,"customer.read")){
            initial=service.read(100);
            assertThat(initial.verifiedName()).isEqualTo("Synthetic Person");
            assertThat(initial.contactStatus()).isEqualTo("UNCONFIRMED");assertThat(initial.mobile()).isNull();
            assertThat(initial.canCorrect()).isFalse();
            assertThatThrownBy(()->service.correct(100,new CustomerOwnerContactService.Command("no",Long.parseLong(initial.personVersion()),initial.bindingRef(),"+12025550188",null))).isInstanceOf(AuthzException.class);
        }
        var cmd=new CustomerOwnerContactService.Command("exact",Long.parseLong(initial.personVersion()),initial.bindingRef(),"+12025550188",null);
        CustomerOwnerContactService.Receipt receipt;
        try(var b=scope(22,42,51,op)){
            receipt=service.correct(100,cmd);
            assertThat(service.correct(100,cmd)).isEqualTo(receipt);
            assertThat(receipt.personVersion()).isEqualTo(Long.toString(cmd.expectedPersonVersion()+1));
            assertThatThrownBy(()->service.correct(100,new CustomerOwnerContactService.Command("other",cmd.expectedPersonVersion(),cmd.bindingRef(),"+12025550199",null))).isInstanceOf(AuthzException.class);
            assertThatThrownBy(()->service.correct(100,new CustomerOwnerContactService.Command("exact",cmd.expectedPersonVersion(),cmd.bindingRef(),"+12025550199",null))).isInstanceOf(AuthzException.class);
        }
        try(var a=scope(21,41,51,"customer.read")){
            var view=service.read(101);
            assertThat(view.mobile()).isEqualTo("+12025550188");assertThat(view.contactStatus()).isEqualTo("CONFIRMED");
            assertThat(view.bindingRef()).isNotEqualTo(initial.bindingRef());assertThat(view.personVersion()).isEqualTo(receipt.personVersion());
            assertThat(view.myListings()).extracting(CustomerOwnerContactService.ListingView::listingId).containsExactly("101");
        }
        try(var foreign=scope(23,43,52,op)){
            assertThatThrownBy(()->service.read(100)).isInstanceOf(AuthzException.class);
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_person_shared_contact_change WHERE person_id=?",Integer.class,actualPerson)).isOne();
        assertThat(jdbc.queryForList("SELECT id,profile_type,name,mobile,owner_user_id,broker_id,identity_revision FROM customer_profile ORDER BY id")).isEqualTo(before);
        assertThat(jdbc.queryForList("SELECT profile_id,attestation_id,verified_by_user_id,verified_at_ms FROM customer_identity_attestation")).isEqualTo(proofBefore);
    }

    private static com.bkanent.common.model.CustomerProfileDTO profile(long id,String role,String phone,long broker){
        return new com.bkanent.common.model.CustomerProfileDTO(id,role,"Synthetic Person",phone,null,null,"test",null,null,
                null,null,null,null,broker,null,null);
    }

    private static CustomerRegistrationRequest check(String request,String role,long source,int sequence,String name){
        String base="99999919900101"+sequence;
        int[] weights={7,9,10,5,8,4,2,1,6,3,7,9,10,5,8,4,2};int sum=0;
        for(int i=0;i<17;i++)sum+=(base.charAt(i)-'0')*weights[i];
        return new CustomerRegistrationRequest(request,role,"ATTEST",null,source,name,null,
                base+"10X98765432".charAt(sum%11),true);
    }
    private static com.bkanent.common.authz.AuthzRequestScope.Scope scope(long actor,long broker,long company,String operation){
        return CustomerAuthzScopeFixture.openAs(actor,false,List.of(operation),
                Map.of("BROKER",broker,AuthzContract.COMPANY_IDENTITY,company),null,null);
    }
}
