package com.bkanent.auth.authorization;

import com.bkanent.common.authz.*;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Clock;
import java.time.Instant;
import java.util.*;

/** 计划负责人核验复用 Auth 当前门店名单，不新增任意人员查询或业务域委托权限。 */
public final class ReviewAssigneeScopeAdmission {
    private final AuthorizationRepository repository;
    private final Map<String,PublicKey> authorityKeys,platformKeys;
    private final Clock clock;

    public ReviewAssigneeScopeAdmission(AuthorizationRepository repository,Map<String,PublicKey> authorityKeys,
            Map<String,PublicKey> platformKeys,Clock clock){
        this.repository=Objects.requireNonNull(repository);this.authorityKeys=Map.copyOf(authorityKeys);
        this.platformKeys=Map.copyOf(platformKeys);this.clock=Objects.requireNonNull(clock);
    }

    public ReviewAssigneeScopeReceipt verify(String operation,RequestBinding original,String credentialDigest,
            AuthzResponse ingress,CallerProof proof,String keyId,PrivateKey key){
        if(!ReviewAssigneeScopeReceipt.validOperation(operation)||original==null||credentialDigest==null||ingress==null||proof==null)
            throw denied();
        Instant now=clock.instant();
        AuthzSignature.verifyCallerProof(proof,ReviewAssigneeScopeReceipt.CALLER,"auth-service",ReviewAssigneeScopeReceipt.RPC,
                proof.requestId(),ReviewAssigneeScopeReceipt.callerHash(operation,ingress,original),proof.nonce(),
                Set.of(ReviewAssigneeScopeReceipt.RPC),platformKeys,now);
        try(var scope=AuthzRequestScope.verifyAndOpenForwarded(ingress,ReviewAssigneeScopeReceipt.CALLER,authorityKeys,now)){
            ReviewAssigneeScopeReceipt.requireOriginal(operation,ingress,original,credentialDigest,now);
            AuthzRequestScope.requireOperation(operation);
            var context=ingress.context();long actor=AuthzRequestScope.actorId();
            if(proof.requestId().equals(original.requestId())||proof.nonce().equals(original.nonce())
                    ||proof.issuedAtEpochSecond()<context.issuedAtEpochSecond()
                    ||proof.expiresAtEpochSecond()>Math.min(original.expiresAtEpochSecond(),
                    AuthzDeadlines.effectiveDeadline(context,ingress.snapshot(),ingress.freshness())))throw denied();
            if(!repository.consumeNonce(ReviewAssigneeScopeReceipt.CALLER,proof.keyId(),AuthzCanonicalHash.bodyHash(
                    proof.nonce().getBytes(StandardCharsets.US_ASCII)),now,Instant.ofEpochSecond(proof.expiresAtEpochSecond())))
                throw new AuthzException(AuthzErrorCode.REPLAY_DETECTED);
            return repository.withWriterLock(()->{
                var at=clock.instant();
                if(!repository.roleOnlyMode())throw denied();
                var current=repository.snapshot(actor,at).orElseThrow(ReviewAssigneeScopeAdmission::denied);
                var ids=current.businessIdentities();
                Long company=ids.get(AuthzContract.COMPANY_IDENTITY),org=ids.get(AuthzContract.ORG_STORE_IDENTITY),store=ids.get("STORE");
                // 当前实际权限、公司、唯一有效主门店和签名原授权均须相符；展示名、角色名称或旧店都不授权。
                if(!"ACTIVE".equals(current.status())||current.permissionRevision()!=context.permissionRevision()
                        ||current.credentialEpoch()!=context.credentialEpoch()||!current.permissions().contains(operation)
                        ||company==null||company<=0||org==null||org<=0||store==null||store<=0
                        ||!company.equals(context.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                        ||!org.equals(context.businessIdentities().get(AuthzContract.ORG_STORE_IDENTITY))
                        ||!store.equals(context.businessIdentities().get("STORE"))
                        ||!repository.hasUniqueCurrentStore(actor,company,org,at))throw denied();
                var roster=CurrentStoreMemberRoster.read(repository,company,org,store,at);
                if(roster.members().stream().noneMatch(m->m.userId()==actor))throw denied();
                // 仅实际有本人行动读取和反馈双权的同店成员可承担任务；经理没有本人权限仍可选其他合格人。
                var candidates=roster.members().stream().filter(m->m.permissions().containsAll(Set.of(
                        ReviewAssigneeScopeReceipt.ACTION_READ,ReviewAssigneeScopeReceipt.ACTION_FEEDBACK)))
                        .map(m->new ReviewAssigneeScopeReceipt.Member(m.userId(),m.displayName())).toList();
                long deadline=roster.deadline();
                if(current.grantDeadline()!=null)deadline=Math.min(deadline,current.grantDeadline().getEpochSecond());
                return ReviewAssigneeScopeReceipt.issue(operation,ingress,original,proof,actor,company,org,store,
                        candidates,current.permissionRevision(),current.credentialEpoch(),clock.instant(),deadline,keyId,key);
            });
        }
    }
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
}
