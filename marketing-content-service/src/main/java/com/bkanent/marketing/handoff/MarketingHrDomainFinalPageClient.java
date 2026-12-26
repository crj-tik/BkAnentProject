package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.*;

/** 最终双根同页当前原授权；只观察原页或确证未受理后提交无效果复核。 */
final class MarketingHrDomainFinalPageClient {
    private final HrHandoffFinalPreparePageRpc authority;
    private final Map<Domain,HrHandoffDomainFinalPageRpc> domains;
    private final Map<Domain,Pin> pins;
    private final Pin market,auth;
    private final PrivateKey signer;
    private final Clock clock;
    MarketingHrDomainFinalPageClient(HrHandoffFinalPreparePageRpc authority,Map<Domain,HrHandoffDomainFinalPageRpc> domains,
                                     Map<Domain,Pin> pins,Pin market,Pin auth,PrivateKey signer,Clock clock){
        this.authority=Objects.requireNonNull(authority);this.domains=Map.copyOf(domains);this.pins=Map.copyOf(pins);
        this.market=Objects.requireNonNull(market);this.auth=Objects.requireNonNull(auth);this.signer=Objects.requireNonNull(signer);this.clock=Objects.requireNonNull(clock);
        if(!this.domains.keySet().equals(EnumSet.allOf(Domain.class))||!this.pins.keySet().equals(EnumSet.allOf(Domain.class)))throw conflict();
        var keys=new HashSet<java.security.PublicKey>();keys.add(market.key());if(!keys.add(auth.key()))throw conflict();
        for(var p:pins.values())if(!keys.add(p.key()))throw conflict();
    }
    record Received(HrHandoffDomainFinalPageRpc.Command command,HrHandoffDomainFinalPageRpc.View view){}
    MarketingHrCaseLedger.PreparedContext prepared(MarketingHrCaseLedger ledger,Target t,Domain d,String approval){
        return ledger.completedLocalPages(t,d,approval,market,auth,pins.get(d));
    }
    Optional<HrHandoffBatchPlan.Page> next(MarketingHrCaseLedger ledger,Target t,Domain d,String approval,MarketingHrCaseLedger.PreparedContext prior,UUID attempt){
        return ledger.nextFinalPage(t,d,approval,prior,attempt,market,auth,pins.get(d));
    }
    void record(MarketingHrCaseLedger ledger,Target t,Domain d,String approval,MarketingHrCaseLedger.PreparedContext prior,UUID attempt,HrHandoffBatchPlan.Page p,Received r){
        ledger.recordFinalPage(t,d,approval,prior,attempt,p,r.command(),r.view(),market,auth,pins.get(d),clock);
    }
    String aggregate(MarketingHrCaseLedger ledger,Target t,Domain d,String approval,MarketingHrCaseLedger.PreparedContext prior,UUID attempt){
        return ledger.localFinalAggregate(t,d,approval,prior,attempt,market,auth,pins.get(d));
    }
    Received observe(Target t,UUID original,String command,String approval,MarketingHrCaseLedger.PreparedContext prior,UUID attempt,Domain domain,HrHandoffBatchPlan.Page p){
        return exchange(domain,authorized(t,original,command,approval,prior,attempt,domain,p,HrHandoffDomainFinalPageRpc.Mode.OBSERVE));
    }
    Received finalizePage(Target t,UUID original,String command,String approval,MarketingHrCaseLedger.PreparedContext prior,UUID attempt,
                          Domain domain,HrHandoffBatchPlan.Page p,Received absent){
        if(absent==null)throw conflict();
        var a=absent.command();var q=a.request();
        if(a.mode()!=HrHandoffDomainFinalPageRpc.Mode.OBSERVE||!q.target().equals(t)||!q.originalRequest().equals(original)||!q.command().equals(command)
                ||!q.approval().equals(approval)||!q.preparedAttempt().equals(prior.attempt())||!q.finalAttempt().equals(attempt)
                ||q.domain()!=domain||!q.partialRef().equals(prior.partialRef())||!q.page().equals(p)
                ||absent.view().state()!=HrHandoffDomainFinalPageRpc.State.NOT_ACCEPTED)throw conflict();
        a.verify(HrHandoffDomainFinalPageRpc.Mode.OBSERVE,domain,market,auth,clock.instant());
        absent.view().verify(a,pins.get(domain),clock.instant());
        return exchange(domain,authorized(t,original,command,approval,prior,attempt,domain,p,HrHandoffDomainFinalPageRpc.Mode.FINALIZE));
    }
    private HrHandoffDomainFinalPageRpc.Command authorized(Target t,UUID original,String command,String approval,MarketingHrCaseLedger.PreparedContext prior,
            UUID attempt,Domain d,HrHandoffBatchPlan.Page p,HrHandoffDomainFinalPageRpc.Mode mode){
        if(t==null||d==null||prior==null||p==null||p.family().domain()!=d||org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())throw conflict();
        var q=HrHandoffFinalPreparePageRpc.Request.sign(t,original,command,approval,prior.attempt(),attempt,d,p,prior.partialRef(),
                clock.instant(),market.id(),signer);
        var permit=MarketingHrCustomerDomainBinding.readTransport(()->authority.authorize(q));
        if(permit==null)throw unavailable();
        permit.verify(q,d,market,auth,clock.instant());
        if(!permit.preparedCapture().equals(prior.capture())||!permit.source().equals(prior.source()))throw conflict();
        var commandWire=HrHandoffDomainFinalPageRpc.Command.sign(mode,q,permit,clock.instant(),market.id(),signer);
        commandWire.verify(mode,d,market,auth,clock.instant());return commandWire;
    }
    private Received exchange(Domain d,HrHandoffDomainFinalPageRpc.Command q){
        var r=MarketingHrCustomerDomainBinding.readTransport(()->q.mode()==HrHandoffDomainFinalPageRpc.Mode.OBSERVE
                ?domains.get(d).observe(q):domains.get(d).finalizePage(q));
        if(r==null)throw unavailable();r.verify(q,pins.get(d),clock.instant());return new Received(q,r);
    }
    private static AuthzException unavailable(){return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
