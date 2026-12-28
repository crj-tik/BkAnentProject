package com.bkanent.listing.service;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.ListingTransferFirstDayStoreReceipt;
import com.bkanent.common.authz.ListingTransferCorrectionDayStoreReceipt;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

@Service
public class ListingTransferEvidenceService {
    public static final String OPERATION = "listing.transfer.evidence.write.own";
    private static final String SUBMITTED = "SUBMITTED";
    private static final long MAX_EVIDENCE_MS = Instant.parse("9999-12-31T23:59:59Z").toEpochMilli();
    private final JdbcTemplate jdbc;
    private ListingHrScopeAdmission hrIntake;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindHrScopeAdmission(ListingHrScopeAdmission candidate){hrIntake=candidate;}
    private ListingHrUnsignedSigning hrUnsigned;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindHrUnsignedSigning(ListingHrUnsignedSigning actual){hrUnsigned=actual;}
    private ListingHrReturnedTransfer hrReturned;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindHrReturnedTransfer(ListingHrReturnedTransfer actual) { hrReturned=actual; }
    private final TransactionTemplate transaction;
    private final ListingSigningCurrentVersionService versions;
    private final ListingTransferAttachments attachments;

    private ListingTransferFirstDayStoreProvenance firstDayStore;
    private ListingTransferCorrectionDayStoreProvenance correctionDayStore;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setTransferCorrectionDayStore(ListingTransferCorrectionDayStoreProvenance source) { this.correctionDayStore = source; }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setTransferFirstDayStore(ListingTransferFirstDayStoreProvenance source) { this.firstDayStore = source; }

