package com.bkanent.businessreview.security;
import com.bkanent.businessreview.service.ReviewApplicationService;
import com.bkanent.common.authz.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Map;
import java.util.stream.Collectors;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 隔离联验开关默认关闭。明确独立服务身份与Auth受限技术操作ACL，原HTTP配置不继承。 */
@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(prefix="platform-operations.review.scoped-delegation",name="enabled",havingValue="true")
class ScopedReviewDelegationConfiguration {
    @DubboReference(check=false,version="1.0",group="authorization",retries=0,timeout=2000,parameters={"serialization=fastjson2ctor"})
    private AuthAuthorizationRpcService auth;
    @Bean
    ScopedReviewDelegationExecutor scopedReviewDelegationExecutor(BusinessReviewAuthorizationProperties ingress,ReviewApplicationService reviews,ObjectMapper mapper,
        @Value("${platform-operations.review.scoped-delegation.agent-key-id:}")String agentKeyId,
        @Value("${platform-operations.review.scoped-delegation.agent-public-key:}")String agentPublicKey,
        @Value("${platform-operations.review.scoped-delegation.auth-key-id:}")String keyId,
        @Value("${platform-operations.review.scoped-delegation.auth-private-key-file:}")String keyFile){
        if(!ingress.isEnabled()||agentKeyId.isBlank()||agentPublicKey.isBlank()||keyId.isBlank()||keyFile.isBlank())
            throw new IllegalStateException("复盘委托未配置独立服务签名及Auth验签根");
        var authority=ingress.getAuthorityPublicKeys().entrySet().stream().filter(e->!e.getValue().isBlank())
                .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey,e->ServiceIdentityCrypto.decodePublicKey(e.getValue())));
        return new ScopedReviewDelegationExecutor(auth::checkScopedReviewDelegation,authority,Map.of(agentKeyId,ServiceIdentityCrypto.decodePublicKey(agentPublicKey)),
                keyId,ServiceIdentityCrypto.loadPrivateKey(Path.of(keyFile)),reviews,mapper,Clock.systemUTC());
    }
}
