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
import org.springframework.jdbc.core.JdbcTemplate;

@Configuration(proxyBeanMethods=false)
@Profile(HrHandoffIngress.PROFILE)
@ConditionalOnProperty(name={HrHandoffIngress.SWITCH,MarketingHrCaseWorkflow.SWITCH,HrHandoffAuthorityRpc.SWITCH,HrHandoffInventoryEvidenceRpc.SWITCH,
        HrHandoffDomainSnapshotTaskRpc.SWITCH,HrHandoffBackgroundReviewRpc.SWITCH,HrHandoffCommandStateRpc.SWITCH,HrHandoffReviewCommandRpc.SWITCH,
        HrHandoffDomainPreparePageRpc.SWITCH,HrHandoffDomainFinalPageRpc.SWITCH,HrHandoffCommittedPageRpc.SWITCH,HrHandoffBatchPrepareRpc.SWITCH,
        HrHandoffFinalPreparePageRpc.SWITCH,HrHandoffFinalActivateRpc.SWITCH,MarketingHrCaseMaintenance.SWITCH,MarketingHrPagedCaseExecution.SWITCH,"handoff.hr-rehearsal.activate-four-domain-registry"},havingValue="true")
class MarketingHrPagedCaseExecutionConfiguration {
    private static final String P="handoff.hr-rehearsal.case-authority.";
    @DubboReference(group=HrHandoffBatchPrepareRpc.GROUP,version=HrHandoffBatchPrepareRpc.VERSION,retries=0,timeout=1100,check=false,url="${handoff.hr-rehearsal.paged-rpc.batch-authority}",parameters={"serialization=fastjson2ctor"})
    private HrHandoffBatchPrepareRpc prepareAuthority;
    @DubboReference(group=HrHandoffFinalPreparePageRpc.GROUP,version=HrHandoffFinalPreparePageRpc.VERSION,retries=0,timeout=1100,check=false,url="${handoff.hr-rehearsal.paged-rpc.final-authority}",parameters={"serialization=fastjson2ctor"})
    private HrHandoffFinalPreparePageRpc finalAuthority;
    @DubboReference(group=HrHandoffFinalActivateRpc.GROUP,version=HrHandoffFinalActivateRpc.VERSION,retries=0,timeout=1100,check=false,url="${handoff.hr-rehearsal.paged-rpc.activate-authority}",parameters={"serialization=fastjson2ctor"})
    private HrHandoffFinalActivateRpc activateAuthority;
    @DubboReference(group=HrHandoffDomainPreparePageRpc.GROUP+"-customer",version=HrHandoffDomainPreparePageRpc.VERSION,retries=0,timeout=2200,check=false,
            url="${handoff.hr-rehearsal.paged-rpc.prepare-customer}",parameters={"serialization=fastjson2ctor"})
    private HrHandoffDomainPreparePageRpc prepareCustomer;
    @DubboReference(group=HrHandoffDomainPreparePageRpc.GROUP+"-listing",version=HrHandoffDomainPreparePageRpc.VERSION,retries=0,timeout=2200,check=false,
            url="${handoff.hr-rehearsal.paged-rpc.prepare-listing}",parameters={"serialization=fastjson2ctor"})
    private HrHandoffDomainPreparePageRpc prepareListing;
    @DubboReference(group=HrHandoffDomainPreparePageRpc.GROUP+"-marketing",version=HrHandoffDomainPreparePageRpc.VERSION,retries=0,timeout=2200,check=false,
            url="${handoff.hr-rehearsal.paged-rpc.prepare-marketing}",parameters={"serialization=fastjson2ctor"})
    private HrHandoffDomainPreparePageRpc prepareMarketing;
    @DubboReference(group=HrHandoffDomainPreparePageRpc.GROUP+"-agent",version=HrHandoffDomainPreparePageRpc.VERSION,retries=0,timeout=2200,check=false,
            url="${handoff.hr-rehearsal.paged-rpc.prepare-agent}",parameters={"serialization=fastjson2ctor"})
    private HrHandoffDomainPreparePageRpc prepareAgent;
    @DubboReference(group=HrHandoffDomainFinalPageRpc.GROUP+"-customer",version=HrHandoffDomainFinalPageRpc.VERSION,retries=0,timeout=2200,check=false,
            url="${handoff.hr-rehearsal.paged-rpc.ending-customer}",parameters={"serialization=fastjson2ctor"})
    private HrHandoffDomainFinalPageRpc endingCustomer;
    @DubboReference(group=HrHandoffDomainFinalPageRpc.GROUP+"-listing",version=HrHandoffDomainFinalPageRpc.VERSION,retries=0,timeout=2200,check=false,
            url="${handoff.hr-rehearsal.paged-rpc.ending-listing}",parameters={"serialization=fastjson2ctor"})
    private HrHandoffDomainFinalPageRpc endingListing;
    @DubboReference(group=HrHandoffDomainFinalPageRpc.GROUP+"-marketing",version=HrHandoffDomainFinalPageRpc.VERSION,retries=0,timeout=2200,check=false,
            url="${handoff.hr-rehearsal.paged-rpc.ending-marketing}",parameters={"serialization=fastjson2ctor"})
    private HrHandoffDomainFinalPageRpc endingMarketing;
    @DubboReference(group=HrHandoffDomainFinalPageRpc.GROUP+"-agent",version=HrHandoffDomainFinalPageRpc.VERSION,retries=0,timeout=2200,check=false,
            url="${handoff.hr-rehearsal.paged-rpc.ending-agent}",parameters={"serialization=fastjson2ctor"})
    private HrHandoffDomainFinalPageRpc endingAgent;
    @DubboReference(group=HrHandoffCommittedPageRpc.GROUP+"-customer",version=HrHandoffCommittedPageRpc.VERSION,retries=0,timeout=2200,check=false,
            url="${handoff.hr-rehearsal.paged-rpc.committed-customer}",parameters={"serialization=fastjson2ctor"})
    private HrHandoffCommittedPageRpc committedCustomer;
    @DubboReference(group=HrHandoffCommittedPageRpc.GROUP+"-listing",version=HrHandoffCommittedPageRpc.VERSION,retries=0,timeout=2200,check=false,
            url="${handoff.hr-rehearsal.paged-rpc.committed-listing}",parameters={"serialization=fastjson2ctor"})
    private HrHandoffCommittedPageRpc committedListing;
    @DubboReference(group=HrHandoffCommittedPageRpc.GROUP+"-marketing",version=HrHandoffCommittedPageRpc.VERSION,retries=0,timeout=2200,check=false,
            url="${handoff.hr-rehearsal.paged-rpc.committed-marketing}",parameters={"serialization=fastjson2ctor"})
    private HrHandoffCommittedPageRpc committedMarketing;
    @DubboReference(group=HrHandoffCommittedPageRpc.GROUP+"-agent",version=HrHandoffCommittedPageRpc.VERSION,retries=0,timeout=2200,check=false,
            url="${handoff.hr-rehearsal.paged-rpc.committed-agent}",parameters={"serialization=fastjson2ctor"})
    private HrHandoffCommittedPageRpc committedAgent;
    @Bean MarketingHrPagedCaseExecution hrPagedCaseExecution(JdbcTemplate jdbc,Environment env,MarketingHrCaseDomainRegistry registry,
            MarketingHrReviewIntentClient intent,MarketingHrBackgroundReviewClient review,MarketingHrBackgroundSourceCoordinator sources,
            MarketingHrPrivateOnlyDomainBinding.NativeSource local){
        HandoffIsolatedAdminSupport.requireLoopback(env);
        // 本隔离直接引用只接受回环；服务身份及每份独立签名仍由原各端验证。
        for(String phase:new String[]{"prepare","ending","committed"})for(Domain d:Domain.values())
            requireLocal(env.getRequiredProperty("handoff.hr-rehearsal.paged-rpc."+phase+"-"+d.name().toLowerCase(java.util.Locale.ROOT)));
        var ledger=new MarketingHrCaseLedger(jdbc,env.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class));
        var clock=Clock.systemUTC();var market=pin(env,"marketing");var auth=pin(env,"auth");
        var key=ServiceIdentityCrypto.loadPrivateKey(Path.of(env.getRequiredProperty(P+"marketing.private-key-file")));
        var pins=new EnumMap<Domain,Pin>(Domain.class);
        for(var entry:registry.authoritativeDomains().entrySet())pins.put(entry.getKey(),entry.getValue().pin());
        var prepare=new MarketingHrDomainPreparePageClient(prepareAuthority,
                Map.of(Domain.CUSTOMER,prepareCustomer,Domain.LISTING,prepareListing,Domain.MARKETING,prepareMarketing,Domain.AGENT,prepareAgent),pins,market,auth,key,clock);
        var ending=new MarketingHrDomainFinalPageClient(finalAuthority,
                Map.of(Domain.CUSTOMER,endingCustomer,Domain.LISTING,endingListing,Domain.MARKETING,endingMarketing,Domain.AGENT,endingAgent),pins,market,auth,key,clock);
        var committed=new MarketingHrPagedCommittedDriver(ledger,
                Map.of(Domain.CUSTOMER,committedCustomer,Domain.LISTING,committedListing,Domain.MARKETING,committedMarketing,Domain.AGENT,committedAgent),pins,market,auth,key,clock);
        return new MarketingHrPagedCaseExecution(ledger,intent,new MarketingHrPendingReviewDriver(ledger,sources,review,clock),
                new MarketingHrPagedPreparationDriver(ledger,sources,prepare),new MarketingHrPagedFinalDriver(ledger,sources,ending),
                sources,new MarketingHrPagedActivationClient(ledger,activateAuthority,market,auth,pins,key,clock),committed,local,clock);
    }
    static void requireLocal(String url){
        try{
            var u=java.net.URI.create(url);var host=u.getHost();
            if(!"dubbo".equals(u.getScheme())||(!"127.0.0.1".equals(host)&&!"[::1]".equals(host))
                    ||u.getPort()<1||u.getUserInfo()!=null||u.getFragment()!=null)throw new IllegalArgumentException();
        }catch(RuntimeException bad){throw new IllegalStateException("原交接分页引用仅限固定回环");}
    }
    private static Pin pin(Environment e,String name){return new Pin(e.getRequiredProperty(P+name+".key-id"),ServiceIdentityCrypto.decodePublicKey(e.getRequiredProperty(P+name+".public-key")));}
}
