package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.time.Clock;
import java.util.Objects;

/** 仅本库已验证原域订单的成员写入；分页恢复不重新签旧人的审批，也不制造旧整域WorkOrder。 */
final class MarketingHrNativeMemberOrder {
    private final MarketingHrCaseWorkflow.WorkOrder legacy;
    private final HrHandoffCommittedPageRpc.Command committed;
    private final Pin auth;
    private final boolean staging;
    private MarketingHrNativeMemberOrder(MarketingHrCaseWorkflow.WorkOrder legacy,HrHandoffCommittedPageRpc.Command committed,Pin auth,boolean staging){
        this.legacy=legacy;this.committed=committed;this.auth=auth;this.staging=staging;
    }
    static MarketingHrNativeMemberOrder legacy(MarketingHrCaseWorkflow.WorkOrder order){
        return new MarketingHrNativeMemberOrder(Objects.requireNonNull(order),null,null,false);
    }
    static MarketingHrNativeMemberOrder committed(HrHandoffCommittedPageRpc.Command command,boolean staging,Pin market,Pin auth,Clock clock){
        Objects.requireNonNull(command).verify(HrHandoffCommittedPageRpc.Mode.APPLY,Domain.MARKETING,market,auth,clock.instant());
        return new MarketingHrNativeMemberOrder(null,command,auth,staging);
    }
    boolean paged(){return committed!=null;}
    Target target(){return paged()?committed.target():legacy.target();}
    Effect effect(){return paged()?(staging?Effect.PREPARED_NO_EFFECT:Effect.EFFECTIVE):legacy.effect();}
    String approvedDecision(){return paged()?committed.approval():legacy.approvedDecision();}
    String sourceDigest(){return paged()?committed.source():legacy.sourceDigest();}
    String fence(){
        if(!paged())return legacy.fence();
        if(staging)return committed.approval();
        var a=committed.activation();
        return digest(MarketingHrCaseWorkflow.actionDigest(Action.ACTIVATE,target(),a.actor(),a.request(),a.previousStep())
                +"\n"+committed.prepared().get(Domain.MARKETING));
    }
    void verify(Pin market,Clock clock){
        if(paged())committed.verify(HrHandoffCommittedPageRpc.Mode.APPLY,Domain.MARKETING,market,auth,clock.instant());
        else legacy.verify(market,clock);
    }
}
