package com.bkanent.marketing.campaign;

import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.marketing.campaign.CampaignErrorCode;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority.CaseDispatchIdentity;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority.CasePreparationRequest;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority.CaseQueueTarget;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority.GroupPreparationRequest;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority.GroupQueueTarget;
import com.bkanent.marketing.campaign.DepartmentPublicationDeliveryLedger.Attempt;
import com.bkanent.marketing.campaign.DepartmentPublicationDeliveryLedger.Claim;
import com.bkanent.marketing.campaign.DepartmentPublicationDeliveryLedger.Facts;
import com.bkanent.marketing.campaign.DepartmentPublicationDeliveryLedger.Key;
import com.bkanent.marketing.campaign.DepartmentPublicationDeliveryLedger.Outcome;
import com.bkanent.marketing.campaign.DepartmentPublicationDeliveryLedger.RightUse;
import com.bkanent.marketing.draft.TradeCaseGroupRightSubject;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;

@Service
public class CasePublicationQueueWorkflow {
    private final DepartmentPublicationAuthority authority;
    private final DepartmentPublicationDeliveryLedger ledger;
    private final TransactionTemplate tx;
    private final ObjectProvider<RocketMqPublicationQueue> queues;
    private final ObjectProvider<RightsVerifier> verifiers;
    private final TradeCaseListingStatusClient tradeCaseSource;
    private MarketingHrStationMqOrigin stationOrigin;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindStationOrigin(MarketingHrStationMqOrigin origin){stationOrigin=origin;}

    public CasePublicationQueueWorkflow(DepartmentPublicationAuthority authority, DepartmentPublicationDeliveryLedger ledger,
            PlatformTransactionManager manager, ObjectProvider<RocketMqPublicationQueue> queues,
            ObjectProvider<RightsVerifier> verifiers,TradeCaseListingStatusClient tradeCaseSource) {
        this.authority = authority;
        this.ledger = ledger;
        this.tx = new TransactionTemplate(manager);
        this.queues = queues;
        this.verifiers = verifiers;
        this.tradeCaseSource = java.util.Objects.requireNonNull(tradeCaseSource);
    }

    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private MarketingHrInternalCaseMq internalCaseMq;

    public Receipt enqueue(long account, CaseFirstSendWorkflow.Command confirmation) {
        validateConfirmation(confirmation == null ? null : confirmation.confirmFirstSend(),
                confirmation == null ? null : confirmation.requestId());
        if(Boolean.TRUE.equals(confirmation.internalDepartmentMq()))return enqueueByOriginalDepartment(account,confirmation);
        var request = new CasePreparationRequest(confirmation.expectedBindingVersion(), confirmation.decisionId(), confirmation.target());
        Supplier<CaseQueueTarget> lockTarget = () -> authority.lockApprovedCaseQueueTarget(account, request);
        var original = tx.execute(status -> lockTarget.get());
        var key = firstSendKey(account, original.identity().draftId());
        var facts = facts(original, confirmation.requestId());
        var prior = ledger.find(key).orElse(null);
        if (prior != null) return checkedReceipt(prior, facts);
        var queue = requireQueue();
        var verifier = verifiers.getIfUnique();
        if (verifier == null) {
            throw CampaignDomainException.unavailable(CampaignErrorCode.PROVIDER_NOT_CONFIGURED,
                    "case trusted publication evidence is not configured");
        }
        CaseFirstSendWorkflow.Verification evidence;
        try {
            evidence = verifier.verify(original.identity());
        } catch (CampaignDomainException | com.bkanent.common.authz.AuthzException denied) {
            throw denied;
        } catch (RuntimeException unavailable) {
            throw CampaignDomainException.unavailable(CampaignErrorCode.DEPENDENCY_UNAVAILABLE,
                    "case registered rights cannot be verified");
        }
        CaseFirstSendWorkflow.requireCurrentVerification(original.identity(), evidence);

        return dispatch(key, facts, original, lockTarget, current -> {
            CaseFirstSendWorkflow.requireCurrentVerification(current.identity(), evidence);
            requireTradeSource(current.identity().owner(),current.identity().draftId(),current.revision());
            return Math.min(evidence.expiresAtEpochSecond(), current.rightsExpire());
        }, queue::enqueueCase);
    }

