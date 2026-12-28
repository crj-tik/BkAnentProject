package com.bkanent.listing.service;

import org.springframework.jdbc.core.JdbcTemplate;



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

        // 与实看共享原周期与真实复挂牌证据；预约只允许当下恢复完成，不因历史日期分类放开。
        try {
            return !ListingViewingSaleCycles.allRestored(ListingViewingSaleCycles.read(jdbc,listing,version));
        }catch(com.bkanent.common.rag.RagException invalidSource){
            return true;
        }
    }
}
