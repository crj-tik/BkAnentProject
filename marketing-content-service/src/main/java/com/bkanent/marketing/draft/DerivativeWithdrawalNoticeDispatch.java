package com.bkanent.marketing.draft;

import com.bkanent.common.authz.AuthzException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

@Service
class DerivativeWithdrawalNoticeDispatch {
    private final JdbcTemplate jdbc;
    private final RootDerivativeGrantService grants;

    DerivativeWithdrawalNoticeDispatch(JdbcTemplate jdbc, RootDerivativeGrantService grants) {
        this.jdbc = jdbc;
        this.grants = grants;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Attempt claim(Instant now) {
        // Match the lease column's TIMESTAMP(6) precision at the exact expiration boundary.
        now = now.truncatedTo(ChronoUnit.MICROS);
        var selected = jdbc.query("""
                SELECT p.publication_id
                FROM marketing_derivative_notice_pending p
                LEFT JOIN marketing_derivative_notice_delivery d ON d.publication_id=p.publication_id
                WHERE d.publication_id IS NULL OR (d.notification_id IS NULL AND d.lease_until<=?)
                ORDER BY p.affected_since,p.publication_id LIMIT 1
                """, (rs, row) -> rs.getString(1), Timestamp.from(now)).stream().findFirst();
        if (selected.isEmpty()) return null;
        String publication = selected.orElseThrow();
        var candidate = jdbc.queryForObject("""
                SELECT image_uuid,image_hash,revocation_id,creator_user_id,affected_since
                FROM marketing_derivative_notice_pending WHERE publication_id=? FOR UPDATE
                """, (rs, row) -> new Candidate(rs.getString(1), rs.getString(2), rs.getString(3), rs.getLong(4),
                rs.getTimestamp(5).toInstant()), publication);
        var prior = jdbc.query("""
                SELECT notification_id,lease_until FROM marketing_derivative_notice_delivery WHERE publication_id=?
                """, (rs, row) -> new Prior(rs.getObject(1, Long.class), rs.getTimestamp(2).toInstant()), publication)
                .stream().findFirst().orElse(null);
        if (prior != null && (prior.receipt() != null || prior.until().isAfter(now))) return null;

        String attempt = UUID.randomUUID().toString();
        var until = Timestamp.from(now.plusSeconds(60));
        if (prior == null) {
            jdbc.update("INSERT INTO marketing_derivative_notice_delivery(publication_id,attempt_id,lease_until) VALUES (?,?,?)",
                    publication, attempt, until);
        } else {
            if (jdbc.update("""
                    UPDATE marketing_derivative_notice_delivery SET attempt_id=?,lease_until=?
                    WHERE publication_id=? AND notification_id IS NULL AND lease_until<=?
                    """, attempt, until, publication, Timestamp.from(now)) != 1) return null;
        }
        return new Attempt(publication, attempt, candidate);
    }

    @Transactional(readOnly = true)
    public boolean stillEligible(Attempt attempt, Instant now) {
        var candidate = attempt.candidate();
        boolean exactSnapshot = Boolean.TRUE.equals(jdbc.query("""
                SELECT 1 FROM marketing_root_derivative_publication p
                JOIN marketing_derivative_notice_delivery d ON d.publication_id=p.publication_id
                WHERE p.publication_id=? AND p.image_uuid=? AND p.content_hash=? AND d.attempt_id=? AND d.notification_id IS NULL AND d.lease_until>?
                """, (org.springframework.jdbc.core.ResultSetExtractor<Boolean>) rs -> rs.next(),
                attempt.publication(), candidate.image(), candidate.hash(), attempt.token(), Timestamp.from(now.truncatedTo(ChronoUnit.MICROS))));
        if (!exactSnapshot) return false;
        try {
            var event = grants.withdrawalImpactForFrozenCreator(UUID.fromString(candidate.image()),
                    UUID.fromString(attempt.publication()), candidate.recipient());
            return event != null && event.revocationRef().equals(candidate.event()) && event.effectiveAt().equals(candidate.since());
        } catch (AuthzException unavailable) {
            return false;
        }
    }

    @Transactional
    public boolean acknowledge(Attempt attempt, long notificationId, Instant now) {
        if (notificationId <= 0) throw new IllegalArgumentException("Missing durable notification receipt");
        return jdbc.update("""
                UPDATE marketing_derivative_notice_delivery SET notification_id=?,acknowledged_at=?
                WHERE publication_id=? AND attempt_id=? AND notification_id IS NULL
                """, notificationId, Timestamp.from(now), attempt.publication(), attempt.token()) == 1;
    }

    record Attempt(String publication, String token, Candidate candidate) { }
    record Candidate(String image, String hash, String event, long recipient, Instant since) { }
    private record Prior(Long receipt, Instant until) { }
}
