package com.bkanent.marketing.draft;

import com.bkanent.common.a2a.A2aCredentialContext;
import com.bkanent.common.a2a.workflow.MarketingReturnLineage;
import com.bkanent.common.authz.*;
import com.fasterxml.jackson.databind.JsonNode;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static com.bkanent.marketing.draft.MarketingDraftJdbcStore.Stage;
import static com.bkanent.marketing.draft.MarketingDraftWorkflowHandler.*;

/** 记录真实 STORE 本人原审，含首次冻结图文待审；不把旧审核交给新会话。 */
@Component
@Profile(HrHandoffIngress.PROFILE)
@ConditionalOnProperty(name={HrHandoffIngress.SWITCH,MarketingHrWorkflowReviewOrigin.SWITCH,
        "handoff.hr-rehearsal.workflow-save-origin-enabled"},havingValue="true")
final class MarketingHrWorkflowReviewOrigin {
    static final String SWITCH="handoff.hr-rehearsal.workflow-review-origin-enabled";
    private static final String OPEN="OPEN",DECISION="DECISION",APPROVED="APPROVED";
    private final long company;
    private final JdbcTemplate jdbc;
    private record Scope(long actor,long company,long store,long broker,String authority) { }
    private record Bound(String saveTask,String content,long rev,String hash,String reviewTask,Instant until) { }
    private record Event(String result,String approval) { }
    private record Saved(String task,String original,String hash,String frozen) { }
    private final com.fasterxml.jackson.databind.ObjectMapper json=new com.fasterxml.jackson.databind.ObjectMapper();
    private JsonNode parse(String wire){
        try{return json.readTree(wire);}
        catch(com.fasterxml.jackson.core.JsonProcessingException bad){throw conflict();}
    }

