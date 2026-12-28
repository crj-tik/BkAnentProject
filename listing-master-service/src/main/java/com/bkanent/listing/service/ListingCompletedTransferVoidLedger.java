package com.bkanent.listing.service;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/** 作废独立决定及原主位状态效果在同一事务追加；保留原成交。 */
final class ListingCompletedTransferVoidLedger {
    enum Action {
        INITIATE("listing.transfer.void.initiate"), CONFIRM("listing.transfer.void.confirm");
        final String operation;
        Action(String operation) { this.operation = operation; }
    }

    enum Status { NOT_PROPOSED, PENDING_REVIEW, VOID_CONFIRMED }

    record View(String completionDigest, UUID proposalId, String proposalDigest, Status status,
                boolean canInitiate,boolean canConfirm,Long proposedByUserId,Instant proposedAt,String reason,
                Long confirmedByUserId,Instant confirmedAt,UUID confirmationId,boolean effectApplied) { }

    record Command(Action action, long listingId, UUID signingId, UUID completionId, UUID proposalId,
                   String completionDigest, String proposalDigest, String key,String reason) {
        Command(Action action,long listingId,UUID signingId,UUID completionId,UUID proposalId,String completionDigest,String proposalDigest,String key){
            this(action,listingId,signingId,completionId,proposalId,completionDigest,proposalDigest,key,null);
        }
    }

    // 授权只能由可信服务按实际签入和现时授予重读，业务正文不提供主体或公司。
    @FunctionalInterface
    interface Authority { Grant current(Command command); }

    record Grant(Action action, long actor, long company, boolean explicit, boolean companyAdministrator,
                 long authorityVersion, long permissionRevision, long credentialEpoch, String commandDigest) { }

    record Receipt(UUID id, UUID proposalId, UUID completionId, Status status, String proposalDigest, long recordedMs) { }

    private record Source(String digest, long confirmedMs,long reporter,long submitter) { }
    private record Proposed(UUID id, UUID completion, long company, long proposer, String key,
                            String completionDigest, String digest, long time,String reason) { }
    private record Confirmed(UUID id, long reviewer, String key, String digest, long time) { }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final ListingSigningCurrentVersionService listing;
    private final Authority authority;
    private final Clock clock;
    private final boolean enabled;
    private final ListingTransferVoidEffect effect;
    private final java.util.function.UnaryOperator<String> sourceScope;

    ListingCompletedTransferVoidLedger(boolean enabled, JdbcTemplate jdbc, PlatformTransactionManager manager,
                                       ListingSigningCurrentVersionService listing, Authority authority, Clock clock,ListingTransferVoidEffect effect,java.util.function.UnaryOperator<String> sourceScope) {
        this.enabled = enabled;
        this.jdbc = Objects.requireNonNull(jdbc);
        this.transaction = new TransactionTemplate(Objects.requireNonNull(manager));
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.listing = Objects.requireNonNull(listing);
        this.authority = Objects.requireNonNull(authority);
        this.clock = Objects.requireNonNull(clock);
        this.effect=Objects.requireNonNull(effect);
        this.sourceScope=Objects.requireNonNull(sourceScope);
    }

    View inspect(Action action, long listingId, UUID signingId, UUID completionId) {
        return inspect(action,listingId,signingId,completionId,action==Action.INITIATE,action==Action.CONFIRM);
    }
    View inspect(Action action,long listingId,UUID signingId,UUID completionId,boolean initiateAllowed,boolean confirmAllowed) {
        requireEnabled();
        // 查询不伪造业务提案，只复用同一授权和原成交锁。
        var scope = new Command(action, listingId, signingId, completionId, null, "0".repeat(64), null, "inspect");
        var grant = current(scope);
        return locked(scope, grant, () -> {
            var source = loadSource(scope, grant.company());
            var rows = proposals(completionId);
            if (rows.isEmpty()) return new View(source.digest(),null,null,Status.NOT_PROPOSED,initiateAllowed&&effect.eligible(listingId,signingId,completionId),false,
                    null,null,null,null,null,null,false);
            var saved = rows.get(0);
            verifyProposal(scope, source, grant.company(), saved);
            var decisions=jdbc.query("""
                    SELECT f.confirmation_id,f.reviewer_user_id,f.confirmed_ms,e.confirmation_id
                    FROM listing_transfer_void_confirmation f LEFT JOIN listing_transfer_void_effect e ON e.confirmation_id=f.confirmation_id
                        AND e.completion_id=f.completion_id
                    WHERE f.proposal_id=? AND f.completion_id=? AND f.proposer_user_id=? AND f.reviewer_user_id<>?
                    """,(r,n)->new View(source.digest(),saved.id(),saved.digest(),Status.VOID_CONFIRMED,false,false,
                    saved.proposer(),Instant.ofEpochMilli(saved.time()),saved.reason(),r.getLong(2),Instant.ofEpochMilli(r.getLong(3)),
                    UUID.fromString(r.getString(1)),r.getString(4)!=null),saved.id().toString(),completionId.toString(),saved.proposer(),saved.proposer());
            if(!decisions.isEmpty())return decisions.get(0);
            return new View(source.digest(),saved.id(),saved.digest(),Status.PENDING_REVIEW,false,
                    confirmAllowed&&saved.proposer()!=grant.actor()&&source.reporter()!=grant.actor()&&source.submitter()!=grant.actor()&&saved.reason()!=null&&effect.eligible(listingId,signingId,completionId),
                    saved.proposer(),Instant.ofEpochMilli(saved.time()),saved.reason(),null,null,null,false);
        });
    }

