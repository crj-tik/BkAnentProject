package com.bkanent.customer.a2a;

import com.bkanent.common.a2a.A2aCredentialContext;
import com.bkanent.common.a2a.workflow.MatchingDemandRuntime;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.a2a.workflow.MatchingHardCriteria;
import com.bkanent.common.a2a.workflow.WorkflowContractRegistry;
import com.bkanent.customer.service.CustomerDemandRevisionStore;
import com.bkanent.customer.service.CustomerManagementService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 同原买方会话的工作集，不更新正式需求指针，也不产生第二套匹配流程。 */
@Service
public class CustomerDemandRuntimeService {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final CustomerManagementService management;
    private final CustomerDemandRevisionStore baselines;
    public CustomerDemandRuntimeService(JdbcTemplate jdbc,ObjectMapper json,CustomerManagementService management,CustomerDemandRevisionStore baselines){
        this.jdbc=jdbc;this.json=json;this.management=management;this.baselines=baselines;
    }
    private record Key(String actor,String session,String run,long company){}
    private record Head(long company,long customer,long baseline,long role,long revision){}
    private record Revision(long revision,String run,String task,String message,String idem,String hash,ObjectNode criteria,
                            String response,String nextMessage,String parentMessage){}
    public record Resume(long customer,long role,ObjectNode criteria,boolean replayed,JsonNode response) {}

    public record ReferencedRequest(ObjectNode localRequest,boolean replayed){}

    /** 新一轮由 Customer 同一权威账锁读旧实际业务引用；不从 Supervisor 接收旧条件或旧对话。 */
    @Transactional
    public ReferencedRequest resolveCurrentReference(long customer,CustomerManagementService.WorkflowMatchProfile profile,
            JsonNode request,CustomerMatchingWorkflowHandler.Invocation invocation){
        var key=key();var baseline=baseline(customer,profile);var head=head(key);
        requireHead(key,head,customer,baseline.version(),profile.roleVersion());
        var existing=byMessage(key,invocation.messageId());
        if(existing!=null)requireInvocation(existing,invocation);
        else if(head.revision()!=MatchingDemandRuntime.expected(request.path("runtime"))||byRun(key)!=null)throw conflict();
        var prior=verifiedCompletedPrior(key,head,request);
        A2aCredentialContext.required().verify();
        return new ReferencedRequest(MatchingDemandRuntime.resolveReference(json,request,prior.criteria()),existing!=null);
    }
    private Revision verifiedCompletedPrior(Key key,Head head,JsonNode request){
        // 与原当前运行态读门一致：当前实际房源读取权限也必须存在，撤权不先读取旧记录或推进工作集。
        var lease=A2aCredentialContext.required();
        lease.requireOperation(lease.authorizationContext().allowedOperations().contains("listing.read.all")?"listing.read.all":"listing.read");
        if(MatchingHardCriteria.normalizePartial(json,request.get("criteria")).isEmpty()
                &&!request.at("/runtime/clearFields").isArray())throw conflict();
        var ref=MatchingDemandRuntime.previousReference(request);
        String run=request.at("/runtime/previousRunId").textValue();
        if(!validId(run)||key.run().equals(run)||ref.baseline()!=head.baseline()||ref.role()!=head.role())throw conflict();
        var prior=byRevision(key,ref.revision());
        if(prior==null||!run.equals(prior.run())||!MatchingDemandRuntime.reference(prior.criteria()).equals(ref))throw conflict();
        // 仅真实已完成记录所指运行态是该轮新业务的前版，不把等待、失败或未知状态当作完成。
        var results=jdbc.queryForList("""
                SELECT result_json FROM customer_match_record WHERE actor_id=? AND session_id=? AND run_id=?
                AND company_id=? AND customer_id=? AND role_version=? AND task_id=? AND message_id=? AND idempotency_key=? FOR UPDATE
                """,String.class,key.actor(),key.session(),run,key.company(),head.customer(),head.role(),prior.task(),prior.message(),prior.idem());
        if(results.size()!=1)throw conflict();
        var result=parse(results.get(0));
        if(!java.util.Set.of("MATCHED","NO_MATCH").contains(result.path("outcome").asText())
                ||!prior.criteria().equals(result.path("effectiveCriteria")))throw conflict();
        return prior;
    }

