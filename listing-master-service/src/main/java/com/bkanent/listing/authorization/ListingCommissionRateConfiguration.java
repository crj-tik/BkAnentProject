package com.bkanent.listing.authorization;

import com.bkanent.common.authz.AuthAuthorizationRpcService;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.listing.config.ListingAuthorizationProperties;
import com.bkanent.listing.service.ListingCommissionRateAuthClient;
import com.bkanent.listing.service.ListingCommissionRateAuthority;
import java.nio.file.Path;
import java.time.Clock;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(prefix="listing.commission",name="freeze-enabled",havingValue="true")
@org.springframework.boot.autoconfigure.condition.ConditionalOnExpression("!'${listing.commission.rate.auth-private-key-file:}'.isEmpty()")
class ListingCommissionRateConfiguration {
    @DubboReference(check=false,version="1.0",group="authorization",retries=0,timeout=2000,
            parameters={"serialization=fastjson2ctor"})
    private AuthAuthorizationRpcService auth;

    @Bean
    ListingCommissionRateAuthority listingCommissionRateAuthority(ListingAuthorizationProperties ingress,
            @Value("${listing.commission.rate.auth-key-id:listing-commission-rate-current}")String keyId,
            @Value("${listing.commission.rate.auth-private-key-file:}")String keyFile) {
        // 缺专用服务凭证或签名入口时拒绝启用；不借用之前的签约、历史实看或推广凭证。
        if(!ingress.isEnabled()||keyFile.isBlank())throw new IllegalStateException("佣金费率范围缺少可信入口或专用服务密钥");
        return new ListingCommissionRateAuthClient((t,o,d,a,p)->auth.checkListingCommissionRateStore(t,o,d,a,p),
                keyId,ServiceIdentityCrypto.loadPrivateKey(Path.of(keyFile)),ingress.decodedAuthorityPublicKeys(),Clock.systemUTC());
    }
}
