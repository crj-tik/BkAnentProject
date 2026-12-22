package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.authz.HrHandoffCustomerOriginRpc.CaseSource;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.nio.file.Path;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.UUID;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;

/** 只注册 Customer 单域经核适配；只有另有真实其它域时，可作为正式编排成员。 */
@Configuration(proxyBeanMethods=false)
@Profile(HrHandoffIngress.PROFILE)
@ConditionalOnProperty(name={HrHandoffIngress.SWITCH,MarketingHrCaseWorkflow.SWITCH,HrHandoffCustomerDomainRpc.SWITCH},havingValue="true")
class MarketingHrCustomerDomainBinding {
    private static final String P="handoff.hr-rehearsal.case-authority.";
    @DubboReference(group=HrHandoffCustomerDomainRpc.GROUP,version=HrHandoffCustomerDomainRpc.VERSION,retries=0,timeout=2200,check=false,
            parameters={"serialization=fastjson2ctor"})
    private HrHandoffCustomerDomainRpc rpc;

    @Bean(name="hrCustomerDomainBinding")
    MarketingHrCaseWorkflow.DomainBinding binding(JdbcTemplate jdbc,Environment env) {
        HandoffIsolatedAdminSupport.requireLoopback(env);
        long company=env.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class);
        var domain=new Pin(env.getRequiredProperty(P+"source-customer.key-id"),ServiceIdentityCrypto.decodePublicKey(env.getRequiredProperty(P+"source-customer.public-key")));
        var market=new Pin(env.getRequiredProperty(P+"marketing.key-id"),ServiceIdentityCrypto.decodePublicKey(env.getRequiredProperty(P+"marketing.public-key")));
        var signer=ServiceIdentityCrypto.loadPrivateKey(Path.of(env.getRequiredProperty(P+"marketing.private-key-file")));
        return new MarketingHrCaseWorkflow.DomainBinding(domain,port(jdbc,company,rpc,market,signer,Clock.systemUTC()));
    }
    static MarketingHrCaseWorkflow.DomainPort port(JdbcTemplate jdbc,long company,HrHandoffCustomerDomainRpc rpc,Pin market,PrivateKey signer,Clock clock) {
        return new MarketingHrCaseWorkflow.DomainPort() {
            @Override public SourceSeal read(CaseSource exact,long store,UUID challenge) {
                check(exact);
                // 盘点挑战此时没有可供人确认的版本，只绑定 HR 原案、店和 nonce；回票不签候选版本的权力。
                var sourceOnly=new Target(exact,store,1,HrHandoffCompletionEvidence.digest("customer-native-source-only"));
                return rpc.source(HrHandoffCustomerDomainRpc.Cut.sign(HrHandoffCustomerDomainRpc.Read.SOURCE,sourceOnly,null,challenge,clock.instant(),market.id(),signer));
            }
            @Override public HrHandoffAuthorityRpc.RightsSeal verifyRecipient(Target target,SourceSeal proof) {
                check(target.source());
                return rpc.rights(HrHandoffCustomerDomainRpc.Cut.sign(HrHandoffCustomerDomainRpc.Read.RIGHTS,target,proof,UUID.randomUUID(),clock.instant(),market.id(),signer));
            }
            @Override public DomainReceipt execute(MarketingHrCaseWorkflow.WorkOrder o) { throw denied(); }
            @Override public DomainReceipt executeVerified(MarketingHrCaseWorkflow.WorkOrder o,UserSeal checked,String preparedReceipt) {
                if(o==null || o.domain()!=Domain.CUSTOMER || checked==null || o.effect()==null) throw denied();
                o.verify(market,clock); check(o.target().source());
                if(o.effect()==Effect.EFFECTIVE) {
                    if(checked.action()!=Action.ACTIVATE || preparedReceipt==null) throw denied();
                } else if(checked.action()!=Action.INDEPENDENT_REVIEW || preparedReceipt!=null) throw denied();
                return rpc.apply(HrHandoffCustomerDomainRpc.Write.sign(o.effect(),o.target(),o.approvedDecision(),o.sourceDigest(),preparedReceipt,checked,
                        o.nonce(),clock.instant(),market.id(),signer));
            }
            private void check(CaseSource c) {
                if(c==null || !c.equals(MarketingHrCustomerOriginLookup.loadPendingCase(jdbc,company,c.caseRef()))) throw denied();
            }
        };
    }
    private static AuthzException denied(){ return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
}
