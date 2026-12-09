package com.bkanent.marketing.draft;

import com.bkanent.common.authz.AuthzException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

/** Durable preparation for in-app notices only. Nothing in this queue calls a delivery service. */
@Service
class DerivativeWithdrawalNoticeQueue {
    private static final String CANDIDATES = """
            SELECT p.publication_id,p.image_uuid,p.content_hash,d.creator_id
            FROM marketing_root_derivative_publication p
            JOIN marketing_root_derivative_draft d ON d.image_uuid=p.image_uuid
            WHERE p.published_at<=?
            """;
    private final JdbcTemplate jdbc;
    private final RootDerivativeGrantService grants;

    DerivativeWithdrawalNoticeQueue(JdbcTemplate jdbc, RootDerivativeGrantService grants) {
        this.jdbc = jdbc;
        this.grants = grants;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ScanProgress scanPage(int limit) {
        if (limit < 1 || limit > 50) throw new IllegalArgumentException("Invalid notice scan page size");
        var selection = jdbc.query("""
                SELECT r.revocation_id,r.revoked_at
                FROM marketing_derivative_root_revocation r
                WHERE NOT EXISTS (SELECT 1 FROM marketing_derivative_notice_checkpoint c
                    WHERE c.revocation_id=r.revocation_id AND c.completed=TRUE)
                ORDER BY r.revoked_at,r.revocation_id LIMIT 1
                """, (rs, row) -> new Event(rs.getString(1), rs.getTimestamp(2).toInstant())).stream().findFirst();
        if (selection.isEmpty()) return new ScanProgress(null, 0, 0, true);
        var event = selection.orElseThrow();

        // Multiple instances can select the same event. Serialize only that event and reread its committed cursor.
        jdbc.queryForObject("SELECT revocation_id FROM marketing_derivative_root_revocation WHERE revocation_id=? FOR UPDATE",
                String.class, event.id());
        var prior = jdbc.query("SELECT after_image_uuid,completed FROM marketing_derivative_notice_checkpoint WHERE revocation_id=?",
                (rs, row) -> new Checkpoint(rs.getString(1), rs.getBoolean(2)), event.id()).stream().findFirst().orElse(null);
        if (prior != null && prior.completed()) return new ScanProgress(event.id(), 0, 0, true);

        String after = prior == null ? null : prior.afterImage();
        var page = jdbc.query(CANDIDATES + (after == null ? "" : " AND p.image_uuid>?")
                        + " ORDER BY p.image_uuid LIMIT ?",
                (rs, row) -> new Candidate(rs.getString(1), rs.getString(2), rs.getString(3), rs.getLong(4)),
                after == null ? new Object[]{Timestamp.from(event.at()), limit + 1}
                        : new Object[]{Timestamp.from(event.at()), after, limit + 1});
        int scanned = Math.min(page.size(), limit);
        int queued = 0;
        for (var candidate : page.subList(0, scanned)) {
            RootDerivativeGrantService.Revocation cause;
            try {
                cause = grants.withdrawalImpactForFrozenCreator(UUID.fromString(candidate.image()),
                        UUID.fromString(candidate.publication()), candidate.creator());
            } catch (AuthzException unavailable) {
                // Invalid lineage is not evidence to notify. Unexpected database failures roll back the whole page.
                continue;
            }
            if (cause != null && event.id().equals(cause.revocationRef()) && enqueue(candidate, event)) queued++;
        }

        String next = scanned == 0 ? after : page.get(scanned - 1).image();
        boolean completed = page.size() <= limit;
        if (prior == null) {
            jdbc.update("INSERT INTO marketing_derivative_notice_checkpoint(revocation_id,after_image_uuid,completed) VALUES (?,?,?)",
                    event.id(), next, completed);
        } else {
            jdbc.update("UPDATE marketing_derivative_notice_checkpoint SET after_image_uuid=?,completed=? WHERE revocation_id=?",
                    next, completed, event.id());
        }
        return new ScanProgress(event.id(), scanned, queued, completed);
    }

    private boolean enqueue(Candidate item, Event event) {
        try {
            jdbc.update("""
                    INSERT INTO marketing_derivative_notice_pending(publication_id,revocation_id,image_uuid,image_hash,creator_user_id,affected_since)
                    VALUES (?,?,?,?,?,?)
                    """, item.publication(), event.id(), item.image(), item.hash(), item.creator(), Timestamp.from(event.at()));
            return true;
        } catch (DuplicateKeyException replay) {
            // A rewind may replay a page. An existing, different proof must not be overwritten.
            Integer count = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM marketing_derivative_notice_pending
                    WHERE publication_id=? AND revocation_id=? AND image_uuid=? AND image_hash=? AND creator_user_id=? AND affected_since=?
                    """, Integer.class, item.publication(), event.id(), item.image(), item.hash(), item.creator(), Timestamp.from(event.at()));
            if (count != null && count == 1) return false;
            throw new IllegalStateException("Derivative withdrawal notice proof conflicts", replay);
        }
    }

    private record Event(String id, Instant at) { }
    private record Checkpoint(String afterImage, boolean completed) { }
    private record Candidate(String publication, String image, String hash, long creator) { }
    record ScanProgress(String eventId, int scanned, int queued, boolean completed) { }
}
