package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.util.*;

/** 全域原页实际准备后重新取四域完整真实根，再逐页封无效果最终回执。这里绝不提交或写旧父票。 */
final class MarketingHrPagedFinalDriver {
    enum Stage { FINAL_SOURCE_IN_PROGRESS, SOURCE_STALE, SOURCE_FAILED, FINAL_PAGE_RECORDED, ALL_DOMAINS_FINAL_NO_EFFECT }
    record Progress(Stage stage,Domain active,AuthzErrorCode reason,Map<Domain,String> actualAggregates){
        Progress{actualAggregates=Map.copyOf(actualAggregates);}
    }
    private final MarketingHrCaseLedger ledger;
    private final MarketingHrBackgroundSourceCoordinator sources;
    private final MarketingHrDomainFinalPageClient pages;
    MarketingHrPagedFinalDriver(MarketingHrCaseLedger ledger,MarketingHrBackgroundSourceCoordinator sources,MarketingHrDomainFinalPageClient pages){
        this.ledger=Objects.requireNonNull(ledger);this.sources=Objects.requireNonNull(sources);this.pages=Objects.requireNonNull(pages);
    }
    Progress advance(Target t){
        if(t==null||org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())throw conflict();
        var intent=ledger.pendingReview(t);var approval=ledger.action(t,Action.INDEPENDENT_REVIEW);
        if(intent==null||intent.status()!=MarketingHrCaseLedger.PendingStatus.VERIFIED||ledger.current(t).phase()!=MarketingHrCaseLedger.Phase.APPROVED
                ||approval==null||!approval.request().equals(intent.receipt().request())||approval.actor()!=intent.actor())throw conflict();
        var originals=new EnumMap<Domain,MarketingHrCaseLedger.PreparedContext>(Domain.class);
        for(var d:Domain.values())originals.put(d,pages.prepared(ledger,t,d,approval.digest()));
        if(originals.values().stream().map(MarketingHrCaseLedger.PreparedContext::attempt).distinct().count()!=1)throw conflict();
        var actual=sources.advanceSource(t,HrHandoffInventoryEvidenceRpc.Mode.FINAL_RECHECK);
        if(actual.stage()!=MarketingHrBackgroundSourceCoordinator.Stage.SOURCE_VERIFIED)return switch(actual.stage()){
            case SOURCE_IN_PROGRESS -> pending(Stage.FINAL_SOURCE_IN_PROGRESS,actual.active(),null);
            case SOURCE_STALE -> pending(Stage.SOURCE_STALE,actual.active(),actual.reason());
            case SOURCE_FAILED -> pending(Stage.SOURCE_FAILED,actual.active(),actual.reason());
            default -> throw conflict();
        };
        if(!t.manifestDigest().equals(actual.verifiedRoot())||actual.attempt()==null||originals.values().stream().anyMatch(p->p.attempt().equals(actual.attempt())))throw conflict();
        for(var d:Domain.values()){
            var prior=originals.get(d);var next=pages.next(ledger,t,d,approval.digest(),prior,actual.attempt());
            if(next.isEmpty())continue;
            var p=next.orElseThrow();
            var r=pages.observe(t,intent.receipt().request(),intent.receipt().commandDigest(),approval.digest(),prior,actual.attempt(),d,p);
            if(r.view().state()==HrHandoffDomainFinalPageRpc.State.NOT_ACCEPTED)
                r=pages.finalizePage(t,intent.receipt().request(),intent.receipt().commandDigest(),approval.digest(),prior,actual.attempt(),d,p,r);
            if(r.view().state()!=HrHandoffDomainFinalPageRpc.State.VERIFIED_NO_EFFECT)throw conflict();
            pages.record(ledger,t,d,approval.digest(),prior,actual.attempt(),p,r);
            return pending(Stage.FINAL_PAGE_RECORDED,d,null);
        }
        var aggregates=new EnumMap<Domain,String>(Domain.class);
        for(var d:Domain.values())aggregates.put(d,pages.aggregate(ledger,t,d,approval.digest(),originals.get(d),actual.attempt()));
        return new Progress(Stage.ALL_DOMAINS_FINAL_NO_EFFECT,null,null,aggregates);
    }
    private static Progress pending(Stage s,Domain d,AuthzErrorCode r){return new Progress(s,d,r,Map.of());}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
