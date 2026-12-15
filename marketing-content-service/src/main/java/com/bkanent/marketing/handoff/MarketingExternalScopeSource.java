package com.bkanent.marketing.handoff;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

/** 旧外部结果只用同一原尝试，不把在站登记核实等同外发、失权或允许重发。 */
final class MarketingExternalScopeSource {
    private static final int LIMIT=500;
    private MarketingExternalScopeSource() { }

    record Work(MarketingHandoffExternalResolution.Item item,String receipt,boolean currentManager) { }
    record Board(List<Work> items,boolean complete) { }

    static Board read(JdbcTemplate jdbc,ObjectMapper json,long company,long department,long owner,long receiver,Instant asOf,
                      List<MarketingHandoffExternalResolution.Item> exactCut) {
        final List<Origin> rows;
        try {
            // 原经办人整人有界候选：先展开，未证旧行不被部门/公司正向过滤成零。
            rows=jdbc.query("""
                    SELECT a.attempt_id,a.receipt_id,a.department_id AS attempt_dept,a.status,a.attempt_version,
                           a.account_id,a.binding_version,a.task_id,a.message_id,
                           o.company_id,o.department_id,o.actor_user_id,o.command_hash,
                           r.command_hash AS result_hash,r.result_json,w.frozen_state_json,
                           a.plan_id,a.plan_version,a.snapshot_hash,a.content_id,a.content_revision,a.content_hash,
                           EXISTS(SELECT 1 FROM marketing_publication_delivery_verification v WHERE v.attempt_id=a.attempt_id) AS verified,
                           EXISTS(SELECT 1 FROM marketing_publication_delivery_correction q WHERE q.attempt_id=a.attempt_id) AS corrected,
                           EXISTS(SELECT 1 FROM marketing_department_channel ch JOIN marketing_department_channel_grant g
                               ON g.account_id=ch.account_id AND g.binding_version=ch.binding_version AND g.active=1
                               JOIN marketing_campaign_account ca ON ca.id=ch.account_id AND ca.active=1
                                 AND ca.platform='XIAOHONGSHU' AND ca.data_mode='REAL' AND ca.external_account_ref=ch.external_user_id
                              WHERE ch.account_id=a.account_id AND ch.binding_version=a.binding_version
                                AND ch.department_id=a.department_id AND ch.active=1 AND g.actor_user_id=? AND g.operation='MANAGE') AS manager
                      FROM marketing_publication_delivery_attempt a
                      LEFT JOIN marketing_publication_click_origin o ON o.attempt_id=a.attempt_id AND o.attempt_receipt_id=a.receipt_id
                          AND o.task_id=a.task_id AND o.message_id=a.message_id AND o.admission_kind='ATTEMPT_CLAIM'
                          AND o.operation='marketing.campaign.publish' AND o.plan_id=a.plan_id AND o.plan_version=a.plan_version
                          AND o.snapshot_hash=a.snapshot_hash AND o.content_id=a.content_id AND o.content_revision=a.content_revision
                          AND o.content_hash=a.content_hash
                      LEFT JOIN marketing_publication_workflow_receipt r ON r.task_id=o.task_id AND r.message_id=o.message_id
                      LEFT JOIN marketing_publication_workflow w ON w.task_id=a.task_id AND w.actor_user_id=a.actor_user_id
                           AND w.department_id=a.department_id
                     WHERE a.actor_user_id=? AND a.platform='XIAOHONGSHU'
                     ORDER BY a.attempt_id LIMIT ?
                    """,(rs,n)->new Origin(rs.getString("attempt_id"),rs.getString("receipt_id"),rs.getLong("attempt_dept"),
                    rs.getString("status"),rs.getLong("attempt_version"),rs.getLong("account_id"),rs.getLong("binding_version"),
                    rs.getString("task_id"),rs.getString("message_id"),rs.getObject("company_id",Long.class),
                    rs.getObject("department_id",Long.class),rs.getObject("actor_user_id",Long.class),rs.getString("command_hash"),
                    rs.getString("result_hash"),rs.getString("result_json"),rs.getString("frozen_state_json"),
                    rs.getString("plan_id"),rs.getLong("plan_version"),rs.getString("snapshot_hash"),rs.getString("content_id"),
                    rs.getLong("content_revision"),rs.getString("content_hash"),rs.getBoolean("verified"),
                    rs.getBoolean("corrected"),rs.getBoolean("manager")),receiver,owner,LIMIT+1);
        } catch (DataAccessException unavailable) { return new Board(List.of(),false); }
        if(rows.size()>LIMIT) return new Board(List.of(),false);
        boolean complete=true;
        var work=new ArrayList<Work>();
        for(var row:rows) {
            if ("SUCCEEDED".equals(row.status()) && !row.corrected() && !row.verified()) continue; // 不属待核；外发/失权另验。
            if ("FAILED".equals(row.status()) && !row.corrected() && !row.verified()) continue;
            if (row.company()==null || row.company()<1 || row.department()==null || row.department()!=row.attemptDept()
                    || row.actor()==null || row.actor()!=owner || !originalMatches(json,row)) {
                complete=false;
                continue;
            }
            if(row.company()!=company || row.department()!=department) continue;
            var exact=exactCut.stream().filter(item->item.attemptId().equals(row.attempt())
                    && item.attemptVersion()==row.attemptVersion()).toList();
            if(exact.size()!=1) {
                if(!row.verified()) complete=false; // 已核实原账不成为待办；关联后续的未知不当作已外发。
                continue;
            }
            work.add(new Work(exact.get(0),row.receipt(),row.manager()));
        }
        return new Board(List.copyOf(work),complete);
    }

