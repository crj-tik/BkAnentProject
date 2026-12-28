package com.bkanent.customer.a2a;

import com.bkanent.common.a2a.A2aCredentialContext;
import com.bkanent.common.a2a.A2aInputException;
import com.bkanent.common.a2a.A2aTerminalAction;
import com.bkanent.common.a2a.workflow.WorkflowContractRegistry;
import com.bkanent.common.a2a.workflow.MatchingHardCriteria;
import com.bkanent.common.a2a.workflow.MatchingDemandRuntime;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.rag.RagException;
import com.bkanent.customer.service.CustomerManagementService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.a2a.server.agentexecution.RequestContext;
import io.a2a.spec.DataPart;
import io.a2a.spec.Message;
import java.time.Instant;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/** 房客匹配的确定性动作入口；现行 GET 仍保留原响应，绝不把旧评分列表伪装为完整匹配结果。 */
@Component
public final class CustomerMatchingWorkflowHandler implements A2aTerminalAction {
    public static final String AGENT="customer-agent";
    public static final String ACTION=WorkflowContractRegistry.CUSTOMER_MATCH_ACTION;
    private static final String VERSION="1.0";
    private final CustomerManagementService management;
    private final ObjectMapper json;
    private final ObjectProvider<CompletedMatchingFacts> facts;
    private final CandidateProvider candidates;
    private final WorkflowContractRegistry contracts=new WorkflowContractRegistry();

