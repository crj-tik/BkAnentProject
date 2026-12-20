package com.bkanent.customer.service;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.UUID;

@Service
public class CustomerActualViewingFeedbackService {
    public static final String CONFIRM = "customer.viewing.feedback.confirm.own";
    public static final String CONFIRM_TEMPORARY = "customer.viewing.feedback.confirm.temporary.own";
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");
    private final JdbcTemplate jdbc;
    private ViewingHistoryReviewService isolatedHistory;

    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void useIsolatedHistory(ViewingHistoryReviewService enabled) { isolatedHistory=enabled; }

    public CustomerActualViewingFeedbackService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(readOnly = true)
    public Feedback current(long buyer, UUID trip, long listing) {
        var caller = caller(CustomerActualViewingService.READ);
        var original = formal(buyer, trip, listing, caller, false);
        var revision = latest(Source.FORMAL, trip, listing);
        AuthzRequestScope.requireOperation(CustomerActualViewingService.READ);
        return feedback(buyer, original, revision);
    }

    @Transactional
    public Feedback confirm(long buyer, UUID trip, long listing, Confirmation command) {
        var caller = caller(CONFIRM);
        var values = values(command);
        var original = formal(buyer, trip, listing, caller, true);
        return feedback(buyer, original, save(Source.FORMAL, original, caller, command, values));
    }

    @Transactional(readOnly = true)
    public TemporaryFeedback currentTemporary(UUID buyer, UUID trip, long listing) {
        var caller = caller(CustomerActualViewingService.READ);
        var original = temporary(buyer, trip, listing, caller, false);
        var revision = latest(Source.TEMPORARY, trip, listing);
        AuthzRequestScope.requireOperation(CustomerActualViewingService.READ);
        AuthzRequestScope.requireOperation(CustomerTemporaryBuyerService.READ);
        return temporaryFeedback(buyer, original, revision);
    }

    @Transactional
    public TemporaryFeedback confirmTemporary(UUID buyer, UUID trip, long listing, Confirmation command) {
        var caller = caller(CONFIRM_TEMPORARY);
        var values = values(command);
        var original = temporary(buyer, trip, listing, caller, true);
        var revision = save(Source.TEMPORARY, original, caller, command, values);
        AuthzRequestScope.requireOperation(CustomerTemporaryBuyerService.READ);
        return temporaryFeedback(buyer, original, revision);
    }

    @Transactional(readOnly = true)
    public History<Feedback> history(long buyer, UUID trip, long listing, String before, int limit) {
        var caller = caller(CustomerActualViewingService.READ);
        var original = formal(buyer, trip, listing, caller, false);
        var page = history(Source.FORMAL, original, before, limit, revision -> feedback(buyer, original, revision));
        AuthzRequestScope.requireOperation(CustomerActualViewingService.READ);
        return page;
    }

    @Transactional(readOnly = true)
    public History<TemporaryFeedback> temporaryHistory(UUID buyer, UUID trip, long listing, String before, int limit) {
        var caller = caller(CustomerActualViewingService.READ);
        var original = temporary(buyer, trip, listing, caller, false);
        var page = history(Source.TEMPORARY, original, before, limit,
                revision -> temporaryFeedback(buyer, original, revision));
        AuthzRequestScope.requireOperation(CustomerActualViewingService.READ);
        AuthzRequestScope.requireOperation(CustomerTemporaryBuyerService.READ);
        return page;
    }

    private <T> History<T> history(Source source, Original original, String before, int limit,
                                   Function<Revision, T> render) {
        if (limit < 1 || limit > 25) throw invalid();
        String prefix = source.name() + "~" + original.tripId() + "~" + original.listingId() + "~";
        var sql = SELECT.formatted(source.table) + " WHERE trip_id=? AND listing_id=?";
        var trip = original.tripId().toString();
        var listing = original.listingId();
        var revisions = before.isEmpty()
                ? jdbc.query(sql + " ORDER BY feedback_version DESC LIMIT ?", REVISION, trip, listing, limit)
                : jdbc.query(sql + " AND feedback_version<? ORDER BY feedback_version DESC LIMIT ?", REVISION,
                        trip, listing, beforeVersion(prefix, before), limit);
        var items = new ArrayList<T>(limit);
        for (var revision : revisions) items.add(render.apply(revision));
        // Version zero is the immutable original record, not a confirmed feedback revision.
        // When a full page ends at version one, version zero is returned alone on the next page.
        String nextBefore = null;
        if (items.size() == limit) {
            nextBefore = prefix + revisions.get(items.size() - 1).version();
        } else {
            items.add(render.apply(null));
        }
        return new History<>(original.recordedBy(), original.recordedAt(), List.copyOf(items), nextBefore);
    }

    private static long beforeVersion(String prefix, String before) {
        if (!before.startsWith(prefix)) throw invalid();
        String number = before.substring(prefix.length());
        if (!number.matches("[1-9][0-9]{0,18}")) throw invalid();
        try {
            return Long.parseLong(number);
        } catch (NumberFormatException overflow) {
            throw invalid();
        }
    }

