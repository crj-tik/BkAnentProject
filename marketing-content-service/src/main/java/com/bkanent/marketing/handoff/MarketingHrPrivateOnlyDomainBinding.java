package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.authz.HrHandoffCustomerOriginRpc.CaseSource;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.nio.file.Path;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;

/** 只有实际隔离版存在完整原生范围与可执行私图经办时才接总域，无法证明继续待核。 */
@Configuration(proxyBeanMethods=false)
@Profile(HrHandoffIngress.PROFILE)
@ConditionalOnProperty(name={HrHandoffIngress.SWITCH,MarketingHrCaseWorkflow.SWITCH,HrHandoffAuthorityRpc.SWITCH,
    "handoff.hr-rehearsal.media-origin-enabled","handoff.hr-rehearsal.private-import-origin-enabled",
    "handoff.hr-rehearsal.marketing-private-use-enabled","handoff.hr-rehearsal.marketing-private-only-domain-enabled"},havingValue="true")
class MarketingHrPrivateOnlyDomainBinding {
    private static final String P="handoff.hr-rehearsal.case-authority.";
    private static final String COMPLETION="bkanent:hr-handoff:completion:v1:";
    record NativeSource(MarketingHrPrivateOnlyScope scope,MarketingHrDirectSourceEffect writer,Pin local,Pin market,Pin auth,
                        PrivateKey key,Clock clock,MarketingHrWorkflowSaveResponsibility drafts){}
    @Bean
    NativeSource hrMarketingNativeSource(JdbcTemplate jdbc,Environment env,com.fasterxml.jackson.databind.ObjectMapper json,
            org.springframework.beans.factory.ObjectProvider<com.bkanent.marketing.campaign.MarketingHrInternalCaseMq> internalMq){
        HandoffIsolatedAdminSupport.requireLoopback(env);
        HrHandoffManagedStorage.require(jdbc.getDataSource(),HrHandoffManagedStorage.Domain.MARKETING);
        long company=env.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class);
        var local=pin(env,"source-marketing");var market=pin(env,"marketing");
        var auth=pin(env,"auth");
        var key=ServiceIdentityCrypto.loadPrivateKey(Path.of(env.getRequiredProperty(P+"source-marketing.private-key-file")));
        var clock=Clock.systemUTC();var writer=new MarketingHrDirectSourceEffect(jdbc,company,market,auth,clock);
        writer.bindSuccessor(new MarketingHrSuccessorResponsibility(jdbc));
        boolean reviews=env.getProperty(HrHandoffStoreDraftJoin.REVIEW_SWITCH,Boolean.class,false);
        var drafts=env.getProperty(MarketingHrWorkflowSaveResponsibility.SWITCH,Boolean.class,false)
                ?new MarketingHrWorkflowSaveResponsibility(jdbc,json,market,clock,reviews):null;
        if(drafts!=null)drafts.bindSuccessor(writer);
        if(reviews&&(drafts==null||!env.getProperty("handoff.hr-rehearsal.workflow-review-origin-enabled",Boolean.class,false)))
            throw new IllegalStateException("原 STORE 双端审核账未启用");
        if(drafts!=null&&!env.getProperty("handoff.hr-rehearsal.workflow-save-origin-enabled",Boolean.class,false))
            throw new IllegalStateException("受管原店 SAVE 来源未启用");
        var scope=new MarketingHrPrivateOnlyScope(jdbc,company,new MarketingHrNativeLibraryCoverage(jdbc,company),writer,drafts,
            env.getProperty("handoff.hr-rehearsal.marketing-linked-direct-case-enabled",Boolean.class,false));
        if(env.getProperty("handoff.hr-rehearsal.marketing-completed-trade-case-enabled",Boolean.class,false)){
            if(drafts==null)throw new IllegalStateException("成交稿接续需要现有多成员正式回执库");
            var trade=new MarketingHrTradeCaseResponsibility(jdbc,internalMq.getIfAvailable());trade.bindSuccessor(writer);scope.bindTrade(trade);
        }
        if(env.getProperty("handoff.hr-rehearsal.marketing-site-loss-enabled",Boolean.class,false)){
            if(drafts==null||!env.getProperty("marketing.publication.application-v2-site.enabled",Boolean.class,false))
                throw new IllegalStateException("同案站内失权必须接实际展示与整版回执");
            var site=new MarketingHrSiteLoss(jdbc);site.bindSuccessor(writer);scope.bindSite(site);
        }
        if(env.getProperty(com.bkanent.marketing.campaign.PublicationFollowUpEvidence.SWITCH,Boolean.class,false)){
            if(drafts==null||!env.getProperty("marketing.publication.application-v2.enabled",Boolean.class,false))
                throw new IllegalStateException("新版营销交接必须使用已受理申请和正式多成员回执");
            new com.bkanent.marketing.campaign.PublicationFollowUpEvidence(jdbc,json).requireInstalled();
            scope.bindPublications(new MarketingHrPublicationV2FollowUp(jdbc,json,writer));
        }
        return new NativeSource(scope,writer,local,market,auth,key,clock,drafts);
    }
    @Bean(name="hrMarketingDomainBinding")
    MarketingHrCaseWorkflow.DomainBinding binding(NativeSource source){
        return new MarketingHrCaseWorkflow.DomainBinding(source.local(),port(source.scope(),source.writer(),source.local(),source.market(),source.auth(),
                source.key(),source.clock(),source.drafts()));
    }
    static MarketingHrCaseWorkflow.DomainPort port(MarketingHrPrivateOnlyScope scope,MarketingHrDirectSourceEffect writer,
            Pin local,Pin market,Pin auth,PrivateKey key,Clock clock){
        return port(scope,writer,local,market,auth,key,clock,null);
    }
    static MarketingHrCaseWorkflow.DomainPort port(MarketingHrPrivateOnlyScope scope,MarketingHrDirectSourceEffect writer,
            Pin local,Pin market,Pin auth,PrivateKey key,Clock clock,MarketingHrWorkflowSaveResponsibility drafts){
        if(new HashSet<>(List.of(local.key(),market.key(),auth.key())).size()!=3)throw denied();
        String purpose="bkanent:marketing:hr-private-scope:boot:v1";
        if(!ServiceIdentityCrypto.verify(purpose,AuthzContract.ALGORITHM,new byte[0],
                ServiceIdentityCrypto.sign(purpose,AuthzContract.ALGORITHM,new byte[0],key),local.key()))
            throw new IllegalStateException("本域私图隔离源签名密钥不配对");
        return new MarketingHrCaseWorkflow.DomainPort() {
            @Override public SourceSeal read(CaseSource source,long store,UUID challenge) {
                return readCurrent(new Target(source,store,1,HrHandoffCompletionEvidence.digest("marketing-private-native-source-only")),challenge);
            }
            @Override public SourceSeal readCurrent(Target t,UUID challenge) {
                var cut=scope.collect(t);long now=clock.instant().getEpochSecond();
                var u=new SourceSeal(Domain.MARKETING,caseKey(t),challenge,cut.families(),now,now+8,local.id(),null);
                return new SourceSeal(u.domain(),u.caseKey(),u.nonce(),u.cuts(),u.issued(),u.expires(),u.keyId(),
                    sign(COMPLETION+"source:marketing",u.bytes()));
            }
            @Override public HrHandoffAuthorityRpc.RightsSeal verifyRecipient(Target t,SourceSeal source) {
                source.verify(Domain.MARKETING,caseKey(t),source.nonce(),local,clock.instant());
                var cut=scope.collect(t);var now=clock.instant();
                source.verify(Domain.MARKETING,caseKey(t),source.nonce(),local,now);
                if(!source.stableDigest().equals(cut.digest()))throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
                // 没有营销部门/渠道移交。Auth 仍核当前同店本人、原门店和现有私用权限。
                var u=new HrHandoffAuthorityRpc.RightsSeal(Domain.MARKETING,t.binding(),t.source().receiver(),cut.digest(),
                    List.of(),source.nonce(),now.getEpochSecond(),source.expires(),local.id(),null);
                return new HrHandoffAuthorityRpc.RightsSeal(u.domain(),u.target(),u.recipient(),u.sourceDigest(),
                    u.departments(),u.nonce(),u.issued(),u.expires(),u.keyId(),sign("bkanent:domain-to-auth:hr-case-rights:v1:marketing",u.bytes()));
            }
            @Override public MarketingHrCaseWorkflow.ActivationFence activationFence(Target t,String manifest,String prepared,long broker){
                var bundle=drafts==null?null:writer.bundleActivationFence(t,manifest,prepared,broker,scope);
                return bundle!=null?bundle:writer.directActivationFence(t,manifest,prepared,broker,scope.directEnabled());
            }
            @Override public DomainReceipt execute(MarketingHrCaseWorkflow.WorkOrder order) {throw denied();}
            @Override public DomainReceipt executeVerified(MarketingHrCaseWorkflow.WorkOrder order,UserSeal act,String prepared,
                    MarketingHrCaseWorkflow.ExecutionEvidence envelope){
                if(order==null||order.domain()!=Domain.MARKETING||order.effect()==null||act==null||envelope==null
                    ||!HrHandoffCompletionEvidence.digest(envelope.manifest()).equals(order.target().manifestDigest())
                    ||(order.effect()==Effect.PREPARED_NO_EFFECT?!act.equals(envelope.review()):
                       !act.equals(envelope.activation())||!Objects.equals(prepared,envelope.prepared().get(Domain.MARKETING))))throw denied();
                order.verify(market,clock);
                // 有非空权利域的已承诺重试从真正的同版准备恢复，不能因为合法撤权永远停在 APPLYING。
                String receipt=writer.tryCommittedBundle(order,act,prepared,scope,drafts);
                if(receipt==null&&order.effect()==Effect.EFFECTIVE&&drafts!=null&&scope.directEnabled())
                    receipt=writer.tryCommittedDirect(order,act,prepared,scope,drafts);
                if(receipt==null){
                    var cut=scope.collect(order.target());
                    if(!order.sourceDigest().equals(cut.digest()))throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
                    if(cut.bundle()&&order.effect()!=Effect.PREPARED_NO_EFFECT)throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
                    receipt=cut.bundle()?writer.prepareBundle(order,act,cut,scope,drafts)
                            :cut.image()!=null&&cut.draft()!=null?writer.stepMixed(order,act,cut,prepared,scope,drafts)
                            :cut.draft()==null?writer.stepPrivate(order,act,cut.image(),prepared,()->scope.checkedApply(order,cut.image(),null))
                            :drafts.step(order,act,cut.draft(),prepared,()->scope.checkedApply(order,null,cut.draft()),writer);
                }
                order.verify(market,clock);
                var u=new DomainReceipt(Domain.MARKETING,order.effect(),order.target().binding(),order.approvedDecision(),
                    order.sourceDigest(),order.nonce(),receipt,clock.instant().getEpochSecond(),order.expires(),local.id(),null);
                return new DomainReceipt(u.domain(),u.effect(),u.target(),u.approvedDecision(),u.sourceDigest(),u.nonce(),u.receiptId(),
                    u.issued(),u.expires(),u.keyId(),sign(COMPLETION+"domain:marketing:"+HrHandoffCompletionEvidence.purposeToken(u.effect()),u.bytes()));
            }
            private String sign(String p,byte[] b){return ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(p,AuthzContract.ALGORITHM,b,key));}
            private String caseKey(Target t){return HrHandoffCompletionEvidence.caseKey(t.source(),t.originalStore());}
        };
    }
    private static Pin pin(Environment e,String n){return new Pin(e.getRequiredProperty(P+n+".key-id"),
        ServiceIdentityCrypto.decodePublicKey(e.getRequiredProperty(P+n+".public-key")));}
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
}
