package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.*;

/** 接当前原案Auth唯一ACTIVATE短核准；实际提交必须同库真实营销事务围栏，而非远程短证本身。 */
final class MarketingHrPagedActivationClient {
    private final MarketingHrCaseLedger ledger;
    private final HrHandoffFinalActivateRpc authority;
    private final Pin market,auth;
    private final Map<Domain,Pin> domains;
    private final PrivateKey signer;
    private final Clock clock;
    MarketingHrPagedActivationClient(MarketingHrCaseLedger ledger,HrHandoffFinalActivateRpc authority,Pin market,Pin auth,
                                    Map<Domain,Pin> domains,PrivateKey signer,Clock clock){
        this.ledger=Objects.requireNonNull(ledger);this.authority=Objects.requireNonNull(authority);this.market=Objects.requireNonNull(market);
        this.auth=Objects.requireNonNull(auth);this.domains=Map.copyOf(domains);this.signer=Objects.requireNonNull(signer);this.clock=Objects.requireNonNull(clock);
        var keys=new HashSet<java.security.PublicKey>();keys.add(market.key());if(!keys.add(auth.key())||!this.domains.keySet().equals(EnumSet.allOf(Domain.class)))throw conflict();
        for(var pin:this.domains.values())if(!keys.add(pin.key()))throw conflict();
    }
    MarketingHrCaseLedger.FinalActivationInput original(Target t,String approval){return ledger.finalActivationInput(t,approval,market,auth,domains);}
    record Granted(HrHandoffFinalActivateRpc.Request request,HrHandoffFinalActivateRpc.Reply reply,UserSeal review){}
    Granted authorize(Target t,UserSeal review,UUID commit){
        if(t==null||review==null||commit==null||org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())throw conflict();
        var original=ledger.pendingReview(t);var decision=ledger.action(t,Action.INDEPENDENT_REVIEW);
        if(original==null||decision==null||!decision.request().equals(review.request())||decision.actor()!=review.actor())throw conflict();
        var data=original(t,decision.digest());
        var q=HrHandoffFinalActivateRpc.Request.sign(t,original.receipt().request(),original.receipt().commandDigest(),decision.digest(),data.preparation(),
                data.finalAttempt(),commit,data.domains(),clock.instant(),market.id(),signer);
        var reply=MarketingHrCustomerDomainBinding.readTransport(()->authority.authorize(q));
        if(reply==null)throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        reply.verify(q,auth,review,clock.instant());return new Granted(q,reply,review);
    }
    MarketingHrCaseLedger.ActorAction commit(Granted g,MarketingHrCaseWorkflow.ActivationFence exact){
        if(g==null||exact==null)throw conflict();
        return ledger.recordPagedActivation(g.request(),g.reply(),g.review(),market,auth,domains,clock,exact);
    }
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
