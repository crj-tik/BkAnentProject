package com.bkanent.marketing.draft;

import com.bkanent.common.a2a.workflow.MarketingReturnLineage;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Optional;

/** 原审核决定与确切受管回执的内部核对。任何证据缺失均不表示未处理。 */
public final class MarketingReturnLineageReader {
    private MarketingReturnLineageReader() { }

    public static Optional<Receipt> read(JdbcTemplate jdbc, ObjectMapper mapper, MarketingReturnLineage.Pending pending) {
        var who = pending.origin();
        return jdbc.query("""
                SELECT a.details_json,r.result_json,d.current_revision
                FROM marketing_workflow_draft_task t
                JOIN marketing_workflow_draft_audit a ON a.task_id=t.task_id AND a.owner_user_id=t.owner_user_id
                   AND a.event_kind='HUMAN_DECISION'
                JOIN marketing_workflow_draft_receipt r ON r.task_id=a.task_id AND r.request_message_id=a.request_message_id
                JOIN marketing_workflow_draft d ON d.content_id=? AND d.owner_user_id=t.owner_user_id
                JOIN marketing_workflow_draft_revision v ON v.content_id=d.content_id AND v.revision_no=? AND v.content_hash=?
                WHERE t.task_id=? AND t.owner_user_id=? AND t.run_id=? AND t.workflow_id=? AND t.action_name=?
                  AND a.request_message_id=? AND a.decision_id=? AND a.approval_id=? AND r.request_hash=?
                """, rs -> {
            if (!rs.next()) return Optional.<Receipt>empty();
            try {
                var details = mapper.readTree(rs.getString(1));
                var scope = details.path("authenticatedReturnScope");
                var subject = details.at("/decision/subject");
                var reply = mapper.readTree(rs.getString(2));
                // 同一次签名请求必须同时有确切组织、原稿版、审核事件和退回回执，缺一项仅记待核。
                if (!positiveEquals(scope.path("company"), who.company())
                        || !positiveEquals(scope.path("department"), who.department())
                        || !pending.waitMessage().equals(scope.path("waitMessage").textValue())
                        || !pending.contentHash().equals(scope.path("contentHash").textValue())
                        || !pending.content().equals(subject.path("resourceId").textValue())
                        || !Long.toString(pending.revision()).equals(subject.path("revision").textValue())
                        || !"RETURN_FOR_CHANGES".equals(details.at("/decision/decision").textValue())
                        || !"FAILED".equals(reply.path("status").textValue())
                        || !"DRAFT_RETURNED".equals(reply.at("/payload/code").textValue())
                        || !pending.decision().equals(reply.path("inReplyTo").textValue())
                        || !who.run().equals(reply.path("workflowId").textValue())
                        || !MarketingReturnLineage.ACTION.equals(reply.path("action").textValue())
                        || !"marketing-agent".equals(reply.path("sourceAgent").textValue())) return Optional.<Receipt>empty();
                String receipt = reply.path("messageId").textValue();
                return receipt == null || !receipt.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
                        ? Optional.empty() : Optional.of(new Receipt(receipt, rs.getLong(3) == pending.revision()));
            } catch (JsonProcessingException malformed) {
                return Optional.<Receipt>empty();
            }
        }, pending.content(), pending.revision(), pending.contentHash(), who.rootMessage(), Long.parseLong(who.actor()),
                who.run(), who.run(), MarketingReturnLineage.ACTION, pending.decision(), pending.decision(),
                pending.approval(), pending.requestHash());
    }

    private static boolean positiveEquals(JsonNode value, long expected) {
        return value.isIntegralNumber() && value.canConvertToLong() && value.longValue() == expected && expected > 0;
    }

    public record Receipt(String resultMessage, boolean currentRevision) { }
}
