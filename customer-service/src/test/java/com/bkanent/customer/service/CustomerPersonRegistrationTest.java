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
        jdbc.execute("""
            CREATE TABLE customer_person_registration_receipt(actor_user_id BIGINT,request_id VARCHAR(96),request_hash BINARY(32),
             role_code VARCHAR(16),mode_code VARCHAR(16),broker_id BIGINT,receipt_id CHAR(36) UNIQUE,result_state VARCHAR(32),
             source_profile_id BIGINT,temporary_buyer_ref CHAR(36),recorded_ms BIGINT,PRIMARY KEY(actor_user_id,request_id))
            """);
        byte[] key=new byte[32];new java.security.SecureRandom().nextBytes(key);
        var identity=new CustomerIdentityAttestationService(jdbc,Base64.getEncoder().encodeToString(key));
        identity.bindPersonStore(new CustomerPersonStore(jdbc));
        var target=new CustomerPersonRegistrationService(jdbc,new ObjectMapper(),mock(CustomerManagementService.class),
                mock(CustomerTemporaryBuyerService.class),identity);
        var proxy=new ProxyFactory(target);
        proxy.addAdvice(new TransactionInterceptor(new JdbcTransactionManager(database),new AnnotationTransactionAttributeSource()));
        registration=(CustomerPersonRegistrationService)proxy.getProxy();
    }
    @AfterEach void close(){database.shutdown();}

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
