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

/** 经办真源已由本单取得；外部 Auth 只核实际当前同店范围，事务内仅验证短签。 */
public final class ListingCommissionManagerAuthClient implements ListingCommissionManagerAuthority {
    @FunctionalInterface public interface Source {
        ListingCommissionReviewStoreReceipt check(ListingCommissionReviewStoreReceipt.Target target,RequestBinding original,
                String credentialDigest,AuthzResponse authorization,CallerProof callerProof);
    }
    private final Source source;
    private final String keyId;
    private final PrivateKey key;
    private final Map<String,PublicKey> authority;
    private final Clock clock;
    private final SecureRandom random=new SecureRandom();

    public ListingCommissionManagerAuthClient(Source source,String keyId,PrivateKey key,Map<String,PublicKey> authority,Clock clock) {
        this.source=java.util.Objects.requireNonNull(source);this.keyId=java.util.Objects.requireNonNull(keyId);
        this.key=java.util.Objects.requireNonNull(key);this.authority=Map.copyOf(authority);this.clock=java.util.Objects.requireNonNull(clock);
        if(authority.isEmpty())throw new IllegalArgumentException("佣金异议缺少可信 Auth 签名公钥");
    }
    private record Proof(ListingCommissionReviewStoreReceipt receipt,CallerProof caller) implements Prepared {}

    private static ListingCommissionReviewStoreReceipt.Target exact(ListingCommissionAuthority.Target target,ListingCommissionAuthority.Handler handler){
        if(target==null||handler==null)throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        return new ListingCommissionReviewStoreReceipt.Target(target.commissionId(),target.version(),target.commissionDataHash(),
                handler.actor(),handler.broker(),target.companyId());
    }
    @Override public Prepared prepare(ListingCommissionAuthority.Target target,ListingCommissionAuthority.Handler currentHandler) {
        if(TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("佣金权限核实须在业务写锁外");
        var bound=exact(target,currentHandler);
        var authorization=AuthzRequestScope.requireCurrent();
        var original=AuthzRequestScope.requireOriginalIngress();
        var now=clock.instant();
        try {
            ListingCommissionReviewStoreReceipt.requireOriginal(bound,authorization,original.binding(),original.credentialDigest(),now);
        } catch(AuthzException denied){if(denied.code()==AuthzErrorCode.PERMISSION_DENIED)return null;throw denied;}
        long second=now.getEpochSecond(),until=Math.min(second+5,Math.min(original.binding().expiresAtEpochSecond(),
                AuthzDeadlines.effectiveDeadline(authorization.context(),authorization.snapshot(),authorization.freshness())));
        if(until<=second)throw new AuthzException(AuthzErrorCode.EXPIRED);
        byte[] fresh=new byte[32];random.nextBytes(fresh);
        var caller=AuthzSignature.sign(new CallerProof(ListingCommissionReviewStoreReceipt.CALLER,"auth-service",ListingCommissionReviewStoreReceipt.RPC,
                UUID.randomUUID().toString(),ListingCommissionReviewStoreReceipt.callerHash(bound,authorization,original.binding()),
                Base64.getUrlEncoder().withoutPadding().encodeToString(fresh),second,until,AuthzContract.ALGORITHM,keyId,null),key);
        final ListingCommissionReviewStoreReceipt receipt;
        try {receipt=source.check(bound,original.binding(),original.credentialDigest(),authorization,caller);}
        catch(AuthzException denied){if(denied.code()==AuthzErrorCode.PERMISSION_DENIED)return null;throw denied;}
        catch(RuntimeException unavailable){throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
        if(receipt==null)throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        var prepared=new Proof(receipt,caller);
        // 返回之前和实际写入完成前均只接受本次签过的完整原请求与确切业务版本。
        requireCurrent(prepared,target,currentHandler);
        return prepared;
    }
    @Override public void requireCurrent(Prepared prepared,ListingCommissionAuthority.Target target,ListingCommissionAuthority.Handler handler) {
        if(!(prepared instanceof Proof proof))throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        AuthzRequestScope.requireOperation(ListingCommissionReviewStoreReceipt.OPERATION);
        var authorization=AuthzRequestScope.requireCurrent();
        var original=AuthzRequestScope.requireOriginalIngress();
        proof.receipt().verify(exact(target,handler),authorization,original.binding(),original.credentialDigest(),proof.caller(),authority,clock.instant());
    }
}