    /**
     * 后续真源处理只可通过本业务端口返回真实已确认需求、房源版本与匹配记录。
     * 2.1 不注册任何替代生产实现，不随机生成记录号、不将现有旧列表转为成功。
     */
    public interface CandidateProvider {
        CustomerMatchingCandidateService.Prepared prepare(long customerId,long roleVersion,JsonNode confirmedCriteria);
        default CustomerMatchingCandidateService.Prepared prepareProject(long id,long version,JsonNode criteria,String key){
            if(key!=null)throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            return prepare(id,version,criteria);
        }
    }
    public record Invocation(String taskId,String messageId,String idempotencyKey,String requestFingerprint,
            com.bkanent.customer.service.CustomerProjectMatchScope.Selection project) {
        public Invocation(String task,String message,String key,String hash){this(task,message,key,hash,null);}
    }
    public static String requestFingerprint(JsonNode payload){
        return com.bkanent.common.authz.AuthzCanonicalHash.bodyHash(payload.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
    public record Completion(JsonNode payload,boolean replayed) {}
    public interface CompletedMatchingFacts {
        JsonNode complete(long customerId,long roleVersion,JsonNode confirmedCriteria,CustomerMatchingCandidateService.Prepared prepared);
        default JsonNode replay(long customerId,long roleVersion,JsonNode criteria,Invocation invocation){return null;}
        default Completion completeOriginal(long customerId,long roleVersion,JsonNode criteria,
                CustomerMatchingCandidateService.Prepared prepared,Invocation invocation){
            return new Completion(complete(customerId,roleVersion,criteria,prepared),false);
        }
    }

    public CustomerMatchingWorkflowHandler(CustomerManagementService management,ObjectMapper json,
                                           ObjectProvider<CompletedMatchingFacts> facts,CandidateProvider candidates) {
        this.management=management;this.json=json;this.facts=facts;this.candidates=java.util.Objects.requireNonNull(candidates);
    }

    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private CustomerHistoryGrantConsumer historyGrants;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.bkanent.customer.service.CustomerProjectMatchScope projects;
    private CustomerDemandClosureService closure;
    @org.springframework.beans.factory.annotation.Autowired
    public void bindClosure(CustomerDemandClosureService closure){this.closure=closure;}
    private CustomerDemandRuntimeService runtime;
    @org.springframework.beans.factory.annotation.Autowired
    public void bindRuntime(CustomerDemandRuntimeService runtime){this.runtime=runtime;}

    @Override public JsonNode handle(RequestContext context) {
        Message message=context.getMessage();
        if(message==null||message.getRole()!=Message.Role.USER||message.getParts().size()!=1
                ||!(message.getParts().get(0) instanceof DataPart part))throw invalid();
        JsonNode request=json.valueToTree(part.getData());
        if(WorkflowContractRegistry.CUSTOMER_FINALIZE_ACTION.equals(request.path("action").textValue()))
            return finalizeDemand(context,request);
        if("RESUME_HUMAN".equals(request.path("kind").textValue()))return handleResume(context,request);
        long customerId;
        try {
            contracts.validateRequest(AGENT,ACTION,VERSION,request);
            customerId=Long.parseLong(request.path("payload").path("customerId").textValue());
        } catch(IllegalArgumentException failure){throw invalid();}
        ObjectNode result=json.createObjectNode().put("schemaVersion",VERSION).put("kind","RESULT")
                .put("messageId",UUID.randomUUID().toString()).put("workflowId",request.path("workflowId").textValue())
                .put("inReplyTo",request.path("messageId").textValue()).put("sourceAgent",AGENT).put("targetAgent","supervisor")
                .put("action",ACTION).put("contractVersion",VERSION).put("sentAt",Instant.now().toString());
        try {
            var lease=A2aCredentialContext.required();
            // 本动作只能来自已签名的当前 Supervisor 原 run/session，不能借其他域操作或旧请求身份。
            if(!lease.versioned()||!"agent-service".equals(lease.verifiedCallerService())
                    ||!request.path("workflowId").textValue().equals(lease.authorizationContext().runId())
                    ||!java.util.Objects.equals(context.getContextId(),lease.authorizationContext().sessionId()))
                throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            String operation=lease.requireDelegatedOperation();
            if(!"customer.match.own".equals(operation)&&!"customer.match.all".equals(operation))
                throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            var profile=management.workflowMatchProfile(customerId);
            long roleVersion=profile.roleVersion();
            var payloadRequest=request.path("payload");
            var history=com.bkanent.common.a2a.workflow.CustomerHistoryRequest.from(payloadRequest,lease.authorizationContext(),lease.freshness());
            if(history!=null){
                if(historyGrants==null)throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
                historyGrants.verify(payloadRequest,context.getTaskId());
            }
            var selected=payloadRequest.get("useArchive");
            var invocation=new Invocation(context.getTaskId(),request.path("messageId").textValue(),request.path("idempotencyKey").textValue(),requestFingerprint(payloadRequest),
                    com.bkanent.customer.service.CustomerProjectMatchScope.selection(payloadRequest));
            if(invocation.project()!=null){
                if(projects==null)throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
                projects.workflow(customerId,invocation.project(),false);
            }
            boolean referenceReplay=false;
            ObjectNode criteria;
            try {
                JsonNode localRequest=payloadRequest;
                ObjectNode reopenedCriteria=null;
                if(MatchingDemandRuntime.referenceOnly(payloadRequest)){
                    if(runtime==null)throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
                    if(payloadRequest.has("useArchive")||payloadRequest.has("regionMentions")||payloadRequest.at("/runtime/unresolvedFields").isArray())
                        throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
                    var resolved=runtime.resolveCurrentReference(customerId,profile,payloadRequest,invocation);
                    localRequest=resolved.localRequest();referenceReplay=resolved.replayed();reopenedCriteria=resolved.reopenedCriteria();
                }
                criteria=reopenedCriteria==null?MatchingDemandRuntime.merge(json,localRequest):reopenedCriteria;
                if(!criteria.isEmpty()){
                    var refs=criteria.withArray("provenanceRefs");
                    String ref="request:"+request.path("messageId").textValue();
                    boolean present=false;for(var v:refs)if(ref.equals(v.textValue()))present=true;
                    if(!present)refs.add(ref);
                }
                // 原档仅由本轮明确选择采用；历史预算无单位标记，不能将旧前端万元标签套用全部档案。
                if(selected!=null)applyArchive(customerId,profile,selected,criteria);
            }catch(IllegalArgumentException invalid){throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);}
            JsonNode unresolvedRegions=null;
            if(criteria.has("regionRefs")){
                for(var ref:criteria.path("regionRefs"))if(!MatchingHardCriteria.preciseRegion(ref.textValue())){
                    // 无权威名称映射时保留本轮原引用，不能把自由区域名当真源编码。
                    unresolvedRegions=criteria.remove("regionRefs");break;
                }
            }
            if(payloadRequest.has("runtime")){
                if(runtime==null)throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
                criteria=runtime.record(customerId,profile,payloadRequest,criteria,invocation);
            }
            var missing=MatchingHardCriteria.missing(criteria);
            if(!missing.isEmpty()){
                result.put("status","WAITING_HUMAN");
                var payload=result.putObject("payload").put("challengeId",UUID.randomUUID().toString())
                        .put("humanAction","customer.match.confirm-criteria");
                payload.putObject("subject").put("resourceType","customer-profile")
                        .put("resourceId",Long.toString(customerId)).put("revision",Long.toString(roleVersion));
                payload.putArray("allowedDecisions").add("CONFIRM");
                var view=payload.putObject("view").put("customerId",Long.toString(customerId));
                if(!criteria.isEmpty())view.set("confirmedCriteria",criteria);
                if(unresolvedRegions!=null)view.set("unresolvedRegionRefs",unresolvedRegions);
                if(missing.contains("regionRefs")&&payloadRequest.has("regionMentions"))
                    view.set("regionMentions",payloadRequest.path("regionMentions").deepCopy());
                var fields=view.putArray("requiredConfirmation");missing.forEach(fields::add);
                if(payloadRequest.has("runtime"))result=(ObjectNode)runtime.rememberWait(customerId,roleVersion,criteria,invocation,result);
            }else{
                completeMatch(customerId,profile,selected,criteria,invocation,result,request,payloadRequest.has("runtime"),referenceReplay);
            }
            lease.verify();
        } catch(AuthzException failure){
            failure(result,failure.code().name(),"当前匹配权限或来源无法核实","NONE");
        } catch(RagException failure){
            failure(result,failure.code().name(),"当前授权或来源无法核实","NONE");
        } catch(RuntimeException failure){
            failure(result,"DEPENDENCY_UNAVAILABLE","无法取得可验证的本次匹配事实","SAFE_RETRY");
        }
        contracts.validateResponse(AGENT,ACTION,VERSION,request,result);
        return result;
    }
    private JsonNode finalizeDemand(RequestContext context,JsonNode request){
        String action=WorkflowContractRegistry.CUSTOMER_FINALIZE_ACTION;
        try{contracts.validateRequest(AGENT,action,VERSION,request);}
        catch(IllegalArgumentException e){throw invalid();}
        var result=json.createObjectNode().put("schemaVersion",VERSION).put("kind","RESULT")
                .put("messageId",UUID.randomUUID().toString()).put("workflowId",request.path("workflowId").textValue())
                .put("inReplyTo",request.path("messageId").textValue()).put("sourceAgent",AGENT).put("targetAgent","supervisor")
                .put("action",action).put("contractVersion",VERSION).put("sentAt",Instant.now().toString());
        try{
            var lease=A2aCredentialContext.required();
            if(!lease.versioned()||!"agent-service".equals(lease.verifiedCallerService())
                    ||!request.path("workflowId").asText().equals(lease.authorizationContext().runId())
                    ||!java.util.Objects.equals(context.getContextId(),lease.authorizationContext().sessionId()))
                throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            // 事务方法正常返回后才能对外返回成功；超时或未知错误只能按原结束键恢复。
            var saved=closure.finalizeDemand(request.path("payload"));
            result.put("status","SUCCEEDED").set("payload",saved);
        }catch(AuthzException e){failure(result,e.code().name(),"结束时的当前权限或版本已变化","NONE");}
        catch(RuntimeException e){failure(result,"DEPENDENCY_UNAVAILABLE","未取得可核实的正式提交回执","SAFE_RETRY");}
        contracts.validateResponse(AGENT,action,VERSION,request,result);
        return result;
    }

    private JsonNode handleResume(RequestContext context,JsonNode request){
        try{contracts.validateOutbound(AGENT,ACTION,VERSION,request);}
        catch(IllegalArgumentException invalid){throw invalid();}
        ObjectNode result=json.createObjectNode().put("schemaVersion",VERSION).put("kind","RESULT")
                .put("messageId",UUID.randomUUID().toString()).put("workflowId",request.path("workflowId").textValue())
                .put("inReplyTo",request.path("messageId").textValue()).put("sourceAgent",AGENT).put("targetAgent","supervisor")
                .put("action",ACTION).put("contractVersion",VERSION).put("sentAt",Instant.now().toString());
        CustomerDemandRuntimeService.Resume admitted=null;
        var invocation=new Invocation(context.getTaskId(),request.path("messageId").textValue(),request.at("/payload/decisionId").textValue(),requestFingerprint(request.path("payload")));
        try{
            var lease=A2aCredentialContext.required();
            if(!lease.versioned()||!"agent-service".equals(lease.verifiedCallerService())
                    ||!request.path("workflowId").textValue().equals(lease.authorizationContext().runId())
                    ||!java.util.Objects.equals(context.getContextId(),lease.authorizationContext().sessionId()))
                throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            if(runtime==null)throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            if(historyGrants!=null)historyGrants.verifyOriginal();
            admitted=runtime.resume(request,invocation);
            var profile=management.workflowMatchProfile(admitted.customer());
            if(profile.roleVersion()!=admitted.role())throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            if(admitted.response()!=null&&!"SUCCEEDED".equals(admitted.response().path("status").asText())){
                lease.verify();return admitted.response();
            }
            completeMatch(admitted.customer(),profile,null,admitted.criteria(),invocation,result,request,true,admitted.replayed());
            if(admitted.response()!=null&&"SUCCEEDED".equals(result.path("status").asText())){
                if(!admitted.response().path("payload").equals(result.path("payload")))throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
                lease.verify();return admitted.response();
            }
            lease.verify();
        }catch(AuthzException failure){
            failure(result,failure.code().name(),"当前匹配权限或来源无法核实","NONE");
        }catch(RagException failure){
            failure(result,failure.code().name(),"当前授权或来源无法核实","NONE");
        }catch(RuntimeException unavailable){
            failure(result,"DEPENDENCY_UNAVAILABLE","无法取得可验证的本次匹配事实","NONE");
        }
        contracts.validateResponse(AGENT,ACTION,VERSION,request,result);
        // 仅已真实接受的原补问留回执；授权失效时不冒称确认或业务成功。
        if(admitted!=null&&!admitted.replayed()){
            try{return runtime.rememberResume(admitted.customer(),admitted.role(),admitted.criteria(),invocation,result);}
            catch(RuntimeException unavailable){
                if("SUCCEEDED".equals(result.path("status").asText()))failure(result,"DEPENDENCY_UNAVAILABLE","原业务回执尚无法可靠读回","NONE");
            }
        }
        return result;
    }

    private void completeMatch(long customerId,CustomerManagementService.WorkflowMatchProfile profile,JsonNode selected,
            ObjectNode criteria,Invocation invocation,ObjectNode result,JsonNode request,boolean runtimeEnabled,boolean replayOnly){
        long roleVersion=profile.roleVersion();
        if(runtimeEnabled&&historyGrants!=null)historyGrants.verifyOriginal();
        // 实际来源读取与版本复查已经发生；后续软排序/正式记录未接通不得伪造成功。
        var source=facts.getIfAvailable();
        JsonNode actual=source==null?null:source.replay(customerId,roleVersion,criteria.deepCopy(),invocation);
        if(actual==null){
            if(replayOnly){failure(result,"OUTCOME_UNKNOWN","原补充已接受，尚无可核实的匹配记录","NONE");return;}
            var prepared=invocation.project()==null?candidates.prepare(customerId,roleVersion,criteria.deepCopy()):
                    candidates.prepareProject(customerId,roleVersion,criteria.deepCopy(),projects.workflow(customerId,invocation.project(),false).projectKey());
            if(prepared==null)throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            var afterRead=management.workflowMatchProfile(customerId);
            if(roleVersion!=afterRead.roleVersion()||selected!=null&&!profile.equals(afterRead))
                throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            if(runtimeEnabled)runtime.requireOriginal(customerId,roleVersion,criteria,invocation);
            if(source==null){
                failure(result,"MATCHING_RECORD_NOT_READY","实际候选已核对并完成软偏好排序，正式匹配业务记录尚未接通","NONE");
            } else {
                if(runtimeEnabled&&historyGrants!=null)historyGrants.verifyOriginal();
                var completion=source.completeOriginal(customerId,roleVersion,criteria.deepCopy(),prepared,invocation);
                actual=completion.payload();
                if(actual==null)throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
                // 重放由实际账本校对原记录、逐套当前真源；新记录仍执行原精确候选验证。
                if(!completion.replayed())prepared.requireCompleted(json,actual);
            }
        }
        if(actual!=null){
            if(runtimeEnabled&&historyGrants!=null)historyGrants.verifyOriginal();
            var current=management.workflowMatchProfile(customerId);
            if(roleVersion!=current.roleVersion()||selected!=null&&!profile.equals(current))
                throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            if(runtimeEnabled)runtime.requireOriginal(customerId,roleVersion,criteria,invocation);
            if(MatchingDemandRuntime.referenceOnly(request.path("payload"))&&!criteria.equals(actual.path("effectiveCriteria")))
                throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            MatchingHardCriteria.requireCompletedMatches(criteria,actual);
            result.put("status","SUCCEEDED").set("payload",actual);
            contracts.validateResponse(AGENT,ACTION,VERSION,request,result);
        }
    }

    private void applyArchive(long id,CustomerManagementService.WorkflowMatchProfile source,JsonNode selected,ObjectNode criteria){
        var adopted=json.createObjectNode();
        var snapshot=source.formal();
        if(snapshot!=null){
            // 明确选择正式档案时直接采用结构化事实；元金额不可再次按旧单位放大。
            for(var item:java.util.List.of(new String[]{"region","regionRefs"},new String[]{"budgetUnit","budgetUpperYuan"},new String[]{"exactLayout","exactLayout"})){
                var value=snapshot.path(item[1]);
                if((selected.path(item[0]).asBoolean()||"budgetUnit".equals(item[0])&&selected.has(item[0]))
                        &&!criteria.has(item[1])&&!value.isNull()&&!value.isMissingNode()&&(!value.isArray()||!value.isEmpty())){
                    criteria.set(item[1],value.deepCopy());adopted.set(item[1],value.deepCopy());
                }
            }
        }
        if(snapshot==null&&selected.path("region").asBoolean()&&!criteria.has("regionRefs")&&MatchingHardCriteria.preciseRegion(source.region())){
            String region=MatchingHardCriteria.normalize(source.region());criteria.putArray("regionRefs").add(region);adopted.put("region",region);adopted.put("regionSource",source.region());
        }
        if(snapshot==null&&selected.has("budgetUnit")&&!criteria.has("budgetUpperYuan")&&source.budgetMax()!=null){
            String value=MatchingHardCriteria.budgetRange(source.budgetMin(),source.budgetMax(),selected.path("budgetUnit").textValue());
            criteria.put("budgetUpperYuan",value);adopted.put("budgetUpperYuan",value);adopted.put("budgetUnit",selected.path("budgetUnit").textValue());adopted.put("budgetMaxSource",source.budgetMax().toPlainString());
            if(source.budgetMin()!=null)adopted.put("budgetMinSource",source.budgetMin().toPlainString());else adopted.putNull("budgetMinSource");
        }
        if(snapshot==null&&selected.path("exactLayout").asBoolean()&&!criteria.has("exactLayout")){
            var layout=MatchingHardCriteria.parseLayout(source.layout());
            if(layout.present()){var val=layout.toJson(json);criteria.set("exactLayout",val);adopted.set("exactLayout",val);adopted.put("layoutSource",source.layout());}
        }
        if(!adopted.isEmpty()){
            String digest=com.bkanent.common.authz.AuthzCanonicalHash.bodyHash(adopted.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            criteria.withArray("provenanceRefs").add("archive:"+id+":"+source.roleVersion()+":"+digest);
        }
    }
    private static void failure(ObjectNode result,String code,String message,String recovery){
        result.put("status","FAILED").putObject("payload").put("code",code).put("message",message).put("recovery",recovery);
    }
    private static A2aInputException invalid(){
        return new A2aInputException("INVALID_WORKFLOW_REQUEST","仅支持已登记的客户匹配结构请求");
    }
}
