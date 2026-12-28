package com.bkanent.businessreview.security;

import com.bkanent.businessreview.security.TrustedStoreScopePort.StoreScope;
import com.bkanent.common.authz.*;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.*;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 独立 Auth 短签答每次按实际当前请求重新验权；不能缓存名单用于后续提交。 */
public final class ReviewAssigneeAccessClient implements ReviewAssigneePort {
    @FunctionalInterface public interface ScopeSource {
        ReviewAssigneeScopeReceipt check(String operation,RequestBinding original,String credentialDigest,
                AuthzResponse ingress,CallerProof proof);
    }

    private final ScopeSource source;
    private final String keyId;
    private final PrivateKey key;
    private final Map<String,PublicKey> authKeys;
    private final Clock clock;
    private final SecureRandom random=new SecureRandom();

    public ReviewAssigneeAccessClient(ScopeSource source,String keyId,PrivateKey key,Map<String,PublicKey> authKeys,Clock clock){
        this.source=Objects.requireNonNull(source);this.keyId=Objects.requireNonNull(keyId);this.key=Objects.requireNonNull(key);
        this.authKeys=Map.copyOf(authKeys);this.clock=Objects.requireNonNull(clock);
        if(authKeys.isEmpty())throw new IllegalArgumentException("复盘负责人缺独立Auth验签根");
    }
    @Override public List<Member> candidates(StoreScope scope,String operation){
        var receipt=read(scope,operation);
        requireNotExpired(receipt);
        return receipt.members().stream().map(m->new Member(m.actorId(),m.displayName())).toList();
    }
    @Override public long requireMembersUntil(StoreScope scope,String operation,Set<Long> members){
        if(members==null||members.isEmpty()||members.size()>12||members.stream().anyMatch(id->id==null||id<=0))
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        var receipt=read(scope,operation);
        var eligible=new HashSet<Long>();
        receipt.members().forEach(m->eligible.add(m.actorId()));
        if(!eligible.containsAll(members))throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        requireNotExpired(receipt);
        return receipt.expiresAtEpochSecond();
    }

    private ReviewAssigneeScopeReceipt read(StoreScope scope,String operation){
        if(TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("复盘负责人远程核验必须在本地写锁外");
        if(scope==null||!ReviewAssigneeScopeReceipt.validOperation(operation)||!scope.operations().contains(operation))
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        var ingress=AuthzRequestScope.requireCurrent();var original=AuthzRequestScope.requireOriginalIngress();var now=clock.instant();
        ReviewAssigneeScopeReceipt.requireOriginal(operation,ingress,original.binding(),original.credentialDigest(),now);
        AuthzRequestScope.requireOperation(operation);
        if(scope.actorId()!=AuthzRequestScope.actorId()||scope.permissionRevision()!=ingress.context().permissionRevision()
                ||scope.companyId()==null||scope.storeOrgId()==null
                ||!scope.companyId().equals(ingress.context().businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                ||!scope.storeOrgId().equals(ingress.context().businessIdentities().get(AuthzContract.ORG_STORE_IDENTITY))
                ||!Long.valueOf(scope.storeId()).equals(ingress.context().businessIdentities().get("STORE")))
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        long second=now.getEpochSecond(),until=Math.min(second+ReviewAssigneeScopeReceipt.MAX_SECONDS,
                Math.min(original.binding().expiresAtEpochSecond(),AuthzDeadlines.effectiveDeadline(ingress.context(),ingress.snapshot(),ingress.freshness())));
        if(until<=second)throw new AuthzException(AuthzErrorCode.EXPIRED);
        byte[] nonce=new byte[32];random.nextBytes(nonce);
        var proof=AuthzSignature.sign(new CallerProof(ReviewAssigneeScopeReceipt.CALLER,"auth-service",
                ReviewAssigneeScopeReceipt.RPC,UUID.randomUUID().toString(),ReviewAssigneeScopeReceipt.callerHash(operation,ingress,original.binding()),
                Base64.getUrlEncoder().withoutPadding().encodeToString(nonce),second,until,AuthzContract.ALGORITHM,keyId,null),key);
        final ReviewAssigneeScopeReceipt receipt;
        try{receipt=source.check(operation,original.binding(),original.credentialDigest(),ingress,proof);}
        catch(AuthzException denied){throw denied;}catch(RuntimeException unavailable){throw unavailable();}
        if(receipt==null)throw unavailable();
        receipt.verify(operation,ingress,original.binding(),original.credentialDigest(),proof,authKeys,clock.instant());
        if(receipt.actor()!=scope.actorId()||receipt.company()!=scope.companyId()||receipt.storeOrg()!=scope.storeOrgId()
                ||receipt.storeBusiness()!=scope.storeId()||receipt.permissionRevision()!=scope.permissionRevision())
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        AuthzRequestScope.requireOperation(operation);
        requireNotExpired(receipt);
        return receipt;
    }
    private void requireNotExpired(ReviewAssigneeScopeReceipt receipt){
        if(clock.instant().getEpochSecond()>=receipt.expiresAtEpochSecond())
            throw new AuthzException(AuthzErrorCode.EXPIRED);
    }
    private static AuthzException unavailable(){return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
}
