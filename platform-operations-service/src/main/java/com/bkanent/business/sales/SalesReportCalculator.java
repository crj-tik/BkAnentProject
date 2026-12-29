package com.bkanent.business.sales;

import com.bkanent.common.authz.SalesReportScopeReceipt;
import com.bkanent.common.sales.SalesReportFacts;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.*;

import static com.bkanent.business.sales.SalesReportModel.*;

/** 只由 Listing 精确签约、处置、完成和已确认侧别事实计算。禁止把现挂牌状态或旧 KPI 当成交。 */
public final class SalesReportCalculator {
    public static final String SIGNED_COUNT_UNKNOWN="SIGNED_COUNT_SOURCE_UNKNOWN";
    public static final String SIGNED_AMOUNT_UNKNOWN="SIGNED_AMOUNT_SOURCE_UNKNOWN";
    public static final String COMPLETED_COUNT_UNKNOWN="COMPLETED_COUNT_SOURCE_UNKNOWN";
    public static final String COMMISSION_UNKNOWN="CONFIRMED_COMMISSION_SOURCE_UNKNOWN";
    public static final String STORE_UNKNOWN="STORE_ATTRIBUTION_SOURCE_UNKNOWN";
    private static final Set<String> END=Set.of("CANCELLED","TERMINATED","VOIDED");
    private static final ZoneId BEIJING=ZoneId.of("Asia/Shanghai");
    private SalesReportCalculator(){}

    private static class Accumulator {
        long signed,completed;
        BigDecimal amount=BigDecimal.ZERO.setScale(2),commission=BigDecimal.ZERO.setScale(2),refund=BigDecimal.ZERO.setScale(2);
        final Set<String> unknown=new TreeSet<>();
        Metrics metrics(){
            boolean complete=!unknown.contains(COMMISSION_UNKNOWN);
            String net=complete?commission.subtract(refund).setScale(2).toPlainString():null;
            return new Metrics(unknown.contains(SIGNED_COUNT_UNKNOWN)?null:signed,
                    unknown.contains(SIGNED_AMOUNT_UNKNOWN)?null:amount.toPlainString(),
                    unknown.contains(COMPLETED_COUNT_UNKNOWN)?null:completed,net,
                    complete?commission.toPlainString():null,complete?refund.toPlainString():null,net);
        }
    }

    static Calculated calculate(SalesReportScopeReceipt scope, SalesReportFacts.Reply reply) {
        String type=scope.target().scope().name();
        return calculate(scope.target().month(),type,scope.actor(),scope.storeOrg(),scope.storeBusiness(),
                reply.facts(),reply.unknownReasons());
    }

