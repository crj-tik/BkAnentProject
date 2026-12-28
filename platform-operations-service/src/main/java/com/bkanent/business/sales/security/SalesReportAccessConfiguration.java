package com.bkanent.business.sales.security;

import com.bkanent.business.config.AnalyticsAuthorizationProperties;
import com.bkanent.common.authz.AuthAuthorizationRpcService;
import com.bkanent.common.rpc.ListingSalesFactsRpcService;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Map;
import java.util.stream.Collectors;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(prefix="platform-operations.sales",name="enabled",havingValue="true")
class SalesReportAccessConfiguration {
    @DubboReference(check=false,version="1.0",group="authorization",retries=0,timeout=2000,parameters={"serialization=fastjson2ctor"})
    private AuthAuthorizationRpcService auth;
    @DubboReference(check=false,version="1.0",group="sales-facts",retries=0,timeout=2500,parameters={"serialization=fastjson2ctor"})
    private ListingSalesFactsRpcService listing;

    @Bean
    SalesReportAccess salesReportAccess(AnalyticsAuthorizationProperties ingress,
            @Value("${platform-operations.sales.auth-key-id:platform-sales-report-current}")String keyId,
            @Value("${platform-operations.sales.auth-private-key-file:}")String keyFile,
            @Value("${platform-operations.sales.listing-key-id:listing-master-service-current}")String listingKeyId,
            @Value("${platform-operations.sales.listing-public-key:}")String listingPublicKey){
        // 独立专用Platform私钥及两受信服务公钥齐备才启用，不回退旧经营金额或模拟值。
        if(!ingress.isEnabled()||keyFile.isBlank()||listingPublicKey.isBlank())throw new IllegalStateException("销售报告缺少签名入口或跨域验签凭据");
        var authority=ingress.getAuthorityPublicKeys().entrySet().stream().filter(e->!e.getValue().isBlank())
                .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey,e->ServiceIdentityCrypto.decodePublicKey(e.getValue())));
        return new SalesReportAccessClient((t,b,d,a,p)->auth.checkSalesReportScope(t,b,d,a,p),(s,p)->listing.read(s,p), (r,p)->listing.refreshRegistered(r,p),
                keyId,ServiceIdentityCrypto.loadPrivateKey(Path.of(keyFile)),authority,
                Map.of(listingKeyId,ServiceIdentityCrypto.decodePublicKey(listingPublicKey)),Clock.systemUTC());
    }
}
