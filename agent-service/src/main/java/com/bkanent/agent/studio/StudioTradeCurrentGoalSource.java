package com.bkanent.agent.studio;

import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.agent.config.AgentRagConsumerProperties;
import com.bkanent.agent.orchestration.ToolLoopState;
import com.bkanent.common.authz.*;
import com.bkanent.common.listing.StudioTradeCurrentRef;
import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.ListingBusinessSourceRpcService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import static com.bkanent.common.listing.StudioTradeCurrentRef.*;

/** 签约/过户已有原单的批量当前状态核对，不具备任何写能力；完成只源于逐单真实 current 回执。 */
@Component
@ConditionalOnProperty(name="agent.studio.v3.enabled",havingValue="true")
public final class StudioTradeCurrentGoalSource implements StudioConversationIngress.RefAdapter,StudioConversationEvents.GoalSource {
    public static final String SIGNING_GOAL="SIGNING_REGISTRATION_READ",TRANSFER_GOAL="TRANSFER_EVIDENCE_READ",BATCH_GOAL="TRADE_STATUS_READ";
    private static final String KIND="TRADE_V3_CURRENT_READ",PREFIX="v3.internal.trade-read:";
    private final StudioRepository db;
    private final StudioJson json;
    private final AgentRagConsumerProperties transport;
    private final ObjectProvider<ListingBusinessSourceRpcService> listing;
    public StudioTradeCurrentGoalSource(StudioRepository db,StudioJson json,AgentRagConsumerProperties transport,
             @Qualifier("listingBusinessSourceRpcServiceBridge") ObjectProvider<ListingBusinessSourceRpcService> listing){
        this.db=db;this.json=json;this.transport=transport;this.listing=listing;
    }
    @Override public boolean accepts(String type){return SIGNING.equals(type)||TRANSFER.equals(type);}
    public static boolean isGoal(String goal){return SIGNING_GOAL.equals(goal)||TRANSFER_GOAL.equals(goal)||BATCH_GOAL.equals(goal);}
    public static boolean affirmative(String goal,String text){
        if(!isGoal(goal)||text==null)return false;
        String prefix="(?:请(?:你)?(?:帮我)?|麻烦(?:你)?(?:帮我)?|帮我)?(?:查看|查询|核对)(?:这份|这笔|这项|本笔|本次|这些|所选的?|选中的?|已选的?|当前选中的?)?";
        String target=SIGNING_GOAL.equals(goal)?"(?:签约单|签约登记|签约)":
            TRANSFER_GOAL.equals(goal)?"(?:过户材料|过户单|过户)":"(?:签约(?:单|登记)?(?:和|及|与|、)过户(?:材料|单)?|过户(?:材料|单)?(?:和|及|与|、)签约(?:单|登记)?)";
        return text.strip().matches(prefix+target+"(?:的)?(?:当前|目前)?(?:状态|进度)[。！!]?");
    }
    public static boolean eligible(String goal,String text,List<Map<String,Object>> explicit,List<Map<String,Object>> resolved){
        if(!affirmative(goal,text)||explicit.isEmpty()||explicit.size()!=resolved.size()||explicit.size()>16)return false;
        var kinds=new HashSet<String>();var seen=new HashSet<String>();
        try{
            for(int i=0;i<explicit.size();i++){
                var e=explicit.get(i);var r=resolved.get(i);String type=String.valueOf(e.get("type")),id=String.valueOf(e.get("id"));
                var ref=Ref.parse(type,id);if(!(e.get("version") instanceof Number n)||!seen.add(type+":"+id)
                   ||!type.equals(r.get("tradeRefType"))||!id.equals(r.get("id"))
                   ||!"listing-trade-current".equals(r.get("sourceSystem"))
                   ||!Objects.equals(r.get("sourceRevision"),"current:"+n)
                   ||!String.valueOf(r.get("factDigest")).matches("[a-f0-9]{64}")||!String.valueOf(r.get("readReceipt")).matches("[a-f0-9]{64}"))return false;
                kinds.add(ref.type());
            }
        }catch(RuntimeException bad){return false;}
        return SIGNING_GOAL.equals(goal)?kinds.equals(Set.of(SIGNING)):TRANSFER_GOAL.equals(goal)?kinds.equals(Set.of(TRANSFER)):kinds.equals(Set.of(SIGNING,TRANSFER));
    }
    private static AgentAuthorizationScope.Entry authorize(String owner,String type){
        var e=AgentAuthorizationScope.current();
        if(e==null)throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        e.requireActor(owner);var s=e.session();
        String own=SIGNING.equals(type)?SIGNING_OWN:TRANSFER_OWN,review=SIGNING.equals(type)?SIGNING_REVIEW:TRANSFER_REVIEW;
        // 不从通用 listing.read 或旧管理员标志取得原交易权限；本人/专项均由原 current 范围独立再核。
        var c=s.context();if(!c.allowedOperations().contains(own)&&!c.allowedOperations().contains(review))throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        s.requirePermission(c.allowedOperations().contains(own)?own:review);
        return e;
    }
    public void requireAllowed(String owner,String goal){
        try{
            if(!isGoal(goal))throw StudioException.invalid("原交易核对目标无效");
            if(!TRANSFER_GOAL.equals(goal))authorize(owner,SIGNING);
            if(!SIGNING_GOAL.equals(goal))authorize(owner,TRANSFER);
        }catch(AuthzException denied){throw map(denied);}
    }
    private record Original(Fact fact,String receipt){}
    private Original source(String owner,Ref ref,Long version){
        try{
            var e=authorize(owner,ref.type());var s=e.session();var rpc=listing.getIfAvailable();var secret=transport.getSigningSecret();
            if(rpc==null||transport.getKeyId()==null||secret==null||secret.getBytes(StandardCharsets.UTF_8).length<32)throw unavailable();
            var key=secret.getBytes(StandardCharsets.UTF_8);var auth=new AuthzResponse(s.snapshot(),s.context(),s.freshness());
            var req=new Request(UUID.randomUUID().toString(),ref,version,AuthzCanonicalHash.signedResponseHash(auth));
            long now=Instant.now().getEpochSecond(),expires=Math.min(now+45,AuthzDeadlines.effectiveDeadline(auth.context(),auth.snapshot(),auth.freshness()));
            if(now>=expires)throw new AuthzException(AuthzErrorCode.EXPIRED);
            var proof=RagRequestSigner.sign(new RagAuthEnvelope(1,transport.getKeyId(),LISTING,AGENT,RagOperation.READ,req.requestId(),req.digest(),
                    RagActorMode.USER,owner,now,expires,null,null),key);
            var reply=rpc.readStudioTradeCurrent(req,proof,auth);
            if(reply==null||reply.fact()==null||reply.proof()==null||!ref.equals(reply.fact().ref())||version!=reply.fact().sourceVersion()
                ||!owner.equals(reply.proof().actorId())||reply.proof().actorMode()!=RagActorMode.USER||reply.proof().expiresAtEpochSecond()>expires)throw unavailable();
            var digest=StudioTradeCurrentRef.responseDigest(req,reply.fact());
            RagRequestSigner.verify(reply.proof(),digest,AGENT,RagOperation.READ,req.requestId(),null,
                    new RagSigningKey(proof.keyId(),LISTING,null,Set.of(RagOperation.READ),key),Instant.now());
            authorize(owner,ref.type());return new Original(reply.fact(),digest);
        }catch(AuthzException e){throw map(e);}
        catch(RagException failure){throw switch(failure.code()){
            case FORBIDDEN,NOT_FOUND -> denied();case SOURCE_VERSION_CONFLICT -> changed();
            case AUTHENTICATION_EXPIRED -> expired();default -> unavailable();};}
        catch(StudioException e){throw e;}
        catch(IllegalArgumentException invalid){throw StudioException.invalid("原交易编号与原版本不符，请在原工作台明确选择");}
        catch(RuntimeException failure){throw unavailable();}
    }
    @Override public Map<String,Object> resolve(String owner,String type,String id,Long version){
        Ref ref;
        try{ref=Ref.parse(type,id);if(version==null||version<0)throw new IllegalArgumentException();
            new Request("validate",ref,version,"a".repeat(64));
        }catch(IllegalArgumentException ex){throw StudioException.invalid("请选择确切原签约/过户当前单据及版本");}
        var verified=source(owner,ref,version);var fact=verified.fact();
        return Map.ofEntries(Map.entry("type",SIGNING.equals(type)?"signingRegistration":"transferEvidence"),
            Map.entry("tradeRefType",type),Map.entry("id",ref.id()),Map.entry("sourceSystem","listing-trade-current"),
            Map.entry("sourceRevision","current:"+fact.sourceVersion()),Map.entry("label",SIGNING.equals(type)?"原签约登记":"原过户材料"),
            Map.entry("currentStatus",fact.status()),Map.entry("registrationRevision",fact.registrationRevision()),
            Map.entry("originalView",fact.originalView().name()),Map.entry("factDigest",fact.digest()),Map.entry("readReceipt",verified.receipt()));
    }
    public void register(String owner,String cid,String rid,Map<String,Object> receipt,String goal,List<Map<String,Object>> resolved){
        requireAllowed(owner,goal);
        String work=json.required(receipt.get("workId"),"原工作编号",64),run=json.required(receipt.get("runId"),"原运行编号",128);
        var w=db.work(owner,work,false);String session=json.text(w.get("session_id"));
        var linked=db.queryForList("""
            SELECT r.run_id FROM studio_run r JOIN studio_v3_work_link l ON r.owner_id=l.owner_id AND r.work_id=l.work_id
            WHERE l.owner_id=? AND l.conversation_id=? AND l.work_id=? AND r.run_id=?""",owner,cid,work,run);
        if(linked.size()!=1||resolved.isEmpty()||resolved.size()>16)throw changed();
        var targets=new ArrayList<Map<String,Object>>();var seen=new HashSet<String>();
        for(var item:resolved){
            String type=json.text(item.get("tradeRefType")),id=json.text(item.get("id")),rev=json.text(item.get("sourceRevision"));
            if(!accepts(type)||!"listing-trade-current".equals(item.get("sourceSystem"))||!rev.matches("current:[0-9]{1,19}")
                    ||!json.text(item.get("factDigest")).matches("[a-f0-9]{64}")||!json.text(item.get("readReceipt")).matches("[a-f0-9]{64}")
                    ||!seen.add(type+":"+id))throw changed();
            long version=Long.parseLong(rev.substring(8));new Request("validate",Ref.parse(type,id),version,"a".repeat(64));
            targets.add(Map.of("type",type,"id",id,"version",version,"digest",item.get("factDigest"),"receipt",item.get("readReceipt")));
        }
        String key=PREFIX+json.hash(List.of(owner,cid,rid));var frozen=Map.of("key",key,"goal",goal,"cid",cid,"work",work,"run",run,"session",session,"targets",targets);
        long now=System.currentTimeMillis();
        if(db.update("INSERT INTO studio_command(work_id,owner_id,request_id,request_hash,kind,status,receipt_json,created_at_ms,updated_at_ms) VALUES (?,?,?,?,?,?,?,?,?)",
                work,owner,key,json.hash(frozen),KIND,"ACCEPTED",json.write(frozen),now,now)!=1)throw changed();
    }
    private Map<String,Object> find(String owner,StudioConversationEvents.Run run){
        var rows=db.queryForList("""
            SELECT c.receipt_json,c.request_id,c.request_hash,l.conversation_id FROM studio_command c
            JOIN studio_work w ON w.owner_id=c.owner_id AND w.work_id=c.work_id
            JOIN studio_v3_work_link l ON l.owner_id=w.owner_id AND l.work_id=w.work_id
            JOIN studio_run r ON r.owner_id=c.owner_id AND r.work_id=c.work_id
            WHERE c.owner_id=? AND c.work_id=? AND w.session_id=? AND r.run_id=? AND c.kind=? AND c.status='ACCEPTED'""",
            owner,run.workId(),run.sessionId(),run.runId(),KIND);
        Map<String,Object> found=null;
        for(var row:rows){
            var stored=json.read(json.text(row.get("receipt_json")));String key=json.text(row.get("request_id"));
            if(!key.matches("v3\\.internal\\.trade-read:[a-f0-9]{64}")||!key.equals(stored.get("key"))||!run.workId().equals(stored.get("work"))
                ||!run.sessionId().equals(stored.get("session"))||!Objects.equals(row.get("conversation_id"),stored.get("cid"))
                ||!json.hash(stored).equals(row.get("request_hash"))||!isGoal(json.text(stored.get("goal"))))throw changed();
            if(run.runId().equals(stored.get("run"))){if(found!=null)throw changed();found=stored;}
        }
        return found;
    }
    public boolean admitted(ToolLoopState state){
        if(state==null||state.request==null||state.request.context()==null||!(state.request.context().get("workId") instanceof String work))return false;
        return find(state.userId,new StudioConversationEvents.Run(work,state.runId,state.sessionId))!=null;
    }
    public String actualCompletion(ToolLoopState state){
        if(!admitted(state))return null;
        var run=new StudioConversationEvents.Run((String)state.request.context().get("workId"),state.runId,state.sessionId);
        return read(state.userId,run).stream().map(StudioConversationEvents.Goal::summary).findFirst().orElse(null);
    }
    @Override public List<StudioConversationEvents.Goal> read(String owner,StudioConversationEvents.Run run){
        var stored=find(owner,run);if(stored==null)return List.of();
        var targets=json.objects(stored.get("targets"));if(targets.isEmpty())throw changed();
        var expected=new HashSet<String>();var outcomes=new ArrayList<StudioConversationEvents.Outcome>();
        for(var frozen:targets){
            String type=json.text(frozen.get("type")),id=json.text(frozen.get("id"));long version=json.number(frozen.get("version"));
            Original current;
            try{current=source(owner,Ref.parse(type,id),version);}catch(StudioException denied){
                if(denied.status().value()==401||denied.status().value()==403||denied.status().value()==404||"SOURCE_VERSION_CONFLICT".equals(denied.code()))return List.of();throw denied;}
            if(!Objects.equals(frozen.get("digest"),current.fact().digest())||!json.text(frozen.get("receipt")).matches("[a-f0-9]{64}"))return List.of();
            expected.add(type+":"+id);
            outcomes.add(new StudioConversationEvents.Outcome(type,id,version,"SUCCEEDED",status(current.fact()),
                new StudioConversationEvents.BusinessRef(SIGNING.equals(type)?"SIGNING_STATUS_READ":"TRANSFER_STATUS_READ",json.text(frozen.get("receipt")),version)));
        }
        String goal=json.text(stored.get("goal"));
        String summary=outcomes.size()==1?outcomes.get(0).summary():"已从原交易当前入口核实 "+outcomes.size()+" 份所选单据；仅核对状态，未办理任何签约或过户操作。";
        return List.of(new StudioConversationEvents.Goal(SIGNING_GOAL.equals(goal)?"trade.signing.current.read":TRANSFER_GOAL.equals(goal)?"trade.transfer.current.read":"trade.current.batch.read",1,
            Set.copyOf(expected),List.copyOf(outcomes),summary));
    }
    private static String status(Fact f){
        return SIGNING.equals(f.ref().type())?switch(f.status()){
            case "PENDING_REVIEW"->"原签约登记待审核。";case "CORRECTION_REQUIRED"->"原签约登记待补正。";
            case "APPROVED"->"原签约登记已通过，不代表过户完成。";case "CANCELLED"->"原签约登记已取消。";default->throw unavailable();
        }:switch(f.status()){
            case "NOT_SUBMITTED"->"原过户材料尚未提交。";case "SUBMITTED"->"原过户材料已提交，待原审核，不代表过户完成。";
            case "RETURNED"->"原过户材料已退回，等待本人补正。";case "CONFIRMED"->"原过户当前态已确认。";default->throw unavailable();
        };
    }
    private static StudioException map(AuthzException e){return switch(e.code()){
        case PERMISSION_DENIED->denied();case CONTEXT_CONFLICT->changed();case EXPIRED,AUTHENTICATION_REQUIRED,AUTHENTICATION_FAILED->expired();default->unavailable();};}
    private static StudioException denied(){return new StudioException(HttpStatus.NOT_FOUND,"SOURCE_NOT_ACCESSIBLE","原签约或过户单据不存在或当前账号无权读取");}
    private static StudioException changed(){return StudioException.conflict("SOURCE_VERSION_CONFLICT","原签约/过户当前态已有变化或不再可核实，请在原工作台重新选择");}
    private static StudioException expired(){return new StudioException(HttpStatus.UNAUTHORIZED,"AUTHORIZATION_EXPIRED","当前交易授权已失效");}
    private static StudioException unavailable(){return StudioException.unavailable("原交易当前态暂不能核实，未办理或推断任何结果");}
}
