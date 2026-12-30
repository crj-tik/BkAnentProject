package com.bkanent.customer.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.rpc.*;
import com.bkanent.customer.config.CustomerAuthorizationProperties;
import com.bkanent.customer.controller.*;
import com.bkanent.customer.rpc.StudioCustomerViewingRead;
import com.fasterxml.jackson.databind.*;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.*;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import java.nio.file.*;
import java.util.*;
import com.bkanent.customer.entity.CustomerEntity;
import com.bkanent.customer.entity.CustomerListingInquiryEntity;
import com.bkanent.customer.service.impl.CustomerListingInquiryServiceImpl;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/** 原 Customer 表、真实发生日规则、原 HTTP/回执服务；调用方提供独立 Listing 真实授权检查。 */
public final class StudioViewingHumanDomainFixture {
    public final String temporaryBuyer="10000000-0000-4000-8000-000000000051";
    public final MockMvc http;
    public final StudioCustomerViewingRead reads;
    public final JdbcTemplate jdbc;
    public StudioViewingHumanDomainFixture(Map<String,String> authority,String listingKey,String listingSecret,
            ListingActualViewingRpcService listing,ListingDirectActualViewingRpcService temporaryListing,String studioKey,String studioSecret)throws Exception{
        var ds=new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build();
        jdbc=new JdbcTemplate(ds);jdbc.execute("SET MODE MySQL");
        jdbc.execute("CREATE TABLE customer_profile(id BIGINT PRIMARY KEY, profile_type VARCHAR(32),owner_user_id BIGINT,broker_id BIGINT,deleted INT,identity_revision BIGINT NOT NULL DEFAULT 0)");
        jdbc.execute("CREATE TABLE customer_listing_inquiry(id BIGINT PRIMARY KEY,customer_id BIGINT,listing_id BIGINT,owner_user_id BIGINT,broker_id BIGINT,deleted INT,validation_state VARCHAR(24),checked_at TIMESTAMP,checked_listing_version VARCHAR(255))");
        for(String file:List.of("20261209_customer_actual_viewing.sql","20261210_customer_actual_viewing_feedback.sql","20261209_customer_temporary_buyer.sql","20261209_customer_temporary_actual_viewing.sql","20261209_customer_temporary_buyer_link.sql","20261210_customer_temporary_actual_viewing_feedback.sql","20261216_customer_formal_viewing_registration_origin.sql","20261228_customer_temporary_viewing_registration_origin.sql")){
            var p=Path.of("../sql/migrations",file);new ResourceDatabasePopulator(new FileSystemResource(p)).execute(ds);
        }
        jdbc.execute("ALTER TABLE customer_formal_viewing_registration_origin ADD COLUMN profile_id_at_registration BIGINT");
        jdbc.execute("ALTER TABLE customer_formal_viewing_registration_origin ADD COLUMN profile_identity_revision_at_registration BIGINT");
        CustomerActualViewingTest.viewingTimeBasisFixture(ds);CustomerTemporaryActualViewingTest.temporaryViewingTimeBasisFixture(ds);ViewingFeedbackFieldsFixture.install(ds);
        jdbc.update("INSERT INTO customer_profile VALUES(9,'CUSTOMER',123,41,0,1)");
        jdbc.update("INSERT INTO customer_listing_inquiry VALUES(111,9,77,123,41,0,'CONFIRMED',CURRENT_TIMESTAMP,'5')");
        byte[] lookup=new byte[32];lookup[0]=51;jdbc.update("INSERT INTO customer_temporary_buyer_person VALUES(?)",lookup);
        jdbc.update("INSERT INTO customer_temporary_buyer_owner VALUES(?,?,?,?,?)",temporaryBuyer,lookup,123L,41L,System.currentTimeMillis()-600000);
        var m=new JdbcTransactionManager(ds);var client=new ListingActualViewingClient(listingKey,listingSecret);
        org.springframework.test.util.ReflectionTestUtils.setField(client,"listings",listing);
        var direct=new ListingDirectActualViewingClient(listingKey,listingSecret);org.springframework.test.util.ReflectionTestUtils.setField(direct,"listings",temporaryListing);
        var formal=proxy(new CustomerActualViewingService(jdbc,client,m,new ViewingRegistrationMonthPolicy()),m);
        var tempService=new CustomerTemporaryActualViewingService(jdbc,direct,m,new ViewingRegistrationMonthPolicy());
        tempService.useRegistrationOrigin(new TemporaryViewingRegistrationOrigin(jdbc));
        var temp=proxy(tempService,m);
        var feedback=proxy(new CustomerActualViewingFeedbackService(jdbc),m);
        var props=new CustomerAuthorizationProperties();props.setEnabled(true);props.setAuthorityPublicKeys(authority);
        reads=proxy(new StudioCustomerViewingRead(formal,temp,feedback,props,studioKey,studioSecret),m);
        var filter=new AuthzIngressFilter("/customers","customer-service",AuthzContract.MAX_BODY_BYTES,authority);
        // 旧 MyBatis 数据访问层用同一 H2 表适配，实际原咨询服务的权限、关联和投影保持真实。
        var profiles=mock(CustomerDomainService.class);
        when(profiles.getById(any())).thenAnswer(i->jdbc.query("SELECT * FROM customer_profile WHERE id=? AND deleted=0",(r,n)->{
            var x=new CustomerEntity();x.setId(r.getLong("id"));x.setOwnerUserId(r.getLong("owner_user_id"));x.setBrokerId(r.getLong("broker_id"));x.setProfileType(r.getString("profile_type"));return x;
        },i.getArgument(0,Long.class)).stream().findFirst().orElse(null));
        var inquiryRows=mock(CustomerListingInquiryDomainService.class);
        when(inquiryRows.listByCustomer(anyLong())).thenAnswer(i->jdbc.query("SELECT * FROM customer_listing_inquiry WHERE customer_id=? AND deleted=0",(r,n)->{
            var x=new CustomerListingInquiryEntity();x.setId(r.getLong("id"));x.setCustomerId(r.getLong("customer_id"));x.setListingId(r.getLong("listing_id"));x.setBrokerId(r.getLong("broker_id"));x.setOwnerUserId(r.getLong("owner_user_id"));
            x.setInquiryChannel("MANUAL");x.setStatus("OPEN");x.setValidationState(r.getString("validation_state"));x.setCheckedListingVersion(r.getString("checked_listing_version"));x.setCheckedAt(r.getTimestamp("checked_at").toLocalDateTime());return x;
        },i.getArgument(0,Long.class)));
        var comparisons=mock(CustomerInquiryComparisonDomainService.class);
        when(comparisons.listByInquiryIds(anyList())).thenReturn(List.of());
        var inquiryService=new CustomerListingInquiryServiceImpl(profiles,inquiryRows,null,null,comparisons,null,null);
        var temporaryService=new CustomerTemporaryBuyerService(jdbc,null);
        http=MockMvcBuilders.standaloneSetup(new CustomerInquiryController(inquiryService),new CustomerTemporaryBuyerController(temporaryService),new CustomerActualViewingController(formal),new CustomerTemporaryActualViewingController(temp),
            new CustomerActualViewingFeedbackController(feedback),new CustomerTemporaryActualViewingFeedbackController(feedback))
            .setMessageConverters(new org.springframework.http.converter.json.MappingJackson2HttpMessageConverter(new ObjectMapper().findAndRegisterModules().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)))
            .addFilters(filter).setControllerAdvice(new AuthzRestExceptionHandler()).build();
    }
    @SuppressWarnings("unchecked") private static <T>T proxy(T delegate,JdbcTransactionManager manager){
        var proxy=new ProxyFactory(delegate);proxy.setProxyTargetClass(true);
        proxy.addAdvice(new TransactionInterceptor(manager,new AnnotationTransactionAttributeSource()));return (T)proxy.getProxy();
    }
}
