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
                // 首次盘点挑战尚无可确认版本；回票不签候选版本的权力。
                return readCurrent(new Target(exact,store,1,HrHandoffCompletionEvidence.digest("customer-native-source-only")),challenge);
            }
            @Override public SourceSeal readCurrent(Target target,UUID challenge) {
                check(target.source());
                var wire=HrHandoffCustomerDomainRpc.Cut.sign(HrHandoffCustomerDomainRpc.Read.SOURCE,target,null,challenge,clock.instant(),market.id(),signer);
                return readTransport(()->rpc.source(wire));
            }
            @Override public HrHandoffAuthorityRpc.RightsSeal verifyRecipient(Target target,SourceSeal proof) {
                check(target.source());
                var wire=HrHandoffCustomerDomainRpc.Cut.sign(HrHandoffCustomerDomainRpc.Read.RIGHTS,target,proof,UUID.randomUUID(),clock.instant(),market.id(),signer);
                return readTransport(()->rpc.rights(wire));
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
    // 当前只读传输故障不是无权，也不是空清单；沿用既有503，不重发业务写。
    static <T> T readTransport(java.util.function.Supplier<T> read){
        try{return read.get();}
        catch(org.apache.dubbo.rpc.RpcException failed){
            if(failed.isTimeout()||failed.isNetwork()||failed.isNoInvokerAvailableAfterFilter())
                throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            throw failed;
        }
    }
    private static AuthzException denied(){ return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
}
