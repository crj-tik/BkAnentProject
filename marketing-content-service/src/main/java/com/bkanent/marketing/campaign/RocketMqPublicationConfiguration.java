package com.bkanent.marketing.campaign;

import com.bkanent.marketing.draft.ReviewedImageArtifacts;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "marketing.campaign.publication-mq", name = "enabled", havingValue = "true")
class RocketMqPublicationConfiguration {
    @Bean(initMethod = "start", destroyMethod = "shutdown")
    DefaultMQProducer publicationMqProducer(
            @Value("${marketing.campaign.publication-mq.namesrv-address:${ROCKETMQ_NAME_SERVER:}}") String namesrv,
            @Value("${marketing.campaign.publication-mq.producer-group:bk-marketing-publication}") String group) {
        if (namesrv.isBlank()) throw new IllegalArgumentException("Publication MQ nameserver is required");
        var producer = new DefaultMQProducer(group);
        producer.setNamesrvAddr(namesrv);
        // 不把回执丢失变成 SDK 的第二次发送；同一次业务意图仅由已提交的占用记录管理。
        producer.setRetryTimesWhenSendFailed(0);
        producer.setRetryAnotherBrokerWhenNotStoreOK(false);
        producer.setVipChannelEnabled(false);
        return producer;
    }

    @Bean
    CasePublicationQueueWorkflow.RightsVerifier registeredCaseRightsVerifier(DepartmentPublicationAuthority authority) {
        return authority::verifyRegisteredCaseRights;
    }

    @Bean
    RocketMqPublicationQueue rocketMqPublicationQueue(DefaultMQProducer publicationMqProducer,
            ApprovedPublicationContent approved, ReviewedImageArtifacts artifacts, ObjectMapper json,
            @Value("${marketing.campaign.publication-mq.topic:bk-marketing-publication-request}") String topic) {
        return new RocketMqPublicationQueue(approved, artifacts, json, Clock.systemUTC(), topic, publicationMqProducer::send);
    }
}
