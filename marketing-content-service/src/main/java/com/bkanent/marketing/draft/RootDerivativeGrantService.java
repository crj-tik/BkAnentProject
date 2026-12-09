package com.bkanent.marketing.draft;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Initial direct-source authorization. Nothing here can create a derivative file or publish marketing content. */
@Service
public class RootDerivativeGrantService {
    private static final String WRITE = MarketingDraftWorkflowHandler.WRITE;
    private static final String COLUMNS = "application_id,requester_id,source_uuid,source_revision,source_hash,requested_use,prior_decision_id,requested_at";
    private static final RowMapper<Application> APPLICATION = (rs, row) -> new Application(rs.getString(1), rs.getLong(2),
            UUID.fromString(rs.getString(3)), rs.getLong(4), rs.getString(5), rs.getString(6), rs.getString(7),
            rs.getTimestamp(8).toInstant());
    private final JdbcTemplate jdbc;
    private final DraftImageLibraryService library;
    private final Clock clock = Clock.systemUTC();

    public RootDerivativeGrantService(JdbcTemplate jdbc, DraftImageLibraryService library) {
        this.jdbc = jdbc;
        this.library = library;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Application request(String requestId, JsonNode input) {
        long requester = actor();
        if (requestId == null || !requestId.matches("[A-Za-z0-9._:-]{1,80}")) throw invalid();
        checkFields(input, Set.of("sourceImageUuid", "requestedUse", "previousDecisionId"));
        UUID source = uuid(input.path("sourceImageUuid").textValue());
        // This HTTP entry has no trusted business record from which to infer a purpose.
        String purpose = nonblank(input.path("requestedUse"), 500);
        String former = input.has("previousDecisionId") ? uuid(input.path("previousDecisionId").textValue()).toString() : null;
        var root = lockRoot(source);
        var auth = AuthzRequestScope.requireCurrent().context();
        if (requester == root.manager() || library.lockReadable(source, requester, auth.companyId(), auth.orgStoreId()) == null) throw denied();
        var replay = byRequest(requester, requestId);
        if (replay != null) return exactReplay(replay, source, purpose, former);
        if (former != null) {
            var formerApplication = jdbc.query("""
                    SELECT a.application_id,a.requester_id,a.source_uuid,a.source_revision,a.source_hash,a.requested_use,
                           a.prior_decision_id,a.requested_at
                    FROM marketing_derivative_application a
                    JOIN marketing_derivative_decision d ON d.application_id=a.application_id
                    WHERE d.decision_id=? AND d.outcome='REJECT' AND a.requester_id=? AND a.source_uuid=?
                    """, APPLICATION, former, requester, source.toString()).stream().findFirst().orElse(null);
            if (formerApplication == null || formerApplication.requestedUse().equals(purpose)) throw conflict();
        } else if (Boolean.TRUE.equals(jdbc.query("""
                SELECT 1 FROM marketing_derivative_application a
                JOIN marketing_derivative_decision d ON d.application_id=a.application_id
                WHERE a.requester_id=? AND a.source_uuid=? AND d.outcome='REJECT' LIMIT 1
                """, (org.springframework.jdbc.core.ResultSetExtractor<Boolean>) rs -> rs.next(), requester, source.toString()))) {
            // A fresh key cannot bypass explicit linkage to the rejected application.
            throw conflict();
        }
        String id = UUID.randomUUID().toString();
        AuthzRequestScope.requireOperation(WRITE);
        try {
            jdbc.update("""
                    INSERT INTO marketing_derivative_application
                      (application_id,requester_id,request_id,source_uuid,source_revision,source_hash,requested_use,prior_decision_id,requested_at)
                    VALUES (?,?,?,?,?,?,?,?,?)
                    """, id, requester, requestId, source.toString(), root.version(), root.hash(), purpose, former, Timestamp.from(clock.instant()));
        } catch (DuplicateKeyException collision) {
            replay = byRequest(requester, requestId);
            if (replay == null) throw conflict();
            return exactReplay(replay, source, purpose, former);
        }
        return application(id);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Outcome decide(UUID applicationId, JsonNode input) {
        long manager = actor();
        checkFields(input, Set.of("decision", "reason"));
        String action = input.path("decision").textValue();
        String reason;
        if ("REJECT".equals(action)) reason = nonblank(input.path("reason"), 1000);
        else if ("APPROVE".equals(action) && !input.has("reason")) reason = null;
        else throw invalid();
        var application = application(applicationId.toString());
        var root = lockRoot(application.sourceImageUuid());
        if (root.manager() != manager || application.requesterUserId() == manager) throw denied();
        var previous = decided(application);
        if (previous != null) {
            if (!previous.decision().answer().decision().equals(action)
                    || !Objects.equals(previous.decision().answer().reason(), reason)) throw conflict();
            return previous;
        }
        if (root.version() != application.sourceRevision() || !root.hash().equals(application.sourceHash())) throw conflict();
        String id = UUID.randomUUID().toString();
        AuthzRequestScope.requireOperation(WRITE);
        jdbc.update("""
                INSERT INTO marketing_derivative_decision(decision_id,application_id,decided_by,decided_at,outcome,rejection_reason)
                VALUES (?,?,?,?,?,?)
                """, id, application.applicationId(), manager, Timestamp.from(clock.instant()), action, reason);
        if ("APPROVE".equals(action)) {
            jdbc.update("INSERT INTO marketing_derivative_root_grant(grant_id,decision_id) VALUES (?,?)",
                    UUID.randomUUID().toString(), id);
        }
        return decided(application);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Revocation revoke(UUID grantId) {
        long manager = actor();
        String grant = grantId.toString();
        UUID source = jdbc.query("""
                SELECT a.source_uuid FROM marketing_derivative_root_grant g
                JOIN marketing_derivative_decision d ON d.decision_id=g.decision_id
                JOIN marketing_derivative_application a ON a.application_id=d.application_id
                WHERE g.grant_id=?
                """, (rs, row) -> UUID.fromString(rs.getString(1)), grant)
                .stream().findFirst().orElseThrow(RootDerivativeGrantService::denied);
        if (lockRoot(source).manager() != manager) throw denied();
        AuthzRequestScope.requireOperation(WRITE);
        var existing = revocation(grant);
        if (existing != null) return existing;
        jdbc.update("INSERT INTO marketing_derivative_root_revocation(revocation_id,grant_id,revoked_by,revoked_at) VALUES (?,?,?,?)",
                UUID.randomUUID().toString(), grant, manager, Timestamp.from(clock.instant()));
        return revocation(grant);
    }

    private Revocation revocation(String grant) {
        return jdbc.query("""
                SELECT revocation_id,revoked_by,revoked_at FROM marketing_derivative_root_revocation WHERE grant_id=?
                """, (rs, row) -> new Revocation(rs.getString(1), new GrantRef(grant, 1), Long.toString(rs.getLong(2)),
                rs.getTimestamp(3).toInstant()), grant).stream().findFirst().orElse(null);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public View get(UUID id) {
        long reader = actor();
        var application = application(id.toString());
        if (reader != application.requesterUserId() && lockRoot(application.sourceImageUuid()).manager() != reader) throw denied();
        AuthzRequestScope.requireOperation(WRITE);
        var outcome = decided(application);
        var grant = outcome == null ? null : outcome.grant();
        return new View(application, outcome, grant == null ? null : revocation(grant.grantId()));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public List<Application> pending(UUID source) {
        long manager = actor();
        if (lockRoot(source).manager() != manager) throw denied();
        return jdbc.query("SELECT " + COLUMNS + " " + """
                FROM marketing_derivative_application a WHERE a.source_uuid=? AND NOT EXISTS
                  (SELECT 1 FROM marketing_derivative_decision d WHERE d.application_id=a.application_id)
                ORDER BY a.requested_at, a.application_id LIMIT 50
                """, APPLICATION, source.toString());
    }

    private Outcome decided(Application application) {
        return jdbc.query("""
                SELECT d.decision_id,d.decided_by,d.decided_at,d.outcome,d.rejection_reason,g.grant_id
                FROM marketing_derivative_decision d LEFT JOIN marketing_derivative_root_grant g ON d.decision_id=g.decision_id
                WHERE d.application_id=?
                """, (rs, row) -> {
            var decision = new Decision(application.applicationId(), rs.getString(1), Long.toString(rs.getLong(2)),
                    rs.getTimestamp(3).toInstant(), new Answer(rs.getString(4), rs.getString(5)));
            String grantId = rs.getString(6);
            var grant = grantId == null ? null : new Grant(grantId, 1, decision.decisionId(), application.sourceImageUuid(),
                    Long.toString(application.requesterUserId()), decision.decidedByUserId(), decision.decidedAt(), application.applicationId(), List.of());
            return new Outcome(decision, grant);
        }, application.applicationId()).stream().findFirst().orElse(null);
    }

    private Application byRequest(long actor, String requestId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM marketing_derivative_application WHERE requester_id=? AND request_id=?",
                APPLICATION, actor, requestId).stream().findFirst().orElse(null);
    }

    private Application application(String id) {
        return jdbc.query("SELECT " + COLUMNS + " FROM marketing_derivative_application WHERE application_id=?",
                APPLICATION, id).stream().findFirst().orElseThrow(RootDerivativeGrantService::denied);
    }

    private static Application exactReplay(Application existing, UUID source, String use, String former) {
        if (!existing.sourceImageUuid().equals(source) || !existing.requestedUse().equals(use)
                || !Objects.equals(existing.previousDecisionId(), former)) throw conflict();
        AuthzRequestScope.requireOperation(WRITE);
        return existing;
    }

    /** Caller and revoke share the publication lock through the caller's enclosing transaction. */
    void requireRootUse(long creator, DraftImageSelectionService.ImageRef source, UUID grant, String requestedUse) {
        requireRootUse(creator, source, grant, requestedUse, false);
    }

    /** Existing immutable authoring lineage may use an exact old publication, not an arbitrary earlier edit. */
    void requireRootUseForPublication(long creator, DraftImageSelectionService.ImageRef source, UUID grant, String requestedUse) {
        requireRootUse(creator, source, grant, requestedUse, true);
    }

    void requireRootManager(UUID source) {
        requireTransaction();
        long manager = actor();
        if (lockRoot(source).manager() != manager) throw denied();
    }

    private void requireRootUse(long creator, DraftImageSelectionService.ImageRef source, UUID grant,
                                String requestedUse, boolean historical) {
        requireTransaction();
        if (actor() != creator) throw denied();
        var root = lockRoot(source.imageUuid());
        var use = jdbc.query("""
                SELECT a.requested_use FROM marketing_derivative_root_grant g
                JOIN marketing_derivative_decision d ON d.decision_id=g.decision_id AND d.outcome='APPROVE'
                JOIN marketing_derivative_application a ON a.application_id=d.application_id
                WHERE g.grant_id=? AND a.source_uuid=? AND a.requester_id=? AND d.decided_by=?
                  AND NOT EXISTS (SELECT 1 FROM marketing_derivative_root_revocation r WHERE r.grant_id=g.grant_id)
                """, (rs, row) -> rs.getString(1), grant.toString(), source.imageUuid().toString(), creator, root.manager())
                .stream().findFirst().orElseThrow(RootDerivativeGrantService::denied);
        if (!requestedUse.equals(use)) throw denied();
        // The grant is for the work, not its first edition. Record only the exact published edition actually used.
        if (source.version() == root.version() && root.hash().equals(source.contentHash())) return;
        if (!historical || !Boolean.TRUE.equals(jdbc.query("""
                SELECT 1 FROM marketing_draft_image_publication_history
                WHERE image_uuid=? AND image_revision=? AND image_hash=? AND owner_user_id=?
                """, (org.springframework.jdbc.core.ResultSetExtractor<Boolean>) rs -> rs.next(),
                source.imageUuid().toString(), source.version(), source.contentHash(), root.manager()))) throw conflict();
    }

    private static void requireTransaction() {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Derivative use requires a transaction");
        }
    }

    private Root lockRoot(UUID source) {
        // Initial gate: only a native generated v1 source whose current publication owner still matches its origin.
        // Do not infer inherited management, a derivative parent or scope from a shared image or from the caller.
        // The generation owner is immutable. Do not lock generation rows after taking the publication lock:
        // editing/publishing locks the generation origin before its current publication.
        Long nativeOwner = jdbc.query("""
                SELECT b.owner_user_id FROM marketing_draft_image_success s
                JOIN marketing_draft_image_batch b ON b.batch_id=s.batch_id
                WHERE s.image_uuid=? AND s.image_revision=1
                """, (org.springframework.jdbc.core.ResultSetExtractor<Long>) rs -> rs.next() ? rs.getLong(1) : null, source.toString());
        if (nativeOwner == null) throw denied();
        return jdbc.query("""
                SELECT owner_user_id,image_revision,image_hash FROM marketing_draft_image_publication
                WHERE image_uuid=? AND owner_user_id=? FOR UPDATE
                """, (rs, row) -> new Root(rs.getLong(1), rs.getLong(2), rs.getString(3)), source.toString(), nativeOwner)
                .stream().findFirst().orElseThrow(RootDerivativeGrantService::denied);
    }

    private static long actor() {
        AuthzRequestScope.requireOperation(WRITE);
        return AuthzRequestScope.actorId();
    }

    private static void checkFields(JsonNode input, Set<String> allowed) {
        if (input == null || !input.isObject()) throw invalid();
        var keys = input.fieldNames();
        while (keys.hasNext()) if (!allowed.contains(keys.next())) throw invalid();
    }

    private static String nonblank(JsonNode value, int limit) {
        if (!value.isTextual() || value.textValue().isBlank() || value.textValue().length() > limit) throw invalid();
        return value.textValue().strip();
    }

    private static UUID uuid(String value) {
        try {
            if (value == null) throw invalid();
            var id = UUID.fromString(value);
            if (id.toString().equals(value)) return id;
        } catch (IllegalArgumentException ignored) { /* Not a canonical identifier. */ }
        throw invalid();
    }

    private static AuthzException invalid() { return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT); }
    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }

    private record Root(long manager, long version, String hash) { }
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Application(String applicationId, long requesterUserId, UUID sourceImageUuid, long sourceRevision,
                              String sourceHash, String requestedUse, String previousDecisionId, Instant requestedAt) { }
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Answer(String decision, String reason) { }
    public record Decision(String applicationId, String decisionId, String decidedByUserId, Instant decidedAt, Answer answer) { }
    public record Grant(String grantId, long grantVersion, String decisionId, UUID sourceImageUuid, String granteeUserId,
                        String approvedByUserId, Instant approvedAt, String approvedScopeRef, List<String> upstreamGrants) { }
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Outcome(Decision decision, Grant grant) { }
    public record GrantRef(String grantId, long grantVersion) { }
    public record Revocation(String revocationRef, GrantRef grant, String revokedByUserId, Instant effectiveAt) { }
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record View(Application application, Outcome outcome, Revocation revocation) { }
}