    Receipt initiate(Command command) {
        requireEnabled();
        validate(command, Action.INITIATE);
        var grant = current(command);
        return locked(command, grant, () -> {
            var source = exactSource(command, grant.company());
            String basis = source.digest();
            var previous = proposals(command.completionId());
            if (!previous.isEmpty()) {
                var saved = previous.get(0);
                verifyProposal(command, source, grant.company(), saved);
                if (saved.proposer() != grant.actor()) throw denied();
                if (!saved.key().equals(command.key())||!Objects.equals(saved.reason(),command.reason())) throw conflict();
                // 发起重试只返回原受理事实，即使后来已独立确认也不伪造新的发起回执。
                return new Receipt(saved.id(), saved.id(), saved.completion(), Status.PENDING_REVIEW, saved.digest(), saved.time());
            }
            if(command.reason()==null||command.reason().isBlank())throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
            if(!effect.eligible(command.listingId(),command.signingId(),command.completionId()))throw conflict();
            UUID id = UUID.randomUUID();
            long now = clock.millis();
            if (now < source.confirmedMs()) throw conflict();
            String proposalDigest = proposalDigest(command, id, grant.actor(), grant.company(), command.key(), basis, now,command.reason());
            jdbc.update("""
                    INSERT INTO listing_transfer_void_request(proposal_id, completion_id, company_id, proposer_user_id,
                        proposer_key, completion_digest, proposal_digest, proposed_ms)
                    VALUES (?,?,?,?,?,?,?,?)
                    """, id.toString(), command.completionId().toString(), grant.company(), grant.actor(), command.key(),
                    bytes(basis), bytes(proposalDigest), now);
            if(command.reason()!=null)jdbc.update("""
                    INSERT INTO listing_transfer_void_reason(proposal_id,reason,authority_version,permission_revision,credential_epoch) VALUES(?,?,?,?,?)
                    """,id.toString(),command.reason(),grant.authorityVersion(),grant.permissionRevision(),grant.credentialEpoch());
            return new Receipt(id, id, command.completionId(), Status.PENDING_REVIEW, proposalDigest, now);
        });
    }

    Receipt confirm(Command command) {
        requireEnabled();
        validate(command, Action.CONFIRM);
        var grant = current(command);
        return locked(command, grant, true, () -> {
            var source = exactSource(command, grant.company());
            if(grant.actor()==source.reporter()||grant.actor()==source.submitter())throw denied();
            String basis = source.digest();
            var rows = proposals(command.completionId());
            if (rows.size() != 1) throw denied();
            var proposal = rows.get(0);
            verifyProposal(command, source, grant.company(), proposal);
            if (proposal.proposer() == grant.actor() || !proposal.id().equals(command.proposalId())) throw denied();
            if (!proposal.digest().equals(command.proposalDigest())) throw conflict();
            String digest = hash("listing-transfer-void-confirmation:v1", commandDigest(command),
                    Long.toString(grant.actor()), Long.toString(grant.company()), proposal.digest(), basis);
            var previous = jdbc.query("""
                    SELECT confirmation_id, reviewer_user_id, reviewer_key, decision_digest, confirmed_ms
                    FROM listing_transfer_void_confirmation WHERE proposal_id=? FOR UPDATE
                    """, (row, index) -> new Confirmed(UUID.fromString(row.getString(1)), row.getLong(2),
                    row.getString(3), hex(row.getBytes(4)), row.getLong(5)), proposal.id().toString());
            if (!previous.isEmpty()) {
                var saved = previous.get(0);
                if (saved.reviewer() != grant.actor() || !saved.key().equals(command.key())
                        || !saved.digest().equals(digest)) throw conflict();
                return new Receipt(saved.id(), proposal.id(), proposal.completion(), Status.VOID_CONFIRMED, proposal.digest(), saved.time());
            }
            UUID id = UUID.randomUUID();
            long now = clock.millis();
            if (now < proposal.time() || now < source.confirmedMs()) throw conflict();
            // 新提案必须有明确理由。历史仅记录决定的旧回执仍能读取，绝不补造状态效果。
            if(proposal.reason()==null)throw conflict();
            // 独立决定及同笔状态效果一同提交；不改原始过户与营销事实。
            jdbc.update("""
                    INSERT INTO listing_transfer_void_confirmation(confirmation_id, proposal_id, completion_id,
                        proposer_user_id, reviewer_user_id, reviewer_key, decision_digest, confirmed_ms,
                        authority_version, permission_revision, credential_epoch)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?)
                    """, id.toString(), proposal.id().toString(), proposal.completion().toString(), proposal.proposer(),
                    grant.actor(), command.key(), bytes(digest), now, grant.authorityVersion(),
                    grant.permissionRevision(), grant.credentialEpoch());
            effect.apply(command.listingId(),command.signingId(),command.completionId(),id,grant.actor(),now);
            return new Receipt(id, proposal.id(), proposal.completion(), Status.VOID_CONFIRMED, proposal.digest(), now);
        });
    }

