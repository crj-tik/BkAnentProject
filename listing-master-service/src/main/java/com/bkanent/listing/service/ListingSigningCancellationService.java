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
    private final ListingSigningCurrentVersionService versions;

    public ListingSigningCancellationService(JdbcTemplate jdbc, PlatformTransactionManager tx,
                                             ListingSigningCancellationScopeProperties scope,
                                             ListingSigningCurrentVersionService versions) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(tx);
        this.scope = scope;
        this.versions = versions;
    }

    public Receipt cancel(long listingId, UUID signingId, Decision input) {
        requireAction();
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
            var owner = versions.lockListing(listingId);
            long actor = authorizeLocked(listingId, signingId, owner);
            var previous = jdbc.query("""
                    SELECT cancellation_id,listing_id,signing_id,released_hold_id,revision_after,cancelled_ms,request_hash
                    FROM listing_signing_cancellation WHERE actor_user_id=? AND request_id=?
                    """, (r, n) -> new Stored(new Receipt(r.getString(1), r.getLong(2), r.getString(3), r.getString(4),
                    r.getLong(5), Instant.ofEpochMilli(r.getLong(6)), "CANCELLED"), r.getBytes(7)), actor, input.requestId());
            // 重试只返回旧回执，不读取或释放下一笔签约的主位。
            if (!previous.isEmpty()) {
                var stored = previous.get(0);
                if (stored.receipt().listingId() != listingId || !MessageDigest.isEqual(stored.hash(), hash)) throw conflict();
                return stored.receipt();
            }
            // 合法旧取消已原样返回；新的主位释放不能越过同案真实待审准备。
            versions.requireSigningMutationOpen(listingId,signingId);
            // 只有精确版本的未批准签约可取消，且只释放与签约号和主位号同时相符的记录。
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
                // 不同房源也可能撞到同一请求号，此时整个取消回滚。
                throw conflict();
            }
            if(waitlist==null)ListingSigningWaitlist.failIfDisabledWithActiveOrders(jdbc,listingId);
            if(waitlist!=null)waitlist.afterOriginalReleased(listingId,UUID.fromString(id));
            emitSales(com.bkanent.common.sales.SalesBusinessEvent.Kind.CANCELLED,signing,id,cancelledMs);
            authorizeLocked(listingId, signingId, owner);
            return new Receipt(id, listingId, signing, hold, expected + 1, Instant.ofEpochMilli(cancelledMs), "CANCELLED");
        }));
    }

    private ListingSigningWaitlist waitlist;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindWaitlist(ListingSigningWaitlist actual){waitlist=actual;}

    private long authorizeLocked(long listing, UUID signing, ListingSigningCurrentVersionService.LockedListing owner) {
        requireAction();
        long actor = AuthzRequestScope.actorId();
        if (versions.designatedFollowUp(listing,signing)) throw denied();
        if (versions.canReviewCompany(listing, signing)) return actor;
        // 旧管理员仍需本动作的逐房授权，仍不能办理本人参与的双经纪签约。
        if (AuthzRequestScope.businessAdmin() && scope.getGrants().stream().anyMatch(g ->
                g.reviewerUserId() == actor && g.listingId() == listing
                && (owner.user() != null ? owner.user().equals(g.expectedOwnerUserId())
                : owner.broker() != null && owner.broker().equals(g.expectedLegacyBrokerId())))
                && !versions.isCollaborationParticipant(listing, signing)) return actor;
        throw denied();
    }

    private void requireAction() {
        AuthzRequestScope.requireOperation(OPERATION);
        if (!AuthzRequestScope.businessAdmin() && versions.queueCompany() == null) throw denied();
    }

    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }

    public record Decision(String requestId, UUID holdId, Long expectedRegistrationRevision, String reason) { }
    public record Receipt(String cancellationId, long listingId, String signingId, String releasedHoldId,
                          long registrationRevision, Instant cancelledAt, String status) { }
    private record Stored(Receipt receipt, byte[] hash) { }
    private ListingSalesEventOutbox salesEvents;
    @org.springframework.beans.factory.annotation.Autowired
    void bindSalesEvents(ListingSalesEventOutbox value){salesEvents=value;}
    private void emitSales(com.bkanent.common.sales.SalesBusinessEvent.Kind kind,String signing,String fact,long recorded){
        if(salesEvents!=null)salesEvents.append(kind,signing,fact,recorded);
    }
}