    @Transactional
    public ObjectNode record(long customer,CustomerManagementService.WorkflowMatchProfile profile,JsonNode request,
            ObjectNode criteria,CustomerMatchingWorkflowHandler.Invocation invocation){
        var key=key();
        var baseline=baseline(customer,profile);
        var head=head(key);
        long expected=MatchingDemandRuntime.expected(request.path("runtime"));
        if(head==null){
            if(expected!=0)throw conflict();
            // 原档行锁串行化同买方；原会话唯一约束拒绝跨买方并发绑定。
            if(jdbc.update("""
                INSERT INTO customer_demand_runtime(actor_id,session_id,company_id,customer_id,
                baseline_version,role_version,current_revision) VALUES(?,?,?,?,?,?,0)
                """,key.actor(),key.session(),key.company(),customer,baseline.version(),profile.roleVersion())!=1)throw conflict();
            head=new Head(key.company(),customer,baseline.version(),profile.roleVersion(),0);
        }
        requireHead(key,head,customer,baseline.version(),profile.roleVersion());
        var previous=byMessage(key,invocation.messageId());
        if(previous==null&&byRun(key)!=null)throw conflict(); // 原REQUEST不冒充同原任务的补问续接。
        if(previous!=null){
            // 重放原键取得同一不可变快照，绝不回退运行态指针。
            requireInvocation(previous,invocation);
            var ref=MatchingDemandRuntime.reference(previous.criteria());
            if(previous.revision()!=expected+1||ref.revision()!=previous.revision()
                    ||ref.role()!=head.role()||ref.baseline()!=head.baseline())throw conflict();
            A2aCredentialContext.required().verify();
            return previous.criteria();
        }
        if(expected!=head.revision())throw conflict();
        if(expected>0){
            if(MatchingDemandRuntime.referenceOnly(request))verifiedCompletedPrior(key,head,request);
            else {
                var prior=byRevision(key,expected);
                if(prior==null||!prior.criteria().equals(request.at("/runtime/previousCriteria")))throw conflict();
            }
        }
        var result=criteria.deepCopy();
        long revision=Math.addExact(expected,1);
        MatchingDemandRuntime.stamp(result,head.baseline(),head.role(),revision);
        if(jdbc.update("""
            INSERT INTO customer_demand_runtime_revision(actor_id,session_id,runtime_revision,run_id,task_id,
            message_id,idempotency_key,request_hash,patch_json,criteria_json,observed_at_ms) VALUES(?,?,?,?,?,?,?,?,?,?,?)
            """,key.actor(),key.session(),revision,key.run(),invocation.taskId(),invocation.messageId(),invocation.idempotencyKey(),
                invocation.requestFingerprint(),request.toString(),result.toString(),System.currentTimeMillis())!=1)throw conflict();
        if(jdbc.update("UPDATE customer_demand_runtime SET current_revision=? WHERE actor_id=? AND session_id=? AND current_revision=?",
                revision,key.actor(),key.session(),expected)!=1)throw conflict();
        A2aCredentialContext.required().verify();
        return result;
    }

    /** 只将实际返回给原Supervisor的WAIT回执固定在对应真实运行态修订中。 */
    @Transactional
    public JsonNode rememberWait(long customer,long role,ObjectNode criteria,CustomerMatchingWorkflowHandler.Invocation invocation,JsonNode result){
        requireOriginal(customer,role,criteria,invocation);
        var key=key();var row=byMessage(key,invocation.messageId());
        if(row==null||!"WAITING_HUMAN".equals(result.path("status").asText()))throw conflict();
        if(row.response()!=null)return jsonResponse(row.response());
        if(jdbc.update("""
            UPDATE customer_demand_runtime_revision SET response_json=? WHERE actor_id=? AND session_id=?
            AND runtime_revision=? AND response_json IS NULL
            """,result.toString(),key.actor(),key.session(),row.revision())!=1)throw conflict();
        A2aCredentialContext.required().verify();
        return result;
    }

