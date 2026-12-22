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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Direct-source authoring decisions. These grants never confer channel publication rights. */
@Service
public class RootDerivativeGrantService {
    private static final int MAX_DERIVATION_DEPTH = 16;
    private static final String WRITE = MarketingDraftWorkflowHandler.WRITE;
    private static final String COLUMNS = "application_id,requester_id,source_uuid,source_revision,source_hash,requested_use,prior_decision_id,requested_at";
    private static final RowMapper<Application> APPLICATION = (rs, row) -> new Application(rs.getString(1), rs.getLong(2),
            UUID.fromString(rs.getString(3)), rs.getLong(4), rs.getString(5), rs.getString(6), rs.getString(7),
            rs.getTimestamp(8).toInstant());
    private final JdbcTemplate jdbc;
    private final DraftImageLibraryService library;
    private final Clock clock = Clock.systemUTC();
    private MarketingHrDirectSourceManagement hrDirectSource;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindHrDirectSourceManagement(MarketingHrDirectSourceManagement candidate){ this.hrDirectSource=Objects.requireNonNull(candidate); }


    public RootDerivativeGrantService(JdbcTemplate jdbc, DraftImageLibraryService library) {
        this.jdbc = jdbc;
        this.library = library;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Application request(String requestId, JsonNode input) {
        return request(requestId, input, false);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Application requestExact(String requestId, JsonNode input) {
        return request(requestId, input, true);
    }

    private Application request(String requestId, JsonNode input, boolean exact) {
        long requester = actor();
        if (requestId == null || !requestId.matches("[A-Za-z0-9._:-]{1,80}")) throw invalid();
        checkFields(input, exact
                ? Set.of("sourceImageUuid", "sourcePublicationRef", "requestedUse", "previousDecisionId",
                        "expectedSourceVersion", "expectedSourceHash")
                : Set.of("sourceImageUuid", "sourcePublicationRef", "requestedUse", "previousDecisionId"));
        var expectedVersion = input.path("expectedSourceVersion");
        var expectedHash = input.path("expectedSourceHash");
        if (exact && (!expectedVersion.isIntegralNumber() || !expectedVersion.canConvertToLong()
                || expectedVersion.longValue() < 1 || !expectedHash.isTextual()
                || !expectedHash.textValue().matches("[a-f0-9]{64}"))) throw invalid();
        UUID source = uuid(input.path("sourceImageUuid").textValue());
        // This HTTP entry has no trusted business record from which to infer a purpose.
        String purpose = nonblank(input.path("requestedUse"), 500);
        String former = input.has("previousDecisionId") ? uuid(input.path("previousDecisionId").textValue()).toString() : null;
        UUID publication = input.has("sourcePublicationRef") ? uuid(input.path("sourcePublicationRef").textValue()) : null;
        Parent parent = publication == null ? null : publishedParent(source, publication);
        var root = parent == null ? lockRoot(source) : lockPublishedSource(parent);
        var auth = AuthzRequestScope.requireCurrent().context();
        if (requester == root.manager() || (parent == null &&
                library.lockReadable(source, requester, auth.companyId(), auth.orgStoreId()) == null)) throw denied();
        if (parent != null) requireParentForNewChild(parent);
        var replay = byRequest(requester, requestId);
        if (replay != null) {
            if (exact) verifyKnownOrigin(replay.applicationId(), requester, auth.companyId(), auth.orgStoreId());
            if (exact) requireExactSource(replay.sourceRevision(), replay.sourceHash(), expectedVersion, expectedHash);
            return exactReplay(replay, source, purpose, former, publication);
        }
        hrFence(source,parent,root.manager());
        // 新申请在当前源锁内核对所见版；原键只对照持久原申请，不借新图覆盖。
        if (exact) {
            requireExactSource(root.version(), root.hash(), expectedVersion, expectedHash);
            if (!validScope(auth.companyId(), auth.orgStoreId())) throw denied();
        }
        if (former != null) {
            var formerApplication = jdbc.query("""
                    SELECT a.application_id,a.requester_id,a.source_uuid,a.source_revision,a.source_hash,a.requested_use,
                           a.prior_decision_id,a.requested_at
                    FROM marketing_derivative_application a
                    JOIN marketing_derivative_decision d ON d.application_id=a.application_id
                    WHERE d.decision_id=? AND d.outcome='REJECT' AND a.requester_id=? AND a.source_uuid=?
                    """, APPLICATION, former, requester, source.toString()).stream().findFirst().orElse(null);
            if (formerApplication == null || formerApplication.requestedUse().equals(purpose)) throw conflict();
            if (parent != null) {
                // 重提须绑定原拒绝的同一件衍生成品；客户端传入的引用不能替换原绑定。
                var formerParent = boundParent(formerApplication);
                if (formerParent == null || !formerParent.publication().equals(parent.publication())
                        || formerApplication.sourceRevision() != root.version()
                        || !formerApplication.sourceHash().equals(root.hash())) throw conflict();
                if (exact && !verifyKnownOrigin(formerApplication.applicationId(), requester,
                        auth.companyId(), auth.orgStoreId())) throw denied();
            }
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
            if (exact) verifyKnownOrigin(replay.applicationId(), requester, auth.companyId(), auth.orgStoreId());
            if (exact) requireExactSource(replay.sourceRevision(), replay.sourceHash(), expectedVersion, expectedHash);
            return exactReplay(replay, source, purpose, former, publication);
        }
        if (parent != null) {
            jdbc.update("""
                    INSERT INTO marketing_derivative_parent_binding(application_id,source_publication_id,parent_grant_id)
                    VALUES (?,?,?)
                    """, id, parent.publication().toString(), parent.grant().toString());
        }
        // 仅原精确提交写范围。旧路径或任何重放都不能补造原组织。
        if (exact) jdbc.update("""
                INSERT INTO marketing_derivative_application_origin(application_id,requester_id,company_id,org_store_id)
                VALUES (?,?,?,?)
                """, id, requester, auth.companyId(), auth.orgStoreId());
        return application(id);
    }

    private static boolean validScope(Long company, Long store) {
        return company != null && company > 0 && store != null && store > 0;
    }

    private boolean verifyKnownOrigin(String id, long requester, Long company, Long store) {
        var scopes = jdbc.query("""
                SELECT requester_id,company_id,org_store_id FROM marketing_derivative_application_origin WHERE application_id=?
                """, (rs, row) -> validScope(company, store) && rs.getLong(1) == requester
                && rs.getLong(2) == company && rs.getLong(3) == store, id);
        if (!scopes.isEmpty() && !scopes.get(0)) throw denied();
        return !scopes.isEmpty();
    }

    @Transactional(readOnly = true, isolation = Isolation.READ_COMMITTED)
    public MinePage mine(String after, int limit) {
        long requester = actor();
        var auth = AuthzRequestScope.requireCurrent().context();
        if (!validScope(auth.companyId(), auth.orgStoreId())) throw denied();
        if (limit < 1 || limit > 50) throw invalid();
        String cursor = after == null ? "" : uuid(after).toString();
        // 先按签名本人和原公司门店限定，再分页；不查询拒绝理由或私人作品。
        var items = jdbc.query("""
                SELECT a.application_id,a.source_uuid,a.source_revision,a.source_hash,
                       CASE WHEN r.grant_id IS NOT NULL THEN 'REVOKED'
                            WHEN d.outcome='APPROVE' THEN 'APPROVED'
                            WHEN d.outcome='REJECT' THEN 'REJECTED' ELSE 'PENDING' END AS application_status
                FROM marketing_derivative_application_origin o
                JOIN marketing_derivative_application a ON a.application_id=o.application_id AND a.requester_id=o.requester_id
                LEFT JOIN marketing_derivative_decision d ON d.application_id=a.application_id
                LEFT JOIN marketing_derivative_root_grant g ON g.decision_id=d.decision_id
                LEFT JOIN marketing_derivative_root_revocation r ON r.grant_id=g.grant_id
                WHERE o.requester_id=? AND o.company_id=? AND o.org_store_id=? AND o.application_id>?
                ORDER BY o.application_id LIMIT ?
                """, (rs, row) -> new MineItem(rs.getString(1), rs.getString(2), rs.getLong(3),
                rs.getString(4), rs.getString(5)), requester, auth.companyId(), auth.orgStoreId(), cursor, limit + 1);
        if (items.size() <= limit) return new MinePage(List.copyOf(items), null);
        return new MinePage(List.copyOf(items.subList(0, limit)), items.get(limit - 1).applicationId());
    }

    public record MineItem(String applicationId, String sourceImageUuid, long sourceRevision, String sourceHash, String status) { }
    public record MinePage(List<MineItem> items, String nextCursor) { }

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
        var parent = boundParent(application);
        var root = parent == null ? lockRoot(application.sourceImageUuid()) : lockPublishedSource(parent);
        var assigned=hrManager(application.sourceImageUuid(),parent,root.manager(),manager,"PUT",application.applicationId()+"/decision");
        if (application.requesterUserId() == manager) throw denied();
        var previous = decided(application);
        if (previous != null) {
            // 历史决定只由实际决定人同内容重放；现管理人不能冒认前任的决定。
            if (!Long.toString(manager).equals(previous.decision().decidedByUserId())) throw denied();
            if (!previous.decision().answer().decision().equals(action)
                    || !Objects.equals(previous.decision().answer().reason(), reason)) throw conflict();
            return previous;
        }
        hrFence(application.sourceImageUuid(),parent,root.manager());
        if (root.version() != application.sourceRevision() || !root.hash().equals(application.sourceHash())) throw conflict();
        if (parent != null && "APPROVE".equals(action)) {
            // Free-text uses have no trusted containment rules; only the exact normalized upstream scope is safe.
            requireParentForNewChild(parent);
            if (!parent.use().equals(application.requestedUse())) throw denied();
        }
        String id = UUID.randomUUID().toString();
        AuthzRequestScope.requireOperation(WRITE);
        jdbc.update("""
                INSERT INTO marketing_derivative_decision(decision_id,application_id,decided_by,decided_at,outcome,rejection_reason)
                VALUES (?,?,?,?,?,?)
                """, id, application.applicationId(), manager, Timestamp.from(clock.instant()), action, reason);
        if(assigned!=null)hrDirectSource.saveDecision(assigned,id,manager);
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
        String applicationId = jdbc.query("""
                SELECT a.application_id FROM marketing_derivative_root_grant g
                JOIN marketing_derivative_decision d ON d.decision_id=g.decision_id
                JOIN marketing_derivative_application a ON a.application_id=d.application_id
                WHERE g.grant_id=?
                """, (rs, row) -> rs.getString(1), grant)
                .stream().findFirst().orElseThrow(RootDerivativeGrantService::denied);
        var application = application(applicationId);
        var parent = boundParent(application);
        var original=parent == null ? lockRoot(application.sourceImageUuid()) : lockPublishedSource(parent);
        hrManager(application.sourceImageUuid(),parent,original.manager(),manager,"PUT","grants/"+grant+"/revocation");
        AuthzRequestScope.requireOperation(WRITE);
        var existing = revocation(grant);
        if (existing != null) return existing;
        // 根作品原管理人可立即撤回；持根出版锁与同案 ACTIVATE 串行，不得重开旧许可。
        if(parent!=null)hrFence(application.sourceImageUuid(),parent,original.manager());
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
        boolean knownApplicant = false;
        if (reader == application.requesterUserId()) {
            // 新发现的原范围也约束本人详情；旧来源不可证的逐条历史规则不变。
            var scope = AuthzRequestScope.requireCurrent().context();
            knownApplicant = verifyKnownOrigin(application.applicationId(), reader, scope.companyId(), scope.orgStoreId());
        }
        var parent = boundParent(application);
        Root source;
        try {
            source = parent == null ? lockRoot(application.sourceImageUuid()) : lockPublishedSource(parent);
        } catch (AuthzException unavailable) {
            if (reader != application.requesterUserId()) throw unavailable;
            source = null; // A former applicant may read the immutable decision, not use its grant.
        }
        if(reader!=application.requesterUserId())
            hrManager(application.sourceImageUuid(),parent,source.manager(),reader,"GET",application.applicationId());
        AuthzRequestScope.requireOperation(WRITE);
        var outcome = decided(application);
        var grant = outcome == null ? null : outcome.grant();
        var withdrawn = grant == null ? null : revocation(grant.grantId());
        boolean effective = source != null && grant != null && withdrawn == null
                && issuer(application,source.manager(),parent,grant.decisionId(),Long.parseLong(grant.approvedByUserId())) && (parent == null || parentActive(parent));
        // 审核看办理状态；拒绝理由只在申请人本人详情展示，提交人原决定回执不改。
        if (reader!=application.requesterUserId() && outcome!=null && outcome.decision().answer().reason()!=null) {
            var d=outcome.decision();
            outcome=new Outcome(new Decision(d.applicationId(),d.decisionId(),d.decidedByUserId(),
                    d.decidedAt(),new Answer(d.answer().decision(),null)),grant);
        }
        // 仅本人已拒绝原件返回真实父引用；不提供作品发现、读取或创作许可。
        UUID sourcePublicationRef = knownApplicant && source != null && parent != null && outcome != null
                && "REJECT".equals(outcome.decision().answer().decision()) ? parent.publication() : null;
        return new View(application, outcome, withdrawn, effective, sourcePublicationRef);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public List<Application> pending(UUID source) {
        long manager = actor();
        var parent=publishedParent(source,null);
        var original=parent==null?lockRoot(source):lockPublishedSource(parent);
        hrManager(source,parent,original.manager(),manager,"GET","sources/"+source+"/pending");
        return jdbc.query("SELECT " + COLUMNS + " " + """
                FROM marketing_derivative_application a WHERE a.source_uuid=? AND NOT EXISTS
                  (SELECT 1 FROM marketing_derivative_decision d WHERE d.application_id=a.application_id)
                ORDER BY a.requested_at, a.application_id LIMIT 50
                """, APPLICATION, source.toString());
    }

    private Outcome decided(Application application) {
        var parent = boundParent(application);
        var upstream = parent == null ? List.<GrantRef>of() : lineage(parent).reversedGrants();
        return jdbc.query("""
                SELECT d.decision_id,d.decided_by,d.decided_at,d.outcome,d.rejection_reason,g.grant_id
                FROM marketing_derivative_decision d LEFT JOIN marketing_derivative_root_grant g ON d.decision_id=g.decision_id
                WHERE d.application_id=?
                """, (rs, row) -> {
            var decision = new Decision(application.applicationId(), rs.getString(1), Long.toString(rs.getLong(2)),
                    rs.getTimestamp(3).toInstant(), new Answer(rs.getString(4), rs.getString(5)));
            String grantId = rs.getString(6);
            var grant = grantId == null ? null : new Grant(grantId, 1, decision.decisionId(), application.sourceImageUuid(),
                    Long.toString(application.requesterUserId()), decision.decidedByUserId(), decision.decidedAt(), application.applicationId(),
                    upstream);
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

    private static void requireExactSource(long foundVersion, String foundHash, JsonNode expectedVersion, JsonNode expectedHash) {
        if (foundVersion != expectedVersion.longValue() || !foundHash.equals(expectedHash.textValue())) throw conflict();
    }

    private Application exactReplay(Application existing, UUID source, String use, String former, UUID publication) {
        var binding = binding(existing);
        if (!existing.sourceImageUuid().equals(source) || !existing.requestedUse().equals(use)
                || !Objects.equals(existing.previousDecisionId(), former)
                || !Objects.equals(binding == null ? null : binding.publication(), publication)) throw conflict();
        AuthzRequestScope.requireOperation(WRITE);
        return existing;
    }

    /** Caller and revoke share the publication lock through the caller's enclosing transaction. */
    void requireSourceUse(long creator, DraftImageSelectionService.ImageRef source, UUID grant, String requestedUse) {
        requireSourceUse(creator, source, grant, requestedUse, false);
    }

    /** Existing immutable authoring lineage may use an exact old publication, not an arbitrary earlier edit. */
    void requireSourceUseForPublication(long creator, DraftImageSelectionService.ImageRef source, UUID grant, String requestedUse) {
        requireSourceUse(creator, source, grant, requestedUse, true);
    }

    /** The existing root lock protects the original withdrawal proof, replacement grant and restored write. */
    Revocation requireAfterDirectWithdrawal(long creator, DraftImageSelectionService.ImageRef source,
                                             UUID previous, UUID replacement, String use) {
        if (previous.equals(replacement)) throw denied();
        requireSourceUse(creator, source, replacement, use, true);
        var previousApplication = grantApplication(previous, source.imageUuid(), creator);
        if (!previousApplication.requestedUse().equals(use)) throw denied();
        var withdrawn = revocation(previous.toString());
        if (withdrawn == null) throw denied(); // Ancestor-only loss needs an explicitly valid replacement parent, not a fake direct renewal.
        Instant replacementDecision = jdbc.query("""
                SELECT d.decided_at FROM marketing_derivative_root_grant g
                JOIN marketing_derivative_decision d ON d.decision_id=g.decision_id AND d.outcome='APPROVE'
                WHERE g.grant_id=?
                """, (rs, row) -> rs.getTimestamp(1).toInstant(), replacement.toString()).stream()
                .findFirst().orElseThrow(RootDerivativeGrantService::denied);
        if (!replacementDecision.isAfter(withdrawn.effectiveAt())) throw denied();
        return withdrawn;
    }

    void requireSourceManager(UUID source) {
        requireTransaction();
        long manager = actor();
        if (lockSource(source).manager() != manager) throw denied();
    }

    private void requireSourceUse(long creator, DraftImageSelectionService.ImageRef source, UUID grant,
                                String requestedUse, boolean historical) {
        requireTransaction();
        if (actor() != creator) throw denied();
        var application = grantApplication(grant, source.imageUuid(), creator);
        var parent = boundParent(application);
        if (parent == null) {
            requireNativeUse(creator, source, grant, requestedUse, historical);
            return;
        }
        var direct = lockPublishedSource(parent);
        requireParentActive(parent);
        if (!requestedUse.equals(parent.use()) || direct.version() != source.version()
                || !direct.hash().equals(source.contentHash()) || direct.version() != application.sourceRevision()
                || !direct.hash().equals(application.sourceHash())) throw denied();
        requireGrant(grant, application, direct.manager(), parent, requestedUse, true);
    }

    private Application grantApplication(UUID grant, UUID source, long creator) {
        String id = jdbc.query("""
                SELECT a.application_id FROM marketing_derivative_root_grant g
                  JOIN marketing_derivative_decision d ON d.decision_id=g.decision_id AND d.outcome='APPROVE'
                  JOIN marketing_derivative_application a ON a.application_id=d.application_id
                WHERE g.grant_id=? AND a.source_uuid=? AND a.requester_id=?
                """, (rs, row) -> rs.getString(1), grant.toString(), source.toString(), creator)
                .stream().findFirst().orElseThrow(RootDerivativeGrantService::denied);
        return application(id);
    }

    private void requireNativeUse(long creator, DraftImageSelectionService.ImageRef source, UUID grant,
                                  String requestedUse, boolean historical) {
        requireNativeUse(creator, source, grant, requestedUse, historical, true);
    }

    private void requireNativeUse(long creator, DraftImageSelectionService.ImageRef source, UUID grant,
                                  String requestedUse, boolean historical, boolean active) {
        var root = readRoot(source.imageUuid(), active);
        var application = grantApplication(grant, source.imageUuid(), creator);
        if (binding(application) != null) throw denied();
        requireGrant(grant, application, root.manager(), null, requestedUse, active);
        if (source.version() == root.version() && root.hash().equals(source.contentHash())) return;
        if (!historical || !Boolean.TRUE.equals(jdbc.query("""
                SELECT 1 FROM marketing_draft_image_publication_history
                WHERE image_uuid=? AND image_revision=? AND image_hash=? AND owner_user_id=?
                """, (org.springframework.jdbc.core.ResultSetExtractor<Boolean>) rs -> rs.next(),
                source.imageUuid().toString(), source.version(), source.contentHash(), root.manager()))) throw conflict();
    }

    private void hrFence(UUID source,Parent parent,long original){
        if(hrDirectSource!=null)hrDirectSource.fenceNewWrite(source,parent==null?null:parent.publication(),
                parent==null?null:parent.hash(),original);
    }
    private MarketingHrDirectSourceManagement.Entry hrManager(UUID source,Parent parent,long original,long actor,String method,String suffix){
        var assigned=hrDirectSource==null?null:hrDirectSource.management(source,parent==null?null:parent.publication(),
                parent==null?null:parent.hash(),original,actor,method,suffix);
        if(assigned==null){if(original!=actor)throw denied();return null;}
        hrDirectSource.requireManager(assigned,actor,method,suffix);return assigned;
    }

    private boolean issuer(Application application,long original,Parent parent,String decision,long issuedBy){
        return original==issuedBy || (hrDirectSource!=null
                && hrDirectSource.issued(application.sourceImageUuid(),parent==null?null:parent.publication(),
                parent==null?null:parent.hash(),original,decision,issuedBy));
    }
    private record GrantEvidence(String decision,long issuer,String use) { }
    private void requireGrant(UUID grant, Application application, long manager,Parent parent,String requestedUse, boolean active) {
        var evidence = jdbc.query("""
                SELECT d.decision_id,d.decided_by,a.requested_use FROM marketing_derivative_root_grant g
                JOIN marketing_derivative_decision d ON d.decision_id=g.decision_id AND d.outcome='APPROVE'
                JOIN marketing_derivative_application a ON a.application_id=d.application_id
                WHERE g.grant_id=? AND a.application_id=?
                """ + (active ? " AND NOT EXISTS (SELECT 1 FROM marketing_derivative_root_revocation r WHERE r.grant_id=g.grant_id)" : ""),
                (rs, row) -> new GrantEvidence(rs.getString(1),rs.getLong(2),rs.getString(3)), grant.toString(), application.applicationId())
                .stream().findFirst().orElseThrow(RootDerivativeGrantService::denied);
        if (!requestedUse.equals(evidence.use())||!issuer(application,manager,parent,evidence.decision(),evidence.issuer())) throw denied();
    }

    private Binding binding(Application application) {
        return jdbc.query("""
                SELECT source_publication_id,parent_grant_id FROM marketing_derivative_parent_binding WHERE application_id=?
                """, (rs, row) -> new Binding(UUID.fromString(rs.getString(1)), UUID.fromString(rs.getString(2))),
                application.applicationId()).stream().findFirst().orElse(null);
    }

    private Parent boundParent(Application application) {
        var binding = binding(application);
        if (binding == null) return null;
        var parent = publishedParent(application.sourceImageUuid(), binding.publication());
        if (!parent.grant().equals(binding.grant()) || application.sourceRevision() != 1
                || !application.sourceHash().equals(parent.hash())) throw denied();
        return parent;
    }

    // The opaque publication reference enables a request only, not a read or any use of the image.
    private Parent publishedParent(UUID source, UUID publication) {
        return jdbc.query("""
                SELECT p.publication_id,p.image_uuid,p.content_hash,d.creator_id,d.source_uuid,d.source_revision,
                       d.source_hash,d.direct_grant_id,d.requested_use,p.published_at
                FROM marketing_root_derivative_publication p JOIN marketing_root_derivative_draft d ON d.image_uuid=p.image_uuid
                WHERE p.image_uuid=? AND p.content_hash=d.content_hash
                """ + (publication == null ? "" : " AND p.publication_id=?"), (rs, row) ->
                new Parent(UUID.fromString(rs.getString(1)), UUID.fromString(rs.getString(2)), rs.getString(3), rs.getLong(4),
                        new DraftImageSelectionService.ImageRef(UUID.fromString(rs.getString(5)), rs.getLong(6), rs.getString(7)),
                        UUID.fromString(rs.getString(8)), rs.getString(9), rs.getTimestamp(10).toInstant()),
                publication == null ? new Object[]{source.toString()} : new Object[]{source.toString(), publication.toString()})
                .stream().findFirst().orElseGet(() -> {
                    if (publication != null) throw denied();
                    return null;
                });
    }

    private Root lockSource(UUID source) {
        var parent = publishedParent(source, null);
        return parent == null ? lockRoot(source) : lockPublishedSource(parent);
    }

    private Root lockPublishedSource(Parent parent) {
        // The immutable path determines the only mutable lock, shared by grants, revoke and derivative writes.
        lockRoot(lineage(parent).rootEdge().parentImage().imageUuid());
        return new Root(parent.manager(), 1, parent.hash());
    }

    private Lineage lineage(Parent parent) {
        var images = new HashSet<UUID>();
        var grants = new HashSet<UUID>();
        var edges = new ArrayList<Parent>();
        var edge = parent;
        for (;;) {
            if (edges.size() >= MAX_DERIVATION_DEPTH || !images.add(edge.image()) || !grants.add(edge.grant())
                    || images.contains(edge.parentImage().imageUuid())) throw denied();
            edges.add(edge);
            var earlier = publishedParent(edge.parentImage().imageUuid(), null);
            if (earlier == null) return new Lineage(List.copyOf(edges));
            if (edge.parentImage().version() != 1 || !edge.parentImage().contentHash().equals(earlier.hash())) throw denied();
            edge = earlier;
        }
    }

    public record DistinctWorkAuthor(UUID publication,String hash,long author,Instant publishedAt) { }
    private record ApplicantScope(long user,long company,long store) { }
    private record DerivativeOrigin(String kind,long company,long store,long author,long broker,String hash,String producer,
                                    String ingress,String scope,String source,String actualRequest) { }

    /** 只核本件正式首次出版与确切作者，不授使用祖先、图库浏览或渠道执行权。 */
    public DistinctWorkAuthor lockDistinctWorkAuthor(UUID work,long company) {
        requireTransaction();
        var visible=AuthzRequestScope.requireCurrent().context();
        if(!Long.valueOf(company).equals(visible.companyId()))throw denied();
        return lockDistinctWorkAuthor(work,company,false);
    }

    /** 营销新用图由已验证原人/公司调用；不可借历史作者位跳过当前创作许可链。 */
    DistinctWorkAuthor lockDistinctWorkAuthor(UUID work,long company,boolean requireActiveLineage) {
        requireTransaction();
        var parent=publishedParent(work,null);
        if(parent==null)return null;
        var path=lineage(parent);
        // 与真实衍生出版、撤回和正式交接使用同一个原生根版锁。
        lockRoot(path.rootEdge().parentImage().imageUuid());
        if(!parent.equals(publishedParent(work,parent.publication())))throw conflict();
        var actual=grantApplication(parent.grant(),parent.parentImage().imageUuid(),parent.manager());
        var old=jdbc.query("""
                SELECT requester_id,company_id,org_store_id FROM marketing_derivative_application_origin WHERE application_id=?
                """,(rs,n)->new ApplicantScope(rs.getLong(1),rs.getLong(2),rs.getLong(3)),actual.applicationId())
                .stream().findFirst().orElse(null);
        var hr=jdbc.query("""
                SELECT o.kind,o.company_id,o.original_store,o.author_user,o.author_broker,o.base_hash,o.producer_ref,
                       o.ingress_digest,o.scope_digest,o.source_digest,d.request_id
                FROM marketing_hr_image_origin o JOIN marketing_root_derivative_draft d ON d.image_uuid=o.image_uuid
                WHERE o.image_uuid=?
                """,(rs,n)->new DerivativeOrigin(rs.getString(1),rs.getLong(2),rs.getLong(3),rs.getLong(4),rs.getLong(5),
                rs.getString(6),rs.getString(7),rs.getString(8),rs.getString(9),rs.getString(10),rs.getString(11)),
                work.toString()).stream().findFirst().orElse(null);
        if(old!=null&&(old.user()!=parent.manager()||old.company()!=company||old.store()<1))throw denied();
        if(hr!=null&&(!"DERIVATIVE".equals(hr.kind())||hr.company()!=company||hr.store()<1||hr.broker()<1
                ||hr.author()!=parent.manager()||!Objects.equals(hr.producer(),hr.actualRequest())||!parent.hash().equals(hr.hash())
                ||!validOriginHash(hr.ingress())||!validOriginHash(hr.scope())||!validOriginHash(hr.source())))throw denied();
        if(old==null&&hr==null)return null;
        // 新选与新申请要求整链有效；已存在的独立营销使用仅核先前真实的作品来源。
        verifyLineage(path,requireActiveLineage);
        for(var edge:path.edges()) {
            var revoked=revocation(edge.grant().toString());
            if(revoked!=null&&revoked.effectiveAt().isBefore(parent.publishedAt()))throw conflict();
        }
        return new DistinctWorkAuthor(parent.publication(),parent.hash(),parent.manager(),parent.publishedAt());
    }

    private static boolean validOriginHash(String value) { return value!=null&&value.matches("[a-f0-9]{64}"); }

    private void requireParentForNewChild(Parent parent) {
        var path = lineage(parent);
        if (path.edges().size() >= MAX_DERIVATION_DEPTH) throw denied();
        verifyLineage(path, true);
    }

    private void requireParentActive(Parent parent) {
        verifyLineage(lineage(parent), true);
    }

    private void verifyLineage(Lineage path, boolean active) {
        var root = path.rootEdge();
        requireNativeUse(root.manager(), root.parentImage(), root.grant(), root.use(), true, active);
        for (int i = path.edges().size() - 2; i >= 0; i--) {
            var edge = path.edges().get(i);
            var earlier = path.edges().get(i + 1);
            var application = grantApplication(edge.grant(), earlier.image(), edge.manager());
            var binding = binding(application);
            if (binding == null || !binding.publication().equals(earlier.publication())
                    || !binding.grant().equals(earlier.grant()) || application.sourceRevision() != edge.parentImage().version()
                    || !application.sourceHash().equals(earlier.hash()) || !edge.use().equals(earlier.use())) throw denied();
            requireGrant(edge.grant(), application, earlier.manager(), earlier, edge.use(), active);
        }
    }

    /** Only this actor's frozen publication can enter the read-only impact projection. */
    Revocation withdrawalImpact(UUID image, UUID publication) {
        return withdrawalImpactForFrozenCreator(image, publication, actor());
    }

    /** Internal scanner: creator is taken only from the frozen publication's own stored lineage. */
    Revocation withdrawalImpactForFrozenCreator(UUID image, UUID publication, long creator) {
        requireTransaction();
        var published = publishedParent(image, publication);
        if (published.manager() != creator) throw denied();
        var path = lineage(published);
        // Verify the immutable positive proof, ignoring withdrawals only for reconstructing history.
        // There is no lock or content mutation in this path; all authoring paths still check live authority.
        verifyLineage(path, false);
        var withdrawals = path.edges().stream().map(p -> revocation(p.grant().toString())).filter(Objects::nonNull).toList();
        if (withdrawals.stream().anyMatch(revocation -> revocation.effectiveAt().isBefore(published.publishedAt()))) {
            // A valid publication could not have first been released after a recorded ancestor withdrawal.
            throw conflict();
        }
        return withdrawals.stream().min(Comparator.comparing(Revocation::effectiveAt).thenComparing(Revocation::revocationRef))
                .orElse(null);
    }

    private boolean parentActive(Parent parent) {
        try {
            requireParentActive(parent);
            return true;
        } catch (AuthzException unavailable) {
            return false;
        }
    }

    private static void requireTransaction() {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Derivative use requires a transaction");
        }
    }

    private Root lockRoot(UUID source) {
        return readRoot(source, true);
    }

    private Root readRoot(UUID source, boolean lock) {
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
                WHERE image_uuid=? AND owner_user_id=?
                """ + (lock ? " FOR UPDATE" : ""), (rs, row) -> new Root(rs.getLong(1), rs.getLong(2), rs.getString(3)), source.toString(), nativeOwner)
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
    private record Binding(UUID publication, UUID grant) { }
    private record Parent(UUID publication, UUID image, String hash, long manager,
                          DraftImageSelectionService.ImageRef parentImage, UUID grant, String use, Instant publishedAt) { }
    private record Lineage(List<Parent> edges) {
        Parent rootEdge() { return edges.get(edges.size() - 1); }
        List<GrantRef> reversedGrants() {
            var result = new ArrayList<GrantRef>(edges.size());
            for (int i = edges.size() - 1; i >= 0; i--) result.add(new GrantRef(edges.get(i).grant().toString(), 1));
            return List.copyOf(result);
        }
    }
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Application(String applicationId, long requesterUserId, UUID sourceImageUuid, long sourceRevision,
                              String sourceHash, String requestedUse, String previousDecisionId, Instant requestedAt) { }
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Answer(String decision, String reason) { }
    public record Decision(String applicationId, String decisionId, String decidedByUserId, Instant decidedAt, Answer answer) { }
    public record Grant(String grantId, long grantVersion, String decisionId, UUID sourceImageUuid, String granteeUserId,
                        String approvedByUserId, Instant approvedAt, String approvedScopeRef, List<GrantRef> upstreamGrants) { }
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Outcome(Decision decision, Grant grant) { }
    public record GrantRef(String grantId, long grantVersion) { }
    public record Revocation(String revocationRef, GrantRef grant, String revokedByUserId, Instant effectiveAt) { }
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record View(Application application, Outcome outcome, Revocation revocation, boolean effective,
                       UUID sourcePublicationRef) { }
}
