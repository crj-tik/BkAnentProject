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
class ListingHrPagedExecutionConfiguration {
    private static final String P="handoff.hr-rehearsal.case-authority.";
    @DubboReference(group=HrHandoffCommandStateRpc.GROUP,version=HrHandoffCommandStateRpc.VERSION,retries=0,timeout=1100,check=false,url="${handoff.hr-rehearsal.paged-rpc.central}",
            parameters={"serialization=fastjson2ctor"})
    private HrHandoffCommandStateRpc central;
    @Bean
    ListingHrPartialPreparation listingHrPartialPreparation(JdbcTemplate jdbc,Environment env,ListingHrVacantDomain src){
        HandoffIsolatedAdminSupport.requireLoopback(env);
        var clock=Clock.systemUTC();var local=pin(env,"source-listing");var key=ServiceIdentityCrypto.loadPrivateKey(Path.of(env.getRequiredProperty(P+"source-listing.private-key-file")));
        return new ListingHrPartialPreparation(jdbc,env.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class),pin(env,"marketing"),pin(env,"auth"),local,key,central,
                new HrHandoffLocalSourceIndex(jdbc,Domain.LISTING,local,clock),src,clock);
    }
    @Bean ServiceBean<HrHandoffDomainPreparePageRpc> listingHrPreparePage(ListingHrPartialPreparation p,ApplicationContext ctx){
        return service(ctx,HrHandoffDomainPreparePageRpc.class,HrHandoffDomainPreparePageRpc.GROUP+"-listing",HrHandoffDomainPreparePageRpc.VERSION,p.port());
    }
    @Bean ServiceBean<HrHandoffDomainFinalPageRpc> listingHrFinalPage(ListingHrPartialPreparation p,ApplicationContext ctx){
        return service(ctx,HrHandoffDomainFinalPageRpc.class,HrHandoffDomainFinalPageRpc.GROUP+"-listing",HrHandoffDomainFinalPageRpc.VERSION,p.finalPort());
    }
    @Bean ServiceBean<HrHandoffCommittedPageRpc> listingHrCommittedPage(ListingHrPartialPreparation p,ApplicationContext ctx){
        return service(ctx,HrHandoffCommittedPageRpc.class,HrHandoffCommittedPageRpc.GROUP+"-listing",HrHandoffCommittedPageRpc.VERSION,p.committedPort());
    }
    private static <T> ServiceBean<T> service(ApplicationContext ctx,Class<T> type,String group,String version,T port){
        var bean=new ServiceBean<T>(ctx);bean.setInterface(type);bean.setGroup(group);bean.setVersion(version);
        bean.setRegister(false);bean.setSerialization("fastjson2ctor");bean.setPreferSerialization("fastjson2ctor");bean.setRef(port);return bean;
    }
    private static Pin pin(Environment e,String name){return new Pin(e.getRequiredProperty(P+name+".key-id"),ServiceIdentityCrypto.decodePublicKey(e.getRequiredProperty(P+name+".public-key")));}
}
