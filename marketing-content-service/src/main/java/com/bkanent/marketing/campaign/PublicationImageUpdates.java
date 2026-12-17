package com.bkanent.marketing.campaign;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Collections;
import java.util.stream.Collectors;

import static com.bkanent.marketing.campaign.CampaignAuthorizationService.PLAN_CONFIRM;

/** Follow-up is a reference to an unserved target, never a new approval or permission to send. */
@Service
public class PublicationImageUpdates {
    private static final String PROJECT = """
            SELECT r.task_id,r.content_id,r.content_revision,r.content_hash,r.platform,r.account_id,r.image_uuid,
                   r.image_revision,p.image_revision,r.binding_version,p.image_hash FROM
            """;
    private static final String ELIGIBLE = """
            JOIN marketing_draft_image_publication p ON p.image_uuid=r.image_uuid AND p.image_revision>r.image_revision
            JOIN marketing_publication_image_upgrade u ON u.image_uuid=p.image_uuid AND u.image_revision=p.image_revision
                AND u.image_hash=p.image_hash
            JOIN marketing_department_channel_grant g ON g.account_id=r.account_id AND g.actor_user_id=r.actor_user_id
                AND g.binding_version=r.binding_version AND g.operation='PUBLISH' AND g.active=1
            JOIN marketing_department_channel c ON c.account_id=r.account_id AND c.binding_version=r.binding_version
                AND c.department_id=r.department_id AND c.active=1
            JOIN marketing_campaign_account a ON a.id=r.account_id AND a.platform='XIAOHONGSHU'
                AND r.platform IN ('XIAOHONGSHU','PUBLICATION_MQ')
                AND a.external_account_ref=c.external_user_id AND a.active=1 AND a.data_mode='REAL'
            WHERE r.actor_user_id=? AND r.department_id=? AND NOT EXISTS (
                SELECT 1 FROM marketing_publication_delivery_attempt t
                WHERE t.content_id=r.content_id AND t.platform IN ('XIAOHONGSHU','PUBLICATION_MQ')
                  AND t.account_id=r.account_id
            ) AND NOT EXISTS (
                SELECT 1 FROM marketing_publication_plan_image_ref newer
                JOIN marketing_publication_workflow w ON w.task_id=newer.task_id
                WHERE newer.content_id=r.content_id AND newer.platform=r.platform AND newer.account_id=r.account_id
                  AND newer.actor_user_id=r.actor_user_id AND newer.department_id=r.department_id
                  AND newer.binding_version=r.binding_version AND newer.image_uuid=r.image_uuid
                  AND newer.image_revision=p.image_revision AND newer.image_hash=p.image_hash
                  AND w.stage IN ('WAITING_CONFIRM','WAITING_LOGIN') AND w.expires_ms>?
            )
            """;
    // 在同一经办人、账号、绑定及模式内，只能续较新稿版的冻结计划，旧计划与回执不改写。
    private static final String LATEST_REVISION = """
            AND NOT EXISTS (
                SELECT 1 FROM marketing_publication_plan_image_ref newer
                WHERE newer.content_id=r.content_id AND newer.platform=r.platform AND newer.account_id=r.account_id
                  AND newer.actor_user_id=r.actor_user_id AND newer.department_id=r.department_id
                  AND newer.binding_version=r.binding_version AND newer.content_revision>r.content_revision
            )
            """;
    // 同一已审批稿被重复冻结时固定保留一个任务；按任务而非图片去重，保留该任务的全部升版图片。
    private static final String ONE_INDEXED_TASK = """
            AND NOT EXISTS (
                SELECT 1 FROM marketing_publication_plan_image_ref same
                WHERE same.content_id=r.content_id AND same.platform=r.platform AND same.account_id=r.account_id
                  AND same.actor_user_id=r.actor_user_id AND same.department_id=r.department_id
                  AND same.binding_version=r.binding_version AND same.content_revision=r.content_revision
                  AND same.content_hash=r.content_hash AND same.task_id<r.task_id
            )
            """;
    private static final String OPEN = PROJECT + "marketing_publication_plan_image_ref r "
            + ELIGIBLE + LATEST_REVISION + ONE_INDEXED_TASK;
    private static final int LIST_LIMIT = 100;
    private static final int PAGE_LIMIT = 50;
    private static final int INDEXED_BUDGET = 64;
    private static final int LEGACY_BUDGET = 16;
    private final JdbcTemplate jdbc;
    private final PublicationImageUpdateSource legacy;

    public PublicationImageUpdates(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.legacy = new PublicationImageUpdateSource(jdbc);
    }

