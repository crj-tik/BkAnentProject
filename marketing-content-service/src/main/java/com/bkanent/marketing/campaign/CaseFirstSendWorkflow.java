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
    private static final long LOGIN_WAIT_SECONDS = 120;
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
        requireOwnTransactions();
        if (command == null || !Boolean.TRUE.equals(command.confirmFirstSend()) || !validRequestId(command.requestId())) {
            throw CampaignDomainException.invalid("invalid case first send confirmation");
        }
        var target = new CasePreparationRequest(command.expectedBindingVersion(), command.decisionId(), command.target());
        var candidate = tx.execute(status -> authority.lockApprovedCase(accountId, target));
        var probe = requireProbe();
        var verdict = verifyRights(probe, candidate);

        return tx.execute(status -> {
            // 外部核验结束后重新锁稿、账号、终审和两份用权，避免核验期间撤权或换稿。
            var current = authority.lockApprovedCase(accountId, target);
            if (!candidate.equals(current)) throw forbidden();
            requireCurrentVerification(current, verdict);
            var previous = lockAttempt(current);
            if (previous != null) {
                requireOriginal(previous, current, command.requestId());
                return receipt(previous, lockLogin(previous.attemptId()));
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
            if (probe.requiresIsolatedLogin(current, attemptId)) {
                // 登录未完成单独留痕，不能把失败或结果未知当作可恢复的登录状态。
                jdbc.update("""
                        INSERT INTO marketing_case_sim_login_wait(attempt_id,expires_epoch) VALUES(?,?)
                        """, attemptId, Instant.now().getEpochSecond() + LOGIN_WAIT_SECONDS);
                return new Receipt(attemptId, "LOGIN_REQUIRED", false);
            }
            requireCurrentVerification(current, verdict);
            return recordIsolatedOutcome(probe, current, attemptId);
        });
    }

    public Receipt resumeAfterLogin(long accountId, ResumeCommand command) {
        requireOwnTransactions();
        if (command == null || !Boolean.TRUE.equals(command.confirmResume()) || !validRequestId(command.originalRequestId())
                || command.attemptId() == null || !command.attemptId().matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")) {
            throw CampaignDomainException.invalid("invalid case login resume confirmation");
        }
        var target = new CasePreparationRequest(command.expectedBindingVersion(), command.decisionId(), command.target());
        var initial = tx.execute(status -> lockResumable(accountId, target, command));
        var probe = requireProbe();
        var verdict = verifyRights(probe, initial.identity());
        LoginVerification loggedIn = initial.waiting().consumed() ? null : verifyLogin(probe, initial.identity(), command.attemptId());

        return tx.execute(status -> {
            var current = lockResumable(accountId, target, command);
            if (!initial.identity().equals(current.identity())) throw forbidden();
            requireCurrentVerification(current.identity(), verdict);
            if (current.waiting().consumed()) return receipt(current.previous(), current.waiting());
            // 探针的登录态须对应原账号与尝试，客户端不能传成功标记；仅恢复原命令，不产生第二笔尝试。
            requireLogin(current.identity(), current.previous().attemptId(), loggedIn);
            int changed = jdbc.update("""
                    UPDATE marketing_case_sim_login_wait SET consumed_at=CURRENT_TIMESTAMP(6)
                    WHERE attempt_id=? AND consumed_at IS NULL AND expires_epoch>?
                    """, current.previous().attemptId(), Instant.now().getEpochSecond());
            if (changed != 1) throw forbidden();
            requireCurrentVerification(current.identity(), verdict);
            return recordIsolatedOutcome(probe, current.identity(), current.previous().attemptId());
        });
    }

    public Receipt resendAfterVerifiedNotSent(long accountId, ResendCommand command) {
        requireOwnTransactions();
        if (command == null || !Boolean.TRUE.equals(command.confirmResend()) || !validRequestId(command.originalRequestId())
                || !validRequestId(command.requestId()) || command.originalRequestId().equals(command.requestId())
                || !validAttemptId(command.originalAttemptId())) {
            throw CampaignDomainException.invalid("invalid case resend confirmation");
        }
        var target = new CasePreparationRequest(command.expectedBindingVersion(), command.decisionId(), command.target());
        var initial = tx.execute(status -> lockResendContext(accountId, target, command));
        if (initial.previousResend() != null) return initial.previousResend().receipt();
        var probe = requireProbe();
        var rights = verifyRights(probe, initial.identity());
        var notSent = verifyNotSent(probe, initial.identity(), command.originalAttemptId());

        return tx.execute(status -> {
            var current = lockResendContext(accountId, target, command);
            if (!initial.identity().equals(current.identity())) throw forbidden();
            if (current.previousResend() != null) return current.previousResend().receipt();
            // 未发和使用权各自重新确认；未知结果不能直接重发，不覆盖原尝试。
            requireCurrentVerification(current.identity(), rights);
            requireNotSent(current.identity(), command.originalAttemptId(), notSent);
            String attemptId = UUID.randomUUID().toString();
            try {
                jdbc.update("""
                        INSERT INTO marketing_case_sim_resend(original_attempt_id,account_id,owner_user_id,request_id,
                            attempt_id,not_sent_evidence_id,verified_epoch,outcome)
                        VALUES(?,?,?,?,?,?,?,'SIMULATION_UNKNOWN')
                        """, command.originalAttemptId(), accountId, current.identity().owner(), command.requestId(),
                        attemptId, notSent.evidenceId(), notSent.checkedAtEpochSecond());
            } catch (DuplicateKeyException conflict) {
                throw CampaignDomainException.conflict(CampaignErrorCode.REQUEST_ID_CONFLICT, "case resend request conflicts");
            }
            requireCurrentVerification(current.identity(), rights);
            requireNotSent(current.identity(), command.originalAttemptId(), notSent);
            String outcome = simulateDelivery(probe, current.identity(), attemptId);
            jdbc.update("UPDATE marketing_case_sim_resend SET outcome=? WHERE attempt_id=?", outcome, attemptId);
            return new Receipt(attemptId, outcome, false);
        });
    }

    private ResendContext lockResendContext(long accountId, CasePreparationRequest target, ResendCommand command) {
        var identity = authority.lockApprovedCase(accountId, target);
        var original = lockAttempt(identity);
        if (original == null || !command.originalAttemptId().equals(original.attemptId())) throw forbidden();
        requireOriginal(original, identity, command.originalRequestId());
        var waiting = lockLogin(original.attemptId());
        // 未完成登录时从未认领发送，不能当成未知投递；已成功的尝试也不能重发。
        if (!"SIMULATION_UNKNOWN".equals(original.outcome()) || (waiting != null && !waiting.consumed())) throw forbidden();
        var resend = jdbc.query("""
                SELECT request_id,attempt_id,outcome FROM marketing_case_sim_resend WHERE original_attempt_id=? FOR UPDATE
                """, rs -> rs.next() ? new ResendResult(rs.getString(1), new Receipt(rs.getString(2), rs.getString(3), false))
                : null, original.attemptId());
        if (resend != null && !command.requestId().equals(resend.requestId())) {
            throw CampaignDomainException.conflict(CampaignErrorCode.PUBLICATION_TARGET_ALREADY_SENT,
                    "case already has a linked resend");
        }
        return new ResendContext(identity, resend);
    }

    private static NotSentVerification verifyNotSent(IsolatedProbe probe, CaseDispatchIdentity identity, String attemptId) {
        NotSentVerification verdict;
        try {
            verdict = probe.verifyNotSent(identity, attemptId);
        } catch (RuntimeException unavailable) {
            throw CampaignDomainException.unavailable(CampaignErrorCode.DEPENDENCY_UNAVAILABLE,
                    "case original delivery cannot be verified");
        }
        requireNotSent(identity, attemptId, verdict);
        return verdict;
    }

    private static void requireNotSent(CaseDispatchIdentity identity, String attemptId, NotSentVerification verdict) {
        if (verdict == null || verdict.outcome() != ObservedDelivery.NOT_SENT || !identity.equals(verdict.identity())
                || !attemptId.equals(verdict.attemptId()) || !validAttemptId(verdict.evidenceId())
                || !currentEvidence(verdict.checkedAtEpochSecond(), verdict.expiresAtEpochSecond())) throw forbidden();
    }

    private Resumable lockResumable(long accountId, CasePreparationRequest target, ResumeCommand command) {
        var identity = authority.lockApprovedCase(accountId, target);
        var attempt = lockAttempt(identity);
        if (attempt == null || !command.attemptId().equals(attempt.attemptId())) throw forbidden();
        requireOriginal(attempt, identity, command.originalRequestId());
        var waiting = lockLogin(attempt.attemptId());
        if (waiting == null || (!waiting.consumed() && (waiting.expires() <= Instant.now().getEpochSecond()
                || !"SIMULATION_UNKNOWN".equals(attempt.outcome())))) throw forbidden();
        return new Resumable(identity, attempt, waiting);
    }

    private Previous lockAttempt(CaseDispatchIdentity identity) {
        return jdbc.query("""
                SELECT request_id,decision_id,frozen_hash,binding_version,attempt_id,outcome
                FROM marketing_case_first_send_simulation WHERE account_id=? AND owner_user_id=? AND draft_id=? FOR UPDATE
                """, rs -> rs.next() ? new Previous(rs.getString(1), rs.getString(2), rs.getString(3),
                rs.getLong(4), rs.getString(5), rs.getString(6)) : null, identity.accountId(), identity.owner(), identity.draftId());
    }

    private LoginWait lockLogin(String attemptId) {
        return jdbc.query("""
                SELECT expires_epoch,consumed_at FROM marketing_case_sim_login_wait WHERE attempt_id=? FOR UPDATE
                """, rs -> rs.next() ? new LoginWait(rs.getLong(1), rs.getTimestamp(2) != null) : null, attemptId);
    }

    private static void requireOriginal(Previous previous, CaseDispatchIdentity identity, String requestId) {
        if (!previous.requestId().equals(requestId) || !previous.decisionId().equals(identity.decisionId())
                || !previous.frozenHash().equals(identity.frozenHash()) || previous.bindingVersion() != identity.bindingVersion()) {
            throw CampaignDomainException.conflict(CampaignErrorCode.PUBLICATION_TARGET_ALREADY_SENT,
                    "case original first send confirmation does not match");
        }
    }

    private static Receipt receipt(Previous previous, LoginWait waiting) {
        String status = previous.outcome();
        if (waiting != null && !waiting.consumed()) {
            status = waiting.expires() <= Instant.now().getEpochSecond() ? "LOGIN_EXPIRED" : "LOGIN_REQUIRED";
        }
        return new Receipt(previous.attemptId(), status, false);
    }

    private Receipt recordIsolatedOutcome(IsolatedProbe probe, CaseDispatchIdentity candidate, String attemptId) {
        String outcome = simulateDelivery(probe, candidate, attemptId);
        jdbc.update("UPDATE marketing_case_first_send_simulation SET outcome=? WHERE attempt_id=?", outcome, attemptId);
        return new Receipt(attemptId, outcome, false);
    }

    private static String simulateDelivery(IsolatedProbe probe, CaseDispatchIdentity identity, String attemptId) {
        try {
            // 这里只允许记录型隔离探针；结果未知不重试，也永远不生成真实发布回执。
            probe.recordIsolatedDelivery(identity, attemptId);
            return "SIMULATED";
        } catch (RuntimeException uncertain) {
            // 不回显下游异常；保留待人工核对的模拟记录。
            return "SIMULATION_UNKNOWN";
        }
    }

    private IsolatedProbe requireProbe() {
        // 生产没有真实核验或渠道适配器，默认关闭，不可回退到在售通道。
        var probe = probes.getIfUnique();
        if (probe == null) throw CampaignDomainException.unavailable(CampaignErrorCode.PROVIDER_NOT_CONFIGURED,
                "case first send is not enabled");
        return probe;
    }

    private static Verification verifyRights(IsolatedProbe probe, CaseDispatchIdentity identity) {
        Verification verdict;
        try {
            verdict = probe.verify(identity);
        } catch (RuntimeException unavailable) {
            throw CampaignDomainException.unavailable(CampaignErrorCode.DEPENDENCY_UNAVAILABLE,
                    "case external rights cannot be verified");
        }
        requireCurrentVerification(identity, verdict);
        return verdict;
    }

    private static LoginVerification verifyLogin(IsolatedProbe probe, CaseDispatchIdentity identity, String attemptId) {
        LoginVerification verdict;
        try {
            verdict = probe.verifyIsolatedLogin(identity, attemptId);
        } catch (RuntimeException unavailable) {
            throw CampaignDomainException.unavailable(CampaignErrorCode.DEPENDENCY_UNAVAILABLE,
                    "case channel session cannot be verified");
        }
        requireLogin(identity, attemptId, verdict);
        return verdict;
    }

    private static void requireLogin(CaseDispatchIdentity identity, String attemptId, LoginVerification verdict) {
        if (verdict == null || !verdict.ready() || !identity.equals(verdict.identity()) || !attemptId.equals(verdict.attemptId())
                || !currentEvidence(verdict.checkedAtEpochSecond(), verdict.expiresAtEpochSecond())) throw forbidden();
    }

    private static boolean validRequestId(String id) { return id != null && id.matches("[A-Za-z0-9_-]{1,96}"); }

    private static boolean validAttemptId(String id) {
        return id != null && id.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}");
    }

    private static boolean currentEvidence(long checked, long expires) {
        long now = Instant.now().getEpochSecond();
        return checked >= now - EVIDENCE_TTL_SECONDS && checked <= now
                && expires > now && expires <= checked + EVIDENCE_TTL_SECONDS;
    }

    private static void requireOwnTransactions() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("case first send must control its own transactions");
        }
    }

    static void requireCurrentVerification(CaseDispatchIdentity candidate, Verification verdict) {
        if (verdict == null || !candidate.equals(verdict.candidate()) || !verdict.bodyAllowed() || !verdict.imageAllowed()
                || !currentEvidence(verdict.checkedAtEpochSecond(), verdict.expiresAtEpochSecond())) throw forbidden();
    }

    private static CampaignDomainException forbidden() {
        return CampaignDomainException.forbidden("current case publication rights cannot be verified");
    }

    /** 仅供隔离验收注入。没有生产适配器，不承载素材、渠道地址或发布能力。 */
    public interface IsolatedProbe {
        Verification verify(CaseDispatchIdentity candidate);
        default boolean requiresIsolatedLogin(CaseDispatchIdentity identity, String attemptId) { return false; }
        default LoginVerification verifyIsolatedLogin(CaseDispatchIdentity identity, String attemptId) { return null; }
        default NotSentVerification verifyNotSent(CaseDispatchIdentity identity, String attemptId) { return null; }
        void recordIsolatedDelivery(CaseDispatchIdentity candidate, String attemptId);
    }

    private record ResendContext(CaseDispatchIdentity identity, ResendResult previousResend) { }
    private record ResendResult(String requestId, Receipt receipt) { }
    private record LoginWait(long expires, boolean consumed) { }
    private record Resumable(CaseDispatchIdentity identity, Previous previous, LoginWait waiting) { }
    private record Previous(String requestId, String decisionId, String frozenHash, long bindingVersion, String attemptId,
                    String outcome) { }
    public record Verification(CaseDispatchIdentity candidate, boolean bodyAllowed, boolean imageAllowed, long checkedAtEpochSecond,
                               long expiresAtEpochSecond) { }
    public record Command(long expectedBindingVersion, String decisionId, CaseImageTarget target, String requestId,
                          Boolean confirmFirstSend,Boolean internalDepartmentMq) {
        public Command(long v,String d,CaseImageTarget t,String k,Boolean confirm){this(v,d,t,k,confirm,null);}
    }
    public record ResumeCommand(long expectedBindingVersion, String decisionId, CaseImageTarget target,
                                String originalRequestId, String attemptId, Boolean confirmResume) { }
    public record LoginVerification(CaseDispatchIdentity identity, String attemptId, boolean ready, long checkedAtEpochSecond,
                                    long expiresAtEpochSecond) { }
    public record ResendCommand(long expectedBindingVersion, String decisionId, CaseImageTarget target,
                                String originalRequestId, String originalAttemptId, String requestId, Boolean confirmResend) { }
    public enum ObservedDelivery { NOT_SENT, SENT, UNKNOWN }
    public record NotSentVerification(CaseDispatchIdentity identity, String attemptId, ObservedDelivery outcome,
                                      String evidenceId, long checkedAtEpochSecond, long expiresAtEpochSecond) { }
    public record Receipt(String attemptId, String status, boolean published) { }
}
