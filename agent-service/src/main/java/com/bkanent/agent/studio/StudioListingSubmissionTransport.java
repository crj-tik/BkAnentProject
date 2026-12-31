package com.bkanent.agent.studio;

import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.agent.orchestration.OrchestrationStore;
import com.bkanent.agent.config.AgentAuthorizationProperties;
import com.bkanent.agent.config.AgentRagConsumerProperties;
import com.bkanent.common.authz.*;
import com.bkanent.common.listing.StudioListingApplication;
import com.bkanent.common.listing.StudioListingApplicationReceipt;
import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.ListingBusinessSourceRpcService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.*;
import static com.bkanent.common.listing.StudioListingApplication.*;

/** 真实运行已绑定一次；通过 Auth 专用派生证明仅授此 Work 的已选房源一次提审，普通域票不能代替。 */
@Component
@ConditionalOnExpression("${agent.studio.v3.enabled:false} and ${agent.studio.v3.listing-application-enabled:false}")
public class StudioListingSubmissionTransport {
    private final AgentAuthorizationProperties authority;
    private final AgentRagConsumerProperties transport;
    private final ObjectProvider<AuthAuthorizationRpcService> auth;
    private final ObjectProvider<ListingBusinessSourceRpcService> listing;
    private final OrchestrationStore store;
    private final SecureRandom random=new SecureRandom();
    public StudioListingSubmissionTransport(AgentAuthorizationProperties authority,AgentRagConsumerProperties transport,
          @Qualifier("agentExecutionAuthorizationRpc") ObjectProvider<AuthAuthorizationRpcService> auth,
          @Qualifier("listingBusinessSourceRpcServiceBridge") ObjectProvider<ListingBusinessSourceRpcService> listing,OrchestrationStore store){
        this.store=store;this.authority=authority;this.transport=transport;this.auth=auth;this.listing=listing;
    }
    private AgentAuthorizationScope.Entry scoped(String owner){var e=AgentAuthorizationScope.current();if(e==null)throw denied();e.requireActor(owner);return e;}
    public void requirePermission(String owner){try{
        var e=scoped(owner);var s=e.session();s.requirePermission(OPERATION);
        if(s.context().companyId()==null||s.context().orgStoreId()==null||s.context().businessIdentities().getOrDefault("BROKER",0L)<=0)throw denied();
        s.requirePermission(s.context().allowedOperations().contains("customer.read.all")?"customer.read.all":"customer.read");
        }catch(AuthzException bad){throw map(bad);}
    }
    public Fact send(StudioListingSubmissionExecution.Anchor a){return send(a,null);}
    public Fact send(StudioListingSubmissionExecution.Anchor a,StudioScopedAction.ApprovalAnchor approved){
        try{return sendVerified(a,null,approved);}catch(AuthzException bad){throw map(bad);}
    }
    void admitApproval(StudioListingSubmissionExecution.Anchor a,StudioScopedAction.ApprovalAnchor approval){
        try{sendVerified(a,Objects.requireNonNull(approval),null);}catch(AuthzException bad){throw map(bad);}
    }
    private Fact sendVerified(StudioListingSubmissionExecution.Anchor a,StudioScopedAction.ApprovalAnchor admitted,StudioScopedAction.ApprovalAnchor approved){
        requirePermission(a.owner());var e=scoped(a.owner());e.requireRunAssociation();var s=e.session();
        if(!a.run().equals(s.context().runId())||!a.session().equals(s.context().sessionId())||e.executionBinding()==null||e.initialBoundResponse()==null)throw denied();
        // 仅原消息，或已校验同一原批准批次的真实回调；查询不产生执行授权。
        String path=approved==null?"/agent/studio/v3/conversations/"+a.conversation()+"/messages":"/agent/supervisor/approvals/callback";
        var resume=approved==null?null:e.scopedApproval();if(approved!=null&&(resume==null||!approved.equals(resume.original())))throw denied();
        if(e.binding()==null||!"POST".equals(e.binding().method())||!path.equals(e.binding().targetPath()))throw denied();
        try{
            store.assertOwner(a.run(),a.owner());var original=store.originalRequest(a.run());
            if(original==null||!a.owner().equals(original.userId())||!a.session().equals(original.sessionId())||original.context()==null
                ||!a.work().equals(original.context().get("workId"))||!StudioListingSubmissionExecution.affirmative(original.userMessage())
                ||!(resume==null?store.executionHash(original):resume.approvalExecutionHash()).equals(e.executionBinding().executionHash()))throw denied();
        }catch(StudioException refused){throw refused;}catch(RuntimeException unverified){throw denied();}
        var parent=new Delegation(e.response(),e.executionBinding(),e.initialBoundResponse());
        var c=new Command(a.key(),a.work(),a.run(),a.listing(),a.version(),AuthzCanonicalHash.signedResponseHash(e.response()));
        long now=Instant.now().getEpochSecond(),deadline=Math.min(parent.deadline(),Math.min(now+AuthzDeadlines.REQUEST_SECONDS,
                AuthzDeadlines.effectiveDeadline(s.context(),s.snapshot(),s.freshness())));
        if(deadline<=now||s.context().permissionRevision()!=parent.bound().context().permissionRevision()
                ||s.context().credentialEpoch()!=parent.bound().context().credentialEpoch())throw denied();
        try{
            var nonce=new byte[32];random.nextBytes(nonce);
            var child=new ExecutionBinding(AGENT,a.owner(),a.run(),a.session(),List.of(OPERATION),e.response().context().requestHash(),c.digest(),
                    e.response().context().policyDigest(),UUID.randomUUID().toString(),Base64.getUrlEncoder().withoutPadding().encodeToString(nonce),now,deadline,AuthzContract.ALGORITHM);
            var rpcOperation=admitted!=null?StudioScopedAction.ADMIT_RPC:resume!=null?StudioScopedAction.RESUME_RPC:StudioListingApplication.BIND_RPC;
            String credential=admitted==null&&resume==null?null:e.requireVerifiedCredentialDigest();
            String bindingHash=admitted==null&&resume==null?StudioListingApplication.submissionBindingHash(c,parent,child):
                    StudioListingApplication.approvalBindingHash(c,parent,child,e.binding(),credential,admitted,resume);
            var caller=AuthzSignature.sign(new CallerProof(AGENT,"auth-service",rpcOperation,
                   child.requestId(),bindingHash,child.nonce(),now,deadline,AuthzContract.ALGORITHM,authority.getKeyId(),null),authority.signingKey());
            var issuer=auth.getIfAvailable();if(issuer==null)throw unavailable();
            if(admitted!=null){
                if(!issuer.admitStudioListingApproval(c,parent,child,e.binding(),credential,admitted,caller))throw denied();
                return null; // 仅冻结原安全批次，不发送房源申请。
            }
            var grant=resume==null?issuer.bindStudioListingSubmission(c,parent,child,caller):
                issuer.bindStudioListingApprovedSubmission(c,parent,child,e.binding(),credential,resume,caller);
            if(grant==null)throw unavailable();
            var delegation=new Delegation(e.response(),child,grant.bound(),grant.issuerProof());delegation.verify(c,authority.authorityKeys(),Instant.now());
            long until=Math.min(deadline,delegation.deadline());var proof=envelope(a.owner(),RagOperation.SUBMIT,c.requestId(),c.digest(),until);
            var rpc=listing.getIfAvailable();if(rpc==null)throw unavailable();e.requireActor(a.owner());
            var response=rpc.submitStudioListingApplication(c,proof,delegation);
            if(response==null||response.fact()==null)throw unavailable();
            verify(proof,response.proof(),StudioListingApplication.responseDigest(c,response.fact()));e.requireActor(a.owner());
            if(!response.fact().applicationId().matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))throw unavailable();
            return response.fact();
        }catch(RagException failure){throw map(failure);}catch(AuthzException failure){throw failure;}
        catch(StudioException failure){throw failure;}catch(RuntimeException unknown){throw unavailable();}
    }
    public Fact read(StudioListingSubmissionExecution.Anchor a){try{return readVerified(a);}catch(AuthzException denied){throw map(denied);}}
    private Fact readVerified(StudioListingSubmissionExecution.Anchor a){
        var e=scoped(a.owner());var s=e.session();s.requirePermission(s.context().allowedOperations().contains("listing.read.all")?"listing.read.all":"listing.read");
        var current=new AuthzResponse(s.snapshot(),s.context(),s.freshness());
        if(a.submitted()==null||a.application()==null)throw unavailable();
        var req=new StudioListingApplicationReceipt.Request(UUID.randomUUID().toString(),a.work(),a.run(),a.listing(),a.application(),a.submitted(),AuthzCanonicalHash.signedResponseHash(current));
        try{
            var proof=envelope(a.owner(),RagOperation.READ,req.requestId(),req.digest(),AuthzDeadlines.effectiveDeadline(s.context(),s.snapshot(),s.freshness()));
            var rpc=listing.getIfAvailable();if(rpc==null)throw unavailable();
            var response=rpc.readStudioListingApplicationReceipt(req,proof,current);if(response==null||response.fact()==null)throw unavailable();
            verify(proof,response.proof(),StudioListingApplicationReceipt.responseDigest(req,response.fact()));e.requireActor(a.owner());return response.fact();
        }catch(RagException rejected){throw map(rejected);}catch(StudioException failure){throw failure;}catch(AuthzException forbidden){throw forbidden;}catch(RuntimeException unknown){throw unavailable();}
    }
    private byte[] key(){String raw=transport.getSigningSecret();if(raw==null||raw.getBytes(StandardCharsets.UTF_8).length<32||transport.getKeyId()==null)throw unavailable();return raw.getBytes(StandardCharsets.UTF_8);}
    private RagAuthEnvelope envelope(String actor,RagOperation op,String id,String digest,long deadline){
        long now=Instant.now().getEpochSecond(),expiry=Math.min(now+45,deadline);if(expiry<=now)throw denied();
        return RagRequestSigner.sign(new RagAuthEnvelope(1,transport.getKeyId(),LISTING,AGENT,op,id,digest,RagActorMode.USER,actor,now,expiry,null,null),key());
    }
    private void verify(RagAuthEnvelope req,RagAuthEnvelope reply,String hash){
        if(reply==null||!req.actorId().equals(reply.actorId())||reply.actorMode()!=RagActorMode.USER||reply.expiresAtEpochSecond()>req.expiresAtEpochSecond())throw unavailable();
        RagRequestSigner.verify(reply,hash,AGENT,req.operation(),req.requestId(),null,new RagSigningKey(req.keyId(),LISTING,null,Set.of(req.operation()),key()),Instant.now());
    }
    private static StudioException map(AuthzException failure){return switch(failure.code()){
        case PERMISSION_DENIED -> denied();case EXPIRED,AUTHENTICATION_FAILED,AUTHENTICATION_REQUIRED -> new StudioException(HttpStatus.UNAUTHORIZED,"AUTHORIZATION_EXPIRED","本次登录授权已经失效，请重新登录核实。");
        case CONTEXT_CONFLICT,REPLAY_DETECTED -> StudioException.conflict("AUTHORIZATION_CONTEXT_CHANGED","本次授权上下文已变化，请重新核实。");
        default -> unavailable();};}
    private static StudioException map(RagException failure){return switch(failure.code()){
        case FORBIDDEN,NOT_FOUND -> new StudioException(HttpStatus.NOT_FOUND,"SOURCE_NOT_ACCESSIBLE","原申请不存在或当前无权办理");
        case SOURCE_VERSION_CONFLICT,INDEX_CONFLICT -> StudioException.conflict("SOURCE_VERSION_CONFLICT","原房源资料或原单已变化，请按编号核对");
        case AUTHENTICATION_EXPIRED -> new StudioException(HttpStatus.UNAUTHORIZED,"AUTHORIZATION_EXPIRED","本次办理凭据已过期。");case INVALID_ARGUMENT -> StudioException.invalid("现有房源不满足首次上架申请条件。");default -> unavailable();};}
    private static StudioException denied(){return new StudioException(HttpStatus.FORBIDDEN,"ACTION_NOT_ALLOWED","此人或本次运行没有该房源提审的有效授权");}
    private static StudioException unavailable(){return StudioException.unavailable("本次原申请尚不能核实，未将其记作成功");}
}
