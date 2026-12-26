package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.util.*;

/** 每次只推进一个本案确切页；页游标封完不是整域准备，不形成 ACTIVATE 或任何可见效果。 */
final class MarketingHrPagedPreparationDriver {
    enum Stage { RECHECK_IN_PROGRESS, SOURCE_STALE, SOURCE_FAILED, PAGE_RECORDED, ALL_LOCAL_PAGES_RECORDED }
    record Progress(Stage stage,Domain domain,AuthzErrorCode reason){}
    private final MarketingHrCaseLedger ledger;
    private final MarketingHrBackgroundSourceCoordinator sources;
    private final MarketingHrDomainPreparePageClient pages;
    MarketingHrPagedPreparationDriver(MarketingHrCaseLedger ledger,MarketingHrBackgroundSourceCoordinator sources,
                                      MarketingHrDomainPreparePageClient pages){
        this.ledger=Objects.requireNonNull(ledger);this.sources=Objects.requireNonNull(sources);this.pages=Objects.requireNonNull(pages);
    }
    Progress advance(Target t){
        if(t==null||org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())throw conflict();
        var intent=ledger.pendingReview(t);var approval=ledger.action(t,Action.INDEPENDENT_REVIEW);
        if(intent==null||intent.status()!=MarketingHrCaseLedger.PendingStatus.VERIFIED||ledger.current(t).phase()!=MarketingHrCaseLedger.Phase.APPROVED
                ||approval==null||!approval.request().equals(intent.receipt().request())||approval.actor()!=intent.actor())throw conflict();
        var actual=sources.advanceSource(t,HrHandoffInventoryEvidenceRpc.Mode.PREPARE_RECHECK);
        if(actual.stage()!=MarketingHrBackgroundSourceCoordinator.Stage.SOURCE_VERIFIED)return switch(actual.stage()){
            case SOURCE_IN_PROGRESS -> new Progress(Stage.RECHECK_IN_PROGRESS,actual.active(),null);
            case SOURCE_STALE -> new Progress(Stage.SOURCE_STALE,actual.active(),actual.reason());
            case SOURCE_FAILED -> new Progress(Stage.SOURCE_FAILED,actual.active(),actual.reason());
            default -> throw conflict();
        };
        if(!t.manifestDigest().equals(actual.verifiedRoot())||actual.attempt()==null)throw conflict();
        for(var d:Domain.values()){
            var pending=pages.next(ledger,t,d,approval.digest(),actual.attempt());
            if(pending.isEmpty())continue;
            var p=pending.orElseThrow();
            var r=pages.observe(t,intent.receipt().request(),intent.receipt().commandDigest(),approval.digest(),actual.attempt(),d,p);
            if(r.view().state()==HrHandoffDomainPreparePageRpc.State.NOT_ACCEPTED)
                r=pages.prepare(t,intent.receipt().request(),intent.receipt().commandDigest(),approval.digest(),actual.attempt(),d,p,r);
            if(r.view().state()!=HrHandoffDomainPreparePageRpc.State.PREPARED_NO_EFFECT)throw conflict();
            // Client刚独立核验该域精确短签名，中央事务继续核原实际版、批准、连续页和幂等。
            pages.record(ledger,t,d,approval.digest(),actual.attempt(),p,r);
            return new Progress(Stage.PAGE_RECORDED,d,null);
        }
        return new Progress(Stage.ALL_LOCAL_PAGES_RECORDED,null,null);
    }
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
