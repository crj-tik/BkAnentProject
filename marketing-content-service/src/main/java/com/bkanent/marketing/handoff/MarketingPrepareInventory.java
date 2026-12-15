package com.bkanent.marketing.handoff;

import com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof;
import com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.PrepareAnchor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;

/** 营销原计划的只读局部正本；必须由同案授权服务在自己的只读快照内调用。 */
final class MarketingPrepareInventory {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    MarketingPrepareInventory(JdbcTemplate jdbc,ObjectMapper json) { this.jdbc=jdbc; this.json=json; }

    List<PrepareAnchor> read(MarketingRecoveryInventoryProof.Scope scope,long cutoff) {
        // 只按原经办取候选；先过滤原部门会掩盖无原范围的老工作。
        var rows=jdbc.query("""
                SELECT w.task_id,w.department_id,w.stage,w.wait_json,w.frozen_state_json,w.expires_ms,
                    r.command_hash,r.result_json,o.company_id,o.department_id,o.actor_user_id,o.command_hash,
                    o.content_id,o.content_revision,o.content_hash,o.result_message_id,o.plan_id,o.plan_version,o.snapshot_hash,
                    EXISTS(SELECT 1 FROM marketing_publication_delivery_attempt a WHERE a.task_id=w.task_id)
                  FROM marketing_publication_workflow w
                  LEFT JOIN marketing_publication_workflow_receipt r ON r.task_id=w.task_id AND r.message_id=w.task_id
                  LEFT JOIN marketing_publication_prepare_origin o ON o.task_id=r.task_id AND o.message_id=r.message_id
                 WHERE w.actor_user_id=? ORDER BY w.task_id LIMIT ?
                """,(rs,n)->new Candidate(rs.getString(1),rs.getLong(2),rs.getString(3),rs.getString(4),rs.getString(5),
                rs.getLong(6),rs.getString(7),rs.getString(8),rs.getObject(9,Long.class),rs.getObject(10,Long.class),
                rs.getObject(11,Long.class),rs.getString(12),rs.getString(13),rs.getLong(14),rs.getString(15),
                rs.getString(16),rs.getString(17),rs.getLong(18),rs.getString(19),rs.getBoolean(20)),
                scope.outgoing(),MarketingRecoveryInventoryProof.LIMIT+1);
        if(rows.size()>MarketingRecoveryInventoryProof.LIMIT) return null;
        var result=new ArrayList<PrepareAnchor>();
        for(var row:rows) {
            if ("DONE".equals(row.stage()) || "WAITING_LOGIN".equals(row.stage())) continue;
            if (!"WAITING_CONFIRM".equals(row.stage())) return null;
            try {
                JsonNode receipt=json.readTree(row.result()),wait=json.readTree(row.waitJson()),frozen=json.readTree(row.frozen());
                if ("marketing.publish.republish".equals(receipt.path("action").textValue())) continue;
                if (row.company()==null || row.company()<1 || row.owner()==null || row.owner()!=scope.outgoing()
                        || row.department()==null || row.department()!=row.workflowDepartment()
                        || row.commandHash()==null || !row.commandHash().equals(row.originHash())) return null;
                if (row.company()!=scope.company() || row.department()!=scope.department()) continue;
                if (row.attempted() || row.until()<=cutoff || !receipt.equals(wait)
                        || !"WAITING_HUMAN".equals(receipt.path("status").textValue())
                        || !"marketing.publish.prepare".equals(receipt.path("action").textValue())
                        || !"marketing.confirm-publish".equals(receipt.at("/payload/humanAction").textValue())
                        || !row.task().equals(receipt.path("inReplyTo").textValue())
                        || !row.resultId().equals(receipt.path("messageId").textValue())) return null;
                var view=receipt.at("/payload/view");
                var draft=view.at("/approvedDraft/draft/ref");
                var plan=view.path("ref");
                if (!view.equals(frozen.path("view")) || !row.draft().equals(draft.path("contentId").textValue())
                        || row.revision()!=draft.path("revision").longValue() || !row.draftHash().equals(draft.path("contentHash").textValue())
                        || !row.plan().equals(plan.path("planId").textValue()) || row.planVersion()!=plan.path("planVersion").longValue()
                        || !row.snapshot().equals(plan.path("snapshotHash").textValue())) return null;
                // 原计划绑定被收回或换版后，不再证明仍可交接的有效待确认项。
                // 只核原经办当次绑定，不要求接手人拥有发布权限，也不读取渠道凭据或建立外部连接。
                if (!currentOriginalBinding(scope,frozen,view.path("target"))) return null;
                var approved=view.path("approvedDraft");
                Integer heads=jdbc.queryForObject("""
                        SELECT COUNT(*) FROM marketing_workflow_draft d JOIN marketing_workflow_draft_revision v
                          ON v.content_id=d.content_id AND v.revision_no=d.current_revision
                        JOIN marketing_workflow_draft_approval a ON a.content_id=v.content_id AND a.revision_no=v.revision_no
                        WHERE v.content_id=? AND v.revision_no=? AND v.content_hash=? AND a.approval_id=?
                        """,Integer.class,row.draft(),row.revision(),row.draftHash(),approved.path("approvalId").textValue());
                if (!Integer.valueOf(1).equals(heads)) return null;
                result.add(new PrepareAnchor(row.task(),row.commandHash(),row.draft(),row.revision(),row.draftHash(),
                        row.plan(),row.planVersion(),row.snapshot(),row.resultId()));
            } catch (com.fasterxml.jackson.core.JsonProcessingException | IllegalArgumentException | NullPointerException malformed) {
                return null;
            }
        }
        return List.copyOf(result);
    }

