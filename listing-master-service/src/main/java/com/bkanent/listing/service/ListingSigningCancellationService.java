package com.bkanent.listing.service;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.listing.config.ListingSigningCancellationScopeProperties;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

@Service
public class ListingSigningCancellationService {
    public static final String OPERATION = "listing.signing.cancel";
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final ListingSigningCancellationScopeProperties scope;

    public ListingSigningCancellationService(JdbcTemplate jdbc, PlatformTransactionManager tx,
                                             ListingSigningCancellationScopeProperties scope) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(tx);
        this.scope = scope;
    }

    public Receipt cancel(long listingId, UUID signingId, Decision input) {
        requireAdmin();
        if (listingId <= 0 || signingId == null || input == null || input.holdId() == null
                || input.expectedRegistrationRevision() == null || input.expectedRegistrationRevision() <= 0
                || input.expectedRegistrationRevision() == Long.MAX_VALUE
                || input.requestId() == null || !input.requestId().matches("[A-Za-z0-9._:-]{1,96}")
                || input.reason() == null || input.reason().isBlank() || input.reason().length() > 600) {
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }
        String reason = input.reason().strip();
        String signing = signingId.toString();
        String hold = input.holdId().toString();
        long expected = input.expectedRegistrationRevision();
        byte[] hash = HexFormat.of().parseHex(AuthzCanonicalHash.bodyHash(
                ("listing-signing-cancel:v1\n" + listingId + "\n" + signing + "\n" + hold + "\n" + expected + "\n" + reason)
                        .getBytes(StandardCharsets.UTF_8)));
        return Objects.requireNonNull(transaction.execute(tx -> {
            long actor = lockAndAuthorize(listingId);
            var previous = jdbc.query("""
                    SELECT cancellation_id,listing_id,signing_id,released_hold_id,revision_after,cancelled_ms,request_hash
                    FROM listing_signing_cancellation WHERE actor_user_id=? AND request_id=?
                    """, (r, n) -> new Stored(new Receipt(r.getString(1), r.getLong(2), r.getString(3), r.getString(4),
                    r.getLong(5), Instant.ofEpochMilli(r.getLong(6)), "CANCELLED"), r.getBytes(7)), actor, input.requestId());
            // Replay returns only the old decision. In particular it must not read or release a new active slot.
            if (!previous.isEmpty()) {
                var stored = previous.get(0);
                if (stored.receipt().listingId() != listingId || !MessageDigest.isEqual(stored.hash(), hash)) throw conflict();
                return stored.receipt();
            }
            int updated = jdbc.update("""
                    UPDATE listing_signing_registration SET status='CANCELLED', registration_revision=?
                    WHERE signing_id=? AND initial_hold_id=? AND registration_revision=? AND status IN ('PENDING_REVIEW','CORRECTION_REQUIRED')
                      AND draft_id IN (SELECT draft_id FROM listing_signing_draft WHERE listing_id=?)
                    """, expected + 1, signing, hold, expected, listingId);
            if (updated != 1) throw conflict();
            int released = jdbc.update("""
                    DELETE FROM listing_signing_primary_hold WHERE listing_id=? AND signing_id=? AND hold_id=?
                    """, listingId, signing, hold);
            if (released != 1) throw conflict();
            String id = UUID.randomUUID().toString();
            long cancelledMs = System.currentTimeMillis();
            try {
                jdbc.update("""
                        INSERT INTO listing_signing_cancellation(cancellation_id,listing_id,signing_id,released_hold_id,
                          actor_user_id,request_id,request_hash,reason,revision_before,revision_after,cancelled_ms)
                        VALUES (?,?,?,?,?,?,?,?,?,?,?)
                        """, id, listingId, signing, hold, actor, input.requestId(), hash, reason, expected, expected + 1, cancelledMs);
            } catch (DuplicateKeyException race) {
                // This key can also race across different listing locks; revert the whole decision if it loses.
                throw conflict();
            }
            return new Receipt(id, listingId, signing, hold, expected + 1, Instant.ofEpochMilli(cancelledMs), "CANCELLED");
        }));
    }

    private long lockAndAuthorize(long listingId) {
        var rows = jdbc.query("""
                SELECT owner_user_id, broker_id FROM listing_info WHERE id=? AND deleted=0 FOR UPDATE
                """, (r, n) -> new Ownership(r.getObject(1, Long.class), r.getObject(2, Long.class)), listingId);
        long actor = requireAdmin();
        if (!rows.isEmpty()) {
            var current = rows.get(0);
            for (var grant : scope.getGrants()) {
                if (grant.reviewerUserId() != actor || grant.listingId() != listingId) continue;
                if (current.owner() != null ? current.owner().equals(grant.expectedOwnerUserId())
                        : current.broker() != null && current.broker().equals(grant.expectedLegacyBrokerId())) return actor;
            }
        }
        throw denied();
    }

    private static long requireAdmin() {
        AuthzRequestScope.requireOperation(OPERATION);
        if (!AuthzRequestScope.businessAdmin()) throw denied();
        return AuthzRequestScope.actorId();
    }

    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }

    public record Decision(String requestId, UUID holdId, Long expectedRegistrationRevision, String reason) { }
    public record Receipt(String cancellationId, long listingId, String signingId, String releasedHoldId,
                          long registrationRevision, Instant cancelledAt, String status) { }
    private record Ownership(Long owner, Long broker) { }
    private record Stored(Receipt receipt, byte[] hash) { }
}
