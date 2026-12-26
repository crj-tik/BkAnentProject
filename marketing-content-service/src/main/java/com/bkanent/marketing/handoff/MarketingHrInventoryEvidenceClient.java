package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.security.PrivateKey;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** 同一中央真账原独审命令的来源证登记/观察。调用方不传入命令或操作员，不产生审批或业务执行。 */
final class MarketingHrInventoryEvidenceClient {
    private final MarketingHrCaseLedger ledger;
    private final HrHandoffInventoryEvidenceRpc backend;
    private final Pin marketing,auth;
    private final PrivateKey signer;
    private final Clock clock;
    MarketingHrInventoryEvidenceClient(MarketingHrCaseLedger ledger,HrHandoffInventoryEvidenceRpc backend,
                                        Pin marketing,Pin auth,PrivateKey signer,Clock clock){
        this.ledger=Objects.requireNonNull(ledger);this.backend=Objects.requireNonNull(backend);
        this.marketing=Objects.requireNonNull(marketing);this.auth=Objects.requireNonNull(auth);
        this.signer=Objects.requireNonNull(signer);this.clock=Objects.requireNonNull(clock);
        if(marketing.key().equals(auth.key()))throw conflict();
    }
    HrHandoffInventoryEvidenceRpc.Reply begin(Target target,HrHandoffInventoryEvidenceRpc.Mode mode){
        return beginExchange(target,mode).reply();
    }
    HrHandoffInventoryEvidenceRpc.Reply anchor(Target target,HrHandoffInventoryEvidenceRpc.Mode mode,UUID attempt,HrHandoffDomainAnchor anchor){
        return exchange(target,mode,HrHandoffInventoryEvidenceRpc.Step.ANCHOR,attempt,anchor,null).reply();
    }
    HrHandoffInventoryEvidenceRpc.Reply page(Target target,HrHandoffInventoryEvidenceRpc.Mode mode,UUID attempt,HrHandoffManifestPage page){
        return exchange(target,mode,HrHandoffInventoryEvidenceRpc.Step.PAGE,attempt,null,page).reply();
    }
    HrHandoffInventoryEvidenceRpc.Reply status(Target target,HrHandoffInventoryEvidenceRpc.Mode mode,UUID attempt){
        return statusExchange(target,mode,attempt).reply();
    }
    HrHandoffInventoryEvidenceRpc.Reply abandonIncomplete(Target target,HrHandoffInventoryEvidenceRpc.Mode mode,UUID attempt){
        return exchange(target,mode,HrHandoffInventoryEvidenceRpc.Step.ABANDON,attempt,null,null).reply();
    }
    boolean observeActualInvalidation(Target target,HrHandoffInventoryEvidenceRpc.Mode mode){
        if(target==null||mode==null||org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())throw conflict();
        var pending=ledger.pendingReview(target);
        if(pending==null)throw conflict();
        var stored=pending.receipt();stored.verify(target,stored.request(),pending.actor(),pending.accept(),auth,Instant.ofEpochSecond(stored.issued()));
        // 此请求只查原命令当前状态，过期原命令也只能被观察，不产生新票或盘点任务。
        var q=HrHandoffInventoryEvidenceRpc.Request.sign(target,stored.request(),stored.commandDigest(),mode,HrHandoffInventoryEvidenceRpc.Step.BEGIN,
                null,null,null,clock.instant(),marketing.id(),signer);
        var actual=MarketingHrCustomerDomainBinding.readTransport(()->backend.inspectCurrent(q));
        if(actual==null)throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        actual.verify(q,auth,clock.instant());
        return ledger.recordCurrentInvalidation(q,actual,marketing,auth,clock);
    }
    record Exchange(HrHandoffInventoryEvidenceRpc.Request request,HrHandoffInventoryEvidenceRpc.Reply reply){}
    Exchange beginExchange(Target target,HrHandoffInventoryEvidenceRpc.Mode mode){
        return exchange(target,mode,HrHandoffInventoryEvidenceRpc.Step.BEGIN,null,null,null);
    }
    Exchange statusExchange(Target target,HrHandoffInventoryEvidenceRpc.Mode mode,UUID attempt){
        return exchange(target,mode,HrHandoffInventoryEvidenceRpc.Step.STATUS,attempt,null,null);
    }
    private Exchange exchange(Target target,HrHandoffInventoryEvidenceRpc.Mode mode,HrHandoffInventoryEvidenceRpc.Step step,
                                                     UUID attempt,HrHandoffDomainAnchor anchor,HrHandoffManifestPage page){
        if(target==null||mode==null||org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())throw conflict();
        var original=ledger.pendingReview(target);
        var phase=ledger.current(target).phase();
        if(original==null||!target.equals(original.target()))throw conflict();
        if(mode==HrHandoffInventoryEvidenceRpc.Mode.SOURCE_RECHECK){
            if(phase!=MarketingHrCaseLedger.Phase.ACCEPTED||original.status()!=MarketingHrCaseLedger.PendingStatus.PENDING)throw conflict();
        }else if(phase!=MarketingHrCaseLedger.Phase.APPROVED||original.status()!=MarketingHrCaseLedger.PendingStatus.VERIFIED)throw conflict();
        var stored=original.receipt();
        stored.verify(target,stored.request(),original.actor(),original.accept(),auth,Instant.ofEpochSecond(stored.issued()));
        if(clock.instant().getEpochSecond()>=stored.deadline())throw new AuthzException(AuthzErrorCode.EXPIRED);
        var q=HrHandoffInventoryEvidenceRpc.Request.sign(target,stored.request(),stored.commandDigest(),mode,step,attempt,anchor,page,
                clock.instant(),marketing.id(),signer);
        var reply=MarketingHrCustomerDomainBinding.readTransport(()->backend.evidence(q));
        if(reply==null)throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        reply.verify(q,auth,clock.instant());
        // 实际Auth还独立询问本案权威当前状态、核原角色和源页；这里不能从进度单独推动审批。
        return new Exchange(q,reply);
    }
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
