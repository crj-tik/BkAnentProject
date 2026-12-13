package com.bkanent.listing.source;

import com.bkanent.common.authz.ListingHandoffTransferReceipt.Subject;
import com.bkanent.common.listing.ListingCompletedTransferBasis;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;

/** Listing 本域只读事实校验，不是授权、签发器或对外读取入口。 */
final class ListingHandoffCompletedFacts {
    private final JdbcTemplate jdbc;

    ListingHandoffCompletedFacts(JdbcTemplate jdbc) {
        this.jdbc = Objects.requireNonNull(jdbc);
    }

    /**
     * 仅检验同一次读取的完成事实。后续签发器必须先独立核验同一次交接的服务身份和 Auth/Marketing 范围，
     * 不能用这里的 true 作为授权。原经办人 ID 只参与事实比对，不构造该人的登录或个人读取权限。
     */
    boolean matches(Subject subject) {
        if (subject == null) return false;
        var rows = jdbc.query("""
                SELECT c.completion_id,c.transferred_ms
                FROM listing_info l
                JOIN listing_signing_primary_hold h ON h.listing_id=l.id
                JOIN listing_signing_registration r ON r.signing_id=h.signing_id AND r.initial_hold_id=h.hold_id
                JOIN listing_signing_draft d ON d.draft_id=r.draft_id AND d.listing_id=l.id
                    AND d.actor_user_id=r.actor_user_id AND d.seller_profile_id=l.owner_customer_id
                JOIN listing_signing_approval a ON a.signing_id=r.signing_id AND a.hold_id=h.hold_id
                    AND a.listing_id=l.id AND a.revision_after=r.registration_revision
                JOIN listing_transfer_completion c ON c.listing_id=l.id AND c.signing_id=r.signing_id
                    AND c.approval_id=a.approval_id AND c.hold_id=h.hold_id AND c.signing_revision=r.registration_revision
                JOIN listing_transfer_submission s ON s.submission_id=c.submission_id AND s.signing_id=r.signing_id
                    AND s.listing_id=l.id AND s.approval_id=a.approval_id AND s.hold_id=h.hold_id
                    AND s.signing_revision=r.registration_revision AND s.evidence_revision=c.evidence_revision
                    AND s.content_digest=c.content_digest AND s.reported_transfer_ms=c.transferred_ms
                    AND s.actor_user_id=r.actor_user_id AND s.broker_id=d.broker_id
                WHERE l.id=? AND l.version=? AND l.deleted=0 AND l.status IN ('ON_SALE','SOLD')
                    AND l.owner_user_id=? AND r.actor_user_id=? AND r.status='APPROVED'
                    AND c.confirmed_ms>=s.submitted_ms AND c.confirmed_ms>=c.transferred_ms
                    AND NOT EXISTS (SELECT 1 FROM listing_transfer_submission newer
                        WHERE newer.signing_id=r.signing_id AND newer.evidence_revision>c.evidence_revision)
                    AND NOT EXISTS (SELECT 1 FROM listing_transfer_return t
                        WHERE t.signing_id=r.signing_id AND t.submission_id=s.submission_id)
                    AND NOT EXISTS (SELECT 1 FROM listing_transfer_termination t WHERE t.signing_id=r.signing_id)
                    AND NOT EXISTS (SELECT 1 FROM listing_signing_cancellation t WHERE t.signing_id=r.signing_id)
                LIMIT 2
                """, (rs, row) -> new Basis(rs.getString(1), rs.getLong(2)),
                subject.listingId(), subject.listingVersion(), subject.outgoing(), subject.outgoing());
        if (rows.size() != 1) return false;
        var row = rows.get(0);
        // 只比较服务端读取的确切完成摘要，不投影提交材料、完成编号、地址或客户身份。
        try {
            return subject.transferBasis().equals(ListingCompletedTransferBasis.of(subject.listingId(),
                    subject.listingVersion(), row.completionId(), row.transferredAt()));
        } catch (IllegalArgumentException malformed) {
            return false;
        }
    }

    private record Basis(String completionId, long transferredAt) { }
}
