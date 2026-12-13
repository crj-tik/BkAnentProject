package com.bkanent.marketing.campaign;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static com.bkanent.marketing.campaign.CampaignAuthorizationService.PLAN_CONFIRM;
import static com.bkanent.marketing.campaign.DepartmentPublicationAuthority.Operation.PUBLISH;

/** Inventory only: it does not invoke the publication port or extend a confirmation. */
@Service
public class PublicationWaitingQuery {
    private static final String NO_PRIOR_ATTEMPT = """
            AND NOT EXISTS (SELECT 1 FROM marketing_publication_delivery_attempt a
                WHERE a.content_id=r.content_id AND a.platform=r.platform AND a.account_id=r.account_id)
            """;
    private static final String FIRST_ATTEMPT = """
            AND NOT EXISTS (SELECT 1 FROM marketing_publication_resend_origin o WHERE o.task_id=w.task_id)
            """ + NO_PRIOR_ATTEMPT;
    private static final String RESEND_JOINS = """
            JOIN marketing_publication_resend_origin o ON o.task_id=w.task_id
            JOIN marketing_publication_delivery_correction c ON c.correction_id=o.correction_id
                AND c.decision='NOT_PUBLISHED'
            JOIN marketing_publication_delivery_attempt a ON a.attempt_id=c.attempt_id
                AND a.attempt_version=c.attempt_version AND a.status=c.previous_status
                AND a.recorded_at IS NOT NULL AND a.actor_user_id=w.actor_user_id
                AND a.department_id=w.department_id AND a.content_id=r.content_id
                AND a.platform=r.platform AND a.account_id=r.account_id AND a.binding_version=r.binding_version
            """;
    // Match the linked-resend delivery guard across all revisions/bindings, before cursor pagination.
    private static final String RESEND_WAITING = """
            AND NOT EXISTS (SELECT 1 FROM marketing_publication_delivery_resend d WHERE d.correction_id=c.correction_id)
            AND NOT EXISTS (
                SELECT 1 FROM marketing_publication_delivery_attempt h
                WHERE h.content_id=r.content_id AND h.platform=r.platform AND h.account_id=r.account_id
                AND (NOT EXISTS (SELECT 1 FROM marketing_publication_delivery_correction hc
                    WHERE hc.attempt_id=h.attempt_id AND hc.attempt_version=h.attempt_version
                      AND hc.previous_status=h.status AND hc.decision='NOT_PUBLISHED')
                OR EXISTS (SELECT 1 FROM marketing_publication_delivery_verification v
                    WHERE v.attempt_id=h.attempt_id AND v.attempt_version=h.attempt_version AND v.previous_status=h.status))
            )
            """;

    private final JdbcTemplate jdbc;
    private final DepartmentPublicationAuthority authority;
    private final ObjectMapper json;

    PublicationWaitingQuery(JdbcTemplate jdbc, DepartmentPublicationAuthority authority, ObjectMapper json) {
        this.jdbc = jdbc;
        this.authority = authority;
        this.json = json;
    }

    public Page forAccount(long account, String after, int limit) {
        return waiting(account, after, limit, false);
    }

    public Page forResendAccount(long account, String after, int limit) {
        return waiting(account, after, limit, true);
    }

    private Page waiting(long account, String after, int limit, boolean resend) {
        var scope = scope(account, after, limit);
        var rows = candidates(scope, after, limit, resend ? Selection.RESEND : Selection.FIRST);
        var items = rows.stream().limit(limit).filter(row -> row.expiresMs() > System.currentTimeMillis())
                .map(row -> new Item(row.runId(), row.planId(), row.planVersion(), row.snapshotHash(), row.contentId(),
                        row.contentRevision(), Instant.ofEpochMilli(row.expiresMs()),
                        rightsStillMatch(scope.channel(), row) ? row.stage() : "RECHECK_REQUIRED", row.correctionId())).toList();
        recheck(scope);
        return new Page(items, rows.size() > limit ? rows.get(limit - 1).taskId() : null);
    }

