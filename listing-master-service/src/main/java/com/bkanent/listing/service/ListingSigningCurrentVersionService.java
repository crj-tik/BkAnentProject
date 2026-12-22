package com.bkanent.listing.service;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.AuthzContract;
import java.util.List;
import com.bkanent.listing.config.ListingSigningReviewScopeProperties;
import com.bkanent.listing.config.ListingSigningReturnScopeProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@Service
public class ListingSigningCurrentVersionService {
    public static final String REVIEW_READ = "listing.signing.review.read";
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final ListingSigningReviewScopeProperties scope;
    private final ListingSigningReturnScopeProperties returnScope;
    private ListingHrCollaborationBuyer hrBuyer;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindHrCollaborationBuyer(ListingHrCollaborationBuyer candidate){hrBuyer=candidate;}
    private ListingHrPendingSigning hrFollowUp;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindHrPendingSigning(ListingHrPendingSigning value){hrFollowUp=value;}
    private ListingHrUnsignedSigning hrUnsigned;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindHrUnsignedSigning(ListingHrUnsignedSigning actual){hrUnsigned=actual;}
    private ListingHrReturnedSigning hrReturnedSigning;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindHrReturnedSigning(ListingHrReturnedSigning value){hrReturnedSigning=value;}
    void requireSigningMutationOpen(long listing,UUID signing){
        if(hrFollowUp!=null)hrFollowUp.requireMutationOpen(listing,signing);
    }
    boolean designatedFollowUp(long listing,UUID signing){
        long actor=AuthzRequestScope.actorId();
        var first=hrUnsigned==null?null:hrUnsigned.registered(listing,signing.toString());
        if(first!=null&&(actor==first.original()||actor==first.receiver()))return true;
        return hrFollowUp!=null&&hrFollowUp.designated(listing,signing,actor)
                ||hrReturnedSigning!=null&&hrReturnedSigning.recipient(listing,signing,actor);
    }

