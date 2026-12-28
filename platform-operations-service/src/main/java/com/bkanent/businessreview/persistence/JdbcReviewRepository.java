package com.bkanent.businessreview.persistence;

import com.bkanent.businessreview.domain.ReviewDomain.*;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Objects;
import java.util.UUID;

@Repository
public class JdbcReviewRepository implements ReviewRepository {
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public JdbcReviewRepository(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    @Override
    @Transactional
    public void create(ReviewMatter matter, ReviewObservation observation) {
        jdbc.update("INSERT INTO store_review_matter "
                        + "(review_id, store_id, actor_id, dataset_id, data_mode, status, version, matter_json, company_id, store_org_id) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                matter.reviewId(), matter.storeId(), matter.actorId(), matter.datasetId(),
                matter.dataMode().name(), matter.status().name(), matter.version(), write(matter),matter.companyId(),matter.storeOrgId());
        appendDiagnosisEvidence(matter,1);
        saveObservation(observation);
    }

    private void appendDiagnosisEvidence(ReviewMatter matter,int revision) {
        jdbc.update("INSERT INTO store_review_diagnosis_revision(review_id,diagnosis_revision,diagnosis_json) VALUES(?,?,?)",
                matter.reviewId(),revision,write(matter.diagnosis()));
        for(ReviewFact fact:matter.evidence()){
            SourceReference source=fact.source();
            jdbc.update("INSERT INTO store_review_evidence(evidence_id,review_id,source_system,source_id,revision,observed_at,event_time,"
                        +"data_mode,dataset_id,source_status,evidence_json,diagnosis_revision) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                    UUID.randomUUID().toString(),matter.reviewId(),source.sourceSystem(),source.sourceId(),source.revision(),
                    utc(source.observedAt()),utc(source.eventTime()),source.dataMode().name(),source.datasetId(),source.sourceStatus(),write(fact),revision);
        }
    }
    @Override
    public Optional<ReviewMatter> findMatter(String reviewId) {
        List<ReviewMatter> results = jdbc.query("SELECT matter_json FROM store_review_matter WHERE review_id = ?",
                (rs, row) -> read(rs.getString(1), ReviewMatter.class), reviewId);
        return results.stream().findFirst();
    }

    @Override
    public List<ReviewMatter> listMatters(long storeId, int limit, int offset) {
        return jdbc.query("SELECT matter_json FROM store_review_matter WHERE store_id = ? "
                        + "ORDER BY created_at DESC, review_id DESC LIMIT ? OFFSET ?",
                (rs, row) -> read(rs.getString(1), ReviewMatter.class), storeId, limit, offset);
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markPendingReview(String reviewId) {
        markPendingReview(reviewId,findMatter(reviewId).orElseThrow(ReviewNotFoundException::new).version());
    }
    @Override @Transactional(propagation=Propagation.REQUIRES_NEW)
    public void markPendingReview(String reviewId,long expectedMatterVersion) {
        List<ReviewMatter> locked=jdbc.query("SELECT matter_json FROM store_review_matter WHERE review_id=? FOR UPDATE",
                (rs,row)->read(rs.getString(1),ReviewMatter.class),reviewId);
        if(locked.isEmpty())throw new ReviewNotFoundException();
        ReviewMatter matter=locked.get(0);
        if(matter.version()!=expectedMatterVersion)return;
        ReviewMatter pending=matter.withState(MatterStatus.PLAN_PENDING_REVIEW,matter.version()+1);
        int changed = jdbc.update("UPDATE store_review_matter SET status = ?, version = ?, matter_json = ? "
                        + "WHERE review_id = ? AND status <> ?",
                pending.status().name(), pending.version(), write(pending), reviewId,
                MatterStatus.PLAN_PENDING_REVIEW.name());
        if (changed != 1) return;
        stalePendingPlans(reviewId);
    }
    private void stalePendingPlans(String reviewId) {
        List<ReviewPlan> plans = jdbc.query("SELECT plan_json FROM store_review_plan_revision "
                        + "WHERE review_id = ? AND plan_status = 'PENDING'",
                (rs, row) -> readPlan(rs.getString(1)), reviewId);
        for (ReviewPlan plan : plans) {
            ReviewPlan stale=plan.withStatus("STALE");
            jdbc.update("UPDATE store_review_plan_revision SET plan_status = 'STALE', plan_json = ? "
                            + "WHERE review_id = ? AND plan_version = ?",
                    write(stale), reviewId, plan.version());
        }
    }

    @Override
    public Optional<ReviewPlan> findPlan(String reviewId, int version) {
        List<ReviewPlan> results = jdbc.query("SELECT plan_json FROM store_review_plan_revision "
                        + "WHERE review_id = ? AND plan_version = ?",
                (rs, row) -> readPlan(rs.getString(1)), reviewId, version);
        return results.stream().findFirst();
    }

    @Override
    public Optional<ReviewPlan> findLatestPlan(String reviewId) {
        List<ReviewPlan> results = jdbc.query("SELECT plan_json FROM store_review_plan_revision "
                        + "WHERE review_id = ? ORDER BY plan_version DESC LIMIT 1",
                (rs, row) -> readPlan(rs.getString(1)), reviewId);
        return results.stream().findFirst();
    }

    @Override
    public List<ReviewPlan> listPlans(String reviewId) {
        return jdbc.query("SELECT plan_json FROM store_review_plan_revision WHERE review_id = ? ORDER BY plan_version DESC",
                (rs, row) -> readPlan(rs.getString(1)), reviewId);
    }

    @Override
    public int latestDiagnosisRevision(String reviewId) {
        Integer revision = jdbc.queryForObject("SELECT COALESCE(MAX(diagnosis_revision), 0) "
                + "FROM store_review_diagnosis_revision WHERE review_id = ?", Integer.class, reviewId);
        return revision == null ? 0 : revision;
    }

    @Override
    @Transactional
    public void appendPlan(ReviewPlan plan, long expectedMatterVersion) {
        int updated = jdbc.update("UPDATE store_review_matter SET version = version + 1, status = 'PLANNED' "
                        + "WHERE review_id = ? AND version = ?",
                plan.reviewId(), expectedMatterVersion);
        if (updated != 1) throw new ReviewConflictException("REVIEW_VERSION_CONFLICT");
        jdbc.update("INSERT INTO store_review_plan_revision "
                        + "(review_id, plan_version, diagnosis_revision, owner_actor_id, due_at, parameter_hash, plan_status, plan_json) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                plan.reviewId(), plan.version(), plan.diagnosisRevision(), null,
                null, plan.parameterHash(),
                plan.status(), write(plan));
        ReviewMatter matter = findMatter(plan.reviewId()).orElseThrow(ReviewNotFoundException::new);
        ReviewMatter planned=matter.withState(MatterStatus.PLANNED,expectedMatterVersion+1);
        jdbc.update("UPDATE store_review_matter SET matter_json = ? WHERE review_id = ?",
                write(planned), plan.reviewId());
    }

    @Override
    @Transactional
    public ConfirmationReceipt confirm(ReviewPlan plan, String requestId, String parameterHash, long actorId) {
        // 与新计划保存锁同一复盘主行；用当前读复核版本，不沿用来源检查之前的事务快照。
        var lockedMatter = jdbc.query("SELECT review_id FROM store_review_matter WHERE review_id = ? FOR UPDATE",
                (rs, row) -> rs.getString(1), plan.reviewId());
        if (lockedMatter.isEmpty()) throw new ReviewNotFoundException();
        var latest = jdbc.query("SELECT plan_version FROM store_review_plan_revision "
                        + "WHERE review_id = ? ORDER BY plan_version DESC LIMIT 1 FOR UPDATE",
                (rs, row) -> rs.getInt(1), plan.reviewId());
        if (latest.size() != 1 || latest.get(0) != plan.version())
            throw new ReviewConflictException("PLAN_VERSION_NOT_CURRENT");

        String scopeKey = "confirm:" + plan.reviewId();
        int inserted;
        try {
            inserted = jdbc.update("INSERT INTO store_review_idempotency "
                            + "(scope_key, request_id, payload_hash, receipt_json) VALUES (?, ?, ?, '')",
                    scopeKey, requestId, parameterHash);
        } catch (DuplicateKeyException duplicate) {
            inserted = 0;
        }
        // 同号并发已提交时也使用当前读，避免旧事务快照误报没有原回执。
        List<Idempotency> prior = jdbc.query("SELECT payload_hash, receipt_json FROM store_review_idempotency "
                        + "WHERE scope_key = ? AND request_id = ? FOR UPDATE",
                (rs, row) -> new Idempotency(rs.getString(1), rs.getString(2)), scopeKey, requestId);
        if (prior.size() != 1) throw new ReviewConflictException("IDEMPOTENCY_RECEIPT_UNAVAILABLE");
        if (!prior.get(0).payloadHash().equals(parameterHash))
            throw new ReviewConflictException("IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_HASH");
        if (inserted == 0) {
            if (prior.get(0).receiptJson().isBlank())
                throw new ReviewConflictException("IDEMPOTENCY_RECEIPT_PENDING");
            ConfirmationReceipt original=read(prior.get(0).receiptJson(),ConfirmationReceipt.class);
            if(original.confirmedByActorId()==null||original.confirmedByActorId()!=actorId)
                throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.PERMISSION_DENIED);
            return original;
        }
        if (!"PENDING".equals(plan.status())||plan.legacyHistoryOnly()) throw new ReviewConflictException("PLAN_NOT_CONFIRMABLE");
        int confirmed = jdbc.update("UPDATE store_review_plan_revision SET plan_status = 'CONFIRMED' "
                        + "WHERE review_id = ? AND plan_version = ? AND plan_status = 'PENDING' "
                        + "AND parameter_hash = ?",
                plan.reviewId(), plan.version(), plan.parameterHash());
        if (confirmed != 1) throw new ReviewConflictException("PLAN_VERSION_NOT_CURRENT");
        ReviewPlan confirmedPlan=plan.withStatus("CONFIRMED");
        jdbc.update("UPDATE store_review_plan_revision SET plan_json = ? WHERE review_id = ? AND plan_version = ?",
                write(confirmedPlan), plan.reviewId(), plan.version());
        Instant now = Instant.now();
        List<ReviewAction> actions = new ArrayList<>();
        for (PlanAction item : plan.actions()) {
            if(item.ownerActorId()==null||item.dueAt()==null)throw new ReviewConflictException("PLAN_ASSIGNEE_REQUIRED");
            ReviewAction action = new ReviewAction(UUID.randomUUID().toString(), plan.reviewId(),
                    plan.version(), 1, item.description(), ActionStatus.CONFIRMED, null, actorId, now, null, null,
                    item.ownerActorId(),item.dueAt(),false,false);
            jdbc.update("INSERT INTO store_review_action "
                            + "(action_id, review_id, plan_version, action_version, action_status, evidence_level, feedback_note, action_json,owner_actor_id,due_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    action.actionId(), action.reviewId(), action.planVersion(), action.version(), action.status().name(),
                    null, null, write(action),action.ownerActorId(),utc(action.dueAt()));
            actions.add(action);
        }
        ConfirmationReceipt receipt = new ConfirmationReceipt(requestId, plan.reviewId(), plan.version(),
                parameterHash, actions, now,actorId);
        jdbc.update("UPDATE store_review_idempotency SET receipt_json = ? WHERE scope_key = ? AND request_id = ?",
                write(receipt), scopeKey, requestId);
        ReviewMatter matter = findMatter(plan.reviewId()).orElseThrow(ReviewNotFoundException::new);
        ReviewMatter active=matter.withState(MatterStatus.IN_PROGRESS,matter.version());
        jdbc.update("UPDATE store_review_matter SET status = 'IN_PROGRESS', matter_json = ? WHERE review_id = ?",
                write(active), plan.reviewId());
        jdbc.update("INSERT INTO store_review_action_receipt "
                        + "(receipt_id, review_id, request_id, receipt_type, receipt_json) VALUES (?, ?, ?, ?, ?)",
                UUID.randomUUID().toString(), plan.reviewId(), requestId, "PLAN_CONFIRMED", write(receipt));
        return receipt;
    }

    @Override
    public Optional<ReviewAction> findAction(String actionId) {
        List<ReviewAction> results = jdbc.query("SELECT action_json FROM store_review_action WHERE action_id = ?",
                (rs, row) -> readAction(rs.getString(1)), actionId);
        return results.stream().findFirst();
    }

    @Override
    @Transactional
    public ReviewAction recordUserFeedback(String reviewId, String actionId, ActionStatus nextStatus, String note,
                                           long actorId, long expectedActionVersion, String requestId, String payloadHash) {
        String scopeKey = "feedback:" + reviewId;
        int inserted;
        try {
            inserted = jdbc.update("INSERT INTO store_review_idempotency "
                            + "(scope_key, request_id, payload_hash, receipt_json) VALUES (?, ?, ?, '')",
                    scopeKey, requestId, payloadHash);
        } catch (DuplicateKeyException duplicate) {
            inserted = 0;
        }
        List<Idempotency> prior = jdbc.query("SELECT payload_hash, receipt_json FROM store_review_idempotency "
                        + "WHERE scope_key = ? AND request_id = ?",
                (rs, row) -> new Idempotency(rs.getString(1), rs.getString(2)), scopeKey, requestId);
        if (prior.size() != 1) throw new ReviewConflictException("IDEMPOTENCY_RECEIPT_UNAVAILABLE");
        if (!prior.get(0).payloadHash().equals(payloadHash))
            throw new ReviewConflictException("IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_HASH");
        if (inserted == 0) {
            if (prior.get(0).receiptJson().isBlank()) throw new ReviewConflictException("IDEMPOTENCY_RECEIPT_PENDING");
            return read(prior.get(0).receiptJson(), ReviewAction.class);
        }
        ReviewAction current = findAction(actionId).orElseThrow(ReviewNotFoundException::new);
        if (!current.reviewId().equals(reviewId)) throw new ReviewNotFoundException();
        if(current.ownerActorId()==null||current.ownerActorId()!=actorId||current.legacyHistoryOnly())
            throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.PERMISSION_DENIED);
        if (current.version() != expectedActionVersion) throw new ReviewConflictException("ACTION_VERSION_CONFLICT");
        boolean valid = (current.status() == ActionStatus.CONFIRMED || current.status() == ActionStatus.IN_PROGRESS)
                && (nextStatus == ActionStatus.IN_PROGRESS || nextStatus == ActionStatus.DONE
                || nextStatus == ActionStatus.CANCELLED);
        if (!valid) throw new ReviewConflictException("ILLEGAL_ACTION_TRANSITION");
        ReviewAction updated = new ReviewAction(current.actionId(), current.reviewId(), current.planVersion(),
                current.version() + 1,
                current.description(), nextStatus, EvidenceLevel.USER_REPORTED, actorId, Instant.now(), null, note,
                current.ownerActorId(),current.dueAt(),false,current.legacyHistoryOnly());
        int changed = jdbc.update("UPDATE store_review_action SET action_version = ?, action_status = ?, evidence_level = ?, "
                        + "feedback_note = ?, action_json = ? WHERE action_id = ? AND action_version = ? AND action_status = ?",
                updated.version(),
                updated.status().name(), updated.evidenceLevel().name(), note, write(updated),
                actionId, expectedActionVersion, current.status().name());
        if (changed != 1) throw new ReviewConflictException("ACTION_VERSION_CONFLICT");
        jdbc.update("UPDATE store_review_idempotency SET receipt_json = ? WHERE scope_key = ? AND request_id = ?",
                write(updated), scopeKey, requestId);
        jdbc.update("INSERT INTO store_review_action_receipt "
                        + "(receipt_id, review_id, request_id, receipt_type, receipt_json) VALUES (?, ?, ?, ?, ?)",
                UUID.randomUUID().toString(), reviewId, requestId, "ACTION_FEEDBACK", write(updated));
        return updated;
    }

