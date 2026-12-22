package com.bkanent.marketing.draft;

import com.bkanent.common.a2a.A2aCredentialContext;
import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 只在真实本人保存事务登记正文来源；经办变化不成为原作者。 */
@Component
@ConditionalOnProperty(name="marketing.publication.application-v2.enabled",havingValue="true")
final class MarketingPublicationBodyOrigin {
    private final JdbcTemplate jdbc;
    MarketingPublicationBodyOrigin(JdbcTemplate jdbc) { this.jdbc=jdbc; }

    void recordSave(MarketingDraftJdbcStore.Task task,JsonNode draft,Instant now) {
        var p=task.initial().at("/payload/bodyProvenance");
        if(p.isMissingNode()) { bind(task,draft,now,"UNKNOWN",null,null,false); return; }
        long company=company(task,MarketingDraftWorkflowHandler.WRITE,true);
        String digest=bodyHash(draft);
        if(!digest.equals(p.path("bodySha256").textValue()))throw conflict();
        String kind=p.path("kind").asText();
        UUID work;
        UUID grant=null;
        if ("LICENSED".equals(kind)) {
            work=uuid(p.path("bodyWorkUuid").textValue());
            grant=uuid(p.path("grantId").textValue());
            if(!p.path("bodyVersion").isIntegralNumber()||p.path("bodyVersion").longValue()!=1)throw conflict();
        } else {
            boolean generated="AGENT_GENERATED".equals(kind);
            if(!generated&&!"OWN_WRITTEN".equals(kind))throw conflict();
            String source=p.path("sourceSha256").textValue();
            int generation=p.path("generationVersion").intValue();
            if(generated&&(source==null||!source.matches("[a-f0-9]{64}")||generation<1))throw conflict();
            // 同公司同确切正文用同一事务锁串行登记；不比相似度，也不追填旧正文。
            jdbc.update("""
                INSERT INTO marketing_application_body_fingerprint(company_id,body_sha256) VALUES(?,?)
                 ON DUPLICATE KEY UPDATE body_sha256=body_sha256
                """,company,digest);
            var matches=jdbc.query("""
                SELECT work_id,author_user_id,origin_kind FROM marketing_application_body_work
                WHERE company_id=? AND body_sha256=? ORDER BY created_ms,work_id FOR UPDATE
                """,(rs,n)->new ExistingBody(uuid(rs.getString(1)),rs.getLong(2),rs.getString(3)),company,digest);
            var own=matches.stream().filter(row->row.author()==task.owner()).findFirst().orElse(null);
            if(own!=null) {
                // 字节未改时保留本人原作和已有许可，不重写最初产物或保存事实。
                bind(task,draft,now,own.kind(),own.work(),null,true);
                return;
            }
            if(!generated&&!matches.isEmpty()) {
                // 已有他人可信原件，声明手写不建立新作者。草稿仍可编辑；申请必须用确切正文许可。
                bind(task,draft,now,"UNKNOWN",null,null,true);
                return;
            }
            work=UUID.randomUUID();
            String session=hash(task.session());
            if(jdbc.update("""
                INSERT INTO marketing_application_body_work(work_id,company_id,author_user_id,body_sha256,origin_kind,
                    artifact_sha256,generation_version,agent_session_sha256,confirmed_save_id,created_ms)
                VALUES(?,?,?,?,?,?,?,?,?,?)
                """,work.toString(),company,task.owner(),digest,kind,source,generated?generation:null,session,task.id(),
                now.toEpochMilli())!=1)throw conflict();
        }
        bind(task,draft,now,kind,work,grant,true);
    }

    void recordUnprovenEdit(MarketingDraftJdbcStore.Task task,JsonNode draft,Instant now) {
        // 改正文不继承上个原作或授权。图版变更未写本表，原来的确切正文仍可核。
        bind(task,draft,now,"UNKNOWN",null,null,false);
    }

    private void bind(MarketingDraftJdbcStore.Task task,JsonNode draft,Instant now,String kind,UUID work,UUID grant,boolean strict) {
        long company=company(task,MarketingDraftWorkflowHandler.SAVE.equals(task.action())
                ? MarketingDraftWorkflowHandler.WRITE : MarketingDraftWorkflowHandler.REVIEW,strict);
        if(company==0)return;
        var ref=draft.path("ref");
        if(jdbc.update("""
            INSERT INTO marketing_application_body_link(draft_id,draft_revision,company_id,owner_user_id,body_sha256,
                evidence_kind,body_work_id,referenced_grant_id,recorded_ms)
            VALUES(?,?,?,?,?,?,?,?,?)
            """,ref.path("contentId").textValue(),ref.path("revision").longValue(),company,task.owner(),bodyHash(draft),kind,
            work==null?null:work.toString(),grant==null?null:grant.toString(),now.toEpochMilli())!=1)throw conflict();
    }

    private long company(MarketingDraftJdbcStore.Task task,String op,boolean strict) {
        var lease=A2aCredentialContext.snapshot();
        var a=lease!=null&&lease.versioned()?lease.authorizationContext():null;
        if(a==null||!lease.verifiedCallerService().equals("agent-service")||!"agent-service".equals(a.audience())
                ||a.companyId()==null||a.companyId()<=0||!Long.toString(task.owner()).equals(a.actorId())
                ||!task.run().equals(a.runId())||!task.session().equals(a.sessionId())||!op.equals(lease.requireDelegatedOperation())) {
            if(!strict)return 0;
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
        if(!TransactionSynchronizationManager.isActualTransactionActive()
                ||!TransactionSynchronizationManager.hasResource(Objects.requireNonNull(jdbc.getDataSource())))
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        return a.companyId();
    }

    static String bodyHash(JsonNode draft) {
        String body=draft.path("body").textValue();
        if(body==null||body.isBlank())throw conflict();
        return hash(body);
    }
    static String hash(String text){return AuthzCanonicalHash.bodyHash(text.getBytes(StandardCharsets.UTF_8));}
    static UUID uuid(String input){
        try {var id=UUID.fromString(input);if(id.toString().equals(input))return id;}catch(RuntimeException rejected){/* 只接受标准 UUID。 */}
        throw conflict();
    }
    private record ExistingBody(UUID work,long author,String kind) { }
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
