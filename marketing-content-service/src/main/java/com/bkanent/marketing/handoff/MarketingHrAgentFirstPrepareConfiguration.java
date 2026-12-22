package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.time.Clock;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;

@Configuration(proxyBeanMethods=false)
@Profile(HrHandoffIngress.PROFILE)
@ConditionalOnProperty(name={HrHandoffIngress.SWITCH,HrHandoffAgentPrepareRpc.SWITCH},havingValue="true")
class MarketingHrAgentFirstPrepareConfiguration {
    private static final String P="handoff.hr-rehearsal.agent-first-prepare.";
    @DubboReference(group=HrHandoffAgentPrepareRpc.GROUP,version=HrHandoffAgentPrepareRpc.VERSION,retries=0,
                    timeout=2000,check=false,parameters={"serialization=fastjson2ctor"})
    private HrHandoffAgentPrepareRpc agent;
    @Bean
    MarketingHrAgentFirstPrepareLookup marketingHrAgentFirstPrepareLookup(JdbcTemplate jdbc,ObjectMapper json,Environment env) {
        HandoffIsolatedAdminSupport.requireLoopback(env);
        return new MarketingHrAgentFirstPrepareLookup(jdbc,json,env.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class),agent,
                env.getRequiredProperty(P+"marketing-key-id"),ServiceIdentityCrypto.loadPrivateKey(Path.of(env.getRequiredProperty(P+"marketing-private-key-file"))),
                env.getRequiredProperty(P+"agent-key-id"),ServiceIdentityCrypto.decodePublicKey(env.getRequiredProperty(P+"agent-public-key")),Clock.systemUTC(),
                env.getProperty("handoff.hr-rehearsal.agent-original-click-enabled",Boolean.class,false));
    }
}
