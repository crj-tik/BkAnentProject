package com.bkanent.marketing.draft;

import com.bkanent.common.a2a.A2aCredentialContext;
import com.bkanent.common.a2a.workflow.MarketingReturnLineage;
import com.bkanent.common.authz.*;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.Objects;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 原店 STORE 自有受管 SAVE 的两个实际落账点；不记私会话，不用部门字段回推门店。 */
@Component
@Profile(HrHandoffIngress.PROFILE)
@ConditionalOnProperty(name={HrHandoffIngress.SWITCH,"handoff.hr-rehearsal.workflow-save-origin-enabled"},havingValue="true")
final class MarketingHrWorkflowSaveOrigin {
    private final JdbcTemplate jdbc;
    private final long company;
    MarketingHrWorkflowSaveOrigin(JdbcTemplate jdbc,Environment env){
        HandoffIsolatedAdminSupport.requireLoopback(env);
        this.jdbc=jdbc;this.company=env.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class);
        if(company<1)throw new IllegalArgumentException("受管原店范围须为单公司");
    }
    void record(MarketingDraftJdbcStore.Task task,JsonNode request,JsonNode result,MarketingDraftJdbcStore.Stage next,boolean initial){
        // 这里仍在真实 A2A 已验证的执行租约中，普通调用、职能部门或历史重放不补记。
        var lease=A2aCredentialContext.snapshot();
        if(lease==null||!lease.versioned()||!MarketingDraftWorkflowHandler.SAVE.equals(task.action())
                ||HrHandoffStoreContinuation.reserved(task.run()))return; // 同案新稿另属本人，但不充当一条新的独立原挂牌证。
        var auth=lease.authorizationContext();
        var shop=auth.orgStoreId();var broker=auth.businessIdentities().get("BROKER");
        if(!"agent-service".equals(auth.audience())||!Long.valueOf(company).equals(auth.companyId())||auth.departmentId()!=null
                ||shop==null||shop<1||broker==null||broker<1||!Long.toString(task.owner()).equals(auth.actorId())
                ||!task.run().equals(auth.runId())||!task.workflow().equals(auth.runId())||!task.session().equals(auth.sessionId())
                ||!MarketingDraftWorkflowHandler.WRITE.equals(lease.requireDelegatedOperation()))return;
        var first=task.initial();var payload=first.path("payload");
        // 仅接一笔新的未送审稿；原料作品、续旧稿或任何未知状态都不由此签出转交证明。
        if(payload.has("expectedDraft")||!"legacy-local".equals(payload.at("/listingRef/sourceSystem").textValue()))return;
        var key=first.path("idempotencyKey").textValue();
        long listing=positive(payload.at("/listingRef/sourceId").textValue());
        if(!id(task.id())||!id(task.run())||!id(key)||listing<1||!task.id().equals(first.path("messageId").textValue()))return;
        if(!TransactionSynchronizationManager.isActualTransactionActive()
                ||!TransactionSynchronizationManager.hasResource(Objects.requireNonNull(jdbc.getDataSource()))||TransactionSynchronizationManager.isCurrentTransactionReadOnly())
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        String start=MarketingReturnLineage.requestHash(first),authority=AuthzCanonicalHash.signedContextHash(auth);
        if(initial){
            if(next!=MarketingDraftJdbcStore.Stage.SAVE_SOURCE)return;
            if(jdbc.update("""
                 INSERT INTO marketing_hr_workflow_save_origin(task_id,run_id,request_id,author_user_id,author_broker_id,
                   company_id,store_org_id,listing_id,initial_request_digest,initial_authority_digest) VALUES(?,?,?,?,?,?,?,?,?,?)
                 """,task.id(),task.run(),key,task.owner(),broker,company,shop,listing,start,authority)!=1)throw conflict();
            return;
        }
        if(task.stage()!=MarketingDraftJdbcStore.Stage.SAVE_SOURCE||next!=MarketingDraftJdbcStore.Stage.DONE
                ||!"SUCCEEDED".equals(result.path("status").textValue()))return;
        var receipt=result.path("messageId").textValue();var physical=request.path("messageId").textValue();var ref=result.at("/payload/ref");
        var content=ref.path("contentId").textValue();var hash=ref.path("contentHash").textValue();
        if(!id(receipt)||!id(physical)||!task.id().equals(request.at("/payload/agentTaskId").textValue())
                ||!physical.equals(result.path("inReplyTo").textValue())||content==null||!content.matches("mwd-[a-f0-9-]{36}")
                ||!ref.path("revision").isIntegralNumber()||ref.path("revision").longValue()!=1||hash==null||!hash.matches("[a-f0-9]{64}"))throw conflict();
        // 后一次 STORE/BROKER 漂移不得覆盖首次的原店权威。没有匹配来源则保留普通保存但不得交接。
        int wrote=jdbc.update("""
             UPDATE marketing_hr_workflow_save_origin SET continuation_id=?,continuation_digest=?,result_message_id=?,
               content_id=?,revision_no=1,content_hash=?,finish_authority_digest=?
             WHERE task_id=? AND run_id=? AND request_id=? AND author_user_id=? AND author_broker_id=? AND company_id=?
               AND store_org_id=? AND listing_id=? AND initial_request_digest=? AND continuation_id IS NULL
               AND EXISTS(SELECT 1 FROM marketing_workflow_draft d JOIN marketing_workflow_draft_revision v ON v.content_id=d.content_id
                  WHERE d.content_id=? AND d.owner_user_id=? AND d.current_revision=1 AND v.revision_no=1 AND v.content_hash=?)
             """,physical,MarketingReturnLineage.requestHash(request),receipt,content,hash,authority,task.id(),task.run(),key,
             task.owner(),broker,company,shop,listing,start,content,task.owner(),hash);
        if(wrote>1)throw conflict();
    }
    private static long positive(String s){try{long v=Long.parseLong(s);return v>0&&Long.toString(v).equals(s)?v:-1;}catch(RuntimeException bad){return -1;}}
    private static boolean id(String s){return s!=null&&s.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
