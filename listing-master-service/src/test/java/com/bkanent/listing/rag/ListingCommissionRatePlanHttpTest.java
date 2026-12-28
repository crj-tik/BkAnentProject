package com.bkanent.listing.rag;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.ListingRegistrationDayStoreReceipt.Store;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.listing.config.ListingAuthorizationProperties;
import com.bkanent.listing.controller.ListingCommissionRateController;
import com.bkanent.listing.service.*;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.http.HttpMethod;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.nio.file.Path;
import java.nio.file.Files;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 实际签名HTTP、真实H2提报/审批/房锁；外部Auth范围由本测试带签票实现，独立原生联验另验。 */
class ListingCommissionRatePlanHttpTest extends ListingRegistrationHttpFixture {
    private static final List<String> OWN=List.of(ListingCommissionRateService.READ,ListingCommissionRateService.REQUEST);
    private static final List<String> MANAGER=List.of(ListingCommissionRateService.STORE_READ,ListingCommissionRateService.REVIEW);
    private Store ownerStore=new Store(9,88,8,1);
    private final Store managerStore=new Store(10,88,8,1);
    private final Store supervisorStore=new Store(20,90,10,1);
    private boolean ownerManager;
    private long relationVersion=1;
    private final String relationId=UUID.randomUUID().toString();
    private static final List<String> SUPERVISOR=List.of(ListingCommissionRateService.SUPERVISOR_READ,ListingCommissionRateService.SUPERVISOR_REVIEW);
    private ListingCommissionRateService service;private MockMvc rates;
    @BeforeEach void rateSetup() throws Exception{
        var root=Files.isDirectory(Path.of("sql/migrations"))?Path.of("."):Path.of("..");
        for(String sql:List.of("20261209_listing_primary_signing","20261210_listing_signing_collaboration",
                "20261210_listing_signing_collaboration_registration","20261215_listing_signing_draft_day_store_origin","20261228_listing_commission_rate_plan"))
            new ResourceDatabasePopulator(new FileSystemResource(root.resolve("sql/migrations/"+sql+".sql"))).execute(jdbc.getDataSource());
        for(String filename:List.of("listing-hr-unsigned-signing.sql","listing-hr-effect-membership.sql"))
            new ResourceDatabasePopulator(new FileSystemResource(root.resolve("scripts/verification/fixtures/"+filename))).execute(jdbc.getDataSource());
        new ResourceDatabasePopulator(new FileSystemResource(root.resolve("sql/migrations/20261215_listing_registration_store_origin.sql"))).execute(jdbc.getDataSource());
        jdbc.execute("CREATE TABLE listing_hr_collaboration_buyer_handler(collaboration_id VARCHAR(36),listing_id BIGINT)");
        var caller=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();var clock=Clock.systemUTC();
        var adapter=new ListingCommissionRateAuthClient((t,o,d,a,p)->{
            assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
            long actor=Long.parseLong(a.context().actorId());var store=(t.handlerActor()==123||t.handlerActor()==124)?ownerStore:new Store(11,89,9,1);
            var mode=t.mode();var freeze=mode==ListingCommissionRateStoreReceipt.Mode.FREEZE_CHECK;
            var supervisor=mode.supervisor()||freeze&&t.freezeApproval().scope()==ListingCommissionRateStoreReceipt.ApprovalScope.SUPERVISOR;
            if(mode.own()&&actor!=t.handlerActor()||!freeze&&!mode.own()&&!supervisor&&(actor!=777||store.organization()!=managerStore.organization())
                ||mode==ListingCommissionRateStoreReceipt.Mode.REVIEW_STORE&&ownerManager||supervisor&&(!ownerManager||!freeze&&actor!=778)
                ||freeze&&ownerManager!=supervisor||freeze&&supervisor&&(!relationId.equals(t.freezeApproval().relationId())||relationVersion!=t.freezeApproval().relationVersion()))
                throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            var relation=supervisor?new ListingCommissionRateStoreReceipt.SupervisorBinding(relationId,relationVersion,t.handlerActor(),778,101,
                store.organization(),supervisorStore.membership(),supervisorStore.organization(),supervisorStore.mappingVersion(),"STORE"):null;
            Store operator=actor==123||actor==124?ownerStore:actor==778?supervisorStore:managerStore;
            return ListingCommissionRateStoreReceipt.issue(t,a,o,p,actor,101L,store,operator,relation,freeze||supervisor||!ownerManager&&!mode.own(),
                clock.instant(),p.expiresAtEpochSecond(),KEY_ID,authority.getPrivate());
        },"rate-test-caller",caller.getPrivate(),Map.of(KEY_ID,authority.getPublic()),clock);
        var beans=new StaticListableBeanFactory(Map.of("authority",adapter));
        service=new ListingCommissionRateService(jdbc,tx.getTransactionManager(),beans.getBeanProvider(ListingCommissionRateAuthority.class));
        ReflectionTestUtils.setField(service,"enabled",true);
        var props=new ListingAuthorizationProperties();props.setEnabled(true);props.setAuthorityPublicKeys(Map.of(KEY_ID,ServiceIdentityCrypto.encodePublicKey(authority.getPublic())));
        rates=MockMvcBuilders.standaloneSetup(new ListingCommissionRateController(service)).setControllerAdvice(new AuthzRestExceptionHandler())
                .addFilters(new ListingAuthorizationIngressFilter(props)).build();
    }
    private String draft(long listing){
        insert(listing);String id=UUID.randomUUID().toString();
        jdbc.update("""
            INSERT INTO listing_signing_draft(draft_id,listing_id,listing_version,buyer_profile_id,seller_profile_id,actor_user_id,broker_id,request_id,created_ms)
             VALUES(?,?,5,9,901,123,41,?,1)
            """,id,listing,"draft-"+listing);return id;
    }
    private static String base(long listing,String id){return "/listings/"+listing+"/signing/fee-rates/DRAFT/"+id;}
    private static String review(String id){return "/listings/commission-rate-reviews/"+id;}
    private Map<String,Long> ids(long actor){
        Store store=actor==123||actor==124?ownerStore:actor==778?supervisorStore:managerStore;
        return Map.of("BROKER",actor==123?41L:actor==124?42L:actor==778?98L:99L,"COMPANY",101L,"STORE",store.business(),"ORG_STORE",store.organization());
    }
    private JsonNode read(String base) throws Exception{return accepted(rates.perform(signedAs(new byte[0],OWN,ids(123),base+"/v1",false,"123",HttpMethod.GET)).andReturn());}
    private byte[] request(String key,long v,int bps)throws Exception{return json.writeValueAsBytes(Map.of("requestId",key,"expectedVersion",v,"rateBps",bps,"reason","测试费率"));}
    private byte[] decision(String key,JsonNode proposal,boolean approved)throws Exception{
        return json.writeValueAsBytes(Map.of("requestId",key,"expectedVersion",proposal.path("resultingVersion").asLong(),"proposalHash",proposal.path("proposalHash").asText(),"approved",approved,"reason","测试审批"));
    }
    private JsonNode own(String path,byte[] body)throws Exception{return accepted(rates.perform(signedAs(body,OWN,ids(123),path,false,"123",HttpMethod.POST)).andReturn());}
    private JsonNode manage(String path,byte[] body)throws Exception{return accepted(rates.perform(signedAs(body,MANAGER,ids(777),path,false,"777",HttpMethod.POST)).andReturn());}
    private ListingCommissionRateService.Selection freeze(long listing,String id,String hash,String signing)throws Exception{
        byte[] body=json.writeValueAsBytes(Map.of("requestId","test-freeze","signedConfirmed",true));
        String path="/listings/"+listing+"/signing/drafts/"+id+"/submit";
        var request=signedAs(body,List.of(ListingSigningRegistrationService.WRITE),ids(123),path,false,"123",HttpMethod.POST).buildRequest(new org.springframework.mock.web.MockServletContext());
        var response=AuthzWireCodec.decodeResponse(request.getHeader(AuthzTransportHeaders.RESPONSE_HEADER));
        var binding=AuthzWireCodec.decodeBinding(request.getHeader(AuthzTransportHeaders.REQUEST_BINDING_HEADER));
        try(var scope=AuthzRequestScope.verifyAndOpen(response,binding,TOKEN,"listing-master-service","POST",path,null,body,Map.of(KEY_ID,authority.getPublic()),Instant.now())){
        var prepared=service.prepareFreeze(listing,"DRAFT",id,5,101,123,41,123,41,hash);
        return tx.execute(s->{
            jdbc.queryForList("SELECT id FROM listing_info WHERE id=? FOR UPDATE",Long.class,listing);
            var result=service.freezeSelection(listing,"DRAFT",id,5,101,123,41,ownerStore,123,41,ownerStore,hash,signing,prepared);
            service.requireFreezeCurrent(prepared);return result;
        });
        }
    }
    @Test void exactSideApprovalRestoreDefaultFreezeAndReplay()throws Exception{
        String id=draft(11),base=base(11,id),buyer=base+"/BUYER/request/v1",seller=base+"/SELLER/request/v1";
        assertTrue(read(base).path("ready").asBoolean());assertTrue(read(base).path("planHash").isNull());
        var request=request("buy1",0,200);var first=own(buyer,request);assertEquals(first,own(buyer,request));
        var sell=own(seller,request("sell1",0,120));
        assertFalse(read(base).path("ready").asBoolean());
        assertThrows(AuthzException.class,()->freeze(11,id,read(base).path("planHash").asText(),UUID.randomUUID().toString()));
        String firstReview=review(first.path("proposalId").asText())+"/review/v1";
        var decision=decision("approve1",first,true);var approved=manage(firstReview,decision);assertEquals(approved,manage(firstReview,decision));
        manage(review(sell.path("proposalId").asText())+"/review/v1",decision("approve2",sell,true));
        assertTrue(read(base).path("ready").asBoolean());
        var restore=own(buyer,request("restore",2,150));assertFalse(read(base).path("ready").asBoolean());
        manage(review(restore.path("proposalId").asText())+"/review/v1",decision("approve3",restore,true));
        String hash=read(base).path("planHash").asText(),signing=UUID.randomUUID().toString();
        var selected=freeze(11,id,hash,signing);assertEquals(150,selected.buyerRateBps());assertEquals(120,selected.sellerRateBps());assertEquals(hash,selected.planHash());
        service.requireReplay(signing,hash);assertThrows(AuthzException.class,()->service.requireReplay(signing,null));
        assertEquals(first,own(buyer,request));assertEquals(approved,manage(firstReview,decision));
        rates.perform(signedAs(request("late",4,170),OWN,ids(123),buyer,false,"123",HttpMethod.POST)).andExpect(status().isConflict());
        assertEquals(3,jdbc.queryForObject("SELECT COUNT(*) FROM listing_commission_rate_proposal",Integer.class));
    }
    @Test void staleStoreAndDefaultWithoutFeeRightsAndOtherPrimarySlot()throws Exception{
        String id=draft(12),base=base(12,id);var first=own(base+"/BUYER/request/v1",request("buy",0,200));
        manage(review(first.path("proposalId").asText())+"/review/v1",decision("verify",first,true));
        String old=read(base).path("planHash").asText();ownerStore=new Store(12,89,9,1);
        assertEquals("STALE",read(base).path("sides").get(0).path("status").asText());
        assertThrows(AuthzException.class,()->freeze(12,id,old,UUID.randomUUID().toString()));
        String no=draft(13),signing=UUID.randomUUID().toString();
        assertEquals(150,freeze(13,no,null,signing).buyerRateBps());service.requireReplay(signing,null);
        assertThrows(AuthzException.class,()->service.requireReplay(signing,old));
    }
    @Test void managerSideOnlyActualSupervisorAndRelationDrift()throws Exception{
        ownerManager=true;String id=draft(14),base=base(14,id);var first=own(base+"/BUYER/request/v1",request("manager-side",0,250));
        String detail=review(first.path("proposalId").asText());var command=decision("first-supervisor",first,true);
        var ordinary=accepted(rates.perform(signedAs(new byte[0],MANAGER,ids(777),detail+"/v1",false,"777",HttpMethod.GET)).andReturn());
        assertFalse(ordinary.path("canReview").asBoolean());
        rates.perform(signedAs(command,MANAGER,ids(777),detail+"/review/v1",false,"777",HttpMethod.POST)).andExpect(status().isForbidden());
        rates.perform(signedAs(command,SUPERVISOR,ids(123),detail+"/supervisor-review/v1",false,"123",HttpMethod.POST)).andExpect(status().isForbidden());
        var actual=accepted(rates.perform(signedAs(command,SUPERVISOR,ids(778),detail+"/supervisor-review/v1",false,"778",HttpMethod.POST)).andReturn());
        assertEquals("APPROVED",actual.path("status").asText());
        var approved=accepted(rates.perform(signedAs(new byte[0],SUPERVISOR,ids(778),detail+"/supervisor/v1",false,"778",HttpMethod.GET)).andReturn());
        assertEquals("SUPERVISOR",approved.path("reviewScope").asText());assertEquals(relationId,approved.path("supervisorRelationId").asText());
        assertEquals(1,approved.path("supervisorRelationVersion").asLong());
        String hash=read(base).path("planHash").asText();
        relationVersion=2;assertThrows(AuthzException.class,()->freeze(14,id,hash,UUID.randomUUID().toString()));
        var fresh=own(base+"/BUYER/request/v1",request("manager-side-new-relation",2,250));
        String detail2=review(fresh.path("proposalId").asText());
        accepted(rates.perform(signedAs(decision("second-supervisor",fresh,true),SUPERVISOR,ids(778),detail2+"/supervisor-review/v1",false,"778",HttpMethod.POST)).andReturn());
        assertEquals(250,freeze(14,id,read(base).path("planHash").asText(),UUID.randomUUID().toString()).buyerRateBps());
    }

