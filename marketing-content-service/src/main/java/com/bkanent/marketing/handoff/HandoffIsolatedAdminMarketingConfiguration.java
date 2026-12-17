package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.marketing.config.MarketingAuthorizationProperties;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import org.apache.dubbo.config.annotation.DubboReference;
import org.apache.dubbo.config.spring.ServiceBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;

@Configuration(proxyBeanMethods=false)
@Profile(HandoffIsolatedAdminSupport.PROFILE)
@ConditionalOnProperty(prefix="handoff.rehearsal",name="administrator-enabled",havingValue="true")
class HandoffIsolatedAdminMarketingConfiguration {
    @DubboReference(group=HandoffIsolatedAdminAuthRpc.GROUP,version=HandoffIsolatedAdminAuthRpc.VERSION,check=false,
            retries=0,timeout=2200,parameters={"serialization=fastjson2ctor"})
    private HandoffIsolatedAdminAuthRpc auth;
    @DubboReference(group=HandoffIsolatedAdminAuthRpc.GROUP,version=HandoffIsolatedAdminAuthRpc.VERSION,check=false,
            retries=0,timeout=4200,parameters={"serialization=fastjson2ctor"})
    private HandoffIsolatedFirstViewCustomerRpc customer;

    @Bean
    HandoffIsolatedAdminWorkflow handoffIsolatedWorkflow(JdbcTemplate jdbc,MarketingAuthorizationProperties ingress,Environment env) {
        HandoffIsolatedAdminSupport.requireLoopback(env);
        var trust=new MarketingHandoffFirstView.Trust(load(env,"marketing"),load(env,"auth"),load(env,"customer"));
        if (!ingress.isEnabled() || !ingress.getAuthorityPublicKeys().containsKey(trust.auth().id())
                || !trust.auth().key().equals(ServiceIdentityCrypto.decodePublicKey(ingress.getAuthorityPublicKeys().get(trust.auth().id()))))
            throw new IllegalStateException("隔离登记须使用确切网关信任根");
        var key=ServiceIdentityCrypto.loadPrivateKey(Path.of(env.getRequiredProperty("handoff.rehearsal.marketing-private-key-file")));
        var start=Instant.parse(env.getRequiredProperty("handoff.rehearsal.activation"));
        return new HandoffIsolatedAdminWorkflow(jdbc,Clock.systemUTC(),start,trust,key,auth,customer,
                env.getProperty("handoff.rehearsal.private-images-enabled",Boolean.class,false));
    }

    @Bean
    ServiceBean<HandoffIsolatedFirstViewMarketingRpc> handoffIsolatedFirstViewMarketing(HandoffIsolatedAdminWorkflow workflow,ApplicationContext ctx) {
        var service=new ServiceBean<HandoffIsolatedFirstViewMarketingRpc>(ctx);
        service.setInterface(HandoffIsolatedFirstViewMarketingRpc.class); service.setRef(workflow::live);
        service.setGroup(HandoffIsolatedAdminAuthRpc.GROUP); service.setVersion(HandoffIsolatedAdminAuthRpc.VERSION);
        service.setRegister(false); service.setSerialization("fastjson2ctor"); service.setPreferSerialization("fastjson2ctor");
        return service;
    }
    private static MarketingHandoffFirstView.Key load(Environment env,String role) {
        var base="handoff.rehearsal."+role;
        return new MarketingHandoffFirstView.Key(env.getRequiredProperty(base+"-key-id"),
                ServiceIdentityCrypto.decodePublicKey(env.getRequiredProperty(base+"-public-key")));
    }
}
