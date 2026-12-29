package com.bkanent.listing.a2a;

import com.bkanent.common.a2a.A2aCredentialContext;
import com.bkanent.common.a2a.workflow.*;
import com.bkanent.common.authz.*;
import com.bkanent.common.listing.*;
import com.bkanent.listing.comparison.ListingComparisonService;
import com.bkanent.listing.source.ListingBuyerMatchSource;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Service;
import java.util.*;

/** 仅固定 Supervisor 显式选择的两套当前房源，使用真实 Listing 报告域。 */
@Service
public final class ListingComparisonPairService {
    public static final String ACTION="listing.comparison.create-pair";
    private final ListingBuyerMatchSource source;
    private final ListingComparisonService reports;
    private final ObjectMapper json;
    public ListingComparisonPairService(ListingBuyerMatchSource source,ListingComparisonService reports,ObjectMapper json){
        this.source=source;this.reports=reports;this.json=json;
    }
    public ObjectNode create(String session,JsonNode request){
        var lease=A2aCredentialContext.required();var ctx=lease.authorizationContext();
        if(!lease.versioned()||!"agent-service".equals(lease.verifiedCallerService())
                ||!Objects.equals(session,ctx.sessionId())||!request.path("workflowId").asText().equals(ctx.runId()))
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        if(!"compare.report.create".equals(lease.requireDelegatedOperation())||ctx.companyId()==null||ctx.companyId()<=0
                ||ctx.businessIdentities().getOrDefault("BROKER",0L)<=0)throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        lease.requireOperation(ctx.allowedOperations().contains("listing.read.all")?"listing.read.all":"listing.read");
        lease.requireOperation("compare.report.read.own");
        var input=request.path("payload");var criteria=input.path("criteria");
        MatchingHardCriteria.normalizePartial(json,criteria);
        if(!MatchingHardCriteria.missing(criteria).isEmpty())throw invalid();
        for(var region:criteria.path("regionRefs"))if(!MatchingHardCriteria.preciseRegion(region.textValue()))throw invalid();
        String projectKey=input.path("projectKey").textValue();
        if(input.has("customerId")){
            lease.requireOperation(ctx.allowedOperations().contains("customer.match.all")?"customer.match.all":"customer.match.own");
            lease.requireOperation(ctx.allowedOperations().contains("customer.read.all")?"customer.read.all":"customer.read");
            if(projectKey==null||!projectKey.matches("[0-9a-f]{64}")||MatchingDemandRuntime.reference(criteria)==null)throw invalid();
        }else if(projectKey!=null||criteria.has("provenanceRefs"))throw invalid();
        List<ListingSourceVersionRef> selected=new ArrayList<>();
        for(var row:input.path("selection")){
            var ref=row.path("listingRef");
            selected.add(new ListingSourceVersionRef(new ListingRef(ref.path("sourceSystem").asText(),ref.path("sourceId").asText()),
                row.path("expectedRevision").textValue()));
        }
        var report=reports.createPair(new ListingComparisonCreateRequest(ListingBusinessResponse.VERSION,selected,input.path("includeConclusion").asBoolean(true)),
                criteria,input.path("recommendationRef"),ref->source.comparisonCurrent(ref,criteria,projectKey));
        lease.verify();
        // 直接使用领域已存原行、卡片和确定性指标，不由工作台或模型重新计算事实。
        var result=json.createObjectNode().put("outcome","CREATED");var view=result.putObject("report");
        view.put("reportId",report.reportId()).put("rulesVersion",report.rulesVersion()).put("createdAt",report.createdAt().toString());
        view.set("cards",json.valueToTree(report.cards()));view.set("metrics",json.valueToTree(report.metrics()));
        view.set("rows",json.valueToTree(report.rows()));
        view.set("metricWinners",json.valueToTree(report.metricWinners()));view.set("freshness",json.valueToTree(
            ComparisonFreshness.now(RecommendationSelectionSource.HistoryObservation.CURRENT).wire()));
        view.set("criteria",report.criteria());view.set("recommendationRef",report.recommendationRef());
        view.put("criteriaHash",MatchingCandidateProjection.criteriaHash(report.criteria()));
        view.put("pdfDownloadPath",report.pdfDownloadPath());
        return result;
    }
    private static AuthzException invalid(){return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);}
}
