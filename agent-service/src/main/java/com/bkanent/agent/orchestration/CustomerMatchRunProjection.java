package com.bkanent.agent.orchestration;

import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.agent.client.SupervisedWorkflowTransport;
import com.bkanent.agent.model.distributed.SupervisorTaskRequest;
import com.bkanent.common.a2a.workflow.WorkflowContractRegistry;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

/** 原 Supervisor run 的固定匹配调用，长期只保留无源内容的状态摘要。 */
@Component
public final class CustomerMatchRunProjection {
    static final String CAPABILITY = "a2a:customer-agent";
    static final String TOOL = "fixedCustomerMatch";
    static final String CALL = "customer-match-1";
    private static final String ACTION = WorkflowContractRegistry.CUSTOMER_MATCH_ACTION;
    private final SupervisedWorkflowTransport transport;
    private final OrchestrationStore store;
    private final ObjectMapper json;
    private final WorkflowContractRegistry contracts = new WorkflowContractRegistry();

    public CustomerMatchRunProjection(SupervisedWorkflowTransport transport, OrchestrationStore store, ObjectMapper json) {
        this.transport = transport; this.store = store; this.json = json;
    }

    private CustomerMatchWaitStore waits;
    @org.springframework.beans.factory.annotation.Autowired
    public void bindWaitStore(CustomerMatchWaitStore waits){this.waits=waits;}
    public void requireInput(SupervisorTaskRequest request){
        if(waits==null)throw new IllegalArgumentException("MATCHING_CONTINUATION_NOT_READY");
        waits.requireInput(request);
    }
    static String callId(ToolLoopState state){
        if(state.lastInputId==null)return CALL;
        if(!state.lastInputId.matches("input-[a-f0-9]{64}"))throw new IllegalArgumentException("MATCHING_WAIT_CONFLICT");
        return "customer-match-resume-"+state.lastInputId.substring("input-".length());
    }
    private CustomerMatchWaitStore.Resume resumed(ToolLoopState state){
        if(waits==null)throw new IllegalArgumentException("MATCHING_CONTINUATION_NOT_READY");
        return waits.resume(state);
    }
    private String sdkTask(ToolLoopState state){
        return state.lastInputId==null?fixedId(state.runId,"task"):resumed(state).sdkTask();
    }

    public static boolean requested(SupervisorTaskRequest request) {
        return request != null && request.context() != null && request.context().containsKey("customerMatch");
    }

    private ObjectNode request(ToolLoopState state) {
        if(state.lastInputId!=null)return (ObjectNode)resumed(state).outbound().deepCopy();
        var payload = json.valueToTree(state.request.context().get("customerMatch"));
        var id = json.valueToTree(state.request.context().get("customerId"));
        if (!payload.isObject() || payload.has("customerId") || !id.isTextual())
            throw new IllegalArgumentException("INVALID_WORKFLOW_REQUEST");
        var body = (ObjectNode) payload;
        body.set("customerId", id);
        // 原用户选中的业务输入仍由 Customer 核验；普通上下文从来不是授权事实。
        String messageId = fixedId(state.runId, "message");
        var outbound = json.createObjectNode().put("schemaVersion","1.0").put("kind","REQUEST")
                .put("messageId",messageId).put("workflowId",state.runId).put("sourceAgent","supervisor")
                .put("targetAgent","customer-agent").put("action",ACTION).put("contractVersion","1.0")
                .put("sentAt",Instant.now().toString()).put("idempotencyKey",messageId);
        outbound.set("payload",body);
        contracts.validateRequest("customer-agent",ACTION,"1.0",outbound);
        return outbound;
    }

    static String fixedId(String run, String kind) {
        return UUID.nameUUIDFromBytes(("customer-match-1:"+kind+":"+run).getBytes(StandardCharsets.UTF_8)).toString();
    }

    String arguments(ToolLoopState state) {
        var outbound = request(state);
        return store.json(json.createObjectNode().put("sdkTaskId",sdkTask(state))
                .put("messageId",outbound.path("messageId").textValue())
                .put("inputHash",store.hash(store.json(outbound.path("payload")))));
    }

