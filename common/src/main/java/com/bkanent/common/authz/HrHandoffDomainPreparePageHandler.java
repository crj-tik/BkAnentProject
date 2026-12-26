package com.bkanent.common.authz;

import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.Objects;
import java.util.function.BiFunction;

/** 原域适配器只返回其实际持久局部准备结果；本入口无用户动作、整域票或提交能力。 */
public final class HrHandoffDomainPreparePageHandler implements HrHandoffDomainPreparePageRpc {
    public record LocalReceipt(String partialRef,String receipt,int count,boolean sealed){}
    private final Domain domain;
    private final Pin market,auth,local;
    private final PrivateKey signer;
    private final Clock clock;
    private final BiFunction<HrHandoffBatchPrepareRpc.Request,HrHandoffBatchPrepareRpc.Reply,LocalReceipt> read,write;
    public HrHandoffDomainPreparePageHandler(Domain domain,Pin market,Pin auth,Pin local,PrivateKey signer,Clock clock,
            BiFunction<HrHandoffBatchPrepareRpc.Request,HrHandoffBatchPrepareRpc.Reply,LocalReceipt> read,
            BiFunction<HrHandoffBatchPrepareRpc.Request,HrHandoffBatchPrepareRpc.Reply,LocalReceipt> write){
        this.domain=Objects.requireNonNull(domain);this.market=Objects.requireNonNull(market);this.auth=Objects.requireNonNull(auth);
        this.local=Objects.requireNonNull(local);this.signer=Objects.requireNonNull(signer);this.clock=Objects.requireNonNull(clock);
        this.read=Objects.requireNonNull(read);this.write=Objects.requireNonNull(write);
        if(market.key().equals(auth.key())||market.key().equals(local.key())||auth.key().equals(local.key()))throw conflict();
    }
    @Override public View observe(Command q){return execute(Action.OBSERVE,q);}
    @Override public View prepare(Command q){return execute(Action.PREPARE,q);}
    private View execute(Action action,Command q){
        if(q==null)throw conflict();
        q.verify(action,domain,market,auth,clock.instant());
        var result=(action==Action.OBSERVE?read:write).apply(q.request(),q.permit());
        q.verify(action,domain,market,auth,clock.instant());
        if(result==null){
            if(action!=Action.OBSERVE)throw conflict();
            return View.sign(q,State.NOT_ACCEPTED,null,null,0,false,clock.instant(),local.id(),signer);
        }
        return View.sign(q,State.PREPARED_NO_EFFECT,result.partialRef(),result.receipt(),result.count(),result.sealed(),clock.instant(),local.id(),signer);
    }
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
