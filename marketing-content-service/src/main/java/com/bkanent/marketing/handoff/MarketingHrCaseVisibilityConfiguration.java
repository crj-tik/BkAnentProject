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
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(MarketingHrCaseVisibilityConfiguration.class);
    @Bean
    ServiceBean<HrHandoffEffectiveVisibilityRpc> hrCaseVisibility(JdbcTemplate jdbc,Environment env,ApplicationContext ctx,
            MarketingHrCaseWorkflow.Bindings bindings,MarketingHrCaseWorkflow workflow) {
        HandoffIsolatedAdminSupport.requireLoopback(env);
        var ledger=new MarketingHrCaseLedger(jdbc,env.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class),null,
                env.getProperty(HrHandoffStoreDraftJoin.REVIEW_SWITCH,Boolean.class,false));
        var service=new ServiceBean<HrHandoffEffectiveVisibilityRpc>(ctx);
        service.setInterface(HrHandoffEffectiveVisibilityRpc.class);
        service.setRef(provider(ledger,bindings,workflow,Clock.systemUTC(),
                env.getProperty(HrHandoffStoreContinuation.SWITCH,Boolean.class,false),
                env.getProperty("handoff.hr-rehearsal.case-source-diagnostic",Boolean.class,false)));
        service.setGroup(HrHandoffEffectiveVisibilityRpc.GROUP);service.setVersion(HrHandoffEffectiveVisibilityRpc.VERSION);
        service.setRegister(false);service.setSerialization("fastjson2ctor");service.setPreferSerialization("fastjson2ctor");
        return service;
    }
    static HrHandoffEffectiveVisibilityRpc provider(MarketingHrCaseLedger ledger,MarketingHrCaseWorkflow.Bindings bindings,MarketingHrCaseWorkflow workflow,Clock clock) {
        return provider(ledger,bindings,workflow,clock,false);
    }
    static HrHandoffEffectiveVisibilityRpc provider(MarketingHrCaseLedger ledger,MarketingHrCaseWorkflow.Bindings bindings,
                                                      MarketingHrCaseWorkflow workflow,Clock clock,boolean storeEnabled) {
        return provider(ledger,bindings,workflow,clock,storeEnabled,false);
    }
    private static HrHandoffEffectiveVisibilityRpc provider(MarketingHrCaseLedger ledger,MarketingHrCaseWorkflow.Bindings bindings,
                                                      MarketingHrCaseWorkflow workflow,Clock clock,boolean storeEnabled,boolean measure) {
        return new HrHandoffEffectiveVisibilityRpc(){
        @Override public Proof check(Query request){
            if (request==null) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            var domain=bindings.domains().get(request.domain());
            if (domain==null) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            long started=measure?System.nanoTime():0;
            request.verify(domain.pin(),clock.instant());
            if(request.use()==HrHandoffEffectiveVisibilityRpc.Purpose.VISIBLE_AFTER_COMPLETE){
                long readStarted=measure?System.nanoTime():0;
                var proof=ledger.completedVisibility(request);
                long authStarted=measure?System.nanoTime():0;
                workflow.requireCompletedVisibilityAuthority(proof);
                request.verify(domain.pin(),clock.instant());
                var signed=Proof.sign(request,clock.instant(),bindings.marketingId(),bindings.marketingSigner());
                if(measure){
                    long done=System.nanoTime();
                    LOG.info("HR_ISOLATED_VISIBILITY_CHECK domain={} read_ms={} verify_and_sign_ms={} total_ms={}",
                        request.domain(),(authStarted-readStarted)/1_000_000,(done-authStarted)/1_000_000,(done-started)/1_000_000);
                }
                return signed;
            }
            if(!ledger.releasePrepared(request.caseRef(),request.version(),request.target(),request.domain(),request.receipt()))
                throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            var completed=ledger.visibleTargetIfComplete(request.caseRef(),request.version(),request.target());
            if(completed!=null)workflow.requireCommittedAuthority(completed);
            request.verify(domain.pin(),clock.instant());
            return Proof.sign(request,clock.instant(),bindings.marketingId(),bindings.marketingSigner());
        }
        @Override public SuccessorProof checkSuccessor(SuccessorQuery request){
            if(request==null)throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            var q=request.base();
            var domain=bindings.domains().get(q.domain());
            if(domain==null)throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            request.verify(domain.pin(),clock.instant());
            var next=ledger.exact(request.successor().caseRef());
            var previous=ledger.visibleTargetIfComplete(q.caseRef(),q.version(),q.target());
            if(!next.equals(request.successor())||previous==null||previous.source().company()!=next.company()
                    ||!ledger.effectiveFor(previous,q.domain(),q.receipt())
                    ||workflow.requireCommittedAuthority(previous).recipientBroker()!=request.recipientBroker()
                    ||!HrHandoffAuthorityRpc.archivedMember(previous,ledger.current(previous).manifest(),request.priorFamily(),request.priorItem()))
                throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            request.verify(domain.pin(),clock.instant());
            // 只有证实是同一原件且原案确实属于别人或别店，才签出与本案无关；缺证不签空。
            boolean applies=previous.source().receiver()==next.outgoing()&&previous.originalStore()==request.originalStore();
            return SuccessorProof.sign(request,applies,clock.instant(),bindings.marketingId(),bindings.marketingSigner());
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
