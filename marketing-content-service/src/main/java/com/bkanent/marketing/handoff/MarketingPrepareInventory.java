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
        var rows=candidates(scope.outgoing(),MarketingRecoveryInventoryProof.LIMIT);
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

    private List<Candidate> candidates(long owner,int limit) {
        // 只按原经办取候选；先过滤原部门会掩盖无原范围的老工作。
        return jdbc.query("""
                SELECT w.task_id,w.department_id,w.stage,w.wait_json,w.frozen_state_json,w.expires_ms,
                    r.command_hash,r.result_json,o.company_id,o.department_id,o.actor_user_id,o.command_hash,
                    o.content_id,o.content_revision,o.content_hash,o.result_message_id,o.plan_id,o.plan_version,o.snapshot_hash,
                    EXISTS(SELECT 1 FROM marketing_publication_delivery_attempt a WHERE a.task_id=w.task_id),w.run_id
                  FROM marketing_publication_workflow w
                  LEFT JOIN marketing_publication_workflow_receipt r ON r.task_id=w.task_id AND r.message_id=w.task_id
                  LEFT JOIN marketing_publication_prepare_origin o ON o.task_id=r.task_id AND o.message_id=r.message_id
                 WHERE w.actor_user_id=? ORDER BY w.task_id LIMIT ?
                """,(rs,n)->new Candidate(rs.getString(1),rs.getLong(2),rs.getString(3),rs.getString(4),rs.getString(5),
                rs.getLong(6),rs.getString(7),rs.getString(8),rs.getObject(9,Long.class),rs.getObject(10,Long.class),
                rs.getObject(11,Long.class),rs.getString(12),rs.getString(13),rs.getLong(14),rs.getString(15),
                rs.getString(16),rs.getString(17),rs.getLong(18),rs.getString(19),rs.getBoolean(20),rs.getString(21)),
                owner,limit+1);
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

    HrPlans observeOriginalPlans(long owner,long company,long asOf) {
        final int bound=64;
        var rows=candidates(owner,bound);
        if (rows.size()>bound) return new HrPlans(false,0,0,List.of());
        var proven=new ArrayList<HrPlan>();
        int missing=0,outside=0;
        var byDepartment=new java.util.HashMap<Long,List<com.bkanent.marketing.campaign.PublicationHandoffQueueLedger.Item>>();
        for (var row:rows) {
            try {
                var receipt=json.readTree(row.result());
                if (receipt==null) { missing++; continue; }
                if ("marketing.publish.republish".equals(receipt.path("action").textValue())) {
                    // 重发是独立授权和因果链，不借首发账源；这里只标出尚须核对。
                    outside++; continue;
                }
                var frozen=json.readTree(row.frozen());
                if (frozen==null || row.company()==null || row.company()!=company || row.owner()==null || row.owner()!=owner
                        || row.department()==null || row.department()<1 || row.department()!=row.workflowDepartment()
                        || row.commandHash()==null || !row.commandHash().equals(row.originHash())
                        || !"marketing.publish.prepare".equals(receipt.path("action").textValue())
                        || !"WAITING_HUMAN".equals(receipt.path("status").textValue())
                        || !"marketing.confirm-publish".equals(receipt.at("/payload/humanAction").textValue())
                        || !row.task().equals(receipt.path("inReplyTo").textValue())
                        || !java.util.Objects.equals(row.run(),receipt.path("workflowId").textValue())
                        || !row.resultId().equals(receipt.path("messageId").textValue())
                        || !java.util.Set.of("WAITING_CONFIRM","WAITING_LOGIN","DISPATCHING","DONE").contains(row.stage())) { missing++; continue; }
                var view=receipt.at("/payload/view"); var draft=view.at("/approvedDraft/draft/ref"); var plan=view.path("ref");
                var target=view.path("target"); long binding=frozen.path("bindingVersion").longValue();
                var account=target.path("accountId").asText();
                if (binding<1 || row.until()<1 || !account.matches("[1-9][0-9]{0,18}")
                        || !"XIAOHONGSHU".equals(target.path("platform").textValue())
                        || !Long.toString(row.department()).equals(target.path("departmentId").textValue())
                        || !view.equals(frozen.path("view")) || !row.draft().equals(draft.path("contentId").textValue())
                        || row.revision()!=draft.path("revision").longValue() || !row.draftHash().equals(draft.path("contentHash").textValue())
                        || !row.plan().equals(plan.path("planId").textValue()) || row.planVersion()!=plan.path("planVersion").longValue()
                        || !row.snapshot().equals(plan.path("snapshotHash").textValue()) || !hash(row.commandHash())
                        || !hash(row.snapshot()) || !hash(row.draftHash()) || !frozen.path("rightIds").isArray() || frozen.has("correction")) { missing++; continue; }
                var viewWithoutHash=(com.fasterxml.jackson.databind.node.ObjectNode)view.deepCopy();
                ((com.fasterxml.jackson.databind.node.ObjectNode)viewWithoutHash.path("ref")).remove("snapshotHash");
                boolean queue="ROCKETMQ".equals(view.path("deliveryMode").textValue());
                if (view.has("deliveryMode") && !queue) { missing++; continue; }
                long originalDeadline=java.time.Instant.parse(receipt.at("/payload/expiresAt").asText()).toEpochMilli();
                if (originalDeadline<1 || row.until()>originalDeadline) { missing++; continue; }
                var reconstruct=json.createObjectNode().put("bindingVersion",binding).put("expiresMs",originalDeadline);
                if (queue) reconstruct.put("deliveryMode","ROCKETMQ");
                reconstruct.set("plan",viewWithoutHash); reconstruct.set("rights",frozen.path("rightIds"));
                if (!row.snapshot().equals(com.bkanent.marketing.campaign.CampaignHash.sha256(
                        com.bkanent.marketing.campaign.CampaignHash.canonicalJson(json.convertValue(reconstruct,java.util.Map.class),json)))) { missing++; continue; }
                var local=HrPlanLocal.OTHER_DELIVERY_OR_STAGE_UNVERIFIED;
                if (queue && "WAITING_CONFIRM".equals(row.stage())) {
                    local=HrPlanLocal.CURRENT_LOCAL_QUEUE_FACTS_NOT_MATCHED;
                    if (row.until()>asOf && !row.attempted() && row.waitJson()!=null && receipt.equals(json.readTree(row.waitJson()))) {
                        long accountId=Long.parseLong(account);
                        local=localQueueFacts(owner,row,accountId,binding,asOf,byDepartment)
                                ?HrPlanLocal.CURRENT_LOCAL_QUEUE_FACTS_MATCH_NOT_AUTHORIZATION:HrPlanLocal.CURRENT_LOCAL_QUEUE_FACTS_NOT_MATCHED;
                    }
                }
                com.bkanent.common.authz.HrHandoffAgentPrepareRpc.Anchor firstWait=null;
                if ("WAITING_CONFIRM".equals(row.stage()) && row.until()==originalDeadline && originalDeadline>asOf
                        && !row.attempted() && row.waitJson()!=null && receipt.equals(json.readTree(row.waitJson()))) {
                    firstWait=new com.bkanent.common.authz.HrHandoffAgentPrepareRpc.Anchor(row.department(),row.task(),row.commandHash(),
                            row.draft(),row.revision(),row.draftHash(),row.plan(),row.planVersion(),row.snapshot(),row.resultId(),originalDeadline);
                }
                var original=new com.bkanent.common.authz.HrHandoffAgentPrepareRpc.Anchor(row.department(),row.task(),row.commandHash(),
                        row.draft(),row.revision(),row.draftHash(),row.plan(),row.planVersion(),row.snapshot(),row.resultId(),originalDeadline);
                proven.add(new HrPlan(row.task(),row.department(),row.stage(),row.snapshot(),row.resultId(),originalDeadline,local,firstWait,original));
            } catch (com.fasterxml.jackson.core.JsonProcessingException | IllegalArgumentException | NullPointerException | ClassCastException | java.time.DateTimeException malformed) {
                missing++;
            }
        }
        return new HrPlans(true,missing,outside,List.copyOf(proven));
    }

    private boolean localQueueFacts(long owner,Candidate row,long account,long binding,long asOf,
            java.util.Map<Long,List<com.bkanent.marketing.campaign.PublicationHandoffQueueLedger.Item>> byDepartment) {
        var at=java.time.Instant.ofEpochMilli(asOf);
        if (!byDepartment.containsKey(row.department()) && byDepartment.size()>=8) return false;
        var target=new com.bkanent.marketing.campaign.PublicationHandoffQueueLedger.Target(
                com.bkanent.marketing.campaign.VerifiedPublicationPort.Queue.LEDGER_PLATFORM,account,row.draft());
        try {
            var actual=byDepartment.computeIfAbsent(row.department(),dep->
                    com.bkanent.marketing.campaign.PublicationHandoffQueueLedger.read(jdbc,owner,dep,at,at)).stream()
                    .filter(e->e.target().equals(target)).toList();
            var exact=new com.bkanent.marketing.campaign.PublicationHandoffQueueLedger.Plan(row.task(),binding,row.plan(),row.planVersion(),
                    row.snapshot(),row.revision(),row.draftHash(),row.until());
            if (actual.size()!=1 || !actual.get(0).plans().equals(List.of(exact))) return false;
            // 其它投递模式已有原尝试时也不将本项标为当前证据齐备；入队从不等同外部发布。
            if (!Integer.valueOf(0).equals(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM marketing_publication_delivery_attempt
                    WHERE account_id=? AND content_id=? AND platform IN ('XIAOHONGSHU','PUBLICATION_MQ')
                    """,Integer.class,account,row.draft()))) return false;
            return com.bkanent.marketing.campaign.PublicationHandoffBeforeSend.matchesListingWaitingReceipt(
                    jdbc,json,owner,row.department(),actual.get(0),false);
        } catch (org.springframework.dao.DataAccessException | com.bkanent.common.authz.AuthzException absent) { return false; }
    }

    private static boolean hash(String value) { return value!=null && value.matches("[a-f0-9]{64}"); }
    enum HrPlanLocal { OTHER_DELIVERY_OR_STAGE_UNVERIFIED, CURRENT_LOCAL_QUEUE_FACTS_NOT_MATCHED,
        CURRENT_LOCAL_QUEUE_FACTS_MATCH_NOT_AUTHORIZATION }
    record HrPlan(String task,long department,String stage,String frozenDigest,String originalReceipt,long originalDeadline,HrPlanLocal local,com.bkanent.common.authz.HrHandoffAgentPrepareRpc.Anchor firstWait,
            com.bkanent.common.authz.HrHandoffAgentPrepareRpc.Anchor original) {
        @Override public String toString() { return "HrHistoricalPublicationPlan[受限]"; }
    }
    record HrPlans(boolean withinBound,int missing,int otherFamily,List<HrPlan> verified) { }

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
            long revision,String draftHash,String resultId,String plan,long planVersion,String snapshot,boolean attempted,String run) { }
}
