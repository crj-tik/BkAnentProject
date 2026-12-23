package com.bkanent.auth.config;

import org.apache.dubbo.config.spring.context.annotation.EnableDubbo;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration
@Profile("!" + AuthRoleCutoverProcess.PROFILE)
@EnableDubbo(scanBasePackages = "com.bkanent.auth")
public class AuthRpcRuntimeConfiguration {
}
