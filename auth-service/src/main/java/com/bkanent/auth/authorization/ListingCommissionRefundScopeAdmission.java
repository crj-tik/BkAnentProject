package com.bkanent.auth.authorization;

import com.bkanent.common.authz.*;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import static com.bkanent.common.authz.ListingCommissionRefundScopeReceipt.*;
import static com.bkanent.common.authz.ListingRegistrationDayStoreReceipt.Store;
import static com.bkanent.auth.authorization.ListingCommissionRateStoreAdmission.*;

/** 已确认佣金退款申请、审批、实退登记独立授权；复用真实当前目录，不复用费用调整或到账异议授权。 */
public final class ListingCommissionRefundScopeAdmission {
    private final AuthorizationRepository repository;
    private final Map<String,PublicKey> authorityKeys,listingKeys;
    private final Clock clock;

    public ListingCommissionRefundScopeAdmission(AuthorizationRepository repository,Map<String,PublicKey> authorityKeys,
            Map<String,PublicKey> listingKeys,Clock clock){
        this.repository=repository;this.authorityKeys=Map.copyOf(authorityKeys);this.listingKeys=Map.copyOf(listingKeys);this.clock=clock;
    }

    public ListingCommissionRefundScopeReceipt verify(Target target,RequestBinding original,String credentialDigest,
            AuthzResponse ingress,CallerProof proof,String keyId,PrivateKey key){
        if(target==null||original==null||credentialDigest==null||ingress==null||proof==null)throw denied();
        var now=clock.instant();
        AuthzSignature.verifyCallerProof(proof,CALLER,"auth-service",RPC,proof.requestId(),
                callerHash(target,ingress,original),proof.nonce(),Set.of(RPC),listingKeys,now);
        try(var scope=AuthzRequestScope.verifyAndOpenForwarded(ingress,CALLER,authorityKeys,now)){
            requireOriginal(target,ingress,original,credentialDigest,now);
            AuthzRequestScope.requireOperation(target.operation());
            var c=ingress.context();long actor=AuthzRequestScope.actorId();
            if(proof.requestId().equals(original.requestId())||proof.nonce().equals(original.nonce())
                    ||proof.issuedAtEpochSecond()<c.issuedAtEpochSecond()||proof.expiresAtEpochSecond()-proof.issuedAtEpochSecond()>5
                    ||proof.expiresAtEpochSecond()>Math.min(original.expiresAtEpochSecond(),
                    AuthzDeadlines.effectiveDeadline(c,ingress.snapshot(),ingress.freshness())))throw denied();
            if(!repository.consumeNonce(CALLER,proof.keyId(),AuthzCanonicalHash.bodyHash(proof.nonce().getBytes(StandardCharsets.US_ASCII)),
                    now,Instant.ofEpochSecond(proof.expiresAtEpochSecond())))throw new AuthzException(AuthzErrorCode.REPLAY_DETECTED);
            return repository.withWriterLock(()->{
                var at=clock.instant();if(!repository.roleOnlyMode())throw denied();
                var operator=repository.snapshot(actor,at).orElseThrow(ListingCommissionRefundScopeAdmission::denied);
                var handler=actor==target.handlerActor()?operator:repository.snapshot(target.handlerActor(),at)
                        .orElseThrow(ListingCommissionRefundScopeAdmission::denied);
                long company=target.companyId();
                if(!"ACTIVE".equals(operator.status())||!"ACTIVE".equals(handler.status())
                        ||operator.permissionRevision()!=c.permissionRevision()||operator.credentialEpoch()!=c.credentialEpoch()
                        ||!operator.permissions().contains(target.operation())
                        ||!Long.valueOf(company).equals(operator.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                        ||!Long.valueOf(company).equals(handler.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                        ||!Long.valueOf(target.handlerBroker()).equals(handler.businessIdentities().get("BROKER"))
                        ||target.mode().own()&&(actor!=target.handlerActor()
                            ||!Long.valueOf(target.handlerBroker()).equals(c.businessIdentities().get("BROKER"))))throw denied();
                var handlerStore=currentStore(repository,target.handlerActor(),company,handler,at);
                Store operatorProof;
                boolean reviewEligible=false;
                long until=handlerStore.deadline();
                var mode=target.mode();
                if(mode.own()){
                    operatorProof=handlerStore.store();requireOperatorStore(c,operatorProof);
                }else {
                    var relation=activeRelation(repository,target.handlerActor(),company,handlerStore.store(),at);
                    // 原经办本人不得审批自己的退款。费率主管关系不授予任何退款权限。
                    boolean special=relation.active()||handler.permissions().contains(REVIEW_STORE)
                            ||handler.permissions().contains(ListingCommissionRateStoreReceipt.REVIEW_STORE);
                    var current=actor==target.handlerActor()?handlerStore:currentStore(repository,actor,company,operator,at);
                    operatorProof=current.store();requireOperatorStore(c,operatorProof);
                    if(!sameStore(operatorProof,handlerStore.store()))throw denied();
                    reviewEligible=!special&&actor!=target.handlerActor()&&operator.permissions().contains(REVIEW_STORE)&&signed(c,ingress,REVIEW_STORE);
                    if(mode.review()&&!reviewEligible)throw denied();
                    until=Math.min(until,current.deadline());
                }
                return issue(target,ingress,original,proof,actor,company,handlerStore.store(),operatorProof,reviewEligible,
                        clock.instant(),until,keyId,key);
            });
        }
    }
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
}
