package com.bkanent.marketing.handoff;

import com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof;
import com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.ClickAnchor;
import com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.ClickState;
import com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.PrepareAnchor;
import com.bkanent.common.authz.HrHandoffAgentPrepareRpc;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;

/** 同案原人工确认的营销账来源，只读，不会读取渠道会话或发送。 */
final class MarketingClickInventory {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    MarketingClickInventory(JdbcTemplate jdbc,ObjectMapper json) { this.jdbc=jdbc; this.json=json; }

    List<ClickAnchor> read(MarketingRecoveryInventoryProof.Scope scope,long cutoff) {
        var rows=readScoped(scope.outgoing(),scope.company(),scope.department(),cutoff,null);
        return rows==null?null:rows.stream().map(ScopedClick::anchor).toList();
    }

    List<HrHandoffAgentPrepareRpc.ClickFact> readHr(long owner,long company,long cutoff) {
        var first=new MarketingPrepareInventory(jdbc,json).observeOriginalPlans(owner,company,cutoff);
        if (!first.withinBound() || first.missing()!=0) return null;
        var origins=new java.util.HashMap<String,HrHandoffAgentPrepareRpc.Anchor>();
        for (var item:first.verified()) if (item.original()==null || origins.putIfAbsent(item.task(),item.original())!=null) return null;
        var rows=readScoped(owner,company,null,cutoff,origins);
        return rows==null?null:rows.stream().map(ScopedClick::hr).toList();
    }

