package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.nio.file.Path;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;

/** 真实中央到 Agent 执行通道。它不是本域的范围/权利签发端，不能单独注册 DomainBinding。 */
@Configuration(proxyBeanMethods=false)
@Profile(HrHandoffIngress.PROFILE)
@ConditionalOnProperty(name={HrHandoffIngress.SWITCH,MarketingHrCaseWorkflow.SWITCH,HrHandoffAgentExecutionRpc.SWITCH,
        HrHandoffEffectiveVisibilityRpc.SWITCH},havingValue="true")
class MarketingHrAgentExecutionConfiguration {
    private static final String P="handoff.hr-rehearsal.case-authority.";
    @DubboReference(group=HrHandoffAgentExecutionRpc.GROUP,version=HrHandoffAgentExecutionRpc.VERSION,retries=0,timeout=2200,check=false,
        parameters={"serialization=fastjson2ctor"})
    private HrHandoffAgentExecutionRpc rpc;
    @Bean AgentWriter hrAgentWriter(Environment e){
        HandoffIsolatedAdminSupport.requireLoopback(e);
        return new AgentWriter(rpc,pin(e,"marketing"),pin(e,"source-agent"),
            ServiceIdentityCrypto.loadPrivateKey(Path.of(e.getRequiredProperty(P+"marketing.private-key-file"))),Clock.systemUTC());
    }
    @Bean(name="hrAgentDomainBinding")
    @ConditionalOnProperty(name={HrHandoffAgentExecutionRpc.COVERAGE_SWITCH,"handoff.hr-rehearsal.agent-scoped-admission-enabled"},havingValue="true")
    MarketingHrCaseWorkflow.DomainBinding hrAgentDomainBinding(JdbcTemplate jdbc,Environment e,AgentWriter writer){
        long company=e.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class);
        return new MarketingHrCaseWorkflow.DomainBinding(writer.agent(),new MarketingHrCaseWorkflow.DomainPort(){
            @Override public SourceSeal read(HrHandoffCustomerOriginRpc.CaseSource exact,long store,UUID challenge){
                return writer.readVacant(jdbc,company,exact,store,challenge);
            }
            @Override public SourceSeal readCurrent(Target target,UUID challenge){
                return writer.readTarget(jdbc,company,target,challenge);
            }
            @Override public HrHandoffAuthorityRpc.RightsSeal verifyRecipient(Target exact,SourceSeal snapshot){
                return writer.verifyVacantRights(jdbc,company,exact,snapshot);
            }
            @Override public DomainReceipt execute(MarketingHrCaseWorkflow.WorkOrder w){throw denied();}
            @Override public DomainReceipt executeVerified(MarketingHrCaseWorkflow.WorkOrder w,UserSeal checked,String prepared,
                    MarketingHrCaseWorkflow.ExecutionEvidence evidence){
                writer.check(jdbc,company,w.target().source());
                if(checked==null||evidence==null||(w.effect()==Effect.EFFECTIVE
                        ?checked.action()!=Action.ACTIVATE||prepared==null||!prepared.equals(evidence.prepared().get(Domain.AGENT))
                        :checked.action()!=Action.INDEPENDENT_REVIEW||prepared!=null))throw denied();
                return writer.apply(w,evidence);
            }
        });
    }
    record AgentWriter(HrHandoffAgentExecutionRpc rpc,Pin marketing,Pin agent,PrivateKey signer,Clock clock) {
        SourceSeal readVacant(JdbcTemplate jdbc,long company,HrHandoffCustomerOriginRpc.CaseSource exact,long store,UUID challenge) {
            return readTarget(jdbc,company,new Target(exact,store,1,HrHandoffCompletionEvidence.digest("agent-native-vacant-source-only")),challenge);
        }
        SourceSeal readTarget(JdbcTemplate jdbc,long company,Target target,UUID challenge) {
            var exact=target.source();long store=target.originalStore();
            check(jdbc,company,exact);
            var query=HrHandoffAgentExecutionRpc.ScopeRequest.sign(HrHandoffAgentExecutionRpc.Read.SOURCE,target,null,challenge,clock.instant(),marketing,signer);
            var reply=rpc.source(query);
            if(reply==null)throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            reply.verify(Domain.AGENT,HrHandoffCompletionEvidence.caseKey(exact,store),challenge,agent,clock.instant());
            check(jdbc,company,exact);
            return reply;
        }
        HrHandoffAuthorityRpc.RightsSeal verifyVacantRights(JdbcTemplate jdbc,long company,Target t,SourceSeal prior) {
            check(jdbc,company,t.source());
            prior.verify(Domain.AGENT,HrHandoffCompletionEvidence.caseKey(t.source(),t.originalStore()),prior.nonce(),agent,clock.instant());
            var q=HrHandoffAgentExecutionRpc.ScopeRequest.sign(HrHandoffAgentExecutionRpc.Read.RIGHTS,t,prior,UUID.randomUUID(),clock.instant(),marketing,signer);
            var out=rpc.rights(q);
            if(out==null)throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            out.verify(t,prior,agent,clock.instant());
            check(jdbc,company,t.source());
            return out;
        }
        private void check(JdbcTemplate jdbc,long company,HrHandoffCustomerOriginRpc.CaseSource exact){
            if(exact==null||marketing.key().equals(agent.key())||!exact.equals(
                    MarketingHrCustomerOriginLookup.loadPendingCase(jdbc,company,exact.caseRef())))throw denied();
        }
        DomainReceipt apply(MarketingHrCaseWorkflow.WorkOrder w,MarketingHrCaseWorkflow.ExecutionEvidence evidence) {
            if(w==null||evidence==null||w.domain()!=Domain.AGENT ||marketing.key().equals(agent.key()))throw denied();
            w.verify(marketing,clock);
            var q=HrHandoffAgentExecutionRpc.sign(w.effect(),w.target(),evidence.manifest(),w.approvedDecision(),w.sourceDigest(),
                   w.nonce(),w.issued(),w.expires(),evidence.accept(),evidence.review(),evidence.activation(),evidence.prepared(),marketing,signer);
            var result=rpc.apply(q);
            if(result==null)throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            result.verify(Domain.AGENT,w.effect(),w.target(),w.approvedDecision(),w.sourceDigest(),w.nonce(),agent,clock.instant());
            return result;
        }
    }
    private static Pin pin(Environment e,String name){return new Pin(e.getRequiredProperty(P+name+".key-id"),
            ServiceIdentityCrypto.decodePublicKey(e.getRequiredProperty(P+name+".public-key")));}
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
}
