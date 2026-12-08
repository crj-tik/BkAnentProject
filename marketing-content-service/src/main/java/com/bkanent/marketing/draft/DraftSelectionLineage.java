package com.bkanent.marketing.draft;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

/** Resolves only the original selected revision from a completed, exact image review. */
public final class DraftSelectionLineage {
    private DraftSelectionLineage() { }

    public static Long approvedSourceRevision(JdbcTemplate jdbc, ObjectMapper json, String contentId,
                                              long revision, String hash, long owner) {
        if (revision < 2 || hash == null) return null;
        var sources = jdbc.query("""
                SELECT t.action_name,t.initial_request_json FROM marketing_workflow_draft_approval a
                JOIN marketing_workflow_draft_revision r ON r.content_id=a.content_id AND r.revision_no=a.revision_no
                JOIN marketing_workflow_draft_task t ON t.task_id=a.task_id AND t.owner_user_id=a.owner_user_id
                WHERE a.content_id=? AND a.revision_no=? AND r.content_hash=? AND a.owner_user_id=?
                  AND t.stage='DONE' AND t.action_name IN (?,?)
                """, (rs, row) -> new ApprovalSource(rs.getString(1), rs.getString(2)), contentId, revision, hash, owner,
                MarketingDraftWorkflowHandler.SUBMIT_WITH_IMAGES, MarketingDraftWorkflowHandler.SUBMIT_WITH_LICENSED_IMAGES);
        if (sources.size() != 1 || sources.get(0).request() == null) return null;
        try {
            var source = sources.get(0);
            var initial = json.readTree(source.request());
            if (initial == null || !source.action().equals(initial.path("action").textValue())
                    || !"REQUEST".equals(initial.path("kind").textValue())) return null;
            var selected = initial.at("/payload/selectedAssets");
            var ref = initial.at("/payload/draft");
            var version = ref.path("revision");
            String sourceHash = ref.path("contentHash").textValue();
            if (!selected.isArray() || selected.isEmpty() || !contentId.equals(ref.path("contentId").textValue())
                    || !version.isIntegralNumber() || !version.canConvertToLong() || version.longValue() != revision - 1
                    || sourceHash == null || !sourceHash.matches("[a-f0-9]{64}")) return null;
            var recorded = jdbc.queryForList("""
                    SELECT content_hash FROM marketing_workflow_draft_revision WHERE content_id=? AND revision_no=?
                    """, String.class, contentId, revision - 1);
            return recorded.equals(List.of(sourceHash)) ? revision - 1 : null;
        } catch (JsonProcessingException badSource) {
            return null;
        }
    }

    private record ApprovalSource(String action, String request) { }
}