    private List<ScopedClick> readScoped(long owner,long company,Long department,long cutoff,
            java.util.Map<String,HrHandoffAgentPrepareRpc.Anchor> roots) {
        // 原经办优先，有证异组织才排除；从回执/原准入/实际尝试的全候选入手。
        var rows=jdbc.query("""
                SELECT w.task_id,w.run_id,w.department_id AS workflow_dept,w.actor_user_id AS workflow_actor,w.stage,w.wait_json,w.frozen_state_json,w.expires_ms,
                    r.message_id,r.command_hash AS result_hash,r.result_json,
                    o.company_id,o.department_id,o.actor_user_id,o.operation,o.command_hash,o.wait_message_id,
                    o.content_id,o.content_revision,o.content_hash,o.plan_id,o.plan_version,o.snapshot_hash,o.admission_kind,
                    o.attempt_id AS origin_attempt,o.attempt_receipt_id,
                    a.attempt_id,a.receipt_id,a.status AS attempt_status,a.attempt_version,
                    a.content_id AS attempt_content,a.content_revision AS attempt_revision,a.content_hash AS attempt_hash,
                    a.plan_id AS attempt_plan,a.plan_version AS attempt_plan_version,a.snapshot_hash AS attempt_snapshot,
                    a.actor_user_id AS attempt_actor,a.department_id AS attempt_dept,a.external_id,a.platform,
                    EXISTS(SELECT 1 FROM marketing_publication_delivery_attempt h WHERE h.task_id=w.task_id) AS task_attempted,
                    EXISTS(SELECT 1 FROM marketing_publication_delivery_correction c WHERE c.attempt_id=a.attempt_id)
                    OR EXISTS(SELECT 1 FROM marketing_publication_delivery_verification v WHERE v.attempt_id=a.attempt_id) AS adjusted
                  FROM marketing_publication_workflow w
                  LEFT JOIN marketing_publication_workflow_receipt r ON r.task_id=w.task_id
                  LEFT JOIN marketing_publication_click_origin o ON o.task_id=r.task_id AND o.message_id=r.message_id
                  LEFT JOIN marketing_publication_delivery_attempt a ON a.task_id=r.task_id AND a.message_id=r.message_id
                 WHERE (w.actor_user_id=? OR (?=1 AND (
                     EXISTS(SELECT 1 FROM marketing_publication_click_origin a0 WHERE a0.task_id=w.task_id AND a0.actor_user_id=?)
                     OR EXISTS(SELECT 1 FROM marketing_publication_prepare_origin p0 WHERE p0.task_id=w.task_id AND p0.actor_user_id=?)
                     OR EXISTS(SELECT 1 FROM marketing_publication_delivery_attempt a1 WHERE a1.task_id=w.task_id AND a1.actor_user_id=?))))
                 ORDER BY w.task_id,r.message_id LIMIT ?
                """,(rs,n)->new Candidate(rs.getString("task_id"),rs.getString("run_id"),rs.getLong("workflow_dept"),rs.getLong("workflow_actor"),rs.getString("stage"),
                rs.getString("wait_json"),rs.getString("frozen_state_json"),rs.getLong("expires_ms"),rs.getString("message_id"),
                rs.getString("result_hash"),rs.getString("result_json"),rs.getObject("company_id",Long.class),
                rs.getObject("department_id",Long.class),rs.getObject("actor_user_id",Long.class),rs.getString("operation"),
                rs.getString("command_hash"),rs.getString("wait_message_id"),rs.getString("content_id"),
                rs.getLong("content_revision"),rs.getString("content_hash"),rs.getString("plan_id"),rs.getLong("plan_version"),
                rs.getString("snapshot_hash"),rs.getString("admission_kind"),rs.getString("origin_attempt"),
                rs.getString("attempt_receipt_id"),rs.getString("attempt_id"),rs.getString("receipt_id"),rs.getString("attempt_status"),
                rs.getLong("attempt_version"),rs.getString("attempt_content"),rs.getLong("attempt_revision"),
                rs.getString("attempt_hash"),rs.getString("attempt_plan"),rs.getLong("attempt_plan_version"),
                rs.getString("attempt_snapshot"),rs.getLong("attempt_actor"),rs.getLong("attempt_dept"),
                rs.getString("external_id"),rs.getString("platform"),rs.getBoolean("adjusted"),rs.getBoolean("task_attempted")),
                owner,roots==null?0:1,owner,owner,owner,(roots==null?MarketingRecoveryInventoryProof.LIMIT:64)+1);
        if (rows.size()>(roots==null?MarketingRecoveryInventoryProof.LIMIT:64)) return null;
        var result=new ArrayList<ScopedClick>();
        for (var row:rows) {
            if (row.message()==null || row.result()==null || "DISPATCHING".equals(row.stage())
                    || (roots!=null && row.workflowActor()!=owner)) return null;
            try {
                var receipt=json.readTree(row.result());
                if (row.task().equals(row.message()) || "marketing.publish.republish".equals(receipt.path("action").textValue())) continue;
                if (!"marketing.publish.prepare".equals(receipt.path("action").textValue())
                        || !row.message().equals(receipt.path("inReplyTo").textValue())) return null;
                String status=receipt.path("status").textValue();
                String human=receipt.at("/payload/humanAction").textValue();
                if (row.company()==null && row.attempt()==null && "WAITING_HUMAN".equals(status)
                        && "marketing.confirm-publish".equals(human)) continue; // 已核原响应明确进入手工确认，不等于已点击。
                if (row.company()==null || row.company()<1 || row.department()==null || row.department()!=row.workflowDept()
                        || row.actor()==null || row.actor()!=owner || row.commandHash()==null
                        || !row.commandHash().equals(row.resultHash()) || !"marketing.campaign.publish".equals(row.operation())) return null;
                if (department!=null && (row.company()!=company || !department.equals(row.department()))) continue;
                if (roots!=null && (row.company()!=company || row.department()<1)) return null;
                var frozen=json.readTree(row.frozen()).path("view");
                var plan=frozen.path("ref");
                var draft=frozen.at("/approvedDraft/draft/ref");
                if (!row.plan().equals(plan.path("planId").textValue()) || row.planVersion()!=plan.path("planVersion").longValue()
                        || !row.snapshot().equals(plan.path("snapshotHash").textValue()) || !row.draft().equals(draft.path("contentId").textValue())
                        || row.revision()!=draft.path("revision").longValue() || !row.draftHash().equals(draft.path("contentHash").textValue())) return null;
                ClickState state;
                String attempt=null,attemptReceipt=null; long deadline=0;
                if ("WAIT_LOGIN".equals(row.kind()) && "WAITING_HUMAN".equals(status) && "marketing.restore-channel-login".equals(human)) {
                    if (row.attempt()!=null || row.originAttempt()!=null || row.originReceipt()!=null
                            || !plan.equals(receipt.at("/payload/view/plan"))) return null;
                    if (!"WAITING_LOGIN".equals(row.stage()) || !receipt.equals(json.readTree(row.waitJson()))) {
                        if (roots!=null) return null;
                        continue;
                    }
                    deadline=java.time.Instant.parse(receipt.at("/payload/expiresAt").textValue()).toEpochMilli();
                    if (roots!=null) {
                        // HR 两端必须看同一最早期限；旧仅一字段的记录不可推定视图窗口。
                        deadline=Math.min(row.until(),Math.min(deadline,
                                java.time.Instant.parse(receipt.at("/payload/view/expiresAt").textValue()).toEpochMilli()));
                    }
                    if (row.until()<=cutoff || deadline<=cutoff || !currentDraft(row,frozen) || (roots!=null && row.taskAttempted())) return null;
                    state=ClickState.WAIT_LOGIN_NO_ATTEMPT;
                } else if ("ATTEMPT_CLAIM".equals(row.kind()) && "DONE".equals(row.stage())
                        && !row.adjusted() && "OUTCOME_UNKNOWN".equals(row.attemptStatus()) && row.attemptVersion()==3
                        && row.attempt()!=null && row.attempt().equals(row.originAttempt()) && row.externalId()==null
                        && row.originReceipt()!=null && row.originReceipt().equals(row.attemptReceipt())
                        && row.attemptActor()==owner && row.attemptDept()==row.department()
                        && row.plan().equals(row.attemptPlan()) && row.planVersion()==row.attemptPlanVersion()
                        && row.snapshot().equals(row.attemptSnapshot()) && row.draft().equals(row.attemptContent())
                        && row.revision()==row.attemptRevision() && row.draftHash().equals(row.attemptHash())) {
                    boolean queue="PUBLICATION_MQ".equals(row.platform());
                    if (queue ? !("FAILED".equals(status) && "PUBLICATION_QUEUE_OUTCOME_UNKNOWN".equals(receipt.at("/payload/code").textValue())
                            && row.attempt().equals(receipt.at("/payload/diagnosticId").textValue()))
                            : !("SUCCEEDED".equals(status) && "OUTCOME_UNKNOWN".equals(receipt.at("/payload/status").textValue())
                            && row.attempt().equals(receipt.at("/payload/attemptId").textValue())
                            && row.attemptReceipt().equals(receipt.at("/payload/receiptId").textValue())
                            && plan.equals(receipt.at("/payload/plan")))) return null;
                    attempt=row.attempt();
                    attemptReceipt=queue?null:row.attemptReceipt();
                    state=ClickState.OUTCOME_UNKNOWN;
                } else return null; // 没接物理 Broker 证明；ENQUEUED 或外链旧结果保持未证。
                var original=new PrepareAnchor(row.task(),row.commandHash(),row.draft(),row.revision(),row.draftHash(),
                        row.plan(),row.planVersion(),row.snapshot(),receipt.path("messageId").textValue());
                var anchor=new ClickAnchor(state,original,row.message(),row.waitMessage(),attempt,attemptReceipt);
                HrHandoffAgentPrepareRpc.ClickFact hr=null;
                if (roots!=null) {
                    var first=roots.get(row.task());
                    if (!"RESULT".equals(receipt.path("kind").textValue()) || !java.util.Objects.equals(row.run(),receipt.path("workflowId").textValue()) || first==null || first.department()!=row.department()
                            || !first.receipt().equals(row.waitMessage()) || !first.draft().equals(row.draft()) || first.revision()!=row.revision()
                            || !first.draftHash().equals(row.draftHash()) || !first.plan().equals(row.plan())
                            || first.planVersion()!=row.planVersion() || !first.snapshot().equals(row.snapshot())) return null;
                    if (row.until()!=first.deadlineMillis() || (deadline!=0 && deadline>first.deadlineMillis())) return null;
                    hr=new HrHandoffAgentPrepareRpc.ClickFact(state==ClickState.WAIT_LOGIN_NO_ATTEMPT
                            ?HrHandoffAgentPrepareRpc.ClickStage.ORIGINAL_WAIT_LOGIN:HrHandoffAgentPrepareRpc.ClickStage.ORIGINAL_OUTCOME_UNKNOWN,
                            first,row.message(),row.waitMessage(),row.commandHash(),original.result(),attempt,attemptReceipt,deadline);
                }
                result.add(new ScopedClick(anchor,hr));
            } catch (com.fasterxml.jackson.core.JsonProcessingException | java.time.DateTimeException
                    | IllegalArgumentException | NullPointerException malformed) { return null; }
        }
        return List.copyOf(result);
    }

