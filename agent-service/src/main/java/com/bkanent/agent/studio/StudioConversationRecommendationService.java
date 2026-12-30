package com.bkanent.agent.studio;

import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.common.authz.AuthzException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.util.*;

/** V3 只验证私有会话和原工作成果关系，候选、原报告、选择、幂等及领域验权仍走原实现。 */
@Service
@ConditionalOnProperty(name="agent.studio.v3.enabled",havingValue="true")
public final class StudioConversationRecommendationService implements StudioConversationEvents.GoalSource {
    public static final String RECOMMEND="LISTING_RECOMMENDATION", COMPARE="LISTING_RECOMMENDATION_COMPARE_PAIR";
    private static final String MARKER="V3_RECOMMENDATION_GOAL", MARKER_PREFIX="v3.internal.recommendation:";
    private static final String RECOMMENDATION="listing.recommendation", REPORT="listing.comparison";
    private final StudioRepository db;
    private final StudioJson json;
    private final StudioArtifactsService artifacts;
    private final StudioCommandService commands;
    private final StudioRecommendationSourceReader reader;

    public StudioConversationRecommendationService(StudioRepository db,StudioJson json,StudioArtifactsService artifacts,
                                                     StudioCommandService commands,StudioRecommendationSourceReader reader){
        this.db=db;this.json=json;this.artifacts=artifacts;this.commands=commands;this.reader=reader;
    }

    record Anchor(String owner,String conversation,String work,String run,String session) {}
    private Anchor scope(String owner,String conversation,String work,String run) {
        var current=AgentAuthorizationScope.current();
        if(current==null)throw StudioException.missing();
        current.requireActor(owner);
        var rows=db.queryForList("""
                SELECT w.session_id,l.conversation_id FROM studio_run r
                JOIN studio_work w ON r.owner_id=w.owner_id AND r.work_id=w.work_id
                JOIN studio_v3_work_link l ON l.owner_id=w.owner_id AND l.work_id=w.work_id
                JOIN studio_v3_conversation c ON c.owner_id=l.owner_id AND c.conversation_id=l.conversation_id
                WHERE r.owner_id=? AND r.work_id=? AND r.run_id=? AND l.conversation_id=?
                """,owner,work,run,conversation);
        if(rows.size()!=1)throw StudioException.missing();
        String session=json.text(rows.get(0).get("session_id"));
        var signed=current.session().context();
        if((signed.runId()!=null||signed.sessionId()!=null)&&(!run.equals(signed.runId())||!session.equals(signed.sessionId())))
            throw StudioException.missing();
        return new Anchor(owner,conversation,work,run,session);
    }
    /** 当前运行的原推荐登记是范围上限；它不等于已有候选、成果或任何房源写权限。 */
    public boolean admitted(com.bkanent.agent.orchestration.ToolLoopState state){
        if(state==null||state.request==null||state.request.context()==null||!(state.request.context().get("workId") instanceof String work))return false;
        var links=db.queryForList("SELECT conversation_id FROM studio_v3_work_link WHERE owner_id=? AND work_id=?",state.userId,work);
        if(links.size()!=1)return false;
        var a=scope(state.userId,json.text(links.get(0).get("conversation_id")),work,state.runId);
        return a.session().equals(state.sessionId)&&goal(a)!=null;
    }
    private String markerKey(String run){return MARKER_PREFIX+json.hash(run);}
    private Map<String,Object> marker(Anchor a,String goal){
        return Map.of("goal",goal,"workId",a.work(),"runId",a.run(),"sessionId",a.session(),"conversationId",a.conversation());
    }
    /** 与原 NEW_WORK/Run 落账同一事务；这里记录目标类型而非成功或模型自报领域结果。 */
    void register(String owner,String cid,Map<String,Object> accepted,String goal) {
        if(!Set.of(RECOMMEND,COMPARE).contains(goal)||!"NEW_WORK".equals(accepted.get("intent")))
            throw StudioException.invalid("推荐目标关联无效");
        var a=scope(owner,cid,json.text(accepted.get("workId")),json.text(accepted.get("runId")));
        var mark=marker(a,goal);var id=markerKey(a.run());
        var previous=db.command(owner,a.work(),id);
        if(previous!=null){
            if(!MARKER.equals(previous.get("kind"))||!json.hash(mark).equals(previous.get("request_hash"))
                    ||!mark.equals(json.read(json.text(previous.get("receipt_json")))))throw StudioException.missing();
            return;
        }
        long now=System.currentTimeMillis();
        db.update("INSERT INTO studio_command(work_id,owner_id,request_id,request_hash,kind,status,receipt_json,created_at_ms,updated_at_ms) VALUES (?,?,?,?,?,?,?,?,?)",
                a.work(),owner,id,json.hash(mark),MARKER,"ACCEPTED",json.write(mark),now,now);
    }
    private String goal(Anchor a) {
        var found=db.command(a.owner(),a.work(),markerKey(a.run()));
        if(found==null)return null;
        if(!MARKER.equals(found.get("kind"))||!"ACCEPTED".equals(found.get("status")))throw StudioException.missing();
        var saved=json.read(json.text(found.get("receipt_json")));
        String type=json.text(saved.get("goal"));
        var expected=marker(a,type);
        if(!Set.of(RECOMMEND,COMPARE).contains(type)||!saved.equals(expected)||!json.hash(expected).equals(found.get("request_hash")))
            throw StudioException.missing();
        return type;
    }

