package com.bkanent.businessreview.security;

import com.bkanent.businessreview.domain.ReviewDomain.PlanAction;
import com.bkanent.businessreview.domain.ReviewDependencyException;
import com.bkanent.businessreview.persistence.JdbcReviewRepository.ReviewConflictException;
import com.bkanent.businessreview.persistence.JdbcReviewRepository.ReviewNotFoundException;
import com.bkanent.businessreview.service.ReviewApplicationService;
import com.bkanent.common.authz.*;
import com.bkanent.common.rpc.ReviewScopedDelegationRpcService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Clock;
import java.util.*;

/** 只接实际两动作，先独立核当前Auth及真实名单，再复用既有领域方法。 */
public final class ScopedReviewDelegationExecutor {
    @FunctionalInterface public interface ScopeSource {
        ReviewScopedDelegation.ScopeReceipt check(ReviewScopedDelegation.Admission admission,CallerProof platformProof);
    }
    private final ScopeSource source;
    private final Map<String,PublicKey> authority,agentKeys;
    private final String keyId;
    private final PrivateKey key;
    private final ReviewApplicationService reviews;
    private final ObjectMapper mapper;
    private final Clock clock;
    public ScopedReviewDelegationExecutor(ScopeSource source,Map<String,PublicKey> authority,Map<String,PublicKey> agentKeys,
            String keyId,PrivateKey key,ReviewApplicationService reviews,ObjectMapper mapper,Clock clock){
        this.source=Objects.requireNonNull(source);this.authority=Map.copyOf(authority);this.agentKeys=Map.copyOf(agentKeys);
        this.keyId=Objects.requireNonNull(keyId);this.key=Objects.requireNonNull(key);this.reviews=Objects.requireNonNull(reviews);
        this.mapper=Objects.requireNonNull(mapper);this.clock=Objects.requireNonNull(clock);
        if(authority.isEmpty()||agentKeys.isEmpty()||agentKeys.values().stream().anyMatch(authority::containsValue))throw unavailable();
    }
    public ReviewScopedDelegationRpcService.Reply prepare(ReviewScopedDelegation.Admission admission,byte[] body){return execute(ReviewScopedDelegation.WRITE,admission,body);}
    public ReviewScopedDelegationRpcService.Reply confirm(ReviewScopedDelegation.Admission admission,byte[] body){return execute(ReviewScopedDelegation.CONFIRM,admission,body);}
    private ReviewScopedDelegationRpcService.Reply execute(String operation,ReviewScopedDelegation.Admission admission,byte[] body){
        if(admission==null||!operation.equals(admission.intent().operation()))throw denied();
        var now=clock.instant();admission.verify(authority,agentKeys,now);
        var intent=admission.intent();intent.requireBody(body);
        var input=ReviewDelegationCommand.parse(mapper,operation,body);
        if(!intent.requestId().equals(input.requestId()))throw denied();
        var platform=ReviewScopedDelegation.sign(ReviewScopedDelegation.TARGET,ReviewScopedDelegation.AUTH,admission.platformHash(),
                Math.min(admission.deadline(),admission.agentProof().expiresAtEpochSecond()),keyId,key,now);
        final ReviewScopedDelegation.ScopeReceipt verified;
        try{verified=source.check(admission,platform);}catch(AuthzException rejected){throw rejected;}
        catch(RuntimeException unavailable){throw unavailable();}
        if(verified==null)throw unavailable();
        verified.verify(admission,platform,authority,clock.instant());
        try(var scope=ScopedReviewExecutionScope.open(intent,verified,clock)){
            Object actual;
            if(input instanceof ReviewDelegationCommand.Prepare p){
                // 原平台经营计划方法只保存PENDING，未批准不创建行动。
                actual=reviews.writePlan(intent.reviewId(),p.expectedMatterVersion(),p.expectedDiagnosisRevision(),intent.domainRequestId(),
                        p.actions().stream().map(a->new PlanAction(a.description(),a.ownerActorId(),a.dueAt())).toList());
            }else if(input instanceof ReviewDelegationCommand.Confirm c){
                actual=reviews.confirm(intent.reviewId(),c.expectedPlanVersion(),intent.domainRequestId(),c.parameterHash());
            }else throw denied();
            verified.requireLive(clock.instant());
            return ReviewScopedDelegationRpcService.Reply.issue(admission,mapper.writeValueAsString(actual),keyId,key,clock.instant());
        }catch(AuthzException denied){throw denied;}
        catch(ReviewNotFoundException missing){throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
        catch(ReviewConflictException changed){throw new AuthzException("INVALID_ARGUMENT".equals(changed.code())?AuthzErrorCode.INVALID_ARGUMENT:AuthzErrorCode.CONTEXT_CONFLICT);}
        catch(ReviewDependencyException dependency){
            throw new AuthzException(switch(dependency.code()){
                case "SOURCE_VERSION_CONFLICT","REVIEW_REQUIRES_REFRESH" -> AuthzErrorCode.CONTEXT_CONFLICT;
                case "SOURCE_ACCESS_DENIED" -> AuthzErrorCode.PERMISSION_DENIED;
                default -> AuthzErrorCode.AUTHORIZATION_UNAVAILABLE;
            });
        }catch(Exception unavailable){throw unavailable();}
    }
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    private static AuthzException unavailable(){return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
}