    SupervisorCapability capability(ToolLoopState state) {
        var callback = new ToolCallback() {
            @Override public ToolDefinition getToolDefinition() {
                return ToolDefinition.builder().name(TOOL).description("本次明确客户匹配的固定原请求摘要")
                        .inputSchema("""
                            {"type":"object","required":["sdkTaskId","messageId","inputHash"],
                            "properties":{"sdkTaskId":{"type":"string"},"messageId":{"type":"string"},"inputHash":{"type":"string"}},
                            "additionalProperties":false}
                            """).build();
            }
            @Override public String call(String input) { throw new IllegalStateException("authenticated tool context required"); }
            @Override public String call(String input, ToolContext context) {
                if (!arguments(state).equals(input)) throw new IllegalStateException("APPROVAL_PARAMETERS_CHANGED");
                return store.json(execute(state));
            }
        };
        // 固定结构动作不是通用 instruction Agent Card；走原调用账本、审批和执行器。
        return new SupervisorCapability(CAPABILITY,"typed-a2a","customer-agent",
                contracts.fingerprint("customer-agent",ACTION,"1.0"),callback);
    }

    private ObjectNode execute(ToolLoopState state) {
        try {
            var entry = AgentAuthorizationScope.current();
            if (entry == null) throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
            entry.requireRunAssociation();
            entry.requireActor(state.userId);
            var session = entry.session();
            session.requirePermission(session.context().allowedOperations().contains("customer.match.all")
                    ? "customer.match.all" : "customer.match.own");
            if (!transport.customerMatchingConfigured()) return failure("DEPENDENCY_UNAVAILABLE");
        } catch (AuthzException denied) { return failure(denied.code().name()); }
        // 原执行器已持有唯一调用 claim，传输未知由既有机制停下，绝不重发。
        var outbound=request(state);
        String sdkTask=sdkTask(state);
        JsonNode result=state.lastInputId==null?transport.exchangeCustomerMatch(sdkTask,state.sessionId,outbound)
                :transport.exchangeCustomerMatchResume(sdkTask,state.sessionId,resumed(state).originalWait(),outbound);
        contracts.validateResponse("customer-agent",ACTION,"1.0",result);
        // 可信域实际初始运行态反馈中才有原当前ref；旧无运行态WAIT不猜造续接。
        if(state.lastInputId==null&&"WAITING_HUMAN".equals(result.path("status").asText())){
            var criteria=result.at("/payload/view/confirmedCriteria");
            boolean runtime=false;for(var ref:criteria.path("provenanceRefs"))if(ref.asText().startsWith("runtime:"))runtime=true;
            if(runtime){
                if(waits==null)return failure("DEPENDENCY_UNAVAILABLE");
                waits.remember(state,outbound,sdkTask,result);
            }
        }
        return summary(result);
    }

    private ObjectNode summary(JsonNode result) {
        var payload = result.path("payload");
        return switch (result.path("status").textValue()) {
            case "SUCCEEDED" -> json.createObjectNode().put("outcome",payload.path("outcome").textValue())
                    .put("candidateCount",payload.path("matches").size());
            case "WAITING_HUMAN" -> {
                var view = json.createObjectNode().put("outcome","WAITING_HUMAN");
                view.set("missingFields",payload.at("/view/requiredConfirmation").deepCopy());
                yield view;
            }
            case "FAILED" -> failure(safeCode(payload.path("code").asText()));
            default -> throw new IllegalArgumentException("INVALID_MATCHING_RECEIPT");
        };
    }

    private ObjectNode failure(String code) {
        return json.createObjectNode().put("outcome","FAILED").put("code",safeCode(code));
    }

    static String safeCode(String code) {
        if (code == null) return "DEPENDENCY_UNAVAILABLE";
        try { return AuthzErrorCode.valueOf(code).name(); } catch (IllegalArgumentException ignored) { }
        try { return com.bkanent.common.rag.RagErrorCode.valueOf(code).name(); } catch (IllegalArgumentException ignored) { }
        return switch (code) {
            case "MATCHING_RECORD_NOT_READY","INVALID_WORKFLOW_REQUEST","OUTCOME_UNKNOWN","MATCHING_ENTRY_UNAVAILABLE",
                 "APPROVAL_DENIED","RUN_CANCELLED","BUDGET_EXHAUSTED","CAPABILITY_UNAVAILABLE","CAPABILITY_VERSION_CHANGED",
                 "CAPABILITY_SCOPE_DENIED","APPROVAL_PARAMETERS_CHANGED" -> code;
            default -> "DEPENDENCY_UNAVAILABLE";
        };
    }
}