    public Receipt enqueueGroup(long account, GroupCommand confirmation) {
        validateConfirmation(confirmation == null ? null : confirmation.confirmFirstSend(),
                confirmation == null ? null : confirmation.requestId());
        if(internalCaseMq!=null&&internalCaseMq.isInternalGroup(confirmation.target()))return enqueueOriginalDepartmentGroup(account,confirmation);
        var request = new GroupPreparationRequest(confirmation.expectedBindingVersion(), confirmation.decisionId(),
                confirmation.target());
        Supplier<GroupQueueTarget> lockTarget = () -> authority.lockApprovedGroupQueueTarget(account, request);
        var original = tx.execute(status -> lockTarget.get());
        var key = firstSendKey(account, original.ref().draftId());
        var facts = groupFacts(original, confirmation.requestId());
        var prior = ledger.find(key).orElse(null);
        if (prior != null) return checkedReceipt(prior, facts);
        var queue = requireQueue();
        // 双图直接锁独立终审、当时真实过户证据和当前三笔登记，不接受单图核验器或准备回执。
        var auth = AuthzRequestScope.requireCurrent();
        long deadline = Math.min(Instant.now().plusSeconds(15).getEpochSecond(),
                Math.min(Math.min(auth.context().expiresAtEpochSecond(), auth.context().runHardDeadlineEpochSecond()),
                        auth.freshness().notAfterEpochSecond()));
        if (auth.snapshot().grantDeadlineEpochSecond() != null) {
            deadline = Math.min(deadline, auth.snapshot().grantDeadlineEpochSecond());
        }
        final long verifiedUntil = deadline;
        return dispatch(key, facts, original, lockTarget, current -> {
            requireTradeSource(current.owner(),current.ref().draftId(),current.ref().revision());
            long end = Math.min(verifiedUntil, current.rightsExpire());
            if (Instant.now().getEpochSecond() >= end) throw forbidden();
            return end;
        }, queue::enqueueGroup);
    }

    private Receipt enqueueByOriginalDepartment(long department,CaseFirstSendWorkflow.Command command){
        if(internalCaseMq==null)throw forbidden();
        Supplier<MarketingHrInternalCaseMq.Admission> locked=()->internalCaseMq.lockForQueue(department,command);
        var orig=tx.execute(s->locked.get());var c=orig.consent();var s=orig.subject();var approved=orig.decision();
        // 同稿唯一内部首投；临时错拨部门、换人、换版或改请求都不能再产生另一个原键。
        var key=new Key("trade-case-internal-mq:"+c.company()+":"+c.draft(),"first-send");
        String snapshot=MarketingHrInternalCaseMq.digest("trade-case-internal-mq:v1",command.requestId(),c.company(),
            c.department(),c.operator(),approved.id(),approved.digest(),s.frozenHash());
        var facts=new Facts(c.operator(),c.department(),c.department(),1,VerifiedPublicationPort.Queue.LEDGER_PLATFORM,approved.id(),1,snapshot,c.draft(),
            c.revision(),s.frozenHash(),List.of(new RightUse(approved.image(),s.imageUuid(),s.imageVersion(),s.imageHash(),"TRADE_COMPLETED_CASE")));
        var prior=ledger.find(key).orElse(null);
        if(prior!=null)return checkedReceipt(prior,facts);
        var queue=requireQueue();
        return dispatch(key,facts,orig,locked,current->{
            var source=current.consent();
            requireTradeSource(source.author(),source.draft(),source.revision());
            return current.expiry();
        },queue::enqueueInternalCase,
                (attempt,current,until)->internalCaseMq.recordAttempt(attempt,current,until));
    }

    private Receipt enqueueOriginalDepartmentGroup(long department,GroupCommand command){
        Supplier<MarketingHrInternalCaseMq.GroupAdmission> locked=()->internalCaseMq.lockForGroupQueue(department,command);
        var o=tx.execute(s->locked.get());var c=o.consent();var approved=o.decision();
        var target=o.target();var g=o.group();
        var key=new Key("trade-case-internal-mq:"+c.company()+":"+c.draft(),"first-send");
        var a=g.images().get(0);var b=g.images().get(1);
        String snap=MarketingHrInternalCaseMq.digest("trade-case-internal-group-mq:v1",command.requestId(),c.company(),
            c.department(),c.operator(),approved.id(),approved.digest(),target.groupHash(),a.previewSha256(),b.previewSha256());
        var facts=new Facts(c.operator(),c.department(),c.department(),1,VerifiedPublicationPort.Queue.LEDGER_PLATFORM,approved.id(),1,
            snap,c.draft(),c.revision(),c.frozen(),List.of(new RightUse(approved.image(),a.imageUuid(),a.imageVersion(),a.imageHash(),"TRADE_COMPLETED_CASE"),
                new RightUse(approved.second(),b.imageUuid(),b.imageVersion(),b.imageHash(),"TRADE_COMPLETED_CASE")));
        var prior=ledger.find(key).orElse(null);
        if(prior!=null)return checkedReceipt(prior,facts);
        var queue=requireQueue();
        return dispatch(key,facts,o,locked,current->{
            var source=current.consent();
            requireTradeSource(source.author(),source.draft(),source.revision());
            return current.expiry();
        },queue::enqueueInternalGroup,
                (attempt,current,until)->internalCaseMq.recordGroupAttempt(attempt,current,until));
    }