    public Inventory inventory(long account, String after, int limit) {
        var scope = scope(account, after, limit);
        try {
            // 首次与重发分支互斥，同一条语句按任务号排序后分页，不合并旧点击或尝试。
            var rows = candidates(scope, after, limit, Selection.BOTH);
            var items = rows.stream().limit(limit).filter(row -> row.expiresMs() > System.currentTimeMillis())
                    .map(row -> new InventoryItem(row.taskId(), row.planId(), row.planVersion(), row.contentId(), row.contentRevision(),
                            row.correctionId() == null ? "FIRST_PUBLICATION" : "LINKED_RESEND",
                            rightsStillMatch(scope.channel(), row) ? row.stage() : "RECHECK_REQUIRED")).toList();
            recheck(scope);
            return new Inventory("OWNED_CURRENT_CHANNEL_WAITING_PLANS", items,
                    rows.size() > limit ? rows.get(limit - 1).taskId() : null);
        } catch (DataAccessException unavailable) {
            // 台账不可读不是没有待办；不回未经授权筛选或只读到一半的结果。
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    QueueInventory queueInventory(long account, String after, int limit) {
        var scope = scope(account, after, limit);
        try {
            // MQ 只有待本人确认；任何已占用的同目标记录均不回到清单，包括结果未知和失败。
            var rows = candidates(scope, after, limit, Selection.QUEUE_FIRST);
            var items = rows.stream().limit(limit).filter(row -> row.expiresMs() > System.currentTimeMillis())
                    .map(row -> new QueueItem(row.taskId(), row.planId(), row.planVersion(), row.snapshotHash(),
                            row.contentId(), row.contentRevision(), Instant.ofEpochMilli(row.expiresMs()),
                            queuePlanMatches(scope, row) && rightsStillMatch(scope.channel(), row)
                                    ? "WAITING_CONFIRM" : "RECHECK_REQUIRED")).toList();
            recheck(scope);
            return new QueueInventory(items, rows.size() > limit ? rows.get(limit - 1).taskId() : null);
        } catch (DataAccessException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    private boolean queuePlanMatches(InventoryScope scope, Candidate row) {
        return frozenQueuePlanMatches(json, row.frozen(), scope.department(), scope.channel().accountId(),
                scope.channel().version(), row.planId(), row.planVersion(), row.snapshotHash(),
                row.contentId(), row.contentRevision(), row.contentHash());
    }

    static boolean frozenQueuePlanMatches(ObjectMapper json, String raw, long department, long account, long binding,
            String planId, long planVersion, String snapshotHash, String content, long revision, String contentHash) {
        if (raw == null) return false;
        try {
            var stored = json.readTree(raw);
            if (stored == null || !stored.isObject()) return false;
            var plan = stored.at("/view/ref");
            var draft = stored.at("/view/approvedDraft/draft/ref");
            var target = stored.at("/view/target");
            // 索引不能替代原计划；队列标记、部门账号、稿版和计划版须来自同一份冻结记录。
            return "ROCKETMQ".equals(stored.at("/view/deliveryMode").textValue()) && !stored.has("correction")
                    && stored.path("bindingVersion").asLong(0) == binding
                    && Long.toString(account).equals(target.path("accountId").textValue())
                    && Long.toString(department).equals(target.path("departmentId").textValue())
                    && planId.equals(plan.path("planId").textValue())
                    && planVersion == plan.path("planVersion").asLong(0)
                    && snapshotHash.equals(plan.path("snapshotHash").textValue())
                    && content.equals(draft.path("contentId").textValue())
                    && revision == draft.path("revision").asLong(0)
                    && contentHash.equals(draft.path("contentHash").textValue());
        } catch (JsonProcessingException malformed) {
            return false;
        }
    }

    record QueueInventory(List<QueueItem> items, String nextAfter) { }
    record QueueItem(String taskId, String planId, long planVersion, String snapshotHash, String contentId,
                     long contentRevision, Instant expiresAt, String status) { }

    private enum Selection { FIRST, RESEND, BOTH, QUEUE_FIRST }

    private List<Candidate> candidates(InventoryScope scope, String after, int limit, Selection selection) {
        long now = System.currentTimeMillis();
        var args = new ArrayList<>();
        String selected = switch (selection) {
            case FIRST -> candidateSql(scope, after, now, false, false, args);
            case QUEUE_FIRST -> candidateSql(scope, after, now, false, true, args);
            case RESEND -> candidateSql(scope, after, now, true, false, args);
            case BOTH -> candidateSql(scope, after, now, false, false, args) + "\nUNION ALL\n"
                    + candidateSql(scope, after, now, true, false, args);
        };
        args.add(limit + 1);
        return jdbc.query("SELECT * FROM (" + selected + ") current_plans ORDER BY task_id LIMIT ?",
                (rs, row) -> new Candidate(rs.getString(1), rs.getString(2), rs.getString(3), rs.getLong(4), rs.getString(5),
                        rs.getString(6), rs.getLong(7), rs.getString(8), rs.getString(9), rs.getLong(10), rs.getString(11),
                        rs.getString(12)), args.toArray());
    }

    private static String candidateSql(InventoryScope scope, String after, long now, boolean resend, boolean queue, List<Object> args) {
        String platform = queue ? VerifiedPublicationPort.Queue.LEDGER_PLATFORM : "XIAOHONGSHU";
        args.addAll(List.of(scope.actor(), scope.department(), scope.channel().accountId(), scope.channel().version(),
                platform, now, after));
        return """
                SELECT DISTINCT w.task_id,w.run_id,w.stage,w.expires_ms,w.frozen_state_json,
                       r.plan_id,r.plan_version,r.snapshot_hash,r.content_id,r.content_revision,r.content_hash,%s AS correction_id
                FROM marketing_publication_workflow w
                JOIN marketing_publication_plan_image_ref r ON r.task_id=w.task_id AND r.actor_user_id=w.actor_user_id
                    AND r.department_id=w.department_id
                %s
                WHERE w.actor_user_id=? AND w.department_id=? AND r.account_id=? AND r.binding_version=?
                  AND r.platform=? AND %s
                  AND w.expires_ms>? AND w.task_id>?
                  %s
                  AND NOT EXISTS (SELECT 1 FROM marketing_publication_plan_image_ref x
                      WHERE x.task_id=r.task_id AND (x.actor_user_id<>r.actor_user_id OR x.department_id<>r.department_id
                        OR x.account_id<>r.account_id OR x.binding_version<>r.binding_version OR x.platform<>r.platform
                        OR x.plan_id<>r.plan_id OR x.plan_version<>r.plan_version OR x.snapshot_hash<>r.snapshot_hash
                        OR x.content_id<>r.content_id OR x.content_revision<>r.content_revision OR x.content_hash<>r.content_hash))
                """.formatted(resend ? "o.correction_id" : "NULL", resend ? RESEND_JOINS : "",
                        queue ? "w.stage='WAITING_CONFIRM'" : "w.stage IN ('WAITING_CONFIRM','WAITING_LOGIN')",
                        resend ? RESEND_WAITING : (queue ? NO_PRIOR_ATTEMPT : FIRST_ATTEMPT));
    }

    private InventoryScope scope(long account, String after, int limit) {
        AuthzRequestScope.requireOperation(PLAN_CONFIRM);
        var context = AuthzRequestScope.requireCurrent().context();
        if (context.departmentId() == null) throw denied();
        if (account < 1 || limit < 1 || limit > 50 || after == null
                || !after.isEmpty() && !after.matches("[A-Za-z0-9._:-]{1,128}")) {
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }
        return new InventoryScope(Long.parseLong(context.actorId()), context.departmentId(), channel(account));
    }

    private void recheck(InventoryScope scope) {
        AuthzRequestScope.requireOperation(PLAN_CONFIRM);
        var current = AuthzRequestScope.requireCurrent().context();
        if (!Long.toString(scope.actor()).equals(current.actorId()) || !Long.valueOf(scope.department()).equals(current.departmentId())
                || !scope.channel().equals(channel(scope.channel().accountId()))) throw denied();
    }

    private record InventoryScope(long actor, long department, DepartmentPublicationAuthority.Channel channel) { }

    public record InventoryItem(String taskId, String planId, long planVersion, String contentId, long contentRevision,
                                String kind, String status) { }
    public record Inventory(String scope, List<InventoryItem> items,
            @JsonInclude(JsonInclude.Include.NON_NULL) String nextAfter) { }

    private boolean rightsStillMatch(DepartmentPublicationAuthority.Channel channel, Candidate row) {
        // Marketing's own frozen right IDs are authoritative; a new covering right does not revive an old confirmation.
        if (row.frozen() == null) return false;
        try {
            var expected = json.readTree(row.frozen()).path("rightIds");
            if (!expected.isArray() || expected.isEmpty() || expected.size() > 9
                    || expected.valueStream().anyMatch(id -> !id.isTextual())) return false;
            var images = jdbc.query("""
                    SELECT r.image_uuid,r.image_revision,r.image_hash FROM marketing_publication_plan_image_ref r
                    JOIN marketing_draft_image_publication p ON p.image_uuid=r.image_uuid
                         AND p.image_revision=r.image_revision AND p.image_hash=r.image_hash
                    WHERE r.task_id=? AND r.snapshot_hash=? ORDER BY r.image_uuid LIMIT 10
                    """, (rs, n) -> new DepartmentPublicationAuthority.Use(row.contentId(), row.contentRevision(),
                    row.contentHash(), rs.getString(1), rs.getLong(2), rs.getString(3), "SALES_PROMOTION"),
                    row.taskId(), row.snapshotHash());
            if (images.size() != expected.size()) return false;
            var rights = new ArrayList<String>();
            for (var image : images) rights.add(authority.requireRight(channel, image));
            rights.sort(String::compareTo);
            return expected.equals(json.valueToTree(rights));
        } catch (JsonProcessingException | CampaignDomainException unavailable) {
            return false;
        }
    }

    private DepartmentPublicationAuthority.Channel channel(long account) {
        try {
            return authority.require(account, PUBLISH);
        } catch (CampaignDomainException unavailable) {
            throw denied();
        }
    }

    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }

    private record Candidate(String taskId, String runId, String stage, long expiresMs, String frozen, String planId,
                             long planVersion, String snapshotHash, String contentId, long contentRevision, String contentHash,
                             String correctionId) { }
    public record Item(String runId, String planId, long planVersion, String snapshotHash, String contentId,
                       long contentRevision, Instant expiresAt, String status,
                       @JsonInclude(JsonInclude.Include.NON_NULL) String correctionId) { }
    public record Page(List<Item> items, String nextAfter) { }
}