    @Test void actualCentralHandoffRequiresProofAndInvalidatesOriginalSidePlan()throws Exception{
        String id=draft(15),base=base(15,id);
        jdbc.update("""
            INSERT INTO listing_registration_store_origin(listing_id,listing_version,company_id,actor_user_id,broker_id,store_org_id,store_business_id,
             command_id,command_hash,ingress_body_hash,receipt_digest,verified_at_epoch)
            VALUES(15,0,101,123,41,88,8,'fixture-origin',?,?,?,?)
            """,new byte[32],"a".repeat(64),"b".repeat(64),Instant.now().getEpochSecond());
        jdbc.update("""
            INSERT INTO listing_signing_draft_day_store_origin(draft_id,listing_id,listing_version,business_date,company_id,actor_user_id,broker_id,
            attributed_membership_id,attributed_store_org_id,attributed_store_business_id,attributed_mapping_version,current_membership_id,
            current_store_org_id,current_store_business_id,current_mapping_version,command_id,operation_digest,ingress_body_hash,receipt_digest,verified_at_epoch)
            VALUES(?,15,5,?,101,123,41,9,88,8,1,9,88,8,1,'draft-15',?,?,?,?)
            """,id,java.time.LocalDate.now(),"c".repeat(64),"d".repeat(64),"e".repeat(64),Instant.now().getEpochSecond());
        var first=own(base+"/BUYER/request/v1",request("old-side",0,200));
        manage(review(first.path("proposalId").asText())+"/review/v1",decision("old-approval",first,true));
        var completed=ListingCommissionRateHandoffFixture.attach(jdbc,service,15,id);
        rates.perform(signedAs(new byte[0],OWN,ids(124),base+"/v1",false,"124",HttpMethod.GET)).andExpect(status().isConflict());
        completed.set(true);
        rates.perform(signedAs(new byte[0],OWN,ids(123),base+"/v1",false,"123",HttpMethod.GET)).andExpect(status().isForbidden());
        var current=accepted(rates.perform(signedAs(new byte[0],OWN,ids(124),base+"/v1",false,"124",HttpMethod.GET)).andReturn());
        assertEquals("STALE",current.path("sides").get(0).path("status").asText());assertFalse(current.path("ready").asBoolean());
        var newProposal=accepted(rates.perform(signedAs(request("new-side",2,180),OWN,ids(124),base+"/BUYER/request/v1",false,"124",HttpMethod.POST)).andReturn());
        assertEquals(3,newProposal.path("resultingVersion").asLong());
        manage(review(newProposal.path("proposalId").asText())+"/review/v1",decision("new-approval",newProposal,true));
        assertEquals(124L,jdbc.queryForObject("SELECT handler_actor FROM listing_commission_rate_proposal WHERE proposal_id=?",Long.class,newProposal.path("proposalId").asText()));
        assertEquals(123L,jdbc.queryForObject("SELECT handler_actor FROM listing_commission_rate_proposal WHERE proposal_id=?",Long.class,first.path("proposalId").asText()));
    }