    private boolean currentDraft(Candidate row,JsonNode frozen) {
        Integer heads=jdbc.queryForObject("""
                SELECT COUNT(*) FROM marketing_workflow_draft d JOIN marketing_workflow_draft_revision v
                  ON v.content_id=d.content_id AND v.revision_no=d.current_revision
                JOIN marketing_workflow_draft_approval a ON a.content_id=v.content_id AND a.revision_no=v.revision_no
                WHERE v.content_id=? AND v.revision_no=? AND v.content_hash=? AND a.approval_id=?
                """,Integer.class,row.draft(),row.revision(),row.draftHash(),
                frozen.at("/approvedDraft/approvalId").textValue());
        return Integer.valueOf(1).equals(heads);
    }

    static List<MarketingHandoffReceiptAudit.SourceItems> reconcile(MarketingRecoveryInventoryProof.Request request,
            List<ClickAnchor> before,List<ClickAnchor> after,MarketingRecoveryInventoryProof.ClickProof agent) {
        var joins=new java.util.HashSet<String>();
        boolean unproven=before==null || !before.equals(after) || agent.coverage()==MarketingRecoveryInventoryProof.ReviewCoverage.UNPROVEN
                || before.size()!=agent.items().size()
                || before.stream().anyMatch(a->!joins.add(MarketingRecoveryInventoryProof.clickJoin(request,a)))
                || !joins.equals(agent.items().stream().map(MarketingRecoveryInventoryProof.ClickItem::challengeJoin)
                        .collect(java.util.stream.Collectors.toSet()));
        var result=new ArrayList<MarketingHandoffReceiptAudit.SourceItems>();
        for (var state:ClickState.values()) {
            var rows=unproven?List.<MarketingHandoffReceiptAudit.SourceItem>of()
                    :agent.items().stream().filter(i->i.state()==state).map(i->new MarketingHandoffReceiptAudit.SourceItem(
                            i.opaqueRef(),i.versionDigest(),false,null,null)).toList();
            result.add(new MarketingHandoffReceiptAudit.SourceItems("AGENT_PUBLICATION_"+state.name(),
                    unproven?MarketingHandoffReceiptAudit.SourceCoverage.UNPROVEN
                        :rows.isEmpty()?MarketingHandoffReceiptAudit.SourceCoverage.PROVEN_EMPTY
                        :MarketingHandoffReceiptAudit.SourceCoverage.EXACT_ITEMS,rows,
                    rows.stream().map(MarketingHandoffReceiptAudit.SourceItem::opaqueRef).toList()));
        }
        return List.copyOf(result);
    }

