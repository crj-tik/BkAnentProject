package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.nio.file.Path;
import java.time.Clock;
import java.util.EnumMap;
import java.util.Map;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;

@Configuration(proxyBeanMethods=false)
@Profile(HrHandoffIngress.PROFILE)
@ConditionalOnProperty(name={HrHandoffIngress.SWITCH,MarketingHrCaseWorkflow.SWITCH,HrHandoffAuthorityRpc.SWITCH,HrHandoffInventoryEvidenceRpc.SWITCH,
        HrHandoffDomainSnapshotTaskRpc.SWITCH,"handoff.hr-rehearsal.activate-four-domain-registry"},havingValue="true")
class MarketingHrDomainSnapshotConfiguration {
    private static final String P="handoff.hr-rehearsal.case-authority.";
    @DubboReference(group=HrHandoffDomainSnapshotTaskRpc.CUSTOMER_GROUP,version=HrHandoffDomainSnapshotTaskRpc.VERSION,retries=0,timeout=1100,check=false,
            url="${handoff.hr-rehearsal.paged-rpc.snapshot-customer}",parameters={"serialization=fastjson2ctor"}) private HrHandoffDomainSnapshotTaskRpc customer;
    @DubboReference(group=HrHandoffDomainSnapshotTaskRpc.LISTING_GROUP,version=HrHandoffDomainSnapshotTaskRpc.VERSION,retries=0,timeout=1100,check=false,
            url="${handoff.hr-rehearsal.paged-rpc.snapshot-listing}",parameters={"serialization=fastjson2ctor"}) private HrHandoffDomainSnapshotTaskRpc listing;
    @DubboReference(group=HrHandoffDomainSnapshotTaskRpc.MARKETING_GROUP,version=HrHandoffDomainSnapshotTaskRpc.VERSION,retries=0,timeout=1100,check=false,
            url="${handoff.hr-rehearsal.paged-rpc.snapshot-marketing}",parameters={"serialization=fastjson2ctor"}) private HrHandoffDomainSnapshotTaskRpc marketing;
    @DubboReference(group=HrHandoffDomainSnapshotTaskRpc.AGENT_GROUP,version=HrHandoffDomainSnapshotTaskRpc.VERSION,retries=0,timeout=1100,check=false,
            url="${handoff.hr-rehearsal.paged-rpc.snapshot-agent}",parameters={"serialization=fastjson2ctor"}) private HrHandoffDomainSnapshotTaskRpc agent;
    @Bean MarketingHrDomainSnapshotClient domainSnapshotClient(MarketingHrCaseDomainRegistry registry,Environment env){
        HandoffIsolatedAdminSupport.requireLoopback(env);
        for(Domain d:Domain.values())MarketingHrPagedCaseExecutionConfiguration.requireLocal(env.getRequiredProperty("handoff.hr-rehearsal.paged-rpc.snapshot-"+d.name().toLowerCase(java.util.Locale.ROOT)));
        var pins=new EnumMap<Domain,Pin>(Domain.class);
        for(var entry:registry.authoritativeDomains().entrySet())pins.put(entry.getKey(),entry.getValue().pin());
        return new MarketingHrDomainSnapshotClient(Map.of(Domain.CUSTOMER,customer,Domain.LISTING,listing,Domain.MARKETING,marketing,Domain.AGENT,agent),
                pins,pin(env,"marketing"),pin(env,"auth"),ServiceIdentityCrypto.loadPrivateKey(Path.of(env.getRequiredProperty(P+"marketing.private-key-file"))),Clock.systemUTC());
    }
    @Bean MarketingHrBackgroundSourceCoordinator hrBackgroundSourceCoordinator(MarketingHrInventoryEvidenceClient evidence,
            MarketingHrDomainSnapshotClient domains,org.springframework.jdbc.core.JdbcTemplate jdbc,Environment env){
        return new MarketingHrBackgroundSourceCoordinator(new MarketingHrCaseLedger(jdbc,env.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class)),
                evidence,domains);
    }
    private static Pin pin(Environment e,String name){return new Pin(e.getRequiredProperty(P+name+".key-id"),ServiceIdentityCrypto.decodePublicKey(e.getRequiredProperty(P+name+".public-key")));}
}
