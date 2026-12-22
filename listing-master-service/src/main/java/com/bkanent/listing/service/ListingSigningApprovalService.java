package com.bkanent.listing.service;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.listing.config.ListingSigningReviewScopeProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

@Service
public class ListingSigningApprovalService {
    public static final String OPERATION = "listing.signing.review.approve";
    private static final String APPROVED = "APPROVED";
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final ListingSigningReviewScopeProperties scope;
    private final ListingSigningCurrentVersionService versions;
    private final ListingSigningRevisionJournal journal;
    private final ListingSigningAppointmentDisposition appointments;
    private final Clock clock;
    private ListingHrAppointmentResponsibility hrAppointments;
    private ListingHrRegisteredProperty hrRegisteredProperty;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindHrRegisteredProperty(ListingHrRegisteredProperty scope){hrRegisteredProperty=scope;}
    @Autowired(required=false)
    void bindHrSchedulingFence(ListingHrAppointmentResponsibility fence){hrAppointments=fence;}

    @Autowired
    public ListingSigningApprovalService(JdbcTemplate jdbc, PlatformTransactionManager tx,
                                         ListingSigningReviewScopeProperties scope, ListingSigningCurrentVersionService versions) {
        this(jdbc, tx, scope, versions, Clock.systemUTC());
    }

    public ListingSigningApprovalService(JdbcTemplate jdbc, PlatformTransactionManager tx,
                                         ListingSigningReviewScopeProperties scope, ListingSigningCurrentVersionService versions,
                                         Clock clock) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(tx);
        this.scope = scope;
        this.versions = versions;
        this.journal = new ListingSigningRevisionJournal(jdbc);
        this.appointments = new ListingSigningAppointmentDisposition(jdbc);
        this.clock = Objects.requireNonNull(clock);
    }

    public Receipt approve(long listing, UUID signing, Decision in) {
        authorize();
        if (in == null || in.expectedFactsRevision() == null || in.expectedFactsRevision() <= 0
                || in.versionDigest() == null || !in.versionDigest().matches("[a-f0-9]{64}")) {
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }
        String reason = ListingSigningRevisionJournal.reason(listing, signing, in.holdId(),
                in.expectedRegistrationRevision(), in.requestId(), in.reason());
        long expected = in.expectedRegistrationRevision();
        String signingId = signing.toString();
        String hold = in.holdId().toString();
        byte[] digest = HexFormat.of().parseHex(in.versionDigest());
        byte[] hash = HexFormat.of().parseHex(AuthzCanonicalHash.bodyHash(String.join("\n", "listing-signing-approve:v1",
                Long.toString(listing), signingId, hold, Long.toString(expected), in.expectedFactsRevision().toString(),
                in.versionDigest(), reason).getBytes(StandardCharsets.UTF_8)));
        return Objects.requireNonNull(transaction.execute(tx -> {
            var currentListing = versions.lockListing(listing);
            long actor = authorize();
            if (!versions.canReview(listing, signing, currentListing)) throw denied();
            var previous = jdbc.query("""
                    SELECT approval_id,listing_id,signing_id,hold_id,revision_after,facts_revision,approved_ms,request_hash
                    FROM listing_signing_approval WHERE actor_user_id=? AND request_id=?
                    """, (r, n) -> {
                        if (!MessageDigest.isEqual(hash, r.getBytes(8))) throw ListingSigningRevisionJournal.conflict();
                        return new Receipt(r.getString(1), r.getLong(2), r.getString(3), r.getString(4),
                                r.getLong(5), r.getLong(6), Instant.ofEpochMilli(r.getLong(7)), APPROVED);
                    }, actor, in.requestId());
            if (!previous.isEmpty()) return previous.get(0);
            // 同一房源锁下审完原回执再校交接准备；防已冻结的原待审件被并发改版。
            versions.requireSigningMutationOpen(listing,signing);
            var current = versions.readLocked(listing, signing, currentListing);
            if (!ListingSigningRevisionJournal.PENDING.equals(current.status()) || !current.primaryHoldActive()
                    || !hold.equals(current.originalHoldId()) || current.registrationRevision() != expected
                    || current.factsRevision() != in.expectedFactsRevision() || !current.sourceBindingCurrent()
                    || !"ON_SALE".equals(current.currentListingStatus())
                    || !MessageDigest.isEqual(digest, HexFormat.of().parseHex(current.versionDigest()))) {
                throw ListingSigningRevisionJournal.conflict();
            }
            journal.advance(listing, signingId, hold, expected, ListingSigningRevisionJournal.PENDING, APPROVED);
            long now = clock.millis();
            String approval = UUID.randomUUID().toString();
            try {
                jdbc.update("""
                        INSERT INTO listing_signing_approval(approval_id,listing_id,signing_id,hold_id,actor_user_id,request_id,
                          request_hash,revision_before,revision_after,facts_revision,listing_version,version_digest,reason,approved_ms)
                        VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                        """, approval, listing, signingId, hold, actor, in.requestId(), hash, expected, expected + 1,
                        current.factsRevision(), current.currentListingVersion(), digest, reason, now);
            } catch (DuplicateKeyException conflict) {
                throw ListingSigningRevisionJournal.conflict();
            }
            // 审批、预约状态和待通知证据同事务提交；重放已在前面返回。
            if(hrRegisteredProperty!=null)hrRegisteredProperty.fence(listing);
            if(hrAppointments!=null){
                // 已进入同案准备的正式预约须在同一挂牌锁下等待确切中央决定；不延伸为普通停权。
                hrAppointments.requireParentChange(listing);
                long cutoff=ListingSigningAppointmentDisposition.nextCutoff(Instant.ofEpochMilli(now));
                for(var kind:ListingAppointmentLifecycleService.Source.values())hrAppointments.requireSigningDispositionOpen(kind,listing,cutoff);
            }
            appointments.cancelFromNextBusinessDay(listing, approval, Instant.ofEpochMilli(now));
            // 锁内提交前再核权限，撤权不应留下审批决定；获批不改挂牌主状态。
            authorize();
            if (!versions.canReview(listing, signing, currentListing)) throw denied();
            return new Receipt(approval, listing, signingId, hold, expected + 1, current.factsRevision(), Instant.ofEpochMilli(now), APPROVED);
        }));
    }

    private long authorize() {
        AuthzRequestScope.requireOperation(OPERATION);
        AuthzRequestScope.requireOperation(ListingSigningCurrentVersionService.REVIEW_READ);
        if (!scope.isApprovalEnabled() || (!AuthzRequestScope.businessAdmin() && versions.queueCompany() == null)) throw denied();
        return AuthzRequestScope.actorId();
    }

    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    public record Decision(String requestId, UUID holdId, Long expectedRegistrationRevision, Long expectedFactsRevision,
                           String versionDigest, String reason) { }
    public record Receipt(String approvalId, long listingId, String signingId, String holdId, long registrationRevision,
                          long factsRevision, Instant approvedAt, String originalStatus) { }
}
