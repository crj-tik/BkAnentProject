package com.bkanent.auth.authorization;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.MarketingHandoffOperations;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** 专项配置与复核两个人，内部服务未注册为 HTTP、RPC 或生产默认角色。 */
final class HandoffFinalizeScopeMaintenance {
    static final String CONFIG = "auth.handoff.finalize.scope.configure";
    static final String REVIEW = "auth.handoff.finalize.scope.review";
    private final AuthorizationRepository repository;
    private final Clock clock;

    HandoffFinalizeScopeMaintenance(AuthorizationRepository repository, Clock clock) {
        this.repository = Objects.requireNonNull(repository);
        this.clock = Objects.requireNonNull(clock);
    }

    Request configure(UUID key, Range range) {
        AuthzRequestScope.requireOperation(CONFIG);
        AuthzRequestScope.requireOperation("auth.users.manage");
        if (range == null || key == null) throw invalid();
        var actor = AuthzRequestScope.actorId();
        var context = AuthzRequestScope.requireCurrent().context();
        if (!"auth-service".equals(context.audience()) || actor == range.reviewer()) throw denied();
        return repository.withWriterLock(() -> {
            var now = clock.instant();
            ensureActor(actor, range.company(), CONFIG, now);
            var digest = range.digest();
            var past = repository.jdbc().query("""
                    SELECT request_id FROM auth_handoff_finalize_scope_request WHERE configured_by=? AND command_key=?
                    """, (rs,n) -> UUID.fromString(rs.getString(1)), actor, key.toString());
            if (!past.isEmpty()) {
                var original = load(past.get(0));
                if (!original.digest().equals(digest)) throw conflict();
                return original;
            }
            var target = validateRange(range, now);
            if (target.version() != range.priorVersion()) throw conflict();
            var id = UUID.randomUUID();
            var event = audit(actor, context.permissionRevision(), "HANDOFF_FINALIZE_SCOPE_CONFIGURED", range.reviewer(), now);
            repository.jdbc().update("""
                    INSERT INTO auth_handoff_finalize_scope_request
                    (request_id,request_version,command_key,configure_event_id,configured_by,reviewer_user_id,company_id,department_id,
                     store_org_id,store_business_id,store_org_revision,prior_grant_version,request_digest,valid_from,valid_until)
                    VALUES (?,1,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """, id.toString(), key.toString(), event, actor, range.reviewer(), range.company(), range.department(), range.storeOrg(),
                    range.storeBusiness(), range.mappingRevision(), range.priorVersion(), digest,
                    Timestamp.from(Instant.ofEpochSecond(range.from())), Timestamp.from(Instant.ofEpochSecond(range.until())));
            return load(id);
        });
    }

    Request confirm(UUID id, long version, String expectedDigest, UUID reviewKey) {
        AuthzRequestScope.requireOperation(REVIEW);
        if (id == null || reviewKey == null || version < 1 || expectedDigest == null || !expectedDigest.matches("[a-f0-9]{64}")) throw invalid();
        var actor = AuthzRequestScope.actorId();
        var context = AuthzRequestScope.requireCurrent().context();
        if (!"auth-service".equals(context.audience())) throw denied();
        return repository.withWriterLock(() -> {
            var now = clock.instant();
            var request = load(id);
            var range = request.range();
            if (actor == request.configuredBy() || actor == range.reviewer()) throw denied();
            ensureActor(actor, range.company(), REVIEW, now);
            if (request.version() != version || !request.digest().equals(expectedDigest)
                    || !request.digest().equals(range.digest())) throw conflict();
            // 同一个已复核原键只读历史，不再次启用或写入授权。
            if (request.reviewedBy() != null) {
                if (!Long.valueOf(actor).equals(request.reviewedBy()) || !reviewKey.equals(request.reviewKey())) throw conflict();
                return request;
            }
            var repeated = repository.jdbc().queryForObject("""
                    SELECT COUNT(*) FROM auth_handoff_finalize_scope_request WHERE reviewed_by=? AND review_key=?
                    """, Integer.class, actor, reviewKey.toString());
            if (repeated != null && repeated != 0) throw conflict();
            var grant = validateRange(range, now);
            if (grant.version() != range.priorVersion() || grant.version() == Long.MAX_VALUE) throw conflict();
            var event = audit(actor, context.permissionRevision(), "HANDOFF_FINALIZE_SCOPE_REVIEWED", range.reviewer(), now);
            if (repository.jdbc().update("""
                    UPDATE auth_handoff_finalize_scope_request SET reviewed_by=?,review_event_id=?,review_key=?,decided_at=?
                    WHERE request_id=? AND request_version=? AND request_digest=? AND reviewed_by IS NULL
                    """, actor, event, reviewKey.toString(), Timestamp.from(now), id.toString(), version, expectedDigest) != 1) throw conflict();
            var until = Timestamp.from(Instant.ofEpochSecond(range.until()));
            var from = Timestamp.from(Instant.ofEpochSecond(range.from()));
            if (grant.version() == 0) {
                repository.jdbc().update("""
                        INSERT INTO auth_handoff_finalize_scope_grant
                        (grant_id,grant_version,reviewer_user_id,company_id,department_id,store_org_id,store_business_id,store_org_revision,
                         operation_code,configured_by,configure_event_id,valid_from,valid_until,request_id,reviewed_by,review_event_id)
                        VALUES (?,1,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                        """, UUID.randomUUID().toString(), range.reviewer(), range.company(), range.department(), range.storeOrg(),
                        range.storeBusiness(), range.mappingRevision(), MarketingHandoffOperations.FINALIZE,
                        request.configuredBy(),request.configureEvent(),from,until,id.toString(),actor,event);
            } else if (repository.jdbc().update("""
                    UPDATE auth_handoff_finalize_scope_grant
                    SET grant_version=grant_version+1,store_business_id=?,store_org_revision=?,configured_by=?,configure_event_id=?,
                        valid_from=?,valid_until=?,revoked_at=NULL,request_id=?,reviewed_by=?,review_event_id=?
                    WHERE grant_id=? AND grant_version=?
                    """, range.storeBusiness(),range.mappingRevision(),request.configuredBy(),request.configureEvent(),
                    from,until,id.toString(),actor,event,grant.id().toString(),grant.version()) != 1) throw conflict();
            return load(id);
        });
    }