    /** 同一逻辑原任务：真实原挑战、当前头、当前业务权属及明确确认共同绑定，原子消费一次。 */
    @Transactional
    public Resume resume(JsonNode request,CustomerMatchingWorkflowHandler.Invocation invocation){
        var key=key();
        long customer;
        try{customer=Long.parseLong(request.at("/payload/subject/resourceId").textValue());}
        catch(Exception invalid){throw conflict();}
        var profile=management.workflowMatchProfile(customer);
        var baseline=baseline(customer,profile);
        var head=head(key);requireHead(key,head,customer,baseline.version(),profile.roleVersion());
        var existing=byMessage(key,invocation.messageId());
        if(existing!=null){
            requireInvocation(existing,invocation);
            if(existing.parentMessage()==null)throw conflict();
            var ref=MatchingDemandRuntime.reference(existing.criteria());
            if(ref.role()!=head.role()||ref.baseline()!=head.baseline())throw conflict();
            return new Resume(customer,head.role(),existing.criteria(),true,existing.response()==null?null:jsonResponse(existing.response()));
        }
        var prior=byRevision(key,head.revision());
        if(prior==null||!prior.run().equals(key.run())||prior.response()==null||prior.nextMessage()!=null)throw conflict();
        JsonNode wait=jsonResponse(prior.response());
        var root=firstByRun(key);
        if(root==null||!root.message().equals(request.at("/payload/agentTaskId").textValue()))throw conflict();
        try{new WorkflowContractRegistry().validateResume("customer-agent",WorkflowContractRegistry.CUSTOMER_MATCH_ACTION,"1.0",wait,request);}
        catch(IllegalArgumentException invalid){throw conflict();}
        if(!"CONFIRM".equals(request.at("/payload/decision").textValue())
                ||!"customer.match.confirm-criteria".equals(request.at("/payload/humanAction").textValue())
                ||!Long.toString(head.role()).equals(request.at("/payload/subject/revision").textValue())
                ||!prior.criteria().equals(wait.at("/payload/view/confirmedCriteria")))throw conflict();
        ObjectNode result;
        try{
            result=MatchingHardCriteria.normalizePartial(json,request.at("/payload/answers/criteria"));
            if(result.has("provenanceRefs")||!MatchingHardCriteria.missing(result).isEmpty())throw conflict();
            for(var region:result.path("regionRefs"))if(!MatchingHardCriteria.preciseRegion(region.textValue()))throw conflict();
            // 完整明确确认不能悄悄丢掉已存在的选填要求。用户如确认新值，原值仍留在前修订。
            for(String field:java.util.List.of("exactLayout","preferredLayout","preferredArea"))
                if(prior.criteria().has(field)&&!result.has(field))throw conflict();
        }catch(IllegalArgumentException invalid){throw conflict();}
        var previousRef=MatchingDemandRuntime.reference(prior.criteria());
        result.putArray("provenanceRefs").add("runtime-parent:"+previousRef.value().substring("runtime:".length()))
                .add("request:"+invocation.messageId());
        long revision=Math.addExact(prior.revision(),1);
        MatchingDemandRuntime.stamp(result,head.baseline(),head.role(),revision);
        if(jdbc.update("""
            UPDATE customer_demand_runtime_revision SET next_resume_message_id=? WHERE actor_id=? AND session_id=?
            AND runtime_revision=? AND next_resume_message_id IS NULL
            """,invocation.messageId(),key.actor(),key.session(),prior.revision())!=1)throw conflict();
        if(jdbc.update("""
            INSERT INTO customer_demand_runtime_revision(actor_id,session_id,runtime_revision,run_id,task_id,message_id,
            idempotency_key,request_hash,patch_json,criteria_json,observed_at_ms,resume_parent_message_id,resume_approval_id,resume_decision_id)
            VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """,key.actor(),key.session(),revision,key.run(),invocation.taskId(),invocation.messageId(),invocation.idempotencyKey(),
                invocation.requestFingerprint(),request.path("payload").toString(),result.toString(),System.currentTimeMillis(),
                prior.message(),request.at("/payload/approvalId").textValue(),request.at("/payload/decisionId").textValue())!=1)throw conflict();
        if(jdbc.update("UPDATE customer_demand_runtime SET current_revision=? WHERE actor_id=? AND session_id=? AND current_revision=?",
                revision,key.actor(),key.session(),prior.revision())!=1)throw conflict();
        A2aCredentialContext.required().verify();
        return new Resume(customer,head.role(),result,false,null);
    }

