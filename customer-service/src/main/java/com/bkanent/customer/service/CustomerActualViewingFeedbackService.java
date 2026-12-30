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
    private static final int RATING = 1, INTENTION = 2, CONCERNS = 4, LIKED = 8, NEXT_STEP = 16;
    private static final int SUPPORTED = RATING | INTENTION | CONCERNS;
    private final JdbcTemplate jdbc;
    private final java.time.Clock clock;
    private ViewingHistoryReviewService isolatedHistory;

    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void useIsolatedHistory(ViewingHistoryReviewService enabled) { isolatedHistory=enabled; }

    @org.springframework.beans.factory.annotation.Autowired
    public CustomerActualViewingFeedbackService(JdbcTemplate jdbc) {
        this(jdbc, java.time.Clock.systemUTC());
    }

    CustomerActualViewingFeedbackService(JdbcTemplate jdbc, java.time.Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** 当前实看详情和本人确切原反馈修订；不输出用户评价内容，不替本人确认。 */
    @Transactional(readOnly=true,isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public com.bkanent.common.viewing.StudioViewingHuman.Fact studioFeedback(com.bkanent.common.viewing.StudioViewingHuman.Request request){
        var r=request.ref();var caller=caller(CustomerActualViewingService.READ);
        Source source=Source.valueOf(r.source().name());UUID trip=UUID.fromString(r.target());long listing=r.listingId();
        var original=source==Source.FORMAL?formal(Long.parseLong(r.buyer()),trip,listing,caller,false):temporary(UUID.fromString(r.buyer()),trip,listing,caller,false);
        var receipt=request.actionRequestId()==null?null:byRequest(source,caller.actor(),request.actionRequestId(),false);
        long expected=request.expectedVersion();
        if(receipt!=null){
            if(!trip.equals(receipt.trip())||listing!=receipt.listing()||receipt.version()!=expected+1
                ||jdbc.queryForList("SELECT broker_id FROM "+source.table+" WHERE revision_id=? AND confirmed_by_user_id=?",Long.class,
                    receipt.id().toString(),caller.actor()).stream().noneMatch(x->x==caller.broker()))throw conflict();
            AuthzRequestScope.requireOperation(CustomerActualViewingService.READ);
            return new com.bkanent.common.viewing.StudioViewingHuman.Fact(r,listing,Long.toString(expected),true,false,
                original.occurredAt().toEpochMilli(),receipt.id().toString(),receipt.version());
        }
        var latest=latest(source,trip,listing);long actual=latest==null?0:latest.version();
        if(actual!=expected)throw new com.bkanent.common.rag.RagException(com.bkanent.common.rag.RagErrorCode.SOURCE_VERSION_CONFLICT);
        var edit=editability(source,original);
        boolean available=edit.ratingAvailable()||edit.intentionAvailable()||edit.concernsAvailable();
        AuthzRequestScope.requireOperation(CustomerActualViewingService.READ);
        return new com.bkanent.common.viewing.StudioViewingHuman.Fact(r,listing,Long.toString(expected),true,available,original.occurredAt().toEpochMilli(),null,null);
    }

    @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public Feedback current(long buyer, UUID trip, long listing) {
        var caller = caller(CustomerActualViewingService.READ);
        var original = formal(buyer, trip, listing, caller, false);
        var revision = latest(Source.FORMAL, trip, listing);
        AuthzRequestScope.requireOperation(CustomerActualViewingService.READ);
        return feedback(buyer, original, revision, editability(Source.FORMAL, original));
    }

    @Transactional
    public Feedback confirm(long buyer, UUID trip, long listing, Confirmation command) {
        var caller = caller(CONFIRM);
        var values = values(command);
        var original = formal(buyer, trip, listing, caller, true);
        return feedback(buyer, original, save(Source.FORMAL, original, caller, command, values), null);
    }

    @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public TemporaryFeedback currentTemporary(UUID buyer, UUID trip, long listing) {
        var caller = caller(CustomerActualViewingService.READ);
        var original = temporary(buyer, trip, listing, caller, false);
        var revision = latest(Source.TEMPORARY, trip, listing);
        AuthzRequestScope.requireOperation(CustomerActualViewingService.READ);
        AuthzRequestScope.requireOperation(CustomerTemporaryBuyerService.READ);
        return temporaryFeedback(buyer, original, revision, editability(Source.TEMPORARY, original));
    }

    @Transactional
    public TemporaryFeedback confirmTemporary(UUID buyer, UUID trip, long listing, Confirmation command) {
        var caller = caller(CONFIRM_TEMPORARY);
        var values = values(command);
        var original = temporary(buyer, trip, listing, caller, true);
        var revision = save(Source.TEMPORARY, original, caller, command, values);
        AuthzRequestScope.requireOperation(CustomerTemporaryBuyerService.READ);
        return temporaryFeedback(buyer, original, revision, null);
    }

    @Transactional(readOnly = true)
    public History<Feedback> history(long buyer, UUID trip, long listing, String before, int limit) {
        var caller = caller(CustomerActualViewingService.READ);
        var original = formal(buyer, trip, listing, caller, false);
        var page = history(Source.FORMAL, original, before, limit, revision -> feedback(buyer, original, revision, null));
        AuthzRequestScope.requireOperation(CustomerActualViewingService.READ);
        return page;
    }

    @Transactional(readOnly = true)
    public History<TemporaryFeedback> temporaryHistory(UUID buyer, UUID trip, long listing, String before, int limit) {
        var caller = caller(CustomerActualViewingService.READ);
        var original = temporary(buyer, trip, listing, caller, false);
        var page = history(Source.TEMPORARY, original, before, limit,
                revision -> temporaryFeedback(buyer, original, revision, null));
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
                || !CustomerActualViewingService.validRating(command.rating())
                || command.requestId() == null || !command.requestId().matches("[A-Za-z0-9._:-]{1,96}")) throw invalid();
        return new Values(optional(command.intention(), 240), optional(command.liked(), 1000),
                optional(command.concerns(), 1000), optional(command.nextStep(), 1000), command.rating());
    }

    private Revision save(Source source, Original original, Caller caller, Confirmation command, Values values) {
        // 已持原买方和逐套实看锁，复用原请求优先于月份与字段剩余机会。
        var previous = byRequest(source, caller.actor(), command.requestId(), false);
        if (previous != null) return receipt(source, original, previous, command, values);
        // 旧文字只作历史读取。仅原请求精确重放例外，任何新写拒绝旧字段。
        if (command.liked()!=null || command.nextStep()!=null) throw invalid();
        if(isolatedHistory!=null)isolatedHistory.requireNewOrdinaryFeedback(source.name(),original.tripId(),original.occurredAt());
        else if(ViewingHistoryReviewService.moved(jdbc,source.name(),original.tripId())!=null)throw conflict();
        // 无论是否启用历史审核试点，普通带看过北京自然月都不能再补反馈。
        if (!ordinaryMonth(original)) throw conflict();
        State state = state(source, original);
        int patch = mask(values);
        if (command.expectedVersion() != state.version() || patch == 0 || (patch & ~SUPPORTED) != 0
                || (patch & state.used()) != 0) throw conflict();
        Values merged = merge(state.values(), values);
        // 无实际变化的请求不是补充，不消耗机会；多字段中只要一项非法，整笔不落库。
        if (changes(state.values(), merged) != patch) throw conflict();

        // 使用最终实际确认时刻判月，避免检查历史修订耗时跨午夜后仍写入旧月。
        Instant confirmedAt = clock.instant();
        if (!ordinaryMonth(original,confirmedAt)) throw conflict();
        var id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO %s(revision_id,trip_id,listing_id,feedback_version,
                    confirmed_by_user_id,broker_id,confirmed_ms,request_id,intention,liked,concerns,next_step,rating,patch_mask)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE revision_id=revision_id
                """.formatted(source.table), id.toString(), original.tripId().toString(), original.listingId(),
                state.version() + 1, caller.actor(), caller.broker(),
                confirmedAt.toEpochMilli(), command.requestId(), merged.intention(), merged.liked(),
                merged.concerns(), merged.nextStep(), merged.rating(), patch);
        var accepted = byRequest(source, caller.actor(), command.requestId(), true);
        if (accepted == null) throw conflict();
        return receipt(source, original, accepted, command, values);
    }

    // 旧反馈为完整快照；只依据实际出现的原值变化认定已使用机会，不把旧文本推断为星级。
    private State state(Source source, Original original) {
        var all = jdbc.query(SELECT.formatted(source.table)
                + " WHERE trip_id=? AND listing_id=? ORDER BY feedback_version", REVISION,
                original.tripId().toString(), original.listingId());
        Values current = original.values();
        int used = 0;
        long version = 0;
        for (var revision : all) {
            if (revision.version() != version + 1) throw conflict();
            int changed = changes(current, revision.values());
            if (revision.patchMask() != null && (changed != revision.patchMask() || (used & changed) != 0)) {
                throw conflict();
            }
            used |= changed;
            version = revision.version();
            current = revision.values();
        }
        return new State(current, used, version);
    }

    private boolean ordinaryMonth(Original original) {
        return ordinaryMonth(original,clock.instant());
    }

    private static boolean ordinaryMonth(Original original,Instant confirmedAt) {
        return YearMonth.from(original.occurredAt().atZone(BUSINESS_ZONE))
                .equals(YearMonth.from(confirmedAt.atZone(BUSINESS_ZONE)));
    }

    private Editability editability(Source source, Original original) {
        boolean sealed = !ordinaryMonth(original) || ViewingHistoryReviewService.moved(jdbc,source.name(),original.tripId())!=null;
        boolean canConfirm = !sealed && AuthzRequestScope.hasOperation(source.permission);
        int available = canConfirm ? SUPPORTED & ~state(source, original).used() : 0;
        return new Editability((available & RATING) != 0, (available & INTENTION) != 0,
                (available & CONCERNS) != 0, (available & LIKED) != 0, (available & NEXT_STEP) != 0, sealed, canConfirm && available != 0);
    }

    private static int mask(Values v) {
        return (v.rating()!=null?RATING:0) | (v.intention()!=null?INTENTION:0) | (v.concerns()!=null?CONCERNS:0)
                | (v.liked()!=null?LIKED:0) | (v.nextStep()!=null?NEXT_STEP:0);
    }

    private static int changes(Values a, Values b) {
        return (!Objects.equals(a.rating(),b.rating())?RATING:0)
                | (!Objects.equals(a.intention(),b.intention())?INTENTION:0)
                | (!Objects.equals(a.concerns(),b.concerns())?CONCERNS:0)
                | (!Objects.equals(a.liked(),b.liked())?LIKED:0)
                | (!Objects.equals(a.nextStep(),b.nextStep())?NEXT_STEP:0);
    }

    private static Values merge(Values current, Values patch) {
        return new Values(patch.intention()==null?current.intention():patch.intention(),
                patch.liked()==null?current.liked():patch.liked(),
                patch.concerns()==null?current.concerns():patch.concerns(),
                patch.nextStep()==null?current.nextStep():patch.nextStep(),
                patch.rating()==null?current.rating():patch.rating());
    }

    private static Values patchedFields(Revision r) {
        int m=r.patchMask();
        Values v=r.values();
        return new Values((m&INTENTION)!=0?v.intention():null,(m&LIKED)!=0?v.liked():null,
                (m&CONCERNS)!=0?v.concerns():null,(m&NEXT_STEP)!=0?v.nextStep():null,(m&RATING)!=0?v.rating():null);
    }

    private record State(Values values,int used,long version) {}

    private Original formal(long buyer, UUID trip, long listing, Caller caller, boolean lock) {
        if (buyer <= 0 || listing <= 0 || trip == null) throw invalid();
        var profiles = jdbc.queryForList("""
                SELECT id FROM customer_profile WHERE id=? AND deleted=0 AND profile_type='CUSTOMER'
                  AND (owner_user_id=? OR (owner_user_id IS NULL AND broker_id=?))
                """ + (lock ? " FOR UPDATE" : ""), Long.class, buyer, caller.actor(), caller.broker());
        if (profiles.isEmpty()) throw denied();
        return original(Source.FORMAL, """
                SELECT i.occurred_ms,i.intention,i.liked,i.concerns,i.next_step,t.owner_user_id,t.recorded_ms,
                       i.time_basis,i.anomaly_reason,NULL,i.rating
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
                       i.time_basis,i.anomaly_reason,i.business_count_eligible,i.rating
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
                            new Values(r.getString(2), r.getString(3), r.getString(4), r.getString(5), r.getObject(11,Integer.class)),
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
                || command.expectedVersion() + 1 != revision.version()
                || !values.equals(revision.patchMask()==null ? revision.values() : patchedFields(revision))) {
            throw conflict();
        }
        AuthzRequestScope.requireOperation(source.permission);
        return revision;
    }

    private static Feedback feedback(long buyer, Original original, Revision revision, Editability editability) {
        if (revision == null) {
            return new Feedback(buyer, original.tripId(), original.listingId(), original.occurredAt(), 0,
                    null, null, null, original.values(), original.context(), editability);
        }
        return new Feedback(buyer, original.tripId(), original.listingId(), original.occurredAt(), revision.version(),
                revision.id(), revision.actor(), revision.confirmedAt(), revision.values(), original.context(), editability);
    }

    private static TemporaryFeedback temporaryFeedback(UUID buyer, Original original, Revision revision, Editability editability) {
        if (revision == null) {
            return new TemporaryFeedback(buyer, original.tripId(), original.listingId(), original.occurredAt(), 0,
                    null, null, null, original.values(), original.context(), editability);
        }
        return new TemporaryFeedback(buyer, original.tripId(), original.listingId(), original.occurredAt(),
                revision.version(), revision.id(), revision.actor(), revision.confirmedAt(), revision.values(), original.context(), editability);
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
                intention,liked,concerns,next_step,rating,patch_mask FROM %s
            """;
    private static final RowMapper<Revision> REVISION = (r, n) -> new Revision(UUID.fromString(r.getString(1)),
            UUID.fromString(r.getString(2)), r.getLong(3), r.getLong(4), r.getLong(5),
            Instant.ofEpochMilli(r.getLong(6)), new Values(r.getString(7), r.getString(8), r.getString(9), r.getString(10),r.getObject(11,Integer.class)),r.getObject(12,Integer.class));

    public record Confirmation(String requestId, Long expectedVersion, Boolean confirmed, String intention, String liked,
                               String concerns, String nextStep, @com.fasterxml.jackson.databind.annotation.JsonDeserialize(using = ViewingFeedbackRating.class) Integer rating) {}
    public record Values(String intention, String liked, String concerns, String nextStep, Integer rating) {}
    public record Feedback(long buyerId, UUID tripId, long listingId, Instant occurredAt, long version, UUID revisionId,
                           Long confirmedByUserId, Instant confirmedAt, Values values, ViewingContext viewingContext, Editability editability) {}
    public record TemporaryFeedback(UUID buyerRef, UUID tripId, long listingId, Instant occurredAt, long version,
                                    UUID revisionId, Long confirmedByUserId, Instant confirmedAt, Values values, ViewingContext viewingContext, Editability editability) {}
    static ViewingContext viewingContext(Instant occurred, String timeBasis, Boolean count, String anomaly) {
        return new ViewingContext(YearMonth.from(occurred.atZone(BUSINESS_ZONE)).toString(), timeBasis, count, anomaly);
    }

    public record Editability(boolean ratingAvailable, boolean intentionAvailable, boolean concernsAvailable,
                              boolean likedAvailable, boolean nextStepAvailable, boolean sealed, boolean canConfirm) {}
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
    private record Revision(UUID id, UUID trip, long listing, long version, long actor, Instant confirmedAt, Values values, Integer patchMask) {}
}
