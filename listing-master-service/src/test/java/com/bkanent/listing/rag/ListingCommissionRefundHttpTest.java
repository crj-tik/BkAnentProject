package com.bkanent.listing.rag;
import com.bkanent.common.authz.*;
import com.bkanent.common.authz.ListingRegistrationDayStoreReceipt.Store;
import com.bkanent.common.sales.SalesBusinessEvent;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.listing.config.ListingAuthorizationProperties;
import com.bkanent.listing.controller.*;
import com.bkanent.listing.service.*;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.http.HttpMethod;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.nio.file.Path;
import java.nio.file.Files;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Instant;
import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 实际HTTP签名与真实佣金/作废/退款账、房锁；Auth范围与经营出站边界独立受控。 */
class ListingCommissionRefundHttpTest extends ListingRegistrationHttpFixture {
    private static final List<String> OWN=List.of(ListingCommissionRefundService.READ,ListingCommissionRefundService.REQUEST,ListingCommissionRefundService.REGISTER);
    private static final List<String> MANAGER=List.of(ListingCommissionRefundService.STORE_READ,ListingCommissionRefundService.REVIEW);
    private static final List<String> OLD=List.of(ListingCommissionService.READ,ListingCommissionService.CONFIRM);
    private final ListingCommissionTerms terms=mock(ListingCommissionTerms.class);
    private final ListingSalesEventOutbox eventOutbox=mock(ListingSalesEventOutbox.class);
    private ListingCommissionService ledger;private ListingCommissionRefundService refunds;
    private MockMvc mvc;
    private final java.util.concurrent.atomic.AtomicInteger lookups=new java.util.concurrent.atomic.AtomicInteger();
    private boolean wrongVerification;
    private int verificationFault;
    private MockMvc noVerificationMvc;
    private static final long OCCURRED=Instant.parse("2026-10-31T16:10:00Z").toEpochMilli();
    private static final Store BUYER=new Store(12,88,8,1),SELLER=new Store(13,89,9,1),MANAGER_STORE=new Store(14,88,8,1);
    @BeforeEach void refundSetup()throws Exception{
        var root=Files.isDirectory(Path.of("sql/migrations"))?Path.of("."):Path.of("..");
        for(String sql:List.of("20261228_listing_commission_ledger","20261229_listing_commission_refunds",
             "20261210_listing_signing_collaboration","20261210_listing_signing_collaboration_registration","20261215_listing_signing_single_submission_day_store_origin"))
            new ResourceDatabasePopulator(new FileSystemResource(root.resolve("sql/migrations/"+sql+".sql"))).execute(jdbc.getDataSource());
        jdbc.execute("ALTER TABLE listing_signing_registration ADD COLUMN IF NOT EXISTS registered_company_id BIGINT");
        jdbc.execute("CREATE TABLE listing_hr_commission_handler(commission_id VARCHAR(36), next_actor BIGINT, next_broker BIGINT, effect_id VARCHAR(64))");
        jdbc.execute("CREATE TABLE listing_hr_commission_origin_handler(commission_id VARCHAR(36),next_actor BIGINT,next_broker BIGINT)");
        var handlers=new ListingCommissionAuthority(){
            public Handler currentHandler(Target t){return new Handler(t.originalActor(),t.originalBroker());}
            public Handler currentRefundHandler(Target t,boolean write){return currentHandler(t);}
        };
        var caller=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();var clock=Clock.systemUTC();
        var adapter=new ListingCommissionRefundAuthClient((t,o,d,a,p)->{
            assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
            long actor=Long.parseLong(a.context().actorId());var store=t.handlerActor()==123?BUYER:SELLER;
            if(t.mode().own()&&actor!=t.handlerActor()||!t.mode().own()&&(actor!=777||store.organization()!=MANAGER_STORE.organization()))
                throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            return ListingCommissionRefundScopeReceipt.issue(t,a,o,p,actor,101L,store,t.mode().own()?store:MANAGER_STORE,
                !t.mode().own(),clock.instant(),p.expiresAtEpochSecond(),KEY_ID,authority.getPrivate());
        },"refund-test-caller",caller.getPrivate(),Map.of(KEY_ID,authority.getPublic()),clock);
        var simulation=new ListingCommissionRefundVerification.IsolatedSimulation(clock);
        ListingCommissionRefundVerification verification=new ListingCommissionRefundVerification(){
            public SourceKind sourceKind(){return simulation.sourceKind();}
            public Receipt query(Query q){
                assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
                lookups.incrementAndGet();var r=simulation.query(q);
                if(verificationFault==1)return null;
                if(verificationFault==2)throw new IllegalStateException("synthetic source unavailable");
                if(verificationFault==3)return new Receipt(q,r.verificationId(),r.sourceKind(),r.source(),r.status(),"f".repeat(64),r.sourceReceiptHash(),r.verifiedAtMs(),r.validUntilMs());
                return wrongVerification?new Receipt(q,r.verificationId(),r.sourceKind(),r.source(),"NOT_VERIFIED",r.requestHash(),r.sourceReceiptHash(),r.verifiedAtMs(),r.validUntilMs()):r;
            }
        };
        var beans=new StaticListableBeanFactory(Map.of("handler",handlers,"refundAuth",adapter,"verification",verification));
        ledger=new ListingCommissionService(jdbc,tx.getTransactionManager(),terms,beans.getBeanProvider(ListingCommissionAuthority.class),beans.getBeanProvider(ListingCommissionManagerAuthority.class));
        refunds=new ListingCommissionRefundService(jdbc,tx.getTransactionManager(),ledger,beans.getBeanProvider(ListingCommissionRefundAuthority.class),eventOutbox,beans.getBeanProvider(ListingCommissionRefundVerification.class));
        doAnswer(c->{assertTrue(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());return null;})
            .when(eventOutbox).append(any(),anyString(),anyString(),anyLong());
        var props=new ListingAuthorizationProperties();props.setEnabled(true);props.setAuthorityPublicKeys(Map.of(KEY_ID,ServiceIdentityCrypto.encodePublicKey(authority.getPublic())));
        var noVerification=new ListingCommissionRefundService(jdbc,tx.getTransactionManager(),ledger,beans.getBeanProvider(ListingCommissionRefundAuthority.class),
            eventOutbox,new StaticListableBeanFactory().getBeanProvider(ListingCommissionRefundVerification.class));
        noVerificationMvc=MockMvcBuilders.standaloneSetup(new ListingCommissionRefundController(noVerification))
            .setControllerAdvice(new AuthzRestExceptionHandler()).addFilters(new ListingAuthorizationIngressFilter(props)).build();
        var versions=new ListingSigningCurrentVersionService(jdbc,tx.getTransactionManager(),
            new com.bkanent.listing.config.ListingSigningReviewScopeProperties(),new com.bkanent.listing.config.ListingSigningReturnScopeProperties());
        var queue=new ListingTransferReviewQueueService(jdbc,new com.bkanent.listing.config.ListingTransferReviewScopeProperties());
        var effect=new ListingTransferVoidEffect(jdbc,actualListings,history,outbox);
        mvc=MockMvcBuilders.standaloneSetup(new ListingCommissionController(ledger),new ListingCommissionRefundController(refunds),
            new ListingCompletedTransferVoidController(jdbc,tx.getTransactionManager(),versions,json,effect,queue))
            .setControllerAdvice(new AuthzRestExceptionHandler()).addFilters(new ListingAuthorizationIngressFilter(props)).build();
    }
    private static String uid(){return UUID.randomUUID().toString();}
    private record Original(long listing,String signing,String completion,String commission,String hash,long version){}
    private Original original(long listing,boolean confirm,boolean voided)throws Exception{
        insert(listing);
        String draft=uid(),signing=uid(),hold=uid(),approval=uid(),submission=uid(),completion=uid();byte[] digest=new byte[32];
        jdbc.update("""
            INSERT INTO listing_signing_draft(draft_id,listing_id,listing_version,buyer_profile_id,seller_profile_id,actor_user_id,broker_id,request_id,created_ms)
            VALUES(?,?,5,9,901,124,42,?,1)
            """,draft,listing,"draft-"+listing);
        jdbc.update("""
            INSERT INTO listing_signing_registration(signing_id,draft_id,initial_hold_id,actor_user_id,request_id,request_hash,signed_at_ms,
              declared_price_yuan,declared_evidence,buyer_attestation_id,buyer_identity_revision,seller_attestation_id,seller_identity_revision,
              registered_ms,status,registration_revision,registered_company_id)
            VALUES(?,?,?,124,?,?,1,1000.00,'synthetic',?,1,?,1,1,'APPROVED',2,101)
            """,signing,draft,hold,"register-"+listing,digest,draft,draft);
        jdbc.update("UPDATE listing_info SET owner_user_id=124,broker_id=42 WHERE id=?",listing);
        jdbc.update("INSERT INTO listing_signing_primary_hold(listing_id,hold_id,signing_id,held_ms) VALUES(?,?,?,1)",listing,hold,signing);
        jdbc.update("""
            INSERT INTO listing_signing_approval(approval_id,listing_id,signing_id,hold_id,actor_user_id,request_id,
              request_hash,revision_before,revision_after,facts_revision,listing_version,version_digest,reason,approved_ms)
            VALUES(?,?,?,?,775,?,?,1,2,1,5,?,'synthetic',2)
            """,approval,listing,signing,hold,"approve-"+listing,digest,digest);
        jdbc.update("""
            INSERT INTO listing_transfer_submission(submission_id,listing_id,signing_id,approval_id,hold_id,signing_revision,evidence_revision,
              actor_user_id,broker_id,request_id,request_hash,content_digest,reported_transfer_ms,evidence_note,revision_reason,submitted_ms)
            VALUES(?,?,?,?,?,2,1,124,42,?,?,?,?, '合成材料','首版',?)
            """,submission,listing,signing,approval,hold,"material-"+listing,digest,digest,OCCURRED,OCCURRED+100);
        jdbc.update("""
            INSERT INTO listing_transfer_completion(completion_id,listing_id,signing_id,approval_id,hold_id,signing_revision,submission_id,
              evidence_revision,content_digest,actor_user_id,request_id,request_hash,reason,transferred_ms,confirmed_ms)
            VALUES(?,?,?,?,?,2,?,1,?,776,?,?,'合成办结',?,?)
            """,completion,listing,signing,approval,hold,submission,digest,"complete-"+listing,digest,OCCURRED,OCCURRED+200);
        var frozen=new ListingCommissionTerms.Frozen(signing,listing,1,1,101,123,41,88,8,124,42,89,9,"synthetic-policy",1,150,150,new BigDecimal("1000.00"),"a".repeat(64));
        when(terms.forCompletion(listing,signing,approval,hold,2)).thenReturn(Optional.of(frozen));
        tx.executeWithoutResult(st->ledger.recordCompletion(listing,signing,completion));
        String commission=jdbc.queryForObject("SELECT commission_id FROM listing_commission_side WHERE completion_id=? AND fee_side='BUYER'",String.class,completion);
        String hash=jdbc.queryForObject("SELECT data_hash FROM listing_commission_side WHERE commission_id=?",String.class,commission);
        if(confirm)post("/listings/commissions/"+commission+"/confirm/v1",Map.of("requestId","confirm-"+listing,"expectedVersion",1,"commissionDataHash",hash,"confirmDecision",true),OLD,123);
        if(voided){
            String path="/listings/"+listing+"/signing/registrations/"+signing+"/transfer-review/completion/"+completion+"/void";
            var view=accepted(mvc.perform(signedAs(new byte[0],List.of("listing.transfer.void.initiate"),Map.of("COMPANY",101L),path,false,"901",HttpMethod.GET)).andReturn());
            var proposed=accepted(mvc.perform(signedAs(json.writeValueAsBytes(Map.of("requestId","void-"+listing,"completionDigest",view.path("completionDigest").asText(),"reason","合成独立作废")),
                List.of("listing.transfer.void.initiate"),Map.of("COMPANY",101L),path,false,"901",HttpMethod.POST)).andReturn());
            String confirmPath=path+"/"+proposed.path("proposalId").asText()+"/confirm";
            accepted(mvc.perform(signedAs(json.writeValueAsBytes(Map.of("requestId","void-confirm-"+listing,"completionDigest",view.path("completionDigest").asText(),
                "proposalDigest",proposed.path("proposalDigest").asText())),List.of("listing.transfer.void.confirm"),Map.of("COMPANY",101L),confirmPath,false,"902",HttpMethod.POST)).andReturn());
        }
        return new Original(listing,signing,completion,commission,hash,confirm?2:1);
    }
    private Map<String,Long> ids(long actor){var store=actor==123?BUYER:actor==124?SELLER:MANAGER_STORE;
        return Map.of("BROKER",actor==123?41L:actor==124?42L:99L,"COMPANY",101L,"ORG_STORE",store.organization(),"STORE",store.business());}
    private JsonNode post(String path,Map<String,?> body,List<String> ops,long actor)throws Exception{return accepted(mvc.perform(signedAs(json.writeValueAsBytes(body),ops,ids(actor),path,false,Long.toString(actor),HttpMethod.POST)).andReturn());}
    private JsonNode get(String path,List<String> ops,long actor)throws Exception{return accepted(mvc.perform(signedAs(new byte[0],ops,ids(actor),path,false,Long.toString(actor),HttpMethod.GET)).andReturn());}
    private String account(Original o){return "/listings/commissions/"+o.commission+"/refunds";}
    private String request(String id){return "/listings/commission-refunds/"+id;}
    private Map<String,Object> requestBody(Original o,String key,String amount){return Map.of("requestId",key,"expectedCommissionVersion",o.version,
        "commissionDataHash",o.hash,"dealId",o.signing,"feeSide","BUYER","requestedAmountYuan",amount,"reason","合成退款");}
    private Map<String,Object> reviewBody(JsonNode p,String key,String decision){return Map.of("requestId",key,"expectedVersion",p.path("resultingVersion").asLong(),
        "refundRequestHash",p.path("factHash").asText(),"decision",decision,"reason","核对合成退款");}
    @Test void approvedAndRecordedDoNotDeductFinalExactConfirmationOnlyOnce()throws Exception{
        var o=original(11,true,true);String base=account(o);var balance=get(base+"/v1",OWN,123);assertEquals("15.00",balance.path("amountYuan").asText());
        var requestBody=requestBody(o,"ask-1","5.00");var ask=post(base+"/requests/v1",requestBody,OWN,123);assertEquals(ask,post(base+"/requests/v1",requestBody,OWN,123));
        String path=request(ask.path("refundRequestId").asText());assertEquals("0.00",get(base+"/v1",OWN,123).path("confirmedRefundAmountYuan").asText());
        var approvalBody=reviewBody(ask,"approve-1","APPROVE");var approved=post(path+"/decision/v1",approvalBody,MANAGER,777);assertEquals(approved,post(path+"/decision/v1",approvalBody,MANAGER,777));
        assertEquals("5.00",get(base+"/v1",OWN,123).path("reservedAmountYuan").asText());
        var registerBody=Map.<String,Object>of("requestId","actual-1","expectedVersion",2,"refundApprovalId",approved.path("decisionId").asText(),
            "expectedCommissionVersion",2,"amountYuan","5.00","refundedAt",Instant.now().toString(),"evidenceRef","synthetic-ref-1");
        wrongVerification=true;
        mvc.perform(signedAs(json.writeValueAsBytes(registerBody),OWN,ids(123),path+"/actual/v1",false,"123",HttpMethod.POST)).andExpect(status().isConflict());
        assertEquals("0.00",get(base+"/v1",OWN,123).path("confirmedRefundAmountYuan").asText());
        assertEquals("APPROVED",get(path+"/v1",OWN,123).path("status").asText());
        wrongVerification=false;
        var confirmed=post(path+"/actual/v1",registerBody,OWN,123);assertEquals(confirmed,post(path+"/actual/v1",registerBody,OWN,123));
        assertEquals(2,lookups.get());assertEquals(3,confirmed.path("resultingVersion").asInt());
        var detail=get(path+"/v1",OWN,123);assertEquals("VERIFIED",detail.path("verificationStatus").asText());
        assertEquals("ISOLATED_SIMULATION",detail.path("verificationSourceKind").asText());
        var wrong=new java.util.HashMap<String,Object>(registerBody);wrong.put("requestId","late-new-version");
        mvc.perform(signedAs(json.writeValueAsBytes(wrong),OWN,ids(123),path+"/actual/v1",false,"123",HttpMethod.POST)).andExpect(status().isConflict());
        balance=get(base+"/v1",OWN,123);assertEquals("5.00",balance.path("confirmedRefundAmountYuan").asText());assertEquals("10.00",balance.path("netAmountYuan").asText());
        assertEquals("2026-11",balance.path("performanceMonth").asText());
        assertEquals(1,ListingCommissionRefundService.confirmedRefunds(jdbc,o.commission,o.hash,o.version).size());
        verify(eventOutbox,times(1)).append(eq(SalesBusinessEvent.Kind.COMMISSION_REFUNDED),eq(o.signing),eq(confirmed.path("decisionId").asText()),anyLong());
        assertEquals("15.00",jdbc.queryForObject("SELECT amount_yuan FROM listing_commission_side WHERE commission_id=?",BigDecimal.class,o.commission).toPlainString());
    }
    @Test void concurrentApprovalsCannotOverspendAndRejectReleases()throws Exception{
        var o=original(12,true,true);String base=account(o);
        var a=post(base+"/requests/v1",requestBody(o,"ask-a","9.00"),OWN,123);
        var b=post(base+"/requests/v1",requestBody(o,"ask-b","9.00"),OWN,123);
        var barrier=new CyclicBarrier(2);var pool=Executors.newFixedThreadPool(2);
        try{
            Callable<Integer> first=()->{barrier.await();return mvc.perform(signedAs(json.writeValueAsBytes(reviewBody(a,"approve-a","APPROVE")),MANAGER,ids(777),request(a.path("refundRequestId").asText())+"/decision/v1",false,"777",HttpMethod.POST)).andReturn().getResponse().getStatus();};
            Callable<Integer> second=()->{barrier.await();return mvc.perform(signedAs(json.writeValueAsBytes(reviewBody(b,"approve-b","APPROVE")),MANAGER,ids(777),request(b.path("refundRequestId").asText())+"/decision/v1",false,"777",HttpMethod.POST)).andReturn().getResponse().getStatus();};
            var x=pool.submit(first);var y=pool.submit(second);assertEquals(Set.of(200,409),Set.of(x.get(10,TimeUnit.SECONDS),y.get(10,TimeUnit.SECONDS)));
            assertEquals("9.00",get(base+"/v1",OWN,123).path("reservedAmountYuan").asText());
        }finally{pool.shutdownNow();}
        assertEquals("0.00",get(base+"/v1",OWN,123).path("confirmedRefundAmountYuan").asText());verifyNoInteractions(eventOutbox);
    }
    @Test void multiplyConfirmedOnlyActualSideAndWrongSourceDenied()throws Exception{
        var o=original(13,true,true);String base=account(o);
        var request=post(base+"/requests/v1",requestBody(o,"one","5.00"),OWN,123);
        String p=request(request.path("refundRequestId").asText());
        mvc.perform(signedAs(json.writeValueAsBytes(reviewBody(request,"foreign-store","APPROVE")),MANAGER,ids(124),p+"/decision/v1",false,"124",HttpMethod.POST)).andExpect(status().isForbidden());
        var reject=post(p+"/decision/v1",reviewBody(request,"reject-one","REJECT"),MANAGER,777);assertEquals("REJECTED",reject.path("status").asText());
        assertEquals("0.00",get(base+"/v1",OWN,123).path("reservedAmountYuan").asText());
        var events=new HashSet<String>();
        for(int i=1;i<=2;i++){
            var req=post(base+"/requests/v1",requestBody(o,"repeat-"+i,"4.00"),OWN,123);String path=request(req.path("refundRequestId").asText());
            var approved=post(path+"/decision/v1",reviewBody(req,"repeat-approve-"+i,"APPROVE"),MANAGER,777);
            if(i==2){
                var duplicate=Map.of("requestId","repeat-duplicate-evidence","expectedVersion",2,"refundApprovalId",approved.path("decisionId").asText(),
                    "expectedCommissionVersion",2,"amountYuan","4.00","refundedAt",Instant.now().toString(),"evidenceRef","synthetic-repeat-1");
                mvc.perform(signedAs(json.writeValueAsBytes(duplicate),OWN,ids(123),path+"/actual/v1",false,"123",HttpMethod.POST)).andExpect(status().isConflict());
            }
            var registered=post(path+"/actual/v1",Map.of("requestId","repeat-register-"+i,"expectedVersion",2,"refundApprovalId",approved.path("decisionId").asText(),
                "expectedCommissionVersion",2,"amountYuan","4.00","refundedAt",Instant.now().toString(),"evidenceRef","synthetic-repeat-"+i),OWN,123);
            var confirmed=registered;
            assertTrue(events.add(confirmed.path("decisionId").asText()));
        }
        var finalBalance=get(base+"/v1",OWN,123);assertEquals("8.00",finalBalance.path("confirmedRefundAmountYuan").asText());assertEquals("7.00",finalBalance.path("netAmountYuan").asText());
        mvc.perform(signedAs(json.writeValueAsBytes(requestBody(o,"overflow","8.00")),OWN,ids(123),base+"/requests/v1",false,"123",HttpMethod.POST)).andExpect(status().isConflict());
        assertEquals(2,ListingCommissionRefundService.confirmedRefunds(jdbc,o.commission,o.hash,o.version).size());
        var wrong=original(14,false,true);mvc.perform(signedAs(json.writeValueAsBytes(requestBody(wrong,"never-confirmed","1.00")),OWN,ids(123),account(wrong)+"/requests/v1",false,"123",HttpMethod.POST)).andExpect(status().isConflict());
        verify(eventOutbox,times(2)).append(eq(SalesBusinessEvent.Kind.COMMISSION_REFUNDED),eq(o.signing),anyString(),anyLong());
    }

