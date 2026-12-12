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
                var continuation = pending.completion();
                var price = pending.price();
                var scope = details.path(continuation == null ? "authenticatedReturnScope"
                        : price == null ? "authenticatedApprovalScope" : "authenticatedPriceScope");
                var subject = details.at("/decision/subject");
                var reply = mapper.readTree(rs.getString(2));
                // 原组织、稿版、原决定回执缺一项仅记待核；通过还须另核确切复核完成回执。
                if (!positiveEquals(scope.path("company"), who.company())
                        || !positiveEquals(scope.path("department"), who.department())
                        || !pending.waitMessage().equals(scope.path("waitMessage").textValue())
                        || !pending.contentHash().equals(scope.path("contentHash").textValue())
                        || !pending.content().equals(subject.path("resourceId").textValue())
                        || !Long.toString(pending.revision()).equals(subject.path("revision").textValue())
                        || !(continuation == null ? "RETURN_FOR_CHANGES" : price == null ? "APPROVE" : "KEEP_DRAFT_PRICE").equals(details.at("/decision/decision").textValue())
                        || !(continuation == null ? "FAILED" : "WAITING_DOMAIN").equals(reply.path("status").textValue())
                        || !pending.decision().equals(reply.path("inReplyTo").textValue())
                        || !who.run().equals(reply.path("workflowId").textValue())
                        || !MarketingReturnLineage.ACTION.equals(reply.path("action").textValue())
                        || !"marketing-agent".equals(reply.path("sourceAgent").textValue())) return Optional.<Receipt>empty();
                String receipt = reply.path("messageId").textValue();
                boolean current = rs.getLong(3) == pending.revision();
                if (continuation != null) {
                    if (!continuation.waitMessage().equals(receipt)
                            || !continuation.dependency().equals(reply.at("/payload/dependencyId").textValue())) return Optional.empty();
                    String originalDecision = pending.decision();
                    if (price != null) {
                        if (!price.originalApproval().equals(scope.path("originalApproval").textValue())) return Optional.empty();
                        originalDecision = originalPriceReview(jdbc, mapper, pending, scope.path("noticeRequest").textValue());
                        if (originalDecision == null) return Optional.empty();
                    }
                    return completed(jdbc, mapper, pending, continuation, originalDecision, current);
                }
                if (!"DRAFT_RETURNED".equals(reply.at("/payload/code").textValue())) return Optional.empty();
                return receipt == null || !receipt.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
                        ? Optional.empty() : Optional.of(new Receipt(receipt, current));
            } catch (JsonProcessingException malformed) {
                return Optional.<Receipt>empty();
            }
        }, pending.content(), pending.revision(), pending.contentHash(), who.rootMessage(), Long.parseLong(who.actor()),
                who.run(), who.run(), MarketingReturnLineage.ACTION, pending.decision(), pending.decision(),
                pending.approval(), pending.requestHash());
    }

    private static String originalPriceReview(JdbcTemplate jdbc, ObjectMapper mapper,
            MarketingReturnLineage.Pending pending, String noticeRequest) {
        var who = pending.origin();
        return jdbc.query("""
                SELECT a.decision_id,a.details_json,n.result_json,e.details_json
                FROM marketing_workflow_draft_audit a
                JOIN marketing_workflow_draft_audit e ON e.task_id=a.task_id AND e.owner_user_id=a.owner_user_id
                   AND e.event_kind='PRICE_NOTICE' AND e.request_message_id=?
                JOIN marketing_workflow_draft_receipt n ON n.task_id=e.task_id AND n.request_message_id=e.request_message_id
                WHERE a.task_id=? AND a.owner_user_id=? AND a.event_kind='HUMAN_DECISION' AND a.approval_id=?
                """, rs -> {
            if (!rs.next()) return null;
            try {
                var review = mapper.readTree(rs.getString(2));
                var scope = review.path("authenticatedApprovalScope");
                var notice = mapper.readTree(rs.getString(3));
                var noticeScope = mapper.readTree(rs.getString(4)).path("authenticatedNoticeScope");
                var draft = notice.at("/payload/view/draft");
                var subject = review.at("/decision/subject");
                String decision = rs.getString(1);
                // 同稿版也可能有多次报价通知：保留决定只认原审批和实际展示的那一份通知。
                if (!positiveEquals(scope.path("company"), who.company()) || !positiveEquals(scope.path("department"), who.department())
                        || !pending.contentHash().equals(scope.path("contentHash").textValue())
                        || !positiveEquals(noticeScope.path("company"), who.company())
                        || !positiveEquals(noticeScope.path("department"), who.department())
                        || decision == null || !decision.equals(review.at("/decision/decisionId").textValue())
                        || !pending.price().originalApproval().equals(review.at("/decision/approvalId").textValue())
                        || !"APPROVE".equals(review.at("/decision/decision").textValue())
                        || !pending.content().equals(subject.path("resourceId").textValue())
                        || !Long.toString(pending.revision()).equals(subject.path("revision").textValue())
                        || !"WAITING_HUMAN".equals(notice.path("status").textValue())
                        || !"marketing-agent".equals(notice.path("sourceAgent").textValue())
                        || !MarketingReturnLineage.ACTION.equals(notice.path("action").textValue())
                        || !who.run().equals(notice.path("workflowId").textValue())
                        || !"marketing.resolve-draft-price".equals(notice.at("/payload/humanAction").textValue())
                        || !pending.waitMessage().equals(notice.path("messageId").textValue())
                        || !pending.content().equals(draft.path("contentId").textValue())
                        || !positiveEquals(draft.path("revision"), pending.revision())
                        || !pending.contentHash().equals(draft.path("contentHash").textValue())
                        || !pending.price().noticeHash().equals(MarketingReturnLineage.requestHash(notice))) return null;
                return decision;
            } catch (JsonProcessingException malformed) {
                return null;
            }
        }, noticeRequest, who.rootMessage(), Long.parseLong(who.actor()), pending.price().originalApproval());
    }

    private static Optional<Receipt> completed(JdbcTemplate jdbc, ObjectMapper mapper, MarketingReturnLineage.Pending pending,
            MarketingReturnLineage.ApprovalContinuation link, String originalDecision, boolean current) {
        var who = pending.origin();
        String approval = pending.price() == null ? pending.approval() : pending.price().originalApproval();
        return jdbc.query("""
                SELECT a.details_json,r.result_json,p.approved_at,k.details_json
                FROM marketing_workflow_draft_audit a
                JOIN marketing_workflow_draft_receipt r ON r.task_id=a.task_id AND r.request_message_id=a.request_message_id
                JOIN marketing_workflow_draft_approval p ON p.task_id=a.task_id AND p.owner_user_id=a.owner_user_id
                LEFT JOIN marketing_workflow_draft_audit k ON k.task_id=a.task_id AND k.owner_user_id=a.owner_user_id
                  AND k.request_message_id=a.request_message_id AND k.event_kind='PRICE_RETAINED'
                WHERE a.task_id=? AND a.owner_user_id=? AND a.event_kind='APPROVAL_FINALIZED'
                  AND a.request_message_id=? AND r.request_hash=?
                  AND p.approval_id=? AND p.content_id=? AND p.revision_no=?
                """, rs -> {
            if (!rs.next()) return Optional.<Receipt>empty();
            try {
                var scope = mapper.readTree(rs.getString(1));
                var result = mapper.readTree(rs.getString(2));
                var retention = rs.getString(4);
                if (pending.price() != null) {
                    if (retention == null) return Optional.empty();
                    var choice = mapper.readTree(retention).path("decision");
                    if (!pending.decision().equals(choice.path("decisionId").textValue())
                            || !pending.approval().equals(choice.path("approvalId").textValue())
                            || !"KEEP_DRAFT_PRICE".equals(choice.path("decision").textValue())) return Optional.empty();
                } else if (retention != null) return Optional.empty();
                var ref = result.at("/payload/draft/ref");
                String id = result.path("messageId").textValue();
                // 同一通过必须同时命中正式通过行和确切续办回执；WAITING_DOMAIN 不代表已经通过。
                if (!positiveEquals(scope.path("company"), who.company()) || !positiveEquals(scope.path("department"), who.department())
                        || !originalDecision.equals(scope.path("decisionId").textValue())
                        || (pending.price() == null ? scope.has("priceDecisionId")
                            : !pending.decision().equals(scope.path("priceDecisionId").textValue()))
                        || !approval.equals(scope.path("approvalId").textValue())
                        || !link.waitMessage().equals(scope.path("waitMessage").textValue())
                        || !link.dependency().equals(scope.path("dependency").textValue())
                        || !link.observation().equals(scope.path("observation").textValue())
                        || !"SUCCEEDED".equals(result.path("status").textValue())
                        || !"marketing-agent".equals(result.path("sourceAgent").textValue())
                        || !MarketingReturnLineage.ACTION.equals(result.path("action").textValue())
                        || !who.run().equals(result.path("workflowId").textValue())
                        || !link.message().equals(result.path("inReplyTo").textValue())
                        || !approval.equals(result.at("/payload/approvalId").textValue())
                        || !pending.content().equals(ref.path("contentId").textValue())
                        || !positiveEquals(ref.path("revision"), pending.revision())
                        || !pending.contentHash().equals(ref.path("contentHash").textValue())
                        || !rs.getTimestamp(3).toInstant().equals(java.time.Instant.parse(result.at("/payload/approvedAt").asText()))
                        || id == null || !id.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")) return Optional.<Receipt>empty();
                return Optional.of(new Receipt(id, current));
            } catch (JsonProcessingException | java.time.DateTimeException malformed) {
                return Optional.<Receipt>empty();
            }
        }, who.rootMessage(), Long.parseLong(who.actor()), link.message(), link.hash(), approval,
                pending.content(), pending.revision());
    }

    private static boolean positiveEquals(JsonNode value, long expected) {
        return value.isIntegralNumber() && value.canConvertToLong() && value.longValue() == expected && expected > 0;
    }

    public record Receipt(String resultMessage, boolean currentRevision) { }
}
