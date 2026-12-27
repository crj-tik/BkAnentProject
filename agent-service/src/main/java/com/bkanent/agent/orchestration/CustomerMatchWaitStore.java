package com.bkanent.agent.orchestration;

import com.bkanent.agent.model.distributed.SupervisorTaskRequest;
import com.bkanent.common.a2a.workflow.MatchingDemandRuntime;
import com.bkanent.common.a2a.workflow.MatchingHardCriteria;
import com.bkanent.common.a2a.workflow.WorkflowContractRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 原匹配补问的私有原挑战和实际用户确认，不进入通用call公开结果/历史。 */
@Service
public class CustomerMatchWaitStore {
    public static final String INPUT_REF="customerMatchInputRef";
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final OrchestrationStore orchestration;
    private final WorkflowContractRegistry contracts=new WorkflowContractRegistry();
    public CustomerMatchWaitStore(JdbcTemplate jdbc,ObjectMapper json,OrchestrationStore orchestration){
        this.jdbc=jdbc;this.json=json;this.orchestration=orchestration;
    }
    private record Row(String actor,String session,String originalTask,String originalMessage,JsonNode waitResult,
                       String input,String inputRequest,String inputMessageHash,JsonNode resume,String resumeTask){}
    public record Resume(JsonNode originalWait,JsonNode outbound,String sdkTask){}

    public void remember(ToolLoopState state,JsonNode original,String sdkTask,JsonNode wait){
        if(!"WAITING_HUMAN".equals(wait.path("status").asText()))throw invalid();
        var ref=MatchingDemandRuntime.reference(wait.at("/payload/view/confirmedCriteria"));
        if(!state.runId.equals(wait.path("workflowId").textValue())||!original.path("messageId").equals(wait.path("inReplyTo"))
                ||!"customer.match.confirm-criteria".equals(wait.at("/payload/humanAction").textValue()))throw invalid();
        try{
            if(jdbc.update("""
                INSERT INTO agent_customer_match_wait(run_id,actor_id,session_id,original_task_id,original_message_id,wait_json,created_at_ms)
                VALUES(?,?,?,?,?,?,?)
                """,state.runId,state.userId,state.sessionId,sdkTask,original.path("messageId").textValue(),wait.toString(),System.currentTimeMillis())!=1)throw invalid();
        }catch(DuplicateKeyException duplicate){
            var old=row(state.runId,state.userId,state.sessionId,false);
            if(!old.originalTask().equals(sdkTask)||!old.originalMessage().equals(original.path("messageId").textValue())
                    ||!old.waitResult().equals(wait))throw invalid();
        }
    }

    /** Studio 已核实际原Work/当前WAIT及当前身份；仅绑定这次真实结构化确认，不创建新run。 */
    @Transactional
    public String reserve(String actor,String run,String session,String requestId,String message,Object rawAnswer){
        JsonNode answer=json.valueToTree(rawAnswer);
        if(!answer.isObject()||answer.size()!=2||!answer.has("runtimeRef")||!answer.has("criteria"))throw invalid();
        var original=row(run,actor,session,true);
        var prior=original.waitResult().at("/payload/view/confirmedCriteria");
        if(!MatchingDemandRuntime.reference(prior).value().equals(answer.path("runtimeRef").textValue()))throw invalid();
        ObjectNode criteria=MatchingHardCriteria.normalizePartial(json,answer.get("criteria"));
        if(criteria.has("provenanceRefs")||!MatchingHardCriteria.missing(criteria).isEmpty())throw invalid();
        for(var region:criteria.path("regionRefs"))if(!MatchingHardCriteria.preciseRegion(region.textValue()))throw invalid();
        for(String field:java.util.List.of("exactLayout","preferredLayout","preferredArea"))
            if(prior.has(field)&&!criteria.has(field))throw invalid();
        String input=inputId(orchestration,requestId);String messageHash=messageHash(message);
        if(original.input()!=null){
            if(!input.equals(original.input())||!requestId.equals(original.inputRequest())
                    ||!messageHash.equals(original.inputMessageHash())||!criteria.equals(original.resume().at("/payload/answers/criteria")))throw invalid();
            return input;
        }
        String messageId=id(run,input,"message");String task=id(run,input,"sdk-task");
        var outbound=json.createObjectNode().put("schemaVersion","1.0").put("kind","RESUME_HUMAN").put("messageId",messageId)
                .put("workflowId",run).put("sourceAgent","supervisor").put("targetAgent","customer-agent").put("action","customer.listings.match")
                .put("contractVersion","1.0").put("sentAt",Instant.now().toString())
                .put("inReplyTo",original.waitResult().path("messageId").textValue());
        var wait=original.waitResult().path("payload");
        var payload=outbound.putObject("payload").put("agentTaskId",original.originalMessage())
                .put("challengeId",wait.path("challengeId").textValue()).put("approvalId",id(run,wait.path("challengeId").textValue(),"human-confirmation"))
                .put("decisionId",messageId).put("humanAction",wait.path("humanAction").textValue()).put("decision","CONFIRM");
        payload.set("subject",wait.path("subject").deepCopy());
        payload.putObject("answers").set("criteria",criteria);
        contracts.validateResume("customer-agent","customer.listings.match","1.0",original.waitResult(),outbound);
        if(jdbc.update("""
            UPDATE agent_customer_match_wait SET input_id=?,input_request_id=?,input_message_hash=?,resume_json=?,resume_task_id=?
            WHERE run_id=? AND actor_id=? AND session_id=? AND input_id IS NULL
            """,input,requestId,messageHash,outbound.toString(),task,run,actor,session)!=1)throw invalid();
        return input;
    }

