package com.bkanent.agent.orchestration;

import com.bkanent.agent.model.distributed.SupervisorTaskRequest;
import com.bkanent.common.a2a.workflow.MatchingDemandRuntime;
import com.bkanent.common.a2a.workflow.MatchingHardCriteria;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.Map;
import java.util.Set;

/** 新一轮的私有本轮输入；既有 Studio 工作/运行关联才是入口证据。 */
@Service
public class CustomerMatchRevisionInputStore {
    public static final String INPUT_REF="customerMatchRevisionRef";
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final OrchestrationStore runs;
    public CustomerMatchRevisionInputStore(JdbcTemplate jdbc,ObjectMapper json,OrchestrationStore runs){this.jdbc=jdbc;this.json=json;this.runs=runs;}

    @Transactional
    public String reserve(String owner,String work,String session,String run,String previous,String customer,long contextRevision,Object input){
        return reserve(owner,work,session,run,previous,customer,contextRevision,input,false);
    }

    /** 仅已由原Studio结束事件核实的明确重开，允许不提供新条件而采用当前正式需求。 */
    @Transactional
    public String reserve(String owner,String work,String session,String run,String previous,String customer,long contextRevision,Object input,boolean reopen){
        var body=json.valueToTree(input);
        if(!body.isObject()||!previous.equals(body.path("previousRunId").textValue())||run.equals(previous))throw conflict();
        var keys=body.fieldNames();while(keys.hasNext()){
            String field=keys.next();
            if(!Set.of("previousRunId","runtimeRef","criteria","clearFields").contains(field)&&!(reopen&&"closureRef".equals(field)))throw conflict();
        }
        var criteria=MatchingHardCriteria.normalizePartial(json,body.get("criteria"));
        if(criteria.has("provenanceRefs"))throw conflict();
        var fields=criteria.fieldNames();while(fields.hasNext())if(!Set.of("regionRefs","budgetUpperYuan","exactLayout","preferredLayout","preferredArea").contains(fields.next()))throw conflict();
        if(criteria.has("regionRefs"))for(var region:criteria.path("regionRefs"))if(!MatchingHardCriteria.preciseRegion(region.textValue()))throw conflict();
        var payload=json.createObjectNode();if(!criteria.isEmpty())payload.set("criteria",criteria);
        var runtime=payload.putObject("runtime").put("previousRunId",previous).put("previousRuntimeRef",body.path("runtimeRef").asText());
        String ref=body.path("runtimeRef").asText();
        try{runtime.put("expectedRevision",Long.parseLong(ref.split(":",-1)[3]));}catch(RuntimeException invalid){throw conflict();}
        MatchingDemandRuntime.previousReference(payload);
        if(body.has("clearFields")){
            if(!body.path("clearFields").isArray()||body.path("clearFields").isEmpty())throw conflict();
            var seen=new java.util.HashSet<String>();for(var item:body.path("clearFields")){
                String field=item.textValue();if(field==null||!Set.of("regionRefs","budgetUpperYuan","exactLayout","preferredLayout","preferredArea").contains(field)
                        ||criteria.has(field)||!seen.add(field))throw conflict();
            }
            runtime.set("clearFields",body.path("clearFields").deepCopy());
        }
        if(criteria.isEmpty()&&!runtime.has("clearFields")&&!reopen)throw conflict();
        if(reopen){
            // 该引用只来自Studio实际已完成结束事件，普通用户criteria仍禁止自行携带来源证明。
            criteria.putArray("provenanceRefs").add(body.path("closureRef").textValue());
            payload.set("criteria",criteria);
            if(MatchingDemandRuntime.reopenReference(payload)==null)throw conflict();
        }
        var hash=runs.hash(runs.json(Map.of("work",work,"run",run,"owner",owner,"session",session,"customer",customer,
                "contextRevision",contextRevision,"payload",payload)));
        if(jdbc.update("""
            INSERT INTO agent_customer_match_revision_input(run_id,actor_id,session_id,work_id,customer_id,context_revision,previous_run_id,input_hash,payload_json,created_at_ms)
            VALUES(?,?,?,?,?,?,?,?,?,?)
            """,run,owner,session,work,customer,contextRevision,previous,hash,payload.toString(),System.currentTimeMillis())!=1)throw conflict();
        return hash;
    }

    /** 当前原Work真实入站、最新工作条件、原同客户关联及私有本轮摘要都重新核实。 */
    public ObjectNode current(SupervisorTaskRequest request){
        if(request==null||request.context()==null||request.continueRunId()!=null)throw conflict();
        String run=request.requestId(),actor=request.userId(),session=request.sessionId();
        Object work=request.context().get("workId"),customer=request.context().get("customerId"),input=request.context().get(INPUT_REF);
        if(!(work instanceof String)||!(customer instanceof String)||!(input instanceof String))throw conflict();
        var rows=jdbc.query("""
                SELECT i.previous_run_id,i.context_revision,i.input_hash,i.payload_json
                FROM agent_customer_match_revision_input i JOIN studio_work w ON w.work_id=i.work_id AND w.owner_id=i.actor_id
                JOIN studio_run r ON r.work_id=i.work_id AND r.owner_id=i.actor_id AND r.run_id=i.run_id
                WHERE i.run_id=? AND i.actor_id=? AND i.session_id=? AND i.work_id=? AND i.customer_id=?
                AND w.session_id=i.session_id AND w.context_revision=i.context_revision AND r.context_revision=i.context_revision
                """,(rs,n)->new Row(rs.getString(1),rs.getLong(2),rs.getString(3),rs.getString(4)),run,actor,session,work,customer);
        if(rows.isEmpty())throw conflict();
        // 同一逻辑run的真实WAIT会多一条原Studio续接记录；不可用任意新工作替换原输入。
        Row row=rows.get(0);for(var value:rows)if(!row.equals(value))throw conflict();
        Object rawRevision=request.context().get("contextRevision");
        if(!(rawRevision instanceof Number revision)||revision.longValue()!=row.contextRevision()||!input.equals(row.hash()))throw conflict();
        var old=runs.originalRequest(row.previous());
        if(!actor.equals(old.userId())||!session.equals(old.sessionId())||!work.equals(old.context().get("workId"))
                ||!customer.equals(old.context().get("customerId"))||!CustomerMatchRunProjection.requested(old))throw conflict();
        ObjectNode payload;
        try{payload=(ObjectNode)json.readTree(row.payload());}catch(Exception invalid){throw conflict();}
        var actual=runs.hash(runs.json(Map.of("work",work,"run",run,"owner",actor,"session",session,"customer",customer,
                "contextRevision",row.contextRevision(),"payload",payload)));
        if(!input.equals(actual)||!row.previous().equals(payload.at("/runtime/previousRunId").textValue()))throw conflict();
        MatchingDemandRuntime.previousReference(payload);
        return payload;
    }
    private record Row(String previous,long contextRevision,String hash,String payload){}
    private static IllegalArgumentException conflict(){return new IllegalArgumentException("MATCHING_REVISION_CONFLICT");}
}
