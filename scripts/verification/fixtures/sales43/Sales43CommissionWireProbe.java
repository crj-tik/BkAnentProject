package com.bkanent.listing.rag;

import com.bkanent.auth.authorization.SalesRateAuthFixture;
import com.bkanent.business.sales.Sales41PlatformReportHarness;
import com.bkanent.common.sales.SalesBusinessEvent;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.*;
import java.util.*;
import static com.bkanent.auth.authorization.SalesRateAuthFixture.*;
import static com.bkanent.listing.rag.SalesRateComposedAcceptance.*;
import static com.bkanent.listing.rag.SalesRefundComposedAcceptance.*;
import static org.junit.jupiter.api.Assertions.*;

/** 新契约只采集本轮合成真实HTTP JSON，不将概念图、自造状态或旧测试结果当作当前wire。 */
public final class Sales43CommissionWireProbe {
    record Sample(String definition,boolean output,JsonNode data){}
    private static final List<Sample> samples=new ArrayList<>();
    private static void capture(String name,boolean output,Object value){samples.add(new Sample(name,output,JSON.valueToTree(value)));}
    private static JsonNode confirm(Flow f,long actor,JsonNode item)throws Exception{
        String path="/listings/commissions/"+item.path("commissionId").asText()+"/confirm/v1";
        var body=Map.of("requestId",id("wire-confirm"),"expectedVersion",item.path("version").asLong(),"commissionDataHash",item.path("commissionDataHash").asText(),"confirmDecision",true);
        capture("CommissionConfirmationInput",false,body);
        // 原规划body commissionId错误：现行严格控制器必须拒绝多出的伪造字段或缺少真实请求键。
        var old=new HashMap<String,Object>(body);old.remove("requestId");old.put("commissionId",item.path("commissionId").asText());
        f.deny(f.feeHttp,actor,"POST",path,old,400);
        var extra=new HashMap<String,Object>(body);extra.put("amountYuan","0.00");
        f.deny(f.feeHttp,actor,"POST",path,extra,400);
        var receipt=f.post(f.feeHttp,actor,path,body);
        assertEquals("CONFIRMED",receipt.path("status").asText());capture("CommissionConfirmationReceipt",true,receipt);
        assertEquals(receipt,f.post(f.feeHttp,actor,path,body));
        var detail=f.get(f.feeHttp,actor,"/listings/commissions/"+item.path("commissionId").asText()+"/v1");
        assertEquals(receipt,detail.path("actions").get(0));capture("ConfirmedCommission",true,detail);
        return detail;
    }
    public static void main(String[] args)throws Exception{
        if(args.length!=1)throw new IllegalArgumentException("独立合成契约输出路径必填");
        var fixture=new SalesRateAuthFixture(true,true);
        try(var nativeAuth=new NativeAuth(fixture);var f=new Flow(fixture,nativeAuth.auth);var projection=new Sales41ListingProjection(f);
            var report=new Sales41PlatformReportHarness(nativeAuth.auth,fixture,nativeAuth.service.getApplication(),projection.provider,projection.keys,
                projection.keyId,projection::dispatcher)){
            String month="2026-11";var initial=report.current(COMPANY_READER,month,"COMPANY");capture("PerformanceReportSnapshot",true,initial);
            String ref=f.collab();
            var declaration=f.declaration("COLLABORATION",null,id("wire-sign"),"200000.00");declaration.put("signedAt","2026-11-01T09:00:00Z");
            var signed=f.post(f.dualHttp,SELLER,f.registerPath("COLLABORATION",ref),declaration);
            f.frozen(signed,150,150,"200000.00");var completed=f.completeAt(signed,150,150,"200000.00","2026-11-02T09:00:00Z");
            var sellerPage=f.get(f.feeHttp,SELLER,"/listings/commissions/mine/v1");capture("CommissionPage",false,sellerPage);
            var seller=sellerPage.path("items").get(0);
            var buyer=f.get(f.feeHttp,BUYER,"/listings/commissions/mine/v1").path("items").get(0);
            capture("GeneratedCommission",true,seller);capture("GeneratedCommission",true,buyer);
            seller=confirm(f,SELLER,seller);buyer=confirm(f,BUYER,buyer);
            capture("CommissionMonth",true,f.get(f.feeHttp,SELLER,"/listings/commissions/mine/months/"+month+"/v1"));
            report.deliverAllPending();var beforeVoid=report.current(COMPANY_READER,month,"COMPANY");capture("PerformanceReportSnapshot",true,beforeVoid);
            startVoid(f,new Completed(signed.path("signingId").asText(),completed.path("completionId").asText(),seller,buyer));
            report.deliverOne(SalesBusinessEvent.Kind.TRANSFER_VOIDED);
            var confirmed=performRefund(f,refundHttp(f),seller,"1000.00","0.00","3000.00","2000.00",0,false);
            capture("ConfirmedActualRefund",true,confirmed);report.deliverOne(SalesBusinessEvent.Kind.COMMISSION_REFUNDED);
            var current=report.current(COMPANY_READER,month,"COMPANY");capture("PerformanceReportSnapshot",true,current);
            var historical=report.historic(COMPANY_READER,month,"COMPANY",beforeVoid.path("version").asLong());assertEquals(beforeVoid,historical);
            capture("PerformanceReportSnapshot",true,historical);
            capture("CommissionMonth",true,f.get(f.feeHttp,SELLER,"/listings/commissions/mine/months/"+month+"/v1"));
            assertEquals("5000.00",current.path("metrics").path("netConfirmedCommissionYuan").asText());
            JSON.writeValue(Path.of(args[0]).toFile(),samples);
            System.out.println("SALES43_LR452_ACTUAL_HTTP_WIRE_CAPTURED_NO_OLD_BODY_OK");
        }
    }
}
