package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import static com.bkanent.common.authz.HrHandoffDomainSnapshotTaskRpc.*;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.*;

/** 同一实际原案的分域技术任务状态；每次原capture启动仅在权威未受理后，由后台协调器选择该一域。 */
final class MarketingHrDomainSnapshotClient {
    private final Map<Domain,HrHandoffDomainSnapshotTaskRpc> actual;
    private final Map<Domain,Pin> pins;
    private final Pin market,auth;
    private final PrivateKey signer;
    private final Clock clock;
    MarketingHrDomainSnapshotClient(Map<Domain,HrHandoffDomainSnapshotTaskRpc> actual,Map<Domain,Pin> pins,Pin market,Pin auth,PrivateKey signer,Clock clock){
        this.actual=Map.copyOf(actual);this.pins=Map.copyOf(pins);
        this.market=Objects.requireNonNull(market);this.auth=Objects.requireNonNull(auth);this.signer=Objects.requireNonNull(signer);this.clock=Objects.requireNonNull(clock);
        if(!this.actual.keySet().equals(EnumSet.allOf(Domain.class))||!this.pins.keySet().equals(EnumSet.allOf(Domain.class)))throw conflict();
        var keys=new HashSet<java.security.PublicKey>();keys.add(market.key());if(!keys.add(auth.key()))throw conflict();
        for(var pin:pins.values())if(!keys.add(pin.key()))throw conflict();
    }
    record Observation(Query request,View view){}
    View start(Domain domain,MarketingHrInventoryEvidenceClient.Exchange exchange,Observation absence){
        verify(exchange);
        if(absence==null||!expectedKey(domain,exchange).equals(absence.request().key())||absence.view().state()!=State.NOT_ACCEPTED)throw conflict();
        absence.request().verify(domain,market,clock.instant());absence.view().verify(absence.request(),pins.get(domain),clock.instant());
        var q=Start.sign(exchange.request(),exchange.reply(),domain,clock.instant(),market.id(),signer);
        q.verify(domain,market,auth,clock.instant());
        var reply=MarketingHrCustomerDomainBinding.readTransport(()->actual.get(domain).start(q));
        if(reply==null)throw unavailable();
        reply.verify(q,pins.get(domain),clock.instant());
        return reply;
    }
    Observation status(Domain domain,MarketingHrInventoryEvidenceClient.Exchange exchange){
        verify(exchange);
        var q=Query.sign(expectedKey(domain,exchange),clock.instant(),market.id(),signer);
        var reply=MarketingHrCustomerDomainBinding.readTransport(()->actual.get(domain).status(q));
        if(reply==null)throw unavailable();
        reply.verify(q,pins.get(domain),clock.instant());
        return new Observation(q,reply);
    }
    private Key expectedKey(Domain domain,MarketingHrInventoryEvidenceClient.Exchange exchange){
        var original=exchange.request();var received=exchange.reply();
        return new Key(original.target(),original.userRequest(),original.command(),original.mode(),received.attempt(),domain,received.captures().get(domain));
    }
    private void verify(MarketingHrInventoryEvidenceClient.Exchange exchange){
        if(exchange==null||org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())throw conflict();
        var now=clock.instant();
        exchange.request().verify(market,now);exchange.reply().verify(exchange.request(),auth,now);
    }
    private static AuthzException unavailable(){return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
