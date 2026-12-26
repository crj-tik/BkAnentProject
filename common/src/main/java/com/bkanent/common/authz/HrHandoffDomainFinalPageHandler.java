package com.bkanent.common.authz;

import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.Objects;
import java.util.function.BiFunction;

/** 真域最终原页结果必须在当前原两根短凭证内签出，状态观察无业务写。 */
public final class HrHandoffDomainFinalPageHandler implements HrHandoffDomainFinalPageRpc {
    private final Domain domain;private final Pin market,auth,local;private final PrivateKey signer;private final Clock clock;
    private final BiFunction<HrHandoffFinalPreparePageRpc.Request,HrHandoffFinalPreparePageRpc.Reply,HrHandoffFinalPageJournal.Result> read,write;
    public HrHandoffDomainFinalPageHandler(Domain domain,Pin market,Pin auth,Pin local,PrivateKey signer,Clock clock,
            BiFunction<HrHandoffFinalPreparePageRpc.Request,HrHandoffFinalPreparePageRpc.Reply,HrHandoffFinalPageJournal.Result> read,
            BiFunction<HrHandoffFinalPreparePageRpc.Request,HrHandoffFinalPreparePageRpc.Reply,HrHandoffFinalPageJournal.Result> write){
        this.domain=Objects.requireNonNull(domain);this.market=Objects.requireNonNull(market);this.auth=Objects.requireNonNull(auth);this.local=Objects.requireNonNull(local);
        this.signer=Objects.requireNonNull(signer);this.clock=Objects.requireNonNull(clock);this.read=Objects.requireNonNull(read);this.write=Objects.requireNonNull(write);
        if(market.key().equals(auth.key())||market.key().equals(local.key())||auth.key().equals(local.key()))throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
    }
    public View observe(Command q){return execute(Mode.OBSERVE,q);}
    public View finalizePage(Command q){return execute(Mode.FINALIZE,q);}
    private View execute(Mode mode,Command q){
        if(q==null)throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        q.verify(mode,domain,market,auth,clock.instant());
        var r=(mode==Mode.OBSERVE?read:write).apply(q.request(),q.permit());
        q.verify(mode,domain,market,auth,clock.instant());
        return View.sign(q,r,clock.instant(),local.id(),signer);
    }
}
