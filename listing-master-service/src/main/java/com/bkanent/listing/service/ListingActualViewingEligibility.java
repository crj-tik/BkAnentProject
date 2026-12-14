package com.bkanent.listing.service;

import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** Listing's time gate only. A caller must independently authorize the customer's inquiry and recording. */
@Service
public final class ListingActualViewingEligibility {
    private final JdbcTemplate jdbc;

    public ListingActualViewingEligibility(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Result check(long listingId, long occurredMs) {
        return check(listingId, occurredMs, false);
    }

    public Result check(long listingId, long occurredMs, boolean approvalDayPolicy) {
        if (listingId <= 0 || occurredMs <= 0 || occurredMs > System.currentTimeMillis()) {
            throw new RagException(RagErrorCode.INVALID_ARGUMENT);
        }
        // In one read, bind the active approved registration and its exact approval to this property and hold.
        var rows = read(listingId, occurredMs);
        if (rows.isEmpty()) throw new RagException(RagErrorCode.FORBIDDEN);
        var row = rows.get(0);
        if (rows.size() != 1 || row.listingVersion() == null || row.listingVersion() < 0
                || row.hasHold() && row.signingStatus() == null) {
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        if (row.inTerminatedApproval()) throw new RagException(RagErrorCode.SOURCE_VERSION_CONFLICT);
        Disposition disposition;
        if ("APPROVED".equals(row.signingStatus())) {
            if (row.approvedMs() == null || row.approvedMs() <= 0) {
                throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
            }
            if (!approvalDayPolicy && occurredMs >= row.approvedMs()) throw new RagException(RagErrorCode.SOURCE_VERSION_CONFLICT);
            if (!"ON_SALE".equals(row.listingStatus()) && !"SOLD".equals(row.listingStatus())) {
                throw new RagException(RagErrorCode.FORBIDDEN);
            }
            // 只用同一房源、同一占位的有效批准回执，不能把待审核、预约或当前状态当作签约事实。
            var approvalDay = chinaDay(row.approvedMs());
            var eventDay = chinaDay(occurredMs);
            if (approvalDayPolicy && occurredMs >= row.approvedMs() && eventDay.equals(approvalDay)) {
                disposition = Disposition.SIGNING_APPROVAL_DAY;
            } else if (approvalDayPolicy && eventDay.isAfter(approvalDay)) {
                disposition = Disposition.AFTER_SIGNING_APPROVAL_DAY_ANOMALY;
            } else {
                disposition = Disposition.BEFORE_SIGNING_APPROVAL;
            }
        } else {
            // Approved records without their matching active state cannot be treated as available.
            if (row.hasHistory() || row.hasHold() && !"PENDING_REVIEW".equals(row.signingStatus())
                    && !"CORRECTION_REQUIRED".equals(row.signingStatus())) {
                throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
            }
            if (!"ON_SALE".equals(row.listingStatus())) throw new RagException(RagErrorCode.FORBIDDEN);
            disposition = Disposition.ON_SALE_AT_CHECK;
        }
        return new Result(listingId, row.listingVersion(), occurredMs, disposition);
    }

    private java.util.List<Reading> read(long listingId, long occurredMs) {
        try {
            return jdbc.query("""
                    SELECT l.status,l.version,h.hold_id,
                        CASE WHEN d.draft_id IS NOT NULL THEN r.status END, a.approved_ms,
                        CASE WHEN EXISTS (
                            SELECT 1 FROM listing_signing_approval previous_approval WHERE previous_approval.listing_id=l.id
                            AND NOT EXISTS (
                                SELECT 1 FROM listing_transfer_termination t
                                JOIN listing_signing_registration ended
                                    ON ended.signing_id=t.signing_id AND ended.initial_hold_id=t.released_hold_id
                                    AND ended.status='CANCELLED' AND ended.registration_revision=t.revision_after
                                WHERE t.approval_id=previous_approval.approval_id AND t.listing_id=l.id
                                    AND t.signing_id=previous_approval.signing_id AND t.released_hold_id=previous_approval.hold_id
                                    AND t.revision_before=previous_approval.revision_after
                                    AND t.terminated_ms>=previous_approval.approved_ms))
                            OR EXISTS (SELECT 1 FROM listing_transfer_completion closed WHERE closed.listing_id=l.id)
                            THEN 1 ELSE 0 END AS has_history,
                        CASE WHEN EXISTS (
                            SELECT 1 FROM listing_transfer_termination t
                            JOIN listing_signing_approval past ON past.approval_id=t.approval_id AND past.listing_id=t.listing_id
                                AND past.signing_id=t.signing_id AND past.hold_id=t.released_hold_id
                                AND past.revision_after=t.revision_before
                            WHERE t.listing_id=l.id AND ?>=past.approved_ms AND ?<t.terminated_ms)
                            THEN 1 ELSE 0 END AS in_terminated_approval
                    FROM listing_info l
                    LEFT JOIN listing_signing_primary_hold h ON h.listing_id=l.id
                    LEFT JOIN listing_signing_registration r ON r.signing_id=h.signing_id AND r.initial_hold_id=h.hold_id
                    LEFT JOIN listing_signing_draft d ON d.draft_id=r.draft_id AND d.listing_id=l.id
                    LEFT JOIN listing_signing_approval a ON a.listing_id=l.id AND a.signing_id=r.signing_id
                        AND a.hold_id=h.hold_id AND a.revision_after=r.registration_revision
                    WHERE l.id=? AND l.deleted=0
                    """, (r, n) -> new Reading(r.getString(1), r.getObject(2, Long.class), r.getString(3) != null,
                    r.getString(4), r.getObject(5, Long.class), r.getInt(6) != 0, r.getInt(7) != 0),
                    occurredMs, occurredMs, listingId);
        } catch (DataAccessException unavailable) {
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        }
    }

    private static java.time.LocalDate chinaDay(long time) {
        return java.time.Instant.ofEpochMilli(time).atZone(java.time.ZoneId.of("Asia/Shanghai")).toLocalDate();
    }

    public enum Disposition {
        ON_SALE_AT_CHECK, BEFORE_SIGNING_APPROVAL, SIGNING_APPROVAL_DAY, AFTER_SIGNING_APPROVAL_DAY_ANOMALY
    }
    public record Result(long listingId, long listingVersion, long occurredMs, Disposition disposition) { }
    private record Reading(String listingStatus, Long listingVersion, boolean hasHold, String signingStatus,
                           Long approvedMs, boolean hasHistory, boolean inTerminatedApproval) { }
}
