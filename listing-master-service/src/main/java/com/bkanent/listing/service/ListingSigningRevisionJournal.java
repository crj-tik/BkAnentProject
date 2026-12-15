package com.bkanent.listing.service;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.listing.service.ListingSigningRegistrationService.RevisionReceipt;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;

/** Append-only review/correction history; never overwrites the first declaration. */
final class ListingSigningRevisionJournal {
    static final String RETURN = "RETURN";
    static final String RESUBMIT = "RESUBMIT";
    static final String PENDING = "PENDING_REVIEW";
    static final String CORRECTION = "CORRECTION_REQUIRED";
    private final JdbcTemplate jdbc;

    ListingSigningRevisionJournal(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    RevisionReceipt replay(long actor, String action, String request, byte[] hash) {
        var rows = jdbc.query("""
                SELECT event_id,listing_id,signing_id,hold_id,revision_after,recorded_ms,request_hash
                FROM listing_signing_revision WHERE actor_user_id=? AND action=? AND request_id=?
                """, (r, n) -> {
                    if (!MessageDigest.isEqual(r.getBytes(7), hash)) throw conflict();
                    return new RevisionReceipt(r.getString(1), r.getLong(2), r.getString(3), r.getString(4), r.getLong(5),
                            Instant.ofEpochMilli(r.getLong(6)), resultingStatus(action));
                }, actor, action, request);
        return rows.isEmpty() ? null : rows.get(0);
    }

    RevisionReceipt append(long listing, String signing, String hold, long actor, String action, String requestId,
                   byte[] hash, String reason, long expected, Facts facts) {
        return append(listing, signing, hold, actor, action, requestId, hash, reason, expected, facts, UUID.randomUUID().toString());
    }

    RevisionReceipt append(long listing, String signing, String hold, long actor, String action, String requestId,
                   byte[] hash, String reason, long expected, Facts facts, String event) {
        long now = System.currentTimeMillis();
        try {
            jdbc.update("""
                    INSERT INTO listing_signing_revision(signing_id,revision_after,event_id,listing_id,hold_id,
                      actor_user_id,action,request_id,request_hash,reason,recorded_ms,signed_at_ms,declared_price_yuan,
                      declared_evidence,listing_version,buyer_attestation_id,buyer_identity_revision,
                      seller_attestation_id,seller_identity_revision)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """, signing, expected + 1, event, listing, hold, actor, action, requestId, hash, reason, now,
                    facts.signedMs(), facts.price(), facts.evidence(), facts.listingVersion(), facts.buyerAttestation(),
                    facts.buyerRevision(), facts.sellerAttestation(), facts.sellerRevision());
        } catch (DuplicateKeyException race) {
            throw conflict();
        }
        return new RevisionReceipt(event, listing, signing, hold, expected + 1, Instant.ofEpochMilli(now), resultingStatus(action));
    }

    void advance(long listing, String signing, String hold, long expected, String before, String after) {
        // 已锁房源；原主位和当前主位都必须匹配，才允许推进版本。
        int updated = jdbc.update("""
                UPDATE listing_signing_registration SET status=?, registration_revision=?
                WHERE signing_id=? AND initial_hold_id=? AND registration_revision=? AND status=?
                AND draft_id IN (SELECT draft_id FROM listing_signing_draft WHERE listing_id=?)
                AND EXISTS (SELECT 1 FROM listing_signing_primary_hold WHERE listing_id=? AND signing_id=? AND hold_id=?)
                """, after, expected + 1, signing, hold, expected, before, listing, listing, signing, hold);
        if (updated != 1) throw conflict();
    }

    static String reason(long listing, UUID signing, UUID hold, Long revision, String requestId, String reason) {
        if (listing <= 0 || signing == null || hold == null || revision == null || revision <= 0 || revision == Long.MAX_VALUE
                || requestId == null || !requestId.matches("[A-Za-z0-9._:-]{1,96}")
                || reason == null || reason.isBlank() || reason.length() > 600) {
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }
        return reason.strip();
    }

    static byte[] hash(String action, long listing, UUID signing, UUID hold, long expected, byte[] factsHash, String reason) {
        String data = "listing-signing-revision:v1\n" + action + "\n" + listing + "\n" + signing + "\n" + hold
                + "\n" + expected + "\n" + (factsHash == null ? "" : HexFormat.of().formatHex(factsHash)) + "\n" + reason;
        return HexFormat.of().parseHex(AuthzCanonicalHash.bodyHash(data.getBytes(StandardCharsets.UTF_8)));
    }

    private static String resultingStatus(String action) {
        return RETURN.equals(action) ? CORRECTION : PENDING;
    }

    static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }

    record Facts(Long signedMs, java.math.BigDecimal price, String evidence, Long listingVersion, String buyerAttestation,
                 Long buyerRevision, String sellerAttestation, Long sellerRevision) {
        static Facts none() { return new Facts(null, null, null, null, null, null, null, null); }
    }

}
