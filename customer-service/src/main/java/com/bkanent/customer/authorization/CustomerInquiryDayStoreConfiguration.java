package com.bkanent.customer.authorization;

import com.bkanent.common.authz.AuthAuthorizationRpcService;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.customer.config.CustomerAuthorizationProperties;
import com.bkanent.customer.service.CustomerInquiryDayStoreProvenance;
import java.nio.file.Path;
import java.time.Clock;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "customer.inquiry-day-store", name = "enabled", havingValue = "true")
class CustomerInquiryDayStoreConfiguration {
    @DubboReference(check = false, version = "1.0", group = "authorization", retries = 0, timeout = 2000,
                    parameters = {"serialization=fastjson2ctor"})
    private AuthAuthorizationRpcService auth;

    @Bean
    CustomerInquiryDayStoreProvenance inquiryDayStoreProvenance(JdbcTemplate jdbc, CustomerAuthorizationProperties ingress,
            org.springframework.transaction.PlatformTransactionManager tx,
            @Value("${customer.inquiry-day-store.auth-key-id:customer-inquiry-day-store}") String keyId,
            @Value("${customer.inquiry-day-store.auth-private-key-file:}") String keyFile) {
        // 启用后缺可信入口或密钥拒绝启动，Auth 不可用也不能改走旧即时归属。
        if (!ingress.isEnabled() || keyFile.isBlank()) {
            throw new IllegalStateException("新咨询日来源缺少已验入口或专用密钥");
        }
        return new CustomerInquiryDayStoreProvenance(jdbc,
                (target, original, digest, ingressProof, proof) -> auth.checkCustomerInquiryDayStore(target, original, digest, ingressProof, proof),
                keyId, ServiceIdentityCrypto.loadPrivateKey(Path.of(keyFile)), ingress.getAuthorityPublicKeys().entrySet().stream().collect(java.util.stream.Collectors.toUnmodifiableMap(
                        java.util.Map.Entry::getKey,entry->ServiceIdentityCrypto.decodePublicKey(entry.getValue()))), Clock.systemUTC(),tx);
    }
}
