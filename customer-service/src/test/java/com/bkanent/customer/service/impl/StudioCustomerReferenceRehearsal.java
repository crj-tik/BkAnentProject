package com.bkanent.customer.service.impl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.bkanent.common.authz.*;
import com.bkanent.common.customer.StudioCustomerRef.*;
import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.CustomerStudioReferenceRpcService;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.common.serialize.Fastjson2ConstructorSerialization;
import com.bkanent.customer.config.CustomerAuthorizationProperties;
import com.bkanent.customer.converter.CustomerConverter;
import com.bkanent.customer.mapper.CustomerMapper;
import com.bkanent.customer.rpc.CustomerStudioReferenceRpcServiceImpl;
import com.bkanent.customer.service.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.*;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.Instant;
import java.util.*;
import static com.bkanent.common.customer.StudioCustomerRef.*;

/** 跨域组合仅测试使用：真实 H2 回读原档、角色和原买方楼盘关系，不启动 MySQL 或新增业务授权。 */
public final class StudioCustomerReferenceRehearsal implements AutoCloseable {
    private static final String PERSON="00000000-0000-4000-8000-000000000001";
    private EmbeddedDatabase db;
    JdbcTemplate jdbc;
    private CustomerStudioReferenceRpcService provider;
    CustomerManagementServiceImpl management;
    CustomerBuyerProjectRelationService relations;

    private StudioCustomerReferenceRehearsal(){}
    public static StudioCustomerReferenceRehearsal open(Map<String,String> encodedAuthorityKeys,String keyId,String secret) throws Exception {
        var fixture=new StudioCustomerReferenceRehearsal();
        try{fixture.setup(encodedAuthorityKeys,keyId,secret);return fixture;}
        catch(Exception|AssertionError failed){fixture.close();throw failed;}
    }
    public CustomerStudioReferenceRpcService rpc(){return provider;}
    public void changeRoleVersion(long profile,long roleVersion){
        jdbc.update("UPDATE customer_profile_role SET role_version=? WHERE profile_id=?",roleVersion,profile);
    }
    public void changeRoleResponsibility(long profile,long actor,long broker,long roleVersion){
        jdbc.update("UPDATE customer_profile SET owner_user_id=?,broker_id=? WHERE id=?",actor,broker,profile);
        jdbc.update("UPDATE customer_profile_role SET owner_user_id=?,broker_id=?,role_version=? WHERE profile_id=?",
                actor,broker,roleVersion,profile);
    }
    public void assignRelation(long relation,long actor,long broker,long relationVersion){
        jdbc.update("INSERT INTO customer_buyer_project_current VALUES(?,?,?,?,1000)",relation,actor,broker,relationVersion);
    }
    /** 复用原业务详情方法，调用方须先处于实际 Auth 签名 scope。 */
    public CustomerBuyerProjectRelationService.View originalRelation(long relation){return relations.get(relation);}
    public com.bkanent.common.model.CustomerProfileDTO originalRole(long profile,String role){return management.getProfileForRole(profile,role);}
    @Override public void close(){if(db!=null)db.shutdown();}
    private static String hash(String input){return AuthzCanonicalHash.bodyHash(input.getBytes(StandardCharsets.UTF_8));}

