package com.bkanent.agent.studio;

import com.bkanent.agent.orchestration.*;
import com.bkanent.common.authz.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import static com.bkanent.agent.studio.StudioScopedActionAdapter.*;
import static com.bkanent.agent.studio.StudioConversationEvents.*;
import java.util.*;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 独立冻结命令绑定已正式受理的会话、工作、执行、领域目标及版本；模型不得改变。 */
@Component
@ConditionalOnProperty(name="agent.studio.v3.enabled",havingValue="true")
public class StudioScopedActionExecution implements GoalSource {
    private static final String KIND="V3_SCOPED_ACTION",PREFIX="v3.internal.scoped:";
    public static final Set<String> GOALS=Set.of("VIEWING_BOOKING_CREATE","SIGNING_PRECHECK","SIGNING_DRAFT","MARKETING_INDEPENDENT_TEXT_SUBMIT","MARKETING_DEPARTMENT_APPLICATION","SELLER_INTERVIEW_ELIGIBILITY","SELLER_INTERVIEW_START");
    public static final String CAPABILITY_PREFIX="local:studioScoped_";
    private final StudioRepository db;private final StudioJson json;private final ObjectMapper mapper;
    private final StudioScopedActionTransport transport;private final List<StudioScopedActionAdapter> adapters;
    public StudioScopedActionExecution(StudioRepository db,StudioJson json,ObjectMapper mapper,StudioScopedActionTransport transport,List<StudioScopedActionAdapter> adapters){
        this.db=db;this.json=json;this.mapper=mapper;this.transport=transport;this.adapters=List.copyOf(adapters);
    }
    public static boolean goal(String goal){return goal!=null&&GOALS.contains(goal);}
    private StudioScopedActionAdapter adapter(String goal){
        var matches=adapters.stream().filter(x->x.acceptsGoal(goal)).toList();
        if(matches.size()!=1)throw StudioException.unavailable("本次受限业务入口暂未就绪");return matches.get(0);
    }
    Prepared prepare(String owner,String goal,String instruction,List<Map<String,Object>> explicit,List<Map<String,Object>> resolved){
        if(!goal(goal))return null;var p=adapter(goal).prepare(owner,goal,instruction,explicit,resolved);
        if(p==null)return null;transport.requirePermission(owner,p.action());return p;
    }
    void register(String owner,String cid,String rid,Map<String,Object> receipt,String goal,Prepared p){
        if(!TransactionSynchronizationManager.isActualTransactionActive())throw StudioException.unavailable("原受理事务缺失");
        String work=json.required(receipt.get("workId"),"工作编号",64),run=json.required(receipt.get("runId"),"执行编号",128);
        String session=json.text(db.work(owner,work,false).get("session_id"));String command=PREFIX+json.hash(List.of(owner,cid,rid,work,run));
        var a=new Anchor(owner,cid,work,run,session,"v3-scoped-"+json.hash(List.of(owner,cid,rid,work,run,p.action().name(),p.payloadHash())),p);
        var payload=json.read(json.write(Map.of("goal",goal,"anchor",a,"internalKey",command)));long at=System.currentTimeMillis();
        if(db.update("""
            INSERT INTO studio_command(work_id,owner_id,request_id,request_hash,kind,status,receipt_json,created_at_ms,updated_at_ms)
            VALUES (?,?,?,?,?,?,?,?,?)""",work,owner,command,json.hash(payload),KIND,"ACCEPTED",json.write(payload),at,at)!=1)throw conflict();
    }
    private record Saved(String goal,Anchor anchor,String recordKey,String status,Map<String,Object> raw,Outcome outcome){}
    private Saved find(String owner,Run run){
        var rows=db.queryForList("""
            SELECT c.* FROM studio_command c JOIN studio_work w ON c.owner_id=w.owner_id AND c.work_id=w.work_id
            JOIN studio_v3_work_link l ON l.owner_id=w.owner_id AND l.work_id=w.work_id
            JOIN studio_run r ON r.owner_id=w.owner_id AND r.work_id=w.work_id
            WHERE c.owner_id=? AND c.work_id=? AND c.kind=? AND r.run_id=? AND w.session_id=?""",owner,run.workId(),KIND,run.runId(),run.sessionId());
        if(rows.isEmpty())return null;if(rows.size()!=1)throw conflict();var row=rows.get(0);
        var raw=json.read(json.text(row.get("receipt_json")));String goal=json.text(raw.get("goal")),key=json.text(row.get("request_id"));
        Anchor a=mapper.convertValue(raw.get("anchor"),Anchor.class);
        if(a!=null&&!run.runId().equals(a.run()))return null;
        if(!goal(goal)||a==null||!owner.equals(a.owner())||!run.workId().equals(a.work())||!run.sessionId().equals(a.session())||!key.equals(raw.get("internalKey"))||!key.startsWith(PREFIX)||!json.hash(raw).equals(row.get("request_hash"))
            ||db.queryForList("SELECT work_id FROM studio_v3_work_link WHERE owner_id=? AND work_id=? AND conversation_id=?",a.owner(),a.work(),a.conversation()).size()!=1)throw conflict();
        String status=json.text(row.get("status"));if(!Set.of("ACCEPTED","RUNNING","COMPLETED").contains(status))throw conflict();
        Outcome out=raw.get("outcome")==null?null:mapper.convertValue(raw.get("outcome"),Outcome.class);
        if("COMPLETED".equals(status)!=(out!=null))throw conflict();return new Saved(goal,a,key,status,raw,out);
    }
    private Saved actual(ToolLoopState state){
        if(state==null||state.request==null||state.request.context()==null||!(state.request.context().get("workId") instanceof String work))return null;
        return find(state.userId,new Run(work,state.runId,state.sessionId));
    }
    public boolean admitted(ToolLoopState state){return actual(state)!=null;}
    public void verifyScopeBeforeDispatch(ToolLoopState state){
        var saved=actual(state);if(saved!=null)transport.requirePermission(saved.anchor.owner(),saved.anchor.prepared().action());
    }
    public void admitApproval(ToolLoopState state,com.bkanent.common.agent.ApprovalRequest approval){
        var saved=actual(state);if(saved==null)return;
        if(state.pendingCalls.size()!=1||!state.pendingCalls.get(0).name().equals("studioScoped_"+saved.anchor.prepared().action().name())
                ||!state.pendingCalls.get(0).arguments().matches("\\s*\\{\\s*}\\s*"))throw conflict();
        transport.admitApproval(saved.anchor,new StudioScopedAction.ApprovalAnchor(approval.approvalId(),approval.subjectId(),approval.subjectVersion()));
    }
    public SupervisorCapability capability(ToolLoopState state){
        var saved=actual(state);if(saved==null)return null;var a=saved.anchor;
        String name="studioScoped_"+a.prepared().action().name();
        var definition=ToolDefinition.builder().name(name).description("只执行本次用户明确选择的原业务动词："+a.prepared().action().name()+"。无参数；不代替任何人工审批审核、确认或作答。").inputSchema("{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}").build();
        ToolCallback cb=new ToolCallback(){
            public ToolDefinition getToolDefinition(){return definition;}
            public String call(String input){throw StudioException.invalid("仅通过原执行办理");}
            public String call(String input,ToolContext context){
                if(input==null||!input.matches("\\s*\\{\\s*}\\s*")||context==null||!a.owner().equals(context.getContext().get("userId"))||!a.run().equals(context.getContext().get("runId"))||!a.session().equals(context.getContext().get("sessionId")))throw conflict();
                var current=find(a.owner(),new Run(a.work(),a.run(),a.session()));if(current==null||!a.equals(current.anchor))throw conflict();
                var domain=adapter(current.goal);
                if(current.outcome!=null){if(verified(domain,current)==null)throw StudioException.unavailable("原回执不能核实");return result(current.outcome);}
                // 派发前独占本命令；超时或未知结果不允许再次发送。
                if(!"ACCEPTED".equals(current.status))throw StudioException.conflict("OUTCOME_UNKNOWN","原命令可能已受理，请核对原单");
                var proof=context.getContext().get("studioOriginalApproval");
                if(proof!=null&&!(proof instanceof StudioScopedAction.ApprovalAnchor))throw conflict();
                var ticket=transport.issue(a,(StudioScopedAction.ApprovalAnchor)proof);
                if(db.update("UPDATE studio_command SET status='RUNNING',updated_at_ms=? WHERE owner_id=? AND work_id=? AND request_id=? AND kind=? AND status='ACCEPTED'",System.currentTimeMillis(),a.owner(),a.work(),current.recordKey,KIND)!=1)throw StudioException.conflict("OUTCOME_UNKNOWN","原命令可能已受理，请核对原单");
                var outcome=domain.invoke(a,ticket.command(),ticket.delegation());validate(outcome,a);
                var body=new LinkedHashMap<>(current.raw);body.put("outcome",outcome);var encoded=json.read(json.write(body));
                if(db.update("""
                    UPDATE studio_command SET status='COMPLETED',request_hash=?,receipt_json=?,updated_at_ms=?
                    WHERE owner_id=? AND work_id=? AND request_id=? AND kind=? AND status='RUNNING'
                    """,json.hash(encoded),json.write(encoded),System.currentTimeMillis(),a.owner(),a.work(),current.recordKey,KIND)!=1)throw conflict();
                transport.requirePermission(a.owner(),a.prepared().action());return result(outcome);
            }
        };
        return new SupervisorCapability(CAPABILITY_PREFIX+a.prepared().action().name(),"studio-scoped",a.prepared().action().provider(),"1",cb);
    }
    private String result(Outcome o){return json.write(Map.of("status",o.status(),"meaning","原业务回执已经记录，请在授权结果卡核对；不代表下游审核或人工确认完成。"));}
    private void validate(Outcome o,Anchor a){
        if(o==null||o.type()==null||!o.type().matches("[A-Z][A-Z0-9_]{0,63}")||o.id()==null||o.id().isBlank()||o.id().length()>128||o.version()==null||o.version()<0||!Set.of("SUCCEEDED","FAILED","PENDING").contains(o.status())||o.summary()==null||o.summary().length()>400||o.receiptRef()==null)throw StudioException.unavailable("原业务没有可核实的结构化回执");
        var p=a.prepared();if(!p.targetType().equals(o.type())||!p.targetId().equals(o.id())||p.version()!=o.version())throw conflict();
    }
    private Outcome verified(StudioScopedActionAdapter adapter,Saved saved){
        if(saved.outcome==null)return null;
        try{transport.requirePermission(saved.anchor.owner(),saved.anchor.prepared().action());var o=adapter.read(saved.anchor,saved.outcome);
            if(o==null)return null;validate(o,saved.anchor);if(!saved.outcome.equals(o))throw conflict();
            transport.requirePermission(saved.anchor.owner(),saved.anchor.prepared().action());return o;
        }catch(AuthzException e){if(e.code()==AuthzErrorCode.PERMISSION_DENIED||e.code().httpStatus()==401)return null;throw e;}
        catch(StudioException e){if(Set.of(401,403,404).contains(e.status().value())||"SOURCE_VERSION_CONFLICT".equals(e.code()))return null;throw e;}
    }
    public String actualCompletion(ToolLoopState state){
        var a=actual(state);if(a==null)return null;var o=verified(adapter(a.goal),a);
        return o!=null&&"SUCCEEDED".equals(o.status())?"本次原业务目标已取得实际回执；后续独立审核或确认仍按原流程。":null;
    }
    @Override public List<Goal> read(String owner,Run run){
        var a=find(owner,run);if(a==null)return List.of();var o=verified(adapter(a.goal),a);if(o==null)return List.of();
        return List.of(new Goal("scoped."+a.anchor.prepared().action().name(),1,Set.of(o.type()+":"+o.id()),List.of(o),o.summary()));
    }
    private static StudioException conflict(){return StudioException.conflict("SCOPED_ACTION_CONFLICT","本次精确命令关联已变化，未代办其他业务");}
}