    /** 同一个已接受补问的明确回执；不重复确认/写匹配记录。 */
    @Transactional
    public JsonNode rememberResume(long customer,long role,ObjectNode criteria,CustomerMatchingWorkflowHandler.Invocation invocation,JsonNode result){
        requireOriginal(customer,role,criteria,invocation);
        var key=key();var row=byMessage(key,invocation.messageId());
        if(row==null||row.parentMessage()==null)throw conflict();
        if(row.response()!=null)return jsonResponse(row.response());
        if(jdbc.update("""
            UPDATE customer_demand_runtime_revision SET response_json=? WHERE actor_id=? AND session_id=?
            AND runtime_revision=? AND response_json IS NULL
            """,result.toString(),key.actor(),key.session(),row.revision())!=1)throw conflict();
        A2aCredentialContext.required().verify();return result;
    }

    /** 匹配完成前再次核对同一个原运行态、当前正式基线及实际角色；旧回执不改变当前头。 */
    @Transactional
    public void requireOriginal(long customer,long role,JsonNode criteria,CustomerMatchingWorkflowHandler.Invocation invocation){
        boolean runtime=false;
        for(var ref:criteria.path("provenanceRefs"))if(ref.asText().startsWith("runtime:"))runtime=true;
        if(!runtime)return;
        var key=key();
        var ref=MatchingDemandRuntime.reference(criteria);
        var profile=management.workflowMatchProfile(customer);
        if(profile.roleVersion()!=role)throw conflict();
        var baseline=baseline(customer,profile);
        var head=head(key);
        requireHead(key,head,customer,baseline.version(),role);
        var row=byMessage(key,invocation.messageId());
        if(row==null||!criteria.equals(row.criteria())||ref.revision()!=row.revision()
                ||ref.role()!=head.role()||ref.baseline()!=head.baseline())throw conflict();
        requireInvocation(row,invocation);
        A2aCredentialContext.required().verify();
    }

    /** 只读当前头所对应原 run，旧来源/历史列表/他人会话不开放。 */
    @Transactional
    public ObjectNode readCurrent(String run,String session){
        if(!validId(run)||!validId(session))throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        var auth=AuthzRequestScope.requireCurrent().context();
        AuthzRequestScope.requireOperation(AuthzRequestScope.hasOperation("customer.match.all")?"customer.match.all":"customer.match.own");
        AuthzRequestScope.requireOperation(AuthzRequestScope.hasOperation("listing.read.all")?"listing.read.all":"listing.read");
        if(auth.companyId()==null)throw denied();
        var key=new Key(auth.actorId(),session,run,auth.companyId());
        // 仅先定位同一原作者，不提前锁会话；固定正式原档→会话锁顺序与写入一致。
        var located=head(key,false);
        if(located==null||located.company()!=key.company())throw denied();
        long role=management.requireMatchRecordRole(located.customer());
        var baseline=baselines.requireExistingForHttp(located.customer());
        requireLockedRole(located.customer(),role);
        var head=head(key);
        requireHead(key,head,located.customer(),baseline.version(),role);
        var row=byRun(key);
        if(row==null||row.revision()!=head.revision())throw denied();
        var ref=MatchingDemandRuntime.reference(row.criteria());
        if(ref.baseline()!=head.baseline()||ref.role()!=head.role()||ref.revision()!=head.revision())throw conflict();
        if(management.requireMatchRecordRole(located.customer())!=role)throw conflict();
        AuthzRequestScope.requireCurrent();
        var result=json.createObjectNode().put("runId",run).put("sessionId",session)
                .put("customerId",Long.toString(head.customer())).put("baselineDemandVersion",Long.toString(head.baseline()))
                .put("roleVersion",Long.toString(head.role())).put("runtimeRevision",Long.toString(head.revision()))
                .put("runtimeRef",ref.value());
        result.set("criteria",row.criteria());
        var missing=result.putArray("missingFields");MatchingHardCriteria.missing(row.criteria()).forEach(missing::add);
        return result;
    }
    private static boolean validId(String value){return value!=null&&value.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");}
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}

