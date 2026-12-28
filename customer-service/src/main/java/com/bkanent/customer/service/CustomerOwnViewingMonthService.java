package com.bkanent.customer.service;

import com.bkanent.common.authz.AuthzRequestScope;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;

@Service
public class CustomerOwnViewingMonthService {
    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");
    private final JdbcTemplate jdbc;
    private boolean isolatedHistory;

    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void enableIsolatedHistory(ViewingHistoryReviewService enabled) { isolatedHistory=true; }

    public CustomerOwnViewingMonthService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(readOnly = true)
    public Summary current() {
        AuthzRequestScope.requireOperation(CustomerActualViewingService.READ);
        AuthzRequestScope.requireOperation(CustomerTemporaryBuyerService.READ);
        var now=Instant.now();long actor=AuthzRequestScope.actorId(),broker=AuthzRequestScope.requireBrokerIdentity();
        Long company=AuthzRequestScope.businessIdentity(com.bkanent.common.authz.AuthzContract.COMPANY_IDENTITY);
        return summarize(jdbc,YearMonth.from(now.atZone(BEIJING)),now,actor,broker,company!=null&&company>0?company:null);
    }

    Summary summarize(Instant asOf, long actor, long broker) {
        return summarize(jdbc,YearMonth.from(asOf.atZone(BEIJING)),asOf,actor,broker,null);
    }

