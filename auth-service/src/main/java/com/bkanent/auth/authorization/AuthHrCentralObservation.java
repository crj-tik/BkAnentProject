package com.bkanent.auth.authorization;

import com.bkanent.common.authz.*;
import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.Objects;
import java.util.UUID;

/** 限定本案后台只读中央原账本。只核实际原案状态，不颁发授权或修改业务。 */
final class AuthHrCentralObservation {
    record Observed(HrHandoffCommandStateRpc.Query query,HrHandoffCommandStateRpc.Proof proof) { }
    private final HrHandoffCommandStateRpc central;
    private final Pin auth,marketing;
    private final PrivateKey signer;
    private final Clock clock;

    AuthHrCentralObservation(HrHandoffCommandStateRpc central,Pin auth,Pin marketing,PrivateKey signer,Clock clock){
        this.central=Objects.requireNonNull(central);this.auth=Objects.requireNonNull(auth);this.marketing=Objects.requireNonNull(marketing);
        this.signer=Objects.requireNonNull(signer);this.clock=Objects.requireNonNull(clock);
        if(auth.key().equals(marketing.key()))throw unavailable();
    }
    Observed observe(Target target,UUID request,String originalCommand,AuthHrInventoryEvidenceStore.Purpose purpose){
        var action=expected(purpose);
        var q=HrHandoffCommandStateRpc.Query.sign(target,request,originalCommand,action,null,null,clock.instant(),auth.id(),signer);
        final HrHandoffCommandStateRpc.Proof reply;
        try{reply=central.state(q);}
        catch(org.apache.dubbo.rpc.RpcException failure){
            if(failure.isTimeout()||failure.isNetwork()||failure.isNoInvokerAvailableAfterFilter())throw unavailable();
            throw failure;
        }
        if(reply==null)throw unavailable();
        var observed=new Observed(q,reply);
        verify(observed,target,request,originalCommand,purpose);
        return observed;
    }
    // 本地原事务内只复验本次实际收到且仍在短期限内的证明，不能持锁再等远端。
    void verify(Observed observation,Target t,UUID request,String command,AuthHrInventoryEvidenceStore.Purpose purpose){
        if(observation==null||observation.query()==null||observation.proof()==null)throw unavailable();
        var q=observation.query();var now=clock.instant();
        if(!q.target().equals(t)||!q.request().equals(request)||!q.command().equals(command)||q.purpose()!=expected(purpose))
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        q.verify(auth,now);
        observation.proof().verify(q,marketing,now);
    }
    private static HrHandoffCommandStateRpc.Purpose expected(AuthHrInventoryEvidenceStore.Purpose purpose){
        if(purpose==null)throw unavailable();
        return switch(purpose){
            case SOURCE_RECHECK -> HrHandoffCommandStateRpc.Purpose.AUTH_PENDING;
            case PREPARE_RECHECK,FINAL_RECHECK,COMMIT_RECHECK -> HrHandoffCommandStateRpc.Purpose.AUTH_APPROVED;
        };
    }
    private static AuthzException unavailable(){return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
}
