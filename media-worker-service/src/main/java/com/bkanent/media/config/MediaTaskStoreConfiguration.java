package com.bkanent.media.config;

import com.bkanent.media.service.MediaTaskStoreService;
import com.bkanent.media.service.impl.JdbcMediaTaskStoreService;
import com.bkanent.media.service.impl.MediaTaskStoreServiceImpl;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

@Configuration(proxyBeanMethods = false)
public class MediaTaskStoreConfiguration {
    @Bean
    @ConditionalOnProperty(name = "media.task-store.mode", havingValue = "legacy-memory", matchIfMissing = true)
    MediaTaskStoreService legacyMediaTaskStore() {
        // Old, unbound tasks keep the legacy mode. A bound batch may never use it at runtime.
        return new MediaTaskStoreServiceImpl(Clock.systemDefaultZone(), false);
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "media.task-store.mode", havingValue = "jdbc")
    HikariDataSource mediaTaskDataSource(@Value("${media.task-store.jdbc-url:}") String url,
                                       @Value("${media.task-store.username:}") String username,
                                       @Value("${media.task-store.password:}") String password) {
        if (!url.startsWith("jdbc:mysql:") || username.isBlank() || password.isBlank()) {
            throw new IllegalStateException("The media task store requires explicit MySQL connection configuration");
        }
        var config = new HikariConfig();
        config.setPoolName("media-task-ledger");
        config.setJdbcUrl(url);
        config.setUsername(username);
        config.setPassword(password);
        config.setMaximumPoolSize(8);
        return new HikariDataSource(config);
    }

    @Bean
    @ConditionalOnProperty(name = "media.task-store.mode", havingValue = "jdbc")
    MediaTaskStoreService durableMediaTaskStore(@Qualifier("mediaTaskDataSource") HikariDataSource dataSource) {
        return new JdbcMediaTaskStoreService(dataSource);
    }
}
