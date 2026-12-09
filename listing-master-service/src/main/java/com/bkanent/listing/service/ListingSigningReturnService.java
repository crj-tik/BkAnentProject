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
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final ListingSigningReturnScopeProperties scope;
    private final ListingSigningRevisionJournal journal;

    public ListingSigningReturnService(JdbcTemplate jdbc, PlatformTransactionManager tx, ListingSigningReturnScopeProperties scope) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(tx);
        this.scope = scope;
        this.journal = new ListingSigningRevisionJournal(jdbc);
    }

    public RevisionReceipt sendBack(long listing, UUID signing, Decision in) {
        requireAdmin();
        if (in == null) throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        String reason = reason(listing, signing, in.holdId(), in.expectedRegistrationRevision(), in.requestId(), in.reason());
        long expected = in.expectedRegistrationRevision();
        byte[] hash = hash(RETURN, listing, signing, in.holdId(), expected, null, reason);
        return Objects.requireNonNull(transaction.execute(tx -> {
            var rows = jdbc.query("SELECT owner_user_id,broker_id FROM listing_info WHERE id=? AND deleted=0 FOR UPDATE",
                    (r, n) -> new Ownership(r.getObject(1, Long.class), r.getObject(2, Long.class)), listing);
            long actor = requireAdmin();
            if (rows.size() != 1) throw denied();
            var owner = rows.get(0);
            boolean authorized = scope.getGrants().stream().anyMatch(g -> g.reviewerUserId() == actor && g.listingId() == listing
                    && (owner.user() != null ? owner.user().equals(g.expectedOwnerUserId())
                    : owner.broker() != null && owner.broker().equals(g.expectedLegacyBrokerId())));
            if (!authorized) throw denied();
            var previous = journal.replay(actor, RETURN, in.requestId(), hash);
            if (previous != null) return previous;
            String id = signing.toString();
            String hold = in.holdId().toString();
            journal.advance(listing, id, hold, expected, PENDING, CORRECTION);
            return journal.append(listing, id, hold, actor, RETURN, in.requestId(), hash, reason, expected, Facts.none());
        }));
    }

    private static long requireAdmin() {
        AuthzRequestScope.requireOperation(OPERATION);
        if (!AuthzRequestScope.businessAdmin()) throw denied();
        return AuthzRequestScope.actorId();
    }

    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    public record Decision(String requestId, UUID holdId, Long expectedRegistrationRevision, String reason) { }
    private record Ownership(Long user, Long broker) { }
}
