package com.bkanent.marketing.campaign;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.marketing.campaign.PublicationHandoffQueueLedger.Target;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

/** 在售图片失权只回原入队证据，不检查当前图库或外部页面。 */
public final class PublicationHandoffListingQueueLossLedger {
    private static final int LIMIT = 500;
    private static final int MAX_IMAGES = 9;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String TARGETS = """
            SELECT d.*,w.frozen_state_json,a.platform AS channel_platform,a.data_mode,a.external_account_ref,ch.external_user_id
            FROM marketing_publication_delivery_attempt d
            LEFT JOIN marketing_publication_workflow w ON w.task_id=d.task_id
              AND w.actor_user_id=d.actor_user_id AND w.department_id=d.department_id
            LEFT JOIN marketing_department_channel ch ON ch.account_id=d.account_id AND ch.department_id=d.department_id
              AND ch.binding_version=d.binding_version AND ch.active=1
            LEFT JOIN marketing_campaign_account a ON a.id=ch.account_id AND a.active=1
            WHERE d.actor_user_id=? AND d.department_id=? AND d.platform=? AND d.status='ENQUEUED' %s
              AND (w.task_id IS NOT NULL
                OR EXISTS (SELECT 1 FROM marketing_publication_plan_image_ref r WHERE r.task_id=d.task_id)
                OR EXISTS (SELECT 1 FROM marketing_publication_delivery_use u
                           WHERE u.attempt_id=d.attempt_id AND u.purpose='SALES_PROMOTION'))
            ORDER BY d.account_id,d.attempt_id LIMIT ?
            """;
    private static final String IMAGES = """
            SELECT p.image_uuid,p.image_revision,p.image_hash,u.image_uuid AS used_image,r.right_id,r.approved_at,r.revoked_at,
                   EXISTS (
                       SELECT 1 FROM marketing_publication_right alt
                       WHERE alt.account_id=r.account_id AND alt.binding_version=r.binding_version
                         AND alt.content_id=r.content_id AND alt.content_revision=r.content_revision AND alt.content_hash=r.content_hash
                         AND alt.image_uuid=r.image_uuid AND alt.image_version=r.image_version AND alt.image_hash=r.image_hash
                         AND alt.purpose=r.purpose AND alt.right_id<>r.right_id
                         AND alt.approved_at<=? AND (alt.revoked_at IS NULL OR alt.revoked_at>?)
                   ) AS alternative_exists
            FROM marketing_publication_delivery_attempt d
            JOIN marketing_publication_plan_image_ref p ON p.task_id=d.task_id
              AND p.actor_user_id=d.actor_user_id AND p.department_id=d.department_id
              AND p.platform=d.platform AND p.account_id=d.account_id AND p.binding_version=d.binding_version
              AND p.plan_id=d.plan_id AND p.plan_version=d.plan_version AND p.snapshot_hash=d.snapshot_hash
              AND p.content_id=d.content_id AND p.content_revision=d.content_revision AND p.content_hash=d.content_hash
            LEFT JOIN marketing_publication_delivery_use u ON u.attempt_id=d.attempt_id AND u.image_uuid=p.image_uuid
              AND u.image_version=p.image_revision AND u.image_hash=p.image_hash AND u.purpose='SALES_PROMOTION'
            LEFT JOIN marketing_publication_right r ON r.right_id=u.right_id AND r.account_id=d.account_id
              AND r.binding_version=d.binding_version AND r.content_id=d.content_id AND r.content_revision=d.content_revision
              AND r.content_hash=d.content_hash AND r.image_uuid=u.image_uuid AND r.image_version=u.image_version
              AND r.image_hash=u.image_hash AND r.purpose=u.purpose
            WHERE d.attempt_id=? ORDER BY p.image_uuid LIMIT ?
            """;

    private PublicationHandoffListingQueueLossLedger() { }

    public static List<Item> read(JdbcTemplate jdbc, long owner, long department, Instant asOf) {
        return read(jdbc, owner, department, asOf, null);
    }

    public static List<Item> readForReceipt(JdbcTemplate jdbc, long owner, long department, Instant asOf, String key) {
        return read(jdbc, owner, department, asOf, QueueLossHandoffRead.receiptKey(key));
    }

    private static List<Item> read(JdbcTemplate jdbc, long owner, long department, Instant asOf, String key) {
        QueueLossHandoffRead.require(jdbc, owner, department, asOf, key);
        try {
            var args = QueueLossHandoffRead.args(owner, department, key, LIMIT + 1);
            var targets = jdbc.query(TARGETS.formatted(key == null ? "" : "AND d.attempt_id=?"), (rs, n) -> {
                String ref = rs.getString("external_account_ref");
                var ack = rs.getTimestamp("recorded_at");
                if (!"XIAOHONGSHU".equals(rs.getString("channel_platform")) || !"REAL".equals(rs.getString("data_mode"))
                        || ref == null || ref.isBlank() || !ref.equals(rs.getString("external_user_id"))
                        || rs.getString("external_id") != null || ack == null) throw unavailable();
                return new Original(new Target(rs.getString("platform"), rs.getLong("account_id"), rs.getString("content_id")),
                        rs.getString("attempt_id"), rs.getString("receipt_id"), rs.getString("task_id"), rs.getString("message_id"),
                        rs.getLong("binding_version"), rs.getLong("content_revision"), rs.getString("content_hash"),
                        rs.getString("plan_id"), rs.getLong("plan_version"), rs.getString("snapshot_hash"), ack.toInstant(),
                        rs.getString("frozen_state_json"));
            }, args);
            if (targets.size() > LIMIT) throw conflict();
            var keys = new HashSet<Target>();
            var losses = new ArrayList<Item>();
            for (var original : targets) {
                if (!keys.add(original.target())) throw conflict();
                var affected = readImages(jdbc, original, department, asOf);
                if (!affected.isEmpty()) losses.add(new Item(original.target(), original.attempt(), original.receipt(),
                        owner, original.binding(), original.planId(), original.planVersion(), original.revision(),
                        "ENQUEUED", "NOT_VERIFIED", affected));
            }
            return List.copyOf(losses);
        } catch (DataAccessException | JsonProcessingException failed) {
            throw unavailable();
        }
    }

