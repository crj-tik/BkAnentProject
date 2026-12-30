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
import org.junit.jupiter.api.*;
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
import static org.junit.jupiter.api.Assertions.*;

class StudioCustomerReferenceRpcTest {
    private static final String AUTH="test-auth", READ="customer.read", ALL="customer.read.all";
    private static final String SECRET="isolated-customer-studio-reference-secret-fixture";
    private static final String PERSON="00000000-0000-4000-8000-000000000001";
    private final long now=Instant.now().getEpochSecond();
    private final KeyPair keys=keys();
    private JdbcTemplate jdbc;
    private CustomerStudioReferenceRpcService provider;
    private CustomerManagementServiceImpl management;
    private CustomerBuyerProjectRelationService relations;

    private static KeyPair keys(){
        try{return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();}
        catch(GeneralSecurityException e){throw new AssertionError(e);}
    }
    private StudioCustomerReferenceRehearsal fixture;
    @BeforeEach void setup() throws Exception {
        fixture=StudioCustomerReferenceRehearsal.open(Map.of(AUTH,ServiceIdentityCrypto.encodePublicKey(keys.getPublic())),DEFAULT_KEY_ID,SECRET);
        jdbc=fixture.jdbc;provider=fixture.rpc();management=fixture.management;relations=fixture.relations;
    }
    @AfterEach void close(){if(fixture!=null)fixture.close();}
    private static String hash(String input){return AuthzCanonicalHash.bodyHash(input.getBytes(StandardCharsets.UTF_8));}
    private static String nonce(){return Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);}
    private AuthzResponse auth(long actor,long broker,long company,List<String> permissions){
        return auth(actor,broker,company,permissions,CONSUMER,null);
    }
    private AuthzResponse auth(long actor,long broker,long company,List<String> permissions,String audience,String run){
        var ids=broker<1?Map.of("COMPANY",company):Map.of("COMPANY",company,"BROKER",broker);
        var snapshot=AuthzSignature.sign(new AuthorizationSnapshot(Long.toString(actor),2,1,true,permissions,null,ids,
                AuthzContract.ALGORITHM,AUTH,null),keys.getPrivate());
        String a=Long.toString(actor),h=AuthzCanonicalHash.snapshotHash(snapshot);
        var ctx=AuthzSignature.sign(new AuthorizationContext(a,2,1,h,permissions,audience,"entry",run,run==null?null:"session",
                hash("policy"),hash("actual"),nonce(),now,now+60,now+90,ids,AuthzContract.ALGORITHM,AUTH,null),keys.getPrivate());
        var freshness=AuthzSignature.sign(new AuthzFreshness(a,2,1,AuthorizationStatus.ACTIVE,h,now,now+30,nonce(),AuthzContract.ALGORITHM,AUTH,null),keys.getPrivate());
        return new AuthzResponse(snapshot,ctx,freshness);
    }
    private Request request(AuthzResponse auth,String type,long id,Long version){
        return new Request("source-"+UUID.randomUUID(),type,id,version,AuthzCanonicalHash.signedResponseHash(auth));
    }
    private RagAuthEnvelope envelope(Request r,AuthzResponse auth){
        return envelope(r,auth.context().actorId(),CONSUMER,RagOperation.READ,now+25);
    }
    private RagAuthEnvelope envelope(Request r,String actor,String caller,RagOperation operation,long expiry){
        return RagRequestSigner.sign(new RagAuthEnvelope(1,DEFAULT_KEY_ID,PROVIDER,caller,operation,r.requestId(),r.digest(),
                RagActorMode.USER,actor,now,expiry,null,null),SECRET.getBytes(StandardCharsets.UTF_8));
    }
    private Reply read(AuthzResponse a,String type,long id,Long version){
        var r=request(a,type,id,version);return provider.readStudioCustomerRef(r,envelope(r,a),a);
    }
    private static <T> T wire(T value,Class<T> type) throws IOException,ClassNotFoundException {
        var codec=new Fastjson2ConstructorSerialization();var outBytes=new ByteArrayOutputStream();
        var out=codec.serialize(null,outBytes);out.writeObject(value);out.flushBuffer();
        return codec.deserialize(null,new ByteArrayInputStream(outBytes.toByteArray())).readObject(type);
    }
    private void deny(Runnable operation){assertEquals(RagErrorCode.FORBIDDEN,assertThrows(RagException.class,operation::run).code());}
    private void stale(Runnable operation){assertEquals(RagErrorCode.SOURCE_VERSION_CONFLICT,assertThrows(RagException.class,operation::run).code());}

    @Test void signedH2SourceUsesActualRoleVersionAndDemandVersionNotPersonAndReturnsNoPrivateFields() throws Exception {
        var a=auth(21,41,51,List.of(READ));var req=request(a,BUYER,1L,3L);
        var reply=wire(provider.readStudioCustomerRef(wire(req,Request.class),wire(envelope(req,a),RagAuthEnvelope.class),
                wire(a,AuthzResponse.class)),Reply.class);
        assertEquals(new Fact(BUYER,1L,3L,9L,null,null,null),reply.fact());
        RagRequestSigner.verify(reply.proof(),responseDigest(req,reply.fact()),CONSUMER,RagOperation.READ,req.requestId(),null,
                new RagSigningKey(DEFAULT_KEY_ID,PROVIDER,null,Set.of(RagOperation.READ),SECRET.getBytes(StandardCharsets.UTF_8)),Instant.now());
        assertEquals("21",reply.proof().actorId());assertEquals(now+25,reply.proof().expiresAtEpochSecond());
        var serialized=new ObjectMapper().writeValueAsString(reply.fact());
        for(String privateValue:List.of("Private","hidden note","private-demand","+1202",PERSON))assertFalse(serialized.contains(privateValue));
        try(var scope=AuthzRequestScope.verifyAndOpenForwarded(a,CONSUMER,Map.of(AUTH,keys.getPublic()),Instant.now())){
            var direct=management.getProfileForRole(1L,"CUSTOMER");
            assertEquals("9",direct.demandVersion());assertEquals(1L,direct.id());
            assertEquals("OWNER",management.getProfileForRole(3L,"OWNER").profileType());
        }
        assertEquals(new Fact(OWNER,3,1,null,null,null,null),read(a,OWNER,3,null).fact());
        deny(()->read(a,BUYER,3,null));
        deny(()->read(a,OWNER,2,88L)); // 同人、不同真实源和经办，不得读或通过冲突推知。
        deny(()->read(a,OWNER,900L,null));
        assertFalse(AuthzRequestScope.present());
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM customer_demand_revision",Integer.class));
    }

    @Test void profilePermissionIsNotInheritedBySamePersonRoleOrByWideReadAcrossCompany() {
        var all=auth(99,0,51,List.of(ALL));
        assertEquals(2L,read(all,OWNER,2,null).fact().version());
        deny(()->read(all,BUYER,4,null));
        deny(()->read(auth(99,0,51,List.of("customer.match.all")),BUYER,1,null));
        deny(()->read(auth(21,41,52,List.of(READ)),BUYER,1,null));
        var buyer=auth(21,41,51,List.of(READ));stale(()->read(buyer,BUYER,1,9L));
        jdbc.update("UPDATE customer_profile_role SET role_version=4 WHERE profile_id=1");
        stale(()->read(buyer,BUYER,1,3L));
        assertEquals(9L,read(buyer,BUYER,1,4L).fact().demandVersion());
        jdbc.update("UPDATE customer_profile_role SET owner_user_id=22 WHERE profile_id=1");
        assertThrows(RagException.class,()->read(buyer,BUYER,1,null));
        jdbc.update("UPDATE customer_profile_role SET owner_user_id=21 WHERE profile_id=1");
        jdbc.update("DELETE FROM customer_person_source WHERE profile_id=1");
        assertThrows(RagException.class,()->read(buyer,BUYER,1,null));
    }

    @Test void relationUsesCurrentBusinessBindingAndOriginalSourceIsNotAnotherProfileReadGrant() {
        var buyer=auth(21,41,51,List.of(READ));var admin=auth(99,0,51,List.of(ALL));var next=auth(22,42,51,List.of(READ));
        var first=read(buyer,BUYER_PROJECT_RELATION,100L,1L).fact();
        assertEquals(1L,first.sourceProfileId());assertNull(first.demandVersion());
        try(var scope=AuthzRequestScope.verifyAndOpenForwarded(buyer,CONSUMER,Map.of(AUTH,keys.getPublic()),Instant.now())){
            var direct=relations.get(100);
            assertEquals(direct.bindingRef(),first.bindingRef());assertEquals(direct.projectKey(),first.projectKey());
        }
        deny(()->read(next,BUYER_PROJECT_RELATION,100L,null));
        assertNull(read(admin,BUYER_PROJECT_RELATION,100L,null).fact().sourceProfileId());
        deny(()->read(auth(99,0,52,List.of(ALL)),BUYER_PROJECT_RELATION,100L,null));
        stale(()->read(buyer,BUYER_PROJECT_RELATION,100L,3L)); // 角色版不能代替关系版。
        // 真实当前转交行变更；旧原档和首位不动。原正式转交写门禁单独由现行项目测试核实。
        jdbc.update("INSERT INTO customer_buyer_project_current VALUES(100,22,42,2,1000)");
        deny(()->read(buyer,BUYER_PROJECT_RELATION,100L,2L));
        stale(()->read(next,BUYER_PROJECT_RELATION,100L,1L));
        var actual=read(next,BUYER_PROJECT_RELATION,100L,2L).fact();
        assertEquals(1L,actual.sourceProfileId());assertNotEquals(first.bindingRef(),actual.bindingRef());
        deny(()->read(next,BUYER,1,null));
        assertNull(read(admin,BUYER_PROJECT_RELATION,100L,2L).fact().sourceProfileId());
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM customer_buyer_project_current",Integer.class));
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM customer_buyer_project_relationship",Integer.class));
    }

    @Test void exactOwnerSourceChangesWithRoleResponsibilityNotTheSamePerson() {
        var former=auth(21,41,51,List.of(READ));var successor=auth(22,42,51,List.of(READ));
        assertEquals(1L,read(former,OWNER,3L,1L).fact().version());
        deny(()->read(successor,OWNER,3L,null));
        fixture.changeRoleResponsibility(3L,22L,42L,2L);
        deny(()->read(former,OWNER,3L,2L));
        stale(()->read(successor,OWNER,3L,1L));
        assertEquals(2L,read(successor,OWNER,3L,2L).fact().version());
        // 另一角色及需求原版本不因同人关系或该次转交发生变化。
        assertEquals(3L,read(former,BUYER,1L,3L).fact().version());
        deny(()->read(successor,BUYER,1L,null));
    }

    @Test void authAndTrustedPeerAndExactRequestAreAllRequired() {
        var a=auth(21,41,51,List.of(READ));var r=request(a,BUYER,1,null);
        var good=envelope(r,a);
        var falseAuth=auth(21,41,51,List.of(READ),PROVIDER,null);
        var bound=auth(21,41,51,List.of(READ),CONSUMER,"run");
        for(var call:List.of(envelope(r,"22",CONSUMER,RagOperation.READ,now+25),
                envelope(r,"21","listing-master-service",RagOperation.READ,now+25),
                envelope(r,"21",CONSUMER,RagOperation.SUBMIT,now+25),
                envelope(r,"21",CONSUMER,RagOperation.READ,now+35)))
            assertThrows(RagException.class,()->provider.readStudioCustomerRef(r,call,a));
        var altered=new Request(r.requestId(),OWNER,3,null,r.authorizationHash());
        assertThrows(RagException.class,()->provider.readStudioCustomerRef(altered,good,a));
        for(var changed:List.of(falseAuth,bound)){
            var bad=request(changed,BUYER,1,null);
            assertThrows(RagException.class,()->provider.readStudioCustomerRef(bad,envelope(bad,changed),changed));
        }
        assertThrows(IllegalArgumentException.class,()->new Request("r","PERSON",1,null,r.authorizationHash()));
        // 读取丢失正式需求版本不构造新真源；角色来源仍有效，不以 BUYER 伪造身份认证。
        jdbc.update("DELETE FROM customer_demand_current");
        assertNull(read(a,BUYER,1,null).fact().demandVersion());
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM customer_demand_current",Integer.class));
    }
}
