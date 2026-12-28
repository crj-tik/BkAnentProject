package com.bkanent.listing.service;

import com.bkanent.common.authz.ListingCollaborationResubmissionDayStoreReceipt;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.SigningBrokerPair;
import com.bkanent.common.authz.SigningRegistrationQualification;
import com.bkanent.listing.authorization.ListingSigningBrokerPairClient;
import com.bkanent.listing.customer.ListingSigningIdentityClient;
import com.bkanent.common.rpc.ListingSigningCorrectionIdentityReceipt;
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
import java.util.HexFormat;
import java.util.UUID;

@Service
public class ListingSigningCollaborationCorrectionService {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ListingSigningRevisionJournal journal;
    private final ListingSigningCurrentVersionService versions;
    private final ListingSigningBrokerPairClient auth;
    private final ListingSigningIdentityClient identities;
    private final boolean enabled;
    private ListingCommissionTerms commissionTerms;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindListingCommissionTerms(ListingCommissionTerms value){commissionTerms=value;}

    public ListingSigningCollaborationCorrectionService(JdbcTemplate jdbc, PlatformTransactionManager tm,
            ListingSigningCurrentVersionService versions, ListingSigningBrokerPairClient auth, ListingSigningIdentityClient identities,
            @Value("${listing.signing-collaboration.enabled:false}") boolean enabled) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(tm);
        this.journal = new ListingSigningRevisionJournal(jdbc);
        this.versions = versions;
        this.auth = auth;
        this.identities = identities;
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
            if (latest != null) frozenHash(state, latest);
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
            return view(state, new Proposal(id, preceding + 1, hash, facts.signedMs(), facts.price(), now, facts.evidence(), reason));
        }));
    }

    public PrepareQualification prepareQualification(long listing, UUID collaboration) {
        requireOperation(SigningRegistrationQualification.PREPARE_CORRECTION);
        if (listing <= 0 || collaboration == null) throw invalid();
        var actor = actor();
        var signing = linkedSigning(listing, collaboration, actor);
        var check = checked(listing, signing, null, true, actor);
        return Objects.requireNonNull(tx.execute(status -> {
            lockAndRecheck(check, true);
            if (!signing.equals(linkedSigning(listing, collaboration, actor))) throw conflict();
            var state = check.state();
            var proposal = latest(state);
            // 只有退回和原主位已确认、且同锁内没有方案时，0 才代表首次准备。
            Long preceding = jdbc.queryForObject("""
                    SELECT MAX(proposal_version) FROM listing_signing_collaboration_correction
                    WHERE signing_id=? AND base_registration_revision=?
                    """, Long.class, signing.toString(), state.revision());
            // 同修订下存在但失去原绑定的更高版本属于状态冲突，不能当成 0 或跳回较旧方案。
            if (!Objects.equals(preceding, proposal == null ? null : proposal.version())) throw conflict();
            if (proposal != null) frozenHash(state, proposal);
            return new PrepareQualification(signing, state.revision(), proposal == null ? 0 : proposal.version());
        }));
    }

    public record PrepareQualification(UUID signingId, long registrationRevision, long expectedProposalVersion) {}

    public ProposalView read(long listing, UUID signing, UUID proposal, long expectedRevision) {
        requireOperation(SigningRegistrationQualification.READ_CORRECTION);
        var check = check(listing, signing, expectedRevision, false);
        return Objects.requireNonNull(tx.execute(status -> {
            lockAndRecheck(check, false);
            var latest = latest(check.state());
            if (latest == null || proposal != null && !proposal.equals(latest.id())) throw conflict();
            String digest = frozenHash(check.state(), latest);
            return view(check.state(), latest, confirmationsRecorded(check.state(), latest, digest)
                    ? "SIDE_CONFIRMATIONS_RECORDED" : "AWAITING_SIDE_CONFIRMATIONS");
        }));
    }

    public ConfirmationView confirm(long listing, UUID signing, UUID proposal, Confirm in) {
        if (in == null || !Boolean.TRUE.equals(in.confirmed()) || in.requestId() == null
                || !in.requestId().matches("[A-Za-z0-9._:-]{1,96}")) throw invalid();
        var scoped = checkConfirmation(listing, signing, proposal, in.expectedRegistrationRevision(), in.expectedProposalVersion());
        var proof = verifyCurrentParty(scoped);
        return Objects.requireNonNull(tx.execute(status -> {
            lockConfirmation(scoped);
            requireProof(scoped, proof);
            var previous = confirmationFor(scoped);
            if (previous != null) {
                // 同一请求只回本人仍有效的同一版；不覆盖既有核验或改变已登记条款。
                if (!previous.request().equals(in.requestId()) || !matches(scoped, previous, proof)) throw conflict();
                return confirmationView(scoped, previous.at());
            }
            long now = Instant.now().toEpochMilli();
            try {
                jdbc.update("""
                        INSERT INTO listing_signing_collaboration_correction_confirm
                        (proposal_id,side,actor_user_id,request_id,snapshot_hash,profile_id,attestation_id,identity_revision,confirmed_ms)
                        VALUES (?,?,?,?,?,?,?,?,?)
                        """, proposal.toString(), scoped.side(), scoped.check().actor().user(), in.requestId(), scoped.snapshotHash(),
                        proof.party().profileId(), proof.party().attestationId(), proof.party().identityRevision(), now);
            } catch (DuplicateKeyException concurrent) {
                throw conflict();
            }
            requireConfirmationOperations();
            scoped.check().grant().requireLive(Instant.now());
            requireProof(scoped, proof);
            return confirmationView(scoped, now);
        }));
    }

    public CorrectionReference discoverConfirmation(long listing, UUID collaboration) {
        requireConfirmationOperations();
        if (listing <= 0 || collaboration == null) throw invalid();
        var actor = actor();
        var signing = linkedSigning(listing, collaboration, actor);
        var check = checked(listing, signing, null, false, actor);
        var proposal = latest(check.state());
        if (proposal == null) throw conflict();
        var scoped = confirmationScope(check, proposal);
        var proof = verifyCurrentParty(scoped);
        return Objects.requireNonNull(tx.execute(status -> {
            lockConfirmation(scoped);
            // 同一锁下重核原关联，不可拿其他协作或主位的方案引用。
            if (!signing.equals(linkedSigning(listing, collaboration, actor))) throw conflict();
            requireProof(scoped, proof);
            return new CorrectionReference(signing, proposal.id(), check.state().revision(), proposal.version(), scoped.side());
        }));
    }

    private ListingHrCollaborationBuyer hrBuyer;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindHrCollaborationBuyer(ListingHrCollaborationBuyer candidate){hrBuyer=candidate;}

    private UUID linkedSigning(long listing, UUID collaboration, Actor actor) {
        var matches = jdbc.query("""
                SELECT l.signing_id FROM listing_signing_collaboration_registration l
                JOIN listing_signing_collaboration c ON c.collaboration_id=l.collaboration_id
                WHERE c.collaboration_id=? AND c.listing_id=? AND c.company_id=?
                  AND ((c.seller_user_id=? AND c.seller_broker_id=?) OR (c.buyer_user_id=? AND c.buyer_broker_id=?))
                """, (r, n) -> UUID.fromString(r.getString(1)), collaboration.toString(), listing, actor.company(),
                actor.user(), actor.broker(), actor.user(), actor.broker());
        if (matches.size() != 1) throw denied();
        // 尚未接入退回后的逐方新确认，禁止拿旧买方读回或续办新买方实际参与的单。
        if(hrBuyer!=null&&hrBuyer.bindingExists(listing,matches.get(0).toString()))throw denied();
        return matches.get(0);
    }

    public record CorrectionReference(UUID signingId, UUID proposalId, long baseRegistrationRevision,
                                      long proposalVersion, String side) {}

    public ConfirmationView readConfirmation(long listing, UUID signing, UUID proposal, long baseRevision, long proposalVersion) {
        var scoped = checkConfirmation(listing, signing, proposal, baseRevision, proposalVersion);
        var previous = confirmationFor(scoped);
        var proof = previous == null ? null : verifyCurrentParty(scoped);
        return Objects.requireNonNull(tx.execute(status -> {
            lockConfirmation(scoped);
            if (!Objects.equals(previous, confirmationFor(scoped))) throw conflict();
            if (previous != null) {
                requireProof(scoped, proof);
                if (!matches(scoped, previous, proof)) throw conflict();
            }
            return confirmationView(scoped, previous == null ? null : previous.at());
        }));
    }

    private ListingCollaborationResubmissionDayStoreProvenance resubmissionDayStore;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setCollaborationResubmissionDayStore(ListingCollaborationResubmissionDayStoreProvenance source) {
        this.resubmissionDayStore = source;
    }

    private ReturnedSigning exactReturnForDayStore(long listing, UUID signing, String hold, long expected, Actor actor) {
        if (expected <= 1) throw conflict();
        var rows = jdbc.query("""
                SELECT link.collaboration_id,b.event_id,b.request_hash,
                    CASE WHEN b.revision_after=2 THEN d.listing_version ELSE p.listing_version END,
                    CASE WHEN b.revision_after=2 THEN r.request_hash ELSE p.request_hash END
                FROM listing_signing_registration r
                JOIN listing_signing_collaboration_registration link ON link.signing_id=r.signing_id
                JOIN listing_signing_draft d ON d.draft_id=r.draft_id AND d.listing_id=?
                    AND d.actor_user_id=r.actor_user_id AND d.broker_id=?
                JOIN listing_signing_primary_hold h ON h.listing_id=d.listing_id AND h.signing_id=r.signing_id
                    AND h.hold_id=r.initial_hold_id
                JOIN listing_signing_revision b ON b.signing_id=r.signing_id AND b.listing_id=d.listing_id
                    AND b.hold_id=h.hold_id AND b.revision_after=r.registration_revision AND b.action='RETURN'
                    AND b.actor_user_id<>r.actor_user_id
                LEFT JOIN listing_signing_revision p ON p.signing_id=r.signing_id AND p.listing_id=d.listing_id
                    AND p.hold_id=h.hold_id AND p.revision_after=b.revision_after-1 AND p.action='RESUBMIT'
                    AND p.actor_user_id=r.actor_user_id AND p.recorded_ms<=b.recorded_ms
                WHERE r.signing_id=? AND h.hold_id=? AND r.registration_revision=? AND r.status='CORRECTION_REQUIRED'
                    AND r.actor_user_id=? AND r.registered_company_id=? AND b.recorded_ms>=r.registered_ms
                    AND (b.revision_after=2 OR (p.event_id IS NOT NULL AND p.listing_version IS NOT NULL))
                    AND NOT EXISTS (SELECT 1 FROM listing_signing_approval a WHERE a.signing_id=r.signing_id)
                    AND NOT EXISTS (SELECT 1 FROM listing_signing_cancellation c WHERE c.signing_id=r.signing_id)
                """, (rs, index) -> new ReturnedSigning(UUID.fromString(rs.getString(1)), UUID.fromString(rs.getString(2)),
                HexFormat.of().formatHex(rs.getBytes(3)), rs.getLong(4), HexFormat.of().formatHex(rs.getBytes(5))),
                listing, actor.broker(), signing.toString(), hold, expected, actor.user(), actor.company());
        if (rows.size() != 1) throw conflict();
        return rows.get(0);
    }

    private record ReturnedSigning(UUID collaboration, UUID returnId, String returnDigest, long priorListingVersion, String priorDigest) {}

    private record DayPreview(ListingSigningRegistrationService.RevisionReceipt replay, ReturnedSigning returned) {}

    private static String confirmationDigest(ResubmitScope scope) {
        // 同方案的两份确认各自绑定本人、客户核验版本及请求，不把买方门店当卖方事实。
        return com.bkanent.common.authz.AuthzCanonicalHash.bodyHash(
                String.join("\n", Long.toString(scope.state().seller()), scope.seller().request(), scope.seller().snapshotHash(),
                        Long.toString(scope.seller().profile()), scope.seller().attestation(), Long.toString(scope.seller().identityRevision()),
                        Long.toString(scope.seller().at()), Long.toString(scope.state().buyer()), scope.buyer().request(),
                        scope.buyer().snapshotHash(), Long.toString(scope.buyer().profile()), scope.buyer().attestation(),
                        Long.toString(scope.buyer().identityRevision()), Long.toString(scope.buyer().at()))
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    public ListingSigningRegistrationService.RevisionReceipt resubmit(long listing, UUID signing, UUID id, Resubmit in) {
        requireResubmitOperations();
        if (listing <= 0 || signing == null || id == null || in == null || in.expectedRegistrationRevision() == null
                || in.expectedRegistrationRevision() <= 0 || in.expectedRegistrationRevision() == Long.MAX_VALUE
                || in.expectedProposalVersion() == null || in.expectedProposalVersion() <= 0
                || !Boolean.TRUE.equals(in.submitConfirmed()) || in.requestId() == null
                || !in.requestId().matches("[A-Za-z0-9._:-]{1,96}")) throw invalid();
        var actor = actor();
        var before = resubmitScope(listing, signing, id, actor, in.expectedRegistrationRevision(), in.expectedProposalVersion());
        var state = before.state();
        var buyer = before.buyer();
        var seller = before.seller();
        var proposal = before.proposal();
        var proof = verifyResubmit(before, id, in.expectedRegistrationRevision());
        byte[] hash = ListingSigningRevisionJournal.hash("COLLAB_RESUBMIT", listing, signing, UUID.fromString(state.hold()),
                in.expectedRegistrationRevision(), HexFormat.of().parseHex(before.digest()), id.toString());

        var source = resubmissionDayStore;
        var event = UUID.randomUUID();
        ReturnedSigning returned = null;
        ListingCollaborationResubmissionDayStoreReceipt.Target target = null;
        ListingCollaborationResubmissionDayStoreProvenance.Prepared prepared = null;
        if (source != null) {
            var preview = Objects.requireNonNull(tx.execute(status -> {
                versions.lockListing(listing);
                requireResubmitOperations();
                var current = resubmitScope(listing, signing, id, actor, in.expectedRegistrationRevision(), in.expectedProposalVersion());
                if (!sameFacts(before, current)) throw conflict();
                requireResubmitProof(current.state(), proof.grant().receipt(), proof.expiresAt());
                var past = journal.replay(actor.user(), ListingSigningRevisionJournal.RESUBMIT, in.requestId(), hash);
                if (past != null) {
                    requireReplayCurrent(current, past);
                    return new DayPreview(past, null);
                }
                requireCurrent(current.state(), in.expectedRegistrationRevision());
                return new DayPreview(null, exactReturnForDayStore(listing, signing, state.hold(), in.expectedRegistrationRevision(), actor));
            }));
            if (preview.replay() != null) return preview.replay();
            returned = preview.returned();
            if (!returned.returnId().toString().equals(state.returnEvent())) throw conflict();
            target = new ListingCollaborationResubmissionDayStoreReceipt.Target(listing, state.listingVersion(), signing,
                    UUID.fromString(state.hold()), event, in.expectedRegistrationRevision() + 1,
                    returned.collaboration(), id, proposal.version(), before.digest(), returned.returnId(),
                    in.expectedRegistrationRevision(), returned.returnDigest(), in.expectedRegistrationRevision() - 1,
                    returned.priorListingVersion(), returned.priorDigest(), HexFormat.of().formatHex(hash), confirmationDigest(before));
            prepared = source.prepare(target);
        }
        var frozenReturn = returned;
        var frozenTarget = target;
        var dayProof = prepared;
        return Objects.requireNonNull(tx.execute(status -> {
            // 同一房源锁与专项退回、审核、取消串行；等锁后重读本版和两份确认。
            versions.lockListing(listing);
            requireResubmitOperations();
            var current = resubmitScope(listing, signing, id, actor, in.expectedRegistrationRevision(), in.expectedProposalVersion());
            if (!sameFacts(before, current)) throw conflict();
            requireResubmitProof(current.state(), proof.grant().receipt(), proof.expiresAt());
            var existing = journal.replay(actor.user(), ListingSigningRevisionJournal.RESUBMIT, in.requestId(), hash);
            if (existing != null) {
                // 仅当前待审版本可重试读取；旧请求不能恢复已取消、再退回或已获批的登记。
                requireReplayCurrent(current, existing);
                return existing;
            }
            requireCurrent(current.state(), in.expectedRegistrationRevision());
            if (dayProof != null && !frozenReturn.equals(exactReturnForDayStore(listing, signing, state.hold(),
                    in.expectedRegistrationRevision(), actor))) throw conflict();
            var facts = new ListingSigningRevisionJournal.Facts(proposal.signedAt(), proposal.price(), proposal.evidence(),
                    state.listingVersion(), buyer.attestation(), buyer.identityRevision(), seller.attestation(), seller.identityRevision());
            // 不重建主位或初次申报；修订和流水任一失败则整笔回滚。
            journal.advance(listing, signing.toString(), state.hold(), in.expectedRegistrationRevision(),
                    ListingSigningRevisionJournal.CORRECTION, ListingSigningRevisionJournal.PENDING);
            var result = journal.append(listing, signing.toString(), state.hold(), actor.user(), ListingSigningRevisionJournal.RESUBMIT,
                    in.requestId(), hash, proposal.reason(), in.expectedRegistrationRevision(), facts, event.toString());
            if (dayProof != null) source.recordInRevision(dayProof, frozenTarget, actor.user(), actor.broker(), actor.company(), in.requestId());
            boolean commissionRevised=commissionTerms!=null&&commissionTerms.recordCorrection(listing,signing.toString(),state.hold(),
                    result.registrationRevision(),proposal.price(),hash,result.recordedAt().toEpochMilli());
            emitSales(com.bkanent.common.sales.SalesBusinessEvent.Kind.SIGNING_CORRECTED,signing.toString(),result.eventId(),result.recordedAt().toEpochMilli());
            requireResubmitOperations();
            requireResubmitProof(current.state(), proof.grant().receipt(), proof.expiresAt());
            if(commissionRevised&&dayProof!=null)source.requireCurrent(dayProof,frozenTarget);
            return result;
        }));
    }

    private static void requireReplayCurrent(ResubmitScope current, ListingSigningRegistrationService.RevisionReceipt existing) {
        if (!ListingSigningRevisionJournal.PENDING.equals(current.state().status())
                || existing.registrationRevision() != current.state().revision()) throw conflict();
    }

    public ResubmitQualification resubmitQualification(long listing, UUID signing, UUID id, long base, long version) {
        requireResubmitOperations();
        if (listing <= 0 || signing == null || id == null || base <= 0 || base == Long.MAX_VALUE || version <= 0) throw invalid();
        var actor = actor();
        var before = resubmitScope(listing, signing, id, actor, base, version);
        // 只核查可发起的新重提，不能把已重提的原键恢复资格当成新写入许可。
        requireCurrent(before.state(), base);
        var proof = verifyResubmit(before, id, base);
        return Objects.requireNonNull(tx.execute(status -> {
            versions.lockListing(listing);
            requireResubmitOperations();
            var current = resubmitScope(listing, signing, id, actor, base, version);
            requireCurrent(current.state(), base);
            if (!sameFacts(before, current)) throw conflict();
            requireResubmitProof(current.state(), proof.grant().receipt(), proof.expiresAt());
            return new ResubmitQualification(true);
        }));
    }

    public record ResubmitQualification(boolean canResubmit) {}

    private record ResubmitProof(SigningRegistrationQualification.Grant grant, long expiresAt) {}

    private ResubmitProof verifyResubmit(ResubmitScope scope, UUID id, long base) {
        var state = scope.state();
        var verification = new SigningRegistrationQualification.CorrectionRequest(state.listing(), state.listingVersion(),
                state.signing().toString(), state.hold(), base, state.returnEvent(), id.toString(),
                scope.proposal().version(), scope.digest(), state.buyer(), party(scope.seller()), party(scope.buyer()));
        var grant = auth.checkCorrection(verification);
        requireGrant(state, grant.receipt());
        return new ResubmitProof(grant, identities.verifyCorrectionQualification(verification, grant));
    }

    private ResubmitScope resubmitScope(long listing, UUID signing, UUID id, Actor actor, long base, long version) {
        var state = state(listing, signing, actor, true, base);
        if (!state.bound() || !state.held() || state.returnEvent() == null
                || !(state.revision() == base && ListingSigningRevisionJournal.CORRECTION.equals(state.status())
                || state.revision() == base + 1 && ListingSigningRevisionJournal.PENDING.equals(state.status()))) throw conflict();
        var proposal = latest(state, base);
        if (proposal == null || !proposal.id().equals(id) || proposal.version() != version) throw conflict();
        String digest = frozenHash(state, proposal, base);
        var seller = confirmationFor(id, "SELLER", state.seller());
        var buyer = confirmationFor(id, "BUYER", state.buyer());
        if (!sameConfirmedParty(seller, digest, state.sellerProfile()) || !sameConfirmedParty(buyer, digest, state.buyerProfile())) {
            throw conflict();
        }
        return new ResubmitScope(state, proposal, digest, seller, buyer);
    }

    private static boolean sameFacts(ResubmitScope before, ResubmitScope after) {
        // 并发同请求可从待补正变为待审；仅修订和状态由流水重放分支判定。
        var s = before.state();
        var t = after.state();
        return s.seller() == t.seller() && s.buyer() == t.buyer() && s.sellerBroker() == t.sellerBroker()
                && s.buyerBroker() == t.buyerBroker() && s.company() == t.company() && s.listingVersion() == t.listingVersion()
                && s.hold().equals(t.hold()) && s.returnEvent().equals(t.returnEvent())
                && before.digest().equals(after.digest()) && before.seller().equals(after.seller()) && before.buyer().equals(after.buyer());
    }

    private static boolean sameConfirmedParty(Confirmed c, String digest, long profile) {
        return c != null && c.profile() == profile && digest.equals(c.snapshotHash());
    }

    private static SigningRegistrationQualification.PartyFact party(Confirmed c) {
        return new SigningRegistrationQualification.PartyFact(c.profile(), c.attestation(), c.identityRevision());
    }

    private void requireResubmitOperations() {
        for (String op : SigningRegistrationQualification.CORRECTION_SELLER_OPERATIONS) requireOperation(op);
    }

    private static void requireResubmitProof(State state, SigningBrokerPair.Receipt receipt, long expiresAt) {
        requireGrant(state, receipt);
        if (expiresAt <= Instant.now().getEpochSecond()) throw new AuthzException(AuthzErrorCode.EXPIRED);
    }

    private ConfirmationScope checkConfirmation(long listing, UUID signing, UUID id, Long baseRevision, Long proposalVersion) {
        requireConfirmationOperations();
        if (id == null || proposalVersion == null || proposalVersion <= 0) throw invalid();
        var check = check(listing, signing, baseRevision, false);
        var proposal = latest(check.state());
        if (proposal == null || !proposal.id().equals(id) || proposal.version() != proposalVersion) throw conflict();
        return confirmationScope(check, proposal);
    }

    private static ConfirmationScope confirmationScope(Check check, Proposal proposal) {
        boolean seller = check.state().seller() == check.actor().user();
        return new ConfirmationScope(check, proposal, frozenHash(check.state(), proposal),
                seller ? "SELLER" : "BUYER", seller ? check.state().sellerProfile() : check.state().buyerProfile());
    }

    private void lockConfirmation(ConfirmationScope scoped) {
        lockAndRecheck(scoped.check(), false);
        requireConfirmationOperations();
        var latest = latest(scoped.check().state());
        if (latest == null || !latest.id().equals(scoped.proposal().id()) || latest.version() != scoped.proposal().version()
                || !frozenHash(scoped.check().state(), latest).equals(scoped.snapshotHash())) throw conflict();
    }

    private ListingSigningCorrectionIdentityReceipt verifyCurrentParty(ConfirmationScope scoped) {
        var state = scoped.check().state();
        // 只把从原登记取出的本人档案用于本次新核验，不向 Customer 或客户端提交对侧档案。
        return identities.verifyCorrection(state.listing(), state.listingVersion(), state.signing(), state.revision(),
                scoped.proposal().id(), scoped.proposal().version(), scoped.snapshotHash(), scoped.side().equals("SELLER"), scoped.profile());
    }

    private void requireConfirmationOperations() {
        requireOperation(SigningRegistrationQualification.READ_CORRECTION);
        requireOperation(SigningRegistrationQualification.CONFIRM_CORRECTION);
        requireOperation(SigningRegistrationQualification.IDENTITY);
    }

    private static void requireProof(ConfirmationScope scoped, ListingSigningCorrectionIdentityReceipt proof) {
        if (proof == null || proof.party() == null || proof.party().profileId() != scoped.profile()) throw conflict();
        if (Instant.now().getEpochSecond() >= proof.expiresAtEpochSecond()) throw new AuthzException(AuthzErrorCode.EXPIRED);
    }

    private static boolean matches(ConfirmationScope scoped, Confirmed stored, ListingSigningCorrectionIdentityReceipt proof) {
        return stored.snapshotHash().equals(scoped.snapshotHash()) && stored.profile() == proof.party().profileId()
                && stored.attestation().equals(proof.party().attestationId()) && stored.identityRevision() == proof.party().identityRevision();
    }

    private Confirmed confirmationFor(ConfirmationScope scoped) {
        return confirmationFor(scoped.proposal().id(), scoped.side(), scoped.check().actor().user());
    }

    private Confirmed confirmationFor(UUID proposal, String side, long actor) {
        var rows = jdbc.query("""
                SELECT request_id,snapshot_hash,profile_id,attestation_id,identity_revision,confirmed_ms
                FROM listing_signing_collaboration_correction_confirm WHERE proposal_id=? AND side=? AND actor_user_id=?
                """, (r, n) -> new Confirmed(r.getString(1), r.getString(2), r.getLong(3), r.getString(4), r.getLong(5), r.getLong(6)),
                proposal.toString(), side, actor);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static ConfirmationView confirmationView(ConfirmationScope scoped, Long at) {
        var s = scoped.check().state();
        return new ConfirmationView(scoped.proposal().id(), s.signing(), s.hold(), s.revision(), scoped.proposal().version(),
                scoped.side(), at == null ? null : Instant.ofEpochMilli(at),
                at == null ? "AWAITING_OWN_CONFIRMATION" : "SIDE_CONFIRMED");
    }

    private static String frozenHash(State state, Proposal proposal) {
        return frozenHash(state, proposal, state.revision());
    }

    private static String frozenHash(State state, Proposal proposal, long baseRevision) {
        // 重建冻结摘要；换页读到不同条款或旧摘要被错误沿用时，不生成确认。
        var normalized = ListingSigningRegistrationService.declarationFor(new ListingSigningRegistrationService.Submission(
                "internal-proof", true, Instant.ofEpochMilli(proposal.signedAt()), proposal.price(), proposal.evidence()),
                "listing-signing-collaboration-correction:v1",
                state.signing() + "\n" + baseRevision + "\n" + (proposal.version()-1));
        byte[] expected = ListingSigningRevisionJournal.hash("COLLAB_PROPOSE", state.listing(), state.signing(),
                UUID.fromString(state.hold()), baseRevision, normalized.hash(), proposal.reason());
        if (!MessageDigest.isEqual(expected, proposal.hash())) throw conflict();
        return HexFormat.of().formatHex(expected);
    }

    private Check check(long listing, UUID signing, Long revision, boolean write) {
        if (listing <= 0 || signing == null || revision == null || revision <= 0) throw invalid();
        return checked(listing, signing, revision, write, actor());
    }

    private Check checked(long listing, UUID signing, Long revision, boolean write, Actor actor) {
        var state = state(listing, signing, actor, write);
        requireCurrent(state, revision == null ? state.revision() : revision);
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
        return state(listing, signing, actor, sellerOnly, null);
    }

    private State state(long listing, UUID signing, Actor actor, boolean sellerOnly, Long returnRevision) {
        // 参与人、签名公司和本笔匹配后才判状态；知道编号不等于获得旁观权。
        var rows = jdbc.query("""
                SELECT c.seller_user_id,c.buyer_user_id,c.seller_broker_id,c.buyer_broker_id,c.company_id,c.listing_version,
                       r.initial_hold_id,r.registration_revision,r.status,
                       (l.owner_user_id=c.seller_user_id AND l.owner_customer_id=c.seller_profile_id
                         AND l.version=c.listing_version AND l.deleted=0 AND l.status='ON_SALE') AS bound,
                       EXISTS(SELECT 1 FROM listing_signing_primary_hold h WHERE h.listing_id=l.id
                         AND h.signing_id=r.signing_id AND h.hold_id=r.initial_hold_id) AS held,
                       (SELECT j.event_id FROM listing_signing_revision j WHERE j.signing_id=r.signing_id
                         AND j.revision_after=COALESCE(?,r.registration_revision) AND j.listing_id=l.id
                         AND j.hold_id=r.initial_hold_id AND j.action='RETURN') AS return_event, d.buyer_profile_id,d.seller_profile_id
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
                r.getLong(6), r.getString(7), r.getLong(8), r.getString(9), r.getBoolean(10), r.getBoolean(11), r.getString(12), r.getLong(13), r.getLong(14)),
                returnRevision, listing, signing.toString(), actor.company(), actor.user(), actor.broker(), sellerOnly ? 0 : 1, actor.user(), actor.broker());
        if (rows.size() != 1) throw denied();
        if(hrBuyer!=null&&hrBuyer.bindingExists(listing,signing.toString()))throw denied();
        return rows.get(0);
    }

    private Proposal latest(State state) {
        return latest(state, state.revision());
    }

    private Proposal latest(State state, long baseRevision) {
        return proposal("""
                WHERE signing_id=? AND hold_id=? AND base_registration_revision=? AND return_event_id=?
                ORDER BY proposal_version DESC LIMIT 1
                """, state.signing().toString(), state.hold(), baseRevision, state.returnEvent());
    }

    private Proposal byRequest(long actor, String request) {
        return proposal("WHERE actor_user_id=? AND request_id=?", actor, request);
    }

    private Proposal proposal(String where, Object... args) {
        var rows = jdbc.query("""
                SELECT proposal_id,proposal_version,request_hash,signed_at_ms,declared_price_yuan,proposed_ms,declared_evidence,reason
                FROM listing_signing_collaboration_correction
                """ + where, (r, n) -> new Proposal(UUID.fromString(r.getString(1)), r.getLong(2), r.getBytes(3),
                r.getLong(4), r.getBigDecimal(5), r.getLong(6), r.getString(7), r.getString(8)), args);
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

    private boolean confirmationsRecorded(State state, Proposal proposal, String digest) {
        // 汇总仅表示本版两侧已有记录，不意味着两份身份证明在提交时仍有效。
        var count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM listing_signing_collaboration_correction_confirm
                WHERE proposal_id=? AND snapshot_hash=? AND ((side='BUYER' AND actor_user_id=? AND profile_id=?)
                  OR (side='SELLER' AND actor_user_id=? AND profile_id=?))
                """, Integer.class, proposal.id().toString(), digest, state.buyer(), state.buyerProfile(),
                state.seller(), state.sellerProfile());
        return Integer.valueOf(2).equals(count);
    }

    private static ProposalView view(State state, Proposal proposal) {
        return view(state, proposal, "AWAITING_SIDE_CONFIRMATIONS");
    }

    private static ProposalView view(State state, Proposal proposal, String status) {
        // 对双方只开放共同条款，不回证据附注、核验信息或对方档案。
        return new ProposalView(proposal.id(), state.listing(), state.signing(), state.hold(), state.revision(), proposal.version(),
                Instant.ofEpochMilli(proposal.signedAt()), proposal.price(), Instant.ofEpochMilli(proposal.proposedAt()), status);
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
                         boolean held, String returnEvent, long buyerProfile, long sellerProfile) {}
    private record Check(Actor actor, State state, SigningBrokerPair.Receipt grant) {}
    public record Confirm(Long expectedRegistrationRevision, Long expectedProposalVersion, Boolean confirmed, String requestId) {
        @com.fasterxml.jackson.annotation.JsonAnySetter
        public void rejectExtra(String name, Object value) {
            throw new IllegalArgumentException("Unexpected correction confirmation field");
        }
    }
    public record ConfirmationView(UUID proposalId, UUID signingId, String holdId, long baseRegistrationRevision,
                                   long proposalVersion, String side, Instant confirmedAt, String status) {}
    public record Resubmit(Long expectedRegistrationRevision, Long expectedProposalVersion, Boolean submitConfirmed, String requestId) {
        @com.fasterxml.jackson.annotation.JsonAnySetter
        public void rejectExtra(String name, Object value) {
            throw new IllegalArgumentException("Unexpected correction resubmit field");
        }
    }
    private record ResubmitScope(State state, Proposal proposal, String digest, Confirmed seller, Confirmed buyer) {}
    private record ConfirmationScope(Check check, Proposal proposal, String snapshotHash, String side, long profile) {}
    private record Confirmed(String request, String snapshotHash, long profile, String attestation, long identityRevision, long at) {}
    private record Proposal(UUID id, long version, byte[] hash, long signedAt, BigDecimal price, long proposedAt,
                            String evidence, String reason) {}
    private ListingSalesEventOutbox salesEvents;
    @org.springframework.beans.factory.annotation.Autowired
    void bindSalesEvents(ListingSalesEventOutbox value){salesEvents=value;}
    private void emitSales(com.bkanent.common.sales.SalesBusinessEvent.Kind kind,String signing,String fact,long recorded){
        if(salesEvents!=null)salesEvents.append(kind,signing,fact,recorded);
    }
}
