package com.bkanent.listing.service;

import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.time.ZoneId;

/** 签约审批事务内的预约处分；这里只落耐久通知待办，不发送站外消息。 */
final class ListingSigningAppointmentDisposition {
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");
    private final JdbcTemplate jdbc;

    ListingSigningAppointmentDisposition(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    static long nextCutoff(Instant approvedAt){
        return approvedAt.atZone(BUSINESS_ZONE).toLocalDate().plusDays(1).atStartOfDay(BUSINESS_ZONE).toInstant().toEpochMilli();
    }
    void cancelFromNextBusinessDay(long listingId, String approvalId, Instant approvedAt) {
        long cutoff=nextCutoff(approvedAt);
        for (var source : ListingAppointmentLifecycleService.Source.values()) {
            cancel(source, listingId, approvalId, approvedAt.toEpochMilli(), cutoff);
        }
    }

    private void cancel(ListingAppointmentLifecycleService.Source source, long listingId, String approvalId,
                        long approvedMs, long cutoffMs) {
        // 与预约创建、手工取消共用房源锁；只处理本次审批当日之后仍有效的本房预约。
        int planned = jdbc.update("""
                INSERT INTO listing_signing_appointment_cancellation
                    (source_type,appointment_id,listing_id,approval_id,appointment_actor_user_id,broker_id,
                     planned_ms,cancelled_ms,cutoff_ms,notice_status)
                SELECT ?,appointment_id,listing_id,?,actor_user_id,broker_id,planned_ms,?,?,'PENDING'
                FROM %s
                WHERE listing_id=? AND status='SCHEDULED' AND planned_ms>=?
                """.formatted(source.table()), source.name(), approvalId, approvedMs, cutoffMs, listingId, cutoffMs);
        if (planned == 0) return;
        int cancelled = jdbc.update("""
                UPDATE %s SET status='CANCELLED'
                WHERE listing_id=? AND status='SCHEDULED' AND planned_ms>=?
                    AND appointment_id IN (SELECT appointment_id FROM listing_signing_appointment_cancellation
                        WHERE approval_id=? AND listing_id=? AND source_type=?)
                """.formatted(source.table()), listingId, cutoffMs, approvalId, listingId, source.name());
        if (cancelled != planned) {
            // 不让审批已通过而预约只取消一部分，整笔事务回滚。
            throw new IllegalStateException("签约预约处分记录和状态数量不一致");
        }
    }
}