    /** 仅原同案WAIT实际有挑战且尚未确认；不是权限许可，现域和Memory仍须执行时复核。 */
    public boolean available(String run,String actor,String session){
        try{
            var actual=row(run,actor,session,false);
            return actual.input()==null&&"WAITING_HUMAN".equals(actual.waitResult().path("status").asText())
                    &&MatchingDemandRuntime.reference(actual.waitResult().at("/payload/view/confirmedCriteria"))!=null;
        }catch(RuntimeException unavailable){return false;}
    }

    public void requireInput(SupervisorTaskRequest request){
        var actual=row(request.continueRunId(),request.userId(),request.sessionId(),false);
        String input=inputId(orchestration,request.requestId());
        if(!input.equals(actual.input())||!input.equals(request.context().get(INPUT_REF))
                ||!request.requestId().equals(actual.inputRequest())
                ||!messageHash(request.userMessage()).equals(actual.inputMessageHash()))throw invalid();
    }
    public Resume resume(ToolLoopState state){
        var actual=row(state.runId,state.userId,state.sessionId,false);
        if(state.lastInputId==null||!state.lastInputId.equals(actual.input())||actual.resume()==null||actual.resumeTask()==null)throw invalid();
        contracts.validateResume("customer-agent","customer.listings.match","1.0",actual.waitResult(),actual.resume());
        return new Resume(actual.waitResult(),actual.resume(),actual.resumeTask());
    }
    // 原用户文本先编码为规范 JSON，同一真实确认内容在保存与读取均保持同一摘要。
    private String messageHash(String message){return orchestration.hash(orchestration.json(Map.of("message",message)));}
    static String inputId(OrchestrationStore store,String requestId){return "input-"+store.hash(store.json(Map.of("requestId",requestId)));}
    private Row row(String run,String actor,String session,boolean lock){
        var rows=jdbc.query("""
            SELECT actor_id,session_id,original_task_id,original_message_id,wait_json,input_id,input_request_id,input_message_hash,
            resume_json,resume_task_id FROM agent_customer_match_wait WHERE run_id=? AND actor_id=? AND session_id=?
            """+(lock?" FOR UPDATE":""),(rs,n)->new Row(rs.getString(1),rs.getString(2),rs.getString(3),rs.getString(4),
                parse(rs.getString(5)),rs.getString(6),rs.getString(7),rs.getString(8),parse(rs.getString(9)),rs.getString(10)),run,actor,session);
        if(rows.size()!=1)throw invalid();return rows.get(0);
    }
    private JsonNode parse(String raw){
        if(raw==null)return null;
        try{return json.readTree(raw);}catch(Exception invalid){throw invalid();}
    }
    private static String id(String run,String value,String kind){return UUID.nameUUIDFromBytes(("customer-match-wait:"+run+":"+kind+":"+value).getBytes(StandardCharsets.UTF_8)).toString();}
    private static IllegalArgumentException invalid(){return new IllegalArgumentException("MATCHING_WAIT_CONFLICT");}
}