    private void requireTradeSource(long author,String draft,long revision){
        Long company=AuthzRequestScope.requireCurrent().context().companyId();
        if(company==null)throw forbidden();
        // 入口先返回确切旧键回执；只有新的占用和实际首次投递重新核成交有效性。
        tradeCaseSource.requireActive(company,author,draft,revision);
    }

    static Key firstSendKey(long account, String draft) {
        // 单图与双图共用同账号同逻辑稿的首发防重键，换版本、模式或请求号都不是新的首发。
        return new Key("trade-case-mq:" + account + ":" + draft, "first-send");
    }

    private RocketMqPublicationQueue requireQueue() {
        var queue = queues.getIfUnique();
        if (queue == null) throw CampaignDomainException.unavailable(CampaignErrorCode.PROVIDER_NOT_CONFIGURED,
                "case MQ is not configured");
        return queue;
    }

    private static void validateConfirmation(Boolean confirm, String requestId) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Case queue requires a committed claim");
        }
        if (!Boolean.TRUE.equals(confirm) || requestId == null || !requestId.matches("[A-Za-z0-9_-]{1,96}")) {
            throw CampaignDomainException.invalid("invalid case queue confirmation");
        }
    }

    private <T> Receipt dispatch(Key key, Facts facts, T original, Supplier<T> lockTarget,
                                 ToLongFunction<T> finalDeadline, QueueSend<T> enqueue) {
        return dispatch(key,facts,original,lockTarget,finalDeadline,enqueue,stationOrigin==null?null:(a,t,d)->
                    stationOrigin.recordCase(a,t instanceof GroupQueueTarget,d));
    }
    private <T> Receipt dispatch(Key key, Facts facts, T original, Supplier<T> lockTarget,
                                 ToLongFunction<T> finalDeadline, QueueSend<T> enqueue,OriginWriter<T> origin) {
        var dispatch = tx.execute(status -> {
            // 领取投递前重核同一终审、账号、当前稿头和每项原用权。
            var current = lockTarget.get();
            if (!original.equals(current)) throw forbidden();
            long originalDeadline=finalDeadline.applyAsLong(current);
            var attempt=origin==null?ledger.createOrRead(key,facts):ledger.createWithStationOrigin(key,facts,created->
                origin.record(created,current,originalDeadline));
            // 只有新鲜占用者可调用一次 broker，重放及进程重启均不能重新取得发送权。
            return new Dispatch(attempt, ledger.claim(key, Duration.ofSeconds(15)).orElse(null));
        });
        if (dispatch.claim() == null) return checkedReceipt(dispatch.attempt(), facts);
        return tx.execute(status -> {
            Outcome outcome;
            try {
                var current = lockTarget.get();
                if (!original.equals(current)) throw forbidden();
                long authorizedUntil = finalDeadline.applyAsLong(current);
                if (!ledger.isCurrentClaim(dispatch.claim(), Duration.ofSeconds(3))) {
                    return new Receipt(dispatch.attempt().receiptId(), dispatch.attempt().attemptId(), "QUEUE_OUTCOME_UNKNOWN", false);
                }
                // 在现有授权锁下仅做有界同步发送。事务异常时保留已提交的占用，绝不自动补投。
                Instant deadline = Instant.ofEpochSecond(authorizedUntil);
                if (dispatch.claim().expiresAt().isBefore(deadline)) deadline = dispatch.claim().expiresAt();
                var result = enqueue.send(ledger.find(key).orElseThrow(), current, deadline);
                outcome = switch (result) {
                    case ENQUEUED -> Outcome.ENQUEUED;
                    case FAILED -> Outcome.FAILED;
                    default -> Outcome.OUTCOME_UNKNOWN;
                };
            } catch (CampaignDomainException | com.bkanent.common.authz.AuthzException denied) {
                // 返回失败并提交无投递回执；事务内抛出异常会回滚该结论。
                boolean recorded = ledger.finalizeClaim(dispatch.claim(), Outcome.FAILED, null);
                return new Receipt(dispatch.attempt().receiptId(), dispatch.attempt().attemptId(),
                        recorded ? "FAILED" : "QUEUE_OUTCOME_UNKNOWN", false);
            }
            if (!ledger.finalizeClaim(dispatch.claim(), outcome, null)) {
                return new Receipt(dispatch.attempt().receiptId(), dispatch.attempt().attemptId(), "QUEUE_OUTCOME_UNKNOWN", false);
            }
            return checkedReceipt(ledger.find(key).orElseThrow(), facts);
        });
    }

    @FunctionalInterface
    private interface OriginWriter<T> { void record(Attempt a,T target,long limit); }

    @FunctionalInterface
    private interface QueueSend<T> {
        VerifiedPublicationPort.DeliveryStatus send(Attempt attempt, T target, Instant deadline);
    }

    private static Facts groupFacts(GroupQueueTarget target, String requestId) {
        var ref = target.ref();
        // 模式独立摘要固定顺序、正文用权和原终审；台账的图用权列表自身不承载顺序。
        String snapshot = CampaignHash.sha256(String.join("\n", "trade-case-group-mq:v1", requestId,
                Long.toString(target.account()), Long.toString(target.binding()), target.decisionId(), ref.groupHash(),
                target.approvalDigest(), target.bodyHash(), target.bodyRightId(),
                target.images().get(0).previewSha256(), target.images().get(1).previewSha256()));
        return new Facts(target.owner(), target.department(), target.account(), target.binding(),
                VerifiedPublicationPort.Queue.LEDGER_PLATFORM, target.decisionId(), 1, snapshot, ref.draftId(),
                ref.revision(), ref.groupHash(), target.images().stream()
                        .map(DepartmentPublicationAuthority.GroupQueueImage::rightUse).toList());
    }

    private static Facts facts(CaseQueueTarget target, String requestId) {
        var identity = target.identity();
        // 固定目标键禁止换请求号补投；独立摘要绑定本次明确确认及确切的终审身份。
        String snapshot = CampaignHash.sha256(String.join("\n", "trade-case-mq:v1", requestId,
                Long.toString(identity.accountId()), Long.toString(identity.bindingVersion()), identity.decisionId(),
                identity.frozenHash(), identity.bodyRightId(), identity.imageRightId()));
        return new Facts(identity.owner(), target.department(), identity.accountId(), identity.bindingVersion(),
                VerifiedPublicationPort.Queue.LEDGER_PLATFORM, identity.decisionId(), 1, snapshot, identity.draftId(),
                target.revision(), identity.frozenHash(),
                List.of(new RightUse(identity.imageRightId(), target.imageUuid(), target.imageVersion(), target.imageHash(),
                        "TRADE_COMPLETED_CASE")));
    }

    private static Receipt checkedReceipt(Attempt attempt, Facts expected) {
        if (!attempt.facts().equals(expected)) {
            throw CampaignDomainException.conflict(CampaignErrorCode.REQUEST_ID_CONFLICT,
                    "case queue already has a different confirmation");
        }
        String state = switch (attempt.status()) {
            case ENQUEUED -> "ENQUEUED";
            case FAILED -> "FAILED";
            default -> "QUEUE_OUTCOME_UNKNOWN";
        };
        return new Receipt(attempt.receiptId(), attempt.attemptId(), state, false);
    }

    private static CampaignDomainException forbidden() {
        return CampaignDomainException.forbidden("current case publication rights cannot be verified");
    }

    private record Dispatch(Attempt attempt, Claim claim) { }

    public record GroupCommand(long expectedBindingVersion, String decisionId, TradeCaseGroupRightSubject.Target target,
                               String requestId, Boolean confirmFirstSend) { }

    public record Receipt(String receiptId, String queueMessageKey, String status, boolean externalPublished) { }

    /** 单图首版由有权管理员登记和核实的站内台账提供；隔离首发探针不能充当凭据。 */
    @FunctionalInterface
    public interface RightsVerifier {
        CaseFirstSendWorkflow.Verification verify(CaseDispatchIdentity identity);
    }
}
