package com.bkanent.agent.orchestration;

import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.agent.client.SupervisedWorkflowTransport;
import com.bkanent.common.a2a.workflow.*;
import com.bkanent.common.agent.AgentTaskInvokeResponse;
import com.bkanent.common.authz.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Component;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;

/** 同一真实推荐动作的两个输入入口：临时条件、已验签当前项目匹配回执。 */
@Component
public final class SupervisorRecommendationService {
    public static final String ACTION="listing.recommendation.prepare",TYPE="listing.recommendation";
    private final SupervisedWorkflowTransport transport;
    private final ObjectMapper json;
    private final WorkflowContractRegistry contracts=new WorkflowContractRegistry();
    public SupervisorRecommendationService(SupervisedWorkflowTransport transport,ObjectMapper json){
        this.transport=transport;this.json=json;
    }

    void validateTemporary(JsonNode criteria) {
        if(criteria==null||!criteria.isObject()||criteria.has("provenanceRefs"))throw invalid();
        var payload=json.createObjectNode();payload.set("criteria",criteria);
        contracts.validateRequest("listing-agent",ACTION,"1.0",envelope("validate","validate",payload));
        MatchingHardCriteria.normalizePartial(json,criteria);
    }
    AgentTaskInvokeResponse temporary(JsonNode criteria,String run,String session,String call,String actor,String trace){
        validateTemporary(criteria);require(run,session,actor);
        var input=json.createObjectNode();input.set("criteria",MatchingHardCriteria.normalizePartial(json,criteria));
        var result=exchange(run,session,call,input);
        return artifact(session,trace,result);
    }
    /** 不接受模型自报来源。仅由固定 Customer 当前工作在得到真实已核实回执后调用。 */
    ObjectNode formal(ToolLoopState state,JsonNode customerRequest,JsonNode result){
        require(state.runId,state.sessionId,state.userId);
        contracts.validateResponse("customer-agent",WorkflowContractRegistry.CUSTOMER_MATCH_ACTION,"1.0",customerRequest,result);
        var body=customerRequest.path("payload");var match=result.path("payload");
        if(!"SUCCEEDED".equals(result.path("status").textValue())||!body.path("projectRelation").isObject()
                ||!body.path("customerId").equals(match.path("customerId"))
                ||!state.runId.equals(result.path("workflowId").textValue()))throw invalid();
        var criteria=match.path("effectiveCriteria");
        var ref=MatchingDemandRuntime.reference(criteria);
        if(ref==null)throw invalid();
        var input=json.createObjectNode();input.set("customerId",match.get("customerId"));
        input.set("criteria",criteria);
        var source=input.putObject("customerMatchSource").put("runId",state.runId).put("sessionId",state.sessionId);
        source.set("projectRelation",body.get("projectRelation"));source.set("match",match);
        var prepared=exchange(state.runId,state.sessionId,"formal-customer-match",input);
        if(!match.path("matches").equals(prepared.path("candidates"))
                ||!match.path("demandHash").equals(prepared.path("criteriaHash")))throw invalid();
        // 客户私有条件与逐套事实只留在 Customer 原账；通用工件保存受权读取所需的精确引用。
        var projection=json.createObjectNode().put("contentType",TYPE).put("outcome",prepared.path("outcome").asText())
                .put("criteriaHash",prepared.path("criteriaHash").asText()).put("candidateCount",prepared.path("candidates").size());
        projection.set("recommendationRef",prepared.get("recommendationRef"));
        var pointer=projection.putObject("customerMatchSource").put("runId",state.runId).put("sessionId",state.sessionId)
                .put("recordId",match.path("matchRecordId").textValue()).put("customerId",match.path("customerId").textValue());
        pointer.set("projectRelation",body.get("projectRelation"));
        return projection;
    }
    static final String READ="listing.comparison.read";
    void validateRead(JsonNode reportId){
        if(reportId==null||!reportId.isTextual())throw invalid();
        var payload=json.createObjectNode().put("reportId",reportId.textValue());
        contracts.validateRequest("listing-agent",READ,"1.0",envelope("validate","validate",payload).put("action",READ));
    }
    JsonNode readReport(JsonNode reportId,String run,String session,String call,String actor){
        validateRead(reportId);
        var entry=AgentAuthorizationScope.current();
        if(entry==null)throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        entry.requireRunAssociation();entry.requireActor(actor);
        var ctx=entry.session().context();
        if(!run.equals(ctx.runId())||!session.equals(ctx.sessionId()))throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        var envelope=envelope(run,call,json.createObjectNode().put("reportId",reportId.textValue())).put("action",READ);
        var response=transport.exchangeListingComparisonRead(id(run,call,"history-task"),session,envelope);
        contracts.validateResponse("listing-agent",READ,"1.0",envelope,response);
        if(!"SUCCEEDED".equals(response.path("status").textValue())){
            AuthzErrorCode failure;
            try{failure=AuthzErrorCode.valueOf(response.at("/payload/code").asText());}
            catch(IllegalArgumentException e){failure=AuthzErrorCode.AUTHORIZATION_UNAVAILABLE;}
            throw new AuthzException(failure);
        }
        // 只读返回受权的 Listing 原报告视图，不写入新的领域报告或推导 Customer 条件。
        return response.path("payload");
    }

