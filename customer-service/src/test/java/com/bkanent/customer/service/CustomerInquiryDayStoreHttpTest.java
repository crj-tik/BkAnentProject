package com.bkanent.customer.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.rpc.ListingInquiryVerifyResponse;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.customer.controller.CustomerInquiryController;
import com.bkanent.customer.entity.CustomerEntity;
import com.bkanent.customer.entity.CustomerListingInquiryEntity;
import com.bkanent.customer.service.impl.CustomerListingInquiryServiceImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 签名真实 HTTP 入口与咨询同库事务；伪 RPC 只作隔离 Ed25519 返回，Auth 单独验真实目录。 */
class CustomerInquiryDayStoreHttpTest {
    private static final String PATH="/customers/9/inquiries";
    private static final String OP=CustomerInquiryDayStoreReceipt.OPERATION;

    @Test void ownInquiryPersistedOnceOldReplayIsNotBackfilledAndOriginFailureRollsBack() throws Exception {
        runSignedInquiry(false,false);
    }

    @Test void sameDayMovesKeepAttributionAndClassifyByProvenClientAssetStore() throws Exception {
        runSignedInquiry(true,false);
    }

    @Test void hrReadOwnProfilesAndUnfinishedInquiriesUseOneOriginalStoreSnapshot() throws Exception {
        runSignedInquiry(true,true);
    }

