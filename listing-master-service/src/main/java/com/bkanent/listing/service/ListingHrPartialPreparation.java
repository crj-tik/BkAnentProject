package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;

/** 原Listing实际预约、挂牌、签约/候补及交易来源的同案无效果局部准备，原物理业务标识不改变。 */
final class ListingHrPartialPreparation {
    private final HrHandoffLocalPartialPreparation journal;
    private final HrHandoffDomainPreparePageRpc port;
    private final HrHandoffDomainFinalPageRpc finalPort;
    private final HrHandoffCommittedPageRpc committedPort;
    ListingHrPartialPreparation(JdbcTemplate jdbc,long company,Pin marketing,Pin auth,Pin local,PrivateKey signer,
                                HrHandoffCommandStateRpc central,HrHandoffLocalSourceIndex index,ListingHrVacantDomain domain,Clock clock){
        journal=new HrHandoffLocalPartialPreparation(jdbc,Domain.LISTING,company,marketing,auth,local,signer,central,index,
                new HrHandoffLocalPartialPreparation.NativePage(){
                    @Override public void lock(Target t){domain.lockPartialScope(t);}
                    @Override public void requireOldScope(Target t){domain.requireOldScope(t);}
                    @Override public void validate(Target t,HrHandoffLocalSourceIndex.Page page){domain.validateSnapshotPage(t,page);}

                    @Override public List<HrHandoffLocalPartialPreparation.Resource> resources(HrHandoffLocalSourceIndex.Member m){
                        var ids=m.locators();String kind=m.kind(),resource;
                        switch(kind){
                            case "PROPERTY","COMPLETED_TRADE_WITNESS" -> resource=ids.get(0);
                            case "APPOINTMENT","PENDING_SIGNING","RETURNED_TRANSFER" -> {
                                if(ids.size()<2)throw missing();resource=ids.get(0)+":"+ids.get(1);
                            }
                            case "WAITLIST","COMMISSION_SIDE" -> {if(ids.size()<2)throw missing();resource=ids.get(1);}
                            default -> throw missing();
                        }
                        return List.of(new HrHandoffLocalPartialPreparation.Resource(kind,resource));
                    }
                    @Override public void requireOldResource(HrHandoffLocalPartialPreparation.Resource resource){domain.requireOldResource(resource);}
                },clock);
        domain.bindPartial(journal);
        port=new HrHandoffDomainPreparePageHandler(Domain.LISTING,marketing,auth,local,signer,clock,
                (q,p)->local(observe(q,p)),(q,p)->local(prepare(q,p)));
        finalPort=new HrHandoffDomainFinalPageHandler(Domain.LISTING,marketing,auth,local,signer,clock,journal::observeFinalPage,journal::finalizePage);
        committedPort=journal.bindCommitted(new HrHandoffLocalPartialPreparation.NativeCommitted(){
            @Override public List<HrHandoffCommittedPageJournal.ItemEffect> apply(HrHandoffCommittedPageRpc.Command q,HrHandoffLocalSourceIndex.Page p){return domain.applyTypedPage(q,p);}
            @Override public void complete(HrHandoffCommittedPageRpc.Command q,String effect){domain.completeTypedPage(q,effect);}
            @Override public void requireComplete(Target t,String effect){domain.requireTypedComplete(t,effect);}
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
    private static AuthzException missing(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
