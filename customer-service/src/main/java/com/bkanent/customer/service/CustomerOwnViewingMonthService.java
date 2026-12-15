package com.bkanent.customer.service;

import com.bkanent.common.authz.AuthzRequestScope;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;

@Service
public class CustomerOwnViewingMonthService {
    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");
    private final JdbcTemplate jdbc;

    public CustomerOwnViewingMonthService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(readOnly = true)
    public Summary current() {
        AuthzRequestScope.requireOperation(CustomerActualViewingService.READ);
        AuthzRequestScope.requireOperation(CustomerTemporaryBuyerService.READ);
        return summarize(Instant.now(), AuthzRequestScope.actorId(), AuthzRequestScope.requireBrokerIdentity());
    }

    Summary summarize(Instant asOf, long actor, long broker) {
        var month = YearMonth.from(asOf.atZone(BEIJING));
        long first = month.atDay(1).atStartOfDay(BEIJING).toInstant().toEpochMilli();
        long next = month.plusMonths(1).atDay(1).atStartOfDay(BEIJING).toInstant().toEpochMilli();
        // 合档只记关联，直接聚合两个事实源，不从合档视图再取一份。反馈不参与事实、时间或分类。
        // 正式只认明确新枚举；临客早期虽有时序分类，但缺资格位，必须单列未判定。
        var totals = jdbc.queryForObject("""
                SELECT COUNT(DISTINCT CASE WHEN e.eligibility=1 AND e.source_rank=0 THEN e.trip_id END)
                     + COUNT(DISTINCT CASE WHEN e.eligibility=1 AND e.source_rank=1 THEN e.trip_id END),
                       COUNT(CASE WHEN e.eligibility=1 THEN 1 END),
                       COUNT(CASE WHEN e.eligibility=0 THEN 1 END),
                       COUNT(CASE WHEN e.eligibility IS NULL THEN 1 END)
                FROM (
                  SELECT t.trip_id,0 AS source_rank,CASE
                    WHEN i.time_basis IN ('ON_SALE_AT_CHECK','BEFORE_SIGNING_APPROVAL','SIGNING_APPROVAL_DAY')
                       AND i.anomaly_reason IS NULL THEN 1
                    WHEN i.time_basis='AFTER_SIGNING_APPROVAL_DAY_ANOMALY' AND i.anomaly_reason IS NOT NULL THEN 0
                    ELSE NULL END AS eligibility
                  FROM customer_actual_viewing_trip t
                  JOIN customer_actual_viewing_item i ON i.trip_id=t.trip_id
                  JOIN customer_profile p ON p.id=t.buyer_id AND p.deleted=0 AND p.profile_type='CUSTOMER'
                       AND p.broker_id=t.broker_id AND (p.owner_user_id=t.owner_user_id OR p.owner_user_id IS NULL)
                  WHERE t.owner_user_id=? AND t.broker_id=? AND i.occurred_ms>=? AND i.occurred_ms<?
                  UNION ALL
                  SELECT t.trip_id,1,CASE
                    WHEN i.business_count_eligible=1
                       AND i.time_basis IN ('ON_SALE_AT_CHECK','BEFORE_SIGNING_APPROVAL','SIGNING_APPROVAL_DAY')
                       AND i.anomaly_reason IS NULL THEN 1
                    WHEN i.business_count_eligible=0 AND i.time_basis='AFTER_SIGNING_APPROVAL_DAY_ANOMALY'
                       AND i.anomaly_reason IS NOT NULL THEN 0
                    ELSE NULL END
                  FROM customer_temporary_actual_viewing_trip t
                  JOIN customer_temporary_actual_viewing_item i ON i.trip_id=t.trip_id
                  JOIN customer_temporary_buyer_owner o ON o.buyer_ref=t.temporary_buyer_ref
                       AND o.owner_user_id=t.owner_user_id AND o.broker_id=t.broker_id
                  WHERE t.owner_user_id=? AND t.broker_id=? AND i.occurred_ms>=? AND i.occurred_ms<?
                ) e
                """, (r, n) -> new Summary(month.toString(), asOf, r.getLong(1), r.getLong(2), r.getLong(3), r.getLong(4)),
                actor, broker, first, next, actor, broker, first, next);
        return java.util.Objects.requireNonNull(totals);
    }

    public record Summary(String businessMonth, Instant calculatedAt, long eligibleTrips, long eligibleListings,
                          long anomalyListings, long unclassifiedListings) {}
}
