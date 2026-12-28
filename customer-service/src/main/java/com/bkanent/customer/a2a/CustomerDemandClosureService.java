package com.bkanent.customer.a2a;

import com.bkanent.common.a2a.A2aCredentialContext;
import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.customer.service.CustomerDemandRevisionStore;
import com.bkanent.customer.service.CustomerManagementService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.TreeSet;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 独立于匹配任务完成的正式结束提交账；旧结果与业务权限从不从前端自报。 */
@Service
public class CustomerDemandClosureService {
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.bkanent.customer.service.CustomerProjectMatchScope projects;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final CustomerManagementService management;
    private final CustomerDemandRevisionStore baselines;
    private final CustomerDemandRuntimeService runtime;
    public CustomerDemandClosureService(JdbcTemplate jdbc,ObjectMapper json,CustomerManagementService management,
            CustomerDemandRevisionStore baselines,CustomerDemandRuntimeService runtime){
        this.jdbc=jdbc;this.json=json;this.management=management;this.baselines=baselines;this.runtime=runtime;
    }
    @org.springframework.transaction.annotation.Transactional(rollbackFor=Exception.class)
    public ObjectNode finalizeDemand(JsonNode payload){
        var prepared=prepare(payload);
        return commit(prepared,prepared.replay()!=null?null:
                CustomerDemandRevisionStore.project(prepared.baseline(),prepared.snapshot()));
    }

    private record Stored(String actor,long company,String session,String run,long runtime,long baseline,long role,long sequence,
                          String event,String hash,String result,long formalVersion,long recordedAt){}
    record Prepared(long customer,String closure,String actor,long company,String session,String run,long sequence,long role,
                    String event,String hash,long runtimeRevision,CustomerDemandRevisionStore.Baseline baseline,
                    CustomerDemandRuntimeService.ClosureSource source,ObjectNode snapshot,ObjectNode replay){}

