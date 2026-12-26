package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.nio.file.Path;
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
@ConditionalOnProperty(name={HrHandoffIngress.SWITCH,HrHandoffListingVacantRpc.SWITCH,HrHandoffListingVacantRpc.COVERAGE_SWITCH,
        ListingHrScopeAdmission.SWITCH,HrHandoffEffectiveVisibilityRpc.SWITCH,HrHandoffInventoryEvidenceRpc.SWITCH,HrHandoffDomainSnapshotTaskRpc.SWITCH},
        havingValue="true")
class ListingHrSnapshotTaskConfiguration {
    private static final String P="handoff.hr-rehearsal.case-authority.";
    @DubboReference(group=HrHandoffInventoryEvidenceRpc.GROUP,version=HrHandoffInventoryEvidenceRpc.VERSION,retries=0,timeout=1100,check=false,url="${handoff.hr-rehearsal.paged-rpc.inventory}",
            parameters={"serialization=fastjson2ctor"})
    private HrHandoffInventoryEvidenceRpc auth;
    @Bean(destroyMethod="close") HrHandoffDomainSnapshotTaskRunner listingHrSnapshotRunner(JdbcTemplate jdbc,Environment env){
        HandoffIsolatedAdminSupport.requireLoopback(env);
        return new HrHandoffDomainSnapshotTaskRunner(jdbc,Domain.LISTING,Clock.systemUTC());
    }
    @Bean ServiceBean<HrHandoffDomainSnapshotTaskRpc> listingHrSnapshotTask(ListingHrVacantDomain source,JdbcTemplate jdbc,
            HrHandoffDomainSnapshotTaskRunner runner,Environment env,ApplicationContext context){
        HandoffIsolatedAdminSupport.requireLoopback(env);
        var pin=pin(env,"source-listing");var key=ServiceIdentityCrypto.loadPrivateKey(Path.of(env.getRequiredProperty(P+"source-listing.private-key-file")));
        var clock=Clock.systemUTC();
        var background=new ListingHrBackgroundSource(source,new HrHandoffReadSnapshot(jdbc.getDataSource(),4),
                new HrHandoffLocalSourcePublication(Domain.LISTING,new HrHandoffLocalSourceIndex(jdbc,Domain.LISTING,pin,clock),pin,key,clock));
        var service=new ServiceBean<HrHandoffDomainSnapshotTaskRpc>(context);
        service.setInterface(HrHandoffDomainSnapshotTaskRpc.class);service.setGroup(HrHandoffDomainSnapshotTaskRpc.LISTING_GROUP);
        service.setVersion(HrHandoffDomainSnapshotTaskRpc.VERSION);service.setRegister(false);service.setSerialization("fastjson2ctor");service.setPreferSerialization("fastjson2ctor");
        service.setRef(HrHandoffDomainSnapshotTaskProvider.create(Domain.LISTING,runner,auth,pin(env,"marketing"),pin,pin(env,"auth"),key,clock,current->{
            var result=background.captureAndPublish(current);
            return new HrHandoffDomainSnapshotTaskRunner.Captured(result.capture(),result.root(),result.pages());
        }));
        return service;
    }
    private static Pin pin(Environment e,String name){return new Pin(e.getRequiredProperty(P+name+".key-id"),ServiceIdentityCrypto.decodePublicKey(e.getRequiredProperty(P+name+".public-key")));}
}
