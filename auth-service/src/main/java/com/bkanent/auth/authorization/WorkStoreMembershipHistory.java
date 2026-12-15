package com.bkanent.auth.authorization;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 只追加组织目录实际动作。映射未证、旧成员无起点：保持未知，不借当前映射复原。 */
final class WorkStoreMembershipHistory {
    private final JdbcTemplate jdbc;

    WorkStoreMembershipHistory(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    void open(long membershipId, long operator, String event, Instant at, String action) {
        requireDirectoryTransaction();
        // 映射在成员动作的同一写锁下取；未来安排记录预约事实，不宣称已经生效。
        jdbc.update("""
                INSERT INTO auth_work_store_membership_event
                  (membership_id,event_slot,action_code,user_id,company_id,store_org_id,store_business_id,
                   store_org_revision,valid_from,planned_until,event_at,operator_user_id,auth_event_id)
                SELECT m.id,'OPEN',?,m.user_id,c.id,o.id,o.store_business_id,o.revision,
                       m.valid_from,m.valid_until,?, ?, ?
                FROM auth_org_membership m JOIN auth_org_unit o ON o.id=m.org_id
                JOIN auth_org_unit c ON c.id=o.parent_id
                WHERE m.id=? AND m.status='ACTIVE' AND m.valid_from IS NOT NULL
                  AND o.org_type='STORE' AND o.status='ACTIVE' AND o.store_business_id>0
                  AND c.org_type='COMPANY' AND c.status='ACTIVE' AND c.parent_id IS NULL
                """, action, Timestamp.from(at), operator, event, membershipId);
    }

    void close(long membershipId, long operator, String event, Instant at, String action) {
        requireDirectoryTransaction();
        // 有效终止与从未生效的取消是不同事实；冻结原映射，绝不重查今日店号。
        jdbc.update("""
                INSERT INTO auth_work_store_membership_event
                  (membership_id,event_slot,action_code,user_id,company_id,store_org_id,store_business_id,
                   store_org_revision,valid_from,planned_until,event_at,operator_user_id,auth_event_id)
                SELECT membership_id,'CLOSE',?,user_id,company_id,store_org_id,store_business_id,
                       store_org_revision,valid_from,planned_until,?, ?, ?
                FROM auth_work_store_membership_event
                WHERE membership_id=? AND event_slot='OPEN'
                """, action, Timestamp.from(at), operator, event, membershipId);
    }

    private void requireDirectoryTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.hasResource(Objects.requireNonNull(jdbc.getDataSource()))) {
            throw new IllegalStateException("门店任职证据必须与实际目录动作同事务");
        }
    }
}
