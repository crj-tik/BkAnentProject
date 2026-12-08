package com.bkanent.marketing.campaign;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;

/** Short, compare-and-set checkpoints. No scan lock spans a rights transaction or an RPC. */
@Repository
class PublicationLossScanStore {
    private final JdbcTemplate jdbc;

    PublicationLossScanStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Position get(String name) {
        jdbc.update("""
                INSERT INTO marketing_publication_loss_scan(scan_name) VALUES (?)
                ON DUPLICATE KEY UPDATE scan_name=scan_name
                """, name);
        return jdbc.queryForObject("""
                SELECT scan_version,revoked_at,right_id,attempt_id,loss_id
                FROM marketing_publication_loss_scan WHERE scan_name=?
                """, (rs, row) -> {
            var revoked = rs.getTimestamp(2);
            return new Position(rs.getLong(1), revoked == null ? null : revoked.toInstant(), rs.getString(3),
                    rs.getString(4), rs.getString(5));
        }, name);
    }

    boolean advance(String name, Position expected, Position next) {
        return jdbc.update("""
                UPDATE marketing_publication_loss_scan SET scan_version=scan_version+1,revoked_at=?,right_id=?,attempt_id=?,loss_id=?
                WHERE scan_name=? AND scan_version=?
                """, next.revokedAt() == null ? null : Timestamp.from(next.revokedAt()), next.rightId(), next.attemptId(),
                next.lossId(), name, expected.version()) == 1;
    }

    boolean acknowledged(String lossId, long actor) {
        return !jdbc.query("""
                SELECT recipient_user_id FROM marketing_publication_loss_notice WHERE loss_id=? AND recipient_user_id=?
                """, (rs, row) -> rs.getLong(1), lossId, actor).isEmpty();
    }

    void acknowledge(String lossId, long actor) {
        jdbc.update("""
                INSERT INTO marketing_publication_loss_notice(loss_id,recipient_user_id) VALUES (?,?)
                ON DUPLICATE KEY UPDATE recipient_user_id=recipient_user_id
                """, lossId, actor);
    }

    record Position(long version, Instant revokedAt, String rightId, String attemptId, String lossId) {
        Position afterRevocation(PublicationRightsReviewLedger.RevokedUse event) {
            return new Position(version, event.revokedAt(), event.rightId(), "", "");
        }

        Position afterAttempt(String id) { return new Position(version, revokedAt, rightId, id, ""); }
        Position afterLoss(String id) { return new Position(version, null, "", "", id); }
    }
}
