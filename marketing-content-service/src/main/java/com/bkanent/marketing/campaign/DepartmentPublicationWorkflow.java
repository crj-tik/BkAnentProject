package com.bkanent.marketing.campaign;

import com.bkanent.common.a2a.workflow.WorkflowContractRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Service
public class DepartmentPublicationWorkflow {
    static final String ACTION = "marketing.publish.prepare";
    static final String MARK = "marketing.publish.mark-not-published";
    static final String VERIFY = "marketing.publish.mark-published";
    static final String RESEND = "marketing.publish.republish";
    private static final String AGENT = "marketing-agent";
    private static final String VERSION = "1.0";
    private static final String CONFIRM = "marketing.confirm-publish";
    private static final String CONFIRM_RESEND = "marketing.confirm-republish";
    private static final String LOGIN = "marketing.restore-channel-login";

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final DepartmentPublicationAuthority authority;
    private final ObjectProvider<VerifiedPublicationPort> ports;
    private final DepartmentPublicationDeliveryLedger delivery;
    private final PublicationTargetHistory history;
    private final PublicationImageUpdateSource imageUpdates;
    private final ObjectProvider<DepartmentPublicationReviewService> reviews;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final WorkflowContractRegistry contracts = new WorkflowContractRegistry();

    @Autowired
    public DepartmentPublicationWorkflow(JdbcTemplate jdbc, ObjectMapper json, DepartmentPublicationAuthority authority,
                                         ObjectProvider<VerifiedPublicationPort> ports, DepartmentPublicationDeliveryLedger delivery,
                                         PlatformTransactionManager transactionManager,
                                         ObjectProvider<DepartmentPublicationReviewService> reviews) {
        this(jdbc, json, authority, ports, delivery, transactionManager, Clock.systemUTC(), reviews);
    }

    DepartmentPublicationWorkflow(JdbcTemplate jdbc, ObjectMapper json, DepartmentPublicationAuthority authority,
                                  ObjectProvider<VerifiedPublicationPort> ports, DepartmentPublicationDeliveryLedger delivery,
                                  PlatformTransactionManager transactionManager, Clock clock) {
        this(jdbc, json, authority, ports, delivery, transactionManager, clock, null);
    }

    DepartmentPublicationWorkflow(JdbcTemplate jdbc, ObjectMapper json, DepartmentPublicationAuthority authority,
                                  ObjectProvider<VerifiedPublicationPort> ports, DepartmentPublicationDeliveryLedger delivery,
                                  PlatformTransactionManager transactionManager, Clock clock,
                                  ObjectProvider<DepartmentPublicationReviewService> reviews) {
        this.jdbc = jdbc;
        this.json = json;
        this.authority = authority;
        this.ports = ports;
        this.delivery = delivery;
        this.history = new PublicationTargetHistory(jdbc);
        this.imageUpdates = new PublicationImageUpdateSource(jdbc);
        this.reviews = reviews;
        this.transactions = new TransactionTemplate(transactionManager);
        // A target history read after waiting on the account lock must see the preceding committed claim.
        this.transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.clock = clock;
    }

    public JsonNode apply(JsonNode request, long actor, long department, String run, String session, Runnable reauthorize) {
        return apply(request, actor, department, run, session, null, reauthorize);
    }

