package com.bkanent.businessreview.domain;

import com.bkanent.business.sales.SalesReportModel;
import com.bkanent.business.sales.SalesReportRepository;
import com.bkanent.businessreview.security.TrustedStoreScopePort.StoreScope;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.SalesReportScopeReceipt;
import org.springframework.stereotype.Component;
import java.time.*;
import java.util.*;
import java.util.function.Function;
import static com.bkanent.businessreview.domain.ReviewDomain.*;

/** 唯一正式复盘来源：已独立授权生成的同域本店正式月报版本，不借用报表跨域短票。 */
@Component
public class FormalReviewSource {
    private final SalesReportRepository reports;
    public FormalReviewSource(SalesReportRepository reports) { this.reports=reports; }

    private SalesReportModel.Key key(StoreScope scope,String month) {
        if(scope.companyId()==null||scope.storeOrgId()==null||!scope.operations().contains(SalesReportScopeReceipt.STORE))
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        try { if(month==null||!month.matches("[1-9][0-9]{3}-(0[1-9]|1[0-2])"))throw new IllegalArgumentException(); YearMonth.parse(month); }
        catch(RuntimeException e){throw new ReviewDependencyException("INVALID_ARGUMENT","Invalid report month");}
        String raw=String.join("|","sales-report-v1",month,"STORE",scope.companyId().toString(),scope.storeOrgId().toString(),
                scope.storeOrgId().toString(),Long.toString(scope.storeId()));
        return new SalesReportModel.Key(SalesReportModel.hash(raw),month,"STORE",scope.companyId(),scope.storeOrgId(),scope.storeOrgId(),scope.storeId());
    }
    public SalesReportModel.Snapshot latest(StoreScope scope,String month) {
        var key=key(scope,month);
        var stored=reports.latest(key);
        if(stored==null)throw new ReviewDependencyException("REVIEW_REPORT_REQUIRED","No published authorized store report");
        var report=validate(scope,month,stored.snapshot());
        if(report.ruleVersion()!=SalesReportModel.RULE_VERSION)
            throw new ReviewDependencyException("REVIEW_REPORT_REQUIRED","Current report rule requires authorized refresh");
        return report;
    }
    public boolean current(StoreScope scope, ReviewMatter matter) {
        var key=key(scope,matter.month());
        var head=reports.latest(key);
        if(head==null)return false;
        var report=validate(scope,matter.month(),head.snapshot());
        // 旧报告与复盘诊断留存原事实，当前有效方案不得再使用未刷新旧毛额。
        return report.ruleVersion()==SalesReportModel.RULE_VERSION&&matches(matter,report);
    }
    public <T> T withExact(StoreScope scope,String month,String reportId,long version,Function<ReviewDataset,T> work) {
        if(reportId==null||!reportId.matches("[a-f0-9-]{36}")||version<1)
            throw new ReviewDependencyException("INVALID_ARGUMENT","Exact report reference required");
        var key=key(scope,month);
        if(reports.latest(key)==null)throw new ReviewDependencyException("REVIEW_REPORT_REQUIRED","No published authorized store report");
        // 同报告头锁与3.2发布串行，防旧报告计划在新版本提交后生效；只读同域报告、不发起远程请求。
        return reports.lockExisting(key,()->{
            var stored=reports.latest(key);
            if(stored==null)throw conflict();
            var report=validate(scope,month,stored.snapshot());
            if(report.ruleVersion()!=SalesReportModel.RULE_VERSION||!reportId.equals(report.reportId())||version!=report.version())throw conflict();
            return work.apply(dataset(report));
        });
    }
    public <T> T withCurrent(StoreScope scope,ReviewMatter matter,Function<ReviewDataset,T> work) {
        return withExact(scope,matter.month(),matter.reportId(),matter.reportVersion(),dataset->{
            if(matter.evidence().size()!=1||!Objects.equals(matter.evidence().get(0).source().contentHash(),dataset.facts().get(0).source().contentHash()))
                throw conflict();
            return work.apply(dataset);
        });
    }
    private static SalesReportModel.Snapshot validate(StoreScope scope,String month,SalesReportModel.Snapshot report) {
        if(!"STORE".equals(report.scope())||!Long.toString(scope.storeOrgId()).equals(report.scopeRef())
                ||!month.equals(report.month())||report.version()<1||report.ruleVersion()<1||report.calculatedAt()==null
                ||report.factWatermark()==null||!report.factWatermark().matches("[a-f0-9]{64}")||report.metrics()==null)
            throw new ReviewDependencyException("SOURCE_ACCESS_DENIED","Untrusted report scope or fact");
        return report;
    }
    private static boolean matches(ReviewMatter matter,SalesReportModel.Snapshot report) {
        return matter.reportId().equals(report.reportId())&&matter.reportVersion()==report.version()
                &&matter.evidence().size()==1&&report.factWatermark().equals(matter.evidence().get(0).source().contentHash());
    }
    public ReviewDataset dataset(SalesReportModel.Snapshot report) {
        if(report.ruleVersion()!=SalesReportModel.RULE_VERSION)throw conflict();
        ZoneId zone=ZoneId.of("Asia/Shanghai");YearMonth month=YearMonth.parse(report.month());
        var start=month.atDay(1).atStartOfDay(zone).toInstant(); var end=month.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant();
        String dataset="sales-report-v1:"+report.month()+":"+report.reportId()+":"+report.version();
        var metrics=report.metrics();
        var attrs=new LinkedHashMap<String,String>();
        attrs.put("signedCount",known(metrics.signedCount())); attrs.put("signedAmountYuan",known(metrics.signedAmountYuan()));
        attrs.put("completedCount",known(metrics.completedCount()));attrs.put("confirmedCommissionYuan",known(metrics.confirmedCommissionYuan()));
        attrs.put("grossConfirmedCommissionYuan",known(metrics.grossConfirmedCommissionYuan()));
        attrs.put("confirmedRefundYuan",known(metrics.confirmedRefundYuan()));
        attrs.put("netConfirmedCommissionYuan",known(metrics.netConfirmedCommissionYuan()));
        attrs.put("ruleVersion",Integer.toString(report.ruleVersion()));attrs.put("month",report.month());
        attrs.put("unknownReasons",String.join(";",report.unknownReasons()));attrs.put("directViewingSource","NOT_CONNECTED");
        attrs.put("directInterviewSource","NOT_CONNECTED");attrs.put("sourceKind","PUBLISHED_AUTHORIZED_STORE_REPORT");
        var ref=new SourceReference("platform-sales-report",report.reportId(),Long.toString(report.version()),report.calculatedAt(),
                null,DataMode.REAL,dataset,"CURRENT",report.factWatermark());
        String summary="本店正式月报 "+report.month()+"：签约套数 "+attrs.get("signedCount")+"，签约总价（元） "+attrs.get("signedAmountYuan")
                +"，完成套数 "+attrs.get("completedCount")+"，原已确认佣金（元） "+attrs.get("grossConfirmedCommissionYuan")
                +"，已确认实际退款（元） "+attrs.get("confirmedRefundYuan")+"，确认净佣金（元） "+attrs.get("netConfirmedCommissionYuan")
                +"；统计时间 "+report.calculatedAt()+"。";
        return new ReviewDataset(dataset,DataMode.REAL,report.calculatedAt(),start,end,zone,
                List.of(new ReviewFact(FactKind.SALES_REPORT,ref,summary,null,false,attrs)));
    }
    private static String known(Object value){return value==null?"UNKNOWN":value.toString();}
    private static ReviewDependencyException conflict(){return new ReviewDependencyException("SOURCE_VERSION_CONFLICT","Published report version changed");}
}
