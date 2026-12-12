package com.bkanent.marketing.campaign;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.marketing.draft.TradeCaseImageRightSubject;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

/** 单图只按已入队的确切原回执与冻结包复核，不读取现行稿头或实际外渠。 */
public final class PublicationHandoffSingleQueueLossLedger {
    private static final int LIMIT = 500;
    private static final String SQL = """
            WITH scoped AS (
                SELECT d.* FROM marketing_publication_delivery_attempt d
                WHERE d.actor_user_id=? AND d.department_id=? AND d.platform=? AND d.status='ENQUEUED' %s
                  AND (EXISTS (SELECT 1 FROM marketing_case_final_approval f WHERE f.decision_id=d.plan_id)
                    OR (NOT EXISTS (SELECT 1 FROM marketing_trade_image_group_final_approval g WHERE g.decision_id=d.plan_id)
                        AND (SELECT COUNT(*) FROM marketing_publication_delivery_use u
                             WHERE u.attempt_id=d.attempt_id AND u.purpose='TRADE_COMPLETED_CASE')=1))
                ORDER BY d.account_id,d.attempt_id LIMIT ?
            )
            SELECT d.attempt_id,d.receipt_id,d.actor_user_id,d.account_id,d.binding_version,d.content_id,d.content_revision,
                   d.plan_id,d.content_hash,d.external_id,p.packet_id,p.preview_hash,v.content_digest,v.basis_ref,
                   f.preview_hash AS approved_preview,f.body_hash AS approved_body,cf.confirmation_id,
                   c.image_uuid,c.image_revision,c.image_hash,r.right_id,x.expires_epoch,r.revoked_at,r.approved_at,d.recorded_at,
                   a.platform AS account_platform,a.data_mode,a.external_account_ref,ch.external_user_id,
                   (SELECT COUNT(*) FROM marketing_publication_delivery_use u2 WHERE u2.attempt_id=d.attempt_id) AS image_count,
                   EXISTS (
                       SELECT 1 FROM marketing_publication_right alt
                       JOIN marketing_case_image_expiry alt_x ON alt_x.right_id=alt.right_id
                       WHERE alt.account_id=r.account_id AND alt.binding_version=r.binding_version
                         AND alt.content_id=r.content_id AND alt.content_revision=r.content_revision AND alt.content_hash=r.content_hash
                         AND alt.image_uuid=r.image_uuid AND alt.image_version=r.image_version AND alt.image_hash=r.image_hash
                         AND alt.purpose=r.purpose AND alt.right_id<>r.right_id
                         AND alt.approved_at<=? AND (alt.revoked_at IS NULL OR alt.revoked_at>?) AND alt_x.expires_epoch>?
                   ) AS alternative_exists
            FROM scoped d
            LEFT JOIN marketing_case_final_approval f ON f.decision_id=d.plan_id AND f.account_id=d.account_id
              AND f.binding_version=d.binding_version AND f.owner_user_id=d.actor_user_id
              AND f.reviewer_user_id<>d.actor_user_id AND f.draft_id=d.content_id AND f.revision=d.content_revision
              AND f.frozen_hash=d.content_hash AND d.plan_version=1
            LEFT JOIN marketing_trade_draft_revision v ON v.draft_id=f.draft_id AND v.revision=f.revision
              AND v.actor_user_id=f.owner_user_id AND v.marketing_use='COMPLETED_CASE' AND v.basis_ref=f.basis_ref
            LEFT JOIN marketing_trade_image_review_packet p ON p.packet_id=f.packet_id AND p.draft_id=v.draft_id
              AND p.revision=v.revision AND p.actor_user_id=v.actor_user_id
            LEFT JOIN marketing_trade_image_internal_confirmation cf ON cf.packet_id=p.packet_id
              AND cf.actor_user_id=p.actor_user_id AND cf.preview_hash=p.preview_hash
            LEFT JOIN marketing_trade_image_candidate c ON c.candidate_id=p.candidate_id AND c.draft_id=v.draft_id
              AND c.revision=v.revision AND c.actor_user_id=v.actor_user_id AND c.content_digest=v.content_digest
              AND c.marketing_use=v.marketing_use AND c.listing_version=v.listing_version AND c.basis_ref=v.basis_ref
            LEFT JOIN marketing_publication_delivery_use u ON u.attempt_id=d.attempt_id AND u.right_id=f.image_right_id
              AND u.image_uuid=c.image_uuid AND u.image_version=c.image_revision AND u.image_hash=c.image_hash
              AND u.purpose='TRADE_COMPLETED_CASE'
            LEFT JOIN marketing_publication_right r ON r.right_id=u.right_id AND r.account_id=d.account_id
              AND r.binding_version=d.binding_version AND r.content_id=d.content_id AND r.content_revision=d.content_revision
              AND r.content_hash=d.content_hash AND r.image_uuid=u.image_uuid AND r.image_version=u.image_version
              AND r.image_hash=u.image_hash AND r.purpose=u.purpose
            LEFT JOIN marketing_case_image_expiry x ON x.right_id=r.right_id
            LEFT JOIN marketing_department_channel ch ON ch.account_id=d.account_id AND ch.department_id=d.department_id
              AND ch.binding_version=d.binding_version AND ch.active=1
            LEFT JOIN marketing_campaign_account a ON a.id=ch.account_id AND a.active=1
            ORDER BY d.account_id,d.attempt_id
            """;

