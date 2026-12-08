package com.bkanent.marketing.campaign.xiaohongshu;

import com.bkanent.marketing.campaign.ApprovedPublicationContent;
import com.bkanent.marketing.campaign.PublicationLoginQrStore;
import com.bkanent.marketing.campaign.VerifiedPublicationPort;
import com.bkanent.marketing.draft.ReviewedImageArtifacts;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.ZoneId;

/** One operator-configured account and origin; real delivery requires a separate explicit switch. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "marketing.campaign.xiaohongshu.login", name = "enabled", havingValue = "true")
class XiaohongshuLoginConfiguration {
    @Bean
    @ConditionalOnProperty(prefix = "marketing.campaign.xiaohongshu.delivery", name = "enabled", havingValue = "true")
    VerifiedPublicationPort.Delivery xiaohongshuPublicationPort(XiaohongshuLoginTransport transport,
            ApprovedPublicationContent content, PublicationLoginQrStore codes, ReviewedImageArtifacts artifacts,
            @Value("${marketing.campaign.xiaohongshu.login.platform-id:}") String platformId,
            @Value("${marketing.campaign.xiaohongshu.delivery.endpoint-key:}") String endpointKey,
            @Value("${marketing.campaign.xiaohongshu.delivery.shared-staging:}") String sharedStaging) throws IOException {
        return new XiaohongshuPublicationPort(endpointKey, platformId, Path.of(sharedStaging), transport, content, codes, artifacts);
    }

    @Bean(destroyMethod = "close")
    XiaohongshuLoginTransport xiaohongshuLoginTransport(
            @Value("${marketing.campaign.xiaohongshu.login.origin:}") String origin,
            @Value("${marketing.campaign.xiaohongshu.login.platform-id:}") String platformId,
            @Value("${marketing.campaign.xiaohongshu.login.upstream-zone:}") String upstreamZone) {
        ZoneId zone;
        try {
            zone = ZoneId.of(upstreamZone);
        } catch (DateTimeException e) {
            throw new IllegalArgumentException("Invalid Xiaohongshu upstream time zone");
        }
        var exchange = new XiaohongshuHttpsExchange(origin);
        try {
            return new XiaohongshuLoginTransport(platformId, zone, Clock.systemUTC(), exchange);
        } catch (RuntimeException e) {
            exchange.close();
            throw e;
        }
    }
}
