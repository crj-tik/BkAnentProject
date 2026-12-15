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

    List<CaseQueueLocator> locateCaseQueueReceipt(long actor, long company, long department, String draft, long revision) {
        // 原稿版有独立组织证据才读，不能拿今天的归属给旧稿补证。账本中的冻结摘要不等同于正文摘要。
        return jdbc.query("""
                SELECT a.account_id,a.binding_version,a.plan_id,a.attempt_id,a.receipt_id
                FROM marketing_publication_delivery_attempt a
                JOIN marketing_trade_draft_original_scope o ON o.draft_id=a.content_id AND o.revision=a.content_revision
                    AND o.actor_user_id=a.actor_user_id AND o.department_id=a.department_id
                JOIN marketing_trade_draft_revision v ON v.draft_id=o.draft_id AND v.revision=o.revision
                    AND v.actor_user_id=o.actor_user_id AND v.content_digest=o.content_digest AND v.marketing_use='COMPLETED_CASE'
                WHERE a.actor_user_id=? AND o.company_id=? AND a.department_id=?
                  AND a.content_id=? AND a.content_revision=? AND a.platform=?
                ORDER BY a.attempt_id LIMIT 2
                """, (r, n) -> new CaseQueueLocator(r.getLong(1), r.getLong(2), r.getString(3), r.getString(4), r.getString(5)),
                actor, company, department, draft, revision, VerifiedPublicationPort.Queue.LEDGER_PLATFORM);
    }

    record CaseQueueLocator(long account, long binding, String decision, String messageKey, String receiptId) {}

    List<CaseQueueAttempt> caseQueueReceipt(long actor, long department, long account, long binding, String draft,
                                           String decision, DepartmentPublicationDeliveryLedger.Key key) {
        // 地址由当前查询权限与首发系列共同限定；这里不查现行稿头、审批内容或图片用权。
        return jdbc.query("""
                SELECT attempt_id,receipt_id,status,task_id,message_id,platform,content_id,plan_id,external_id
                FROM marketing_publication_delivery_attempt
                WHERE actor_user_id=? AND department_id=? AND account_id=? AND binding_version=?
                  AND task_id=? AND message_id=? AND platform=? AND content_id=? AND plan_id=?
                LIMIT 2
                """, (r, n) -> new CaseQueueAttempt(r.getString(1), r.getString(2), r.getString(3),
                        r.getString(4), r.getString(5), r.getString(6), r.getString(7), r.getString(8), r.getString(9)),
                actor, department, account, binding, key.taskId(), key.messageId(),
                VerifiedPublicationPort.Queue.LEDGER_PLATFORM, draft, decision);
    }

    record CaseQueueAttempt(String messageKey, String receiptId, String status, String taskId, String messageId,
                            String platform, String draftId, String decisionId, String externalId) {}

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

    private static final String GROUP_QUEUE_SCOPE = """
                SELECT d.* FROM marketing_publication_delivery_attempt d
                WHERE d.actor_user_id=? AND d.department_id=? AND d.account_id=? AND d.binding_version=?
                  AND d.platform=? AND d.status='ENQUEUED' AND d.external_id IS NULL
                """;
    private static final String GROUP_QUEUE_EVIDENCE = """
                SELECT d.attempt_id,d.receipt_id,d.actor_user_id,d.content_id,d.content_revision,d.content_hash,
                       d.plan_id,c.group_id,c.group_hash,r.part_position AS part_position,u.image_uuid,u.image_version,u.image_hash,
                       r.right_id,r.part_hash,r.expires_epoch,r.revoked_epoch,i.candidate_id,
                       CASE WHEN r.part_position=1 THEN g.preview_a_hash ELSE g.preview_b_hash END AS preview_hash,
                       EXISTS (SELECT 1 FROM marketing_trade_image_group_right alternative
                               WHERE alternative.account_id=r.account_id AND alternative.binding_version=r.binding_version
                                 AND alternative.confirmation_id=r.confirmation_id
                                 AND alternative.part_position=r.part_position AND alternative.purpose=r.purpose
                                 AND alternative.part_hash=r.part_hash AND alternative.right_id<>r.right_id
                                 AND alternative.revoked_epoch IS NULL AND alternative.expires_epoch>?) AS alternative_exists,
                       d.account_id,d.binding_version
                FROM scoped d
                JOIN marketing_trade_image_group_final_approval f ON f.decision_id=d.plan_id
                   AND f.account_id=d.account_id AND f.binding_version=d.binding_version AND f.owner_user_id=d.actor_user_id
                JOIN marketing_trade_image_group_confirmation c ON c.confirmation_id=f.confirmation_id
                   AND c.draft_id=d.content_id AND c.revision=d.content_revision AND c.actor_user_id=d.actor_user_id
                JOIN marketing_trade_image_group_evidence g ON g.group_id=c.group_id AND g.draft_id=c.draft_id
                   AND g.revision=c.revision AND g.actor_user_id=c.actor_user_id AND g.group_hash=c.group_hash
                JOIN marketing_publication_delivery_use u ON u.attempt_id=d.attempt_id AND u.purpose='TRADE_COMPLETED_CASE'
                JOIN marketing_trade_image_group_right r ON r.right_id=u.right_id
                   AND r.account_id=d.account_id AND r.binding_version=d.binding_version AND r.purpose=u.purpose
                   AND r.confirmation_id=c.confirmation_id AND ((r.part_position=1 AND r.right_id=f.first_image_right_id)
                     OR (r.part_position=2 AND r.right_id=f.second_image_right_id))
                JOIN marketing_trade_image_candidate i ON i.candidate_id=CASE WHEN r.part_position=1 THEN g.candidate_a_id
                                                                                  ELSE g.candidate_b_id END
                   AND i.draft_id=d.content_id AND i.revision=d.content_revision AND i.actor_user_id=d.actor_user_id
                   AND i.image_uuid=u.image_uuid AND i.image_revision=u.image_version AND i.image_hash=u.image_hash
                """;

    List<GroupQueueImageEvidence> groupQueueImageEvidence(long actor, long department, long account, long binding,
                                                           String messageKey, long nowEpoch) {
        return jdbc.query("WITH scoped AS (" + GROUP_QUEUE_SCOPE + " AND d.attempt_id=?) "
                        + GROUP_QUEUE_EVIDENCE + " ORDER BY part_position",
                PublicationTargetHistory::groupQueueEvidenceRow, actor, department, account, binding,
                VerifiedPublicationPort.Queue.LEDGER_PLATFORM, messageKey, nowEpoch);
    }

    List<GroupQueueImageEvidence> groupQueueImageLossPage(long actor, long department, long account, long binding,
                                                          String after, int attemptLimit, long nowEpoch) {
        // 先对原入队尝试分页，再读出它的两个原图位；否则一条双图回执可能被拆到两页。
        String candidates = GROUP_QUEUE_SCOPE + """
                  AND d.attempt_id>?
                  AND EXISTS (SELECT 1 FROM marketing_trade_image_group_final_approval f
                      JOIN marketing_trade_image_group_right lost ON lost.confirmation_id=f.confirmation_id
                        AND lost.account_id=f.account_id AND lost.binding_version=f.binding_version
                        AND lost.purpose='TRADE_COMPLETED_CASE'
                        AND ((lost.part_position=1 AND lost.right_id=f.first_image_right_id)
                          OR (lost.part_position=2 AND lost.right_id=f.second_image_right_id))
                      WHERE f.decision_id=d.plan_id AND f.owner_user_id=d.actor_user_id
                        AND f.account_id=d.account_id AND f.binding_version=d.binding_version
                        AND (lost.expires_epoch<=? OR lost.revoked_epoch<=?))
                ORDER BY d.attempt_id LIMIT ?
                """;
        // 左连保留候选回执；原证据完全缺失也应失败，而不是显示成没有失权记录。
        return jdbc.query("WITH scoped AS (" + candidates + "), evidence AS (" + GROUP_QUEUE_EVIDENCE + ") "
                        + "SELECT e.* FROM scoped d LEFT JOIN evidence e ON e.attempt_id=d.attempt_id"
                        + " ORDER BY d.attempt_id,e.part_position",
                PublicationTargetHistory::groupQueueEvidenceRow, actor, department, account, binding,
                VerifiedPublicationPort.Queue.LEDGER_PLATFORM, after, nowEpoch, nowEpoch, attemptLimit, nowEpoch);
    }

    List<GroupQueueImageEvidence> groupQueueEvidenceForHandoff(long actor, long department, int attemptLimit, long nowEpoch, String key) {
        // 只认原双图终审，或者有双原图使用却缺终审的矛盾记录；不从稿件现状或任务号推定来源。
        String candidates = """
                SELECT d.* FROM marketing_publication_delivery_attempt d
                WHERE d.actor_user_id=? AND d.department_id=? AND d.platform=? AND d.status='ENQUEUED' %s
                  AND (EXISTS (SELECT 1 FROM marketing_trade_image_group_final_approval f WHERE f.decision_id=d.plan_id)
                    OR (SELECT COUNT(*) FROM marketing_publication_delivery_use u
                        WHERE u.attempt_id=d.attempt_id AND u.purpose='TRADE_COMPLETED_CASE')>=2)
                ORDER BY d.account_id,d.attempt_id LIMIT ?
                """.formatted(key == null ? "" : "AND d.attempt_id=?");
        // 先限原尝试，不截断图位；原证据少一条、绑定缺失或已变更时整份盘点失败。
        return jdbc.query("WITH scoped AS (" + candidates + "), evidence AS (" + GROUP_QUEUE_EVIDENCE + ") " + """
                SELECT e.*,a.platform AS channel_platform,a.data_mode,a.external_account_ref,c.external_user_id,
                       d.external_id AS unexpected_external_id
                FROM scoped d
                LEFT JOIN evidence e ON e.attempt_id=d.attempt_id
                LEFT JOIN marketing_department_channel c ON c.account_id=d.account_id AND c.department_id=d.department_id
                    AND c.binding_version=d.binding_version AND c.active=1
                LEFT JOIN marketing_campaign_account a ON a.id=c.account_id AND a.active=1
                ORDER BY d.account_id,d.attempt_id,e.part_position
                """, (rs, row) -> {
            String ref = rs.getString("external_account_ref");
            if (!"XIAOHONGSHU".equals(rs.getString("channel_platform")) || !"REAL".equals(rs.getString("data_mode"))
                    || ref == null || ref.isBlank() || !ref.equals(rs.getString("external_user_id"))
                    || rs.getString("unexpected_external_id") != null) {
                throw new org.springframework.dao.DataRetrievalFailureException("双图原入队的账号绑定或回执状态不一致");
            }
            return groupQueueEvidenceRow(rs, row);
        }, QueueLossHandoffRead.args(actor, department, key, attemptLimit, nowEpoch));
    }

    private static GroupQueueImageEvidence groupQueueEvidenceRow(java.sql.ResultSet rs, int row)
            throws java.sql.SQLException {
        String key = rs.getString(1);
        if (key == null) throw new org.springframework.dao.DataRetrievalFailureException("missing original image evidence");
        return new GroupQueueImageEvidence(key, rs.getString(2), rs.getLong(3),
                rs.getString(4), rs.getLong(5), rs.getString(6), rs.getString(7), rs.getString(8), rs.getBytes(9),
                rs.getInt(10), rs.getString(11), rs.getLong(12), rs.getString(13), rs.getString(14), rs.getString(15),
                rs.getLong(16), rs.getObject(17, Long.class), rs.getString(18), rs.getBytes(19), rs.getBoolean(20),
                rs.getLong(21), rs.getLong(22));
    }

    record GroupQueueImageEvidence(String messageKey, String receiptId, long requesterUserId, String draftId,
            long revision, String queueGroupHash, String decisionId, String groupId, byte[] confirmedGroupHash,
            int position, String imageUuid, long imageVersion, String imageHash, String rightId, String partHash,
            long expiresEpoch, Long revokedEpoch, String candidateId, byte[] previewHash, boolean alternativeExists,
            long accountId, long bindingVersion) { }

    List<UnconfirmedCase> unconfirmedCases(long actor, long department, long account, long binding, String after, int limit) {
        // 只读当前稿头对应的终审元数据：近期再次终审不另计一份案例，旧稿仍保留历史。
        // 队列按同账号和稿件持久占用；包括未知在内的已有尝试不能回到「未确认」。
        return jdbc.query("""
                SELECT f.decision_id,f.draft_id,f.revision,f.packet_id,f.preview_hash,f.body_hash,f.frozen_hash,
                       p.preview_hash,v.content_digest
                FROM marketing_case_final_approval f
                JOIN marketing_department_channel c ON c.account_id=f.account_id AND c.binding_version=f.binding_version
                JOIN marketing_trade_draft d ON d.draft_id=f.draft_id AND d.actor_user_id=f.owner_user_id
                    AND d.current_revision=f.revision AND d.marketing_use='COMPLETED_CASE'
                JOIN marketing_trade_draft_revision v ON v.draft_id=d.draft_id AND v.actor_user_id=f.owner_user_id
                    AND v.revision=f.revision AND v.marketing_use='COMPLETED_CASE' AND v.basis_ref=f.basis_ref
                JOIN marketing_trade_image_review_packet p ON p.packet_id=f.packet_id AND p.draft_id=f.draft_id
                    AND p.actor_user_id=f.owner_user_id AND p.revision=f.revision
                WHERE f.owner_user_id=? AND c.department_id=? AND c.active=1 AND f.account_id=? AND f.binding_version=?
                  AND f.reviewer_user_id<>f.owner_user_id AND f.decision_id>?
                  AND NOT EXISTS (SELECT 1 FROM marketing_case_final_approval newer
                      WHERE newer.draft_id=f.draft_id AND newer.packet_id=f.packet_id AND newer.revision=f.revision
                         AND newer.owner_user_id=f.owner_user_id AND newer.account_id=f.account_id
                         AND newer.binding_version=f.binding_version AND newer.reviewer_user_id<>f.owner_user_id
                         AND (newer.approved_at>f.approved_at OR newer.approved_at=f.approved_at
                              AND newer.decision_id>f.decision_id))
                  AND NOT EXISTS (SELECT 1 FROM marketing_publication_delivery_attempt a
                      WHERE a.platform=? AND a.account_id=f.account_id AND a.content_id=f.draft_id)
                ORDER BY f.decision_id LIMIT ?
                """, (rs, row) -> new UnconfirmedCase(rs.getString(1), rs.getString(2), rs.getLong(3), rs.getString(4),
                rs.getString(5), rs.getString(6), rs.getString(7), rs.getBytes(8), rs.getBytes(9)),
                actor, department, account, binding, after, VerifiedPublicationPort.Queue.LEDGER_PLATFORM, limit);
    }

    record UnconfirmedCase(String decisionId, String draftId, long revision, String packetId, String previewHash,
                           String bodyHash, String frozenHash, byte[] packetHash, byte[] revisionHash) { }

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