    private static Values values(Confirmation command) {
        if (command == null || !Boolean.TRUE.equals(command.confirmed()) || command.expectedVersion() == null
                || command.expectedVersion() < 0 || command.expectedVersion() == Long.MAX_VALUE
                || command.requestId() == null || !command.requestId().matches("[A-Za-z0-9._:-]{1,96}")) throw invalid();
        return new Values(optional(command.intention(), 240), optional(command.liked(), 1000),
                optional(command.concerns(), 1000), optional(command.nextStep(), 1000));
    }

    private Revision save(Source source, Original original, Caller caller, Confirmation command, Values values) {
        // Each entry point has already locked its own buyer and original item.
        var previous = byRequest(source, caller.actor(), command.requestId(), false);
        if (previous != null) return receipt(source, original, previous, command, values);
        if (isolatedHistory!=null) isolatedHistory.requireNewOrdinaryFeedback(source.name(),original.tripId(),original.occurredAt());

        var latest = latest(source, original.tripId(), original.listingId());
        long currentVersion = latest == null ? 0 : latest.version();
        if (command.expectedVersion() != currentVersion) throw conflict();

        var id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO %s(revision_id,trip_id,listing_id,feedback_version,
                    confirmed_by_user_id,broker_id,confirmed_ms,request_id,intention,liked,concerns,next_step)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE revision_id=revision_id
                """.formatted(source.table), id.toString(), original.tripId().toString(), original.listingId(),
                currentVersion + 1, caller.actor(), caller.broker(),
                System.currentTimeMillis(), command.requestId(), values.intention(), values.liked(),
                values.concerns(), values.nextStep());
        // Unique actor + request also covers simultaneous clicks addressed to different buyers/items.
        var accepted = byRequest(source, caller.actor(), command.requestId(), true);
        if (accepted == null) throw conflict();
        return receipt(source, original, accepted, command, values);
    }

    private Original formal(long buyer, UUID trip, long listing, Caller caller, boolean lock) {
        if (buyer <= 0 || listing <= 0 || trip == null) throw invalid();
        var profiles = jdbc.queryForList("""
                SELECT id FROM customer_profile WHERE id=? AND deleted=0 AND profile_type='CUSTOMER'
                  AND (owner_user_id=? OR (owner_user_id IS NULL AND broker_id=?))
                """ + (lock ? " FOR UPDATE" : ""), Long.class, buyer, caller.actor(), caller.broker());
        if (profiles.isEmpty()) throw denied();
        return original(Source.FORMAL, """
                SELECT i.occurred_ms,i.intention,i.liked,i.concerns,i.next_step,t.owner_user_id,t.recorded_ms,
                       i.time_basis,i.anomaly_reason,NULL
                FROM customer_actual_viewing_trip t JOIN customer_actual_viewing_item i ON i.trip_id=t.trip_id
                WHERE t.trip_id=? AND t.buyer_id=? AND t.owner_user_id=? AND t.broker_id=? AND i.listing_id=?
                """, buyer, trip, listing, caller, lock);
    }

    private Original temporary(UUID buyer, UUID trip, long listing, Caller caller, boolean lock) {
        AuthzRequestScope.requireOperation(CustomerTemporaryBuyerService.READ);
        if (buyer == null || trip == null || listing <= 0) throw invalid();
        var refs = jdbc.queryForList("""
                SELECT buyer_ref FROM customer_temporary_buyer_owner
                WHERE buyer_ref=? AND owner_user_id=? AND broker_id=?
                """ + (lock ? " FOR UPDATE" : ""), String.class, buyer.toString(), caller.actor(), caller.broker());
        if (refs.size() != 1) throw denied();
        // An identity link or archive is not a grant to become the original broker.
        return original(Source.TEMPORARY, """
                SELECT i.occurred_ms,i.intention,i.liked,i.concerns,i.next_step,t.owner_user_id,t.recorded_ms,
                       i.time_basis,i.anomaly_reason,i.business_count_eligible
                FROM customer_temporary_actual_viewing_trip t
                JOIN customer_temporary_actual_viewing_item i ON i.trip_id=t.trip_id
                WHERE t.trip_id=? AND t.temporary_buyer_ref=? AND t.owner_user_id=? AND t.broker_id=? AND i.listing_id=?
                """, buyer.toString(), trip, listing, caller, lock);
    }

    private Original original(Source source, String sql, Object buyer, UUID trip, long listing, Caller caller, boolean lock) {
        var items = jdbc.query(sql + (lock ? " FOR UPDATE" : ""),
                (r, n) -> {
                    Instant occurred = Instant.ofEpochMilli(r.getLong(1));
                    String timeBasis = r.getString(8);
                    Boolean count = source == Source.FORMAL
                            ? CustomerActualViewingService.businessCountEligible(timeBasis) : r.getObject(10, Boolean.class);
                    // 月份按真实发生时间归属；计数资格只读原始事实，反馈变更或历史回放均不改。
                    var context = viewingContext(occurred, timeBasis, count, r.getString(9));
                    return new Original(trip, listing, occurred,
                            new Values(r.getString(2), r.getString(3), r.getString(4), r.getString(5)),
                            r.getLong(6), Instant.ofEpochMilli(r.getLong(7)), context);
                },
                trip.toString(), buyer, caller.actor(), caller.broker(), listing);

        if (items.isEmpty()) throw denied();
        return items.get(0);
    }

    private Revision latest(Source source, UUID trip, long listing) {
        var revisions = jdbc.query(SELECT.formatted(source.table) + " WHERE trip_id=? AND listing_id=? ORDER BY feedback_version DESC LIMIT 1",
                REVISION, trip.toString(), listing);
        return revisions.isEmpty() ? null : revisions.get(0);
    }

    private Revision byRequest(Source source, long actor, String requestId, boolean lock) {
        var rows = jdbc.query(SELECT.formatted(source.table) + " WHERE confirmed_by_user_id=? AND request_id=?" + (lock ? " FOR UPDATE" : ""),
                REVISION, actor, requestId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static Revision receipt(Source source, Original original, Revision revision, Confirmation command, Values values) {
        // Validate the entire scoped payload even on replay; never substitute the latest feedback for a past receipt.
        if (!Objects.equals(original.tripId(), revision.trip()) || original.listingId() != revision.listing()
                || command.expectedVersion() + 1 != revision.version() || !values.equals(revision.values())) {
            throw conflict();
        }
        AuthzRequestScope.requireOperation(source.permission);
        return revision;
    }

    private static Feedback feedback(long buyer, Original original, Revision revision) {
        if (revision == null) {
            return new Feedback(buyer, original.tripId(), original.listingId(), original.occurredAt(), 0,
                    null, null, null, original.values(), original.context());
        }
        return new Feedback(buyer, original.tripId(), original.listingId(), original.occurredAt(), revision.version(),
                revision.id(), revision.actor(), revision.confirmedAt(), revision.values(), original.context());
    }

    private static TemporaryFeedback temporaryFeedback(UUID buyer, Original original, Revision revision) {
        if (revision == null) {
            return new TemporaryFeedback(buyer, original.tripId(), original.listingId(), original.occurredAt(), 0,
                    null, null, null, original.values(), original.context());
        }
        return new TemporaryFeedback(buyer, original.tripId(), original.listingId(), original.occurredAt(),
                revision.version(), revision.id(), revision.actor(), revision.confirmedAt(), revision.values(), original.context());
    }

    private static Caller caller(String permission) {
        AuthzRequestScope.requireOperation(permission);
        return new Caller(AuthzRequestScope.actorId(), AuthzRequestScope.requireBrokerIdentity());
    }

    private static String optional(String value, int max) {
        if (value != null && value.length() > max) throw invalid();
        return value == null || value.isBlank() ? null : value;
    }

    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    private static AuthzException invalid() { return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT); }
    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }

    private static final String SELECT = """
            SELECT revision_id,trip_id,listing_id,feedback_version,confirmed_by_user_id,confirmed_ms,
                intention,liked,concerns,next_step FROM %s
            """;
    private static final RowMapper<Revision> REVISION = (r, n) -> new Revision(UUID.fromString(r.getString(1)),
            UUID.fromString(r.getString(2)), r.getLong(3), r.getLong(4), r.getLong(5),
            Instant.ofEpochMilli(r.getLong(6)), new Values(r.getString(7), r.getString(8), r.getString(9), r.getString(10)));

    public record Confirmation(String requestId, Long expectedVersion, Boolean confirmed, String intention, String liked,
                               String concerns, String nextStep) {}
    public record Values(String intention, String liked, String concerns, String nextStep) {}
    public record Feedback(long buyerId, UUID tripId, long listingId, Instant occurredAt, long version, UUID revisionId,
                           Long confirmedByUserId, Instant confirmedAt, Values values, ViewingContext viewingContext) {}
    public record TemporaryFeedback(UUID buyerRef, UUID tripId, long listingId, Instant occurredAt, long version,
                                    UUID revisionId, Long confirmedByUserId, Instant confirmedAt, Values values, ViewingContext viewingContext) {}
    static ViewingContext viewingContext(Instant occurred, String timeBasis, Boolean count, String anomaly) {
        return new ViewingContext(YearMonth.from(occurred.atZone(BUSINESS_ZONE)).toString(), timeBasis, count, anomaly);
    }

    public record ViewingContext(String businessMonth, String timeBasis, Boolean businessCountEligible, String anomalyReason) {}
    public record History<T>(long recordedByUserId, Instant recordedAt, List<T> items, String nextBefore) {}
    private record Original(UUID tripId, long listingId, Instant occurredAt, Values values, long recordedBy,
                            Instant recordedAt, ViewingContext context) {}
    private enum Source {
        FORMAL("customer_actual_viewing_feedback", CONFIRM),
        TEMPORARY("customer_temporary_actual_viewing_feedback", CONFIRM_TEMPORARY);

        private final String table;
        private final String permission;

        Source(String table, String permission) {
            this.table = table;
            this.permission = permission;
        }
    }
    private record Caller(long actor, long broker) {}
    private record Revision(UUID id, UUID trip, long listing, long version, long actor, Instant confirmedAt, Values values) {}
}
