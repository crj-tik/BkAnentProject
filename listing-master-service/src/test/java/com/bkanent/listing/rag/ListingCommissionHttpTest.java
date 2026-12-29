package com.bkanent.listing.rag;

import com.bkanent.common.authz.AuthzRestExceptionHandler;
import com.bkanent.common.authz.RequestBinding;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.listing.config.ListingAuthorizationProperties;
import com.bkanent.listing.rag.ListingAuthorizationIngressFilter;
import com.bkanent.listing.controller.ListingCommissionController;
import com.bkanent.listing.service.*;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 合成交易原始完结、独立权限、侧别及原月事实均走真实签名 HTTP。 */
class ListingCommissionHttpTest extends ListingRegistrationHttpFixture {
    private static final String BASE="/listings/commissions";
    private static final List<String> OWN_OPS=List.of(ListingCommissionService.READ,ListingCommissionService.CONFIRM,ListingCommissionService.ISSUE);
    private final ListingCommissionTerms terms=mock(ListingCommissionTerms.class);
    private final AtomicReference<ListingCommissionAuthority.Handler> successor=new AtomicReference<>();
    private MockMvc commissions;
    private ListingCommissionService ledger;
    private MockMvc voids;
    private final AtomicReference<Pause> feeWritePause=new AtomicReference<>();
    private final AtomicReference<Pause> voidPublishPause=new AtomicReference<>();
    private final AtomicReference<java.util.concurrent.CountDownLatch> feeReadStarted=new AtomicReference<>();
    private final AtomicReference<java.util.concurrent.CountDownLatch> voidLockStarted=new AtomicReference<>();
    private record Pause(long listing,java.util.concurrent.CountDownLatch entered,java.util.concurrent.CountDownLatch proceed) {
        Pause(long listing){this(listing,new java.util.concurrent.CountDownLatch(1),new java.util.concurrent.CountDownLatch(1));}
        void stop(){
            entered.countDown();
            try{assertTrue(proceed.await(10,java.util.concurrent.TimeUnit.SECONDS),"隔离并发门禁超时");}
            catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new AssertionError(interrupted);}
        }
        void await() throws Exception {assertTrue(entered.await(10,java.util.concurrent.TimeUnit.SECONDS),"未进入事务门禁");}
        void release(){proceed.countDown();}
    }
    private static final long OCCURRED=Instant.parse("2026-10-31T16:10:00Z").toEpochMilli();

    @BeforeEach void setupCommission(){
        var root=java.nio.file.Files.isDirectory(java.nio.file.Path.of("sql/migrations"))?java.nio.file.Path.of("."):java.nio.file.Path.of("..");
        new ResourceDatabasePopulator(new FileSystemResource(root.resolve("sql/migrations/20261228_listing_commission_ledger.sql")),
                new FileSystemResource(root.resolve("sql/migrations/20261229_listing_commission_refunds.sql"))).execute(jdbc.getDataSource());
        for(String name:List.of("20261210_listing_signing_collaboration","20261210_listing_signing_collaboration_registration","20261215_listing_signing_single_submission_day_store_origin"))
            new ResourceDatabasePopulator(new FileSystemResource(root.resolve("sql/migrations/"+name+".sql"))).execute(jdbc.getDataSource());
        jdbc.execute("ALTER TABLE listing_signing_registration ADD COLUMN IF NOT EXISTS registered_company_id BIGINT");
        jdbc.execute("CREATE TABLE listing_hr_commission_handler(commission_id VARCHAR(36), next_actor BIGINT, next_broker BIGINT, effect_id VARCHAR(64))");
        jdbc.execute("CREATE TABLE listing_hr_commission_origin_handler(commission_id VARCHAR(36),next_actor BIGINT,next_broker BIGINT)");
        // 独立合成中央回执替身只决定本侧经办，真实端点仍独立核当前签名权限与版本。
        ListingCommissionAuthority handlers=new ListingCommissionAuthority() {
            public Handler currentHandler(Target target){
                return successor.get()!=null&&"BUYER".equals(target.feeSide())?successor.get():new Handler(target.originalActor(),target.originalBroker());
            }
            public Handler currentHandler(Target target,boolean write) {
                if(write) {
                    var pause=feeWritePause.get();
                    if(pause!=null&&pause.listing()==target.listingId()&&feeWritePause.compareAndSet(pause,null))pause.stop();
                }else{
                    var signal=feeReadStarted.getAndSet(null);
                    if(signal!=null)signal.countDown();
                }
                return currentHandler(target);
            }
            public void afterGeneration(Target target) {
                assertTrue(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
                var handler=currentHandler(target);
                if(handler.actor()!=target.originalActor())jdbc.update("INSERT INTO listing_hr_commission_origin_handler(commission_id,next_actor,next_broker) VALUES(?,?,?)",
                        target.commissionId(),handler.actor(),handler.broker());
            }
        };
        ListingCommissionManagerAuthority managers=new ListingCommissionManagerAuthority() {
            record Proof(ListingCommissionAuthority.Target target,ListingCommissionAuthority.Handler handler) implements Prepared {}
            public Prepared prepare(ListingCommissionAuthority.Target target,ListingCommissionAuthority.Handler handler) {
                assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
                return com.bkanent.common.authz.AuthzRequestScope.actorId()==777&&handler.actor()==123?new Proof(target,handler):null;
            }
            public void requireCurrent(Prepared prepared,ListingCommissionAuthority.Target target,ListingCommissionAuthority.Handler handler) {
                assertEquals(new Proof(target,handler),prepared);
            }
        }; // 经理当前门店真实跨服务核验由另一独立测试补齐。
        var beans=new StaticListableBeanFactory(Map.of("handlers",handlers,"managers",managers));
        ledger=new ListingCommissionService(jdbc,tx.getTransactionManager(),terms,beans.getBeanProvider(ListingCommissionAuthority.class),
                beans.getBeanProvider(ListingCommissionManagerAuthority.class));
        var props=new ListingAuthorizationProperties();props.setEnabled(true);
        props.setAuthorityPublicKeys(Map.of(KEY_ID,ServiceIdentityCrypto.encodePublicKey(authority.getPublic())));
        commissions=MockMvcBuilders.standaloneSetup(new ListingCommissionController(ledger))
                .setControllerAdvice(new AuthzRestExceptionHandler()).addFilters(new ListingAuthorizationIngressFilter(props)).build();
        // 原正式作废控制器和原状态效果均为真实实现；仅包装真实 outbox 以便在锁内可控暂停。
        var observedOutbox=mock(ListingRagOutbox.class);
        doAnswer(call->{
            outbox.lock(call.getArgument(0));
            var signal=voidLockStarted.getAndSet(null);if(signal!=null)signal.countDown();
            return null;
        }).when(observedOutbox).lock(anyLong());
        when(observedOutbox.publishLocked(anyLong(),any())).thenAnswer(call->{
            var result=outbox.publishLocked(call.getArgument(0),call.getArgument(1));
            var pause=voidPublishPause.get();
            if(pause!=null&&pause.listing()==call.<Long>getArgument(0)&&voidPublishPause.compareAndSet(pause,null))pause.stop();
            return result;
        });
        var versions=new ListingSigningCurrentVersionService(jdbc,tx.getTransactionManager(),
                new com.bkanent.listing.config.ListingSigningReviewScopeProperties(),new com.bkanent.listing.config.ListingSigningReturnScopeProperties());
        var queue=new ListingTransferReviewQueueService(jdbc,new com.bkanent.listing.config.ListingTransferReviewScopeProperties());
        var effect=new ListingTransferVoidEffect(jdbc,actualListings,history,observedOutbox);
        voids=MockMvcBuilders.standaloneSetup(new ListingCompletedTransferVoidController(jdbc,tx.getTransactionManager(),versions,json,effect,queue))
                .setControllerAdvice(new AuthzRestExceptionHandler()).addFilters(new ListingAuthorizationIngressFilter(props)).build();
    }

    private record Fact(long listing,String signing,String approval,String hold,String completion){}
    private Fact facts(long listing,boolean complete,boolean known,long buyer,long buyerBroker,long seller,long sellerBroker){
        insert(listing);
        String draft=uuid(),signing=uuid(),hold=uuid(),approval=uuid(),submission=uuid(),completion=uuid();byte[] digest=new byte[32];
        jdbc.update("""
            INSERT INTO listing_signing_draft(draft_id,listing_id,listing_version,buyer_profile_id,seller_profile_id,actor_user_id,broker_id,request_id,created_ms)
            VALUES(?,?,5,9,901,?,?,?,1)
            """,draft,listing,seller,sellerBroker,"draft-"+listing);
        jdbc.update("""
            INSERT INTO listing_signing_registration(signing_id,draft_id,initial_hold_id,actor_user_id,request_id,request_hash,signed_at_ms,
              declared_price_yuan,declared_evidence,buyer_attestation_id,buyer_identity_revision,seller_attestation_id,seller_identity_revision,
              registered_ms,status,registration_revision,registered_company_id)
            VALUES(?,?,?,?,?,?,1,101.00,'synthetic',?,1,?,1,1,'APPROVED',2,101)
            """,signing,draft,hold,seller,"register-"+listing,digest,draft,draft);
        jdbc.update("INSERT INTO listing_signing_primary_hold(listing_id,hold_id,signing_id,held_ms) VALUES(?,?,?,1)",listing,hold,signing);
        jdbc.update("""
                INSERT INTO listing_signing_approval(approval_id,listing_id,signing_id,hold_id,actor_user_id,request_id,
                  request_hash,revision_before,revision_after,facts_revision,listing_version,version_digest,reason,approved_ms)
                VALUES(?,?,?,?,775,?,?,1,2,1,5,?,'synthetic',2)
                """,approval,listing,signing,hold,"approve-"+listing,digest,digest);
        if(complete){
            jdbc.update("""
                INSERT INTO listing_transfer_submission(submission_id,listing_id,signing_id,approval_id,hold_id,signing_revision,evidence_revision,
                  actor_user_id,broker_id,request_id,request_hash,content_digest,reported_transfer_ms,evidence_note,revision_reason,submitted_ms)
                VALUES(?,?,?,?,?,2,1,?,?,?,?,?,?, '合成材料','首版',?)
                """,submission,listing,signing,approval,hold,seller,sellerBroker,"material-"+listing,digest,digest,OCCURRED,OCCURRED+100);
            jdbc.update("""
                INSERT INTO listing_transfer_completion(completion_id,listing_id,signing_id,approval_id,hold_id,signing_revision,submission_id,
                  evidence_revision,content_digest,actor_user_id,request_id,request_hash,reason,transferred_ms,confirmed_ms)
                VALUES(?,?,?,?,?,2,?,1,?,776,?,?,'合成办结',?,?)
                """,completion,listing,signing,approval,hold,submission,digest,"complete-"+listing,digest,OCCURRED,OCCURRED+200);
        }
        var frozen=new ListingCommissionTerms.Frozen(signing,listing,1,1,101,buyer,buyerBroker,88,8,seller,sellerBroker,89,9,
                "synthetic-policy",1,150,150,new BigDecimal("101.00"),"a".repeat(64));
        when(terms.forCompletion(listing,signing,approval,hold,2)).thenReturn(known?Optional.of(frozen):Optional.empty());
        return new Fact(listing,signing,approval,hold,completion);
    }
    private void generate(Fact f){tx.executeWithoutResult(st->ledger.recordCompletion(f.listing(),f.signing(),f.completion()));}
    private static String uuid(){return UUID.randomUUID().toString();}
    private Map<String,Long> ids(long broker,long company){return Map.of("BROKER",broker,"COMPANY",company,"ORG_STORE",88L,"STORE",8L);}
    private JsonNode list(long actor,long broker,String month)throws Exception {
        var params=month==null?List.<RequestBinding.QueryParameter>of():List.of(new RequestBinding.QueryParameter("month",month));
        return accepted(commissions.perform(signedFor("listing-master-service",new byte[0],OWN_OPS,ids(broker,101),BASE+"/mine/v1",false,
                Long.toString(actor),HttpMethod.GET,params)).andExpect(status().isOk()).andReturn()).path("items");
    }
    private JsonNode detail(JsonNode side,long actor,long broker)throws Exception {
        return accepted(commissions.perform(signedAs(new byte[0],OWN_OPS,ids(broker,101),BASE+"/"+side.path("commissionId").asText()+"/v1",
                false,Long.toString(actor),HttpMethod.GET)).andExpect(status().isOk()).andReturn());
    }
    private JsonNode month(long actor,long broker,String month)throws Exception {
        return accepted(commissions.perform(signedAs(new byte[0],OWN_OPS,ids(broker,101),BASE+"/mine/months/"+month+"/v1",
                false,Long.toString(actor),HttpMethod.GET)).andExpect(status().isOk()).andReturn());
    }
    private byte[] action(JsonNode item,String key,boolean confirm)throws Exception {
        var body=json.createObjectNode().put("requestId",key).put("expectedVersion",item.path("version").asLong())
                .put("commissionDataHash",item.path("commissionDataHash").asText());
        if(confirm)body.put("confirmDecision",true);else body.put("reason","核对合成金额");
        return json.writeValueAsBytes(body);
    }
    private String path(JsonNode item,String action){return BASE+"/"+item.path("commissionId").asText()+"/"+action+"/v1";}
    private JsonNode exactSide(Fact f,long actor,long broker,String side)throws Exception{
        return java.util.stream.StreamSupport.stream(list(actor,broker,"2026-11").spliterator(),false)
                .filter(i->f.completion().equals(i.path("completionRef").asText())&&side.equals(i.path("feeSide").asText())).findFirst().orElseThrow();
    }
    private static final List<String> VOID_INIT=List.of("listing.transfer.void.initiate"),VOID_CONFIRM=List.of("listing.transfer.void.confirm");
    private record VoidCommand(String path,byte[] body) {}
    private VoidCommand proposeVoid(Fact f)throws Exception{
        String vp="/listings/"+f.listing()+"/signing/registrations/"+f.signing()+"/transfer-review/completion/"+f.completion()+"/void";
        var authority=Map.of("COMPANY",101L);
        var ready=accepted(voids.perform(signedAs(new byte[0],VOID_INIT,authority,vp,false,"777",HttpMethod.GET)).andExpect(status().isOk()).andReturn());
        assertTrue(ready.path("canInitiate").asBoolean());
        var proposal=accepted(voids.perform(signedAs(json.writeValueAsBytes(Map.of("requestId","commission-void-"+f.listing(),
                "completionDigest",ready.path("completionDigest").asText(),"reason","合成正式独立作废")),VOID_INIT,authority,vp,false,"777",HttpMethod.POST))
                .andExpect(status().isOk()).andReturn());
        assertEquals("PENDING_REVIEW",proposal.path("status").asText());
        assertEquals(0,value("SELECT COUNT(*) FROM listing_transfer_void_effect WHERE completion_id='"+f.completion()+"'"));
        return new VoidCommand(vp+"/"+proposal.path("proposalId").asText()+"/confirm",json.writeValueAsBytes(Map.of(
                "requestId","commission-void-confirm-"+f.listing(),"completionDigest",ready.path("completionDigest").asText(),
                "proposalDigest",proposal.path("proposalDigest").asText())));
    }
    private JsonNode formalVoid(VoidCommand command)throws Exception{
        return accepted(voids.perform(signedAs(command.body(),VOID_CONFIRM,Map.of("COMPANY",101L),command.path(),false,"778",HttpMethod.POST))
                .andExpect(status().isOk()).andReturn());
    }
    private Fact voidFact(long id,long buyer,long buyerBroker,long seller,long sellerBroker){
        var f=facts(id,true,true,buyer,buyerBroker,seller,sellerBroker);
        jdbc.update("UPDATE listing_info SET owner_user_id=?,broker_id=? WHERE id=?",seller,sellerBroker,id);
        generate(f);return f;
    }
    private void stopped(JsonNode before,JsonNode after){
        assertEquals("VOIDED_UNCONFIRMED",after.path("status").asText());
        assertTrue(after.path("completionVoided").asBoolean());
        assertFalse(after.path("canConfirm").asBoolean());assertFalse(after.path("canIssue").asBoolean());
        assertFalse(after.path("canReviewIssue").asBoolean());
        assertEquals(before.path("version"),after.path("version"));
        assertEquals(before.path("commissionDataHash"),after.path("commissionDataHash"));
        assertEquals(before.path("amountYuan"),after.path("amountYuan"));
    }
    @Test void formalVoidStopsOnlyUnconfirmedSideAndKeepsExactHistoricalReceipts() throws Exception {
        var f=voidFact(61,124,42,123,41);
        var buyer=exactSide(f,124,42,"BUYER");var seller=exactSide(f,123,41,"SELLER");
        byte[] confirm=action(buyer,"before-void-confirm",true);
        var original=accepted(commissions.perform(signedAs(confirm,OWN_OPS,ids(42,101),path(buyer,"confirm"),false,"124",HttpMethod.POST)).andExpect(status().isOk()).andReturn());
        byte[] issue=action(seller,"before-void-issue",false);
        var recorded=accepted(commissions.perform(signedAs(issue,OWN_OPS,ids(41,101),path(seller,"issue"),false,"123",HttpMethod.POST)).andExpect(status().isOk()).andReturn());
        var firstIssue=detail(seller,123,41);
        assertEquals("PENDING_ISSUE_REVIEW",firstIssue.path("status").asText());
        var managerRights=List.of(ListingCommissionService.REVIEW);
        byte[] review=action(firstIssue,"before-void-manager-review",false);
        var originalReview=accepted(commissions.perform(signedAs(review,managerRights,ids(99,101),path(seller,"review-issue"),false,"777",HttpMethod.POST))
                .andExpect(status().isOk()).andReturn());
        var returned=detail(seller,123,41);
        assertEquals("PENDING_BROKER_CONFIRMATION",returned.path("status").asText());
        commissions.perform(signedAs(action(returned,"before-void-second-issue",false),OWN_OPS,ids(41,101),path(seller,"issue"),false,"123",HttpMethod.POST))
                .andExpect(status().isOk());
        var openIssue=detail(seller,123,41);
        var proposal=proposeVoid(f);
        var afterProposal=detail(seller,123,41);
        assertEquals(openIssue.path("status"),afterProposal.path("status"));
        assertFalse(afterProposal.path("completionVoided").asBoolean());
        assertEquals(1,month(123,41,"2026-11").path("issueSideCount").asLong());
        String queuePath=BASE+"/issues/store/v1";
        var awaiting=accepted(commissions.perform(signedAs(new byte[0],managerRights,ids(99,101),queuePath,false,"777",HttpMethod.GET))
                .andExpect(status().isOk()).andReturn());
        assertEquals(1,awaiting.path("items").size());
        assertEquals("VOID_CONFIRMED",formalVoid(proposal).path("status").asText());
        assertEquals(1,value("SELECT COUNT(*) FROM listing_transfer_void_effect"));
        var frozen=detail(seller,123,41);stopped(openIssue,frozen);
        var kept=detail(buyer,124,42);
        assertEquals("CONFIRMED",kept.path("status").asText());
        assertTrue(kept.path("completionVoided").asBoolean());assertEquals(buyer.path("amountYuan"),kept.path("amountYuan"));
        assertEquals("1.52",month(124,42,"2026-11").path("confirmedAmountYuan").asText());
        assertEquals(1,month(124,42,"2026-11").path("confirmedSideCount").asLong());
        assertEquals("0.00",month(124,42,"2026-12").path("confirmedAmountYuan").asText());
        var former=month(123,41,"2026-11");
        assertEquals(1,former.path("voidedUnconfirmedSideCount").asLong());
        assertEquals(0,former.path("issueSideCount").asLong());assertEquals(0,former.path("pendingSideCount").asLong());
        assertEquals(recorded,accepted(commissions.perform(signedAs(issue,OWN_OPS,ids(41,101),path(seller,"issue"),false,"123",HttpMethod.POST))
                .andExpect(status().isOk()).andReturn()));
        assertEquals(original,accepted(commissions.perform(signedAs(confirm,OWN_OPS,ids(42,101),path(buyer,"confirm"),false,"124",HttpMethod.POST))
                .andExpect(status().isOk()).andReturn()));
        assertEquals(originalReview,accepted(commissions.perform(signedAs(review,managerRights,ids(99,101),path(seller,"review-issue"),false,"777",HttpMethod.POST))
                .andExpect(status().isOk()).andReturn()));
        commissions.perform(signedAs(action(frozen,"new-issue-voided",false),OWN_OPS,ids(41,101),path(seller,"issue"),false,"123",HttpMethod.POST))
                .andExpect(status().isConflict());
        commissions.perform(signedAs(action(frozen,"new-confirm-voided",true),OWN_OPS,ids(41,101),path(seller,"confirm"),false,"123",HttpMethod.POST))
                .andExpect(status().isConflict());
        commissions.perform(signedAs(action(frozen,"new-review-voided",false),managerRights,ids(99,101),path(seller,"review-issue"),false,"777",HttpMethod.POST))
                .andExpect(status().isConflict());
        var afterQueue=accepted(commissions.perform(signedAs(new byte[0],managerRights,ids(99,101),queuePath,false,"777",HttpMethod.GET))
                .andExpect(status().isOk()).andReturn());
        assertTrue(afterQueue.path("items").isEmpty());
        // 经理仍可在有权原单查已停止历史，不可把原异议处理为新的确认。
        var managerDetail=accepted(commissions.perform(signedAs(new byte[0],managerRights,ids(99,101),BASE+"/"+seller.path("commissionId").asText()+"/v1",false,"777",HttpMethod.GET))
                .andExpect(status().isOk()).andReturn());
        stopped(openIssue,managerDetail);
        assertEquals(3,managerDetail.path("actions").size());
        assertEquals(4,value("SELECT COUNT(*) FROM listing_commission_action"));
    }
    @Test void voidedPendingSideRemainsReadableToResponsibleSuccessorAndOtherTradeIsNotPaused() throws Exception {
        var a=voidFact(62,123,41,124,42);
        var b=voidFact(63,123,41,124,42);
        var pending=exactSide(a,123,41,"BUYER");var other=exactSide(b,123,41,"BUYER");
        // 普通下架状态而无正式作废，不得误停止佣金。
        jdbc.update("UPDATE listing_info SET status='OFFLINE' WHERE id=?",b.listing());
        assertFalse(detail(other,123,41).path("completionVoided").asBoolean());
        assertTrue(detail(other,123,41).path("canConfirm").asBoolean());
        var proposal=proposeVoid(a);formalVoid(proposal);
        successor.set(new ListingCommissionAuthority.Handler(125,43));
        jdbc.update("INSERT INTO listing_hr_commission_handler(commission_id,next_actor,next_broker,effect_id) VALUES(?,?,?,?)",
                pending.path("commissionId").asText(),125,43,"b".repeat(64));
        var stopped=exactSide(a,125,43,"BUYER");
        stopped(pending,stopped);
        commissions.perform(signedAs(action(stopped,"successor-stopped-confirm",true),OWN_OPS,ids(43,101),path(stopped,"confirm"),false,"125",HttpMethod.POST))
                .andExpect(status().isConflict());
        // 原经纪人的原月仍准确保留停止侧，实际作废不把另一个交易标为完成作废。
        assertEquals(1,month(123,41,"2026-11").path("voidedUnconfirmedSideCount").asLong());
        successor.set(null);
        assertTrue(detail(other,123,41).path("canConfirm").asBoolean());
        commissions.perform(signedAs(action(other,"other-transaction-still-confirm",true),OWN_OPS,ids(41,101),path(other,"confirm"),false,"123",HttpMethod.POST))
                .andExpect(status().isOk());
        assertEquals("1.52",month(123,41,"2026-11").path("confirmedAmountYuan").asText());
    }
    @Test void confirmationAndActualVoidSerializeOnSameListingInBothOrders() throws Exception {
        var win=voidFact(64,123,41,124,42);var lose=voidFact(65,123,41,124,42);
        var feeFirst=exactSide(win,123,41,"BUYER");var voidFirst=exactSide(lose,123,41,"BUYER");
        var firstVoid=proposeVoid(win);var secondVoid=proposeVoid(lose);
        var pool=java.util.concurrent.Executors.newFixedThreadPool(2);
        var feeGate=new Pause(win.listing());var voidGate=new Pause(lose.listing());
        try{
            feeWritePause.set(feeGate);
            var fee=pool.submit(()->commissions.perform(signedAs(action(feeFirst,"fee-wins",true),OWN_OPS,ids(41,101),path(feeFirst,"confirm"),false,"123",HttpMethod.POST)).andReturn().getResponse().getStatus());
            feeGate.await();
            var voidStarted=new java.util.concurrent.CountDownLatch(1);voidLockStarted.set(voidStarted);
            var v=pool.submit(()->formalVoid(firstVoid));
            assertTrue(voidStarted.await(10,java.util.concurrent.TimeUnit.SECONDS));
            assertThrows(java.util.concurrent.TimeoutException.class,()->v.get(200,java.util.concurrent.TimeUnit.MILLISECONDS));
            feeGate.release();
            assertEquals(200,fee.get(10,java.util.concurrent.TimeUnit.SECONDS));
            assertEquals("VOID_CONFIRMED",v.get(10,java.util.concurrent.TimeUnit.SECONDS).path("status").asText());
            var kept=detail(feeFirst,123,41);
            assertEquals("CONFIRMED",kept.path("status").asText());assertTrue(kept.path("completionVoided").asBoolean());

            voidPublishPause.set(voidGate);
            var vFirst=pool.submit(()->formalVoid(secondVoid));
            voidGate.await();
            var feeStarted=new java.util.concurrent.CountDownLatch(1);feeReadStarted.set(feeStarted);
            var feeSecond=pool.submit(()->commissions.perform(signedAs(action(voidFirst,"void-wins",true),OWN_OPS,ids(41,101),path(voidFirst,"confirm"),false,"123",HttpMethod.POST)).andReturn().getResponse().getStatus());
            assertTrue(feeStarted.await(10,java.util.concurrent.TimeUnit.SECONDS));
            assertThrows(java.util.concurrent.TimeoutException.class,()->feeSecond.get(200,java.util.concurrent.TimeUnit.MILLISECONDS));
            voidGate.release();
            assertEquals("VOID_CONFIRMED",vFirst.get(10,java.util.concurrent.TimeUnit.SECONDS).path("status").asText());
            assertEquals(409,feeSecond.get(10,java.util.concurrent.TimeUnit.SECONDS));
            stopped(voidFirst,detail(voidFirst,123,41));
            assertEquals(1,value("SELECT COUNT(*) FROM listing_commission_action"));
            var report=month(123,41,"2026-11");
            assertEquals("1.52",report.path("confirmedAmountYuan").asText());
            assertEquals(1,report.path("voidedUnconfirmedSideCount").asLong());
        }finally{feeGate.release();voidGate.release();pool.shutdownNow();}
    }

    @Test void actualSideAmountAndOriginalMonthAreImmutableAcrossIndependentConfirmation() throws Exception {
        var incomplete=facts(10,false,true,123,41,124,42);
        assertThrows(com.bkanent.common.authz.AuthzException.class,()->generate(incomplete));
        assertEquals(0,value("SELECT COUNT(*) FROM listing_commission_side"));
        var done=facts(11,true,true,123,41,124,42);
        generate(done);generate(done);
        assertEquals(2,value("SELECT COUNT(*) FROM listing_commission_side"));
        var buyer=list(123,41,null).get(0);var seller=list(124,42,null).get(0);
        assertEquals("BUYER",buyer.path("feeSide").asText());assertEquals("SELLER",seller.path("feeSide").asText());
        assertEquals("1.52",buyer.path("amountYuan").asText());assertEquals("2026-11",buyer.path("performanceMonth").asText());
        assertEquals("0.00",month(123,41,"2026-11").path("confirmedAmountYuan").asText());
        var confirmation=action(buyer,"buy-confirm",true);
        commissions.perform(signedAs(confirmation,OWN_OPS,ids(42,101),path(buyer,"confirm"),false,"124",HttpMethod.POST)).andExpect(status().isForbidden());
        commissions.perform(signedAs(confirmation,List.of(),ids(41,101),path(buyer,"confirm"),true,"123",HttpMethod.POST)).andExpect(status().isForbidden());
        commissions.perform(signedAs(confirmation,OWN_OPS,ids(41,102),path(buyer,"confirm"),false,"123",HttpMethod.POST)).andExpect(status().isForbidden());
        var confirmed=accepted(commissions.perform(signedAs(confirmation,OWN_OPS,ids(41,101),path(buyer,"confirm"),false,"123",HttpMethod.POST)).andExpect(status().isOk()).andReturn());
        assertEquals(confirmed,accepted(commissions.perform(signedAs(confirmation,OWN_OPS,ids(41,101),path(buyer,"confirm"),false,"123",HttpMethod.POST)).andExpect(status().isOk()).andReturn()));
        commissions.perform(signedAs(action(buyer,"new-key-same-old",true),OWN_OPS,ids(41,101),path(buyer,"confirm"),false,"123",HttpMethod.POST)).andExpect(status().isConflict());
        assertEquals("1.52",month(123,41,"2026-11").path("confirmedAmountYuan").asText());
        assertEquals("0.00",month(123,41,"2026-12").path("confirmedAmountYuan").asText());
        assertEquals("PENDING_BROKER_CONFIRMATION",detail(seller,124,42).path("status").asText());
        assertEquals(buyer.path("commissionDataHash"),detail(buyer,123,41).path("commissionDataHash"));
        assertEquals(1,value("SELECT COUNT(*) FROM listing_commission_action"));
    }
    @Test void concurrentReplayAndOpaqueCursorDoNotExposeAnotherSideOrCountTwice() throws Exception {
        var first=facts(21,true,true,123,41,124,42);generate(first);
        var second=facts(22,true,true,123,41,124,42);generate(second);
        var query=List.of(new RequestBinding.QueryParameter("limit","1"));
        var page=accepted(commissions.perform(signedFor("listing-master-service",new byte[0],OWN_OPS,ids(41,101),BASE+"/mine/v1",
                false,"123",HttpMethod.GET,query)).andExpect(status().isOk()).andReturn());
        var item=page.path("items").get(0);String cursor=page.path("nextBefore").asText();
        assertFalse(cursor.contains(item.path("completionRef").asText()));
        var nextQuery=List.of(new RequestBinding.QueryParameter("limit","1"),new RequestBinding.QueryParameter("before",cursor));
        var next=accepted(commissions.perform(signedFor("listing-master-service",new byte[0],OWN_OPS,ids(41,101),BASE+"/mine/v1",
                false,"123",HttpMethod.GET,nextQuery)).andExpect(status().isOk()).andReturn());
        assertNotEquals(item.path("commissionId"),next.path("items").get(0).path("commissionId"));
        commissions.perform(signedFor("listing-master-service",new byte[0],OWN_OPS,ids(42,101),BASE+"/mine/v1",
                false,"124",HttpMethod.GET,nextQuery)).andExpect(status().isBadRequest());
        var workers=java.util.concurrent.Executors.newFixedThreadPool(2);
        var fence=new java.util.concurrent.CountDownLatch(1);byte[] command=action(item,"concurrent-one-key",true);
        try{
            java.util.concurrent.Callable<JsonNode> request=()->{fence.await();return accepted(commissions.perform(
                    signedAs(command,OWN_OPS,ids(41,101),path(item,"confirm"),false,"123",HttpMethod.POST)).andExpect(status().isOk()).andReturn());};
            var a=workers.submit(request);var b=workers.submit(request);fence.countDown();
            assertEquals(a.get(10,java.util.concurrent.TimeUnit.SECONDS),b.get(10,java.util.concurrent.TimeUnit.SECONDS));
        }finally{workers.shutdownNow();}
        assertEquals(1,value("SELECT COUNT(*) FROM listing_commission_action"));
        assertEquals("1.52",month(123,41,"2026-11").path("confirmedAmountYuan").asText());
    }
    @Test void historicalSignedSingleEvidenceShowsTwoUnknownSidesButNoFee() throws Exception {
        var old=facts(31,true,false,123,41,123,41);
        var d=jdbc.queryForMap("SELECT r.draft_id,r.request_id FROM listing_signing_registration r WHERE r.signing_id=?",old.signing());
        String h="0".repeat(64);
        jdbc.update("""
            INSERT INTO listing_signing_single_submission_day_store_origin(signing_id,draft_id,hold_id,listing_id,listing_version,
              draft_digest,declaration_digest,party_proof_digest,business_date,company_id,actor_user_id,broker_id,
              attributed_membership_id,attributed_store_org_id,attributed_store_business_id,attributed_mapping_version,
              current_membership_id,current_store_org_id,current_store_business_id,current_mapping_version,command_id,operation_digest,
              ingress_body_hash,receipt_digest,verified_at_epoch)
              VALUES(?,?,?,?,5,?,?,?,'2026-10-31',101,123,41,1,88,8,1,2,88,8,1,?,?,?,?,1)
            """,old.signing(),d.get("DRAFT_ID"),old.hold(),old.listing(),h,h,h,d.get("REQUEST_ID"),h,h,h);
        var both=list(123,41,"2026-11");
        assertEquals(2,both.size());assertEquals(Set.of("BUYER","SELLER"),Set.of(both.get(0).path("feeSide").asText(),both.get(1).path("feeSide").asText()));
        for(var row:both){assertEquals("SOURCE_UNKNOWN",row.path("status").asText());assertFalse(row.hasNonNull("commissionId"));assertFalse(row.hasNonNull("amountYuan"));}
        assertEquals(2,month(123,41,"2026-11").path("unknownSideCount").asLong());
        jdbc.update("UPDATE listing_signing_single_submission_day_store_origin SET declaration_digest=? WHERE signing_id=?","e".repeat(64),old.signing());
        var unverified=list(123,41,"2026-11");assertEquals(1,unverified.size());assertFalse(unverified.get(0).hasNonNull("feeSide"));
        assertEquals(0,value("SELECT COUNT(*) FROM listing_commission_side"));
        assertTrue(list(124,42,"2026-11").isEmpty());
    }
    @Test void inheritedCurrentHandlerFindsNewCommissionWithoutChangingOriginalIncome() throws Exception {
        successor.set(new ListingCommissionAuthority.Handler(125,43));
        var completed=facts(51,true,true,123,41,124,42);generate(completed);
        var inherited=list(125,43,"2026-11");assertEquals(1,inherited.size());
        var buy=inherited.get(0);assertEquals("BUYER",buy.path("feeSide").asText());assertEquals("123",buy.path("attributedBrokerUserId").asText());
        assertEquals("125",buy.path("currentHandlerUserId").asText());assertTrue(buy.path("canConfirm").asBoolean());
        assertFalse(list(123,41,"2026-11").get(0).path("canConfirm").asBoolean());
        commissions.perform(signedAs(action(buy,"inherited-old-person",true),OWN_OPS,ids(41,101),path(buy,"confirm"),false,"123",HttpMethod.POST))
                .andExpect(status().isForbidden());
        commissions.perform(signedAs(action(buy,"inherited-current-person",true),OWN_OPS,ids(43,101),path(buy,"confirm"),false,"125",HttpMethod.POST))
                .andExpect(status().isOk());
        assertEquals("1.52",month(123,41,"2026-11").path("confirmedAmountYuan").asText());
        assertEquals("0.00",month(125,43,"2026-11").path("confirmedAmountYuan").asText());
    }

    @Test void managerEmptyPageKeepsOpaqueNextCursorWithoutForeignData() throws Exception {
        var a=facts(41,true,true,124,42,124,42);generate(a);
        for(var item:list(124,42,"2026-11"))
            commissions.perform(signedAs(action(item,"issue-"+item.path("feeSide").asText(),false),OWN_OPS,ids(42,101),path(item,"issue"),false,"124",HttpMethod.POST)).andExpect(status().isOk());
        var ops=List.of(ListingCommissionService.REVIEW);var query=List.of(new RequestBinding.QueryParameter("limit","1"));
        String route=BASE+"/issues/store/v1";
        var page=accepted(commissions.perform(signedFor("listing-master-service",new byte[0],ops,ids(99,101),route,false,"777",HttpMethod.GET,query))
                .andExpect(status().isOk()).andReturn());
        assertTrue(page.path("items").isEmpty());String cursor=page.path("nextBefore").asText();assertFalse(cursor.isBlank());
        var params=List.of(new RequestBinding.QueryParameter("limit","1"),new RequestBinding.QueryParameter("before",cursor));
        var next=accepted(commissions.perform(signedFor("listing-master-service",new byte[0],ops,ids(99,101),route,false,"777",HttpMethod.GET,params))
                .andExpect(status().isOk()).andReturn());
        assertTrue(next.path("items").isEmpty());assertFalse(next.hasNonNull("nextBefore"));
    }

    @Test void samePersonTwoSidesUnknownHistoryAndIssueReviewCannotOverwriteFrozenFacts() throws Exception {
        var done=facts(12,true,true,123,41,123,41);generate(done);
        var old=facts(13,true,false,123,41,123,41);
        var unknown=facts(14,true,false,123,41,123,41);generate(unknown);generate(unknown);
        var all=list(123,41,"2026-11");assertEquals(4,all.size());
        assertEquals(2,java.util.stream.StreamSupport.stream(all.spliterator(),false).filter(i->"SOURCE_UNKNOWN".equals(i.path("status").asText())&&i.path("commissionId").isNull()&&i.path("amountYuan").isNull()).count());
        var buyer=java.util.stream.StreamSupport.stream(all.spliterator(),false).filter(i->"BUYER".equals(i.path("feeSide").asText())).findFirst().orElseThrow();
        var issued=accepted(commissions.perform(signedAs(action(buyer,"issue",false),OWN_OPS,ids(41,101),path(buyer,"issue"),false,"123",HttpMethod.POST)).andExpect(status().isOk()).andReturn());
        assertEquals("PENDING_ISSUE_REVIEW",issued.path("status").asText());
        var issue=detail(buyer,123,41);
        commissions.perform(signedAs(action(issue,"no-before-review",true),OWN_OPS,ids(41,101),path(buyer,"confirm"),false,"123",HttpMethod.POST)).andExpect(status().isConflict());
        var review=accepted(commissions.perform(signedAs(action(issue,"review-issue",false),List.of(ListingCommissionService.REVIEW),ids(99,101),
                path(buyer,"review-issue"),false,"777",HttpMethod.POST)).andExpect(status().isOk()).andReturn());
        assertEquals("PENDING_BROKER_CONFIRMATION",review.path("status").asText());
        var current=detail(buyer,123,41);
        assertEquals(2,current.path("actions").size());assertEquals(buyer.path("commissionDataHash"),current.path("commissionDataHash"));
        assertEquals(buyer.path("amountYuan"),current.path("amountYuan"));
        successor.set(new ListingCommissionAuthority.Handler(125,43));
        jdbc.update("INSERT INTO listing_hr_commission_handler(commission_id,next_actor,next_broker,effect_id) VALUES(?,?,?,?)",buyer.path("commissionId").asText(),125,43,"b".repeat(64));
        commissions.perform(signedAs(action(current,"old-handler",true),OWN_OPS,ids(41,101),path(buyer,"confirm"),false,"123",HttpMethod.POST)).andExpect(status().isForbidden());
        var handed=list(125,43,"2026-11");assertEquals(1,handed.size());
        assertEquals("123",handed.get(0).path("attributedBrokerUserId").asText());
        commissions.perform(signedAs(action(handed.get(0),"current-handler",true),OWN_OPS,ids(43,101),path(buyer,"confirm"),false,"125",HttpMethod.POST)).andExpect(status().isOk());
        assertEquals("1.52",month(123,41,"2026-11").path("confirmedAmountYuan").asText());
        assertEquals("0.00",month(125,43,"2026-11").path("confirmedAmountYuan").asText());
        assertEquals(2,month(123,41,"2026-11").path("unknownSideCount").asLong());
        assertEquals(1,month(123,41,"2026-11").path("pendingSideCount").asLong());
    }
}
