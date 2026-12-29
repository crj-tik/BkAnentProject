package com.bkanent.business.sales;

import com.bkanent.common.sales.SalesReportFacts;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;
import static com.bkanent.business.sales.SalesReportModel.*;

class SalesReportCalculatorTest {
    private static final long SIGNED=Instant.parse("2026-11-30T15:59:00Z").toEpochMilli();
    private static final long COMPLETED=Instant.parse("2026-11-30T16:00:00Z").toEpochMilli();
    private static final long CONFIRMED=Instant.parse("2026-12-31T16:03:00Z").toEpochMilli();
    private static String id(String ref){return java.util.UUID.nameUUIDFromBytes(ref.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();}
    private static SalesReportFacts.Side side(String fee,long actor,Long org,Long store,String status,String amount) {
        return new SalesReportFacts.Side(fee,actor,actor+100,org,store,status,"CONFIRMED".equals(status)?id("fee-"+fee):null,
                "CONFIRMED".equals(status)?2L:null,amount,"CONFIRMED".equals(status)?CONFIRMED:null,
                "CONFIRMED".equals(status)?id("confirmation-"+fee):null,
                "CONFIRMED".equals(status)?"a".repeat(64):null,org!=null&&store!=null,List.of());
    }
    private static SalesReportFacts.Fact deal(String id,String end,boolean voided,List<SalesReportFacts.Side> sides) {
        return new SalesReportFacts.Fact(id(id),1L,3L,2L,SIGNED,"3000000.45","APPROVED",end,
                "NONE".equals(end)?null:id("end-"+id),"NONE".equals(end)?null:CONFIRMED,
                id("complete-"+id),COMPLETED,voided,sides,true,true,true,"b".repeat(64));
    }
    private static Calculated calculate(String month,String scope,long user,Long org,Long store,List<SalesReportFacts.Fact> facts,String...reasons){
        return SalesReportCalculator.calculate(month,scope,user,org,store,facts,List.of(reasons));
    }
    @Test
    void actualBeijingPeriodsAndTwoDifferentStoreSidesDeduplicateByScope() {
        var buyer=side("BUYER",101,11L,21L,"CONFIRMED","45000.01");
        var seller=side("SELLER",102,12L,22L,"PENDING_BROKER_CONFIRMATION",null);
        var transaction=deal("d1","NONE",false,List.of(buyer,seller));
        var november=calculate("2026-11","COMPANY",99,null,null,List.of(transaction)).metrics();
        assertThat(november).isEqualTo(new Metrics(1L,"3000000.45",0L,"0.00","0.00","0.00","0.00"));
        var december=calculate("2026-12","COMPANY",99,null,null,List.of(transaction)).metrics();
        assertThat(december).isEqualTo(new Metrics(0L,"0.00",1L,"45000.01","45000.01","0.00","45000.01"));
        var january=calculate("2027-01","COMPANY",99,null,null,List.of(transaction)).metrics();
        assertThat(january).isEqualTo(new Metrics(0L,"0.00",0L,"0.00","0.00","0.00","0.00"));
        for(long i=1;i<=2;i++){
            assertThat(calculate("2026-11","STORE",99,10L+i,20L+i,List.of(transaction)).metrics().signedCount()).isEqualTo(1);
            assertThat(calculate("2026-11","STORE",99,10L+i,20L+i,List.of(transaction)).metrics().signedAmountYuan()).isEqualTo("3000000.45");
        }
        var moved=calculate("2026-11","PERSONAL",101,13L,23L,List.of(transaction));
        assertThat(moved.metrics().signedCount()).isEqualTo(1);
        assertThat(moved.current().signedCount()).isZero();
        assertThat(moved.other().signedCount()).isEqualTo(1);
        assertThat(calculate("2026-12","PERSONAL",102,12L,22L,List.of(transaction)).metrics().confirmedCommissionYuan()).isEqualTo("0.00");
    }
    @Test
    void samePersonBothSidesAndSameStoreCountOnlyOneTransactionButBothFees() {
        var sides=List.of(side("BUYER",101,11L,21L,"CONFIRMED","45000.01"),
                side("SELLER",101,11L,21L,"CONFIRMED","45000.01"));
        var transaction=deal("d1","NONE",false,sides);
        assertThat(calculate("2026-11","PERSONAL",101,11L,21L,List.of(transaction)).metrics().signedCount()).isEqualTo(1);
        assertThat(calculate("2026-12","PERSONAL",101,11L,21L,List.of(transaction)).metrics())
                .isEqualTo(new Metrics(0L,"0.00",1L,"90000.02","90000.02","0.00","90000.02"));
        assertThat(calculate("2026-11","STORE",99,11L,21L,List.of(transaction)).metrics().signedCount()).isEqualTo(1);
    }
    @Test
    void realCancellationAndFormalVoidRemoveOriginalMonthsButNotPreviouslyConfirmedFee() {
        var sameStore=List.of(side("BUYER",101,11L,21L,"CONFIRMED","45000.01"),
                side("SELLER",102,11L,21L,"VOIDED_UNCONFIRMED",null));
        var original=deal("old","VOIDED",true,sameStore);
        var newCycle=deal("new","NONE",false,sameStore);
        var cancelled=deal("cancel","CANCELLED",false,List.of(side("BUYER",101,11L,21L,"PENDING_BROKER_CONFIRMATION",null)));
        assertThat(calculate("2026-11","STORE",99,11L,21L,List.of(original,newCycle,cancelled)).metrics())
                .isEqualTo(new Metrics(1L,"3000000.45",0L,"0.00","0.00","0.00","0.00"));
        assertThat(calculate("2026-12","COMPANY",99,null,null,List.of(original,newCycle)).metrics())
                .isEqualTo(new Metrics(0L,"0.00",1L,"90000.02","90000.02","0.00","90000.02"));
    }
    @Test
    void unknownIsNotZeroAndMissingOriginalStoreDoesNotGuessCurrentStore() {
        var unbound=deal("legacy","NONE",false,List.of(side("BUYER",101,null,null,"SOURCE_UNKNOWN",null)));
        var personal=calculate("2026-12","PERSONAL",101,11L,21L,List.of(unbound));
        assertThat(personal.metrics().completedCount()).isEqualTo(1);
        assertThat(personal.metrics().confirmedCommissionYuan()).isNull();
        assertThat(personal.current().completedCount()).isNull();
        assertThat(personal.other().completedCount()).isNull();
        var store=calculate("2026-12","STORE",99,11L,21L,List.of(),SalesReportCalculator.STORE_UNKNOWN,SalesReportCalculator.COMPLETED_COUNT_UNKNOWN,SalesReportCalculator.COMMISSION_UNKNOWN);
        assertThat(store.metrics()).isEqualTo(new Metrics(0L,"0.00",null,null,null,null,null));
        var company=calculate("2026-12","COMPANY",99,null,null,List.of(unbound),SalesReportCalculator.COMMISSION_UNKNOWN);
        assertThat(company.metrics()).isEqualTo(new Metrics(0L,"0.00",1L,null,null,null,null));
    }
    @Test
    void unrelatedSigningMonthWatermarkDoesNotChurnWhenCompletionMonthFeeConfirmed(){
        var pending=deal("period","NONE",false,List.of(side("BUYER",101,11L,21L,"PENDING_BROKER_CONFIRMATION",null)));
        var confirmed=deal("period","NONE",false,List.of(side("BUYER",101,11L,21L,"CONFIRMED","45000.00")));
        var nov1=SalesReportFacts.complete("2026-11","a".repeat(64),"b".repeat(64),List.of(pending),SIGNED,List.of());
        var nov2=SalesReportFacts.complete("2026-11","a".repeat(64),"b".repeat(64),List.of(confirmed),CONFIRMED,List.of());
        assertThat(nov1.sourceWatermark()).isNotEqualTo(nov2.sourceWatermark());
        assertThat(SalesReportCalculator.periodWatermark(nov1,calculate("2026-11","PERSONAL",101,11L,21L,nov1.facts())))
                .isEqualTo(SalesReportCalculator.periodWatermark(nov2,calculate("2026-11","PERSONAL",101,11L,21L,nov2.facts())));
        assertThat(calculate("2026-12","PERSONAL",101,11L,21L,List.of(pending)).sources().get(0).factHash())
                .isNotEqualTo(calculate("2026-12","PERSONAL",101,11L,21L,List.of(confirmed)).sources().get(0).factHash());
    }
    @Test
    void sourceChangesRetainBeforeAndAfterDisposition() {
        var initial=new SourceRef("deal","a".repeat(64),"NONE",null,"complete",1,1,List.of(),List.of());
        var updated=new SourceRef("deal","b".repeat(64),"VOIDED","real-void","complete",2,1,List.of(),List.of());
        var refs=SalesReportCalculator.changes(List.of(initial),List.of(updated));
        assertThat(refs).containsExactly(new ChangeRef("deal",initial.factHash(),updated.factHash(),"VOIDED","real-void","complete",2,1,List.of(),List.of()));
    }
    private static SalesReportFacts.Side withRefunds(SalesReportFacts.Side original,List<SalesReportFacts.RefundRef> refunds) {
        return new SalesReportFacts.Side(original.feeSide(),original.originalActor(),original.originalBroker(),original.storeOrgId(),original.storeBusinessId(),
                original.commissionStatus(),original.commissionId(),original.commissionVersion(),original.confirmedAmountYuan(),original.confirmedAtMs(),
                original.confirmationRef(),original.commissionDataHash(),original.provenanceKnown(),refunds);
    }
    @Test
    void confirmedRefundsReduceOnlyOriginalCompletionPeriodAndOriginalSide() {
        var buyer=side("BUYER",101,11L,21L,"CONFIRMED","45000.01");
        var seller=side("SELLER",102,12L,22L,"CONFIRMED","30000.00");
        long feb=Instant.parse("2027-02-01T03:00:00Z").toEpochMilli();
        var first=new SalesReportFacts.RefundRef(id("refund-one"),id("refund-confirm-one"),3,"5000.01",CONFIRMED+1);
        var second=new SalesReportFacts.RefundRef(id("refund-two"),id("refund-confirm-two"),3,"3000.00",feb);
        var original=deal("d1","VOIDED",true,List.of(buyer,seller));
        var changed=deal("d1","VOIDED",true,List.of(withRefunds(buyer,List.of(second,first)),seller));
        var values=calculate("2026-12","COMPANY",99,null,null,List.of(changed));
        assertThat(values.metrics()).isEqualTo(new Metrics(0L,"0.00",0L,"67000.00","75000.01","8000.01","67000.00"));
        var personal=calculate("2026-12","PERSONAL",101,13L,23L,List.of(changed));
        assertThat(personal.metrics().netConfirmedCommissionYuan()).isEqualTo("37000.00");
        assertThat(personal.current().confirmedRefundYuan()).isEqualTo("0.00");
        assertThat(personal.other().confirmedRefundYuan()).isEqualTo("8000.01");
        assertThat(calculate("2026-12","STORE",99,11L,21L,List.of(changed)).metrics()).isEqualTo(personal.metrics());
        assertThat(calculate("2026-12","STORE",99,12L,22L,List.of(changed)).metrics().netConfirmedCommissionYuan()).isEqualTo("30000.00");
        for (String month:List.of("2026-11","2027-01","2027-02")) {
            var old=calculate(month,"COMPANY",99,null,null,List.of(original));
            var latest=calculate(month,"COMPANY",99,null,null,List.of(changed));
            assertThat(latest.metrics().confirmedRefundYuan()).isEqualTo("0.00");
            assertThat(latest.sources().get(0).confirmedRefundRefs()).isEmpty();
            if("2026-11".equals(month))assertThat(latest.sources().get(0).factHash()).isEqualTo(old.sources().get(0).factHash());
        }
        var before=calculate("2026-12","COMPANY",99,null,null,List.of(original));
        var changes=SalesReportCalculator.changes(before.sources(),values.sources());
        assertThat(changes).hasSize(1);
        assertThat(changes.get(0).confirmedRefundRefs()).extracting(ConfirmedRefundRef::confirmationRef)
                .containsExactlyInAnyOrder(first.confirmationRef(),second.confirmationRef());
        assertThat(values.metrics().value(Metric.CONFIRMED_COMMISSION)).isEqualByComparingTo("67000.00");
        var remaining=new SalesReportFacts.RefundRef(id("refund-rest"),id("refund-confirm-rest"),3,"37000.00",feb+1);
        var fullyRefunded=deal("d1","VOIDED",true,List.of(withRefunds(buyer,List.of(first,second,remaining)),seller));
        var zero=calculate("2026-12","PERSONAL",101,13L,23L,List.of(fullyRefunded)).metrics();
        assertThat(zero.grossConfirmedCommissionYuan()).isEqualTo("45000.01");
        assertThat(zero.confirmedRefundYuan()).isEqualTo("45000.01");
        assertThat(zero.netConfirmedCommissionYuan()).isEqualTo("0.00");
        var coverage=calculate("2026-12","COMPANY",99,null,null,List.of(changed),SalesReportCalculator.COMMISSION_UNKNOWN);
        assertThat(coverage.metrics().confirmedCommissionYuan()).isNull();
        assertThat(coverage.metrics().grossConfirmedCommissionYuan()).isNull();
        assertThat(coverage.metrics().confirmedRefundYuan()).isNull();
        assertThat(coverage.metrics().netConfirmedCommissionYuan()).isNull();
    }
    @Test
    void verifyExactRefundRefsAndSignedFactsDoNotPermitDuplicationOrChangedAmount()throws Exception {
        var buyer=side("BUYER",101,11L,21L,"CONFIRMED","100.00");
        var first=new SalesReportFacts.RefundRef(id("r1"),id("c1"),3,"10.00",CONFIRMED+1);
        var over=new SalesReportFacts.RefundRef(id("r2"),id("c2"),3,"91.00",CONFIRMED+2);
        org.assertj.core.api.Assertions.assertThatThrownBy(()->withRefunds(buyer,List.of(first,first))).isInstanceOf(IllegalArgumentException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(()->withRefunds(buyer,List.of(first,over))).isInstanceOf(IllegalArgumentException.class);
        var earlier=new SalesReportFacts.RefundRef(id("early"),id("early-c"),3,"5.00",CONFIRMED-1);
        org.assertj.core.api.Assertions.assertThatThrownBy(()->withRefunds(buyer,List.of(earlier))).isInstanceOf(IllegalArgumentException.class);
        var seller=side("SELLER",102,12L,22L,"CONFIRMED","100.00");
        org.assertj.core.api.Assertions.assertThatThrownBy(()->deal("dup","NONE",false,List.of(withRefunds(buyer,List.of(first)),withRefunds(seller,List.of(first)))))
                .isInstanceOf(IllegalArgumentException.class);
        var actual=deal("d1","NONE",false,List.of(withRefunds(buyer,List.of(first))));
        var actualReply=SalesReportFacts.complete("2026-12","a".repeat(64),"b".repeat(64),List.of(actual),CONFIRMED+20,List.of());
        var altered=new SalesReportFacts.RefundRef(first.refundId(),first.confirmationRef(),first.refundVersion(),"11.00",first.confirmedAtMs());
        var changed=deal("d1","NONE",false,List.of(withRefunds(buyer,List.of(altered))));
        var forged=new SalesReportFacts.Reply(SalesReportFacts.VERSION,actualReply.month(),actualReply.scopeKey(),actualReply.scopeReceiptDigest(),
                List.of(changed.sealed()),actualReply.observedAtMs(),actualReply.sourceWatermark(),true,List.of(),null,null);
        assertThat(forged.matches(actualReply.scopeKey(),actualReply.scopeReceiptDigest())).isFalse();
        var signingPair=java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        org.assertj.core.api.Assertions.assertThatThrownBy(()->SalesReportFacts.sign(forged,"actual",signingPair.getPrivate())).isInstanceOf(IllegalArgumentException.class);
        assertThat(SalesReportFacts.sign(actualReply,"actual",signingPair.getPrivate()).signature()).isNotBlank();
        org.assertj.core.api.Assertions.assertThatThrownBy(()->new SalesReportFacts.Reply(1,actualReply.month(),actualReply.scopeKey(),
                actualReply.scopeReceiptDigest(),actualReply.facts(),actualReply.observedAtMs(),actualReply.sourceWatermark(),true,List.of(),null,null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