    @Transactional(readOnly=true)
    public Summary originalMonth(String text) {
        AuthzRequestScope.requireOperation(CustomerActualViewingService.READ);
        AuthzRequestScope.requireOperation(CustomerTemporaryBuyerService.READ);
        if(!isolatedHistory) throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.PERMISSION_DENIED);
        var now=Instant.now();
        YearMonth month=requirePriorMonth(text,now);
        return summarize(jdbc,month,now,AuthzRequestScope.actorId(),AuthzRequestScope.requireBrokerIdentity(),reportCompany());
    }

    @Transactional(readOnly=true)
    public ReportVersion monthReport(String text,String version) {
        AuthzRequestScope.requireOperation(CustomerActualViewingService.READ);
        AuthzRequestScope.requireOperation(CustomerTemporaryBuyerService.READ);
        if(!isolatedHistory) throw denied();
        var month=requirePriorMonth(text,Instant.now());
        Long exact=null;
        if(!"latest".equals(version)) {
            if(version==null || !version.matches("[1-9][0-9]{0,17}")) throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.INVALID_ARGUMENT);
            exact=Long.valueOf(version);
        }
        var found=ViewingMonthReportVersions.find(jdbc,reportCompany(),AuthzRequestScope.actorId(),
                AuthzRequestScope.requireBrokerIdentity(),month.toString(),exact);
        if(found==null) throw denied();
        return found;
    }


    @Transactional(readOnly=true)
    public ReportPage monthVersions(String text,String before,int limit) {
        AuthzRequestScope.requireOperation(CustomerActualViewingService.READ);
        AuthzRequestScope.requireOperation(CustomerTemporaryBuyerService.READ);
        if(!isolatedHistory)throw denied();
        String period=requirePriorMonth(text,Instant.now()).toString();
        if(before==null || limit<1 || limit>50)throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.INVALID_ARGUMENT);
        long cursor=Long.MAX_VALUE;
        if(!before.isEmpty())try {
            if(!before.matches("[1-9][0-9]{0,18}"))throw new NumberFormatException();
            cursor=Long.parseLong(before);
        }catch(NumberFormatException invalid){throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.INVALID_ARGUMENT);}
        var rows=ViewingMonthReportVersions.page(jdbc,reportCompany(),AuthzRequestScope.actorId(),AuthzRequestScope.requireBrokerIdentity(),period,cursor,limit+1);
        var items=rows.subList(0,Math.min(rows.size(),limit));
        return new ReportPage(java.util.List.copyOf(items),rows.size()>limit?Long.toString(items.get(items.size()-1).version()):null);
    }
    public record ReportPage(java.util.List<ReportVersion> items,String nextBefore) {}

    private static YearMonth requirePriorMonth(String text,Instant now) {
        final YearMonth month;
        try { if(text==null || !text.matches("[0-9]{4}-[0-9]{2}")) throw new java.time.DateTimeException("month");month=YearMonth.parse(text); }
        catch(java.time.DateTimeException failure) {throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.INVALID_ARGUMENT);}
        if(!month.isBefore(YearMonth.from(now.atZone(BEIJING)))) throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.INVALID_ARGUMENT);
        return month;
    }

    private static long reportCompany() {
        Long company=AuthzRequestScope.businessIdentity(com.bkanent.common.authz.AuthzContract.COMPANY_IDENTITY);
        if(company==null || company<=0) throw denied();
        return company;
    }

    private static com.bkanent.common.authz.AuthzException denied() {
        return new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.PERMISSION_DENIED);
    }

    static Summary summarize(JdbcTemplate jdbc,YearMonth month,Instant asOf,long actor,long broker,Long company) {
        long first = month.atDay(1).atStartOfDay(BEIJING).toInstant().toEpochMilli();
        long next = month.plusMonths(1).atDay(1).atStartOfDay(BEIJING).toInstant().toEpochMilli();
        // 合档只记关联，直接聚合两个事实源，不从合档视图再取一份。反馈不参与事实、时间或分类。
        // 正式只认明确新枚举；临客早期虽有时序分类，但缺资格位，必须单列未判定。
        // 历史批准仅向原发生月追加可信逐套事实，不单开一套计数或报告平台。
        String additional = company == null ? "" : """
                  UNION ALL
                  SELECT c.case_id,2,CASE
                    WHEN h.counted_day_class IN ('ON_SALE_AT_CHECK','BEFORE_SIGNING_APPROVAL','SIGNING_APPROVAL_DAY','RELISTED_GAP_VIEWING') THEN 1
                    WHEN h.counted_day_class='AFTER_SIGNING_APPROVAL_DAY_ANOMALY' THEN 0
                    ELSE NULL END
                  FROM customer_viewing_history_sealed_item h
                  JOIN customer_viewing_history_case c ON c.case_id=h.case_id AND c.revision_no=h.revision_no
                  WHERE c.record_state='SEALED' AND h.company_id=? AND c.broker_actor=? AND c.broker_id=? AND h.business_month=?
                """;
        // 待审、退回和批准都排除原行程旧贡献；是否计入新月份以已封存的逐套事实为准。
        String moved = """
            AND NOT EXISTS (SELECT 1 FROM customer_viewing_history_month_correction m
                WHERE m.original_trip_id=t.trip_id AND m.original_kind='%s')
            """;
        var parameters = new java.util.ArrayList<Object>(java.util.List.of(actor,broker,first,next,actor,broker,first,next));
        if(company!=null) parameters.addAll(java.util.List.of(company,actor,broker,month.toString()));
        var totals = jdbc.queryForObject("""
                SELECT COUNT(DISTINCT CASE WHEN e.eligibility=1 AND e.source_rank=0 THEN e.trip_id END)
                     + COUNT(DISTINCT CASE WHEN e.eligibility=1 AND e.source_rank=1 THEN e.trip_id END)
                     + COUNT(DISTINCT CASE WHEN e.eligibility=1 AND e.source_rank=2 THEN e.trip_id END),
                       COUNT(CASE WHEN e.eligibility=1 THEN 1 END),
                       COUNT(CASE WHEN e.eligibility=0 THEN 1 END),
                       COUNT(CASE WHEN e.eligibility IS NULL THEN 1 END)
                FROM (
                  SELECT t.trip_id,0 AS source_rank,CASE
                    WHEN COALESCE(vt.time_basis,i.time_basis) IN ('ON_SALE_AT_CHECK','BEFORE_SIGNING_APPROVAL','SIGNING_APPROVAL_DAY','RELISTED_GAP_VIEWING')
                       AND (CASE WHEN vt.time_version IS NULL THEN i.anomaly_reason ELSE vt.anomaly_reason END) IS NULL THEN 1
                    WHEN COALESCE(vt.time_basis,i.time_basis)='AFTER_SIGNING_APPROVAL_DAY_ANOMALY'
                       AND (CASE WHEN vt.time_version IS NULL THEN i.anomaly_reason ELSE vt.anomaly_reason END) IS NOT NULL THEN 0
                    ELSE NULL END AS eligibility
                  FROM customer_actual_viewing_trip t
                  JOIN customer_actual_viewing_item i ON i.trip_id=t.trip_id
                  LEFT JOIN customer_viewing_effective_time vt ON vt.source_kind='FORMAL' AND vt.trip_id=i.trip_id AND vt.listing_id=i.listing_id
                  JOIN customer_profile p ON p.id=t.buyer_id AND p.deleted=0 AND p.profile_type='CUSTOMER'
                       AND p.broker_id=t.broker_id AND (p.owner_user_id=t.owner_user_id OR p.owner_user_id IS NULL)
                  WHERE t.owner_user_id=? AND t.broker_id=? AND COALESCE(vt.occurred_ms,i.occurred_ms)>=? AND COALESCE(vt.occurred_ms,i.occurred_ms)<?
                  %s
                  UNION ALL
                  SELECT t.trip_id,1,CASE
                    WHEN COALESCE(vt.business_count_eligible,i.business_count_eligible)=1
                       AND COALESCE(vt.time_basis,i.time_basis) IN ('ON_SALE_AT_CHECK','BEFORE_SIGNING_APPROVAL','SIGNING_APPROVAL_DAY','RELISTED_GAP_VIEWING')
                       AND (CASE WHEN vt.time_version IS NULL THEN i.anomaly_reason ELSE vt.anomaly_reason END) IS NULL THEN 1
                    WHEN COALESCE(vt.business_count_eligible,i.business_count_eligible)=0
                       AND COALESCE(vt.time_basis,i.time_basis)='AFTER_SIGNING_APPROVAL_DAY_ANOMALY'
                       AND (CASE WHEN vt.time_version IS NULL THEN i.anomaly_reason ELSE vt.anomaly_reason END) IS NOT NULL THEN 0
                    ELSE NULL END
                  FROM customer_temporary_actual_viewing_trip t
                  JOIN customer_temporary_actual_viewing_item i ON i.trip_id=t.trip_id
                  LEFT JOIN customer_viewing_effective_time vt ON vt.source_kind='TEMPORARY' AND vt.trip_id=i.trip_id AND vt.listing_id=i.listing_id
                  JOIN customer_temporary_buyer_owner o ON o.buyer_ref=t.temporary_buyer_ref
                       AND o.owner_user_id=t.owner_user_id AND o.broker_id=t.broker_id
                  WHERE t.owner_user_id=? AND t.broker_id=? AND COALESCE(vt.occurred_ms,i.occurred_ms)>=? AND COALESCE(vt.occurred_ms,i.occurred_ms)<?
                  %s
                  %s
                ) e
                """.formatted(moved.formatted("FORMAL"),moved.formatted("TEMPORARY"),additional), (r, n) -> new Summary(month.toString(), asOf, r.getLong(1), r.getLong(2), r.getLong(3), r.getLong(4)),
                parameters.toArray());
        return java.util.Objects.requireNonNull(totals);
    }

    public record ReportVersion(long version,String stage,java.util.UUID approvalCaseId,long approvalRevision,Summary summary) { }

    public record Summary(String businessMonth, Instant calculatedAt, long eligibleTrips, long eligibleListings,
                          long anomalyListings, long unclassifiedListings) {}
}
