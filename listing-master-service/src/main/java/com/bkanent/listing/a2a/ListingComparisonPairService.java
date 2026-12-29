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
    public static final String ACTION="listing.comparison.create-pair", REGENERATE="listing.comparison.regenerate", READ="listing.comparison.read";
    private final ListingBuyerMatchSource source;
    private final ListingComparisonService reports;
    private final ObjectMapper json;
    public ListingComparisonPairService(ListingBuyerMatchSource source,ListingComparisonService reports,ObjectMapper json){
        this.source=source;this.reports=reports;this.json=json;
    }
    public ObjectNode create(String session,JsonNode request){
        var lease=requireOperation(session,request);var ctx=lease.authorizationContext();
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
        lease.verify();return view("CREATED",report);
    }

    /** 重新生成只接受原报告编号与可信当前条件，房源身份始终由领域原报告确定。 */
    public ObjectNode regenerate(String session,JsonNode request){
        var lease=requireOperation(session,request);var ctx=lease.authorizationContext();
        var input=request.path("payload");var criteria=input.path("criteria");
        MatchingHardCriteria.normalizePartial(json,criteria);
        if(!MatchingHardCriteria.missing(criteria).isEmpty())throw invalid();
        for(var region:criteria.path("regionRefs"))if(!MatchingHardCriteria.preciseRegion(region.textValue()))throw invalid();
        String projectKey=input.path("projectKey").textValue();
        if(input.has("customerId")){
            lease.requireOperation(ctx.allowedOperations().contains("customer.match.all")?"customer.match.all":"customer.match.own");
            lease.requireOperation(ctx.allowedOperations().contains("customer.read.all")?"customer.read.all":"customer.read");
            if(projectKey==null||!projectKey.matches("[a-f0-9]{64}")||criteria.path("provenanceRefs").size()!=1
                    ||!criteria.at("/provenanceRefs/0").asText().matches("formal-demand:[1-9][0-9]{0,18}:[a-f0-9]{64}"))throw invalid();
        }else if(projectKey!=null||criteria.has("provenanceRefs"))throw invalid();
        String previous=input.path("reportId").textValue();
        try{
            String inputHash=MatchingCandidateProjection.criteriaHash(input);
            var report=reports.regeneratePair(previous,request.path("idempotencyKey").textValue(),inputHash,criteria,
                ref->source.comparisonRegenerationCurrent(ref,criteria,projectKey));
            lease.verify();return view("REGENERATED",report);
        }catch(com.bkanent.listing.comparison.ListingComparisonException unavailable){
            if(!Set.of("SOURCE_OFF_SALE","CONDITIONS_NOT_MET").contains(unavailable.code()))throw unavailable;
            lease.verify();
            return json.createObjectNode().put("outcome","REGENERATION_UNAVAILABLE").put("reportId",previous)
                .put("reason",unavailable.code()).put("notice","SOURCE_OFF_SALE".equals(unavailable.code())?
                    "原房源已不在售，无法重新生成；请另起对比。":"原房源不符合本次有效硬条件，无法重新生成；请另起对比。");
        }
    }

    /** 官方历史读取以独立本人读权委派，不要求创建或推荐权限。 */
    public ObjectNode read(String session,JsonNode request){
        var lease=A2aCredentialContext.required();var ctx=lease.authorizationContext();
        if(!lease.versioned()||!"agent-service".equals(lease.verifiedCallerService())
                ||!Objects.equals(session,ctx.sessionId())||!request.path("workflowId").asText().equals(ctx.runId()))
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        if(!"compare.report.read.own".equals(lease.requireDelegatedOperation()))
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        var report=reports.getOwned(request.at("/payload/reportId").textValue());
        lease.verify();
        // getOwned 已核本人和原历史来源、剥离正式客户私有运行态条件。
        return reportView(report);
    }

    private com.bkanent.common.a2a.A2aCredentialContext.Lease requireOperation(String session,JsonNode request){
        var lease=A2aCredentialContext.required();var ctx=lease.authorizationContext();
        if(!lease.versioned()||!"agent-service".equals(lease.verifiedCallerService())
                ||!Objects.equals(session,ctx.sessionId())||!request.path("workflowId").asText().equals(ctx.runId()))
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        if(!"compare.report.create".equals(lease.requireDelegatedOperation())||ctx.companyId()==null||ctx.companyId()<=0
                ||ctx.businessIdentities().getOrDefault("BROKER",0L)<=0)throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        lease.requireOperation(ctx.allowedOperations().contains("listing.read.all")?"listing.read.all":"listing.read");
        lease.requireOperation("compare.report.read.own");
        return lease;
    }

    private ObjectNode view(String outcome,com.bkanent.listing.comparison.model.ListingComparisonReportResponse report){
        // 新旧报告均直接使用领域已存原行、卡片和确定性指标，不由工作台或模型重算事实。
        return json.createObjectNode().put("outcome",outcome).set("report",reportView(report));
    }
    private ObjectNode reportView(com.bkanent.listing.comparison.model.ListingComparisonReportResponse report){
        var view=json.createObjectNode();
        view.put("reportId",report.reportId()).put("rulesVersion",report.rulesVersion()).put("createdAt",report.createdAt().toString());
        if(report.previousReportId()!=null)view.put("previousReportId",report.previousReportId());
        view.set("cards",json.valueToTree(report.cards()));view.set("metrics",json.valueToTree(report.metrics()));
        view.set("rows",json.valueToTree(report.rows()));view.set("metricWinners",json.valueToTree(report.metricWinners()));
        var freshness=report.freshness()==null?ComparisonFreshness.now(RecommendationSelectionSource.HistoryObservation.CURRENT):report.freshness();
        view.set("freshness",json.valueToTree(freshness.wire()));
        if(report.criteria()!=null){view.set("criteria",report.criteria());view.put("criteriaHash",MatchingCandidateProjection.criteriaHash(report.criteria()));}
        if(report.recommendationRef()!=null)view.set("recommendationRef",report.recommendationRef());
        if(report.pdfDownloadPath()!=null)view.put("pdfDownloadPath",report.pdfDownloadPath());
        return view;
    }
    private static AuthzException invalid(){return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);}
}
