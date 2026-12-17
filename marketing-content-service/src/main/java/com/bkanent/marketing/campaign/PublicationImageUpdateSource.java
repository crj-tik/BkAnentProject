package com.bkanent.marketing.campaign;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Exact frozen plan evidence for the image-upgrade projection. */
final class PublicationImageUpdateSource {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY, DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9._:-]{1,128}");
    private static final Pattern CONTENT = Pattern.compile("mwd-[A-Za-z0-9_-]{1,36}");
    private static final Pattern HASH = Pattern.compile("[a-f0-9]{64}");
    private static final Pattern UUID = Pattern.compile("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}");
    static final String LEGACY_WORKFLOW = """
            w.stage IN ('WAITING_CONFIRM','WAITING_LOGIN') AND w.frozen_state_json IS NOT NULL AND w.expires_ms>0
            AND NOT EXISTS (SELECT 1 FROM marketing_publication_plan_image_ref ref WHERE ref.task_id=w.task_id)
            """;
    private final JdbcTemplate jdbc;

    PublicationImageUpdateSource(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Called once after validation, in the same transaction as the initial wait and receipt. */
    void recordFrozenPlan(String taskId, long actor, JsonNode frozen) {
        var view = frozen.path("view");
        var draft = view.at("/approvedDraft/draft");
        var content = draft.path("ref");
        var target = view.path("target");
        var plan = view.path("ref");
        // 入队计划保留跟版所需图版引用，但不能被旧外发待办识别为渠道计划。
        String platform = "ROCKETMQ".equals(view.path("deliveryMode").textValue())
                ? VerifiedPublicationPort.Queue.LEDGER_PLATFORM : target.path("platform").textValue();
        var rows = draft.path("assetRefs").valueStream().map(image -> new Object[]{
                taskId, image.path("assetId").textValue(), image.path("version").longValue(),
                image.path("contentHash").textValue(), content.path("contentId").textValue(),
                content.path("revision").longValue(), content.path("contentHash").textValue(), actor,
                Long.parseLong(target.path("departmentId").textValue()), platform,
                Long.parseLong(target.path("accountId").textValue()), frozen.path("bindingVersion").longValue(),
                plan.path("planId").textValue(), plan.path("planVersion").longValue(), plan.path("snapshotHash").textValue()
        }).toList();
        jdbc.batchUpdate("""
                INSERT INTO marketing_publication_plan_image_ref
                    (task_id,image_uuid,image_revision,image_hash,content_id,content_revision,content_hash,
                     actor_user_id,department_id,platform,account_id,binding_version,plan_id,plan_version,snapshot_hash)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, rows);
    }

    List<LegacyPlan> legacyPlans(long actor, long department, String taskId) {
        String statement = """
                SELECT w.task_id,w.frozen_state_json,w.expires_ms FROM marketing_publication_workflow w
                WHERE w.actor_user_id=? AND w.department_id=? AND
                """ + LEGACY_WORKFLOW;
        // Studio inspects at most 100 candidates, preferring later expiry; exact task lookup is not windowed.
        return jdbc.query(statement + (taskId == null ? " ORDER BY w.expires_ms DESC,w.task_id LIMIT 100" : " AND w.task_id=?"),
                (rs, row) -> new LegacyPlan(rs.getString(1), rs.getString(2), rs.getLong(3)),
                taskId == null ? new Object[]{actor, department} : new Object[]{actor, department, taskId});
    }

    List<LegacyPlan> legacyPage(long actor, long department, String taskId, boolean sameTask, int count) {
        // 顺序只依赖不变的任务主键，不让时限变更移动游标。任务内续页才包含同一任务。
        String comparison = sameTask ? ">=" : ">";
        return jdbc.query("SELECT w.task_id, CASE WHEN " + LEGACY_WORKFLOW + " THEN w.frozen_state_json ELSE NULL END,w.expires_ms " + """
                FROM (SELECT /*+ INDEX(page_scope idx_marketing_workflow_scope_cursor) */ page_scope.task_id
                      FROM marketing_publication_workflow page_scope
                      WHERE page_scope.actor_user_id=? AND page_scope.department_id=? AND page_scope.task_id
                """ + comparison + """
                ? ORDER BY page_scope.task_id LIMIT ?) page_keys
                JOIN marketing_publication_workflow w ON w.task_id=page_keys.task_id ORDER BY page_keys.task_id
                """, (rs, row) -> new LegacyPlan(rs.getString(1), rs.getString(2), rs.getLong(3)), actor, department, taskId, count);
    }

    /** KI-337: the public wait/receipt cannot establish the original binding. Read only private frozen state. */
    LegacyTarget legacyTarget(LegacyPlan saved, long department) {
        try {
            var frozen = JSON.readTree(saved.state());
            // An initial prepare has only these fields; never turn a resend or dispatch into an unserved target.
            if (!frozen.isObject() || frozen.size() != 3) return null;
            var view = frozen.path("view");
            if (view.has("deliveryMode")) return null;
            var plan = view.path("ref");
            var target = view.path("target");
            var approved = view.path("approvedDraft");
            var draft = approved.path("draft");
            var content = draft.path("ref");
            var assets = draft.path("assetRefs");
            var rights = frozen.path("rightIds");
            long binding = positive(frozen.path("bindingVersion"));
            long account = positiveId(target.path("accountId"));
            long revision = positive(content.path("revision"));
            String contentId = text(content.path("contentId"), CONTENT);
            String contentHash = text(content.path("contentHash"), HASH);
            String snapshotHash = text(plan.path("snapshotHash"), HASH);
            String approvalId = text(approved.path("approvalId"), ID);
            if (text(ID, saved.taskId()) == null || binding == 0 || account == 0 || revision == 0
                    || !Long.toString(department).equals(target.path("departmentId").textValue())
                    || !"XIAOHONGSHU".equals(target.path("platform").textValue()) || !nonBlank(target.path("accountDisplayName"))
                    || text(plan.path("planId"), ID) == null || positive(plan.path("planVersion")) == 0
                    || contentId == null || contentHash == null || snapshotHash == null || approvalId == null
                    || !nonBlank(approved.path("approvedAt")) || !draft.path("listingSnapshot").isObject()
                    || !nonBlank(draft.path("title")) || !nonBlank(draft.path("body")) || text(draft.path("assetHash"), HASH) == null
                    || !assets.isArray() || assets.isEmpty() || assets.size() > 9 // Xiaohongshu publication limit
                    || !rights.isArray() || rights.size() != assets.size()) return null;
            var images = new ArrayList<LegacyImage>();
            var seen = new HashSet<String>();
            for (var asset : assets) {
                String uuid = text(asset.path("assetId"), UUID);
                long version = positive(asset.path("version"));
                if (uuid == null || !seen.add(uuid) || version == 0 || text(asset.path("contentHash"), HASH) == null) return null;
                images.add(new LegacyImage(uuid, version));
            }
            if (rights.valueStream().anyMatch(right -> text(right, UUID) == null)) return null;

            var unhashedPlan = (ObjectNode) view.deepCopy();
            ((ObjectNode) unhashedPlan.path("ref")).remove("snapshotHash");
            var unhashedDraft = (ObjectNode) draft.deepCopy();
            unhashedDraft.remove("ref");
            if (!snapshotHash.equals(hash(Map.of("bindingVersion", binding, "expiresMs", saved.expiresMs(),
                    "plan", JSON.convertValue(unhashedPlan, Map.class), "rights", JSON.convertValue(rights, List.class))))
                    || !contentHash.equals(hash(JSON.convertValue(unhashedDraft, Map.class)))) return null;

            Instant approvedAt = Instant.parse(approved.path("approvedAt").textValue());
            boolean matchesApproval = Boolean.TRUE.equals(jdbc.query("""
                    SELECT r.draft_json,a.approved_at FROM marketing_workflow_draft_revision r
                    JOIN marketing_workflow_draft_approval a ON a.content_id=r.content_id AND a.revision_no=r.revision_no
                    WHERE r.content_id=? AND r.revision_no=? AND r.content_hash=? AND a.approval_id=?
                    """, rs -> rs.next() && approvedAt.equals(rs.getTimestamp(2).toInstant())
                    && draft.equals(parse(rs.getString(1))), contentId, revision, contentHash, approvalId));
            return matchesApproval ? new LegacyTarget(contentId, revision, contentHash, account, binding, images) : null;
        } catch (JsonProcessingException | java.time.format.DateTimeParseException malformed) {
            return null;
        }
    }

    private static JsonNode parse(String value) {
        try {
            return JSON.readTree(value);
        } catch (JsonProcessingException malformed) {
            return null;
        }
    }

    private static String hash(Map<?, ?> snapshot) {
        return CampaignHash.sha256(CampaignHash.canonicalJson(snapshot, JSON));
    }

    private static String text(JsonNode node, Pattern pattern) {
        return text(pattern, node.textValue());
    }

    private static String text(Pattern pattern, String value) {
        return value != null && pattern.matcher(value).matches() ? value : null;
    }

    private static boolean nonBlank(JsonNode node) {
        return node.isTextual() && !node.textValue().isBlank();
    }

    private static long positive(JsonNode node) {
        return node.isIntegralNumber() && node.canConvertToLong() && node.longValue() > 0 ? node.longValue() : 0;
    }

    private static long positiveId(JsonNode node) {
        String value = node.textValue();
        if (value == null || !value.matches("[1-9][0-9]{0,18}")) return 0;
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException malformed) {
            return 0;
        }
    }

    record LegacyPlan(String taskId, String state, long expiresMs) { }
    record LegacyTarget(String contentId, long contentRevision, String contentHash, long accountId,
                        long bindingVersion, List<LegacyImage> images) { }
    record LegacyImage(String uuid, long revision) { }
}
