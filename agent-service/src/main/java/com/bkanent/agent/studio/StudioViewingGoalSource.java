package com.bkanent.agent.studio;

import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.agent.config.AgentRagConsumerProperties;
import com.bkanent.agent.orchestration.ToolLoopState;
import com.bkanent.common.authz.*;
import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.ListingBusinessSourceRpcService;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import static com.bkanent.common.viewing.StudioViewingAppointment.*;

@Component
@ConditionalOnProperty(name="agent.studio.v3.enabled",havingValue="true")
public final class StudioViewingGoalSource implements StudioConversationIngress.RefAdapter,StudioConversationEvents.GoalSource {
    public static final String TYPE="VIEWING_APPOINTMENT",GOAL_READ="VIEWING_APPOINTMENT_READ",GOAL_CANCEL="VIEWING_APPOINTMENT_CANCEL";
    private static final String KIND="VIEWING_V3_GOAL",PREFIX="v3.internal.viewing:";
    private final StudioRepository db;
    private final StudioJson json;
    private final AgentRagConsumerProperties transport;
    private final ObjectProvider<ListingBusinessSourceRpcService> peer;
    public StudioViewingGoalSource(StudioRepository db,StudioJson json,AgentRagConsumerProperties transport,
            @Qualifier("listingBusinessSourceRpcServiceBridge") ObjectProvider<ListingBusinessSourceRpcService> peer){
        this.db=db;this.json=json;this.transport=transport;this.peer=peer;
    }
    @Override public boolean accepts(String type){return TYPE.equals(type);}
    public static boolean isGoal(String goal){return GOAL_READ.equals(goal)||GOAL_CANCEL.equals(goal);}
    public static boolean eligible(String goal,String instruction,List<Map<String,Object>> explicit,List<Map<String,Object>> resolved){
        if(!isGoal(goal)||instruction==null||explicit.size()!=1||resolved.size()!=1)return false;
        var chosen=explicit.get(0);var result=resolved.get(0);
        if(!TYPE.equals(chosen.get("type"))||!"viewingAppointment".equals(result.get("type"))||!Objects.equals(chosen.get("id"),result.get("id")))return false;
        if(GOAL_CANCEL.equals(goal)&&!"SCHEDULED".equals(result.get("appointmentStatus")))return false;
        String command=GOAL_READ.equals(goal)?"(?:查看|查询|核对)(?:选中的|这项|本次|该)?(?:带看)?预约(?:详情|状态)?":"取消(?:选中的|这项|本次|该)?(?:带看)?预约";
        return instruction.strip().matches("(?:请(?:你)?(?:帮我)?|麻烦(?:你)?(?:帮我)?|帮我)?"+command+"[。！!]?");
    }
    private static AgentAuthorizationScope.Entry scope(String owner,boolean cancel){
        var e=AgentAuthorizationScope.current();if(e==null)throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        e.requireActor(owner);
        e.session().requirePermission(READ);
        e.session().requirePermission(e.session().context().allowedOperations().contains("listing.read.all")?"listing.read.all":"listing.read");
        if(cancel)e.session().requirePermission(CANCEL);
        var ids=e.session().context().businessIdentities();
        for(String id:List.of("BROKER","COMPANY","ORG_STORE"))if(ids.getOrDefault(id,0L)<=0)throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        return e;
    }
    public void requireAllowed(String owner,String goal){scope(owner,GOAL_CANCEL.equals(goal));}
    private record ReadFact(Fact fact,String signedDigest){}
    private ReadFact source(String owner,Ref ref,Long version,String cancellationRequest){
        try{
            var e=scope(owner,false);var session=e.session();var rpc=peer.getIfAvailable();var secret=transport.getSigningSecret();
            if(rpc==null||transport.getKeyId()==null||secret==null||secret.getBytes(StandardCharsets.UTF_8).length<32)throw unavailable();
            var key=secret.getBytes(StandardCharsets.UTF_8);
            var auth=new AuthzResponse(session.snapshot(),session.context(),session.freshness());
            var req=new Request(UUID.randomUUID().toString(),ref,version,cancellationRequest,AuthzCanonicalHash.signedResponseHash(auth));
            long now=Instant.now().getEpochSecond(),until=Math.min(now+45,AuthzDeadlines.effectiveDeadline(auth.context(),auth.snapshot(),auth.freshness()));
            if(until<=now)throw new AuthzException(AuthzErrorCode.EXPIRED);
            var caller=RagRequestSigner.sign(new RagAuthEnvelope(1,transport.getKeyId(),LISTING,AGENT,RagOperation.READ,req.requestId(),req.digest(),
                RagActorMode.USER,owner,now,until,null,null),key);
            var reply=rpc.readStudioViewingAppointment(req,caller,auth);
            if(reply==null||!ref.equals(reply.fact().ref())||version!=null&&version!=reply.fact().bookedListingVersion()
                ||!owner.equals(reply.proof().actorId())||reply.proof().actorMode()!=RagActorMode.USER||reply.proof().expiresAtEpochSecond()>until)throw unavailable();
            String digest=responseDigest(req,reply.fact());
            RagRequestSigner.verify(reply.proof(),digest,AGENT,RagOperation.READ,req.requestId(),null,
                new RagSigningKey(caller.keyId(),LISTING,null,Set.of(RagOperation.READ),key),Instant.now());
            scope(owner,false);
            return new ReadFact(reply.fact(),digest);
        }catch(AuthzException failure){
            if(failure.code()==AuthzErrorCode.PERMISSION_DENIED)return deny();
            if(failure.code()==AuthzErrorCode.CONTEXT_CONFLICT)throw changed();
            if(failure.code().httpStatus()==401)throw new StudioException(HttpStatus.UNAUTHORIZED,"AUTH_401","授权已失效");
            throw unavailable();
        }catch(RagException failure){
            switch(failure.code()){
                case SOURCE_VERSION_CONFLICT:throw changed();
                case NOT_FOUND,FORBIDDEN:return deny();
                default:throw unavailable();
            }
        }catch(StudioException failure){throw failure;}
        catch(RuntimeException failure){throw unavailable();}
    }
    private static <T> T deny(){throw new StudioException(HttpStatus.NOT_FOUND,"SOURCE_NOT_ACCESSIBLE","该预约不存在或当前账号无权访问");}
    private static Ref parse(String id){
        try{return Ref.parse(id);}catch(IllegalArgumentException invalid){throw StudioException.invalid("请选择单个原预约");}
    }
    @Override public Map<String,Object> resolve(String owner,String type,String id,Long version){
        if(!accepts(type))throw StudioException.invalid("预约引用类型无效");
        var read=source(owner,parse(id),version,null);var f=read.fact();
        var value=new LinkedHashMap<String,Object>();value.put("type","viewingAppointment");value.put("id",id);
        value.put("sourceSystem","listing-viewing-appointment");value.put("sourceRevision","booked-listing:"+f.bookedListingVersion());
        value.put("label","原带看预约");value.put("appointmentStatus",f.status());value.put("factDigest",f.digest());
        value.put("readReceipt",read.signedDigest());return value;
    }
    public void register(String owner,String cid,String requestId,Map<String,Object> receipt,String goal,Map<String,Object> resolved){
        requireAllowed(owner,goal);
        var ref=parse(json.text(resolved.get("id")));
        var v=json.text(resolved.get("sourceRevision"));if(!v.matches("booked-listing:[0-9]{1,19}")||!isGoal(goal)
                ||!"listing-viewing-appointment".equals(resolved.get("sourceSystem"))||!json.text(resolved.get("factDigest")).matches("[a-f0-9]{64}")
                ||!json.text(resolved.get("readReceipt")).matches("[a-f0-9]{64}")||GOAL_CANCEL.equals(goal)&&!"SCHEDULED".equals(resolved.get("appointmentStatus")))throw changed();
        long version=Long.parseLong(v.substring("booked-listing:".length()));
        String work=json.required(receipt.get("workId"),"工作编号",64),run=json.required(receipt.get("runId"),"原运行编号",128);
        var w=db.work(owner,work,false);
        var rows=db.queryForList("""
            SELECT r.context_revision FROM studio_v3_work_link l JOIN studio_run r ON l.owner_id=r.owner_id AND l.work_id=r.work_id
            WHERE l.owner_id=? AND l.conversation_id=? AND l.work_id=? AND r.run_id=?""",owner,cid,work,run);
        if(rows.size()!=1||json.number(rows.get(0).get("context_revision"))!=json.number(w.get("context_revision")))throw changed();
        var ids=scope(owner,GOAL_CANCEL.equals(goal)).session().context().businessIdentities();
        var data=new LinkedHashMap<String,Object>();data.put("goal",goal);data.put("ref",ref.id());data.put("version",version);
        data.put("work",work);data.put("run",run);data.put("session",w.get("session_id"));data.put("context",w.get("context_revision"));
        data.put("company",ids.get("COMPANY"));data.put("store",ids.get("ORG_STORE"));data.put("broker",ids.get("BROKER"));
        data.put("factDigest",resolved.get("factDigest"));data.put("readReceipt",resolved.get("readReceipt"));
        if(GOAL_CANCEL.equals(goal))data.put("cancellationRequestId","v3-viewing-"+json.hash(List.of(owner,work,run,ref.id())));
        String key=PREFIX+json.hash(List.of(owner,cid,requestId));data.put("internalKey",key);
        long now=System.currentTimeMillis();
        if(db.update("INSERT INTO studio_command(work_id,owner_id,request_id,request_hash,kind,status,receipt_json,created_at_ms,updated_at_ms) VALUES (?,?,?,?,?,?,?,?,?)",
            work,owner,key,json.hash(data),KIND,"ACCEPTED",json.write(data),now,now)!=1)throw changed();
    }
    private record Goal(String goal,Ref ref,long version,String work,String run,String session,long context,long company,long store,long broker,
                        String factDigest,String readReceipt,String cancellationRequest){}
    private Goal find(String owner,String work){
        var rows=db.queryForList("SELECT request_id,receipt_json FROM studio_command WHERE work_id=? AND owner_id=? AND kind=? AND status='ACCEPTED' AND request_id LIKE 'v3.internal.viewing:%'",work,owner,KIND);
        if(rows.isEmpty())return null;if(rows.size()!=1)throw changed();
        var x=json.read(json.text(rows.get(0).get("receipt_json")));String key=json.text(rows.get(0).get("request_id"));
        if(!key.matches("v3\\.internal\\.viewing:[a-f0-9]{64}")||!key.equals(x.get("internalKey"))||!work.equals(x.get("work"))
                ||!isGoal(json.text(x.get("goal"))))throw changed();
        return new Goal(json.text(x.get("goal")),parse(json.text(x.get("ref"))),json.number(x.get("version")),work,
            json.text(x.get("run")),json.text(x.get("session")),json.number(x.get("context")),json.number(x.get("company")),json.number(x.get("store")),json.number(x.get("broker")),
            json.text(x.get("factDigest")),json.text(x.get("readReceipt")),(String)x.get("cancellationRequestId"));
    }
    private void current(String owner,Goal g,boolean cancel){
        var w=db.work(owner,g.work,false);var ids=scope(owner,cancel).session().context().businessIdentities();
        if(!g.session.equals(w.get("session_id"))||g.context!=json.number(w.get("context_revision"))
            ||!Objects.equals(g.company,ids.get("COMPANY"))||!Objects.equals(g.store,ids.get("ORG_STORE"))||!Objects.equals(g.broker,ids.get("BROKER"))
            ||db.queryForList("SELECT run_id FROM studio_run WHERE owner_id=? AND work_id=? AND run_id=? AND context_revision=?",owner,g.work,g.run,g.context).size()!=1)throw changed();
    }
    public Map<String,Object> selection(String owner,String work){
        var g=find(owner,work);if(g==null)throw StudioException.missing();
        boolean cancel=GOAL_CANCEL.equals(g.goal);current(owner,g,cancel);
        var f=source(owner,g.ref,g.version,g.cancellationRequest).fact;
        var data=new LinkedHashMap<String,Object>();data.put("type",TYPE);data.put("id",g.ref.id());data.put("version",g.version);
        data.put("runId",g.run);data.put("operation",cancel?"CANCEL":"READ");data.put("path",g.ref.path());data.put("status",f.status());
        data.put("plannedAt",Instant.ofEpochMilli(f.plannedAtMs()).toString());data.put("createdAt",Instant.ofEpochMilli(f.createdAtMs()).toString());
        if(f.cancelledAtMs()!=null)data.put("cancelledAt",Instant.ofEpochMilli(f.cancelledAtMs()).toString());
        if(cancel&&"SCHEDULED".equals(f.status()))data.put("requestId",g.cancellationRequest);
        if(f.cancellationId()!=null)data.put("cancellationId",f.cancellationId());
        current(owner,g,cancel);
        return data;
    }
    public boolean admitted(ToolLoopState state){
        if(state==null||state.request==null||state.request.context()==null||!(state.request.context().get("workId") instanceof String work))return false;
        var g=find(state.userId,work);return g!=null&&g.run.equals(state.runId)&&g.session.equals(state.sessionId);
    }
    public String actualCompletion(ToolLoopState state){
        if(!admitted(state))return null;String w=(String)state.request.context().get("workId");
        return read(state.userId,new StudioConversationEvents.Run(w,state.runId,state.sessionId)).stream().map(StudioConversationEvents.Goal::summary).findFirst().orElse(null);
    }
    @Override public List<StudioConversationEvents.Goal> read(String owner,StudioConversationEvents.Run run){
        var g=find(owner,run.workId());if(g==null||!g.run.equals(run.runId())||!g.session.equals(run.sessionId()))return List.of();
        final Fact f;
        try{current(owner,g,false);f=source(owner,g.ref,g.version,g.cancellationRequest).fact;}
        catch(AuthzException failure){if(failure.code()==AuthzErrorCode.PERMISSION_DENIED)return List.of();throw failure;}
        catch(StudioException failure){if(failure.status().value()==403||failure.status().value()==404||"SOURCE_VERSION_CONFLICT".equals(failure.code()))return List.of();throw failure;}
        boolean cancel=GOAL_CANCEL.equals(g.goal);String summary;StudioConversationEvents.BusinessRef original;
        if(cancel){
            if(f.cancellationId()==null)return List.of();
            summary="本工作原预约已取消；不代表实际发生带看。";original=new StudioConversationEvents.BusinessRef("VIEWING_APPOINTMENT_CANCELLATION",f.cancellationId(),g.version);
        }else{
            if(!g.factDigest.equals(f.digest())||!g.readReceipt.matches("[a-f0-9]{64}"))return List.of();
            String planned=DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.of("Asia/Shanghai")).format(Instant.ofEpochMilli(f.plannedAtMs()));
            summary="原预约"+("SCHEDULED".equals(f.status())?"已预约，计划时间：":"已取消，原安排时间：")+planned+"（北京时间），非实际带看。";
            original=new StudioConversationEvents.BusinessRef("VIEWING_APPOINTMENT_READ",g.readReceipt,g.version);
        }
        var outcome=new StudioConversationEvents.Outcome(TYPE,g.ref.id(),g.version,"SUCCEEDED",summary,original);
        return List.of(new StudioConversationEvents.Goal(cancel?"viewing.appointment.cancel":"viewing.appointment.read",1,
            Set.of(TYPE+":"+g.ref.id()),List.of(outcome),summary));
    }
    private static StudioException changed(){return StudioException.conflict("SOURCE_VERSION_CONFLICT","原预约或选中范围已有变化，请重新核对");}
    private static StudioException unavailable(){return StudioException.unavailable("原预约来源暂不可核实，未执行其它业务");}
}
