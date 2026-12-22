package com.bkanent.marketing.campaign;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.marketing.draft.MarketingHrDirectSourceManagement;
import com.bkanent.marketing.draft.RootDerivativeGrantService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

import static com.bkanent.marketing.campaign.PublicationGrantOwnershipBoundary.*;

@Service
@ConditionalOnProperty(name = "marketing.publication.work-grant.enabled", havingValue = "true")
public class PublicationWorkGrantService {
    static final String WRITE = "marketing.draft.write.own";
    private static final String AUDIENCE = "marketing-content-service";
    private final JdbcTemplate jdbc;
    private final PublicationWorkGrantLedger ledger;
    private MarketingHrDirectSourceManagement sharedAuthority;
    private RootDerivativeGrantService derivativeLineage;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void shareEffectiveWorkAuthority(MarketingHrDirectSourceManagement authority) {
        sharedAuthority = authority;
    }

    @org.springframework.beans.factory.annotation.Autowired
    public void bindDerivativeLineage(RootDerivativeGrantService lineage) {
        derivativeLineage = Objects.requireNonNull(lineage);
    }
    private final Clock clock = Clock.tickMillis(ZoneOffset.UTC);
    private final LockedOwnershipSource ownership = new LockedOwnershipSource() {
        @Override
        public <T> Optional<T> withCurrentLocked(WorkKey work, Function<OwnershipEvidence, T> mutation) {
            return lockCurrent(work).map(mutation);
        }
    };

