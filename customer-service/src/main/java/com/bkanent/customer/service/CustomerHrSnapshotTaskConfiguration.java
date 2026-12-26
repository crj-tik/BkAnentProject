package com.bkanent.customer.service;

import com.bkanent.common.authz.*;
import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.time.Clock;
import org.apache.dubbo.config.annotation.DubboReference;
import org.apache.dubbo.config.spring.ServiceBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;

@Configuration(proxyBeanMethods=false)
@Profile(HrHandoffIngress.PROFILE)
@ConditionalOnProperty(name={HrHandoffIngress.SWITCH,HrHandoffCustomerDomainRpc.SWITCH,HrHandoffEffectiveVisibilityRpc.SWITCH,
        CustomerHrLifecycleCoverage.SWITCH,"handoff.hr-rehearsal.customer-creation-coverage-enabled",
        HrHandoffInventoryEvidenceRpc.SWITCH,HrHandoffDomainSnapshotTaskRpc.SWITCH},havingValue="true")
class CustomerHrSnapshotTaskConfiguration {
    @DubboReference(group=HrHandoffInventoryEvidenceRpc.GROUP,version=HrHandoffInventoryEvidenceRpc.VERSION,retries=0,timeout=1100,check=false,url="${handoff.hr-rehearsal.paged-rpc.inventory}",
            parameters={"serialization=fastjson2ctor"})
    private HrHandoffInventoryEvidenceRpc auth;
    @Bean(destroyMethod="close") HrHandoffDomainSnapshotTaskRunner customerHrSnapshotRunner(JdbcTemplate jdbc,Environment env){
        HandoffIsolatedAdminSupport.requireLoopback(env);
        return new HrHandoffDomainSnapshotTaskRunner(jdbc,Domain.CUSTOMER,Clock.systemUTC());
    }
    @Bean ServiceBean<HrHandoffDomainSnapshotTaskRpc> customerHrSnapshotTask(CustomerHrDomainConfiguration.NativeSource nativeSource,
            JdbcTemplate jdbc,HrHandoffDomainSnapshotTaskRunner runner,Environment env,ApplicationContext context){
        HandoffIsolatedAdminSupport.requireLoopback(env);
        var clock=nativeSource.clock();
        var background=new CustomerHrBackgroundSource(nativeSource.source(),new HrHandoffReadSnapshot(jdbc.getDataSource(),3),
                new CustomerHrSnapshotArchive(jdbc,nativeSource.customer(),clock),nativeSource.customer(),nativeSource.key(),clock);
        var service=new ServiceBean<HrHandoffDomainSnapshotTaskRpc>(context);
        service.setInterface(HrHandoffDomainSnapshotTaskRpc.class);service.setGroup(HrHandoffDomainSnapshotTaskRpc.CUSTOMER_GROUP);
        service.setVersion(HrHandoffDomainSnapshotTaskRpc.VERSION);service.setRegister(false);service.setSerialization("fastjson2ctor");service.setPreferSerialization("fastjson2ctor");
        service.setRef(HrHandoffDomainSnapshotTaskProvider.create(Domain.CUSTOMER,runner,auth,nativeSource.market(),nativeSource.customer(),nativeSource.auth(),
                nativeSource.key(),clock,current->{
            var result=background.captureAndPublish(current);
            return new HrHandoffDomainSnapshotTaskRunner.Captured(result.capture(),result.source(),result.pages());
        }));
        return service;
    }
}