    private boolean currentOriginalBinding(MarketingRecoveryInventoryProof.Scope scope,JsonNode frozen,JsonNode target) {
        long binding=frozen.path("bindingVersion").longValue();
        String account=target.path("accountId").asText();
        if (binding<1 || !account.matches("[1-9][0-9]{0,18}")
                || !Long.toString(scope.department()).equals(target.path("departmentId").asText())
                || !"XIAOHONGSHU".equals(target.path("platform").textValue())) return false;
        var current=jdbc.queryForObject("""
                SELECT COUNT(*) FROM marketing_department_channel c
                JOIN marketing_campaign_account a ON a.id=c.account_id
                JOIN marketing_department_channel_grant g ON g.account_id=c.account_id AND g.binding_version=c.binding_version
                WHERE c.account_id=? AND c.department_id=? AND c.binding_version=? AND c.active=1
                    AND a.active=1 AND a.platform='XIAOHONGSHU' AND a.data_mode='REAL'
                    AND c.external_user_id=a.external_account_ref
                    AND g.actor_user_id=? AND g.operation='PUBLISH' AND g.active=1
                """,Integer.class,Long.parseLong(account),scope.department(),binding,scope.outgoing());
        return Integer.valueOf(1).equals(current);
    }

    static void requirePrepareReceiptMatch(MarketingRecoveryInventoryProof.Request request,
            List<PrepareAnchor> before,List<PrepareAnchor> after,MarketingRecoveryInventoryProof.PrepareItem selected) {
        if (before==null || !before.equals(after) || before.stream().filter(anchor->
                MarketingRecoveryInventoryProof.prepareJoin(request,anchor).equals(selected.challengeJoin())).count()!=1) {
            throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.CONTEXT_CONFLICT);
        }
    }

    static MarketingHandoffReceiptAudit.SourceItems reconcile(MarketingRecoveryInventoryProof.Request request,
            List<PrepareAnchor> before,List<PrepareAnchor> after,MarketingRecoveryInventoryProof.PrepareProof agent) {
        final String source="AGENT_PUBLICATION_PREPARE_WAIT";
        var joins=new java.util.HashSet<String>();
        if (before==null || !before.equals(after) || agent.coverage()==MarketingRecoveryInventoryProof.ReviewCoverage.UNPROVEN
                || before.size()!=agent.items().size() || before.stream().anyMatch(a->!joins.add(MarketingRecoveryInventoryProof.prepareJoin(request,a)))
                || !joins.equals(agent.items().stream().map(MarketingRecoveryInventoryProof.PrepareItem::challengeJoin)
                        .collect(java.util.stream.Collectors.toSet()))) {
            return new MarketingHandoffReceiptAudit.SourceItems(source,MarketingHandoffReceiptAudit.SourceCoverage.UNPROVEN,
                    List.of(),List.of());
        }
        var rows=agent.items().stream().map(item->new MarketingHandoffReceiptAudit.SourceItem(
                item.opaqueRef(),item.versionDigest(),false,null,null)).toList();
        return new MarketingHandoffReceiptAudit.SourceItems(source,rows.isEmpty()?MarketingHandoffReceiptAudit.SourceCoverage.PROVEN_EMPTY
                :MarketingHandoffReceiptAudit.SourceCoverage.EXACT_ITEMS,rows,
                rows.stream().map(MarketingHandoffReceiptAudit.SourceItem::opaqueRef).toList());
    }

    private record Candidate(String task,long workflowDepartment,String stage,String waitJson,String frozen,long until,
            String commandHash,String result,Long company,Long department,Long owner,String originHash,String draft,
            long revision,String draftHash,String resultId,String plan,long planVersion,String snapshot,boolean attempted) { }
}
