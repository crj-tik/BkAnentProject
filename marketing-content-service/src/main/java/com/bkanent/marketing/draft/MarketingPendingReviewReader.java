package com.bkanent.marketing.draft;

import com.bkanent.common.a2a.workflow.MarketingReturnLineage;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;

/** 工作流文字稿的现行待决定清单；不读取客户档案或对外发布状态。 */
public final class MarketingPendingReviewReader {
    private MarketingPendingReviewReader() { }

    public record Item(String content, long revision, String hash, String waitMessage, String challenge) { }
    public record Coverage(boolean blocked, List<Item> items) { }
    private record Wait(String request, String hash, String result) { }
    private record Head(String content, long revision, String hash, String task, Instant expires,
                        String stage, String action, String run, String workflow, String original) { }

    public static Coverage read(JdbcTemplate jdbc, ObjectMapper mapper, long actor, long company, long department,
                                Instant now, int limit) {
        // 先取原经办全部稿头，再分类；无原组织或未识别的待办不能被正向筛掉。
        var heads = jdbc.query("""
                SELECT d.content_id,d.current_revision,v.content_hash,d.active_review_task_id,d.review_expires_at,
                       t.stage,t.action_name,t.run_id,t.workflow_id,a.details_json
                FROM marketing_workflow_draft d
                LEFT JOIN marketing_workflow_draft_revision v ON v.content_id=d.content_id AND v.revision_no=d.current_revision
                LEFT JOIN marketing_workflow_draft_task t ON t.task_id=d.active_review_task_id AND t.owner_user_id=d.owner_user_id
                LEFT JOIN marketing_workflow_draft_audit a ON a.task_id=t.task_id AND a.owner_user_id=t.owner_user_id
                    AND a.request_message_id=t.task_id AND a.event_kind='AUTHENTICATED_REVIEW_OPENED'
                WHERE d.owner_user_id=? ORDER BY d.content_id LIMIT ?
                """, (rs, ignored) -> new Head(rs.getString(1),rs.getLong(2),rs.getString(3),rs.getString(4),
                rs.getTimestamp(5)==null?null:rs.getTimestamp(5).toInstant(), rs.getString(6),rs.getString(7),
                rs.getString(8),rs.getString(9),rs.getString(10)), actor, limit+1);
        if (heads.size()>limit) return new Coverage(true,List.of());
        var items = new ArrayList<Item>();
        boolean unknown = false;
        for (var row : heads) {
            if (row.task()==null && row.expires()==null) continue;
            if (row.expires()!=null && !row.expires().isAfter(now)) continue;
            if (row.stage()!=null && List.of("REVIEW_SOURCE","PRICE","PRICE_SOURCE","DONE").contains(row.stage())) continue;
            if (!"REVIEW".equals(row.stage()) || row.original()==null || row.expires()==null
                    || !MarketingReturnLineage.ACTION.equals(row.action()) || !row.run().equals(row.workflow())
                    || row.hash()==null || !row.hash().matches("[a-f0-9]{64}")) {
                unknown=true;
                continue;
            }
            try {
                var original=mapper.readTree(row.original());
                long originCompany=original.path("company").longValue();
                long originDepartment=original.path("department").longValue();
                if (originCompany<=0 || originDepartment<=0) { unknown=true; continue; }
                if (originCompany!=company || originDepartment!=department) continue;
                var ref=original.path("draft");
                String wait=original.path("waitMessage").asText(), challenge=original.path("challenge").asText();
                if (!row.content().equals(ref.path("contentId").textValue())
                        || row.revision()!=ref.path("revision").longValue()
                        || !row.hash().equals(ref.path("contentHash").textValue())
                        || !row.expires().toString().equals(original.path("expiresAt").textValue())
                        || wait.isBlank() || challenge.isBlank()) { unknown=true; continue; }
                // 只在原组织吻合后核对精确 WAITING_HUMAN 回执与目前仍有效的挑战。
                var receipts=jdbc.query("""
                        SELECT t.initial_request_json,r.request_hash,r.result_json FROM marketing_workflow_draft_receipt r
                        JOIN marketing_workflow_draft_task t ON t.task_id=r.task_id
                        WHERE r.task_id=? AND r.request_message_id=? AND t.checkpoint_json=r.result_json
                        """,(rs,ignored)->new Wait(rs.getString(1),rs.getString(2),rs.getString(3)),row.task(),row.task());
                if (receipts.size()!=1) { unknown=true; continue; }
                var received=receipts.get(0);
                var request=mapper.readTree(received.request());
                var outcome=mapper.readTree(received.result());
                if (!wait.equals(outcome.path("messageId").textValue())
                        || !challenge.equals(outcome.at("/payload/challengeId").textValue())
                        || !row.run().equals(outcome.path("workflowId").textValue())
                        || !row.task().equals(outcome.path("inReplyTo").textValue())
                        || !"WAITING_HUMAN".equals(outcome.path("status").textValue())
                        || !"marketing.review-draft".equals(outcome.at("/payload/humanAction").textValue())
                        || !"marketing-agent".equals(outcome.path("sourceAgent").textValue())
                        || !row.action().equals(outcome.path("action").textValue())
                        || !row.expires().toString().equals(outcome.at("/payload/expiresAt").textValue())
                        || !ref.equals(request.at("/payload/draft"))
                        || !received.hash().equals(MarketingReturnLineage.requestHash(request))
                        || !ref.equals(outcome.at("/payload/view/draft/ref"))) { unknown=true; continue; }
                items.add(new Item(row.content(),row.revision(),row.hash(),wait,challenge));
            } catch (JsonProcessingException malformed) {
                unknown=true;
            }
        }
        return new Coverage(unknown,List.copyOf(items));
    }
}