    private static boolean originalMatches(ObjectMapper json,Origin row) {
        if(row.hash()==null || !row.hash().equals(row.resultHash()) || row.result()==null || row.frozen()==null
                || row.account()<1 || row.binding()<1 || row.attemptVersion()!=3) return false;
        try {
            JsonNode receipt=json.readTree(row.result()), frozen=json.readTree(row.frozen());
            var p=receipt.path("payload");
            var plan=frozen.at("/view/ref");
            var draft=frozen.at("/view/approvedDraft/draft/ref");
            return "marketing.publish.prepare".equals(receipt.path("action").textValue())
                    && row.message().equals(receipt.path("inReplyTo").textValue())
                    && "SUCCEEDED".equals(receipt.path("status").textValue()) && row.status().equals(p.path("status").textValue())
                    && row.attempt().equals(p.path("attemptId").textValue()) && row.receipt().equals(p.path("receiptId").textValue())
                    && row.attemptVersion()==p.path("attemptVersion").longValue() && plan.equals(p.path("plan"))
                    && row.plan().equals(plan.path("planId").textValue()) && row.planVersion()==plan.path("planVersion").longValue()
                    && row.snapshot().equals(plan.path("snapshotHash").textValue()) && row.content().equals(draft.path("contentId").textValue())
                    && row.revision()==draft.path("revision").longValue() && row.contentHash().equals(draft.path("contentHash").textValue())
                    && row.binding()==frozen.path("bindingVersion").longValue()
                    && Long.toString(row.account()).equals(frozen.at("/view/target/accountId").textValue())
                    && Long.toString(row.attemptDept()).equals(frozen.at("/view/target/departmentId").textValue())
                    && !"ROCKETMQ".equals(frozen.at("/view/deliveryMode").textValue());
        } catch (com.fasterxml.jackson.core.JsonProcessingException | IllegalArgumentException | NullPointerException invalid) { return false; }
    }

    private record Origin(String attempt,String receipt,long attemptDept,String status,long attemptVersion,long account,long binding,
            String task,String message,Long company,Long department,Long actor,String hash,String resultHash,String result,
            String frozen,String plan,long planVersion,String snapshot,String content,long revision,String contentHash,
            boolean verified,boolean corrected,boolean manager) { }
}
