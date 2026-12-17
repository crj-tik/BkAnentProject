package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.AuthAuthorizationRpcService;
import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.authz.CallerProof;
import com.bkanent.common.authz.MarketingHandoffParticipantRead;
import com.bkanent.common.authz.RequestBinding;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.marketing.config.MarketingAuthorizationProperties;
import java.nio.file.Path;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Clock;
import java.time.Instant;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(prefix="marketing.handoff.participants",name="enabled",havingValue="true")
class MarketingHandoffParticipantConfiguration {
    @DubboReference(check=false,version="1.0",group="authorization",retries=0,timeout=2000,parameters={"serialization=fastjson2ctor"})
    private AuthAuthorizationRpcService auth;

    @Bean
    MarketingHandoffParticipantCut handoffParticipantCut(JdbcTemplate jdbc,@Value("${marketing.handoff.participants.seal-not-before}") String start) {
        return new MarketingHandoffParticipantCut(jdbc,Clock.systemUTC(),Instant.parse(start));
    }

    @Bean
    LiveAuth handoffParticipantLiveAuth(MarketingAuthorizationProperties ingress,
            @Value("${marketing.handoff.participants.caller-key-id}") String caller,
            @Value("${marketing.handoff.participants.caller-private-key-file}") String file,
            @Value("${marketing.handoff.participants.auth-key-id}") String authId) {
        // 启用才读取独立签名密钥；未配可信 Gateway 和 Auth 边界不允许启动。
        if (!ingress.isEnabled() || caller==null || !caller.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,95}") || caller.equals(authId)
                || !ingress.getAuthorityPublicKeys().containsKey(authId) || file.isBlank())
            throw new IllegalStateException("本案只读入口缺少已验网关或专用 Auth 密钥");
        return new LiveAuth((request,original,digest,response,proof)->auth.checkMarketingHandoffParticipantRead(request,original,digest,response,proof),
                caller,ServiceIdentityCrypto.loadPrivateKey(Path.of(file)),authId,
                ServiceIdentityCrypto.decodePublicKey(ingress.getAuthorityPublicKeys().get(authId)));
    }
    @FunctionalInterface interface Check {
        MarketingHandoffParticipantRead.Receipt read(MarketingHandoffParticipantRead request,RequestBinding original,String digest,
                                                    AuthzResponse ingress,CallerProof proof);
    }
    record LiveAuth(Check invoke,String callerKeyId,PrivateKey callerKey,String authKeyId,PublicKey authKey) { }
}
