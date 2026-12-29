package com.bkanent.listing.a2a;

import com.bkanent.common.a2a.A2aCredentialContext;
import com.bkanent.common.a2a.workflow.*;
import com.bkanent.common.authz.*;
import com.bkanent.common.listing.*;
import com.bkanent.listing.source.ListingBuyerMatchSource;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Service;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** 仅准备已受权且当前在售的推荐工件；报告创建和历史读取仍是独立任务。 */
@Service
public final class ListingRecommendationService {
    public static final String ACTION="listing.recommendation.prepare";
    private static final int MAX_PAGES=100;
    private final ListingBuyerMatchSource source;
    private final ObjectMapper json;
    public ListingRecommendationService(ListingBuyerMatchSource source,ObjectMapper json){this.source=source;this.json=json;}

    public ObjectNode prepare(String session,JsonNode request) {
        var lease=A2aCredentialContext.required();
        var ctx=lease.authorizationContext();
        if(!lease.versioned()||!"agent-service".equals(lease.verifiedCallerService())
                ||!Objects.equals(session,ctx.sessionId())||!request.path("workflowId").asText().equals(ctx.runId()))
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        if(!Set.of("listing.read","listing.read.all").contains(lease.requireDelegatedOperation())
                ||ctx.companyId()==null||ctx.companyId()<=0||ctx.businessIdentities().getOrDefault("BROKER",0L)<=0)
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        var input=request.path("payload");var criteria=input.path("criteria");
        MatchingHardCriteria.normalizePartial(json,criteria);
        if(!MatchingHardCriteria.missing(criteria).isEmpty())throw invalid();
        for(var region:criteria.path("regionRefs"))if(!MatchingHardCriteria.preciseRegion(region.textValue()))throw invalid();
        List<JsonNode> ordered;
        if(input.has("customerId")){
            ordered=formal(input,criteria,lease);
        }else{
            if(input.has("customerMatchSource")||criteria.has("provenanceRefs"))throw invalid();
            ordered=MatchingCandidateProjection.rank(json,temporary(criteria),criteria);
        }
        MatchingCandidateProjection.requireRanked(criteria,json.valueToTree(ordered));
        lease.verify();
        String id="rec-"+UUID.nameUUIDFromBytes(("recommendation:"+ctx.companyId()+":"+ctx.actorId()+":"
                +ctx.sessionId()+":"+ctx.runId()+":"+request.path("idempotencyKey").asText()+":"+MatchingCandidateProjection.criteriaHash(input))
                .getBytes(StandardCharsets.UTF_8));
        var result=json.createObjectNode().put("outcome",ordered.isEmpty()?"NO_CANDIDATES":"READY")
                .put("criteriaHash",MatchingCandidateProjection.criteriaHash(criteria));
        result.putObject("recommendationRef").put("artifactId",id).put("version",1);
        result.set("criteria",criteria.deepCopy());result.set("candidates",json.valueToTree(ordered));
        if(ordered.isEmpty())result.put("notice","本次已核实有权在售房源，无符合硬条件的候选。");
        return result;
    }

