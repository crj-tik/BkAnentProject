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
        if (listingId <= 0 || occurredMs <= 0 || occurredMs > System.currentTimeMillis()) {
            throw new RagException(RagErrorCode.INVALID_ARGUMENT);
        }
        // In one read, bind the active approved registration and its exact approval to this property and hold.
        var rows = read(listingId);
        if (rows.isEmpty()) throw new RagException(RagErrorCode.FORBIDDEN);
        var row = rows.get(0);
        if (rows.size() != 1 || row.listingVersion() == null || row.listingVersion() < 0
                || row.hasHold() && row.signingStatus() == null) {
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        Disposition disposition;
        if ("APPROVED".equals(row.signingStatus())) {
            if (row.approvedMs() == null || row.approvedMs() <= 0) {
                throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
            }
            if (occurredMs >= row.approvedMs()) throw new RagException(RagErrorCode.SOURCE_VERSION_CONFLICT);
            if (!"ON_SALE".equals(row.listingStatus()) && !"SOLD".equals(row.listingStatus())) {
                throw new RagException(RagErrorCode.FORBIDDEN);
            }
            disposition = Disposition.BEFORE_SIGNING_APPROVAL;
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

    private java.util.List<Reading> read(long listingId) {
        try {
            return jdbc.query("""
                    SELECT l.status,l.version,h.hold_id,
                        CASE WHEN d.draft_id IS NOT NULL THEN r.status END, a.approved_ms,
                        CASE WHEN EXISTS (SELECT 1 FROM listing_signing_approval previous_approval WHERE previous_approval.listing_id=l.id)
                                  OR EXISTS (SELECT 1 FROM listing_transfer_completion closed WHERE closed.listing_id=l.id)
                             THEN 1 ELSE 0 END AS has_history
                    FROM listing_info l
                    LEFT JOIN listing_signing_primary_hold h ON h.listing_id=l.id
                    LEFT JOIN listing_signing_registration r ON r.signing_id=h.signing_id AND r.initial_hold_id=h.hold_id
                    LEFT JOIN listing_signing_draft d ON d.draft_id=r.draft_id AND d.listing_id=l.id
                    LEFT JOIN listing_signing_approval a ON a.listing_id=l.id AND a.signing_id=r.signing_id
                        AND a.hold_id=h.hold_id AND a.revision_after=r.registration_revision
                    WHERE l.id=? AND l.deleted=0
                    """, (r, n) -> new Reading(r.getString(1), r.getObject(2, Long.class), r.getString(3) != null,
                    r.getString(4), r.getObject(5, Long.class), r.getInt(6) != 0), listingId);
        } catch (DataAccessException unavailable) {
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        }
    }

    public enum Disposition { ON_SALE_AT_CHECK, BEFORE_SIGNING_APPROVAL }
    public record Result(long listingId, long listingVersion, long occurredMs, Disposition disposition) { }
    private record Reading(String listingStatus, Long listingVersion, boolean hasHold, String signingStatus,
                           Long approvedMs, boolean hasHistory) { }
}
