package com.bkanent.listing.service;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.ListingViewingAppointmentDayStoreReceipt;
import com.bkanent.common.rag.ListingViewingAppointmentRequest;
import com.bkanent.listing.customer.ListingViewingAppointmentClient;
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
public class ListingViewingAppointmentService {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final ListingViewingAppointmentClient customers;
    private ListingViewingAppointmentDayStoreProvenance dayStore;

    public ListingViewingAppointmentService(JdbcTemplate jdbc, PlatformTransactionManager tx, ListingViewingAppointmentClient customers) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(tx);
        this.customers = customers;
    }

    @org.springframework.beans.factory.annotation.Autowired(required=false)
    public void setDayStore(ListingViewingAppointmentDayStoreProvenance origin) { this.dayStore=origin; }

    public Receipt schedule(long listingId, Input in) {
        long actor = authorize();
        if (listingId <= 0 || in == null || in.inquiryId() == null || in.inquiryId() <= 0
                || in.expectedListingVersion() == null || in.expectedListingVersion() < 0
                || in.plannedAt() == null || !in.plannedAt().isAfter(Instant.EPOCH)
                || in.plannedAt().isAfter(Instant.parse("9999-12-31T23:59:59Z")) || in.plannedAt().getNano() % 1_000_000 != 0
                || in.requestId() == null || !in.requestId().matches("[A-Za-z0-9._:-]{1,96}")) {
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }
        long broker = AuthzRequestScope.requireBrokerIdentity();
        long plannedMs = in.plannedAt().toEpochMilli();
        byte[] hash = HexFormat.of().parseHex(AuthzCanonicalHash.bodyHash(("listing-viewing-appointment:v1\n" + listingId
                + "\n" + in.expectedListingVersion() + "\n" + in.inquiryId() + "\n" + plannedMs).getBytes(StandardCharsets.UTF_8)));
        // Signed remote verification happens outside the listing lock. Lookup/issuance cannot create an appointment.
        var proof = customers.verify(in.requestId(),listingId,in.expectedListingVersion(),in.inquiryId(),plannedMs);
        var origin=dayStore;
        final ListingViewingAppointmentDayStoreReceipt.Target target;
        final ListingViewingAppointmentDayStoreProvenance.Prepared prepared;
        // 保留既有 Customer 校验。已有键不访新 Auth 日票；锁内仍复核原回执，旧单不回填。
        if (origin!=null && !Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM listing_viewing_appointment WHERE actor_user_id=? AND request_id=?)
                """,Boolean.class,actor,in.requestId()))) {
            String customerEvidence=AuthzCanonicalHash.bodyHash((proof.requestId()+"\n"+proof.requestHash()+"\n"
                    +proof.buyerId()+"\n"+proof.expiresAtEpochSecond()).getBytes(StandardCharsets.US_ASCII));
            target=new ListingViewingAppointmentDayStoreReceipt.Target(listingId,in.expectedListingVersion(),in.inquiryId(),
                    plannedMs,in.requestId(),HexFormat.of().formatHex(hash),customerEvidence);
            prepared=origin.prepare(target);
        } else {
            target=null;
            prepared=null;
        }
        return Objects.requireNonNull(transaction.execute(tx -> {
            var rows = jdbc.query("""
                    SELECT version,status,deleted FROM listing_info WHERE id=? FOR UPDATE
                    """, (r, n) -> new ListingRow(r.getObject(1, Long.class), r.getString(2), r.getInt(3)), listingId);
            if (rows.size() != 1 || rows.get(0).deleted() != 0 || authorize() != actor
                    || AuthzRequestScope.requireBrokerIdentity() != broker) {
                throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            }
            long now = System.currentTimeMillis();
            if (now / 1000 >= proof.expiresAtEpochSecond()) throw new AuthzException(AuthzErrorCode.EXPIRED);

            var prior = jdbc.query("""
                    SELECT appointment_id,listing_id,inquiry_id,buyer_id,broker_id,planned_ms,created_ms,request_hash
                    FROM listing_viewing_appointment WHERE actor_user_id=? AND request_id=?
                    """, (r, n) -> new Entry(new Receipt(r.getString(1), r.getLong(2), r.getLong(3),
                    Instant.ofEpochMilli(r.getLong(6)), Instant.ofEpochMilli(r.getLong(7)), "SCHEDULED"),
                    r.getLong(4), r.getLong(5), r.getBytes(8)), actor, in.requestId());
            if (!prior.isEmpty()) {
                var previous = prior.get(0);
                if (previous.buyer() != proof.buyerId() || previous.broker() != broker
                        || !MessageDigest.isEqual(previous.hash(), hash)) throw conflict();
                return previous.receipt();
            }
            if (plannedMs <= now) throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
            var listing = rows.get(0);
            if (!"ON_SALE".equals(listing.status()) || !Objects.equals(listing.version(), in.expectedListingVersion())
                    || approved(listingId)) throw conflict();
            if (origin!=null && prepared==null) throw conflict();
            var id = UUID.randomUUID().toString();
            try {
                jdbc.update("""
                        INSERT INTO listing_viewing_appointment(appointment_id,listing_id,listing_version,inquiry_id,buyer_id,
                          actor_user_id,broker_id,request_id,request_hash,planned_ms,created_ms,status)
                        VALUES (?,?,?,?,?,?,?,?,?,?,?,'SCHEDULED')
                        """, id, listingId, listing.version(), in.inquiryId(), proof.buyerId(), actor, broker,
                        in.requestId(), hash, plannedMs, now);
            } catch (DuplicateKeyException race) {
                throw conflict();
            }
            if (prepared!=null) origin.recordInAppointment(prepared,target,id,actor,broker);
            return new Receipt(id,listingId,in.inquiryId(),in.plannedAt(),Instant.ofEpochMilli(now),"SCHEDULED");
        }));
    }

    private boolean approved(long listingId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM listing_signing_primary_hold h
                JOIN listing_signing_registration r ON r.signing_id=h.signing_id AND r.initial_hold_id=h.hold_id
                JOIN listing_signing_draft d ON d.draft_id=r.draft_id AND d.listing_id=h.listing_id
                WHERE h.listing_id=? AND r.status='APPROVED')
                """, Boolean.class, listingId));
    }

    private static long authorize() {
        AuthzRequestScope.requireOperation(ListingViewingAppointmentRequest.OPERATION);
        AuthzRequestScope.requireOperation(ListingViewingAppointmentRequest.CUSTOMER_OPERATION);
        return AuthzRequestScope.actorId();
    }
    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }
    public record Input(Long inquiryId, Long expectedListingVersion, Instant plannedAt, String requestId) { }
    public record Receipt(String appointmentId, long listingId, long inquiryId, Instant plannedAt, Instant createdAt, String originalStatus) { }
    private record Entry(Receipt receipt, long buyer, long broker, byte[] hash) { }
    private record ListingRow(Long version, String status, int deleted) { }
}
