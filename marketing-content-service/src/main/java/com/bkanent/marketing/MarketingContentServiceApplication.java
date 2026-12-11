package com.bkanent.marketing;

import com.bkanent.common.authz.AuthzRestExceptionHandler;
import com.bkanent.marketing.campaign.CampaignRuntimeProperties;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * MarketingContentServiceApplication 启动类。
 */
@MapperScan("com.bkanent.marketing.mapper")
@SpringBootApplication
@Import(AuthzRestExceptionHandler.class)
@EnableConfigurationProperties(CampaignRuntimeProperties.class)
@EnableScheduling
public class MarketingContentServiceApplication {

    public static void main(String[] args) {
        var app = new SpringApplication(MarketingContentServiceApplication.class);
        // 与 Auth 接收预算对齐；仅调整应用默认值，部署可覆盖，验签与权限规则不变。
        app.setDefaultProperties(java.util.Map.of("server.max-http-request-header-size", "64KB"));
        app.run(args);
    }
}