    JsonNode apply(JsonNode request, long actor, long department, String run, String session, Long signedCompany,
                   Runnable reauthorize) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Publication commands must own their commit boundary");
        }
        String action = request.path("action").textValue();
        Admission admitted;
        try {
            if (MARK.equals(action) || VERIFY.equals(action)) return mark(request, run, reauthorize);
            admitted = transactions.execute(tx -> admit(request, actor, department, run, session, signedCompany, reauthorize));
        } catch (CampaignDomainException denied) {
            var failed = resultEnvelope(request, run);
            fail(failed, denied.code().name());
            contracts.validateResponse(AGENT, action, VERSION, request, failed);
            return failed;
        }
        if (admitted.dispatch() == null) return admitted.response();
        Dispatch dispatch = admitted.dispatch();
        JsonNode result = transactions.execute(tx -> {
            var task = lockTask(dispatch.claim().key().taskId(), actor, department, run, session);
            if (delivery.isCurrentClaim(dispatch.claim())) {
                var outcome = deliver(dispatch, task, reauthorize);
                delivery.finalizeClaim(dispatch.claim(), outcome.status(), outcome.externalId());
            }
            return completeDelivery(request, run, dispatch.claim().key(), dispatch.commandHash(), task);
        });
        reauthorize.run();
        return result;
    }

    public byte[] preview(String run, String snapshotHash, String imageId) {
        if (run == null || !run.matches("[A-Za-z0-9._:-]{1,128}") || snapshotHash == null || !snapshotHash.matches("[a-f0-9]{64}")
                || imageId == null || !imageId.matches("[a-f0-9-]{36}")) return null;
        var actor = com.bkanent.common.a2a.VerifiedDomainAuthorization.requireVerifiedContext().context();
        if (actor.departmentId() == null) return null;
        var frozen = jdbc.query("""
                SELECT frozen_state_json,expires_ms FROM marketing_publication_workflow
                WHERE run_id=? AND actor_user_id=? AND department_id=? AND stage IN ('WAITING_CONFIRM','WAITING_LOGIN')
                """, (rs, row) -> new Frozen(read(rs.getString(1)), rs.getObject(2, Long.class)),
                run, Long.parseLong(actor.actorId()), actor.departmentId()).stream().findFirst().orElse(null);
        if (frozen == null || frozen.state() == null || frozen.expiresMs() == null || clock.millis() >= frozen.expiresMs()
                || !snapshotHash.equals(frozen.state().at("/view/ref/snapshotHash").textValue())) return null;
        var channel = authority.require(Long.parseLong(frozen.state().at("/view/target/accountId").textValue()),
                DepartmentPublicationAuthority.Operation.PUBLISH);
        if (channel.version() != frozen.state().path("bindingVersion").longValue()) return null;
        var port = ports.getIfUnique();
        if (port == null) return null;
        var content = port.resolveApprovedContent(frozen.state().at("/view/approvedDraft/draft/ref"), channel);
        if (content == null || !content.approvedDraft().equals(frozen.state().at("/view/approvedDraft"))) return null;
        var use = content.uses().stream().filter(item -> imageId.equals(item.imageUuid())).findFirst().orElse(null);
        if (use == null || !frozen.state().path("rightIds").equals(json.valueToTree(
                requireRights(channel, content, frozen.state().at("/view/approvedDraft/draft/ref"))))) return null;
        var png = port.preview(channel, use);
        authority.requireCurrent(channel, DepartmentPublicationAuthority.Operation.PUBLISH);
        return clock.millis() < frozen.expiresMs() ? png : null;
    }

    private Admission admit(JsonNode request, long actor, long department, String run, String session, Long signedCompany,
                            Runnable reauthorize) {
        String action = request.path("action").textValue();
        boolean resend = RESEND.equals(action);
        if (!resend && !ACTION.equals(action)) throw invalid();
        String message = request.path("messageId").textValue();
        boolean initial = "REQUEST".equals(request.path("kind").textValue());
        String taskId = initial ? message : request.at("/payload/agentTaskId").textValue();
        if (message == null || taskId == null || !run.equals(request.path("workflowId").textValue())) throw invalid();
        if (initial) {
            contracts.validateRequest(AGENT, action, VERSION, request);
            try {
                jdbc.update("""
                        INSERT INTO marketing_publication_workflow(task_id,actor_user_id,department_id,run_id,session_id,stage)
                        VALUES(?,?,?,?,?,'INITIAL')
                        """, taskId, actor, department, run, session);
            } catch (DuplicateKeyException duplicate) {
                // The exact owned task and recorded message still need to be checked below.
            }
        }
        var task = lockTask(taskId, actor, department, run, session);
        reauthorize.run();
        String hash = CampaignHash.sha256(CampaignHash.canonicalJson(json.convertValue(request, Object.class), json));
        var receipt = jdbc.query("""
                SELECT command_hash,result_json FROM marketing_publication_workflow_receipt WHERE task_id=? AND message_id=?
                """, (rs, n) -> new Receipt(rs.getString(1), read(rs.getString(2))), taskId, message).stream().findFirst().orElse(null);
        if (receipt != null) {
            if (!receipt.hash().equals(hash)) throw invalid();
            // Historical waits never authorize a subsequent dispatch; the current stage is rechecked for every resume.
            return new Admission(receipt.result(), null);
        }
        var key = new DepartmentPublicationDeliveryLedger.Key(taskId, message);
        if ("DISPATCHING".equals(task.stage())) {
            if (!message.equals(task.plan().path("deliveryMessage").textValue())
                    || !hash.equals(task.plan().path("deliveryCommandHash").textValue())) throw invalid();
            return new Admission(completeDelivery(request, run, key, hash, task), null);
        }
        if (initial != "INITIAL".equals(task.stage()) || "DONE".equals(task.stage())) throw invalid();
        if (!initial) {
            if (!"RESUME_HUMAN".equals(request.path("kind").textValue()) || task.waitResult() == null) throw invalid();
            contracts.validateResume(AGENT, action, VERSION, task.waitResult(), request);
        }
        var result = resultEnvelope(request, run);
        VerifiedPublicationPort port = ports.getIfUnique();
        Next next;
        if (port == null) {
            next = fail(result, "PUBLICATION_PROVIDER_NOT_CONFIGURED");
        } else {
            try {
                next = initial ? (resend ? startResend(port, request, result, department) : start(port, request, result, actor, department))
                        : resume(port, task, result, actor, reauthorize, key, hash);
            } catch (CampaignDomainException denied) {
                if (resend) throw denied;
                next = fail(result, denied.code().name());
            }
        }
        reauthorize.run();
        boolean captureClick=!initial && !resend && signedCompany!=null && signedCompany>0
                && "WAITING_CONFIRM".equals(task.stage()) && "PUBLISH".equals(request.at("/payload/decision").textValue());
        if (next.dispatch() != null) {
            // 原 claim 已在本事务取得。保存失败必须连同 claim 和原计划回滚，不能先调发送端。
            if (captureClick) recordClickOrigin(key,signedCompany,department,actor,hash,request,task,
                    delivery.find(key).orElseThrow(DepartmentPublicationWorkflow::invalid));
            saveStage(taskId, next, task.waitResult());
            return new Admission(null, next.dispatch());
        }
        contracts.validateResponse(AGENT, action, VERSION, request, result);
        if (initial && "WAITING_CONFIRM".equals(next.stage())) {
            imageUpdates.recordFrozenPlan(taskId, actor, next.plan());
            if (resend) recordResendOrigin(taskId, next.plan().path("correction"));
        }
        saveStage(taskId, next, "DONE".equals(next.stage()) ? null : result);
        saveReceipt(key, hash, result);
        // 待登入同样是本次确切 PUBLISH 的原业务回执，但没有投递尝试。
        if (captureClick && "WAITING_LOGIN".equals(next.stage())) {
            recordClickOrigin(key,signedCompany,department,actor,hash,request,task,null);
        }
        if (!initial && !resend && signedCompany!=null && signedCompany>0 && "WAITING_LOGIN".equals(task.stage())
                && "CHECK_LOGIN".equals(request.at("/payload/decision").textValue())
                && ("WAITING_LOGIN".equals(next.stage()) || "WAITING_CONFIRM".equals(next.stage()))) {
            recordFirstLoginCheckOrigin(key,signedCompany,department,actor,hash,request,task);
        }
        if (initial && !resend && signedCompany != null && signedCompany > 0) {
            // 只记录本次通过签名准入的新 PREPARE；旧回放已返回，不补历史。与原计划、回执同事务。
            recordPrepareOrigin(taskId, message, signedCompany, department, actor, hash, request, result);
        }
        return new Admission(result, null);
    }

    private void recordFirstLoginCheckOrigin(DepartmentPublicationDeliveryLedger.Key key,long company,long department,long actor,
            String hash,JsonNode request,Task prior) {
        // 只接受原人工发布返回且仍准确的待登录回执；不能从登录刷新或同一计划推断原点击。
        var parents=jdbc.query("""
                SELECT o.message_id,r.result_json,o.plan_id,o.plan_version,o.snapshot_hash,o.content_id,
                       o.content_revision,o.content_hash
                  FROM marketing_publication_click_origin o JOIN marketing_publication_workflow_receipt r
                    ON r.task_id=o.task_id AND r.message_id=o.message_id AND r.command_hash=o.command_hash
                 WHERE o.task_id=? AND o.company_id=? AND o.department_id=? AND o.actor_user_id=?
                   AND o.admission_kind='WAIT_LOGIN' AND o.attempt_id IS NULL AND o.attempt_receipt_id IS NULL
                   AND NOT EXISTS (SELECT 1 FROM marketing_publication_delivery_attempt d
                                   WHERE d.task_id=o.task_id AND d.message_id=o.message_id)
                 ORDER BY o.message_id LIMIT 65
                """,(rs,n)->new LoginParent(rs.getString(1),rs.getString(2),rs.getString(3),rs.getLong(4),rs.getString(5),
                rs.getString(6),rs.getLong(7),rs.getString(8)),key.taskId(),company,department,actor);
        if (parents.size()>64) return;
        var plan=prior.plan().at("/view/ref");
        var draft=prior.plan().at("/view/approvedDraft/draft/ref");
        var exact=parents.stream().filter(p->prior.waitResult().equals(read(p.response()))
                && p.plan().equals(plan.path("planId").textValue()) && p.planVersion()==plan.path("planVersion").longValue()
                && p.snapshot().equals(plan.path("snapshotHash").textValue()) && p.draft().equals(draft.path("contentId").textValue())
                && p.revision()==draft.path("revision").longValue() && p.draftHash().equals(draft.path("contentHash").textValue())).toList();
        if (exact.size()!=1) return;
        jdbc.update("""
                INSERT INTO marketing_publication_login_origin(task_id,message_id,publish_message_id,company_id,department_id,
                    actor_user_id,operation,wait_message_id,command_hash)
                VALUES (?,?,?,?,?,?,?,?,?)
                """,key.taskId(),key.messageId(),exact.get(0).key(),company,department,actor,
                CampaignAuthorizationService.PLAN_CONFIRM,request.path("inReplyTo").textValue(),hash);
    }

    private record LoginParent(String key,String response,String plan,long planVersion,String snapshot,
                               String draft,long revision,String draftHash) { }

    private void recordClickOrigin(DepartmentPublicationDeliveryLedger.Key key,long company,long department,long actor,
            String hash,JsonNode request,Task prior,DepartmentPublicationDeliveryLedger.Attempt attempt) {
        var plan=prior.plan().at("/view/ref");
        var draft=prior.plan().at("/view/approvedDraft/draft/ref");
        jdbc.update("""
                INSERT INTO marketing_publication_click_origin(task_id,message_id,company_id,department_id,actor_user_id,
                    operation,command_hash,wait_message_id,content_id,content_revision,content_hash,plan_id,plan_version,
                    snapshot_hash,admission_kind,attempt_id,attempt_receipt_id)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,key.taskId(),key.messageId(),company,department,actor,CampaignAuthorizationService.PLAN_CONFIRM,
                hash,request.path("inReplyTo").textValue(),draft.path("contentId").textValue(),
                draft.path("revision").longValue(),draft.path("contentHash").textValue(),plan.path("planId").textValue(),
                plan.path("planVersion").longValue(),plan.path("snapshotHash").textValue(),
                attempt==null?"WAIT_LOGIN":"ATTEMPT_CLAIM",attempt==null?null:attempt.attemptId(),
                attempt==null?null:attempt.receiptId());
    }

    private void recordPrepareOrigin(String taskId, String message, long company, long department, long actor,
                                     String hash, JsonNode request, JsonNode result) {
        var draft = request.at("/payload/approvedDraft");
        var plan = result.at("/payload/view/ref");
        jdbc.update("""
                INSERT INTO marketing_publication_prepare_origin(task_id,message_id,company_id,department_id,
                    actor_user_id,command_hash,content_id,content_revision,content_hash,result_message_id,
                    plan_id,plan_version,snapshot_hash)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, taskId, message, company, department, actor, hash, draft.path("contentId").textValue(),
                draft.path("revision").longValue(), draft.path("contentHash").textValue(),
                result.path("messageId").textValue(), plan.path("planId").textValue(),
                plan.has("planVersion") ? plan.path("planVersion").longValue() : null,
                plan.path("snapshotHash").textValue());
    }

    private void recordResendOrigin(String taskId, JsonNode verified) {
        // This view was built from requireCorrection(), not from a caller's payload. The source
        // correction and exact attempt version must still match within the same waiting-plan transaction.
        int inserted = jdbc.update("""
                INSERT INTO marketing_publication_resend_origin(task_id,correction_id)
                SELECT ?,c.correction_id FROM marketing_publication_delivery_correction c
                JOIN marketing_publication_delivery_attempt a ON a.attempt_id=c.attempt_id
                    AND a.attempt_version=c.attempt_version AND a.status=c.previous_status
                WHERE c.correction_id=? AND c.attempt_id=? AND c.attempt_version=? AND c.decision='NOT_PUBLISHED'
                """, taskId, verified.path("correctionId").textValue(), verified.path("attemptId").textValue(),
                verified.path("attemptVersion").longValue());
        if (inserted != 1) throw invalid();
    }

    private Task lockTask(String taskId, long actor, long department, String run, String session) {
        return jdbc.query("""
                SELECT stage,frozen_state_json,wait_json,expires_ms FROM marketing_publication_workflow
                WHERE task_id=? AND actor_user_id=? AND department_id=? AND run_id=? AND session_id=? FOR UPDATE
                """, (rs, n) -> new Task(rs.getString(1), read(rs.getString(2)), read(rs.getString(3)),
                rs.getObject(4, Long.class)), taskId, actor, department, run, session).stream().findFirst()
                .orElseThrow(DepartmentPublicationWorkflow::invalid);
    }

    private ObjectNode resultEnvelope(JsonNode request, String run) {
        return json.createObjectNode().put("schemaVersion", VERSION).put("kind", "RESULT")
                .put("messageId", UUID.randomUUID().toString()).put("inReplyTo", request.path("messageId").textValue())
                .put("workflowId", run).put("sourceAgent", AGENT).put("targetAgent", "supervisor")
                .put("action", request.path("action").textValue())
                .put("contractVersion", VERSION).put("sentAt", clock.instant().toString());
    }

    private void saveStage(String taskId, Next next, JsonNode wait) {
        jdbc.update("""
                UPDATE marketing_publication_workflow SET stage=?,frozen_state_json=?,wait_json=?,expires_ms=? WHERE task_id=?
                """, next.stage(), encode(next.plan()), encode(wait), next.expiresMs(), taskId);
    }

    private void saveReceipt(DepartmentPublicationDeliveryLedger.Key key, String hash, JsonNode result) {
        jdbc.update("""
                INSERT INTO marketing_publication_workflow_receipt(task_id,message_id,command_hash,result_json) VALUES(?,?,?,?)
                """, key.taskId(), key.messageId(), hash, result.toString());
    }

    private JsonNode mark(JsonNode request, String run, Runnable reauthorize) {
        String action = request.path("action").textValue();
        contracts.validateRequest(AGENT, action, VERSION, request);
        if (!run.equals(request.path("workflowId").textValue())) throw invalid();
        reauthorize.run();
        var payload = request.path("payload");
        var key = new DepartmentPublicationDeliveryLedger.Key(run, request.path("messageId").textValue());
        String attemptId = payload.path("attemptId").textValue();
        long version = payload.path("expectedAttemptVersion").longValue();
        String reason = payload.path("reason").textValue();
        var result = resultEnvelope(request, run).put("status", "SUCCEEDED");
        if (VERIFY.equals(action)) {
            var verification = review().markPublished(key, attemptId, version, reason, payload.path("externalPublishId").textValue());
            var original = verification.original();
            var view = result.putObject("payload").put("verificationId", verification.id()).put("attemptId", original.attemptId())
                    .put("attemptVersion", original.attemptVersion()).put("previousStatus", original.status().name())
                    .put("decision", "PUBLISHED").put("reason", verification.reason())
                    .put("operatorUserId", Long.toString(verification.operatorUserId()))
                    .put("externalPublishId", verification.externalPublishId()).put("recordedAt", verification.recordedAt().toString());
            view.set("plan", planRef(original.facts()));
        } else {
            result.set("payload", correctionView(review().markNotPublished(key, attemptId, version, reason)));
        }
        reauthorize.run();
        contracts.validateResponse(AGENT, action, VERSION, request, result);
        return result;
    }

    private DepartmentPublicationReviewService review() {
        var service = reviews == null ? null : reviews.getIfUnique();
        if (service == null) throw invalid();
        return service;
    }

    private ObjectNode correctionView(DepartmentPublicationReviewService.Correction correction) {
        var result = json.createObjectNode().put("correctionId", correction.correctionId())
                .put("attemptId", correction.attemptId()).put("attemptVersion", correction.attemptVersion())
                .put("previousStatus", correction.previousStatus().name()).put("decision", "NOT_PUBLISHED")
                .put("reason", correction.reason()).put("operatorUserId", Long.toString(correction.operatorUserId()))
                .put("recordedAt", correction.recordedAt().toString());
        result.set("plan", planRef(correction.original().facts()));
        return result;
    }

    private ObjectNode planRef(DepartmentPublicationDeliveryLedger.Facts facts) {
        return json.createObjectNode().put("planId", facts.planId()).put("planVersion", facts.planVersion())
                .put("snapshotHash", facts.snapshotHash());
    }

    private Next startResend(VerifiedPublicationPort port, JsonNode request, ObjectNode result, long department) {
        if (port instanceof VerifiedPublicationPort.Queue) return fail(result, "CHANNEL_REPUBLISH_NOT_AVAILABLE");
        var correction = review().requireCorrection(request.at("/payload/correctionId").textValue());
        var original = correction.original();
        var facts = original.facts();
        var channel = authority.require(facts.accountId(), DepartmentPublicationAuthority.Operation.PUBLISH);
        if (channel.departmentId() != department || channel.departmentId() != facts.departmentId()
                || channel.accountId() != facts.accountId() || channel.version() != facts.bindingVersion()
                || !"XIAOHONGSHU".equals(facts.platform())) throw invalid();
        var originalPlan = jdbc.query("""
                SELECT frozen_state_json,expires_ms FROM marketing_publication_workflow
                WHERE task_id=? AND actor_user_id=? AND department_id=? AND stage='DONE'
                """, (rs, row) -> new Frozen(read(rs.getString(1)), rs.getObject(2, Long.class)), original.key().taskId(),
                facts.actorUserId(), facts.departmentId())
                .stream().findFirst().orElse(null);
        if (originalPlan == null || originalPlan.state() == null || originalPlan.expiresMs() == null) {
            return fail(result, "CONFIRMATION_EXPIRED");
        }
        var stored = ((ObjectNode) originalPlan.state()).deepCopy();
        var view = stored.path("view");
        var frozenRef = view.path("ref");
        if (!facts.planId().equals(frozenRef.path("planId").textValue())
                || !facts.snapshotHash().equals(frozenRef.path("snapshotHash").textValue())
                || facts.planVersion() != frozenRef.path("planVersion").longValue()
                || !original.key().messageId().equals(stored.path("deliveryMessage").textValue())
                || facts.bindingVersion() != stored.path("bindingVersion").longValue()
                || !Long.toString(facts.accountId()).equals(view.at("/target/accountId").textValue())
                || !Long.toString(facts.departmentId()).equals(view.at("/target/departmentId").textValue())
                || !facts.platform().equals(view.at("/target/platform").textValue())
                || !facts.contentId().equals(view.at("/approvedDraft/draft/ref/contentId").textValue())
                || facts.contentRevision() != view.at("/approvedDraft/draft/ref/revision").longValue()
                || !facts.contentHash().equals(view.at("/approvedDraft/draft/ref/contentHash").textValue())) throw invalid();
        JsonNode replacement = request.at("/payload/approvedDraft");
        if (!replacement.isMissingNode()) {
            if (!facts.contentId().equals(replacement.path("contentId").textValue())
                    || replacement.path("revision").longValue() <= facts.contentRevision()) {
                return fail(result, "PLAN_VERSION_CONFLICT");
            }
            var content = port.resolveApprovedContent(replacement, channel);
            if (!matchesApprovedRef(content, replacement)
                    || view.at("/approvedDraft/approvalId").equals(content.approvedDraft().path("approvalId"))) {
                return fail(result, "CONTENT_NOT_APPROVED");
            }
            requireSchemeUndelivered(facts, true);
            if (!lockCurrentImages(content)) return fail(result, "PLAN_VERSION_CONFLICT");
            var rights = requireRights(channel, content, replacement);
            authority.requireCurrent(channel, DepartmentPublicationAuthority.Operation.PUBLISH);
            long expires = clock.instant().plusSeconds(900).toEpochMilli();
            var successor = freeze(channel, content, rights, expires, correctionView(correction), false).put("replacement", true);
            return confirmWait(result, successor, expires);
        }
        if (clock.millis() >= originalPlan.expiresMs()) return fail(result, "CONFIRMATION_EXPIRED");
        var content = port.resolveApprovedContent(view.at("/approvedDraft/draft/ref"), channel);
        if (content == null || !view.path("approvedDraft").equals(content.approvedDraft())
                || !stored.path("rightIds").equals(json.valueToTree(requireRights(channel, content, view.at("/approvedDraft/draft/ref"))))) {
            return fail(result, "PUBLICATION_RIGHTS_CHANGED");
        }
        var samePlan = json.createObjectNode().put("bindingVersion", channel.version());
        samePlan.set("view", view);
        samePlan.set("rightIds", stored.path("rightIds"));
        samePlan.set("correction", correctionView(correction));
        return confirmWait(result, samePlan, originalPlan.expiresMs());
    }

    private Next start(VerifiedPublicationPort port, JsonNode request, ObjectNode result, long actor, long department) {
        JsonNode requested = request.at("/payload/approvedDraft");
        String followUp = request.at("/payload/followUpTaskId").textValue();
        var updates = new PublicationImageUpdates(jdbc);
        var sources = followUp == null ? List.<PublicationImageUpdates.Source>of()
                : updates.forPreparation(followUp, actor, department, requested);
        var first = sources.isEmpty() ? null : sources.get(0);
        Long originalAccount = first == null ? null : Long.parseLong(first.item().accountId());
        var channel = originalAccount == null ? authority.selectForPublication() : authority.selectForPublication(originalAccount);
        if (channel.departmentId() != department) throw invalid();
        boolean queue = port instanceof VerifiedPublicationPort.Queue;
        // 跟版只继承原目标及投递模式，不继承旧确认；切换配置不能跨模式接续计划。
        if (first != null && (originalAccount != channel.accountId() || sources.stream().anyMatch(source ->
                source.bindingVersion() != channel.version() || !source.item().accountId().equals(first.item().accountId())
                        || source.mq() != queue))) return fail(result, "PLAN_VERSION_CONFLICT");
        var content = port.resolveApprovedContent(requested, channel);
        if (!matchesApprovedRef(content, requested)) return fail(result, "CONTENT_NOT_APPROVED");
        if (!lockCurrentImages(content)) return fail(result, "PLAN_VERSION_CONFLICT");
        if (first != null && (sources.stream().anyMatch(source -> content.uses().stream().noneMatch(use ->
                use.imageUuid().equals(source.item().imageUuid()) && use.imageVersion() == source.item().currentImageVersion()
                        && use.imageHash().equals(source.currentImageHash())))
                || !sources.equals(updates.forPreparation(followUp, actor, department, requested)))) {
            return fail(result, "PLAN_VERSION_CONFLICT");
        }
        List<String> rights = requireRights(channel, content, requested);
        if (!channel.equals(originalAccount == null ? authority.selectForPublication() : authority.selectForPublication(originalAccount))) {
            return fail(result, "PLAN_VERSION_CONFLICT");
        }
        long expires = clock.instant().plusSeconds(900).toEpochMilli();
        return confirmWait(result, freeze(channel, content, rights, expires, null, queue), expires);
    }

    private ObjectNode freeze(DepartmentPublicationAuthority.Channel channel, VerifiedPublicationPort.PreparedContent content,
                              List<String> rights, long expires, JsonNode correction, boolean queue) {
        var plan = json.createObjectNode();
        plan.set("approvedDraft", content.approvedDraft());
        plan.putObject("target").put("platform", "XIAOHONGSHU").put("accountId", Long.toString(channel.accountId()))
                .put("departmentId", Long.toString(channel.departmentId())).put("accountDisplayName", "XIAOHONGSHU " + channel.accountId());
        var ref = plan.putObject("ref").put("planId", UUID.randomUUID().toString()).put("planVersion", 1);
        var snapshot = json.createObjectNode().put("bindingVersion", channel.version()).put("expiresMs", expires);
        if (queue) {
            plan.put("deliveryMode", "ROCKETMQ");
            snapshot.put("deliveryMode", "ROCKETMQ");
        }
        snapshot.set("plan", plan.deepCopy());
        snapshot.set("rights", json.valueToTree(rights));
        if (correction != null) snapshot.set("correction", correction);
        ref.put("snapshotHash", CampaignHash.sha256(CampaignHash.canonicalJson(json.convertValue(snapshot, Map.class), json)));
        var stored = json.createObjectNode().put("bindingVersion", channel.version());
        stored.set("view", plan);
        stored.set("rightIds", json.valueToTree(rights));
        if (correction != null) stored.set("correction", correction);
        return stored;
    }

    private static boolean matchesApprovedRef(VerifiedPublicationPort.PreparedContent content, JsonNode requested) {
        if (content == null) return false;
        var actual = content.approvedDraft().at("/draft/ref");
        return requested.path("contentId").equals(actual.path("contentId"))
                && requested.path("contentHash").equals(actual.path("contentHash"))
                && requested.path("revision").isIntegralNumber() && actual.path("revision").isIntegralNumber()
                && requested.path("revision").canConvertToLong() && actual.path("revision").canConvertToLong()
                && requested.path("revision").longValue() == actual.path("revision").longValue();
    }

    private void requireSchemeUndelivered(DepartmentPublicationDeliveryLedger.Facts facts, boolean linkedResend) {
        history.requireSchemeUndelivered(facts.contentId(), facts.platform(), facts.accountId(), linkedResend);
    }

    private Next resume(VerifiedPublicationPort port, Task task, ObjectNode result, long actor, Runnable reauthorize,
                        DepartmentPublicationDeliveryLedger.Key key, String hash) {
        boolean queue = port instanceof VerifiedPublicationPort.Queue;
        // 已冻结的意图不能随配置切换到另一个投递通道。
        if (queue != task.plan().at("/view/deliveryMode").asText().equals("ROCKETMQ")
                || queue && !"WAITING_CONFIRM".equals(task.stage())) return fail(result, "PLAN_VERSION_CONFLICT");
        var waitExpires = Instant.parse(task.waitResult().at("/payload/expiresAt").textValue());
        if (task.expiresMs() == null || expired(task.expiresMs(), waitExpires)) {
            return fail(result, "CONFIRMATION_EXPIRED");
        }
        JsonNode plan = task.plan().path("view");
        long accountId = Long.parseLong(plan.at("/target/accountId").textValue());
        var channel = authority.require(accountId, DepartmentPublicationAuthority.Operation.PUBLISH);
        if (channel.version() != task.plan().path("bindingVersion").asLong()) return fail(result, "PLAN_VERSION_CONFLICT");
        String correctionId = task.plan().at("/correction/correctionId").textValue();
        if (correctionId != null) review().checkCorrectionForLogin(correctionId, channel);
        JsonNode draftRef = plan.at("/approvedDraft/draft/ref");
        var content = port.resolveApprovedContent(draftRef, channel);
        if (content == null) {
            // The channel adapter also rejects stale artifacts. Diagnose an actual upgrade without relaxing that guard.
            return fail(result, hasNewerFrozenImage(plan) ? "PLAN_VERSION_CONFLICT" : "CONTENT_NOT_APPROVED");
        }
        if (!plan.path("approvedDraft").equals(content.approvedDraft())) return fail(result, "CONTENT_NOT_APPROVED");
        if (!currentImages(content, false)) return fail(result, "PLAN_VERSION_CONFLICT");
        if (!task.plan().path("rightIds").equals(json.valueToTree(requireRights(channel, content, draftRef)))) {
            return fail(result, "PUBLICATION_RIGHTS_CHANGED");
        }
        // Avoid a channel login check for known duplicate or unresolved targets; repeat under the claim lock.
        history.requireSchemeUndelivered(draftRef.path("contentId").textValue(), "XIAOHONGSHU", accountId, correctionId != null);
        if (expired(task.expiresMs(), waitExpires)) return fail(result, "CONFIRMATION_EXPIRED");
        reauthorize.run();
        authority.requireCurrent(channel, DepartmentPublicationAuthority.Operation.PUBLISH);
        if (!queue) {
            var login = port.login(channel);
            if (expired(task.expiresMs(), waitExpires)) return fail(result, "CONFIRMATION_EXPIRED");
            if (login == VerifiedPublicationPort.LoginState.UNVERIFIED || login == null) return fail(result, "CHANNEL_IDENTITY_UNVERIFIED");
            if (login == VerifiedPublicationPort.LoginState.SIGNED_OUT) {
                reauthorize.run();
                authority.requireCurrent(channel, DepartmentPublicationAuthority.Operation.PUBLISH);
                var qr = port.loginReference(channel, actor, task.expiresMs());
                if (expired(task.expiresMs(), waitExpires)) return fail(result, "CONFIRMATION_EXPIRED");
                if (qr == null || qr.reference() == null || !qr.reference().matches("[A-Za-z0-9_-]{1,128}")) {
                    return fail(result, "CHANNEL_LOGIN_UNAVAILABLE");
                }
                long expires = Math.min(qr.expiresMs(), task.expiresMs());
                if (expires <= clock.instant().toEpochMilli()) return fail(result, "CHANNEL_LOGIN_EXPIRED");
                var view = json.createObjectNode().put("qrRef", qr.reference()).put("expiresAt", Instant.ofEpochMilli(expires).toString());
                view.set("plan", plan.path("ref"));
                view.set("target", plan.path("target"));
                wait(result, plan, view, LOGIN, "CHECK_LOGIN", expires);
                return new Next("WAITING_LOGIN", task.plan(), task.expiresMs());
            }
            if ("WAITING_LOGIN".equals(task.stage())) {
                return confirmWait(result, task.plan(), task.expiresMs());
            }
        }
        if (!queue && !(port instanceof VerifiedPublicationPort.Delivery)) return fail(result, "PUBLICATION_DELIVERY_NOT_CONFIGURED");
        var uses = content.uses().stream().map(use -> new DepartmentPublicationDeliveryLedger.RightUse(
                authority.requireRight(channel, use), use.imageUuid(), use.imageVersion(), use.imageHash(), use.purpose()))
                .sorted(Comparator.comparing(DepartmentPublicationDeliveryLedger.RightUse::rightId)).toList();
        if (!task.plan().path("rightIds").equals(json.valueToTree(uses.stream()
                .map(DepartmentPublicationDeliveryLedger.RightUse::rightId).toList()))) {
            return fail(result, "PUBLICATION_RIGHTS_CHANGED");
        }
        var reference = plan.path("ref");
        var facts = new DepartmentPublicationDeliveryLedger.Facts(actor, channel.departmentId(), accountId, channel.version(),
                queue ? VerifiedPublicationPort.Queue.LEDGER_PLATFORM : "XIAOHONGSHU", reference.path("planId").textValue(), reference.path("planVersion").longValue(),
                reference.path("snapshotHash").textValue(), draftRef.path("contentId").textValue(),
                draftRef.path("revision").longValue(), draftRef.path("contentHash").textValue(), uses);
        reauthorize.run();
        if (correctionId != null) {
            var attempt = review().acceptResend(key, correctionId, hash, task.plan().path("replacement").booleanValue(), original -> {
                if (expired(task.expiresMs(), waitExpires)) {
                    throw CampaignDomainException.conflict(com.bkanent.common.marketing.campaign.CampaignErrorCode.CONFIRMATION_EXPIRED,
                            "Resend confirmation expired");
                }
                // The review service already holds the original attempt and account authority locks.
                // Read history without attempt row locks: dispatch can hold an attempt while waiting for this account.
                requireSchemeUndelivered(facts, true);
                if (!lockCurrentImages(content)) {
                    throw CampaignDomainException.conflict(com.bkanent.common.marketing.campaign.CampaignErrorCode.PLAN_VERSION_CONFLICT,
                            "Publication image version changed");
                }
                if (expired(task.expiresMs(), waitExpires)) {
                    throw CampaignDomainException.conflict(com.bkanent.common.marketing.campaign.CampaignErrorCode.CONFIRMATION_EXPIRED,
                            "Resend confirmation expired");
                }
                reauthorize.run();
                return facts;
            });
            if (attempt.status() != DepartmentPublicationDeliveryLedger.Status.PENDING) throw invalid();
        } else {
            // Serialize claims across workflow runs on this account before reading history or locking images.
            if (!channel.equals(authority.requireForDispatch(accountId))) return fail(result, "PLAN_VERSION_CONFLICT");
            requireSchemeUndelivered(facts, false);
            // 两个投递模式共用业务意图；旧外发或待消费的消息不能靠切换配置绕过。
            history.requireSchemeUndelivered(facts.contentId(), queue ? "XIAOHONGSHU" : VerifiedPublicationPort.Queue.LEDGER_PLATFORM,
                    accountId, false);
            if (!lockCurrentImages(content)) return fail(result, "PLAN_VERSION_CONFLICT");
            if (expired(task.expiresMs(), waitExpires)) return fail(result, "CONFIRMATION_EXPIRED");
            reauthorize.run();
            delivery.createOrRead(key, facts);
        }
        var claim = delivery.claim(key, Duration.ofSeconds(15)).orElseThrow(DepartmentPublicationWorkflow::invalid);
        var stored = ((ObjectNode) task.plan()).deepCopy().put("deliveryMessage", key.messageId()).put("deliveryCommandHash", hash);
        return new Next("DISPATCHING", stored, task.expiresMs(), new Dispatch(port, channel, content, facts, claim, hash));
    }

    private boolean hasNewerFrozenImage(JsonNode plan) {
        for (var image : plan.at("/approvedDraft/draft/assetRefs")) {
            // Only report a version conflict when the stored, previously authorized plan has a provably newer pointer.
            String id = image.path("assetId").textValue();
            var version = image.path("version");
            if (id == null || !version.isIntegralNumber() || !version.canConvertToLong() || version.longValue() < 1) continue;
            if (Boolean.TRUE.equals(jdbc.query("""
                    SELECT 1 FROM marketing_draft_image_publication WHERE image_uuid=? AND image_revision>?
                    """, (org.springframework.jdbc.core.ResultSetExtractor<Boolean>) rs -> rs.next(), id, version.longValue()))) {
                return true;
            }
        }
        return false;
    }

    private boolean lockCurrentImages(VerifiedPublicationPort.PreparedContent content) {
        // The successor draft path holds these same publication rows before checking for old attempts.
        return currentImages(content, true);
    }

    private boolean currentImages(VerifiedPublicationPort.PreparedContent content, boolean lock) {
        String sql = """
                SELECT 1 FROM marketing_draft_image_publication
                WHERE image_uuid=? AND image_revision=? AND image_hash=?
                """;
        return content.uses().stream().sorted(Comparator.comparing(DepartmentPublicationAuthority.Use::imageUuid)).allMatch(use ->
                Boolean.TRUE.equals(jdbc.query(lock ? sql + " FOR UPDATE" : sql,
                        (org.springframework.jdbc.core.ResultSetExtractor<Boolean>) rs -> rs.next(),
                        use.imageUuid(), use.imageVersion(), use.imageHash())));
    }

    private DispatchResult deliver(Dispatch dispatch, Task task, Runnable reauthorize) {
        var facts = dispatch.facts();
        var channel = dispatch.channel();
        var claim = dispatch.claim();
        var planDeadline = Instant.ofEpochMilli(task.expiresMs());
        var leaseDeadline = claim.expiresAt();
        var deadline = planDeadline.isBefore(leaseDeadline) ? planDeadline : leaseDeadline;
        try {
            reauthorize.run();
            if (task.plan().has("correction")) {
                var linked = delivery.find(claim.key()).orElseThrow(DepartmentPublicationWorkflow::invalid);
                if (!channel.equals(review().requireForResend(linked))) return blockedDelivery();
            } else {
                if (!channel.equals(authority.requireForDispatch(channel.accountId()))) return blockedDelivery();
                for (var right : facts.uses()) {
                    var use = new DepartmentPublicationAuthority.Use(facts.contentId(), facts.contentRevision(), facts.contentHash(),
                            right.imageUuid(), right.imageVersion(), right.imageHash(), right.purpose());
                    authority.requireExactRightForDispatch(channel, use, right.rightId());
                }
            }
            var current = dispatch.sender().resolveApprovedContent(task.plan().at("/view/approvedDraft/draft/ref"), channel);
            if (current == null || !dispatch.content().equals(current) || !lockCurrentImages(current)
                    || !clock.instant().isBefore(deadline) || !delivery.isCurrentClaim(claim)) return blockedDelivery();
            reauthorize.run();
        } catch (RuntimeException unavailable) {
            return blockedDelivery();
        }
        try {
            // The claim was committed before this transaction. Any failure after invoking the sender is ambiguous.
            if (dispatch.sender() instanceof VerifiedPublicationPort.Queue producer) {
                var attempt = delivery.find(claim.key()).orElseThrow(DepartmentPublicationWorkflow::invalid);
                return switch (producer.enqueue(attempt, dispatch.content(), deadline)) {
                    case ENQUEUED -> new DispatchResult(DepartmentPublicationDeliveryLedger.Outcome.ENQUEUED, null);
                    case FAILED -> blockedDelivery();
                    default -> new DispatchResult(DepartmentPublicationDeliveryLedger.Outcome.OUTCOME_UNKNOWN, null);
                };
            }
            var response = ((VerifiedPublicationPort.Delivery) dispatch.sender()).publish(channel, dispatch.content(), deadline);
            if (response != null && response.status() != null && response.status() != VerifiedPublicationPort.DeliveryStatus.ENQUEUED) {
                return new DispatchResult(DepartmentPublicationDeliveryLedger.Outcome.valueOf(response.status().name()), response.externalId());
            }
        } catch (RuntimeException uncertain) {
            // Do not log provider details; they may contain publication content or channel session data.
        }
        return new DispatchResult(DepartmentPublicationDeliveryLedger.Outcome.OUTCOME_UNKNOWN, null);
    }

    private static DispatchResult blockedDelivery() {
        return new DispatchResult(DepartmentPublicationDeliveryLedger.Outcome.FAILED, null);
    }

    private JsonNode completeDelivery(JsonNode request, String run, DepartmentPublicationDeliveryLedger.Key key, String hash, Task task) {
        delivery.expireClaim(key);
        var attempt = delivery.find(key).orElseThrow(DepartmentPublicationWorkflow::invalid);
        if (attempt.recordedAt() == null) throw new IllegalStateException("PUBLICATION_ATTEMPT_PENDING");
        boolean queue = VerifiedPublicationPort.Queue.LEDGER_PLATFORM.equals(attempt.facts().platform());
        var result = resultEnvelope(request, run);
        if (queue && attempt.status() != DepartmentPublicationDeliveryLedger.Status.ENQUEUED) {
            boolean unknown = attempt.status() == DepartmentPublicationDeliveryLedger.Status.OUTCOME_UNKNOWN;
            fail(result, unknown ? "PUBLICATION_QUEUE_OUTCOME_UNKNOWN" : "PUBLICATION_QUEUE_NOT_ACCEPTED");
            if (unknown) ((ObjectNode) result.path("payload")).put("diagnosticId", attempt.attemptId())
                    .put("recovery", "HUMAN_RECONCILIATION");
        } else {
            result.put("status", "SUCCEEDED");
            var receipt = result.putObject("payload").put("receiptId", attempt.receiptId())
                    .put("attemptId", attempt.attemptId()).put("attemptVersion", attempt.attemptVersion())
                    .put("status", attempt.status().name()).put("recordedAt", attempt.recordedAt().toString());
            receipt.set("plan", planRef(attempt.facts()));
            if (attempt.externalId() != null) receipt.put("externalPublishId", attempt.externalId());
            if (task.plan().has("correction")) {
                receipt.put("previousAttemptId", task.plan().at("/correction/attemptId").textValue());
            }
            if (queue) receipt.put("queueMessageKey", attempt.attemptId());
        }
        contracts.validateResponse(AGENT, request.path("action").textValue(), VERSION, request, result);
        saveStage(key.taskId(), new Next("DONE", task.plan(), task.expiresMs()), null);
        saveReceipt(key, hash, result);
        return read(result.toString());
    }

    private boolean expired(long planExpires, Instant waitExpires) {
        Instant now = clock.instant();
        return now.toEpochMilli() >= planExpires || !now.isBefore(waitExpires);
    }

    private List<String> requireRights(DepartmentPublicationAuthority.Channel channel, VerifiedPublicationPort.PreparedContent content, JsonNode ref) {
        JsonNode assets = content.approvedDraft().at("/draft/assetRefs");
        if (!assets.isArray() || assets.isEmpty() || assets.size() != content.uses().size()) {
            throw CampaignDomainException.forbidden("exact image publication rights required");
        }
        Set<String> seen = new HashSet<>();
        var rights = new java.util.ArrayList<String>();
        for (var use : content.uses()) {
            boolean selected = assets.valueStream().anyMatch(asset -> use.imageUuid().equals(asset.path("assetId").textValue())
                    && use.imageVersion() == asset.path("version").asLong() && use.imageHash().equals(asset.path("contentHash").textValue()));
            if (!seen.add(use.imageUuid()) || !selected || !use.contentId().equals(ref.path("contentId").textValue())
                    || use.contentRevision() != ref.path("revision").asLong() || !use.contentHash().equals(ref.path("contentHash").textValue())) {
                throw CampaignDomainException.forbidden("exact image publication rights required");
            }
            rights.add(authority.requireRight(channel, use));
        }
        rights.sort(String::compareTo);
        return List.copyOf(rights);
    }

    private Next confirmWait(ObjectNode result, JsonNode stored, long expires) {
        JsonNode plan = stored.path("view");
        if (stored.has("correction")) {
            var view = json.createObjectNode();
            view.set("plan", plan);
            view.set("correction", stored.path("correction"));
            wait(result, plan, view, CONFIRM_RESEND, "REPUBLISH", expires);
        } else {
            wait(result, plan, plan, CONFIRM, "PUBLISH", expires);
        }
        return new Next("WAITING_CONFIRM", stored, expires);
    }

    private static void wait(ObjectNode result, JsonNode plan, JsonNode view, String action, String choice, long expires) {
        var payload = result.put("status", "WAITING_HUMAN").putObject("payload")
                .put("challengeId", UUID.randomUUID().toString()).put("humanAction", action)
                .put("expiresAt", Instant.ofEpochMilli(expires).toString());
        payload.putObject("subject").put("resourceType", "marketing-publication")
                .put("resourceId", plan.at("/ref/planId").textValue()).put("revision", plan.at("/ref/planVersion").asText());
        payload.putArray("allowedDecisions").add(choice);
        payload.set("view", view);
    }

    private static Next fail(ObjectNode result, String code) {
        result.put("status", "FAILED").putObject("payload").put("code", code)
                .put("message", "Publication is not available for this request").put("recovery", "NONE");
        return new Next("DONE", null, null);
    }

    private JsonNode read(String value) {
        try {
            return value == null ? null : json.readTree(value);
        } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
            throw invalid();
        }
    }

    private static String encode(JsonNode value) { return value == null ? null : value.toString(); }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("INVALID_PUBLICATION_REQUEST"); }

    private record Task(String stage, JsonNode plan, JsonNode waitResult, Long expiresMs) { }
    private record Frozen(JsonNode state, Long expiresMs) { }
    private record Next(String stage, JsonNode plan, Long expiresMs, Dispatch dispatch) {
        Next(String stage, JsonNode plan, Long expiresMs) { this(stage, plan, expiresMs, null); }
    }
    private record Receipt(String hash, JsonNode result) { }
    private record Admission(JsonNode response, Dispatch dispatch) { }
    private record Dispatch(VerifiedPublicationPort sender, DepartmentPublicationAuthority.Channel channel,
                            VerifiedPublicationPort.PreparedContent content, DepartmentPublicationDeliveryLedger.Facts facts,
                            DepartmentPublicationDeliveryLedger.Claim claim, String commandHash) { }
    private record DispatchResult(DepartmentPublicationDeliveryLedger.Outcome status, String externalId) { }
}
