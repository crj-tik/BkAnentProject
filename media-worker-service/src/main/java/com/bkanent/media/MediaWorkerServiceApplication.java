package com.bkanent.media;

import com.bkanent.common.authz.AuthzRestExceptionHandler;
import org.apache.dubbo.config.spring.context.annotation.EnableDubbo;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.context.annotation.Import;

/**
 * 媒体内容生成 Worker 启动类。
 */
@EnableDubbo
@SpringBootApplication(exclude = DataSourceAutoConfiguration.class)
@Import(AuthzRestExceptionHandler.class)
public class MediaWorkerServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(MediaWorkerServiceApplication.class, args);
    }
}