    private PublicationHandoffSingleQueueLossLedger() { }

    public static List<Item> read(JdbcTemplate jdbc, long owner, long department, Instant asOf) {
        return read(jdbc, owner, department, asOf, null);
    }

    public static List<Item> readForReceipt(JdbcTemplate jdbc, long owner, long department, Instant asOf, String key) {
        return read(jdbc, owner, department, asOf, QueueLossHandoffRead.receiptKey(key));
    }

    private static List<Item> read(JdbcTemplate jdbc, long owner, long department, Instant asOf, String key) {
        QueueLossHandoffRead.require(jdbc, owner, department, asOf, key);
        try {
            var at = Timestamp.from(asOf);
            var rows = jdbc.query(SQL.formatted(key == null ? "" : "AND d.attempt_id=?"), (rs, n) -> row(rs),
                    QueueLossHandoffRead.args(owner, department, key, LIMIT + 1, at, at, asOf.getEpochSecond()));
            if (rows.size() > LIMIT) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            var targets = new HashSet<PublicationHandoffQueueLedger.Target>();
            for (var row : rows) {
                // 同一账号同一逻辑稿只允许一个原入队目标，不任选一条遮住冲突。
                if (!targets.add(row.target())) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            }
            return rows.stream().filter(row -> !row.image().endedAt().isAfter(asOf)).toList();
        } catch (DataAccessException failed) {
            throw unavailable();
        }
    }

    private static Item row(ResultSet rs) throws SQLException {
        String ref = rs.getString("external_account_ref");
        String packet = rs.getString("packet_id");
        String confirmation = rs.getString("confirmation_id");
        String image = rs.getString("image_uuid");
        String imageHash = rs.getString("image_hash");
        String right = rs.getString("right_id");
        String basis = rs.getString("basis_ref");
        var expiry = rs.getObject("expires_epoch", Long.class);
        var approvedAt = rs.getTimestamp("approved_at");
        var enqueuedAt = rs.getTimestamp("recorded_at");
        if (!"XIAOHONGSHU".equals(rs.getString("account_platform")) || !"REAL".equals(rs.getString("data_mode"))
                || ref == null || ref.isBlank() || !ref.equals(rs.getString("external_user_id"))
                || rs.getString("external_id") != null || rs.getInt("image_count") != 1
                || packet == null || confirmation == null || image == null || imageHash == null || right == null
                || basis == null || expiry == null || expiry < 1 || approvedAt == null || enqueuedAt == null
                || approvedAt.after(enqueuedAt)) throw unavailable();

        String draft = rs.getString("content_id");
        long revision = rs.getLong("content_revision");
        long version = rs.getLong("image_revision");
        var preview = hex(rs.getBytes("preview_hash"));
        var body = hex(rs.getBytes("content_digest"));
        if (!preview.equals(rs.getString("approved_preview")) || !body.equals(rs.getString("approved_body"))
                || !TradeCaseImageRightSubject.frozenHash(draft, packet, revision, body, preview, image,
                        version, imageHash, basis, confirmation).equals(rs.getString("content_hash"))) throw unavailable();

        var expires = Instant.ofEpochSecond(expiry);
        var revoked = rs.getTimestamp("revoked_at");
        // 失效按原撤回与到期中较早的时点，保留数据库的微秒，不借用站内三天规则。
        boolean revokedFirst = revoked != null && !revoked.toInstant().isAfter(expires);
        var ended = revokedFirst ? revoked.toInstant() : expires;
        // 不把尚未失效或别的账号补授误读成可重新对外发。
        var impact = new ImageLoss(1, image, version, right, expires, ended, revokedFirst ? "REVOKED" : "EXPIRED",
                rs.getBoolean("alternative_exists") ? "ALTERNATE_RIGHT_RECHECK_REQUIRED" : "NO_CURRENT_EXACT_RIGHT");
        return new Item(new PublicationHandoffQueueLedger.Target(VerifiedPublicationPort.Queue.LEDGER_PLATFORM,
                        rs.getLong("account_id"), draft), rs.getString("attempt_id"), rs.getString("receipt_id"),
                rs.getLong("actor_user_id"), rs.getLong("binding_version"), revision, rs.getString("plan_id"), packet,
                "ENQUEUED", "NOT_VERIFIED", impact);
    }

    private static String hex(byte[] digest) {
        if (digest == null || digest.length != 32) throw unavailable();
        return HexFormat.of().formatHex(digest);
    }

    private static AuthzException unavailable() { return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE); }

    public record Item(PublicationHandoffQueueLedger.Target target, String queueMessageKey, String receiptId, long requesterUserId,
                       long bindingVersion, long draftRevision, String decisionId, String packetId, String queueStatus,
                       String externalStatus, ImageLoss image) { }

    public record ImageLoss(int position, String imageUuid, long imageVersion, String originalRightId,
                            Instant originalExpiresAt, Instant endedAt, String lossReason, String coverageStatus) { }
}
