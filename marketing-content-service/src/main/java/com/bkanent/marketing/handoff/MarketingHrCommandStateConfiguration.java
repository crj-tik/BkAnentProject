package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.time.Clock;
import java.time.Instant;
import org.apache.dubbo.config.spring.ServiceBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;

/** 原案内部状态权威，不产生授权或替域写入业务。旧状态入口原样。 */
@Configuration(proxyBeanMethods=false)
@Profile(HrHandoffIngress.PROFILE)
@ConditionalOnProperty(name={HrHandoffIngress.SWITCH,MarketingHrCaseWorkflow.SWITCH,HrHandoffCommandStateRpc.SWITCH,
        "handoff.hr-rehearsal.activate-four-domain-registry"},havingValue="true")
class MarketingHrCommandStateConfiguration {
    @Bean
    ServiceBean<HrHandoffCommandStateRpc> hrCommandState(JdbcTemplate jdbc,Environment env,ApplicationContext ctx,
            MarketingHrCaseWorkflow.Bindings bindings){
        HandoffIsolatedAdminSupport.requireLoopback(env);
        var ledger=new MarketingHrCaseLedger(jdbc,env.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class));
        var service=new ServiceBean<HrHandoffCommandStateRpc>(ctx);
        service.setInterface(HrHandoffCommandStateRpc.class);service.setGroup(HrHandoffCommandStateRpc.GROUP);
        service.setVersion(HrHandoffCommandStateRpc.VERSION);service.setRegister(false);
        service.setSerialization("fastjson2ctor");service.setPreferSerialization("fastjson2ctor");
        service.setRef(provider(ledger,bindings,Clock.systemUTC()));
        return service;
    }
    static HrHandoffCommandStateRpc provider(MarketingHrCaseLedger ledger,MarketingHrCaseWorkflow.Bindings bindings,Clock clock){
        var pins=new java.util.EnumMap<Domain,Pin>(Domain.class);
        for(var d:Domain.values())pins.put(d,bindings.domains().get(d).pin());
        return provider(ledger,bindings.authPin(),pins,bindings.marketingId(),bindings.marketingSigner(),clock);
    }
    static HrHandoffCommandStateRpc provider(MarketingHrCaseLedger ledger,Pin auth,java.util.Map<Domain,Pin> actualDomains,
            String marketId,java.security.PrivateKey signer,Clock clock){
        var domains=java.util.Map.copyOf(actualDomains);
        if(!domains.keySet().equals(java.util.EnumSet.allOf(Domain.class)))throw denied();
        return q->{
            if(q==null)throw denied();
            boolean domainQuery=q.purpose()==HrHandoffCommandStateRpc.Purpose.RELEASE_PARTIAL||q.purpose()==HrHandoffCommandStateRpc.Purpose.COMMITTED_EFFECT;
            Pin caller=domainQuery?domains.get(q.domain()):auth;
            q.verify(caller,clock.instant());
            var exact=ledger.commandState(q);var pending=exact.pending();var intent=pending.receipt();
            // 原待核事实本身是真实Auth原签名；历史验签不产生新的活授权。
            intent.verify(q.target(),q.request(),pending.actor(),pending.accept(),auth,Instant.ofEpochSecond(intent.issued()));
            String approval=null;
            if(!domainQuery&&clock.instant().getEpochSecond()>=intent.deadline())
                throw new AuthzException(AuthzErrorCode.EXPIRED);
            if(q.purpose()==HrHandoffCommandStateRpc.Purpose.AUTH_APPROVED||q.purpose()==HrHandoffCommandStateRpc.Purpose.COMMITTED_EFFECT){
                try{
                    var a=exact.approval();var row=exact.approvalWire().split("\\n",-1);
                    if(row.length!=7)throw denied();
                    long issued=Long.parseLong(row[1]),expires=Long.parseLong(row[2]);
                    if(issued>clock.instant().getEpochSecond())throw denied();
                    var seal=new UserSeal(Action.INDEPENDENT_REVIEW,q.target().binding(),a.request(),a.actor(),Long.parseLong(row[6]),
                            row[0],row[3],issued,expires,row[4],row[5]);
                    seal.verify(Action.INDEPENDENT_REVIEW,q.target(),a.request(),a.actor(),row[0],pending.accept(),auth,Instant.ofEpochSecond(issued));
                    approval=digest(Action.INDEPENDENT_REVIEW.name()+"\n"+q.target().binding()+"\n"+a.actor()+"\n"+a.request()+"\n"+pending.accept());
                    if(!approval.equals(a.digest()))throw denied();
                    if(q.purpose()==HrHandoffCommandStateRpc.Purpose.COMMITTED_EFFECT){
                        var actual=exact.activation();var act=exact.activationWire().split("\n",-1);
                        if(actual==null||act.length!=7||exact.prepared().size()!=Domain.values().length||Long.parseLong(act[6])!=seal.recipientBroker())throw denied();
                        var commit=new UserSeal(Action.ACTIVATE,q.target().binding(),actual.request(),actual.actor(),Long.parseLong(act[6]),act[0],act[3],
                                Long.parseLong(act[1]),Long.parseLong(act[2]),act[4],act[5]);
                        var fence=digest(approval+"\n"+String.join("\n",java.util.Arrays.stream(Domain.values()).map(exact.prepared()::get).toList()));
                        commit.verify(Action.ACTIVATE,q.target(),HrHandoffAuthorityRpc.activationKey(q.target(),a.request()),a.actor(),
                                seal.originalRequestDigest(),fence,auth,Instant.ofEpochSecond(commit.issued()));
                        if(commit.issued()>clock.instant().getEpochSecond())throw denied();
                    }
                }catch(IllegalArgumentException bad){throw denied();}
            }
            q.verify(caller,clock.instant());
            return HrHandoffCommandStateRpc.Proof.sign(q,approval,clock.instant(),marketId,signer);
        };
    }
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
}
