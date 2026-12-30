package com.bkanent.agent.studio;

import com.bkanent.agent.orchestration.*;
import com.bkanent.agent.registry.AgentRegistry;
import com.bkanent.agent.service.*;
import com.bkanent.agent.memory.MemoryStoreClient;
import com.bkanent.common.agent.*;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.marketing.StudioMarketingGeneration;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Component;
import java.util.*;
import static com.bkanent.common.marketing.StudioMarketingGeneration.*;

/** 复用真实营销 Agent 的显式原技能，业务写入能力仍不出现在本次工具范围。 */
@Component
@ConditionalOnExpression("${agent.studio.v3.enabled:false} and ${agent.studio.v3.marketing-generation-enabled:false}")
public final class StudioMarketingGenerationExecution implements StudioConversationEvents.GoalSource {
    public static final String GOAL=StudioMarketingGenerationAdmission.GOAL;
    // 原 A2A id 仅在本目标定向工具快照可见；protocol 不走通用 Card 任意参数校验或调用。
    public static final String CAPABILITY="a2a:marketing-agent";
    private final StudioMarketingGenerationAdmission admission;private final StudioRepository db;
    private final StudioJson json;private final ObjectMapper mapper;private final AgentRegistry registry;
    private final A2aExecutionService a2a;private final SupervisorWorkflowQueryService queries;
    private final MemoryStoreClient memory;private final StudioArtifactsService artifacts;
    public StudioMarketingGenerationExecution(StudioMarketingGenerationAdmission admission,StudioRepository db,StudioJson json,ObjectMapper mapper,
            AgentRegistry registry,A2aExecutionService a2a,SupervisorWorkflowQueryService queries,MemoryStoreClient memory,StudioArtifactsService artifacts){
        this.admission=admission;this.db=db;this.json=json;this.mapper=mapper;this.registry=registry;this.a2a=a2a;
        this.queries=queries;this.memory=memory;this.artifacts=artifacts;
    }
    public void requireAllowed(String owner){admission.requireAllowed(owner);admission.requireCard(registry.getByAgentId(AGENT).orElse(null));}
    public static boolean eligible(String text,List<Map<String,Object>> refs,List<Map<String,Object>> resolved){
        return StudioMarketingGenerationAdmission.eligible(text,refs,resolved);
    }
    public static boolean affirmative(String text){return StudioMarketingGenerationAdmission.platform(text)!=null;}
    public void register(String owner,String cid,Map<String,Object> receipt,String text,Map<String,Object> resolved){
        requireAllowed(owner);admission.register(owner,cid,receipt,text,resolved);
    }
    private StudioMarketingGenerationAdmission.Anchor goal(ToolLoopState state){
        if(state==null||state.request==null||state.request.context()==null||!(state.request.context().get("workId") instanceof String work))return null;
        return admission.find(state.userId,work,state.runId,state.sessionId);
    }
    public boolean admitted(ToolLoopState state){return goal(state)!=null;}
    public SupervisorCapability capability(ToolLoopState state){
        var a=goal(state);if(a==null)return null;
        var peer=registry.getByAgentId(AGENT).orElseThrow(StudioException::missing);
        admission.requireCard(peer);admission.source(a,true);
        var definition=ToolDefinition.builder().name("generateSelectedMarketingDraft")
                .description("只为本次已绑定的一套当前在售房源和明确平台调用原 marketing-draft 技能生成文案工件。不需要任何参数；不会保存营销工作稿、送审或发布。")
                .inputSchema("{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}").build();
        ToolCallback callback=new ToolCallback(){
            public ToolDefinition getToolDefinition(){return definition;}
            public String call(String input){throw StudioMarketingGenerationAdmission.deny();}
            public String call(String input,ToolContext current){
                if(current==null||!a.owner().equals(current.getContext().get("userId"))||!a.run().equals(current.getContext().get("runId"))
                        ||!a.session().equals(current.getContext().get("sessionId"))||input==null||!input.matches("\\s*\\{\\s*\\}\\s*"))throw StudioMarketingGenerationAdmission.deny();
                String call=json.required(current.getContext().get("callId"),"原调用编号",128);
                String trace=json.required(current.getContext().get("traceId"),"原追踪编号",128);
                var target=registry.getByAgentId(AGENT).orElseThrow(StudioException::missing);
                var request=admission.begin(a,target,call,trace);
                java.util.function.Consumer<com.bkanent.agent.client.AcceptedA2aTask> observer=null;
                if(current.getContext().get("acceptedTaskRecorder") instanceof java.util.function.Consumer<?> recorder){
                    @SuppressWarnings("unchecked") var typed=(java.util.function.Consumer<com.bkanent.agent.client.AcceptedA2aTask>)recorder;observer=typed;
                }
                var original=a2a.invokeStudioMarketingGeneration(target,request,observer);
                var source=admission.verifyRequest(target,request);
                var response=normalize(source,request,original);
                admission.record(a,request,response.structuredOutput());return json.write(response);
            }
        };
        return new SupervisorCapability(CAPABILITY,"studio-scoped",AGENT,peer.agentCard().version(),callback);
    }
    /** 模型只能给文案。业务号、平台及房源版本由原受权来源核实并固化，不信自报发布或创建状态。 */
    static AgentTaskInvokeResponse normalize(Source source,AgentTaskInvokeRequest request,AgentTaskInvokeResponse original){
        if(original==null||!"COMPLETED".equals(original.status())||!AGENT.equals(original.agentId())
                ||!source.sessionId().equals(original.sessionId())||original.structuredOutput()==null)throw StudioException.unavailable("未取得原营销生成工件");
        var raw=original.structuredOutput();Object body=raw.get("draftText");
        if(!"copy_draft".equals(raw.get("contentType"))||!source.listingId().equals(String.valueOf(raw.get("listingId")))
                ||!source.platform().equals(raw.get("platform"))||!(body instanceof String text)||text.isBlank()||text.codePointCount(0,text.length())>10000)
            throw StudioException.unavailable("原营销生成结果未匹配本次房源及平台");
        var clean=new LinkedHashMap<String,Object>();clean.put("contentType","copy_draft");clean.put("draftText",text);
        clean.put("listingId",source.listingId());clean.put("platform",source.platform());clean.put("generationSource",source.fields());
        return new AgentTaskInvokeResponse(source.sessionId(),request.taskId(),AGENT,"COMPLETED",clean,List.of(),List.of(),
                "本次只生成原营销文案工件，尚未保存业务稿或送审。",request.traceId());
    }
    private boolean exact(StudioMarketingGenerationAdmission.Anchor a,ArtifactQueryResponse result,String hash){
        if(result==null||result.meta()==null)return false;var m=result.meta();
        return a.run().equals(m.taskId())&&a.session().equals(m.sessionId())&&AGENT.equals(m.agentId())&&"copy_draft".equals(m.artifactType())
                &&m.version()!=null&&m.version()==1&&hash.equals(json.hash(mapper.convertValue(result.content(),Map.class)));
    }
    public String actualCompletion(ToolLoopState state){
        var a=goal(state);if(a==null)return null;
        try{
            admission.source(a,true);String hash=admission.completedHash(a);if(hash==null)return null;
            long found=state.artifactIds.stream().distinct().filter(id->memory.findTaskArtifact(a.run(),a.session(),id).filter(v->exact(a,v,hash)).isPresent()).count();
            return found==1?"已生成本次营销原文案工件。没有保存业务稿、送审或发布。":null;
        }catch(StudioException|AuthzException rejected){return null;}
    }
    private record Revision(String series,String revision,long version){}
    private List<Revision> revisions(StudioMarketingGenerationAdmission.Anchor a){
        admission.source(a,false);String hash=admission.completedHash(a);if(hash==null)return List.of();
        var originals=queries.listArtifacts(a.run(),a.owner()).stream().filter(x->AGENT.equals(x.agentId())&&a.run().equals(x.taskId())
                &&a.session().equals(x.sessionId())&&"copy_draft".equals(x.artifactType())&&Integer.valueOf(1).equals(x.versionNo())
                &&hash.equals(json.hash(json.read(x.contentJson())))&&queries.savedMarketingCopy(a.owner(),a.session(),a.run(),x.artifactId(),1).isPresent()).toList();
        if(originals.size()!=1)return List.of();
        artifacts.syncMarketingGenerationRun(a.owner(),a.work(),a.run());
        var rows=db.queryForList("""
                SELECT s.series_id,r.revision_id,r.version_no FROM studio_artifact_series s
                JOIN studio_artifact_revision r ON r.series_id=s.series_id
                WHERE s.owner_id=? AND s.work_id=? AND s.source_artifact_id=? AND s.artifact_type='marketing.draft'
                  AND r.task_id=? AND r.origin='AGENT' AND r.version_no=1
                """,a.owner(),a.work(),originals.get(0).artifactId(),a.run());
        if(rows.size()!=1)return List.of();
        var item=rows.get(0);return List.of(new Revision(json.text(item.get("series_id")),json.text(item.get("revision_id")),json.number(item.get("version_no"))));
    }
    private StudioMarketingGenerationAdmission.Anchor scoped(String owner,String cid,String work,String run){
        var w=db.work(owner,work,false);var a=admission.find(owner,work,run,json.text(w.get("session_id")));
        if(a==null||!cid.equals(a.cid()))throw StudioException.missing();
        return a;
    }
    private Map<String,Object> actual(StudioMarketingGenerationAdmission.Anchor a,Revision rev){
        var result=artifacts.get(a.owner(),rev.series(),rev.version());
        if(!a.work().equals(result.get("workId"))||!a.run().equals(result.get("taskId"))||!rev.revision().equals(result.get("revisionId"))
                ||!"marketing.draft".equals(result.get("type"))||!"AGENT".equals(result.get("origin")))throw StudioException.missing();
        admission.source(a,false);return result;
    }
    public Map<String,Object> list(String owner,String cid,String work,String run){
        var a=scoped(owner,cid,work,run);return json.page(revisions(a).stream().map(r->actual(a,r)).toList(),null);
    }
    public Map<String,Object> detail(String owner,String cid,String work,String run,String series,long version,String revision){
        var a=scoped(owner,cid,work,run);
        var selected=revisions(a).stream().filter(r->series.equals(r.series())&&version==r.version()&&revision.equals(r.revision())).toList();
        if(selected.size()!=1)throw StudioException.missing();return actual(a,selected.get(0));
    }
    @Override public List<StudioConversationEvents.Goal> read(String owner,StudioConversationEvents.Run run){
        var a=admission.find(owner,run.workId(),run.runId(),run.sessionId());if(a==null)return List.of();
        try{
            var revisions=revisions(a);if(revisions.size()!=1)return List.of();
            var ref=revisions.get(0);actual(a,ref);
            String summary="原营销文案工件已生成，可以核对；未保存业务稿、送审或发布。";
            var receipt=new StudioConversationEvents.BusinessRef("ARTIFACT",ref.series(),ref.version());
            return List.of(new StudioConversationEvents.Goal("marketing-generated:"+ref.series(),ref.version(),
                    Set.of("MARKETING_GENERATED_ARTIFACT:"+ref.series()),List.of(new StudioConversationEvents.Outcome(
                        "MARKETING_GENERATED_ARTIFACT",ref.series(),ref.version(),"SUCCEEDED",summary,receipt)),summary));
        }catch(StudioException|AuthzException denied){return List.of();}
    }
}