    private record Revision(String series,String revision,long version,String type,String origin,long context,Map<String,Object> content){}
    private Revision exact(Anchor a,String series,long version,String revision) {
        var rows=db.queryForList("""
                SELECT s.series_id,s.artifact_type,s.source_artifact_id,r.revision_id,r.version_no,r.origin,r.context_revision,r.content_json
                FROM studio_artifact_series s JOIN studio_artifact_revision r ON r.series_id=s.series_id
                WHERE s.owner_id=? AND s.work_id=? AND r.task_id=? AND s.series_id=? AND r.version_no=? AND r.revision_id=?
                """,a.owner(),a.work(),a.run(),series,version,revision);
        if(rows.size()!=1)throw StudioException.missing();
        var row=rows.get(0);String type=json.text(row.get("artifact_type")),origin=json.text(row.get("origin"));
        var content=json.read(json.text(row.get("content_json")));
        if(RECOMMENDATION.equals(type)){
            if(!"AGENT".equals(origin)||row.get("source_artifact_id")==null
                    ||!Set.of("READY","NO_CANDIDATES").contains(content.get("outcome")))throw StudioException.missing();
            // 与原 PairService 锚点相同的领域引用，不接受格式近似或无原来源的推荐工件。
            var actual=jsonTree(content);
            if(!actual.at("/recommendationRef/artifactId").asText().matches("rec-[a-f0-9-]{36}")
                    ||actual.at("/recommendationRef/version").asLong()!=1
                    ||!actual.path("criteriaHash").asText().matches("[a-f0-9]{64}"))throw StudioException.missing();
            if(!actual.has("customerMatchSource")){
                var candidates=actual.path("candidates");
                if(!candidates.isArray()||("READY".equals(content.get("outcome"))==candidates.isEmpty())
                        ||!actual.path("criteriaHash").asText().equals(com.bkanent.common.a2a.workflow.MatchingCandidateProjection.criteriaHash(actual.path("criteria"))))
                    throw StudioException.missing();
            }else if(!actual.path("candidateCount").isIntegralNumber()||actual.path("candidateCount").asLong()<0
                    ||("READY".equals(content.get("outcome"))==(actual.path("candidateCount").asLong()==0))){
                throw StudioException.missing();
            }
        }else if(!REPORT.equals(type)||!"COMMAND".equals(origin)||!"PAIR".equals(content.get("comparisonMode")))
            throw StudioException.missing();
        return new Revision(series,revision,version,type,origin,json.number(row.get("context_revision")),content);
    }
    private Revision recommendation(Anchor a,String series,long version,String revision) {
        var r=exact(a,series,version,revision);
        if(!RECOMMENDATION.equals(r.type()))throw StudioException.missing();
        return r;
    }
    private Map<String,Object> readDetail(Anchor a,Revision revision){
        var current=AgentAuthorizationScope.current();
        current.requireActor(a.owner());
        current.session().requirePermission("agent.workflow.artifact.read");
        // 正式推荐的原买方指针必须过当前源授权，绝不把通用房源读取当作买方项目权限。
        if(RECOMMENDATION.equals(revision.type())&&revision.content().containsKey("customerMatchSource"))
            reader.authorizeCustomerHistory(a.owner(),jsonTree(revision.content()),a.run(),a.session());
        var result=artifacts.get(a.owner(),revision.series(),revision.version());
        if(!a.work().equals(result.get("workId"))||!a.run().equals(result.get("taskId"))
                ||!revision.revision().equals(result.get("revisionId"))||!revision.type().equals(result.get("type")))
            throw StudioException.missing();
        if(REPORT.equals(revision.type())){
            if(!Boolean.TRUE.equals(result.get("historyReadAuthorized")))throw StudioException.missing();
            originalComparison(a,revision);
        }
        return result;
    }