    private static String proposalDigest(Command scope, UUID id, long proposer, long company, String key,
                                         String basis, long time,String reason) {
        var original = new Command(Action.INITIATE, scope.listingId(), scope.signingId(), scope.completionId(),
                null, basis, null, key,reason);
        return hash("listing-transfer-void-proposal:v1", commandDigest(original), Long.toString(proposer),
                Long.toString(company), basis, id.toString(), Long.toString(time));
    }

    private static void verifyProposal(Command scope, Source source, long company, Proposed saved) {
        if (saved.company() != company) throw denied();
        // 先校验原提案与办结链一致，再判断异人和重放；摘要不替代现时授权。
        if (saved.proposer() <= 0 || saved.time() < source.confirmedMs()
                || !saved.key().matches("[A-Za-z0-9._:-]{1,96}") || !saved.completionDigest().equals(source.digest())
                || !saved.digest().equals(proposalDigest(scope, saved.id(), saved.proposer(), company, saved.key(),
                        source.digest(), saved.time(),saved.reason()))) throw conflict();
    }

    private List<Proposed> proposals(UUID completionId) {
        return jdbc.query("""
                SELECT p.proposal_id,p.company_id,p.proposer_user_id,p.proposer_key,p.completion_digest,p.proposal_digest,p.proposed_ms,r.reason
                FROM listing_transfer_void_request p LEFT JOIN listing_transfer_void_reason r ON r.proposal_id=p.proposal_id
                WHERE p.completion_id=? FOR UPDATE
                """, (row, index) -> new Proposed(UUID.fromString(row.getString(1)), completionId, row.getLong(2),
                row.getLong(3), row.getString(4), hex(row.getBytes(5)), hex(row.getBytes(6)), row.getLong(7),row.getString(8)), completionId.toString());
    }

    private Source exactSource(Command command, long company) {
        var source = loadSource(command, company);
        if (!source.digest().equals(command.completionDigest())) throw conflict();
        return source;
    }

