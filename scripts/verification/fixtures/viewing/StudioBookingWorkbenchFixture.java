package com.bkanent.listing.rag;
import com.bkanent.common.authz.*;
import com.bkanent.customer.service.*;
import com.bkanent.customer.service.impl.CustomerListingInquiryServiceImpl;
import com.bkanent.customer.controller.*;
import com.bkanent.customer.entity.*;
import com.bkanent.listing.config.*;
import com.bkanent.listing.controller.*;
import com.bkanent.listing.converter.ListingConverter;
import com.bkanent.listing.service.*;
import com.bkanent.listing.service.impl.*;
import com.fasterxml.jackson.databind.*;
import java.util.*;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.mockito.Mockito.*;
/** 预约查询、房源搜索和原单据读回共用原写库与业务方法，不向浏览器回传验签材料。 */
public record StudioBookingWorkbenchFixture(MockMvc listing,MockMvc customer){
    public static StudioBookingWorkbenchFixture create(StudioBookingOriginalChain d,Map<String,String> keys){
        var j=d.people;
        var profiles=mock(CustomerDomainService.class);when(profiles.getById(any())).thenAnswer(i->j.query("SELECT * FROM customer_profile WHERE id=? AND deleted=0",(r,n)->{
            var x=new CustomerEntity();x.setId(r.getLong("id"));x.setOwnerUserId(r.getLong("owner_user_id"));x.setBrokerId(r.getLong("broker_id"));x.setProfileType(r.getString("profile_type"));return x;
        },i.getArgument(0,Long.class)).stream().findFirst().orElse(null));
        var rows=mock(CustomerListingInquiryDomainService.class);
        when(rows.listByCustomer(anyLong())).thenAnswer(i->j.query("SELECT * FROM customer_listing_inquiry WHERE customer_id=? AND deleted=0",(r,n)->{
            var x=new CustomerListingInquiryEntity();x.setId(r.getLong("id"));x.setCustomerId(r.getLong("customer_id"));x.setListingId(r.getLong("listing_id"));x.setBrokerId(r.getLong("broker_id"));x.setOwnerUserId(r.getLong("owner_user_id"));
            x.setInquiryChannel("MANUAL");x.setStatus(r.getString("status"));x.setValidationState(r.getString("validation_state"));x.setCheckedListingVersion(r.getString("checked_listing_version"));x.setCheckedAt(r.getTimestamp("checked_at").toLocalDateTime());return x;
        },i.getArgument(0,Long.class)));
        var comparisons=mock(CustomerInquiryComparisonDomainService.class);when(comparisons.listByInquiryIds(anyList())).thenReturn(List.of());
        var inquiries=new CustomerListingInquiryServiceImpl(profiles,rows,null,null,comparisons,null,null);
        var customers=setup("/customers","customer-service",keys,new CustomerInquiryController(inquiries),new CustomerTemporaryBuyerController(new CustomerTemporaryBuyerService(j,null)));
        var fixture=(ListingMybatisH2Fixture)ReflectionTestUtils.getField(d,"db");
        var assets=new ListingAssetServiceImpl(fixture.assetMapper,d.domain);
        var rp=new ListingRagProperties();rp.setVersionedAuthorizationRequired(true);
        var identity=new ListingRagIdentity(rp,null);
        var manager=new ListingManagementServiceImpl(d.domain,new ListingConverter(),null,null,d.outbox,identity,null,null,d.receipts,null,assets,null,
                new DataSourceTransactionManager(d.jdbc.getDataSource()),null);
        var listings=setup("/listings","listing-master-service",keys,new ListingController(manager),new ListingViewingAppointmentController(d.originalFormal),
            new ListingTemporaryAppointmentController(d.originalTemporary),new ListingAppointmentLifecycleController(d.lifecycle()));
        return new StudioBookingWorkbenchFixture(listings,customers);
    }
    public static void verifyReadOnly(StudioBookingOriginalChain d,java.security.KeyPair pair,String kid)throws Exception{
        var web=create(d,Map.of(kid,com.bkanent.common.security.ServiceIdentityCrypto.encodePublicKey(pair.getPublic())));
        String search="/listings/buyer/search?communityName="+java.net.URLEncoder.encode("预约合成小区",java.nio.charset.StandardCharsets.UTF_8)+"&limit=15";
        var urls=List.of("/customers/55/inquiries","/customers/temporary-buyers/"+d.temporaryRef(),"/listings/11/viewing-appointment-source/v1?inquiryId=39",
                "/listings/11/temporary-viewing-appointment-source/v1",search,"/listings/11/viewing-appointments/"+d.originalId(true),"/listings/11/temporary-viewing-appointments/"+d.originalId(false));
        var ops=List.of("listing.read","customer.read","customer.inquiry.read.own","customer.temporary-buyer.read.own","listing.viewing.appointment.read.own","listing.viewing.appointment.write.own",
                "customer.viewing.appointment.source.own","customer.temporary-buyer.appointment.source.own");
        for(var path:urls){
            boolean buyer=path.startsWith("/customers");String audience=buyer?"customer-service":"listing-master-service";
            var uri=java.net.URI.create(path);long n=java.time.Instant.now().getEpochSecond();String token=UUID.randomUUID().toString();
            String nonce=Base64.getUrlEncoder().withoutPadding().encodeToString(new java.security.SecureRandom().generateSeed(32));
            var binding=new RequestBinding("gateway",audience,"GET",uri.getPath(),uri.getPath(),AuthzWireCodec.parseQuery(uri.getRawQuery()),UUID.randomUUID().toString(),null,null,AuthzCanonicalHash.bodyHash(new byte[0]),"c".repeat(64),nonce,n,n+30);
            var permissions=AuthzOperationPolicy.contextOperations(ops);var ids=Map.of("BROKER",41L,"ORG_STORE",900L,"STORE",1900L,"COMPANY",100L);
            var snap=AuthzSignature.sign(new AuthorizationSnapshot("123",1,1,false,permissions,null,ids,AuthzContract.ALGORITHM,kid,null),pair.getPrivate());var ph=AuthzCanonicalHash.snapshotHash(snap);
            var context=AuthzSignature.sign(new AuthorizationContext("123",1,1,ph,permissions,audience,binding.requestId(),null,null,binding.policyDigest(),AuthzCanonicalHash.resolveRequestHash(token,binding),nonce,n,n+30,n+60,ids,AuthzContract.ALGORITHM,kid,null),pair.getPrivate());
            var fres=AuthzSignature.sign(new AuthzFreshness("123",1,1,AuthorizationStatus.ACTIVE,ph,n,n+30,nonce,AuthzContract.ALGORITHM,kid,null),pair.getPrivate());
            var mvc=buyer?web.customer():web.listing();var raw=org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(uri);
            var req=raw.header("Authorization","Bearer "+token).header(AuthzTransportHeaders.REQUEST_BINDING_HEADER,AuthzWireCodec.encodeBinding(binding))
                .header(AuthzTransportHeaders.RESPONSE_HEADER,AuthzWireCodec.encodeResponse(new AuthzResponse(snap,context,fres)));
            var result=mvc.perform(req).andReturn().getResponse();if(result.getStatus()!=200)throw new AssertionError("原GET未通过: "+uri.getPath()+" status="+result.getStatus());
            var data=new ObjectMapper().readTree(result.getContentAsByteArray()).path("data");
            if(data.isMissingNode()||path.equals(search)&&data.path("items").size()!=1||path.endsWith("/inquiries")&&data.size()!=1
                ||path.contains("appointments/")&&!"SCHEDULED".equals(data.path("status").asText()))throw new AssertionError("原GET未返回选定业务: "+uri.getPath());
            if(mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(uri)).andReturn().getResponse().getStatus()!=401)throw new AssertionError("原入口未拒绝匿名读取");
        }
    }
    private static MockMvc setup(String prefix,String audience,Map<String,String> keys,Object... controllers){
        var json=new ObjectMapper().findAndRegisterModules().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        return MockMvcBuilders.standaloneSetup(controllers).setMessageConverters(new org.springframework.http.converter.json.MappingJackson2HttpMessageConverter(json))
            .setControllerAdvice(new AuthzRestExceptionHandler()).addFilters(new AuthzIngressFilter(prefix,audience,AuthzContract.MAX_BODY_BYTES,keys)).build();
    }
}