    private com.fasterxml.jackson.databind.JsonNode jsonTree(Map<String,Object> content){
        return new com.fasterxml.jackson.databind.ObjectMapper().valueToTree(content);
    }
    private List<Revision> current(Anchor a){
        artifacts.syncRecommendationRun(a.owner(),a.work(),a.run());
        var rows=db.queryForList("""
                SELECT s.series_id,r.revision_id,r.version_no FROM studio_artifact_series s
                JOIN studio_artifact_revision r ON r.series_id=s.series_id AND r.version_no=s.current_version
                WHERE s.owner_id=? AND s.work_id=? AND r.task_id=? AND
                 (s.artifact_type='listing.recommendation' OR s.artifact_type='listing.comparison')
                ORDER BY s.created_at_ms,s.series_id LIMIT 101
                """,a.owner(),a.work(),a.run());
        if(rows.size()>100)throw StudioException.unavailable("当前运行的成果过多，请按原版本读取");
        var result=new ArrayList<Revision>();
        for(var row:rows){
            try{
                var revision=exact(a,json.text(row.get("series_id")),json.number(row.get("version_no")),json.text(row.get("revision_id")));
                if(REPORT.equals(revision.type()))originalComparison(a,revision);
                result.add(revision);
            }catch(StudioException ignored){/* 此接口只投影真实推荐及原两套比较，不借其他旧工件。 */}
        }
        return result;
    }
    public Map<String,Object> list(String owner,String conversation,String work,String run){
        var a=scope(owner,conversation,work,run);var items=new ArrayList<Map<String,Object>>();
        for(var revision:current(a)){
            try{items.add(readDetail(a,revision));}
            catch(AuthzException denied){throw StudioRecommendationSourceReader.authorizationFailure(denied);}
        }
        return json.page(items,null);
    }
    public Map<String,Object> detail(String owner,String conversation,String work,String run,String series,long version,String revision){
        var a=scope(owner,conversation,work,run);
        try{return readDetail(a,exact(a,series,version,revision));}
        catch(AuthzException denied){throw StudioRecommendationSourceReader.authorizationFailure(denied);}
    }
    public Map<String,Object> candidates(String owner,String conversation,String work,String run,String series,long version,String revision,String cursor){
        var a=scope(owner,conversation,work,run);recommendation(a,series,version,revision);
        return commands.recommendationCandidates(owner,series,version,cursor);
    }
    public Map<String,Object> compare(String owner,String conversation,String work,String run,String series,long version,Map<String,Object> input){
        if(input==null||!Set.of("requestId","expectedContextRevision","revisionId","selection").equals(input.keySet())
                ||!(input.get("selection") instanceof List<?> selected)||selected.size()!=2)
            throw StudioException.invalid("请输入本次推荐的两套明确选择");
        String id=json.required(input.get("requestId"),"请求编号",128);
        if(id.startsWith("v3.internal."))throw StudioException.invalid("无效的请求编号");
        var a=scope(owner,conversation,work,run);
        var source=recommendation(a,series,version,json.required(input.get("revisionId"),"推荐修订号",128));
        var body=pairBody(id,source,json.number(input.get("expectedContextRevision")),input.get("selection"));
        // 原命令处理先查幂等回执，再在当前条件下比较；应答丢失使用同一个原命令号恢复。
        commands.execute(owner,work,body);
        return receipt(owner,conversation,work,run,id);
    }
    private Map<String,Object> pairBody(String key,Revision source,long context,Object selection){
        // 与原 StudioCommandService.execute 使用同一命令 JSON，不复制 DTO、审批或领域事务。
        return Map.of("requestId",key,"actionId",StudioRecommendationPairService.PREFIX+source.series(),
                "expectedContextRevision",context,"artifactRefs",List.of(Map.of("seriesId",source.series(),
                "revisionId",source.revision(),"version",source.version())),"input",Map.of("selection",selection));
    }
    public Map<String,Object> receipt(String owner,String conversation,String work,String run,String key){
        var a=scope(owner,conversation,work,run);
        var row=db.command(owner,work,key);
        if(row==null||!"CREATE_COMPARISON_PAIR".equals(row.get("kind")))throw StudioException.missing();
        var saved=json.read(json.text(row.get("receipt_json")));
        var refs=json.objects(saved.get("artifactRefs"));
        if(refs.size()!=1)throw StudioException.missing();
        var ref=refs.get(0);
        var revision=exact(a,json.text(ref.get("seriesId")),json.number(ref.get("version")),json.text(ref.get("revisionId")));
        if(!REPORT.equals(revision.type())||!key.equals(originalComparison(a,revision)))throw StudioException.missing();
        readDetail(a,revision);
        return commands.receipt(owner,work,key);
    }
    private String originalComparison(Anchor a,Revision report){
        var base=json.object(report.content().get("baseArtifactRef"));
        var rec=recommendation(a,json.text(base.get("seriesId")),json.number(base.get("version")),json.text(base.get("revisionId")));
        if(!Objects.equals(rec.content().get("recommendationRef"),report.content().get("recommendationRef"))
                ||!Objects.equals(rec.content().get("criteriaHash"),report.content().get("criteriaHash")))throw StudioException.missing();
        var selection=json.objects(report.content().get("selection"));
        var storedReport=json.object(report.content().get("report"));var cards=json.objects(storedReport.get("cards"));
        if(selection.size()!=2||cards.size()!=2||!Objects.equals(report.content().get("reportId"),storedReport.get("reportId")))throw StudioException.missing();
        for(int idx=0;idx<2;idx++){
            if(!Objects.equals(selection.get(idx).get("listingRef"),cards.get(idx).get("listingRef"))
                    ||!Objects.equals(selection.get(idx).get("expectedRevision"),cards.get(idx).get("revision")))throw StudioException.missing();
        }
        if(Objects.equals(selection.get(0).get("listingRef"),selection.get(1).get("listingRef")))throw StudioException.missing();
        var expectedRef=Map.of("seriesId",report.series(),"version",report.version(),"revisionId",report.revision());
        String result=null;
        var rows=db.queryForList("SELECT request_id,request_hash,receipt_json FROM studio_command WHERE owner_id=? AND work_id=? AND kind='CREATE_COMPARISON_PAIR' AND status='COMPLETED'",a.owner(),a.work());
        for(var row:rows){
            var body=json.read(json.text(row.get("receipt_json")));var refs=json.objects(body.get("artifactRefs"));
            if(refs.size()!=1)continue;
            // MySQL JSON 整数读回可能为 int/long，始终以规范摘要比较精确工件身份。
            if(!json.hash(expectedRef).equals(json.hash(refs.get(0))))continue;
            String key=json.text(row.get("request_id"));
            if(result!=null||!key.equals(body.get("requestId"))||!a.work().equals(body.get("workId"))
                    ||!"COMPLETED".equals(body.get("status"))||!json.hash(pairBody(key,rec,report.context(),selection)).equals(row.get("request_hash")))
                throw StudioException.missing();
            result=key;
        }
        if(result==null)throw StudioException.missing();
        return result;
    }

