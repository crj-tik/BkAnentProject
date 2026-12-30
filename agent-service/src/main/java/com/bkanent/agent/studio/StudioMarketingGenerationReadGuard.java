package com.bkanent.agent.studio;

import com.bkanent.agent.memory.MemoryStoreClient;
import com.bkanent.agent.workflow.GraphCheckpointStore;
import com.bkanent.common.agent.ArtifactQueryResponse;
import com.bkanent.common.agent.WorkflowStatus;
import com.bkanent.common.marketing.StudioMarketingGeneration;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import java.util.*;

/**
 * 新纯生成工件沿用原读接口，但不能凭旧缓存或派生正文绕开当前权限。
 * 仅服务端保留用途账证明是新工件；不依赖客户端自报标记，也不回调原成果查询服务。
 * 独立生成关闭时仍识别原保留用途账并拒绝无权读取。旧稿无这份账，沿用原规则。
 */
@Component
public final class StudioMarketingGenerationReadGuard {
    public static final String HIDDEN="原营销生成工件当前不可读取。";
    public record Ref(String workId,String runId,String sessionId,String listingId,long listingVersion,String conversationId){}
    private final StudioRepository db;private final StudioJson json;
    private final ObjectProvider<StudioMarketingGenerationAdmission> admissions;
    private final GraphCheckpointStore checkpoints;private final MemoryStoreClient memory;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private ObjectProvider<com.bkanent.common.rpc.AuthPermissionRpcService> streamAuth;
    public StudioMarketingGenerationReadGuard(StudioRepository db,StudioJson json,ObjectProvider<StudioMarketingGenerationAdmission> admissions,
                                                GraphCheckpointStore checkpoints,MemoryStoreClient memory){
        this.db=db;this.json=json;this.admissions=admissions;this.checkpoints=checkpoints;this.memory=memory;
    }
    private record Verified(StudioMarketingGenerationAdmission admission,StudioMarketingGenerationAdmission.Anchor anchor){}
    private Verified locate(String owner,String run,String session,String work){
        if(run==null||run.isBlank())return null;
        var rows=db.queryForList("SELECT owner_id,work_id,receipt_json FROM studio_command WHERE request_id=? AND kind=?",
                StudioMarketingGenerationAdmission.goalKey(json,run),StudioMarketingGenerationAdmission.KIND);
        if(rows.isEmpty())return null;
        if(rows.size()!=1||!owner.equals(json.text(rows.get(0).get("owner_id"))))throw StudioException.missing();
        var row=rows.get(0);String originalWork=json.text(row.get("work_id"));String originalSession=json.text(json.read(json.text(row.get("receipt_json"))).get("session"));
        if(work!=null&&!work.equals(originalWork)||session!=null&&!session.equals(originalSession))throw StudioException.missing();
        var admission=admissions.getIfAvailable();
        if(admission==null)throw StudioException.missing();
        var a=admission.find(owner,originalWork,run,originalSession);
        if(a==null)throw StudioException.missing();
        admission.referenceSource(a);
        return new Verified(admission,a);
    }
    private boolean identity(StudioMarketingGenerationAdmission.Anchor a,ArtifactQueryResponse raw,String artifact){
        if(raw==null||raw.meta()==null)return false;var m=raw.meta();
        return artifact.equals(m.artifactId())&&a.run().equals(m.taskId())&&a.session().equals(m.sessionId())
                &&StudioMarketingGeneration.AGENT.equals(m.agentId())&&Integer.valueOf(1).equals(m.version());
    }
    private record Proof(ArtifactQueryResponse primary,Set<String> originalIds){}
    private Proof original(Verified v){
        var a=v.anchor();var state=checkpoints.load(a.run()).orElseThrow(StudioException::missing);
        if(!a.owner().equals(state.userId())||!a.run().equals(state.taskId())||!a.session().equals(state.sessionId())
                ||state.workflowStatus()!=WorkflowStatus.COMPLETED||state.artifactIds()==null)throw StudioException.missing();
        String hash=v.admission().completedHash(a);if(hash==null)throw StudioException.missing();
        var ids=new LinkedHashSet<>(state.artifactIds());var raw=new ArrayList<ArtifactQueryResponse>();
        for(String id:ids){
            var result=memory.findTaskArtifact(a.run(),a.session(),id).orElse(null);
            if(identity(a,result,id)&&"copy_draft".equals(result.meta().artifactType())&&hash.equals(json.hash(json.object(result.content()))))raw.add(result);
        }
        if(raw.size()!=1)throw StudioException.missing();
        v.admission().referenceSource(a);return new Proof(raw.get(0),Set.copyOf(ids));
    }
    private Ref ref(Verified v){var a=v.anchor();return new Ref(a.work(),a.run(),a.session(),a.listing(),a.rowVersion(),a.cid());}
    /** 空值表示历史原稿，不表示某个新工件已获权。 */
    public Optional<Ref> requireArtifact(String owner,String run,String session,String work,String artifact,Integer version){
        var v=locate(owner,run,session,work);if(v==null)return Optional.empty();
        var a=v.anchor();var proof=original(v);
        if(artifact==null||!Integer.valueOf(1).equals(version)||!proof.originalIds().contains(artifact))throw StudioException.missing();
        var primary=proof.primary();
        if(!artifact.equals(primary.meta().artifactId())){
            // 原 PersistArtifactsNode 的正文派生件仍须匹配已签主工件和原调用关系。
            var derived=memory.findTaskArtifact(a.run(),a.session(),artifact).orElse(null);
            var primarySource=primary.meta().metadata()==null?null:primary.meta().metadata().get("sourceArtifactId");
            var body=json.object(primary.content());
            if(!identity(a,derived,artifact)||!"copy_draft_body".equals(derived.meta().artifactType())||primarySource==null
                    ||derived.meta().metadata()==null||!(primarySource+":copy_draft_body").equals(derived.meta().metadata().get("sourceArtifactId"))
                    ||!json.hash(Map.of("platform",body.get("platform"),"draftText",body.get("draftText"),"appliedFeedback",""))
                            .equals(json.hash(json.object(derived.content()))))throw StudioException.missing();
        }
        v.admission().referenceSource(a);return Optional.of(ref(v));
    }
    public boolean visibleRun(String owner,String run){
        try{
            var v=locate(owner,run,null,null);if(v==null)return true;
            var checkpoint=checkpoints.load(run).orElse(null);
            if(checkpoint!=null&&checkpoint.workflowStatus()==WorkflowStatus.COMPLETED)original(v);
            return true;
        }catch(RuntimeException denied){return false;}
    }
    /** 无明确 task 的原会话回放也不能绕过同一原 session 中新生成工件的撤权。 */
    public boolean visibleSession(String owner,String session,String task){
        if(task!=null&&!task.isBlank())return visibleRun(owner,task);
        try{
            var rows=db.queryForList("SELECT r.run_id FROM studio_work w JOIN studio_run r ON w.owner_id=r.owner_id AND w.work_id=r.work_id WHERE w.owner_id=? AND w.session_id=?",owner,session);
            return rows.stream().allMatch(row->visibleRun(owner,json.text(row.get("run_id"))));
        }catch(RuntimeException unavailable){return false;}
    }
    /**
     * 原订阅发送/回放仍复用现有 emitter，仅对本事件的可信纯生成原运行逐次验证。
     * 旧连接可能早于撤权，不能只用连接首次验过的角色；再次查原 Auth 纯角色且保留短票校验。
     * 不捕获用户令牌、不新建订阅或后台授权服务，已先前交付的信息不可撤回。
     */
    public java.util.function.Predicate<com.bkanent.common.agent.SessionStreamEvent> streamGuard(String session,String requestedTask){
        var captured=com.bkanent.agent.authorization.AgentAuthorizationScope.current();
        return event->{
            try{
                String run=null;
                for(String candidate:List.of(json.text(requestedTask),json.text(event.parentTaskId()),json.text(event.taskId()))){
                    if(candidate.isBlank())continue;
                    var mark=db.queryForList("SELECT owner_id,work_id FROM studio_command WHERE request_id=? AND kind=?",
                            StudioMarketingGenerationAdmission.goalKey(json,candidate),StudioMarketingGenerationAdmission.KIND);
                    if(!mark.isEmpty()){run=candidate;break;}
                }
                if(run==null)return true; // 无可信 marker 的原旧流保持原样。
                if(captured==null||streamAuth==null)return false;
                var auth=streamAuth.getIfAvailable();if(auth==null)return false;
                try(var opened=com.bkanent.agent.authorization.AgentAuthorizationScope.open(captured)){
                    String actor=captured.requireActor(null);Long user=Long.valueOf(actor);
                    for(String permission:List.of(StudioMarketingGeneration.OPERATION,"listing.read","agent.workflow.read","agent.workflow.artifact.read"))
                        if(!auth.hasPermission(user,permission))return false;
                    var original=locate(actor,run,session,null);
                    if(original==null)return false;
                    return visibleRun(actor,run);
                }
            }catch(Exception denied){return false;}
        };
    }
    public boolean visibleArtifact(String owner,String run,String session,String artifact,Integer version){
        try{requireArtifact(owner,run,session,null,artifact,version);return true;}catch(RuntimeException denied){return false;}
    }
    public void requireProjection(String owner,String work,String run,String session,String sourceArtifact){
        try{requireArtifact(owner,run,session,work,sourceArtifact,1);}
        catch(com.bkanent.common.authz.AuthzException denied){throw StudioException.missing();}
    }
    public boolean visibleProjection(String owner,String series){
        var rows=db.queryForList("""
                SELECT s.work_id,s.source_artifact_id,r.task_id,w.session_id
                FROM studio_artifact_series s JOIN studio_artifact_revision r ON r.series_id=s.series_id AND r.version_no=1
                JOIN studio_work w ON s.owner_id=w.owner_id AND s.work_id=w.work_id
                WHERE s.owner_id=? AND s.series_id=?
                """,owner,series);
        if(rows.size()!=1)return false;var row=rows.get(0);
        try{requireProjection(owner,json.text(row.get("work_id")),json.text(row.get("task_id")),json.text(row.get("session_id")),json.text(row.get("source_artifact_id")));return true;}
        catch(RuntimeException denied){return false;}
    }
    public String assistantText(String owner,String run,String text){return visibleRun(owner,run)?text:HIDDEN;}
}
