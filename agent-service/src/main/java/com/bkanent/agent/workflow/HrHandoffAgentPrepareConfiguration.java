package com.bkanent.agent.workflow;

import com.bkanent.common.authz.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.time.Clock;
import org.apache.dubbo.config.spring.ServiceBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;

@Configuration(proxyBeanMethods=false)
@Profile(HrHandoffIngress.PROFILE)
@ConditionalOnProperty(name=HrHandoffAgentPrepareRpc.SWITCH,havingValue="true")
class HrHandoffAgentPrepareConfiguration {
    private static final String P="handoff.hr-rehearsal.agent-first-prepare.";
    @Bean
    ServiceBean<HrHandoffAgentPrepareRpc> hrHandoffAgentPrepare(JdbcTemplate jdbc,ObjectMapper json,Environment env,ApplicationContext context) {
        HandoffIsolatedAdminSupport.requireLoopback(env);
        var reader=new HrHandoffAgentPrepareReader(jdbc,json,env.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class),Clock.systemUTC(),
                env.getRequiredProperty(P+"marketing-key-id"),ServiceIdentityCrypto.decodePublicKey(env.getRequiredProperty(P+"marketing-public-key")),
                env.getRequiredProperty(P+"agent-key-id"),ServiceIdentityCrypto.loadPrivateKey(Path.of(env.getRequiredProperty(P+"agent-private-key-file"))),
                env.getProperty("handoff.hr-rehearsal.agent-original-click-enabled",Boolean.class,false));
        var service=new ServiceBean<HrHandoffAgentPrepareRpc>(context);
        service.setInterface(HrHandoffAgentPrepareRpc.class); service.setRef(reader); service.setRegister(false);
        service.setGroup(HrHandoffAgentPrepareRpc.GROUP); service.setVersion(HrHandoffAgentPrepareRpc.VERSION);
        service.setSerialization("fastjson2ctor"); service.setPreferSerialization("fastjson2ctor"); return service;
    }
}
