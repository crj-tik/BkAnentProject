package com.bkanent.media.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * 媒体 Worker 配置类。
 */
@Configuration
@EnableConfigurationProperties({MediaRocketMqProperties.class, MediaMinioProperties.class,
        MediaTaskProperties.class, MediaIntegrationProperties.class})
public class MediaConfiguration {

    private final MediaIntegrationProperties integrationProperties;
    private final MediaAuthorizationProperties authorizationProperties;

    public MediaConfiguration(MediaIntegrationProperties integrationProperties,
                              MediaAuthorizationProperties authorizationProperties) {
        this.integrationProperties = integrationProperties;
        this.authorizationProperties = authorizationProperties;
    }

    @jakarta.annotation.PostConstruct
    public void validateIntegrationMode() {
        authorizationProperties.validateEnabledConfiguration();
        // 模拟与真实客户端必须互斥，未知模式不能悄悄回落到模拟生成。
        if (!integrationProperties.isLocalMode() && !"real".equalsIgnoreCase(integrationProperties.getMode())) {
            throw new IllegalStateException("media.integration.mode must be explicitly set to local or real");
        }
    }
}
