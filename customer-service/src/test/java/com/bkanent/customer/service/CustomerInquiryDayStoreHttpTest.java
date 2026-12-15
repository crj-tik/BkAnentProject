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
        var database=new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build();
        try {
            var jdbc=new JdbcTemplate(database);
            jdbc.execute("SET MODE MySQL");
            jdbc.execute("CREATE TABLE customer_profile(id BIGINT PRIMARY KEY,owner_user_id BIGINT,broker_id BIGINT,profile_type VARCHAR(16),deleted INT)");
            jdbc.execute("INSERT INTO customer_profile VALUES (9,123,41,'CUSTOMER',0)");
            jdbc.execute("""
                    CREATE TABLE customer_listing_inquiry(id BIGINT PRIMARY KEY,customer_id BIGINT,listing_id BIGINT,broker_id BIGINT,
                        owner_user_id BIGINT,status VARCHAR(32),validation_state VARCHAR(24),checked_listing_version VARCHAR(255),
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
            var inquiries=mock(CustomerListingInquiryDomainService.class);
            var ids=new AtomicInteger(100);
            when(inquiries.save(any())).thenAnswer(call->{
                CustomerListingInquiryEntity e=call.getArgument(0);
                e.setId((long)ids.incrementAndGet());
                jdbc.update("INSERT INTO customer_listing_inquiry(id,customer_id,listing_id,broker_id,owner_user_id,status,validation_state,checked_listing_version) VALUES (?,?,?,?,?,?,?,?)",e.getId(),e.getCustomerId(),e.getListingId(),
                        e.getBrokerId(),e.getOwnerUserId(),e.getStatus(),e.getValidationState(),e.getCheckedListingVersion());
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
            var service=new CustomerListingInquiryServiceImpl(domain,inquiries,new CustomerInquiryCommandReceiptStore(jdbc,json),verify,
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
                        new ListingRegistrationDayStoreReceipt.Store(72,882,1882,1),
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
        } finally { database.shutdown(); }
    }

    private static int value(JdbcTemplate jdbc,String sql) { return jdbc.queryForObject(sql,Integer.class); }
}
