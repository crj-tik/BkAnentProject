package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.*;

/** 已提交原案单页继续。丢回包先观察同一原页效果，不能重新做原业务或重新授权原人。 */
final class MarketingHrPagedCommittedDriver {
    enum Stage { PAGE_RECORDED, COMPLETE }
    record Progress(Stage stage,Domain active){}
    private final MarketingHrCaseLedger ledger;private final Map<Domain,HrHandoffCommittedPageRpc> ports;
    private final Map<Domain,Pin> pins;private final Pin market,auth;private final PrivateKey signer;private final Clock clock;
    MarketingHrPagedCommittedDriver(MarketingHrCaseLedger ledger,Map<Domain,HrHandoffCommittedPageRpc> ports,Map<Domain,Pin> pins,
                                    Pin market,Pin auth,PrivateKey signer,Clock clock){
        this.ledger=Objects.requireNonNull(ledger);this.ports=Map.copyOf(ports);this.pins=Map.copyOf(pins);
        this.market=Objects.requireNonNull(market);this.auth=Objects.requireNonNull(auth);this.signer=Objects.requireNonNull(signer);this.clock=Objects.requireNonNull(clock);
        var all=EnumSet.allOf(Domain.class);if(!this.ports.keySet().equals(all)||!this.pins.keySet().equals(all))throw conflict();
        var keys=new HashSet<java.security.PublicKey>();keys.add(market.key());if(!keys.add(auth.key()))throw conflict();
        for(var p:this.pins.values())if(!keys.add(p.key()))throw conflict();
    }
    Progress advance(Target t){
        if(t==null||org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())throw conflict();
        for(var d:Domain.values()){
            var next=ledger.nextCommitted(t,d,market,auth,pins.get(d));
            if(next.isEmpty())continue;
            var context=next.orElseThrow();
            var q=command(context,HrHandoffCommittedPageRpc.Mode.OBSERVE);
            var view=MarketingHrCustomerDomainBinding.readTransport(()->ports.get(d).observe(q));
            require(q,view);
            if(view.state()==HrHandoffCommittedPageRpc.State.NOT_ACCEPTED){
                var original=command(context,HrHandoffCommittedPageRpc.Mode.APPLY);
                var delivered=MarketingHrCustomerDomainBinding.readTransport(()->ports.get(d).apply(original));
                require(original,delivered);
                ledger.recordCommittedPage(context,original,delivered,market,auth,pins.get(d),clock);
            }else ledger.recordCommittedPage(context,q,view,market,auth,pins.get(d),clock);
            return new Progress(Stage.PAGE_RECORDED,d);
        }
        if(ledger.current(t).phase()!=MarketingHrCaseLedger.Phase.COMPLETE)throw conflict();
        return new Progress(Stage.COMPLETE,null);
    }
    private HrHandoffCommittedPageRpc.Command command(MarketingHrCaseLedger.CommittedContext c,HrHandoffCommittedPageRpc.Mode mode){
        return HrHandoffCommittedPageRpc.Command.sign(mode,c.target(),c.command(),c.approval(),c.accepted(),c.reviewed(),c.activation(),
                c.prepared(),c.domain(),c.source(),c.partial(),c.attempt(),c.page(),clock.instant(),market.id(),signer);
    }
    private void require(HrHandoffCommittedPageRpc.Command q,HrHandoffCommittedPageRpc.View v){
        if(v==null)throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        q.verify(q.mode(),q.domain(),market,auth,clock.instant());v.verify(q,pins.get(q.domain()),clock.instant());
    }
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