    public ListingSigningCurrentVersionService(JdbcTemplate jdbc, PlatformTransactionManager tx,
                                               ListingSigningReviewScopeProperties scope,
                                               ListingSigningReturnScopeProperties returnScope) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(tx);
        this.scope = scope;
        this.returnScope = returnScope;
    }

    public Projection current(long listingId, UUID signingId) {
        AuthzRequestScope.requireCurrent();
        if (listingId <= 0 || signingId == null) throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        if (!(AuthzRequestScope.hasOperation(ListingSigningRegistrationService.WRITE)
                || AuthzRequestScope.businessAdmin() && AuthzRequestScope.hasOperation(REVIEW_READ) || queueCompany() != null)) throw denied();
        return Objects.requireNonNull(transaction.execute(tx -> currentUnderListingLock(listingId, signingId)));
    }

    private Projection currentUnderListingLock(long listingId, UUID signingId) {
        var owner=lockListing(listingId);
        var follow=hrFollowUp==null?null:hrFollowUp.current(listingId,signingId);
        if(follow!=null)return follow;
        var adopted=hrReturnedSigning==null?null:hrReturnedSigning.forRead(listingId,signingId,AuthzRequestScope.actorId(),AuthzRequestScope.businessIdentity("BROKER"));
        return readLocked(listingId,signingId,owner,adopted);
    }

    LockedListing lockListing(long listingId) {
        var rows = jdbc.query("""
                SELECT owner_user_id,broker_id,version,status,owner_customer_id
                FROM listing_info WHERE id=? AND deleted=0 FOR UPDATE
                """, (r, n) -> new LockedListing(r.getObject(1, Long.class), r.getObject(2, Long.class),
                r.getObject(3, Long.class), r.getString(4), r.getObject(5, Long.class)), listingId);
        if (rows.size() != 1) throw denied();
        return rows.get(0);
    }

    private boolean canReviewLegacy(long listingId, LockedListing owner) {
        long actor = AuthzRequestScope.actorId();
        return AuthzRequestScope.businessAdmin() && AuthzRequestScope.hasOperation(REVIEW_READ)
                && scope.getGrants().stream().anyMatch(g -> g.reviewerUserId() == actor && g.listingId() == listingId
                && (owner.user() != null ? owner.user().equals(g.expectedOwnerUserId())
                : owner.broker() != null && owner.broker().equals(g.expectedLegacyBrokerId())));
    }

    // 进入专项队列需要精确读权限和已启用的签名公司，不能由请求传公司号。
    Long queueCompany() {
        if (!AuthzRequestScope.hasOperation(REVIEW_READ)) return null;
        Long company = AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
        return company != null && scope.getQueueCompanyIds().contains(company) ? company : null;
    }

    private static final String COLLABORATION_PARTICIPANT = """
            SELECT 1 FROM listing_signing_collaboration_registration interest
            JOIN listing_signing_collaboration c ON c.collaboration_id=interest.collaboration_id
            """;

    boolean isCollaborationParticipant(long listing, UUID signing) {
        long actor = AuthzRequestScope.actorId();
        var sql="SELECT EXISTS(" + COLLABORATION_PARTICIPANT + """
                WHERE interest.signing_id=? AND c.listing_id=? AND (c.seller_user_id=? OR c.buyer_user_id=?))
                """;
        return Boolean.TRUE.equals(jdbc.queryForObject(hrBuyer==null?sql:ListingHrCollaborationBuyer.reviewerScope(sql),
                Boolean.class, signing.toString(), listing, actor, actor));
    }

    // 两个专项共用确切双侧归属过滤；调用方仍须各自核对本专项的公司和动作。
    static final String COLLABORATION_BUYER_EXCLUSION = """
            AND NOT EXISTS (
            """ + COLLABORATION_PARTICIPANT + """
                WHERE interest.signing_id=r.signing_id AND c.listing_id=l.id AND c.buyer_user_id=?)
            """;

    private static final String QUEUE_SCOPE = """
            FROM listing_signing_registration r
            JOIN listing_signing_draft d ON d.draft_id=r.draft_id
            JOIN listing_info l ON l.id=d.listing_id AND l.owner_user_id=r.actor_user_id
                AND l.owner_customer_id=d.seller_profile_id AND l.deleted=0
            WHERE r.registered_company_id=? AND r.actor_user_id<>? AND d.actor_user_id=r.actor_user_id
            """ + COLLABORATION_BUYER_EXCLUSION;

    boolean canReview(long listing, UUID signing, LockedListing owner) {
        // 本人办理入口仍可读本笔；专项路径不因兼任旧管理员而放开双经纪任一侧。
        return !designatedFollowUp(listing,signing) && (canReviewCompany(listing, signing)
                || canReviewLegacy(listing, owner) && !isCollaborationParticipant(listing, signing));
    }

    // 专项写操作先各自校验动作权限，再按冻结公司和当前归属核对确切签约。
    private String queueScope(){
        var sql=hrUnsigned==null?QUEUE_SCOPE:ListingHrUnsignedSigning.holdScope(QUEUE_SCOPE);
        return hrBuyer==null?sql:ListingHrCollaborationBuyer.reviewerScope(sql);
    }
    boolean canReviewCompany(long listing, UUID signing) {
        Long company = queueCompany();
        return company != null && !designatedFollowUp(listing,signing) && Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 " + queueScope()
                + " AND l.id=? AND r.signing_id=?)", Boolean.class, company, AuthzRequestScope.actorId(), AuthzRequestScope.actorId(), listing, signing.toString()));
    }

    public QueuePage reviewQueue(UUID after, int limit) {
        Long company = queueCompany();
        if (company == null) throw denied();
        if (limit < 1 || limit > 50) throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        long actor = AuthzRequestScope.actorId();
        return transaction.execute(tx -> {
            var args=new java.util.ArrayList<Object>(List.of(company,actor,actor));
            String hideAdopted="";
            if(hrFollowUp!=null){
                hideAdopted+=" AND NOT EXISTS (SELECT 1 FROM listing_hr_signing_followup hp WHERE hp.signing_id=r.signing_id"
                        +" AND hp.listing_id=l.id AND hp.next_actor=?)";
                args.add(actor);
            }
            if(hrReturnedSigning!=null){
                hideAdopted+=" AND NOT EXISTS (SELECT 1 FROM listing_hr_returned_signing_handler hr WHERE hr.signing_id=r.signing_id"
                        +" AND hr.listing_id=l.id AND hr.next_actor=?)";
                args.add(actor);
            }
            String seek="";
            if(after!=null){
                var anchorArgs=new java.util.ArrayList<>(args);anchorArgs.add(after.toString());
                var anchor=jdbc.query("SELECT r.registered_ms "+queueScope()+hideAdopted+" AND r.signing_id=?",
                        (r,n)->r.getLong(1),anchorArgs.toArray());
                if (anchor.size() != 1) throw denied();
                seek = " AND (r.registered_ms>? OR (r.registered_ms=? AND r.signing_id>?))";
                args.addAll(List.of(anchor.get(0), anchor.get(0), after.toString()));
            }
            args.add(limit + 1);
            // 只列当前主位的待审登记；材料、证件与金额由既有受权详情另查。
            var rows=jdbc.query("SELECT l.id,r.signing_id,r.registration_revision,r.registered_ms "+queueScope()+hideAdopted
                    + """
                        AND r.status='PENDING_REVIEW' AND l.status='ON_SALE' AND EXISTS (
                            SELECT 1 FROM listing_signing_primary_hold h WHERE h.listing_id=l.id
                              AND h.signing_id=r.signing_id AND h.hold_id=r.initial_hold_id)
                        """ + seek + " ORDER BY r.registered_ms,r.signing_id LIMIT ?", (r, n) -> new QueueItem(
                    r.getLong(1), r.getString(2), r.getLong(3), Instant.ofEpochMilli(r.getLong(4))), args.toArray());
            var items = List.copyOf(rows.subList(0, Math.min(rows.size(), limit)));
            if (!company.equals(queueCompany())) throw denied();
            return new QueuePage(items, rows.size() > limit ? items.get(items.size()-1).signingId() : null);
        });
    }

    public record QueueItem(long listingId, String signingId, long registrationRevision, Instant registeredAt) { }
    public record QueuePage(List<QueueItem> items, String nextAfter) { }

    Projection readLocked(long listingId, UUID signingId, LockedListing owner) {return readLocked(listingId,signingId,owner,null);}
    private Projection readLocked(long listingId,UUID signingId,LockedListing owner,ListingHrReturnedSigning.Access adopted){
        long actor = AuthzRequestScope.actorId();
        Long broker = AuthzRequestScope.businessIdentity("BROKER");
        String id = signingId.toString();
        var registered = jdbc.query("""
                SELECT r.actor_user_id,d.broker_id,r.initial_hold_id,r.status,r.registration_revision,d.seller_profile_id
                FROM listing_signing_registration r JOIN listing_signing_draft d ON d.draft_id=r.draft_id
                WHERE r.signing_id=? AND d.listing_id=?
                """, (r, n) -> new Registration(r.getLong(1), r.getLong(2), r.getString(3), r.getString(4), r.getLong(5), r.getLong(6)), id, listingId);
        if (registered.size() != 1) throw denied();
        var row = registered.get(0);
        boolean own = AuthzRequestScope.hasOperation(ListingSigningRegistrationService.WRITE) && actor == row.actor()
                && Objects.equals(broker, row.broker())
                && (owner.user() != null ? owner.user().equals(actor) : Objects.equals(owner.broker(), broker));
        if(adopted!=null){
            if(!Objects.equals(owner.user(),adopted.original())||!Objects.equals(owner.broker(),adopted.originalBroker()))throw denied();
            hrReturnedSigning.assertCurrent(listingId,signingId,adopted,row.revision()==2&&ListingSigningRevisionJournal.CORRECTION.equals(row.status()));
        }else if(!own){
            var bridge=hrUnsigned==null?null:hrUnsigned.registered(listingId,signingId.toString());
            if(bridge!=null&&bridge.receiver()==actor&&AuthzRequestScope.hasOperation(ListingSigningRegistrationService.WRITE)){
                if(broker==null||!Objects.equals(owner.user(),bridge.original())||!Objects.equals(owner.broker(),bridge.originalBroker())
                        ||!Objects.equals(owner.seller(),row.seller())||hrUnsigned.active(listingId,signingId,actor,broker)==null)throw denied();
            }else if(!canReview(listingId,signingId,owner))throw denied();
        }

        // Select effective submitted facts, not the most recent event (return/cancel are not submissions).
        var versions = jdbc.query("""
                SELECT revision_after,listing_version,signed_at_ms,declared_price_yuan,declared_evidence,
                       buyer_attestation_id,buyer_identity_revision,seller_attestation_id,seller_identity_revision
                FROM listing_signing_revision
                WHERE signing_id=? AND listing_id=? AND hold_id=? AND action='RESUBMIT' AND revision_after<=?
                ORDER BY revision_after DESC LIMIT 1
                """, (r, n) -> facts(r), id, listingId, row.hold(), row.revision());
        Facts facts = versions.isEmpty() ? jdbc.queryForObject("""
                SELECT 1,d.listing_version,r.signed_at_ms,r.declared_price_yuan,r.declared_evidence,
                       r.buyer_attestation_id,r.buyer_identity_revision,r.seller_attestation_id,r.seller_identity_revision
                FROM listing_signing_registration r JOIN listing_signing_draft d ON d.draft_id=r.draft_id
                WHERE r.signing_id=? AND d.listing_id=?
                """, (r, n) -> facts(r), id, listingId) : versions.get(0);
        if (facts == null) throw ListingSigningRevisionJournal.conflict();
        boolean active = Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM listing_signing_primary_hold WHERE listing_id=? AND signing_id=? AND hold_id=?)
                """, Boolean.class, listingId, id, row.hold()));
        String returnReason = null;
        if (ListingSigningRevisionJournal.CORRECTION.equals(row.status())) {
            var notes = jdbc.queryForList("""
                    SELECT reason FROM listing_signing_revision WHERE signing_id=? AND listing_id=? AND hold_id=?
                    AND revision_after=? AND action='RETURN'
                    """, String.class, id, listingId, row.hold(), row.revision());
            if (notes.size() != 1) throw ListingSigningRevisionJournal.conflict();
            returnReason = notes.get(0);
        }
        CancellationSummary cancellation = null;
        TerminationSummary termination = null;
        if ("CANCELLED".equals(row.status())) {
            var cancellations = jdbc.query("""
                    SELECT cancellation_id,actor_user_id,reason,cancelled_ms
                    FROM listing_signing_cancellation
                    WHERE listing_id=? AND signing_id=? AND released_hold_id=? AND revision_after=?
                    """, (r, n) -> new CancellationSummary(r.getString(1), r.getLong(2), r.getString(3),
                            Instant.ofEpochMilli(r.getLong(4))), listingId, id, row.hold(), row.revision());
            if (!cancellations.isEmpty()) cancellation = cancellations.get(0);
            var decisions = jdbc.query("""
                    SELECT termination_id,actor_user_id,reason,terminated_ms FROM listing_transfer_termination
                    WHERE listing_id=? AND signing_id=? AND released_hold_id=? AND revision_after=?
                    """, (r, n) -> new TerminationSummary(r.getString(1), r.getLong(2), r.getString(3),
                            Instant.ofEpochMilli(r.getLong(4))), listingId, id, row.hold(), row.revision());
            if (!decisions.isEmpty()) {
                if (cancellation != null) throw ListingSigningRevisionJournal.conflict();
                termination = decisions.get(0);
            }
        }
        // Phase-specific token binds the exact draft facts to current decision revision and slot. It grants no permissions.
        boolean bindingCurrent = Objects.equals(owner.version(), facts.listingVersion()) && Objects.equals(owner.seller(), row.seller());
        String content = String.join("\n", "listing-signing-current:v2", Long.toString(listingId), id, row.hold(),
                Long.toString(row.revision()), row.status(), Boolean.toString(active), String.valueOf(owner.version()),
                String.valueOf(owner.status()), Boolean.toString(bindingCurrent),
                Long.toString(facts.revision()), Long.toString(facts.listingVersion()), Long.toString(facts.signedMs()),
                facts.price().toPlainString(), facts.buyerProof(), Long.toString(facts.buyerRevision()), facts.sellerProof(),
                Long.toString(facts.sellerRevision()), facts.evidence());
        String versionDigest = AuthzCanonicalHash.bodyHash(content.getBytes(StandardCharsets.UTF_8));
        // 仅提示本次看到的待审修订可退回；点击后仍由退回命令重新锁定核对。
        boolean canReturn = active && ListingSigningRevisionJournal.PENDING.equals(row.status())
                && row.revision() > 0 && row.revision() < Long.MAX_VALUE
                && ListingSigningReturnService.canReturnObject(this, returnScope, listingId, signingId, owner);
        return new Projection(listingId, id, row.hold(), active, row.status(), row.revision(), facts.revision(),
                facts.listingVersion(),owner.version(),owner.status(),bindingCurrent,adopted==null?Instant.ofEpochMilli(facts.signedMs()):null,
                adopted==null?facts.price():null,adopted==null?facts.evidence():null,returnReason,versionDigest,termination,cancellation,adopted==null&&canReturn);
    }

    private static Facts facts(java.sql.ResultSet r) throws java.sql.SQLException {
        return new Facts(r.getLong(1), r.getLong(2), r.getLong(3), r.getBigDecimal(4), r.getString(5),
                r.getString(6), r.getLong(7), r.getString(8), r.getLong(9));
    }

    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }

    public record Projection(long listingId, String signingId, String originalHoldId, boolean primaryHoldActive, String status,
                             long registrationRevision, long factsRevision, long submittedListingVersion, Long currentListingVersion,
                             String currentListingStatus, boolean sourceBindingCurrent, Instant declaredSignedAt,
                             BigDecimal declaredPriceYuan, String evidenceNote, String returnReason, String versionDigest,
                             TerminationSummary termination, CancellationSummary cancellation, boolean canReturn) { }
    public record CancellationSummary(String cancellationId, long cancelledByUserId, String reason, Instant cancelledAt) { }
    public record TerminationSummary(String terminationId, long terminatedByUserId, String reason, Instant terminatedAt) { }
    record LockedListing(Long user, Long broker, Long version, String status, Long seller) { }
    private record Registration(long actor, long broker, String hold, String status, long revision, long seller) { }
    private record Facts(long revision, long listingVersion, long signedMs, BigDecimal price, String evidence,
                         String buyerProof, long buyerRevision, String sellerProof, long sellerRevision) { }
}
