package com.bkanent.marketing.draft;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;

final class TradeMarketingImageGroupSubmissionLedger {
    private static final HexFormat HEX = HexFormat.of();
    private static final String SELECT = """
            SELECT submission_id,group_id,draft_id,revision,group_hash,content_digest,listing_version,basis_ref,submitted_ms
            FROM marketing_trade_image_group_submission WHERE actor_user_id=?
            """;
    private static final String CONFIRMATION_SELECT = """
            SELECT confirmation_id, submission_id, group_id, draft_id, revision, group_hash, content_digest,
                   preview_a_hash, preview_b_hash, confirmed_ms
            FROM marketing_trade_image_group_confirmation WHERE actor_user_id=?
            """;
    private static final String DECISION_SELECT = """
            SELECT decision_id,submission_id,decision_kind,reason_code,decided_ms
            FROM marketing_trade_image_group_decision WHERE actor_user_id=?
            """;
    // 原任务投影和本人双图待办共用完整门槛；变更图版或结束审核后同时退出。
    static final String CURRENT_EVIDENCE = """
                FROM marketing_trade_image_group_submission s
                JOIN marketing_trade_draft d ON d.draft_id=s.draft_id AND d.actor_user_id=s.actor_user_id
                   AND d.current_revision=s.revision
                JOIN marketing_trade_draft_revision v ON v.draft_id=s.draft_id AND v.actor_user_id=s.actor_user_id
                   AND v.revision=s.revision AND v.content_digest=s.content_digest
                   AND v.listing_version=s.listing_version AND v.basis_ref=s.basis_ref
                JOIN marketing_trade_image_group_evidence g ON g.group_id=s.group_id AND g.draft_id=s.draft_id
                   AND g.actor_user_id=s.actor_user_id AND g.revision=s.revision AND g.group_hash=s.group_hash
                JOIN marketing_trade_image_candidate a ON a.candidate_id=g.candidate_a_id AND a.draft_id=s.draft_id
                   AND a.actor_user_id=s.actor_user_id AND a.revision=s.revision AND a.content_digest=s.content_digest
                   AND a.listing_version=s.listing_version AND a.basis_ref=s.basis_ref AND a.marketing_use=v.marketing_use
                JOIN marketing_trade_image_candidate b ON b.candidate_id=g.candidate_b_id AND b.draft_id=s.draft_id
                   AND b.actor_user_id=s.actor_user_id AND b.revision=s.revision AND b.content_digest=s.content_digest
                   AND b.listing_version=s.listing_version AND b.basis_ref=s.basis_ref AND b.marketing_use=v.marketing_use
                JOIN marketing_draft_image_publication pa ON pa.image_uuid=a.image_uuid AND pa.owner_user_id=s.actor_user_id
                   AND pa.image_revision=a.image_revision AND pa.image_hash=a.image_hash
                JOIN marketing_draft_image_publication pb ON pb.image_uuid=b.image_uuid AND pb.owner_user_id=s.actor_user_id
                   AND pb.image_revision=b.image_revision AND pb.image_hash=b.image_hash
                WHERE s.actor_user_id=? AND v.marketing_use='COMPLETED_CASE'
                  AND v.source_system='legacy-local' AND a.image_revision=1 AND b.image_revision=1 AND a.image_uuid<>b.image_uuid
                  AND (SELECT COUNT(*) FROM marketing_draft_image_success img
                       JOIN marketing_draft_image_batch origin ON origin.batch_id=img.batch_id
                       WHERE origin.owner_user_id=s.actor_user_id AND CONCAT('',origin.listing_id)=v.source_id
                         AND origin.draft_content_id IS NULL AND origin.draft_revision_no IS NULL AND origin.draft_content_hash IS NULL
                         AND ((img.image_uuid=a.image_uuid AND img.image_revision=a.image_revision AND img.image_hash=a.image_hash)
                           OR (img.image_uuid=b.image_uuid AND img.image_revision=b.image_revision AND img.image_hash=b.image_hash)))=2
                """;
    static final String CURRENT_PENDING = CURRENT_EVIDENCE + """
                  AND NOT EXISTS (SELECT 1 FROM marketing_trade_image_group_confirmation c
                                  WHERE c.submission_id=s.submission_id)
                  AND NOT EXISTS (SELECT 1 FROM marketing_trade_image_group_decision c
                                  WHERE c.submission_id=s.submission_id)
                """;
    private final JdbcTemplate jdbc;

