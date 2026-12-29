package com.bkanent.listing.rag;

import com.bkanent.auth.authorization.SalesRateAuthFixture;
import com.bkanent.common.authz.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.bkanent.common.sales.SalesBusinessEvent;
import com.bkanent.listing.service.*;
import com.bkanent.listing.controller.ListingCommissionRefundController;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.util.ReflectionTestUtils;
import java.time.Clock;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import static com.bkanent.auth.authorization.SalesRateAuthFixture.*;
import static com.bkanent.listing.rag.SalesRateComposedAcceptance.*;
import static org.junit.jupiter.api.Assertions.*;

/** 复用真实签约/过户/作废夹具；不连接支付或财务接口、不造真实出款。 */
public final class SalesRefundComposedAcceptance {
    record Completed(String signingId,String completionId,JsonNode sellerSide,JsonNode buyerSide) {}

    static Completed originalCompleted(Flow f)throws Exception {
        String kind="COLLABORATION",ref=f.collab();
        var request=f.declaration(kind,null,id("refund-original-sign"),"200000.00");
        // 真实业务发生于11月，12月才处理已确认佣金与退款；实际登记时间不倒填。
        request.put("signedAt","2026-11-01T09:00:00Z");
        var signing=f.post(f.dualHttp,SELLER,f.registerPath(kind,ref),request);
        f.frozen(signing,150,150,"200000.00");
        var completion=f.completeAt(signing,150,150,"200000.00","2026-11-02T09:00:00Z");
        JsonNode seller=f.get(f.feeHttp,SELLER,"/listings/commissions/mine/v1").path("items").get(0);
        JsonNode buyer=f.get(f.feeHttp,BUYER,"/listings/commissions/mine/v1").path("items").get(0);
        assertEquals("SELLER",seller.path("feeSide").asText());
        assertEquals("BUYER",buyer.path("feeSide").asText());
        for(var e:Map.of(SELLER,seller,BUYER,buyer).entrySet()){
            var side=e.getValue();
            assertEquals("3000.00",side.path("amountYuan").asText());
            assertEquals("2026-11",side.path("performanceMonth").asText());
            String path="/listings/commissions/"+side.path("commissionId").asText()+"/confirm/v1";
            var body=Map.of("requestId",id("refund-original-confirm"),"expectedVersion",side.path("version").asLong(),
                    "commissionDataHash",side.path("commissionDataHash").asText(),"confirmDecision",true);
            var confirmed=f.post(f.feeHttp,e.getKey(),path,body);
            assertEquals("CONFIRMED",confirmed.path("status").asText());
            assertEquals(confirmed,f.post(f.feeHttp,e.getKey(),path,body));
        }
        seller=f.get(f.feeHttp,SELLER,"/listings/commissions/"+seller.path("commissionId").asText()+"/v1");
        buyer=f.get(f.feeHttp,BUYER,"/listings/commissions/"+buyer.path("commissionId").asText()+"/v1");
        assertEquals(2,f.countEvent("COMMISSION_CONFIRMED"));
        return new Completed(signing.path("signingId").asText(),completion.path("completionId").asText(),seller,buyer);
    }

