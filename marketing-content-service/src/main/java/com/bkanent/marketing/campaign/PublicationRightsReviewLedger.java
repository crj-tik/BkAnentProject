package com.bkanent.marketing.campaign;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;

/** Read-only inputs for revocation fan-out. Asset identity alone is never a publication right. */
@Repository
public class PublicationRightsReviewLedger {
    private final JdbcTemplate jdbc;

    public PublicationRightsReviewLedger(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    List<RevokedUse> readRevokedAfter(Cursor cursor, int limit) {
        if (cursor == null || cursor.revokedAt() == null || cursor.rightId() == null || limit < 1 || limit > 100) {
            throw new IllegalArgumentException("invalid rights checkpoint");
        }
        return jdbc.query("""
                SELECT right_id,account_id,binding_version,content_id,content_revision,image_uuid,image_version,revoked_at
                FROM marketing_publication_right WHERE revoked_at>? OR (revoked_at=? AND right_id>?)
                ORDER BY revoked_at,right_id LIMIT ?
                """, (rs, row) -> new RevokedUse(rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getString(4),
                rs.getLong(5), rs.getString(6), rs.getLong(7), rs.getTimestamp(8).toInstant()),
                java.sql.Timestamp.from(cursor.revokedAt()), java.sql.Timestamp.from(cursor.revokedAt()), cursor.rightId(), limit);
    }

    /** Match exact uses, including a later revocation of independent coverage; unknown attempts require manual review. */
    List<PublishedUse> findPublishedUses(String rightId, String afterAttemptId, int limit) {
        if (rightId == null || rightId.isBlank() || rightId.length() > 36
                || afterAttemptId == null || afterAttemptId.length() > 36 || limit < 1 || limit > 100) {
            throw new IllegalArgumentException("invalid publication use checkpoint");
        }
        return jdbc.query("""
                SELECT a.attempt_id,a.actor_user_id,a.department_id,a.account_id,a.binding_version,a.platform,
                       a.plan_id,a.plan_version,a.content_id,a.content_revision,
                       u.image_uuid,u.image_version,u.purpose,r.revoked_at,r.right_id,u.right_id,
                       EXISTS (SELECT 1 FROM marketing_publication_right coverage
                               WHERE coverage.account_id=a.account_id AND coverage.binding_version=a.binding_version
                                 AND coverage.content_id=a.content_id AND coverage.content_revision=a.content_revision
                                 AND coverage.content_hash=a.content_hash AND coverage.image_uuid=u.image_uuid
                                 AND coverage.image_version=u.image_version AND coverage.image_hash=u.image_hash
                                 AND coverage.purpose=u.purpose AND coverage.revoked_at IS NULL)
                FROM marketing_publication_delivery_use u
                JOIN marketing_publication_delivery_attempt a ON a.attempt_id=u.attempt_id
                JOIN marketing_publication_right r ON r.account_id=a.account_id AND r.binding_version=a.binding_version
                     AND r.content_id=a.content_id AND r.content_revision=a.content_revision AND r.content_hash=a.content_hash
                     AND r.image_uuid=u.image_uuid AND r.image_version=u.image_version AND r.image_hash=u.image_hash
                     AND r.purpose=u.purpose
                WHERE r.right_id=? AND a.attempt_id>? AND a.status='SUCCEEDED' AND r.revoked_at IS NOT NULL
                ORDER BY a.attempt_id LIMIT ?
                """, (rs, row) -> new PublishedUse(rs.getString(1), rs.getString(15), rs.getLong(2), rs.getLong(3), rs.getLong(4),
                rs.getLong(5), rs.getString(6), rs.getString(7), rs.getLong(8), rs.getString(9), rs.getLong(10),
                rs.getString(11), rs.getLong(12), rs.getString(13), rs.getTimestamp(14).toInstant(), rs.getString(16),
                rs.getBoolean(17)),
                rightId, afterAttemptId, limit);
    }

    record PublishedUse(String attemptId, String revokedRightId, long actualActorId, long departmentId, long accountId,
                        long bindingVersion, String platform, String planId, long planVersion, String contentId,
                        long contentRevision, String imageUuid, long imageVersion, String purpose, Instant rightRevokedAt,
                        String originalRightId, boolean independentlyCoveredNow) { }

    record Cursor(Instant revokedAt, String rightId) { }

    record RevokedUse(String rightId, long accountId, long bindingVersion, String contentId, long contentRevision,
                       String imageUuid, long imageVersion, Instant revokedAt) { }
}