    /** 必须由唯一正式结束事务调用；相同原事件重复时先重核实际当前权限，再读原不可变回执。 */
    Prepared prepare(JsonNode payload){
        requireTransaction();
        var lease=A2aCredentialContext.required();
        if(!lease.versioned()||!"agent-service".equals(lease.verifiedCallerService()))throw denied();
        var ctx=lease.authorizationContext();String operation=lease.requireDelegatedOperation();
        if(!("customer.update.own".equals(operation)||"customer.update.all".equals(operation))
                ||!List.of(operation).equals(ctx.allowedOperations()))throw denied();
        if(ctx.companyId()==null||ctx.companyId()<=0||ctx.sessionId()==null||ctx.runId()==null)throw conflict();
        long customer;
        try{customer=Long.parseLong(payload.path("customerId").textValue());}catch(RuntimeException invalid){throw conflict();}
        String closure=payload.path("closureId").textValue(),event=payload.path("endEventRef").textValue();
        String run=payload.path("sourceRunId").textValue();
        if(customer<=0||closure==null||!closure.matches("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
                ||!run.equals(ctx.runId())||!("closure:"+closure).equals(event))throw conflict();
        long revision=payload.path("runtimeRevision").longValue(),sequence=payload.path("acceptedMessageSequence").longValue(),
                baseVersion=payload.path("baseDemandVersion").longValue(),role=payload.path("expectedRoleVersion").longValue();
        if(revision<=0||sequence<=0||baseVersion<=0||role<=0)throw conflict();
        long roleActual=management.requireDemandFinalizeRole(customer);
        if(role!=roleActual)throw conflict();
        if(projects!=null){
            // 有明确绑定时，正式结束沿用同一关系的当前版本，不允许转交后由旧经办补写。
            var selected=jdbc.query("""
                SELECT b.relation_id,b.relation_version,b.binding_ref FROM customer_project_match_binding b
                JOIN customer_match_record r ON r.record_id=b.record_id
                WHERE r.customer_id=? AND r.company_id=? AND r.actor_id=? AND r.run_id=? AND r.session_id=?
                """,(rs,n)->new com.bkanent.customer.service.CustomerProjectMatchScope.Selection(rs.getLong(1),rs.getLong(2),rs.getString(3)),
                customer,ctx.companyId(),ctx.actorId(),run,ctx.sessionId());
            if(selected.size()>1)throw conflict();
            if(!selected.isEmpty())projects.workflow(customer,selected.get(0),true);
        }
        var baseline=baselines.requireExistingForFinalize(customer);
        var currentRoles=jdbc.queryForList("SELECT role_version FROM customer_profile_role WHERE profile_id=? AND role_code='CUSTOMER' FOR UPDATE",Long.class,customer);
        if(currentRoles.size()!=1||currentRoles.get(0)!=role)throw conflict();
        String hash=hash(payload);
        var stored=jdbc.query("""
            SELECT actor_id,company_id,session_id,source_run_id,runtime_revision,baseline_version,role_version,
            accepted_message_sequence,end_event_ref,request_hash,result_json,demand_version,recorded_at_ms
            FROM customer_demand_commit_receipt WHERE customer_id=? AND closure_id=? FOR UPDATE
            """,(rs,n)->new Stored(rs.getString(1),rs.getLong(2),rs.getString(3),rs.getString(4),rs.getLong(5),
                rs.getLong(6),rs.getLong(7),rs.getLong(8),rs.getString(9),rs.getString(10),rs.getString(11),rs.getLong(12),rs.getLong(13)),customer,closure);
        if(!stored.isEmpty()){
            if(stored.size()!=1)throw conflict();
            var old=stored.get(0);
            if(!old.actor().equals(ctx.actorId())||old.company()!=ctx.companyId()||!old.session().equals(ctx.sessionId())
                    ||!old.run().equals(run)||old.runtime()!=revision||old.baseline()!=baseVersion||old.role()!=role
                    ||old.sequence()!=sequence||!old.event().equals(event)||!old.hash().equals(hash))throw conflict();
            var result=parse(old.result());
            String outcome=result.path("outcome").asText();
            if(!Long.toString(customer).equals(result.path("customerId").textValue())||!closure.equals(result.path("closureId").textValue())
                    ||result.path("demandVersion").longValue()!=old.formalVersion()
                    ||!Instant.ofEpochMilli(old.recordedAt()).toString().equals(result.path("recordedAt").asText())
                    ||("UPDATED".equals(outcome)
                        ?baseVersion==Long.MAX_VALUE||old.formalVersion()!=baseVersion+1||result.path("previousDemandVersion").longValue()!=baseVersion
                        :!"UNCHANGED".equals(outcome)||old.formalVersion()!=baseVersion))throw conflict();
            lease.verify();
            return new Prepared(customer,closure,ctx.actorId(),ctx.companyId(),ctx.sessionId(),run,sequence,role,event,
                    hash,revision,baseline,null,null,result);
        }
        if(baseline.version()!=baseVersion)throw conflict();
        var prior=jdbc.queryForObject("""
            SELECT COUNT(*) FROM customer_demand_commit_receipt WHERE actor_id=? AND session_id=? AND runtime_revision=?
            """,Long.class,ctx.actorId(),ctx.sessionId(),revision);
        if(prior==null||prior!=0)throw conflict();
        var source=runtime.requireClosureSource(customer,role,baseVersion,payload);
        var snapshot=CustomerDemandFinalSnapshot.merge(baseline.snapshot(),source);
        lease.verify();
        return new Prepared(customer,closure,ctx.actorId(),ctx.companyId(),ctx.sessionId(),run,sequence,role,event,
                hash,revision,baseline,source,snapshot,null);
    }

    /** 兼容投影由本域最终确定的映射生成；正式版本/指针、实际旧列及真实结束回执在同一事务提交。 */
    ObjectNode commit(Prepared prepared,ObjectNode compatibility){
        requireTransaction();var lease=A2aCredentialContext.required();
        if(prepared.replay()!=null){lease.verify();return prepared.replay();}
        var written=baselines.commitFinal(prepared.customer(),prepared.baseline(),prepared.snapshot(),compatibility,prepared.source().observedAtMs());
        long now=System.currentTimeMillis();
        var result=json.createObjectNode().put("customerId",Long.toString(prepared.customer())).put("closureId",prepared.closure())
            .put("outcome",written.updated()?"UPDATED":"UNCHANGED").put("demandVersion",written.version())
            .put("recordedAt",Instant.ofEpochMilli(now).toString());
        if(written.updated())result.put("previousDemandVersion",prepared.baseline().version())
            .put("demandRevisionId","demand:"+prepared.customer()+":"+written.version());
        if(jdbc.update("""
            INSERT INTO customer_demand_commit_receipt(customer_id,closure_id,actor_id,company_id,session_id,source_run_id,
            runtime_revision,baseline_version,role_version,accepted_message_sequence,end_event_ref,request_hash,result_json,
            demand_version,changed_fields_json,source_refs_json,recorded_at_ms) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """,prepared.customer(),prepared.closure(),prepared.actor(),prepared.company(),prepared.session(),prepared.run(),
                prepared.runtimeRevision(),prepared.baseline().version(),prepared.role(),prepared.sequence(),prepared.event(),prepared.hash(),
                result.toString(),written.version(),json.valueToTree(written.changedFields()).toString(),
                prepared.source().criteria().path("provenanceRefs").toString(),now)!=1)throw conflict();
        lease.verify();
        return result;
    }

    private String hash(JsonNode node){return AuthzCanonicalHash.bodyHash(sorted(node).toString().getBytes(StandardCharsets.UTF_8));}
    private JsonNode sorted(JsonNode node){
        if(node.isObject()){
            var result=json.createObjectNode();var fields=new TreeSet<String>();node.fieldNames().forEachRemaining(fields::add);
            fields.forEach(f->result.set(f,sorted(node.get(f))));return result;
        }
        if(node.isArray()){var result=json.createArrayNode();node.forEach(n->result.add(sorted(n)));return result;}
        return node;
    }
    private ObjectNode parse(String text){
        try{if(json.readTree(text) instanceof ObjectNode object)return object;}catch(Exception ignored){}
        throw conflict();
    }
    private static void requireTransaction(){if(!TransactionSynchronizationManager.isActualTransactionActive())throw conflict();}
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