    public PublicationWorkGrantService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.ledger = new PublicationWorkGrantLedger(jdbc);
    }

    /** 仅由本事务首次收到且验真成功的 Media 原件写入；旧成功或恢复回放不会建立新权属。 */
    public void rememberAcceptedOriginal(UUID batch, UUID item, UUID image, String hash, long creator) {
        requireTransaction();
        if (!AuthzRequestScope.present()) return;
        var auth = AuthzRequestScope.requireCurrent().context();
        Long company = auth.companyId();
        if (company == null || company <= 0) return; // 兼容旧流，但不从现在的组织补造原件归属。
        var source = AuthzRequestScope.requireOriginalIngress().binding();
        if (!"gateway".equals(source.callerService()) || !AUDIENCE.equals(auth.audience())
                || !"POST".equals(source.method()) || !"/marketing/draft-images/evidence".equals(source.targetPath())
                || creator != AuthzRequestScope.actorId()) throw denied();
        AuthzRequestScope.requireOperation(WRITE);
        jdbc.update("""
                INSERT INTO marketing_publication_original_authority
                  (work_uuid,company_id,original_user_id,current_holder_user_id,authority_version,
                   batch_id,item_id,original_hash,verified_at_ms)
                VALUES (?,?,?,?,1,?,?,?,?)
                """, image.toString(), company, creator, creator, batch.toString(), item.toString(), hash, clock.millis());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public IssueReceipt issue(UUID workId, UUID requestId, long grantee, String channel, Instant expiresAt, String note) {
        var scope = scope();
        if (workId == null || requestId == null || grantee <= 0 || grantee == scope.actor()
                || !PublicationWorkGrantLedger.CHANNEL.equals(channel)
                || (note != null && note.codePointCount(0, note.length()) > 1000)) throw invalid();
        Long expiry = millis(expiresAt);
        var work = new WorkKey(scope.company(), workId);
        var proof = lockCurrent(work).filter(p -> p.currentHolderUserId() == scope.actor()).orElseThrow(
                PublicationWorkGrantService::denied);
        if (!scope.equals(scope())) throw denied();
        var previous = jdbc.query("""
                SELECT g.grant_id,g.work_uuid,g.grantee_user_id,g.channel,g.expires_at_ms,g.purpose_note
                FROM marketing_publication_work_grant_proof p JOIN marketing_publication_work_grant g ON g.grant_id=p.grant_id
                WHERE g.company_id=? AND g.approver_user_id=? AND p.request_uuid=?
                """, (rs,n) -> new Prior(UUID.fromString(rs.getString(1)), rs.getString(2), rs.getLong(3), rs.getString(4),
                rs.getObject(5, Long.class), rs.getString(6)), scope.company(), scope.actor(), requestId.toString())
                .stream().findFirst().orElse(null);
        if (!scope.equals(scope())) throw denied();
        if (previous != null) {
            if (!previous.work().equals(workId.toString()) || previous.grantee() != grantee
                    || !previous.channel().equals(channel) || !Objects.equals(previous.expiry(), expiry)
                    || !Objects.equals(previous.note(), note)) throw conflict();
            return new IssueReceipt(previous.id()); // 返回旧授予回执，不代表许可目前仍生效。
        }
        try {
            var boundary = new PublicationGrantOwnershipBoundary(ownership, new Mutations(requestId), clock);
            var id = boundary.grant(new GrantRequest(proof.work().workUuid(), grantee, channel, null, expiresAt, note));
            return new IssueReceipt(id);
        } catch (DuplicateKeyException collision) {
            // 同用户用相同请求号竞写不同作品时，账本和证明一并回滚。
            throw conflict();
        }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public RevocationReceipt revoke(UUID work, UUID grant) {
        scope();
        var boundary = new PublicationGrantOwnershipBoundary(ownership, new Mutations(null), clock);
        boundary.revoke(new RevokeRequest(work, grant));
        return jdbc.query("""
                SELECT revoked_by_user_id,revoked_at_ms FROM marketing_publication_work_grant_proof WHERE grant_id=?
                """, (rs,n) -> new RevocationReceipt(grant, Instant.ofEpochMilli(rs.getLong(2))),
                grant.toString()).stream().findFirst().orElseThrow(PublicationWorkGrantService::denied);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, readOnly = true)
    public PublicationWorkGrantLedger.GrantEvidence active(UUID work, UUID grant, String channel) {
        var scope = scope();
        if (!PublicationWorkGrantLedger.CHANNEL.equals(channel)) throw denied();
        // 未注册的旧账本行不能通过新入口；受授人只能读自己的许可，不因此读私图或调用渠道。
        if (jdbc.queryForObject("""
                SELECT COUNT(*) FROM marketing_publication_work_grant_proof p
                JOIN marketing_publication_work_grant g ON g.grant_id=p.grant_id AND g.company_id=p.company_id
                  AND g.approver_user_id=p.granted_by_user_id
                WHERE p.grant_id=? AND p.company_id=?
                """, Integer.class, grant.toString(), scope.company()) != 1) throw denied();
        var result = ledger.findActive(grant, scope.company(), scope.actor(), work, channel, clock.instant())
                .orElseThrow(PublicationWorkGrantService::denied);
        if (!scope.equals(scope())) throw denied();
        return result;
    }

    private Optional<OwnershipEvidence> lockCurrent(WorkKey work) {
        requireTransaction();
        String id = work.workUuid().toString();
        // 复用与原图变版和交接同一把真实出版锁；权属不固定当前图版。
        var root = jdbc.query("""
                SELECT owner_user_id,image_revision,image_hash FROM marketing_draft_image_publication
                WHERE image_uuid=? FOR UPDATE
                """, (rs,n) -> new Root(rs.getLong(1),rs.getLong(2),rs.getString(3)), id).stream().findFirst().orElse(null);
        var original = jdbc.query("""
                SELECT company_id,current_holder_user_id,authority_version,batch_id,item_id,verified_at_ms,original_user_id,original_hash
                FROM marketing_publication_original_authority WHERE work_uuid=?
                """, (rs,n) -> new Origin(rs.getLong(1),rs.getLong(2),rs.getLong(3),rs.getString(4),rs.getString(5),
                rs.getLong(6),rs.getLong(7),rs.getString(8)),id).stream().findFirst().orElse(null);
        WorkAuthor author;
        if (root != null) {
            if (count("SELECT COUNT(*) FROM marketing_root_derivative_draft WHERE image_uuid=?",id) != 0) throw conflict();
            author = rootAuthor(work,root,original);
        } else {
            // 未出版原图、只有投稿/图库可见或缺少原作者证明，均不能授予本件发布权。
            if (original != null || derivativeLineage == null
                    || count("SELECT COUNT(*) FROM marketing_draft_image_success WHERE image_uuid=?",id) != 0)
                return Optional.empty();
            var derivative = derivativeLineage.lockDistinctWorkAuthor(work.workUuid(),work.companyId());
            author = derivative == null ? null : new WorkAuthor(derivative.author(),derivative.publication(),derivative.hash(),
                    derivative.publication().toString(),derivative.publishedAt());
        }
        if (author == null) return Optional.empty();

        // 已有同案责任记录而生效验证端未装配时，不能因关闭开关而把当前管理权退回原作者。
        if (sharedAuthority == null) {
            if (count("SELECT COUNT(*) FROM marketing_hr_direct_source_responsibility WHERE image_uuid=?",id) != 0)
                throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        } else {
            var binding = AuthzRequestScope.requireOriginalIngress().binding();
            var holder = sharedAuthority.workGrantHandoffHolder(work.workUuid(),work.companyId(),author.user(),
                    author.publication(),author.hash(),!binding.targetPath().endsWith("/revocation"));
            if (holder != null) return Optional.of(new OwnershipEvidence(work,holder.user(),holder.version(),
                    holder.sourceRef(),holder.established(),null,Verification.VERIFIED));
        }
        return Optional.of(new OwnershipEvidence(work,author.user(),1,author.source(),author.established(),null,Verification.VERIFIED));
    }

    private WorkAuthor rootAuthor(WorkKey work, Root root, Origin original) {
        String id = work.workUuid().toString();
        var accepted = jdbc.query("""
                SELECT b.batch_id,s.item_id,s.image_hash,s.recorded_at,b.draft_content_id
                FROM marketing_draft_image_success s JOIN marketing_draft_image_batch b ON b.batch_id=s.batch_id
                WHERE s.image_uuid=? AND s.image_revision=1 AND b.owner_user_id=?
                """, (rs,n) -> new Accepted(rs.getString(1),rs.getString(2),rs.getString(3),
                rs.getTimestamp(4).toInstant(),rs.getString(5)),id,root.user()).stream().findFirst().orElse(null);
        if (root.user() <= 0 || root.revision() < 1 || !hash(root.hash()) || accepted == null || !hash(accepted.hash())
                || (root.revision() == 1 ? !root.hash().equals(accepted.hash()) : jdbc.queryForObject("""
                SELECT COUNT(*) FROM marketing_draft_image_publication_history
                WHERE image_uuid=? AND image_revision=1 AND image_hash=? AND owner_user_id=?
                """,Integer.class,id,accepted.hash(),root.user()) != 1)) return null;
        if (original != null && (original.company() != work.companyId() || original.creator() != root.user()
                || original.holder() != root.user() || original.version() != 1
                || !accepted.batch().equals(original.batch()) || !accepted.item().equals(original.item())
                || !accepted.hash().equals(original.hash()) || original.verifiedAt() <= 0)) throw denied();

        // 两张已存在的签名原件必须与受理及实际首版逐项相交；没有 2800 不等于没有原店证。
        var hr = jdbc.query("""
                SELECT o.kind,o.company_id,o.original_store,o.author_user,o.author_broker,o.base_hash,o.producer_ref,
                       o.ingress_digest,o.scope_digest,o.source_digest,x.ingress_digest,x.scope_digest
                FROM marketing_hr_image_origin o LEFT JOIN marketing_hr_image_batch_origin x ON x.batch_id=o.producer_ref
                  AND x.company_id=o.company_id AND x.original_store=o.original_store
                  AND x.author_user=o.author_user AND x.author_broker=o.author_broker
                WHERE o.image_uuid=?
                """, (rs,n) -> new RootOrigin(rs.getString(1),rs.getLong(2),rs.getLong(3),rs.getLong(4),rs.getLong(5),
                rs.getString(6),rs.getString(7),rs.getString(8),rs.getString(9),rs.getString(10),rs.getString(11),rs.getString(12)),
                id).stream().findFirst().orElse(null);
        if (hr != null && (!"ORIGINAL".equals(hr.kind()) || hr.company() != work.companyId() || hr.author() != root.user()
                || hr.store() <= 0 || hr.broker() <= 0 || !accepted.batch().equals(hr.batch()) || !accepted.hash().equals(hr.hash())
                || !hash(hr.ingress()) || !hash(hr.scope()) || !hash(hr.source()) || !hash(hr.batchIngress()) || !hash(hr.batchScope())))
            throw denied();
        if (original == null && (hr == null || accepted.draft() != null)) return null;
        var established = original == null ? accepted.recorded() : Instant.ofEpochMilli(original.verifiedAt());
        // 保持 4.7 盘点已使用的原生成批次/条目证形状，不回填原作或旧许可。
        return new WorkAuthor(root.user(),null,accepted.hash(),accepted.batch()+"/"+accepted.item(),established);
    }

    private static boolean hash(String value) { return value != null && value.matches("[a-f0-9]{64}"); }

    private record WorkAuthor(long user,UUID publication,String hash,String source,Instant established) { }
    private record Root(long user,long revision,String hash) { }
    private record Accepted(String batch,String item,String hash,Instant recorded,String draft) { }
    private record RootOrigin(String kind,long company,long store,long author,long broker,String hash,String batch,
            String ingress,String scope,String source,String batchIngress,String batchScope) { }
    private record Origin(long company,long holder,long version,String batch,String item,long verifiedAt,long creator,String hash) { }
    private record Scope(long company, long actor) { }
    private record Prior(UUID id, String work, long grantee, String channel, Long expiry, String note) { }
    public record IssueReceipt(UUID grantId) { }
    public record RevocationReceipt(UUID grantId, Instant revokedAt) { }

    private static Scope scope() {
        var auth = AuthzRequestScope.requireCurrent().context();
        var original = AuthzRequestScope.requireOriginalIngress().binding();
        AuthzRequestScope.requireOperation(WRITE);
        Long company = auth.companyId();
        if (!"gateway".equals(original.callerService()) || !AUDIENCE.equals(auth.audience())
                || company == null || company <= 0) throw denied();
        return new Scope(company, AuthzRequestScope.actorId());
    }

    private static Long millis(Instant value) {
        if (value == null) return null;
        try {
            if (value.getNano() % 1_000_000 == 0) return value.toEpochMilli();
        } catch (ArithmeticException ignored) { /* 超出账本可存储的毫秒范围。 */ }
        throw invalid();
    }

    private int count(String sql, String value) {
        return jdbc.queryForObject(sql, Integer.class, value);
    }

    private final class Mutations implements ScopedMutationStore {
        private final UUID requestId;

        private Mutations(UUID requestId) { this.requestId = requestId; }

        @Override public UUID create(AuthorizedGrant cmd) {
            var id = ledger.recordApproval(new PublicationWorkGrantLedger.Approval(cmd.work().companyId(), cmd.actorUserId(),
                    cmd.granteeUserId(), cmd.work().workUuid(), cmd.channel(), cmd.grantedAt(), cmd.validFrom(),
                    cmd.expiresAt(), cmd.purposeNote()));
            jdbc.update("""
                    INSERT INTO marketing_publication_work_grant_proof
                      (grant_id,company_id,granted_by_user_id,request_uuid,grant_authority_version,grant_source_ref)
                    VALUES (?,?,?,?,?,?)
                    """, id.toString(), cmd.work().companyId(), cmd.actorUserId(), requestId.toString(),
                    cmd.ownership().version(), cmd.ownership().sourceRef());
            return id;
        }

        @Override public Optional<GrantTarget> lockExactGrant(WorkKey work, UUID id) {
            return jdbc.query("""
                    SELECT g.channel FROM marketing_publication_work_grant g
                    JOIN marketing_publication_work_grant_proof p ON p.grant_id=g.grant_id
                      AND p.company_id=g.company_id AND p.granted_by_user_id=g.approver_user_id
                    WHERE g.grant_id=? AND g.company_id=? AND g.work_uuid=? FOR UPDATE
                    """, (rs,n) -> new GrantTarget(id,work,rs.getString(1)), id.toString(), work.companyId(),
                    work.workUuid().toString()).stream().findFirst();
        }

        @Override public boolean revoke(AuthorizedRevocation cmd) {
            String id = cmd.target().grantId().toString();
            long at = cmd.revokedAt().toEpochMilli();
            int changed = jdbc.update("""
                    UPDATE marketing_publication_work_grant SET revoked_at_ms=?
                    WHERE grant_id=? AND company_id=? AND work_uuid=? AND channel=? AND revoked_at_ms IS NULL
                    """, at, id, cmd.target().work().companyId(), cmd.target().work().workUuid().toString(),
                    cmd.target().channel());
            if (changed == 0) {
                if (count("SELECT COUNT(*) FROM marketing_publication_work_grant_proof WHERE grant_id=? AND revoked_at_ms IS NOT NULL", id) != 1)
                    throw conflict();
                return false;
            }
            // 撤回采用当前管理证明，原批准人、许可条件和历史不能被覆盖。
            if (jdbc.update("""
                    UPDATE marketing_publication_work_grant_proof SET revoked_by_user_id=?, revoked_at_ms=?,
                      revoke_authority_version=?, revoke_source_ref=? WHERE grant_id=? AND revoked_at_ms IS NULL
                    """, cmd.actorUserId(), at, cmd.ownership().version(), cmd.ownership().sourceRef(), id) != 1)
                throw conflict();
            return true;
        }
    }

    private static void requireTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("作品许可缺少事务");
    }
    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    private static AuthzException invalid() { return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT); }
    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }
}
