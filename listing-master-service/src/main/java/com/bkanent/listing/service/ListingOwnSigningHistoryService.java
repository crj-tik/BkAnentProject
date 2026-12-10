package com.bkanent.listing.service;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

@Service
public class ListingOwnSigningHistoryService {
    private static final String OWN = """
            FROM listing_signing_registration r JOIN listing_signing_draft d ON d.draft_id=r.draft_id
            WHERE d.listing_id=? AND r.actor_user_id=? AND d.actor_user_id=? AND d.broker_id=?
            """;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final ListingSigningCurrentVersionService versions;
    private final ListingTransferEvidenceService transfer;

    public ListingOwnSigningHistoryService(JdbcTemplate jdbc, PlatformTransactionManager manager,
            ListingSigningCurrentVersionService versions, ListingTransferEvidenceService transfer) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(manager);
        this.versions = versions;
        this.transfer = transfer;
    }

    public Page page(long listingId, UUID after, int limit) {
        AuthzRequestScope.requireOperation(ListingSigningRegistrationService.WRITE);
        long actor = AuthzRequestScope.actorId();
        long broker = AuthzRequestScope.requireBrokerIdentity();
        if (listingId <= 0 || limit < 1 || limit > 50) throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        return Objects.requireNonNull(transaction.execute(tx -> {
            var owner = versions.lockListing(listingId);
            if (!(owner.user() != null ? owner.user().equals(actor) : Objects.equals(owner.broker(), broker))) throw denied();
            boolean transferAuthorized = AuthzRequestScope.hasOperation(ListingTransferEvidenceService.OPERATION);
            var args = new ArrayList<Object>(List.of(listingId, actor, actor, broker));
            String seek = "";
            if (after != null) {
                var anchors = jdbc.query("SELECT r.registered_ms " + OWN + " AND r.signing_id=?",
                        (rs, n) -> rs.getLong(1), listingId, actor, actor, broker, after.toString());
                if (anchors.size() != 1) throw denied();
                long registered = anchors.get(0);
                seek = " AND (r.registered_ms<? OR (r.registered_ms=? AND r.signing_id<?))";
                args.addAll(List.of(registered, registered, after.toString()));
            }
            args.add(limit + 1);
            var rows = jdbc.query("""
                    SELECT r.signing_id,r.status,r.registration_revision,d.seller_profile_id
                    """ + OWN + seek + " ORDER BY r.registered_ms DESC,r.signing_id DESC LIMIT ?",
                    (rs, n) -> new Row(rs.getString(1), rs.getString(2), rs.getLong(3), rs.getLong(4)), args.toArray());
            var items = rows.stream().limit(limit).map(row -> {
                String progress = transferAuthorized && "APPROVED".equals(row.status()) && "ON_SALE".equals(owner.status())
                        && Objects.equals(owner.seller(), row.seller())
                        ? transfer.progressUnderListingLock(listingId, row.signingId()) : null;
                return new Item(listingId, row.signingId(), row.status(), row.revision(), progress);
            }).toList();
            AuthzRequestScope.requireOperation(ListingSigningRegistrationService.WRITE);
            if (transferAuthorized) AuthzRequestScope.requireOperation(ListingTransferEvidenceService.OPERATION);
            return new Page(items, rows.size() > limit ? items.get(items.size() - 1).signingId() : null);
        }));
    }

    private static AuthzException denied() {
        return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
    }

    public record Page(List<Item> items, String nextAfter) {}
    public record Item(long listingId, String signingId, String signingStatus, long registrationRevision, String transferProgress) {}
    private record Row(String signingId, String status, long revision, long seller) {}
}
