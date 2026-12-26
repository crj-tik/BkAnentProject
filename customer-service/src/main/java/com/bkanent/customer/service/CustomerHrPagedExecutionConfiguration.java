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

import com.bkanent.common.security.ServiceIdentityCrypto;
import java.nio.file.Path;

@Configuration(proxyBeanMethods=false)
@Profile(HrHandoffIngress.PROFILE)
@ConditionalOnProperty(name={HrHandoffIngress.SWITCH,HrHandoffCustomerDomainRpc.SWITCH,HrHandoffEffectiveVisibilityRpc.SWITCH,
        CustomerHrLifecycleCoverage.SWITCH,"handoff.hr-rehearsal.customer-creation-coverage-enabled",
        HrHandoffInventoryEvidenceRpc.SWITCH,HrHandoffDomainSnapshotTaskRpc.SWITCH,HrHandoffDomainPreparePageRpc.SWITCH,HrHandoffDomainFinalPageRpc.SWITCH,HrHandoffCommittedPageRpc.SWITCH,HrHandoffCommandStateRpc.SWITCH},havingValue="true")
class CustomerHrPagedExecutionConfiguration {
    private static final String P="handoff.hr-rehearsal.case-authority.";
    @DubboReference(group=HrHandoffCommandStateRpc.GROUP,version=HrHandoffCommandStateRpc.VERSION,retries=0,timeout=1100,check=false,url="${handoff.hr-rehearsal.paged-rpc.central}",
            parameters={"serialization=fastjson2ctor"})
    private HrHandoffCommandStateRpc central;
    @Bean
    CustomerHrPartialPreparation customerHrPartialPreparation(JdbcTemplate jdbc,Environment env,CustomerHrDomainConfiguration.NativeSource src,CustomerHrCaseBusinessFence fence){
        HandoffIsolatedAdminSupport.requireLoopback(env);
        var clock=src.clock();
        return new CustomerHrPartialPreparation(jdbc,src.company(),src.market(),src.auth(),src.customer(),src.key(),central,
                new CustomerHrSnapshotArchive(jdbc,src.customer(),clock),src.source(),fence.nativeAdmission(),fence,clock);
    }
    @Bean ServiceBean<HrHandoffDomainPreparePageRpc> customerHrPreparePage(CustomerHrPartialPreparation p,ApplicationContext ctx){
        return service(ctx,HrHandoffDomainPreparePageRpc.class,HrHandoffDomainPreparePageRpc.GROUP+"-customer",HrHandoffDomainPreparePageRpc.VERSION,p.port());
    }
    @Bean ServiceBean<HrHandoffDomainFinalPageRpc> customerHrFinalPage(CustomerHrPartialPreparation p,ApplicationContext ctx){
        return service(ctx,HrHandoffDomainFinalPageRpc.class,HrHandoffDomainFinalPageRpc.GROUP+"-customer",HrHandoffDomainFinalPageRpc.VERSION,p.finalPort());
    }
    @Bean ServiceBean<HrHandoffCommittedPageRpc> customerHrCommittedPage(CustomerHrPartialPreparation p,ApplicationContext ctx,JdbcTemplate jdbc,CustomerHrDomainConfiguration.NativeSource src){
        return service(ctx,HrHandoffCommittedPageRpc.class,HrHandoffCommittedPageRpc.GROUP+"-customer",HrHandoffCommittedPageRpc.VERSION,new CustomerHrCommittedPages(jdbc,src.company(),src.market(),src.auth(),src.customer(),src.key(),src.clock(),central,p).port());
    }
    private static <T> ServiceBean<T> service(ApplicationContext ctx,Class<T> type,String group,String version,T port){
        var bean=new ServiceBean<T>(ctx);bean.setInterface(type);bean.setGroup(group);bean.setVersion(version);
        bean.setRegister(false);bean.setSerialization("fastjson2ctor");bean.setPreferSerialization("fastjson2ctor");bean.setRef(port);return bean;
    }
    private static Pin pin(Environment e,String name){return new Pin(e.getRequiredProperty(P+name+".key-id"),ServiceIdentityCrypto.decodePublicKey(e.getRequiredProperty(P+name+".public-key")));}
}
