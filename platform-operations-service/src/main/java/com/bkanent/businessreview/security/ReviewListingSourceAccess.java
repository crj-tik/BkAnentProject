package com.bkanent.businessreview.security;

import com.bkanent.common.authz.*;
import com.bkanent.common.sales.ReviewListingSourceFacts;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Clock;
import java.util.Map;
import java.util.ArrayList;
import java.util.Objects;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 只在当前原签GET下请求实际源，读取后再核最新真实Auth；不缓存、不借报表登记票据。 */
public final class ReviewListingSourceAccess {
    @FunctionalInterface public interface ScopeSource {
        ReviewListingSourceScope.Receipt check(ReviewListingSourceScope.Target target,RequestBinding original,String digest,AuthzResponse ingress,CallerProof proof);
    }
    @FunctionalInterface public interface ListingSource {
        ReviewListingSourceFacts.Summary read(ReviewListingSourceScope.Receipt scope,CallerProof proof);
    }
    private final ScopeSource auth;
    private final ListingSource listing;
    private final Map<String,PublicKey> authority,listingKeys;
    private final String keyId;
    private final PrivateKey key;
    private final Clock clock;
    public ReviewListingSourceAccess(ScopeSource auth,ListingSource listing,Map<String,PublicKey> authority,Map<String,PublicKey> listingKeys,
            String keyId,PrivateKey key,Clock clock){
        this.auth=Objects.requireNonNull(auth);this.listing=Objects.requireNonNull(listing);
        this.authority=Map.copyOf(authority);this.listingKeys=Map.copyOf(listingKeys);this.keyId=Objects.requireNonNull(keyId);this.key=Objects.requireNonNull(key);this.clock=Objects.requireNonNull(clock);
        if(authority.isEmpty()||listingKeys.isEmpty()||authority.values().stream().anyMatch(listingKeys::containsValue))throw unavailable();
        var otherKeys=new ArrayList<>(this.authority.values());otherKeys.addAll(this.listingKeys.values());
        ReviewListingSourceScope.requireSeparateSigningKey(key,otherKeys);
    }
    public ReviewListingSourceScope.Receipt authorize(ReviewListingSourceScope.Target target){
        outsideTransaction();
        var ingress=AuthzRequestScope.requireCurrent();var original=AuthzRequestScope.requireOriginalIngress();var now=clock.instant();
        ReviewListingSourceScope.requireOriginal(target,ingress,original.binding(),original.credentialDigest(),now);
        AuthzRequestScope.requireOperation(ReviewListingSourceScope.OP);AuthzRequestScope.requireOperation(ReviewListingSourceScope.REVIEW_READ);
        long until=Math.min(original.binding().expiresAtEpochSecond(),AuthzDeadlines.effectiveDeadline(ingress.context(),ingress.snapshot(),ingress.freshness()));
        var proof=ReviewListingSourceScope.sign(ReviewListingSourceScope.AUTH,ReviewListingSourceScope.ADMIT,
                ReviewListingSourceScope.callerHash(target,ingress,original.binding()),until,keyId,key,now);
        final ReviewListingSourceScope.Receipt receipt;
        try{receipt=auth.check(target,original.binding(),original.credentialDigest(),ingress,proof);}
        catch(AuthzException denied){throw denied;}catch(RuntimeException unavailable){throw unavailable();}
        if(receipt==null)throw unavailable();
        receipt.verify(target,ingress,original.binding(),original.credentialDigest(),proof,authority,clock.instant());
        return receipt;
    }
    public ReviewListingSourceFacts.Summary read(ReviewListingSourceScope.Receipt scope){
        outsideTransaction();requireCurrent(scope);
        var proof=ReviewListingSourceScope.sign(ReviewListingSourceScope.LISTING,ReviewListingSourceScope.READ,scope.digest(),scope.expiresAtEpochSecond(),keyId,key,clock.instant());
        final ReviewListingSourceFacts.Summary actual;
        try{actual=listing.read(scope,proof);}
        catch(AuthzException denied){throw denied;}catch(RuntimeException failed){throw unavailable();}
        requireCurrent(scope);
        ReviewListingSourceFacts.verify(actual,scope,proof,listingKeys,clock.instant());
        // 真实回源期间若角色/主店发生变更，新Auth短票拒绝；旧签名结果不能继续给用户。
        var current=authorize(scope.target());
        if(current.actor()!=scope.actor()||current.company()!=scope.company()||current.storeOrg()!=scope.storeOrg()
                ||current.storeBusiness()!=scope.storeBusiness()||current.permissionRevision()!=scope.permissionRevision()
                ||current.credentialEpoch()!=scope.credentialEpoch())throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        requireCurrent(scope);
        return actual;
    }
    public void requireCurrent(ReviewListingSourceScope.Receipt scope){
        if(scope==null)throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        var now=clock.instant();scope.verifyScope(authority,now);
        var ingress=AuthzRequestScope.requireCurrent();var original=AuthzRequestScope.requireOriginalIngress();
        ReviewListingSourceScope.requireOriginal(scope.target(),ingress,original.binding(),original.credentialDigest(),now);
        AuthzRequestScope.requireOperation(ReviewListingSourceScope.OP);AuthzRequestScope.requireOperation(ReviewListingSourceScope.REVIEW_READ);
        if(scope.actor()!=AuthzRequestScope.actorId()||scope.permissionRevision()!=ingress.context().permissionRevision()
                ||scope.credentialEpoch()!=ingress.context().credentialEpoch()
                ||!scope.requestHash().equals(ReviewListingSourceScope.callerHash(scope.target(),ingress,original.binding())))
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
    }
    private static void outsideTransaction(){
        if(TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("复盘来源远程只读核验必须在原数据库写锁外");
    }
    private static AuthzException unavailable(){return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
}
