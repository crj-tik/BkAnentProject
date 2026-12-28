package com.bkanent.customer.service;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Strictly read-only projection; never makes a second copy of a trip or grants access by linkage alone. */
@Service
public class CustomerActualViewingTimelineService {
    private final JdbcTemplate jdbc;

    public CustomerActualViewingTimelineService(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page history(long buyerId, int limit, String after) {
        requirePermissions();
        long actor = AuthzRequestScope.actorId();
        long broker = AuthzRequestScope.requireBrokerIdentity();
        if (buyerId <= 0 || limit < 1 || limit > 25) throw invalid();
        Cursor cursor = parse(after);
        // These reads share one DB snapshot: current owner/proof and projected item details cannot come from different states.
        if (jdbc.queryForList("""
                SELECT id FROM customer_profile WHERE id=? AND deleted=0 AND profile_type='CUSTOMER'
                    AND (owner_user_id=? OR (owner_user_id IS NULL AND broker_id=?))
                """, Long.class, buyerId, actor, broker).size() != 1) {
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
        var args = new ArrayList<Object>(List.of(buyerId, actor, buyerId, actor, broker));
        String tail = "";
        if (cursor != null) {
            tail = """
                    WHERE (recorded_ms < ? OR (recorded_ms = ? AND (source_rank < ?
                        OR (source_rank = ? AND trip_id < ?))))
                    """;
            args.addAll(List.of(cursor.ms(), cursor.ms(), cursor.rank(), cursor.rank(), cursor.trip()));
        }
        args.add(limit + 1);
        var trips = jdbc.query("""
                SELECT trip_id,owner_user_id,recorded_ms,source_rank FROM (
                    SELECT f.trip_id,f.owner_user_id,f.recorded_ms,0 AS source_rank
                    FROM customer_actual_viewing_trip f WHERE f.buyer_id=? AND f.owner_user_id=?
                    UNION ALL
                    SELECT t.trip_id,t.owner_user_id,t.recorded_ms,1 AS source_rank
                    FROM customer_temporary_buyer_link l
                    JOIN customer_profile p ON p.id=l.formal_profile_id AND p.deleted=0 AND p.profile_type='CUSTOMER'
                        AND p.identity_revision=l.identity_revision
                    JOIN customer_identity_attestation a ON a.profile_id=p.id AND a.attestation_id=l.identity_attestation_id
                    JOIN customer_temporary_buyer_owner o ON o.buyer_ref=l.temporary_buyer_ref
                        AND o.owner_user_id=l.owner_user_id AND o.broker_id=l.broker_id
                    JOIN customer_temporary_actual_viewing_trip t ON t.temporary_buyer_ref=o.buyer_ref
                        AND t.owner_user_id=o.owner_user_id AND t.broker_id=o.broker_id
                    WHERE l.formal_profile_id=? AND l.owner_user_id=? AND l.broker_id=?
                ) eligible
                """ + tail + " ORDER BY recorded_ms DESC,source_rank DESC,trip_id DESC LIMIT ?",
                (r, n) -> new Header(r.getString(1), r.getLong(2), r.getLong(3), r.getInt(4)), args.toArray());
        return project(trips, limit);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page archivedHistory(UUID temporaryRef, int limit, String after) {
        requirePermissions();
        if (limit < 1 || limit > 25) throw invalid();
        Cursor cursor = parse(after);
        if (cursor != null && cursor.rank() != 1) throw invalid();
        long actor = AuthzRequestScope.actorId();
        long broker = AuthzRequestScope.requireBrokerIdentity();
        var scope = List.of(temporaryRef.toString(), actor, broker);
        currentArchive(scope);
        var args = new ArrayList<Object>(scope);
        String tail = "";
        if (cursor != null) {
            tail = " AND (recorded_ms < ? OR (recorded_ms = ? AND trip_id < ?)) ";
            args.addAll(List.of(cursor.ms(), cursor.ms(), cursor.trip()));
        }
        args.add(limit + 1);
        var trips = jdbc.query("""
                SELECT trip_id,owner_user_id,recorded_ms FROM customer_temporary_actual_viewing_trip
                WHERE temporary_buyer_ref=? AND owner_user_id=? AND broker_id=?
                """ + tail + " ORDER BY recorded_ms DESC,trip_id DESC LIMIT ?",
                (r, n) -> new Header(r.getString(1), r.getLong(2), r.getLong(3), 1), args.toArray());
        return project(trips, limit);
    }

    @Transactional(readOnly = true)
    public String archiveDigest(UUID temporaryRef) {
        requirePermissions();
        long actor = AuthzRequestScope.actorId();
        long broker = AuthzRequestScope.requireBrokerIdentity();
        var proof = currentArchive(List.of(temporaryRef.toString(), actor, broker));
        String binding = "customer-appointment-archive:v1\n" + temporaryRef + "\n" + actor + "\n"
                + broker + "\n" + proof.id() + "\n" + proof.revision() + "\n" + proof.linkedMs();
        return com.bkanent.common.authz.AuthzCanonicalHash.bodyHash(binding.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private ArchiveProof currentArchive(List<?> scope) {
        // Use the formal profile only as a proof guard, never as a read scope for this caller.
        var proofs = jdbc.query("""
                SELECT l.identity_attestation_id,l.identity_revision,l.linked_ms FROM customer_temporary_buyer_link l
                JOIN customer_temporary_buyer_owner o ON o.buyer_ref=l.temporary_buyer_ref
                    AND o.owner_user_id=l.owner_user_id AND o.broker_id=l.broker_id
                JOIN customer_profile p ON p.id=l.formal_profile_id AND p.deleted=0 AND p.profile_type='CUSTOMER'
                    AND p.identity_revision=l.identity_revision
                JOIN customer_identity_attestation a ON a.profile_id=p.id AND a.attestation_id=l.identity_attestation_id
                WHERE l.temporary_buyer_ref=? AND l.owner_user_id=? AND l.broker_id=?
                """, (r, n) -> new ArchiveProof(r.getString(1), r.getLong(2), r.getLong(3)), scope.toArray());
        if (proofs.size() != 1) {
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
        return proofs.get(0);
    }

    private record ArchiveProof(String id, long revision, long linkedMs) {}

    private Page project(List<Header> trips, int limit) {
        if (trips.isEmpty()) {
            requirePermissions();
            return new Page(List.of(), null);
        }
        var page = trips.subList(0, Math.min(trips.size(), limit));
        var formal = loadItems(page, 0);
        var temporary = loadItems(page, 1);
        var result = new ArrayList<Trip>(page.size());
        for (var row : page) {
            boolean historic = row.rank() == 1;
            List<Item> items = (historic ? temporary : formal).get(row.id());
            if (items == null || items.isEmpty()) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            var moved=ViewingHistoryReviewService.moved(jdbc,historic?"TEMPORARY":"FORMAL",java.util.UUID.fromString(row.id()));
            result.add(new Trip(row.id(), historic ? "LINKED_TEMPORARY" : "FORMAL", row.actor(),
                    Instant.ofEpochMilli(row.ms()), List.copyOf(items),moved==null?null:moved.historyCaseId(),
                    moved==null?null:moved.historyState(),moved==null?null:moved.historyBusinessMonth()));
        }
        requirePermissions();
        var last = page.get(page.size() - 1);
        String next = trips.size() > limit ? last.ms() + "~" + last.rank() + "~" + last.id() : null;
        return new Page(List.copyOf(result), next);
    }

    private Map<String, List<Item>> loadItems(List<Header> page, int rank) {
        var ids = page.stream().filter(row -> row.rank() == rank).map(Header::id).toArray(String[]::new);
        var result = new HashMap<String, List<Item>>();
        if (ids.length == 0) return result;
        String selection = rank == 1
                ? """
                    SELECT i.trip_id,i.listing_id,NULL,i.verified_listing_version,i.occurred_ms,i.time_basis,i.intention,i.liked,i.concerns,i.next_step,i.anomaly_reason,i.business_count_eligible,i.rating,
                    vt.time_version,vt.occurred_ms,vt.time_basis,vt.business_count_eligible,vt.anomaly_reason
                    FROM customer_temporary_actual_viewing_item i LEFT JOIN customer_viewing_effective_time vt
                      ON vt.source_kind='TEMPORARY' AND vt.trip_id=i.trip_id AND vt.listing_id=i.listing_id
                    """
                : """
                    SELECT i.trip_id,i.listing_id,i.source_inquiry_id,i.checked_listing_version,i.occurred_ms,i.time_basis,i.intention,i.liked,i.concerns,i.next_step,i.anomaly_reason,NULL,i.rating,
                    vt.time_version,vt.occurred_ms,vt.time_basis,vt.business_count_eligible,vt.anomaly_reason
                    FROM customer_actual_viewing_item i LEFT JOIN customer_viewing_effective_time vt
                      ON vt.source_kind='FORMAL' AND vt.trip_id=i.trip_id AND vt.listing_id=i.listing_id
                    """;
        String placeholders = String.join(",", Collections.nCopies(ids.length, "?"));
        jdbc.query(selection + " WHERE i.trip_id IN (" + placeholders + ") ORDER BY i.trip_id,i.ordinal_no",
                r -> {
                    Instant originalOccurred = Instant.ofEpochMilli(r.getLong(5));
                    String originalBasis = r.getString(6);
                    String originalAnomaly = r.getString(11);
                    Boolean originalCount = rank == 0 ? CustomerActualViewingService.businessCountEligible(originalBasis)
                            : r.getObject(12, Boolean.class);
                    Long version=r.getObject(14,Long.class);
                    Instant occurred=version==null?originalOccurred:Instant.ofEpochMilli(r.getLong(15));
                    String basis=version==null?originalBasis:r.getString(16);
                    Boolean count=version==null?originalCount:r.getObject(17,Boolean.class);
                    String anomaly=version==null?originalAnomaly:r.getString(18);
                    // 同一个原逐套项只投影一个有效时间；保留原发生和分类供回读，不制造第二事实。
                    var item = new Item(r.getLong(2), r.getObject(3, Long.class), r.getString(4), occurred,
                            basis, r.getString(7), r.getString(8), r.getString(9), r.getString(10), count, anomaly,
                            CustomerActualViewingFeedbackService.viewingContext(occurred, basis, count, anomaly), r.getObject(13,Integer.class),
                            version,version==null?null:originalOccurred,version==null?null:originalBasis,
                            version==null?null:originalCount,version==null?null:originalAnomaly);
                    result.computeIfAbsent(r.getString(1), key -> new ArrayList<>()).add(item);
                }, (Object[]) ids);
        return result;
    }

    private static void requirePermissions() {
        AuthzRequestScope.requireOperation(CustomerActualViewingService.READ);
        AuthzRequestScope.requireOperation(CustomerTemporaryBuyerService.READ);
    }

    private static Cursor parse(String raw) {
        if (raw != null && raw.isEmpty()) return null;
        if (raw == null || !raw.matches("[1-9][0-9]{0,17}~[01]~[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}")) {
            throw invalid();
        }
        var fields = raw.split("~", 3);
        return new Cursor(Long.parseLong(fields[0]), Integer.parseInt(fields[1]), fields[2]);
    }

    private static AuthzException invalid() { return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT); }

    public record Page(List<Trip> items, String nextAfter) {}
    public record Trip(String tripId, String origin, long recordedByUserId, Instant recordedAt, List<Item> items,
                       @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) java.util.UUID historyCaseId,@com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String historyState,@com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String historyBusinessMonth) {}
    public record Item(long listingId, Long sourceInquiryId, String checkedListingVersion, Instant occurredAt,
                       String timeBasis, String intention, String liked, String concerns, String nextStep,
                       Boolean businessCountEligible, String anomalyReason,
                       CustomerActualViewingFeedbackService.ViewingContext viewingContext, Integer rating,
                       Long timeVersion,Instant originalOccurredAt,String originalTimeBasis,Boolean originalBusinessCountEligible,String originalAnomalyReason) {}
    private record Header(String id, long actor, long ms, int rank) {}
    private record Cursor(long ms, int rank, String trip) {}
}