    static Calculated calculate(String period,String scope,long actor,Long storeOrg,Long storeBusiness,
                                List<SalesReportFacts.Fact> facts,List<String> reasons) {
        YearMonth month=month(period);
        boolean personal="PERSONAL".equals(scope);
        var total=new Accumulator();var current=new Accumulator();var other=new Accumulator();
        total.unknown.addAll(reasons);current.unknown.addAll(reasons);other.unknown.addAll(reasons);
        // 源逐指标给出覆盖缺口；未知门店不是每个无关期间指标都未知。
        var ids=new HashSet<String>();
        var sourceRefs=new ArrayList<SourceRef>();
        for(var fact:facts){
            if(fact.dealId()==null||fact.factHash()==null||!ids.add(fact.dealId()))throw invalid();
            boolean signingMonth=inMonth(fact.signedAtMs(),month),completionMonth=inMonth(fact.completedAtMs(),month);
            // 一笔签约在个人、门店、公司各自只计一次；侧别只有佣金可累加。
            var sides=fact.sides().stream().filter(s ->
                    (!personal||Objects.equals(s.originalActor(),actor))
                    &&(!"STORE".equals(scope)&&!"RANKING_STORE".equals(scope)||sameStore(s,storeOrg,storeBusiness)))
                    .toList();
            if(!"COMPANY".equals(scope)&&sides.isEmpty())
                continue; // 未知归属由来源覆盖标识明确表达，不把对方资料纳入。
            var confirmed=sides.stream().filter(side->completionMonth&&"CONFIRMED".equals(side.commissionStatus()))
                    .map(side->new CommissionRef(side.feeSide(),side.commissionId(),side.commissionVersion(),
                            side.confirmationRef(),Instant.ofEpochMilli(side.confirmedAtMs())))
                    .sorted(Comparator.comparing(CommissionRef::feeSide)).toList();
            var refunds=sides.stream().filter(side->completionMonth&&"CONFIRMED".equals(side.commissionStatus()))
                    .flatMap(side->side.confirmedRefundRefs().stream().map(r->new ConfirmedRefundRef(side.feeSide(),side.commissionId(),
                            r.refundId(),r.confirmationRef(),r.refundVersion(),Instant.ofEpochMilli(r.confirmedAtMs()))))
                    .sorted(Comparator.comparing(ConfirmedRefundRef::feeSide).thenComparing(ConfirmedRefundRef::confirmationRef)).toList();
            String periodHash=periodFactHash(fact,sides,signingMonth,completionMonth);
            sourceRefs.add(new SourceRef(fact.dealId(),periodHash,fact.endKind(),fact.endRef(),
                    completionMonth||fact.completionVoided()?fact.completionRef():null,
                    fact.registrationRevision(),fact.factsRevision(),confirmed,refunds));
            Accumulator split=null;
            if(personal) {
                boolean allKnown=sides.stream().allMatch(s->s.storeOrgId()!=null&&s.storeBusinessId()!=null);
                long matches=sides.stream().filter(s->sameStore(s,storeOrg,storeBusiness)).count();
                if(!allKnown||matches>0&&matches<sides.size()) {
                    current.unknown.add(STORE_UNKNOWN);other.unknown.add(STORE_UNKNOWN);
                    if(signingMonth){current.unknown.addAll(List.of(SIGNED_COUNT_UNKNOWN,SIGNED_AMOUNT_UNKNOWN));other.unknown.addAll(List.of(SIGNED_COUNT_UNKNOWN,SIGNED_AMOUNT_UNKNOWN));}
                    if(completionMonth){current.unknown.add(COMPLETED_COUNT_UNKNOWN);other.unknown.add(COMPLETED_COUNT_UNKNOWN);}
                } else split=matches==sides.size()?current:other;
            }
            if(signingMonth){countSigning(total,fact);if(split!=null)countSigning(split,fact);}
            if(completionMonth){
                countCompletion(total,fact);if(split!=null)countCompletion(split,fact);
                var sideIds=new HashSet<String>();
                for(var side:sides){
                    if(!sideIds.add(Objects.toString(side.feeSide(),"UNKNOWN"))
                            ||side.feeSide()==null&&!"SOURCE_UNKNOWN".equals(side.commissionStatus()))throw invalid();
                    countCommission(total,side);
                    if(personal){
                        if(side.storeOrgId()==null||side.storeBusinessId()==null){
                            current.unknown.add(COMMISSION_UNKNOWN);other.unknown.add(COMMISSION_UNKNOWN);
                        }else countCommission(sameStore(side,storeOrg,storeBusiness)?current:other,side);
                    }
                }
                // 没有可信侧别来源是未知，不是0元。已知待确认/作废停办侧则确实不增已确认金额。
                if("COMPANY".equals(scope)&&!fact.provenanceKnown()&&sides.size()<2)total.unknown.add(COMMISSION_UNKNOWN);
            }
        }
        sourceRefs.sort(Comparator.comparing(SourceRef::dealId));
        var allReasons=new TreeSet<String>(total.unknown);
        if(personal){allReasons.addAll(current.unknown);allReasons.addAll(other.unknown);}
        return new Calculated(total.metrics(),personal?current.metrics():null,personal?other.metrics():null,
                List.copyOf(allReasons),List.copyOf(sourceRefs));
    }

