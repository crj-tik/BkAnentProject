package com.bkanent.interview.service;
import com.bkanent.common.authz.*;
import com.bkanent.common.interview.*;
import com.bkanent.common.interview.StudioOwnerTrade.*;
import com.bkanent.common.rpc.StudioOwnerTradeRpcService;
import com.bkanent.interview.security.InterviewAuthorizationScope;
import java.time.Instant;
import java.security.*;
import java.util.*;
import static com.bkanent.common.interview.StudioInterview.*;
/** V3 只能核实指定原成交或准备访谈，不拥有参与者凭证或答题能力。 */
public final class StudioOwnerTradeProvider implements StudioOwnerTradeRpcService{
    private final OwnerTradeInterviewService original;private final InterviewOwnerTradeSourceClient sources;
    private final OwnerTradeInterviewBindingStore bindings;private final InterviewAuthorizationService permissions;
    private final Map<String,PublicKey> authKeys,agents;private final String kid;private final PrivateKey key;
    public StudioOwnerTradeProvider(OwnerTradeInterviewService original,InterviewOwnerTradeSourceClient source,OwnerTradeInterviewBindingStore bindings,
            InterviewAuthorizationService perms,Map<String,PublicKey> authKeys,Map<String,PublicKey> agents,String kid,PrivateKey key){
        this.original=original;this.sources=source;this.bindings=bindings;this.permissions=perms;this.authKeys=Map.copyOf(authKeys);
        this.agents=Map.copyOf(agents);this.kid=kid;this.key=key;
        if(!perms.isEnabled()||authKeys.isEmpty()||agents.isEmpty()||agents.values().stream().anyMatch(authKeys::containsValue))throw denied();
    }
    public Reply apply(Access access,AuthzResponse auth,Proof proof){
        if(access==null||!access.write()||proof==null)throw denied();
        var cmd=access.command();var t=access.target();var call=check("seller-apply",access,auth,proof,cmd.digest());
        try(var scoped=InterviewAuthorizationScope.open(auth)){
            permissions.requireOperation(INITIATE);
            if(cmd.action()==StudioScopedAction.Action.SELLER_INTERVIEW_ELIGIBILITY){
                qualify(call);return complete(call,proof,new Result(t,null,"ELIGIBLE"));
            }
            if(cmd.action()!=StudioScopedAction.Action.SELLER_INTERVIEW_START)throw denied();
            var input=new OwnerTradeInterviewService.OpenInput(t.businessKey(cmd),t.listingId(),t.signingId(),t.completionId(),t.sourceRef(),null,null);
            var body=original.open(input,call);long sid=((Number)body.get("sessionId")).longValue();
            owned(t,sid,input.requestId(),auth);return complete(call,proof,new Result(t,sid,"OPENED"));
        }
    }
    public Reply inspect(Target t,Long sid,String expectedKey,AuthzResponse auth,Proof proof){
        if(t==null||proof==null)throw denied();
        var call=check("seller-inspect",new Access(t,null,null),auth,proof,StudioOwnerTrade.inspectHash(t,sid,expectedKey));
        try(var scoped=InterviewAuthorizationScope.open(auth)){
            permissions.requireOperation(INITIATE);qualify(call);
            if(sid!=null){permissions.requireOperation(READ);permissions.requireRead(sid);owned(t,sid,expectedKey,auth);}
            return complete(call,proof,new Result(t,sid,sid==null?"ELIGIBLE":"OPENED"));
        }
    }
    private void owned(Target t,long sid,String expectedKey,AuthzResponse auth){
        var c=auth.context();var b=bindings.get(sid);
        if(b==null||!permissions.isOwnerTrade(sid)||b.actor()!=Long.parseLong(c.actorId())||b.broker()!=c.businessIdentities().getOrDefault("BROKER",0L)
            ||b.facts().companyId()!=c.companyId()||!b.requestId().equals(expectedKey)||!b.requestHash().equals(OwnerTradeInterviewService.scopedOpenHash(t,expectedKey)))throw denied();
        t.check(b.facts());
    }
    private void qualify(InterviewOwnerTradeSourceClient.StudioCall call){
        var t=call.access().target();t.check(sources.qualify(t.listingId(),t.signingId(),t.completionId(),OwnerTradeInterview.Purpose.OPEN,call));
    }
    private InterviewOwnerTradeSourceClient.StudioCall check(String purpose,Access a,AuthzResponse auth,Proof p,String hash){
        var call=new InterviewOwnerTradeSourceClient.StudioCall(a,auth,authKeys);call.current();var c=auth.context();
        StudioInterview.verify(p,AGENT,INTERVIEW,purpose,p.id(),c.actorId(),requestHash(purpose,hash,auth),agents,Instant.now());
        if(p.issued()<c.issuedAtEpochSecond()||p.expires()>AuthzDeadlines.effectiveDeadline(c,auth.snapshot(),auth.freshness())
            ||a.write()&&p.expires()>a.delegation().deadline())throw denied();
        return call;
    }
    private Reply complete(InterviewOwnerTradeSourceClient.StudioCall call,Proof p,Result r){
        call.current();long now=Instant.now().getEpochSecond();if(now>=p.expires())throw new AuthzException(AuthzErrorCode.EXPIRED);
        return new Reply(r,sign(INTERVIEW,AGENT,p.purpose()+"-reply",p.id(),p.actor(),replyHash(p,r.hash()),now,p.expires(),kid,key));
    }
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
}
