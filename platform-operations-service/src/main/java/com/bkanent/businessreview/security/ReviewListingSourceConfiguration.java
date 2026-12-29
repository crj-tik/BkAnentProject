package com.bkanent.businessreview.security;
import com.bkanent.common.authz.AuthAuthorizationRpcService;
import com.bkanent.common.rpc.ReviewListingSourceRpcService;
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

/** 与旧销售/原复盘委托隔离的当前只读source门禁，默认不装配。 */
@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(prefix="platform-operations.review.listing-source",name="enabled",havingValue="true")
class ReviewListingSourceConfiguration {
    @DubboReference(check=false,version="1.0",group="authorization",retries=0,timeout=1500,parameters={"serialization=fastjson2ctor"})
    private AuthAuthorizationRpcService auth;
    @DubboReference(check=false,version="1.0",group="review-listing-source",retries=0,timeout=1800,parameters={"serialization=fastjson2ctor"})
    private ReviewListingSourceRpcService listing;
    @Bean ReviewListingSourceAccess reviewListingSourceAccess(BusinessReviewAuthorizationProperties ingress,
            @Value("${platform-operations.review.listing-source.platform-key-id:}")String keyId,
            @Value("${platform-operations.review.listing-source.platform-private-key-file:}")String keyFile,
            @Value("${platform-operations.review.listing-source.listing-key-id:}")String listingKeyId,
            @Value("${platform-operations.review.listing-source.listing-public-key:}")String listingPublic){
        if(!ingress.isEnabled()||keyId.isBlank()||keyFile.isBlank()||listingKeyId.isBlank()||listingPublic.isBlank())
            throw new IllegalStateException("复盘Listing只读来源缺明确独立验签身份");
        var authority=ingress.getAuthorityPublicKeys().entrySet().stream().filter(x->!x.getValue().isBlank())
                .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey,x->ServiceIdentityCrypto.decodePublicKey(x.getValue())));
        return new ReviewListingSourceAccess(auth::checkReviewListingSourceScope,listing::read,authority,
                Map.of(listingKeyId,ServiceIdentityCrypto.decodePublicKey(listingPublic)),keyId,
                ServiceIdentityCrypto.loadPrivateKey(Path.of(keyFile)),Clock.systemUTC());
    }
}
