package com.bkanent.marketing.campaign;

import com.bkanent.common.marketing.campaign.CampaignErrorCode;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority.CaseImageTarget;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority.CaseDispatchIdentity;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority.CasePreparationRequest;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.UUID;

@Service
public class CaseFirstSendWorkflow {
    private static final long EVIDENCE_TTL_SECONDS = 30;
    private final JdbcTemplate jdbc;
    private final DepartmentPublicationAuthority authority;
    private final TransactionTemplate tx;
    private final ObjectProvider<IsolatedProbe> probes;

    public CaseFirstSendWorkflow(JdbcTemplate jdbc, DepartmentPublicationAuthority authority,
                                 PlatformTransactionManager manager, ObjectProvider<IsolatedProbe> probes) {
        this.jdbc = jdbc;
        this.authority = authority;
        this.tx = new TransactionTemplate(manager);
        this.probes = probes;
    }

    public Receipt confirmFirstSend(long accountId, Command command) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("case first send must control its own transactions");
        }
        if (command == null || !Boolean.TRUE.equals(command.confirmFirstSend()) || command.requestId() == null
                || !command.requestId().matches("[A-Za-z0-9_-]{1,96}")) {
            throw CampaignDomainException.invalid("invalid case first send confirmation");
        }
        var target = new CasePreparationRequest(command.expectedBindingVersion(), command.decisionId(), command.target());
        var candidate = tx.execute(status -> authority.lockApprovedCase(accountId, target));

        // 没有可信许可核验和渠道隔离探针时保持关闭；生产未注册实现，不能走在售发送通道。
        var probe = probes.getIfUnique();
        if (probe == null) throw CampaignDomainException.unavailable(CampaignErrorCode.PROVIDER_NOT_CONFIGURED,
                "case first send is not enabled");
        Verification verdict;
        try {
            verdict = probe.verify(candidate);
        } catch (RuntimeException unavailable) {
            throw CampaignDomainException.unavailable(CampaignErrorCode.DEPENDENCY_UNAVAILABLE,
                    "case external rights cannot be verified");
        }
        requireCurrentVerification(candidate, verdict);

        return tx.execute(status -> {
            // 外部核验结束后重新锁稿、账号、终审和两份用权，避免核验期间撤权或换稿。
            var current = authority.lockApprovedCase(accountId, target);
            if (!candidate.equals(current)) throw forbidden();
            requireCurrentVerification(current, verdict);
            var previous = jdbc.query("""
                    SELECT request_id,decision_id,frozen_hash,binding_version,attempt_id,outcome
                    FROM marketing_case_first_send_simulation WHERE account_id=? AND owner_user_id=? AND draft_id=? FOR UPDATE
                    """, rs -> rs.next() ? new Previous(rs.getString(1), rs.getString(2), rs.getString(3),
                    rs.getLong(4), rs.getString(5), rs.getString(6)) : null, accountId, current.owner(), current.draftId());
            if (previous != null) {
                if (!previous.requestId().equals(command.requestId()) || !previous.decisionId().equals(current.decisionId())
                        || !previous.frozenHash().equals(current.frozenHash()) || previous.bindingVersion() != current.bindingVersion()) {
                    throw CampaignDomainException.conflict(CampaignErrorCode.PUBLICATION_TARGET_ALREADY_SENT,
                            "case first send has already been simulated");
                }
                return new Receipt(previous.attemptId(), previous.outcome(), false);
            }
            String attemptId = UUID.randomUUID().toString();
            try {
                jdbc.update("""
                        INSERT INTO marketing_case_first_send_simulation(account_id,owner_user_id,draft_id,request_id,
                            decision_id,frozen_hash,binding_version,attempt_id,outcome)
                        VALUES(?,?,?,?,?,?,?,?,'SIMULATION_UNKNOWN')
                        """, accountId, current.owner(), current.draftId(), command.requestId(), current.decisionId(),
                        current.frozenHash(), current.bindingVersion(), attemptId);
            } catch (DuplicateKeyException conflict) {
                throw CampaignDomainException.conflict(CampaignErrorCode.REQUEST_ID_CONFLICT, "case first send request conflicts");
            }
            requireCurrentVerification(current, verdict);
            String outcome = "SIMULATION_UNKNOWN";
            try {
                // 这里只允许记录型隔离探针；结果未知不重试，也永远不生成真实发布回执。
                probe.recordIsolatedDelivery(current, attemptId);
                outcome = "SIMULATED";
            } catch (RuntimeException uncertain) {
                // 不回显下游异常；保留待人工核对的模拟记录。
            }
            jdbc.update("UPDATE marketing_case_first_send_simulation SET outcome=? WHERE attempt_id=?", outcome, attemptId);
            return new Receipt(attemptId, outcome, false);
        });
    }

    private static void requireCurrentVerification(CaseDispatchIdentity candidate, Verification verdict) {
        long now = Instant.now().getEpochSecond();
        if (verdict == null || !candidate.equals(verdict.candidate()) || !verdict.bodyAllowed() || !verdict.imageAllowed()
                || verdict.checkedAtEpochSecond() < now - EVIDENCE_TTL_SECONDS || verdict.checkedAtEpochSecond() > now
                || verdict.expiresAtEpochSecond() <= now
                || verdict.expiresAtEpochSecond() > verdict.checkedAtEpochSecond() + EVIDENCE_TTL_SECONDS) throw forbidden();
    }

    private static CampaignDomainException forbidden() {
        return CampaignDomainException.forbidden("current case publication rights cannot be verified");
    }

    /** 仅供隔离验收注入。没有生产适配器，不承载素材、渠道地址或发布能力。 */
    public interface IsolatedProbe {
        Verification verify(CaseDispatchIdentity candidate);
        void recordIsolatedDelivery(CaseDispatchIdentity candidate, String attemptId);
    }

    record Previous(String requestId, String decisionId, String frozenHash, long bindingVersion, String attemptId,
                    String outcome) { }
    public record Verification(CaseDispatchIdentity candidate, boolean bodyAllowed, boolean imageAllowed, long checkedAtEpochSecond,
                               long expiresAtEpochSecond) { }
    public record Command(long expectedBindingVersion, String decisionId, CaseImageTarget target, String requestId,
                          Boolean confirmFirstSend) { }
    public record Receipt(String attemptId, String status, boolean published) { }
}
