package com.bkanent.marketing.campaign;

import com.bkanent.marketing.a2a.LocalPublicationMarketingFixture;
import com.bkanent.marketing.draft.ReviewedImageArtifacts;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@Configuration(proxyBeanMethods = false)
@Import(LocalPublicationMarketingFixture.class)
public class LocalPublicationMqFixture {
    @Bean(initMethod = "start", destroyMethod = "shutdown")
    DefaultMQProducer rehearsalProducer(@Qualifier("rehearsalWork") Path work) throws Exception {
        return producer(work);
    }

    public static DefaultMQProducer producer(Path work) throws Exception {
        String namesrv = Files.readString(work.getParent().resolve("mq-namesrv"));
        if (!namesrv.matches("127[.]0[.]0[.]1:[0-9]{4,5}")) throw new IllegalArgumentException("需使用隔离回环 MQ");
        return new RocketMqPublicationConfiguration().publicationMqProducer(namesrv, "local-mkt-" + UUID.randomUUID());
    }

    @Bean
    @Primary
    VerifiedPublicationPort.Queue rehearsalQueue(DefaultMQProducer rehearsalProducer, JdbcTemplate jdbc,
            ApprovedPublicationContent approved, ObjectMapper json, @Qualifier("rehearsalWork") Path work,
            @Qualifier("rehearsalRoot") Path root, @Qualifier("fixturePublicationChannel") VerifiedPublicationPort.Delivery prepared) throws Exception {
        // 合成审核产物替代对象存储；签名入口、批准表、权限检查、MQ 客户端及代理均为实跑。
        var artifacts = mock(ReviewedImageArtifacts.class);
        when(artifacts.matchesManifest(anyString(), anyLong(), any())).thenReturn(true);
        when(artifacts.isCurrent(any())).thenReturn(true);
        when(artifacts.verifiedRenderedHashes(anyString(), anyLong(), any())).thenAnswer(invocation -> {
            com.fasterxml.jackson.databind.JsonNode draft = invocation.getArgument(2);
            return java.util.Collections.nCopies(draft.path("assetRefs").size(), "c".repeat(64));
        });
        return queue(rehearsalProducer, jdbc, approved, artifacts, json, work, root);
    }

    public static VerifiedPublicationPort.Queue queueForLabelTest(DefaultMQProducer producer, ApprovedPublicationContent approved,
            ReviewedImageArtifacts artifacts, ObjectMapper json, String topic) {
        if (!topic.matches("bk-marketing-publication-it-[A-Za-z0-9_-]{1,65}")) throw new IllegalArgumentException("需使用隔离测试主题");
        return new RocketMqPublicationQueue(approved, artifacts, json, Clock.systemUTC(), topic, producer::send);
    }

    public static VerifiedPublicationPort.Queue queue(DefaultMQProducer producer, JdbcTemplate jdbc,
            ApprovedPublicationContent approved, ReviewedImageArtifacts artifacts, ObjectMapper json, Path work, Path root)
            throws Exception {
        if (!Files.isRegularFile(work.getParent().resolve("native-prepare-fixture"))) {
            new ResourceDatabasePopulator(new FileSystemResource(root.resolve("sql/migrations/20261211_marketing_publication_mq.sql")))
                    .execute(jdbc.getDataSource());
        }
        String topic = Files.readString(work.getParent().resolve("mq-topic"));
        if (!topic.matches("bk-marketing-publication-it-[A-Za-z0-9_-]{1,65}")) throw new IllegalArgumentException("需使用隔离测试主题");
        boolean loseAck = Files.isRegularFile(work.getParent().resolve("mq-drop-ack"));
        return new RocketMqPublicationQueue(approved, artifacts, json, Clock.systemUTC(), topic, (message, timeout) -> {
            var accepted = producer.send(message, timeout);
            // 仅隔离联验：真实 Broker 已收件，在适配器拿到成功回执前模拟响应丢失。
            if (loseAck && accepted != null && accepted.getSendStatus() == org.apache.rocketmq.client.producer.SendStatus.SEND_OK) {
                Files.writeString(work.resolve("discarded-broker-ack-key"), message.getKeys(),
                        java.nio.file.StandardOpenOption.CREATE_NEW);
                throw new java.net.SocketTimeoutException("隔离联验丢失 Broker 回执");
            }
            return accepted;
        });
    }
}
