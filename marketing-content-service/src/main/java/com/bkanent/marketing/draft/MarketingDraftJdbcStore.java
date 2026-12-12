package com.bkanent.marketing.draft;

import com.bkanent.common.a2a.workflow.MarketingSaveLineage;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;

/** The supervised draft namespace is independent of legacy marketing content and campaign plans. */
@Repository
class MarketingDraftJdbcStore {
    private static final String REFRESHED_FROM = "_imageRefreshSource";
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    MarketingDraftJdbcStore(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    void reserve(String taskId, String scope, long owner, String run, String session, JsonNode request) {
        jdbc.update("""
                INSERT INTO marketing_workflow_draft_task
                (task_id,idempotency_scope,owner_user_id,run_id,session_id,workflow_id,action_name,initial_request_json,stage)
                VALUES (?,?,?,?,?,?,?,?,'INITIAL') ON DUPLICATE KEY UPDATE task_id=task_id
                """, taskId, scope, owner, run, session, request.path("workflowId").textValue(),
                request.path("action").textValue(), request.toString());
    }

    Task lockTask(String taskId) {
        return jdbc.query("""
                SELECT * FROM marketing_workflow_draft_task WHERE task_id=? FOR UPDATE
                """, (rs, row) -> new Task(rs.getString("task_id"), rs.getString("idempotency_scope"),
                rs.getLong("owner_user_id"), rs.getString("run_id"), rs.getString("session_id"),
                rs.getString("workflow_id"), rs.getString("action_name"), read(rs.getString("initial_request_json")),
                Stage.valueOf(rs.getString("stage")), read(rs.getString("state_json")),
                read(rs.getString("checkpoint_json"))), taskId).stream().findFirst().orElse(null);
    }

    void checkpoint(Task task, Stage stage, JsonNode state, JsonNode result) {
        jdbc.update("UPDATE marketing_workflow_draft_task SET stage=?,state_json=?,checkpoint_json=? WHERE task_id=?",
                stage.name(), state.toString(), result.toString(), task.id());
    }

    Receipt receipt(Task task, String messageId) {
        return jdbc.query("""
                SELECT request_hash,result_json FROM marketing_workflow_draft_receipt WHERE task_id=? AND request_message_id=?
                """, (rs, row) -> new Receipt(rs.getString(1), read(rs.getString(2))), task.id(), messageId)
                .stream().findFirst().orElse(null);
    }

    void receipt(Task task, String messageId, String hash, JsonNode result) {
        jdbc.update("""
                INSERT INTO marketing_workflow_draft_receipt (task_id,request_message_id,request_hash,result_json) VALUES (?,?,?,?)
                """, task.id(), messageId, hash, result.toString());
    }

    void recordSaveLineage(Task task, MarketingDraftWorkflowService.Actor actor, JsonNode accepted) {
        String command = accepted.path("idempotencyKey").textValue();
        if (command == null || !command.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
                || !task.id().matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
                || !task.run().matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")) return;
        jdbc.update("""
                INSERT INTO marketing_workflow_draft_save_lineage
                    (task_id,request_id,owner_user_id,company_id,department_id,run_id)
                VALUES (?,?,?,?,?,?)
                """, task.id(), command, actor.owner(), actor.company(), actor.department(), actor.run());
    }

    void linkSaveReceipt(Task task, MarketingDraftWorkflowService.Actor actor, String continuation, JsonNode receipt) {
        var ref = receipt.at("/payload/ref");
        // 只关联刚写入的真实成功回执。改当前部门的续办不能覆盖原属，也不冒充原部门的成功落账。
        var saved = new MarketingSaveLineage.Saved(continuation, receipt.path("messageId").textValue(),
                ref.path("contentId").textValue(), ref.path("revision").longValue(), ref.path("contentHash").textValue());
        jdbc.update("""
                UPDATE marketing_workflow_draft_save_lineage
                SET continuation_id=?,result_message_id=?,content_id=?,revision_no=?,content_hash=?
                WHERE task_id=? AND owner_user_id=? AND company_id=? AND department_id=? AND run_id=?
                  AND continuation_id IS NULL
                """, saved.continuation(), saved.receipt(), saved.content(), saved.revision(), saved.hash(), task.id(),
                actor.owner(), actor.company(), actor.department(), actor.run());
    }

    // 内部按完全限定的原范围只读，不注册入口；旧任务或作用域不符不会回填或被猜为完成。
    java.util.Optional<MarketingSaveLineage.MarketingSave> readSaveLineage(MarketingSaveLineage.Origin expected) {
        return jdbc.query("""
                SELECT p.continuation_id,p.result_message_id,p.content_id,p.revision_no,p.content_hash,
                       d.current_revision,r.content_hash AS stored_hash,x.result_json AS saved_result
                FROM marketing_workflow_draft_save_lineage p
                JOIN marketing_workflow_draft_task t ON t.task_id=p.task_id AND t.owner_user_id=p.owner_user_id
                    AND t.run_id=p.run_id AND t.action_name='marketing.draft.save'
                LEFT JOIN marketing_workflow_draft_receipt x ON x.task_id=p.task_id AND x.request_message_id=p.continuation_id
                LEFT JOIN marketing_workflow_draft d ON d.content_id=p.content_id AND d.owner_user_id=p.owner_user_id
                LEFT JOIN marketing_workflow_draft_revision r ON r.content_id=d.content_id AND r.revision_no=p.revision_no
                WHERE p.task_id=? AND p.run_id=? AND p.request_id=? AND p.owner_user_id=? AND p.company_id=? AND p.department_id=?
                """, (rs, row) -> {
            String continuation = rs.getString("continuation_id");
            if (continuation == null) return new MarketingSaveLineage.MarketingSave(expected, null, false);
            var saved = new MarketingSaveLineage.Saved(continuation, rs.getString("result_message_id"),
                    rs.getString("content_id"), rs.getLong("revision_no"), rs.getString("content_hash"));
            var receipt = read(rs.getString("saved_result"));
            if (!saved.hash().equals(rs.getString("stored_hash")) || receipt == null
                    || !"SUCCEEDED".equals(receipt.path("status").textValue())
                    || !saved.receipt().equals(receipt.path("messageId").textValue())
                    || !saved.continuation().equals(receipt.path("inReplyTo").textValue())
                    || !saved.content().equals(receipt.at("/payload/ref/contentId").textValue())
                    || saved.revision() != receipt.at("/payload/ref/revision").longValue()
                    || !saved.hash().equals(receipt.at("/payload/ref/contentHash").textValue())) {
                throw new org.springframework.dao.DataRetrievalFailureException("营销原稿版证据与账本不一致");
            }
            return new MarketingSaveLineage.MarketingSave(expected, saved, rs.getLong("current_revision") == saved.revision());
        }, expected.rootMessage(), expected.run(), expected.request(), Long.parseLong(expected.actor()),
                expected.company(), expected.department()).stream().findFirst();
    }

    Draft lockDraft(String id, long owner) {
        Head head = jdbc.query("""
                SELECT current_revision,active_review_task_id,review_expires_at FROM marketing_workflow_draft
                WHERE content_id=? AND owner_user_id=? FOR UPDATE
                """, (rs, row) -> new Head(rs.getLong(1), rs.getString(2), instant(rs.getTimestamp(3))),
                id, owner).stream().findFirst().orElse(null);
        if (head == null) return null;
        Revision revision = jdbc.queryForObject("""
                SELECT content_hash,draft_json,listing_snapshot_json FROM marketing_workflow_draft_revision
                WHERE content_id=? AND revision_no=? FOR UPDATE
                """, (rs, row) -> new Revision(rs.getString(1), read(rs.getString(2)), read(rs.getString(3))),
                id, head.revision());
        var view = (ObjectNode) revision.draft();
        JsonNode refreshSource = view.remove(REFRESHED_FROM);
        return new Draft(id, head.revision(), head.activeReviewTask(), head.reviewExpiresAt(), revision.hash(),
                view, revision.listingSnapshot(), refreshSource);
    }

    /** Nonlocking target discovery. The caller locks the account first, then rechecks the active task under the draft lock. */
    LicensedReview activeLicensedReview(String contentId, long revision, long owner) {
        return jdbc.query("""
                SELECT t.task_id,t.initial_request_json,t.state_json
                FROM marketing_workflow_draft d JOIN marketing_workflow_draft_task t ON t.task_id=d.active_review_task_id
                WHERE d.content_id=? AND d.owner_user_id=? AND d.current_revision=? AND t.owner_user_id=?
                  AND t.action_name='marketing.draft.submit-with-licensed-images'
                """, (rs, row) -> new LicensedReview(rs.getString(1), read(rs.getString(2)), read(rs.getString(3))),
                contentId, owner, revision, owner).stream().findFirst().orElse(null);
    }

    record LicensedReview(String taskId, JsonNode initial, JsonNode state) { }

    Long approvedSelectionSource(DraftImageCandidateLedger.DraftRef ref, long owner) {
        return DraftSelectionLineage.approvedSourceRevision(jdbc, mapper, ref.contentId(), ref.revision(), ref.contentHash(), owner);
    }

    void refreshedRevision(String id, long version, String hash, ObjectNode draft, Draft source,
                           boolean replacement, boolean reopen, Instant now) {
        // Keep exact provenance in the immutable working revision, not in the public draft view or review manifest.
        ObjectNode saved = draft.deepCopy();
        var provenance = saved.putObject(REFRESHED_FROM).put("revision", source.version()).put("contentHash", source.hash());
        if (replacement) provenance.put("replacement", true);
        if (reopen) provenance.put("reopenForReview", true);
        revision(id, version, hash, saved, source.listingSnapshot(), now);
    }

    boolean originatedInRun(String contentId, long owner, String run, String session) {
        return Boolean.TRUE.equals(jdbc.query("""
                SELECT r.result_json FROM marketing_workflow_draft_receipt r
                JOIN marketing_workflow_draft_task t ON t.task_id=r.task_id
                WHERE t.owner_user_id=? AND t.run_id=? AND t.session_id=? AND t.action_name='marketing.draft.save'
                """, rs -> {
            while (rs.next()) {
                var receipt = read(rs.getString(1));
                if (receipt != null && "SUCCEEDED".equals(receipt.path("status").textValue())
                        && contentId.equals(receipt.at("/payload/ref/contentId").textValue())) return true;
            }
            return false;
        }, owner, run, session));
    }

    void newDraft(String id, long owner) {
        jdbc.update("INSERT INTO marketing_workflow_draft (content_id,owner_user_id,current_revision) VALUES (?,?,1)", id, owner);
    }

    void revision(String id, long version, String hash, JsonNode draft, JsonNode listingSnapshot, Instant now) {
        jdbc.update("""
                INSERT INTO marketing_workflow_draft_revision
                (content_id,revision_no,content_hash,draft_json,listing_snapshot_json,created_at) VALUES (?,?,?,?,?,?)
                """, id, version, hash, draft.toString(), listingSnapshot.toString(), Timestamp.from(now));
        jdbc.update("""
                UPDATE marketing_workflow_draft SET current_revision=?,active_review_task_id=NULL,review_expires_at=NULL
                WHERE content_id=?
                """, version, id);
    }

    void activeReview(String contentId, String taskId, Instant expiresAt) {
        jdbc.update("UPDATE marketing_workflow_draft SET active_review_task_id=?,review_expires_at=? WHERE content_id=?",
                taskId, expiresAt == null ? null : Timestamp.from(expiresAt), contentId);
    }

    private static Instant instant(Timestamp value) {
        return value == null ? null : value.toInstant();
    }

    boolean approved(Draft draft) {
        return !jdbc.queryForList("""
                SELECT approval_id FROM marketing_workflow_draft_approval WHERE content_id=? AND revision_no=? FOR UPDATE
                """, String.class, draft.id(), draft.version()).isEmpty();
    }

    void approval(Task task, Draft draft, String approvalId, JsonNode confirmedSnapshot, Instant now) {
        jdbc.update("""
                INSERT INTO marketing_workflow_draft_approval
                (approval_id,content_id,revision_no,task_id,owner_user_id,confirmed_listing_snapshot_json,approved_at)
                VALUES (?,?,?,?,?,?,?)
                """, approvalId, draft.id(), draft.version(), task.id(), task.owner(), confirmedSnapshot.toString(), Timestamp.from(now));
    }

    void audit(Task task, String messageId, String kind, String approvalId, String decisionId, String dependencyResultId,
               JsonNode details, Instant now) {
        jdbc.update("""
                INSERT INTO marketing_workflow_draft_audit
                (task_id,request_message_id,event_kind,owner_user_id,approval_id,decision_id,dependency_result_id,details_json,recorded_at)
                VALUES (?,?,?,?,?,?,?,?,?)
                """, task.id(), messageId, kind, task.owner(), approvalId, decisionId, dependencyResultId,
                details.toString(), Timestamp.from(now));
    }

    private JsonNode read(String json) {
        if (json == null) return null;
        try {
            return mapper.readTree(json);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Corrupt persisted marketing workflow JSON", failure);
        }
    }

    enum Stage { INITIAL, SAVE_SOURCE, REVIEW, REVIEW_SOURCE, PRICE, PRICE_SOURCE, DONE }
    record Task(String id, String scope, long owner, String run, String session, String workflow, String action,
                JsonNode initial, Stage stage, JsonNode state, JsonNode checkpoint) { }
    record Receipt(String hash, JsonNode result) { }
    record Draft(String id, long version, String activeReviewTask, Instant reviewExpiresAt, String hash,
                 JsonNode view, JsonNode listingSnapshot, JsonNode refreshSource) { }
    private record Head(long revision, String activeReviewTask, Instant reviewExpiresAt) { }
    private record Revision(String hash, JsonNode draft, JsonNode listingSnapshot) { }
}