    /** 水位只含本期贡献事实；另一原月佣金确认不会无故重写签约月份的报告。 */
    private static String periodFactHash(SalesReportFacts.Fact fact,List<SalesReportFacts.Side> sides,boolean signed,boolean completed){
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
    static String periodWatermark(SalesReportFacts.Reply reply,Calculated calculated){
        var parts=new ArrayList<Object>(List.of("sales-period-watermark:v1",reply.month(),reply.scopeKey(),RULE_VERSION));
        for(var fact:calculated.sources()){parts.add(fact.dealId());parts.add(fact.factHash());}
        parts.addAll(calculated.unknownReasons());
        return SalesReportFacts.digest(parts);
    }

    private static boolean sameStore(SalesReportFacts.Side side,Long org,Long store){
        return org!=null&&store!=null&&Objects.equals(side.storeOrgId(),org)&&Objects.equals(side.storeBusinessId(),store);
    }
    private static boolean inMonth(Long millis,YearMonth month){
        return millis!=null&&YearMonth.from(Instant.ofEpochMilli(millis).atZone(BEIJING)).equals(month);
    }
    private static void countSigning(Accumulator a,SalesReportFacts.Fact f){
        if(END.contains(f.endKind()))return; // 真正取消/终止/作废剔除原签约月。
        if(!f.signingFactKnown()||!"NONE".equals(f.endKind())){a.unknown.add(SIGNED_COUNT_UNKNOWN);a.unknown.add(SIGNED_AMOUNT_UNKNOWN);return;}
        a.signed=Math.addExact(a.signed,1);
        if(f.contractAmountYuan()==null)a.unknown.add(SIGNED_AMOUNT_UNKNOWN);
        else a.amount=a.amount.add(money(f.contractAmountYuan()));
    }
    private static void countCompletion(Accumulator a,SalesReportFacts.Fact f){
        if(f.completionVoided()||END.contains(f.endKind()))return;
        if(!f.completionFactKnown()||!"NONE".equals(f.endKind())){a.unknown.add(COMPLETED_COUNT_UNKNOWN);return;}
        if(f.completionRef()==null)throw invalid();
        a.completed=Math.addExact(a.completed,1);
    }
    private static void countCommission(Accumulator a,SalesReportFacts.Side side){
        switch(side.commissionStatus()){
            case "CONFIRMED" -> {
                if(side.confirmedAmountYuan()==null||side.confirmedAtMs()==null||side.commissionId()==null||
                        side.commissionVersion()==null||side.commissionVersion()<2||side.commissionDataHash()==null||side.confirmationRef()==null)throw invalid();
                var gross=money(side.confirmedAmountYuan());var refunded=side.confirmedRefundAmount();
                if(refunded.signum()<0||refunded.compareTo(gross)>0)throw invalid();
                a.commission=a.commission.add(gross);a.refund=a.refund.add(refunded);
            }
            case "SOURCE_UNKNOWN","NOT_COMPLETED" -> a.unknown.add(COMMISSION_UNKNOWN);
            case "PENDING_BROKER_CONFIRMATION","PENDING_ISSUE_REVIEW","VOIDED_UNCONFIRMED" -> { }
            default -> throw invalid();
        }
    }
    private static BigDecimal money(String amount){
        if(!amount.matches("[0-9]{1,32}\\.[0-9]{2}"))throw invalid();
        return new BigDecimal(amount);
    }
    static List<ChangeRef> changes(List<SourceRef> previous,List<SourceRef> latest){
        var old=new TreeMap<String,SourceRef>();var next=new TreeMap<String,SourceRef>();
        previous.forEach(f->old.put(f.dealId(),f));latest.forEach(f->next.put(f.dealId(),f));
        var keys=new TreeSet<String>(old.keySet());keys.addAll(next.keySet());
        var answer=new ArrayList<ChangeRef>();
        for(String key:keys){var before=old.get(key);var after=next.get(key);
            if(before!=null&&after!=null&&before.factHash().equals(after.factHash()))continue;
            var evidence=after==null?before:after;
            answer.add(new ChangeRef(key,before==null?null:before.factHash(),after==null?null:after.factHash(),
                    evidence.endKind(),evidence.endRef(),evidence.completionRef(),evidence.registrationRevision(),
                    evidence.factsRevision(),evidence.confirmedCommissionRefs(),evidence.confirmedRefundRefs()));
        }
        return List.copyOf(answer);
    }
}