    @Override
    public ReviewObservation saveObservation(ReviewObservation observation) {
        jdbc.update("INSERT INTO store_review_observation "
                        + "(observation_id, review_id, data_mode, observed_at, observation_json) VALUES (?, ?, ?, ?, ?)",
                UUID.randomUUID().toString(), observation.reviewId(), observation.dataMode().name(),
                utc(observation.observedAt()), write(observation));
        return observation;
    }

    @Override
    public Optional<ReviewObservation> findLatestObservation(String reviewId) {
        List<ReviewObservation> results = jdbc.query("SELECT observation_json FROM store_review_observation "
                        + "WHERE review_id = ? ORDER BY observed_at DESC, observation_id DESC LIMIT 1",
                (rs, row) -> read(rs.getString(1), ReviewObservation.class), reviewId);
        return results.stream().findFirst();
    }

    @Override
    public List<ReviewAction> listActions(String reviewId) {
        return jdbc.query("SELECT action_json FROM store_review_action WHERE review_id = ? ORDER BY action_id",
                (rs, row) -> readAction(rs.getString(1)), reviewId);
    }

    @Override @Transactional
    public ReviewMatter refreshWithReceipt(ReviewMatter replacement,ReviewObservation observation,long expectedMatterVersion,
                                          String scopeKey,String requestId,String payloadHash) {
        return once(scopeKey,requestId,payloadHash,ReviewMatter.class,()->{
            var rows=jdbc.query("SELECT matter_json FROM store_review_matter WHERE review_id=? FOR UPDATE",
                    (rs,n)->read(rs.getString(1),ReviewMatter.class),replacement.reviewId());
            if(rows.isEmpty())throw new ReviewNotFoundException();
            var current=rows.get(0);
            if(current.version()!=expectedMatterVersion||!current.formal()||replacement.version()!=expectedMatterVersion+1)
                throw new ReviewConflictException("REVIEW_VERSION_CONFLICT");
            if(Objects.equals(current.reportId(),replacement.reportId()))throw new ReviewConflictException("REVIEW_SOURCE_UNCHANGED");
            int next=latestDiagnosisRevision(current.reviewId())+1;
            stalePendingPlans(current.reviewId());
            appendDiagnosisEvidence(replacement,next);
            saveObservation(observation);
            int changed=jdbc.update("UPDATE store_review_matter SET dataset_id=?, data_mode=?, status=?, version=?, matter_json=? WHERE review_id=? AND version=?",
                    replacement.datasetId(),replacement.dataMode().name(),replacement.status().name(),replacement.version(),write(replacement),
                    replacement.reviewId(),expectedMatterVersion);
            if(changed!=1)throw new ReviewConflictException("REVIEW_VERSION_CONFLICT");
            return replacement;
        });
    }
    @Override
    public List<DiagnosisHistory> diagnosisHistory(String reviewId){
        var revisions=jdbc.query("SELECT diagnosis_revision,diagnosis_json,created_at FROM store_review_diagnosis_revision WHERE review_id=? ORDER BY diagnosis_revision DESC",
                (rs,n)->new DiagnosisHistory(rs.getInt(1),read(rs.getString(2),ReviewDiagnosis.class),List.of(),
                    rs.getObject(3,LocalDateTime.class).toInstant(ZoneOffset.UTC)),reviewId);
        return revisions.stream().map(rev->new DiagnosisHistory(rev.revision(),rev.diagnosis(),jdbc.query(
                "SELECT evidence_json FROM store_review_evidence WHERE review_id=? AND diagnosis_revision=? ORDER BY evidence_id",
                (rs,n)->read(rs.getString(1),ReviewFact.class),reviewId,rev.revision()),rev.createdAt())).toList();
    }
    @Override
    public Optional<String> priorReceipt(String scopeKey,String requestId,String payloadHash) {
        var prior=jdbc.query("SELECT payload_hash,receipt_json FROM store_review_idempotency WHERE scope_key=? AND request_id=?",
                (rs,n)->new Idempotency(rs.getString(1),rs.getString(2)),scopeKey,requestId);
        if(prior.isEmpty())return Optional.empty();
        return Optional.of(checkedReceipt(prior.get(0),payloadHash));
    }
    private String checkedReceipt(Idempotency prior,String hash) {
        if(!hash.equals(prior.payloadHash()))throw new ReviewConflictException("IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_HASH");
        if(prior.receiptJson()==null||prior.receiptJson().isBlank())throw new ReviewConflictException("IDEMPOTENCY_RECEIPT_PENDING");
        return prior.receiptJson();
    }
    private <T> T once(String scopeKey,String requestId,String hash,Class<T> type,java.util.function.Supplier<T> work) {
        // 同号并发读已提交原回执，不双写；写入与业务事实同一事务。
        int inserted;
        try { inserted=jdbc.update("INSERT INTO store_review_idempotency(scope_key,request_id,payload_hash,receipt_json) VALUES(?,?,?,'')",scopeKey,requestId,hash); }
        catch(DuplicateKeyException duplicate){inserted=0;}
        if(inserted==0){
            var prior=jdbc.queryForObject("SELECT payload_hash,receipt_json FROM store_review_idempotency WHERE scope_key=? AND request_id=? FOR UPDATE",
                (rs,n)->new Idempotency(rs.getString(1),rs.getString(2)),scopeKey,requestId);
            return read(checkedReceipt(prior,hash),type);
        }
        T result=work.get();
        jdbc.update("UPDATE store_review_idempotency SET receipt_json=? WHERE scope_key=? AND request_id=?",write(result),scopeKey,requestId);
        return result;
    }
    @Override @Transactional
    public ReviewMatter createWithReceipt(ReviewMatter matter,ReviewObservation observation,String scopeKey,String requestId,String payloadHash) {
        return once(scopeKey,requestId,payloadHash,ReviewMatter.class,()->{create(matter,observation);return matter;});
    }
    @Override @Transactional
    public ReviewPlan appendPlanWithReceipt(ReviewPlan plan,long expectedMatterVersion,String scopeKey,String requestId,String payloadHash) {
        return once(scopeKey,requestId,payloadHash,ReviewPlan.class,()->{appendPlan(plan,expectedMatterVersion);return plan;});
    }
    @Override
    public List<ReviewAction> listOwnActions(long company,long storeOrg,long store,long actor,int limit,int offset) {
        return jdbc.query("""
                SELECT a.action_json FROM store_review_action a JOIN store_review_matter m ON a.review_id=m.review_id
                WHERE m.company_id=? AND m.store_org_id=? AND m.store_id=? AND a.owner_actor_id=?
                ORDER BY a.action_id LIMIT ? OFFSET ?
                """,(rs,n)->read(rs.getString(1),ReviewAction.class),company,storeOrg,store,actor,limit,offset);
    }
    private ReviewAction readAction(String value) {
        ReviewAction a=read(value,ReviewAction.class);
        if(a.ownerActorId()!=null&&a.dueAt()!=null)return a.withGate(false);
        return new ReviewAction(a.actionId(),a.reviewId(),a.planVersion(),a.version(),a.description(),a.status(),
                a.evidenceLevel(),a.actorId(),a.updatedAt(),a.sourceReceiptId(),a.feedbackNote(),null,null,false,true);
    }
    private ReviewPlan readPlan(String value) {
        try{
            var root=mapper.readTree(value);
            var actions=root.path("actions");
            if(actions.isArray()&&!actions.isEmpty()&&actions.get(0).isTextual()){
                // 旧版共同负责人/截止日只作历史投影，原JSON不改、不恢复旧版写入能力。
                Long actor=root.hasNonNull("ownerActorId")?root.path("ownerActorId").asLong():null;
                Instant due=root.hasNonNull("dueAt")?mapper.treeToValue(root.get("dueAt"),Instant.class):null;
                var projected=mapper.createArrayNode();
                for(var action:actions)projected.add(mapper.valueToTree(new PlanAction(action.asText(),actor,due)));
                var object=(com.fasterxml.jackson.databind.node.ObjectNode)root;
                object.set("actions",projected);object.remove("ownerActorId");object.remove("dueAt");object.put("legacyHistoryOnly",true);
                if(actor!=null)object.put("createdByActorId",actor);
                return mapper.treeToValue(object,ReviewPlan.class);
            }
            return mapper.treeToValue(root,ReviewPlan.class);
        }catch(Exception e){throw new IllegalStateException("Could not read review plan history",e);}
    }
    private String write(Object value) {
        try { return mapper.writeValueAsString(value); }
        catch (JsonProcessingException failure) { throw new IllegalStateException("Could not serialize review data", failure); }
    }
    private LocalDateTime utc(Instant instant) {
        return instant == null ? null : LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
    private <T> T read(String value, Class<T> type) {
        try { return mapper.readValue(value, type); }
        catch (JsonProcessingException failure) { throw new IllegalStateException("Could not read persisted review data", failure); }
    }
    private record Idempotency(String payloadHash, String receiptJson) { }

    public static class ReviewNotFoundException extends RuntimeException { }
    public static class ReviewConflictException extends RuntimeException {
        private final String code;
        public ReviewConflictException(String code) { super(code); this.code = code; }
        public String code() { return code; }
    }
}