    private Source loadSource(Command command, long company) {
        // 公司与版本来自原成交链；历史缺据不使用当前经纪人或门店补推。
        var rows = jdbc.query(sourceScope.apply("""
                SELECT r.registered_company_id, c.approval_id, c.hold_id, c.submission_id,
                       c.signing_revision, c.evidence_revision, c.content_digest, c.transferred_ms, c.confirmed_ms, r.actor_user_id,s.actor_user_id
                FROM listing_transfer_completion c
                JOIN listing_signing_registration r ON r.signing_id=c.signing_id AND r.initial_hold_id=c.hold_id
                JOIN listing_signing_draft d ON d.draft_id=r.draft_id AND d.listing_id=c.listing_id AND d.actor_user_id=r.actor_user_id
                JOIN listing_signing_approval a ON a.approval_id=c.approval_id AND a.listing_id=c.listing_id
                    AND a.signing_id=c.signing_id AND a.hold_id=c.hold_id AND a.revision_after=c.signing_revision
                JOIN listing_transfer_submission s ON s.submission_id=c.submission_id AND s.listing_id=c.listing_id
                    AND s.signing_id=c.signing_id AND s.approval_id=c.approval_id AND s.hold_id=c.hold_id
                    AND s.signing_revision=c.signing_revision AND s.evidence_revision=c.evidence_revision
                    AND s.content_digest=c.content_digest AND s.actor_user_id=r.actor_user_id AND s.broker_id=d.broker_id
                    AND s.reported_transfer_ms=c.transferred_ms
                WHERE c.completion_id=? AND c.listing_id=? AND c.signing_id=? AND r.registered_company_id=?
                    AND c.signing_revision>0 AND c.evidence_revision>0 AND c.transferred_ms>0
                    AND c.confirmed_ms>=s.submitted_ms AND c.confirmed_ms>=c.transferred_ms
                    AND NOT EXISTS (SELECT 1 FROM listing_transfer_return f WHERE f.submission_id=c.submission_id)
                    AND NOT EXISTS (SELECT 1 FROM listing_transfer_termination t WHERE t.listing_id=c.listing_id
                        AND t.signing_id=c.signing_id AND t.approval_id=c.approval_id AND t.released_hold_id=c.hold_id)
                    AND NOT EXISTS (SELECT 1 FROM listing_signing_cancellation n WHERE n.listing_id=c.listing_id
                        AND n.signing_id=c.signing_id AND n.released_hold_id=c.hold_id)
                """), (row, index) -> new Source(hash("listing-completed-transfer-void-basis:v1", Long.toString(row.getLong(1)),
                Long.toString(command.listingId()), command.signingId().toString(), command.completionId().toString(),
                row.getString(2), row.getString(3), row.getString(4), Long.toString(row.getLong(5)),
                Long.toString(row.getLong(6)), hex(row.getBytes(7)), Long.toString(row.getLong(8)), Long.toString(row.getLong(9))), row.getLong(9),row.getLong(10),row.getLong(11)),
                command.completionId().toString(), command.listingId(), command.signingId().toString(), company);
        if (rows.size() != 1) throw denied();
        return rows.get(0);
    }

    private Grant current(Command command) {
        Grant grant = authority.current(command);
        if (grant == null || grant.action() != command.action() || !grant.explicit() || grant.actor() <= 0
                || grant.company() <= 0 || grant.authorityVersion() <= 0 || grant.permissionRevision() <= 0
                || grant.credentialEpoch() < 0 || (command.action() == Action.INITIATE && !grant.companyAdministrator())
                || !commandDigest(command).equals(grant.commandDigest())) throw denied();
        return grant;
    }

    static String commandDigest(Command command) {
        String original=hash("listing-transfer-void-command:v1", command.action().operation, Long.toString(command.listingId()),
                command.signingId().toString(), command.completionId().toString(),
                command.proposalId() == null ? "-" : command.proposalId().toString(), command.completionDigest(),
                command.proposalDigest() == null ? "-" : command.proposalDigest(), command.key());
        return command.reason()==null?original:hash(original,"reason",hash(command.reason()));
    }

    private static void validate(Command command, Action action) {
        if (command == null || command.action() != action || command.listingId() <= 0 || command.signingId() == null
                || command.completionId() == null || !validDigest(command.completionDigest()) || command.key() == null
                || !command.key().matches("[A-Za-z0-9._:-]{1,96}")
                || (action == Action.INITIATE && (command.proposalId() != null || command.proposalDigest() != null
                    ||command.reason()!=null&&(command.reason().isBlank()||command.reason().length()>600)))
                || (action==Action.CONFIRM&&command.reason()!=null)
                || (action == Action.CONFIRM && (command.proposalId() == null || !validDigest(command.proposalDigest()))))
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
    }

    private <T> T locked(Command command, Grant before, Supplier<T> work) {
        return locked(command,before,false,work);
    }
    private <T> T locked(Command command,Grant before,boolean apply,Supplier<T> work) {
        try {
            return Objects.requireNonNull(transaction.execute(status -> {
                // 状态写入统一先锁索引修订，再锁原房源，避免与复挂牌/下架逆序。
                if(apply)effect.lock(command.listingId());
                listing.lockListing(command.listingId());
                unchanged(before, current(command));
                T result = work.get();
                // 同事务再次核验授权，但不宣称本库提交与跨服务撤权严格原子。
                unchanged(before, current(command));
                return result;
            }));
        } catch (DuplicateKeyException competing) {
            // 冲突事务已回滚；不从失败事务构造成功回执。
            throw conflict();
        }
    }

    private static void unchanged(Grant first, Grant live) { if (!first.equals(live)) throw denied(); }
    private static boolean validDigest(String value) { return value != null && value.matches("[0-9a-f]{64}"); }
    private static byte[] bytes(String digest) { return HexFormat.of().parseHex(digest); }
    private static String hex(byte[] digest) { return HexFormat.of().formatHex(digest); }
    private static String hash(String... fields) {
        return AuthzCanonicalHash.bodyHash(String.join("\n", fields).getBytes(StandardCharsets.UTF_8));
    }

    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }
    private void requireEnabled() {
        if (!enabled) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }
}
