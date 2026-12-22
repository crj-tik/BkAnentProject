package com.bkanent.listing.service;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.listing.config.ListingSigningReturnScopeProperties;
import com.bkanent.listing.service.ListingSigningRegistrationService.RevisionReceipt;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Objects;
import java.util.UUID;

import static com.bkanent.listing.service.ListingSigningRevisionJournal.*;

@Service
public class ListingSigningReturnService {
    public static final String OPERATION = "listing.signing.return";
    private final TransactionTemplate transaction;
    private final ListingSigningReturnScopeProperties scope;
    private final ListingSigningCurrentVersionService versions;
    private final ListingSigningRevisionJournal journal;

    public ListingSigningReturnService(JdbcTemplate jdbc, PlatformTransactionManager tx,
                                       ListingSigningReturnScopeProperties scope, ListingSigningCurrentVersionService versions) {
        this.transaction = new TransactionTemplate(tx);
        this.scope = scope;
        this.versions = versions;
        this.journal = new ListingSigningRevisionJournal(jdbc);
    }

    public RevisionReceipt sendBack(long listing, UUID signing, Decision in) {
        requireAction();
        if (in == null) throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        String reason = reason(listing, signing, in.holdId(), in.expectedRegistrationRevision(), in.requestId(), in.reason());
        long expected = in.expectedRegistrationRevision();
        byte[] hash = hash(RETURN, listing, signing, in.holdId(), expected, null, reason);
        return Objects.requireNonNull(transaction.execute(tx -> {
            var owner = versions.lockListing(listing);
            long actor = authorizeLocked(listing, signing, owner);
            // 重试也要先核权限；首次退回只接受当前待审版本，保留原主位给经纪人补正。
            var previous = journal.replay(actor, RETURN, in.requestId(), hash);
            if (previous != null) return previous;
            versions.requireSigningMutationOpen(listing,signing);
            String id = signing.toString();
            String hold = in.holdId().toString();
            journal.advance(listing, id, hold, expected, PENDING, CORRECTION);
            var result = journal.append(listing, id, hold, actor, RETURN, in.requestId(), hash, reason, expected, Facts.none());
            authorizeLocked(listing, signing, owner);
            return result;
        }));
    }

    private long authorizeLocked(long listing, UUID signing, ListingSigningCurrentVersionService.LockedListing owner) {
        requireAction();
        long actor = AuthzRequestScope.actorId();
        if (canReturnObject(versions, scope, listing, signing, owner)) return actor;
        throw denied();
    }

    static boolean canReturnObject(ListingSigningCurrentVersionService versions, ListingSigningReturnScopeProperties scope,
                                   long listing, UUID signing, ListingSigningCurrentVersionService.LockedListing owner) {
        if (!AuthzRequestScope.hasOperation(OPERATION) || versions.designatedFollowUp(listing,signing)) return false;
        if (versions.canReviewCompany(listing, signing)) return true;
        long actor = AuthzRequestScope.actorId();
        // 旧管理员仍需本动作的逐房授权，仍不能办理本人参与的双经纪签约。
        return AuthzRequestScope.businessAdmin() && scope.getGrants().stream().anyMatch(g ->
                g.reviewerUserId() == actor && g.listingId() == listing
                && (owner.user() != null ? owner.user().equals(g.expectedOwnerUserId())
                : owner.broker() != null && owner.broker().equals(g.expectedLegacyBrokerId())))
                && !versions.isCollaborationParticipant(listing, signing);
    }

    private void requireAction() {
        AuthzRequestScope.requireOperation(OPERATION);
        if (!AuthzRequestScope.businessAdmin() && versions.queueCompany() == null) throw denied();
    }

    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    public record Decision(String requestId, UUID holdId, Long expectedRegistrationRevision, String reason) { }
}
