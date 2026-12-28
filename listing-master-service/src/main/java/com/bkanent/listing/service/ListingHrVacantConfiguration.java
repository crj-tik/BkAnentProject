package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.nio.file.Path;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.List;
import java.util.Locale;
import org.apache.dubbo.config.spring.ServiceBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/** 隔离原生接口：只有真实空域和完整准入围栏接通时才签 LISTING，不消费旧 MOVE 票。 */
@Configuration(proxyBeanMethods=false)
@Profile(HrHandoffIngress.PROFILE)
@ConditionalOnProperty(name={HrHandoffIngress.SWITCH,HrHandoffListingVacantRpc.SWITCH,HrHandoffListingVacantRpc.COVERAGE_SWITCH,
        ListingHrScopeAdmission.SWITCH,HrHandoffEffectiveVisibilityRpc.SWITCH},havingValue="true")
class ListingHrVacantConfiguration {
    private static final String P="handoff.hr-rehearsal.case-authority.";
    @org.apache.dubbo.config.annotation.DubboReference(group=HrHandoffEffectiveVisibilityRpc.GROUP,version=HrHandoffEffectiveVisibilityRpc.VERSION,
            retries=0,timeout=850,check=false,parameters={"serialization=fastjson2ctor"})
    private HrHandoffEffectiveVisibilityRpc visibility;
    @Bean
    ListingHrScopeAdmission listingHrScopeAdmission(JdbcTemplate jdbc,Environment e){
        HandoffIsolatedAdminSupport.requireLoopback(e);
        HrHandoffManagedStorage.require(jdbc.getDataSource(),HrHandoffManagedStorage.Domain.LISTING);
        return new ListingHrScopeAdmission(jdbc,e.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class),
                Clock.systemUTC(),visibility,pin(e,"marketing"),pin(e,"source-listing"),key(e));
    }
    @Bean
    @ConditionalOnProperty(name="handoff.hr-rehearsal.listing-formal-appointment-case-enabled",havingValue="true")
    ListingHrAppointmentResponsibility hrFormalAppointments(JdbcTemplate jdbc,Environment e) {
        HandoffIsolatedAdminSupport.requireLoopback(e);
        return new ListingHrAppointmentResponsibility(jdbc,pin(e,"marketing"),pin(e,"auth"),
            e.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class),pin(e,"source-listing").id(),key(e),visibility,Clock.systemUTC(),true);
    }
    @Bean
    @ConditionalOnProperty(name=ListingHrRegisteredProperty.SWITCH,havingValue="true")
    ListingHrRegisteredProperty hrRegisteredProperty(JdbcTemplate jdbc,Environment e){
        HandoffIsolatedAdminSupport.requireLoopback(e);
        return new ListingHrRegisteredProperty(jdbc,e.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class),Clock.systemUTC(),
                pin(e,"marketing"),pin(e,"auth"),pin(e,"source-listing"),key(e),visibility);
    }
    @Bean
    @ConditionalOnProperty(name={ListingHrRegisteredProperty.SWITCH,HrHandoffStoreContinuation.SWITCH},havingValue="true")
    ListingHrStoreContinuation hrStoreContinuation(ListingHrRegisteredProperty property){
        return property::readContinuation;
    }
    @Bean
    @ConditionalOnProperty(name=ListingHrReturnedTransfer.SWITCH,havingValue="true")
    ListingHrReturnedTransfer hrReturnedTransfer(JdbcTemplate jdbc,Environment e){
        HandoffIsolatedAdminSupport.requireLoopback(e);
        return new ListingHrReturnedTransfer(jdbc,visibility,pin(e,"marketing"),pin(e,"source-listing").id(),key(e),Clock.systemUTC(),true);
    }
    @Bean
    @ConditionalOnProperty(name=ListingHrPendingSigning.SWITCH,havingValue="true")
    ListingHrPendingSigning hrPendingSigning(JdbcTemplate jdbc,Environment e){
        HandoffIsolatedAdminSupport.requireLoopback(e);
        return new ListingHrPendingSigning(jdbc,visibility,pin(e,"marketing"),pin(e,"source-listing").id(),key(e),Clock.systemUTC(),true,
                e.getProperty("handoff.hr-rehearsal.listing-linked-original-dual-pending-seller-enabled",Boolean.class,false));
    }
    @Bean
    ListingHrAppointmentParentFence hrFormalAppointmentParentFence(
            org.springframework.beans.factory.ObjectProvider<ListingHrAppointmentResponsibility> appointments,
            org.springframework.beans.factory.ObjectProvider<ListingHrRegisteredProperty> homes){
        var formal=appointments.getIfAvailable();var property=homes.getIfAvailable();
        return id->{if(formal!=null)formal.requireParentChange(id);if(property!=null)property.fence(id);};
    }
    @Bean
    ListingHrCommissionResponsibility hrCommissionResponsibility(JdbcTemplate jdbc,ListingHrScopeAdmission scope,Environment e){
        HandoffIsolatedAdminSupport.requireLoopback(e);
        var result=new ListingHrCommissionResponsibility(jdbc,visibility,pin(e,"marketing"),pin(e,"source-listing"),key(e),Clock.systemUTC());
        result.bindScope(scope);return result;
    }
    @Bean
    ListingCommissionRateHandoff commissionRateHandoff(JdbcTemplate jdbc,Environment e){
        HandoffIsolatedAdminSupport.requireLoopback(e);
        return new ListingCommissionRateHandoff(jdbc,visibility,pin(e,"marketing"),pin(e,"source-listing").id(),key(e),Clock.systemUTC());
    }
    @Bean
    ListingHrWaitlistResponsibility hrWaitlistResponsibility(JdbcTemplate jdbc,Environment e){
        HandoffIsolatedAdminSupport.requireLoopback(e);
        return new ListingHrWaitlistResponsibility(jdbc,visibility,pin(e,"marketing"),pin(e,"source-listing"),key(e),Clock.systemUTC());
    }
    @Bean
    ListingHrVacantDomain hrVacantListing(JdbcTemplate jdbc,ListingHrScopeAdmission scope,Environment e,ApplicationContext ctx,
              org.springframework.beans.factory.ObjectProvider<ListingHrAppointmentResponsibility> formal,
              org.springframework.beans.factory.ObjectProvider<ListingHrRegisteredProperty> property,
              org.springframework.beans.factory.ObjectProvider<ListingHrReturnedTransfer> returned,
              org.springframework.beans.factory.ObjectProvider<ListingHrPendingSigning> pending,ListingHrWaitlistResponsibility waitlist){
        var homes=property.getIfAvailable();
        var domain=new ListingHrVacantDomain(jdbc,scope,e.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class),pin(e,"marketing"),
                pin(e,"auth"),Clock.systemUTC(),()->ctx.getBean("requestMappingHandlerMapping",RequestMappingHandlerMapping.class)
                .getHandlerMethods().entrySet().stream().noneMatch(row->
                        !com.bkanent.listing.controller.ListingSigningWaitlistController.class.equals(row.getValue().getBeanType())
                        &&(waitlist(row.getValue().getBeanType().getName())||waitlist(row.getValue().getMethod().getName())
                            ||row.getKey().getPatternValues().stream().anyMatch(ListingHrVacantConfiguration::waitlist))),
                formal.getIfAvailable(),homes,returned.getIfAvailable(),pending.getIfAvailable());
        domain.bindWaitlist(waitlist);
        var commissions=ctx.getBeanProvider(ListingHrCommissionResponsibility.class).getIfAvailable();
        if(commissions!=null)domain.bindCommissions(commissions);
        if(e.getProperty("handoff.hr-rehearsal.listing-completed-trade-enabled",Boolean.class,false)){
            if(homes==null)throw new IllegalStateException("原成交凭证必须复用本域原挂牌原店证");
            domain.bindCompletedTrade(new ListingHrCompletedTradeScope(jdbc,homes,visibility,pin(e,"source-listing"),pin(e,"marketing"),key(e),Clock.systemUTC()));
        }
        return domain;
    }
    private static boolean waitlist(String word){
        var check=word.toLowerCase(Locale.ROOT);
        return check.contains("waitlist")||check.contains("wait-list")||check.contains("standby")||check.contains("signingcandidate")||check.contains("候补");
    }
    @Bean
    ServiceBean<HrHandoffListingVacantRpc> hrListingExecution(ListingHrVacantDomain domain,Environment e,ApplicationContext ctx){
        var signer=pin(e,"source-listing");var market=pin(e,"marketing");var auth=pin(e,"auth");
        if(signer.key().equals(market.key())||signer.key().equals(auth.key()))throw new IllegalStateException("Listing 域签名密钥必须独立");
        var service=new ServiceBean<HrHandoffListingVacantRpc>(ctx);
        service.setInterface(HrHandoffListingVacantRpc.class);service.setRef(provider(domain,market,signer,key(e),Clock.systemUTC()));service.setRegister(false);
        service.setVersion(HrHandoffListingVacantRpc.VERSION);service.setGroup(HrHandoffListingVacantRpc.GROUP);
        service.setSerialization("fastjson2ctor");service.setPreferSerialization("fastjson2ctor");return service;
    }
    private static PrivateKey key(Environment e){
        return ServiceIdentityCrypto.loadPrivateKey(Path.of(e.getRequiredProperty(P+"source-listing.private-key-file")));
    }
    static HrHandoffListingVacantRpc provider(ListingHrVacantDomain domain,Pin market,Pin signer,PrivateKey key,Clock clock) {
        var probe="bkanent:listing:hr-case-domain-key-check:v1";
        if(!ServiceIdentityCrypto.verify(probe,AuthzContract.ALGORITHM,new byte[0],
                ServiceIdentityCrypto.sign(probe,AuthzContract.ALGORITHM,new byte[0],key),signer.key()))throw new IllegalStateException("Listing 配对密钥不匹配");
        return new HrHandoffListingVacantRpc() {
            @Override public SourceSeal source(ScopeRequest request){
                verifyRead(request,Read.SOURCE);
                var cuts=domain.source(request.target());
                verifyRead(request,Read.SOURCE);
                long at=clock.instant().getEpochSecond();
                var u=new SourceSeal(Domain.LISTING,caseKey(request.target()),request.nonce(),cuts,at,request.expires(),signer.id(),null);
                return new SourceSeal(u.domain(),u.caseKey(),u.nonce(),cuts,at,u.expires(),u.keyId(),
                        sign("bkanent:hr-handoff:completion:v1:source:listing",u.bytes()));
            }
            @Override public HrHandoffAuthorityRpc.RightsSeal rights(ScopeRequest request){
                verifyRead(request,Read.RIGHTS);
                var t=request.target();var back=request.previous();
                back.verify(Domain.LISTING,caseKey(t),back.nonce(),signer,clock.instant());
                var current=HrHandoffCompletionEvidence.sourceDigest(Domain.LISTING,caseKey(t),domain.source(t));
                if(!current.equals(back.stableDigest()))throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
                verifyRead(request,Read.RIGHTS);
                var now=clock.instant();back.verify(Domain.LISTING,caseKey(t),back.nonce(),signer,now);
                long at=now.getEpochSecond(),end=Math.min(back.expires(),request.expires());
                if(end<=at)throw new AuthzException(AuthzErrorCode.EXPIRED);
                // 空域不要求原渠道或任何职能部门许可；Auth 仍独立核唯一原店接手人。
                var u=new HrHandoffAuthorityRpc.RightsSeal(Domain.LISTING,t.binding(),t.source().receiver(),current,List.of(),back.nonce(),at,end,signer.id(),null);
                return new HrHandoffAuthorityRpc.RightsSeal(u.domain(),u.target(),u.recipient(),current,u.departments(),u.nonce(),at,end,u.keyId(),
                        sign("bkanent:domain-to-auth:hr-case-rights:v1:listing",u.bytes()));
            }
            private void verifyRead(ScopeRequest request,Read op){
                if(request==null||market.key().equals(signer.key()))throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
                request.verify(op,market,clock.instant());
            }
            private String caseKey(Target t){return HrHandoffCompletionEvidence.caseKey(t.source(),t.originalStore());}
            private String sign(String p,byte[] body){return ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(p,AuthzContract.ALGORITHM,body,key));}
            @Override public CompletedTradeProof completedTrade(CompletedTradeRead request){
                if(request==null||market.key().equals(signer.key()))throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
                request.verify(market,clock.instant());
                var member=domain.completedTrade(request);
                request.verify(market,clock.instant());
                return CompletedTradeProof.sign(request,member.item().opaqueRef(),member.status(),clock.instant(),signer,key);
            }
            @Override public DomainReceipt apply(Order request){
            if(request==null)throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            String actual=domain.apply(request);
            long now=clock.instant().getEpochSecond();
            if(now>=request.expires())throw new AuthzException(AuthzErrorCode.EXPIRED);
            var completed=new DomainReceipt(Domain.LISTING,request.effect(),request.target().binding(),request.approved(),request.source(),
                    request.nonce(),actual,now,request.expires(),signer.id(),null);
            String purpose="bkanent:hr-handoff:completion:v1:domain:listing:"+HrHandoffCompletionEvidence.purposeToken(completed.effect());
            var signed=ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(purpose,AuthzContract.ALGORITHM,completed.bytes(),key));
            return new DomainReceipt(completed.domain(),completed.effect(),completed.target(),completed.approvedDecision(),completed.sourceDigest(),
                    completed.nonce(),completed.receiptId(),completed.issued(),completed.expires(),completed.keyId(),signed);
            }
        };
    }
    private static Pin pin(Environment e,String name){return new Pin(e.getRequiredProperty(P+name+".key-id"),
            ServiceIdentityCrypto.decodePublicKey(e.getRequiredProperty(P+name+".public-key")));}
}
