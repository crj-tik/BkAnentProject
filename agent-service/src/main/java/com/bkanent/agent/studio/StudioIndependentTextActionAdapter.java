package com.bkanent.agent.studio;
import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.common.authz.*;
import com.bkanent.common.authz.StudioScopedAction.*;
import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.StudioIndependentTextRpcService;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Component;
import static com.bkanent.common.rpc.StudioIndependentTextRpcService.*;
@Component
@ConditionalOnExpression("${agent.studio.v3.enabled:false} and ${agent.studio.v3.independent-text-enabled:false}")
public final class StudioIndependentTextActionAdapter implements StudioScopedActionAdapter{
    private final ObjectProvider<StudioIndependentTextRpcService> rpc;private final String kid;private final byte[] secret;
    public StudioIndependentTextActionAdapter(@Qualifier("studioIndependentTextRpcBridge") ObjectProvider<StudioIndependentTextRpcService> rpc,
         @Value("${agent.studio.v3.independent-text-key-id:}") String kid,@Value("${agent.studio.v3.independent-text-secret:}") String secret){
        this.rpc=rpc;this.kid=kid;this.secret=secret.getBytes(StandardCharsets.UTF_8);
        if(kid.isBlank()||this.secret.length<32)throw new IllegalStateException("原文委托未配置可信服务身份");
    }
    public boolean acceptsGoal(String goal){return Action.MARKETING_INDEPENDENT_TEXT_SUBMIT.name().equals(goal)||Action.MARKETING_DEPARTMENT_APPLICATION.name().equals(goal);}
    public Prepared prepare(String owner,String goal,String instruction,List<Map<String,Object>> explicit,List<Map<String,Object>> resolved){
        if(!acceptsGoal(goal)||instruction==null||explicit==null||explicit.size()!=1)return null;
        var a=Action.valueOf(goal);String words=a==Action.MARKETING_INDEPENDENT_TEXT_SUBMIT?"(?:将|把)?(?:这份|所选的?|该)独立原文(?:提交审核|送审)":"(?:为|给)?(?:这份|所选的?|该)已审核原文申请部门发布";
        if(!instruction.strip().matches("(?:请(?:你)?(?:帮我)?|帮我)?"+words+"[。！!]?"))return null;
        var ref=explicit.get(0);
        if(!TYPE.equals(ref.get("type"))||!(ref.get("id") instanceof String id)||!(ref.get("version") instanceof Number n)||!"1".equals(n.toString()))return null;
        try{original(id,1);}catch(AuthzException e){throw StudioException.invalid("请选择原独立文案及其准确版本");}
        auth(owner,a);return new Prepared(a,TYPE,id,1,Map.of(),EMPTY);
    }
    public StudioConversationEvents.Outcome invoke(Anchor anchor,Command c,Delegation d){
        var p=anchor.prepared();
        if(!anchor.work().equals(c.workId())||!anchor.run().equals(c.runId())||!anchor.session().equals(c.sessionId())
            ||!anchor.owner().equals(d.bound().context().actorId())||p.action()!=c.action()||!TYPE.equals(p.targetType())||p.version()!=c.version()
            ||!p.targetId().equals(c.targetId())||!EMPTY.equals(c.payloadHash())||!p.payload().isEmpty())throw StudioException.invalid("原文与当前工作不一致");
        auth(anchor.owner(),p.action());var e=sign(kid,secret,DOMAIN,AGENT,RagOperation.SUBMIT,c.requestId(),anchor.owner(),c.digest(),d.deadline());
        var out=outcome(anchor,source().execute(c,d,e),e,c.digest());auth(anchor.owner(),p.action());return out;
    }
    public StudioConversationEvents.Outcome read(Anchor a,StudioConversationEvents.Outcome o){
        var p=a.prepared();var s=auth(a.owner(),p.action()).session();
        if(o==null||o.receiptRef()==null||!TYPE.equals(o.type())||!p.targetId().equals(o.id())||!Objects.equals(p.version(),o.version())
            ||!receiptType(p.action()).equals(o.receiptRef().type())||!Objects.equals(p.version(),o.receiptRef().version()))throw StudioException.missing();
        var current=new AuthzResponse(s.snapshot(),s.context(),s.freshness());
        var r=new Read(UUID.randomUUID().toString(),a.owner(),a.work(),a.run(),a.session(),p.action(),p.targetId(),p.version(),
            o.receiptRef().id(),AuthzCanonicalHash.signedResponseHash(current));
        var e=sign(kid,secret,DOMAIN,AGENT,RagOperation.READ,r.requestId(),a.owner(),r.digest(),AuthzDeadlines.effectiveDeadline(s.context(),s.snapshot(),s.freshness()));
        var got=outcome(a,source().read(r,current,e),e,r.digest());if(!got.receiptRef().equals(o.receiptRef()))throw StudioException.missing();auth(a.owner(),p.action());return got;
    }
    private StudioConversationEvents.Outcome outcome(Anchor a,Reply reply,RagAuthEnvelope e,String digest){
        if(reply==null||reply.fact()==null)throw StudioException.unavailable("未取得原单回执");
        var f=reply.fact();var p=a.prepared();
        if(p.action()!=f.action()||!p.targetId().equals(f.target())||p.version()!=f.version())throw StudioException.unavailable("回执与所选原文不符");
        verify(reply.proof(),kid,secret,AGENT,DOMAIN,e.operation(),e.requestId(),a.owner(),f.digest(digest),e.expiresAtEpochSecond());
        return new StudioConversationEvents.Outcome(TYPE,f.target(),f.version(),"SUCCEEDED",
            f.action()==Action.MARKETING_INDEPENDENT_TEXT_SUBMIT?"原文已提交原审核，尚不代表审核通过。":"原部门站内申请已受理，不代表已入队或发布。",
            new StudioConversationEvents.BusinessRef(receiptType(f.action()),f.receiptId(),f.version()));
    }
    private String receiptType(Action a){return a==Action.MARKETING_INDEPENDENT_TEXT_SUBMIT?"MARKETING_INDEPENDENT_REVIEW":"MARKETING_DEPARTMENT_APPLICATION";}
    private StudioIndependentTextRpcService source(){var s=rpc.getIfAvailable();if(s==null)throw StudioException.unavailable("原营销服务未连通");return s;}
    private AgentAuthorizationScope.Entry auth(String owner,Action a){
        var s=AgentAuthorizationScope.current();if(s==null)throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        s.requireActor(owner);s.session().requirePermission(permission(a));return s;
    }
}
