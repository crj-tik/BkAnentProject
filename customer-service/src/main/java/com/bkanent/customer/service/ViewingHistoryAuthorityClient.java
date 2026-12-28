package com.bkanent.customer.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.customer.config.CustomerAuthorizationProperties;
import java.nio.file.Path;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Configuration(proxyBeanMethods=false)
@Profile(ViewingHistoryReviewProof.PROFILE)
@ConditionalOnProperty(prefix="customer.viewing-history.rehearsal",name="enabled",havingValue="true")
class ViewingHistoryAuthorityClientConfiguration {
    @DubboReference(group=ViewingHistoryReviewProof.GROUP,version="1.0",check=false,retries=0,timeout=2000,
            url="${customer.viewing-history.rehearsal.auth-url}",parameters={"serialization=fastjson2ctor"})
    private ViewingHistoryReviewProof.Rpc rpc;

    @Bean
    ViewingHistoryAuthorityClient historyAuthority(CustomerAuthorizationProperties properties,Environment env) {
        HandoffIsolatedAdminSupport.requireLoopback(env);
        String prefix="customer.viewing-history.rehearsal.";
        String url=env.getRequiredProperty(prefix+"auth-url");
        if (!url.matches("dubbo://(?:127\\.0\\.0\\.1|\\[::1\\]):[1-9][0-9]{0,4}") || !properties.isEnabled())
            throw new IllegalStateException("历史实看隔离只允许实际回环 Auth 和验签入口");
        return new ViewingHistoryAuthorityClient((r,p)->rpc.verify(r,p),env.getRequiredProperty(prefix+"caller-key-id"),
                ServiceIdentityCrypto.loadPrivateKey(Path.of(env.getRequiredProperty(prefix+"caller-private-key-file"))),
                properties.getAuthorityPublicKeys().entrySet().stream().collect(Collectors.toUnmodifiableMap(
                        Map.Entry::getKey,e->ServiceIdentityCrypto.decodePublicKey(e.getValue()))),Clock.systemUTC());
    }
}

/** 正式调用采用既有 Auth authorization RPC，不复用回环指定用户的隔离地址。 */
@Configuration(proxyBeanMethods=false)
@Profile("!viewing-history-rehearsal")
@ConditionalOnProperty(prefix="customer.viewing-history",name="enabled",havingValue="true")
class ViewingHistoryLiveAuthorityConfiguration {
    @DubboReference(group="authorization",version="1.0",check=false,retries=0,timeout=2000,
            parameters={"serialization=fastjson2ctor"})
    private AuthAuthorizationRpcService rpc;

    @Bean
    ViewingHistoryAuthorityClient liveHistoryAuthority(CustomerAuthorizationProperties properties,Environment env) {
        String prefix="customer.viewing-history.";
        if(!properties.isEnabled())throw new IllegalStateException("正式历史实看必须由已启用的签名入口办理");
        return new ViewingHistoryAuthorityClient((r,p)->rpc.checkCustomerViewingHistory(r,p),
                env.getRequiredProperty(prefix+"caller-key-id"),
                ServiceIdentityCrypto.loadPrivateKey(Path.of(env.getRequiredProperty(prefix+"caller-private-key-file"))),
                properties.getAuthorityPublicKeys().entrySet().stream().collect(Collectors.toUnmodifiableMap(
                        Map.Entry::getKey,e->ServiceIdentityCrypto.decodePublicKey(e.getValue()))),Clock.systemUTC());
    }
}

final class ViewingHistoryAuthorityClient {
    private final ViewingHistoryReviewProof.Rpc rpc;
    private final String id;
    private final PrivateKey key;
    private final Map<String,PublicKey> authority;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();
    ViewingHistoryAuthorityClient(ViewingHistoryReviewProof.Rpc rpc,String id,PrivateKey key,Map<String,PublicKey> authority,Clock clock) {
        this.rpc=rpc;this.id=id;this.key=key;this.authority=Map.copyOf(authority);this.clock=clock;
        if (this.authority.isEmpty()) throw new IllegalArgumentException("历史实看缺少 Auth 验签根");
    }
    Prepared verify(ViewingHistoryReviewProof.Target target) {
        if(TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("Auth 核实须在 Customer 写锁外");
        var original=AuthzRequestScope.requireOriginalIngress();
        var ingress=AuthzRequestScope.requireCurrent();
        var request=new ViewingHistoryReviewProof.Request(target,ingress,original.binding(),original.credentialDigest());
        var now=clock.instant(); request.requireOriginal(now);
        long second=now.getEpochSecond(), exp=Math.min(second+5,Math.min(original.binding().expiresAtEpochSecond(),
                AuthzDeadlines.effectiveDeadline(ingress.context(),ingress.snapshot(),ingress.freshness())));
        if(exp<=second) throw new AuthzException(AuthzErrorCode.EXPIRED);
        byte[] nonce=new byte[32]; random.nextBytes(nonce);
        var caller=AuthzSignature.sign(new CallerProof(ViewingHistoryReviewProof.APP,"auth-service",
                target.rpcOperation(),UUID.randomUUID().toString(),request.hash(),
                Base64.getUrlEncoder().withoutPadding().encodeToString(nonce),second,exp,AuthzContract.ALGORITHM,id,null),key);
        final ViewingHistoryReviewProof.Receipt receipt;
        try { receipt=rpc.verify(request,caller); }
        catch(AuthzException denied){ throw denied; }
        catch(RuntimeException unavailable){ throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE); }
        if(receipt==null) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        var verified=new Prepared(request,caller,receipt);
        return finish(verified);
    }
    Prepared finish(Prepared verified) {
        AuthzRequestScope.requireOperation(verified.request().target().operation());
        verified.receipt().require(verified.request(),verified.caller(),authority,clock.instant());
        return verified;
    }
    record Prepared(ViewingHistoryReviewProof.Request request,CallerProof caller,ViewingHistoryReviewProof.Receipt receipt) { }
}
