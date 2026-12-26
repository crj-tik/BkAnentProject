package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.time.Clock;
import java.util.Objects;

/** 同一已受理独审的有界后台推进；每次只消费一个真实阶段/页，不替人确认，不重新提交业务。 */
final class MarketingHrPagedCaseExecution {
    static final String SWITCH="handoff.hr-rehearsal.paged-case-execution-enabled";
    private final MarketingHrCaseLedger ledger;
    final MarketingHrReviewIntentClient intent;
    private final MarketingHrPendingReviewDriver review;
    private final MarketingHrPagedPreparationDriver preparation;
    private final MarketingHrPagedFinalDriver ending;
    private final MarketingHrBackgroundSourceCoordinator sources;
    private final MarketingHrPagedActivationClient activation;
    private final MarketingHrPagedCommittedDriver committed;
    private final MarketingHrPrivateOnlyDomainBinding.NativeSource local;
    private final Clock clock;
    MarketingHrPagedCaseExecution(MarketingHrCaseLedger ledger,MarketingHrReviewIntentClient intent,
            MarketingHrPendingReviewDriver review,MarketingHrPagedPreparationDriver preparation,MarketingHrPagedFinalDriver ending,
            MarketingHrBackgroundSourceCoordinator sources,MarketingHrPagedActivationClient activation,MarketingHrPagedCommittedDriver committed,
            MarketingHrPrivateOnlyDomainBinding.NativeSource local,Clock clock){
        this.ledger=Objects.requireNonNull(ledger);this.intent=Objects.requireNonNull(intent);this.review=Objects.requireNonNull(review);
        this.preparation=Objects.requireNonNull(preparation);this.ending=Objects.requireNonNull(ending);this.sources=Objects.requireNonNull(sources);
        this.activation=Objects.requireNonNull(activation);this.committed=Objects.requireNonNull(committed);
        this.local=Objects.requireNonNull(local);this.clock=Objects.requireNonNull(clock);
    }
    /** 持久待核记录决定模式，不把旧APPROVED或旧APPLYING升级为新执行命令。 */
    boolean advance(Target t,MarketingHrCaseLedger.Phase phase,java.util.function.Supplier<UserSeal> originalReview){
        var pending=ledger.pendingReview(t);if(pending==null)return false;
        try{return advanceCurrent(t,phase,originalReview,pending);}
        catch(AuthzException blocked){
            // 超时/通信未知保持原阶段；明确权限拒绝也只有独立Auth签出真实原命令失效时才归档为失效。
            if((phase==MarketingHrCaseLedger.Phase.ACCEPTED||phase==MarketingHrCaseLedger.Phase.APPROVED)
                    &&(blocked.code()==AuthzErrorCode.PERMISSION_DENIED||blocked.code()==AuthzErrorCode.EXPIRED
                       ||blocked.code()==AuthzErrorCode.CONTEXT_CONFLICT)){
                var mode=phase==MarketingHrCaseLedger.Phase.ACCEPTED?HrHandoffInventoryEvidenceRpc.Mode.SOURCE_RECHECK:HrHandoffInventoryEvidenceRpc.Mode.PREPARE_RECHECK;
                if(sources.observeActualInvalidation(t,mode))return true;
            }
            throw blocked;
        }
    }
    private boolean advanceCurrent(Target t,MarketingHrCaseLedger.Phase phase,java.util.function.Supplier<UserSeal> originalReview,MarketingHrCaseLedger.PendingReview pending){
        switch(phase){
            case ACCEPTED -> {
                if(pending.status()!=MarketingHrCaseLedger.PendingStatus.PENDING)throw conflict();
                review.advance(t);return true;
            }
            case APPROVED -> {
                if(pending.status()!=MarketingHrCaseLedger.PendingStatus.VERIFIED)throw conflict();
                // 原权威资格的既有有效截止；不以新的后台时间人为续权。
                if(clock.instant().getEpochSecond()>=pending.receipt().deadline()){
                    if(sources.observeActualInvalidation(t,HrHandoffInventoryEvidenceRpc.Mode.PREPARE_RECHECK))return true;
                    throw new AuthzException(AuthzErrorCode.EXPIRED);
                }
                var p=preparation.advance(t);
                if(p.stage()==MarketingHrPagedPreparationDriver.Stage.SOURCE_STALE){
                    ledger.invalidateApprovedExecution(t,pending.receipt().request(),pending.receipt().commandDigest(),
                            MarketingHrCaseLedger.PendingStatus.STALE);return true;
                }
                if(p.stage()!=MarketingHrPagedPreparationDriver.Stage.ALL_LOCAL_PAGES_RECORDED)return true;
                var f=ending.advance(t);
                if(f.stage()==MarketingHrPagedFinalDriver.Stage.SOURCE_STALE){
                    ledger.invalidateApprovedExecution(t,pending.receipt().request(),pending.receipt().commandDigest(),
                            MarketingHrCaseLedger.PendingStatus.STALE);return true;
                }
                if(f.stage()!=MarketingHrPagedFinalDriver.Stage.ALL_DOMAINS_FINAL_NO_EFFECT)return true;
                var current=sources.advanceSource(t,HrHandoffInventoryEvidenceRpc.Mode.COMMIT_RECHECK);
                if(current.stage()==MarketingHrBackgroundSourceCoordinator.Stage.SOURCE_STALE){
                    ledger.invalidateApprovedExecution(t,pending.receipt().request(),pending.receipt().commandDigest(),
                            MarketingHrCaseLedger.PendingStatus.STALE);return true;
                }
                if(current.stage()!=MarketingHrBackgroundSourceCoordinator.Stage.SOURCE_VERIFIED)return true;
                // 只有实际四域无效果准备及最后真实根齐全，才请求原ACTIVATE。最终同库围栏重核。
                var granted=activation.authorize(t,originalReview.get(),current.attempt());
                activation.commit(granted,local.writer().pagedActivationFence(granted.request(),local.scope()));
                return true;
            }
            case APPLYING -> { committed.advance(t);return true; }
            case COMPLETE,REJECTED,STALE -> { return false; }
            default -> throw conflict();
        }
    }
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
