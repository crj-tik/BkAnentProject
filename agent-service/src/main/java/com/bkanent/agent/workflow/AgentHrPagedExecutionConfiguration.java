package com.bkanent.agent.workflow;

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
@ConditionalOnProperty(name={HrHandoffIngress.SWITCH,HrHandoffAgentExecutionRpc.SWITCH,HrHandoffAgentExecutionRpc.COVERAGE_SWITCH,
        AgentHrScopeAdmission.SWITCH,HrHandoffEffectiveVisibilityRpc.SWITCH,"handoff.hr-rehearsal.agent-original-business-enabled",
        "handoff.hr-rehearsal.agent-original-click-enabled",HrHandoffInventoryEvidenceRpc.SWITCH,HrHandoffDomainSnapshotTaskRpc.SWITCH,HrHandoffDomainPreparePageRpc.SWITCH,HrHandoffDomainFinalPageRpc.SWITCH,HrHandoffCommittedPageRpc.SWITCH,HrHandoffCommandStateRpc.SWITCH},havingValue="true")
class AgentHrPagedExecutionConfiguration {
    private static final String P="handoff.hr-rehearsal.case-authority.";
    @DubboReference(group=HrHandoffCommandStateRpc.GROUP,version=HrHandoffCommandStateRpc.VERSION,retries=0,timeout=1100,check=false,url="${handoff.hr-rehearsal.paged-rpc.central}",
            parameters={"serialization=fastjson2ctor"})
    private HrHandoffCommandStateRpc central;
    @Bean
    AgentHrPartialPreparation agentHrPartialPreparation(JdbcTemplate jdbc,Environment env,AgentHrBusinessDomain src,AgentHrScopeAdmission admission){
        HandoffIsolatedAdminSupport.requireLoopback(env);
        var clock=Clock.systemUTC();var local=pin(env,"source-agent");var key=ServiceIdentityCrypto.loadPrivateKey(Path.of(env.getRequiredProperty(P+"source-agent.private-key-file")));
        return new AgentHrPartialPreparation(jdbc,env.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class),pin(env,"marketing"),pin(env,"auth"),local,key,central,
                new HrHandoffLocalSourceIndex(jdbc,Domain.AGENT,local,clock),src,admission,clock);
    }
    @Bean ServiceBean<HrHandoffDomainPreparePageRpc> agentHrPreparePage(AgentHrPartialPreparation p,ApplicationContext ctx){
        return service(ctx,HrHandoffDomainPreparePageRpc.class,HrHandoffDomainPreparePageRpc.GROUP+"-agent",HrHandoffDomainPreparePageRpc.VERSION,p.port());
    }
    @Bean ServiceBean<HrHandoffDomainFinalPageRpc> agentHrFinalPage(AgentHrPartialPreparation p,ApplicationContext ctx){
        return service(ctx,HrHandoffDomainFinalPageRpc.class,HrHandoffDomainFinalPageRpc.GROUP+"-agent",HrHandoffDomainFinalPageRpc.VERSION,p.finalPort());
    }
    @Bean ServiceBean<HrHandoffCommittedPageRpc> agentHrCommittedPage(AgentHrPartialPreparation p,ApplicationContext ctx){
        return service(ctx,HrHandoffCommittedPageRpc.class,HrHandoffCommittedPageRpc.GROUP+"-agent",HrHandoffCommittedPageRpc.VERSION,p.committedPort());
    }
    private static <T> ServiceBean<T> service(ApplicationContext ctx,Class<T> type,String group,String version,T port){
        var bean=new ServiceBean<T>(ctx);bean.setInterface(type);bean.setGroup(group);bean.setVersion(version);
        bean.setRegister(false);bean.setSerialization("fastjson2ctor");bean.setPreferSerialization("fastjson2ctor");bean.setRef(port);return bean;
    }
    private static Pin pin(Environment e,String name){return new Pin(e.getRequiredProperty(P+name+".key-id"),ServiceIdentityCrypto.decodePublicKey(e.getRequiredProperty(P+name+".public-key")));}
}
