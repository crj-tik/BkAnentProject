package com.bkanent.listing.service;

import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;

/** 正式和临客预约共用的签约围栏；不用于确认实看、推荐或计算业绩。 */
final class ListingAppointmentAdmission {
    private ListingAppointmentAdmission() { }

    static boolean blocked(JdbcTemplate jdbc, long listing, long version) {
        // 当前主位、仍获批的登记和已办结事实独立阻断；挂牌字段未改变不能证明可预约。
        var active = jdbc.queryForObject("""
                SELECT CASE WHEN EXISTS (SELECT 1 FROM listing_signing_primary_hold h
                           LEFT JOIN listing_signing_registration r ON r.signing_id=h.signing_id AND r.initial_hold_id=h.hold_id
                           WHERE h.listing_id=? AND (r.signing_id IS NULL OR r.status NOT IN ('PENDING_REVIEW','CORRECTION_REQUIRED')))
                         OR EXISTS (SELECT 1 FROM listing_signing_registration r
                           JOIN listing_signing_draft d ON d.draft_id=r.draft_id
                           WHERE d.listing_id=? AND r.status='APPROVED')
                         OR EXISTS (SELECT 1 FROM listing_transfer_completion c WHERE c.listing_id=?
                           AND NOT EXISTS(SELECT 1 FROM listing_transfer_void_effect e JOIN listing_transfer_void_confirmation f
                             ON f.confirmation_id=e.confirmation_id AND f.completion_id=e.completion_id
                             JOIN listing_status_record v ON v.id=e.status_record_id AND v.listing_id=e.listing_id AND v.action='TRANSFER_VOID_OFFLINE'
                               AND v.to_status='OFFLINE' AND v.from_status IN ('ON_SALE','SOLD') AND v.operator_user_id=f.reviewer_user_id AND v.request_id=f.confirmation_id
                             WHERE e.completion_id=c.completion_id AND e.listing_id=c.listing_id AND e.signing_id=c.signing_id
                               AND e.approval_id=c.approval_id AND e.released_hold_id=c.hold_id AND e.revision_before=c.signing_revision)) THEN 2
                         WHEN EXISTS (SELECT 1 FROM listing_signing_approval a WHERE a.listing_id=?) THEN 1
                         ELSE 0 END
                """, Integer.class, listing, listing, listing, listing);
        if (active == null || active == 2) return true;
        if (active == 0) return false;

        // 每一笔历史批准都须有同房、同单、同主位和修订的终止事实；不能只看最新一条。
        var end = jdbc.queryForObject("""
                SELECT CASE WHEN COUNT(*)=COUNT(r.signing_id) THEN MAX(COALESCE(t.terminated_ms,e.effected_ms)) END
                FROM listing_signing_approval a
                LEFT JOIN listing_transfer_termination t ON t.listing_id=a.listing_id AND t.approval_id=a.approval_id
                  AND t.signing_id=a.signing_id AND t.released_hold_id=a.hold_id
                  AND t.revision_before=a.revision_after AND t.revision_after=t.revision_before+1 AND t.terminated_ms>=a.approved_ms
                LEFT JOIN listing_transfer_void_effect e ON e.listing_id=a.listing_id AND e.approval_id=a.approval_id AND e.signing_id=a.signing_id
                  AND e.released_hold_id=a.hold_id AND e.revision_before=a.revision_after AND e.revision_after=e.revision_before+1
                  AND e.effected_ms>=a.approved_ms
                  AND EXISTS(SELECT 1 FROM listing_transfer_void_confirmation f JOIN listing_transfer_completion c ON c.completion_id=f.completion_id
                    JOIN listing_status_record v ON v.id=e.status_record_id AND v.listing_id=e.listing_id AND v.action='TRANSFER_VOID_OFFLINE'
                    AND v.to_status='OFFLINE' AND v.from_status IN ('ON_SALE','SOLD') AND v.operator_user_id=f.reviewer_user_id AND v.request_id=f.confirmation_id
                    WHERE f.confirmation_id=e.confirmation_id AND f.completion_id=e.completion_id AND c.listing_id=e.listing_id
                      AND c.signing_id=e.signing_id AND c.approval_id=e.approval_id AND c.hold_id=e.released_hold_id AND c.signing_revision=e.revision_before)
                LEFT JOIN listing_signing_registration r ON r.signing_id=a.signing_id AND r.initial_hold_id=a.hold_id
                  AND r.status='CANCELLED' AND r.registration_revision=COALESCE(t.revision_after,e.revision_after)
                WHERE a.listing_id=?
                """, Long.class, listing);
        if (end == null || end <= 0) return true;

        // 只认最后一次终止之后的本房正式复挂牌审核和对应上架流水，取消旧预约不会被撤销。
        return !Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM listing_application a
                  JOIN listing_application_review v ON a.application_id=v.application_id AND a.listing_id=v.listing_id
                    AND a.submitted_version=v.reviewed_submitted_version AND v.resulting_version=a.submitted_version+1
                  JOIN listing_status_record s ON s.id=v.status_record_id AND s.listing_id=v.listing_id
                    AND s.request_id=v.review_id AND s.operator_user_id=v.reviewer_user_id
                  WHERE a.listing_id=? AND a.type='RELIST' AND a.status='APPROVED'
                    AND v.decision='APPROVE' AND v.application_status='APPROVED' AND v.listing_status='ON_SALE'
                    AND s.action='LISTING_APPROVED' AND s.from_status='OFFLINE' AND s.to_status='ON_SALE'
                    AND v.decided_at>? AND v.resulting_version<=?)
                """, Boolean.class, listing, Timestamp.from(Instant.ofEpochMilli(end)), version));
    }
}
