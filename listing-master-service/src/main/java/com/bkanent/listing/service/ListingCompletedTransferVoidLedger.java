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
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/** 办结后作废只追加决定；不提供默认授权器。 */
final class ListingCompletedTransferVoidLedger {
    enum Action {
        INITIATE("listing.transfer.void.initiate"), CONFIRM("listing.transfer.void.confirm");
        final String operation;
        Action(String operation) { this.operation = operation; }
    }

    enum Status { NOT_PROPOSED, PENDING_REVIEW, VOID_CONFIRMED }

    record View(String completionDigest, UUID proposalId, String proposalDigest, Status status) { }

    record Command(Action action, long listingId, UUID signingId, UUID completionId, UUID proposalId,
                   String completionDigest, String proposalDigest, String key) { }

    // 授权只能由可信服务按实际签入和现时授予重读，业务正文不提供主体或公司。
    @FunctionalInterface
    interface Authority { Grant current(Command command); }

    record Grant(Action action, long actor, long company, boolean explicit, boolean companyAdministrator,
                 long authorityVersion, long permissionRevision, long credentialEpoch, String commandDigest) { }

    record Receipt(UUID id, UUID proposalId, UUID completionId, Status status, String proposalDigest, long recordedMs) { }

    private record Source(String digest, long confirmedMs) { }
    private record Proposed(UUID id, UUID completion, long company, long proposer, String key,
                            String completionDigest, String digest, long time) { }
    private record Confirmed(UUID id, long reviewer, String key, String digest, long time) { }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final ListingSigningCurrentVersionService listing;
    private final Authority authority;
    private final Clock clock;
    private final boolean enabled;

    ListingCompletedTransferVoidLedger(boolean enabled, JdbcTemplate jdbc, PlatformTransactionManager manager,
                                       ListingSigningCurrentVersionService listing, Authority authority, Clock clock) {
        this.enabled = enabled;
        this.jdbc = Objects.requireNonNull(jdbc);
        this.transaction = new TransactionTemplate(Objects.requireNonNull(manager));
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.listing = Objects.requireNonNull(listing);
        this.authority = Objects.requireNonNull(authority);
        this.clock = Objects.requireNonNull(clock);
    }