    public ListingTransferEvidenceService(JdbcTemplate jdbc, PlatformTransactionManager tx,
                                          ListingSigningCurrentVersionService versions) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(tx);
        this.versions = versions;
        this.attachments = new ListingTransferAttachments(jdbc);
    }

    public Receipt submit(long listing, UUID signing, Submission in) {
        return submit(listing, signing, in, false);
    }

    public Receipt correctReturned(long listing, UUID signing, Submission in) {
        return submit(listing, signing, in, true);
    }

    private Receipt submit(long listing, UUID signing, Submission in, boolean exactReturn) {
        AuthzRequestScope.requireOperation(OPERATION);
        if (listing <= 0 || signing == null || in == null || in.approvalId() == null || in.holdId() == null
                || in.expectedRegistrationRevision() == null || in.expectedRegistrationRevision() <= 0
                || in.expectedEvidenceRevision() == null || in.expectedEvidenceRevision() < 0
                || in.expectedEvidenceRevision() == Long.MAX_VALUE
                || exactReturn != (in.expectedReturnId() != null)
                || exactReturn && in.expectedEvidenceRevision() == 0
                || in.reportedTransferredAt() == null
                || !in.reportedTransferredAt().isAfter(Instant.EPOCH)
                || in.reportedTransferredAt().isAfter(Instant.ofEpochMilli(MAX_EVIDENCE_MS))
                || in.reportedTransferredAt().getNano() % 1_000_000 != 0
                || in.requestId() == null || !in.requestId().matches("[A-Za-z0-9._:-]{1,96}")
                || in.evidenceNote() != null && in.evidenceNote().length() > 1200
                || (in.evidenceNote() == null || in.evidenceNote().isBlank()) && (in.attachmentIds()==null || in.attachmentIds().isEmpty())
                || in.revisionReason() != null && in.revisionReason().length() > 600
                || in.expectedEvidenceRevision() > 0 && (in.revisionReason() == null || in.revisionReason().isBlank())) {
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }
        String id = signing.toString();
        String approval = in.approvalId().toString();
        String hold = in.holdId().toString();
        String note = in.evidenceNote()==null ? "" : in.evidenceNote().strip();
        String reason = in.revisionReason() == null ? "" : in.revisionReason().strip();
        long transferMs = in.reportedTransferredAt().toEpochMilli();
        // Fixed-width hash of each free-text field prevents boundary ambiguity without returning submitted text.
        String baseMaterial=materialDigest(listing,id,approval,hold,in.expectedRegistrationRevision(),transferMs,note,reason,List.of());
        // 先核本人及同笔完整原件，以确定摘要；远程历史门店取票后再在锁内复核。
        List<ListingTransferAttachments.Metadata> manifest = in.attachmentIds()==null || in.attachmentIds().isEmpty() ? List.of()
                : Objects.requireNonNull(transaction.execute(tx -> {
                    var actor=requireOwnRegistration(listing,id,in.expectedReturnId(),false);
                    return attachments.manifest(listing,id,actor.actor(),actor.broker(),in.attachmentIds());
                }));
        String material=manifest.isEmpty()?baseMaterial:digest(baseMaterial+"\n"+ListingTransferAttachments.digest(manifest));
        // 旧主动补件继续使用原摘要；按退回补正的原键还绑定确切退回决定。
        String hashInput = "listing-transfer-submit:v1\n" + in.expectedEvidenceRevision() + "\n" + material;
        if (in.expectedReturnId() != null) hashInput += "\nreturned:" + in.expectedReturnId();
        byte[] requestHash = bytes(digest(hashInput));
        var source = !exactReturn && in.expectedEvidenceRevision() == 0 ? firstDayStore : null;
        var submission = UUID.randomUUID();
        var target = source == null ? null : new ListingTransferFirstDayStoreReceipt.Target(listing, signing,
                in.approvalId(), in.holdId(), in.expectedRegistrationRevision(), submission, 1, material);
        ListingTransferFirstDayStoreProvenance.Prepared prepared = null;
        if (target != null) {
            // 先在原权威锁内检查旧键和当前确切前序；远程取票不得占 Listing 写锁。
            var replay = transaction.execute(tx -> {
                var locked = requireOwnRegistration(listing, id,in.expectedReturnId(),false);
                var binding = approvedInProgress(listing, id);
                requireBinding(binding, approval, hold, in.expectedRegistrationRevision());
                var previous = originalReceipt(locked.actor(), in.requestId(), requestHash);
                if (previous != null) return previous;
                trustedCompany(listing, id);
                if (completed(listing, id) || latestRevision(listing, id) != 0) throw conflict();
                return null;
            });
            if (replay != null) return replay;
            prepared = source.prepare(target);
        }
        var correctionSource = exactReturn ? correctionDayStore : null;
        ListingTransferCorrectionDayStoreReceipt.Target correctionTarget = null;
        ListingTransferCorrectionDayStoreProvenance.Prepared correctionPrepared = null;
        if (correctionSource != null) {
            var preview = Objects.requireNonNull(transaction.execute(tx -> {
                var locked = requireOwnRegistration(listing, id,in.expectedReturnId(),false);
                var binding = approvedInProgress(listing, id);
                requireBinding(binding, approval, hold, in.expectedRegistrationRevision());
                var previous = originalReceipt(locked.actor(), in.requestId(), requestHash);
                if (previous != null) return new CorrectionPreview(previous, null);
                trustedCompany(listing, id);
                if (completed(listing, id) || latestRevision(listing, id) != in.expectedEvidenceRevision()) throw conflict();
                var previousMaterial = requireCurrentReturn(listing, id, binding, in.expectedEvidenceRevision(), in.expectedReturnId());
                requirePriorMaterial(locked,binding,in.expectedReturnId(),in.expectedEvidenceRevision(),previousMaterial);
                return new CorrectionPreview(null, previousMaterial);
            }));
            if (preview.replay() != null) return preview.replay();
            correctionTarget = new ListingTransferCorrectionDayStoreReceipt.Target(listing, signing,
                    in.approvalId(), in.holdId(), in.expectedRegistrationRevision(), submission,
                    in.expectedEvidenceRevision() + 1, material, in.expectedReturnId(),
                    UUID.fromString(preview.returned().submission()), in.expectedEvidenceRevision(), preview.returned().digest());
            // 只对正式退回的当前材料取独立凭据；不把首次、主动补件或审核员当本次经办。
            correctionPrepared = correctionSource.prepare(correctionTarget);
        }
        var correctionProof = correctionPrepared;
        var finalCorrectionTarget = correctionTarget;
        var proof = prepared;
        return Objects.requireNonNull(transaction.execute(tx -> {
            var scope=hrIntake==null?null:hrIntake.original(AuthzRequestScope.actorId());
            if(scope!=null)hrIntake.locks(scope.actor());
            var locked = requireOwnRegistration(listing, id,in.expectedReturnId(),false);
            var binding = approvedInProgress(listing, id);
            requireBinding(binding, approval, hold, in.expectedRegistrationRevision());
            var previous = originalReceipt(locked.actor(), in.requestId(), requestHash);
            if (previous != null) return previous;
            Long company = proof == null && correctionProof == null ? null : trustedCompany(listing, id);
            if (locked.handoff()!=null && (correctionProof==null || in.expectedReturnId()==null)) throw denied();
            if (completed(listing, id)) throw conflict();
            long now = System.currentTimeMillis();
            if (transferMs < binding.signedMs() || transferMs > now) throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
            if (in.expectedEvidenceRevision() != latestRevision(listing, id)) throw conflict();
            if (in.expectedReturnId() != null) {
                // 已锁房源，并核过最新材料版；显式补正不可借其他材料、主位或审批的退回。
                var previousMaterial = requireCurrentReturn(listing, id, binding, in.expectedEvidenceRevision(), in.expectedReturnId());
                if (finalCorrectionTarget != null) {
                    requirePriorMaterial(locked,binding,in.expectedReturnId(),in.expectedEvidenceRevision(),previousMaterial);
                    if (!previousMaterial.submission().equals(finalCorrectionTarget.returnedSubmission().toString())
                            || !previousMaterial.digest().equals(finalCorrectionTarget.returnedMaterialDigest())) throw conflict();
                }
            }
            if(scope!=null)hrIntake.allowCreation(scope);
            var receipt = new Receipt(submission.toString(), listing, id, approval, hold, in.expectedEvidenceRevision() + 1,
                    Instant.ofEpochMilli(now), SUBMITTED);
            try {
                jdbc.update("""
                        INSERT INTO listing_transfer_submission(submission_id,listing_id,signing_id,approval_id,hold_id,
                          signing_revision,evidence_revision,actor_user_id,broker_id,request_id,request_hash,content_digest,
                          reported_transfer_ms,evidence_note,revision_reason,submitted_ms)
                        VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                        """, receipt.submissionId(), listing, id, approval, hold, binding.revision(), receipt.evidenceRevision(),
                        locked.actor(), locked.broker(), in.requestId(), requestHash, bytes(material), transferMs, note, reason, now);
            } catch (DuplicateKeyException race) {
                throw conflict();
            }
            if(!manifest.equals(attachments.manifest(listing,id,locked.actor(),locked.broker(),in.attachmentIds())))throw conflict();
            attachments.bind(receipt.submissionId(),manifest);
            if (proof != null) source.recordInSubmission(proof, target, locked.actor(), locked.broker(), company, in.requestId());
            if (correctionProof != null) correctionSource.recordInSubmission(correctionProof, finalCorrectionTarget,
                    locked.actor(), locked.broker(), company, in.requestId());
            if (locked.handoff()!=null) {
                var prior=requireCurrentReturn(listing,id,binding,in.expectedEvidenceRevision(),in.expectedReturnId());
                hrReturned.recordActualCorrection(locked.handoff(),receipt.submissionId(),in.expectedReturnId().toString(),prior.submission(),
                        in.expectedEvidenceRevision(),prior.digest());
            }
            if(scope!=null&&locked.actor()==scope.actor())hrIntake.record(scope,ListingHrScopeAdmission.Kind.TRANSFER,receipt.submissionId());
            ListingTransferAuthorityHistory.record(jdbc,ListingTransferAuthorityHistory.Action.SUBMIT,receipt.submissionId(),listing,id,now);
            return receipt;
        }));
    }

    private static void requireBinding(Binding binding, String approval, String hold, long revision) {
        if (!approval.equals(binding.approval()) || !hold.equals(binding.hold()) || binding.revision() != revision) throw conflict();
    }

    private Receipt originalReceipt(long actor, String request, byte[] requestHash) {
        var previous = jdbc.query("""
                SELECT submission_id,listing_id,signing_id,approval_id,hold_id,evidence_revision,submitted_ms,request_hash
                FROM listing_transfer_submission WHERE actor_user_id=? AND request_id=?
                """, (r, n) -> {
                    if (!MessageDigest.isEqual(requestHash, r.getBytes(8))) throw conflict();
                    return new Receipt(r.getString(1), r.getLong(2), r.getString(3), r.getString(4), r.getString(5),
                            r.getLong(6), Instant.ofEpochMilli(r.getLong(7)), SUBMITTED);
                }, actor, request);
        return previous.isEmpty() ? null : previous.get(0);
    }

    private long trustedCompany(long listing, String signing) {
        var company = AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
        if(company!=null&&hrUnsigned!=null){
            var path=hrUnsigned.registered(listing,signing);
            if(path!=null){
                if(company!=path.company()||hrUnsigned.active(listing,UUID.fromString(signing),AuthzRequestScope.actorId(),
                        AuthzRequestScope.requireBrokerIdentity())==null)throw denied();
                return company;
            }
        }
        if (company == null || !Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM listing_signing_registration r JOIN listing_info l ON l.id=?
                    WHERE r.signing_id=? AND r.registered_company_id=? AND r.actor_user_id=l.owner_user_id)
                """, Boolean.class, listing, signing, company))) throw denied();
        return company;
    }

    private ReturnedMaterial requireCurrentReturn(long listing, String signing, Binding binding, long revision, UUID expectedReturnId) {
        var matches = jdbc.query("""
                SELECT s.submission_id,s.content_digest,s.actor_user_id,s.broker_id FROM listing_transfer_return r
                JOIN listing_transfer_submission s ON s.submission_id=r.submission_id AND s.listing_id=r.listing_id
                    AND s.signing_id=r.signing_id AND s.evidence_revision=r.evidence_revision
                WHERE s.listing_id=? AND s.signing_id=? AND s.approval_id=? AND s.hold_id=?
                    AND s.signing_revision=? AND s.evidence_revision=? AND r.return_id=?
                """, (r, n) -> new ReturnedMaterial(r.getString(1), HexFormat.of().formatHex(r.getBytes(2)),
                r.getLong(3), r.getLong(4)), listing, signing, binding.approval(), binding.hold(), binding.revision(),
                revision, expectedReturnId.toString());
        if (matches.size() != 1) throw conflict();
        return matches.get(0);
    }

    public Current current(long listing, UUID signing) {
        AuthzRequestScope.requireOperation(OPERATION);
        if (listing <= 0 || signing == null) throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        String id = signing.toString();
        return Objects.requireNonNull(transaction.execute(tx -> {
            requireOwnRegistration(listing, id,null,true);
            return currentUnderListingLock(listing, id);
        }));
    }

    public ListingTransferAttachments.UploadReceipt upload(long listing,UUID signing,ListingTransferAttachments.Upload in) {
        AuthzRequestScope.requireOperation(OPERATION);
        if(listing<=0||signing==null)throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        return Objects.requireNonNull(transaction.execute(tx->{
            requireOwnRegistration(listing,signing.toString(),null,true);
            var current=currentUnderListingLock(listing,signing.toString());
            if("CONFIRMED".equals(current.status()))throw conflict();
            var actor=requireOwnRegistration(listing,signing.toString(),
                    current.returnDetails()==null?null:UUID.fromString(current.returnDetails().returnId()),false);
            return attachments.append(listing,signing.toString(),actor.actor(),actor.broker(),in);
        }));
    }

    public void discard(long listing,UUID signing,UUID attachment) {
        AuthzRequestScope.requireOperation(OPERATION);
        transaction.executeWithoutResult(tx->{
            requireOwnRegistration(listing,signing.toString(),null,true);
            var current=currentUnderListingLock(listing,signing.toString());
            if("CONFIRMED".equals(current.status()))throw conflict();
            var actor=requireOwnRegistration(listing,signing.toString(),
                    current.returnDetails()==null?null:UUID.fromString(current.returnDetails().returnId()),false);
            attachments.discard(listing,signing.toString(),actor.actor(),actor.broker(),attachment);
        });
    }

    // 已结束的本笔历史仍按原经办及原房关系检查；不凭当前门店或明细查询权取件。
    void requireOwnHistory(long listing,UUID signing) {
        AuthzRequestScope.requireOperation(OPERATION);
        if(listing<=0||signing==null)throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        var owner=versions.lockListing(listing);
        long actor=AuthzRequestScope.actorId(),broker=AuthzRequestScope.requireBrokerIdentity();
        String id=signing.toString();
        if("ON_SALE".equals(owner.status()) && Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM listing_signing_registration WHERE signing_id=? AND status='APPROVED')",Boolean.class,id))){
            requireOwnRegistration(listing,id,null,true);
            return;
        }
        var adopted=hrReturned==null?null:hrReturned.lookup(listing,id,true);
        if(adopted!=null){
            hrReturned.requireAssigned(adopted,actor,broker);
            if(!Objects.equals(owner.user(),adopted.originalActor())||!Objects.equals(owner.broker(),adopted.originalBroker())
                    ||!historicalOwner(listing,id,adopted.originalActor(),adopted.originalBroker()))throw denied();
            return;
        }
        var first=hrUnsigned==null?null:hrUnsigned.registered(listing,id);
        if(first!=null){
            if(actor!=first.receiver()||broker!=first.receiverBroker()
                    ||!Objects.equals(owner.user(),first.original())||!Objects.equals(owner.broker(),first.originalBroker())
                    ||hrUnsigned.active(listing,signing,actor,broker)==null
                    ||!Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM listing_signing_registration r JOIN listing_signing_draft d ON d.draft_id=r.draft_id
                      JOIN listing_info l ON l.id=d.listing_id AND l.owner_customer_id=d.seller_profile_id AND l.deleted=0
                      JOIN listing_signing_approval a ON a.listing_id=l.id AND a.signing_id=r.signing_id AND a.hold_id=r.initial_hold_id
                      WHERE l.id=? AND r.signing_id=? AND r.actor_user_id=? AND d.actor_user_id=? AND d.broker_id=?
                        AND (r.status='CANCELLED' OR EXISTS(SELECT 1 FROM listing_transfer_completion c WHERE c.signing_id=r.signing_id AND c.listing_id=l.id)))
                    """,Boolean.class,listing,id,actor,first.original(),first.originalBroker())))throw denied();
            return;
        }
        if(!historicalOwner(listing,id,actor,broker))throw denied();
    }
    private boolean historicalOwner(long listing,String id,long actor,long broker){
        return Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM listing_signing_registration r JOIN listing_signing_draft d ON d.draft_id=r.draft_id
              JOIN listing_info l ON l.id=d.listing_id AND l.owner_customer_id=d.seller_profile_id AND l.deleted=0
              JOIN listing_signing_approval a ON a.listing_id=l.id AND a.signing_id=r.signing_id AND a.hold_id=r.initial_hold_id
              WHERE l.id=? AND r.signing_id=? AND r.actor_user_id=? AND d.actor_user_id=? AND d.broker_id=?
                AND ((l.owner_user_id=? ) OR (l.owner_user_id IS NULL AND l.broker_id=?))
                AND (r.status='CANCELLED' OR EXISTS(SELECT 1 FROM listing_transfer_completion c WHERE c.signing_id=r.signing_id AND c.listing_id=l.id)))
            """,Boolean.class,listing,id,actor,actor,broker,actor,broker));
    }
    public ListingTransferHistory.History history(long listing,UUID signing){
        return Objects.requireNonNull(transaction.execute(tx->{
            requireOwnHistory(listing,signing);
            return new ListingTransferHistory(jdbc,attachments).read(listing,signing);
        }));
    }
    public ListingTransferAttachments.Original original(long listing,UUID signing,UUID submission,UUID attachment){
        return Objects.requireNonNull(transaction.execute(tx->{
            requireOwnHistory(listing,signing);
            return attachments.original(listing,signing.toString(),submission,attachment);
        }));
    }

    Current currentUnderListingLock(long listing, String id) {
        var binding = approvedInProgress(listing, id);
        boolean completed = completed(listing, id);
        var next = jdbc.query("""
                SELECT submission_id,evidence_revision,reported_transfer_ms,evidence_note,revision_reason,submitted_ms,content_digest
                FROM listing_transfer_submission WHERE listing_id=? AND signing_id=? AND approval_id=? AND hold_id=?
                    AND signing_revision=?
                ORDER BY evidence_revision DESC LIMIT 1
                """, (r, n) -> new Current(listing, id, binding.approval(), binding.hold(), binding.revision(), r.getString(1), r.getLong(2),
                Instant.ofEpochMilli(r.getLong(3)), r.getString(4), r.getString(5), Instant.ofEpochMilli(r.getLong(6)),
                HexFormat.of().formatHex(r.getBytes(7)), completed ? "CONFIRMED" : SUBMITTED, null, false, false),
                listing, id, binding.approval(), binding.hold(), binding.revision());
        if (completed && next.isEmpty()) throw conflict();
        if (next.isEmpty()) return new Current(listing, id, binding.approval(), binding.hold(), binding.revision(),
                null, 0, null, null, null, null, null, "NOT_SUBMITTED", null, false, false);
        var current = next.get(0);
        var files=attachments.read(current.submissionId());
        if(!current.contentDigest().equals(materialDigest(listing,id,binding.approval(),binding.hold(),binding.revision(),
                current.reportedTransferredAt().toEpochMilli(),current.evidenceNote(),current.revisionReason(),files)))throw conflict();
        var returns = jdbc.query("""
                SELECT return_id,actor_user_id,reason,returned_ms FROM listing_transfer_return
                WHERE submission_id=? AND listing_id=? AND signing_id=? AND evidence_revision=?
                """, (r, n) -> new ReturnDetails(r.getString(1), r.getLong(2), r.getString(3),
                        Instant.ofEpochMilli(r.getLong(4))), current.submissionId(), listing, id, current.evidenceRevision());
        if (returns.isEmpty()) return current.withAttachments(files);
        if (completed) throw conflict();
        return new Current(current.listingId(), current.signingId(), current.approvalId(), current.holdId(),
                current.registrationRevision(), current.submissionId(), current.evidenceRevision(),
                current.reportedTransferredAt(), current.evidenceNote(), current.revisionReason(), current.submittedAt(),
                current.contentDigest(), "RETURNED", returns.get(0), true, false).withAttachments(files);
    }

    /** Caller holds the listing lock and has already checked the exact own-transfer authority. */
    String progressUnderListingLock(long listing, String id) {
        var binding = approvedInProgress(listing, id);
        var states = jdbc.query("""
                SELECT
                    EXISTS (SELECT 1 FROM listing_transfer_completion c WHERE c.submission_id=s.submission_id
                        AND c.listing_id=s.listing_id AND c.signing_id=s.signing_id AND c.approval_id=s.approval_id
                        AND c.hold_id=s.hold_id AND c.signing_revision=s.signing_revision
                        AND c.evidence_revision=s.evidence_revision AND c.content_digest=s.content_digest
                        AND c.transferred_ms=s.reported_transfer_ms),
                    EXISTS (SELECT 1 FROM listing_transfer_return b WHERE b.submission_id=s.submission_id
                        AND b.listing_id=s.listing_id AND b.signing_id=s.signing_id AND b.evidence_revision=s.evidence_revision)
                FROM listing_transfer_submission s
                WHERE s.listing_id=? AND s.signing_id=? AND s.approval_id=? AND s.hold_id=? AND s.signing_revision=?
                ORDER BY s.evidence_revision DESC LIMIT 1
                """, (r, n) -> new Progress(r.getBoolean(1), r.getBoolean(2)),
                listing, id, binding.approval(), binding.hold(), binding.revision());
        boolean anyCompletion = completed(listing, id);
        if (states.isEmpty()) {
            if (anyCompletion) throw conflict();
            return "NOT_SUBMITTED";
        }
        var state = states.get(0);
        if (anyCompletion != state.confirmed() || state.confirmed() && state.returned()) throw conflict();
        return state.confirmed() ? "CONFIRMED" : state.returned() ? "RETURNED" : SUBMITTED;
    }

    private record Progress(boolean confirmed, boolean returned) {}

    private boolean completed(long listing, String signing) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM listing_transfer_completion WHERE listing_id=? AND signing_id=?)
                """, Boolean.class, listing, signing));
    }

    private void requirePriorMaterial(Authenticated live,Binding binding,UUID returned,long revision,ReturnedMaterial prior) {
        var h=live.handoff();
        if (h==null) { prior.requireOwner(live); return; }
        if (returned==null || h.registrationRevision()!=binding.revision() || !h.approval().equals(binding.approval()) || !h.hold().equals(binding.hold())) throw conflict();
        if (revision==h.evidenceRevision()) {
            if (!h.returned().equals(returned.toString()) || !h.submission().equals(prior.submission()) || !h.content().equals(prior.digest())
                    || prior.actor()!=h.originalActor() || prior.broker()!=h.originalBroker()) throw conflict();
        } else if (revision<h.evidenceRevision() || !hrReturned.isVerifiedContinuation(h,prior.submission(),prior.actor(),prior.broker())) throw conflict();
    }
    private Authenticated requireOwnRegistration(long listing, String signing,UUID expectedReturn,boolean read) {
        var listingOwner = versions.lockListing(listing);
        AuthzRequestScope.requireOperation(OPERATION);
        long actor = AuthzRequestScope.actorId();
        long broker = AuthzRequestScope.requireBrokerIdentity();
        var submitters = jdbc.query("""
                SELECT r.actor_user_id,d.actor_user_id,d.broker_id,d.seller_profile_id
                FROM listing_signing_registration r JOIN listing_signing_draft d ON d.draft_id=r.draft_id
                WHERE r.signing_id=? AND d.listing_id=?
                """, (r, n) -> new Source(r.getLong(1), r.getLong(2), r.getLong(3), r.getLong(4)), signing, listing);
        if (submitters.size() != 1) throw denied();
        var source = submitters.get(0);
        var active=hrReturned==null?null:hrReturned.lookup(listing,signing,true);
        if (active!=null) {
            if (active.effect()==null) { if (!read) throw conflict(); }
            else {
                if (!read && expectedReturn==null) throw denied(); // 不借退回交接首次登记、主动补件或其他签约。
                hrReturned.requireAssigned(active,actor,broker);
                if (source.reporter()!=active.originalActor() || source.draftReporter()!=active.originalActor() || source.broker()!=active.originalBroker()
                        || !Long.valueOf(active.originalActor()).equals(listingOwner.user()) || !Long.valueOf(active.originalBroker()).equals(listingOwner.broker())
                        || !Objects.equals(listingOwner.seller(),source.seller()) || !"ON_SALE".equals(listingOwner.status())) throw denied();
                return new Authenticated(actor,broker,active);
            }
        }
        if(hrUnsigned!=null){
            var first=hrUnsigned.registered(listing,signing);
            if(first!=null){
                if(first.receiver()!=actor||first.receiverBroker()!=broker||first.original()!=source.draftReporter()||first.originalBroker()!=source.broker()
                        ||!Objects.equals(listingOwner.user(),first.original())||!Objects.equals(listingOwner.broker(),first.originalBroker())
                        ||!Objects.equals(listingOwner.seller(),source.seller())||!"ON_SALE".equals(listingOwner.status())
                        ||hrUnsigned.active(listing,UUID.fromString(signing),actor,broker)==null)throw denied();
                return new Authenticated(actor,broker,null);
            }
        }
        if (source.reporter() != actor || source.draftReporter() != actor || source.broker() != broker
                || !(listingOwner.user() != null ? listingOwner.user().equals(actor) : Objects.equals(listingOwner.broker(), broker))
                || !Objects.equals(listingOwner.seller(), source.seller())
                || !"ON_SALE".equals(listingOwner.status())) throw denied();
        return new Authenticated(actor, broker,null);
    }

    private Binding approvedInProgress(long listing, String signing) {
        var approvals = jdbc.query("""
                SELECT a.approval_id,h.hold_id,r.registration_revision,
                       CASE WHEN a.facts_revision=1 THEN r.signed_at_ms ELSE sr.signed_at_ms END
                FROM listing_signing_registration r
                JOIN listing_signing_draft d ON d.draft_id=r.draft_id
                JOIN listing_info l ON l.id=d.listing_id AND l.owner_customer_id=d.seller_profile_id AND l.deleted=0
                JOIN listing_signing_primary_hold h ON h.signing_id=r.signing_id AND h.hold_id=r.initial_hold_id
                JOIN listing_signing_approval a ON a.signing_id=r.signing_id AND a.hold_id=h.hold_id
                    AND a.listing_id=h.listing_id AND a.revision_after=r.registration_revision
                LEFT JOIN listing_signing_revision sr ON sr.signing_id=r.signing_id AND sr.listing_id=h.listing_id
                    AND sr.hold_id=h.hold_id AND sr.revision_after=a.facts_revision AND sr.action='RESUBMIT'
                WHERE h.listing_id=? AND h.listing_id=l.id AND r.signing_id=? AND r.status='APPROVED'
                """, (r, n) -> new Binding(r.getString(1), r.getString(2), r.getLong(3), r.getObject(4, Long.class)), listing, signing);
        if (approvals.size() != 1 || approvals.get(0).signedMs() == null) throw conflict();
        return approvals.get(0);
    }

    private long latestRevision(long listing, String signing) {
        return jdbc.queryForObject("SELECT COALESCE(MAX(evidence_revision),0) FROM listing_transfer_submission WHERE listing_id=? AND signing_id=?",
                Long.class, listing, signing);
    }

    static String materialDigest(long listing,String signing,String approval,String hold,long revision,long transferMs,String note,String reason,List<ListingTransferAttachments.Metadata> manifest){
        String original=digest(String.join("\n","listing-transfer-material:v1",Long.toString(listing),signing,approval,hold,
                Long.toString(revision),Long.toString(transferMs),digest(note),digest(reason)));
        return manifest.isEmpty()?original:digest(original+"\n"+ListingTransferAttachments.digest(manifest));
    }
    private static String digest(String text) { return AuthzCanonicalHash.bodyHash(text.getBytes(StandardCharsets.UTF_8)); }
    private static byte[] bytes(String hex) { return HexFormat.of().parseHex(hex); }
    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }

    public record Submission(String requestId, UUID approvalId, UUID holdId, Long expectedRegistrationRevision,
                             Long expectedEvidenceRevision, Instant reportedTransferredAt, String evidenceNote, String revisionReason,
                             UUID expectedReturnId, List<UUID> attachmentIds) {
        public Submission(String requestId,UUID approvalId,UUID holdId,Long expectedRegistrationRevision,Long expectedEvidenceRevision,
                          Instant reportedTransferredAt,String evidenceNote,String revisionReason,UUID expectedReturnId){
            this(requestId,approvalId,holdId,expectedRegistrationRevision,expectedEvidenceRevision,reportedTransferredAt,evidenceNote,revisionReason,expectedReturnId,null);
        }
    }
    public record Receipt(String submissionId, long listingId, String signingId, String approvalId, String holdId, long evidenceRevision,
                          Instant submittedAt, String originalStatus) { }
    public record Current(long listingId, String signingId, String approvalId, String holdId, long registrationRevision, String submissionId,
                          long evidenceRevision, Instant reportedTransferredAt, String evidenceNote, String revisionReason, Instant submittedAt,
                          String contentDigest, String status, ReturnDetails returnDetails, boolean canCorrectReturnedMaterial, boolean canReturn,
                          boolean canConfirm,boolean canTerminate,List<ListingTransferAttachments.Metadata> attachments) {
        public Current(long listingId,String signingId,String approvalId,String holdId,long registrationRevision,String submissionId,
                       long evidenceRevision,Instant reportedTransferredAt,String evidenceNote,String revisionReason,Instant submittedAt,
                       String contentDigest,String status,ReturnDetails returnDetails,boolean canCorrectReturnedMaterial,boolean canReturn){
            this(listingId,signingId,approvalId,holdId,registrationRevision,submissionId,evidenceRevision,reportedTransferredAt,evidenceNote,
                    revisionReason,submittedAt,contentDigest,status,returnDetails,canCorrectReturnedMaterial,canReturn,false,false,List.of());
        }
        @com.fasterxml.jackson.annotation.JsonProperty("canReadAttachments") public boolean canReadAttachments(){return true;}
        Current withAttachments(List<ListingTransferAttachments.Metadata> files){
            return new Current(listingId,signingId,approvalId,holdId,registrationRevision,submissionId,evidenceRevision,reportedTransferredAt,
                    evidenceNote,revisionReason,submittedAt,contentDigest,status,returnDetails,canCorrectReturnedMaterial,canReturn,canConfirm,canTerminate,files);
        }
        Current withReviewCapabilities(boolean ret,boolean confirm,boolean terminate){
            return new Current(listingId,signingId,approvalId,holdId,registrationRevision,submissionId,evidenceRevision,reportedTransferredAt,
                    evidenceNote,revisionReason,submittedAt,contentDigest,status,returnDetails,false,ret,confirm,terminate,attachments);
        }
        Current withReturnCapability(boolean available) {
            return new Current(listingId, signingId, approvalId, holdId, registrationRevision, submissionId,
                    evidenceRevision, reportedTransferredAt, evidenceNote, revisionReason, submittedAt,
                    contentDigest, status, returnDetails, canCorrectReturnedMaterial, available, canConfirm, canTerminate,attachments);
        }
    }
    public record ReturnDetails(String returnId, long returnedByUserId, String reason, Instant returnedAt) { }
    private record CorrectionPreview(Receipt replay, ReturnedMaterial returned) { }
    private record ReturnedMaterial(String submission, String digest, long actor, long broker) {
        void requireOwner(Authenticated owner) {
            if (actor != owner.actor() || broker != owner.broker()) throw denied();
        }
    }
    private record Binding(String approval, String hold, long revision, Long signedMs) { }
    private record Authenticated(long actor, long broker,ListingHrReturnedTransfer.Handler handoff) { }
    private record Source(long reporter, long draftReporter, long broker, long seller) { }
}