    public List<Item> forCurrentPublisher() {
        AuthzRequestScope.requireOperation(PLAN_CONFIRM);
        var context = AuthzRequestScope.requireCurrent().context();
        if (context.departmentId() == null) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        var result = forPublisher(AuthzRequestScope.actorId(), context.departmentId());
        AuthzRequestScope.requireOperation(PLAN_CONFIRM);
        return result.stream().map(Source::item).toList();
    }

    public Page forCurrentPublisherPage(int limit, String after) {
        AuthzRequestScope.requireOperation(PLAN_CONFIRM);
        var context = AuthzRequestScope.requireCurrent().context();
        if (context.departmentId() == null) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        if (limit < 1 || limit > PAGE_LIMIT) throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        var scope = new PublicationImageUpdateCursor.Scope(AuthzRequestScope.actorId(), context.departmentId(),
                context.permissionRevision(), context.credentialEpoch(), limit);
        var start = PublicationImageUpdateCursor.read(after, scope);
        var page = scanPage(scope, start, System.currentTimeMillis());
        AuthzRequestScope.requireOperation(PLAN_CONFIRM);
        return page;
    }

    private Page scanPage(PublicationImageUpdateCursor.Scope scope, PublicationImageUpdateCursor.Position start, long now) {
        var items = new ArrayList<Item>(scope.limit());
        if (start.phase() == PublicationImageUpdateCursor.Phase.INDEXED) {
            // 索引流水独立于 workflow 保留期；没有 workflow 原行的已索引计划也继续按原条件核验。
            var keys = jdbc.query("""
                    SELECT task_id,image_uuid FROM marketing_publication_plan_image_ref
                    WHERE actor_user_id=? AND department_id=? AND (task_id>? OR (task_id=? AND image_uuid>?))
                    ORDER BY task_id,image_uuid LIMIT ?
                    """, (rs, row) -> new IndexedKey(rs.getString(1), rs.getString(2)), scope.actor(), scope.department(),
                    start.task(), start.task(), start.image(), INDEXED_BUDGET + 1);
            var batch = keys.subList(0, Math.min(INDEXED_BUDGET, keys.size()));
            if (!batch.isEmpty()) {
                var params = new ArrayList<Object>();
                Collections.addAll(params, scope.actor(), scope.department(), now);
                for (var key : batch) Collections.addAll(params, key.task(), key.image());
                var eligible = rows(OPEN + " AND (r.task_id,r.image_uuid) IN ("
                                + String.join(",", Collections.nCopies(batch.size(), "(?,?)")) + ")", params.toArray())
                        .stream().map(Source::item).collect(Collectors.toMap(
                                item -> new IndexedKey(item.taskId(), item.imageUuid()), item -> item));
                for (int i = 0; i < batch.size(); i++) {
                    var key = batch.get(i);
                    var item = eligible.get(key);
                    if (item != null) items.add(item);
                    if (items.size() == scope.limit()) {
                        var next = i + 1 < keys.size() ? key.position() : PublicationImageUpdateCursor.LEGACY_START;
                        return page(items, scope, next);
                    }
                }
                // 即使这批一个可见项也没有，仍按最后一个已核索引位置继续，不跳过后面的候选。
                if (keys.size() > INDEXED_BUDGET) return page(items, scope, batch.get(batch.size() - 1).position());
            }
            start = PublicationImageUpdateCursor.LEGACY_START;
        }
        return scanLegacy(scope, start, now, items);
    }

    private Page scanLegacy(PublicationImageUpdateCursor.Scope scope, PublicationImageUpdateCursor.Position start,
                            long now, ArrayList<Item> items) {
        var plans = legacy.legacyPage(scope.actor(), scope.department(), start.task(), !start.image().isEmpty(), LEGACY_BUDGET + 1);
        var consumed = start;
        for (int i = 0; i < Math.min(LEGACY_BUDGET, plans.size()); i++) {
            var plan = plans.get(i);
            var sources = (plan.state() == null ? List.<Source>of() : legacyRows(plan, scope.actor(), scope.department(), now))
                    .stream().map(Source::item)
                    .filter(item -> !start.task().equals(plan.taskId()) || item.imageUuid().compareTo(start.image()) > 0)
                    .toList();
            for (int j = 0; j < sources.size(); j++) {
                var item = sources.get(j);
                items.add(item);
                if (items.size() == scope.limit()) {
                    // 停在半个任务时只跳过已返回的图片；办完全部图片后再越过整个任务。
                    var next = j + 1 < sources.size() ? legacyPosition(plan.taskId(), item.imageUuid())
                            : i + 1 < plans.size() ? legacyPosition(plan.taskId(), "") : null;
                    return page(items, scope, next);
                }
            }
            consumed = legacyPosition(plan.taskId(), "");
        }
        return page(items, scope, plans.size() > LEGACY_BUDGET ? consumed : null);
    }

