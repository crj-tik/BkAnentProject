package com.bkanent.listing.service;

import com.bkanent.common.rpc.AuthorizedNotificationPermit;
import com.bkanent.common.rpc.AuthorizedNotificationPermitSignature;
import com.bkanent.common.rpc.NotificationRpcService;
import com.bkanent.common.security.ServiceIdentityCrypto;
import org.apache.dubbo.config.annotation.DubboReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.security.PrivateKey;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;

import static com.bkanent.common.rpc.AuthorizedNotificationPermit.*;

/** 只处理审批事务留下的预约事实；不替代本人公告或对外通知。 */
@Component
@ConditionalOnProperty(name = "listing.appointment-cancellation-inbox.enabled", havingValue = "true")
public class ListingAppointmentNoticeDispatcher {
    private static final Logger LOG = LoggerFactory.getLogger(ListingAppointmentNoticeDispatcher.class);
    private static final int BATCH_SIZE = 10;
    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");
    private static final String SOURCE = """
            SELECT n.source_type,n.appointment_id,n.listing_id,n.approval_id,n.appointment_actor_user_id,n.broker_id,
                   n.planned_ms,n.cancelled_ms,n.cutoff_ms
            FROM listing_signing_appointment_cancellation n
            JOIN listing_info l ON l.id=n.listing_id AND l.deleted=0
            JOIN listing_signing_approval a ON a.approval_id=n.approval_id AND a.listing_id=n.listing_id
                AND a.approved_ms=n.cancelled_ms
            LEFT JOIN listing_viewing_appointment f ON n.source_type='FORMAL' AND f.appointment_id=n.appointment_id
                AND f.listing_id=n.listing_id AND f.actor_user_id=n.appointment_actor_user_id AND f.broker_id=n.broker_id
                AND f.planned_ms=n.planned_ms AND f.status='CANCELLED'
            LEFT JOIN listing_temporary_viewing_appointment t ON n.source_type='TEMPORARY' AND t.appointment_id=n.appointment_id
                AND t.listing_id=n.listing_id AND t.actor_user_id=n.appointment_actor_user_id AND t.broker_id=n.broker_id
                AND t.planned_ms=n.planned_ms AND t.status='CANCELLED'
            WHERE n.notice_status='PENDING' AND n.notice_receipt_id IS NULL
                AND (f.appointment_id IS NOT NULL OR t.appointment_id IS NOT NULL)
            """;

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final String keyId;
    private final PrivateKey key;
    private final Sender sender;
    private Event cursor;
    // 通知入参是 record，Hessian2 不能安全实例化；只给本引用选用收件端支持的 fastjson2。
    @DubboReference(check = false, init = false, timeout = 3000, retries = 0, parameters = {"serialization=fastjson2"})
    private NotificationRpcService notifications;

    @Autowired
    public ListingAppointmentNoticeDispatcher(JdbcTemplate jdbc,
            @Value("${listing.appointment-cancellation-inbox.key-id:listing-master-service-current}") String keyId,
            @Value("${listing.appointment-cancellation-inbox.private-key-file:}") String privateKeyFile) {
        this(jdbc, Clock.systemUTC(), keyId, load(privateKeyFile), null);
    }

    public ListingAppointmentNoticeDispatcher(JdbcTemplate jdbc, Clock clock, String keyId, PrivateKey key, Sender sender) {
        if (keyId == null || !keyId.matches("[A-Za-z0-9._-]{1,96}") || key == null) {
            throw new IllegalArgumentException("预约取消站内通知缺少专用签名配置");
        }
        this.jdbc = jdbc;
        this.clock = clock;
        this.keyId = keyId;
        this.key = key;
        this.sender = sender;
    }

    private static PrivateKey load(String path) {
        if (path == null || path.isBlank()) throw new IllegalArgumentException("预约取消站内通知缺少私钥文件");
        return ServiceIdentityCrypto.loadPrivateKey(Path.of(path));
    }

