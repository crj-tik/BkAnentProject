package com.bkanent.agent.studio;

import com.bkanent.agent.service.SupervisorWorkflowQueryService;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/** 通知账只存指针和内容摘要；每次响应仍按当前人和原业务来源读取，历史引用不授予当前权限。 */
@Service
@ConditionalOnProperty(name="agent.studio.v3.enabled",havingValue="true")
public class StudioConversationEvents {
    public record Run(String workId,String runId,String sessionId){}
    public record BusinessRef(String type,String id,Long version){}
    public record Outcome(String type,String id,Long version,String status,String summary,BusinessRef receiptRef){}
    public record Goal(String key,long version,Set<String> expectedRefs,List<Outcome> outcomes,String summary){}
    /** 仅由服务端领域适配提供：必须核对原工作目标、目标全集、实有回执及当前角色。 */
    public interface GoalSource { List<Goal> read(String owner,Run run); }
    private record Notice(String source,long version,Run run,String kind,String status,String summary,List<Map<String,Object>> outcomes,Map<String,Object> decision){}
    private record Cursor(long sequence,String work,String run){}
    private final StudioRepository db;private final StudioJson json;private final StudioConversationService conversations;
    private final SupervisorWorkflowQueryService queries;private final List<GoalSource> sources;
    public StudioConversationEvents(StudioRepository db,StudioJson json,StudioConversationService conversations,SupervisorWorkflowQueryService queries,List<GoalSource> sources){
        this.db=db;this.json=json;this.conversations=conversations;this.queries=queries;this.sources=List.copyOf(sources);
    }
    private static final int BATCH=16;
    public Map<String,Object> read(String owner,String cid,String raw,int size){
        conversations.requireConversation(owner,cid,false);
        if(size<1||size>100)throw StudioException.invalid("每页数量必须在1至100之间");
        Cursor c=cursor(raw);var cache=new HashMap<Run,Map<String,Notice>>();
        // 每次有限读取原工作，不读取其他会话；扫描位置与已交付事件序号分别推进，迟到事实不会回写旧序号。
        var scan=db.queryForList("""
            SELECT DISTINCT r.work_id,r.run_id,w.session_id FROM studio_v3_work_link l
            JOIN studio_work w ON w.owner_id=l.owner_id AND w.work_id=l.work_id
            JOIN studio_run r ON r.owner_id=w.owner_id AND r.work_id=w.work_id
            WHERE l.owner_id=? AND l.conversation_id=? AND (r.work_id>? OR (r.work_id=? AND r.run_id>?))
            ORDER BY r.work_id,r.run_id LIMIT """+" "+(BATCH+1),owner,cid,c.work,c.work,c.run);
        var batch=scan.stream().limit(BATCH).toList();
        for(var x:batch){Run run=run(x);var fresh=load(owner,run);cache.put(run,fresh);if(!fresh.isEmpty())record(owner,cid,fresh.values());}
        String nextWork="",nextRun="";
        if(scan.size()>BATCH){var end=batch.get(batch.size()-1);nextWork=json.text(end.get("work_id"));nextRun=json.text(end.get("run_id"));}
        var rows=db.queryForList("""
            SELECT e.*,w.session_id FROM studio_v3_notice e JOIN studio_v3_work_link l
            ON e.work_id=l.work_id AND e.owner_id=l.owner_id AND e.conversation_id=l.conversation_id
            JOIN studio_work w ON w.owner_id=e.owner_id AND w.work_id=e.work_id
            WHERE e.owner_id=? AND e.conversation_id=? AND e.seq_id>? ORDER BY e.seq_id LIMIT """+" "+(size+1),owner,cid,c.sequence);
        long sequence=c.sequence;List<Map<String,Object>> visible=new ArrayList<>();
        for(var row:rows.stream().limit(size).toList()){
            sequence=json.number(row.get("seq_id"));Run run=run(row);
            String key=json.text(row.get("source_key"));var now=cache.computeIfAbsent(run,r->load(owner,r)).get(key);
            // 撤权后的正文、已处理的审批按钮或过时版本不得由过去的通知指针还原。
            if(now==null||now.version!=json.number(row.get("source_version")))continue;
            var m=body(now);if(!shape(now).equals(row.get("shape_hash")))throw StudioException.conflict("SOURCE_VERSION_CONFLICT","同版业务事实已改变，请核实原回执");
            m.put("eventId",row.get("event_id"));m.put("version",now.version);m.put("conversationId",cid);m.put("createdAt",json.instant(json.number(row.get("created_at_ms"))));visible.add(m);
        }
        var watermark=encode(new Cursor(sequence,nextWork,nextRun));
        var result=json.page(visible,rows.size()>size||scan.size()>BATCH?watermark:null);result.put("watermark",watermark);return result;
    }
    private Map<String,Notice> load(String owner,Run run){
        var out=new LinkedHashMap<String,Notice>();var view=queries.findWorkflow(run.runId,owner);
        if(view.isPresent()){
            var v=view.get();if(!run.runId.equals(v.taskId())||!run.sessionId.equals(v.sessionId()))throw StudioException.unavailable("原运行关联不一致");
            var a=v.pendingApproval();
            if(a!=null&&"WAITING_USER_APPROVAL".equals(v.workflowStatus())&&run.runId.equals(a.taskId())&&run.sessionId.equals(a.sessionId())&&"TOOL_BATCH".equals(a.subjectType())&&"TOOL_CALL".equals(a.approvalType())){
                // 仅已有工具审批节点，绝不采用模型“请确认”文本生成待办。
                String key="approval:"+a.approvalId();out.put(key,new Notice(key,1,run,"DECISION_REQUIRED","WAITING_DECISION","原工作有一项工具调用待审批。",List.of(),Map.of("id",a.approvalId(),"runId",run.runId,"nodeId","ApprovalGate")));
            }
            var stop=json.object(v.orchestration().get("authorizationStop"));
            if("FAILED".equals(v.workflowStatus())&&"AUTHORIZATION_INVALIDATED".equals(stop.get("kind"))){
                // 只有原始已验授权的失效投影才可报错；不将下游未知结果冒称失败或业务完成。
                String key="auth-stop:"+run.runId;
                var removed=stop.get("revokedPermissionCodes") instanceof Collection<?> values?values.stream().filter(String.class::isInstance).map(String.class::cast).filter(code->code.matches("[a-zA-Z0-9_.:-]{1,100}")).limit(20).toList():List.<String>of();
                String message=removed.isEmpty()?"原执行授权已失效，具体权限尚不能核实。":"已撤回原权限："+String.join("、",removed)+"。";
                out.put(key,new Notice(key,1,run,"AUTHORIZATION_STOP","FAILED",message+"上游已办理事实保留；下游结果未核实。",List.of(),null));
            }
        }
        for(var source:sources)for(var goal:source.read(owner,run)){
            var event=validate(run,goal);if(out.putIfAbsent(event.source,event)!=null)throw StudioException.unavailable("业务目标来源不唯一");
        }return out;
    }
    private Notice validate(Run run,Goal goal){
        if(goal==null||goal.key==null||goal.key.isBlank()||goal.key.length()>128||goal.version<1||goal.expectedRefs==null||goal.expectedRefs.isEmpty()||goal.outcomes==null)throw StudioException.unavailable("未核实工作目标集合");
        Set<String> found=new HashSet<>();var results=new ArrayList<Map<String,Object>>();int pass=0,pending=0;
        for(var o:goal.outcomes){
            if(o.type==null||!o.type.matches("[A-Z][A-Z0-9_]{0,63}")||o.id==null||o.id.isBlank()||o.id.length()>128||o.version!=null&&o.version<0||!found.add(o.type+":"+o.id)||!Set.of("SUCCEEDED","FAILED","PENDING").contains(o.status))throw StudioException.unavailable("逐项回执无效或重复");
            if(!"PENDING".equals(o.status)&&o.receiptRef==null)throw StudioException.unavailable("缺少业务事实原回执");
            var ref=new LinkedHashMap<String,Object>();ref.put("type",o.type);ref.put("id",o.id);if(o.version!=null)ref.put("version",o.version);
            var item=new LinkedHashMap<String,Object>();item.put("ref",ref);item.put("status",o.status);item.put("summary",o.summary);if(o.receiptRef!=null){
                var r=o.receiptRef;
                if(r.type==null||!r.type.matches("[A-Z][A-Z0-9_]{0,63}")||r.id==null||r.id.isBlank()||r.id.length()>128||r.version!=null&&r.version<0)throw StudioException.unavailable("业务回执引用无效");
                var original=new LinkedHashMap<String,Object>();original.put("type",r.type);original.put("id",r.id);if(r.version!=null)original.put("version",r.version);item.put("receiptRef",original);
            }
            results.add(item);if("SUCCEEDED".equals(o.status))pass++;if("PENDING".equals(o.status))pending++;
        }
        if(!found.equals(goal.expectedRefs))throw StudioException.unavailable("逐对象结果未覆盖原始目标清单");
        String status=pass==results.size()?"SUCCEEDED":pass==0&&pending==0?"FAILED":"PARTIAL";
        results.sort(Comparator.comparing(i->json.write(i.get("ref"))));
        return new Notice("goal:"+goal.key,goal.version,run,"WORK_RESULT",status,goal.summary,List.copyOf(results),null);
    }
    private void record(String owner,String cid,Collection<Notice> events){
        db.transaction(()->{conversations.requireConversation(owner,cid,true);
            for(var n:events){String event=json.hash(List.of(owner,cid,n.run.workId,n.run.runId,n.source));String digest=shape(n);
                var rows=db.queryForList("SELECT shape_hash FROM studio_v3_notice WHERE event_id=? AND source_version=?",event,n.version);
                if(!rows.isEmpty()){
                    if(!digest.equals(rows.get(0).get("shape_hash")))throw StudioException.conflict("SOURCE_VERSION_CONFLICT","同版事实摘要不一致");continue;
                }
                long at=System.currentTimeMillis();db.update("INSERT INTO studio_v3_notice(owner_id,conversation_id,work_id,run_id,source_key,event_id,source_version,shape_hash,created_at_ms) VALUES (?,?,?,?,?,?,?,?,?)",owner,cid,n.run.workId,n.run.runId,n.source,event,n.version,digest,at);
                conversations.touch(owner,cid,at);
            }return null;});
    }
    // 撤权诊断文案只能按当前安全快照临时重算，后续可见权限细节变化不是原事实变更。
    private String shape(Notice n){var m=body(n);if("AUTHORIZATION_STOP".equals(n.kind))m.remove("summary");return json.hash(m);}
    private Map<String,Object> body(Notice n){var out=new LinkedHashMap<String,Object>();out.put("workId",n.run.workId);out.put("runId",n.run.runId);out.put("kind",n.kind);out.put("status",n.status);out.put("summary",n.summary);out.put("objectOutcomes",n.outcomes);if(n.decision!=null)out.put("decisionRef",n.decision);return out;}
    private Run run(Map<String,Object> row){return new Run(json.text(row.get("work_id")),json.text(row.get("run_id")),json.text(row.get("session_id")));}
    private Cursor cursor(String raw){if(raw==null||raw.isEmpty())return new Cursor(0,"","");try{if(raw.length()>640)throw new IllegalArgumentException();var plain=new String(Base64.getUrlDecoder().decode(raw),StandardCharsets.UTF_8).split("\\|",-1);long seq=Long.parseLong(plain[0]);if(seq<0||plain.length!=3||plain[1].length()>64||plain[2].length()>128)throw new IllegalArgumentException();return new Cursor(seq,plain[1],plain[2]);}catch(Exception e){throw StudioException.invalid("通知游标无效");}}
    private String encode(Cursor c){return Base64.getUrlEncoder().withoutPadding().encodeToString((c.sequence+"|"+c.work+"|"+c.run).getBytes(StandardCharsets.UTF_8));}
}
