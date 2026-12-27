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

    public record ReferencedRequest(ObjectNode localRequest,boolean replayed,ObjectNode reopenedCriteria){}

    /** 新一轮由 Customer 同一权威账锁读旧实际业务引用；不从 Supervisor 接收旧条件或旧对话。 */
    @Transactional
    public ReferencedRequest resolveCurrentReference(long customer,CustomerManagementService.WorkflowMatchProfile profile,
            JsonNode request,CustomerMatchingWorkflowHandler.Invocation invocation){
        var key=key();var baseline=baseline(customer,profile);var head=head(key);
        var closed=baselineTransition(key,head,customer,profile.roleVersion(),baseline,request);
        if(closed==null)requireHead(key,head,customer,baseline.version(),profile.roleVersion());
        var existing=byMessage(key,invocation.messageId());
        if(existing!=null)requireInvocation(existing,invocation);
        else if(head.revision()!=MatchingDemandRuntime.expected(request.path("runtime"))||byRun(key)!=null)throw conflict();
        if(closed!=null){
            var criteria=reopenCriteria(customer,baseline,request);
            A2aCredentialContext.required().verify();
            return new ReferencedRequest(null,existing!=null,criteria);
        }
        var prior=verifiedCompletedPrior(key,head,request);
        A2aCredentialContext.required().verify();
        return new ReferencedRequest(MatchingDemandRuntime.resolveReference(json,request,prior.criteria()),existing!=null,null);
    }
    private record BaselineTransition(long baseline,long formalVersion,long runtimeRevision,String sourceRun,String closureId) {}
    private BaselineTransition baselineTransition(Key key,Head head,long customer,long role,CustomerDemandRevisionStore.Baseline formal,JsonNode request){
        if(head==null||!MatchingDemandRuntime.referenceOnly(request))return null;
        var ref=MatchingDemandRuntime.previousReference(request);
        var marker=MatchingDemandRuntime.reopenReference(request);
        if(marker!=null&&marker.value().startsWith("history-demand:")){
            // 新版只能由当前同客户真实上一匹配证明，旧版已失效不得自动选择新版本。
            if(formal.version()!=marker.formalVersion()||formal.version()<=ref.baseline()||head.company()!=key.company()
                    ||head.customer()!=customer||head.role()!=role||ref.role()!=role)throw conflict();
            var own=byRun(key);
            boolean exactHead=head.revision()==ref.revision()&&head.baseline()==ref.baseline();
            boolean replay=own!=null&&own.revision()==ref.revision()+1&&head.revision()==own.revision()&&head.baseline()==formal.version();
            if(!exactHead&&!replay)throw conflict();
            var prior=byRevision(key,ref.revision());String previous=request.at("/runtime/previousRunId").textValue();
            if(prior==null||previous==null||previous.equals(key.run())||!previous.equals(prior.run())||!MatchingDemandRuntime.reference(prior.criteria()).equals(ref))throw conflict();
            requirePriorMatchRecord(key,customer,role,prior);
            var records=jdbc.queryForList("SELECT record_id FROM customer_match_record WHERE actor_id=? AND company_id=? AND session_id=? AND run_id=? AND customer_id=? AND role_version=?",
                    String.class,key.actor(),key.company(),key.session(),prior.run(),customer,role);
            if(records.size()!=1||!records.get(0).equals("match-"+marker.closureId()))throw conflict();
            return new BaselineTransition(ref.baseline(),formal.version(),ref.revision(),prior.run(),marker.closureId());
        }
        var rows=jdbc.query("""
            SELECT baseline_version,demand_version,runtime_revision,source_run_id,closure_id FROM customer_demand_commit_receipt
            WHERE actor_id=? AND session_id=? AND company_id=? AND customer_id=? AND role_version=? AND runtime_revision=? FOR UPDATE
            """,(rs,n)->new BaselineTransition(rs.getLong(1),rs.getLong(2),rs.getLong(3),rs.getString(4),rs.getString(5)),
                key.actor(),key.session(),key.company(),customer,role,ref.revision());
        if(rows.isEmpty()){
            if(marker==null)return null;
            // 原真实拒绝结束后的明确当前版本选择：不得假称已有提交，也不得用旧条件覆盖。
            if(marker.completedClosure()||formal.version()!=marker.formalVersion()||formal.version()<=ref.baseline()
                    ||head.customer()!=customer||head.company()!=key.company()||head.role()!=role||ref.role()!=role)throw conflict();
            String priorRun=request.at("/runtime/previousRunId").textValue();var prior=byRevision(key,ref.revision());
            if(prior==null||!validId(priorRun)||key.run().equals(priorRun)||!priorRun.equals(prior.run())
                    ||!MatchingDemandRuntime.reference(prior.criteria()).equals(ref))throw conflict();
            requirePriorMatchRecord(key,customer,role,prior);
            return new BaselineTransition(ref.baseline(),formal.version(),ref.revision(),priorRun,marker.closureId());
        }
        if(rows.size()!=1||marker==null||!marker.completedClosure())throw conflict();
        var result=rows.get(0);var prior=byRevision(key,ref.revision());
        // 只在真实前版结束回执与原运行态一致时开启同会话新一轮，正式版本另行校验。
        if(head.customer()!=customer||head.company()!=key.company()||head.role()!=role
                ||result.baseline()!=ref.baseline()||result.formalVersion()!=formal.version()
                ||!result.closureId().equals(marker.closureId())||result.formalVersion()!=marker.formalVersion()
                ||result.runtimeRevision()!=ref.revision()||!result.sourceRun().equals(request.at("/runtime/previousRunId").textValue())
                ||prior==null||!result.sourceRun().equals(prior.run())||!MatchingDemandRuntime.reference(prior.criteria()).equals(ref)
                ||key.run().equals(result.sourceRun()))throw conflict();
        requirePriorMatchRecord(key,customer,role,prior);
        return result;
    }
    private ObjectNode reopenCriteria(long customer,CustomerDemandRevisionStore.Baseline formal,JsonNode request){
        // 采用本域当前正式真源，不继承旧轮未提交表达、模型原文或过时内存。
        var fields=java.util.List.of("regionRefs","budgetUpperYuan","exactLayout","preferredLayout","preferredArea");
        var merged=json.createObjectNode();
        for(String field:fields){
            var value=formal.snapshot().path(field);
            if(!value.isMissingNode()&&!value.isNull()&&!(value.isArray()&&value.isEmpty()))merged.set(field,value.deepCopy());
        }
        var delta=MatchingHardCriteria.normalizePartial(json,request.get("criteria"));
        var marker=MatchingDemandRuntime.reopenReference(request);
        if(marker==null||delta.path("provenanceRefs").size()!=1||!marker.value().equals(delta.path("provenanceRefs").path(0).asText()))throw conflict();
        delta.remove("provenanceRefs");
        var clears=new java.util.HashSet<String>();
        for(var field:request.at("/runtime/clearFields")){
            String name=field.textValue();
            if(!fields.contains(name)||delta.has(name)||!clears.add(name))throw conflict();
            merged.remove(name);
        }
        delta.fields().forEachRemaining(e->{
            if(!fields.contains(e.getKey()))throw conflict();
            if(("exactLayout".equals(e.getKey())||"preferredArea".equals(e.getKey()))&&merged.path(e.getKey()).isObject())
                e.getValue().fields().forEachRemaining(v->((ObjectNode)merged.path(e.getKey())).set(v.getKey(),v.getValue().deepCopy()));
            else merged.set(e.getKey(),e.getValue().deepCopy());
        });
        var normalized=MatchingHardCriteria.normalizePartial(json,merged);
        normalized.putArray("provenanceRefs").add(marker.value())
                .add("runtime-parent:"+MatchingDemandRuntime.previousReference(request).value().substring("runtime:".length()))
                .add("demand:"+customer+":"+formal.version()+":"+formal.hash());
        return normalized;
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
        requirePriorMatchRecord(key,head.customer(),head.role(),prior);
        return prior;
    }

    private void requirePriorMatchRecord(Key key,long customer,long role,Revision prior){
        // 仅真实已完成记录所指运行态是该轮新业务的前版，不把等待、失败或未知状态当作完成。
        String run=prior.run();
        var results=jdbc.queryForList("""
                SELECT result_json FROM customer_match_record WHERE actor_id=? AND session_id=? AND run_id=?
                AND company_id=? AND customer_id=? AND role_version=? AND task_id=? AND message_id=? AND idempotency_key=? FOR UPDATE
                """,String.class,key.actor(),key.session(),run,key.company(),customer,role,prior.task(),prior.message(),prior.idem());
        if(results.size()!=1)throw conflict();
        var result=parse(results.get(0));
        if(!java.util.Set.of("MATCHED","NO_MATCH").contains(result.path("outcome").asText())
                ||!prior.criteria().equals(result.path("effectiveCriteria")))throw conflict();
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
        var closed=baselineTransition(key,head,customer,profile.roleVersion(),baseline,request);
        if(closed==null)requireHead(key,head,customer,baseline.version(),profile.roleVersion());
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
        Long alreadyClosed=jdbc.queryForObject("""
            SELECT COUNT(*) FROM customer_demand_commit_receipt WHERE actor_id=? AND session_id=? AND runtime_revision=?
            """,Long.class,key.actor(),key.session(),head.revision());
        if(alreadyClosed!=null&&alreadyClosed>0&&closed==null)throw conflict();
        if(expected>0){
            if(closed!=null){
                var expectedCriteria=reopenCriteria(customer,baseline,request);
                expectedCriteria.withArray("provenanceRefs").add("request:"+invocation.messageId());
                if(!expectedCriteria.equals(criteria))throw conflict();
            }else if(MatchingDemandRuntime.referenceOnly(request))verifiedCompletedPrior(key,head,request);
            else {
                var prior=byRevision(key,expected);
                if(prior==null||!prior.criteria().equals(request.at("/runtime/previousCriteria")))throw conflict();
            }
        }
        var result=criteria.deepCopy();
        long revision=Math.addExact(expected,1);
        MatchingDemandRuntime.stamp(result,baseline.version(),head.role(),revision);
        if(jdbc.update("""
            INSERT INTO customer_demand_runtime_revision(actor_id,session_id,runtime_revision,run_id,task_id,
            message_id,idempotency_key,request_hash,patch_json,criteria_json,observed_at_ms) VALUES(?,?,?,?,?,?,?,?,?,?,?)
            """,key.actor(),key.session(),revision,key.run(),invocation.taskId(),invocation.messageId(),invocation.idempotencyKey(),
                invocation.requestFingerprint(),request.toString(),result.toString(),System.currentTimeMillis())!=1)throw conflict();
        if(jdbc.update("UPDATE customer_demand_runtime SET current_revision=?,baseline_version=? WHERE actor_id=? AND session_id=? AND current_revision=? AND baseline_version=?",
                revision,baseline.version(),key.actor(),key.session(),expected,head.baseline())!=1)throw conflict();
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

    public record ClosureSource(ObjectNode criteria,java.util.Set<String> explicitClears,java.util.Set<String> resetFields,long observedAtMs) {}

    /** 结束只能消费同一原会话的当前、已真实完成结构匹配账；不从请求或旧模型文字取最终需求。 */
    public ClosureSource requireClosureSource(long customer,long role,long baseline,JsonNode payload){
        if(!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())throw conflict();
        var lease=A2aCredentialContext.required();var ctx=lease.authorizationContext();
        if(!lease.versioned()||!"agent-service".equals(lease.verifiedCallerService())||ctx.companyId()==null||ctx.companyId()<=0)
            throw denied();
        String operation=lease.requireDelegatedOperation();
        if(!"customer.update.own".equals(operation)&&!"customer.update.all".equals(operation))throw denied();
        var run=payload.path("sourceRunId").textValue();
        if(!validId(run)||!run.equals(ctx.runId())||!validId(ctx.sessionId()))throw conflict();
        var key=new Key(ctx.actorId(),ctx.sessionId(),run,ctx.companyId());
        requireLockedRole(customer,role);
        var head=head(key);
        requireHead(key,head,customer,baseline,role);
        var row=byRun(key);
        if(row==null||row.revision()!=head.revision()||row.revision()!=payload.path("runtimeRevision").longValue())
            throw conflict();
        var ref=MatchingDemandRuntime.reference(row.criteria());
        if(ref.baseline()!=baseline||ref.role()!=role||ref.revision()!=row.revision()
                ||!ref.value().equals(payload.path("runtimeRef").textValue()))throw conflict();
        var source=lockedClosureSource(key,head,row);
        lease.verify();return source;
    }

    private ClosureSource lockedClosureSource(Key key,Head head,Revision row){
        long customer=head.customer(),role=head.role();String run=row.run();
        var records=jdbc.queryForList("""
            SELECT result_json FROM customer_match_record WHERE actor_id=? AND session_id=? AND run_id=?
            AND company_id=? AND customer_id=? AND role_version=? AND task_id=? AND message_id=? AND idempotency_key=? FOR UPDATE
            """,String.class,key.actor(),key.session(),run,key.company(),customer,role,row.task(),row.message(),row.idem());
        if(records.size()!=1)throw conflict();
        var completion=parse(records.get(0));
        if(!java.util.Set.of("MATCHED","NO_MATCH").contains(completion.path("outcome").asText())
                ||!row.criteria().equals(completion.path("effectiveCriteria")))throw conflict();
        // 仅显式取消才清空；未提到、未确认及原正式结构均不能被一次匹配的缺字段覆盖。
        Long previousClosure=jdbc.queryForObject("""
            SELECT COALESCE(MAX(runtime_revision),0) FROM customer_demand_commit_receipt
            WHERE actor_id=? AND session_id=? AND runtime_revision<?
            """,Long.class,key.actor(),key.session(),row.revision());
        var patches=jdbc.query("""
            SELECT patch_json,observed_at_ms FROM customer_demand_runtime_revision
            WHERE actor_id=? AND session_id=? AND runtime_revision>? AND runtime_revision<=? ORDER BY runtime_revision
            """,(rs,n)->new Object[]{parse(rs.getString(1)),rs.getLong(2)},
                key.actor(),key.session(),previousClosure,row.revision());
        if(patches.size()!=row.revision()-previousClosure)throw conflict();
        var clears=new java.util.HashSet<String>();var resets=new java.util.HashSet<String>();
        for(var p:patches){
            var patch=(ObjectNode)p[0];
            for(var field:patch.at("/runtime/clearFields")){
                if(!java.util.Set.of("regionRefs","budgetUpperYuan","exactLayout","preferredLayout","preferredArea").contains(field.asText()))throw conflict();
                clears.add(field.asText());resets.add(field.asText());
            }
            for(var field:patch.at("/runtime/unresolvedFields"))clears.remove(field.asText());
            patch.path("criteria").fieldNames().forEachRemaining(clears::remove);
            patch.at("/answers/criteria").fieldNames().forEachRemaining(clears::remove);
        }
        row.criteria().fieldNames().forEachRemaining(clears::remove);
        return new ClosureSource(row.criteria(),java.util.Set.copyOf(clears),java.util.Set.copyOf(resets),(Long)patches.get(patches.size()-1)[1]);
    }

    /** 当前原结束版本冲突差异，只读同原作者、新鲜原数据权限与当前运行头，不恢复旧会话历史。 */
    @Transactional
    public ObjectNode closurePreview(String run,String session){
        if(!validId(run)||!validId(session))throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        var auth=AuthzRequestScope.requireCurrent().context();
        AuthzRequestScope.requireOperation(AuthzRequestScope.hasOperation("customer.match.all")?"customer.match.all":"customer.match.own");
        AuthzRequestScope.requireOperation(AuthzRequestScope.hasOperation("listing.read.all")?"listing.read.all":"listing.read");
        if(auth.companyId()==null)throw denied();
        var key=new Key(auth.actorId(),session,run,auth.companyId());
        var located=head(key,false);
        if(located==null||located.company()!=key.company())throw denied();
        long role=management.requireDemandFinalizeHttpRole(located.customer());
        var current=baselines.requireExistingForHttp(located.customer());
        requireLockedRole(located.customer(),role);
        var head=head(key);
        if(head==null||head.customer()!=located.customer()||head.company()!=key.company()||head.role()!=role)throw conflict();
        var row=byRun(key);
        if(row==null||row.revision()!=head.revision())throw denied();
        var ref=MatchingDemandRuntime.reference(row.criteria());
        if(ref.baseline()!=head.baseline()||ref.role()!=role||ref.revision()!=head.revision())throw conflict();
        // 只有这次正在结束的当前真实运行可核旧基线，而不是开放按任意历史版本读取。
        Long committed=jdbc.queryForObject("SELECT COUNT(*) FROM customer_demand_commit_receipt WHERE actor_id=? AND session_id=? AND runtime_revision=?",
                Long.class,key.actor(),key.session(),head.revision());
        if(committed==null||committed!=0)throw conflict(); // 已结束旧轮不借冲突预览开放历史读取。
        var old=baselines.requireBoundVersionForPreview(head.customer(),head.baseline());
        var source=lockedClosureSource(key,head,row);
        var result=json.createObjectNode().put("runId",run).put("sessionId",session)
                .put("customerId",Long.toString(head.customer())).put("baselineDemandVersion",Long.toString(head.baseline()))
                .put("currentDemandVersion",Long.toString(current.version())).put("roleVersion",Long.toString(role))
                .put("runtimeRevision",Long.toString(head.revision())).put("runtimeRef",ref.value())
                .put("conflict",current.version()!=head.baseline());
        var differences=result.putArray("differences");
        for(String field:java.util.List.of("regionRefs","budgetLowerYuan","budgetUpperYuan","exactLayout","preferredLayout","preferredArea","intention")){
            JsonNode oldValue=old.snapshot().path(field),currentValue=current.snapshot().path(field);
            boolean confirmed=source.criteria().has(field)||source.explicitClears().contains(field);
            JsonNode runtimeValue=source.criteria().has(field)?source.criteria().path(field):
                    source.explicitClears().contains(field)?("regionRefs".equals(field)?json.createArrayNode():json.getNodeFactory().nullNode()):oldValue;
            if(oldValue.equals(currentValue)&&(!confirmed||runtimeValue.equals(currentValue)))continue;
            var item=differences.addObject().put("field",field).put("runtimeConfirmed",confirmed);
            item.set("baselineValue",oldValue.isMissingNode()?json.getNodeFactory().nullNode():oldValue);
            item.set("currentValue",currentValue.isMissingNode()?json.getNodeFactory().nullNode():currentValue);
            item.set("runtimeValue",runtimeValue.isMissingNode()?json.getNodeFactory().nullNode():runtimeValue);
        }
        if(management.requireDemandFinalizeHttpRole(head.customer())!=role)throw conflict();
        AuthzRequestScope.requireCurrent();return result;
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
