package com.bkanent.marketing.campaign;

import com.bkanent.common.marketing.campaign.CampaignErrorCode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;

/** Exact target history; reading this projection never authorizes delivery. */
@Repository
class PublicationTargetHistory {
    private final JdbcTemplate jdbc;

    PublicationTargetHistory(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Outcome inspect(Target target) {
        if (target == null || target.contentId() == null || target.contentId().isBlank() || target.revision() < 1
                || target.contentHash() == null || !target.contentHash().matches("[a-f0-9]{64}")
                || target.platform() == null || target.platform().isBlank() || target.accountId() < 1
                || target.bindingVersion() < 1) throw new IllegalArgumentException("invalid publication target");
        var attempts = jdbc.query("""
                SELECT a.attempt_id,a.actor_user_id,a.status,c.correction_id,v.verification_id
                FROM marketing_publication_delivery_attempt a
                LEFT JOIN marketing_publication_delivery_correction c ON c.attempt_id=a.attempt_id
                    AND c.attempt_version=a.attempt_version AND c.previous_status=a.status AND c.decision='NOT_PUBLISHED'
                LEFT JOIN marketing_publication_delivery_verification v ON v.attempt_id=a.attempt_id
                    AND v.attempt_version=a.attempt_version AND v.previous_status=a.status AND a.status='OUTCOME_UNKNOWN'
                WHERE a.content_id=? AND a.content_revision=? AND a.content_hash=? AND a.platform=?
                    AND a.account_id=? AND a.binding_version=?
                ORDER BY a.created_at,a.attempt_id
                """, (rs, row) -> new Attempt(rs.getString(1), rs.getLong(2), rs.getString(3), rs.getString(4) != null, rs.getString(5) != null),
                target.contentId(), target.revision(), target.contentHash(), target.platform(), target.accountId(), target.bindingVersion());
        return summarize(attempts);
    }

    List<Unverified> unverified(long actor, long department, long account, long binding, String after, int limit) {
        return jdbc.query("""
                SELECT a.attempt_id,a.receipt_id,a.attempt_version,a.plan_id,a.plan_version,a.content_id,
                       a.content_revision,a.recorded_at
                FROM marketing_publication_delivery_attempt a
                WHERE a.actor_user_id=? AND a.department_id=? AND a.account_id=? AND a.binding_version=?
                  AND a.platform='XIAOHONGSHU' AND a.status='OUTCOME_UNKNOWN' AND a.recorded_at IS NOT NULL
                  AND a.attempt_id>?
                  AND NOT EXISTS (SELECT 1 FROM marketing_publication_delivery_correction c
                      WHERE c.attempt_id=a.attempt_id AND c.attempt_version=a.attempt_version
                        AND c.previous_status=a.status AND c.decision='NOT_PUBLISHED')
                  AND NOT EXISTS (SELECT 1 FROM marketing_publication_delivery_verification v
                      WHERE v.attempt_id=a.attempt_id AND v.attempt_version=a.attempt_version AND v.previous_status=a.status)
                ORDER BY a.attempt_id LIMIT ?
                """, (rs, row) -> new Unverified(rs.getString(1), rs.getString(2), rs.getLong(3),
                rs.getString(4), rs.getLong(5), rs.getString(6), rs.getLong(7), rs.getTimestamp(8).toInstant()),
                actor, department, account, binding, after, limit);
    }

    List<QueueUnresolved> unresolvedQueue(long actor, long department, long account, long binding, String after, int limit) {
        // Broker 键是持久尝试号。占用过期只在盘点中标未知，不补写状态并且不借旧渠道核对结果推断未发。
        return jdbc.query("""
                SELECT a.attempt_id,a.receipt_id,a.attempt_version,a.plan_id,a.plan_version,a.content_id,a.content_revision
                FROM marketing_publication_delivery_attempt a
                WHERE a.actor_user_id=? AND a.department_id=? AND a.account_id=? AND a.binding_version=?
                  AND a.platform=? AND a.attempt_id>?
                  AND (a.status='OUTCOME_UNKNOWN' AND a.recorded_at IS NOT NULL
                       OR a.status='CLAIMED' AND a.lease_expires_at<=CURRENT_TIMESTAMP(6))
                ORDER BY a.attempt_id LIMIT ?
                """, (rs, row) -> new QueueUnresolved(rs.getString(1), rs.getString(2), rs.getLong(3), rs.getString(4),
                rs.getLong(5), rs.getString(6), rs.getLong(7)), actor, department, account, binding,
                VerifiedPublicationPort.Queue.LEDGER_PLATFORM, after, limit);
    }

    record QueueUnresolved(String attemptId, String receiptId, long attemptVersion, String planId,
                           long planVersion, String contentId, long contentRevision) { }

    List<UnlinkedCorrection> unlinkedNotPublished(long actor, long department, long account, long binding,
                                                 String after, int limit) {
        // 与实际投递按同稿、渠道、账号跨版本查历史；其他经办人的结果只用于排除，不对外返回。
        return jdbc.query("""
                SELECT c.correction_id,a.attempt_id,a.receipt_id,a.attempt_version,a.plan_id,a.plan_version,
                       a.content_id,a.content_revision,c.recorded_at
                FROM marketing_publication_delivery_correction c
                JOIN marketing_publication_delivery_attempt a ON a.attempt_id=c.attempt_id
                    AND a.attempt_version=c.attempt_version AND a.status=c.previous_status
                WHERE a.actor_user_id=? AND a.department_id=? AND a.account_id=? AND a.binding_version=?
                  AND a.platform='XIAOHONGSHU' AND a.recorded_at IS NOT NULL AND c.decision='NOT_PUBLISHED'
                  AND c.correction_id>?
                  AND NOT EXISTS (SELECT 1 FROM marketing_publication_delivery_verification v
                      WHERE v.attempt_id=a.attempt_id AND v.attempt_version=a.attempt_version AND v.previous_status=a.status)
                  AND NOT EXISTS (SELECT 1 FROM marketing_publication_delivery_resend r WHERE r.correction_id=c.correction_id)
                  AND NOT EXISTS (
                      SELECT 1 FROM marketing_publication_delivery_attempt other
                      WHERE other.content_id=a.content_id AND other.platform=a.platform AND other.account_id=a.account_id
                        AND other.attempt_id<>a.attempt_id
                        AND (NOT EXISTS (SELECT 1 FROM marketing_publication_delivery_correction negative
                            WHERE negative.attempt_id=other.attempt_id AND negative.attempt_version=other.attempt_version
                              AND negative.previous_status=other.status AND negative.decision='NOT_PUBLISHED')
                          OR EXISTS (SELECT 1 FROM marketing_publication_delivery_verification positive
                            WHERE positive.attempt_id=other.attempt_id AND positive.attempt_version=other.attempt_version
                              AND positive.previous_status=other.status AND other.status='OUTCOME_UNKNOWN')))
                ORDER BY c.correction_id LIMIT ?
                """, (rs, row) -> new UnlinkedCorrection(rs.getString(1), rs.getString(2), rs.getString(3), rs.getLong(4),
                rs.getString(5), rs.getLong(6), rs.getString(7), rs.getLong(8), rs.getTimestamp(9).toInstant()),
                actor, department, account, binding, after, limit);
    }

    private static Outcome summarize(List<Attempt> attempts) {
        // Conflicting evidence must never authorize a resend, even if malformed rows were imported.
        var published = attempts.stream().filter(attempt -> attempt.verifiedPublished()
                || !attempt.notPublished() && "SUCCEEDED".equals(attempt.status())).toList();
        var unresolved = attempts.stream().filter(attempt -> !attempt.notPublished() && !attempt.verifiedPublished()
                && !"FAILED".equals(attempt.status()) && !"SUCCEEDED".equals(attempt.status())).toList();
        return new Outcome(published, unresolved, !attempts.isEmpty());
    }

    /** A new revision on the same target must not bypass a previous attempt on the scheme. */
    void requireSchemeUndelivered(String contentId, String platform, long accountId, boolean linkedResend) {
        var attempts = jdbc.query("""
                SELECT a.attempt_id,a.actor_user_id,a.status,c.correction_id,v.verification_id
                FROM marketing_publication_delivery_attempt a
                LEFT JOIN marketing_publication_delivery_correction c ON c.attempt_id=a.attempt_id
                    AND c.attempt_version=a.attempt_version AND c.previous_status=a.status AND c.decision='NOT_PUBLISHED'
                LEFT JOIN marketing_publication_delivery_verification v ON v.attempt_id=a.attempt_id
                    AND v.attempt_version=a.attempt_version AND v.previous_status=a.status AND a.status='OUTCOME_UNKNOWN'
                WHERE a.content_id=? AND a.platform=? AND a.account_id=?
                """, (rs, row) -> new Attempt(rs.getString(1), rs.getLong(2), rs.getString(3), rs.getString(4) != null, rs.getString(5) != null),
                contentId, platform, accountId);
        Outcome outcome = summarize(attempts);
        if (!outcome.unresolved().isEmpty()) {
            throw CampaignDomainException.conflict(CampaignErrorCode.PUBLICATION_TARGET_NEEDS_REVIEW,
                    "an earlier attempt on this target still needs review");
        }
        if (!outcome.published().isEmpty()) {
            throw CampaignDomainException.conflict(CampaignErrorCode.PUBLICATION_TARGET_ALREADY_SENT,
                    "this scheme was already published to this target");
        }
        if (outcome.hasAttempts() && (!linkedResend || attempts.stream().anyMatch(attempt -> !attempt.notPublished()))) {
            throw CampaignDomainException.conflict(CampaignErrorCode.PUBLICATION_TARGET_NEEDS_REVIEW,
                    "each prior attempt must be resolved before a linked resend on this target");
        }
    }

    record Unverified(String attemptId, String receiptId, long attemptVersion, String planId, long planVersion,
                      String contentId, long contentRevision, java.time.Instant recordedAt) { }

    record UnlinkedCorrection(String correctionId, String attemptId, String receiptId, long attemptVersion, String planId,
                              long planVersion, String contentId, long contentRevision, java.time.Instant correctedAt) { }

    record Target(String contentId, long revision, String contentHash, String platform, long accountId, long bindingVersion) { }
    record Attempt(String id, long actorId, String status, boolean notPublished, boolean verifiedPublished) { }
    record Outcome(List<Attempt> published, List<Attempt> unresolved, boolean hasAttempts) {
        boolean mayReviewAsUndelivered() {
            return published.isEmpty() && unresolved.isEmpty();
        }
    }
}
