package com.bkanent.marketing.campaign;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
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
    private static final String FIRST_ATTEMPT = """
            AND NOT EXISTS (SELECT 1 FROM marketing_publication_resend_origin o WHERE o.task_id=w.task_id)
            AND NOT EXISTS (SELECT 1 FROM marketing_publication_delivery_attempt a
                WHERE a.content_id=r.content_id AND a.platform=r.platform AND a.account_id=r.account_id)
            """;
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
        AuthzRequestScope.requireOperation(PLAN_CONFIRM);
        var context = AuthzRequestScope.requireCurrent().context();
        if (context.departmentId() == null) throw denied();
        if (account < 1 || limit < 1 || limit > 50 || after == null
                || !after.isEmpty() && !after.matches("[A-Za-z0-9._:-]{1,128}")) {
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }
        var channel = channel(account);
        var rows = jdbc.query("""
                SELECT DISTINCT w.task_id,w.run_id,w.stage,w.expires_ms,w.frozen_state_json,
                       r.plan_id,r.plan_version,r.snapshot_hash,r.content_id,r.content_revision,r.content_hash,%s AS correction_id
                FROM marketing_publication_workflow w
                JOIN marketing_publication_plan_image_ref r ON r.task_id=w.task_id AND r.actor_user_id=w.actor_user_id
                    AND r.department_id=w.department_id
                %s
                WHERE w.actor_user_id=? AND w.department_id=? AND r.account_id=? AND r.binding_version=?
                  AND r.platform='XIAOHONGSHU' AND w.stage IN ('WAITING_CONFIRM','WAITING_LOGIN')
                  AND w.expires_ms>? AND w.task_id>?
                  %s
                  AND NOT EXISTS (SELECT 1 FROM marketing_publication_plan_image_ref x
                      WHERE x.task_id=r.task_id AND (x.actor_user_id<>r.actor_user_id OR x.department_id<>r.department_id
                        OR x.account_id<>r.account_id OR x.binding_version<>r.binding_version OR x.platform<>r.platform
                        OR x.plan_id<>r.plan_id OR x.plan_version<>r.plan_version OR x.snapshot_hash<>r.snapshot_hash
                        OR x.content_id<>r.content_id OR x.content_revision<>r.content_revision OR x.content_hash<>r.content_hash))
                ORDER BY w.task_id LIMIT ?
                """.formatted(resend ? "o.correction_id" : "NULL", resend ? RESEND_JOINS : "",
                resend ? RESEND_WAITING : FIRST_ATTEMPT), (rs, row) -> new Candidate(rs.getString(1), rs.getString(2), rs.getString(3), rs.getLong(4),
                rs.getString(5), rs.getString(6), rs.getLong(7), rs.getString(8), rs.getString(9), rs.getLong(10),
                rs.getString(11), rs.getString(12)), Long.parseLong(context.actorId()), context.departmentId(), account, channel.version(),
                System.currentTimeMillis(), after, limit + 1);
        var items = rows.stream().limit(limit).filter(row -> row.expiresMs() > System.currentTimeMillis())
                .map(row -> new Item(row.runId(), row.planId(), row.planVersion(), row.snapshotHash(), row.contentId(),
                        row.contentRevision(), Instant.ofEpochMilli(row.expiresMs()),
                        rightsStillMatch(channel, row) ? row.stage() : "RECHECK_REQUIRED", row.correctionId())).toList();
        if (!channel.equals(channel(account))) throw denied();
        AuthzRequestScope.requireOperation(PLAN_CONFIRM);
        return new Page(items, rows.size() > limit ? rows.get(limit - 1).taskId() : null);
    }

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