    TradeMarketingImageGroupSubmissionLedger(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    static boolean exists(JdbcTemplate jdbc, String id, long actor, long revision) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM marketing_trade_image_group_submission WHERE draft_id=? AND actor_user_id=? AND revision=?
                """, Long.class, id, actor, revision) != 0;
    }

    TradeMarketingImageCandidateService.GroupSubmissionReceipt byRequest(long actor, String request) {
        return find(SELECT + " AND request_id=?", actor, request);
    }

    TradeMarketingImageCandidateService.GroupSubmissionReceipt byGroup(long actor, String draft, String group) {
        return find(SELECT + " AND draft_id=? AND group_id=?", actor, draft, group);
    }

    TradeMarketingImageCandidateService.GroupReviewTask findCurrentReviewTask(long actor, String draft) {
        // 只读候选摘要和当前图库引用；详情另验两份冻结字节及真实成交依据。
        return jdbc.query("""
                SELECT s.submission_id,s.group_id,s.draft_id,s.revision,s.group_hash,s.submitted_ms
                """ + CURRENT_PENDING + " AND s.draft_id=?", (r, n) -> new TradeMarketingImageCandidateService.GroupReviewTask(
                r.getString(1), r.getString(2), r.getString(3), r.getLong(4), HEX.formatHex(r.getBytes(5)),
                Instant.ofEpochMilli(r.getLong(6)), "PENDING_INTERNAL_GROUP_REVIEW", false), actor, draft)
                .stream().findFirst().orElse(null);
    }

    TradeMarketingImageCandidateService.GroupSubmissionReceipt insert(long actor, String request,
            TradeMarketingImageCandidateService.GroupReceipt group) {
        String id = "mgs-" + UUID.randomUUID();
        long now = System.currentTimeMillis();
        int rows = jdbc.update("""
                INSERT INTO marketing_trade_image_group_submission(submission_id,group_id,draft_id,revision,actor_user_id,
                    request_id,group_hash,content_digest,listing_version,basis_ref,submitted_ms) VALUES (?,?,?,?,?,?,?,?,?,?,?)
                """, id, group.groupId(), group.draftId(), group.revision(), actor, request, HEX.parseHex(group.groupHash()),
                HEX.parseHex(group.contentDigest()), group.listingVersion(), group.basisRef(), now);
        if (rows != 1) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        return receipt(id, group.groupId(), group.draftId(), group.revision(), group.groupHash(), group.contentDigest(),
                group.listingVersion(), group.basisRef(), now);
    }

    TradeMarketingImageCandidateService.GroupConfirmationReceipt confirmationByRequest(long actor, String request) {
        return confirmation(CONFIRMATION_SELECT + " AND request_id=?", actor, request);
    }

    TradeMarketingImageCandidateService.GroupConfirmationReceipt confirmationBySubmission(long actor, String submission) {
        return confirmation(CONFIRMATION_SELECT + " AND submission_id=?", actor, submission);
    }

    TradeMarketingImageCandidateService.GroupConfirmationReceipt insertConfirmation(long actor, String request,
            TradeMarketingImageCandidateService.GroupSubmissionReceipt submission, java.util.List<String> previews) {
        String confirmation = "mgc-" + UUID.randomUUID();
        long millis = System.currentTimeMillis();
        // 决定仅绑定本次有序带标预览和正文；没有任何授权、审批包或渠道字段。
        int saved = jdbc.update("""
                INSERT INTO marketing_trade_image_group_confirmation(confirmation_id,submission_id,group_id,draft_id,
                    revision,actor_user_id,request_id,group_hash,content_digest,preview_a_hash,preview_b_hash,confirmed_ms)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                """, confirmation, submission.submissionId(), submission.groupId(), submission.draftId(),
                submission.revision(), actor, request, HEX.parseHex(submission.groupHash()),
                HEX.parseHex(submission.contentDigest()), HEX.parseHex(previews.get(0)), HEX.parseHex(previews.get(1)), millis);
        if (saved != 1) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        // 决定占位和原确认回执属于同一事务；不同路由不能在同一送审号留下两种决定。
        saveDecision(actor, request, submission.submissionId(), confirmation, "CONFIRM", null, millis);
        return new TradeMarketingImageCandidateService.GroupConfirmationReceipt(confirmation, submission.submissionId(),
                submission.groupId(), submission.draftId(), submission.revision(), submission.groupHash(),
                submission.contentDigest(), previews, Instant.ofEpochMilli(millis), "INTERNAL_DEIDENTIFICATION_CONFIRMED", false);
    }

    DecisionSlot decisionByRequest(long actor, String request) {
        return decision(DECISION_SELECT + " AND request_id=?", actor, request);
    }

    DecisionSlot decisionBySubmission(long actor, String submission) {
        return decision(DECISION_SELECT + " AND submission_id=?", actor, submission);
    }

    DecisionSlot insertReturn(long actor, String request, String submissionId, String reason) {
        return saveDecision(actor, request, submissionId, "mgf-" + UUID.randomUUID(), "RETURN", reason,
                System.currentTimeMillis());
    }

    private DecisionSlot saveDecision(long actor, String request, String submissionId, String id,
                                      String kind, String reason, long millis) {
        int n = jdbc.update("""
                INSERT INTO marketing_trade_image_group_decision(submission_id,decision_id,actor_user_id,
                    request_id,decision_kind,reason_code,decided_ms) VALUES (?,?,?,?,?,?,?)
                """, submissionId, id, actor, request, kind, reason, millis);
        if (n != 1) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        return new DecisionSlot(id, submissionId, kind, reason, Instant.ofEpochMilli(millis));
    }

    private DecisionSlot decision(String query, Object... params) {
        return jdbc.query(query, (r, n) -> new DecisionSlot(r.getString(1), r.getString(2), r.getString(3),
                r.getString(4), Instant.ofEpochMilli(r.getLong(5))), params).stream().findFirst().orElse(null);
    }

    record DecisionSlot(String id, String submissionId, String kind, String reason, Instant decidedAt) {
        boolean returned() { return "RETURN".equals(kind); }
    }

    private TradeMarketingImageCandidateService.GroupConfirmationReceipt confirmation(String query, Object... params) {
        return jdbc.query(query, (r, n) -> new TradeMarketingImageCandidateService.GroupConfirmationReceipt(
                r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getLong(5), HEX.formatHex(r.getBytes(6)),
                HEX.formatHex(r.getBytes(7)), java.util.List.of(HEX.formatHex(r.getBytes(8)), HEX.formatHex(r.getBytes(9))),
                Instant.ofEpochMilli(r.getLong(10)), "INTERNAL_DEIDENTIFICATION_CONFIRMED", false), params)
                .stream().findFirst().orElse(null);
    }

    private TradeMarketingImageCandidateService.GroupSubmissionReceipt find(String query, Object... params) {
        return jdbc.query(query, (r, n) -> receipt(r.getString(1), r.getString(2), r.getString(3), r.getLong(4),
                HEX.formatHex(r.getBytes(5)), HEX.formatHex(r.getBytes(6)), r.getString(7), r.getString(8),
                r.getLong(9)), params).stream().findFirst().orElse(null);
    }

    private static TradeMarketingImageCandidateService.GroupSubmissionReceipt receipt(String id, String groupId,
            String draft, long revision, String hash, String content, String listingVersion, String basis, long millis) {
        return new TradeMarketingImageCandidateService.GroupSubmissionReceipt(id, groupId, draft, revision, hash, content,
                listingVersion, basis, Instant.ofEpochMilli(millis), "SUBMITTED_AWAITING_REVIEW_ROUTING", false);
    }
}
