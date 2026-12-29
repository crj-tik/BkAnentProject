package com.bkanent.businessreview.service;
import com.bkanent.business.sales.SalesReportModel;
import com.bkanent.business.sales.SalesReportRepository;
import com.bkanent.businessreview.domain.ReviewDependencyException;
import com.bkanent.businessreview.security.ReviewListingSourceAccess;
import com.bkanent.common.authz.*;
import com.bkanent.common.sales.SalesReportPeriodProof;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/** 独立只读来源核验；不改变原复盘创建、原月报有效口径、原行动及任何领域写账。 */
@Service
public final class ReviewListingSourceVerification {
    private final SalesReportRepository reports;
    private final ReviewListingSourceAccess access;
    @Autowired public ReviewListingSourceVerification(SalesReportRepository reports,ObjectProvider<ReviewListingSourceAccess> access){
        this(reports,access.getIfAvailable());
    }
    public ReviewListingSourceVerification(SalesReportRepository reports,ReviewListingSourceAccess access){this.reports=reports;this.access=access;}
    public record Verification(String sourceKind,String status,String month,long periodStartMs,long periodEndMs,List<String> factTypes,
            int sourceContractVersion,int salesFactsVersion,int reportRuleVersion,String companyId,String storeOrgId,String storeBusinessId,
            String reportId,long reportVersion,String reportDigest,
            String sourceRef,String sourceVersion,String sourceDigest,Integer matchedFactCount,List<String> unknownReasons,
            @com.fasterxml.jackson.annotation.JsonFormat(shape=com.fasterxml.jackson.annotation.JsonFormat.Shape.STRING) Instant observedAt,
            Boolean reportMatches,boolean verificationOnly){
        public Verification{factTypes=List.copyOf(factTypes);unknownReasons=List.copyOf(unknownReasons);}
    }
    public Verification verify(ReviewListingSourceScope.Target target){
        if(access==null)throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        var scope=access.authorize(target);
        var key=key(scope);
        var prior=requireCurrentReport(key,target);
        var summary=access.read(scope); // 实际Listing只读脱敏摘要，不读源明细或登记投影。
        var current=requireCurrentReport(key,target);
        if(!prior.equals(current))throw changed();
        access.requireCurrent(scope);
        if(target.recheck()&&(!target.sourceRef().equals(summary.sourceRef())||!target.sourceVersion().equals(summary.sourceVersion())
                ||!target.sourceDigest().equals(summary.sourceDigest())))throw changed();
        // 以已确认原月版本及现行同一贡献摘要为准；与raw source水位不混用。
        if(!target.reportDigest().equals(summary.sourceDigest()))throw changed();
        boolean known=summary.unknownReasons().isEmpty();
        String status=!known?"UNKNOWN":summary.matchedFactCount()==0?"EMPTY":"CURRENT";
        return new Verification("LISTING_SALES_ORIGIN_MONTH",status,target.month(),summary.periodStartMs(),summary.periodEndMs(),summary.factTypes(),
                summary.contractVersion(),summary.salesFactsVersion(),summary.reportRuleVersion(),Long.toString(scope.company()),Long.toString(scope.storeOrg()),Long.toString(scope.storeBusiness()),
                target.reportId(),target.reportVersion(),target.reportDigest(),summary.sourceRef(),
                summary.sourceVersion(),summary.sourceDigest(),summary.matchedFactCount(),summary.unknownReasons(),Instant.ofEpochMilli(summary.observedAtMs()),
                known?Boolean.TRUE:null,true);
    }
    private static SalesReportModel.Key key(ReviewListingSourceScope.Receipt scope){
        String raw=String.join("|","sales-report-v1",scope.target().month(),"STORE",Long.toString(scope.company()),Long.toString(scope.storeOrg()),
                Long.toString(scope.storeOrg()),Long.toString(scope.storeBusiness()));
        return new SalesReportModel.Key(SalesReportModel.hash(raw),scope.target().month(),"STORE",scope.company(),scope.storeOrg(),scope.storeOrg(),scope.storeBusiness());
    }
    private SalesReportModel.Snapshot requireCurrentReport(SalesReportModel.Key key,ReviewListingSourceScope.Target target){
        var original=reports.version(key,target.reportVersion());
        if(original==null||!target.reportId().equals(original.reportId())||!target.reportDigest().equals(original.factWatermark())
                ||!"STORE".equals(original.scope())||!Long.toString(key.storeOrg()).equals(original.scopeRef())||!target.month().equals(original.month()))
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        var head=reports.latest(key);
        if(head==null||!original.equals(head.snapshot())||original.ruleVersion()!=SalesReportPeriodProof.RULE_VERSION)throw changed();
        return original;
    }
    private static ReviewDependencyException changed(){return new ReviewDependencyException("SOURCE_VERSION_CONFLICT","Exact source or report version changed");}
}
