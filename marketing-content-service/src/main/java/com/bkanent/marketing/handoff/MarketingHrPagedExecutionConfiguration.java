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

import com.bkanent.common.security.ServiceIdentityCrypto;
import java.nio.file.Path;

@Configuration(proxyBeanMethods=false)
@Profile(HrHandoffIngress.PROFILE)
@ConditionalOnProperty(name={HrHandoffIngress.SWITCH,MarketingHrCaseWorkflow.SWITCH,HrHandoffAuthorityRpc.SWITCH,
        "handoff.hr-rehearsal.media-origin-enabled","handoff.hr-rehearsal.private-import-origin-enabled",
        "handoff.hr-rehearsal.marketing-private-use-enabled","handoff.hr-rehearsal.marketing-private-only-domain-enabled",
        HrHandoffInventoryEvidenceRpc.SWITCH,HrHandoffDomainSnapshotTaskRpc.SWITCH,HrHandoffDomainPreparePageRpc.SWITCH,HrHandoffDomainFinalPageRpc.SWITCH,HrHandoffCommittedPageRpc.SWITCH,HrHandoffCommandStateRpc.SWITCH},havingValue="true")
class MarketingHrPagedExecutionConfiguration {
    private static final String P="handoff.hr-rehearsal.case-authority.";
    @DubboReference(group=HrHandoffCommandStateRpc.GROUP,version=HrHandoffCommandStateRpc.VERSION,retries=0,timeout=1100,check=false,url="${handoff.hr-rehearsal.paged-rpc.central}",
            parameters={"serialization=fastjson2ctor"})
    private HrHandoffCommandStateRpc central;
    @Bean
    MarketingHrPartialPreparation marketingHrPartialPreparation(JdbcTemplate jdbc,Environment env,MarketingHrPrivateOnlyDomainBinding.NativeSource src){
        HandoffIsolatedAdminSupport.requireLoopback(env);
        var clock=src.clock();
        return new MarketingHrPartialPreparation(jdbc,env.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class),src.market(),src.auth(),src.local(),src.key(),central,
                new HrHandoffLocalSourceIndex(jdbc,Domain.MARKETING,src.local(),clock),src.scope(),clock);
    }
    @Bean ServiceBean<HrHandoffDomainPreparePageRpc> marketingHrPreparePage(MarketingHrPartialPreparation p,ApplicationContext ctx){
        return service(ctx,HrHandoffDomainPreparePageRpc.class,HrHandoffDomainPreparePageRpc.GROUP+"-marketing",HrHandoffDomainPreparePageRpc.VERSION,p.port());
    }
    @Bean ServiceBean<HrHandoffDomainFinalPageRpc> marketingHrFinalPage(MarketingHrPartialPreparation p,ApplicationContext ctx){
        return service(ctx,HrHandoffDomainFinalPageRpc.class,HrHandoffDomainFinalPageRpc.GROUP+"-marketing",HrHandoffDomainFinalPageRpc.VERSION,p.finalPort());
    }
    @Bean ServiceBean<HrHandoffCommittedPageRpc> marketingHrCommittedPage(MarketingHrPartialPreparation p,ApplicationContext ctx){
        return service(ctx,HrHandoffCommittedPageRpc.class,HrHandoffCommittedPageRpc.GROUP+"-marketing",HrHandoffCommittedPageRpc.VERSION,p.committedPort());
    }
    private static <T> ServiceBean<T> service(ApplicationContext ctx,Class<T> type,String group,String version,T port){
        var bean=new ServiceBean<T>(ctx);bean.setInterface(type);bean.setGroup(group);bean.setVersion(version);
        bean.setRegister(false);bean.setSerialization("fastjson2ctor");bean.setPreferSerialization("fastjson2ctor");bean.setRef(port);return bean;
    }
    private static Pin pin(Environment e,String name){return new Pin(e.getRequiredProperty(P+name+".key-id"),ServiceIdentityCrypto.decodePublicKey(e.getRequiredProperty(P+name+".public-key")));}
}
