import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;

class PackagedImageResubmitLedger {
    private static final ObjectMapper JSON = new ObjectMapper();

    public static void main(String[] args) throws Exception {
        var proof = JSON.readTree(Path.of(args[0]).toFile());
        var old = proof.path("reviewOne");
        var current = proof.path("reviewTwo");
        String id = old.path("contentId").asText();
        if (!id.equals(current.path("contentId").asText())
                || old.path("revision").asInt() != 2 || current.path("revision").asInt() != 4) {
            throw new AssertionError("应是同一草稿的两次独立图文送审");
        }
        try (var agent = DriverManager.getConnection(args[1], "bk_sale_agent_reader", System.getenv("BK_SALE_AGENT_MYSQL_READ_PW"));
                var marketing = DriverManager.getConnection(args[2], "bk_sale_reader", System.getenv("BK_SALE_MYSQL_READ_PW"))) {
            agent.setReadOnly(true);
            marketing.setReadOnly(true);
            verifyDecision(agent, requestKey(proof, "returnRequest", "resubmit-original-return"), "FAILED", old, proof.path("reason").asText());
            verifyDecision(agent, requestKey(proof, "approveRequest", "resubmit-current-approve"), "APPROVED", current, null);
            // 实际带标 HTTP 响应的摘要、冷读字节和当次图版逐一对应，不能把新版预览归给旧审核。
            verifyEdition(marketing, proof, old, proof.path("assets").get(0), "oldPreview");
            verifyEdition(marketing, proof, current, proof.path("assets").get(1), "newPreview");
            exact(marketing, 4, "SELECT COUNT(*) FROM marketing_workflow_draft_revision WHERE content_id=?", id);
            exact(marketing, 2, "SELECT COUNT(*) FROM marketing_reviewed_image_artifact WHERE content_id=?", id);
            exact(marketing, 2, """
                    SELECT COUNT(*) FROM marketing_workflow_draft_audit a
                    JOIN marketing_workflow_draft_task t ON t.task_id=a.task_id
                    WHERE t.run_id='packaged-original-sale' AND a.event_kind='HUMAN_DECISION'
                    """);
            exact(marketing, 1, "SELECT COUNT(*) FROM marketing_workflow_draft_approval");
            exact(marketing, 1, """
                    SELECT COUNT(*) FROM marketing_workflow_draft_approval
                    WHERE content_id=? AND revision_no=? AND owner_user_id=103
                    """, id, current.path("revision").asInt());
            exact(marketing, 0, "SELECT COUNT(*) FROM marketing_publication_delivery_attempt");
        }
        System.out.println("PACKAGED_MANUAL_IMAGE_DRAFT_TWO_EXACT_PREVIEWS_COLD_OK");
    }

    private static String requestKey(JsonNode proof, String field, String fallback) {
        String key = proof.path(field).asText(fallback);
        if (!key.matches("[A-Za-z0-9._:-]{1,96}")) throw new AssertionError("决定请求号不合法");
        return key;
    }

    private static void verifyDecision(Connection db, String key, String state, JsonNode ref, String reason) throws Exception {
        try (var query = db.prepareStatement("""
                SELECT result_json FROM agent_supervised_draft_command
                WHERE run_id='packaged-original-sale' AND request_id=?
                """)) {
            query.setString(1, key);
            try (var rows = query.executeQuery()) {
                if (!rows.next()) throw new AssertionError("未读回原决定");
                var decision = JSON.readTree(rows.getString(1));
                if (!state.equals(decision.path("status").asText()) || !ref.equals(decision.at("/draft/ref"))
                        || reason != null && (!"DRAFT_RETURNED".equals(decision.at("/failure/code").asText())
                        || !reason.equals(decision.at("/failure/returnReason").asText())) || rows.next()) {
                    throw new AssertionError("原决定的版本或原因已变化");
                }
            }
        }
    }

    private static void verifyEdition(Connection db, JsonNode proof, JsonNode draft, JsonNode image, String preview) throws Exception {
        exact(db, 1, """
                SELECT COUNT(*) FROM marketing_workflow_draft_revision v
                JOIN marketing_reviewed_image_artifact a ON a.content_id=v.content_id AND a.draft_revision=v.revision_no
                WHERE v.content_id=? AND v.revision_no=? AND v.content_hash=?
                  AND JSON_UNQUOTE(JSON_EXTRACT(v.listing_snapshot_json,'$.listingId'))=?
                  AND JSON_UNQUOTE(JSON_EXTRACT(v.listing_snapshot_json,'$.listingStatus'))='ON_SALE'
                  AND JSON_UNQUOTE(JSON_EXTRACT(v.draft_json,'$.assetRefs[0].assetId'))=a.image_uuid
                  AND JSON_LENGTH(JSON_EXTRACT(v.draft_json,'$.assetRefs'))=1
                  AND a.image_uuid=? AND a.image_version=? AND a.source_hash=? AND a.rendered_hash=?
                  AND LOWER(SHA2(a.png_bytes,256))=a.rendered_hash
                """, draft.path("contentId").asText(), draft.path("revision").asInt(), draft.path("contentHash").asText(),
                proof.at("/listing/sourceId").asText(), image.path("assetId").asText(), image.path("version").asInt(),
                image.path("contentHash").asText(), proof.path(preview).asText());
    }

    private static void exact(Connection db, int count, String sql, Object... args) throws Exception {
        try (var query = db.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) query.setObject(i + 1, args[i]);
            try (var rows = query.executeQuery()) {
                if (!rows.next() || rows.getInt(1) != count) throw new AssertionError("图文退回冷读台账与分版判据不符");
            }
        }
    }
}
