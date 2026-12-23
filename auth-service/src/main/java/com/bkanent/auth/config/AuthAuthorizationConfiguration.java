package com.bkanent.auth.config;

import com.bkanent.auth.authorization.AuthorizationRepository;
import org.springframework.core.env.Environment;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

@Configuration
@EnableConfigurationProperties(AuthAuthorizationProperties.class)
public class AuthAuthorizationConfiguration {
    @Bean
    public AuthorizationRepository authorizationRepository(JdbcTemplate jdbc,
                                                            PlatformTransactionManager transactionManager,
                                                            AuthAuthorizationProperties properties,
                                                            Environment environment) {
        boolean maintenance = AuthRoleCutoverProcess.checkProcess(environment, properties.isEnabled());
        var repository = new AuthorizationRepository(jdbc, transactionManager,
                properties.isLibraryOrgIdentitiesEnabled(), !maintenance);
        repository.verifyStartupRolePolicy();
        return repository;
    }
}
