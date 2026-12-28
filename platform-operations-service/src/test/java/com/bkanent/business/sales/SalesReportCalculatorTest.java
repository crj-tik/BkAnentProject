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
                "CONFIRMED".equals(status)?"a".repeat(64):null,org!=null&&store!=null);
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
        assertThat(november).isEqualTo(new Metrics(1L,"3000000.45",0L,"0.00"));
        var december=calculate("2026-12","COMPANY",99,null,null,List.of(transaction)).metrics();
        assertThat(december).isEqualTo(new Metrics(0L,"0.00",1L,"45000.01"));
        var january=calculate("2027-01","COMPANY",99,null,null,List.of(transaction)).metrics();
        assertThat(january).isEqualTo(new Metrics(0L,"0.00",0L,"0.00"));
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
                .isEqualTo(new Metrics(0L,"0.00",1L,"90000.02"));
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
                .isEqualTo(new Metrics(1L,"3000000.45",0L,"0.00"));
        assertThat(calculate("2026-12","COMPANY",99,null,null,List.of(original,newCycle)).metrics())
                .isEqualTo(new Metrics(0L,"0.00",1L,"90000.02"));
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
        assertThat(store.metrics()).isEqualTo(new Metrics(0L,"0.00",null,null));
        var company=calculate("2026-12","COMPANY",99,null,null,List.of(unbound),SalesReportCalculator.COMMISSION_UNKNOWN);
        assertThat(company.metrics()).isEqualTo(new Metrics(0L,"0.00",1L,null));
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
        var initial=new SourceRef("deal","a".repeat(64),"NONE",null,"complete",1,1,List.of());
        var updated=new SourceRef("deal","b".repeat(64),"VOIDED","real-void","complete",2,1,List.of());
        var refs=SalesReportCalculator.changes(List.of(initial),List.of(updated));
        assertThat(refs).containsExactly(new ChangeRef("deal",initial.factHash(),updated.factHash(),"VOIDED","real-void","complete",2,1,List.of()));
    }
}
