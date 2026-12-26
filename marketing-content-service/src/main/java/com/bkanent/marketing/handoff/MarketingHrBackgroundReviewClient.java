package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.Objects;

/** 只把同一原独审请求的实际完整源证明换成原动作短签，再由中央原账本一次落真实APPROVED。 */
final class MarketingHrBackgroundReviewClient {
    private final MarketingHrCaseLedger ledger;
    private final HrHandoffBackgroundReviewRpc backend;
    private final Pin market,auth;
    private final PrivateKey signer;
    private final Clock clock;
    MarketingHrBackgroundReviewClient(MarketingHrCaseLedger ledger,HrHandoffBackgroundReviewRpc backend,
                                       Pin market,Pin auth,PrivateKey signer,Clock clock){
        this.ledger=Objects.requireNonNull(ledger);this.backend=Objects.requireNonNull(backend);
        this.market=Objects.requireNonNull(market);this.auth=Objects.requireNonNull(auth);this.signer=Objects.requireNonNull(signer);this.clock=Objects.requireNonNull(clock);
        if(market.key().equals(auth.key()))throw conflict();
    }
    MarketingHrCaseLedger.ActorAction complete(Target target,MarketingHrBackgroundSourceCoordinator.Progress verified){
        if(target==null||verified==null||verified.stage()!=MarketingHrBackgroundSourceCoordinator.Stage.SOURCE_VERIFIED
                ||!target.manifestDigest().equals(verified.verifiedRoot())||verified.attempt()==null
                ||org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())throw conflict();
        var pending=ledger.pendingReview(target);
        if(pending==null||pending.status()!=MarketingHrCaseLedger.PendingStatus.PENDING||ledger.current(target).phase()!=MarketingHrCaseLedger.Phase.ACCEPTED)
            throw conflict();
        var original=pending.receipt();
        original.verify(target,original.request(),pending.actor(),pending.accept(),auth,java.time.Instant.ofEpochSecond(original.issued()));
        if(clock.instant().getEpochSecond()>=original.deadline())throw new AuthzException(AuthzErrorCode.EXPIRED);
        // 中央传原capture完成号，Auth仍独立核自己的完整根、当前原命令、真实范围与短期限。
        var q=HrHandoffBackgroundReviewRpc.Request.sign(target,original.request(),original.commandDigest(),verified.attempt(),clock.instant(),market.id(),signer);
        var signed=MarketingHrCustomerDomainBinding.readTransport(()->backend.reviewed(q));
        if(signed==null)throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        signed.verify(q,pending.actor(),pending.accept(),auth,clock.instant());
        // 原短证/当前待核/原受理的本地CAS在同一原账本事务内核，不新建另一个用户动作。
        return ledger.completePendingReview(q,signed,market,auth,clock);
    }
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
