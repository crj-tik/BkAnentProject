package com.bkanent.auth.authorization;

import com.bkanent.common.authz.*;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Clock;
import java.time.Instant;
import java.util.*;

/** 只接已签的真实复盘工作委托；沿用Auth真实主店名单，不读取Listing或修改角色。 */
public final class ReviewScopedDelegationAdmission {
    private final AuthorizationRepository repository;
    private final Map<String,PublicKey> authority,agentKeys,platformKeys;
    private final Clock clock;
    public ReviewScopedDelegationAdmission(AuthorizationRepository repository,Map<String,PublicKey> authority,
            Map<String,PublicKey> agentKeys,Map<String,PublicKey> platformKeys,Clock clock){
        this.repository=Objects.requireNonNull(repository);this.authority=Map.copyOf(authority);
        this.agentKeys=Map.copyOf(agentKeys);this.platformKeys=Map.copyOf(platformKeys);this.clock=Objects.requireNonNull(clock);
    }
    public ReviewScopedDelegation.ScopeReceipt verify(ReviewScopedDelegation.Admission admission,CallerProof platform,
            String keyId,PrivateKey key){
        if(admission==null||platform==null)throw denied();
        Instant now=clock.instant();admission.verify(authority,agentKeys,now);
        AuthzSignature.verifyCallerProof(platform,ReviewScopedDelegation.TARGET,ReviewScopedDelegation.AUTH,ReviewScopedDelegation.RPC,
                platform.requestId(),admission.platformHash(),platform.nonce(),Set.of(ReviewScopedDelegation.RPC),platformKeys,now);
        if(platform.nonce().equals(admission.agentProof().nonce())||platform.nonce().equals(admission.execution().nonce())
                ||platform.nonce().equals(admission.original().nonce())||platform.issuedAtEpochSecond()<admission.agentProof().issuedAtEpochSecond()
                ||platform.expiresAtEpochSecond()>Math.min(admission.deadline(),admission.agentProof().expiresAtEpochSecond()))throw denied();
        return repository.withWriterLock(()->{
            Instant at=clock.instant();admission.verify(authority,agentKeys,at);
            AuthzSignature.verifyCallerProof(platform,ReviewScopedDelegation.TARGET,ReviewScopedDelegation.AUTH,ReviewScopedDelegation.RPC,
                    platform.requestId(),admission.platformHash(),platform.nonce(),Set.of(ReviewScopedDelegation.RPC),platformKeys,at);
            if(!repository.roleOnlyMode())throw denied();
            var intent=admission.intent();var context=admission.bound().context();long actor=Long.parseLong(intent.actor());
            var current=repository.snapshot(actor,at).orElseThrow(ReviewScopedDelegationAdmission::denied);
            var ids=current.businessIdentities();
            // 每次真实提交独立核验当前角色和唯一主店；上下文自报、旧店或旧权限快照无效。
            if(!"ACTIVE".equals(current.status())||current.permissionRevision()!=context.permissionRevision()
                    ||current.credentialEpoch()!=context.credentialEpoch()
                    ||!current.permissions().containsAll(ReviewScopedDelegation.requiredPermissions(intent.operation()))
                    ||!Long.valueOf(intent.company()).equals(ids.get(AuthzContract.COMPANY_IDENTITY))
                    ||!Long.valueOf(intent.storeOrg()).equals(ids.get(AuthzContract.ORG_STORE_IDENTITY))
                    ||!Long.valueOf(intent.storeBusiness()).equals(ids.get("STORE"))
                    ||!repository.hasUniqueCurrentStore(actor,intent.company(),intent.storeOrg(),at))throw denied();
            var roster=CurrentStoreMemberRoster.read(repository,intent.company(),intent.storeOrg(),intent.storeBusiness(),at);
            if(roster.members().stream().noneMatch(m->m.userId()==actor))throw denied();
            var candidates=roster.members().stream().filter(m->m.permissions().containsAll(Set.of(
                    ReviewAssigneeScopeReceipt.ACTION_READ,ReviewAssigneeScopeReceipt.ACTION_FEEDBACK)))
                    .map(m->new ReviewAssigneeScopeReceipt.Member(m.userId(),m.displayName())).toList();
            long deadline=roster.deadline();
            if(current.grantDeadline()!=null)deadline=Math.min(deadline,current.grantDeadline().getEpochSecond());
            // 传输短签一次性，业务请求号仍由原领域回执独立去重。
            consume(admission.agentProof(),at);consume(platform,at);
            return ReviewScopedDelegation.ScopeReceipt.issue(admission,platform,candidates,deadline,keyId,key,clock.instant());
        });
    }
    private void consume(CallerProof proof,Instant at){
        if(!repository.consumeNonce(proof.callerService(),proof.keyId(),AuthzCanonicalHash.bodyHash(
                proof.nonce().getBytes(StandardCharsets.US_ASCII)),at,Instant.ofEpochSecond(proof.expiresAtEpochSecond())))
            throw new AuthzException(AuthzErrorCode.REPLAY_DETECTED);
    }
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
}
