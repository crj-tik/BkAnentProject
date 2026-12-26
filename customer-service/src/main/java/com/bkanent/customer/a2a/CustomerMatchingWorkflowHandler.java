package com.bkanent.customer.a2a;

import com.bkanent.common.a2a.A2aCredentialContext;
import com.bkanent.common.a2a.A2aInputException;
import com.bkanent.common.a2a.A2aTerminalAction;
import com.bkanent.common.a2a.workflow.WorkflowContractRegistry;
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
    private final WorkflowContractRegistry contracts=new WorkflowContractRegistry();

    /**
     * 后续真源处理只可通过本业务端口返回真实已确认需求、房源版本与匹配记录。
     * 2.1 不注册任何替代生产实现，不随机生成记录号、不将现有旧列表转为成功。
     */
    public interface CompletedMatchingFacts {
        JsonNode complete(long customerId,long roleVersion,JsonNode confirmedCriteria);
    }

    public CustomerMatchingWorkflowHandler(CustomerManagementService management,ObjectMapper json,
                                           ObjectProvider<CompletedMatchingFacts> facts) {
        this.management=management;this.json=json;this.facts=facts;
    }

    @Override public JsonNode handle(RequestContext context) {
        Message message=context.getMessage();
        if(message==null||message.getRole()!=Message.Role.USER||message.getParts().size()!=1
                ||!(message.getParts().get(0) instanceof DataPart part))throw invalid();
        JsonNode request=json.valueToTree(part.getData());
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
            long roleVersion=management.requireWorkflowMatchBuyer(customerId);
            var criteria=request.path("payload").get("criteria");
            if(criteria==null){
                // 2.2 尚未接入可靠原档转换：仅要求本轮确认结构化条件，不声称旧档为空。
                result.put("status","WAITING_HUMAN");
                var payload=result.putObject("payload").put("challengeId",UUID.randomUUID().toString())
                        .put("humanAction","customer.match.confirm-criteria");
                payload.putObject("subject").put("resourceType","customer-profile")
                        .put("resourceId",Long.toString(customerId)).put("revision",Long.toString(roleVersion));
                payload.putArray("allowedDecisions").add("CONFIRM");
                payload.putObject("view").put("customerId",Long.toString(customerId))
                        .putArray("requiredConfirmation").add("regionRefs").add("budgetUpperYuan");
            } else {
                var source=facts.getIfAvailable();
                if(source==null){
                    failure(result,"MATCHING_FACTS_NOT_READY","正式匹配事实、版本及业务记录尚未接通","NONE");
                }else{
                    var actual=source.complete(customerId,roleVersion,criteria.deepCopy());
                    if(actual==null)throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
                    // 当前原角色与授权仍有效，业务成功载荷须经共用严格 Schema；无事实不能结束为成功。
                    if(roleVersion!=management.requireWorkflowMatchBuyer(customerId))
                        throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
                    result.put("status","SUCCEEDED").set("payload",actual);
                    contracts.validateResponse(AGENT,ACTION,VERSION,request,result);
                }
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
    private static void failure(ObjectNode result,String code,String message,String recovery){
        result.put("status","FAILED").putObject("payload").put("code",code).put("message",message).put("recovery",recovery);
    }
    private static A2aInputException invalid(){
        return new A2aInputException("INVALID_WORKFLOW_REQUEST","仅支持已登记的客户匹配结构请求");
    }
}
