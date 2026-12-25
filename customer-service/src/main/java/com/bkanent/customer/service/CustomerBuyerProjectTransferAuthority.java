package com.bkanent.customer.service;

import com.bkanent.common.authz.*;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Base64;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** 仅从现行签名原入口申请同一目标的短时在岗资格，不冒用目标用户或替代项目权限。 */
public final class CustomerBuyerProjectTransferAuthority {
    @FunctionalInterface public interface Source {
        CustomerBuyerProjectTransferTarget.Receipt check(CustomerBuyerProjectTransferTarget target,RequestBinding original,
                String digest,AuthzResponse ingress,CallerProof proof);
    }
    public record Prepared(CustomerBuyerProjectTransferTarget.Receipt receipt,CallerProof proof) {}
    private final Source source;
    private final String keyId;
    private final PrivateKey key;
    private final Map<String,PublicKey> receiptKeys;
    private final Clock clock;
    private final SecureRandom random=new SecureRandom();

    public CustomerBuyerProjectTransferAuthority(Source source,String keyId,PrivateKey key,Map<String,PublicKey> receiptKeys,Clock clock) {
        this.source=Objects.requireNonNull(source);this.keyId=Objects.requireNonNull(keyId);this.key=Objects.requireNonNull(key);
        this.receiptKeys=Map.copyOf(receiptKeys);this.clock=Objects.requireNonNull(clock);
        if(this.receiptKeys.isEmpty())throw new IllegalArgumentException("缺少独立项目转交资格证明公钥");
    }
    public Prepared prepare(CustomerBuyerProjectTransferTarget target) {
        // 远端只读校验在抢本域关系写锁前完成，提交时重新核同一原入口以及有效期。
        if(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("转交目标核验不得持有本域写锁");
        var auth=AuthzRequestScope.requireCurrent();var original=AuthzRequestScope.requireOriginalIngress();
        var now=clock.instant();
        target.requireOriginal(auth,original.binding(),original.credentialDigest(),now);
        long second=now.getEpochSecond(),until=Math.min(second+5,Math.min(original.binding().expiresAtEpochSecond(),
                AuthzDeadlines.effectiveDeadline(auth.context(),auth.snapshot(),auth.freshness())));
        if(until<=second)throw new AuthzException(AuthzErrorCode.EXPIRED);
        byte[] nonce=new byte[32];random.nextBytes(nonce);
        var proof=AuthzSignature.sign(new CallerProof(CustomerBuyerProjectTransferTarget.CALLER,"auth-service",
                AuthzRpcOperation.CHECK_CUSTOMER_BUYER_PROJECT_TRANSFER,UUID.randomUUID().toString(),
                target.callerHash(auth,original.binding()),Base64.getUrlEncoder().withoutPadding().encodeToString(nonce),
                second,until,AuthzContract.ALGORITHM,keyId,null),key);
        final CustomerBuyerProjectTransferTarget.Receipt receipt;
        try{receipt=source.check(target,original.binding(),original.credentialDigest(),auth,proof);}
        catch(AuthzException denied){throw denied;}
        catch(RuntimeException unavailable){throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
        if(receipt==null)throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        var prepared=new Prepared(receipt,proof);verify(target,prepared);return prepared;
    }
    public CustomerBuyerProjectTransferTarget.Receipt verify(CustomerBuyerProjectTransferTarget exact,Prepared prepared) {
        var auth=AuthzRequestScope.requireCurrent();var original=AuthzRequestScope.requireOriginalIngress();
        if(prepared==null||prepared.receipt()==null||prepared.proof()==null)
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        prepared.receipt().verify(exact,auth,original.binding(),original.credentialDigest(),prepared.proof(),receiptKeys,clock.instant());
        return prepared.receipt();
    }
}
