package com.bkanent.common.sales;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.*;

/** 原月贡献摘要共用同一算法；不改变任何原归属、计数、金额或事件。 */
public final class SalesReportPeriodProof {
    private SalesReportPeriodProof(){}
    public static final int RULE_VERSION=2;
    public record Ref(String dealId,String factHash){}
    public static boolean inMonth(Long millis,String month){
        return millis!=null&&YearMonth.from(Instant.ofEpochMilli(millis).atZone(ZoneId.of("Asia/Shanghai"))).equals(YearMonth.parse(month));
    }
    public static String contributionHash(SalesReportFacts.Fact fact,List<SalesReportFacts.Side> sides,boolean signed,boolean completed){
        if(!signed&&!completed)return fact.factHash(); // 无法确证期间的历史来源保留原始未知事实摘要。
        var fields=new ArrayList<Object>(Arrays.asList("sales-period-contribution:v1",fact.dealId(),fact.listingId(),
                signed,completed,fact.endKind(),fact.endRef(),fact.endAtMs(),fact.provenanceKnown()));
        if(signed)fields.addAll(Arrays.asList(fact.factsRevision(),fact.signedAtMs(),fact.contractAmountYuan(),fact.signingFactKnown()));
        if(completed)fields.addAll(Arrays.asList(fact.completionRef(),fact.completedAtMs(),fact.completionVoided(),fact.completionFactKnown()));
        for(var side:sides.stream().sorted(Comparator.comparing(s->Objects.toString(s.feeSide(),"UNKNOWN"))).toList()){
            fields.addAll(Arrays.asList(side.feeSide(),side.originalActor(),side.originalBroker(),side.storeOrgId(),side.storeBusinessId(),side.provenanceKnown()));
            if(completed){
                fields.addAll(Arrays.asList(side.commissionStatus(),side.commissionId(),side.commissionVersion(),
                        side.confirmedAmountYuan(),side.confirmedAtMs(),side.confirmationRef(),side.commissionDataHash()));
                // 无退款的旧原期贡献摘要保持不变，规则升级本身不造业务事实；真实新确认才改变本侧原月水位。
                if(!side.confirmedRefundRefs().isEmpty()){
                    fields.add("confirmed-refunds:v2");fields.add(side.confirmedRefundRefs().size());
                    for(var refund:side.confirmedRefundRefs())fields.addAll(List.of(refund.refundId(),refund.confirmationRef(),
                            refund.refundVersion(),refund.amountYuan(),refund.confirmedAtMs()));
                }
            }
        }
        return SalesReportFacts.digest(fields);
    }
    public static String watermark(String month,String scopeKey,int rule,List<Ref> refs,List<String> reasons){
        var parts=new ArrayList<Object>(List.of("sales-period-watermark:v1",month,scopeKey,rule));
        for(var ref:refs){parts.add(ref.dealId());parts.add(ref.factHash());}
        parts.addAll(reasons);
        return SalesReportFacts.digest(parts);
    }
}
