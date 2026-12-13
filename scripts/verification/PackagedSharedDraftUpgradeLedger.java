import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;

class PackagedSharedDraftUpgradeLedger {
    public static void main(String[] args) throws Exception {
        var json = new ObjectMapper();
        var api = json.readTree(Files.readString(Path.of(args[1])));
        var image = api.path("image");
        var draft = api.path("draft");
        var memberDraft = api.path("memberDraft");
        var assetId = image.path("imageUuid").textValue();
        var imageHash = image.path("contentHash").textValue();
        var draftId = draft.path("contentId").textValue();
        try (var db = DriverManager.getConnection(args[0] + ";ACCESS_MODE_DATA=r", "sa", "")) {
            // 停服务后重开库：重复发布只记一次图版升级，重复读取不新增稿件、审批或选图。
            exact(db, 1, "SELECT COUNT(*) FROM marketing_publication_image_upgrade");
            exact(db, 1, "SELECT COUNT(*) FROM marketing_publication_image_upgrade WHERE image_uuid=? AND image_revision=2 AND image_hash=?", assetId, imageHash);
            exact(db, 1, "SELECT COUNT(*) FROM marketing_draft_image_publication_history WHERE image_uuid=? AND image_revision=1 AND image_hash=? AND owner_user_id=103",
                    assetId, "c".repeat(64));
            exact(db, 1, "SELECT COUNT(*) FROM marketing_publication_library_share_withdrawal WHERE image_uuid=? AND withdrawn_by=103", assetId);
            exact(db, 0, "SELECT COUNT(*) FROM marketing_draft_image_share");
            exact(db, 5, "SELECT COUNT(*) FROM marketing_workflow_draft_revision WHERE content_id LIKE 'mwd-17111111-%'");
            exact(db, 0, "SELECT COUNT(*) FROM marketing_workflow_draft_task");
            exact(db, 0, "SELECT COUNT(*) FROM marketing_workflow_draft_approval");
            exact(db, 0, "SELECT COUNT(*) FROM marketing_publication_plan_image_ref");
            exact(db, 0, "SELECT COUNT(*) FROM marketing_publication_image_notice");
            exact(db, 1, "SELECT COUNT(*) FROM marketing_workflow_draft WHERE content_id=? AND owner_user_id=103 AND current_revision=2", draftId);
            exact(db, 1, "SELECT COUNT(*) FROM marketing_workflow_draft WHERE content_id=? AND owner_user_id=105 AND current_revision=2",
                    memberDraft.path("contentId").textValue());
            exact(db, 4, "SELECT COUNT(*) FROM marketing_draft_image_selection");
            exact(db, 2, "SELECT COUNT(*) FROM marketing_draft_image_selection WHERE image_uuid=? AND draft_revision_no=1 AND selected_image_revision=1", assetId);
            exact(db, 1, """
                    SELECT COUNT(*) FROM marketing_draft_image_selection
                    WHERE draft_content_id=? AND image_uuid=? AND draft_revision_no=2 AND selected_image_revision=2
                      AND selected_image_hash=? AND selected_by=103
                    """, draftId, assetId, imageHash);
            exact(db, 1, """
                    SELECT COUNT(*) FROM marketing_draft_image_selection
                    WHERE draft_content_id=? AND image_uuid=? AND draft_revision_no=2 AND selected_image_revision=2
                      AND selected_image_hash=? AND selected_by=105
                    """, memberDraft.path("contentId").textValue(), assetId, imageHash);
            for (var current : java.util.List.of(draft, memberDraft)) {
                try (var st = db.prepareStatement("""
                        SELECT old.listing_snapshot_json, recent.listing_snapshot_json, recent.draft_json
                        FROM marketing_workflow_draft_revision old JOIN marketing_workflow_draft_revision recent
                            ON recent.content_id=old.content_id AND recent.revision_no=2
                        WHERE old.content_id=? AND old.revision_no=1 AND old.content_hash=?
                          AND recent.content_hash=?
                        """)) {
                    st.setString(1, current.path("contentId").textValue());
                    st.setString(2, "b".repeat(64));
                    st.setString(3, current.path("contentHash").textValue());
                    try (var rs = st.executeQuery()) {
                        if (!rs.next()) throw new AssertionError("找不到新旧确切修订");
                        var old = json.readTree(rs.getString(1));
                        var newer = json.readTree(rs.getString(2));
                        var view = json.readTree(rs.getString(3));
                        if (!old.equals(newer) || !old.equals(view.path("listingSnapshot"))
                                || view.at("/_imageRefreshSource/revision").asInt() != 1
                                || !assetId.equals(view.at("/assetRefs/0/assetId").textValue())
                                || !imageHash.equals(view.at("/assetRefs/0/contentHash").textValue())) {
                            throw new AssertionError("跟版必须保留确切房源事实，只更新选图");
                        }
                    }
                }
            }
        }
        System.out.println("PACKAGED_SHARED_DRAFT_UPGRADE_LEDGER_OK");
    }

    private static void exact(Connection db, int count, String sql, Object... args) throws Exception {
        try (var st = db.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) st.setObject(i + 1, args[i]);
            try (var rs = st.executeQuery()) {
                if (!rs.next() || rs.getInt(1) != count) throw new AssertionError(sql);
            }
        }
    }
}
