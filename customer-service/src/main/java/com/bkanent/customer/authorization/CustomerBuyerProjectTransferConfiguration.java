package com.bkanent.customer.authorization;

import com.bkanent.common.authz.AuthAuthorizationRpcService;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.customer.config.CustomerAuthorizationProperties;
import com.bkanent.customer.service.CustomerBuyerProjectTransferAuthority;
import java.nio.file.Path;
import java.time.Clock;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(prefix="customer.buyer-project-transfer",name="enabled",havingValue="true")
class CustomerBuyerProjectTransferConfiguration {
    @DubboReference(check=false,version="1.0",group="authorization",retries=0,timeout=2000,
            parameters={"serialization=fastjson2ctor"})
    private AuthAuthorizationRpcService auth;

    @Bean
    CustomerBuyerProjectTransferAuthority buyerProjectTransferAuthority(CustomerAuthorizationProperties ingress,
            @Value("${customer.buyer-project-transfer.auth-key-id:customer-buyer-project-transfer}") String keyId,
            @Value("${customer.buyer-project-transfer.auth-private-key-file:}") String keyFile) {
        if(!ingress.isEnabled()||keyFile.isBlank())throw new IllegalStateException("独立项目转交必须使用原签名入口和专用目标核验密钥");
        return new CustomerBuyerProjectTransferAuthority((target,original,digest,authorization,proof)->
                auth.checkCustomerBuyerProjectTransferTarget(target,original,digest,authorization,proof),keyId,
                ServiceIdentityCrypto.loadPrivateKey(Path.of(keyFile)),
                ingress.getAuthorityPublicKeys().entrySet().stream().collect(java.util.stream.Collectors.toUnmodifiableMap(
                        java.util.Map.Entry::getKey,entry->ServiceIdentityCrypto.decodePublicKey(entry.getValue()))),Clock.systemUTC());
    }
}
