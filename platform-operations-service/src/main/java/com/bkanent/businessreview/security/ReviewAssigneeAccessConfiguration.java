package com.bkanent.businessreview.security;

import com.bkanent.common.authz.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods=false)
class ReviewAssigneeAccessConfiguration {
    @Configuration(proxyBeanMethods=false)
    @ConditionalOnProperty(prefix="platform-operations.review.assignees",name="enabled",havingValue="true")
    static class Enabled {
        @DubboReference(check=false,version="1.0",group="authorization",retries=0,timeout=2000,parameters={"serialization=fastjson2ctor"})
        private AuthAuthorizationRpcService auth;
        @Bean
        ReviewAssigneePort reviewAssigneePort(BusinessReviewAuthorizationProperties ingress,
                @Value("${platform-operations.review.assignees.auth-key-id:platform-review-assignees-current}")String keyId,
                @Value("${platform-operations.review.assignees.auth-private-key-file:}")String keyFile){
            if(!ingress.isEnabled()||keyFile.isBlank())throw new IllegalStateException("复盘负责人缺独立Auth签名入口或服务密钥");
            var authority=ingress.getAuthorityPublicKeys().entrySet().stream().filter(e->!e.getValue().isBlank())
                    .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey,e->ServiceIdentityCrypto.decodePublicKey(e.getValue())));
            return new ReviewAssigneeAccessClient((op,b,d,a,p)->auth.checkReviewAssigneeScope(op,b,d,a,p),keyId,
                    ServiceIdentityCrypto.loadPrivateKey(Path.of(keyFile)),authority,Clock.systemUTC());
        }
    }
    @Bean
    @ConditionalOnProperty(prefix="platform-operations.review.assignees",name="enabled",havingValue="false",matchIfMissing=true)
    ReviewAssigneePort disabledReviewAssigneePort(){
        // 未具备真实受权来源时显式不可用，不能回落到假名单或只相信原计划负责人。
        return new ReviewAssigneePort(){
            @Override public List<Member> candidates(TrustedStoreScopePort.StoreScope scope,String operation){throw unavailable();}
            @Override public long requireMembersUntil(TrustedStoreScopePort.StoreScope scope,String operation,Set<Long> members){throw unavailable();}
        };
    }
    private static AuthzException unavailable(){return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
}