    MarketingHrWorkflowReviewOrigin(JdbcTemplate j,Environment env){
        HandoffIsolatedAdminSupport.requireLoopback(env);
        jdbc=j;company=env.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class);
        if(company<1)throw new IllegalArgumentException("受管原店范围须为单公司");
    }

    void record(MarketingDraftJdbcStore.Task task,JsonNode request,JsonNode result,Stage next,boolean initial,Instant now) {
        boolean image=SUBMIT_WITH_IMAGES.equals(task.action());
        if(!SUBMIT.equals(task.action())&&!image)return;
        if(image&&(!initial||next!=Stage.REVIEW))return; // 首次图文只证明原待审，不签新变体或已办历史。
        var stage=task.stage();
        var transition=initial&&next==Stage.REVIEW?OPEN:
                stage==Stage.REVIEW&&next==Stage.REVIEW_SOURCE?"APPROVE".equals(request.at("/payload/decision").textValue())?DECISION:null:
                stage==Stage.REVIEW_SOURCE&&next==Stage.DONE&&"SUCCEEDED".equals(result.path("status").textValue())?APPROVED:null;
        if(transition==null)return; // 选图、调价或非原稿分支继续保持未知。
        var scope=verified(task,OPEN.equals(transition)?WRITE:REVIEW);
        if(scope==null)return;
        requireTransaction();
        var root=task.initial();
        var ref=root.at("/payload/draft");var content=ref.path("contentId").textValue();
        var hash=ref.path("contentHash").textValue();
        if(content==null||!content.matches("mwd-[a-f0-9-]{36}")||ref.path("revision").longValue()!=1||!hash(hash))return;
        long version=image?2:1;
        var saves=jdbc.query("""
              SELECT s.task_id,r.draft_json,f.content_hash,f.draft_json FROM marketing_hr_workflow_save_origin s
              JOIN marketing_workflow_draft d ON d.content_id=s.content_id AND d.owner_user_id=s.author_user_id
                    AND d.current_revision=?
              JOIN marketing_workflow_draft_revision r ON r.content_id=s.content_id AND r.revision_no=s.revision_no
                    AND r.content_hash=s.content_hash
              JOIN marketing_workflow_draft_revision f ON f.content_id=d.content_id AND f.revision_no=d.current_revision
              WHERE s.content_id=? AND s.revision_no=1 AND s.content_hash=? AND s.run_id=?
                    AND s.author_user_id=? AND s.company_id=? AND s.store_org_id=? AND s.author_broker_id=?
                    AND s.continuation_id IS NOT NULL AND s.finish_authority_digest IS NOT NULL
              """,(r,n)->new Saved(r.getString(1),r.getString(2),r.getString(3),r.getString(4)),version,
                content,hash,task.run(),scope.actor(),scope.company(),scope.store(),scope.broker());
        if(saves.size()!=1)return; // 旧档或 STORE 变更不补写；真实业务仍走原权限。
        var save=saves.get(0);
        if(!hash(save.hash()))throw conflict();
        var message=request.path("messageId").textValue();var outcome=result.path("messageId").textValue();
        if(!id(message)||!id(outcome)||!message.equals(result.path("inReplyTo").textValue())
                ||!task.run().equals(request.path("workflowId").textValue())||!task.run().equals(result.path("workflowId").textValue())
                ||!task.action().equals(request.path("action").textValue())||!task.action().equals(result.path("action").textValue()))throw conflict();

        if(OPEN.equals(transition)){
            var waiting=result.at("/payload/view/draft");
            if(!task.id().equals(message)||!"WAITING_HUMAN".equals(result.path("status").textValue())
                    ||!"marketing.review-draft".equals(result.at("/payload/humanAction").textValue())
                    ||!save.hash().equals(waiting.at("/ref/contentHash").textValue())||!waiting.equals(parse(save.frozen()))
                    ||!HrHandoffStoreDraftJoin.exactFirstReview(task.action(),parse(save.original()),root.path("payload"),waiting))throw conflict();
            var deadline=Instant.parse(result.at("/payload/expiresAt").textValue());
            if(!deadline.isAfter(now)||!activeMatch(content,version,task.id(),deadline))throw conflict();
            insert(new Bound(save.task(),content,version,save.hash(),task.id(),deadline),scope,transition,message,outcome,request,result,null,now);
            return;
        }
        var opened=jdbc.query("""
             SELECT original_deadline,receipt_message_id FROM marketing_hr_workflow_review_origin
              WHERE review_task_id=? AND step_kind='OPEN' AND save_task_id=? AND content_id=?
                AND revision_no=? AND content_hash=? AND original_actor=? AND company_id=? AND original_store=? AND original_broker=?
             """,(r,n)->java.util.Map.entry(r.getTimestamp(1).toInstant(),r.getString(2)),
                task.id(),save.task(),content,version,hash,scope.actor(),scope.company(),scope.store(),scope.broker());
        if(opened.size()!=1)return; // 不把一次其它身份/旧原始决定的成功解释为合格交接证。
        var bound=new Bound(save.task(),content,version,hash,task.id(),opened.get(0).getKey());
        if(!bound.until().isAfter(now))return; // 未办和已批准都只认原截止，绝无续期。
        if(DECISION.equals(transition)){
            var approval=request.at("/payload/approvalId").textValue();
            if(!id(approval)||!opened.get(0).getValue().equals(request.path("inReplyTo").textValue())
                    ||!"RESUME_HUMAN".equals(request.path("kind").textValue())
                    ||!"WAITING_DOMAIN".equals(result.path("status").textValue())
                    ||!activeMatch(content,version,task.id(),bound.until()))throw conflict();
            insert(bound,scope,transition,message,outcome,request,result,approval,now);
            return;
        }
        var approval=result.at("/payload/approvalId").textValue();
        var earlier=event(task.id(),DECISION);
        if(earlier==null)return;
        if(!id(approval)||!approval.equals(earlier.approval())||!earlier.result().equals(request.path("inReplyTo").textValue())
                ||!"RESUME_DOMAIN".equals(request.path("kind").textValue())||!ref.equals(result.at("/payload/draft/ref")))throw conflict();
        if(!jdbc.queryForList("""
             SELECT approval_id FROM marketing_workflow_draft_approval
              WHERE content_id=? AND revision_no=? AND task_id=? AND owner_user_id=? AND approved_at=?
              """,String.class,content,version,task.id(),scope.actor(),Timestamp.from(now)).equals(List.of(approval)))throw conflict();
        insert(bound,scope,transition,message,outcome,request,result,approval,now);
    }

    private Scope verified(MarketingDraftJdbcStore.Task task,String operation) {
        var lease=A2aCredentialContext.snapshot();
        if(lease==null||!lease.versioned()||!operation.equals(lease.requireDelegatedOperation()))return null;
        var auth=lease.authorizationContext();var shop=auth.orgStoreId();var broker=auth.businessIdentities().get("BROKER");
        if(!"agent-service".equals(auth.audience())||!Long.valueOf(company).equals(auth.companyId())||auth.departmentId()!=null
                ||shop==null||shop<1||broker==null||broker<1||!Long.toString(task.owner()).equals(auth.actorId())
                ||!task.run().equals(auth.runId())||!task.workflow().equals(auth.runId())||!task.session().equals(auth.sessionId()))return null;
        return new Scope(task.owner(),company,shop,broker,AuthzCanonicalHash.signedContextHash(auth));
    }

    private boolean activeMatch(String content,long version,String task,Instant deadline){
        return jdbc.queryForList("""
             SELECT active_review_task_id FROM marketing_workflow_draft
              WHERE content_id=? AND current_revision=? AND active_review_task_id=? AND review_expires_at=?
             """,String.class,content,version,task,Timestamp.from(deadline)).equals(List.of(task));
    }

    private Event event(String task,String kind){
        var rows=jdbc.query("""
             SELECT receipt_message_id,COALESCE(approval_id,decision_approval_id)
              FROM marketing_hr_workflow_review_origin WHERE review_task_id=? AND step_kind=?
             """,(r,n)->new Event(r.getString(1),r.getString(2)),task,kind);
        if(rows.size()>1)throw conflict();
        return rows.isEmpty()?null:rows.get(0);
    }

    private void insert(Bound b,Scope s,String step,String message,String receipt,JsonNode request,JsonNode result,String approval,Instant now){
        // 原动作、原审批与证明共用同一提交；证据没有正文、旧会话或可调用的审核挑战。
        if(jdbc.update("""
            INSERT INTO marketing_hr_workflow_review_origin(review_task_id,step_kind,save_task_id,content_id,revision_no,content_hash,
                   original_actor,company_id,original_store,original_broker,request_message_id,receipt_message_id,
                   request_digest,receipt_digest,authority_digest,approval_id,decision_approval_id,original_deadline,recorded_at)
              VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """,b.reviewTask(),step,b.saveTask(),b.content(),b.rev(),b.hash(),s.actor(),s.company(),s.store(),s.broker(),message,receipt,
                MarketingReturnLineage.requestHash(request),AuthzCanonicalHash.bodyHash(result.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                s.authority(),APPROVED.equals(step)?approval:null,DECISION.equals(step)?approval:null,Timestamp.from(b.until()),Timestamp.from(now))!=1)throw conflict();
    }
    private void requireTransaction(){
        if(!TransactionSynchronizationManager.isActualTransactionActive()||TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                ||!TransactionSynchronizationManager.hasResource(Objects.requireNonNull(jdbc.getDataSource())))
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }
    private static boolean id(String s){return s!=null&&s.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");}
    private static boolean hash(String s){return s!=null&&s.matches("[a-f0-9]{64}");}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