    private JsonNode exchange(String run,String session,String call,ObjectNode payload){
        var envelope=envelope(run,call,payload);
        var response=transport.exchangeListingRecommendation(id(run,call,"task"),session,envelope);
        contracts.validateResponse("listing-agent",ACTION,"1.0",envelope,response);
        if(!"SUCCEEDED".equals(response.path("status").textValue()))throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        var result=response.path("payload");
        if(!MatchingCandidateProjection.criteriaHash(result.path("criteria")).equals(result.path("criteriaHash").textValue()))throw invalid();
        MatchingCandidateProjection.requireRanked(result.path("criteria"),result.path("candidates"));
        return result;
    }
    AgentTaskInvokeResponse artifact(String session,String trace,JsonNode prepared){
        var content=(ObjectNode)prepared.deepCopy();content.put("contentType",TYPE);
        String ref=content.at("/recommendationRef/artifactId").textValue();
        if(ref==null||!ref.matches("rec-[a-f0-9-]{36}"))throw invalid();
        return new AgentTaskInvokeResponse(session,ref,"listing-agent","COMPLETED",
                json.convertValue(content,new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){}),
                List.of(),List.of(),"已保存本次推荐来源与顺序，可在当前工作查看。",trace);
    }
    private ObjectNode envelope(String run,String call,ObjectNode payload){
        String message=id(run,call,"message");
        return json.createObjectNode().put("schemaVersion","1.0").put("kind","REQUEST")
                .put("messageId",message).put("workflowId",run).put("sourceAgent","supervisor").put("targetAgent","listing-agent")
                .put("action",ACTION).put("contractVersion","1.0").put("sentAt",Instant.now().toString())
                .put("idempotencyKey",message).set("payload",payload);
    }
    private static String id(String run,String call,String type){
        return UUID.nameUUIDFromBytes(("recommendation:"+run+":"+call+":"+type).getBytes(StandardCharsets.UTF_8)).toString();
    }
    private static void require(String run,String session,String actor){
        var entry=AgentAuthorizationScope.current();
        if(entry==null)throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        entry.requireRunAssociation();entry.requireActor(actor);
        var context=entry.session().context();
        if(!run.equals(context.runId())||!session.equals(context.sessionId())
                ||context.companyId()==null||context.businessIdentities().getOrDefault("BROKER",0L)<=0)
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        entry.session().requirePermission(context.allowedOperations().contains("listing.read.all")?"listing.read.all":"listing.read");
    }
    private static IllegalArgumentException invalid(){return new IllegalArgumentException("INVALID_RECOMMENDATION_SOURCE");}
}
