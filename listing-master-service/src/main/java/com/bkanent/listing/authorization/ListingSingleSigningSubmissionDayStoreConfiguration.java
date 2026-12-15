package com.bkanent.listing.authorization;

import com.bkanent.common.authz.AuthAuthorizationRpcService;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.listing.config.ListingAuthorizationProperties;
import com.bkanent.listing.service.ListingSingleSigningSubmissionDayStoreProvenance;
import java.nio.file.Path;
import java.time.Clock;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "listing.single-signing-submission-day-store", name = "enabled", havingValue = "true")
class ListingSingleSigningSubmissionDayStoreConfiguration {
    @DubboReference(check = false, version = "1.0", group = "authorization", retries = 0, timeout = 2000,
                    parameters = {"serialization=fastjson2ctor"})
    private AuthAuthorizationRpcService auth;

    @Bean
    ListingSingleSigningSubmissionDayStoreProvenance singleSigningSubmissionDayStoreProvenance(JdbcTemplate jdbc, ListingAuthorizationProperties ingress,
            @Value("${listing.single-signing-submission-day-store.auth-key-id:listing-single-signing-submission-day-store}") String keyId,
            @Value("${listing.single-signing-submission-day-store.auth-private-key-file:}") String keyFile) {
        // 启用后缺可信入口或密钥拒绝启动，Auth 不可用也不能改走旧即时归属。
        if (!ingress.isEnabled() || keyFile.isBlank()) {
            throw new IllegalStateException("单经纪正式签约日来源缺少已验入口或专用密钥");
        }
        return new ListingSingleSigningSubmissionDayStoreProvenance(jdbc,
                (target, original, digest, ingressProof, proof) -> auth.checkListingSingleSigningSubmissionDayStore(target, original, digest, ingressProof, proof),
                keyId, ServiceIdentityCrypto.loadPrivateKey(Path.of(keyFile)), ingress.decodedAuthorityPublicKeys(), Clock.systemUTC());
    }
}