    @Test void orphanOrChangedApprovalReceiptNeverFreezes()throws Exception{
        String id=draft(16),base=base(16,id);
        var request=own(base+"/BUYER/request/v1",request("immutable-ask",0,210));
        manage(review(request.path("proposalId").asText())+"/review/v1",decision("immutable-approved",request,true));
        String hash=read(base).path("planHash").asText();assertTrue(read(base).path("ready").asBoolean());
        String receiptHash=jdbc.queryForObject("SELECT command_hash FROM listing_commission_rate_action WHERE request_id='immutable-approved'",String.class);
        assertEquals(1,jdbc.update("UPDATE listing_commission_rate_action SET command_hash=? WHERE request_id='immutable-approved'","f".repeat(64)));
        assertFalse(read(base).path("ready").asBoolean());
        assertThrows(AuthzException.class,()->freeze(16,id,hash,UUID.randomUUID().toString()));
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM listing_commission_rate_frozen",Integer.class));
        // 仅合成测试恢复原确切回执，用来证明正常原批准链未受影响。
        assertEquals(1,jdbc.update("UPDATE listing_commission_rate_action SET command_hash=? WHERE request_id='immutable-approved'",receiptHash));
        assertEquals(210,freeze(16,id,hash,UUID.randomUUID().toString()).buyerRateBps());
    }

}
