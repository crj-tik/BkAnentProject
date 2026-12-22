package com.bkanent.listing.service;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.rag.ListingTemporaryAppointmentRequest;
import com.bkanent.listing.customer.ListingTemporaryAppointmentClient;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;

@Service
public class ListingTemporaryAppointmentService {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final ListingTemporaryAppointmentClient customers;
    private ListingHrTemporaryAppointmentOrigin hrTemporaryOrigin;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindHrTemporaryAppointmentOrigin(ListingHrTemporaryAppointmentOrigin origin){ hrTemporaryOrigin=origin; }

    public ListingTemporaryAppointmentService(JdbcTemplate jdbc, PlatformTransactionManager manager,
                                              ListingTemporaryAppointmentClient customers) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(manager);
        this.customers = customers;
    }

    private ListingHrScopeAdmission hrIntake;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindHrScopeAdmission(ListingHrScopeAdmission actual){hrIntake=actual;}

    public Receipt schedule(long listing, Input in) {
        authorize();
        long actor = AuthzRequestScope.actorId();
        long broker = AuthzRequestScope.requireBrokerIdentity();
        if (listing <= 0 || in == null || in.temporaryBuyerRef() == null || in.expectedListingVersion() == null
                || in.expectedListingVersion() < 0 || in.plannedAt() == null || !in.plannedAt().isAfter(Instant.EPOCH)
                || in.plannedAt().isAfter(Instant.parse("9999-12-31T23:59:59Z")) || in.plannedAt().getNano() % 1_000_000 != 0
                || in.requestId() == null || !in.requestId().matches("[A-Za-z0-9._:-]{1,96}")) {
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }
        long planned = in.plannedAt().toEpochMilli();
        var hash = HexFormat.of().parseHex(AuthzCanonicalHash.bodyHash(("temporary-appointment:v1\n" + listing
                + "\n" + in.expectedListingVersion() + "\n" + in.temporaryBuyerRef() + "\n" + planned)
                .getBytes(StandardCharsets.UTF_8)));
        var proof = customers.verify(in.requestId(), listing, in.expectedListingVersion(), in.temporaryBuyerRef(), planned);
        return transaction.execute(ignored -> {
            var scope=hrIntake==null?null:hrIntake.original(actor);
            if(scope!=null)hrIntake.locks(actor);
            Listing locked = loadAuthorizedSource(listing);
            long now = System.currentTimeMillis();
            if (now / 1000 >= proof.expiresAtEpochSecond()) throw new AuthzException(AuthzErrorCode.EXPIRED);
            Entry prior = find(actor, in.requestId(), false);
            if (prior != null) return replay(prior, hash, broker);
            if (planned <= now) throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
            if (!"ON_SALE".equals(locked.status()) || !in.expectedListingVersion().equals(locked.version()) || blocked(listing)) {
                throw conflict();
            }
            if(scope!=null)hrIntake.allowCreation(scope);
            String appointment = UUID.randomUUID().toString();
            jdbc.update("""
                    INSERT INTO listing_temporary_viewing_appointment(appointment_id,listing_id,listing_version,
                        temporary_buyer_ref,actor_user_id,broker_id,request_id,request_hash,planned_ms,created_ms,status)
                    VALUES (?,?,?,?,?,?,?,?,?,?,'SCHEDULED') ON DUPLICATE KEY UPDATE appointment_id=appointment_id
                    """, appointment, listing, locked.version(), in.temporaryBuyerRef().toString(), actor, broker,
                    in.requestId(), hash, planned, now);
            Entry accepted = find(actor, in.requestId(), true);
            if (accepted == null) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            if (System.currentTimeMillis() / 1000 >= proof.expiresAtEpochSecond()) {
                throw new AuthzException(AuthzErrorCode.EXPIRED);
            }
            if(hrTemporaryOrigin!=null&&appointment.equals(accepted.receipt().appointmentId()))
                hrTemporaryOrigin.append(listing,locked.version(),UUID.fromString(appointment),in,proof);
            if(scope!=null&&appointment.equals(accepted.receipt().appointmentId()))
                hrIntake.record(scope,ListingHrScopeAdmission.Kind.TEMPORARY,appointment);
            return replay(accepted, hash, broker);
        });
    }

    public SourceVersion sourceVersion(long listing) {
        authorize();
        AuthzRequestScope.requireBrokerIdentity();
        if (listing <= 0) throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        return transaction.execute(ignored -> {
            var source = loadAuthorizedSource(listing);
            // 与预约写入共用房源锁和阻断事实；旧审批缺主位不能使房源重新可约。
            if (!"ON_SALE".equals(source.status()) || blocked(listing)) throw conflict();
            if (source.version() == null || source.version() < 0) {
                throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            }
            authorize();
            return new SourceVersion(Long.toString(listing), Long.toString(source.version()));
        });
    }

    private Listing loadAuthorizedSource(long listing) {
        var rows = jdbc.query("""
                SELECT owner_user_id,broker_id,status,version FROM listing_info WHERE id=? AND deleted=0 FOR UPDATE
                """, (r, n) -> new Listing(r.getObject(1, Long.class), r.getObject(2, Long.class),
                r.getString(3), r.getObject(4, Long.class)), listing);
        if (rows.size() != 1) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        authorize();
        var row = rows.get(0);
        AuthzRequestScope.requireUserOrLegacyBrokerOwnership(row.owner(), row.broker(), "listing.read", "listing.read.all");
        return row;
    }

    private Entry find(long actor, String id, boolean lock) {
        var rows = jdbc.query("""
                SELECT appointment_id,listing_id,temporary_buyer_ref,broker_id,planned_ms,created_ms,request_hash
                FROM listing_temporary_viewing_appointment WHERE actor_user_id=? AND request_id=?
                """ + (lock ? " FOR UPDATE" : ""), (r, n) -> new Entry(new Receipt(r.getString(1), r.getLong(2),
                r.getString(3), Instant.ofEpochMilli(r.getLong(5)), Instant.ofEpochMilli(r.getLong(6)), "SCHEDULED"),
                r.getLong(4), r.getBytes(7)), actor, id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private boolean blocked(long listing) {
        // 签约与预约共用房源行锁；缺失现主位不能掩盖原审批。
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM listing_signing_primary_hold h
                    JOIN listing_signing_registration r ON r.signing_id=h.signing_id
                    WHERE h.listing_id=? AND r.status='APPROVED'
                    UNION ALL SELECT 1 FROM listing_signing_approval a WHERE a.listing_id=?
                    UNION ALL SELECT 1 FROM listing_transfer_completion c WHERE c.listing_id=?
                )
                """, Boolean.class, listing, listing, listing));
    }

    private static Receipt replay(Entry entry, byte[] hash, long broker) {
        authorize();
        if (entry.broker() != broker || !MessageDigest.isEqual(entry.hash(), hash)) throw conflict();
        return entry.receipt();
    }

    private static void authorize() {
        AuthzRequestScope.requireOperation(ListingTemporaryAppointmentRequest.LISTING_OPERATION);
        AuthzRequestScope.requireOperation(ListingTemporaryAppointmentRequest.CUSTOMER_OPERATION);
        AuthzRequestScope.requireOperation(AuthzRequestScope.hasOperation("listing.read.all") ? "listing.read.all" : "listing.read");
    }

    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }

    public record SourceVersion(String listingId, String listingVersion) {}
    public record Input(UUID temporaryBuyerRef, Long expectedListingVersion, Instant plannedAt, String requestId) {}
    public record Receipt(String appointmentId, long listingId, String temporaryBuyerRef, Instant plannedAt,
                          Instant createdAt, String originalStatus) {}
    private record Listing(Long owner, Long broker, String status, Long version) {}
    private record Entry(Receipt receipt, long broker, byte[] hash) {}
}
