package com.bkanent.business.sales.security;

import com.bkanent.common.authz.*;
import com.bkanent.common.sales.SalesReportFacts;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.*;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 双向验证：Auth签精确当前范围，Listing签本次真实事实；不把水位散列冒称来源签名。 */
public final class SalesReportAccessClient implements SalesReportAccess {
    @FunctionalInterface public interface ScopeSource {
        SalesReportScopeReceipt check(SalesReportScopeReceipt.Target target,RequestBinding original,String credentialDigest,
                AuthzResponse ingress,CallerProof proof);
    }
    @FunctionalInterface public interface FactsSource {
        SalesReportFacts.Reply read(SalesReportScopeReceipt scope,CallerProof proof);
    }
    @FunctionalInterface public interface RegisteredSource {
        SalesReportFacts.Reply read(String projectionRef,CallerProof proof);
    }
    private final ScopeSource scopes;
    private final RegisteredSource registered;
    private final FactsSource facts;
    private final String keyId;
    private final PrivateKey platformKey;
    private final Map<String,PublicKey> authKeys,listingKeys;
    private final Clock clock;
    private final SecureRandom random=new SecureRandom();
    public SalesReportAccessClient(ScopeSource scopes,FactsSource facts,RegisteredSource registered,String keyId,PrivateKey platformKey,
            Map<String,PublicKey> authKeys,Map<String,PublicKey> listingKeys,Clock clock){
        this.scopes=Objects.requireNonNull(scopes);this.facts=Objects.requireNonNull(facts);this.registered=Objects.requireNonNull(registered);this.keyId=Objects.requireNonNull(keyId);
        this.platformKey=Objects.requireNonNull(platformKey);this.authKeys=Map.copyOf(authKeys);this.listingKeys=Map.copyOf(listingKeys);
        this.clock=Objects.requireNonNull(clock);
        if(authKeys.isEmpty()||listingKeys.isEmpty()||authKeys.values().stream().anyMatch(listingKeys::containsValue))
            throw new IllegalArgumentException("销售报告必须有独立 Auth 与 Listing 验签根");
    }
    @Override public SalesReportScopeReceipt authorize(String month,SalesReportScopeReceipt.Scope scope){
        outsideTransaction();
        var target=new SalesReportScopeReceipt.Target(month,scope);
        var ingress=AuthzRequestScope.requireCurrent();
        var original=AuthzRequestScope.requireOriginalIngress();
        var now=clock.instant();
        SalesReportScopeReceipt.requireOriginal(target,ingress,original.binding(),original.credentialDigest(),now);
        AuthzRequestScope.requireOperation(target.operation());
        long second=now.getEpochSecond(),until=Math.min(second+5,Math.min(original.binding().expiresAtEpochSecond(),
                AuthzDeadlines.effectiveDeadline(ingress.context(),ingress.snapshot(),ingress.freshness())));
        if(until<=second)throw new AuthzException(AuthzErrorCode.EXPIRED);
        var caller=proof("auth-service",SalesReportScopeReceipt.RPC,SalesReportScopeReceipt.callerHash(target,ingress,original.binding()),second,until);
        final SalesReportScopeReceipt receipt;
        try{receipt=scopes.check(target,original.binding(),original.credentialDigest(),ingress,caller);}
        catch(AuthzException refusal){throw refusal;}catch(RuntimeException unavailable){throw unavailable();}
        if(receipt==null)throw unavailable();
        receipt.verify(target,ingress,original.binding(),original.credentialDigest(),caller,authKeys,clock.instant());
        return receipt;
    }
    @Override public SalesReportFacts.Reply read(SalesReportScopeReceipt scope){
        outsideTransaction();
        verifyCurrent(scope);
        long second=clock.instant().getEpochSecond(),until=Math.min(second+5,scope.expiresAtEpochSecond());
        if(until<=second)throw new AuthzException(AuthzErrorCode.EXPIRED);
        var caller=proof(SalesReportScopeReceipt.LISTING,AuthzRpcOperation.READ_LISTING_SALES_FACTS,scope.digest(),second,until);
        final SalesReportFacts.Reply reply;
        try{reply=facts.read(scope,caller);}
        catch(AuthzException refusal){throw refusal;}catch(RuntimeException unavailable){throw unavailable();}
        // Listing 回包必须由独立可信服务公钥签过，并绑定本次 Auth 短票、来源水位与完整事实。
        verifyCurrent(scope);
        try{SalesReportFacts.verify(reply,scope,listingKeys,clock.instant());}
        catch(RuntimeException malformed){throw unavailable();}
        verifyCurrent(scope);
        // 当前正式报告必须具有真实已登记的自动刷新来源；排行并不是后台订阅。
        if((scope.target().scope()==SalesReportScopeReceipt.Scope.RANKING_STORE)!=(reply.projectionRef()==null))throw unavailable();
        return reply;
    }
    @Override public RegisteredRead readRegistered(String projectionRef,String scopeKey,String month){
        outsideTransaction();
        if(AuthzRequestScope.present())throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        long second=clock.instant().getEpochSecond(),until=second+5;
        // 只签已登记不透明引用，绝不缓存、复用或构造用户授权短票。
        var caller=proof(SalesReportScopeReceipt.LISTING,AuthzRpcOperation.READ_LISTING_SALES_REPORT_PROJECTION,
                SalesReportFacts.projectionRequestHash(projectionRef),second,until);
        final SalesReportFacts.Reply reply;
        try{reply=registered.read(projectionRef,caller);}
        catch(RuntimeException failure){throw unavailable();}
        try{SalesReportFacts.verifyRegistered(reply,projectionRef,scopeKey,month,caller,listingKeys,clock.instant());}
        catch(RuntimeException malformed){throw unavailable();}
        return new RegisteredRead(reply,until);
    }
    private void verifyCurrent(SalesReportScopeReceipt scope){
        if(scope==null)throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        var now=clock.instant();
        scope.verifyScope(scope.target(),authKeys,now);
        var ingress=AuthzRequestScope.requireCurrent();
        var original=AuthzRequestScope.requireOriginalIngress();
        SalesReportScopeReceipt.requireOriginal(scope.target(),ingress,original.binding(),original.credentialDigest(),now);
        AuthzRequestScope.requireOperation(scope.target().operation());
        if(!scope.requestHash().equals(SalesReportScopeReceipt.callerHash(scope.target(),ingress,original.binding()))
                ||scope.actor()!=AuthzRequestScope.actorId()||scope.permissionRevision()!=ingress.context().permissionRevision()
                ||scope.credentialEpoch()!=ingress.context().credentialEpoch())throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
    }
    private CallerProof proof(String audience,AuthzRpcOperation operation,String hash,long issued,long until){
        byte[] nonce=new byte[32];random.nextBytes(nonce);
        return AuthzSignature.sign(new CallerProof(SalesReportScopeReceipt.CALLER,audience,operation,UUID.randomUUID().toString(),
                hash,Base64.getUrlEncoder().withoutPadding().encodeToString(nonce),issued,until,AuthzContract.ALGORITHM,keyId,null),platformKey);
    }
    private static void outsideTransaction(){
        if(TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("销售报表远程取事实必须在报告写锁外");
    }
    private static AuthzException unavailable(){return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
}
