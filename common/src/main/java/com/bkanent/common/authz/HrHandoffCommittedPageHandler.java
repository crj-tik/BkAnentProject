package com.bkanent.common.authz;

import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.Objects;
import java.util.function.BiFunction;

/** 每个恢复请求由实际域独立核中央已提交事实，再进入本域原键事务；不刷新旧人的权限。 */
public final class HrHandoffCommittedPageHandler implements HrHandoffCommittedPageRpc {
    public record LocalResult(String proof,int count,String effect){}
    private final Domain domain;private final Pin market,auth,local;private final PrivateKey signer;private final Clock clock;
    private final HrHandoffCommandStateRpc central;
    private final BiFunction<Command,Runnable,LocalResult> observe,apply;
    public HrHandoffCommittedPageHandler(Domain domain,Pin market,Pin auth,Pin local,PrivateKey signer,Clock clock,HrHandoffCommandStateRpc central,
            BiFunction<Command,Runnable,LocalResult> observe,BiFunction<Command,Runnable,LocalResult> apply){
        this.domain=Objects.requireNonNull(domain);this.market=Objects.requireNonNull(market);this.auth=Objects.requireNonNull(auth);this.local=Objects.requireNonNull(local);
        this.signer=Objects.requireNonNull(signer);this.clock=Objects.requireNonNull(clock);this.central=Objects.requireNonNull(central);
        this.observe=Objects.requireNonNull(observe);this.apply=Objects.requireNonNull(apply);
        if(market.key().equals(auth.key())||market.key().equals(local.key())||auth.key().equals(local.key()))throw conflict();
    }
    public View observe(Command q){return execute(Mode.OBSERVE,q);}
    public View apply(Command q){return execute(Mode.APPLY,q);}
    private View execute(Mode mode,Command q){
        if(q==null||org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())throw conflict();
        q.verify(mode,domain,market,auth,clock.instant());
        var query=HrHandoffCommandStateRpc.Query.sign(q.target(),q.reviewed().request(),q.originalCommand(),
                HrHandoffCommandStateRpc.Purpose.COMMITTED_EFFECT,domain,q.partialRef(),clock.instant(),local.id(),signer);
        var truth=central.state(query);
        if(truth==null)throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        Runnable current=()->{
            q.verify(mode,domain,market,auth,clock.instant());truth.verify(query,market,clock.instant());
            if(!q.approval().equals(truth.approval()))throw conflict();
        };
        current.run();var r=(mode==Mode.OBSERVE?observe:apply).apply(q,current);current.run();
        if(r==null&&mode!=Mode.OBSERVE)throw conflict();
        return View.sign(q,r==null?State.NOT_ACCEPTED:State.EFFECT_RECORDED,r==null?null:r.proof(),
                r==null?0:r.count(),r==null?null:r.effect(),clock.instant(),local.id(),signer);
    }
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
