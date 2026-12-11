package com.bkanent.marketing.campaign;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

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