    View inspect(Action action, long listingId, UUID signingId, UUID completionId) {
        requireEnabled();
        // 查询不伪造业务提案，只复用同一授权和原成交锁。
        var scope = new Command(action, listingId, signingId, completionId, null, "0".repeat(64), null, "inspect");
        var grant = current(scope);
        return locked(scope, grant, () -> {
            var source = loadSource(scope, grant.company());
            var rows = proposals(completionId);
            if (rows.isEmpty()) return new View(source.digest(), null, null, Status.NOT_PROPOSED);
            var saved = rows.get(0);
            verifyProposal(scope, source, grant.company(), saved);
            int confirmed = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM listing_transfer_void_confirmation
                    WHERE proposal_id=? AND completion_id=? AND proposer_user_id=? AND reviewer_user_id<>?
                    """, Integer.class, saved.id().toString(), completionId.toString(), saved.proposer(), saved.proposer());
            return new View(source.digest(), saved.id(), saved.digest(),
                    confirmed == 1 ? Status.VOID_CONFIRMED : Status.PENDING_REVIEW);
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
                if (!saved.key().equals(command.key())) throw conflict();
                // 发起重试只返回原受理事实，即使后来已独立确认也不伪造新的发起回执。
                return new Receipt(saved.id(), saved.id(), saved.completion(), Status.PENDING_REVIEW, saved.digest(), saved.time());
            }
            UUID id = UUID.randomUUID();
            long now = clock.millis();
            if (now < source.confirmedMs()) throw conflict();
            String proposalDigest = proposalDigest(command, id, grant.actor(), grant.company(), command.key(), basis, now);
            jdbc.update("""
                    INSERT INTO listing_transfer_void_request(proposal_id, completion_id, company_id, proposer_user_id,
                        proposer_key, completion_digest, proposal_digest, proposed_ms)
                    VALUES (?,?,?,?,?,?,?,?)
                    """, id.toString(), command.completionId().toString(), grant.company(), grant.actor(), command.key(),
                    bytes(basis), bytes(proposalDigest), now);
            return new Receipt(id, id, command.completionId(), Status.PENDING_REVIEW, proposalDigest, now);
        });
    }

    Receipt confirm(Command command) {
        requireEnabled();
        validate(command, Action.CONFIRM);
        var grant = current(command);
        return locked(command, grant, () -> {
            var source = exactSource(command, grant.company());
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
            // 只追加独立作废决定，不改原始过户、房源、签约或营销状态。
            jdbc.update("""
                    INSERT INTO listing_transfer_void_confirmation(confirmation_id, proposal_id, completion_id,
                        proposer_user_id, reviewer_user_id, reviewer_key, decision_digest, confirmed_ms,
                        authority_version, permission_revision, credential_epoch)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?)
                    """, id.toString(), proposal.id().toString(), proposal.completion().toString(), proposal.proposer(),
                    grant.actor(), command.key(), bytes(digest), now, grant.authorityVersion(),
                    grant.permissionRevision(), grant.credentialEpoch());
            return new Receipt(id, proposal.id(), proposal.completion(), Status.VOID_CONFIRMED, proposal.digest(), now);
        });
    }

    private static String proposalDigest(Command scope, UUID id, long proposer, long company, String key,
                                         String basis, long time) {
        var original = new Command(Action.INITIATE, scope.listingId(), scope.signingId(), scope.completionId(),
                null, basis, null, key);
        return hash("listing-transfer-void-proposal:v1", commandDigest(original), Long.toString(proposer),
                Long.toString(company), basis, id.toString(), Long.toString(time));
    }

    private static void verifyProposal(Command scope, Source source, long company, Proposed saved) {
        if (saved.company() != company) throw denied();
        // 先校验原提案与办结链一致，再判断异人和重放；摘要不替代现时授权。
        if (saved.proposer() <= 0 || saved.time() < source.confirmedMs()
                || !saved.key().matches("[A-Za-z0-9._:-]{1,96}") || !saved.completionDigest().equals(source.digest())
                || !saved.digest().equals(proposalDigest(scope, saved.id(), saved.proposer(), company, saved.key(),
                        source.digest(), saved.time()))) throw conflict();
    }

    private List<Proposed> proposals(UUID completionId) {
        return jdbc.query("""
                SELECT proposal_id, company_id, proposer_user_id, proposer_key, completion_digest, proposal_digest, proposed_ms
                FROM listing_transfer_void_request WHERE completion_id=? FOR UPDATE
                """, (row, index) -> new Proposed(UUID.fromString(row.getString(1)), completionId, row.getLong(2),
                row.getLong(3), row.getString(4), hex(row.getBytes(5)), hex(row.getBytes(6)), row.getLong(7)), completionId.toString());
    }

    private Source exactSource(Command command, long company) {
        var source = loadSource(command, company);
        if (!source.digest().equals(command.completionDigest())) throw conflict();
        return source;
    }

    private Source loadSource(Command command, long company) {
        // 公司与版本来自原成交链；历史缺据不使用当前经纪人或门店补推。
        var rows = jdbc.query("""
                SELECT r.registered_company_id, c.approval_id, c.hold_id, c.submission_id,
                       c.signing_revision, c.evidence_revision, c.content_digest, c.transferred_ms, c.confirmed_ms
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
                """, (row, index) -> new Source(hash("listing-completed-transfer-void-basis:v1", Long.toString(row.getLong(1)),
                Long.toString(command.listingId()), command.signingId().toString(), command.completionId().toString(),
                row.getString(2), row.getString(3), row.getString(4), Long.toString(row.getLong(5)),
                Long.toString(row.getLong(6)), hex(row.getBytes(7)), Long.toString(row.getLong(8)), Long.toString(row.getLong(9))), row.getLong(9)),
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
        return hash("listing-transfer-void-command:v1", command.action().operation, Long.toString(command.listingId()),
                command.signingId().toString(), command.completionId().toString(),
                command.proposalId() == null ? "-" : command.proposalId().toString(), command.completionDigest(),
                command.proposalDigest() == null ? "-" : command.proposalDigest(), command.key());
    }

    private static void validate(Command command, Action action) {
        if (command == null || command.action() != action || command.listingId() <= 0 || command.signingId() == null
                || command.completionId() == null || !validDigest(command.completionDigest()) || command.key() == null
                || !command.key().matches("[A-Za-z0-9._:-]{1,96}")
                || (action == Action.INITIATE && (command.proposalId() != null || command.proposalDigest() != null))
                || (action == Action.CONFIRM && (command.proposalId() == null || !validDigest(command.proposalDigest()))))
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
    }

    private <T> T locked(Command command, Grant before, Supplier<T> work) {
        try {
            return Objects.requireNonNull(transaction.execute(status -> {
                // 使用原业务房源锁，之后才读历史出处和两张作废账。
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
