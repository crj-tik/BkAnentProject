package com.bkanent.marketing.campaign;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

/** Image updates are informational; this repository cannot read or change a publication command. */
@Repository
class PublicationImageNoticeScan {
    private static final String PUBLISHED = """
            SELECT u.image_uuid,u.image_revision,a.attempt_id,a.actor_user_id,a.department_id,
                   a.platform,a.account_id,a.binding_version,a.content_id,a.content_revision,i.image_version
            FROM marketing_publication_image_upgrade u
            JOIN marketing_draft_image_publication p ON p.image_uuid=u.image_uuid AND p.image_revision=u.image_revision
                AND p.image_hash=u.image_hash
            JOIN marketing_publication_delivery_use i ON i.image_uuid=u.image_uuid AND i.image_version<u.image_revision
            JOIN marketing_publication_delivery_attempt a ON a.attempt_id=i.attempt_id
            WHERE
            """;
    private static final String WITHDRAWN = """
            SELECT w.image_uuid,i.image_version,a.attempt_id,a.actor_user_id,a.department_id,
                   a.platform,a.account_id,a.binding_version,a.content_id,a.content_revision,i.image_version,w.withdrawal_id
            FROM marketing_publication_library_share_withdrawal w
            JOIN marketing_publication_delivery_use i ON i.image_uuid=w.image_uuid
            JOIN marketing_publication_delivery_attempt a ON a.attempt_id=i.attempt_id
            WHERE a.created_at<=w.withdrawn_at AND
            """;
    private static final String CONFIRMED = """
            (a.status='SUCCEEDED' OR (a.status='OUTCOME_UNKNOWN' AND EXISTS (
                SELECT 1 FROM marketing_publication_delivery_verification v WHERE v.attempt_id=a.attempt_id
                    AND v.attempt_version=a.attempt_version AND v.previous_status=a.status
            ))) AND a.recorded_at IS NOT NULL AND NOT EXISTS (
                SELECT 1 FROM marketing_publication_delivery_correction c WHERE c.attempt_id=a.attempt_id
                    AND c.attempt_version=a.attempt_version AND c.previous_status=a.status AND c.decision='NOT_PUBLISHED'
            ) AND EXISTS (
                SELECT 1 FROM marketing_department_channel_grant g
                JOIN marketing_department_channel ch ON ch.account_id=g.account_id AND ch.binding_version=g.binding_version
                JOIN marketing_campaign_account ac ON ac.id=ch.account_id
                WHERE g.actor_user_id=a.actor_user_id AND g.account_id=a.account_id AND g.binding_version=a.binding_version
                    AND ch.department_id=a.department_id AND ac.platform=a.platform AND ac.external_account_ref=ch.external_user_id
                    AND ac.data_mode='REAL' AND ac.active=1 AND ch.active=1 AND g.active=1 AND g.operation='PUBLISH'
            )
            """;
    private final JdbcTemplate jdbc;

    PublicationImageNoticeScan(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    List<Notice> after(Cursor cursor, int limit) {
        return query(PUBLISHED + CONFIRMED + """
                 AND (u.image_uuid>? OR (u.image_uuid=? AND a.attempt_id>?))
                 ORDER BY u.image_uuid,a.attempt_id LIMIT ?
                """, false, cursor.eventKey(), cursor.eventKey(), cursor.attemptId(), limit);
    }

    List<Notice> afterWithdrawal(Cursor cursor, int limit) {
        return query(WITHDRAWN + CONFIRMED + """
                 AND (w.withdrawal_id>? OR (w.withdrawal_id=? AND a.attempt_id>?))
                 ORDER BY w.withdrawal_id,a.attempt_id LIMIT ?
                """, true, cursor.eventKey(), cursor.eventKey(), cursor.attemptId(), limit);
    }

    boolean current(Notice notice) {
        if (notice.withdrawalId() != null) {
            return query(WITHDRAWN + CONFIRMED + " AND w.withdrawal_id=? AND a.attempt_id=?",
                    true, notice.withdrawalId(), notice.attemptId()).equals(List.of(notice));
        }
        return query(PUBLISHED + CONFIRMED + " AND u.image_uuid=? AND u.image_revision=? AND a.attempt_id=?",
                false, notice.imageUuid(), notice.currentVersion(), notice.attemptId()).equals(List.of(notice));
    }

    private List<Notice> query(String sql, boolean withdrawal, Object... args) {
        return jdbc.query(sql, (rs, row) -> new Notice(rs.getString(1), rs.getLong(2), rs.getString(3), rs.getLong(4),
                rs.getLong(5), rs.getString(6), rs.getLong(7), rs.getLong(8), rs.getString(9), rs.getLong(10), rs.getLong(11),
                withdrawal ? rs.getString(12) : null), args);
    }

    boolean acknowledged(Notice notice) {
        return !jdbc.queryForList("""
                SELECT recipient_user_id FROM marketing_publication_image_notice WHERE notice_id=? AND recipient_user_id=?
                """, Long.class, notice.id(), notice.recipient()).isEmpty();
    }

    void acknowledge(Notice notice) {
        jdbc.update("""
                INSERT INTO marketing_publication_image_notice(notice_id,recipient_user_id) VALUES (?,?)
                ON DUPLICATE KEY UPDATE notice_id=notice_id
                """, notice.id(), notice.recipient());
    }

    record Cursor(String eventKey, String attemptId) { }

    record Notice(String imageUuid, long currentVersion, String attemptId, long recipient, long department, String platform,
                  long account, long bindingVersion, String contentId, long revision, long oldVersion, String withdrawalId) {
        String id() {
            var event = withdrawalId == null ? "image-update:" + imageUuid + ":" + currentVersion
                    : "library-share-withdrawal:" + withdrawalId;
            var key = event + ":" + attemptId + ":" + recipient;
            return UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.US_ASCII)).toString();
        }

        Cursor cursor() { return new Cursor(withdrawalId == null ? imageUuid : withdrawalId, attemptId); }
    }
}