    static List<MarketingHandoffReceiptAudit.SourceItems> withoutExternalDuplicates(MarketingRecoveryInventoryProof.Request scope,
            List<ClickAnchor> local,MarketingRecoveryInventoryProof.ClickProof signed,
            List<MarketingHandoffReceiptAudit.SourceItems> rows,List<MarketingHandoffReceiptAudit.ExternalJoin> external) {
        if (local==null || external.isEmpty()) return rows;
        var joins=local.stream().filter(a->a.state()==ClickState.OUTCOME_UNKNOWN && a.receipt()!=null
                && external.contains(new MarketingHandoffReceiptAudit.ExternalJoin(a.attempt(),a.receipt())))
                .map(a->MarketingRecoveryInventoryProof.clickJoin(scope,a)).collect(java.util.stream.Collectors.toSet());
        var duplicateRefs=signed.items().stream().filter(i->joins.contains(i.challengeJoin()))
                .map(MarketingRecoveryInventoryProof.ClickItem::opaqueRef).collect(java.util.stream.Collectors.toSet());
        // 两端已证同一原尝试及原回执时，只保留真正可以收讫的待核业务项，不能重复积累缺签。
        return rows.stream().map(row->{
            if (!"AGENT_PUBLICATION_OUTCOME_UNKNOWN".equals(row.source())
                    || row.coverage()!=MarketingHandoffReceiptAudit.SourceCoverage.EXACT_ITEMS) return row;
            var items=row.items().stream().filter(i->!duplicateRefs.contains(i.opaqueRef())).toList();
            return new MarketingHandoffReceiptAudit.SourceItems(row.source(),items.isEmpty()
                    ?MarketingHandoffReceiptAudit.SourceCoverage.PROVEN_EMPTY:row.coverage(),items,
                    row.missingRefs().stream().filter(i->!duplicateRefs.contains(i)).toList());
        }).toList();
    }

    private record ScopedClick(ClickAnchor anchor,HrHandoffAgentPrepareRpc.ClickFact hr) { }

    private record Candidate(String task,String run,long workflowDept,long workflowActor,String stage,String waitJson,String frozen,long until,String message,
            String resultHash,String result,Long company,Long department,Long actor,String operation,String commandHash,String waitMessage,
            String draft,long revision,String draftHash,String plan,long planVersion,String snapshot,String kind,String originAttempt,
            String originReceipt,String attempt,String attemptReceipt,String attemptStatus,long attemptVersion,String attemptContent,
            long attemptRevision,String attemptHash,String attemptPlan,long attemptPlanVersion,String attemptSnapshot,long attemptActor,
            long attemptDept,String externalId,String platform,boolean adjusted,boolean taskAttempted) { }
}
