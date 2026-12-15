package com.bkanent.marketing.handoff;

import com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof;
import com.bkanent.common.a2a.workflow.PublicationBrokerReadProof;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;

/** 受信 Broker 原件只能对账已有确切 ENQUEUED 原记录；不处理历史外链、重试或发消息。 */
final class MarketingBrokerPublicationSource {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    MarketingBrokerPublicationSource(JdbcTemplate db,ObjectMapper json) { this.db=db; this.json=json; }

    PublicationBrokerReadProof.Original read(MarketingRecoveryInventoryProof.Scope scope,String attempt) {
        var rows=db.query("""
                SELECT o.plan_id,o.plan_version,o.snapshot_hash,o.content_id,o.content_revision,o.content_hash,
                       o.command_hash,r.command_hash AS result_hash,w.frozen_state_json,r.result_json,
                       d.attempt_id,d.receipt_id,d.account_id,d.binding_version,d.attempt_version,
                       w.run_id,o.message_id,w.department_id AS workflow_department
                  FROM marketing_publication_click_origin o
                  JOIN marketing_publication_workflow w ON w.task_id=o.task_id AND w.actor_user_id=o.actor_user_id
                  JOIN marketing_publication_delivery_attempt d ON d.attempt_id=o.attempt_id
                      AND d.receipt_id=o.attempt_receipt_id AND BINARY d.task_id=BINARY o.task_id AND BINARY d.message_id=BINARY o.message_id
                      AND d.actor_user_id=o.actor_user_id AND d.department_id=o.department_id
                      AND BINARY d.plan_id=BINARY o.plan_id AND d.plan_version=o.plan_version AND d.snapshot_hash=o.snapshot_hash
                      AND BINARY d.content_id=BINARY o.content_id AND d.content_revision=o.content_revision AND d.content_hash=o.content_hash
                  JOIN marketing_publication_workflow_receipt r ON r.task_id=o.task_id AND r.message_id=o.message_id
                 WHERE o.company_id=? AND o.department_id=? AND o.actor_user_id=? AND o.attempt_id=?
                   AND o.operation='marketing.campaign.publish' AND o.admission_kind='ATTEMPT_CLAIM'
                   AND w.stage='DONE' AND d.status='ENQUEUED' AND d.platform='PUBLICATION_MQ'
                   AND d.external_id IS NULL AND d.attempt_version=3 AND d.recorded_at IS NOT NULL
                """,(rs,n)->new Anchor(rs.getString(1),rs.getLong(2),rs.getString(3),rs.getString(4),rs.getLong(5),rs.getString(6),
                rs.getString(7),rs.getString(8),rs.getString(9),rs.getString(10),rs.getString(11),rs.getString(12),
                rs.getLong(13),rs.getLong(14),rs.getLong(15),rs.getString(16),rs.getString(17),rs.getLong(18)),
                scope.company(),scope.department(),scope.outgoing(),attempt);
        if(rows.size()!=1) return null;
        var row=rows.get(0);
        try {
            JsonNode frozen=json.readTree(row.frozen()),receipt=json.readTree(row.receipt());
            var plan=frozen.at("/view/ref");
            var draft=frozen.at("/view/approvedDraft/draft/ref");
            var result=receipt.path("payload");
            if (row.workflowDepartment()!=scope.department() || !row.hash().equals(row.resultHash())
                    || !"ROCKETMQ".equals(frozen.at("/view/deliveryMode").textValue())
                    || !row.message().equals(frozen.path("deliveryMessage").textValue())
                    || !row.hash().equals(frozen.path("deliveryCommandHash").textValue())
                    || !row.message().equals(receipt.path("inReplyTo").textValue()) || !row.run().equals(receipt.path("workflowId").textValue())
                    || !"SUCCEEDED".equals(receipt.path("status").textValue()) || !"ENQUEUED".equals(result.path("status").textValue())
                    || !row.attempt().equals(result.path("attemptId").textValue()) || !row.attempt().equals(result.path("queueMessageKey").textValue())
                    || !row.receiptId().equals(result.path("receiptId").textValue()) || row.attemptVersion()!=result.path("attemptVersion").longValue()
                    || result.has("externalPublishId") || !plan.equals(result.path("plan"))
                    || !row.plan().equals(plan.path("planId").textValue()) || row.planVersion()!=plan.path("planVersion").longValue()
                    || !row.snapshot().equals(plan.path("snapshotHash").textValue())
                    || !row.draft().equals(draft.path("contentId").textValue()) || row.revision()!=draft.path("revision").longValue()
                    || !row.draftHash().equals(draft.path("contentHash").textValue())
                    || !Long.toString(row.account()).equals(frozen.at("/view/target/accountId").textValue())
                    || !Long.toString(scope.department()).equals(frozen.at("/view/target/departmentId").textValue())
                    || row.binding()!=frozen.path("bindingVersion").longValue()) return null;
            return new PublicationBrokerReadProof.Original(row.attempt(),row.receiptId(),row.account(),row.binding(),
                    row.plan(),row.planVersion(),row.snapshot(),row.draft(),row.revision(),row.draftHash(),
                    frozen.at("/view/approvedDraft/approvalId").textValue(),
                    PublicationBrokerReadProof.imagesDigest(frozen.at("/view/approvedDraft/draft/assetRefs")));
        } catch (com.fasterxml.jackson.core.JsonProcessingException | IllegalArgumentException | NullPointerException malformed) { return null; }
    }

    private record Anchor(String plan,long planVersion,String snapshot,String draft,long revision,String draftHash,
            String hash,String resultHash,String frozen,String receipt,String attempt,String receiptId,long account,long binding,
            long attemptVersion,String run,String message,long workflowDepartment) { }
}
