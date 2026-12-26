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

/** 真实中央到 Listing 特定空域的连接。其他域没有可证范围绝不激活整案。 */
@Configuration(proxyBeanMethods=false)
@Profile(HrHandoffIngress.PROFILE)
@ConditionalOnProperty(name={HrHandoffIngress.SWITCH,MarketingHrCaseWorkflow.SWITCH,HrHandoffListingVacantRpc.SWITCH,
        HrHandoffEffectiveVisibilityRpc.SWITCH},havingValue="true")
class MarketingHrListingExecutionConfiguration {
    private static final String P="handoff.hr-rehearsal.case-authority.";
    @DubboReference(group=HrHandoffListingVacantRpc.GROUP,version=HrHandoffListingVacantRpc.VERSION,retries=0,timeout=2200,check=false,
        parameters={"serialization=fastjson2ctor"})
    private HrHandoffListingVacantRpc rpc;
    @Bean ListingWriter hrListingWriter(Environment e){
        HandoffIsolatedAdminSupport.requireLoopback(e);
        return new ListingWriter(rpc,pin(e,"marketing"),pin(e,"source-listing"),
            ServiceIdentityCrypto.loadPrivateKey(Path.of(e.getRequiredProperty(P+"marketing.private-key-file"))),Clock.systemUTC());
    }
    @Bean
    @ConditionalOnProperty(name="handoff.hr-rehearsal.marketing-completed-trade-case-enabled",havingValue="true")
    com.bkanent.marketing.draft.MarketingHrTradeContinuation.CompletedSource hrTradeSource(JdbcTemplate jdbc,Environment env,
            ListingWriter backend,MarketingHrCaseWorkflow workflow){
        var ledger=new MarketingHrCaseLedger(jdbc,env.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class));
        return (ref,version,target,actor,company,store,broker,listing,listingVersion,basis)->{
            var t=ledger.visibleTargetIfComplete(ref,version,target);
            if(t==null||t.source().company()!=company||t.originalStore()!=store||t.source().receiver()!=actor
                    ||workflow.requireCommittedAuthority(t).recipientBroker()!=broker)throw denied();
            var receipts=ledger.receipts(t,Effect.EFFECTIVE);
            if(receipts.size()!=Domain.values().length)throw denied();
            var q=HrHandoffListingVacantRpc.CompletedTradeRead.sign(t,broker,receipts.get(Domain.LISTING),listing,listingVersion,basis,
                    backend.clock().instant(),backend.marketing(),backend.signer());
            var exact=backend.rpc().completedTrade(q);
            if(exact==null)throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            exact.verify(q,backend.listing(),backend.clock().instant());
            if(!exact.member().equals(HrHandoffStoreDraftJoin.completedListingPointer(t,listing,listingVersion,basis))
                    ||!t.equals(ledger.visibleTargetIfComplete(ref,version,target)))throw denied();
            AuthzRequestScope.requireCurrent();
            return new com.bkanent.common.listing.ListingMarketingCandidatePage.Item(
               new com.bkanent.common.listing.ListingRef("legacy-local",Long.toString(listing)),"SOLD","COMPLETED_CASE",
                 "listing-v"+listingVersion,backend.clock().instant().toString(),basis,exact.listingStatus());
        };
    }
    @Bean(name="hrListingDomainBinding")
    @ConditionalOnProperty(name={HrHandoffListingVacantRpc.COVERAGE_SWITCH,"handoff.hr-rehearsal.listing-scope-admission-enabled"},havingValue="true")
    MarketingHrCaseWorkflow.DomainBinding hrListingDomainBinding(JdbcTemplate jdbc,Environment e,ListingWriter writer){
        long company=e.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class);
        return new MarketingHrCaseWorkflow.DomainBinding(writer.listing(),new MarketingHrCaseWorkflow.DomainPort(){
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
                        ?checked.action()!=Action.ACTIVATE||prepared==null||!prepared.equals(evidence.prepared().get(Domain.LISTING))
                        :checked.action()!=Action.INDEPENDENT_REVIEW||prepared!=null))throw denied();
                return writer.apply(w,evidence);
            }
        });
    }
    record ListingWriter(HrHandoffListingVacantRpc rpc,Pin marketing,Pin listing,PrivateKey signer,Clock clock) {
        SourceSeal readVacant(JdbcTemplate jdbc,long company,HrHandoffCustomerOriginRpc.CaseSource exact,long store,UUID challenge) {
            return readTarget(jdbc,company,new Target(exact,store,1,HrHandoffCompletionEvidence.digest("listing-native-vacant-source-only")),challenge);
        }
        SourceSeal readTarget(JdbcTemplate jdbc,long company,Target target,UUID challenge) {
            var exact=target.source();long store=target.originalStore();
            check(jdbc,company,exact);
            var query=HrHandoffListingVacantRpc.ScopeRequest.sign(HrHandoffListingVacantRpc.Read.SOURCE,target,null,challenge,clock.instant(),marketing,signer);
            var reply=rpc.source(query);
            if(reply==null)throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            reply.verify(Domain.LISTING,HrHandoffCompletionEvidence.caseKey(exact,store),challenge,listing,clock.instant());
            check(jdbc,company,exact);
            return reply;
        }
        HrHandoffAuthorityRpc.RightsSeal verifyVacantRights(JdbcTemplate jdbc,long company,Target t,SourceSeal prior) {
            check(jdbc,company,t.source());
            prior.verify(Domain.LISTING,HrHandoffCompletionEvidence.caseKey(t.source(),t.originalStore()),prior.nonce(),listing,clock.instant());
            var q=HrHandoffListingVacantRpc.ScopeRequest.sign(HrHandoffListingVacantRpc.Read.RIGHTS,t,prior,UUID.randomUUID(),clock.instant(),marketing,signer);
            var out=rpc.rights(q);
            if(out==null)throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            out.verify(t,prior,listing,clock.instant());
            check(jdbc,company,t.source());
            return out;
        }
        private void check(JdbcTemplate jdbc,long company,HrHandoffCustomerOriginRpc.CaseSource exact){
            if(exact==null||marketing.key().equals(listing.key())||!exact.equals(
                    MarketingHrCustomerOriginLookup.loadPendingCase(jdbc,company,exact.caseRef())))throw denied();
        }
        DomainReceipt apply(MarketingHrCaseWorkflow.WorkOrder w,MarketingHrCaseWorkflow.ExecutionEvidence evidence) {
            if(w==null||evidence==null||w.domain()!=Domain.LISTING ||marketing.key().equals(listing.key()))throw denied();
            w.verify(marketing,clock);
            var q=HrHandoffListingVacantRpc.sign(w.effect(),w.target(),evidence.manifest(),w.approvedDecision(),w.sourceDigest(),
                   w.nonce(),w.issued(),w.expires(),evidence.accept(),evidence.review(),evidence.activation(),evidence.prepared(),marketing,signer);
            var result=rpc.apply(q);
            if(result==null)throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            result.verify(Domain.LISTING,w.effect(),w.target(),w.approvedDecision(),w.sourceDigest(),w.nonce(),listing,clock.instant());
            return result;
        }
    }
    private static Pin pin(Environment e,String name){return new Pin(e.getRequiredProperty(P+name+".key-id"),
            ServiceIdentityCrypto.decodePublicKey(e.getRequiredProperty(P+name+".public-key")));}
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
}