    private static List<ImageLoss> readImages(JdbcTemplate jdbc, Original original, long department, Instant asOf)
            throws JsonProcessingException {
        // 入队顺序在签名工作流的原冻结状态中，逐图索引与投递用权须同时相符。
        if (original.frozen() == null) throw unavailable();
        var frozen = JSON.readTree(original.frozen());
        if (frozen == null || !frozen.isObject()) throw unavailable();
        var view = frozen.path("view");
        var target = view.path("target");
        var plan = view.path("ref");
        var draft = view.at("/approvedDraft/draft");
        var content = draft.path("ref");
        var images = draft.path("assetRefs");
        var rightIds = frozen.path("rightIds");
        if (!"ROCKETMQ".equals(view.path("deliveryMode").textValue())
                || !"XIAOHONGSHU".equals(target.path("platform").textValue())
                || !Long.toString(department).equals(target.path("departmentId").textValue())
                || !Long.toString(original.target().accountId()).equals(target.path("accountId").textValue())
                || !number(frozen.path("bindingVersion"), original.binding())
                || !original.message().equals(frozen.path("deliveryMessage").textValue())
                || !original.planId().equals(plan.path("planId").textValue())
                || !number(plan.path("planVersion"), original.planVersion())
                || !original.snapshotHash().equals(plan.path("snapshotHash").textValue())
                || !original.target().contentId().equals(content.path("contentId").textValue())
                || !number(content.path("revision"), original.revision())
                || !original.contentHash().equals(content.path("contentHash").textValue())
                || !images.isArray() || images.isEmpty() || images.size() > MAX_IMAGES
                || !rightIds.isArray() || rightIds.size() != images.size()) throw unavailable();

        var stamp = Timestamp.from(asOf);
        var actual = jdbc.query(IMAGES, (rs, n) -> {
            var approved = rs.getTimestamp("approved_at");
            String right = rs.getString("right_id");
            if (right == null || rs.getString("used_image") == null || approved == null
                    || approved.toInstant().isAfter(original.enqueuedAt())) throw unavailable();
            var revoked = rs.getTimestamp("revoked_at");
            return new Use(rs.getString("image_uuid"), rs.getLong("image_revision"), rs.getString("image_hash"),
                    right, revoked == null ? null : revoked.toInstant(), rs.getBoolean("alternative_exists"));
        }, stamp, stamp, original.attempt(), MAX_IMAGES + 1);
        var counts = jdbc.queryForObject("""
                SELECT (SELECT COUNT(*) FROM marketing_publication_plan_image_ref WHERE task_id=?) AS refs,
                       (SELECT COUNT(*) FROM marketing_publication_delivery_use WHERE attempt_id=?) AS uses_total
                """, (rs, n) -> List.of(rs.getInt("refs"), rs.getInt("uses_total")), original.task(), original.attempt());
        if (actual.size() != images.size() || !List.of(images.size(), images.size()).equals(counts)
                || !JSON.valueToTree(actual.stream().map(Use::right).sorted().toList()).equals(rightIds)) throw unavailable();

        var byImage = new HashMap<String, Use>();
        for (var use : actual) if (byImage.putIfAbsent(use.image(), use) != null) throw unavailable();
        var affected = new ArrayList<ImageLoss>();
        for (int i = 0; i < images.size(); i++) {
            var expected = images.get(i);
            var use = byImage.remove(expected.path("assetId").textValue());
            if (use == null || !number(expected.path("version"), use.version())
                    || !Objects.equals(use.hash(), expected.path("contentHash").textValue())) throw unavailable();
            // 在售许可只有实际撤回时间；计划到期或入队时间不能冒充撤回或外渠处置期限。
            if (use.revokedAt() != null && !use.revokedAt().isAfter(asOf)) {
                affected.add(new ImageLoss(i + 1, use.image(), use.version(), use.right(), use.revokedAt(),
                        use.alternative() ? "ALTERNATE_RIGHT_RECHECK_REQUIRED" : "NO_CURRENT_EXACT_RIGHT"));
            }
        }
        if (!byImage.isEmpty()) throw unavailable();
        return List.copyOf(affected);
    }

    private static boolean number(JsonNode actual, long expected) {
        return actual.isIntegralNumber() && actual.canConvertToLong() && actual.longValue() == expected;
    }

    private static AuthzException unavailable() { return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE); }
    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }

    private record Original(Target target, String attempt, String receipt, String task, String message, long binding,
                            long revision, String contentHash, String planId, long planVersion, String snapshotHash,
                            Instant enqueuedAt, String frozen) { }
    private record Use(String image, long version, String hash, String right, Instant revokedAt, boolean alternative) { }

    public record Item(Target target, String queueMessageKey, String receiptId, long originalPublisher, long bindingVersion,
                       String planId, long planVersion, long draftRevision, String queueStatus, String externalStatus,
                       List<ImageLoss> affectedImages) { }
    public record ImageLoss(int position, String imageUuid, long imageVersion, String originalRightId,
                            Instant endedAt, String coverageStatus) { }
}
