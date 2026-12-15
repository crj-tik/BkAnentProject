package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/** 历史外部尝试的未结读取，不触发登录、核实、重新确认或投递。 */
final class MarketingHandoffExternalResolution {
    private static final int LIMIT=500;

    private MarketingHandoffExternalResolution() { }

    static List<Item> read(JdbcTemplate jdbc,long owner,long department,Instant asOf) {
        var rows=jdbc.query("""
                SELECT a.attempt_id,a.receipt_id,a.account_id,a.binding_version,a.plan_id,a.plan_version,
                    a.snapshot_hash,a.content_id,a.content_revision,a.content_hash,a.status,a.attempt_version,
                    a.recorded_at,w.task_id AS workflow,c.correction_id,c.attempt_version AS correction_version,
                    c.previous_status AS correction_previous,c.decision,c.recorded_at AS correction_at,
                    v.verification_id,v.attempt_version AS verification_version,v.previous_status AS verification_previous,
                    v.recorded_at AS verification_at,link.attempt_id AS linked,n.attempt_id AS successor,
                    n.actor_user_id AS successor_actor,n.department_id AS successor_department,n.account_id AS successor_account,
                    n.binding_version AS successor_binding,n.platform AS successor_platform,n.content_id AS successor_content,
                    n.status AS successor_status,n.attempt_version AS successor_version,
                    (SELECT COUNT(*) FROM marketing_publication_delivery_correction z WHERE z.attempt_id=a.attempt_id) AS corrections,
                    (SELECT COUNT(*) FROM marketing_publication_delivery_verification z WHERE z.attempt_id=a.attempt_id) AS verifications
                FROM marketing_publication_delivery_attempt a
                LEFT JOIN marketing_publication_workflow w ON w.task_id=a.task_id AND w.actor_user_id=a.actor_user_id
                    AND w.department_id=a.department_id
                LEFT JOIN marketing_publication_delivery_correction c ON c.attempt_id=a.attempt_id
                LEFT JOIN marketing_publication_delivery_verification v ON v.attempt_id=a.attempt_id
                LEFT JOIN marketing_publication_delivery_resend link ON link.correction_id=c.correction_id
                LEFT JOIN marketing_publication_delivery_attempt n ON n.attempt_id=link.attempt_id
                WHERE a.actor_user_id=? AND a.department_id=? AND a.platform='XIAOHONGSHU'
                    AND (a.status='OUTCOME_UNKNOWN' OR c.correction_id IS NOT NULL)
                ORDER BY a.attempt_id LIMIT ?
                """, (r,n)->row(r,owner,department,asOf),owner,department,LIMIT+1);
        if (rows.size()>LIMIT) throw conflict();
        var result=new ArrayList<Item>();
        for (var entry:rows) if (entry.pending()!=null) result.add(entry.pending());
        return List.copyOf(result);
    }

    private static Candidate row(ResultSet r,long owner,long department,Instant asOf) throws SQLException {
        String status=r.getString("status");
        long version=r.getLong("attempt_version");
        String attempt=r.getString("attempt_id"),receipt=r.getString("receipt_id");
        String correction=r.getString("correction_id"),verification=r.getString("verification_id");
        var originalAt=instant(r,"recorded_at");
        // 未知绝不是成功；缺原任务、漂移结果、双重人工决定不能被过滤成「已完结」。
        if (!id(attempt) || !id(receipt) || r.getString("workflow")==null || version<=0
                || originalAt==null || originalAt.isAfter(asOf) || r.getLong("corrections")>1 || r.getLong("verifications")>1
                || (correction!=null && verification!=null)) throw conflict();
        if (verification!=null) {
            if (!id(verification) || !"OUTCOME_UNKNOWN".equals(status) || version!=r.getLong("verification_version")
                    || !status.equals(r.getString("verification_previous")) || !after(instant(r,"verification_at"),originalAt,asOf)) throw conflict();
            return new Candidate(null);
        }
        if (correction==null && !"OUTCOME_UNKNOWN".equals(status)) throw conflict();
        if (correction!=null && (!id(correction) || version!=r.getLong("correction_version")
                || !"NOT_PUBLISHED".equals(r.getString("decision")) || !status.equals(r.getString("correction_previous"))
                || !after(instant(r,"correction_at"),originalAt,asOf))) throw conflict();
        String snapshot=r.getString("snapshot_hash"),contentHash=r.getString("content_hash");
        long pVersion=r.getLong("plan_version"),contentVersion=r.getLong("content_revision");
        long account=r.getLong("account_id"),binding=r.getLong("binding_version");
        String plan=r.getString("plan_id"),content=r.getString("content_id");
        if (account<=0 || binding<=0 || pVersion<=0 || contentVersion<=0 || blank(plan) || blank(content)
                || !hash(snapshot) || !hash(contentHash)) throw conflict();
        String successor=r.getString("linked");
        State state=correction==null?State.NEEDS_RESULT_VERIFICATION:State.NEEDS_NEW_RESEND_CONFIRMATION;
        long successorVersion=0;
        if (successor!=null) {
            String next=r.getString("successor_status");
            successorVersion=r.getLong("successor_version");
            if (!id(successor) || successor.equals(attempt) || !successor.equals(r.getString("successor"))
                    || r.getLong("successor_department")!=department || r.getLong("successor_account")!=account
                    || r.getLong("successor_binding")!=binding || !"XIAOHONGSHU".equals(r.getString("successor_platform"))
                    || !content.equals(r.getString("successor_content")) || successorVersion<=0) throw conflict();
            // 同本人新尝试的未知由它自身承接；已终结的新尝试无需再签同一条原重发确认。
            if ("SUCCEEDED".equals(next) || "FAILED".equals(next)
                    || ("OUTCOME_UNKNOWN".equals(next) && r.getLong("successor_actor")==owner)) return new Candidate(null);
            if (!List.of("PENDING","CLAIMED","OUTCOME_UNKNOWN").contains(next)) throw conflict();
            state=State.RESEND_LINKED_UNRESOLVED;
        }
        // 案卷只保存内部确切引用和原版摘要；不复制原因、外部目标号、凭据或私人任务。
        var digest=AuthzCanonicalHash.bodyHash(String.join("\n",attempt,receipt,Long.toString(account),Long.toString(binding),
                plan,Long.toString(pVersion),snapshot,content,Long.toString(contentVersion),contentHash,status,Long.toString(version),
                correction==null?"":correction,successor==null?"":successor,Long.toString(successorVersion),state.name())
                .getBytes(StandardCharsets.UTF_8));
        return new Candidate(new Item(attempt,version,state,digest));
    }

    private static boolean after(Instant evidence,Instant original,Instant asOf) {
        return evidence!=null && !evidence.isBefore(original) && !evidence.isAfter(asOf);
    }

    private static Instant instant(ResultSet r,String field) throws SQLException {
        var t=r.getTimestamp(field);return t==null?null:t.toInstant();
    }

    private static boolean id(String s) {
        try { return s!=null && UUID.fromString(s).toString().equals(s); }
        catch (IllegalArgumentException malformed) { return false; }
    }

    private static boolean blank(String s) { return s==null || s.isBlank(); }
    private static boolean hash(String s) { return s!=null && s.matches("[0-9a-f]{64}"); }
    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }
    record Item(String attemptId,long attemptVersion,State state,String digest) { }
    enum State { NEEDS_RESULT_VERIFICATION, NEEDS_NEW_RESEND_CONFIRMATION, RESEND_LINKED_UNRESOLVED }
    private record Candidate(Item pending) { }
}