    private void setup(Map<String,String> encodedAuthorityKeys,String keyId,String secret) throws Exception {
        db=new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build();
        jdbc=new JdbcTemplate(db);
        jdbc.execute("SET MODE MySQL");
        jdbc.execute("""
          CREATE TABLE customer_profile(id BIGINT PRIMARY KEY,owner_user_id BIGINT,broker_id BIGINT,profile_type VARCHAR(20),deleted INT,
              name VARCHAR(100),mobile VARCHAR(100),wechat_no VARCHAR(100),gender VARCHAR(20),intention VARCHAR(30),
              preferred_area VARCHAR(100),preferred_layout VARCHAR(50),budget_min DECIMAL(20,2),budget_max DECIMAL(20,2),
              preferred_area_min DECIMAL(20,2),preferred_area_max DECIMAL(20,2),source_channel VARCHAR(50),remark VARCHAR(100),
              created_at TIMESTAMP,updated_at TIMESTAMP);
          CREATE TABLE customer_profile_role(profile_id BIGINT,owner_user_id BIGINT,broker_id BIGINT,role_code VARCHAR(20),role_version BIGINT);
          CREATE TABLE customer_person_source(profile_id BIGINT PRIMARY KEY,person_id VARCHAR(36),role_code VARCHAR(20));
          CREATE VIEW customer_person_role AS SELECT DISTINCT s.person_id,s.role_code FROM customer_person_source s
              JOIN customer_profile p ON p.id=s.profile_id AND p.deleted=0
              JOIN customer_profile_role r ON r.profile_id=p.id AND r.role_code=s.role_code
                AND r.owner_user_id=p.owner_user_id AND r.broker_id=p.broker_id AND r.role_version>=1;
          CREATE TABLE customer_profile_creation_origin(profile_id BIGINT,company_id BIGINT);
          CREATE TABLE customer_profile_original_store(profile_id BIGINT,company_id BIGINT);
          CREATE TABLE customer_demand_current(customer_id BIGINT PRIMARY KEY,demand_version BIGINT);
          CREATE TABLE customer_demand_revision(customer_id BIGINT,demand_version BIGINT,snapshot_json VARCHAR(512),
              snapshot_hash VARCHAR(64),compatibility_json VARCHAR(512),compatibility_hash VARCHAR(64));
          CREATE TABLE customer_listing_inquiry(id BIGINT PRIMARY KEY,customer_id BIGINT,listing_id BIGINT,owner_user_id BIGINT,broker_id BIGINT,deleted INT);
          CREATE TABLE customer_buyer_project_relationship(first_inquiry_id BIGINT PRIMARY KEY,person_id VARCHAR(36),project_key VARCHAR(64),
              address_guard_key VARCHAR(64),first_source_profile_id BIGINT,first_source_revision BIGINT,first_attestation_id VARCHAR(36),
              first_actor BIGINT,first_broker BIGINT,first_company BIGINT,first_store BIGINT,first_listing_id BIGINT,
              first_listing_version VARCHAR(255),first_project_proof VARCHAR(64),first_effective_ms BIGINT);
          CREATE TABLE customer_buyer_project_inquiry(inquiry_id BIGINT PRIMARY KEY,person_id VARCHAR(36),project_key VARCHAR(64),
              address_guard_key VARCHAR(64),source_profile_id BIGINT,source_revision BIGINT,attestation_id VARCHAR(36),
              actor_user_id BIGINT,broker_id BIGINT,company_id BIGINT,attributed_store BIGINT,listing_id BIGINT,
              final_listing_version VARCHAR(255),final_project_proof VARCHAR(64),effective_ms BIGINT,attribution_state VARCHAR(32));
          CREATE TABLE customer_buyer_project_current(first_inquiry_id BIGINT PRIMARY KEY,current_actor BIGINT,current_broker BIGINT,
              relation_version BIGINT,updated_ms BIGINT);
          """);
        jdbc.update("""
          INSERT INTO customer_profile(id,owner_user_id,broker_id,profile_type,deleted,name,mobile,remark)
          VALUES(1,21,41,'CUSTOMER',0,'Private buyer','+12025550151','hidden note'),
                (2,22,42,'OWNER',0,'Private owner','+12025550152','hidden note'),
                (3,21,41,'OWNER',0,'Private my owner','+12025550153','hidden note'),
                (4,22,42,'CUSTOMER',0,'Private other buyer','+12025550154','hidden note')
          """);
        jdbc.update("INSERT INTO customer_profile_role VALUES(1,21,41,'CUSTOMER',3),(2,22,42,'OWNER',2),(3,21,41,'OWNER',1),(4,22,42,'CUSTOMER',5)");
        jdbc.update("INSERT INTO customer_person_source VALUES(1,?,'CUSTOMER'),(2,?,'OWNER'),(3,?,'OWNER'),(4,?,'CUSTOMER')",PERSON,PERSON,PERSON,PERSON);
        jdbc.update("INSERT INTO customer_profile_creation_origin VALUES(1,51),(2,51),(3,51),(4,52)");
        jdbc.update("INSERT INTO customer_profile_original_store VALUES(1,51),(2,51),(3,51),(4,52)");
        String snapshot="{\"regionRefs\":[\"440106\"],\"budgetUpperYuan\":\"3500000\",\"preferredLayout\":\"private-demand\"}",compat="{}";
        jdbc.update("INSERT INTO customer_demand_current VALUES(1,9)");
        jdbc.update("INSERT INTO customer_demand_revision VALUES(1,9,?,?,?,?)",snapshot,hash(snapshot),compat,hash(compat));
        jdbc.update("INSERT INTO customer_listing_inquiry VALUES(100,1,500,21,41,0)");
        var guard="c".repeat(64);var proof="e".repeat(64);var project="a".repeat(64);var attestation="00000000-0000-4000-8000-000000000010";
        jdbc.update("INSERT INTO customer_buyer_project_relationship VALUES(100,?,?,?,1,1,?,21,41,51,61,500,'2',?,10)",PERSON,project,guard,attestation,proof);
        jdbc.update("INSERT INTO customer_buyer_project_inquiry VALUES(100,?,?,?,1,1,?,21,41,51,61,500,'2',?,10,'FIRST_CONFIRMED')",PERSON,project,guard,attestation,proof);
        var configuration=new MybatisConfiguration();configuration.setMapUnderscoreToCamelCase(true);
        var factory=new MybatisSqlSessionFactoryBean();factory.setConfiguration(configuration);factory.setDataSource(db);
        var sessions=new SqlSessionTemplate(Objects.requireNonNull(factory.getObject()));configuration.addMapper(CustomerMapper.class);
        var domain=new CustomerDomainServiceImpl();
        org.springframework.test.util.ReflectionTestUtils.setField(domain,"baseMapper",sessions.getMapper(CustomerMapper.class));
        domain.bindProfileRoles(new CustomerProfileRoleStore(jdbc));
        management=new CustomerManagementServiceImpl(domain,null,null,null,new CustomerConverter(),null,null);
        management.bindPersonStore(new CustomerPersonStore(jdbc));
        management.bindDemandRevisions(new CustomerDemandRevisionStore(jdbc,new ObjectMapper()));
        var tm=new JdbcTransactionManager(db);
        relations=new CustomerBuyerProjectRelationService(jdbc,tm);
        var auth=new CustomerAuthorizationProperties();auth.setEnabled(true);
        auth.setAuthorityPublicKeys(encodedAuthorityKeys);
        var endpoint=new CustomerStudioReferenceRpcServiceImpl(management,relations,auth,true,keyId,secret);
        var proxy=new ProxyFactory(endpoint);
        proxy.addAdvice(new TransactionInterceptor(tm,new AnnotationTransactionAttributeSource()));
        provider=(CustomerStudioReferenceRpcService)proxy.getProxy();
    }
}
