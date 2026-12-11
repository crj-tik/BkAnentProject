package com.bkanent.marketing.campaign;

import com.bkanent.common.marketing.campaign.CampaignErrorCode;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority.CaseDispatchIdentity;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority.CasePreparationRequest;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority.CaseQueueTarget;
import com.bkanent.marketing.campaign.DepartmentPublicationDeliveryLedger.Attempt;
import com.bkanent.marketing.campaign.DepartmentPublicationDeliveryLedger.Claim;
import com.bkanent.marketing.campaign.DepartmentPublicationDeliveryLedger.Facts;
import com.bkanent.marketing.campaign.DepartmentPublicationDeliveryLedger.Key;
import com.bkanent.marketing.campaign.DepartmentPublicationDeliveryLedger.Outcome;
import com.bkanent.marketing.campaign.DepartmentPublicationDeliveryLedger.RightUse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

@Service
public class CasePublicationQueueWorkflow {
    private final DepartmentPublicationAuthority authority;
    private final DepartmentPublicationDeliveryLedger ledger;
    private final TransactionTemplate tx;
    private final ObjectProvider<RocketMqPublicationQueue> queues;
    private final ObjectProvider<RightsVerifier> verifiers;

    public CasePublicationQueueWorkflow(DepartmentPublicationAuthority authority, DepartmentPublicationDeliveryLedger ledger,
            PlatformTransactionManager manager, ObjectProvider<RocketMqPublicationQueue> queues,
            ObjectProvider<RightsVerifier> verifiers) {
        this.authority = authority;
        this.ledger = ledger;
        this.tx = new TransactionTemplate(manager);
        this.queues = queues;
        this.verifiers = verifiers;
    }

    public Receipt enqueue(long account, CaseFirstSendWorkflow.Command confirmation) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Case queue requires a committed claim");
        }
        if (confirmation == null || !Boolean.TRUE.equals(confirmation.confirmFirstSend()) || confirmation.requestId() == null
                || !confirmation.requestId().matches("[A-Za-z0-9_-]{1,96}")) {
            throw CampaignDomainException.invalid("invalid case queue confirmation");
        }
        var request = new CasePreparationRequest(confirmation.expectedBindingVersion(), confirmation.decisionId(), confirmation.target());
        var original = tx.execute(status -> authority.lockApprovedCaseQueueTarget(account, request));
        var key = new Key("trade-case-mq:" + account + ":" + original.identity().draftId(), "first-send");
        var facts = facts(original, confirmation.requestId());
        var prior = ledger.find(key).orElse(null);
        if (prior != null) return checkedReceipt(prior, facts);
        var queue = queues.getIfUnique();
        var verifier = verifiers.getIfUnique();
        if (queue == null || verifier == null) {
            throw CampaignDomainException.unavailable(CampaignErrorCode.PROVIDER_NOT_CONFIGURED,
                    "case MQ or trusted publication evidence is not configured");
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

        var dispatch = tx.execute(status -> {
            // 站内核验事务已结束；领取投递前再比较终审、账号、稿头、冻结图文和两份原用权。
            var current = authority.lockApprovedCaseQueueTarget(account, request);
            if (!original.equals(current)) throw forbidden();
            CaseFirstSendWorkflow.requireCurrentVerification(current.identity(), evidence);
            var attempt = ledger.createOrRead(key, facts);
            // 只有新鲜占用者可调用一次 broker，重放及进程重启均不能重新取得发送权。
            return new Dispatch(attempt, ledger.claim(key, Duration.ofSeconds(15)).orElse(null));
        });
        if (dispatch.claim() == null) return checkedReceipt(dispatch.attempt(), facts);
        return tx.execute(status -> {
            Outcome outcome;
            try {
                var current = authority.lockApprovedCaseQueueTarget(account, request);
                if (!original.equals(current)) throw forbidden();
                CaseFirstSendWorkflow.requireCurrentVerification(current.identity(), evidence);
                if (!ledger.isCurrentClaim(dispatch.claim(), Duration.ofSeconds(3))) {
                    return new Receipt(dispatch.attempt().receiptId(), dispatch.attempt().attemptId(), "QUEUE_OUTCOME_UNKNOWN", false);
                }
                // 在现有授权锁下仅做有界同步发送。事务异常时保留已提交的占用，绝不自动补投。
                Instant deadline = Instant.ofEpochSecond(Math.min(evidence.expiresAtEpochSecond(), current.rightsExpire()));
                if (dispatch.claim().expiresAt().isBefore(deadline)) deadline = dispatch.claim().expiresAt();
                var result = queue.enqueueCase(ledger.find(key).orElseThrow(), current, deadline);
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

    public record Receipt(String receiptId, String queueMessageKey, String status, boolean externalPublished) { }

    /** 首版由站内独立审核员登记的权利台账提供；隔离首发探针不能充当凭据。 */
    @FunctionalInterface
    public interface RightsVerifier {
        CaseFirstSendWorkflow.Verification verify(CaseDispatchIdentity identity);
    }
}
