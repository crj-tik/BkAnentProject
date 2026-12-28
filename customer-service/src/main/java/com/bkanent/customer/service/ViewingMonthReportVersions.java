package com.bkanent.customer.service;

import com.bkanent.customer.service.CustomerOwnViewingMonthService.ReportVersion;
import com.bkanent.customer.service.CustomerOwnViewingMonthService.Summary;
import java.time.Instant;
import java.time.YearMonth;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 正式历史审批只保留同一份本人月汇总的版本，不产生第二套统计。 */
final class ViewingMonthReportVersions {
    private ViewingMonthReportVersions() { }

    static void publish(JdbcTemplate jdbc,long company,long actor,long broker,String period,UUID caseId,long approval,long ms,Summary before,long added,long anomalies) {
        if(!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.hasResource(jdbc.getDataSource()) || before==null || added+anomalies<=0)
            throw new IllegalStateException("月报留存必须随本案批准同事务");
        var after=CustomerOwnViewingMonthService.summarize(jdbc,YearMonth.parse(period),Instant.ofEpochMilli(ms),actor,broker,company);
        // 报告前后均取同一事务的真实聚合；纯异常只增异常数，混合行程仅增加一趟有效实看。
        if(!period.equals(before.businessMonth()) || after.eligibleTrips()!=before.eligibleTrips()+(added>0?1:0)
                || after.eligibleListings()!=before.eligibleListings()+added
                || after.anomalyListings()!=before.anomalyListings()+anomalies
                || after.unclassifiedListings()!=before.unclassifiedListings()) throw new IllegalStateException("批准后月汇总缺确切来源");
        var tail=find(jdbc,company,actor,broker,period,null);
        long version=tail==null?0:tail.version();
        if(tail==null || !sameCounts(tail.summary(),before)) {
            version=Math.incrementExact(version);
            append(jdbc,company,actor,broker,version,caseId,approval,"BEFORE",before);
        }
        append(jdbc,company,actor,broker,Math.incrementExact(version),caseId,approval,"AFTER",after);
    }

    private static boolean sameCounts(Summary a,Summary b) {
        return a.eligibleTrips()==b.eligibleTrips() && a.eligibleListings()==b.eligibleListings()
                && a.anomalyListings()==b.anomalyListings() && a.unclassifiedListings()==b.unclassifiedListings();
    }

    private static void append(JdbcTemplate jdbc,long company,long actor,long broker,long version,UUID id,long approval,String stage,Summary s) {
        int changed=jdbc.update("""
            INSERT INTO customer_viewing_history_month_report_version(company_id,actor_id,broker_id,business_month,report_version,
                source_case_id,approval_revision,report_stage,calculated_ms,eligible_trips,eligible_listings,anomaly_listings,unclassified_listings)
            VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)
            """,company,actor,broker,s.businessMonth(),version,id.toString(),approval,stage,s.calculatedAt().toEpochMilli(),
                s.eligibleTrips(),s.eligibleListings(),s.anomalyListings(),s.unclassifiedListings());
        if(changed!=1) throw new IllegalStateException("月报版本未落账");
    }

    static java.util.List<ReportVersion> page(JdbcTemplate jdbc,long company,long actor,long broker,String period,long before,int limit) {
        return jdbc.query("""
           SELECT report_version,report_stage,source_case_id,approval_revision,calculated_ms,
                  eligible_trips,eligible_listings,anomaly_listings,unclassified_listings
           FROM customer_viewing_history_month_report_version
           WHERE company_id=? AND actor_id=? AND broker_id=? AND business_month=? AND report_version<?
           ORDER BY report_version DESC LIMIT ?
           """,(r,n)->new ReportVersion(r.getLong(1),r.getString(2),UUID.fromString(r.getString(3)),r.getLong(4),
                new Summary(period,Instant.ofEpochMilli(r.getLong(5)),r.getLong(6),r.getLong(7),r.getLong(8),r.getLong(9))),
                company,actor,broker,period,before,limit);
    }

    static ReportVersion find(JdbcTemplate jdbc,long company,long actor,long broker,String period,Long exact) {
        String projection="""
                SELECT report_version,report_stage,source_case_id,approval_revision,calculated_ms,
                       eligible_trips,eligible_listings,anomaly_listings,unclassified_listings
                FROM customer_viewing_history_month_report_version
                WHERE company_id=? AND actor_id=? AND broker_id=? AND business_month=?
                """;
        var list=jdbc.query(projection+(exact==null?" ORDER BY report_version DESC LIMIT 1":" AND report_version=?"),
                (r,n)->new ReportVersion(r.getLong(1),r.getString(2),UUID.fromString(r.getString(3)),r.getLong(4),
                        new Summary(period,Instant.ofEpochMilli(r.getLong(5)),r.getLong(6),r.getLong(7),r.getLong(8),r.getLong(9))),
                exact==null?new Object[]{company,actor,broker,period}:new Object[]{company,actor,broker,period,exact});
        if(list.size()>1) throw new IllegalStateException("月报版本不唯一");
        return list.isEmpty()?null:list.get(0);
    }
}
