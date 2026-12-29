package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 退款当前侧的实际门店和审批权限由独立 Auth 短签证明，业务房锁内只验签。 */
public final class ListingCommissionRefundAuthClient implements ListingCommissionRefundAuthority {
    @FunctionalInterface public interface Source {
        ListingCommissionRefundScopeReceipt check(ListingCommissionRefundScopeReceipt.Target target,RequestBinding original,
            String credentialDigest,AuthzResponse authorization,CallerProof callerProof);
    }
    private final Source source;private final String keyId;private final PrivateKey key;
    private final Map<String,PublicKey> authority;private final Clock clock;private final SecureRandom random=new SecureRandom();
    public ListingCommissionRefundAuthClient(Source source,String keyId,PrivateKey key,Map<String,PublicKey> authority,Clock clock){
        this.source=source;this.keyId=keyId;this.key=key;this.authority=Map.copyOf(authority);this.clock=clock;
        if(authority.isEmpty())throw new IllegalArgumentException("退款权限缺少可信 Auth 公钥");
    }
    private record Proof(ListingCommissionRefundScopeReceipt receipt,CallerProof caller) implements Prepared{
        @Override public ListingRegistrationDayStoreReceipt.Store handlerStore(){return receipt.handlerStore();}
        @Override public boolean reviewEligible(){return receipt.reviewEligible();}
        @Override public String proofHash(){return AuthzCanonicalHash.bodyHash(receipt.signature().getBytes(java.nio.charset.StandardCharsets.US_ASCII));}
    }
    @Override public Prepared prepare(ListingCommissionRefundScopeReceipt.Target target){
        if(TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("退款短签须在原房源写锁外取得");
        var authorization=AuthzRequestScope.requireCurrent();var original=AuthzRequestScope.requireOriginalIngress();var now=clock.instant();
        try{ListingCommissionRefundScopeReceipt.requireOriginal(target,authorization,original.binding(),original.credentialDigest(),now);}
        catch(AuthzException denied){if(denied.code()==AuthzErrorCode.PERMISSION_DENIED)return null;throw denied;}
        long second=now.getEpochSecond(),until=Math.min(second+5,Math.min(original.binding().expiresAtEpochSecond(),
                AuthzDeadlines.effectiveDeadline(authorization.context(),authorization.snapshot(),authorization.freshness())));
        if(until<=second)throw new AuthzException(AuthzErrorCode.EXPIRED);
        byte[] fresh=new byte[32];random.nextBytes(fresh);
        var caller=AuthzSignature.sign(new CallerProof(ListingCommissionRefundScopeReceipt.CALLER,"auth-service",ListingCommissionRefundScopeReceipt.RPC,
                UUID.randomUUID().toString(),ListingCommissionRefundScopeReceipt.callerHash(target,authorization,original.binding()),
                Base64.getUrlEncoder().withoutPadding().encodeToString(fresh),second,until,AuthzContract.ALGORITHM,keyId,null),key);
        final ListingCommissionRefundScopeReceipt receipt;
        try{receipt=source.check(target,original.binding(),original.credentialDigest(),authorization,caller);}
        catch(AuthzException denied){if(denied.code()==AuthzErrorCode.PERMISSION_DENIED)return null;throw denied;}
        catch(RuntimeException e){throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
        if(receipt==null)throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        var p=new Proof(receipt,caller);requireCurrent(p,target);return p;
    }
    @Override public void requireCurrent(Prepared prepared,ListingCommissionRefundScopeReceipt.Target target){
        if(!(prepared instanceof Proof p))throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        AuthzRequestScope.requireOperation(target.operation());
        var authorization=AuthzRequestScope.requireCurrent();var original=AuthzRequestScope.requireOriginalIngress();
        p.receipt.verify(target,authorization,original.binding(),original.credentialDigest(),p.caller,authority,clock.instant());
    }
}