    private static PublicationImageUpdateCursor.Position legacyPosition(String task, String image) {
        return new PublicationImageUpdateCursor.Position(PublicationImageUpdateCursor.Phase.LEGACY, task, image);
    }

    private static Page page(List<Item> items, PublicationImageUpdateCursor.Scope scope, PublicationImageUpdateCursor.Position next) {
        return new Page(List.copyOf(items), next == null ? null : PublicationImageUpdateCursor.write(next, scope));
    }

    private record IndexedKey(String task, String image) {
        PublicationImageUpdateCursor.Position position() {
            return new PublicationImageUpdateCursor.Position(PublicationImageUpdateCursor.Phase.INDEXED, task, image);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Page(List<Item> items, String nextCursor) { }

    private List<Source> forPublisher(long actor, long department) {
        long now = System.currentTimeMillis();
        var result = new ArrayList<>(rows(OPEN + " ORDER BY r.task_id,r.image_uuid LIMIT " + LIST_LIMIT,
                actor, department, now));
        // New plans retain their existing ordering and take priority if the Studio limit is reached.
        if (result.size() < LIST_LIMIT) {
            for (var plan : legacy.legacyPlans(actor, department, null)) {
                var sources = legacyRows(plan, actor, department, now);
                result.addAll(sources.subList(0, Math.min(sources.size(), LIST_LIMIT - result.size())));
                if (result.size() >= LIST_LIMIT) break;
            }
        }
        return result;
    }

    List<Source> forPreparation(String taskId, long actor, long department, JsonNode draft) {
        long now = System.currentTimeMillis();
        var sources = rows(OPEN + " AND r.task_id=? ORDER BY r.image_uuid", actor, department, now, taskId);
        if (sources.isEmpty() && taskId != null) {
            sources = legacy.legacyPlans(actor, department, taskId).stream()
                    .flatMap(plan -> legacyRows(plan, actor, department, now).stream()).toList();
        }
        if (sources.isEmpty() || sources.stream().map(Source::item).anyMatch(item ->
                !item.contentId().equals(draft.path("contentId").textValue())
                        || draft.path("revision").longValue() <= item.contentRevision())) {
            throw CampaignDomainException.forbidden("the target is not eligible for a new version plan");
        }
        return sources;
    }

    private List<Source> legacyRows(PublicationImageUpdateSource.LegacyPlan plan, long actor, long department, long now) {
        var target = legacy.legacyTarget(plan, department);
        if (target == null) return List.of();
        return target.images().stream().sorted(Comparator.comparing(PublicationImageUpdateSource.LegacyImage::uuid))
                .flatMap(image -> rows(PROJECT + """
                        (SELECT w.task_id,w.actor_user_id,w.department_id,CAST(? AS CHAR(40)) AS content_id,
                                CAST(? AS SIGNED) AS content_revision,CAST(? AS CHAR(64)) AS content_hash,
                                'XIAOHONGSHU' AS platform,CAST(? AS SIGNED) AS account_id,CAST(? AS SIGNED) AS binding_version,
                                CAST(? AS CHAR(36)) AS image_uuid,CAST(? AS SIGNED) AS image_revision
                         FROM marketing_publication_workflow w
                         WHERE w.task_id=? AND w.frozen_state_json=? AND w.expires_ms=? AND
                        """ + PublicationImageUpdateSource.LEGACY_WORKFLOW + ") r " + ELIGIBLE + LATEST_REVISION,
                        target.contentId(), target.contentRevision(), target.contentHash(), target.accountId(), target.bindingVersion(),
                        image.uuid(), image.revision(), plan.taskId(), plan.state(), plan.expiresMs(), actor, department, now).stream())
                .toList();
    }

    private List<Source> rows(String statement, Object... params) {
        // 对外仍使用同一部门账号目标；内部区分入队和直发，任一模式已有尝试都不能从这里补投。
        return jdbc.query(statement, (rs, row) -> new Source(new Item(rs.getString(1), rs.getString(2),
                rs.getLong(3), rs.getString(4), "XIAOHONGSHU", Long.toString(rs.getLong(6)), rs.getString(7),
                rs.getLong(8), rs.getLong(9)), rs.getLong(10), rs.getString(11),
                VerifiedPublicationPort.Queue.LEDGER_PLATFORM.equals(rs.getString(5))), params);
    }

    record Source(Item item, long bindingVersion, String currentImageHash, boolean mq) { }
    public record Item(String taskId, String contentId, long contentRevision, String contentHash, String platform,
                       String accountId, String imageUuid, long imageVersion, long currentImageVersion) { }
}
