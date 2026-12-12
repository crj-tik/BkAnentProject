package com.bkanent.marketing.campaign;

import static com.bkanent.marketing.campaign.PublicationHandoffQueueLedger.State;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;

/** 从真实双图终审和队列账源读取，不创建在售式准备计划。 */
public final class PublicationHandoffCaseGroupLedger {
    private static final int LIMIT = 500;
    private static final String SQL = """
            WITH decisions AS (
                SELECT f.decision_id,f.account_id,f.binding_version,f.owner_user_id,f.approved_ms,
                       c.draft_id,c.revision,c.group_id,c.group_hash,c.content_digest
                FROM marketing_trade_image_group_final_approval f
                JOIN marketing_trade_image_group_confirmation c ON c.confirmation_id=f.confirmation_id
                  AND c.actor_user_id=f.owner_user_id
                JOIN marketing_trade_image_group_evidence g ON g.group_id=c.group_id AND g.draft_id=c.draft_id
                  AND g.actor_user_id=c.actor_user_id AND g.revision=c.revision AND g.group_hash=c.group_hash
                WHERE f.owner_user_id=? AND f.reviewer_user_id<>f.owner_user_id
            )
            SELECT * FROM (
                SELECT f.*,NULL AS attempt_id,NULL AS receipt_id,NULL AS attempt_version,
                       NULL AS lease_expires_at,NULL AS attempt_hash,1 AS attempt_matches,'WAITING_RECHECK' AS work_state
                FROM decisions f
                JOIN marketing_department_channel ch ON ch.account_id=f.account_id
                  AND ch.binding_version=f.binding_version AND ch.active=1 AND ch.department_id=?
                JOIN marketing_trade_draft d ON d.draft_id=f.draft_id AND d.actor_user_id=f.owner_user_id
                  AND d.current_revision=f.revision AND d.marketing_use='COMPLETED_CASE'
                JOIN marketing_trade_draft_revision v ON v.draft_id=f.draft_id AND v.revision=f.revision
                  AND v.actor_user_id=f.owner_user_id AND v.content_digest=f.content_digest AND v.marketing_use='COMPLETED_CASE'
                WHERE NOT EXISTS (SELECT 1 FROM marketing_publication_delivery_attempt a
                      WHERE a.platform=? AND a.account_id=f.account_id AND a.content_id=f.draft_id)
                UNION ALL
                SELECT f.*,a.attempt_id,a.receipt_id,a.attempt_version,a.lease_expires_at,a.content_hash,
                       CASE WHEN f.owner_user_id=a.actor_user_id AND f.account_id=a.account_id
                             AND f.binding_version=a.binding_version AND f.draft_id=a.content_id
                             AND f.revision=a.content_revision THEN 1 ELSE 0 END,
                       CASE WHEN a.status='CLAIMED' AND a.lease_expires_at>CURRENT_TIMESTAMP(6)
                            THEN 'DISPATCH_IN_PROGRESS' ELSE 'QUEUE_OUTCOME_UNKNOWN' END
                FROM marketing_publication_delivery_attempt a
                JOIN decisions f ON f.decision_id=a.plan_id
                WHERE a.actor_user_id=? AND a.department_id=? AND a.platform=?
                  AND (a.status='CLAIMED' OR (a.status='OUTCOME_UNKNOWN' AND a.recorded_at IS NOT NULL))
            ) work
            ORDER BY account_id,draft_id,approved_ms,decision_id,attempt_id
            LIMIT ?
            """;

    private PublicationHandoffCaseGroupLedger() { }

    public static List<Item> read(JdbcTemplate jdbc, long actor, long department) {
        if (actor < 1 || department < 1) throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        String platform = VerifiedPublicationPort.Queue.LEDGER_PLATFORM;
        // 同语句读当前终审与原投递回执；占用按终审绑定，不从任务编号猜。
        var rows = jdbc.query(SQL, PublicationHandoffCaseGroupLedger::row,
                actor, department, platform, actor, department, platform, LIMIT + 1);
        if (rows.size() > LIMIT) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        var targets = new LinkedHashMap<PublicationHandoffQueueLedger.Target, List<Row>>();
        for (var row : rows) targets.computeIfAbsent(row.target(), ignored -> new ArrayList<>()).add(row);
        return targets.entrySet().stream().map(e -> group(e.getKey(), e.getValue())).toList();
    }

    private static Row row(ResultSet rs, int n) throws SQLException {
        String groupHash = HexFormat.of().formatHex(rs.getBytes("group_hash"));
        var target = new PublicationHandoffQueueLedger.Target(VerifiedPublicationPort.Queue.LEDGER_PLATFORM,
                rs.getLong("account_id"), rs.getString("draft_id"));
        var decision = new Decision(rs.getString("decision_id"), rs.getLong("binding_version"), rs.getLong("revision"),
                rs.getString("group_id"), groupHash, HexFormat.of().formatHex(rs.getBytes("content_digest")));
        String key = rs.getString("attempt_id");
        PublicationHandoffQueueLedger.Attempt attempt = null;
        if (key != null) {
            var lease = rs.getTimestamp("lease_expires_at");
            if (rs.getInt("attempt_matches") != 1 || !groupHash.equals(rs.getString("attempt_hash")) || lease == null) throw unavailable();
            attempt = new PublicationHandoffQueueLedger.Attempt(key, rs.getString("receipt_id"),
                    rs.getLong("attempt_version"), lease.toInstant());
        }
        return new Row(target, decision, State.valueOf(rs.getString("work_state")), attempt);
    }

    private static Item group(PublicationHandoffQueueLedger.Target target, List<Row> rows) {
        var first = rows.get(0);
        if (rows.stream().anyMatch(row -> row.attempt() != null) && rows.size() != 1) throw unavailable();
        return new Item(target, first.state(), rows.stream().map(Row::decision).toList(), first.attempt());
    }

    private static AuthzException unavailable() {
        return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }

    public record Item(PublicationHandoffQueueLedger.Target target, State state, List<Decision> decisions,
                       PublicationHandoffQueueLedger.Attempt attempt) { }
    public record Decision(String decisionId, long bindingVersion, long draftRevision, String groupId,
                           String groupHash, String contentDigest) { }
    private record Row(PublicationHandoffQueueLedger.Target target, Decision decision, State state,
                       PublicationHandoffQueueLedger.Attempt attempt) { }
}
