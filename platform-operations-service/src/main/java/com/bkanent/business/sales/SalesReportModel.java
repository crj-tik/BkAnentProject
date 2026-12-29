package com.bkanent.business.sales;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.SalesReportScopeReceipt;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.YearMonth;
import java.util.List;

/** 经营报告只保留实际源的指标及版本，不保存身份凭证或客户资料。 */
public final class SalesReportModel {
    public static final int RULE_VERSION=com.bkanent.common.sales.SalesReportPeriodProof.RULE_VERSION;
    private SalesReportModel() {}

    public enum Metric { CONFIRMED_COMMISSION, COMPLETED_COUNT, SIGNED_AMOUNT, SIGNED_COUNT }

    /** 当前规则2的 confirmedCommissionYuan 是净额；旧规则1历史只读，原记录拆分未知明确null。 */
    public record Metrics(Long signedCount,String signedAmountYuan,Long completedCount,String confirmedCommissionYuan,
                          String grossConfirmedCommissionYuan,String confirmedRefundYuan,String netConfirmedCommissionYuan) {
        BigDecimal value(Metric metric) {
            return switch(metric) {
                case SIGNED_COUNT -> signedCount==null?null:BigDecimal.valueOf(signedCount);
                case COMPLETED_COUNT -> completedCount==null?null:BigDecimal.valueOf(completedCount);
                case SIGNED_AMOUNT -> signedAmountYuan==null?null:new BigDecimal(signedAmountYuan);
                case CONFIRMED_COMMISSION -> confirmedCommissionYuan==null?null:new BigDecimal(confirmedCommissionYuan);
            };
        }
    }
    public record CommissionRef(String feeSide,String commissionId,Long version,String confirmationRef,@com.fasterxml.jackson.annotation.JsonFormat(shape=com.fasterxml.jackson.annotation.JsonFormat.Shape.STRING) Instant confirmedAt){}
    public record ConfirmedRefundRef(String feeSide,String commissionId,String refundId,String confirmationRef,long refundVersion,
                                     @com.fasterxml.jackson.annotation.JsonFormat(shape=com.fasterxml.jackson.annotation.JsonFormat.Shape.STRING) Instant confirmedAt){}
    public record SourceRef(String dealId,String factHash,String endKind,String endRef,String completionRef,
                            long registrationRevision,long factsRevision,List<CommissionRef> confirmedCommissionRefs,List<ConfirmedRefundRef> confirmedRefundRefs) {
        // 只为读取持久旧报告来源；不重写历史或把缺失字段当作旧期金额已核实。
        public SourceRef{confirmedCommissionRefs=List.copyOf(confirmedCommissionRefs);confirmedRefundRefs=confirmedRefundRefs==null?List.of():List.copyOf(confirmedRefundRefs);}
    }
    public record ChangeRef(String dealRef,String beforeHash,String afterHash,String endKind,String endRef,String completionRef,
                            long registrationRevision,long factsRevision,List<CommissionRef> confirmedCommissionRefs,List<ConfirmedRefundRef> confirmedRefundRefs) {
        public ChangeRef{confirmedCommissionRefs=List.copyOf(confirmedCommissionRefs);confirmedRefundRefs=confirmedRefundRefs==null?List.of():List.copyOf(confirmedRefundRefs);}
    }
    public record Snapshot(String reportId,String previousReportRef,String month,String scope,String scopeRef,
                           String currentStoreRef,long version,int ruleVersion,@com.fasterxml.jackson.annotation.JsonFormat(shape=com.fasterxml.jackson.annotation.JsonFormat.Shape.STRING) Instant calculatedAt,String factWatermark,
                           Metrics metrics,Metrics currentStoreMetrics,Metrics otherStoreMetrics,
                           List<String> unknownReasons,List<ChangeRef> changeRefs) {
        public Snapshot {
            unknownReasons=List.copyOf(unknownReasons);
            changeRefs=List.copyOf(changeRefs);
        }
    }
    public record ReportPage(List<Snapshot> items,String nextBefore) {}
    public record RankItem(String employeeRef,String displayName,Long rank,Metrics metrics) {}
    public record RankPage(String month,String scopeRef,Metric metric,int ruleVersion,@com.fasterxml.jackson.annotation.JsonFormat(shape=com.fasterxml.jackson.annotation.JsonFormat.Shape.STRING) Instant calculatedAt,
                           String factWatermark,List<String> unknownReasons,List<RankItem> items,String nextBefore) {}
    public record Refresh(String requestId) {}
    public record Calculated(Metrics metrics,Metrics current,Metrics other,List<String> unknownReasons,List<SourceRef> sources) {}

    /** 个人版本链随本人保留，当前店分类另存此版本，防止调店后把旧分类当成最新。 */
    public record Key(String value,String month,String scope,long company,long ref,Long storeOrg,Long storeBusiness) {
        static Key of(SalesReportScopeReceipt receipt) {
            String scope=receipt.target().scope().name();
            long ref=switch(scope) {
                case "PERSONAL" -> receipt.actor();
                case "STORE" -> receipt.storeOrg();
                case "COMPANY" -> receipt.company();
                default -> throw invalid();
            };
            Long org="PERSONAL".equals(scope)?null:receipt.storeOrg();
            Long business="PERSONAL".equals(scope)?null:receipt.storeBusiness();
            String month=receipt.target().month();
            String raw=String.join("|","sales-report-v1",month,scope,Long.toString(receipt.company()),Long.toString(ref),
                    String.valueOf(org),String.valueOf(business));
            return new Key(hash(raw),month,scope,receipt.company(),ref,org,business);
        }
    }

    public static String hash(String value){return AuthzCanonicalHash.bodyHash(value.getBytes(StandardCharsets.UTF_8));}
    static YearMonth month(String month) {
        if(month==null||!month.matches("[1-9][0-9]{3}-(0[1-9]|1[0-2])")) throw invalid();
        try { return YearMonth.parse(month); } catch(RuntimeException e) { throw invalid(); }
    }
    static IllegalArgumentException invalid(){return new IllegalArgumentException("INVALID_SALES_REPORT_ARGUMENT");}
    static int limit(int limit){if(limit<1||limit>100)throw invalid();return limit;}
}
