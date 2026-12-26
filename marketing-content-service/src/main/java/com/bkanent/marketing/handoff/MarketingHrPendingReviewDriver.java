package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.time.Clock;
import java.util.Objects;

/** 单次推进原待核独审。未知仅报告原状，不重新发起人命令，也不办理任何准备或生效。 */
final class MarketingHrPendingReviewDriver {
    enum State { SOURCE_IN_PROGRESS, SOURCE_FAILED, SOURCE_STALE, APPROVED, AUTH_INVALIDATED }
    record Result(State state,AuthzErrorCode reason,MarketingHrCaseLedger.ActorAction approval){}
    private final MarketingHrCaseLedger ledger;
    private final MarketingHrBackgroundSourceCoordinator sources;
    private final MarketingHrBackgroundReviewClient review;
    private final Clock clock;
    MarketingHrPendingReviewDriver(MarketingHrCaseLedger ledger,MarketingHrBackgroundSourceCoordinator sources,
                                  MarketingHrBackgroundReviewClient review,Clock clock){
        this.ledger=Objects.requireNonNull(ledger);this.sources=Objects.requireNonNull(sources);
        this.review=Objects.requireNonNull(review);this.clock=Objects.requireNonNull(clock);
    }
    Result advance(Target target){
        if(target==null||org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())throw conflict();
        var original=ledger.pendingReview(target);
        if(original==null)throw conflict();
        var phase=ledger.current(target).phase();
        if(original.status()!=MarketingHrCaseLedger.PendingStatus.PENDING||phase!=MarketingHrCaseLedger.Phase.ACCEPTED)throw conflict();
        if(expired(original))return closed(original);
        MarketingHrBackgroundSourceCoordinator.Progress source;
        try{source=sources.advanceSource(target,HrHandoffInventoryEvidenceRpc.Mode.SOURCE_RECHECK);}
        catch(AuthzException blocked){
            // 只有原权威批准请求明确过期才能在此认定失效；传输或短证过期不能伪装成业务拒绝。
            if(blocked.code()==AuthzErrorCode.EXPIRED&&expired(original))return closed(original);
            throw blocked;
        }
        return switch(source.stage()){
            case SOURCE_IN_PROGRESS -> new Result(State.SOURCE_IN_PROGRESS,null,null);
            case SOURCE_FAILED -> new Result(State.SOURCE_FAILED,source.reason(),null);
            case SOURCE_STALE -> {
                ledger.invalidatePendingReview(target,original.receipt().request(),original.receipt().commandDigest(),
                        MarketingHrCaseLedger.PendingStatus.STALE);
                yield new Result(State.SOURCE_STALE,source.reason(),null);
            }
            case SOURCE_VERIFIED -> {
                try{
                    yield new Result(State.APPROVED,null,review.complete(target,source));
                }catch(AuthzException blocked){
                    if(blocked.code()!=AuthzErrorCode.EXPIRED)throw blocked;
                    if(expired(original))yield closed(original);
                    // 旧根已逾短窗，保持原命令待核。下一次由Auth独立决定是否从全新快照重读。
                    yield new Result(State.SOURCE_IN_PROGRESS,AuthzErrorCode.EXPIRED,null);
                }
            }
        };
    }
    private Result closed(MarketingHrCaseLedger.PendingReview original){
        ledger.invalidatePendingReview(original.target(),original.receipt().request(),original.receipt().commandDigest(),
                MarketingHrCaseLedger.PendingStatus.AUTH_INVALIDATED);
        return new Result(State.AUTH_INVALIDATED,AuthzErrorCode.EXPIRED,null);
    }
    private boolean expired(MarketingHrCaseLedger.PendingReview original){return clock.instant().getEpochSecond()>=original.receipt().deadline();}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