    static String startVoid(Flow f,Completed c)throws Exception {
        String path="/listings/11/signing/registrations/"+c.signingId()+"/transfer-review/completion/"+c.completionId()+"/void";
        var ready=f.get(f.signHttp,VOID_INIT,path);
        var request=Map.of("requestId",id("refund-void-prepare"),"completionDigest",ready.path("completionDigest").asText(),"reason","合成退款组合原成交独立作废");
        var proposed=f.post(f.signHttp,VOID_INIT,path,request);
        assertEquals(0,f.count("listing_transfer_void_confirmation"));
        assertEquals("CONFIRMED",f.get(f.feeHttp,SELLER,"/listings/commissions/"+c.sellerSide().path("commissionId").asText()+"/v1").path("status").asText());
        String proposalPath=path+"/"+proposed.path("proposalId").asText()+"/confirm";
        var body=Map.of("requestId",id("refund-void-confirm"),"completionDigest",ready.path("completionDigest").asText(),"proposalDigest",proposed.path("proposalDigest").asText());
        f.deny(f.signHttp,VOID_INIT,"POST",proposalPath,body,403);
        var done=f.post(f.signHttp,SIGN_RETURN,proposalPath,body);
        assertEquals(done,f.post(f.signHttp,SIGN_RETURN,proposalPath,body));
        assertEquals(1,f.count("listing_transfer_void_confirmation"));
        assertEquals(1,f.countEvent("TRANSFER_VOIDED"));
        var side=f.get(f.feeHttp,SELLER,"/listings/commissions/"+c.sellerSide().path("commissionId").asText()+"/v1");
        assertEquals("CONFIRMED",side.path("status").asText());
        assertTrue(side.path("completionVoided").asBoolean());
        assertEquals(c.sellerSide().path("amountYuan"),side.path("amountYuan"));
        return side.path("commissionId").asText();
    }
    record RefundHarness(MockMvc http,AtomicInteger verificationCalls,AtomicBoolean unavailable) {}
    static RefundHarness refundHttp(Flow f){
        var keys=Map.of(KEY_ID,f.fx.authority.getPublic());
        var client=new ListingCommissionRefundAuthClient((t,b,d,a,p)->{
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            return f.auth.checkListingCommissionRefundScope(t,b,d,a,p);
        },REFUND_KEY,f.fx.refundKey.getPrivate(),keys,Clock.systemUTC());
        var calls=new AtomicInteger();var fail=new AtomicBoolean();
        var mock=new ListingCommissionRefundVerification.IsolatedSimulation(Clock.systemUTC());
        ListingCommissionRefundVerification external=new ListingCommissionRefundVerification(){
            @Override public SourceKind sourceKind(){return mock.sourceKind();}
            @Override public Receipt query(Query q){
                assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                calls.incrementAndGet();
                return fail.get()?null:mock.query(q);
            }
        };
        var beans=new StaticListableBeanFactory(Map.of("realRefundAuthority",client,"isolatedVerification",external));
        var service=new ListingCommissionRefundService(f.j,f.base.tx.getTransactionManager(),f.ledger,
                beans.getBeanProvider(ListingCommissionRefundAuthority.class),f.outbox,
                beans.getBeanProvider(ListingCommissionRefundVerification.class));
        return new RefundHarness(f.controller(new ListingCommissionRefundController(service)),calls,fail);
    }
    static String accountPath(JsonNode side){return "/listings/commissions/"+side.path("commissionId").asText()+"/refunds/v1";}
    static String newRequestPath(JsonNode side){return accountPath(side).replace("/v1","/requests/v1");}
    static Map<String,Object> requestBody(JsonNode side,String amount,String key){
        return Map.of("requestId",key,"expectedCommissionVersion",side.path("version").asLong(),
                "commissionDataHash",side.path("commissionDataHash").asText(),"dealId",side.path("dealId").asText(),
                "feeSide",side.path("feeSide").asText(),"requestedAmountYuan",amount,"reason","合成独立退款核对事项");
    }
    static Map<String,Object> decisionBody(JsonNode request,String key,boolean approved){
        return Map.of("requestId",key,"expectedVersion",request.path("resultingVersion").asLong(),
                "refundRequestHash",request.path("factHash").asText(),"decision",approved?"APPROVE":"REJECT","reason","合成退款额度核对");
    }
    static Map<String,Object> actualBody(JsonNode side,JsonNode approval,String amount,String key){
        return Map.of("requestId",key,"expectedVersion",approval.path("resultingVersion").asLong(),
                "refundApprovalId",approval.path("decisionId").asText(),"expectedCommissionVersion",side.path("version").asLong(),
                "amountYuan",amount,"refundedAt",Instant.now().toString(),"evidenceRef",id("SYNTHETIC-REFUND-EVIDENCE"));
    }
    static String refPath(JsonNode request){return "/listings/commission-refunds/"+request.path("refundRequestId").asText();}
    static void money(JsonNode value,String field,String expected){assertEquals(expected,value.path(field).asText(),value.toString());}
    static void month(Flow f,long actor,String gross,String returned,String net)throws Exception {
        var original=f.get(f.feeHttp,actor,"/listings/commissions/mine/months/2026-11/v1");
        money(original,"grossConfirmedAmountYuan",gross);money(original,"confirmedRefundAmountYuan",returned);
        money(original,"netConfirmedAmountYuan",net);money(original,"confirmedAmountYuan",net);
        var refundMonth=f.get(f.feeHttp,actor,"/listings/commissions/mine/months/2026-12/v1");
        money(refundMonth,"confirmedAmountYuan","0.00");money(refundMonth,"confirmedRefundAmountYuan","0.00");
    }
    static JsonNode performRefund(Flow f,RefundHarness h,JsonNode original,String amount,String already,String oldNet,String newNet,int priorEvents,boolean retry)throws Exception {
        MockMvc http=h.http();String root=accountPath(original),submission=newRequestPath(original);
        int initialQueries=h.verificationCalls().get();
        var reqBody=requestBody(original,amount,id("refund-apply"));
        var request=f.post(http,SELLER,submission,reqBody);
        assertEquals(request,f.post(http,SELLER,submission,reqBody));assertEquals("PENDING_STORE_MANAGER",request.path("status").asText());
        String path=refPath(request);
        assertTrue(f.get(http,MANAGER_A,path+"/store/v1").path("canApprove").asBoolean());
        f.deny(http,BUYER,"GET",path+"/v1",null,403);
        f.deny(http,MANAGER_B,"GET",path+"/store/v1",null,403);
        var decision=decisionBody(request,id("refund-manager-approve"),true);
        f.deny(http,MANAGER_B,"POST",path+"/decision/v1",decision,403);
        var approval=f.post(http,MANAGER_A,path+"/decision/v1",decision);
        assertEquals(approval,f.post(http,MANAGER_A,path+"/decision/v1",decision));
        assertEquals("APPROVED",approval.path("status").asText());
        money(f.get(http,SELLER,root),"netAmountYuan",oldNet);month(f,SELLER,"3000.00",already,oldNet);
        assertEquals(priorEvents,f.countEvent("COMMISSION_REFUNDED"));assertEquals(initialQueries,h.verificationCalls().get());
        var actual=actualBody(original,approval,amount,id("refund-actual"));
        f.deny(http,MANAGER_A,"POST",path+"/actual/v1",actual,403);
        assertEquals(initialQueries,h.verificationCalls().get());
        if(retry){
            // 独立模拟核实不可用反例：保留已批准、不创建实际退款、不扣、不发事件；同一个原键重新核实。
            h.unavailable().set(true);
            var failed=http.perform(f.call(SELLER,"POST",path+"/actual/v1",f.body(actual))).andReturn().getResponse();
            assertTrue(failed.getStatus()>=400&&failed.getStatus()!=404,failed.getContentAsString());
            assertEquals(initialQueries+1,h.verificationCalls().get());
            assertEquals("APPROVED",f.get(http,SELLER,path+"/v1").path("status").asText());
            money(f.get(http,SELLER,root),"netAmountYuan",oldNet);
            assertEquals(priorEvents,f.countEvent("COMMISSION_REFUNDED"));
            h.unavailable().set(false);
        }
        var confirmed=f.post(http,SELLER,path+"/actual/v1",actual);
        assertEquals("ACTUAL_REFUND_CONFIRMED",confirmed.path("kind").asText());
        assertEquals("CONFIRMED",confirmed.path("status").asText());
        assertEquals(3,confirmed.path("resultingVersion").asLong());
        assertEquals(initialQueries+(retry?2:1),h.verificationCalls().get());
        assertEquals(confirmed,f.post(http,SELLER,path+"/actual/v1",actual));
        assertEquals(initialQueries+(retry?2:1),h.verificationCalls().get());
        if(retry){
            f.fx.revoke(SELLER,REFUND_PREFIX+"register.own");f.deny(http,SELLER,"POST",path+"/actual/v1",actual,403);
            f.fx.grant(SELLER,REFUND_PREFIX+"register.own");assertEquals(confirmed,f.post(http,SELLER,path+"/actual/v1",actual));
            assertEquals(initialQueries+2,h.verificationCalls().get());
        }
        var result=f.get(http,SELLER,root);money(result,"netAmountYuan",newNet);
        assertEquals(priorEvents+1,f.countEvent("COMMISSION_REFUNDED"));
        var payload=f.j.queryForObject("SELECT payload FROM listing_sales_event_outbox WHERE event_kind='COMMISSION_REFUNDED' AND fact_ref=?",
                String.class,confirmed.path("decisionId").asText());
        var event=JSON.readValue(payload,SalesBusinessEvent.Event.class);
        assertEquals(List.of("2026-11"),event.months());assertEquals(COMPANY,event.companyId());
        assertTrue(event.routingKeys().contains(SalesBusinessEvent.personalRoute(COMPANY,SELLER)));
        assertFalse(event.routingKeys().contains(SalesBusinessEvent.personalRoute(COMPANY,BUYER)));
        var currentSide=f.get(f.feeHttp,SELLER,"/listings/commissions/"+original.path("commissionId").asText()+"/v1");
        assertEquals(original.path("commissionDataHash"),currentSide.path("commissionDataHash"));
        money(currentSide,"amountYuan","3000.00");assertEquals("CONFIRMED",currentSide.path("status").asText());
        return confirmed;
    }
    static void normal(SalesRateAuthFixture fx,AuthAuthorizationRpcService auth)throws Exception {
        try(var f=new Flow(fx,auth)){
            var original=originalCompleted(f);var side=original.sellerSide();var buyer=original.buyerSide();
            var h=refundHttp(f);MockMvc refunds=h.http();
            // 仍然有效的成交不新增例外退款能力；正式作废后才可申请。
            assertFalse(f.get(refunds,SELLER,accountPath(side)).path("canRequest").asBoolean());
            f.deny(refunds,SELLER,"POST",newRequestPath(side),requestBody(side,"100.00",id("not-voided")),409);
            startVoid(f,original);
            assertTrue(f.get(refunds,SELLER,accountPath(side)).path("canRequest").asBoolean());
            f.deny(refunds,OTHER,"GET",accountPath(side),null,403);
            f.deny(refunds,OUTSIDE,"GET",accountPath(side),null,403);
            f.deny(refunds,UNPRIVILEGED,"POST",newRequestPath(side),requestBody(side,"500.00",id("no-privilege")),403);
            month(f,SELLER,"3000.00","0.00","3000.00");
            performRefund(f,h,side,"1000.00","0.00","3000.00","2000.00",0,true);
            month(f,SELLER,"3000.00","1000.00","2000.00");
            performRefund(f,h,side,"1200.00","1000.00","2000.00","800.00",1,false);
            month(f,SELLER,"3000.00","2200.00","800.00");month(f,BUYER,"3000.00","0.00","3000.00");
            money(f.get(refunds,SELLER,accountPath(side)),"confirmedRefundAmountYuan","2200.00");
            money(f.get(refunds,SELLER,accountPath(side)),"refundableAmountYuan","800.00");
            money(f.get(refunds,BUYER,accountPath(buyer)),"netAmountYuan","3000.00");
            f.deny(refunds,SELLER,"POST",newRequestPath(side),requestBody(side,"900.00",id("over-limit")),409);
            assertEquals(2,f.count("listing_commission_refund_actual"));assertEquals(2,f.countEvent("COMMISSION_REFUNDED"));
            ReflectionTestUtils.invokeMethod(f.base,"testSalesEventDelivery",7);
        }
        System.out.println("SALES35_REAL_VOID_TWO_AUTO_VERIFIED_REFUNDS_ORIGINAL_MONTH_INDEPENDENT_SIDE_IDEMPOTENT_EVENT_OK");
    }
    public static void main(String[] args)throws Exception {
        var fixture=new SalesRateAuthFixture(true);
        try(var nativeAuth=new NativeAuth(fixture)){normal(fixture,nativeAuth.auth);}
        System.out.println("SALES35_NATIVE_AUTH_REFUND_COMPLETE_ORIGINAL_MONTH_EVENTS_OK");
    }
}
