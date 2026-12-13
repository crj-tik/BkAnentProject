package com.bkanent.marketing.campaign;

import com.bkanent.marketing.campaign.PublicationHandoffCaseLedger.Decision;
import com.bkanent.marketing.campaign.PublicationHandoffCaseLedger.ImageMode;
import com.bkanent.marketing.campaign.PublicationHandoffQueueLedger.Target;
import com.bkanent.marketing.draft.TradeCaseGroupRightSubject;
import java.security.MessageDigest;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;

/** 成交待确认交接的只读依据，不调用发稿、准备或业务身份切换。 */
final class PublicationHandoffCaseAuthorityRead {
    private PublicationHandoffCaseAuthorityRead() { }

    static PublicationHandoffBeforeSend.CaseAuthority inspect(JdbcTemplate jdbc, long owner, Target target,
            Decision decision, long asOfMillis) {
        if (!hasGrant(jdbc, target.accountId(), decision.bindingVersion(), owner, "PUBLISH")) {
            return PublicationHandoffBeforeSend.CaseAuthority.ORIGINAL_GRANT_MISSING;
        }
        long now = Math.floorDiv(asOfMillis, 1000);
        if (decision.mode() == ImageMode.SINGLE) {
            return exactSingleRights(jdbc, decision.decisionId(), owner, now)
                    ? PublicationHandoffBeforeSend.CaseAuthority.REQUIRES_CURRENT_TRANSFER
                    : PublicationHandoffBeforeSend.CaseAuthority.ORIGINAL_RIGHTS_OR_IMAGES_CHANGED;
        }
        if (!exactGroupRights(jdbc, decision, owner, now)) {
            return PublicationHandoffBeforeSend.CaseAuthority.ORIGINAL_RIGHTS_OR_IMAGES_CHANGED;
        }
        // 双图凭据证明终审当时的过户核验，不证明现在，也不允许延长原时窗。
        return matchesHistoricalTransfer(jdbc, owner, target, decision)
                ? PublicationHandoffBeforeSend.CaseAuthority.HISTORICAL_TRANSFER_ONLY
                : PublicationHandoffBeforeSend.CaseAuthority.HISTORICAL_TRANSFER_UNVERIFIED;
    }

    private static boolean hasGrant(JdbcTemplate jdbc, long account, long binding, long actor, String op) {
        return Integer.valueOf(1).equals(jdbc.queryForObject("""
                SELECT COUNT(*) FROM marketing_department_channel_grant
                WHERE account_id=? AND binding_version=? AND actor_user_id=? AND operation=? AND active=1
                """, Integer.class, account, binding, actor, op));
    }

    private static boolean exactSingleRights(JdbcTemplate jdbc, String decision, long owner, long now) {
        return Integer.valueOf(1).equals(jdbc.queryForObject("""
                SELECT COUNT(*) FROM marketing_case_final_approval f
                JOIN marketing_case_body_right b ON b.right_id=f.body_right_id AND b.owner_user_id=f.owner_user_id
                    AND b.account_id=f.account_id AND b.binding_version=f.binding_version AND b.draft_id=f.draft_id
                    AND b.revision=f.revision AND b.body_hash=f.body_hash AND b.revoked_at IS NULL AND b.expires_epoch>?
                JOIN marketing_trade_image_review_packet p ON p.packet_id=f.packet_id AND p.actor_user_id=f.owner_user_id
                    AND p.draft_id=f.draft_id AND p.revision=f.revision
                JOIN marketing_trade_image_candidate i ON i.candidate_id=p.candidate_id AND i.actor_user_id=f.owner_user_id
                    AND i.draft_id=f.draft_id AND i.revision=f.revision AND i.marketing_use='COMPLETED_CASE'
                JOIN marketing_publication_right r ON r.right_id=f.image_right_id AND r.account_id=f.account_id
                    AND r.binding_version=f.binding_version AND r.content_id=f.draft_id AND r.content_revision=f.revision
                    AND r.content_hash=f.frozen_hash AND r.image_uuid=i.image_uuid AND r.image_version=i.image_revision
                    AND r.image_hash=i.image_hash AND r.purpose='TRADE_COMPLETED_CASE' AND r.revoked_at IS NULL
                JOIN marketing_case_image_expiry x ON x.right_id=r.right_id AND x.expires_epoch>?
                JOIN marketing_draft_image_publication h ON h.image_uuid=i.image_uuid AND h.owner_user_id=f.owner_user_id
                    AND h.image_revision=i.image_revision AND h.image_hash=i.image_hash
                WHERE f.decision_id=? AND f.owner_user_id=?
                """, Integer.class, now, now, decision, owner));
    }

