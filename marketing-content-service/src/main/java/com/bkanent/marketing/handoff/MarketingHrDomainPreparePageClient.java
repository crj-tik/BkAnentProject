package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.*;

/** 仅原案真实已核准无效果页；先观察原页，确证未受理才执行。超时不重发写。 */
final class MarketingHrDomainPreparePageClient {
    private final HrHandoffBatchPrepareRpc authority;
    private final Map<Domain,HrHandoffDomainPreparePageRpc> domains;
    private final Map<Domain,Pin> pins;
    private final Pin market,auth;
    private final PrivateKey signer;
    private final Clock clock;
    MarketingHrDomainPreparePageClient(HrHandoffBatchPrepareRpc authority,Map<Domain,HrHandoffDomainPreparePageRpc> domains,
                                       Map<Domain,Pin> pins,Pin market,Pin auth,PrivateKey signer,Clock clock){
        this.authority=Objects.requireNonNull(authority);this.domains=Map.copyOf(domains);this.pins=Map.copyOf(pins);
        this.market=Objects.requireNonNull(market);this.auth=Objects.requireNonNull(auth);this.signer=Objects.requireNonNull(signer);this.clock=Objects.requireNonNull(clock);
        if(!this.domains.keySet().equals(EnumSet.allOf(Domain.class))||!this.pins.keySet().equals(EnumSet.allOf(Domain.class)))throw conflict();
        var distinct=new HashSet<java.security.PublicKey>();distinct.add(market.key());if(!distinct.add(auth.key()))throw conflict();
        for(var p:pins.values())if(!distinct.add(p.key()))throw conflict();
    }
    record Received(HrHandoffDomainPreparePageRpc.Command command,HrHandoffDomainPreparePageRpc.View view){}
    Received observe(Target t,UUID original,String command,String approval,UUID attempt,Domain domain,HrHandoffBatchPlan.Page p){
        var request=authorized(t,original,command,approval,attempt,domain,p,HrHandoffDomainPreparePageRpc.Action.OBSERVE);
        return exchange(domain,request);
    }
    Received prepare(Target t,UUID original,String command,String approval,UUID attempt,Domain domain,HrHandoffBatchPlan.Page p,Received absent){
        if(absent==null)throw conflict();
        var before=absent.command();var q=before.request();
        // 每次实际准备票必须重新由Auth核事实。上一观察只说明该原键确未提交，不能成为当前许可。
        if(before.action()!=HrHandoffDomainPreparePageRpc.Action.OBSERVE||!q.target().equals(t)||!q.originalRequest().equals(original)
                ||!q.command().equals(command)||!q.approval().equals(approval)||!q.attempt().equals(attempt)
                ||q.domain()!=domain||!q.page().equals(p)||absent.view().state()!=HrHandoffDomainPreparePageRpc.State.NOT_ACCEPTED)throw conflict();
        before.verify(HrHandoffDomainPreparePageRpc.Action.OBSERVE,domain,market,auth,clock.instant());
        absent.view().verify(before,pins.get(domain),clock.instant());
        return exchange(domain,authorized(t,original,command,approval,attempt,domain,p,HrHandoffDomainPreparePageRpc.Action.PREPARE));
    }
    Optional<HrHandoffBatchPlan.Page> next(MarketingHrCaseLedger ledger,Target t,Domain d,String approval,UUID attempt){
        return ledger.nextSignedPrepareBatch(t,d,approval,attempt,market,auth,pins.get(d));
    }
    void record(MarketingHrCaseLedger ledger,Target t,Domain d,String approval,UUID attempt,HrHandoffBatchPlan.Page p,Received r){
        ledger.recordSignedPrepareBatch(t,d,approval,attempt,p,r.command(),r.view(),market,auth,pins.get(d),clock);
    }
    private HrHandoffDomainPreparePageRpc.Command authorized(Target t,UUID original,String command,String approval,UUID attempt,
                    Domain d,HrHandoffBatchPlan.Page p,HrHandoffDomainPreparePageRpc.Action action){
        if(t==null||d==null||p==null||p.family().domain()!=d||org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())throw conflict();
        var q=HrHandoffBatchPrepareRpc.Request.sign(t,original,command,approval,attempt,d,p,clock.instant(),market.id(),signer);
        var permit=MarketingHrCustomerDomainBinding.readTransport(()->authority.authorize(q));
        if(permit==null)throw unavailable();permit.verify(q,d,market,auth,clock.instant());
        var out=HrHandoffDomainPreparePageRpc.Command.sign(action,q,permit,clock.instant(),market.id(),signer);
        out.verify(action,d,market,auth,clock.instant());return out;
    }
    private Received exchange(Domain d,HrHandoffDomainPreparePageRpc.Command q){
        var reply=MarketingHrCustomerDomainBinding.readTransport(()->q.action()==HrHandoffDomainPreparePageRpc.Action.OBSERVE
                ?domains.get(d).observe(q):domains.get(d).prepare(q));
        if(reply==null)throw unavailable();reply.verify(q,pins.get(d),clock.instant());return new Received(q,reply);
    }
    private static AuthzException unavailable(){return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
