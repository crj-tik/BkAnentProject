package com.bkanent.marketing.campaign;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;

/** 内部交接账源；调用方必须先核对公司、部门、指派及在岗。 */
public final class PublicationHandoffQueueLedger {
    private static final int LIMIT = 500;
    private static final String SQL = """
            SELECT * FROM (
              SELECT DISTINCT r.platform,r.account_id,r.binding_version,r.content_id,r.content_revision,r.content_hash,
                     r.task_id,r.plan_id,r.plan_version,r.snapshot_hash,w.expires_ms,
                     NULL AS attempt_id,NULL AS receipt_id,NULL AS attempt_version,NULL AS lease_expires_at,
                     'WAITING_RECHECK' AS work_state
              FROM marketing_publication_workflow w
              JOIN marketing_publication_plan_image_ref r ON r.task_id=w.task_id
                  AND r.actor_user_id=w.actor_user_id AND r.department_id=w.department_id
              WHERE w.actor_user_id=? AND w.department_id=? AND r.platform=?
                  AND w.stage='WAITING_CONFIRM' AND w.expires_ms>?
                  AND NOT EXISTS (SELECT 1 FROM marketing_publication_resend_origin o WHERE o.task_id=w.task_id)
                  AND NOT EXISTS (SELECT 1 FROM marketing_publication_delivery_attempt a
                      WHERE a.content_id=r.content_id AND a.platform=r.platform AND a.account_id=r.account_id)
              UNION ALL
              SELECT a.platform,a.account_id,a.binding_version,a.content_id,a.content_revision,a.content_hash,
                     a.task_id,a.plan_id,a.plan_version,a.snapshot_hash,w.expires_ms,
                     a.attempt_id,a.receipt_id,a.attempt_version,a.lease_expires_at,
                     CASE WHEN a.status='CLAIMED' AND a.lease_expires_at>COALESCE(CAST(? AS DATETIME(6)),CURRENT_TIMESTAMP(6))
                          THEN 'DISPATCH_IN_PROGRESS' ELSE 'QUEUE_OUTCOME_UNKNOWN' END
              FROM marketing_publication_delivery_attempt a
              JOIN marketing_publication_workflow w ON w.task_id=a.task_id
                  AND w.actor_user_id=a.actor_user_id AND w.department_id=a.department_id
              WHERE a.actor_user_id=? AND a.department_id=? AND a.platform=?
                  AND (a.status='CLAIMED' OR (a.status='OUTCOME_UNKNOWN' AND a.recorded_at IS NOT NULL))
            ) work
            ORDER BY platform,account_id,content_id,task_id,attempt_id
            LIMIT ?
            """;

    private PublicationHandoffQueueLedger() { }

    public static List<Item> read(JdbcTemplate jdbc, long actor, long department, Instant now) {
        return read(jdbc, actor, department, now, null);
    }

    public static List<Item> read(JdbcTemplate jdbc, long actor, long department, Instant now, Instant leaseAt) {
        if (actor < 1 || department < 1) throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        var platform = VerifiedPublicationPort.Queue.LEDGER_PLATFORM;
        // 候选与占用必须在一条 SQL 中读取；先后查两页会把先前候选和稍后的占用重算为两项。
        var rows = jdbc.query(SQL, PublicationHandoffQueueLedger::row, actor, department, platform,
                now.toEpochMilli(), leaseAt == null ? null : Timestamp.from(leaseAt), actor, department, platform, LIMIT + 1);
        if (rows.size() > LIMIT) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        var groups = new LinkedHashMap<Target, List<Row>>();
        var candidateTasks = new HashSet<String>();
        for (var row : rows) {
            // 某计划冻结索引若把同一任务指向多个不同对象，整个切片必须复核。
            if (row.attempt() == null && !candidateTasks.add(row.plan().taskId())) throw unavailable();
            groups.computeIfAbsent(row.target(), ignored -> new ArrayList<>()).add(row);
        }
        return groups.entrySet().stream().map(e -> group(e.getKey(), e.getValue())).toList();
    }

    private static Row row(ResultSet rs, int n) throws SQLException {
        var target = new Target(rs.getString("platform"), rs.getLong("account_id"), rs.getString("content_id"));
        var plan = new Plan(rs.getString("task_id"), rs.getLong("binding_version"), rs.getString("plan_id"),
                rs.getLong("plan_version"), rs.getString("snapshot_hash"), rs.getLong("content_revision"),
                rs.getString("content_hash"), rs.getLong("expires_ms"));
        var message = rs.getString("attempt_id");
        var lease = rs.getTimestamp("lease_expires_at");
        var attempt = message == null ? null : new Attempt(message, rs.getString("receipt_id"),
                rs.getLong("attempt_version"), lease == null ? null : lease.toInstant());
        return new Row(target, plan, attempt, State.valueOf(rs.getString("work_state")));
    }

    private static Item group(Target target, List<Row> rows) {
        var first = rows.get(0);
        if (first.attempt() != null) {
            // 只认真实占用绑定的计划；同一目标若存在多个未结尝试须另行核对，不能随意择一。
            if (rows.size() != 1 || first.attempt().leaseUntil() == null) throw unavailable();
            return new Item(target, first.state(), List.of(first.plan()), first.attempt());
        }
        if (rows.stream().anyMatch(row -> row.attempt() != null)) throw unavailable();
        // 未代表原经办人复核当前用权与图版，所以候选一律需复核，且保留各自原版。
        return new Item(target, State.WAITING_RECHECK, rows.stream().map(Row::plan).toList(), null);
    }

    private static AuthzException unavailable() {
        return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }

    public enum State { WAITING_RECHECK, DISPATCH_IN_PROGRESS, QUEUE_OUTCOME_UNKNOWN }
    public record Target(String platform, long accountId, String contentId) { }
    public record Plan(String taskId, long bindingVersion, String planId, long planVersion, String snapshotHash,
                       long contentRevision, String contentHash, long expiresMs) { }
    public record Attempt(String messageKey, String receiptId, long version, Instant leaseUntil) { }
    public record Item(Target target, State state, List<Plan> plans, Attempt attempt) { }
    private record Row(Target target, Plan plan, Attempt attempt, State state) { }
}