    private static boolean exactGroupRights(JdbcTemplate jdbc, Decision decision, long owner, long now) {
        // 双图图片许可的有序摘要已由冻结核对重算；这里补原正文许可、三个实际期限和当前图头。
        return Integer.valueOf(1).equals(jdbc.queryForObject("""
                SELECT COUNT(*) FROM marketing_trade_image_group_final_approval f
                JOIN marketing_trade_image_group_confirmation c ON c.confirmation_id=f.confirmation_id
                    AND c.actor_user_id=f.owner_user_id
                JOIN marketing_trade_image_group_evidence g ON g.group_id=c.group_id AND g.group_hash=c.group_hash
                JOIN marketing_department_channel_grant q ON q.account_id=f.account_id AND q.binding_version=f.binding_version
                    AND q.actor_user_id=f.reviewer_user_id AND q.operation='RIGHTS_REVIEW' AND q.active=1
                JOIN marketing_trade_image_group_right b ON b.right_id=f.body_right_id AND b.part_position=0
                JOIN marketing_trade_image_group_right a ON a.right_id=f.first_image_right_id AND a.part_position=1
                JOIN marketing_trade_image_group_right z ON z.right_id=f.second_image_right_id AND z.part_position=2
                JOIN marketing_trade_image_candidate i ON i.candidate_id=g.candidate_a_id
                JOIN marketing_trade_image_candidate j ON j.candidate_id=g.candidate_b_id
                JOIN marketing_draft_image_publication p ON p.image_uuid=i.image_uuid AND p.owner_user_id=f.owner_user_id
                    AND p.image_revision=i.image_revision AND p.image_hash=i.image_hash
                JOIN marketing_draft_image_publication t ON t.image_uuid=j.image_uuid AND t.owner_user_id=f.owner_user_id
                    AND t.image_revision=j.image_revision AND t.image_hash=j.image_hash
                WHERE f.decision_id=? AND f.owner_user_id=?
                  AND b.part_hash=? AND b.confirmation_id=f.confirmation_id AND a.confirmation_id=f.confirmation_id
                  AND z.confirmation_id=f.confirmation_id AND b.account_id=f.account_id AND a.account_id=f.account_id AND z.account_id=f.account_id
                  AND b.binding_version=f.binding_version AND a.binding_version=f.binding_version AND z.binding_version=f.binding_version
                  AND b.purpose='TRADE_COMPLETED_CASE' AND a.purpose='TRADE_COMPLETED_CASE' AND z.purpose='TRADE_COMPLETED_CASE'
                  AND b.revoked_epoch IS NULL AND a.revoked_epoch IS NULL AND z.revoked_epoch IS NULL
                  AND b.expires_epoch>? AND a.expires_epoch>? AND z.expires_epoch>?
                """, Integer.class, decision.decisionId(), owner, decision.contentDigest(), now, now, now));
    }

    private static boolean matchesHistoricalTransfer(JdbcTemplate jdbc, long owner, Target target, Decision decision) {
        var proofs = jdbc.query("""
                SELECT c.confirmation_id,c.submission_id,v.source_id,v.listing_version,v.basis_ref,
                       s.evidence_hash,s.checked_ms,s.expires_ms,f.approved_ms
                FROM marketing_trade_image_group_final_approval f
                JOIN marketing_trade_image_group_confirmation c ON c.confirmation_id=f.confirmation_id AND c.actor_user_id=f.owner_user_id
                JOIN marketing_trade_draft_revision v ON v.draft_id=c.draft_id AND v.revision=c.revision
                    AND v.actor_user_id=c.actor_user_id AND v.source_system='legacy-local'
                JOIN marketing_trade_image_group_source_proof s ON s.proof_id=f.source_proof_id
                    AND s.actor_user_id=f.owner_user_id AND s.confirmation_id=f.confirmation_id
                JOIN marketing_trade_image_group_preview_handoff h ON h.handoff_id=f.handoff_id AND h.owner_user_id=f.owner_user_id
                    AND h.reviewer_user_id=f.reviewer_user_id AND h.account_id=f.account_id AND h.binding_version=f.binding_version
                    AND h.confirmation_id=f.confirmation_id AND h.group_hash=c.group_hash AND h.revoked_ms IS NULL
                    AND f.approved_ms>=h.created_ms AND f.approved_ms<h.expires_ms
                WHERE f.decision_id=? AND f.owner_user_id=? AND c.draft_id=? AND c.revision=? AND c.group_id=?
                """, (rs, n) -> new SourceWitness(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                rs.getString(5), rs.getBytes(6), rs.getLong(7), rs.getLong(8), rs.getLong(9)),
                decision.decisionId(), owner, target.contentId(), decision.draftRevision(), decision.packageId());
        if (proofs.size() != 1) return false;
        var p = proofs.get(0);
        if (p.checked() < 1 || p.expires() <= p.checked() || p.expires() - p.checked() > 30_000
                || p.approval() < p.checked() || p.approval() >= p.expires()
                || p.basis() == null || !p.basis().matches("transfer-completion:[a-f0-9]{64}")) return false;
        try {
            var ref = new TradeCaseGroupRightSubject.Target(target.contentId(), decision.draftRevision(), decision.packageId(),
                    decision.packageHash(), p.submission(), p.confirmation());
            var subject = new TradeCaseGroupRightSubject.Subject(decision.contentDigest(), List.of(), Long.parseLong(p.listing()),
                    p.listingVersion(), p.basis());
            return p.digest() != null && MessageDigest.isEqual(p.digest(), TradeCaseGroupRightSubject.sourceHash(owner, ref, subject));
        } catch (IllegalArgumentException malformed) {
            return false;
        }
    }

    private record SourceWitness(String confirmation, String submission, String listing, String listingVersion, String basis,
                                 byte[] digest, long checked, long expires, long approval) { }
}
