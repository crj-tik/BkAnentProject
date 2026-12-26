package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.Objects;

/** 实际独审点击仅保存原待核命令。先查原键真Auth，不确定结果不能重发原审批。 */
final class MarketingHrReviewIntentClient {
    private final MarketingHrCaseLedger ledger;
    private final HrHandoffReviewCommandRpc backend;
    private final Pin market,auth;
    private final PrivateKey signer;
    private final Clock clock;
    MarketingHrReviewIntentClient(MarketingHrCaseLedger ledger,HrHandoffReviewCommandRpc backend,
                                  Pin market,Pin auth,PrivateKey signer,Clock clock){
        this.ledger=Objects.requireNonNull(ledger);this.backend=Objects.requireNonNull(backend);
        this.market=Objects.requireNonNull(market);this.auth=Objects.requireNonNull(auth);this.signer=Objects.requireNonNull(signer);this.clock=Objects.requireNonNull(clock);
        if(market.key().equals(auth.key()))throw conflict();
    }
    MarketingHrCaseLedger.PendingReview receive(Target target,MarketingHrCaseWorkflow.Ingress ingress,MarketingHrCaseLedger.ActorAction accepted,
                                                UserSeal storedAccept){
        if(target==null||ingress==null||accepted==null||storedAccept==null||ledger.current(target).phase()!=MarketingHrCaseLedger.Phase.ACCEPTED
                ||accepted.actor()!=target.source().receiver()||!accepted.request().equals(storedAccept.request())
                ||org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())throw conflict();
        var q=HrHandoffReviewCommandRpc.IntentRequest.sign(target,ingress.original().binding(),ingress.original().credentialDigest(),ingress.signed(),
                ingress.userCommand(),storedAccept,clock.instant(),market.id(),signer);
        // 原请求响应未知时仍以这一真实入站同键读原命令。只有Auth独立签证明确未受理才创建一次。
        var queried=MarketingHrCustomerDomainBinding.readTransport(()->backend.observe(q));
        if(queried==null)throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        queried.verify(q,ingress.actor(),accepted.digest(),auth,clock.instant());
        var actual=queried.receipt();
        if(actual==null){
            if(ledger.pendingReview(target)!=null)throw conflict();
            actual=MarketingHrCustomerDomainBinding.readTransport(()->backend.remember(q));
            if(actual==null)throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
        actual.verify(target,ingress.userCommand(),ingress.actor(),accepted.digest(),auth,clock.instant());
        return ledger.recordPendingReview(target,ingress.actor(),ingress.userCommand(),accepted.digest(),actual,auth,clock);
    }
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