    private CustomerDemandRevisionStore.Baseline baseline(long customer,CustomerManagementService.WorkflowMatchProfile profile){
        // 实际源角色先核，正式需求原行锁下读取后，再核当前范围与角色；不采信前端版本或角色。
        if(!profile.equals(management.workflowMatchProfile(customer)))throw conflict();
        var baseline=baselines.observe(customer);
        requireLockedRole(customer,profile.roleVersion());
        if(!profile.equals(management.workflowMatchProfile(customer)))throw conflict();
        return baseline;
    }
    private void requireLockedRole(long customer,long expected){
        // MySQL 默认一致读可能仍看到旧快照；原档锁后用真实当前角色锁读核对，而非以历史快照通过。
        var versions=jdbc.queryForList("SELECT role_version FROM customer_profile_role WHERE profile_id=? AND role_code='CUSTOMER' FOR UPDATE",Long.class,customer);
        if(versions.size()!=1||versions.get(0)!=expected)throw conflict();
    }
    private Key key(){
        var lease=A2aCredentialContext.required();var ctx=lease.authorizationContext();
        if(!lease.versioned()||!"agent-service".equals(lease.verifiedCallerService())||ctx.companyId()==null||ctx.companyId()<=0)throw conflict();
        String operation=lease.requireDelegatedOperation();
        if(!"customer.match.own".equals(operation)&&!"customer.match.all".equals(operation))
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        lease.requireOperation(ctx.allowedOperations().contains("listing.read.all")?"listing.read.all":"listing.read");
        if(ctx.actorId()==null||ctx.actorId().isBlank()||ctx.sessionId()==null||ctx.sessionId().isBlank()||ctx.runId()==null||ctx.runId().isBlank())throw conflict();
        return new Key(ctx.actorId(),ctx.sessionId(),ctx.runId(),ctx.companyId());
    }
    private Head head(Key key){return head(key,true);}
    private Head head(Key key,boolean lock){
        var rows=jdbc.query("""
            SELECT company_id,customer_id,baseline_version,role_version,current_revision
            FROM customer_demand_runtime WHERE actor_id=? AND session_id=?
            """+(lock?" FOR UPDATE":""),(rs,n)->new Head(rs.getLong(1),rs.getLong(2),rs.getLong(3),rs.getLong(4),rs.getLong(5)),key.actor(),key.session());
        if(rows.size()>1)throw conflict();return rows.isEmpty()?null:rows.get(0);
    }
    private static void requireHead(Key key,Head head,long customer,long baseline,long role){
        if(head==null||head.company()!=key.company()||head.customer()!=customer||head.baseline()!=baseline||head.role()!=role)throw conflict();
    }
    private Revision byRun(Key k){return revision(k,"run_id",k.run(),"DESC");}
    private Revision firstByRun(Key k){return revision(k,"run_id",k.run(),"ASC");}
    private Revision byRevision(Key k,long rev){return revision(k,"runtime_revision",rev,"DESC");}
    private Revision byMessage(Key k,String message){return revision(k,"message_id",message,"DESC");}
    private Revision revision(Key k,String column,Object value,String order){
        if(!java.util.Set.of("run_id","runtime_revision","message_id").contains(column)
                ||!java.util.Set.of("ASC","DESC").contains(order))throw conflict();
        String scope="message_id".equals(column)?" AND run_id=?":"";
        Object[] params="message_id".equals(column)?new Object[]{k.actor(),k.session(),value,k.run()}:new Object[]{k.actor(),k.session(),value};
        var rows=jdbc.query("""
            SELECT runtime_revision,run_id,task_id,message_id,idempotency_key,request_hash,criteria_json,response_json,
            next_resume_message_id,resume_parent_message_id
            FROM customer_demand_runtime_revision WHERE actor_id=? AND session_id=? AND
            """+column+"=?"+scope+" ORDER BY runtime_revision "+order+" LIMIT 1 FOR UPDATE",
                (rs,n)->new Revision(rs.getLong(1),rs.getString(2),rs.getString(3),rs.getString(4),rs.getString(5),rs.getString(6),
                    parse(rs.getString(7)),rs.getString(8),rs.getString(9),rs.getString(10)),params);
        return rows.isEmpty()?null:rows.get(0);
    }
    private JsonNode jsonResponse(String text){return parse(text);}
    private static void requireInvocation(Revision row,CustomerMatchingWorkflowHandler.Invocation invocation){
        if(invocation==null||!row.run().equals(A2aCredentialContext.required().authorizationContext().runId())||!row.task().equals(invocation.taskId())||!row.message().equals(invocation.messageId())
                ||!row.idem().equals(invocation.idempotencyKey())||!row.hash().equals(invocation.requestFingerprint()))throw conflict();
    }
    private ObjectNode parse(String value){
        try{if(json.readTree(value) instanceof ObjectNode object)return object;}
        catch(Exception invalid){throw conflict();}
        throw conflict();
    }
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
