package com.bkanent.agent.studio;

import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.agent.config.AgentAuthorizationProperties;
import com.bkanent.agent.orchestration.OrchestrationStore;
import com.bkanent.common.authz.*;
import com.bkanent.common.interview.StudioInterview;
import com.bkanent.common.rpc.StudioInterviewRpcService;
import com.bkanent.common.security.ServiceIdentityCrypto;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import java.security.PublicKey;
import java.time.Instant;
import java.util.*;
import static com.bkanent.common.interview.StudioInterview.*;

/** 经当前签名身份调用普通访谈原工具/回执；实际业务目标必须来自原 V3 已受理运行。 */
@Component
@ConditionalOnExpression("${agent.studio.v3.enabled:false} and ${agent.studio.v3.interview-enabled:false}")
public class StudioInterviewTransport implements StudioConversationIngress.RefAdapter {
    private final AgentAuthorizationProperties authority;
    private final ObjectProvider<StudioInterviewRpcService> provider;
    private final OrchestrationStore runs;
    private final StudioJson json;
    private final Map<String,PublicKey> sourceKeys;
    public StudioInterviewTransport(AgentAuthorizationProperties authority,
           @Qualifier("studioInterviewRpcBridge") ObjectProvider<StudioInterviewRpcService> provider,OrchestrationStore runs,StudioJson json,
           @Value("${agent.studio.v3.interview-provider-key-id:interview-service-current}") String keyId,
           @Value("${agent.studio.v3.interview-provider-public-key:}") String publicKey){
        this.authority=authority;this.provider=provider;this.runs=runs;this.json=json;
        sourceKeys=publicKey.isBlank()?Map.of():Map.of(keyId,ServiceIdentityCrypto.decodePublicKey(publicKey));
    }
    public boolean accepts(String type){return "INTERVIEW_SESSION".equals(type);}
    public Map<String,Object> resolve(String owner,String type,String id,Long version){
        if(!accepts(type)||id==null||!id.matches("[1-9][0-9]{0,18}"))throw StudioException.invalid("请选择有效普通访谈场次");
        long sid;
        try{sid=Long.parseLong(id);}catch(NumberFormatException bad){throw StudioException.invalid("访谈编号无效");}
        try{
            var entry=entry(owner);var auth=auth(entry);var req=new Selection(sid,version);
            entry.session().requirePermission(readOperation(auth));
            var proof=proof("resolve",req.digest(),auth);
            var reply=rpc().resolve(req,auth,proof);
            if(reply==null||reply.session()==null||reply.session().sessionId()!=sid
                    ||version!=null&&reply.session().version()!=version)throw unavailable();
            verify(proof,reply.proof(),reply.session().digest());entry.requireActor(owner);
            return Map.of("type","interviewSession","id",id,"label","普通访谈场次 "+id,"sourceSystem","interview-governance",
                          "sourceRevision","row:"+reply.session().version(),"interviewStatus",reply.session().status());
        }catch(AuthzException failure){throw map(failure);}
        catch(StudioException failure){throw failure;}
        catch(RuntimeException failure){throw unavailable();}
    }
    public void requireAllowed(String owner){
        try{var e=entry(owner);var auth=auth(e);e.session().requirePermission(INITIATE);e.session().requirePermission(readOperation(auth));}
        catch(AuthzException failure){throw map(failure);}
    }
    public Fact apply(StudioInterviewExecution.Anchor anchor,Command command){
        try{
            requireAllowed(anchor.owner());var e=entry(anchor.owner());e.requireRunAssociation();var auth=auth(e);
            if(!anchor.run().equals(auth.context().runId())||!anchor.session().equals(auth.context().sessionId())
                    ||!anchor.run().equals(command.run())||!anchor.work().equals(command.work())||!anchor.key().equals(command.key())
                    ||e.executionBinding()==null||e.binding()==null)throw deny();
            // 仅原 V3 消息办理路径；原独立工作、运行、原指令哈希均与当前真签执行绑定关联。
            if(!"POST".equals(e.binding().method())||!("/agent/studio/v3/conversations/"+anchor.conversation()+"/messages").equals(e.binding().targetPath()))throw deny();
            runs.assertOwner(anchor.run(),anchor.owner());
            var original=runs.originalRequest(anchor.run());
            if(original==null||!anchor.owner().equals(original.userId())||!anchor.session().equals(original.sessionId())
                    ||original.context()==null||!anchor.work().equals(original.context().get("workId"))
                    ||!runs.executionHash(original).equals(e.executionBinding().executionHash()))throw deny();
            if(command.action().opens()){
                var parsed=StudioInterviewExecution.preparations(original.userMessage());
                if(command.action()==Action.PREPARE_START!=StudioInterviewExecution.initiateInstruction(original.userMessage()))throw deny();
                if(anchor.ordinal()>=parsed.size()||!command.spec().equals(parsed.get(anchor.ordinal())))throw deny();
            }else{
                if(!StudioInterviewExecution.startInstruction(original.userMessage()))throw deny();
                var refList=json.objects(json.object(original.context().get("workContext")).get("refs"));
                if(refList.stream().noneMatch(ref->"interviewSession".equals(ref.get("type"))&&"interview-governance".equals(ref.get("sourceSystem"))
                    &&Long.toString(command.target()).equals(ref.get("id"))&&("row:"+command.expectedVersion()).equals(ref.get("sourceRevision"))))throw deny();
            }
            var proof=proof("apply",command.digest(),auth);var reply=rpc().apply(command,auth,proof);
            return check(e,anchor,proof,reply,false);
        }catch(AuthzException failure){throw map(failure);}
        catch(StudioException failure){throw failure;}
        catch(RuntimeException failure){throw unavailable();}
    }
    public Fact read(StudioInterviewExecution.Anchor a){
        if(a.commandHash()==null)return null;
        try{
            var e=entry(a.owner());var auth=auth(e);e.session().requirePermission(readOperation(auth));
            var req=new Lookup(a.key(),a.work(),a.run(),a.session(),a.commandHash());
            var proof=proof("receipt",req.digest(),auth);
            return check(e,a,proof,rpc().receipt(req,auth,proof),true);
        }catch(AuthzException failure){throw map(failure);}
        catch(StudioException failure){throw failure;}
        catch(RuntimeException failure){throw unavailable();}
    }
    private Fact check(AgentAuthorizationScope.Entry e,StudioInterviewExecution.Anchor a,Proof proof,FactReply reply,boolean absentAllowed){
        if(reply==null)throw unavailable();
        var fact=reply.fact();
        verify(proof,reply.proof(),fact==null?"absent":fact.digest());e.requireActor(a.owner());
        if(fact==null){if(absentAllowed)return null;throw unavailable();}
        if(a.action()==Action.PREPARE&&fact.phase()!=Phase.PREPARED
                ||a.action()!=Action.PREPARE&&fact.phase()==Phase.PREPARED
                ||a.action()==Action.START&&!Objects.equals(a.target(),fact.sessionId()))throw unavailable();
        return fact;
    }
    private void verify(Proof request,Proof reply,String digest){
        if(reply==null||reply.expires()>request.expires())throw unavailable();
        StudioInterview.verify(reply,INTERVIEW,AGENT,request.purpose()+"-reply",request.id(),request.actor(),
                replyHash(request,digest),sourceKeys,Instant.now());
    }
    private Proof proof(String purpose,String digest,AuthzResponse auth){
        if(sourceKeys.isEmpty())throw unavailable();long now=Instant.now().getEpochSecond();
        long until=AuthzDeadlines.effectiveDeadline(auth.context(),auth.snapshot(),auth.freshness());
        if(now>=until)throw new AuthzException(AuthzErrorCode.EXPIRED);
        return sign(AGENT,INTERVIEW,purpose,UUID.randomUUID().toString(),auth.context().actorId(),
                requestHash(purpose,digest,auth),now,Math.min(now+AuthzDeadlines.FRESHNESS_SECONDS,until),authority.getKeyId(),authority.signingKey());
    }
    private StudioInterviewRpcService rpc(){var p=provider.getIfAvailable();if(p==null)throw unavailable();return p;}
    private AgentAuthorizationScope.Entry entry(String owner){
        var e=AgentAuthorizationScope.current();if(e==null)throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);e.requireActor(owner);return e;
    }
    private AuthzResponse auth(AgentAuthorizationScope.Entry e){var s=e.session();return new AuthzResponse(s.snapshot(),s.context(),s.freshness());}
    private static AuthzException deny(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    private static StudioException map(AuthzException e){return switch(e.code()){
        case PERMISSION_DENIED -> new StudioException(HttpStatus.FORBIDDEN,"ACTION_NOT_ALLOWED","当前人或原场次没有普通访谈有效授权");
        case AUTHENTICATION_REQUIRED,AUTHENTICATION_FAILED,EXPIRED -> new StudioException(HttpStatus.UNAUTHORIZED,"AUTHORIZATION_EXPIRED","当前访谈授权已失效");
        case CONTEXT_CONFLICT,REPLAY_DETECTED -> StudioException.conflict("SOURCE_VERSION_CONFLICT","原访谈场次或请求已变化，请核实");
        case INVALID_ARGUMENT -> StudioException.invalid("原普通访谈办理条件尚未满足");
        default -> unavailable();
    };}
    private static StudioException unavailable(){return StudioException.unavailable("暂不能核实普通访谈原事实，未宣告成功");}
}
