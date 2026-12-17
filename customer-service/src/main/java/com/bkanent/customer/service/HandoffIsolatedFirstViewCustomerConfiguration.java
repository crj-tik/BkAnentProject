package com.bkanent.customer.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.nio.file.Path;
import java.time.Clock;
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
class HandoffIsolatedFirstViewCustomerConfiguration {
    @DubboReference(group=HandoffIsolatedAdminAuthRpc.GROUP,version=HandoffIsolatedAdminAuthRpc.VERSION,check=false,
            retries=0,timeout=2200,parameters={"serialization=fastjson2ctor"})
    private HandoffIsolatedFirstViewMarketingRpc marketing;

    @Bean
    ServiceBean<HandoffIsolatedFirstViewCustomerRpc> handoffIsolatedFirstViewCustomer(JdbcTemplate jdbc,
            CustomerInquiryCommandReceiptStore receipts,ApplicationContext context,Environment env) {
        HandoffIsolatedAdminSupport.requireLoopback(env);
        var trust=new MarketingHandoffFirstView.Trust(load(env,"marketing"),load(env,"auth"),load(env,"customer"));
        var key=ServiceIdentityCrypto.loadPrivateKey(Path.of(env.getRequiredProperty("handoff.rehearsal.customer-private-key-file")));
        var clock=Clock.systemUTC();
        var source=new CustomerHandoffInquiryCase(jdbc);
        HandoffIsolatedFirstViewCustomerRpc handler=(offer,permit)->source.previewParticipantOpenAssets(offer,permit,trust,key,
                challenge->marketing.live(offer,permit,challenge,HandoffIsolatedAdminSupport.proveCustomerLive(permit,challenge,key)),clock,receipts);
        var service=new ServiceBean<HandoffIsolatedFirstViewCustomerRpc>(context);
        service.setInterface(HandoffIsolatedFirstViewCustomerRpc.class); service.setRef(handler);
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
