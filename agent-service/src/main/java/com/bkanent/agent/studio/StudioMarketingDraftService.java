package com.bkanent.agent.studio;

import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.agent.workflow.SupervisedDraftCoordinator;
import com.bkanent.agent.orchestration.ToolLoopState;
import com.bkanent.agent.service.SupervisorWorkflowQueryService;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.listing.ListingRef;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.*;

/** 原经纪人工作稿；既不代审，也不把旧申请结果等同新部门申请或入队。 */
@Component
@ConditionalOnProperty(name="agent.studio.v3.enabled",havingValue="true")
public final class StudioMarketingDraftService implements StudioConversationIngress.RefAdapter, StudioConversationEvents.GoalSource {
    public static final String TYPE="MARKETING_DRAFT_RUN", GENERATED_TYPE="MARKETING_GENERATED_ARTIFACT", SAVE="MARKETING_DRAFT_SAVE",
            SUBMIT="MARKETING_DRAFT_SUBMIT", APPLY="MARKETING_DRAFT_APPLY";
    private static final String KIND="V3_MARKETING_GOAL", COMMAND_KIND="V3_MARKETING_ORIGINAL_COMMAND";
    private static final String INTERNAL="v3.internal.marketing:", ADMISSION="v3.internal.marketing-command:", REQUEST="v3-marketing-";
    private static final String WRITE="marketing.draft.write.own";
    private final StudioRepository db;
    private final StudioJson json;
    private final ObjectMapper mapper;
    private final SupervisedDraftCoordinator drafts;
    private final StudioListingReader listing;
    private final StudioManagedListingAdapter management;
    private final SupervisorWorkflowQueryService queries;
    public StudioMarketingDraftService(StudioRepository db, StudioJson json,ObjectMapper mapper,
                                       SupervisedDraftCoordinator drafts,StudioListingReader listing,StudioManagedListingAdapter management,SupervisorWorkflowQueryService queries) {
        this.db=db;this.json=json;this.mapper=mapper;this.drafts=drafts;this.listing=listing;this.management=management;this.queries=queries;
    }
    public static boolean isGoal(String goal){return SAVE.equals(goal)||SUBMIT.equals(goal)||APPLY.equals(goal);}
    @Override public boolean accepts(String type){return TYPE.equals(type)||GENERATED_TYPE.equals(type);}
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    private static StudioException changed(){return StudioException.conflict("SOURCE_VERSION_CONFLICT","原营销稿或来源已变化，请核对确切版本");}
    private static AgentAuthorizationScope.Entry entry(String owner){
        var e=AgentAuthorizationScope.current();if(e==null)throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        e.requireActor(owner);e.session().requirePermission(WRITE);e.session().requirePermission("listing.read");
        var identities=e.session().context().businessIdentities();
        for(String k:List.of("COMPANY","BROKER","ORG_STORE"))if(identities.getOrDefault(k,0L)<=0)throw denied();
        return e;
    }
    public void requireAllowed(String owner,String goal){entry(owner);if(!isGoal(goal))throw denied();}
    private void requireGeneratedRead(String owner){
        var e=entry(owner);e.session().requirePermission("agent.workflow.read");e.session().requirePermission("agent.workflow.artifact.read");
    }
    private static boolean id(String value){return value!=null&&value.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");}
    private static boolean listingId(String value){return value!=null&&value.matches("[1-9][0-9]{0,18}");}
    private static boolean hash(String value){return value!=null&&value.matches("[a-f0-9]{64}");}
    private static long number(JsonNode node){return node.isIntegralNumber()&&node.canConvertToLong()?node.longValue():-1;}
    private static boolean validRef(JsonNode ref){return id(ref.path("contentId").textValue())&&number(ref.path("revision"))>0&&hash(ref.path("contentHash").textValue());}
    private static String listingId(JsonNode draft) {
        var ref=draft.at("/listingSnapshot/listingRef");
        String id=ref.path("sourceId").textValue();
        if(!"legacy-local".equals(ref.path("sourceSystem").asText())||!listingId(id))throw changed();
        return id;
    }
    private void source(String owner,String id){
        if(!listingId(id))throw changed();
        // 当前可读不等于旧版权或在售用途；真正 SAVE/审核/申请仍由原领域核验。
        var ref=new ListingRef("legacy-local",id);
        var snapshots=listing.readCurrent(owner,List.of(ref));
        if(snapshots.size()!=1||!ref.equals(snapshots.get(0).listingRef()))throw changed();
    }
    private JsonNode current(String owner,String run,Long version){
        entry(owner);if(!id(run)||run.startsWith("v3-marketing-"))throw changed();
        JsonNode view=drafts.get(owner,run);
        if(view==null||!run.equals(view.path("runId").textValue())||!id(view.path("sessionId").textValue())
                ||!validRef(view.at("/draft/ref")))throw StudioException.missing();
        if(version!=null&&number(view.at("/draft/ref/revision"))!=version)throw changed();
        source(owner,listingId(view.path("draft")));
        return view;
    }
    @Override public Map<String,Object> resolve(String owner,String type,String run,Long version){
        if(!accepts(type)||version==null||version<1)throw StudioException.invalid("请选择一个原营销工作稿及版本");
        if(GENERATED_TYPE.equals(type))return generated(owner,run,version);
        var actual=current(owner,run,version);var ref=actual.at("/draft/ref");
        // 最小引用只给原稿号、版本、实际哈希；不进入新工作聊天正文。
        return Map.of("type","marketingDraftRun","id",run,"sourceSystem","agent-marketing-work-draft",
                "sourceRevision","draft:"+version,"contentHash",ref.path("contentHash").asText(),
                "draftContentId",ref.path("contentId").asText(),"draftStatus",actual.path("status").asText(),
                "label","原营销工作稿");
    }
    private Map<String,Object> generated(String owner,String series,long version){
        requireGeneratedRead(owner);
        var result=db.queryForList("""
                SELECT s.source_artifact_id,r.task_id,w.session_id,w.work_id,l.conversation_id
                FROM studio_artifact_series s JOIN studio_artifact_revision r ON r.series_id=s.series_id
                JOIN studio_work w ON w.owner_id=s.owner_id AND w.work_id=s.work_id
                JOIN studio_v3_work_link l ON l.owner_id=w.owner_id AND l.work_id=w.work_id
                JOIN studio_run original ON original.owner_id=w.owner_id AND original.work_id=w.work_id AND original.run_id=r.task_id
                WHERE s.owner_id=? AND s.series_id=? AND r.version_no=? AND r.origin='AGENT' AND s.artifact_type='marketing.draft'
                """,owner,series,version);
        if(result.size()!=1)throw StudioException.missing();
        var row=result.get(0);String artifact=json.text(row.get("source_artifact_id")),task=json.text(row.get("task_id")),session=json.text(row.get("session_id"));
        var refs=queries.listArtifacts(task,owner).stream().filter(x->artifact.equals(x.artifactId())&&task.equals(x.taskId())&&session.equals(x.sessionId())).toList();
        if(refs.size()!=1||refs.get(0).versionNo()==null||refs.get(0).versionNo()<1||
                queries.savedMarketingCopy(owner,session,task,artifact,refs.get(0).versionNo()).isEmpty())throw StudioException.missing();
        var resultRef=new LinkedHashMap<String,Object>(Map.of("type","marketingGeneratedArtifact","sourceSystem","agent-marketing-generated","id",series,
                "sourceRevision","artifact:"+version,"label","原生成营销产物","conversationId",json.text(row.get("conversation_id")),
                "sourceTask",task,"sourceSession",session,"sourceArtifact",artifact,"sourceVersion",refs.get(0).versionNo()));
        queries.marketingGenerationSource(owner,session,task,artifact,refs.get(0).versionNo()).ifPresent(source->{
            if(!row.get("work_id").equals(source.workId())||!row.get("conversation_id").equals(source.conversationId()))throw changed();
            resultRef.put("generatedListingId",source.listingId());resultRef.put("generatedListingVersion",source.listingVersion());
        });
        return Map.copyOf(resultRef);
    }
    public static boolean eligible(String goal,String text,List<Map<String,Object>> refs,List<Map<String,Object>> verified){
        if(!isGoal(goal)||text==null||refs.isEmpty()||refs.size()!=verified.size()||refs.size()>2)return false;
        if(refs.size()==2){
            if(!SAVE.equals(goal)||refs.stream().anyMatch(r->!(r.get("version") instanceof Number))
                    ||!Set.of("LISTING",GENERATED_TYPE).equals(new HashSet<>(refs.stream().map(r->r.get("type")).toList())))return false;
            if(verified.stream().filter(x->"managedListing".equals(x.get("type"))&&"ON_SALE".equals(x.get("managedStatus"))).count()!=1
                    ||verified.stream().filter(x->"marketingGeneratedArtifact".equals(x.get("type"))).count()!=1)return false;
            return text.strip().matches("(?:请(?:你)?(?:帮我)?|麻烦(?:你)?(?:帮我)?|帮我)?(?:将|把)?(?:选中的|该|这份)(?:原)?(?:生成)?营销(?:文案|产物)(?:保存到|保存为)(?:选中的|这套|该)(?:在售)?房源(?:的)?(?:营销)?(?:工作)?草稿[。！!]?");
        }
        var r=refs.get(0);var v=verified.get(0);
        if(!Objects.equals(r.get("id"),v.get("id"))||!(r.get("version") instanceof Number))return false;
        String prefix="(?:请(?:你)?(?:帮我)?|麻烦(?:你)?(?:帮我)?|帮我)?";
        // 原营销 Agent 通用工具含真实写入，不存在已注册的纯生成能力；不能在本目标自动调它。
        if("LISTING".equals(r.get("type")))return false;
        if(!TYPE.equals(r.get("type"))||!"agent-marketing-work-draft".equals(v.get("sourceSystem")))return false;
        String selected="(?:选中的|这份|该|本次)(?:原)?营销(?:工作)?(?:草稿|稿件|工作稿)";
        return switch(goal){
            case SAVE -> Set.of("SAVED","FAILED","APPROVAL_EXPIRED").contains(v.get("draftStatus"))&&text.strip().matches(prefix+"(?:保存|编辑并保存)"+selected+"[。！!]?");
            case SUBMIT -> Set.of("SAVED","FAILED","APPROVAL_EXPIRED").contains(v.get("draftStatus"))&&text.strip().matches(prefix+"(?:将|把)?"+selected+"(?:提交审核|提交送审|送审)[。！!]?");
            case APPLY -> "APPROVED".equals(v.get("draftStatus"))&&text.strip().matches(prefix+"(?:为|给)"+selected+"(?:申请发布|发起发布申请)[。！!]?");
            default -> false;
        };
    }
    private record Scope(String owner,String conversation,String work,String run,String session,long context){}
    private Scope scope(String owner,String cid,String work,String run){return scope(owner,cid,work,run,false);}
    private Scope scope(String owner,String cid,String work,String run,boolean originalCommand){
        var e=entry(owner);
        var rows=db.queryForList("""
                SELECT w.session_id,w.context_revision,r.context_revision AS run_context FROM studio_run r
                JOIN studio_work w ON w.owner_id=r.owner_id AND w.work_id=r.work_id
                JOIN studio_v3_work_link l ON l.owner_id=w.owner_id AND l.work_id=w.work_id
                WHERE r.owner_id=? AND r.work_id=? AND r.run_id=? AND l.conversation_id=?
                """,owner,work,run,cid);
        if(rows.size()!=1)throw StudioException.missing();
        var row=rows.get(0);String session=json.text(row.get("session_id"));
        if(json.number(row.get("context_revision"))!=json.number(row.get("run_context")))throw changed();
        var signed=e.session().context();
        if(!originalCommand&&(signed.runId()!=null||signed.sessionId()!=null)
                &&(!run.equals(signed.runId())||!session.equals(signed.sessionId())))throw denied();
        return new Scope(owner,cid,work,run,session,json.number(row.get("context_revision")));
    }
    private String suffix(Scope a){return json.hash(List.of(a.owner(),a.conversation(),a.work(),a.run()));}
    private String key(Scope a){return INTERNAL+suffix(a);}
    private record Goal(Scope scope,String goal,String draftRun,String draftSession,String listingId,Long listingVersion,JsonNode draftRef,String request,String sourceTask,String sourceArtifact,Long sourceVersion){}
    public void register(String owner,String cid,Map<String,Object> receipt,String goal,List<Map<String,Object>> resolvedRefs){
        requireAllowed(owner,goal);
        if(!"NEW_WORK".equals(receipt.get("intent"))||!isGoal(goal))throw changed();
        var a=scope(owner,cid,json.text(receipt.get("workId")),json.text(receipt.get("runId")));
        if(resolvedRefs==null||resolvedRefs.isEmpty()||resolvedRefs.size()>2)throw changed();
        var resolved=resolvedRefs.stream().filter(x->!"marketingGeneratedArtifact".equals(x.get("type"))).findFirst().orElseThrow(StudioMarketingDraftService::changed);
        var previousSource=resolvedRefs.stream().filter(x->"marketingGeneratedArtifact".equals(x.get("type"))).findFirst().orElse(null);
        String run=a.run(),session=a.session(),listingId,sourceTask=null,sourceArtifact=null;
        Long listingVersion=null,sourceVersion=null;JsonNode ref=null;
        if("managedListing".equals(resolved.get("type"))&&SAVE.equals(goal)){
            if(previousSource==null)throw StudioException.unavailable("请先从原生成工作选择实际产物；不开放通用营销写工具");
            listingId=json.text(resolved.get("id"));String revision=json.text(resolved.get("sourceRevision"));
            if(!revision.matches("row:[0-9]{1,19}")||!"ON_SALE".equals(resolved.get("managedStatus")))throw changed();
            listingVersion=Long.parseLong(revision.substring(4));sourceTask=a.run();
            if(previousSource!=null){
                String v=json.text(previousSource.get("sourceRevision"));
                if(!v.matches("artifact:[1-9][0-9]{0,18}"))throw changed();
                var actual=generated(owner,json.text(previousSource.get("id")),Long.parseLong(v.substring("artifact:".length())));
                if(!cid.equals(actual.get("conversationId"))||!json.hash(previousSource).equals(json.hash(actual)))throw changed();
                if(actual.containsKey("generatedListingId")&&(!listingId.equals(actual.get("generatedListingId"))||
                        listingVersion!=json.number(actual.get("generatedListingVersion"))))throw changed();
                sourceTask=json.text(actual.get("sourceTask"));sourceArtifact=json.text(actual.get("sourceArtifact"));
                sourceVersion=json.number(actual.get("sourceVersion"));session=json.text(actual.get("sourceSession"));
            }
        }else{
            if(previousSource!=null)throw changed();
            if(!"agent-marketing-work-draft".equals(resolved.get("sourceSystem")))throw changed();
            run=json.text(resolved.get("id"));String v=json.text(resolved.get("sourceRevision"));
            if(!v.matches("draft:[1-9][0-9]{0,18}"))throw changed();
            var original=current(owner,run,Long.parseLong(v.substring(6)));
            ref=original.at("/draft/ref");session=original.path("sessionId").asText();listingId=listingId(original.path("draft"));
            String state=original.path("status").asText();
            if(APPLY.equals(goal)&&!"APPROVED".equals(state)||!APPLY.equals(goal)&&!Set.of("SAVED","FAILED","APPROVAL_EXPIRED").contains(state))throw changed();
            if(!Objects.equals(resolved.get("contentHash"),ref.path("contentHash").asText())||
               !Objects.equals(resolved.get("draftContentId"),ref.path("contentId").asText())||
               !Objects.equals(resolved.get("draftStatus"),original.path("status").asText()))throw changed();
        }
        var ids=entry(owner).session().context().businessIdentities();
        var mark=new LinkedHashMap<String,Object>();mark.put("goal",goal);mark.put("conversation",cid);mark.put("work",a.work());mark.put("run",a.run());
        mark.put("session",a.session());mark.put("context",a.context());mark.put("draftRun",run);mark.put("draftSession",session);
        mark.put("listingId",listingId);mark.put("listingVersion",listingVersion);mark.put("draftRef",ref==null?null:mapper.convertValue(ref,Map.class));
        mark.put("sourceTask",sourceTask);mark.put("sourceArtifact",sourceArtifact);mark.put("sourceVersion",sourceVersion);
        mark.put("request",REQUEST+suffix(a));for(String k:List.of("COMPANY","BROKER","ORG_STORE"))mark.put(k,ids.get(k));
        var stored=db.command(owner,a.work(),key(a));
        if(stored!=null){if(!KIND.equals(stored.get("kind"))||!json.hash(mark).equals(stored.get("request_hash")))throw changed();return;}
        insert(a,key(a),KIND,mark);
    }
    private void insert(Scope a,String key,String kind,Map<String,Object> value){
        long now=System.currentTimeMillis();
        if(db.update("INSERT INTO studio_command(work_id,owner_id,request_id,request_hash,kind,status,receipt_json,created_at_ms,updated_at_ms) VALUES (?,?,?,?,?,?,?,?,?)",
                a.work(),a.owner(),key,json.hash(value),kind,"ACCEPTED",json.write(value),now,now)!=1)throw changed();
    }
    private Map<String,Object> stored(Scope a,String key,String kind){
        var row=db.command(a.owner(),a.work(),key);if(row==null)return null;
        var value=json.read(json.text(row.get("receipt_json")));
        if(!kind.equals(row.get("kind"))||!"ACCEPTED".equals(row.get("status"))||!json.hash(value).equals(row.get("request_hash")))throw changed();
        return value;
    }
    private Goal goal(Scope a){
        var mark=stored(a,key(a),KIND);if(mark==null)return null;
        String mode=json.text(mark.get("goal")),run=json.text(mark.get("draftRun")),session=json.text(mark.get("draftSession")),
                selected=json.text(mark.get("listingId")),request=json.text(mark.get("request"));
        var identities=entry(a.owner()).session().context().businessIdentities();
        if(!isGoal(mode)||!a.conversation().equals(mark.get("conversation"))||!a.work().equals(mark.get("work"))
                ||!a.run().equals(mark.get("run"))||!a.session().equals(mark.get("session"))||a.context()!=json.number(mark.get("context"))
                ||!id(run)||!id(session)||!listingId(selected)||!(REQUEST+suffix(a)).equals(request))throw changed();
        for(String k:List.of("COMPANY","BROKER","ORG_STORE"))if(json.number(mark.get(k))!=identities.get(k))throw denied();
        JsonNode ref=mark.get("draftRef")==null?null:mapper.valueToTree(mark.get("draftRef"));
        Long version=mark.get("listingVersion")==null?null:json.number(mark.get("listingVersion"));
        String sourceTask=mark.get("sourceTask")==null?null:json.text(mark.get("sourceTask")),
               sourceArtifact=mark.get("sourceArtifact")==null?null:json.text(mark.get("sourceArtifact"));
        Long sourceVersion=mark.get("sourceVersion")==null?null:json.number(mark.get("sourceVersion"));
        if(ref==null&&(!SAVE.equals(mode)||version==null||!a.run().equals(run)||!id(sourceTask)
                 ||!id(sourceArtifact)||sourceVersion==null||sourceVersion<1)
                ||ref!=null&&(!validRef(ref)||version!=null||sourceTask!=null||sourceArtifact!=null||sourceVersion!=null))throw changed();
        if(sourceArtifact!=null)requireGeneratedRead(a.owner());
        return new Goal(a,mode,run,session,selected,version,ref,request,sourceTask,sourceArtifact,sourceVersion);
    }
    private Goal required(Scope a){var g=goal(a);if(g==null)throw StudioException.missing();return g;}
    private String commandKey(Goal g){return ADMISSION+suffix(g.scope());}
    private Map<String,Object> admission(Goal g){return stored(g.scope(),commandKey(g),COMMAND_KIND);}
    private SupervisedDraftCoordinator.OriginalCommandReceipt original(Goal g,Map<String,Object> mark){
        if(mark==null)return null;
        if(!g.request().equals(mark.get("request"))||!hash(json.text(mark.get("inputHash")))||!actionAllowed(g,json.text(mark.get("action"))))throw changed();
        source(g.scope().owner(),g.listingId());
        return drafts.originalCommandReceipt(g.scope().owner(),g.draftRun(),g.draftSession(),g.request(),json.text(mark.get("inputHash")));
    }
    private static boolean actionAllowed(Goal g,String type){
        return switch(g.goal()){
            case SAVE -> "SAVE".equals(type);
            case SUBMIT -> Set.of("SUBMIT","SUBMIT_WITH_IMAGES","SUBMIT_WITH_LICENSED_IMAGES").contains(type);
            case APPLY -> "APPLY_PUBLICATION".equals(type);
            default -> false;
        };
    }
    private static boolean exactListing(Goal g,JsonNode ref){return "legacy-local".equals(ref.path("sourceSystem").asText())&&g.listingId().equals(ref.path("sourceId").textValue());}
    /** 仅从实际原旧 HTTP 入口，在原 Auth 绑定和领域调用前核对保留键。 */
    public void admit(String owner,String run,String session,String request,JsonNode input){
        try{
            var e=entry(owner);
            String path="/agent/supervisor/marketing-draft-runs/"+run+"/commands";
            if(!request.matches(REQUEST+"[a-f0-9]{64}")||e.binding()==null||!"POST".equals(e.binding().method())
                    ||!"gateway".equals(e.binding().callerService())||!"agent-service".equals(e.binding().audience())
                    ||!path.equals(e.binding().originalPath())||!path.equals(e.binding().targetPath())||!e.binding().query().isEmpty())throw denied();
            String exactKey=INTERNAL+request.substring(REQUEST.length());
            var rows=db.queryForList("SELECT work_id,receipt_json FROM studio_command WHERE owner_id=? AND request_id=? AND kind=?",owner,exactKey,KIND);
            if(rows.size()!=1)throw denied();
            var m=json.read(json.text(rows.get(0).get("receipt_json")));
            var a=scope(owner,json.text(m.get("conversation")),json.text(rows.get(0).get("work_id")),json.text(m.get("run")),true);
            var g=required(a);
            if(!request.equals(g.request())||!run.equals(g.draftRun())||!session.equals(g.draftSession()))throw denied();
            var signed=e.session().context();
            if((signed.runId()!=null||signed.sessionId()!=null)&&(!run.equals(signed.runId())||!session.equals(signed.sessionId())))throw denied();
            String type=input.path("type").asText();source(owner,g.listingId());
            var prior=admission(g);
            if("RECOVER".equals(type)){
                if(prior==null||input.size()!=1)throw denied();
                return; // 原 RECOVER 仍检查原在途且签发当前权限，不可更换请求号。
            }
            if(!actionAllowed(g,type))throw denied();
            String inputHash=drafts.commandInputHash(input);
            var proposed=Map.<String,Object>of("request",request,"action",type,"inputHash",inputHash);
            if(prior!=null){
                if(!prior.equals(proposed))throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
                // 本地摘要已登记但旧命令尚未真正准入（例如签发失败）时，不能跳过所选原稿/房源版本的当前核对。
                if(drafts.originalCommandKnown(owner,run,session,request,inputHash))return;
            }
            if("SAVE".equals(type)){
                if(!exactListing(g,input.path("listingRef")))throw denied();
                if(g.draftRef()==null){
                    var selected=management.resolve(owner,"LISTING",g.listingId(),g.listingVersion());
                    var gen=input.path("generatedDraft");
                    if(!"ON_SALE".equals(selected.get("managedStatus"))||!g.sourceTask().equals(gen.path("taskId").asText())
                            ||!id(gen.path("artifactId").textValue())||number(gen.path("version"))<1||input.has("expectedDraft")
                            ||g.sourceArtifact()!=null&&(!g.sourceArtifact().equals(gen.path("artifactId").asText())||g.sourceVersion()!=number(gen.path("version"))))throw denied();
                    // 原控制器已经重新从同 task/session、真实已完成生成产物读取正文。
                }else if(!g.draftRef().equals(input.path("expectedDraft"))||input.has("generatedDraft")||input.has("bodyProvenance"))throw denied();
            }else if(!g.draftRef().equals(input.path("draft")))throw denied();
            if(g.draftRef()!=null){
                var now=current(owner,run,number(g.draftRef().path("revision")));
                if(!g.draftRef().equals(now.at("/draft/ref"))||!session.equals(now.path("sessionId").asText()))throw changed();
                if(APPLY.equals(g.goal())&&!"APPROVED".equals(now.path("status").asText()))throw changed();
            }
            // 同一 V3 原目标只允许一份原命令摘要；先落账再执行，超时仍用原键，不另发。
            db.transaction(()->{db.work(owner,a.work(),true);var existing=admission(g);
                if(existing==null)insert(a,commandKey(g),COMMAND_KIND,proposed);
                else if(!existing.equals(proposed))throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);return null;});
        }catch(StudioException failure){
            throw new AuthzException(switch(failure.status().value()){
                case 401 -> AuthzErrorCode.EXPIRED;
                case 403,404 -> AuthzErrorCode.PERMISSION_DENIED;
                case 400,409 -> AuthzErrorCode.CONTEXT_CONFLICT;
                default -> AuthzErrorCode.AUTHORIZATION_UNAVAILABLE;
            });
        }
    }
    public Map<String,Object> view(String owner,String cid,String work,String run){
        var g=required(scope(owner,cid,work,run));source(owner,g.listingId());
        var result=new LinkedHashMap<String,Object>();result.put("goal",g.goal());result.put("runId",g.draftRun());result.put("sessionId",g.draftSession());
        result.put("requestId",g.request());result.put("listingId",g.listingId());if(g.draftRef()!=null)result.put("selectedDraft",g.draftRef());
        if(g.sourceArtifact()!=null)result.put("generatedSource",Map.of("taskId",g.sourceTask(),"artifactId",g.sourceArtifact(),"version",g.sourceVersion()));
        else if(g.sourceTask()!=null)result.put("generatedTaskId",g.sourceTask());
        var draft=drafts.get(owner,g.draftRun());
        boolean sameSelection=g.draftRef()==null&&draft==null;
        if(draft!=null){
            if(!g.draftSession().equals(draft.path("sessionId").textValue())||
                    draft.has("draft")&&!g.listingId().equals(listingId(draft.path("draft"))))throw changed();
            sameSelection=g.draftRef()==null||g.draftRef().equals(draft.at("/draft/ref"));
            // 与原选择不符的当前稿只能在原工作台查看；此目标的 GET 不以最新版本冒充旧受理回执。
            if(sameSelection)result.put("draft",draft);
        }
        var mark=admission(g);
        var actual=original(g,mark);
        result.put("submissionState",mark==null?"NOT_SUBMITTED":actual==null?"UNCONFIRMED":"RECORDED");
        result.put("selectedCurrent",sameSelection);
        return result;
    }
    public Map<String,Object> receipt(String owner,String cid,String work,String run,String request){
        var g=required(scope(owner,cid,work,run));if(!g.request().equals(request))throw StudioException.missing();
        source(owner,g.listingId());
        var mark=admission(g);var result=new LinkedHashMap<String,Object>();result.put("requestId",request);
        var actual=original(g,mark);result.put("state",mark==null?"NOT_SUBMITTED":actual==null?"UNCONFIRMED":"RECORDED");
        if(mark!=null)result.put("action",mark.get("action"));
        if(actual!=null){result.put("acceptedStatus",actual.acceptedStatus());result.put("receipt",actual.view());}
        return result;
    }
    private Goal taskGoal(ToolLoopState state){
        if(state==null||state.request==null||state.request.context()==null||!(state.request.context().get("workId") instanceof String work))return null;
        var links=db.queryForList("SELECT conversation_id FROM studio_v3_work_link WHERE owner_id=? AND work_id=?",state.userId,work);
        if(links.size()!=1)return null;
        String cid=json.text(links.get(0).get("conversation_id"));
        var possible=INTERNAL+json.hash(List.of(state.userId,cid,work,state.runId));
        if(db.command(state.userId,work,possible)==null)return null;
        var scope=scope(state.userId,json.text(links.get(0).get("conversation_id")),work,state.runId);
        return state.sessionId.equals(scope.session())?goal(scope):null;
    }
    public boolean admitted(ToolLoopState state){return taskGoal(state)!=null;}
    public boolean originalActionOnly(ToolLoopState state){return taskGoal(state)!=null;}
    public String actualCompletion(ToolLoopState state){
        if(!admitted(state))return null;
        var results=read(state.userId,new StudioConversationEvents.Run((String)state.request.context().get("workId"),state.runId,state.sessionId));
        return results.size()==1?results.get(0).summary():null;
    }
    private StudioConversationEvents.Goal outcome(Goal goal,String objectType,String objectId,Long objectVersion,
                                                     Long receiptVersion,String status,String summary){
        var ref=new StudioConversationEvents.BusinessRef("MARKETING_DRAFT_COMMAND",goal.request(),receiptVersion);
        return new StudioConversationEvents.Goal("marketing:"+goal.request(),receiptVersion==null?1:receiptVersion,
                Set.of(objectType+":"+objectId),List.of(new StudioConversationEvents.Outcome(objectType,objectId,objectVersion,status,summary,ref)),summary);
    }
    /** 只有原命令表已提交的真实失败/业务退回才可报失败；本地摘要、在途或读取失败均不构造失败事实。 */
    private StudioConversationEvents.Goal confirmedFailure(Goal goal,SupervisedDraftCoordinator.OriginalCommandReceipt actual){
        var view=actual.view();var ref=view.at("/draft/ref");
        String accepted=actual.acceptedStatus();
        if("FAILED".equals(accepted)&&"FAILED".equals(view.path("status").asText())
                &&view.at("/failure/code").asText().matches("[A-Z][A-Z0-9_]{1,100}")){
            String summary="本次原营销工作稿办理未成功；请查看原命令回执后重新明确操作。";
            if(goal.draftRef()==null){
                // 新稿失败尚无稿号，只展示当次确切来源房源及真实原命令失败，不制造稿件版本。
                if(view.has("draft"))return null;
                return outcome(goal,"LISTING",goal.listingId(),goal.listingVersion(),null,"FAILED",summary);
            }
            if(!goal.draftRef().equals(ref)||!goal.listingId().equals(listingId(view.path("draft"))))return null;
            return outcome(goal,"MARKETING_DRAFT",ref.path("contentId").asText(),number(ref.path("revision")),
                    number(ref.path("revision")),"FAILED",summary);
        }
        if(APPLY.equals(goal.goal())&&"SAVED".equals(accepted)&&"SAVED".equals(view.path("status").asText())
                &&"RETURNED_TO_DRAFT".equals(view.at("/publicationApplication/state").textValue())){
            // 真正业务退回产生同稿相邻新编辑版；绝不是技术异常或已申请/已发布。原选定批准版仍保留。
            var working=view.at("/publicationApplication/workingDraft/ref");
            if(!validRef(ref)||!ref.equals(working)||!goal.draftRef().path("contentId").equals(ref.path("contentId"))
                    ||number(ref.path("revision"))!=number(goal.draftRef().path("revision"))+1
                    ||!goal.listingId().equals(listingId(view.path("draft"))))return null;
            return outcome(goal,"MARKETING_DRAFT",ref.path("contentId").asText(),number(ref.path("revision")),
                    number(ref.path("revision")),"FAILED","原发布申请未受理，原工作稿已退回新的可编辑版本；没有入队或发布。");
        }
        return null;
    }
    /** 已接受原送审不是已审核，原申请 ACCEPTED 也不是部门申请、入 MQ、渠道发布。 */
    @Override public List<StudioConversationEvents.Goal> read(String owner,StudioConversationEvents.Run run){
        var rows=db.queryForList("SELECT conversation_id FROM studio_v3_work_link WHERE owner_id=? AND work_id=?",owner,run.workId());
        if(rows.size()!=1)return List.of();
        try{
            var g=goal(scope(owner,json.text(rows.get(0).get("conversation_id")),run.workId(),run.runId()));
            if(g==null||!run.sessionId().equals(g.scope().session()))return List.of();
            var mark=admission(g);var actual=original(g,mark);if(actual==null)return List.of();
            var result=actual.view();var ref=result.at("/draft/ref");
            if(!g.draftRun().equals(result.path("runId").asText())||!g.draftSession().equals(result.path("sessionId").asText()))return List.of();
            var failed=confirmedFailure(g,actual);
            if(failed!=null)return List.of(failed);
            if(!validRef(ref)||!g.listingId().equals(listingId(result.path("draft"))))return List.of();
            long version=number(ref.path("revision"));
            if(g.draftRef()!=null){
                if(!g.draftRef().path("contentId").equals(ref.path("contentId")))return List.of();
                long selected=number(g.draftRef().path("revision"));
                if(SAVE.equals(g.goal())&&version!=selected+1||
                   SUBMIT.equals(g.goal())&&("SUBMIT".equals(mark.get("action"))?!g.draftRef().equals(ref):version!=selected+1)
                   ||APPLY.equals(g.goal())&&!g.draftRef().equals(ref))return List.of();
            }else if(version!=1||!("listing-v"+g.listingVersion()).equals(result.at("/draft/listingSnapshot/sourceRevision").textValue()))return List.of();
            String summary;
            switch(g.goal()){
                case SAVE -> {if(!"SAVED".equals(actual.acceptedStatus()))return List.of();summary="原营销工作稿已保存；本次保存不含送审或发布。";}
                case SUBMIT -> {if(!"WAITING_HUMAN".equals(actual.acceptedStatus()))return List.of();summary="原稿送审已受理；本人审核尚属独立操作，不等于批准。";}
                case APPLY -> {if(!"APPROVED".equals(actual.acceptedStatus())||!"ACCEPTED".equals(result.at("/publicationApplication/state").textValue())
                        ||!g.draftRef().equals(result.at("/publicationApplication/accepted/draft"))
                        ||!g.scope().owner().equals(result.at("/publicationApplication/accepted/applicantUserId").textValue())
                        ||!result.at("/publicationApplication/accepted/applicationId").asText().matches("[a-f0-9-]{36}"))return List.of();
                    summary="原营销发布申请已受理；不是新版部门申请、入队或真实发布。";}
                default -> {return List.of();}
            }
            return List.of(outcome(g,"MARKETING_DRAFT",ref.path("contentId").asText(),version,version,"SUCCEEDED",summary));
        }catch(StudioException|AuthzException denied){return List.of();}
    }
}
