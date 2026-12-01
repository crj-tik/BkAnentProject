package com.bkanent.listing.service;

import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.bkanent.listing.model.ListingApplicationReviewRequest;
import com.bkanent.listing.model.ListingApplicationReviewResponse;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Arrays;

/** 审核决定和回执只在调用方事务中写入。 */
final class ListingApplicationReviewStore {
    private final JdbcTemplate jdbc;

    ListingApplicationReviewStore(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    ListingApplicationReviewResponse replay(long listingId, String applicationId, long actor, String key, byte[] hash) {
        var rows = jdbc.query("SELECT * FROM listing_application_review WHERE reviewer_user_id=? AND request_id=?",
                (rs, n) -> {
                    if (rs.getLong("listing_id") != listingId || !applicationId.equals(rs.getString("application_id"))
                            || !Arrays.equals(hash, rs.getBytes("request_hash"))) {
                        throw ListingDelistConflict.REQUEST_ID_CONFLICT.failure();
                    }
                    return response(rs);
                }, actor, key);
        return rows.isEmpty() ? null : rows.get(0);
    }

    ListingApplicationReviewResponse get(long listingId, String applicationId) {
        var rows = jdbc.query("SELECT * FROM listing_application_review WHERE listing_id=? AND application_id=?",
                (rs, n) -> response(rs), listingId, applicationId);
        if (rows.isEmpty()) throw new RagException(RagErrorCode.NOT_FOUND);
        return rows.get(0);
    }

    Binding binding(String applicationId) {
        return jdbc.queryForObject("""
                SELECT submitted_owner_user_id,submitted_broker_id,binding_recorded
                FROM listing_application WHERE application_id=?
                """, (rs, n) -> new Binding(rs.getObject(1, Long.class), rs.getObject(2, Long.class),
                rs.getBoolean(3)), applicationId);
    }

    ListingApplicationReviewResponse save(long id, String app, String reviewId, long actor,
            ListingApplicationReviewRequest request, byte[] hash, String status, long version,
            Long historyId, String eventId) {
        String applicationStatus = "APPROVE".equals(request.decision()) ? "APPROVED" : "RETURNED";
        int changed = jdbc.update("UPDATE listing_application SET status=? WHERE application_id=? AND listing_id=? AND status='PENDING'",
                applicationStatus, app, id);
        if (changed != 1) throw new ListingApplicationConflict("APPLICATION_ALREADY_REVIEWED");
        jdbc.update("""
                INSERT INTO listing_application_review(review_id,application_id,listing_id,reviewer_user_id,request_id,
                  request_hash,reviewed_submitted_version,decision,reason,decided_at,application_status,listing_status,
                  resulting_version,status_record_id,index_event_id) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, reviewId, app, id, actor, request.requestId(), hash, request.expectedSubmittedVersion(),
                request.decision(), request.reason(), Timestamp.from(Instant.now()), applicationStatus, status,
                version, historyId, eventId);
        return replay(id, app, actor, request.requestId(), hash);
    }

    private static ListingApplicationReviewResponse response(ResultSet rs) throws SQLException {
        return new ListingApplicationReviewResponse(rs.getString("review_id"), rs.getString("application_id"),
                rs.getString("listing_id"), rs.getString("decision"), rs.getString("reason"),
                rs.getString("reviewer_user_id"), rs.getString("request_id"), rs.getString("reviewed_submitted_version"),
                rs.getTimestamp("decided_at").toInstant().toString(), rs.getString("application_status"),
                rs.getString("listing_status"), rs.getString("resulting_version"), rs.getString("status_record_id"),
                rs.getString("index_event_id"));
    }

    record Binding(Long ownerUserId, Long brokerId, boolean recorded) { }
}
