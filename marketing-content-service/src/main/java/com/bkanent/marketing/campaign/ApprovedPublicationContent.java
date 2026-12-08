package com.bkanent.marketing.campaign;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.Objects;

/** Resolves immutable, already reviewed content; never treats legacy content or user-supplied media as evidence. */
@Repository
public class ApprovedPublicationContent {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public ApprovedPublicationContent(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public VerifiedPublicationPort.PreparedContent find(JsonNode expected, DepartmentPublicationAuthority.Channel channel) {
        var id = expected.path("contentId").textValue();
        var revision = expected.path("revision");
        var hash = expected.path("contentHash").textValue();
        if (id == null || !id.matches("mwd-[A-Za-z0-9_-]{1,36}") || !revision.isIntegralNumber()
                || !revision.canConvertToLong() || revision.longValue() <= 0
                || hash == null || !hash.matches("[a-f0-9]{64}")) return null;
        return jdbc.query("""
                SELECT r.draft_json,a.approval_id,a.approved_at,t.action_name,t.initial_request_json
                FROM marketing_workflow_draft_revision r
                JOIN marketing_workflow_draft_approval a ON a.content_id=r.content_id AND a.revision_no=r.revision_no
                JOIN marketing_workflow_draft_task t ON t.task_id=a.task_id
                WHERE r.content_id=? AND r.revision_no=? AND r.content_hash=?
                """, (rs, row) -> {
                    try {
                        if ("marketing.draft.submit-with-licensed-images".equals(rs.getString(4))) {
                            var target = json.readTree(rs.getString(5)).at("/payload/publicationTarget");
                            if (channel == null || !Long.toString(channel.accountId()).equals(target.path("accountId").textValue())
                                    || target.path("bindingVersion").longValue() != channel.version()) return null;
                        }
                        var draft = json.readTree(rs.getString(1));
                        var ref = draft.path("ref");
                        var assets = draft.path("assetRefs");
                        if (!id.equals(ref.path("contentId").textValue()) || !hash.equals(ref.path("contentHash").textValue())
                                || !ref.path("revision").isIntegralNumber() || !ref.path("revision").canConvertToLong()
                                || ref.path("revision").longValue() != revision.longValue()
                                || !assets.isArray() || assets.isEmpty()) return null;
                        var uses = new ArrayList<DepartmentPublicationAuthority.Use>(assets.size());
                        for (var asset : assets) {
                            var version = asset.path("version");
                            if (!version.isIntegralNumber() || !version.canConvertToLong() || version.longValue() <= 0) return null;
                            uses.add(new DepartmentPublicationAuthority.Use(id, revision.longValue(), hash,
                                    asset.path("assetId").textValue(), version.longValue(), asset.path("contentHash").textValue(),
                                    "SALES_PROMOTION"));
                        }
                        var projection = json.createObjectNode().put("approvalId", rs.getString(2))
                                .put("approvedAt", rs.getTimestamp(3).toInstant().toString());
                        projection.set("draft", draft);
                        return new VerifiedPublicationPort.PreparedContent(projection, uses);
                    } catch (JsonProcessingException failure) {
                        throw new IllegalStateException("Invalid persisted approved publication content", failure);
                    }
                }, id, revision.longValue(), hash).stream().filter(Objects::nonNull).findFirst().orElse(null);
    }
}
