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
        runSignedInquiry(false);
    }

    @Test void sameDayMovesKeepAttributionAndClassifyByProvenClientAssetStore() throws Exception {
        runSignedInquiry(true);
    }

    private void runSignedInquiry(boolean assetMode) throws Exception {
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
                jdbc.update("UPDATE customer_listing_inquiry SET status='CLOSED'");
                jdbc.execute(Files.readString(Path.of("../sql/migrations/20261216_customer_profile_original_store.sql"))
                        .replace(" CHARACTER SET ascii COLLATE ascii_bin","").replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4",""));
                // 2730 原档案夹具不授外店权限；两条新增问询分别使用当时本店签名。
                for (long id=9;id<=10;id++) jdbc.update("""
                        INSERT INTO customer_profile_original_store(profile_id,profile_type,company_id,store_org_id,initial_owner_user_id,
                            initial_broker_id,initial_identity_revision,created_ms,ingress_binding_sha256,signed_scope_sha256)
                        VALUES (?,'CUSTOMER',50,?,123,41,0,?,?,?)
                        """,id,id==9?881L:882L,Instant.now().minusSeconds(60).toEpochMilli(),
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

    private static CustomerHandoffInquiryCase.Live assetAuthorization(HandoffFinalizeCaseEvidence.ReadPermit permit,
            java.util.UUID challenge,Instant now,java.security.KeyPair marketing,java.security.KeyPair auth) {
        return new CustomerHandoffInquiryCase.Live(HandoffFinalizeCaseEvidence.attestCustomerMarketingCurrent(permit,challenge,now,
                "marketing",marketing.getPrivate()),HandoffFinalizeCaseEvidence.attestCustomerAuthCurrent(permit,challenge,now,
                "auth",auth.getPrivate()));
    }

    private static int value(JdbcTemplate jdbc,String sql) { return jdbc.queryForObject(sql,Integer.class); }
}
