package com.bkanent.customer.service;

import com.bkanent.common.authz.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.*;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 受控目标资格替身；原业务转交、版本、历史、旧经办门禁由真实事务验证，实际签名链另有原生验收。 */
class CustomerBuyerProjectRelationServiceTest {
    private EmbeddedDatabase db;
    private JdbcTemplate jdbc;
    private CustomerBuyerProjectRelationService service;
    private TransactionTemplate tx;
    private CustomerBuyerProjectTransferAuthority authority;
    private final String transfer=CustomerBuyerProjectTransferTarget.TRANSFER;
    private final String all=CustomerBuyerProjectTransferTarget.READ_ALL;
    private final String buyer=CustomerBuyerProjectTransferTarget.TARGET_OPERATION;

    @BeforeEach void prepare(){
        db=new EmbeddedDatabaseBuilder().setType(EmbeddedDatabaseType.H2).generateUniqueName(true).build();
        jdbc=new JdbcTemplate(db);var tm=new JdbcTransactionManager(db);tx=new TransactionTemplate(tm);
        jdbc.execute("""
            CREATE TABLE customer_profile(id BIGINT PRIMARY KEY,owner_user_id BIGINT,broker_id BIGINT,profile_type VARCHAR(20),deleted INT);
            CREATE TABLE customer_profile_role(profile_id BIGINT,owner_user_id BIGINT,broker_id BIGINT,role_code VARCHAR(20),role_version BIGINT);
            CREATE TABLE customer_person_source(profile_id BIGINT PRIMARY KEY,person_id VARCHAR(36),role_code VARCHAR(20));
            CREATE TABLE customer_profile_creation_origin(profile_id BIGINT,company_id BIGINT);
            CREATE TABLE customer_profile_original_store(profile_id BIGINT,company_id BIGINT);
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
            CREATE TABLE customer_buyer_project_transfer(operator_user_id BIGINT,request_id VARCHAR(96),first_inquiry_id BIGINT,
                command_digest VARCHAR(64),binding_ref VARCHAR(64),prior_version BIGINT,resulting_version BIGINT,
                prior_actor BIGINT,prior_broker BIGINT,next_actor BIGINT,next_broker BIGINT,company_id BIGINT,original_store BIGINT,
                operator_permission_revision BIGINT,target_permission_revision BIGINT,recorded_ms BIGINT,
                PRIMARY KEY(operator_user_id,request_id),UNIQUE(first_inquiry_id,resulting_version));
            """);
        jdbc.update("INSERT INTO customer_profile VALUES(1,21,41,'CUSTOMER',0),(2,22,42,'OWNER',0)");
        jdbc.update("INSERT INTO customer_profile_role VALUES(1,21,41,'CUSTOMER',1),(2,22,42,'OWNER',1)");
        String person="00000000-0000-4000-8000-000000000001",attestation="00000000-0000-4000-8000-000000000010";
        jdbc.update("INSERT INTO customer_person_source VALUES(1,?,'CUSTOMER'),(2,?,'OWNER')",person,person);
        jdbc.update("INSERT INTO customer_profile_creation_origin VALUES(1,51),(2,51)");
        jdbc.update("INSERT INTO customer_profile_original_store VALUES(1,51),(2,51)");
        for(int i=0;i<2;i++){
            long relation=100+i,listing=500+i;String project=(i==0?"a":"b").repeat(64),guard=(i==0?"c":"d").repeat(64),proof="e".repeat(64);
            jdbc.update("INSERT INTO customer_listing_inquiry VALUES(?,1,?,21,41,0)",relation,listing);
            jdbc.update("INSERT INTO customer_buyer_project_relationship VALUES(?,?,?,?,1,1,?,21,41,51,61,?,'2',?,10)",
                    relation,person,project,guard,attestation,listing,proof);
            jdbc.update("INSERT INTO customer_buyer_project_inquiry VALUES(?,?,?,?,1,1,?,21,41,51,61,?,'2',?,10,'FIRST_CONFIRMED')",
                    relation,person,project,guard,attestation,listing,proof);
        }
        service=new CustomerBuyerProjectRelationService(jdbc,tm);authority=mock(CustomerBuyerProjectTransferAuthority.class);
        service.bindTransferAuthority(authority);
        when(authority.prepare(any())).thenAnswer(a->{
            CustomerBuyerProjectTransferTarget t=a.getArgument(0);
            if(t.targetUserId()==23)throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            long now=Instant.now().getEpochSecond();
            return new CustomerBuyerProjectTransferAuthority.Prepared(new CustomerBuyerProjectTransferTarget.Receipt(t.targetUserId(),
                    t.targetUserId()==22?42:41,51,61,8,now,now+4,"fixture",null),null);
        });
        when(authority.verify(any(),any())).thenAnswer(a->((CustomerBuyerProjectTransferAuthority.Prepared)a.getArgument(1)).receipt());
    }
    @AfterEach void close(){db.shutdown();}
    private static AuthzRequestScope.Scope scope(long user,long broker,long company,List<String> permissions){
        return CustomerAuthzScopeFixture.openAs(user,false,permissions,broker>0?Map.of(AuthzContract.COMPANY_IDENTITY,company,"BROKER",broker)
                :Map.of(AuthzContract.COMPANY_IDENTITY,company),null,null);
    }
    private CustomerBuyerProjectRelationService.Command command(CustomerBuyerProjectRelationService.View c,String key,long target){
        return new CustomerBuyerProjectRelationService.Command(key,Long.parseLong(c.relationVersion()),c.bindingRef(),target);
    }
    @Test void independentlyAssignedRelationSurvivesLegitimateOriginalSourceSoftDeletionWhileUnassignedFailsClosed(){
        CustomerBuyerProjectRelationService.View v;
        try(var op=scope(99,0,51,List.of(transfer,all))){
            v=service.get(100);service.transfer(100,command(v,"delete-source-proof",22));
        }
        // 受控模拟现行合法原档软删的物理结果；真实 DELETE API 另在隔离原生验证。
        jdbc.update("UPDATE customer_profile SET deleted=1 WHERE id=1");
        try(var receiver=scope(22,42,51,List.of(buyer,"customer.read"))){
            var current=service.get(100);
            assertThat(current.currentActor()).isEqualTo("22");assertThat(current.firstActor()).isEqualTo("21");
            assertThat(service.list(null)).extracting(CustomerBuyerProjectRelationService.View::relationId).containsExactly("100");
            assertThatThrownBy(()->service.list(1L)).isInstanceOf(AuthzException.class);
        }
        try(var former=scope(21,41,51,List.of("customer.read",buyer))){
            assertThatThrownBy(()->service.get(100)).isInstanceOf(AuthzException.class);
            assertThatThrownBy(()->service.get(101)).isInstanceOf(AuthzException.class);
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_buyer_project_current",Integer.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_buyer_project_relationship",Integer.class)).isEqualTo(2);
    }
    @Test void hrReadPagesKeepTheSame67OriginalRelationAndAssignedFacts() {
        String person="00000000-0000-4000-8000-000000000001",attestation="00000000-0000-4000-8000-000000000010";
        for(int i=2;i<67;i++){
            long relation=100+i,listing=500+i;String project=String.format("%064x",10000+i),guard=String.format("%064x",20000+i),proof="e".repeat(64);
            jdbc.update("INSERT INTO customer_listing_inquiry VALUES(?,1,?,21,41,0)",relation,listing);
            jdbc.update("INSERT INTO customer_buyer_project_relationship VALUES(?,?,?,?,1,1,?,21,41,51,61,?,'2',?,10)",
                    relation,person,project,guard,attestation,listing,proof);
            jdbc.update("INSERT INTO customer_buyer_project_inquiry VALUES(?,?,?,?,1,1,?,21,41,51,61,?,'2',?,10,'FIRST_CONFIRMED')",
                    relation,person,project,guard,attestation,listing,proof);
        }
        try(var own=scope(99,0,51,List.of(transfer,all))){
            var view=service.get(166);
            assertThat(service.transfer(166,command(view,"hr-page-original",22)).relationVersion()).isEqualTo("2");
        }
        var ids=java.util.stream.LongStream.rangeClosed(100,166).boxed().toList();
        tx.setReadOnly(true);tx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_SERIALIZABLE);
        var before=jdbc.queryForList("SELECT * FROM customer_buyer_project_relationship ORDER BY first_inquiry_id");
        tx.executeWithoutResult(state->{
            var old=ids.stream().map(id->CustomerBuyerProjectRelationService.resolveForCompany(jdbc,null,id,false,51)).toList();
            var actual=new ArrayList<CustomerBuyerProjectRelationService.Current>();var verified=new HashMap<String,Boolean>();
            long started=System.nanoTime();
            for(int off=0;off<ids.size();off+=64)actual.addAll(CustomerBuyerProjectRelationService.resolveHrReadPage(
                    jdbc,null,ids.subList(off,Math.min(off+64,ids.size())),51,verified));
            assertThat(actual).isEqualTo(old);
            assertThat(actual.get(actual.size()-1).actor()).isEqualTo(22);
            assertThat(actual.get(actual.size()-1).original().firstActor()).isEqualTo(21);
            assertThat(actual.get(actual.size()-1).original().store()).isEqualTo(61);
            System.out.println("HR_CUSTOMER_PROJECT_READ_67_EXACT_OLD_AND_PAGE_RESULTS_OK elapsed_ms="+((System.nanoTime()-started)/1_000_000));
        });
        assertThat(jdbc.queryForList("SELECT * FROM customer_buyer_project_relationship ORDER BY first_inquiry_id")).isEqualTo(before);
        tx.setReadOnly(false);
        tx.executeWithoutResult(state->{
            var old=ids.stream().map(id->CustomerBuyerProjectRelationService.resolveForCompany(jdbc,null,id,true,51)).toList();
            var actual=new ArrayList<CustomerBuyerProjectRelationService.Current>();var verified=new HashMap<String,Boolean>();
            long started=System.nanoTime();
            for(int off=0;off<ids.size();off+=64)actual.addAll(CustomerBuyerProjectRelationService.resolveHrLockedPage(
                    jdbc,null,ids.subList(off,Math.min(off+64,ids.size())),51,verified));
            assertThat(actual).isEqualTo(old);
            System.out.println("HR_CUSTOMER_PROJECT_LOCK_67_SAME_ORIGINAL_ORDER_CURRENT_FACTS_OK elapsed_ms="+((System.nanoTime()-started)/1_000_000));
        });
        tx.setReadOnly(true);
        // 当前独立H2合成页中真实原来源公司证据冲突，逐项原读取与批读取都不能返回部分正常。
        jdbc.update("INSERT INTO customer_profile_original_store VALUES(1,52)");
        tx.executeWithoutResult(state->{
            assertThatThrownBy(()->CustomerBuyerProjectRelationService.resolveForCompany(jdbc,null,166,false,51)).isInstanceOf(AuthzException.class);
            assertThatThrownBy(()->CustomerBuyerProjectRelationService.resolveHrReadPage(jdbc,null,ids.subList(64,67),51,new HashMap<>()))
                    .isInstanceOf(AuthzException.class);
        });
    }
    @Test void projectOnlyTransferAndOldHandlerCannotWriteOrReadTheCurrentRelation(){
        var before=jdbc.queryForList("SELECT * FROM customer_buyer_project_relationship ORDER BY first_inquiry_id");
        var profiles=jdbc.queryForList("SELECT * FROM customer_profile ORDER BY id");
        var inquiries=jdbc.queryForList("SELECT * FROM customer_listing_inquiry ORDER BY id");
        CustomerBuyerProjectRelationService.View initial;
        try(var own=scope(21,41,51,List.of(buyer,"customer.read"))){
            initial=service.get(100);assertThat(service.list(1L)).hasSize(2);
            assertThat(initial.relationVersion()).isEqualTo("1");assertThat(initial.canTransfer()).isFalse();
            assertThatThrownBy(()->service.transfer(100,command(initial,"not-allowed",22))).isInstanceOf(AuthzException.class);
            tx.executeWithoutResult(s->service.requireCurrentRelationshipWrite(100,1,initial.bindingRef()));
        }
        try(var readall=scope(99,0,51,List.of(all))){
            assertThat(service.get(100).canTransfer()).isFalse();
            assertThatThrownBy(()->service.transfer(100,command(initial,"readall-not-write",22))).isInstanceOf(AuthzException.class);
        }
        try(var otherCompany=scope(98,48,52,List.of(transfer,all))){
            assertThatThrownBy(()->service.get(100)).isInstanceOf(AuthzException.class);
        }
        CustomerBuyerProjectRelationService.Receipt accepted;
        var cmd=command(initial,"exact",22);
        try(var operator=scope(99,0,51,List.of(transfer,all))){
            assertThat(service.get(100).canTransfer()).isTrue();
            assertThatThrownBy(()->service.transfer(100,command(initial,"foreign-target",23))).isInstanceOf(AuthzException.class);
            accepted=service.transfer(100,cmd);
            assertThat(accepted.relationVersion()).isEqualTo("2");assertThat(accepted.previousActor()).isEqualTo("21");assertThat(accepted.newActor()).isEqualTo("22");
            assertThat(service.transfer(100,cmd)).isEqualTo(accepted);
            assertThatThrownBy(()->service.transfer(100,command(initial,"new-stale",22))).isInstanceOf(AuthzException.class);
            assertThatThrownBy(()->service.transfer(101,cmd)).isInstanceOf(AuthzException.class);
            assertThat(service.get(100).bindingRef()).isEqualTo(accepted.resultingBindingRef());
        }
        try(var former=scope(21,41,51,List.of(buyer,"customer.read"))){
            assertThat(service.list(1L)).extracting(CustomerBuyerProjectRelationService.View::relationId).containsExactly("101");
            assertThatThrownBy(()->service.get(100)).isInstanceOf(AuthzException.class);
            assertThatThrownBy(()->tx.executeWithoutResult(s->service.requireCurrentRelationshipWrite(100,1,initial.bindingRef()))).isInstanceOf(AuthzException.class);
        }
        try(var receiver=scope(22,42,51,List.of(buyer,"customer.read"))){
            var current=service.get(100);assertThat(current.firstActor()).isEqualTo("21");assertThat(current.firstStore()).isEqualTo("61");
            assertThat(service.list(null)).extracting(CustomerBuyerProjectRelationService.View::relationId).containsExactly("100");
            tx.executeWithoutResult(s->service.requireCurrentRelationshipWrite(100,2,current.bindingRef()));
            assertThatThrownBy(()->tx.executeWithoutResult(s->service.requireCurrentRelationshipWrite(100,1,initial.bindingRef()))).isInstanceOf(AuthzException.class);
            assertThatThrownBy(()->service.get(101)).isInstanceOf(AuthzException.class);
        }
        try(var revoked=scope(99,0,51,List.of(all))){
            assertThatThrownBy(()->service.transfer(100,cmd)).isInstanceOf(AuthzException.class);
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_buyer_project_current",Integer.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_buyer_project_transfer",Integer.class)).isOne();
        assertThat(jdbc.queryForList("SELECT * FROM customer_buyer_project_relationship ORDER BY first_inquiry_id")).isEqualTo(before);
        assertThat(jdbc.queryForList("SELECT * FROM customer_profile ORDER BY id")).isEqualTo(profiles);
        assertThat(jdbc.queryForList("SELECT * FROM customer_listing_inquiry ORDER BY id")).isEqualTo(inquiries);
    }
}
