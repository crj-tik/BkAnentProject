package com.bkanent.listing.authorization;

import com.bkanent.common.authz.AuthAuthorizationRpcService;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.listing.config.ListingAuthorizationProperties;
import com.bkanent.listing.service.ListingTransferFirstDayStoreProvenance;
import java.nio.file.Path;
import java.time.Clock;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "listing.transfer-first-day-store", name = "enabled", havingValue = "true")
class ListingTransferFirstDayStoreConfiguration {
    @DubboReference(check = false, version = "1.0", group = "authorization", retries = 0, timeout = 2000,
                    parameters = {"serialization=fastjson2ctor"})
    private AuthAuthorizationRpcService auth;

    @Bean
    ListingTransferFirstDayStoreProvenance transferFirstDayStoreProvenance(JdbcTemplate jdbc, ListingAuthorizationProperties ingress,
            @Value("${listing.transfer-first-day-store.auth-key-id:listing-transfer-first-day-store}") String keyId,
            @Value("${listing.transfer-first-day-store.auth-private-key-file:}") String keyFile) {
        // 启用后缺可信入口或密钥拒绝启动，Auth 不可用也不能改走旧即时归属。
        if (!ingress.isEnabled() || keyFile.isBlank()) {
            throw new IllegalStateException("首次过户材料日来源缺少已验入口或专用密钥");
        }
        return new ListingTransferFirstDayStoreProvenance(jdbc,
                (target, original, digest, ingressProof, proof) -> auth.checkListingTransferFirstDayStore(target, original, digest, ingressProof, proof),
                keyId, ServiceIdentityCrypto.loadPrivateKey(Path.of(keyFile)), ingress.decodedAuthorityPublicKeys(), Clock.systemUTC());
    }
}