    private Grant validateRange(Range r, Instant now) {
        if (r.until() <= now.getEpochSecond()) throw new AuthzException(AuthzErrorCode.EXPIRED);
        var reviewer = repository.snapshot(r.reviewer(), now).orElseThrow(HandoffFinalizeScopeMaintenance::denied);
        if (!"ACTIVE".equals(reviewer.status()) || !reviewer.permissions().contains(MarketingHandoffOperations.FINALIZE)
                || !Long.valueOf(r.company()).equals(reviewer.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                || !Long.valueOf(r.department()).equals(reviewer.businessIdentities().get(AuthzContract.DEPARTMENT_IDENTITY))) throw denied();
        var exact = repository.jdbc().queryForObject("""
                SELECT COUNT(*) FROM auth_org_unit c
                JOIN auth_org_unit d ON d.parent_id=c.id AND d.id=? AND d.org_type='DEPARTMENT' AND d.status='ACTIVE'
                JOIN auth_org_unit s ON s.parent_id=c.id AND s.id=? AND s.org_type='STORE' AND s.status='ACTIVE'
                    AND s.store_business_id=? AND s.revision=?
                WHERE c.id=? AND c.parent_id IS NULL AND c.org_type='COMPANY' AND c.status='ACTIVE'
                """, Integer.class,r.department(),r.storeOrg(),r.storeBusiness(),r.mappingRevision(),r.company());
        if (!Integer.valueOf(1).equals(exact)) throw denied();
        var grants = repository.jdbc().query("""
                SELECT grant_id,grant_version FROM auth_handoff_finalize_scope_grant
                WHERE reviewer_user_id=? AND company_id=? AND department_id=? AND store_org_id=?
                """, (rs,n) -> new Grant(UUID.fromString(rs.getString(1)),rs.getLong(2)),r.reviewer(),r.company(),r.department(),r.storeOrg());
        return grants.isEmpty()?new Grant(null,0):grants.get(0);
    }

    private void ensureActor(long actor,long company,String operation,Instant now) {
        var ctx=AuthzRequestScope.requireCurrent().context();
        var live=repository.snapshot(actor,now).orElseThrow(HandoffFinalizeScopeMaintenance::denied);
        if (!"ACTIVE".equals(live.status()) || !live.permissions().contains(operation)
                || (CONFIG.equals(operation) && (!live.businessAdmin() || !live.permissions().contains("auth.users.manage")))
                || live.permissionRevision()!=ctx.permissionRevision() || live.credentialEpoch()!=ctx.credentialEpoch()
                || !Long.valueOf(company).equals(ctx.companyId())
                || !Long.valueOf(company).equals(live.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))) throw denied();
    }

    private Request load(UUID id) {
        var rows = repository.jdbc().query("""
                SELECT * FROM auth_handoff_finalize_scope_request WHERE request_id=?
                """, (rs,n) -> new Request(id,rs.getLong("request_version"),rs.getLong("configured_by"),
                rs.getString("configure_event_id"),rs.getString("request_digest"),
                new Range(rs.getLong("reviewer_user_id"),rs.getLong("company_id"),rs.getLong("department_id"),
                rs.getLong("store_org_id"),rs.getLong("store_business_id"),rs.getLong("store_org_revision"),
                rs.getTimestamp("valid_from").toInstant().getEpochSecond(),rs.getTimestamp("valid_until").toInstant().getEpochSecond(),
                rs.getLong("prior_grant_version")),rs.getObject("reviewed_by",Long.class),
                rs.getString("review_key")==null?null:UUID.fromString(rs.getString("review_key"))),id.toString());
        if (rows.size()!=1) throw denied();
        return rows.get(0);
    }

    private String audit(long actor,long revision,String action,long target,Instant now) {
        var id=UUID.randomUUID().toString();
        repository.jdbc().update("""
                INSERT INTO auth_authorization_audit(audit_id,actor_id,actor_revision,action,target_type,target_id,event_id,created_at)
                VALUES (?,?,?,?, 'USER',?,?,?)
                """,id,actor,revision,action,target,id,Timestamp.from(now));
        return id;
    }

    record Range(long reviewer,long company,long department,long storeOrg,long storeBusiness,long mappingRevision,long from,long until,long priorVersion) {
        Range {
            if (reviewer<=0 || company<=0 || department<=0 || storeOrg<=0 || department==storeOrg || storeBusiness<=0
                    || mappingRevision<=0 || from<=0 || until<=from || priorVersion<0) throw invalid();
        }

        String digest() {
            return AuthzCanonicalHash.bodyHash(("handoff-finalize-grant:v1:" + reviewer + ":" + company + ":" + department + ":"
                    + storeOrg + ":" + storeBusiness + ":" + mappingRevision + ":" + from + ":" + until + ":" + priorVersion)
                    .getBytes(StandardCharsets.US_ASCII));
        }
    }
    record Request(UUID id,long version,long configuredBy,String configureEvent,String digest,Range range,Long reviewedBy,UUID reviewKey) { }
    private record Grant(UUID id,long version) { }
    private static AuthzException invalid() { return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT); }
    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }
}
