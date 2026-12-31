package com.bkanent.agent.studio;
import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.agent.config.AgentAuthorizationProperties;
import com.bkanent.common.authz.*;
import com.bkanent.common.authz.StudioScopedAction.Action;
import com.bkanent.common.authz.StudioScopedAction.Command;
import com.bkanent.common.authz.StudioScopedAction.Delegation;
import com.bkanent.common.interview.StudioInterview;
import com.bkanent.common.interview.StudioOwnerTrade;
import com.bkanent.common.interview.StudioOwnerTrade.*;
import com.bkanent.common.rpc.StudioOwnerTradeRpcService;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.time.Instant;
import java.security.PublicKey;
import java.util.*;
import java.util.function.Supplier;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Component;
import static com.bkanent.common.interview.StudioInterview.*;
@Component
@ConditionalOnExpression("${agent.studio.v3.enabled:false} and ${agent.studio.v3.interview-enabled:false}")
public final class StudioOwnerTradeAdapter implements StudioScopedActionAdapter,StudioConversationIngress.RefAdapter{
    private final AgentAuthorizationProperties agent;private final Map<String,PublicKey> peers;private final ObjectProvider<StudioOwnerTradeRpcService> rpc;
    public StudioOwnerTradeAdapter(AgentAuthorizationProperties agent,@Qualifier("studioOwnerTradeBridge") ObjectProvider<StudioOwnerTradeRpcService> rpc,
        @Value("${agent.studio.v3.interview-provider-key-id:interview-service-current}") String kid,
        @Value("${agent.studio.v3.interview-provider-public-key:}") String pub){
        this.agent=agent;this.rpc=rpc;this.peers=pub==null||pub.isBlank()?Map.of():Map.of(kid,ServiceIdentityCrypto.decodePublicKey(pub));
    }
    public boolean accepts(String type){return StudioOwnerTrade.TYPE.equals(type);}
    public boolean acceptsGoal(String goal){return Action.SELLER_INTERVIEW_ELIGIBILITY.name().equals(goal)||Action.SELLER_INTERVIEW_START.name().equals(goal);}
    public Map<String,Object> resolve(String owner,String type,String id,Long version){
        if(!accepts(type)||version==null)throw invalid();var t=parse(id,version);inspect(owner,t,null,null);
        return Map.of("type","ownerTradeSource","id",id,"sourceSystem","owner-trade-interview","sourceRevision",t.sourceRef(),"label","已核实的原成交");
    }
    public Prepared prepare(String owner,String goal,String instruction,List<Map<String,Object>> explicit,List<Map<String,Object>> resolved){
        if(!acceptsGoal(goal)||explicit==null||explicit.size()!=1||instruction==null)return null;var e=explicit.get(0);
        if(!accepts(String.valueOf(e.get("type")))||!(e.get("id") instanceof String id)||!(e.get("version") instanceof Number n))return null;
        var a=Action.valueOf(goal);var phrase=a==Action.SELLER_INTERVIEW_START?"发起所选已成交卖方访谈":"(?:核验|核实|核对)所选已成交卖方访谈资格";
        if(!instruction.strip().matches("(?:请(?:帮我)?)?"+phrase+"[。！!]?"))return null;
        var t=parse(id,n.longValue());inspect(owner,t,null,null);return new Prepared(a,StudioOwnerTrade.TYPE,t.id(),t.version(),Map.of("sourceRef",t.sourceRef()),t.hash());
    }
    public StudioConversationEvents.Outcome invoke(Anchor a,Command cmd,Delegation d){
        authorize(a.owner());var t=parse(a.prepared().targetId(),a.prepared().version());var access=new Access(t,cmd,d);var auth=d.bound();
        var proof=proof("seller-apply",cmd.digest(),auth,d.deadline());
        var result=verified(proof,checked(()->rpc().apply(access,auth,proof)),t);
        if((result.sessionId()==null)!=(a.prepared().action()==Action.SELLER_INTERVIEW_ELIGIBILITY))throw unavailable();authorize(a.owner());return outcome(result);
    }
    public StudioConversationEvents.Outcome read(Anchor a,StudioConversationEvents.Outcome saved){
        var t=parse(a.prepared().targetId(),a.prepared().version());
        if(saved==null||saved.receiptRef()==null||!StudioOwnerTrade.TYPE.equals(saved.type())||!t.id().equals(saved.id())||!Long.valueOf(t.version()).equals(saved.version()))return null;
        var r=saved.receiptRef();if(a.prepared().action()==Action.SELLER_INTERVIEW_ELIGIBILITY){
            if(!StudioOwnerTrade.ELIGIBLE.equals(r.type())||!t.id().equals(r.id())||!Long.valueOf(t.version()).equals(r.version()))return null;
            return outcome(inspect(a.owner(),t,null,null));
        }
        if(!StudioOwnerTrade.SESSION.equals(r.type())||!Long.valueOf(0).equals(r.version())||!r.id().matches("[1-9][0-9]{0,18}"))return null;
        return outcome(inspect(a.owner(),t,Long.parseLong(r.id()),t.businessKey(a.work(),a.run(),a.key(),a.prepared().action().name())));
    }
    private Result inspect(String owner,Target t,Long sid,String key){
        var e=authorize(owner);if(sid!=null)e.session().requirePermission(READ);var auth=e.response();
        var p=proof("seller-inspect",StudioOwnerTrade.inspectHash(t,sid,key),auth,Long.MAX_VALUE);
        var r=verified(p,checked(()->rpc().inspect(t,sid,key,auth,p)),t);if(!Objects.equals(r.sessionId(),sid))throw unavailable();authorize(owner);return r;
    }
    private Proof proof(String p,String hash,AuthzResponse auth,long limit){
        long now=Instant.now().getEpochSecond(),until=Math.min(limit,Math.min(now+AuthzDeadlines.FRESHNESS_SECONDS,AuthzDeadlines.effectiveDeadline(auth.context(),auth.snapshot(),auth.freshness())));
        if(peers.isEmpty()||now>=until)throw unavailable();return sign(AGENT,INTERVIEW,p,UUID.randomUUID().toString(),auth.context().actorId(),requestHash(p,hash,auth),now,until,agent.getKeyId(),agent.signingKey());
    }
    private Result verified(Proof p,Reply r,Target t){
        if(r==null||r.proof()==null||r.result()==null||!t.equals(r.result().target())||r.proof().expires()>p.expires()||r.proof().issued()<p.issued())throw unavailable();
        StudioInterview.verify(r.proof(),INTERVIEW,AGENT,p.purpose()+"-reply",p.id(),p.actor(),replyHash(p,r.result().hash()),peers,Instant.now());return r.result();
    }
    private AgentAuthorizationScope.Entry authorize(String owner){var e=AgentAuthorizationScope.current();if(e==null)throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        e.requireActor(owner);Action.SELLER_INTERVIEW_ELIGIBILITY.permissions().forEach(e.session()::requirePermission);return e;}
    private static Reply checked(Supplier<Reply> op){try{return op.get();}catch(AuthzException e){
        if(e.code()==AuthzErrorCode.CONTEXT_CONFLICT)throw StudioException.conflict("SOURCE_VERSION_CONFLICT","原成交或业主资格已变化");throw e;}}
    private StudioConversationEvents.Outcome outcome(Result r){var t=r.target();boolean opened=r.sessionId()!=null;
        var ref=new StudioConversationEvents.BusinessRef(opened?StudioOwnerTrade.SESSION:StudioOwnerTrade.ELIGIBLE,opened?Long.toString(r.sessionId()):t.id(),opened?0L:t.version());
        return new StudioConversationEvents.Outcome(StudioOwnerTrade.TYPE,t.id(),t.version(),"SUCCEEDED",opened?"正式卖方原场次已开立，未发出凭证或代替作答。":"原成交与正式卖方访谈资格已核实，尚未开立场次。",ref);}
    private static Target parse(String id,long v){try{return Target.parse(id,v);}catch(IllegalArgumentException e){throw invalid();}}
    private static StudioException invalid(){return StudioException.invalid("请选择明确的已成交卖方来源与版本");}
    private static StudioException unavailable(){return StudioException.unavailable("正式卖方原成交结果无法核实");}
    private StudioOwnerTradeRpcService rpc(){var s=rpc.getIfAvailable();if(s==null)throw unavailable();return s;}
}
