package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.util.*;

/** 只协调同一中央原命令的当前源证，不办理独审通过或业务写。顺序由实际Auth原清单页游标决定。 */
final class MarketingHrBackgroundSourceCoordinator {
    enum Stage { SOURCE_IN_PROGRESS, SOURCE_VERIFIED, SOURCE_STALE, SOURCE_FAILED }
    record Progress(Stage stage,UUID attempt,Domain active,String verifiedRoot,AuthzErrorCode reason){}
    private final MarketingHrCaseLedger ledger;
    private final MarketingHrInventoryEvidenceClient evidence;
    private final MarketingHrDomainSnapshotClient domains;
    MarketingHrBackgroundSourceCoordinator(MarketingHrCaseLedger ledger,MarketingHrInventoryEvidenceClient evidence,MarketingHrDomainSnapshotClient domains){
        this.ledger=Objects.requireNonNull(ledger);this.evidence=Objects.requireNonNull(evidence);this.domains=Objects.requireNonNull(domains);
    }
    boolean observeActualInvalidation(Target target,HrHandoffInventoryEvidenceRpc.Mode mode){return evidence.observeActualInvalidation(target,mode);}
    Progress advanceSource(Target target,HrHandoffInventoryEvidenceRpc.Mode mode){
        var version=ledger.current(target);var expected=MarketingHrCaseWorkflow.archivedSourceDigests(version);
        var exchange=evidence.beginExchange(target,mode);var reply=exchange.reply();var attempt=reply.attempt();
        if(reply.state()==HrHandoffInventoryEvidenceRpc.State.FAILED)
            return new Progress(Stage.SOURCE_FAILED,attempt,null,null,reply.failure());
        if(reply.state()==HrHandoffInventoryEvidenceRpc.State.ABANDONED)throw conflict();
        Domain active=reply.nextFamily()<Family.values().length?Family.values()[reply.nextFamily()].domain():null;
        // 每过一域都必须读实际域任务完整证。仅Auth游标或老源页不能冒称本域实际盘点完成。
        for(var d:Domain.values()){
            if(d==active)break;
            var view=domains.status(d,exchange).view();
            var blocked=completed(attempt,d,expected.get(d),view);
            if(blocked!=null)return blocked;
        }
        if(active==null){
            if(reply.state()==HrHandoffInventoryEvidenceRpc.State.VERIFIED&&target.manifestDigest().equals(reply.verifiedRoot()))
                return new Progress(Stage.SOURCE_VERIFIED,attempt,null,reply.verifiedRoot(),null);
            if(reply.state()==HrHandoffInventoryEvidenceRpc.State.READY)return pending(attempt,null);
            throw conflict();
        }
        if(reply.state()!=HrHandoffInventoryEvidenceRpc.State.COLLECTING)throw conflict();
        var observed=domains.status(active,exchange);var view=observed.view();
        if(view.state()==HrHandoffDomainSnapshotTaskRpc.State.NOT_ACCEPTED){
            // 实际本域已证原capture未受理才启动；调用超时后下次只读同capture，绝不盲重发。
            view=domains.start(active,exchange,observed);
            if(view.state()==HrHandoffDomainSnapshotTaskRpc.State.NOT_ACCEPTED)throw conflict();
        }
        var result=completed(attempt,active,expected.get(active),view);
        // 即使本域完整，也等Auth真实游标下一次读回后才触发下一域。
        return result==null?pending(attempt,active):result;
    }
    private Progress completed(UUID attempt,Domain domain,String expected,HrHandoffDomainSnapshotTaskRpc.View actual){
        return switch(actual.state()){
            case CAPTURED -> expected.equals(actual.root())?null:new Progress(Stage.SOURCE_STALE,attempt,domain,null,AuthzErrorCode.CONTEXT_CONFLICT);
            case ACCEPTED,RUNNING -> pending(attempt,domain);
            case FAILED,INTERRUPTED -> new Progress(Stage.SOURCE_FAILED,attempt,domain,null,actual.failure());
            case NOT_ACCEPTED -> throw conflict();
        };
    }
    private static Progress pending(UUID attempt,Domain domain){return new Progress(Stage.SOURCE_IN_PROGRESS,attempt,domain,null,null);}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
