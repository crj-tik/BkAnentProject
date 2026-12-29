package com.bkanent.listing.rag;

import com.bkanent.auth.authorization.SalesRateAuthFixture;
import com.bkanent.business.sales.Sales41PlatformReportHarness;
import com.bkanent.common.authz.SalesReportScopeReceipt;
import com.bkanent.common.sales.SalesBusinessEvent;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
import java.math.BigDecimal;
import static com.bkanent.auth.authorization.SalesRateAuthFixture.*;
import static com.bkanent.listing.rag.SalesRateComposedAcceptance.*;
import static com.bkanent.listing.rag.SalesRefundComposedAcceptance.*;
import static org.junit.jupiter.api.Assertions.*;

/** 4.1一笔真实业务原子链；不以3.2曾有的合成成交行代替正式HTTP写入。 */
public final class Sales41ReportingAcceptance {
    static final String ORIGINAL="2026-11",OTHER_MONTH="2026-12";
    private static void metric(JsonNode report,long signed,String price,long completed,String gross,String refund,String net){
        assertEquals(2,report.path("ruleVersion").asInt(),report.toString());
        var m=report.path("metrics");assertEquals(signed,m.path("signedCount").asLong(-1),report.toString());
        assertEquals(completed,m.path("completedCount").asLong(-1),report.toString());
        amount(m,"signedAmountYuan",price);amount(m,"grossConfirmedCommissionYuan",gross);
        amount(m,"confirmedRefundYuan",refund);amount(m,"netConfirmedCommissionYuan",net);amount(m,"confirmedCommissionYuan",net);
    }
    private static void amount(JsonNode m,String field,String expected){
        assertTrue(m.path(field).isTextual(),field+" "+m);
        assertEquals(0,new BigDecimal(expected).compareTo(new BigDecimal(m.path(field).asText())),field+" "+m);
    }
    private static JsonNode change(JsonNode report,String signing){
        for(var row:report.path("changeRefs"))if(signing.equals(row.path("dealRef").asText()))return row;
        throw new AssertionError("缺少实际原交易变更源");
    }
    private static JsonNode confirmSide(Flow f,long actor,JsonNode original)throws Exception{
        String path="/listings/commissions/"+original.path("commissionId").asText()+"/confirm/v1";
        var body=Map.of("requestId",id("sales41-real-confirm"),"expectedVersion",original.path("version").asLong(),
                "commissionDataHash",original.path("commissionDataHash").asText(),"confirmDecision",true);
        var receipt=f.post(f.feeHttp,actor,path,body);
        assertEquals("CONFIRMED",receipt.path("status").asText());assertEquals(receipt,f.post(f.feeHttp,actor,path,body));
        return f.get(f.feeHttp,actor,"/listings/commissions/"+original.path("commissionId").asText()+"/v1");
    }
    private static JsonNode company(Sales41PlatformReportHarness h)throws Exception{return h.stored(COMPANY,ORIGINAL,"COMPANY",COMPANY);}
    private static JsonNode personal(Sales41PlatformReportHarness h,long actor)throws Exception{return h.stored(COMPANY,ORIGINAL,"PERSONAL",actor);}
    public static void main(String[] args)throws Exception{
        var fixture=new SalesRateAuthFixture(true,true);
        try(var nativeAuth=new NativeAuth(fixture);var f=new Flow(fixture,nativeAuth.auth);
            var projection=new Sales41ListingProjection(f);
            var h=new Sales41PlatformReportHarness(nativeAuth.auth,fixture,nativeAuth.service.getApplication(),projection.provider,projection.keys,
                    projection.keyId,projection::dispatcher)){
            assertEquals(0,f.count("listing_signing_registration"));assertEquals(0,f.count("listing_transfer_completion"));
            assertEquals(0,f.count("listing_commission_side"));assertEquals(0,f.count("listing_sales_event_outbox"));
            var empty=h.current(COMPANY_READER,ORIGINAL,"COMPANY");metric(empty,0,"0",0,"0","0","0");
            var dec=h.current(COMPANY_READER,OTHER_MONTH,"COMPANY");metric(dec,0,"0",0,"0","0","0");
            h.current(SELLER,ORIGINAL,"PERSONAL");h.current(BUYER,ORIGINAL,"PERSONAL");
            h.current(MANAGER_A,ORIGINAL,"STORE");h.current(MANAGER_B,ORIGINAL,"STORE");
            var outside=h.current(OUTSIDE,ORIGINAL,"PERSONAL");long registered=h.reportCount();
            h.noNewMessage();
            // 真实双经纪签约产生登记、冻结、出箱；先核报告尚未更新，再交付实际消息。
            String kind="COLLABORATION",ref=f.collab();
            var request=f.declaration(kind,null,id("sales41-original-sign"),"200000.00");request.put("signedAt","2026-11-01T09:00:00Z");
            var signing=f.post(f.dualHttp,SELLER,f.registerPath(kind,ref),request);
            f.frozen(signing,150,150,"200000.00");String signingId=signing.path("signingId").asText();
            assertEquals(empty,company(h));assertEquals(1,f.countEvent("SIGNED"));
            var signedEvent=h.deliverOne(SalesBusinessEvent.Kind.SIGNED);assertEquals(List.of(ORIGINAL),signedEvent.months());
            var signed=company(h);metric(signed,1,"200000",0,"0","0","0");assertTrue(signed.path("version").asLong()>empty.path("version").asLong());
            metric(personal(h,SELLER),1,"200000",0,"0","0","0");metric(personal(h,BUYER),1,"200000",0,"0","0","0");
            assertEquals(dec,h.stored(COMPANY,OTHER_MONTH,"COMPANY",COMPANY));assertEquals(outside,h.stored(102,ORIGINAL,"PERSONAL",OUTSIDE));
            // 真实签约审核、过户材料、独立办结生成两侧佣金，未确认时不得计入。
            var completion=f.completeAt(signing,150,150,"200000.00","2026-11-02T09:00:00Z");String completionId=completion.path("completionId").asText();
            assertEquals(signed,company(h));var completedEvent=h.deliverOne(SalesBusinessEvent.Kind.TRANSFER_COMPLETED);
            assertEquals(List.of(ORIGINAL),completedEvent.months());
            var completed=company(h);metric(completed,1,"200000",1,"0","0","0");
            assertEquals(completionId,change(completed,signingId).path("completionRef").asText());assertEquals(2,f.count("listing_commission_side"));
            var seller=f.get(f.feeHttp,SELLER,"/listings/commissions/mine/v1").path("items").get(0);
            var buyer=f.get(f.feeHttp,BUYER,"/listings/commissions/mine/v1").path("items").get(0);
            assertEquals("SELLER",seller.path("feeSide").asText());assertEquals("BUYER",buyer.path("feeSide").asText());
            seller=confirmSide(f,SELLER,seller);var sellerEvent=h.deliverOne(SalesBusinessEvent.Kind.COMMISSION_CONFIRMED);
            assertEquals(List.of(ORIGINAL),sellerEvent.months());assertFalse(sellerEvent.routingKeys().contains(SalesBusinessEvent.personalRoute(COMPANY,BUYER)));
            metric(company(h),1,"200000",1,"3000","0","3000");
            metric(personal(h,SELLER),1,"200000",1,"3000","0","3000");metric(personal(h,BUYER),1,"200000",1,"0","0","0");
            buyer=confirmSide(f,BUYER,buyer);h.deliverOne(SalesBusinessEvent.Kind.COMMISSION_CONFIRMED);
            var beforeVoid=company(h);var historicSeller=personal(h,SELLER);
            metric(beforeVoid,1,"200000",1,"6000","0","6000");
            metric(h.stored(COMPANY,ORIGINAL,"STORE",STORE_A),1,"200000",1,"3000","0","3000");
            metric(h.stored(COMPANY,ORIGINAL,"STORE",STORE_B),1,"200000",1,"3000","0","3000");
            assertEquals(2,change(beforeVoid,signingId).path("confirmedCommissionRefs").size());
            System.out.println("SALES41_REAL_SIGNING_TRANSFER_TWO_CONFIRMATIONS_EVENT_REPORT_VERSIONS_OK");
            // 双人正式作废保留原已确认佣金；退款使用真正业务审批及隔离外部读回核实。
            var original=new Completed(signingId,completionId,seller,buyer);startVoid(f,original);
            assertEquals(beforeVoid,company(h));var voidedEvent=h.deliverOne(SalesBusinessEvent.Kind.TRANSFER_VOIDED);
            assertEquals(List.of(ORIGINAL),voidedEvent.months());var voided=company(h);metric(voided,0,"0",0,"6000","0","6000");
            assertEquals(voidedEvent.factRef(),change(voided,signingId).path("endRef").asText());
            assertEquals(beforeVoid,h.historic(COMPANY_READER,ORIGINAL,"COMPANY",beforeVoid.path("version").asLong()));
            var untouchedBuyer=personal(h,BUYER);var untouchedStoreB=h.stored(COMPANY,ORIGINAL,"STORE",STORE_B);
            var refundHarness=refundHttp(f);
            var confirmed=performRefund(f,refundHarness,seller,"1000.00","0.00","3000.00","2000.00",0,true);
            assertEquals(voided,company(h));var refundEvent=h.deliverOne(SalesBusinessEvent.Kind.COMMISSION_REFUNDED);
            assertEquals(List.of(ORIGINAL),refundEvent.months());assertEquals(confirmed.path("decisionId").asText(),refundEvent.factRef());
            assertFalse(refundEvent.routingKeys().contains(SalesBusinessEvent.personalRoute(COMPANY,BUYER)));
            var refunded=company(h);metric(refunded,0,"0",0,"6000","1000","5000");
            var sellerNet=personal(h,SELLER);metric(sellerNet,0,"0",0,"3000","1000","2000");
            metric(h.stored(COMPANY,ORIGINAL,"STORE",STORE_A),0,"0",0,"3000","1000","2000");
            assertEquals(untouchedBuyer,personal(h,BUYER));assertEquals(untouchedStoreB,h.stored(COMPANY,ORIGINAL,"STORE",STORE_B));
            assertEquals(dec,h.stored(COMPANY,OTHER_MONTH,"COMPANY",COMPANY));assertEquals(outside,h.stored(102,ORIGINAL,"PERSONAL",OUTSIDE));
            var refundRef=change(refunded,signingId).path("confirmedRefundRefs").get(0);
            assertEquals(confirmed.path("decisionId").asText(),refundRef.path("confirmationRef").asText());
            assertEquals("SELLER",refundRef.path("feeSide").asText());assertEquals(seller.path("commissionId").asText(),refundRef.path("commissionId").asText());
            assertEquals(voided,h.historic(COMPANY_READER,ORIGINAL,"COMPANY",voided.path("version").asLong()));
            assertEquals(beforeVoid,h.historic(COMPANY_READER,ORIGINAL,"COMPANY",beforeVoid.path("version").asLong()));
            assertEquals(historicSeller,h.historic(SELLER,ORIGINAL,"PERSONAL",historicSeller.path("version").asLong()));
            fixture.revoke(SELLER,SalesReportScopeReceipt.OWN);
            h.deny(SELLER,ORIGINAL,"PERSONAL",null);h.deny(SELLER,ORIGINAL,"PERSONAL",historicSeller.path("version").asLong());
            h.deny(OUTSIDE,ORIGINAL,"COMPANY",refunded.path("version").asLong());h.deny(UNPRIVILEGED,ORIGINAL,"STORE",null);
            fixture.grant(SELLER,SalesReportScopeReceipt.OWN);
            assertEquals(historicSeller,h.historic(SELLER,ORIGINAL,"PERSONAL",historicSeller.path("version").asLong()));
            h.replayAll();h.noNewMessage();assertEquals(refunded,company(h));assertEquals(sellerNet,personal(h,SELLER));
            assertEquals(registered,h.reportCount());assertEquals(6,f.count("listing_sales_event_outbox"));
            System.out.println("SALES41_REAL_VOID_REFUND_ORIGINAL_MONTH_NET_HISTORY_REVOKE_EVENT_REPLAY_OK");
        }
        System.out.println("SALES41_ACTUAL_TRANSACTION_THREE_DOMAIN_REPORT_CHAIN_OK");
    }
}
