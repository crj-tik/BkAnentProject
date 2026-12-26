package com.bkanent.common.authz;

import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.authz.HrHandoffInventoryEvidenceRpc.*;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/** 本域原采集任务的实时只读检查/证据登记。初始回执不续权，每个页边界重新问实际Auth。 */
public final class HrHandoffDomainSourceObservation {
    private final HrHandoffInventoryEvidenceRpc backend;
    private final Target target;
    private final UUID userRequest,attempt,capture;
    private final String command;
    private final Mode mode;
    private final Domain domain;
    private final Pin source,auth;
    private final PrivateKey signer;
    private final Clock clock;
    private Runnable localSlot=()->{};
    private boolean slotBound;

    public HrHandoffDomainSourceObservation(HrHandoffInventoryEvidenceRpc backend,Request original,Reply reply,Domain actualDomain,
                                               Pin marketing,Pin source,Pin auth,PrivateKey signer,Clock clock){
        this.backend=Objects.requireNonNull(backend);this.clock=Objects.requireNonNull(clock);
        this.source=Objects.requireNonNull(source);this.auth=Objects.requireNonNull(auth);this.signer=Objects.requireNonNull(signer);
        this.domain=Objects.requireNonNull(actualDomain);
        if(original==null||reply==null||marketing==null||source.key().equals(marketing.key())||source.key().equals(auth.key())
                ||marketing.key().equals(auth.key()))throw denied();
        var now=clock.instant();original.verify(marketing,now);reply.verify(original,auth,now);
        if((original.step()!=Step.BEGIN&&original.step()!=Step.STATUS)||reply.state()!=State.COLLECTING)throw denied();
        target=original.target();userRequest=original.userRequest();command=original.command();mode=original.mode();
        attempt=reply.attempt();capture=reply.captures().get(domain);
        if(capture==null)throw denied();
    }
    public Target target(){return target;}
    public Domain domain(){return domain;}
    public UUID capture(){return capture;}
    // 仅正式域技术工作线程追加本库独占槽校验。它不替代任何实际Auth核验。
    void bindLocalSlot(Runnable actual){
        if(slotBound)throw denied();
        localSlot=Objects.requireNonNull(actual);slotBound=true;
    }
    public void requireCurrent(){
        var q=query();
        var reply=transport(()->backend.observe(q));
        if(reply==null)throw unavailable();
        reply.verify(q,auth,clock.instant());localSlot.run();
    }
    public Recorded anchor(HrHandoffDomainAnchor actual){return submit(actual,null);}
    public Recorded page(HrHandoffManifestPage actual){return submit(null,actual);}
    private Recorded submit(HrHandoffDomainAnchor anchor,HrHandoffManifestPage page){
        var q=DomainRecord.sign(query(),anchor,page,signer);
        var reply=transport(()->backend.record(q));
        if(reply==null)throw unavailable();
        reply.verify(q,auth,clock.instant());localSlot.run();
        return reply;
    }
    private DomainQuery query(){
        if(Thread.currentThread().isInterrupted())throw unavailable();
        localSlot.run();
        return DomainQuery.sign(target,userRequest,command,mode,attempt,domain,capture,clock.instant(),source.id(),signer);
    }
    // 未知传输结果不自动重发。中央只能读实际原进度；固定原签页已持久时由其回执对账。
    private static <T> T transport(Supplier<T> work){
        try{return work.get();}
        catch(org.apache.dubbo.rpc.RpcException e){
            if(e.isTimeout()||e.isNetwork()||e.isNoInvokerAvailableAfterFilter())throw unavailable();
            throw e;
        }
    }
    private static AuthzException unavailable(){return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
}
