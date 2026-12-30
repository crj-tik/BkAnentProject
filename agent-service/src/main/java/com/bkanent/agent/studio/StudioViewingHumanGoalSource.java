package com.bkanent.agent.studio;

import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.agent.orchestration.ToolLoopState;
import com.bkanent.common.authz.*;
import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.CustomerStudioReferenceRpcService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.http.HttpStatus;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import static com.bkanent.common.viewing.StudioViewingHuman.*;

/** 原本人实看登记/确认反馈各自冻结一项精确事实来源；整个工作不向模型开放任何写工具。 */
@Component
@ConditionalOnProperty(name="agent.studio.v3.enabled",havingValue="true")
public final class StudioViewingHumanGoalSource implements StudioConversationIngress.RefAdapter,StudioConversationEvents.GoalSource {
    public static final String ACTUAL_TYPE="VIEWING_ACTUAL_REGISTRATION",FEEDBACK_TYPE="VIEWING_FEEDBACK";
    public static final String GOAL_ACTUAL="VIEWING_ACTUAL_REGISTER",GOAL_FEEDBACK="VIEWING_FEEDBACK_CONFIRM";
    private static final String KIND="VIEWING_HUMAN_V3_GOAL",PREFIX="v3.internal.viewing-human:";
    private final StudioRepository db;
    private final StudioJson json;
    private final String keyId,secret;
    private final ObjectProvider<CustomerStudioReferenceRpcService> rpc;
    public StudioViewingHumanGoalSource(StudioRepository db,StudioJson json,
            @Value("${agent.studio.v3.customer-reference-key-id:agent-customer-studio-ref-current}") String keyId,
            @Value("${agent.studio.v3.customer-reference-signing-secret:${CUSTOMER_STUDIO_REF_RPC_SECRET:}}") String secret,
            @Qualifier("customerStudioReferenceBridge") ObjectProvider<CustomerStudioReferenceRpcService> rpc){
        this.db=db;this.json=json;this.keyId=keyId;this.secret=secret;this.rpc=rpc;
    }
    public static boolean isGoal(String goal){return GOAL_ACTUAL.equals(goal)||GOAL_FEEDBACK.equals(goal);}
    @Override public boolean accepts(String type){return ACTUAL_TYPE.equals(type)||FEEDBACK_TYPE.equals(type);}
    private static Mode mode(String type){if(ACTUAL_TYPE.equals(type))return Mode.ACTUAL;if(FEEDBACK_TYPE.equals(type))return Mode.FEEDBACK;throw StudioException.invalid("请选择实际带看或其反馈");}
    private static String type(Mode mode){return mode==Mode.ACTUAL?ACTUAL_TYPE:FEEDBACK_TYPE;}
    private static String goal(Mode mode){return mode==Mode.ACTUAL?GOAL_ACTUAL:GOAL_FEEDBACK;}
    private static Ref parse(String type,String id){try{return Ref.parse(mode(type),id);}catch(IllegalArgumentException e){throw StudioException.invalid("实看来源编号无效");}}
    private static AgentAuthorizationScope.Entry scope(String owner,Ref target,boolean write){
        var e=AgentAuthorizationScope.current();if(e==null)throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        e.requireActor(owner);e.session().requirePermission(READ);
        if(target.source()==Source.TEMPORARY)e.session().requirePermission(TEMP_READ);
        if(write){
            e.session().requirePermission(target.mode()==Mode.ACTUAL?WRITE:target.source()==Source.FORMAL?FEEDBACK:FEEDBACK_TEMP);
            if(target.mode()==Mode.ACTUAL&&target.source()==Source.TEMPORARY)e.session().requirePermission(e.session().context().allowedOperations().contains("listing.read.all")?"listing.read.all":"listing.read");
        }
        var ids=e.session().context().businessIdentities();
        for(String id:List.of("BROKER","COMPANY","ORG_STORE"))if(ids.getOrDefault(id,0L)<=0)throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        return e;
    }
    private Fact source(String owner,Ref ref,Long expected,Long listing,String version,String actionRequest){
        try{
            var entry=scope(owner,ref,false);var auth=entry.response();var peer=rpc.getIfAvailable();
            if(auth.context().runId()!=null||peer==null||keyId==null||secret==null||secret.getBytes(StandardCharsets.UTF_8).length<32)throw unavailable();
            var key=secret.getBytes(StandardCharsets.UTF_8);var req=new Request(UUID.randomUUID().toString(),ref,expected,listing,version,actionRequest,AuthzCanonicalHash.signedResponseHash(auth));
            long now=Instant.now().getEpochSecond(),expires=Math.min(now+45,AuthzDeadlines.effectiveDeadline(auth.context(),auth.snapshot(),auth.freshness()));
            if(expires<=now)throw new AuthzException(AuthzErrorCode.EXPIRED);
            var proof=RagRequestSigner.sign(new RagAuthEnvelope(1,keyId,CUSTOMER,AGENT,RagOperation.READ,req.requestId(),req.digest(),RagActorMode.USER,owner,now,expires,null,null),key);
            var reply=peer.readStudioViewingHuman(req,proof,auth);
            if(reply==null||!owner.equals(reply.proof().actorId())||reply.proof().actorMode()!=RagActorMode.USER||reply.proof().expiresAtEpochSecond()>expires)throw unavailable();
            RagRequestSigner.verify(reply.proof(),responseDigest(req,reply.fact()),AGENT,RagOperation.READ,req.requestId(),null,
                new RagSigningKey(keyId,CUSTOMER,null,Set.of(RagOperation.READ),key),Instant.now());
            scope(owner,ref,false);return reply.fact();
        }catch(RagException e){switch(e.code()){
            case SOURCE_VERSION_CONFLICT:throw changed();
            case FORBIDDEN,NOT_FOUND:throw missing();
            case AUTHENTICATION_EXPIRED:throw new StudioException(HttpStatus.UNAUTHORIZED,"AUTH_401","当前授权已过期");
            default:throw unavailable();
        }}catch(AuthzException e){
            if(e.code()==AuthzErrorCode.PERMISSION_DENIED)throw missing();
            if(e.code().httpStatus()==401)throw new StudioException(HttpStatus.UNAUTHORIZED,"AUTH_401","当前授权已过期");
            throw unavailable();
        }catch(StudioException e){throw e;}
        catch(RuntimeException e){throw unavailable();}
    }
    private static boolean versions(Ref r,Long version){
        return r.mode()==Mode.ACTUAL&&r.source()==Source.FORMAL?version==null:version!=null&&version>=0&&version<Long.MAX_VALUE;
    }
    @Override public Map<String,Object> resolve(String owner,String type,String id,Long version){
        var r=parse(type,id);if(!versions(r,version))throw StudioException.invalid("请确认原实看或反馈使用的具体业务版本");
        var f=source(owner,r,version,null,null,null);
        var data=new LinkedHashMap<String,Object>();data.put("type",r.mode()==Mode.ACTUAL?"actualViewingSelection":"viewingFeedback");
        data.put("id",id);data.put("sourceSystem","customer-viewing-human");data.put("sourceRevision",f.sourceVersion());
        data.put("sourceType",type);data.put("listingId",f.listingId());data.put("sourceVerified",f.sourceVerified());data.put("canSubmit",f.canSubmit());
        if(version!=null)data.put("expectedVersion",version);
        data.put("label",r.mode()==Mode.ACTUAL?"实际带看待本人登记":"本人原实看反馈");
        return data;
    }
    public static boolean eligible(String goal,String instruction,List<Map<String,Object>> explicit,List<Map<String,Object>> resolved){
        if(!isGoal(goal)||instruction==null||explicit.size()!=1||resolved.size()!=1)return false;
        var a=explicit.get(0);var b=resolved.get(0);
        if(!(a.get("type") instanceof String type)||!Set.of(ACTUAL_TYPE,FEEDBACK_TYPE).contains(type)||!goal(mode(type)).equals(goal)
                ||!type.equals(b.get("sourceType"))||!Objects.equals(a.get("id"),b.get("id"))||!Boolean.TRUE.equals(b.get("canSubmit")))return false;
        String words=GOAL_ACTUAL.equals(goal)?"登记(?:选中的|本次|这次)?实际带看":"确认(?:选中的|本次|该项)?实看反馈";
        return instruction.strip().matches("(?:请(?:你)?(?:帮我)?|麻烦(?:你)?(?:帮我)?|帮我)?"+words+"[。！!]?");
    }
    public void requireAllowed(String owner,String goal,Map<String,Object> selected){
        var r=parse(json.text(selected.get("sourceType")),json.text(selected.get("id")));
        if(!goal(r.mode()).equals(goal)||!Boolean.TRUE.equals(selected.get("canSubmit")))throw changed();
        scope(owner,r,true);
    }
    public void register(String owner,String cid,String request,Map<String,Object> accepted,String goal,Map<String,Object> selected){
        requireAllowed(owner,goal,selected);
        var r=parse(json.text(selected.get("sourceType")),json.text(selected.get("id")));
        if(!"customer-viewing-human".equals(selected.get("sourceSystem")))throw changed();
        Long expected=selected.get("expectedVersion")==null?null:json.number(selected.get("expectedVersion"));
        if(!versions(r,expected))throw changed();
        long listing=json.number(selected.get("listingId"));String revision=json.required(selected.get("sourceRevision"),"原来源版本",128);
        if(listing<=0||(!Boolean.TRUE.equals(selected.get("sourceVerified"))&&!(r.mode()==Mode.ACTUAL&&r.source()==Source.TEMPORARY)))throw changed();
        String work=json.required(accepted.get("workId"),"原工作编号",64),run=json.required(accepted.get("runId"),"原运行编号",128);
        var w=db.work(owner,work,false);
        var rows=db.queryForList("SELECT r.context_revision FROM studio_v3_work_link l JOIN studio_run r ON l.owner_id=r.owner_id AND l.work_id=r.work_id WHERE l.owner_id=? AND l.conversation_id=? AND l.work_id=? AND r.run_id=?",owner,cid,work,run);
        if(rows.size()!=1||json.number(rows.get(0).get("context_revision"))!=json.number(w.get("context_revision")))throw changed();
        var ids=scope(owner,r,true).session().context().businessIdentities();
        var value=new LinkedHashMap<String,Object>();value.put("type",type(r.mode()));value.put("ref",r.id());
        value.put("listingId",listing);value.put("sourceVersion",revision);value.put("expectedVersion",expected);
        value.put("work",work);value.put("run",run);value.put("session",w.get("session_id"));value.put("context",w.get("context_revision"));
        value.put("company",ids.get("COMPANY"));value.put("store",ids.get("ORG_STORE"));value.put("broker",ids.get("BROKER"));
        value.put("actionKey",(r.mode()==Mode.ACTUAL?"v3-actual-":"v3-feedback-")+json.hash(List.of(owner,work,run,r.mode().name(),r.id())));
        String key=PREFIX+json.hash(List.of(owner,cid,request));value.put("internalKey",key);
        long now=System.currentTimeMillis();
        if(db.update("INSERT INTO studio_command(work_id,owner_id,request_id,request_hash,kind,status,receipt_json,created_at_ms,updated_at_ms) VALUES (?,?,?,?,?,?,?,?,?)",
            work,owner,key,json.hash(value),KIND,"ACCEPTED",json.write(value),now,now)!=1)throw changed();
    }
    private record Goal(Ref ref,long listing,String revision,Long expected,String actionKey,String work,String run,String session,long context,long company,long store,long broker){}
    private Goal find(String owner,String work){
        var rows=db.queryForList("SELECT request_id,receipt_json FROM studio_command WHERE owner_id=? AND work_id=? AND kind=? AND status='ACCEPTED' AND request_id LIKE 'v3.internal.viewing-human:%'",owner,work,KIND);
        if(rows.isEmpty())return null;if(rows.size()!=1)throw changed();
        var x=json.read(json.text(rows.get(0).get("receipt_json")));String key=json.text(rows.get(0).get("request_id"));
        if(!key.matches("v3\\.internal\\.viewing-human:[a-f0-9]{64}")||!key.equals(x.get("internalKey"))||!work.equals(x.get("work")))throw changed();
        return new Goal(parse(json.text(x.get("type")),json.text(x.get("ref"))),json.number(x.get("listingId")),json.text(x.get("sourceVersion")),
            x.get("expectedVersion")==null?null:json.number(x.get("expectedVersion")),json.text(x.get("actionKey")),work,json.text(x.get("run")),json.text(x.get("session")),
            json.number(x.get("context")),json.number(x.get("company")),json.number(x.get("store")),json.number(x.get("broker")));
    }
    private void current(String owner,Goal g,boolean write){
        var w=db.work(owner,g.work,false);var ids=scope(owner,g.ref,write).session().context().businessIdentities();
        if(!g.session.equals(w.get("session_id"))||g.context!=json.number(w.get("context_revision"))||!Objects.equals(g.company,ids.get("COMPANY"))
            ||!Objects.equals(g.store,ids.get("ORG_STORE"))||!Objects.equals(g.broker,ids.get("BROKER"))
            ||db.queryForList("SELECT run_id FROM studio_run WHERE owner_id=? AND work_id=? AND run_id=? AND context_revision=?",owner,g.work,g.run,g.context).size()!=1)throw changed();
    }
    public Map<String,Object> selection(String owner,String work){
        var g=find(owner,work);if(g==null)throw StudioException.missing();
        current(owner,g,false);var f=source(owner,g.ref,g.expected,g.listing,g.revision,g.actionKey);var result=new LinkedHashMap<String,Object>();
        result.put("type",type(g.ref.mode()));result.put("id",g.ref.id());result.put("operation",g.ref.mode()==Mode.ACTUAL?"REGISTER_ACTUAL":"CONFIRM_FEEDBACK");
        result.put("source",g.ref.source().name());result.put("buyer",g.ref.buyer());result.put("listingId",Long.toString(g.listing));result.put("runId",g.run);
        result.put("path",g.ref.path());result.put("sourceVersion",g.revision);result.put("sourceVerified",f.sourceVerified());if(g.expected!=null)result.put("version",g.expected);
        if(g.ref.mode()==Mode.FEEDBACK)result.put("tripId",g.ref.target());
        else if(g.ref.source()==Source.FORMAL)result.put("inquiryId",g.ref.target());
        if(f.occurredAtMs()!=null)result.put("occurredAt",Instant.ofEpochMilli(f.occurredAtMs()).toString());
        if(f.receiptId()!=null){result.put("receiptId",f.receiptId());if(f.receiptVersion()!=null)result.put("receiptVersion",f.receiptVersion());}
        else if(f.canSubmit()){current(owner,g,true);result.put("requestId",g.actionKey);}
        return result;
    }
    public boolean admitted(ToolLoopState state){
        if(state==null||state.request==null||state.request.context()==null||!(state.request.context().get("workId") instanceof String work))return false;
        var g=find(state.userId,work);return g!=null&&g.run.equals(state.runId)&&g.session.equals(state.sessionId);
    }
    /** 此能力只读当前真实用户原入口，异步旧Run不得代为申报、确认或查新回执。 */
    public String actualCompletion(ToolLoopState state){return null;}
    public List<StudioConversationEvents.Goal> read(String owner,StudioConversationEvents.Run run){
        var g=find(owner,run.workId());if(g==null||!g.run.equals(run.runId())||!g.session.equals(run.sessionId()))return List.of();
        Fact f;
        try{current(owner,g,false);f=source(owner,g.ref,g.expected,g.listing,g.revision,g.actionKey);}
        catch(AuthzException e){if(e.code()==AuthzErrorCode.PERMISSION_DENIED)return List.of();throw e;}
        catch(StudioException e){if(e.status().value()==403||e.status().value()==404||"SOURCE_VERSION_CONFLICT".equals(e.code()))return List.of();throw e;}
        if(f.receiptId()==null)return List.of();
        boolean feedback=g.ref.mode()==Mode.FEEDBACK;
        String when=DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.of("Asia/Shanghai")).format(Instant.ofEpochMilli(f.occurredAtMs()));
        String summary=feedback?"本人已确认原实看反馈修订，评价内容以原确认记录为准。":"原实际带看已登记，真实发生时间 "+when+"（北京时间）；计数及异常以原实看单为准。";
        var ref=new StudioConversationEvents.BusinessRef(feedback?"VIEWING_FEEDBACK_REVISION":"ACTUAL_VIEWING_TRIP",f.receiptId(),f.receiptVersion());
        var outcome=new StudioConversationEvents.Outcome(type(g.ref.mode()),g.ref.id(),g.expected,"SUCCEEDED",summary,ref);
        return List.of(new StudioConversationEvents.Goal(feedback?"viewing.feedback.confirm":"viewing.actual.register",1,Set.of(type(g.ref.mode())+":"+g.ref.id()),List.of(outcome),summary));
    }
    private static StudioException missing(){return new StudioException(HttpStatus.NOT_FOUND,"SOURCE_NOT_ACCESSIBLE","当前账号无权访问此原实看事实");}
    private static StudioException changed(){return StudioException.conflict("SOURCE_VERSION_CONFLICT","实看或反馈原事实与所选来源、版本不一致，请核对");}
    private static StudioException unavailable(){return StudioException.unavailable("实看原事实尚不可核实，未执行其他操作");}
}
