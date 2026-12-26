package com.bkanent.marketing.handoff;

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
@ConditionalOnProperty(name={HrHandoffIngress.SWITCH,MarketingHrCaseWorkflow.SWITCH,HrHandoffAuthorityRpc.SWITCH,
        "handoff.hr-rehearsal.media-origin-enabled","handoff.hr-rehearsal.private-import-origin-enabled",
        "handoff.hr-rehearsal.marketing-private-use-enabled","handoff.hr-rehearsal.marketing-private-only-domain-enabled",
        HrHandoffInventoryEvidenceRpc.SWITCH,HrHandoffDomainSnapshotTaskRpc.SWITCH},havingValue="true")
class MarketingHrSnapshotTaskConfiguration {
    @DubboReference(group=HrHandoffInventoryEvidenceRpc.GROUP,version=HrHandoffInventoryEvidenceRpc.VERSION,retries=0,timeout=1100,check=false,url="${handoff.hr-rehearsal.paged-rpc.inventory}",
            parameters={"serialization=fastjson2ctor"})
    private HrHandoffInventoryEvidenceRpc auth;
    @Bean(destroyMethod="close") HrHandoffDomainSnapshotTaskRunner marketingHrSnapshotRunner(JdbcTemplate jdbc,Environment env){
        HandoffIsolatedAdminSupport.requireLoopback(env);
        return new HrHandoffDomainSnapshotTaskRunner(jdbc,Domain.MARKETING,Clock.systemUTC());
    }
    @Bean ServiceBean<HrHandoffDomainSnapshotTaskRpc> marketingHrSnapshotTask(MarketingHrPrivateOnlyDomainBinding.NativeSource nativeSource,
            JdbcTemplate jdbc,HrHandoffDomainSnapshotTaskRunner runner,Environment env,ApplicationContext context){
        HandoffIsolatedAdminSupport.requireLoopback(env);
        var clock=nativeSource.clock();var pin=nativeSource.local();var key=nativeSource.key();
        var source=new MarketingHrBackgroundSource(nativeSource.scope(),new HrHandoffReadSnapshot(jdbc.getDataSource(),4),
                new HrHandoffLocalSourcePublication(Domain.MARKETING,new HrHandoffLocalSourceIndex(jdbc,Domain.MARKETING,pin,clock),pin,key,clock));
        var service=new ServiceBean<HrHandoffDomainSnapshotTaskRpc>(context);
        service.setInterface(HrHandoffDomainSnapshotTaskRpc.class);service.setGroup(HrHandoffDomainSnapshotTaskRpc.MARKETING_GROUP);
        service.setVersion(HrHandoffDomainSnapshotTaskRpc.VERSION);service.setRegister(false);service.setSerialization("fastjson2ctor");service.setPreferSerialization("fastjson2ctor");
        service.setRef(HrHandoffDomainSnapshotTaskProvider.create(Domain.MARKETING,runner,auth,nativeSource.market(),pin,nativeSource.auth(),key,clock,current->{
            var result=source.captureAndPublish(current);
            return new HrHandoffDomainSnapshotTaskRunner.Captured(result.capture(),result.root(),result.pages());
        }));
        return service;
    }
}
