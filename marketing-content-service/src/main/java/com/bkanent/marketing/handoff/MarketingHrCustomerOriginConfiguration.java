package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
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
@ConditionalOnProperty(name={HrHandoffIngress.SWITCH,HrHandoffCustomerOriginRpc.SWITCH},havingValue="true")
class MarketingHrCustomerOriginConfiguration {
    private static final String P="handoff.hr-rehearsal.customer-origin.";
    @DubboReference(group=HrHandoffCustomerOriginRpc.GROUP,version=HrHandoffCustomerOriginRpc.VERSION,retries=0,
            timeout=1800,check=false,parameters={"serialization=fastjson2ctor"})
    private HrHandoffCustomerOriginRpc customer;
    @Bean
    MarketingHrCustomerOriginLookup marketingHrCustomerOriginLookup(JdbcTemplate jdbc,Environment env) {
        HandoffIsolatedAdminSupport.requireLoopback(env);
        return new MarketingHrCustomerOriginLookup(jdbc,customer,env.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class),
                env.getRequiredProperty(P+"marketing-key-id"),ServiceIdentityCrypto.loadPrivateKey(Path.of(env.getRequiredProperty(P+"marketing-private-key-file"))),
                env.getRequiredProperty(P+"customer-key-id"),ServiceIdentityCrypto.decodePublicKey(env.getRequiredProperty(P+"customer-public-key")),Clock.systemUTC());
    }
}
