package com.bkanent.listing.service;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.SigningBrokerPair;
import com.bkanent.common.authz.SigningRegistrationQualification;
import com.bkanent.listing.authorization.ListingSigningBrokerPairClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@Service
public class ListingSigningCollaborationCorrectionService {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ListingSigningCurrentVersionService versions;
    private final ListingSigningBrokerPairClient auth;
    private final boolean enabled;

    public ListingSigningCollaborationCorrectionService(JdbcTemplate jdbc, PlatformTransactionManager tm,
            ListingSigningCurrentVersionService versions, ListingSigningBrokerPairClient auth,
            @Value("${listing.signing-collaboration.enabled:false}") boolean enabled) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(tm);
        this.versions = versions;
        this.auth = auth;
        this.enabled = enabled;
    }

    public ProposalView prepare(long listing, UUID signing, Propose input) {
        if (input == null || input.expectedProposalVersion() == null || input.expectedProposalVersion() < 0
                || input.expectedProposalVersion() == Long.MAX_VALUE) throw invalid();
        requireOperation(SigningRegistrationQualification.PREPARE_CORRECTION);
        var check = check(listing, signing, input.expectedRegistrationRevision(), true);
        var state = check.state();
        var hold = UUID.fromString(state.hold());
        String reason = ListingSigningRevisionJournal.reason(listing, signing, hold, input.expectedRegistrationRevision(),
                input.requestId(), input.reason());
        var facts = ListingSigningRegistrationService.declarationFor(new ListingSigningRegistrationService.Submission(
                input.requestId(), input.signedConfirmed(), input.signedAt(), input.declaredPriceYuan(), input.evidenceNote()),
                "listing-signing-collaboration-correction:v1",
                signing + "\n" + state.revision() + "\n" + input.expectedProposalVersion());
        var hash = ListingSigningRevisionJournal.hash("COLLAB_PROPOSE", listing, signing, hold, state.revision(), facts.hash(), reason);
        return Objects.requireNonNull(tx.execute(status -> {
            lockAndRecheck(check, true);
            var previous = byRequest(state.seller(), input.requestId());
            var latest = latest(state);
            if (previous != null) {
                // 旧快照即使曾成功，也不能通过旧请求重新成为当前补正。
                if (latest == null || !previous.id().equals(latest.id()) || !MessageDigest.isEqual(previous.hash(), hash)) throw conflict();
                return view(state, latest);
            }
            long preceding = latest == null ? 0 : latest.version();
            if (preceding != input.expectedProposalVersion()) throw conflict();
            var id = UUID.randomUUID();
            long now = Instant.now().toEpochMilli();
            try {
                // 只追加候选快照，不改已提交版本、不碰原主位或旧申报。
                jdbc.update("""
                        INSERT INTO listing_signing_collaboration_correction(proposal_id,signing_id,base_registration_revision,
                          proposal_version,hold_id,return_event_id,actor_user_id,request_id,request_hash,signed_at_ms,
                          declared_price_yuan,declared_evidence,reason,proposed_ms)
                        VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                        """, id.toString(), signing.toString(), state.revision(), preceding + 1, state.hold(),
                        state.returnEvent(), state.seller(), input.requestId(), hash, facts.signedMs(), facts.price(),
                        facts.evidence(), reason, now);
            } catch (DuplicateKeyException concurrent) {
                throw conflict();
            }
            requireOperation(SigningRegistrationQualification.PREPARE_CORRECTION);
            check.grant().requireLive(Instant.now());
            return view(state, new Proposal(id, preceding + 1, hash, facts.signedMs(), facts.price(), now));
        }));
    }

    public ProposalView read(long listing, UUID signing, UUID proposal, long expectedRevision) {
        requireOperation(SigningRegistrationQualification.READ_CORRECTION);
        var check = check(listing, signing, expectedRevision, false);
        return Objects.requireNonNull(tx.execute(status -> {
            lockAndRecheck(check, false);
            var latest = latest(check.state());
            if (latest == null || proposal != null && !proposal.equals(latest.id())) throw conflict();
            return view(check.state(), latest);
        }));
    }

    private Check check(long listing, UUID signing, Long revision, boolean write) {
        if (listing <= 0 || signing == null || revision == null || revision <= 0) throw invalid();
        var actor = actor();
        var state = state(listing, signing, actor, write);
        requireCurrent(state, revision);
        AuthzRequestScope.requireOperation(state.seller() == actor.user() ? SigningBrokerPair.INVITE : SigningBrokerPair.RECEIVE);
        var grant = auth.check(new SigningBrokerPair.Request(listing, state.listingVersion(),
                state.seller() == actor.user() ? state.buyer() : state.seller(), state.seller() == actor.user()));
        requireGrant(state, grant);
        return new Check(actor, state, grant);
    }

    private void lockAndRecheck(Check check, boolean write) {
        var before = check.state();
        // 退回、取消、审批均先锁挂牌；补正在同一锁下重核原登记和精确主位。
        versions.lockListing(before.listing());
        var now = state(before.listing(), before.signing(), check.actor(), write);
        requireCurrent(now, before.revision());
        if (!now.equals(before)) throw conflict();
        requireOperation(write ? SigningRegistrationQualification.PREPARE_CORRECTION : SigningRegistrationQualification.READ_CORRECTION);
        AuthzRequestScope.requireOperation(now.seller() == check.actor().user() ? SigningBrokerPair.INVITE : SigningBrokerPair.RECEIVE);
        requireGrant(now, check.grant());
    }

    private static void requireGrant(State state, SigningBrokerPair.Receipt grant) {
        grant.requireLive(Instant.now());
        if (state.company() != grant.companyId() || state.sellerBroker() != grant.sellerBrokerId()
                || state.buyerBroker() != grant.buyerBrokerId()) throw denied();
    }

    private static void requireCurrent(State state, long expectedRevision) {
        if (state.revision() != expectedRevision || !"CORRECTION_REQUIRED".equals(state.status())
                || !state.bound() || !state.held() || state.returnEvent() == null) throw conflict();
    }

    private State state(long listing, UUID signing, Actor actor, boolean sellerOnly) {
        // 参与人、签名公司和本笔匹配后才判状态；知道编号不等于获得旁观权。
        var rows = jdbc.query("""
                SELECT c.seller_user_id,c.buyer_user_id,c.seller_broker_id,c.buyer_broker_id,c.company_id,c.listing_version,
                       r.initial_hold_id,r.registration_revision,r.status,
                       (l.owner_user_id=c.seller_user_id AND l.owner_customer_id=c.seller_profile_id
                         AND l.version=c.listing_version AND l.deleted=0 AND l.status='ON_SALE') AS bound,
                       EXISTS(SELECT 1 FROM listing_signing_primary_hold h WHERE h.listing_id=l.id
                         AND h.signing_id=r.signing_id AND h.hold_id=r.initial_hold_id) AS held,
                       (SELECT j.event_id FROM listing_signing_revision j WHERE j.signing_id=r.signing_id
                         AND j.revision_after=r.registration_revision AND j.listing_id=l.id
                         AND j.hold_id=r.initial_hold_id AND j.action='RETURN') AS return_event
                FROM listing_signing_collaboration_registration link
                JOIN listing_signing_collaboration c ON c.collaboration_id=link.collaboration_id
                JOIN listing_signing_registration r ON r.signing_id=link.signing_id AND r.actor_user_id=c.seller_user_id
                   AND r.registered_company_id=c.company_id
                JOIN listing_signing_draft d ON d.draft_id=r.draft_id AND d.listing_id=c.listing_id
                   AND d.actor_user_id=c.seller_user_id AND d.broker_id=c.seller_broker_id AND d.seller_profile_id=c.seller_profile_id
                JOIN listing_info l ON l.id=d.listing_id
                WHERE l.id=? AND r.signing_id=? AND c.company_id=?
                AND ((c.seller_user_id=? AND c.seller_broker_id=?) OR (?=1 AND c.buyer_user_id=? AND c.buyer_broker_id=?))
                """, (r, n) -> new State(listing, signing, r.getLong(1), r.getLong(2), r.getLong(3), r.getLong(4), r.getLong(5),
                r.getLong(6), r.getString(7), r.getLong(8), r.getString(9), r.getBoolean(10), r.getBoolean(11), r.getString(12)),
                listing, signing.toString(), actor.company(), actor.user(), actor.broker(), sellerOnly ? 0 : 1, actor.user(), actor.broker());
        if (rows.size() != 1) throw denied();
        return rows.get(0);
    }

    private Proposal latest(State state) {
        return proposal("""
                WHERE signing_id=? AND hold_id=? AND base_registration_revision=? AND return_event_id=?
                ORDER BY proposal_version DESC LIMIT 1
                """, state.signing().toString(), state.hold(), state.revision(), state.returnEvent());
    }

    private Proposal byRequest(long actor, String request) {
        return proposal("WHERE actor_user_id=? AND request_id=?", actor, request);
    }

    private Proposal proposal(String where, Object... args) {
        var rows = jdbc.query("""
                SELECT proposal_id,proposal_version,request_hash,signed_at_ms,declared_price_yuan,proposed_ms
                FROM listing_signing_collaboration_correction
                """ + where, (r, n) -> new Proposal(UUID.fromString(r.getString(1)), r.getLong(2), r.getBytes(3),
                r.getLong(4), r.getBigDecimal(5), r.getLong(6)), args);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Actor actor() {
        Long company = AuthzRequestScope.businessIdentity("COMPANY");
        if (company == null) throw denied();
        return new Actor(AuthzRequestScope.actorId(), AuthzRequestScope.requireBrokerIdentity(), company);
    }

    private void requireOperation(String operation) {
        if (!enabled) throw denied();
        AuthzRequestScope.requireOperation(operation);
    }

    private static ProposalView view(State state, Proposal proposal) {
        // 对双方只开放共同条款，不回证据附注、核验信息或对方档案。
        return new ProposalView(proposal.id(), state.listing(), state.signing(), state.hold(), state.revision(), proposal.version(),
                Instant.ofEpochMilli(proposal.signedAt()), proposal.price(), Instant.ofEpochMilli(proposal.proposedAt()), "AWAITING_SIDE_CONFIRMATIONS");
    }

    private static AuthzException invalid() { return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT); }
    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }
    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }

    public record Propose(Long expectedRegistrationRevision, Long expectedProposalVersion, String requestId,
                          Boolean signedConfirmed, Instant signedAt, BigDecimal declaredPriceYuan, String evidenceNote, String reason) {
        @com.fasterxml.jackson.annotation.JsonAnySetter
        public void rejectExtra(String name, Object value) {
            throw new IllegalArgumentException("Unexpected collaboration correction field");
        }
    }

    public record ProposalView(UUID proposalId, long listingId, UUID signingId, String holdId, long baseRegistrationRevision,
                               long proposalVersion, Instant signedAt, BigDecimal declaredPriceYuan, Instant proposedAt, String status) {}
    private record Actor(long user, long broker, long company) {}
    private record State(long listing, UUID signing, long seller, long buyer, long sellerBroker, long buyerBroker,
                         long company, long listingVersion, String hold, long revision, String status, boolean bound,
                         boolean held, String returnEvent) {}
    private record Check(Actor actor, State state, SigningBrokerPair.Receipt grant) {}
    private record Proposal(UUID id, long version, byte[] hash, long signedAt, BigDecimal price, long proposedAt) {}
}