    private List<JsonNode> formal(JsonNode input,JsonNode criteria,A2aCredentialContext.Lease lease) {
        var ctx=lease.authorizationContext();
        lease.requireOperation(ctx.allowedOperations().contains("customer.match.all")?"customer.match.all":"customer.match.own");
        lease.requireOperation(ctx.allowedOperations().contains("customer.read.all")?"customer.read.all":"customer.read");
        // 仅受签 Supervisor 从真实 Customer 当前匹配成功回执构造此字段；不把自报客户号、条件当业务来源。
        var verified=input.path("customerMatchSource");var match=verified.path("match");
        if(!ctx.runId().equals(verified.path("runId").textValue())
                ||!ctx.sessionId().equals(verified.path("sessionId").textValue())
                ||!verified.path("projectRelation").isObject()
                ||!input.path("customerId").equals(match.path("customerId"))
                ||!criteria.equals(match.path("effectiveCriteria"))
                ||!MatchingCandidateProjection.criteriaHash(criteria).equals(match.path("demandHash").textValue())
                ||!match.path("matchRecordId").asText().matches("match-[a-f0-9-]{36}"))
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        // 正式来源必须确实是原匹配运行态，不能仅给一个历史档案ID。
        if(MatchingDemandRuntime.reference(criteria)==null)throw invalid();
        var matches=match.path("matches");
        MatchingCandidateProjection.requireRanked(criteria,matches);
        var result=new ArrayList<JsonNode>();
        for(var item:matches){
            var ref=item.path("listingRef");
            var actual=source.recommendationCurrent(new ListingRef(ref.path("sourceSystem").asText(),ref.path("sourceId").asText()),criteria);
            var fresh=MatchingCandidateProjection.rankedItem(json,actual,criteria);
            // 观察时间之外的实际事实、版本、理由必须与原受权项目回执相同；变化即停止，不替换别的房源。
            fresh.set("observedAt",item.get("observedAt"));
            if(!fresh.equals(item))throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            result.add(item.deepCopy());
        }
        lease.verify();
        return List.copyOf(result);
    }

    private List<ListingSourceSnapshot> temporary(JsonNode criteria) {
        String budget=criteria.path("budgetUpperYuan").textValue();var layout=criteria.path("exactLayout");
        Integer bedrooms=layout.has("bedrooms")?layout.path("bedrooms").intValue():null;
        Integer living=layout.has("livingRooms")?layout.path("livingRooms").intValue():null;
        List<ListingSourceSnapshot> verified=new ArrayList<>();Set<ListingRef> seen=new HashSet<>();int pages=0;
        for(var regionNode:criteria.path("regionRefs")){
            String region=regionNode.textValue(),cursor=null;Set<String> cursors=new HashSet<>();
            List<ListingSourceSnapshot> rows=new ArrayList<>();
            do{
                if(++pages>MAX_PAGES)throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
                var page=source.recommendationRead(new ListingBuyerMatchRead.Query(region,budget,cursor,bedrooms,living,List.of()));
                for(var item:page.items()){
                    if(item.status()!=ListingSourceStatus.CURRENT||!seen.add(item.listingRef()))throw invalid();
                    MatchingCandidateProjection.requireHard(item.snapshot(),region,criteria);rows.add(item.snapshot());
                }
                cursor=page.nextCursor();
                if(cursor!=null&&!cursors.add(cursor))throw invalid();
            }while(cursor!=null);
            // 全部候选按原实际版本与内容摘要复查，软偏好排序最后取十套。
            for(int i=0;i<rows.size();i+=ListingBuyerMatchRead.MAX_RECHECK){
                var batch=rows.subList(i,Math.min(rows.size(),i+ListingBuyerMatchRead.MAX_RECHECK));
                var refs=batch.stream().map(s->new ListingBuyerMatchRead.Expected(s.listingRef(),s.revision(),s.contentHash())).toList();
                var check=source.recommendationRead(new ListingBuyerMatchRead.Query(region,budget,null,bedrooms,living,refs));
                if(check.nextCursor()!=null||check.items().size()!=batch.size())throw invalid();
                for(int j=0;j<batch.size();j++){
                    var expected=batch.get(j);var item=check.items().get(j);
                    if(!expected.listingRef().equals(item.listingRef()))throw invalid();
                    if(item.status()==ListingSourceStatus.NOT_ACCESSIBLE||item.status()==ListingSourceStatus.STALE)continue;
                    if(item.status()!=ListingSourceStatus.CURRENT||!expected.revision().equals(item.snapshot().revision())
                            ||!expected.contentHash().equals(item.snapshot().contentHash()))throw invalid();
                    MatchingCandidateProjection.requireHard(item.snapshot(),region,criteria);verified.add(item.snapshot());
                }
            }
        }
        return List.copyOf(verified);
    }
    private static AuthzException invalid(){return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);}
}
