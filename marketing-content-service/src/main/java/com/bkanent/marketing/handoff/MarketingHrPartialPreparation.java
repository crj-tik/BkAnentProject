package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;

/** 原营销素材/草稿/站内跟进同案局部准备；同一原物理图片的来源及已有权利共用一个占位。 */
final class MarketingHrPartialPreparation {
    private final HrHandoffLocalPartialPreparation journal;
    private final HrHandoffDomainPreparePageRpc port;
    private final HrHandoffDomainFinalPageRpc finalPort;
    private final HrHandoffCommittedPageRpc committedPort;
    MarketingHrPartialPreparation(JdbcTemplate jdbc,long company,Pin marketing,Pin auth,Pin local,PrivateKey signer,
                                  HrHandoffCommandStateRpc central,HrHandoffLocalSourceIndex index,
                                  MarketingHrPrivateOnlyScope nativeScope,Clock clock){
        journal=new HrHandoffLocalPartialPreparation(jdbc,Domain.MARKETING,company,marketing,auth,local,signer,central,index,
                new HrHandoffLocalPartialPreparation.NativePage(){
                    @Override public void lock(Target t){nativeScope.lockPartialScope(t);}
                    @Override public void requireOldScope(Target t){nativeScope.requireOldScope(t);}
                    @Override public void validate(Target t,HrHandoffLocalSourceIndex.Page p){nativeScope.validateSnapshotPage(t,p);}
                    @Override public List<HrHandoffLocalPartialPreparation.Resource> resources(HrHandoffLocalSourceIndex.Member m){
                        String kind=switch(m.kind()){
                            case "PRIVATE_IMAGE","DIRECT_IMAGE","DIRECT_PRIVATE_RIGHT" -> "IMAGE";
                            case "STORE_SAVE_DRAFT" -> "STORE_DRAFT";
                            case "TRADE_DRAFT","STATION_FOLLOWUP","SITE_LOSS_FOLLOWUP" -> m.kind();
                            default -> throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
                        };
                        return List.of(new HrHandoffLocalPartialPreparation.Resource(kind,m.locators().get(0)));
                    }
                    @Override public void requireOldResource(HrHandoffLocalPartialPreparation.Resource r){nativeScope.requireOldResource(r);}
                },clock);
        nativeScope.bindPartial(journal);
        port=new HrHandoffDomainPreparePageHandler(Domain.MARKETING,marketing,auth,local,signer,clock,
                (q,p)->local(observe(q,p)),(q,p)->local(prepare(q,p)));
        finalPort=new HrHandoffDomainFinalPageHandler(Domain.MARKETING,marketing,auth,local,signer,clock,journal::observeFinalPage,journal::finalizePage);
        committedPort=journal.bindCommitted(new HrHandoffLocalPartialPreparation.NativeCommitted(){
            @Override public void lock(Target t,HrHandoffLocalSourceIndex.Page p,Runnable actorLock){nativeScope.lockCommittedPage(t,p,actorLock);}
            @Override public List<HrHandoffCommittedPageJournal.ItemEffect> apply(HrHandoffCommittedPageRpc.Command q,HrHandoffLocalSourceIndex.Page p){return nativeScope.applyCommittedPage(q,p);}
            @Override public void complete(HrHandoffCommittedPageRpc.Command q,String effect){nativeScope.completeCommittedPage(q,effect);}
            @Override public void requireComplete(Target t,String effect){nativeScope.requireCommittedComplete(t,effect);}
        });

    }
    HrHandoffDomainPreparePageRpc port(){return port;}
    HrHandoffDomainFinalPageRpc finalPort(){return finalPort;}
    HrHandoffCommittedPageRpc committedPort(){return committedPort;}
    HrHandoffFinalPageJournal.Result finalizePage(HrHandoffFinalPreparePageRpc.Request q,HrHandoffFinalPreparePageRpc.Reply p){return journal.finalizePage(q,p); }
    private static HrHandoffDomainPreparePageHandler.LocalReceipt local(HrHandoffLocalPartialPreparation.Receipt r){
        return r==null?null:new HrHandoffDomainPreparePageHandler.LocalReceipt(r.partialRef(),r.receipt(),r.count(),r.pagesSealed());
    }
    HrHandoffLocalPartialPreparation.Receipt observe(HrHandoffBatchPrepareRpc.Request q,HrHandoffBatchPrepareRpc.Reply p){return journal.observe(q,p);}
    HrHandoffLocalPartialPreparation.Receipt prepare(HrHandoffBatchPrepareRpc.Request q,HrHandoffBatchPrepareRpc.Reply p){return journal.prepare(q,p);}
}