    @Scheduled(fixedDelayString = "${listing.appointment-cancellation-inbox.interval-ms:60000}")
    public synchronized void dispatchPending() {
        var rows = page();
        // 失败项留原键待下一轮，游标不停在被撤权的第一条导致其他经办人饥饿。
        cursor = rows.size() < BATCH_SIZE ? null : rows.get(rows.size() - 1);
        for (var event : rows) {
            try {
                deliver(event);
            } catch (RuntimeException failure) {
                LOG.debug("预约取消站内回执尚未核实，保留原待办：{}", failure.getClass().getSimpleName());
            }
        }
    }

    private List<Event> page() {
        String order = " ORDER BY n.cancelled_ms,n.source_type,n.appointment_id LIMIT ?";
        if (cursor == null) return jdbc.query(SOURCE + order, ListingAppointmentNoticeDispatcher::row, BATCH_SIZE);
        return jdbc.query(SOURCE + """
                AND (n.cancelled_ms>? OR (n.cancelled_ms=? AND (n.source_type>?
                    OR (n.source_type=? AND n.appointment_id>?))))
                """ + order, ListingAppointmentNoticeDispatcher::row, cursor.cancelled(), cursor.cancelled(),
                cursor.source(), cursor.source(), cursor.appointment(), BATCH_SIZE);
    }

    private void deliver(Event event) {
        var stillPending = jdbc.query(SOURCE + " AND n.source_type=? AND n.appointment_id=?",
                ListingAppointmentNoticeDispatcher::row, event.source(), event.appointment());
        if (!stillPending.equals(List.of(event)) || event.actor() <= 0 || event.broker() <= 0 || event.cancelled() <= 0
                || event.cutoff() != Instant.ofEpochMilli(event.cancelled()).atZone(BEIJING).toLocalDate().plusDays(1)
                        .atStartOfDay(BEIJING).toInstant().toEpochMilli()
                || event.planned() < event.cutoff()) return;
        String noticeKey = LISTING_APPOINTMENT_CANCEL_PREFIX + event.source() + ":" + event.appointment() + ":" + event.actor();
        long now = clock.instant().getEpochSecond();
        var permit = AuthorizedNotificationPermitSignature.sign(new AuthorizedNotificationPermit("listing-master-service", keyId,
                LISTING_APPOINTMENT_CANCEL_OPERATION, event.actor(), LISTING_APPOINTMENT_CANCEL_SCENE,
                LISTING_APPOINTMENT_CANCEL_TITLE, LISTING_APPOINTMENT_CANCEL_CONTENT, noticeKey, now, now + 30,
                AuthorizedNotificationPermitSignature.payloadHash(LISTING_APPOINTMENT_CANCEL_SCENE,
                        LISTING_APPOINTMENT_CANCEL_TITLE, LISTING_APPOINTMENT_CANCEL_CONTENT), null), key);
        // RPC 不持事务或房源锁；丢回执后重新签同一原键，收件箱按原键去重。
        Long receipt = sender != null ? sender.send(permit) : notifications.sendAuthorizedListingAppointmentCancellation(permit);
        if (receipt == null || receipt <= 0) return;
        jdbc.update("""
                UPDATE listing_signing_appointment_cancellation SET notice_status='DELIVERED',notice_receipt_id=?
                WHERE source_type=? AND appointment_id=? AND listing_id=? AND approval_id=?
                    AND appointment_actor_user_id=? AND broker_id=? AND planned_ms=? AND cancelled_ms=? AND cutoff_ms=?
                    AND notice_status='PENDING' AND notice_receipt_id IS NULL
                """, receipt, event.source(), event.appointment(), event.listing(), event.approval(), event.actor(),
                event.broker(), event.planned(), event.cancelled(), event.cutoff());
    }

    private static Event row(java.sql.ResultSet r, int unused) throws java.sql.SQLException {
        return new Event(r.getString(1), r.getString(2), r.getLong(3), r.getString(4), r.getLong(5), r.getLong(6),
                r.getLong(7), r.getLong(8), r.getLong(9));
    }

    @FunctionalInterface
    public interface Sender {
        Long send(AuthorizedNotificationPermit permit);
    }
    private record Event(String source, String appointment, long listing, String approval, long actor, long broker,
                         long planned, long cancelled, long cutoff) { }
}
