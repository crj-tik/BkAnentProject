package com.bkanent.marketing.a2a;

import com.bkanent.marketing.campaign.ApprovedPublicationContent;
import com.bkanent.marketing.campaign.LocalPublicationMqFixture;
import com.bkanent.marketing.campaign.VerifiedPublicationPort;
import com.bkanent.marketing.draft.ReviewedImageArtifacts;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Path;

@Configuration(proxyBeanMethods = false)
@Import(LocalJourneyMarketingFixture.class)
class LocalJourneyMarketingMqFixture {
    @Bean(initMethod = "start", destroyMethod = "shutdown")
    DefaultMQProducer journeyProducer(@Qualifier("rehearsalWork") Path work) throws Exception {
        return LocalPublicationMqFixture.producer(work);
    }

    @Bean
    @Primary
    VerifiedPublicationPort.Queue journeyQueue(DefaultMQProducer producer, JdbcTemplate jdbc,
            ApprovedPublicationContent approved, @Qualifier("journeyArtifacts") ReviewedImageArtifacts artifacts,
            ObjectMapper json, @Qualifier("rehearsalWork") Path work, @Qualifier("rehearsalRoot") Path root,
            @Qualifier("verifiedPublicationPort") VerifiedPublicationPort simulatedChannel) throws Exception {
        // 旧渠道只初始化前置迁移和测试用权，发布改走真实队列，仍校验本次审批冻结的图版。
        return LocalPublicationMqFixture.queue(producer, jdbc, approved, artifacts, json, work, root);
    }
}
