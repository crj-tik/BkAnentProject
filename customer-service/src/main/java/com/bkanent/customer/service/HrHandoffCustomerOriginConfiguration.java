package com.bkanent.customer.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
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
@ConditionalOnProperty(name=HrHandoffCustomerOriginRpc.SWITCH,havingValue="true")
class HrHandoffCustomerOriginConfiguration {
    private static final String P="handoff.hr-rehearsal.customer-origin.";
    @Bean
    ServiceBean<HrHandoffCustomerOriginRpc> hrCustomerOrigin(JdbcTemplate jdbc,ApplicationContext context,Environment env,CustomerInquiryCommandReceiptStore receipts,
            org.springframework.beans.factory.ObjectProvider<CustomerHrCaseBusinessFence> completed) {
        HandoffIsolatedAdminSupport.requireLoopback(env);
        var reader=new HrHandoffCustomerOriginReader(jdbc,Clock.systemUTC(),env.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class),
                env.getRequiredProperty(P+"marketing-key-id"),ServiceIdentityCrypto.decodePublicKey(env.getRequiredProperty(P+"marketing-public-key")),
                env.getRequiredProperty(P+"customer-key-id"),ServiceIdentityCrypto.loadPrivateKey(Path.of(env.getRequiredProperty(P+"customer-private-key-file"))),receipts);
        if(env.getProperty(HrHandoffCustomerDomainRpc.SWITCH,Boolean.class,false))
            reader.completedResponsibility(completed.getIfAvailable());
        var service=new ServiceBean<HrHandoffCustomerOriginRpc>(context);
        service.setInterface(HrHandoffCustomerOriginRpc.class); service.setRef(reader);
        service.setGroup(HrHandoffCustomerOriginRpc.GROUP); service.setVersion(HrHandoffCustomerOriginRpc.VERSION);
        service.setRegister(false); service.setSerialization("fastjson2ctor"); service.setPreferSerialization("fastjson2ctor");
        return service;
    }
}
