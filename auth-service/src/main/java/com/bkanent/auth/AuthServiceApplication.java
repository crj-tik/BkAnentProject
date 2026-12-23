package com.bkanent.auth;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * AuthServiceApplication 启动类。
 */
@MapperScan("com.bkanent.auth.mapper")
@SpringBootApplication
public class AuthServiceApplication {

    public static void main(String[] args) {
        var context = SpringApplication.run(AuthServiceApplication.class, args);
        if (context.getEnvironment().acceptsProfiles(
                org.springframework.core.env.Profiles.of(com.bkanent.auth.config.AuthRoleCutoverProcess.PROFILE))) {
            context.close();
        }
    }
}