    @Test void onlyFormalVoidAndExactExternalEvidenceNeverDeductOnUnavailable()throws Exception{
        var effective=original(15,true,false);
        mvc.perform(signedAs(json.writeValueAsBytes(requestBody(effective,"still-valid","1.00")),OWN,ids(123),account(effective)+"/requests/v1",false,"123",HttpMethod.POST)).andExpect(status().isConflict());
        var o=original(16,true,true);String base=account(o);
        var req=post(base+"/requests/v1",requestBody(o,"exact-ask","2.00"),OWN,123);String path=request(req.path("refundRequestId").asText());
        var approved=post(path+"/decision/v1",reviewBody(req,"exact-approve","APPROVE"),MANAGER,777);
        var body=Map.of("requestId","exact-actual","expectedVersion",2,"refundApprovalId",approved.path("decisionId").asText(),"expectedCommissionVersion",2,
            "amountYuan","2.00","refundedAt",Instant.now().toString(),"evidenceRef","synthetic-exact-ref");
        byte[] bytes=json.writeValueAsBytes(body);
        noVerificationMvc.perform(signedAs(bytes,OWN,ids(123),path+"/actual/v1",false,"123",HttpMethod.POST)).andExpect(status().isServiceUnavailable());
        mvc.perform(signedAs(bytes,OWN,ids(124),path+"/actual/v1",false,"124",HttpMethod.POST)).andExpect(status().isForbidden());
        assertEquals(0,lookups.get());
        for(int mode=1;mode<=3;mode++){
            verificationFault=mode;
            var response=mvc.perform(signedAs(bytes,OWN,ids(123),path+"/actual/v1",false,"123",HttpMethod.POST));
            if(mode==2)response.andExpect(status().isServiceUnavailable());else response.andExpect(status().isConflict());
            assertEquals("APPROVED",get(path+"/v1",OWN,123).path("status").asText());
            assertEquals("0.00",get(base+"/v1",OWN,123).path("confirmedRefundAmountYuan").asText());
        }
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM listing_commission_refund_actual",Integer.class));verifyNoInteractions(eventOutbox);
        verificationFault=0;var done=post(path+"/actual/v1",body,OWN,123);assertEquals("CONFIRMED",done.path("status").asText());
        assertEquals(done,post(path+"/actual/v1",body,OWN,123));assertEquals(4,lookups.get());
    }

}