    @Override public List<StudioConversationEvents.Goal> read(String owner,StudioConversationEvents.Run run){
        var links=db.queryForList("SELECT conversation_id FROM studio_v3_work_link WHERE owner_id=? AND work_id=?",owner,run.workId());
        if(links.size()!=1)return List.of();
        var a=scope(owner,json.text(links.get(0).get("conversation_id")),run.workId(),run.runId());
        if(!a.session().equals(run.sessionId()))throw StudioException.missing();
        String mode=goal(a);if(mode==null)return List.of();
        try{AgentAuthorizationScope.current().session().requirePermission("agent.workflow.artifact.read");}
        catch(AuthzException revoked){return List.of();}
        var goals=new ArrayList<StudioConversationEvents.Goal>();
        for(var revision:current(a)){
            try{
                if(RECOMMEND.equals(mode)&&RECOMMENDATION.equals(revision.type())){
                    var detail=readDetail(a,revision);
                    if(!Set.of("READY","NO_CANDIDATES").contains(json.object(detail.get("content")).get("outcome")))continue;
                    // 有结果与确证无候选都属于原推荐完成；模型文字和待比较的候选不算已生成报告。
                    var original=new StudioConversationEvents.BusinessRef("ARTIFACT",revision.series(),revision.version());
                    String summary="NO_CANDIDATES".equals(revision.content().get("outcome"))?"已核实本次条件暂无可用候选。":"已生成本次原房源推荐，可展开核对。";
                    goals.add(new StudioConversationEvents.Goal("recommendation:"+revision.series(),revision.version(),
                        Set.of("RECOMMENDATION:"+revision.series()),List.of(new StudioConversationEvents.Outcome("RECOMMENDATION",revision.series(),revision.version(),"SUCCEEDED",summary,original)),summary));
                }else if(COMPARE.equals(mode)&&REPORT.equals(revision.type())){
                    readDetail(a,revision);
                    var receipt=new StudioConversationEvents.BusinessRef("ARTIFACT",revision.series(),revision.version());
                    var selected=json.objects(revision.content().get("selection"));
                    var outcomes=new ArrayList<StudioConversationEvents.Outcome>();var expected=new LinkedHashSet<String>();
                    for(var item:selected){
                        var ref=json.object(item.get("listingRef"));String key=json.required(ref.get("sourceSystem"),"源系统",64)+":"+json.required(ref.get("sourceId"),"源房源",100);
                        if(key.length()>128||!expected.add("LISTING:"+key))throw StudioException.missing();
                        outcomes.add(new StudioConversationEvents.Outcome("LISTING",key,null,"SUCCEEDED","已纳入本次原对比报告。",receipt));
                    }
                    goals.add(new StudioConversationEvents.Goal("comparison:"+revision.series(),revision.version(),expected,outcomes,"已生成明确选择的两套房源原比较报告。"));
                }
            }catch(StudioException|AuthzException denied){/* 撤权、缺源、错版时不重显已存在的通知或伪造成成功。 */}
        }
        return List.copyOf(goals);
    }
}