    @Test void signedLifecycleAuthorityFeedsExactlyThePhysicalCurrentHandlerCas() throws Exception {
        runSignedInquiry(true,true,true);
    }
    private void runSignedInquiry(boolean assetMode,boolean hrMode) throws Exception { runSignedInquiry(assetMode,hrMode,false); }
    private void runSignedInquiry(boolean assetMode,boolean hrMode,boolean strictMode) throws Exception {
        var database=new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build();
        try {
            var jdbc=new JdbcTemplate(database);
            jdbc.execute("SET MODE MySQL");
            jdbc.execute("CREATE TABLE customer_profile(id BIGINT PRIMARY KEY,owner_user_id BIGINT,broker_id BIGINT,profile_type VARCHAR(16),deleted INT)");
            jdbc.execute("INSERT INTO customer_profile VALUES (9,123,41,'CUSTOMER',0)");
            jdbc.execute("""
                    CREATE TABLE customer_listing_inquiry(id BIGINT PRIMARY KEY,customer_id BIGINT,listing_id BIGINT,broker_id BIGINT,
                        owner_user_id BIGINT,status VARCHAR(32),validation_state VARCHAR(24),checked_listing_version VARCHAR(255),
                        inquiry_channel VARCHAR(64),inquiry_content VARCHAR(255),
                        checked_at TIMESTAMP,updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,verification_generation BIGINT NOT NULL DEFAULT 0,deleted INT NOT NULL DEFAULT 0)
                    """);
            jdbc.execute("""
                    CREATE TABLE customer_inquiry_command_receipt(actor_user_id BIGINT,operation VARCHAR(64),request_id VARCHAR(128),
                        request_hash BINARY(32),inquiry_id BIGINT,status VARCHAR(16),created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                        PRIMARY KEY(actor_user_id,operation,request_id))
                    """);
            jdbc.execute(Files.readString(Path.of("../sql/migrations/20261215_customer_inquiry_day_store_origin.sql"))
                    .replace(" CHARACTER SET ascii COLLATE ascii_bin","").replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci",""));
            var tx=new JdbcTransactionManager(database);
            var json=new ObjectMapper().findAndRegisterModules();
            var domain=mock(CustomerDomainService.class);
            var original=new CustomerEntity();
            original.setId(9L);original.setOwnerUserId(123L);original.setBrokerId(41L);original.setProfileType("CUSTOMER");
            when(domain.getById(9L)).thenReturn(original);
            if (assetMode) {
                jdbc.execute("INSERT INTO customer_profile VALUES (10,123,41,'CUSTOMER',0)");
                var newClient=new CustomerEntity();
                newClient.setId(10L); newClient.setOwnerUserId(123L); newClient.setBrokerId(41L); newClient.setProfileType("CUSTOMER");
                when(domain.getById(10L)).thenReturn(newClient);
            }
            if (hrMode) {
                // 仅为真 2730 只读字段提供 H2 物理投影；真实有签建档在原 Profile HTTP 回归单验。
                for(String ddl:List.of("identity_revision BIGINT NOT NULL DEFAULT 0","name VARCHAR(64)","mobile VARCHAR(48)",
                        "wechat_no VARCHAR(64)","gender VARCHAR(16)","intention VARCHAR(64)","preferred_area VARCHAR(128)",
                        "preferred_layout VARCHAR(64)","budget_min DECIMAL(12,2)","budget_max DECIMAL(12,2)",
                        "preferred_area_min DECIMAL(10,2)","preferred_area_max DECIMAL(10,2)","source_channel VARCHAR(64)",
                        "remark VARCHAR(255)","created_at TIMESTAMP","updated_at TIMESTAMP")) jdbc.execute("ALTER TABLE customer_profile ADD COLUMN "+ddl);
            }
            var inquiries=mock(CustomerListingInquiryDomainService.class);
            var ids=new AtomicInteger(100);
            when(inquiries.save(any())).thenAnswer(call->{
                CustomerListingInquiryEntity e=call.getArgument(0);
                e.setId((long)ids.incrementAndGet());
                jdbc.update("INSERT INTO customer_listing_inquiry(id,customer_id,listing_id,broker_id,owner_user_id,status,validation_state,checked_listing_version) VALUES (?,?,?,?,?,?,?,?)",e.getId(),e.getCustomerId(),e.getListingId(),
                        e.getBrokerId(),e.getOwnerUserId(),e.getStatus(),e.getValidationState(),e.getCheckedListingVersion());
                jdbc.update("UPDATE customer_listing_inquiry SET inquiry_channel=?,inquiry_content=? WHERE id=?",
                        e.getInquiryChannel(),e.getInquiryContent(),e.getId());
                return true;
            });
            when(inquiries.getById(anyLong())).thenAnswer(call->jdbc.query("""
                    SELECT * FROM customer_listing_inquiry WHERE id=?
                    """,(r,n)->{
                var e=new CustomerListingInquiryEntity();
                e.setId(r.getLong("id"));e.setCustomerId(r.getLong("customer_id"));e.setListingId(r.getLong("listing_id"));
                e.setBrokerId(r.getLong("broker_id"));e.setOwnerUserId(r.getLong("owner_user_id"));
                e.setStatus(r.getString("status"));e.setValidationState(r.getString("validation_state"));
                e.setCheckedListingVersion(r.getString("checked_listing_version"));
                return e;
            },call.getArgument(0,Long.class)).stream().findFirst().orElse(null));
            var verify=mock(ListingInquiryVerifyClient.class);
            when(verify.verify(77L)).thenReturn(new ListingInquiryVerifyResponse("fixture",ListingInquiryVerifyResponse.ACCESSIBLE,77L,"ON_SALE","5"));
            var receipts=new CustomerInquiryCommandReceiptStore(jdbc,json);
            var service=new CustomerListingInquiryServiceImpl(domain,inquiries,receipts,verify,
                    mock(CustomerInquiryComparisonDomainService.class),mock(ListingComparisonReportVerifyClient.class),
                    new CustomerInquiryVerificationStore(jdbc,tx));
            var proxy=new ProxyFactory(service);
            proxy.addAdvice(new TransactionInterceptor(tx,new AnnotationTransactionAttributeSource()));
            var gateway=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            var signing=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            var auth=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            var filter=new AuthzIngressFilter("/customers","customer-service",AuthzContract.MAX_BODY_BYTES,
                    Map.of("f",ServiceIdentityCrypto.encodePublicKey(gateway.getPublic())));
            var mvc=MockMvcBuilders.standaloneSetup(new CustomerInquiryController((CustomerListingInquiryService)proxy.getProxy()))
                    .setControllerAdvice(new AuthzRestExceptionHandler()).addFilters(filter).build();
            var claims=Map.of("BROKER",41L,"COMPANY",50L,"STORE",1882L,"ORG_STORE",882L);
            var cmd="{\"listingId\":77,\"inquiryContent\":\"fixture private\",\"requestId\":\"%s\"}";
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",PATH,cmd.formatted("old"),123,claims,List.of(OP)))
                    .andExpect(status().isOk());
            var counter=new AtomicInteger();
            service.setInquiryDayStoreOrigin(new CustomerInquiryDayStoreProvenance(jdbc,(target,binding,digest,scope,proof)->{
                assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
                counter.incrementAndGet();
                var at=Instant.now();
                return CustomerInquiryDayStoreReceipt.issue(target,scope,binding,proof,123,50,41,
                        ListingRegistrationDayStoreReceipt.businessDate(at),
                        new ListingRegistrationDayStoreReceipt.Store(71,881,1881,1),
                        AuthzRequestScope.businessIdentity("STORE")==1881L
                                ?new ListingRegistrationDayStoreReceipt.Store(71,881,1881,1)
                                :new ListingRegistrationDayStoreReceipt.Store(72,882,1882,1),
                        at,at.plusSeconds(5).getEpochSecond(),"auth",auth.getPrivate());
            },"customer",signing.getPrivate(),Map.of("auth",auth.getPublic()),Clock.systemUTC(),tx));
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",PATH,cmd.formatted("old"),123,claims,List.of(OP)))
                    .andExpect(status().isOk());
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",PATH,
                    cmd.formatted("old").replace("fixture private","different body"),123,claims,List.of(OP)))
                    .andExpect(status().isConflict());
            assertEquals(0,counter.get());
            jdbc.execute("ALTER TABLE customer_inquiry_day_store_origin ADD CONSTRAINT fixture_deny CHECK (company_id<>50)");
            assertThrows(Exception.class,()->mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",PATH,
                    cmd.formatted("now"),123,claims,List.of(OP))));
            assertEquals(1,value(jdbc,"SELECT COUNT(*) FROM customer_listing_inquiry"));
            assertEquals(1,value(jdbc,"SELECT COUNT(*) FROM customer_inquiry_command_receipt"));
            jdbc.execute("ALTER TABLE customer_inquiry_day_store_origin DROP CONSTRAINT fixture_deny");
            var first=mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",PATH,cmd.formatted("now"),123,claims,List.of(OP)))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            var replay=mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",PATH,cmd.formatted("now"),123,claims,List.of(OP)))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            assertEquals(json.readTree(first).path("data").path("id"),json.readTree(replay).path("data").path("id"));
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",PATH,
                    cmd.formatted("now").replace("fixture private","different new body"),123,claims,List.of(OP)))
                    .andExpect(status().isConflict());
            assertEquals(2,counter.get());
            assertEquals(1,value(jdbc,"""
                    SELECT COUNT(*) FROM customer_inquiry_day_store_origin o
                    JOIN customer_listing_inquiry i ON i.id=o.inquiry_id AND i.owner_user_id=o.actor_user_id AND i.broker_id=o.broker_id
                        AND i.listing_id=o.listing_id AND i.checked_listing_version=o.listing_version
                    JOIN customer_inquiry_command_receipt r ON r.inquiry_id=i.id AND r.request_id=o.command_id
                    WHERE o.company_id=50 AND o.attributed_store_business_id=1881 AND o.current_store_business_id=1882
                    """));
            var facts=new CustomerInquiryHandoffFacts(jdbc);
            var scope=new CustomerInquiryHandoffFacts.StoreScope(50,881,1881,123,41);
            assertTrue(facts.inspect(scope).blocked(),"无来源的遗留现行咨询不能算零");
            jdbc.update("UPDATE customer_listing_inquiry SET status='CLOSED' WHERE id=101");
            var result=facts.inspect(scope);
            assertFalse(result.blocked());
            assertEquals(1,result.items().size());
            assertEquals("5",result.items().get(0).lastVerifiedListingVersion());
            assertTrue(facts.inspect(new CustomerInquiryHandoffFacts.StoreScope(50,882,1882,123,41)).items().isEmpty());
            jdbc.update("UPDATE customer_listing_inquiry SET validation_state='NEEDS_RECHECK' WHERE id<>101");
            assertTrue(facts.inspect(scope).blocked());
            jdbc.update("UPDATE customer_listing_inquiry SET validation_state='CONFIRMED',status='UNKNOWN' WHERE id<>101");
            assertTrue(facts.inspect(scope).blocked(),"未识别状态不能作为零待办");
            if (assetMode) {
                if (hrMode) {
                    // 另起本案这两条真实 HTTP 数据，移除前一子用例有意损坏的隔离测试资料。
                    jdbc.update("DELETE FROM customer_inquiry_day_store_origin");
                    jdbc.update("DELETE FROM customer_inquiry_command_receipt");
                    jdbc.update("DELETE FROM customer_listing_inquiry");
                } else jdbc.update("UPDATE customer_listing_inquiry SET status='CLOSED'");
                if (strictMode) {
                    strictLifecycleAndCas(jdbc,tx,domain,inquiries,receipts,service,mvc,filter,gateway,ids);
                    return;
                }
                jdbc.execute(Files.readString(Path.of("../sql/migrations/20261216_customer_profile_original_store.sql"))
                        .replace(" CHARACTER SET ascii COLLATE ascii_bin","").replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4",""));
                // 2730 原档案夹具不授外店权限；两条新增问询分别使用当时本店签名。
                for (long id=9;id<=10;id++) jdbc.update("""
                        INSERT INTO customer_profile_original_store(profile_id,profile_type,company_id,store_org_id,initial_owner_user_id,
                            initial_broker_id,initial_identity_revision,created_ms,ingress_binding_sha256,signed_scope_sha256)
                        VALUES (?,'CUSTOMER',50,?,123,41,0,?,?,?)
                        """,id,hrMode || id==9?881L:882L,Instant.now().minusSeconds(60).toEpochMilli(),
                        (id==9?"a":"c").repeat(64),(id==9?"b":"d").repeat(64));
                mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",PATH,cmd.formatted("asset-old"),123,
                        Map.of("BROKER",41L,"COMPANY",50L,"STORE",1881L,"ORG_STORE",881L),List.of(OP)))
                        .andExpect(status().isOk());
                mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST","/customers/10/inquiries",cmd.formatted("asset-new"),123,claims,List.of(OP)))
                        .andExpect(status().isOk());
                assertEquals(List.of("asset-new:881:882","asset-old:881:881"),jdbc.query("""
                        SELECT command_id,attributed_store_org_id,current_store_org_id FROM customer_inquiry_day_store_origin
                        WHERE command_id LIKE 'asset-%' ORDER BY command_id
                        """,(r,n)->r.getString(1)+":"+r.getLong(2)+":"+r.getLong(3)));
                assertEquals(1,value(jdbc,"SELECT COUNT(DISTINCT business_date) FROM customer_inquiry_day_store_origin WHERE command_id LIKE 'asset-%'"));
                if (hrMode) {
                    testHrScope(jdbc,receipts);
                    return;
                }
                var readJdbc=new JdbcTemplate(database) {
                    @Override public <T> T queryForObject(String sql,Class<T> type) {
                        // H2 不支持 MySQL 会话变量；仍须真实进入只读事务。物理会话另由原生回归覆盖。
                        if (sql.equals("SELECT @@session.transaction_read_only")) return type.cast(
                                org.springframework.transaction.support.TransactionSynchronizationManager.isCurrentTransactionReadOnly());
                        return super.queryForObject(sql,type);
                    }
                };
                var cut=new CustomerHandoffInquiryCase(readJdbc);
                var mk=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
                var now=Instant.now(); var fixed=Clock.fixed(now,java.time.ZoneOffset.UTC);
                var day=ListingRegistrationDayStoreReceipt.businessDate(now).toString();
                var ds=HandoffFinalizeCaseEvidence.issueDepartment(new HandoffFinalizeCaseEvidence.Case(50,70,123,125,126,127,
                        java.util.UUID.randomUUID(),1,2,3,"e".repeat(64),java.util.UUID.randomUUID(),now.getEpochSecond(),now.plusSeconds(10).getEpochSecond()),
                        "marketing",mk.getPrivate());
                var wrongDepartment=HandoffFinalizeCaseEvidence.issueDepartment(new HandoffFinalizeCaseEvidence.Case(50,71,123,125,126,127,
                        ds.scope().assignment(),1,2,3,"e".repeat(64),ds.scope().nonce(),now.getEpochSecond(),now.plusSeconds(10).getEpochSecond()),
                        "marketing",mk.getPrivate());
                var oldPermit=HandoffFinalizeCaseEvidence.issueCustomerReadPermit(ds,new HandoffFinalizeCaseEvidence.FrozenStore(881,1881,1,71,day),
                        java.util.UUID.randomUUID(),1,1,now.getEpochSecond(),now.plusSeconds(5).getEpochSecond(),"auth",auth.getPrivate());
                var newPermit=HandoffFinalizeCaseEvidence.issueCustomerReadPermit(ds,new HandoffFinalizeCaseEvidence.FrozenStore(882,1882,1,72,day),
                        java.util.UUID.randomUUID(),1,1,now.getEpochSecond(),now.plusSeconds(5).getEpochSecond(),"auth",auth.getPrivate());
                var oldReq=HandoffFinalizeCaseEvidence.issueCustomerOpenInquiryAssetRequest(oldPermit,"marketing",mk.getPrivate());
                var newReq=HandoffFinalizeCaseEvidence.issueCustomerOpenInquiryAssetRequest(newPermit,"marketing",mk.getPrivate());
                CustomerHandoffInquiryCase.Gate oldGate=challenge->assetAuthorization(oldPermit,challenge,now,mk,auth);
                CustomerHandoffInquiryCase.Gate newGate=challenge->assetAuthorization(newPermit,challenge,now,mk,auth);
                var oldAsset=cut.enumerateDepartedOpenAssets(ds,oldPermit,oldReq,"marketing",mk.getPublic(),"auth",auth.getPublic(),
                        "customer",signing.getPrivate(),oldGate,fixed,receipts);
                var newAsset=cut.enumerateDepartedOpenAssets(ds,newPermit,newReq,"marketing",mk.getPublic(),"auth",auth.getPublic(),
                        "customer",signing.getPrivate(),newGate,fixed,receipts);
                assertEquals(oldAsset,HandoffFinalizeCaseEvidence.verifyCustomerOpenInquiryAssetProof(ds,oldPermit,oldReq,oldAsset,
                        "auth",auth.getPublic(),"marketing",mk.getPublic(),"customer",signing.getPublic(),now));
                assertEquals(newAsset,HandoffFinalizeCaseEvidence.verifyCustomerOpenInquiryAssetProof(ds,newPermit,newReq,newAsset,
                        "auth",auth.getPublic(),"marketing",mk.getPublic(),"customer",signing.getPublic(),now));
                long oldId=value(jdbc,"SELECT inquiry_id FROM customer_inquiry_day_store_origin WHERE command_id='asset-old'");
                long newId=value(jdbc,"SELECT inquiry_id FROM customer_inquiry_day_store_origin WHERE command_id='asset-new'");
                assertEquals(List.of(HandoffFinalizeCaseEvidence.customerInquiryOpaqueRef(ds,oldId,"customer",signing.getPrivate())),
                        oldAsset.items().stream().map(com.bkanent.common.authz.ListingDraftItemsEvidence.Item::opaqueRef).toList());
                assertEquals(List.of(HandoffFinalizeCaseEvidence.customerInquiryOpaqueRef(ds,newId,"customer",signing.getPrivate())),
                        newAsset.items().stream().map(com.bkanent.common.authz.ListingDraftItemsEvidence.Item::opaqueRef).toList());
                // 首看在隔离中独立签发。真实咨询仍由原签名 HTTP 创建，不构造伪 2730 回执冒充生产数据。
                var trust=new MarketingHandoffFirstView.Trust(new MarketingHandoffFirstView.Key("first-marketing",mk.getPublic()),
                        new MarketingHandoffFirstView.Key("first-auth",auth.getPublic()),new MarketingHandoffFirstView.Key("first-customer",signing.getPublic()));
                var caseScope=new MarketingHandoffFirstView.Scope(java.util.UUID.randomUUID(),java.util.UUID.randomUUID(),50,123,125,127,128,
                        881,71,1881,1,70,1,2,3,"a".repeat(64),"e".repeat(64));
                var offer=MarketingHandoffFirstView.offer(caseScope,"f".repeat(64),now,now.getEpochSecond()+10,trust.marketing().id(),mk.getPrivate());
                var permit=MarketingHandoffFirstView.permit(offer,trust.marketing(),now,now.getEpochSecond()+10,trust.auth().id(),auth.getPrivate());
                var checks=new AtomicInteger();
                CustomerHandoffInquiryCase.FirstViewGate previewGate=challenge->{
                    checks.incrementAndGet();
                    return new MarketingHandoffFirstView.LivePair(MarketingHandoffFirstView.attestMarketing(permit,challenge,now,trust.marketing().id(),mk.getPrivate()),
                            MarketingHandoffFirstView.attestAuth(permit,challenge,now,trust.auth().id(),auth.getPrivate()));
                };
                var preview=cut.previewParticipantOpenAssets(offer,permit,trust,signing.getPrivate(),previewGate,fixed,receipts);
                assertEquals(preview,MarketingHandoffFirstView.verifyProof(offer,permit,preview,trust,now));
                assertEquals(2,checks.get());
                assertEquals(MarketingHandoffFirstView.Coverage.POSITIVE_INQUIRIES_ONLY,preview.coverage());
                assertEquals(List.of(MarketingHandoffFirstView.opaque(caseScope,oldId,trust.customer().id(),signing.getPrivate())),
                        preview.items().stream().map(ListingDraftItemsEvidence.Item::opaqueRef).toList());
                assertNotEquals(oldAsset.items().get(0).opaqueRef(),preview.items().get(0).opaqueRef());
                var differentCommand=MarketingHandoffFirstView.offer(caseScope,"0".repeat(64),now,now.getEpochSecond()+10,trust.marketing().id(),mk.getPrivate());
                assertThrows(AuthzException.class,()->cut.previewParticipantOpenAssets(differentCommand,permit,trust,signing.getPrivate(),
                        ignoredNonce->fail("跨登记短票不得触及首看查询"),fixed,receipts));
                jdbc.update("UPDATE customer_listing_inquiry SET status='CLOSED' WHERE id=?",oldId);
                var empty=cut.previewParticipantOpenAssets(offer,permit,trust,signing.getPrivate(),previewGate,fixed,receipts);
                assertTrue(empty.items().isEmpty());
                assertEquals(MarketingHandoffFirstView.Coverage.PROVEN_EMPTY_INQUIRIES_ONLY,empty.coverage());
                jdbc.update("UPDATE customer_listing_inquiry SET status='OPEN' WHERE id=?",oldId);
                var drift=new AtomicInteger();
                assertEquals(AuthzErrorCode.CONTEXT_CONFLICT,assertThrows(AuthzException.class,()->cut.previewParticipantOpenAssets(
                        offer,permit,trust,signing.getPrivate(),n->{
                            if (drift.incrementAndGet()==2) jdbc.update("UPDATE customer_listing_inquiry SET status='CLOSED' WHERE id=?",oldId);
                            return previewGate.confirm(n);
                        },fixed,receipts)).code());
                jdbc.update("UPDATE customer_listing_inquiry SET status='OPEN' WHERE id=?",oldId);
                assertThrows(AuthzException.class,()->cut.enumerateDepartedOpenAssets(wrongDepartment,oldPermit,oldReq,"marketing",mk.getPublic(),
                        "auth",auth.getPublic(),"customer",signing.getPrivate(),n->fail("跨部门案不得触及客户数据"),fixed,receipts));
                var oldEnum=HandoffFinalizeCaseEvidence.issueCustomerOpenInquiryRequest(oldPermit,"marketing",mk.getPrivate());
                assertThrows(AuthzException.class,()->cut.enumerateDepartedOpenAssets(ds,oldPermit,oldEnum,"marketing",mk.getPublic(),
                        "auth",auth.getPublic(),"customer",signing.getPrivate(),n->fail("旧归因读取不能改为资产读票"),fixed,receipts));
                jdbc.update("UPDATE customer_listing_inquiry SET customer_id=10 WHERE id=?",oldId);
                assertEquals(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,assertThrows(AuthzException.class,
                        ()->cut.previewParticipantOpenAssets(offer,permit,trust,signing.getPrivate(),previewGate,fixed,receipts)).code());
                assertEquals(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,assertThrows(AuthzException.class,()->cut.enumerateDepartedOpenAssets(ds,
                        oldPermit,oldReq,"marketing",mk.getPublic(),"auth",auth.getPublic(),"customer",signing.getPrivate(),oldGate,fixed,receipts)).code());
                jdbc.update("UPDATE customer_listing_inquiry SET customer_id=9 WHERE id=?",oldId);
                jdbc.update("DELETE FROM customer_profile_original_store WHERE profile_id=10");
                assertEquals(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,assertThrows(AuthzException.class,
                        ()->cut.previewParticipantOpenAssets(offer,permit,trust,signing.getPrivate(),previewGate,fixed,receipts)).code());
                assertEquals(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,assertThrows(AuthzException.class,()->cut.enumerateDepartedOpenAssets(ds,
                        oldPermit,oldReq,"marketing",mk.getPublic(),"auth",auth.getPublic(),"customer",signing.getPrivate(),oldGate,fixed,receipts)).code());
                assertEquals(2,value(jdbc,"SELECT COUNT(*) FROM customer_inquiry_day_store_origin WHERE command_id LIKE 'asset-%'"));
            }
        } finally { database.shutdown(); }
    }

    private static void strictLifecycleAndCas(JdbcTemplate db,JdbcTransactionManager tx,CustomerDomainService profiles,
            CustomerListingInquiryDomainService inquiries,CustomerInquiryCommandReceiptStore receipts,CustomerListingInquiryServiceImpl following,
            org.springframework.test.web.servlet.MockMvc inquiryHttp,AuthzIngressFilter filter,java.security.KeyPair gateway,AtomicInteger ids) throws Exception {
        db.update("DELETE FROM customer_profile WHERE id IN (9,10)"); // 只清除本测试前半部合成输入，非业务删除或回填。
        for(String sql:List.of("20261216_customer_profile_original_store.sql","20261216_customer_profile_creation_origin.sql","20261216_customer_inquiry_status_origin.sql"))
            fixtureDdl(db,Files.readString(Path.of("../sql/migrations",sql)));
        for(String sql:List.of("customer-hr-creation-coverage.sql","customer-hr-lifecycle-coverage.sql","customer-hr-case-effective-cas.sql")) {
            var ddl=Files.readString(Path.of("../scripts/verification/fixtures",sql));int trigger=ddl.indexOf("CREATE TRIGGER");
            fixtureDdl(db,trigger<0?ddl:ddl.substring(0,trigger));
        }
        // 本原有生命周期夹具没有核证后的楼盘归属；仍提供新版本真实枚举所依赖的空表。
        db.execute("CREATE TABLE customer_buyer_project_relationship(first_inquiry_id BIGINT PRIMARY KEY,first_company BIGINT,first_store BIGINT)");
        db.execute("CREATE TABLE customer_buyer_project_current(first_inquiry_id BIGINT PRIMARY KEY,current_actor BIGINT)");
        var env=new org.springframework.mock.env.MockEnvironment().withProperty("server.address","127.0.0.1");
        var creation=new CustomerHrCreationCoverage(db,env); var life=new CustomerHrLifecycleCoverage(db,env);
        following.setHrCreationCoverage(creation); following.setHrLifecycleCoverage(life);
        following.setStatusOrigin(new CustomerInquiryStatusOrigin(db));
        var management=new com.bkanent.customer.service.impl.CustomerManagementServiceImpl(profiles,null,null,null,
                mock(com.bkanent.customer.converter.CustomerConverter.class),null,null);
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(management,"bindProfileCreationOrigin",new CustomerProfileCreationOrigin(db));
        management.setHrCreationCoverage(creation); management.setHrLifecycleCoverage(life);
        var proxy=new ProxyFactory(management);
        proxy.addAdvice(new TransactionInterceptor(tx,new AnnotationTransactionAttributeSource()));
        var profileHttp=MockMvcBuilders.standaloneSetup(new com.bkanent.customer.controller.CustomerController(
                (CustomerManagementService)proxy.getProxy(),null)).setControllerAdvice(new AuthzRestExceptionHandler()).addFilters(filter).build();
        var profileIds=new AtomicInteger(8);
        when(profiles.save(any(CustomerEntity.class))).thenAnswer(c->{
            CustomerEntity e=c.getArgument(0);e.setId((long)profileIds.incrementAndGet());
            db.update("INSERT INTO customer_profile(id,owner_user_id,broker_id,profile_type,deleted,name,created_at,updated_at) VALUES(?,?,?,?,0,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",
                    e.getId(),e.getOwnerUserId(),e.getBrokerId(),e.getProfileType(),e.getName());
            entityStart(db,"PROFILE",e.getId(),e.getId(),null);
            doReturn(e).when(profiles).getById(e.getId());
            return true;
        });
        when(profiles.removeById(10L)).thenAnswer(c->{
            db.update("UPDATE customer_profile SET deleted=1 WHERE id=10");
            entityEnd(db,"PROFILE",10,10,null,null,1);return true;
        });
        doAnswer(c->{
            CustomerListingInquiryEntity e=c.getArgument(0);e.setId((long)ids.incrementAndGet());
            db.update("""
                    INSERT INTO customer_listing_inquiry(id,customer_id,listing_id,broker_id,owner_user_id,status,validation_state,
                      checked_listing_version,inquiry_channel,inquiry_content,checked_at) VALUES(?,?,?,?,?,?,?,?,?,?,CURRENT_TIMESTAMP)
                    """,e.getId(),e.getCustomerId(),e.getListingId(),e.getBrokerId(),e.getOwnerUserId(),e.getStatus(),e.getValidationState(),
                    e.getCheckedListingVersion(),e.getInquiryChannel(),e.getInquiryContent());
            entityStart(db,"INQUIRY",e.getId(),e.getCustomerId(),e.getStatus());return true;
        }).when(inquiries).save(any(CustomerListingInquiryEntity.class));
        var idsByStore=Map.of("BROKER",41L,"COMPANY",50L,"STORE",1881L,"ORG_STORE",881L);
        for(String type:List.of("CUSTOMER","OWNER")) profileHttp.perform(CustomerSignedHttpFixture.signed(gateway,"POST","/customers",
                "{\"profileType\":\""+type+"\",\"name\":\"合成原店档案\",\"mobile\":\"00000000231\",\"brokerId\":41}",123,idsByStore,List.of("customer.create")))
                .andExpect(status().isOk());
        for(String tag:List.of("hr-live-real","hr-closed-real")) inquiryHttp.perform(CustomerSignedHttpFixture.signed(gateway,"POST",PATH,
                "{\"listingId\":77,\"inquiryContent\":\"合成未结原件\",\"requestId\":\""+tag+"\"}",123,idsByStore,List.of(OP))).andExpect(status().isOk());
        long live=value(db,"SELECT inquiry_id FROM customer_inquiry_day_store_origin WHERE command_id='hr-live-real'");
        long closing=value(db,"SELECT inquiry_id FROM customer_inquiry_day_store_origin WHERE command_id='hr-closed-real'");
        var last=inquiries.getById(closing);last.setCheckedAt(java.time.LocalDateTime.now());
        var existing=profiles.getById(9L);
        when(profiles.getOne(any(com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper.class))).thenReturn(existing);
        when(inquiries.getOne(any(com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper.class))).thenReturn(last);
        when(inquiries.updateById(any(CustomerListingInquiryEntity.class))).thenAnswer(c->{
            CustomerListingInquiryEntity e=c.getArgument(0);
            assertEquals(closing,e.getId());db.update("UPDATE customer_listing_inquiry SET status=? WHERE id=?",e.getStatus(),e.getId());
            entityEnd(db,"INQUIRY",e.getId(),e.getCustomerId(),"OPEN",e.getStatus(),0);return true;
        });
        inquiryHttp.perform(CustomerSignedHttpFixture.signed(gateway,"PUT","/customers/inquiries/"+closing+"/status","{\"status\":\"CLOSED\"}",123,idsByStore,List.of(OP)))
                .andExpect(status().isOk());
        profileHttp.perform(CustomerSignedHttpFixture.signed(gateway,"DELETE","/customers/10","",123,idsByStore,List.of("customer.delete.own")))
                .andExpect(status().isOk());
        assertEquals(2,value(db,"SELECT COUNT(*) FROM customer_hr_lifecycle_terminal"));
        assertEquals(1,value(db,"SELECT COUNT(*) FROM customer_inquiry_status_origin WHERE status_after='CLOSED'"));
        var gen=KeyPairGenerator.getInstance("Ed25519");var marketing=gen.generateKeyPair();var auth=gen.generateKeyPair();var customer=gen.generateKeyPair();
        var clock=Clock.fixed(Instant.now(),java.time.ZoneOffset.UTC);long sec=clock.instant().getEpochSecond();
        var marketPin=new HrHandoffCompletionEvidence.Pin("market",marketing.getPublic());
        var authPin=new HrHandoffCompletionEvidence.Pin("auth",auth.getPublic());
        var customerPin=new HrHandoffCompletionEvidence.Pin("signed-domain",customer.getPublic());
        var reader=new HrHandoffCustomerOriginReader(db,clock,50,marketPin.id(),marketPin.key(),customerPin.id(),customer.getPrivate(),receipts);
        var released=new java.util.concurrent.atomic.AtomicBoolean(false);
        var formallyComplete=new java.util.HashMap<java.util.UUID,String>();
        HrHandoffEffectiveVisibilityRpc center=q->{
            q.verify(customerPin,clock.instant());
            boolean canSee=q.use()==HrHandoffEffectiveVisibilityRpc.Purpose.RELEASE_PREPARED
                    ?released.get():q.receipt().equals(formallyComplete.get(q.caseRef()));
            return canSee?HrHandoffEffectiveVisibilityRpc.Proof.sign(q,clock.instant(),marketPin.id(),marketing.getPrivate()):null;
        };
        var caseFence=new CustomerHrCaseBusinessFence(db,center,marketPin,customerPin.id(),customer.getPrivate(),clock);
        caseFence.bindAdmission(new CustomerHrCaseAdmission(db,50,center,marketPin,customerPin.id(),customer.getPrivate(),clock));
        reader.completedResponsibility(caseFence);
        // 真实签名原业务入口与真实 Customer 域 prepare 使用同一个 H2 事务/持久围栏；中心值是依赖夹具。
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(management,"bindHrCaseFence",caseFence);
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(following,"bindHrCaseFence",caseFence);
        var actualWriter=new CustomerHrResponsibilityCas(db,50,marketPin,authPin,reader.nativeOwnerCasAuthority(),clock,caseFence);
        var provider=CustomerHrDomainConfiguration.provider(50,marketPin,authPin,customerPin,customer.getPrivate(),reader,actualWriter,clock);
        var original=new HrHandoffCustomerOriginRpc.CaseSource(java.util.UUID.randomUUID(),50,123,125,"a".repeat(64));
        var target=new HrHandoffCompletionEvidence.Target(original,881,1,"b".repeat(64));
        var nonce=java.util.UUID.randomUUID();
        var unsigned=new HrHandoffCustomerDomainRpc.Cut(HrHandoffCustomerDomainRpc.Read.SOURCE,target,null,nonce,sec,sec+8,"market",null);
        assertEquals(AuthzErrorCode.PERMISSION_DENIED,assertThrows(AuthzException.class,()->provider.source(unsigned)).code());
        var seen=provider.source(HrHandoffCustomerDomainRpc.Cut.sign(HrHandoffCustomerDomainRpc.Read.SOURCE,target,null,nonce,clock.instant(),marketPin.id(),marketing.getPrivate()));
        var rights=provider.rights(HrHandoffCustomerDomainRpc.Cut.sign(HrHandoffCustomerDomainRpc.Read.RIGHTS,target,seen,java.util.UUID.randomUUID(),clock.instant(),marketPin.id(),marketing.getPrivate()));
        rights.verify(target,seen,customerPin,clock.instant());
        seen.verify(HrHandoffCompletionEvidence.Domain.CUSTOMER,HrHandoffCompletionEvidence.caseKey(original,881),nonce,
                new HrHandoffCompletionEvidence.Pin("signed-domain",customer.getPublic()),clock.instant());
        assertEquals(List.of(1,1,0),seen.cuts().stream().map(f->f.items().size()).toList());
        assertThrows(AuthzException.class,()->reader.issueNativeScope(new HrHandoffCompletionEvidence.Target(original,882,1,target.manifestDigest()),java.util.UUID.randomUUID()));
        db.update("UPDATE customer_listing_inquiry SET status='CLOSED' WHERE id=?",live); // 旁路只改状态，没有 2450/终态原件。
        assertThrows(AuthzException.class,()->reader.issueNativeScope(target,java.util.UUID.randomUUID()));
        db.update("UPDATE customer_listing_inquiry SET status='OPEN' WHERE id=?",live);
        var facts=db.queryForList("SELECT * FROM customer_profile_original_store WHERE profile_id IN(9,10) ORDER BY profile_id");
        var inquiriesBefore=db.queryForList("SELECT * FROM customer_inquiry_day_store_origin ORDER BY inquiry_id");

        String prior="f".repeat(64);
        var review=casSeal(auth,target,HrHandoffCompletionEvidence.Action.INDEPENDENT_REVIEW,prior,sec);
        String decision=HrHandoffCompletionEvidence.digest(review.action().name()+"\n"+target.binding()+"\n"+review.actor()+"\n"+review.request()+"\n"+prior);
        var d=HrHandoffCompletionEvidence.Domain.CUSTOMER;
        var prepare=HrHandoffCustomerDomainRpc.Write.sign(HrHandoffCompletionEvidence.Effect.PREPARED_NO_EFFECT,target,decision,seen.stableDigest(),null,review,
                java.util.UUID.randomUUID(),clock.instant(),marketPin.id(),marketing.getPrivate());
        var prepared=provider.apply(prepare);
        prepared.verify(d,prepare.effect(),target,decision,seen.stableDigest(),prepare.nonce(),customerPin,clock.instant());
        assertEquals(123,value(db,"SELECT owner_user_id FROM customer_profile WHERE id=9"));
        assertEquals(1,value(db,"SELECT COUNT(*) FROM customer_hr_scope_reservation WHERE actor_id=123 AND original_store=881"));
        String newBody="{\"profileType\":\"CUSTOMER\",\"name\":\"合成新增\",\"mobile\":\"00000000921\",\"brokerId\":41}";
        profileHttp.perform(CustomerSignedHttpFixture.signed(gateway,"POST","/customers",newBody,123,idsByStore,List.of("customer.create")))
                .andExpect(status().isConflict());
        var distinct=Map.of("BROKER",41L,"COMPANY",50L,"STORE",1882L,"ORG_STORE",882L);
        profileHttp.perform(CustomerSignedHttpFixture.signed(gateway,"POST","/customers",newBody,123,distinct,List.of("customer.create")))
                .andExpect(status().isOk());
        assertEquals(882,value(db,"SELECT store_org_id FROM customer_profile_original_store WHERE profile_id=11"));
        assertEquals(seen.stableDigest(),reader.issueNativeScope(target,java.util.UUID.randomUUID()).stableDigest());
        var activation=casSeal(auth,target,HrHandoffCompletionEvidence.Action.ACTIVATE,"e".repeat(64),sec);
        var commit=HrHandoffCustomerDomainRpc.Write.sign(HrHandoffCompletionEvidence.Effect.EFFECTIVE,target,decision,seen.stableDigest(),prepared.receiptId(),
                activation,java.util.UUID.randomUUID(),clock.instant(),marketPin.id(),marketing.getPrivate());
        var effect=provider.apply(commit);
        effect.verify(d,commit.effect(),target,decision,seen.stableDigest(),commit.nonce(),customerPin,clock.instant());
        assertEquals(effect.receiptId(),provider.apply(commit).receiptId());
        assertEquals(125,value(db,"SELECT owner_user_id FROM customer_profile WHERE id=9"));
        assertEquals(125,value(db,"SELECT owner_user_id FROM customer_listing_inquiry WHERE id="+live));
        assertEquals(123,value(db,"SELECT owner_user_id FROM customer_profile WHERE id=10"));
        assertEquals(123,value(db,"SELECT owner_user_id FROM customer_listing_inquiry WHERE id="+closing));
        assertEquals(facts,db.queryForList("SELECT * FROM customer_profile_original_store WHERE profile_id IN(9,10) ORDER BY profile_id"));
        assertEquals(inquiriesBefore,db.queryForList("SELECT * FROM customer_inquiry_day_store_origin ORDER BY inquiry_id"));
        assertEquals(123,value(db,"SELECT owner_user_id FROM customer_profile WHERE id=11"));
        profileHttp.perform(CustomerSignedHttpFixture.signed(gateway,"POST","/customers",newBody,123,idsByStore,List.of("customer.create")))
                .andExpect(status().isConflict());
        released.set(true);
        profileHttp.perform(CustomerSignedHttpFixture.signed(gateway,"POST","/customers",newBody,123,idsByStore,List.of("customer.create")))
                .andExpect(status().isOk());
        assertEquals(0,value(db,"SELECT COUNT(*) FROM customer_hr_scope_reservation"));
        assertEquals(effect.receiptId(),provider.apply(commit).receiptId());
        System.out.println("HR_REAL_SIGNED_CUSTOMER_LIFECYCLE_SAME_SCOPE_SEAL_PHYSICAL_HANDLER_CAS_ORIGINALS_OK");
        System.out.println("HR_CUSTOMER_NATIVE_PREPARED_EXACT_OLD_SHOP_CREATION_FENCE_REAL_HTTP_OTHER_ORIGIN_STABLE_RELEASE_OK");
        // H2 镜像实际 MySQL 触发器列；两案准备、生效、签名与回执走正式域入口。
        entityTransferred(db,"PROFILE",9,9,null);
        entityTransferred(db,"INQUIRY",live,9,"OPEN");
        var secondSource=new HrHandoffCustomerOriginRpc.CaseSource(java.util.UUID.randomUUID(),50,125,126,"5".repeat(64));
        var second=new HrHandoffCompletionEvidence.Target(secondSource,881,1,"6".repeat(64));
        assertThrows(AuthzException.class,()->reader.issueNativeScope(second,java.util.UUID.randomUUID()));
        formallyComplete.put(target.source().caseRef(),effect.receiptId());
        var nextCut=reader.issueNativeScope(second,java.util.UUID.randomUUID());
        assertEquals(List.of(1,1,0),nextCut.cuts().stream().map(f->f.items().size()).toList());
        // 只排除能证明早已办结的原人问询；删掉原闭环证，不得以无关历史为由漏过。
        var closedProof=db.queryForObject("""
                SELECT ingress_body_digest FROM customer_hr_lifecycle_terminal WHERE item_kind='INQUIRY' AND resource_id=?
                """,String.class,closing);
        assertEquals(1,db.update("""
                UPDATE customer_hr_lifecycle_terminal SET ingress_body_digest=? WHERE item_kind='INQUIRY' AND resource_id=?
                ""","0".repeat(64),closing));
        try {
            assertEquals(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,
                    assertThrows(AuthzException.class,()->reader.issueNativeScope(second,java.util.UUID.randomUUID())).code());
        } finally {
            assertEquals(1,db.update("""
                    UPDATE customer_hr_lifecycle_terminal SET ingress_body_digest=? WHERE item_kind='INQUIRY' AND resource_id=?
                    """,closedProof,closing));
        }
        assertEquals(nextCut.stableDigest(),reader.issueNativeScope(second,java.util.UUID.randomUUID()).stableDigest());
        assertNotEquals(seen.cuts().get(0).items().get(0),nextCut.cuts().get(0).items().get(0));
        assertThrows(AuthzException.class,()->reader.issueNativeScope(
                new HrHandoffCompletionEvidence.Target(secondSource,882,1,second.manifestDigest()),java.util.UUID.randomUUID()));
        var oldFences=db.queryForList("SELECT * FROM customer_hr_case_fence WHERE case_ref=? ORDER BY resource_kind,resource_id",
                target.source().caseRef().toString());
        var nextReview=casSeal(auth,second,HrHandoffCompletionEvidence.Action.INDEPENDENT_REVIEW,prior,sec,43);
        var nextDecision=HrHandoffCompletionEvidence.digest(nextReview.action().name()+"\n"+second.binding()+"\n"+nextReview.actor()
                +"\n"+nextReview.request()+"\n"+prior);
        var nextPrepared=provider.apply(HrHandoffCustomerDomainRpc.Write.sign(HrHandoffCompletionEvidence.Effect.PREPARED_NO_EFFECT,
                second,nextDecision,nextCut.stableDigest(),null,nextReview,java.util.UUID.randomUUID(),clock.instant(),marketPin.id(),marketing.getPrivate()));
        assertEquals(125,value(db,"SELECT owner_user_id FROM customer_profile WHERE id=9"));
        var nextActivation=casSeal(auth,second,HrHandoffCompletionEvidence.Action.ACTIVATE,"8".repeat(64),sec,43);
        var nextCommit=HrHandoffCustomerDomainRpc.Write.sign(HrHandoffCompletionEvidence.Effect.EFFECTIVE,second,nextDecision,
                nextCut.stableDigest(),nextPrepared.receiptId(),nextActivation,java.util.UUID.randomUUID(),clock.instant(),marketPin.id(),marketing.getPrivate());
        var nextEffect=provider.apply(nextCommit);
        assertThrows(AuthzException.class,()->caseFence.profile(9,126L,43L));
        formallyComplete.put(secondSource.caseRef(),nextEffect.receiptId());
        assertTrue(caseFence.profile(9,126L,43L));
        assertTrue(caseFence.inquiry(live,126L,43L));
        assertThrows(AuthzException.class,()->caseFence.profile(9,125L,42L));
        assertEquals(126,value(db,"SELECT owner_user_id FROM customer_profile WHERE id=9"));
        assertEquals(126,value(db,"SELECT owner_user_id FROM customer_listing_inquiry WHERE id="+live));
        assertEquals(facts,db.queryForList("SELECT * FROM customer_profile_original_store WHERE profile_id IN(9,10) ORDER BY profile_id"));
        assertEquals(inquiriesBefore,db.queryForList("SELECT * FROM customer_inquiry_day_store_origin ORDER BY inquiry_id"));
        assertEquals(oldFences,db.queryForList("SELECT * FROM customer_hr_case_fence WHERE case_ref=? ORDER BY resource_kind,resource_id",
                target.source().caseRef().toString()));
        assertEquals(effect.receiptId(),provider.apply(commit).receiptId());
        assertEquals(nextEffect.receiptId(),provider.apply(nextCommit).receiptId());
        System.out.println("HR_CUSTOMER_ORDINARY_INDEPENDENT_NEW_CASE_KEEPS_ORIGINALS_AND_OLD_RECEIPT_OK");
    }
    private static void fixtureDdl(JdbcTemplate db,String ddl) {
        var sql=ddl.replace(" CHARACTER SET ascii COLLATE ascii_bin", "").replaceAll("(?m) ENGINE=InnoDB[^;]*", "")
                .replaceAll("UNIQUE KEY [A-Za-z0-9_]+\\(","UNIQUE (").replaceAll(",\\s*KEY [A-Za-z0-9_]+\\([^)]*\\)","");
        for(String q:sql.split(";")) if(!q.isBlank()) db.execute(q);
    }
    private static void entityStart(JdbcTemplate db,String kind,long id,long profile,String status) {
        // 测试 DB 按真实 MySQL 触发器字段镜像当前 DAO 一笔写；终态原操作仍必须由真实签名 HTTP 产生。
        db.update("INSERT INTO customer_hr_lifecycle_event(item_kind,resource_id,edge,after_profile_id,after_owner,after_broker,after_deleted,after_status) VALUES(?,?,'CREATED',?,123,41,0,?)",kind,id,profile,status);
    }
    private static void entityEnd(JdbcTemplate db,String kind,long id,long profile,String before,String after,int deleted) {
        db.update("""
                INSERT INTO customer_hr_lifecycle_event(item_kind,resource_id,edge,before_profile_id,before_owner,before_broker,before_deleted,before_status,
                    after_profile_id,after_owner,after_broker,after_deleted,after_status) VALUES(?,?,'CHANGED',?,123,41,0,?,?,123,41,?,?)
                """,kind,id,profile,before,profile,deleted,after);
    }
    private static void entityTransferred(JdbcTemplate db,String kind,long id,long profile,String status) {
        db.update("""
            INSERT INTO customer_hr_lifecycle_event(item_kind,resource_id,edge,before_profile_id,before_owner,before_broker,before_deleted,before_status,
                after_profile_id,after_owner,after_broker,after_deleted,after_status)
            VALUES(?,?,'CHANGED',?,123,41,0,?,?,125,42,0,?)
            """,kind,id,profile,status,profile,status);
    }
    private static HrHandoffCompletionEvidence.UserSeal casSeal(java.security.KeyPair k,HrHandoffCompletionEvidence.Target t,HrHandoffCompletionEvidence.Action action,String prior,long ts) {
        return casSeal(k,t,action,prior,ts,42);
    }
    private static HrHandoffCompletionEvidence.UserSeal casSeal(java.security.KeyPair k,HrHandoffCompletionEvidence.Target t,HrHandoffCompletionEvidence.Action action,String prior,long ts,long broker) {
        var u=new HrHandoffCompletionEvidence.UserSeal(action,t.binding(),java.util.UUID.randomUUID(),107,broker,"c".repeat(64),prior,ts,ts+8,"auth",null);
        return new HrHandoffCompletionEvidence.UserSeal(action,t.binding(),u.request(),107,broker,u.originalRequestDigest(),prior,ts,ts+8,"auth",
                casSign("bkanent:hr-handoff:completion:v1:auth:"+HrHandoffCompletionEvidence.purposeToken(action),u.bytes(),k));
    }
    private static String casSign(String purpose,byte[] bytes,java.security.KeyPair k) {
        return ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(purpose,AuthzContract.ALGORITHM,bytes,k.getPrivate()));
    }

    private static void testHrScope(JdbcTemplate jdbc,CustomerInquiryCommandReceiptStore receipts) throws Exception {
        var gen=KeyPairGenerator.getInstance("Ed25519"); var marketing=gen.generateKeyPair(); var customer=gen.generateKeyPair();
        var clock=Clock.systemUTC();
        var reader=new HrHandoffCustomerOriginReader(jdbc,clock,50,"hr-marketing",marketing.getPublic(),"hr-customer",customer.getPrivate(),receipts);
        var scope=new HrHandoffCustomerOriginRpc.CaseSource(java.util.UUID.randomUUID(),50,123,125,"a".repeat(64));
        java.util.function.Function<HrHandoffCustomerOriginRpc.CaseSource,HrHandoffCustomerOriginRpc.AssetChallenge> issue=
                id->HrHandoffCustomerOriginRpc.AssetChallenge.issue(id,java.util.UUID.randomUUID(),clock.instant(),"hr-marketing",marketing.getPrivate());
        var original=jdbc.queryForList("SELECT * FROM customer_inquiry_day_store_origin ORDER BY inquiry_id");
        long firstId=value(jdbc,"SELECT inquiry_id FROM customer_inquiry_day_store_origin WHERE command_id='asset-old'");
        var challenge=issue.apply(scope);
        var observed=reader.readAssetVersions(challenge);
        observed.verify(challenge,"hr-customer",customer.getPublic(),clock.instant());
        var present=HrHandoffCustomerOriginRpc.AssetStatus.OBSERVED_PROFILE_AND_OPEN_INQUIRY;
        var unknown=HrHandoffCustomerOriginRpc.AssetStatus.UNKNOWN;
        assertEquals(present,observed.status()); assertEquals(881L,observed.observedStore());
        assertEquals(2,observed.profiles().size()); assertEquals(2,observed.inquiries().size());
        var second=reader.readAssetVersions(issue.apply(scope));
        assertEquals(observed.profiles(),second.profiles()); assertEquals(observed.inquiries(),second.inquiries());
        var another=new HrHandoffCustomerOriginRpc.CaseSource(java.util.UUID.randomUUID(),50,123,125,"a".repeat(64));
        assertEquals(AuthzErrorCode.PERMISSION_DENIED,assertThrows(AuthzException.class,
                ()->observed.verify(issue.apply(another),"hr-customer",customer.getPublic(),clock.instant())).code());
        assertEquals(AuthzErrorCode.PERMISSION_DENIED,assertThrows(AuthzException.class,
                ()->reader.readAssetVersions(issue.apply(new HrHandoffCustomerOriginRpc.CaseSource(scope.caseRef(),51,123,125,scope.registeredDigest())))).code());
        jdbc.update("UPDATE customer_profile SET name='仅合成改版' WHERE id=9");
        var edited=reader.readAssetVersions(issue.apply(scope));
        assertEquals(present,edited.status()); assertNotEquals(observed.profiles(),edited.profiles()); assertEquals(observed.inquiries(),edited.inquiries());
        jdbc.update("UPDATE customer_listing_inquiry SET status='closed' WHERE id=?",firstId);
        assertEquals(unknown,reader.readAssetVersions(issue.apply(scope)).status());
        jdbc.update("UPDATE customer_listing_inquiry SET status='CLOSED' WHERE id=?",firstId);
        var current=reader.readAssetVersions(issue.apply(scope));
        assertEquals(present,current.status()); assertEquals(1,current.inquiries().size());
        // 仅当前状态分组，不是正式关闭的独立签名收尾；后一阶段另验。
        jdbc.update("INSERT INTO customer_listing_inquiry(id,customer_id,listing_id,owner_user_id,broker_id,status,validation_state,checked_listing_version) VALUES(900,9,77,123,41,'OPEN','CONFIRMED','5')");
        assertEquals(unknown,reader.readAssetVersions(issue.apply(scope)).status());
        jdbc.update("DELETE FROM customer_listing_inquiry WHERE id=900");
        jdbc.update("UPDATE customer_profile SET owner_user_id=124 WHERE id=9");
        assertEquals(unknown,reader.readAssetVersions(issue.apply(scope)).status());
        assertEquals(original,jdbc.queryForList("SELECT * FROM customer_inquiry_day_store_origin ORDER BY inquiry_id"));
        System.out.println("HR_REBUILD_CUSTOMER_REAL_SIGNED_INQUIRY_SAME_CUT_DRIFT_LEGACY_UNKNOWN_OK");
    }

    private static CustomerHandoffInquiryCase.Live assetAuthorization(HandoffFinalizeCaseEvidence.ReadPermit permit,
            java.util.UUID challenge,Instant now,java.security.KeyPair marketing,java.security.KeyPair auth) {
        return new CustomerHandoffInquiryCase.Live(HandoffFinalizeCaseEvidence.attestCustomerMarketingCurrent(permit,challenge,now,
                "marketing",marketing.getPrivate()),HandoffFinalizeCaseEvidence.attestCustomerAuthCurrent(permit,challenge,now,
                "auth",auth.getPrivate()));
    }

    private static int value(JdbcTemplate jdbc,String sql) { return jdbc.queryForObject(sql,Integer.class); }
}
