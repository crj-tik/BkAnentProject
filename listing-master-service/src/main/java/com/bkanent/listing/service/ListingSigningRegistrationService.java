package com.bkanent.listing.service;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.ListingSigningDraftDayStoreReceipt;
import com.bkanent.common.authz.ListingSingleSigningSubmissionDayStoreReceipt;
import com.bkanent.common.authz.ListingSingleSigningResubmissionDayStoreReceipt;
import com.bkanent.common.rag.ListingSigningIdentityRequest;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

/** Minimal primary signing declaration. Drafts reserve nothing, and declarations do not mark a sale or verify a contract. */
@Service
public class ListingSigningRegistrationService {
    public static final String WRITE = "listing.signing.write.own";
    private static final String PENDING = "PENDING_REVIEW";
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final ListingSigningPrecheckService identities;
    private final ListingSigningRevisionJournal journal;
    private ListingSigningDraftDayStoreProvenance draftDayStore;
    private ListingHrUnsignedSigning hrUnsigned;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindHrUnsignedSigning(ListingHrUnsignedSigning scope){hrUnsigned=scope;}
    private ListingHrReturnedSigning hrReturnedSigning;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindHrReturnedSigning(ListingHrReturnedSigning scope){hrReturnedSigning=scope;}
    private ListingSingleSigningSubmissionDayStoreProvenance submissionDayStore;
    private ListingCommissionTerms commissionTerms;
    private ListingCommissionRateService commissionRates;
    @org.springframework.beans.factory.annotation.Autowired
    void bindCommissionRates(ListingCommissionRateService value){commissionRates=value;}

    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindListingCommissionTerms(ListingCommissionTerms value){commissionTerms=value;}
    private ListingSingleSigningResubmissionDayStoreProvenance resubmissionDayStore;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setSingleSigningResubmissionDayStore(ListingSingleSigningResubmissionDayStoreProvenance source) {
        this.resubmissionDayStore = source;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setSingleSigningSubmissionDayStore(ListingSingleSigningSubmissionDayStoreProvenance source) {
        this.submissionDayStore = source;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setSigningDraftDayStore(ListingSigningDraftDayStoreProvenance source) { this.draftDayStore = source; }

    public ListingSigningRegistrationService(JdbcTemplate jdbc, PlatformTransactionManager tx, ListingSigningPrecheckService identities) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(tx);
        this.identities = identities;
        this.journal = new ListingSigningRevisionJournal(jdbc);
    }

    private ListingSigningWaitlist waitlist;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindWaitlist(ListingSigningWaitlist actual){waitlist=actual;}
    private ListingHrScopeAdmission hrIntake;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindHrScopeAdmission(ListingHrScopeAdmission actual){hrIntake=actual;}

    public DraftReceipt draft(long listing, ListingSigningPrecheckService.Input in) {
        return draft(listing,in,null);
    }
    DraftReceipt studio(StudioSigningAction.Verified g){return draft(g.t.listingId(),g.input(),g);}
    private DraftReceipt draft(long listing, ListingSigningPrecheckService.Input in,StudioSigningAction.Verified g) {
        var actor = actor();
        if (listing <= 0 || in == null || in.buyerProfileId() == null || in.buyerProfileId() <= 0
                || in.expectedVersion() == null || in.expectedVersion() < 0 || !requestId(in.requestId())) throw invalid();
        identities.current(listing, actor.user(), actor.broker());
        var previous = draftByRequest(actor.user(), in.requestId());
        if (previous != null && g==null) return replayDraft(previous, listing, in);
        var proof = g==null?identities.check(listing, in):identities.studio(g);
        // 旧经纪号代理仍走原草稿规则，但不能冒充平台本人的可信原门店。
        var source = draftDayStore;
        var origin = g==null && source != null && trustedDraftOwner(listing, in.expectedVersion(), actor)
                ? source.prepare(new ListingSigningDraftDayStoreReceipt.Target(listing, in.expectedVersion())) : null;
        return Objects.requireNonNull(transaction.execute(status -> {
            var scope=hrIntake==null?null:g==null?hrIntake.original(actor.user()):hrIntake.studioSigning(g);
            if(scope!=null)hrIntake.locks(actor.user());
            var current = lockListing(listing, actor);
            var repeated = draftByRequest(actor.user(), in.requestId());
            if(g!=null){g.owner(jdbc);if(repeated==null&&g.hasReceipt(jdbc))throw conflict();}
            if (repeated != null){if(g!=null)g.checkReceipt(jdbc,repeated.id());return replayDraft(repeated, listing, in);}
            ensureProof(current, proof, in.buyerProfileId());
            if(scope!=null)hrIntake.allowCreation(scope);
            var row = new Draft(UUID.randomUUID().toString(), listing, current.version(), in.buyerProfileId(), current.seller(),
                    actor.user(), System.currentTimeMillis());
            try {
                jdbc.update("""
                        INSERT INTO listing_signing_draft(draft_id,listing_id,listing_version,buyer_profile_id,seller_profile_id,
                          actor_user_id,broker_id,request_id,created_ms) VALUES (?,?,?,?,?,?,?,?,?)
                        """, row.id(), listing, row.version(), row.buyer(), row.seller(), actor.user(), actor.broker(),
                        in.requestId(), row.created());
            } catch (DuplicateKeyException race) {
                throw conflict();
            }
            if (origin != null) {
                if (!trustedDraftOwner(listing, row.version(), actor)) throw denied();
                source.recordInDraft(origin, row.id(), listing, row.version(), actor.user(), actor.broker(), in.requestId());
            }
            // 原草稿与当日门店及本次回执同事务；失败不能留下半笔业务。
            if(g!=null){g.recordOrigin(jdbc,row.id());g.record(jdbc,row.id());g.live();}
            if(scope!=null)hrIntake.record(scope,ListingHrScopeAdmission.Kind.DRAFT,row.id());
            return draftReceipt(row);
        }));
    }

    private boolean trustedDraftOwner(long listing, long version, Actor actor) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM listing_info
                    WHERE id=? AND version=? AND owner_user_id=? AND broker_id=? AND deleted=0 AND status='ON_SALE')
                """, Boolean.class, listing, version, actor.user(), actor.broker()));
    }

    public ListingSigningWaitlist.Receipt enqueueWaitlist(long listing,UUID draftId,ListingSigningWaitlist.Admission in){
        var actor=actor();
        if(waitlist==null||listing<=0||draftId==null||in==null||in.expectedVersion()==null||!requestId(in.requestId()))throw invalid();
        var draft=requireDraft(listing,draftId.toString(),actor.user());
        if(draft.version()!=in.expectedVersion()||!trustedDraftOwner(listing,draft.version(),actor))throw denied();
        var proof=identities.check(listing,new ListingSigningPrecheckService.Input(draft.buyer(),draft.version(),in.requestId()));
        var pair=proof.receipt();
        return waitlist.enqueue(new ListingSigningWaitlist.Intake(draftId,com.bkanent.common.authz.SigningWaitlistQualification.Mode.SINGLE,
                listing,draft.version(),actor.user(),actor.broker(),waitlistParty(pair.buyer()),waitlistParty(pair.seller()),
                Math.multiplyExact(pair.expiresAtEpochSecond(),1000L),ListingSigningWaitlist.stamp("single",draft.id(),singlePartyProofDigest(proof))),
                in.requestId());
    }
    static com.bkanent.common.authz.SigningWaitlistQualification.Party waitlistParty(
            com.bkanent.common.rpc.ListingSigningIdentityReceipt.Party party){
        return new com.bkanent.common.authz.SigningWaitlistQualification.Party(party.profileId(),party.attestationId(),party.identityRevision());
    }

    public SigningReceipt submit(long listing, UUID draftId, Submission in) {
        var actor = actor();
        if (listing <= 0 || draftId == null) throw invalid();
        var facts=declaration(in,draftId);
        var adopted=hrUnsigned==null?null:hrUnsigned.forWrite(listing,draftId,actor.user(),actor.broker());
        var keeper=adopted==null?actor:new Actor(adopted.original(),adopted.originalBroker());
        identities.current(listing,keeper.user(),keeper.broker());
        var draft=requireDraft(listing,draftId.toString(),keeper.user());
        var previous=signingByRequest(actor.user(),in.requestId());
        if(previous!=null){
            if(hrUnsigned!=null)hrUnsigned.requireReplay(adopted,previous);
            return replaySubmit(previous,draft,facts.hash(),in.commissionRatePlanHash());
        }
        // 主体不能替换为原经办：两份 Customer 身份仍由有权的新提交者本人重新核验。
        var input=new ListingSigningPrecheckService.Input(draft.buyer(),draft.version(),in.requestId());
        var proof=adopted==null?identities.checkForRegistration(listing,input):identities.checkAfterUnsignedHandoffForRegistration(listing,input,adopted);
        var source=submissionDayStore;
        if(adopted!=null&&source==null)throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        UUID signingId = UUID.randomUUID();
        UUID promoted=waitlist==null?null:transaction.execute(status->{
            lockListing(listing,keeper);
            var pair=proof.receipt();
            return waitlist.registrationHold(listing,com.bkanent.common.authz.SigningWaitlistQualification.Mode.SINGLE,draft.buyer(),draft.seller(),
                    actor.user(),actor.broker(),waitlistParty(pair.buyer()),waitlistParty(pair.seller()));
        });
        UUID holdId=promoted==null?UUID.randomUUID():promoted;
        ListingSingleSigningSubmissionDayStoreReceipt.Target target = null;
        ListingSingleSigningSubmissionDayStoreProvenance.Prepared prepared = null;
        ListingCommissionRateService.PreparedFreeze ratePrepared=null;
        if (source != null) {
            var replay = transaction.execute(status -> {
                var current=lockListing(listing,keeper);
                var repeated=signingByRequest(actor.user(),in.requestId());
                if(hrUnsigned!=null)hrUnsigned.assertCurrent(listing,draftId,adopted,repeated==null);
                if(repeated!=null){
                    if(hrUnsigned!=null)hrUnsigned.requireReplay(adopted,repeated);
                    return replaySubmit(repeated,draft,facts.hash(),in.commissionRatePlanHash());
                }
                verifySingleSubmission(current,proof,draft,keeper,listing);
                return null;
            });
            if (replay != null) return replay;
            // 费率当前审批证明仅在真实新提交、锁外获取；默认无提报不增加远程授权步骤。
            if(commissionRates!=null&&commissionTerms!=null&&commissionTerms.freezeEnabled()){
                Long company=AuthzRequestScope.businessIdentity(com.bkanent.common.authz.AuthzContract.COMPANY_IDENTITY);
                ratePrepared=commissionRates.prepareFreeze(listing,"DRAFT",draft.id(),draft.version(),company==null?0:company,
                        actor.user(),actor.broker(),actor.user(),actor.broker(),in.commissionRatePlanHash());
            }
            // 草稿和当前双方核验摘要随这份独立请求签发；不传原档案内容。
            target = singleSubmissionTarget(listing, draftId, draft, facts, proof, signingId, holdId);
            prepared = source.prepare(target);
        }
        var dayTarget = target;
        var dayProof = prepared;
        var rateProof=ratePrepared;
        return Objects.requireNonNull(transaction.execute(status -> {
            var current=lockListing(listing,keeper);
            var repeated=signingByRequest(actor.user(),in.requestId());
            if(hrUnsigned!=null)hrUnsigned.assertCurrent(listing,draftId,adopted,repeated==null);
            if(repeated!=null){
                if(hrUnsigned!=null)hrUnsigned.requireReplay(adopted,repeated);
                return replaySubmit(repeated,draft,facts.hash(),in.commissionRatePlanHash());
            }
            if(commissionTerms!=null)commissionTerms.requireDayProof(dayProof);
            if(dayProof==null)verifySubmission(current,proof,draft,listing);
            else {
                verifySingleSubmission(current,proof,draft,keeper,listing);
                var lockedDraft=requireDraft(listing,draft.id(),keeper.user());
                if (!dayTarget.equals(singleSubmissionTarget(listing, draftId, lockedDraft, facts, proof, signingId, holdId))) {
                    throw conflict();
                }
            }
            var pair = proof.receipt();
            if(waitlist==null)ListingSigningWaitlist.failIfDisabledWithActiveOrders(jdbc,listing);
            if(waitlist!=null&&!Objects.equals(promoted,waitlist.registrationHold(listing,
                    com.bkanent.common.authz.SigningWaitlistQualification.Mode.SINGLE,draft.buyer(),draft.seller(),actor.user(),actor.broker(),
                    waitlistParty(pair.buyer()),waitlistParty(pair.seller()))))throw conflict();
            // 只冻结正式发起时的签名公司；旧经纪号归属不自动进入公司队列。
            Long company = Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM listing_info WHERE id=? AND owner_user_id=?)
                    """,Boolean.class,listing,keeper.user()))
                    ?AuthzRequestScope.businessIdentity(com.bkanent.common.authz.AuthzContract.COMPANY_IDENTITY):null;
            // 同一原房行锁先核并冻结两侧精确当前费率计划；普通候补及原牌、签约事实均不改变。
            ListingCommissionRateService.Selection selected=null;
            if(commissionTerms!=null&&commissionTerms.freezeEnabled()&&dayProof!=null){
                var ticket=dayProof.receipt();
                if(commissionRates!=null) selected=Objects.requireNonNull(commissionRates.freezeSelection(listing,"DRAFT",draft.id(),draft.version(),
                        company==null?0:company,actor.user(),actor.broker(),ticket.current(),actor.user(),actor.broker(),
                        ticket.current(),in.commissionRatePlanHash(),signingId.toString(),rateProof));
                else if(in.commissionRatePlanHash()!=null)throw conflict();
            }else{
                if(commissionRates!=null)commissionRates.requireNoPlanIfFreezeDisabled(listing,"DRAFT",draft.id(),in.commissionRatePlanHash());
                else if(in.commissionRatePlanHash()!=null)throw conflict();
            }
            var row = persistPrimary(jdbc, listing, draft.id(), actor.user(), in.requestId(), facts,
                    pair.buyer().attestationId(), pair.buyer().identityRevision(), pair.seller().attestationId(),
                    pair.seller().identityRevision(), company, signingId.toString(), holdId.toString());
            if(waitlist!=null)waitlist.registrationCommitted(listing,promoted,row.id());
            boolean commissionFrozen=false;
            if (dayProof != null) {
                source.recordInRegistration(dayProof,dayTarget,actor.user(),actor.broker(),company,in.requestId());
                if(commissionTerms!=null && commissionTerms.freezeEnabled()){
                    var ticket=dayProof.receipt();
                    // 单经纪同一真实提交者负责买卖双方；两侧独立记账，日归属一致。
                    commissionFrozen=commissionTerms.freeze(listing,row.id(),row.hold(),company,ticket.day(),actor.user(),actor.broker(),
                            ticket.attributed(),actor.user(),actor.broker(),ticket.attributed(),facts.price(),facts.hash(),
                            ticket.signature(),row.registered(),
                            selected==null?ListingCommissionTerms.DEFAULT_RATE_BPS:selected.buyerRateBps(),
                            selected==null?ListingCommissionTerms.DEFAULT_RATE_BPS:selected.sellerRateBps());
                }
                if(hrUnsigned!=null)hrUnsigned.append(adopted,row,in.requestId(),listing,company);
                ensureProof(current,proof,draft.buyer());
            }
            emitSales(com.bkanent.common.sales.SalesBusinessEvent.Kind.SIGNED,row.id(),row.id(),row.registered());
            if(commissionFrozen){
                source.requireCurrent(dayProof,dayTarget);
                if(commissionRates!=null)commissionRates.requireFreezeCurrent(rateProof);
            }
            return signingReceipt(row, draft);
        }));
    }

    private void verifySubmission(ListingSigningPrecheckService.Binding current,
            ListingSigningPrecheckService.CheckedIdentity proof, Draft draft, long listing) {
        if (draft.version() != current.version() || draft.seller() != current.seller()) throw conflict();
        ensureProof(current, proof, draft.buyer());
        if (Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM listing_signing_primary_hold WHERE listing_id=?)
                   OR EXISTS(SELECT 1 FROM listing_signing_registration WHERE draft_id=?)
                """, Boolean.class, listing, draft.id()))) throw conflict();
    }

    private void verifySingleSubmission(ListingSigningPrecheckService.Binding current,
            ListingSigningPrecheckService.CheckedIdentity proof, Draft draft, Actor actor, long listing) {
        verifySubmission(current, proof, draft, listing);
        if (!trustedDraftOwner(listing, draft.version(), actor)
                || AuthzRequestScope.businessIdentity(com.bkanent.common.authz.AuthzContract.COMPANY_IDENTITY) == null) throw denied();
    }

    private static ListingSingleSigningSubmissionDayStoreReceipt.Target singleSubmissionTarget(long listing, UUID draftId,
            Draft draft, Facts facts, ListingSigningPrecheckService.CheckedIdentity proof, UUID signingId, UUID holdId) {
        var draftDigest = AuthzCanonicalHash.bodyHash(("single-signing-draft:v1\n" + draft.id() + ":" + draft.listing() + ":"
                + draft.version() + ":" + draft.buyer() + ":" + draft.seller() + ":" + draft.actor() + ":" + draft.created())
                .getBytes(StandardCharsets.US_ASCII));
        return new ListingSingleSigningSubmissionDayStoreReceipt.Target(listing, draft.version(), draftId, signingId, holdId,
                draftDigest, HexFormat.of().formatHex(facts.hash()), singlePartyProofDigest(proof));
    }

    private static String singlePartyProofDigest(ListingSigningPrecheckService.CheckedIdentity proof) {
        var pair = proof.receipt();
        return AuthzCanonicalHash.bodyHash(("single-signing-party-proof:v1\n"
                + pair.buyer().attestationId() + ":" + pair.buyer().identityRevision() + ":" + pair.buyer().profileId() + "\n"
                + pair.seller().attestationId() + ":" + pair.seller().identityRevision() + ":" + pair.seller().profileId())
                .getBytes(StandardCharsets.US_ASCII));
    }

    static Signing persistPrimary(JdbcTemplate jdbc, long listing, String draft, long actor, String requestId,
                                  Facts facts, String buyerAttestation, long buyerRevision, String sellerAttestation,
                                  long sellerRevision, Long company) {
        return persistPrimary(jdbc, listing, draft, actor, requestId, facts, buyerAttestation, buyerRevision,
                sellerAttestation, sellerRevision, company, UUID.randomUUID().toString(), UUID.randomUUID().toString());
    }

    static Signing persistPrimary(JdbcTemplate jdbc, long listing, String draft, long actor, String requestId,
            Facts facts, String buyerAttestation, long buyerRevision, String sellerAttestation, long sellerRevision,
            Long company, String signing, String hold) {
        // 调用方必须持挂牌锁；数据库唯一约束仍是跨请求占主位的兜底。
        var row = new Signing(signing, draft, hold, facts.hash(), System.currentTimeMillis());
        try {
            jdbc.update("""
                    INSERT INTO listing_signing_registration(signing_id,draft_id,initial_hold_id,actor_user_id,request_id,request_hash,
                      signed_at_ms,declared_price_yuan,declared_evidence,buyer_attestation_id,buyer_identity_revision,
                      seller_attestation_id,seller_identity_revision,registered_ms,status,registration_revision,registered_company_id)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,1,?)
                    """, row.id(), draft, row.hold(), actor, requestId, row.hash(), facts.signedMs(), facts.price(),
                    facts.evidence(), buyerAttestation, buyerRevision, sellerAttestation, sellerRevision,
                    row.registered(), PENDING, company);
            jdbc.update("""
                    INSERT INTO listing_signing_primary_hold(listing_id,hold_id,signing_id,held_ms) VALUES (?,?,?,?)
                    """, listing, row.hold(), row.id(), row.registered());
        } catch (DuplicateKeyException race) {
            throw conflict();
        }
        return row;
    }

    /** A correction is an append-only version for the same parties and slot, not a new declaration. */
    public RevisionReceipt resubmit(long listing, UUID signing, Correction input) {
        var actor = actor();
        if (input == null || input.declaration() == null || input.declaration().commissionRatePlanHash()!=null) throw invalid();
        var declared = input.declaration();
        String reason = ListingSigningRevisionJournal.reason(listing, signing, input.holdId(),
                input.expectedRegistrationRevision(), declared.requestId(), input.reason());
        long expected = input.expectedRegistrationRevision();
        var facts = declaration(declared, signing);
        String action = ListingSigningRevisionJournal.RESUBMIT;
        byte[] hash = ListingSigningRevisionJournal.hash(action, listing, signing, input.holdId(), expected, facts.hash(), reason);
        var adopted=hrReturnedSigning==null?null:hrReturnedSigning.forWrite(listing,signing,actor.user(),actor.broker());
        var fromUnsigned=adopted!=null||hrUnsigned==null?null:hrUnsigned.active(listing,signing,actor.user(),actor.broker());
        var original=adopted!=null?new Actor(adopted.original(),adopted.originalBroker())
                  :fromUnsigned!=null?new Actor(fromUnsigned.original(),fromUnsigned.originalBroker()):actor;
        var reporter=adopted==null?actor:original;
        var binding=identities.current(listing,original.user(),original.broker());
        var draft=correctionDraft(listing,signing,original,reporter);
        if (binding.seller() != draft.seller()) throw conflict();
        // Lost-response replay does not require fresh remote proof, but must pass current listing/party authorization.
        var previous = journal.replay(actor.user(), action, declared.requestId(), hash);
        if(adopted!=null && previous==null && expected!=2) throw conflict();
        var required=new ListingSigningPrecheckService.Input(draft.buyer(),binding.version(),declared.requestId());
        var proof=previous!=null?null:adopted!=null?identities.checkAfterReturnHandoff(listing,required,adopted)
                  :fromUnsigned!=null?identities.checkAfterUnsignedHandoff(listing,required,fromUnsigned):identities.check(listing,required);
        var source = resubmissionDayStore;
        if((adopted!=null||fromUnsigned!=null)&&source==null)throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        String hold = input.holdId().toString();
        UUID event = UUID.randomUUID();
        ReturnedSigning returned = null;
        ListingSingleSigningResubmissionDayStoreReceipt.Target target = null;
        ListingSingleSigningResubmissionDayStoreProvenance.Prepared prepared = null;
        if (source != null && proof != null) {
            var preview = Objects.requireNonNull(transaction.execute(tx -> {
                var current=lockListing(listing,original);
                if(hrReturnedSigning!=null)hrReturnedSigning.assertCurrent(listing,signing,adopted,false);
                if(hrUnsigned!=null)hrUnsigned.assertContinuation(listing,fromUnsigned);
                var repeated=journal.replay(actor.user(),action,declared.requestId(),hash);
                if(repeated!=null){
                    if(hrReturnedSigning!=null)hrReturnedSigning.assertOwnReplay(adopted,repeated);
                    return new ResubmissionPreview(repeated,null);
                }
                if(hrReturnedSigning!=null)hrReturnedSigning.assertCurrent(listing,signing,adopted,true);
                ensureProof(current,proof,draft.buyer());
                if(!trustedDraftOwner(listing,current.version(),original))throw denied();
                return new ResubmissionPreview(null,exactReturnForResubmission(listing,signing,hold,expected,original,reporter));
            }));
            if (preview.replay() != null) return preview.replay();
            returned = preview.returned();
            // 原模型没有传入退回号；在同一房源锁内取当前确切独立退回及被退材料，再绑定本次重提。
            target = new ListingSingleSigningResubmissionDayStoreReceipt.Target(listing, binding.version(), signing,
                    input.holdId(), event, expected + 1, returned.returnId(), expected, returned.returnDigest(),
                    expected - 1, returned.priorListingVersion(), returned.priorDigest(), HexFormat.of().formatHex(hash),
                    singlePartyProofDigest(proof));
            prepared = source.prepare(target);
        }
        var frozenReturn = returned;
        var frozenTarget = target;
        var dayProof = prepared;
        return Objects.requireNonNull(transaction.execute(tx -> {
            var current=lockListing(listing,original);
            actor();
            if(current.seller()!=draft.seller())throw conflict();
            if(hrReturnedSigning!=null)hrReturnedSigning.assertCurrent(listing,signing,adopted,false);
            if(hrUnsigned!=null)hrUnsigned.assertContinuation(listing,fromUnsigned);
            var repeated=journal.replay(actor.user(),action,declared.requestId(),hash);
            if(repeated!=null){
                if(hrReturnedSigning!=null)hrReturnedSigning.assertOwnReplay(adopted,repeated);
                return repeated;
            }
            if(proof==null)throw conflict();
            if(hrReturnedSigning!=null)hrReturnedSigning.assertCurrent(listing,signing,adopted,true);
            ensureProof(current,proof,draft.buyer());
            if(dayProof!=null){
                if(!trustedDraftOwner(listing,current.version(),original))throw denied();
                if(!frozenReturn.equals(exactReturnForResubmission(listing,signing,hold,expected,original,reporter))
                        || current.version() != frozenTarget.version()
                        || !singlePartyProofDigest(proof).equals(frozenTarget.partyProofDigest())) throw conflict();
            }
            journal.advance(listing, signing.toString(), hold, expected, ListingSigningRevisionJournal.CORRECTION, PENDING);
            var parties = proof.receipt();
            var receipt = journal.append(listing, signing.toString(), hold, actor.user(), action, declared.requestId(), hash,
                    reason, expected, new ListingSigningRevisionJournal.Facts(facts.signedMs(), facts.price(), facts.evidence(),
                    current.version(), parties.buyer().attestationId(), parties.buyer().identityRevision(),
                    parties.seller().attestationId(), parties.seller().identityRevision()), event.toString());
            if (dayProof != null) {
                source.recordInRevision(dayProof, frozenTarget, actor.user(), actor.broker(), frozenReturn.company(), declared.requestId());
                if(hrReturnedSigning!=null)hrReturnedSigning.recordActual(adopted,receipt);
                ensureProof(current, proof, draft.buyer());
            }
            boolean commissionRevised=commissionTerms!=null&&commissionTerms.recordCorrection(listing,signing.toString(),hold,
                    receipt.registrationRevision(),facts.price(),hash,receipt.recordedAt().toEpochMilli());
            emitSales(com.bkanent.common.sales.SalesBusinessEvent.Kind.SIGNING_CORRECTED,signing.toString(),receipt.eventId(),receipt.recordedAt().toEpochMilli());
            if(commissionRevised){
                // 仅已有独立日票且本次真的追加金额时再核终点；普通合法补正不新增票据门禁。
                if(dayProof!=null)source.requireCurrent(dayProof,frozenTarget);
            }
            return receipt;
        }));
    }

    private ReturnedSigning exactReturnForResubmission(long listing,UUID signing,String hold,long expected,Actor original,Actor reporter){
        if (expected <= 1) throw conflict();
        Long company = AuthzRequestScope.businessIdentity(com.bkanent.common.authz.AuthzContract.COMPANY_IDENTITY);
        if (company == null) throw denied();
        var rows = jdbc.query("""
                SELECT b.event_id,b.request_hash,
                    CASE WHEN b.revision_after=2 THEN d.listing_version ELSE p.listing_version END,
                    CASE WHEN b.revision_after=2 THEN r.request_hash ELSE p.request_hash END
                FROM listing_signing_registration r
                JOIN listing_signing_draft d ON d.draft_id=r.draft_id AND d.listing_id=?
                    AND d.actor_user_id=? AND d.broker_id=?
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
                    AND NOT EXISTS (SELECT 1 FROM listing_signing_collaboration_registration c WHERE c.signing_id=r.signing_id)
                    AND NOT EXISTS (SELECT 1 FROM listing_signing_approval a WHERE a.signing_id=r.signing_id)
                    AND NOT EXISTS (SELECT 1 FROM listing_signing_cancellation c WHERE c.signing_id=r.signing_id)
                """, (rs, index) -> new ReturnedSigning(company, UUID.fromString(rs.getString(1)),
                HexFormat.of().formatHex(rs.getBytes(2)), rs.getLong(3), HexFormat.of().formatHex(rs.getBytes(4))),
                listing,original.user(),original.broker(),signing.toString(),hold,expected,reporter.user(),company);
        if (rows.size() != 1) throw conflict();
        return rows.get(0);
    }

    private record ResubmissionPreview(RevisionReceipt replay, ReturnedSigning returned) {}
    private record ReturnedSigning(long company, UUID returnId, String returnDigest, long priorListingVersion, String priorDigest) {}

    private CorrectionDraft correctionDraft(long listing,UUID signing,Actor original,Actor reporter){
        var rows = jdbc.query("""
                SELECT d.buyer_profile_id,d.seller_profile_id
                FROM listing_signing_registration r JOIN listing_signing_draft d ON d.draft_id=r.draft_id
                WHERE r.signing_id=? AND r.actor_user_id=? AND d.listing_id=? AND d.actor_user_id=? AND d.broker_id=?
                  AND NOT EXISTS (SELECT 1 FROM listing_signing_collaboration_registration c WHERE c.signing_id=r.signing_id)
                """, (r, n) -> new CorrectionDraft(r.getLong(1), r.getLong(2)),
                signing.toString(),reporter.user(),listing,original.user(),original.broker());
        if (rows.isEmpty()) throw denied();
        return rows.get(0);
    }

    private static Facts declaration(Submission input, UUID draftId) {
        return declarationFor(input, "listing-signing:v1", draftId.toString());
    }

    static Facts declarationFor(Submission input, String domain, String reference) {
        if (input == null || !requestId(input.requestId()) || !Boolean.TRUE.equals(input.signedConfirmed())
                || input.signedAt() == null || input.signedAt().isBefore(Instant.EPOCH) || input.signedAt().isAfter(Instant.now())
                || input.signedAt().getNano() % 1_000_000 != 0 || input.declaredPriceYuan() == null
                || input.declaredPriceYuan().scale() < -14 || input.declaredPriceYuan().scale() > 2
                || input.declaredPriceYuan().signum() <= 0
                || input.declaredPriceYuan().compareTo(new BigDecimal("99999999999999.99")) > 0
                || input.evidenceNote() == null || input.evidenceNote().isBlank() || input.evidenceNote().length() > 600
                || input.commissionRatePlanHash()!=null&&!input.commissionRatePlanHash().matches("[a-f0-9]{64}")) throw invalid();
        long signedMs = input.signedAt().toEpochMilli();
        var price = input.declaredPriceYuan().setScale(2, RoundingMode.UNNECESSARY);
        String evidence = input.evidenceNote().strip();
        byte[] hash = HexFormat.of().parseHex(AuthzCanonicalHash.bodyHash(
                (domain + "\n" + reference + "\n" + signedMs + "\n" + price.toPlainString() + "\n" + evidence)
                        .getBytes(StandardCharsets.UTF_8)));
        return new Facts(signedMs, price, evidence, hash);
    }

    private ListingSigningPrecheckService.Binding lockListing(long id, Actor actor) {
        var rows = jdbc.query("""
                SELECT version,owner_customer_id,owner_user_id,broker_id,status,deleted FROM listing_info WHERE id=? FOR UPDATE
                """, (row, n) -> new ListingRow(row.getObject(1, Long.class), row.getObject(2, Long.class),
                row.getObject(3, Long.class), row.getObject(4, Long.class), row.getString(5), row.getInt(6)), id);
        if (rows.isEmpty()) throw denied();
        var row = rows.get(0);
        if (row.deleted() != 0 || !"ON_SALE".equals(row.status()) || row.version() == null || row.seller() == null
                || row.seller() <= 0 || !(row.owner() == null ? Objects.equals(row.broker(), actor.broker())
                : Objects.equals(row.owner(), actor.user()))) throw denied();
        return new ListingSigningPrecheckService.Binding(row.version(), row.seller());
    }

    private static void ensureProof(ListingSigningPrecheckService.Binding current, ListingSigningPrecheckService.CheckedIdentity proof,
                                    long buyer) {
        actor(); // Recheck signed operations inside the transaction, after acquiring the listing row.
        if (!current.equals(proof.binding()) || proof.receipt().buyer().profileId() != buyer
                || proof.receipt().seller().profileId() != current.seller()) throw conflict();
        if (Instant.now().getEpochSecond() >= proof.receipt().expiresAtEpochSecond()) throw new AuthzException(AuthzErrorCode.EXPIRED);
    }

    private Draft draftByRequest(long actor, String id) {
        return findDraft("actor_user_id=? AND request_id=?", actor, id);
    }

    private Draft requireDraft(long listing, String id, long actor) {
        var row = findDraft("actor_user_id=? AND draft_id=? AND listing_id=?", actor, id, listing);
        if (row == null) throw denied();
        return row;
    }

    private Draft findDraft(String where, Object... args) {
        var rows = jdbc.query("""
                SELECT draft_id,listing_id,listing_version,buyer_profile_id,seller_profile_id,actor_user_id,created_ms
                FROM listing_signing_draft WHERE
                """ + where, (r, n) -> new Draft(r.getString(1), r.getLong(2), r.getLong(3),
                r.getLong(4), r.getLong(5), r.getLong(6), r.getLong(7)), args);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Signing signingByRequest(long actor, String requestId) {
        var rows = jdbc.query("""
                SELECT signing_id,draft_id,initial_hold_id,request_hash,registered_ms FROM listing_signing_registration
                WHERE actor_user_id=? AND request_id=?
                """, (r, n) -> new Signing(r.getString(1), r.getString(2), r.getString(3), r.getBytes(4), r.getLong(5)), actor, requestId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static DraftReceipt replayDraft(Draft row, long listing, ListingSigningPrecheckService.Input in) {
        actor();
        if (row.listing() != listing || row.buyer() != in.buyerProfileId() || row.version() != in.expectedVersion()) throw conflict();
        return draftReceipt(row);
    }

    private SigningReceipt replaySubmit(Signing row, Draft draft, byte[] hash,String submittedRatePlanHash) {
        actor();
        if (!row.draft().equals(draft.id()) || !MessageDigest.isEqual(row.hash(), hash)) throw conflict();
        // 同一请求的合同摘要保持既有格式；费率由独立冻结计划原回执精确核对。
        if(commissionRates!=null)commissionRates.requireReplay(row.id(),submittedRatePlanHash);
        else if(submittedRatePlanHash!=null)throw conflict();
        return signingReceipt(row, draft);
    }

    private static DraftReceipt draftReceipt(Draft row) {
        return new DraftReceipt(row.id(), row.listing(), row.version(), Instant.ofEpochMilli(row.created()), "DRAFT");
    }
    private static SigningReceipt signingReceipt(Signing row, Draft draft) {
        // Original declaration receipt, not the current business state after a later review or cancellation.
        return new SigningReceipt(row.id(), draft.id(), draft.listing(), row.hold(), 1, Instant.ofEpochMilli(row.registered()), PENDING);
    }

    private static Actor actor() {
        AuthzRequestScope.requireOperation(WRITE);
        AuthzRequestScope.requireOperation(ListingSigningIdentityRequest.OPERATION);
        AuthzRequestScope.requireOperation(ListingSigningIdentityRequest.CUSTOMER_OPERATION);
        return new Actor(AuthzRequestScope.actorId(), AuthzRequestScope.requireBrokerIdentity());
    }
    private static boolean requestId(String id) { return id != null && id.matches("[A-Za-z0-9._:-]{1,96}"); }
    private static AuthzException invalid() { return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT); }
    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }

    public record Submission(String requestId, Boolean signedConfirmed, Instant signedAt, BigDecimal declaredPriceYuan,
                             String evidenceNote,String commissionRatePlanHash) {
        public Submission(String requestId,Boolean signedConfirmed,Instant signedAt,BigDecimal declaredPriceYuan,String evidenceNote){
            this(requestId,signedConfirmed,signedAt,declaredPriceYuan,evidenceNote,null);
        }
    }
    public record RevisionReceipt(String eventId, long listingId, String signingId, String holdId,
                                  long registrationRevision, Instant recordedAt, String status) { }
    public record Correction(UUID holdId, Long expectedRegistrationRevision, String reason, Submission declaration) { }
    private record CorrectionDraft(long buyer, long seller) { }
    public record DraftReceipt(String draftId, long listingId, long listingVersion, Instant createdAt, String status) {}
    public record SigningReceipt(String signingId, String draftId, long listingId, String holdId, long registrationRevision,
                                 Instant registeredAt, String originalStatus) {}
    private record Actor(long user, long broker) {}
    private record Draft(String id, long listing, long version, long buyer, long seller, long actor, long created) {}
    record Signing(String id, String draft, String hold, byte[] hash, long registered) {}
    private record ListingRow(Long version, Long seller, Long owner, Long broker, String status, int deleted) {}
    record Facts(long signedMs, BigDecimal price, String evidence, byte[] hash) {}
    private ListingSalesEventOutbox salesEvents;
    @org.springframework.beans.factory.annotation.Autowired
    void bindSalesEvents(ListingSalesEventOutbox value){salesEvents=value;}
    private void emitSales(com.bkanent.common.sales.SalesBusinessEvent.Kind kind,String signing,String fact,long recorded){
        if(salesEvents!=null)salesEvents.append(kind,signing,fact,recorded);
    }
}
