package com.bkanent.agent.studio;

import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.agent.config.AgentAuthorizationProperties;
import com.bkanent.agent.orchestration.OrchestrationStore;
import com.bkanent.common.authz.*;
import static com.bkanent.common.authz.StudioScopedAction.*;
import java.time.Instant;
import java.security.SecureRandom;
import java.util.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** 仅原真实已受理工作/运行可派生一份受限证明；不传令牌或模型权限字段。 */
@Component
@ConditionalOnProperty(name="agent.studio.v3.enabled",havingValue="true")
public class StudioScopedActionTransport {
    private final OrchestrationStore store;private final AgentAuthorizationProperties keys;
    private final ObjectProvider<AuthAuthorizationRpcService> auth;private final SecureRandom random=new SecureRandom();
    public StudioScopedActionTransport(OrchestrationStore store,AgentAuthorizationProperties keys,@Qualifier("agentExecutionAuthorizationRpc") ObjectProvider<AuthAuthorizationRpcService> auth){
        this.store=store;this.keys=keys;this.auth=auth;}
    record Ticket(Command command,Delegation delegation){}
    void requirePermission(String owner,Action action){
        var e=AgentAuthorizationScope.current();if(e==null)throw denied();e.requireActor(owner);
        var s=e.session();for(var op:action.permissions())s.requirePermission(op);
        if(s.context().companyId()==null||s.context().companyId()<=0)throw denied();
        if(action.requiresBroker()&&(s.context().orgStoreId()==null||s.context().businessIdentities().getOrDefault("BROKER",0L)<=0))throw denied();
    }
    Ticket issue(StudioScopedActionAdapter.Anchor a,ApprovalAnchor approved){
        return bind(a,null,approved);
    }
    void admitApproval(StudioScopedActionAdapter.Anchor a,ApprovalAnchor approval){
        bind(a,Objects.requireNonNull(approval),null);
    }
    private Ticket bind(StudioScopedActionAdapter.Anchor a,ApprovalAnchor admitted,ApprovalAnchor approved){
        var p=a.prepared();requirePermission(a.owner(),p.action());var e=AgentAuthorizationScope.current();e.requireRunAssociation();var s=e.session();
        String target=approved==null?"/agent/studio/v3/conversations/"+a.conversation()+"/messages":"/agent/supervisor/approvals/callback";
        var resume=approved==null?null:e.scopedApproval();
        if(approved!=null&&(resume==null||!approved.equals(resume.original())))throw denied();
        if(!a.run().equals(s.context().runId())||!a.session().equals(s.context().sessionId())||e.executionBinding()==null||e.initialBoundResponse()==null||e.binding()==null||!"POST".equals(e.binding().method())||!target.equals(e.binding().targetPath()))throw denied();
        store.assertOwner(a.run(),a.owner());var original=store.originalRequest(a.run());
        if(original==null||!a.owner().equals(original.userId())||!a.session().equals(original.sessionId())||original.context()==null||!a.work().equals(original.context().get("workId"))||!(resume==null?store.executionHash(original):resume.approvalExecutionHash()).equals(e.executionBinding().executionHash()))throw denied();
        var parent=new Delegation(e.response(),e.executionBinding(),e.initialBoundResponse());
        var c=new Command(a.key(),a.work(),a.run(),a.session(),p.action(),p.targetId(),p.version(),p.payloadHash(),AuthzCanonicalHash.signedResponseHash(e.response()));
        long now=Instant.now().getEpochSecond(),until=Math.min(parent.deadline(),Math.min(now+AuthzDeadlines.REQUEST_SECONDS,AuthzDeadlines.effectiveDeadline(s.context(),s.snapshot(),s.freshness())));
        if(until<=now||s.context().permissionRevision()!=parent.bound().context().permissionRevision()||s.context().credentialEpoch()!=parent.bound().context().credentialEpoch())throw denied();
        var nonce=new byte[32];random.nextBytes(nonce);var child=new ExecutionBinding(AGENT,a.owner(),a.run(),a.session(),p.action().permissions(),
            e.response().context().requestHash(),c.digest(),e.response().context().policyDigest(),UUID.randomUUID().toString(),
            Base64.getUrlEncoder().withoutPadding().encodeToString(nonce),now,until,AuthzContract.ALGORITHM);
        String credentialDigest=e.requireVerifiedCredentialDigest();
        var rpc=admitted!=null?ADMIT_RPC:resume!=null?RESUME_RPC:BIND_RPC;
        String hash=admitted==null&&resume==null?bindingHash(c,parent,child,e.binding(),credentialDigest):approvalBindingHash(c,parent,child,e.binding(),credentialDigest,admitted,resume);
        var proof=AuthzSignature.sign(new CallerProof(AGENT,"auth-service",rpc,child.requestId(),hash,child.nonce(),now,until,AuthzContract.ALGORITHM,keys.getKeyId(),null),keys.signingKey());
        var issuer=auth.getIfAvailable();if(issuer==null)throw StudioException.unavailable("本次受限授权未就绪");
        if(admitted!=null){
            if(!issuer.admitStudioScopedApproval(c,parent,child,e.binding(),credentialDigest,admitted,proof))throw denied();
            return null; // 原待办已冻结，未签发可办理凭证。
        }
        var grant=resume==null?issuer.bindStudioScopedAction(c,parent,child,e.binding(),credentialDigest,proof):
            issuer.bindStudioScopedApprovedAction(c,parent,child,e.binding(),credentialDigest,resume,proof);if(grant==null)throw StudioException.unavailable("本次受限授权未核实");
        var delegated=new Delegation(e.response(),child,grant.bound(),grant.issuerProof());delegated.verify(c,keys.authorityKeys(),Instant.now());
        e.requireActor(a.owner());return new Ticket(c,delegated);
    }
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
}
