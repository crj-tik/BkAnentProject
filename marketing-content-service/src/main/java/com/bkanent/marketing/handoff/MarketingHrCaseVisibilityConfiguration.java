package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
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
@ConditionalOnProperty(name={HrHandoffIngress.SWITCH,MarketingHrCaseWorkflow.SWITCH,HrHandoffEffectiveVisibilityRpc.SWITCH,"handoff.hr-rehearsal.activate-four-domain-registry"},havingValue="true")
class MarketingHrCaseVisibilityConfiguration {
    @Bean
    ServiceBean<HrHandoffEffectiveVisibilityRpc> hrCaseVisibility(JdbcTemplate jdbc,Environment env,ApplicationContext ctx,
            MarketingHrCaseWorkflow.Bindings bindings,MarketingHrCaseWorkflow workflow) {
        HandoffIsolatedAdminSupport.requireLoopback(env);
        var ledger=new MarketingHrCaseLedger(jdbc,env.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class),null,
                env.getProperty(HrHandoffStoreDraftJoin.REVIEW_SWITCH,Boolean.class,false));
        var service=new ServiceBean<HrHandoffEffectiveVisibilityRpc>(ctx);
        service.setInterface(HrHandoffEffectiveVisibilityRpc.class);
        service.setRef(provider(ledger,bindings,workflow,Clock.systemUTC(),
                env.getProperty(HrHandoffStoreContinuation.SWITCH,Boolean.class,false)));
        service.setGroup(HrHandoffEffectiveVisibilityRpc.GROUP);service.setVersion(HrHandoffEffectiveVisibilityRpc.VERSION);
        service.setRegister(false);service.setSerialization("fastjson2ctor");service.setPreferSerialization("fastjson2ctor");
        return service;
    }
    static HrHandoffEffectiveVisibilityRpc provider(MarketingHrCaseLedger ledger,MarketingHrCaseWorkflow.Bindings bindings,MarketingHrCaseWorkflow workflow,Clock clock) {
        return provider(ledger,bindings,workflow,clock,false);
    }
    static HrHandoffEffectiveVisibilityRpc provider(MarketingHrCaseLedger ledger,MarketingHrCaseWorkflow.Bindings bindings,
                                                      MarketingHrCaseWorkflow workflow,Clock clock,boolean storeEnabled) {
        return new HrHandoffEffectiveVisibilityRpc(){
        @Override public Proof check(Query request){
            if (request==null) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            var domain=bindings.domains().get(request.domain());
            if (domain==null) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            request.verify(domain.pin(),clock.instant());
            boolean permitted=switch(request.use()) {
                case VISIBLE_AFTER_COMPLETE -> ledger.effectiveForDomainReceipt(request.caseRef(),request.version(),request.target(),request.domain(),request.receipt());
                case RELEASE_PREPARED -> ledger.releasePrepared(request.caseRef(),request.version(),request.target(),request.domain(),request.receipt());
            };
            if (!permitted) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            var completed=ledger.visibleTargetIfComplete(request.caseRef(),request.version(),request.target());
            if (request.use()==HrHandoffEffectiveVisibilityRpc.Purpose.VISIBLE_AFTER_COMPLETE && completed==null)
                throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            if (completed!=null) workflow.requireCommittedAuthority(completed);
            request.verify(domain.pin(),clock.instant());
            return HrHandoffEffectiveVisibilityRpc.Proof.sign(request,clock.instant(),bindings.marketingId(),bindings.marketingSigner());
        }
        @Override public Proof checkStore(StoreQuery request){
            if(!storeEnabled||request==null)throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            var domain=bindings.domains().get(HrHandoffCompletionEvidence.Domain.LISTING);
            if(domain==null)throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            request.verify(domain.pin(),clock.instant());
            var t=ledger.requireStoreContinuation(request);
            if(workflow.requireCommittedAuthority(t).recipientBroker()!=request.broker())
                throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            request.verify(domain.pin(),clock.instant());
            return Proof.signStore(request,clock.instant(),bindings.marketingId(),bindings.marketingSigner());
        }
        };
    }
}
