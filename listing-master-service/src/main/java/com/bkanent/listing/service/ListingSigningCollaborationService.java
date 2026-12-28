package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import com.bkanent.listing.authorization.ListingSigningBrokerPairClient;
import com.bkanent.listing.customer.ListingSigningIdentityClient;
import com.bkanent.common.rag.ListingSigningBuyerRequest;
import com.bkanent.common.rag.ListingSigningSellerRequest;
import com.bkanent.common.rpc.ListingSigningIdentityReceipt;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@Service
public class ListingSigningCollaborationService {
    private static final Duration INVITATION_LIFETIME = Duration.ofHours(24);
    private static final long INVITATION_VERSION = 1;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final TransactionTemplate hrRegistrationTx;
    private final ListingSigningBrokerPairClient auth;
    private final ListingSigningIdentityClient identities;
    private final Clock clock;
    private final boolean enabled;
    private ListingSigningWaitlist waitlist;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindWaitlist(ListingSigningWaitlist actual){waitlist=actual;}
    private ListingCollaborationRegistrationDayStoreProvenance registrationDayStore;
    private ListingCommissionTerms commissionTerms;
    private ListingCommissionRateService commissionRates;
    @org.springframework.beans.factory.annotation.Autowired
    void bindCommissionRates(ListingCommissionRateService value){commissionRates=value;}
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindListingCommissionTerms(ListingCommissionTerms value){commissionTerms=value;}
    private ListingHrCollaborationOrigin hrOriginal;
    private ListingHrCollaborationBuyer hrBuyer;
    private ListingHrPendingSigning hrRegisteredPending;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindHrRegisteredPending(ListingHrPendingSigning handler){hrRegisteredPending=handler;}
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindHrCollaborationBuyer(ListingHrCollaborationBuyer candidate){hrBuyer=candidate;}
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindHrCollaborationOrigin(ListingHrCollaborationOrigin candidate){hrOriginal=candidate;}

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setCollaborationRegistrationDayStore(ListingCollaborationRegistrationDayStoreProvenance source) {
        this.registrationDayStore = source;
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ListingSigningCollaborationService(JdbcTemplate jdbc, PlatformTransactionManager tx, ListingSigningBrokerPairClient auth,
            ListingSigningIdentityClient identities, @Value("${listing.signing-collaboration.enabled:false}") boolean enabled) {
        this(jdbc, tx, auth, identities, enabled, Clock.systemUTC());
    }

    ListingSigningCollaborationService(JdbcTemplate jdbc, PlatformTransactionManager tx, ListingSigningBrokerPairClient auth,
                                      ListingSigningIdentityClient identities, boolean enabled, Clock clock) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(tx);
        this.hrRegistrationTx=new TransactionTemplate(tx);
        this.hrRegistrationTx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_SERIALIZABLE);
        this.auth = auth;
        this.identities = identities;
        this.enabled = enabled;
        this.clock = clock;
    }

    private ListingHrScopeAdmission hrIntake;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindHrScopeAdmission(ListingHrScopeAdmission actual){hrIntake=actual;}

    public View invite(long listingId, Invite input) {
        var actor = actor();
        AuthzRequestScope.requireOperation(SigningBrokerPair.INVITE);
        if (listingId <= 0 || input == null || input.buyerUserId() == null || input.buyerUserId() <= 0
                || input.expectedListingVersion() == null || input.expectedListingVersion() < 0 || input.requestId() == null
                || !input.requestId().matches("[A-Za-z0-9._:-]{1,96}")) throw invalid();
        if (input.buyerUserId() == actor.user()) throw denied();

        // 先核当前房源归属，不能借发起接口查询其他公司的人员。
        var before = listing(listingId, false);
        requireSeller(before, actor.user());
        if (!before.version().equals(input.expectedListingVersion())) throw conflict();
        var gate=hrIntake;
        var pair = auth.check(new SigningBrokerPair.Request(listingId,before.version(),input.buyerUserId(),true,gate!=null));
        return Objects.requireNonNull(tx.execute(status -> {
            if(gate!=null)gate.locks(actor.user(),input.buyerUserId());
            var current = listing(listingId, true);
            AuthzRequestScope.requireOperation(SigningBrokerPair.INVITE);
            requireSeller(current, actor.user());
            if (!current.equals(before)) throw conflict();
            checkPair(pair, actor, true);
            var previous = byRequest(actor.user(), input.requestId());
            if (previous != null) {
                if (previous.listing() != listingId || previous.buyer() != input.buyerUserId()) throw conflict();
                requireCurrent(previous, current, pair);
                return view(previous);
            }
            var sellerScope=gate==null?null:gate.original(actor.user());
            var buyerScope=gate==null?null:gate.buyer(input.buyerUserId(),pair);
            if(gate!=null){gate.allowCreation(sellerScope);gate.allowCreation(buyerScope);}
            long created = clock.millis();
            var row = new Collaboration(UUID.randomUUID(), listingId, current.version(), current.sellerProfile(),
                    actor.user(), input.buyerUserId(), pair.sellerBrokerId(), pair.buyerBrokerId(),
                    pair.companyId(), created, created + INVITATION_LIFETIME.toMillis());
            // 此表只记协作。没有签约登记、主位、客户档案写入或对外通知。
            try {
                jdbc.update("""
                        INSERT INTO listing_signing_collaboration(collaboration_id,listing_id,listing_version,seller_profile_id,
                            seller_user_id,buyer_user_id,seller_broker_id,buyer_broker_id,company_id,request_id,created_ms,expires_ms)
                        VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                        """, row.id().toString(), row.listing(), row.listingVersion(), row.sellerProfile(), row.seller(), row.buyer(),
                        row.sellerBroker(), row.buyerBroker(), row.company(), input.requestId(), row.created(), row.expires());
            } catch (DuplicateKeyException race) {
                throw conflict();
            }
            if(gate!=null){
                gate.record(sellerScope,ListingHrScopeAdmission.Kind.COLLAB_SELLER,row.id().toString());
                gate.record(buyerScope,ListingHrScopeAdmission.Kind.COLLAB_BUYER,row.id().toString());
                checkPair(pair,actor,true);
            }
            return view(row);
        }));
    }

    public View read(long listingId, UUID id) {
        var actor = actor();
        if (listingId <= 0 || id == null) throw invalid();
        // 精确参与人和公司先进入查询条件；同店、管理员身份都不是本笔读取授权。
        var rows = jdbc.query(SELECT + """
                WHERE collaboration_id=? AND listing_id=? AND company_id=? AND (seller_user_id=? OR buyer_user_id=?)
                """, this::map, id.toString(), listingId, actor.company(), actor.user(), actor.user());
        if (rows.isEmpty()) throw denied();
        var row = rows.get(0);
        boolean seller = row.seller() == actor.user();
        String operation = seller ? SigningBrokerPair.INVITE : SigningBrokerPair.RECEIVE;
        AuthzRequestScope.requireOperation(operation);
        if (clock.millis() >= row.expires()) throw expired();
        var pair = auth.check(new SigningBrokerPair.Request(listingId, row.listingVersion(),
                seller ? row.buyer() : row.seller(), seller));
        return Objects.requireNonNull(tx.execute(status -> {
            var current = listing(listingId, true);
            AuthzRequestScope.requireOperation(operation);
            checkPair(pair, actor, seller);
            requireCurrent(row, current, pair);
            return view(row);
        }));
    }

    public BuyerConfirmation confirmBuyer(long listingId, UUID id, BuyerInput input) {
        if (input == null || input.buyerProfileId() == null || input.buyerProfileId() <= 0) throw invalid();
        if(hrBuyer!=null&&id!=null&&hrBuyer.exact(listingId,id,false)!=null)return confirmHrBuyer(listingId,id,input);
        return buyerReceipt(confirmSide(Side.BUYER, listingId, id, input.expectedCollaborationVersion(),
                input.requestId(), input.buyerProfileId()));
    }

    public SellerConfirmation confirmSeller(long listingId, UUID id, SellerInput input) {
        if (input == null) throw invalid();
        return sellerReceipt(confirmSide(Side.SELLER, listingId, id, input.expectedCollaborationVersion(),
                input.requestId(), null));
    }

    public BuyerConfirmation readBuyerConfirmation(long listingId, UUID id) {
        if(hrBuyer!=null&&id!=null&&hrBuyer.exact(listingId,id,false)!=null)return readHrBuyer(listingId,id);
        return buyerReceipt(readSide(Side.BUYER, listingId, id));
    }

    public SellerConfirmation readSellerConfirmation(long listingId, UUID id) {
        return sellerReceipt(readSide(Side.SELLER, listingId, id));
    }

    public RegistrationQualification recheckRegistration(long listingId, UUID id, long expectedVersion) {
        var check = prepareRegistration(listingId, id, expectedVersion, false);
        return Objects.requireNonNull(tx.execute(status -> {
            lockRegistration(check, false);
            // 此结果不带凭据，不登记、不占主位；正式写入须重做当前复核。
            var row=check.row();
            // 已有真实签约资格仅得到本单能否发起的必要门禁，不授费率详情或改价权限。
            var rates=commissionRates==null?null:Objects.requireNonNull(commissionRates.qualification(listingId,"COLLABORATION",id.toString(),
                    row.listingVersion(),check.grant().receipt().companyId(),check.hr()==null?row.buyer():check.hr().receiver(),
                    check.grant().receipt().buyerBrokerId(),row.seller(),row.sellerBroker()));
            return new RegistrationQualification(id, listingId, expectedVersion, "QUALIFICATIONS_RECHECKED",
                    rates==null||rates.ready(),rates==null?null:rates.planHash());
        }));
    }

    public java.util.Optional<CurrentRegistration> readRegistration(long listingId, UUID id) {
        if (listingId <= 0 || id == null) throw invalid();
        var actor = actor();
        requireRegistrationCheck(true);
        // 仅沿本人卖方协作的消费关联查原单，不从当前主位反向推定签约号。
        var rows = jdbc.query("""
                SELECT r.signing_id,r.registration_revision,r.status,
                    CASE WHEN h.hold_id IS NOT NULL THEN TRUE ELSE FALSE END AS primary_active
                FROM listing_signing_collaboration c
                JOIN listing_info l ON l.id=c.listing_id AND l.deleted=0
                    AND l.owner_user_id=c.seller_user_id AND l.owner_customer_id=c.seller_profile_id
                LEFT JOIN listing_signing_collaboration_registration x
                    ON x.collaboration_id=c.collaboration_id AND x.collaboration_version=?
                LEFT JOIN listing_signing_registration r ON r.signing_id=x.signing_id AND r.actor_user_id=c.seller_user_id
                    AND r.registered_company_id=c.company_id
                    AND EXISTS (SELECT 1 FROM listing_signing_draft d WHERE d.draft_id=r.draft_id
                        AND d.listing_id=c.listing_id AND d.actor_user_id=c.seller_user_id
                        AND d.broker_id=c.seller_broker_id AND d.seller_profile_id=c.seller_profile_id)
                LEFT JOIN listing_signing_primary_hold h ON h.listing_id=c.listing_id
                    AND h.signing_id=r.signing_id AND h.hold_id=r.initial_hold_id
                WHERE c.collaboration_id=? AND c.listing_id=? AND c.company_id=?
                    AND c.seller_user_id=? AND c.seller_broker_id=?
                """, (r, n) -> new CurrentRegistration(id, listingId, r.getString(1), r.getLong(2),
                r.getString(3), r.getBoolean(4)), INVITATION_VERSION, id.toString(), listingId,
                actor.company(), actor.user(), actor.broker());
        requireRegistrationCheck(true);
        if (rows.size() != 1) throw denied();
        var registration = rows.get(0);
        if (registration.signingId() == null) return java.util.Optional.empty();
        if(hrRegisteredPending!=null&&"PENDING_REVIEW".equals(registration.status())
                &&hrRegisteredPending.originalPendingViewMoved(listingId,UUID.fromString(registration.signingId()),actor.user()))throw denied();
        // 已解除的旧单可读真实取消状态；丢失主位却仍标为审批的矛盾数据不作为现行结果。
        if (registration.registrationRevision() <= 0 || registration.status() == null
                || !java.util.Set.of("PENDING_REVIEW", "CORRECTION_REQUIRED", "APPROVED", "CANCELLED").contains(registration.status())
                || registration.primaryHoldActive() == "CANCELLED".equals(registration.status())) throw conflict();
        return java.util.Optional.of(registration);
    }

    public ListingSigningWaitlist.Receipt enqueueWaitlist(long listingId,UUID id,ListingSigningWaitlist.Admission in){
        if(waitlist==null||in==null||in.expectedVersion()==null||!ListingSigningWaitlist.validKey(in.requestId()))throw invalid();
        var checked=prepareSide(Side.BUYER,listingId,id,in.expectedVersion(),null);
        var row=checked.row();
        var bought=confirmationFor(row,Side.BUYER);
        var sold=confirmationFor(row,Side.SELLER);
        if(bought==null||sold==null||sold.profile()!=row.sellerProfile()||bought.profile()==sold.profile())throw conflict();
        var current=verifySide(Side.BUYER,row,in.requestId(),bought.profile()).requireLiveFor(bought.profile());
        if(!matches(bought,current))throw conflict();
        // 独立双方原确认只证明入队资格，不占第二份主位，也不复用为日后的签约。
        return waitlist.enqueue(new ListingSigningWaitlist.Intake(id,com.bkanent.common.authz.SigningWaitlistQualification.Mode.DUAL,
                listingId,row.listingVersion(),row.seller(),row.sellerBroker(),waitlistParty(bought),waitlistParty(sold),
                Math.min(row.expires(),Math.multiplyExact(checked.pair().expiresAtEpochSecond(),1000L)),
                hash("dual-waitlist:v1\n"+id+"\n"+confirmationDigest(bought)+"\n"+confirmationDigest(sold))),in.requestId());
    }
    private static com.bkanent.common.authz.SigningWaitlistQualification.Party waitlistParty(Confirmed party){
        return new com.bkanent.common.authz.SigningWaitlistQualification.Party(party.profile(),party.attestation(),party.revision());
    }
    private UUID waitlistPromotion(RegistrationCheck check){
        if(waitlist==null)return null;
        var row=check.row();
        return waitlist.registrationHold(row.listing(),com.bkanent.common.authz.SigningWaitlistQualification.Mode.DUAL,
                check.buyer().profile(),check.seller().profile(),check.hr()==null?row.buyer():check.hr().receiver(),
                check.grant().receipt().buyerBrokerId(),waitlistParty(check.buyer()),waitlistParty(check.seller()));
    }

    public FormalReceipt register(long listingId, UUID id, RegistrationInput input) {
        if (listingId <= 0 || id == null || input == null || input.expectedCollaborationVersion() == null
                || input.expectedCollaborationVersion() <= 0) throw invalid();
        requireRegistrationCheck(true);
        var facts = ListingSigningRegistrationService.declarationFor(new ListingSigningRegistrationService.Submission(
                input.requestId(), input.signedConfirmed(), input.signedAt(), input.declaredPriceYuan(), input.evidenceNote(),input.commissionRatePlanHash()),
                "listing-signing-collaboration:v1", id + "\n" + input.expectedCollaborationVersion());
        // 只给确已交接的原卖方回读原登记回执。客户经办已转，不能以新写核验来决定旧回执是否存在。
        var originalReplay=readAdoptedOriginalReceipt(listingId,id,input,facts);
        if(originalReplay!=null)return originalReplay;
        // 新登记仍必须在本次写请求复核；另一次 GET 的成功状态不构成登记凭据。
        var check = prepareRegistration(listingId, id, input.expectedCollaborationVersion(), true);
        var registrationTx=check.hr()==null?tx:hrRegistrationTx;
        var source = registrationDayStore;
        UUID draftId = UUID.randomUUID();
        UUID signingId = UUID.randomUUID();
        UUID promoted=waitlist==null?null:registrationTx.execute(status->{
            lockRegistration(check,true);
            if(replayOrAssertNew(check.row(),input.requestId(),facts.hash(),input.commissionRatePlanHash())!=null)return null;
            return waitlistPromotion(check);
        });
        UUID holdId=promoted==null?UUID.randomUUID():promoted;
        ListingCollaborationRegistrationDayStoreReceipt.Target target = null;
        ListingCollaborationRegistrationDayStoreProvenance.Prepared prepared = null;
        ListingCommissionRateService.PreparedFreeze ratePrepared=null;
        if (source != null) {
            var previous = registrationTx.execute(status -> {
                lockRegistration(check, true);
                return replayOrAssertNew(check.row(), input.requestId(), facts.hash(),input.commissionRatePlanHash());
            });
            if (previous != null) return previous;
            if(commissionRates!=null&&commissionTerms!=null&&commissionTerms.freezeEnabled()){
                var row=check.row();
                ratePrepared=commissionRates.prepareFreeze(listingId,"COLLABORATION",id.toString(),row.listingVersion(),
                        check.grant().receipt().companyId(),check.hr()==null?row.buyer():check.hr().receiver(),
                        check.grant().receipt().buyerBrokerId(),row.seller(),row.sellerBroker(),input.commissionRatePlanHash());
            }

            // 日票只属于卖方这次提交；既有资格与两侧本人确切确认始终独立复核。
            target = dayTarget(check, facts, draftId, signingId, holdId,commissionTerms!=null&&commissionTerms.freezeEnabled());
            prepared = source.prepare(target);
        }
        var dayProof = prepared;
        var rateProof=ratePrepared;
        var frozenTarget = target;
        return Objects.requireNonNull(registrationTx.execute(status -> {
            lockRegistration(check, true);
            var old = replayOrAssertNew(check.row(), input.requestId(), facts.hash(),input.commissionRatePlanHash());
            if (old != null) return old;
            if(commissionTerms!=null)commissionTerms.requireDayProof(dayProof);
            if(waitlist==null)ListingSigningWaitlist.failIfDisabledWithActiveOrders(jdbc,listingId);
            if(!Objects.equals(promoted,waitlistPromotion(check)))throw conflict();
            var row = check.row();
            String draft = draftId.toString();
            ListingCommissionRateService.Selection selected=null;
            if(commissionTerms!=null&&commissionTerms.freezeEnabled()&&dayProof!=null){
                var ticket=dayProof.receipt();
                long buyerActor=check.hr()==null?row.buyer():check.hr().receiver();
                long buyerBroker=check.grant().receipt().buyerBrokerId();
                if(!ticket.target().hasBuyer()||ticket.target().buyerActor()!=buyerActor
                        ||ticket.target().buyerBroker()!=buyerBroker||ticket.buyerCurrent()==null)throw conflict();
                // 费率审批用双方实时所属店；原业绩门店仍取实际签约自然日的归属票据。
                if(commissionRates!=null)selected=Objects.requireNonNull(commissionRates.freezeSelection(listingId,"COLLABORATION",id.toString(),
                        row.listingVersion(),check.grant().receipt().companyId(),buyerActor,buyerBroker,ticket.buyerCurrent(),
                        row.seller(),row.sellerBroker(),ticket.current(),input.commissionRatePlanHash(),signingId.toString(),rateProof));
                else if(input.commissionRatePlanHash()!=null)throw conflict();
            }else{
                if(commissionRates!=null)commissionRates.requireNoPlanIfFreezeDisabled(listingId,"COLLABORATION",id.toString(),input.commissionRatePlanHash());
                else if(input.commissionRatePlanHash()!=null)throw conflict();
            }
            try {
                // 内部草稿仅兼容既有审核和签约读模型，在本事务里与登记、主位同时出现。
                jdbc.update("""
                        INSERT INTO listing_signing_draft(draft_id,listing_id,listing_version,buyer_profile_id,seller_profile_id,
                            actor_user_id,broker_id,request_id,created_ms) VALUES (?,?,?,?,?,?,?,?,?)
                        """, draft, listingId, row.listingVersion(), check.buyer().profile(), check.seller().profile(),
                        row.seller(), row.sellerBroker(), "@collab:" + draft, clock.millis());
                var signing = ListingSigningRegistrationService.persistPrimary(jdbc, listingId, draft, row.seller(),
                        input.requestId(), facts, check.buyer().attestation(), check.buyer().revision(), check.seller().attestation(),
                        check.seller().revision(), check.grant().receipt().companyId(), signingId.toString(), holdId.toString());
                if(waitlist!=null)waitlist.registrationCommitted(listingId,promoted,signing.id());
                jdbc.update("""
                        INSERT INTO listing_signing_collaboration_registration(collaboration_id,signing_id,collaboration_version)
                        VALUES (?,?,?)
                        """, id.toString(), signing.id(), INVITATION_VERSION);
                if(check.hr()!=null)hrBuyer.persistRegistration(check.hr(),check.currentBuyer(),signing.id());
                boolean commissionFrozen=false;
                if (dayProof != null) {
                    source.recordInRegistration(dayProof, frozenTarget, row.seller(), row.sellerBroker(),
                            check.grant().receipt().companyId(), input.requestId());
                    if(commissionTerms!=null && commissionTerms.freezeEnabled()){
                        var ticket=dayProof.receipt();
                        long buyerActor=check.hr()==null?row.buyer():check.hr().receiver();
                        long buyerBroker=check.grant().receipt().buyerBrokerId();
                        // 买侧必须取实际登记时本人日票；邀请当时的归属不是佣金来源。
                        if(!ticket.target().hasBuyer()||ticket.target().buyerActor()!=buyerActor
                                ||ticket.target().buyerBroker()!=buyerBroker||ticket.buyerAttributed()==null)throw conflict();
                        commissionFrozen=commissionTerms.freeze(listingId,signing.id(),signing.hold(),check.grant().receipt().companyId(),
                                ticket.day(),buyerActor,buyerBroker,ticket.buyerAttributed(),row.seller(),row.sellerBroker(),
                                ticket.attributed(),facts.price(),facts.hash(),ticket.signature(),signing.registered(),
                                selected==null?ListingCommissionTerms.DEFAULT_RATE_BPS:selected.buyerRateBps(),
                                selected==null?ListingCommissionTerms.DEFAULT_RATE_BPS:selected.sellerRateBps());
                    }
                }
                emitSales(com.bkanent.common.sales.SalesBusinessEvent.Kind.SIGNED,signing.id(),signing.id(),signing.registered());
                // 写入耗时过长时回滚，不留下内部草稿、登记或主位中的任一部分。
                requireRegistrationCheck(true);
                checkPair(check.grant().receipt(), check.actor(), true);
                if (clock.millis() >= row.expires() || Instant.now().getEpochSecond() >= check.verifiedUntil()) throw expired();
                if(commissionFrozen){
                    source.requireCurrent(dayProof,frozenTarget);
                    if(commissionRates!=null)commissionRates.requireFreezeCurrent(rateProof);
                }
                return new FormalReceipt(id, listingId, signing.id(), signing.hold(), 1,
                        Instant.ofEpochMilli(signing.registered()), "PENDING_REVIEW");
            } catch (DuplicateKeyException race) {
                throw conflict();
            }
        }));
    }

    private FormalReceipt readAdoptedOriginalReceipt(long listingId,UUID id,RegistrationInput input,ListingSigningRegistrationService.Facts facts){
        var pending=hrRegisteredPending;
        if(pending==null||!pending.handlesOriginalDual())return null;
        var actor=actor();
        var row=sideCollaboration(listingId,id,actor,Side.SELLER,false);
        var recorded=registrationFor(row);
        if(recorded==null||recorded.hash()==null||recorded.hash().length!=32
                ||!pending.requireOriginalDualReceipt(listingId,UUID.fromString(recorded.signing()),id,actor.user(),actor.broker(),actor.company(),
                   HexFormat.of().formatHex(recorded.hash())))return null;
        if(clock.millis()>=row.expires())throw expired(); // 不延长原有本人重放窗；交接资格只核原登记时刻。
        requireListingBinding(row,listing(listingId,false));
        requireRegistrationCheck(true);
        if(input.expectedCollaborationVersion()!=INVITATION_VERSION||!recorded.request().equals(input.requestId())
                ||!MessageDigest.isEqual(recorded.hash(),facts.hash()))throw conflict();
        requireRateReplay(recorded.signing(),input.commissionRatePlanHash());
        // 只返回持久的原键与主位引用，完全不进入登记写事务或新客户核验。
        return new FormalReceipt(id,listingId,recorded.signing(),recorded.hold(),INVITATION_VERSION,Instant.ofEpochMilli(recorded.at()),"PENDING_REVIEW");
    }

    private void requireRateReplay(String signing,String submittedRatePlanHash){
        if(commissionRates!=null)commissionRates.requireReplay(signing,submittedRatePlanHash);
        else if(submittedRatePlanHash!=null)throw conflict();
    }

    private FormalReceipt replayOrAssertNew(Collaboration row, String request, byte[] hash,String submittedRatePlanHash) {
        var old = registrationFor(row);
        if (old != null) {
            // 已消费的同一原件回旧回执，既不新取日票也不恢复已释放的主位。
            if (!old.request().equals(request) || !MessageDigest.isEqual(old.hash(), hash)) throw conflict();
            requireRateReplay(old.signing(),submittedRatePlanHash);
            return new FormalReceipt(row.id(), row.listing(), old.signing(), old.hold(), 1,
                    Instant.ofEpochMilli(old.at()), "PENDING_REVIEW");
        }
        if (Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM listing_signing_primary_hold WHERE listing_id=?)", Boolean.class, row.listing()))) throw conflict();
        return null;
    }

    private static ListingCollaborationRegistrationDayStoreReceipt.Target dayTarget(RegistrationCheck checked,
            ListingSigningRegistrationService.Facts facts, UUID draft, UUID signing, UUID hold, boolean freeze) {
        var row = checked.row();
        String invitation = hash("dual-registration-invitation:v1\n" + row.id() + ":" + row.listing() + ":"
                + row.listingVersion() + ":" + row.seller() + ":" + row.buyer() + ":" + row.sellerBroker() + ":"
                + row.buyerBroker() + ":" + row.company() + ":" + row.created() + ":" + row.expires());
        String confirmations = hash("dual-registration-party-confirmations:v1\n" + confirmationDigest(checked.seller())
                + "\n" + confirmationDigest(checked.buyer())
                +(checked.hr()==null?"":"\n"+ListingHrCollaborationBuyer.commitment(checked.hr(),checked.currentBuyer())));
        if(freeze)return new ListingCollaborationRegistrationDayStoreReceipt.Target(row.listing(),row.listingVersion(),row.id(),
                INVITATION_VERSION,draft,signing,hold,invitation,HexFormat.of().formatHex(facts.hash()),confirmations,
                checked.hr()==null?row.buyer():checked.hr().receiver(),checked.grant().receipt().buyerBrokerId());
        return new ListingCollaborationRegistrationDayStoreReceipt.Target(row.listing(), row.listingVersion(), row.id(),
                INVITATION_VERSION, draft, signing, hold, invitation, HexFormat.of().formatHex(facts.hash()), confirmations);
    }

    private static String confirmationDigest(Confirmed party) {
        return hash(party.profile() + ":" + party.attestation() + ":" + party.revision() + ":"
                + party.request() + ":" + party.confirmed());
    }

    private static String hash(String data) {
        return AuthzCanonicalHash.bodyHash(data.getBytes(StandardCharsets.US_ASCII));
    }

    private RegistrationCheck prepareRegistration(long listingId, UUID id, long expectedVersion, boolean write) {
        var actor = actor();
        requireRegistrationCheck(write);
        if (listingId <= 0 || id == null || expectedVersion <= 0) throw invalid();
        var row = sideCollaboration(listingId, id, actor, Side.SELLER, false);
        // 接手时只能消费本案新买方确认，不能回退旧买方。
        var hr=hrBuyer==null?null:hrBuyer.exact(listingId,id,false);
        if(hr!=null)hrBuyer.requireVisible(hr);
        if (clock.millis() >= row.expires()) throw expired();
        if (expectedVersion != INVITATION_VERSION) throw conflict();
        var before = listing(listingId, false);
        requireListingBinding(row, before);
        var seller = confirmationFor(row, Side.SELLER);
        var currentBuyer=hr==null?null:hrBuyer.confirmation(hr);
        var buyer=hr==null?confirmationFor(row,Side.BUYER):currentBuyer==null?null:
                new Confirmed(currentBuyer.profile(),currentBuyer.attestation(),currentBuyer.rev(),currentBuyer.request(),currentBuyer.at());
        if (seller == null || buyer == null || seller.profile() != row.sellerProfile() || seller.profile() == buyer.profile()) {
            throw conflict();
        }
        // 对方和两个核验引用均从本笔存档取，不接受页面提交的档案或授权。
        var request = new SigningRegistrationQualification.Request(listingId, row.listingVersion(), id.toString(),
                expectedVersion,hr==null?row.buyer():hr.receiver(),fact(seller),fact(buyer),hr==null?null:
                new SigningRegistrationQualification.HrBuyerScope(hr.shop(),hr.target(),ListingHrCollaborationBuyer.commitment(hr,currentBuyer)),
                write&&registrationFor(row)==null?actualProject(listingId,row.listingVersion()):null);
        var grant = auth.checkRegistration(request);
        checkPair(grant.receipt(), actor, true);
        requireRegistrationPair(row,before,grant.receipt(),hr);
        long verifiedUntil = identities.verifyRegistrationQualification(request, grant);
        return new RegistrationCheck(actor, row, buyer, seller, grant, verifiedUntil,hr,currentBuyer);
    }

    private void lockRegistration(RegistrationCheck check, boolean write) {
        var row = check.row();
        var current = listing(row.listing(), true);
        var locked = sideCollaboration(row.listing(), row.id(), check.actor(), Side.SELLER, true);
        var hr=hrBuyer==null?null:hrBuyer.exact(row.listing(),row.id(),true);
        if(!Objects.equals(check.hr(),hr))throw conflict();
        if(hr!=null){
            hrBuyer.requireVisible(hr);
            if(!Objects.equals(check.currentBuyer(),hrBuyer.confirmation(hr)))throw conflict();
        }
        if (!locked.equals(row)) throw conflict();
        requireRegistrationCheck(write);
        checkPair(check.grant().receipt(), check.actor(), true);
        requireRegistrationPair(locked,current,check.grant().receipt(),hr);
        if (!check.seller().equals(confirmationFor(row, Side.SELLER))
                ||hr==null&&!check.buyer().equals(confirmationFor(row, Side.BUYER))) {
            throw conflict();
        }
        if (Instant.now().getEpochSecond() >= check.verifiedUntil()) throw expired();
    }

    private StoredRegistration registrationFor(Collaboration row) {
        var rows = jdbc.query("""
                SELECT r.actor_user_id,d.listing_id,d.broker_id,c.collaboration_version,r.signing_id,r.initial_hold_id,
                       r.request_id,r.request_hash,r.registered_ms
                FROM listing_signing_collaboration_registration c JOIN listing_signing_registration r ON r.signing_id=c.signing_id
                JOIN listing_signing_draft d ON d.draft_id=r.draft_id WHERE c.collaboration_id=?
                """, (r, n) -> {
                    if (r.getLong(1) != row.seller() || r.getLong(2) != row.listing() || r.getLong(3) != row.sellerBroker()
                            || r.getLong(4) != INVITATION_VERSION) throw conflict();
                    return new StoredRegistration(r.getString(5), r.getString(6), r.getString(7), r.getBytes(8), r.getLong(9));
                }, row.id().toString());
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static void requireRegistrationCheck(boolean write) {
        SigningRegistrationQualification.SELLER_OPERATIONS.forEach(AuthzRequestScope::requireOperation);
        // Auth 随后核当前卖方权限版本等同于本次签名版本；撤回写权限的旧请求不得通过。
        if (write) AuthzRequestScope.requireOperation(SigningRegistrationQualification.REGISTER);
    }

    private static SigningRegistrationQualification.PartyFact fact(Confirmed confirmed) {
        return new SigningRegistrationQualification.PartyFact(confirmed.profile(), confirmed.attestation(), confirmed.revision());
    }

    private SideResult confirmSide(Side side, long listingId, UUID id, Long version, String requestId, Long selectedBuyer) {
        if (version == null || version <= 0 || requestId == null || !requestId.matches("[A-Za-z0-9._:-]{1,96}")) throw invalid();
        var scope = prepareSide(side, listingId, id, version, selectedBuyer);
        var row = scope.row();
        // 卖方档案只能来自刚核对的挂牌绑定，客户端不传档案号。
        long profile = side == Side.SELLER ? row.sellerProfile() : selectedBuyer;
        var verified = verifySide(side, row, requestId, profile,side==Side.BUYER&&confirmationFor(row,side)==null);
        return Objects.requireNonNull(tx.execute(status -> {
            lockSide(scope);
            var proof = verified.requireLiveFor(profile);
            var previous = confirmationFor(row, side);
            if (previous != null) {
                // 同一请求、同一份仍有效核验才回原回执；不替换首次确认。
                if (!previous.request().equals(requestId) || !matches(previous, proof)) throw conflict();
                return result(row, side, previous.confirmed());
            }
            long now = clock.millis();
            try {
                jdbc.update("""
                        INSERT INTO listing_signing_%1$s_confirmation(collaboration_id,collaboration_version,%1$s_user_id,
                            %1$s_profile_id,%1$s_attestation_id,%1$s_identity_revision,request_id,confirmed_ms)
                        VALUES (?,?,?,?,?,?,?,?)
                        """.formatted(side.column), id.toString(), INVITATION_VERSION, scope.actor().user(), proof.profileId(),
                        proof.attestationId(), proof.identityRevision(), requestId, now);
            } catch (DuplicateKeyException race) {
                throw conflict();
            }
            if(hrOriginal!=null)hrOriginal.record(row.listing(),row.id(),INVITATION_VERSION,side.column,
                    scope.actor().user(),scope.actor().broker(),row.company(),scope.pair().signature(),requestId,now,proof);
            return result(row, side, now);
        }));
    }

    private SideResult readSide(Side side, long listingId, UUID id) {
        var scope = prepareSide(side, listingId, id, null, null);
        var row = scope.row();
        var previous = confirmationFor(row, side);
        // 刷新不用页面保留请求号；只复查本人一侧，历史凭据不能证明现时有效。
        var proof = previous == null ? null : verifySide(side, row, previous.request(), previous.profile());
        return Objects.requireNonNull(tx.execute(status -> {
            lockSide(scope);
            if (!Objects.equals(previous, confirmationFor(row, side))) throw conflict();
            if (previous == null) return result(row, side, null);
            if (!matches(previous, proof.requireLiveFor(previous.profile()))) throw conflict();
            return result(row, side, previous.confirmed());
        }));
    }

    private BuyerConfirmation confirmHrBuyer(long listingId,UUID id,BuyerInput in){
        if(in.expectedCollaborationVersion()==null||in.expectedCollaborationVersion()!=INVITATION_VERSION||in.requestId()==null
                ||!in.requestId().matches("[A-Za-z0-9._:-]{1,96}"))throw invalid();
        return hrBuyerWork(listingId,id,in);
    }
    private BuyerConfirmation readHrBuyer(long listingId,UUID id){return hrBuyerWork(listingId,id,null);}
    private BuyerConfirmation hrBuyerWork(long listingId,UUID id,BuyerInput request){
        var actor=actor();Side.BUYER.requireOperation();
        var prior=hrBuyer.exact(listingId,id,false);
        if(prior==null)throw conflict();
        hrBuyer.requireEffective(prior,actor.user(),actor.broker(),actor.company());
        var before=hrBuyer.raw(listingId,id);
        var row=byExactCollaboration(listingId,id,false);
        if(!before.matches(row.seller(),row.sellerBroker(),row.listingVersion(),row.expires()))throw conflict();
        requireListingBinding(row,listing(listingId,false));
        var grant=auth.check(new SigningBrokerPair.Request(listingId,row.listingVersion(),row.seller(),false));
        checkPair(grant,actor,false);if(grant.sellerBrokerId()!=row.sellerBroker())throw denied();
        var old=hrBuyer.confirmation(prior);
        VerifiedSide fresh=request==null?old==null?null:verifySide(Side.BUYER,row,old.request(),old.profile()):
                verifySide(Side.BUYER,row,request.requestId(),request.buyerProfileId(),old==null);
        return Objects.requireNonNull(tx.execute(status->{
            var current=listing(listingId,true);var exact=byExactCollaboration(listingId,id,true);
            var h=hrBuyer.exact(listingId,id,true);
            if(!row.equals(exact)||!prior.equals(h))throw conflict();
            Side.BUYER.requireOperation();checkPair(grant,actor,false);requireListingBinding(exact,current);
            hrBuyer.requireEffective(h,actor.user(),actor.broker(),actor.company());
            var got=hrBuyer.confirmation(h);
            if(!Objects.equals(old,got))throw conflict();
            if(request==null){
                if(got==null)return buyerReceipt(result(row,Side.BUYER,null));
                if(!got.matches(fresh.requireLiveFor(got.profile())))throw conflict();
                return buyerReceipt(result(row,Side.BUYER,got.at()));
            }
            var proof=fresh.requireLiveFor(request.buyerProfileId());
            if(got!=null){
                if(!got.request().equals(request.requestId())||!got.matches(proof))throw conflict();
                return buyerReceipt(result(row,Side.BUYER,got.at()));
            }
            if(proof.profileId()==row.sellerProfile())throw denied();
            long at=clock.millis();
            hrBuyer.record(h,proof,request.requestId(),at);
            // 单侧的新本人动作不占主位、不写卖方事实、不触发登记，并沿用原协作截止。
            hrBuyer.requireEffective(h,actor.user(),actor.broker(),actor.company());
            return buyerReceipt(result(row,Side.BUYER,at));
        }));
    }
    private Collaboration byExactCollaboration(long listingId,UUID id,boolean lock){
        var rows=jdbc.query(SELECT+" WHERE collaboration_id=? AND listing_id=?"+(lock?" FOR UPDATE":""),
            this::map,id.toString(),listingId);
        if(rows.size()!=1)throw denied();return rows.get(0);
    }
    private SideScope prepareSide(Side side, long listingId, UUID id, Long version, Long selectedBuyer) {
        var actor = actor();
        side.requireOperation();
        if (listingId <= 0 || id == null) throw invalid();
        var row = sideCollaboration(listingId, id, actor, side, false);
        if (clock.millis() >= row.expires()) throw expired();
        if (version != null && version != INVITATION_VERSION) throw conflict();
        if (selectedBuyer != null && selectedBuyer == row.sellerProfile()) throw denied();
        var current = listing(listingId, false);
        requireListingBinding(row, current);
        var pair = auth.check(new SigningBrokerPair.Request(listingId, row.listingVersion(),
                side == Side.SELLER ? row.buyer() : row.seller(), side == Side.SELLER));
        checkPair(pair, actor, side == Side.SELLER);
        requireCurrent(row, current, pair);
        return new SideScope(side, actor, row, pair);
    }

    private void lockSide(SideScope scope) {
        var row = scope.row();
        var side = scope.side();
        // 固定先锁房源再锁协作；等锁期间发生换版、改绑、过期即拒绝。
        var current = listing(row.listing(), true);
        var locked = sideCollaboration(row.listing(), row.id(), scope.actor(), side, true);
        if (!locked.equals(row)) throw conflict();
        side.requireOperation();
        checkPair(scope.pair(), scope.actor(), side == Side.SELLER);
        requireCurrent(locked, current, scope.pair());
    }

    private VerifiedSide verifySide(Side side, Collaboration row, String request, long profile) {
        return verifySide(side,row,request,profile,false);
    }

    private com.bkanent.common.rpc.ListingProjectEvidence actualProject(long id,long version) {
        var rows=jdbc.query("""
                SELECT district_code,project_name,project_address,building_no,unit_no,room_no,
                    physical_identity_key,physical_address_guard_key FROM listing_info WHERE id=? AND version=? AND deleted=0 AND status='ON_SALE'
                """,(r,n)->{var v=new com.bkanent.listing.entity.ListingEntity();
                    v.setDistrictCode(r.getString(1));v.setProjectName(r.getString(2));v.setProjectAddress(r.getString(3));
                    v.setBuildingNo(r.getString(4));v.setUnitNo(r.getString(5));v.setRoomNo(r.getString(6));
                    v.setPhysicalIdentityKey(r.getString(7));v.setPhysicalAddressGuardKey(r.getString(8));return v;},id,version);
        var project=rows.size()==1?com.bkanent.listing.model.ListingPhysicalAddress.project(rows.get(0)):null;
        if(project==null)throw ListingDelistConflict.PHYSICAL_IDENTITY_REQUIRED.failure();
        return project;
    }

    private VerifiedSide verifySide(Side side, Collaboration row, String request, long profile,boolean newBuyerConfirmation) {
        if (side == Side.SELLER) {
            if (profile != row.sellerProfile()) throw conflict();
            var proof = identities.verifySeller(request, row.listing(), row.listingVersion(),
                    row.id(), INVITATION_VERSION, profile);
            return new VerifiedSide(proof.seller(), proof.expiresAtEpochSecond());
        }
        var proof=newBuyerConfirmation?identities.verifyBuyer(request,row.listing(),row.listingVersion(),row.id(),
                INVITATION_VERSION,profile,actualProject(row.listing(),row.listingVersion()))
                :identities.verifyBuyer(request, row.listing(), row.listingVersion(),row.id(),INVITATION_VERSION, profile);
        return new VerifiedSide(proof.buyer(), proof.expiresAtEpochSecond());
    }

    private static boolean matches(Confirmed previous, ListingSigningIdentityReceipt.Party party) {
        return previous.profile() == party.profileId() && previous.attestation().equals(party.attestationId())
                && previous.revision() == party.identityRevision();
    }

    private Collaboration sideCollaboration(long listingId, UUID id, Actor actor, Side side, boolean lock) {
        var rows = jdbc.query(SELECT + """
                WHERE collaboration_id=? AND listing_id=? AND company_id=? AND %1$s_user_id=? AND %1$s_broker_id=?
                """.formatted(side.column) + (lock ? " FOR UPDATE" : ""), this::map,
                id.toString(), listingId, actor.company(), actor.user(), actor.broker());
        if (rows.isEmpty()) throw denied();
        return rows.get(0);
    }

    private Confirmed confirmationFor(Collaboration row, Side side) {
        var rows = jdbc.query("""
                SELECT %1$s_profile_id,%1$s_attestation_id,%1$s_identity_revision,request_id,confirmed_ms
                FROM listing_signing_%1$s_confirmation WHERE collaboration_id=? AND collaboration_version=? AND %1$s_user_id=?
                """.formatted(side.column), (r, n) -> new Confirmed(r.getLong(1), r.getString(2), r.getLong(3),
                r.getString(4), r.getLong(5)), row.id().toString(), INVITATION_VERSION,
                side == Side.SELLER ? row.seller() : row.buyer());
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static SideResult result(Collaboration row, Side side, Long at) {
        return new SideResult(row.id(), row.listing(), at == null ? null : Instant.ofEpochMilli(at),
                side.name() + (at == null ? "_AWAITING_CONFIRMATION" : "_CONFIRMED"));
    }

    private static BuyerConfirmation buyerReceipt(SideResult result) {
        return new BuyerConfirmation(result.id(), result.listing(), INVITATION_VERSION, result.confirmed(), result.status());
    }

    private static SellerConfirmation sellerReceipt(SideResult result) {
        return new SellerConfirmation(result.id(), result.listing(), INVITATION_VERSION, result.confirmed(), result.status());
    }

    private void requireRegistrationPair(Collaboration row,Listing current,SigningBrokerPair.Receipt pair,
                                         ListingHrCollaborationBuyer.Slot hr) {
        if(hr==null){requireCurrent(row,current,pair);return;}
        if(clock.millis()>=row.expires())throw expired();
        if(row.company()!=pair.companyId()||row.sellerBroker()!=pair.sellerBrokerId()||hr.newBroker()!=pair.buyerBrokerId())throw denied();
        requireListingBinding(row,current);
    }

    private void requireCurrent(Collaboration row, Listing current, SigningBrokerPair.Receipt pair) {
        if (clock.millis() >= row.expires()) throw expired();
        if (row.company() != pair.companyId() || row.sellerBroker() != pair.sellerBrokerId()
                || row.buyerBroker() != pair.buyerBrokerId()) throw denied();
        requireListingBinding(row, current);
    }

    private static void requireListingBinding(Collaboration row, Listing current) {
        if (!Objects.equals(current.version(), row.listingVersion()) || !Objects.equals(current.sellerProfile(), row.sellerProfile())
                || !Objects.equals(current.owner(), row.seller()) || !current.active()) throw conflict();
    }

    private void checkPair(SigningBrokerPair.Receipt pair, Actor actor, boolean seller) {
        pair.requireLive(Instant.now());
        if (actor.company() != pair.companyId() || actor.broker() != (seller ? pair.sellerBrokerId() : pair.buyerBrokerId())) {
            throw denied();
        }
    }

    private Actor actor() {
        if (!enabled) throw denied();
        long user = AuthzRequestScope.actorId();
        long broker = AuthzRequestScope.requireBrokerIdentity();
        Long company = AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
        if (company == null) throw denied();
        return new Actor(user, broker, company);
    }

    private Listing listing(long id, boolean lock) {
        var rows = jdbc.query("""
                SELECT version, owner_customer_id, owner_user_id, status, deleted FROM listing_info WHERE id=?
                """ + (lock ? " FOR UPDATE" : ""), (r, n) -> new Listing(r.getObject(1, Long.class), r.getObject(2, Long.class),
                r.getObject(3, Long.class), "ON_SALE".equals(r.getString(4)) && Integer.valueOf(0).equals(r.getObject(5, Integer.class))), id);
        if (rows.isEmpty()) throw denied();
        return rows.get(0);
    }

    private static void requireSeller(Listing listing, long user) {
        // 这一新入口只接受已确认的平台用户归属，不用旧经纪号推定组织和业主。
        if (!listing.active() || !Objects.equals(listing.owner(), user) || listing.version() == null
                || listing.sellerProfile() == null || listing.sellerProfile() <= 0) throw denied();
    }

    private static final String SELECT = """
            SELECT collaboration_id,listing_id,listing_version,seller_profile_id,seller_user_id,buyer_user_id,
                   seller_broker_id,buyer_broker_id,company_id,created_ms,expires_ms FROM listing_signing_collaboration
            """;
    private Collaboration byRequest(long actor, String requestId) {
        var rows = jdbc.query(SELECT + "WHERE seller_user_id=? AND request_id=?", this::map, actor, requestId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Collaboration map(java.sql.ResultSet r, int n) throws java.sql.SQLException {
        return new Collaboration(UUID.fromString(r.getString(1)), r.getLong(2), r.getLong(3), r.getLong(4),
                r.getLong(5), r.getLong(6), r.getLong(7), r.getLong(8), r.getLong(9), r.getLong(10), r.getLong(11));
    }

    private static View view(Collaboration row) {
        return new View(row.id(), row.listing(), row.listingVersion(), INVITATION_VERSION,
                Instant.ofEpochMilli(row.created()), Instant.ofEpochMilli(row.expires()), "AWAITING_CONFIRMATIONS");
    }

    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    private static AuthzException invalid() { return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT); }
    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }
    private static AuthzException expired() { return new AuthzException(AuthzErrorCode.EXPIRED); }

    public record CurrentRegistration(UUID collaborationId, long listingId, String signingId,
                                      long registrationRevision, String status, boolean primaryHoldActive) {}

    public record Invite(Long buyerUserId, Long expectedListingVersion, String requestId) {}
    public record View(UUID collaborationId, long listingId, long listingVersion, long collaborationVersion,
                       Instant createdAt, Instant expiresAt, String status) {}
    public record BuyerInput(Long buyerProfileId, Long expectedCollaborationVersion, String requestId) {}
    public record BuyerConfirmation(UUID collaborationId, long listingId, long collaborationVersion,
                                    Instant confirmedAt, String status) {}
    public record RegistrationQualification(UUID collaborationId, long listingId, long collaborationVersion, String status,
                                            Boolean commissionRateReady,String commissionRatePlanHash) {
        public RegistrationQualification(UUID collaborationId,long listingId,long collaborationVersion,String status){
            this(collaborationId,listingId,collaborationVersion,status,true,null);
        }
    }
    public record RegistrationInput(Long expectedCollaborationVersion, String requestId, Boolean signedConfirmed,
                                    Instant signedAt, BigDecimal declaredPriceYuan, String evidenceNote,String commissionRatePlanHash) {
        public RegistrationInput(Long expectedCollaborationVersion,String requestId,Boolean signedConfirmed,Instant signedAt,BigDecimal declaredPriceYuan,String evidenceNote){
            this(expectedCollaborationVersion,requestId,signedConfirmed,signedAt,declaredPriceYuan,evidenceNote,null);
        }
        @com.fasterxml.jackson.annotation.JsonAnySetter
        public void rejectExtra(String name, Object value) {
            // 不接受档案编号、组织、主位或其他预检回执。
            throw new IllegalArgumentException("Unexpected signing registration field");
        }
    }
    public record FormalReceipt(UUID collaborationId, long listingId, String signingId, String holdId,
                                long registrationRevision, Instant registeredAt, String originalStatus) {}
    private record StoredRegistration(String signing, String hold, String request, byte[] hash, long at) {}
    private record RegistrationCheck(Actor actor, Collaboration row, Confirmed buyer, Confirmed seller,
                                     SigningRegistrationQualification.Grant grant, long verifiedUntil,
                                     ListingHrCollaborationBuyer.Slot hr,ListingHrCollaborationBuyer.Confirmation currentBuyer) {}
    public record SellerInput(Long expectedCollaborationVersion, String requestId) {
        @com.fasterxml.jackson.annotation.JsonAnySetter
        public void rejectExtra(String name, Object value) {
            // 拒绝夹带任意档案或组织字段。
            throw new IllegalArgumentException("Unexpected seller-confirmation field");
        }
    }
    public record SellerConfirmation(UUID collaborationId, long listingId, long collaborationVersion,
                                     Instant confirmedAt, String status) {}
    private enum Side {
        BUYER("buyer", SigningBrokerPair.RECEIVE, ListingSigningBuyerRequest.OPERATION),
        SELLER("seller", SigningBrokerPair.INVITE, ListingSigningSellerRequest.OPERATION);

        private final String column;
        private final String participantOperation;
        private final String confirmOperation;

        Side(String column, String participantOperation, String confirmOperation) {
            this.column = column;
            this.participantOperation = participantOperation;
            this.confirmOperation = confirmOperation;
        }

        private void requireOperation() {
            AuthzRequestScope.requireOperation(participantOperation);
            AuthzRequestScope.requireOperation(confirmOperation);
            AuthzRequestScope.requireOperation(ListingSigningBuyerRequest.CUSTOMER_OPERATION);
        }
    }
    private record SideScope(Side side, Actor actor, Collaboration row, SigningBrokerPair.Receipt pair) {}
    private record SideResult(UUID id, long listing, Instant confirmed, String status) {}
    private record VerifiedSide(ListingSigningIdentityReceipt.Party party, long expires) {
        private ListingSigningIdentityReceipt.Party requireLiveFor(long profile) {
            if (Instant.now().getEpochSecond() >= expires) throw expired();
            if (party.profileId() != profile) throw conflict();
            return party;
        }
    }
    private record Confirmed(long profile, String attestation, long revision, String request, long confirmed) {}
    private record Actor(long user, long broker, long company) {}
    private record Listing(Long version, Long sellerProfile, Long owner, boolean active) {}
    private record Collaboration(UUID id, long listing, long listingVersion, long sellerProfile, long seller, long buyer,
                                 long sellerBroker, long buyerBroker, long company, long created, long expires) {}
    private ListingSalesEventOutbox salesEvents;
    @org.springframework.beans.factory.annotation.Autowired
    void bindSalesEvents(ListingSalesEventOutbox value){salesEvents=value;}
    private void emitSales(com.bkanent.common.sales.SalesBusinessEvent.Kind kind,String signing,String fact,long recorded){
        if(salesEvents!=null)salesEvents.append(kind,signing,fact,recorded);
    }
}
