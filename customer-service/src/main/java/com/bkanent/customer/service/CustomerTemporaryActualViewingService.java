package com.bkanent.customer.service;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.rpc.ListingActualViewingRpcService.Disposition;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

@Service
public class CustomerTemporaryActualViewingService {
    private final JdbcTemplate jdbc;
    private final ListingDirectActualViewingClient listing;
    private final TransactionTemplate transaction;
    private final ViewingRegistrationMonthPolicy months;
    private ViewingHistoryReviewService isolatedHistory;
    private ViewingAnomalyService isolatedAnomalies;
    private TemporaryViewingRegistrationOrigin registrationOrigin;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void useRegistrationOrigin(TemporaryViewingRegistrationOrigin origin){registrationOrigin=origin;}
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void useIsolatedAnomalies(ViewingAnomalyService enabled){ isolatedAnomalies=enabled; }
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void useIsolatedViewingHistory(ViewingHistoryReviewService enabled){ isolatedHistory=enabled; }

    public CustomerTemporaryActualViewingService(JdbcTemplate jdbc, ListingDirectActualViewingClient listing,
                                                 PlatformTransactionManager manager, ViewingRegistrationMonthPolicy months) {
        this.jdbc = jdbc;
        this.listing = listing;
        this.transaction = new TransactionTemplate(manager);
        this.months = months;
    }

    public Trip record(UUID buyerRef, Command input) {
        Owner owner = owner(CustomerActualViewingService.WRITE);
        validate(input);
        var command = new Command(input.requestId(), List.copyOf(input.items()));
        String buyer = buyerRef.toString();
        byte[] fingerprint = hash(buyer, command.items());
        requireOwned(buyer, owner, false);
        if (findRequest(owner, command.requestId(), false) != null) {
            return recover(buyer, owner, command.requestId(), fingerprint,
                    new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT));
        }
        var evidence = new ArrayList<Disposition>(command.items().size());
        try {
            months.requireOrdinaryMonth(command.items().stream().map(Entry::occurredAt), Instant.now());
            for (var entry : command.items()) {
                var timeBasis = listing.requireEligible(entry.listingId(), entry.expectedListingVersion(),
                        entry.occurredAt().toEpochMilli());
                // 次日起需真实异常原因并保留事实，其他类别不能借异常原因改变计数。
                if ((timeBasis == Disposition.AFTER_SIGNING_APPROVAL_DAY_ANOMALY) != (entry.anomalyReason() != null)) {
                    throw invalid();
                }
                evidence.add(timeBasis);
            }
        } catch (AuthzException | ViewingRegistrationMonthPolicy.HistoryReviewRequired rejected) {
            // The other copy of a concurrent request may already have committed.
            return recover(buyer, owner, command.requestId(), fingerprint, rejected);
        }
        return transaction.execute(status -> persist(buyer, owner, command, fingerprint, evidence));
    }

    public CustomerActualViewingService.AnomalyPrecheck precheck(UUID buyerRef, PrecheckRequest input) {
        var original = owner(CustomerActualViewingService.WRITE);
        if (buyerRef == null || input == null || !validSource(input.listingId(), input.expectedListingVersion(),
                input.occurredAt(), Instant.now())) throw invalid();
        String buyer = buyerRef.toString();
        requireOwned(buyer, original, false);
        CustomerActualViewingService.ReasonStatus result;
        Disposition basis=null;
        try {
            basis = listing.requireEligible(input.listingId(), input.expectedListingVersion(),
                    input.occurredAt().toEpochMilli());
            result = basis == Disposition.AFTER_SIGNING_APPROVAL_DAY_ANOMALY
                    ? CustomerActualViewingService.ReasonStatus.REASON_REQUIRED
                    : CustomerActualViewingService.ReasonStatus.REASON_NOT_REQUIRED;
        } catch (AuthzException unavailable) {
            if (unavailable.code() != AuthzErrorCode.AUTHORIZATION_UNAVAILABLE) throw unavailable;
            result = CustomerActualViewingService.ReasonStatus.UNDETERMINED;
        }
        // 不跨服务持锁：响应前重核原经办与权限，正式写入仍独立查当前房源。
        var current = owner(CustomerActualViewingService.WRITE);
        if (!original.equals(current)) throw denied();
        AuthzRequestScope.requireOperation(AuthzRequestScope.hasOperation("listing.read.all") ? "listing.read.all" : "listing.read");
        requireOwned(buyer, current, false);
        return CustomerActualViewingService.AnomalyPrecheck.authoritative(result,basis);
    }

    private Trip recover(String buyer, Owner owner, String requestId, byte[] hash, RuntimeException original) {
        return transaction.execute(status -> {
            requireOwned(buyer, owner, true);
            var row = findRequest(owner, requestId, false);
            if (row == null) throw original;
            return replay(row, buyer, owner, hash);
        });
    }

    private Trip persist(String buyer, Owner owner, Command command, byte[] hash, List<Disposition> evidence) {
        requireOwned(buyer, owner, true);
        var previous = findRequest(owner, command.requestId(), false);
        if (previous != null) return replay(previous, buyer, owner, hash);
        // 旧文字只能从原记录读取；原请求重放在此之前返回。
        if (command.items().stream().anyMatch(item -> item.liked()!=null || item.nextStep()!=null)) throw invalid();
        String trip = UUID.randomUUID().toString();
        long recorded = System.currentTimeMillis();
        // 现归属锁内复用同一登记时刻，整笔核验完成才允许创建临客实看。
        months.requireOrdinaryMonth(command.items().stream().map(Entry::occurredAt), Instant.ofEpochMilli(recorded));
        jdbc.update("""
                INSERT INTO customer_temporary_actual_viewing_trip(trip_id,temporary_buyer_ref,owner_user_id,broker_id,
                    request_id,request_hash,recorded_ms) VALUES (?,?,?,?,?,?,?)
                ON DUPLICATE KEY UPDATE trip_id=trip_id
                """, trip, buyer, owner.actor(), owner.broker(), command.requestId(), hash, recorded);
        var accepted = findRequest(owner, command.requestId(), true);
        if (accepted == null) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        if (!trip.equals(accepted.tripId())) return replay(accepted, buyer, owner, hash);
        for (int i = 0; i < command.items().size(); i++) {
            var item = command.items().get(i);
            if(isolatedHistory!=null)isolatedHistory.requireNoShiftedOrdinaryRepeat(ViewingHistoryReviewService.BuyerKind.TEMPORARY,
                    owner.actor(),buyer,item.listingId(),item.occurredAt().toEpochMilli());
            else ViewingHistoryReviewService.requireNoShiftedOrdinaryRepeat(jdbc,ViewingHistoryReviewService.BuyerKind.TEMPORARY,
                    owner.actor(),buyer,item.listingId(),item.occurredAt().toEpochMilli());
            jdbc.update("""
                    INSERT INTO customer_temporary_actual_viewing_item(trip_id,ordinal_no,listing_id,verified_listing_version,
                        occurred_ms,time_basis,intention,liked,concerns,next_step,business_count_eligible,anomaly_reason,rating)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """, trip, i + 1, item.listingId(), item.expectedListingVersion(), item.occurredAt().toEpochMilli(),
                    evidence.get(i).name(), item.intention(), item.liked(), item.concerns(), item.nextStep(),
                    evidence.get(i) != Disposition.AFTER_SIGNING_APPROVAL_DAY_ANOMALY, item.anomalyReason(), item.rating());
            if(registrationOrigin!=null)registrationOrigin.record(trip,buyer,owner.actor(),owner.broker(),item.listingId(),
                    item.expectedListingVersion(),item.occurredAt().toEpochMilli(),recorded,hash);
            if(isolatedAnomalies!=null && evidence.get(i)==Disposition.AFTER_SIGNING_APPROVAL_DAY_ANOMALY)
                isolatedAnomalies.freezeTemporary(trip,buyer,owner.actor(),owner.broker(),item.listingId(),
                        item.expectedListingVersion(),item.occurredAt().toEpochMilli(),recorded,hash);
        }
        owner(CustomerActualViewingService.WRITE);
        return load(accepted);
    }

    /** 临客先核本人归属；实际发生时点和指定房源版仍以原人登记的领域校验为准。 */
    @Transactional(readOnly = true)
    public com.bkanent.common.viewing.StudioViewingHuman.Fact studioActual(com.bkanent.common.viewing.StudioViewingHuman.Request request){
        var r=request.ref();var caller=owner(CustomerActualViewingService.READ);requireOwned(r.buyer(),caller,false);
        var original=request.actionRequestId()==null?null:findRequest(caller,request.actionRequestId(),false);
        if(original==null){
            boolean write=AuthzRequestScope.hasOperation(CustomerActualViewingService.WRITE)
                    &&(AuthzRequestScope.hasOperation("listing.read")||AuthzRequestScope.hasOperation("listing.read.all"));
            return new com.bkanent.common.viewing.StudioViewingHuman.Fact(r,r.listingId(),Long.toString(request.expectedVersion()),false,write,null,null,null);
        }
        if(!r.buyer().equals(original.buyerRef())||caller.broker()!=original.broker())throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        var trip=load(original);if(trip.items().size()!=1)throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        var item=trip.items().get(0);String version=Long.toString(item.verifiedListingVersion());
        if(item.listingId()!=r.listingId()||!Objects.equals(request.frozenListingId(),item.listingId())||!Objects.equals(request.frozenSourceVersion(),version))
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        owner(CustomerActualViewingService.READ);
        return new com.bkanent.common.viewing.StudioViewingHuman.Fact(r,item.listingId(),version,true,false,item.occurredAt().toEpochMilli(),trip.tripId(),null);
    }

    @Transactional(readOnly = true)
    public Trip read(UUID buyerRef, UUID tripId) {
        var owner = owner(CustomerActualViewingService.READ);
        requireOwned(buyerRef.toString(), owner, false);
        var rows = jdbc.query("""
                SELECT trip_id,temporary_buyer_ref,owner_user_id,broker_id,recorded_ms,request_hash
                FROM customer_temporary_actual_viewing_trip WHERE trip_id=? AND temporary_buyer_ref=?
                AND owner_user_id=? AND broker_id=?
                """, CustomerTemporaryActualViewingService::row, tripId.toString(), buyerRef.toString(),
                owner.actor(), owner.broker());
        if (rows.size() != 1) throw denied();
        var result = load(rows.get(0),true);
        owner(CustomerActualViewingService.READ);
        return result;
    }

    private void requireOwned(String buyer, Owner owner, boolean lock) {
        if (jdbc.queryForList("""
                SELECT buyer_ref FROM customer_temporary_buyer_owner WHERE buyer_ref=? AND owner_user_id=? AND broker_id=?
                """ + (lock ? " FOR UPDATE" : ""), String.class, buyer, owner.actor(), owner.broker()).size() != 1) {
            throw denied();
        }
    }

    private static Owner owner(String operation) {
        AuthzRequestScope.requireOperation(operation);
        AuthzRequestScope.requireOperation(CustomerTemporaryBuyerService.READ);
        return new Owner(AuthzRequestScope.actorId(), AuthzRequestScope.requireBrokerIdentity());
    }

    private TripRow findRequest(Owner owner, String id, boolean lock) {
        var matches = jdbc.query("""
                SELECT trip_id,temporary_buyer_ref,owner_user_id,broker_id,recorded_ms,request_hash
                FROM customer_temporary_actual_viewing_trip WHERE owner_user_id=? AND request_id=?
                """ + (lock ? " FOR UPDATE" : ""), CustomerTemporaryActualViewingService::row, owner.actor(), id);
        return matches.isEmpty() ? null : matches.get(0);
    }

    private Trip replay(TripRow row, String buyer, Owner owner, byte[] hash) {
        if (!buyer.equals(row.buyerRef()) || owner.broker() != row.broker()
                || !MessageDigest.isEqual(row.hash(), hash)) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        owner(CustomerActualViewingService.WRITE);
        return load(row);
    }

    private Trip load(TripRow row) {return load(row,false);}

    private Trip load(TripRow row,boolean current) {
        // 正式/临客保留同一原回执语义；只有当前 GET 附加有效时间及自然日分类。
        String sql=current?"""
                SELECT i.listing_id,i.verified_listing_version,i.occurred_ms,i.time_basis,i.intention,i.liked,i.concerns,i.next_step,i.business_count_eligible,i.anomaly_reason,i.rating,
                    vt.time_version,vt.occurred_ms,vt.time_basis,vt.business_count_eligible,vt.anomaly_reason
                FROM customer_temporary_actual_viewing_item i LEFT JOIN customer_viewing_effective_time vt
                    ON vt.source_kind='TEMPORARY' AND vt.trip_id=i.trip_id AND vt.listing_id=i.listing_id
                WHERE i.trip_id=? ORDER BY i.ordinal_no
                """:"""
                SELECT listing_id,verified_listing_version,occurred_ms,time_basis,intention,liked,concerns,next_step,business_count_eligible,anomaly_reason,rating
                FROM customer_temporary_actual_viewing_item WHERE trip_id=? ORDER BY ordinal_no
                """;
        var items = jdbc.query(sql,(r,n)-> {
            Long version=current?r.getObject(12,Long.class):null;
            return new Viewed(r.getLong(1), r.getLong(2), Instant.ofEpochMilli(r.getLong(3)),r.getString(4),r.getString(5),r.getString(6),r.getString(7),r.getString(8),
                    r.getObject(9,Boolean.class),r.getString(10),r.getObject(11,Integer.class),version,version==null?null:Instant.ofEpochMilli(r.getLong(13)),
                    version==null?null:r.getString(14),version==null?null:r.getObject(15,Boolean.class),version==null?null:r.getString(16));
        },row.tripId());
        if (items.isEmpty()) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        var original=new Trip(row.tripId(), row.buyerRef(), row.actor(), Instant.ofEpochMilli(row.ms()), List.copyOf(items));
        return current?withHistory(original):original;
    }

    private static TripRow row(java.sql.ResultSet row, int ignored) throws java.sql.SQLException {
        return new TripRow(row.getString(1), row.getString(2), row.getLong(3), row.getLong(4), row.getLong(5), row.getBytes(6));
    }

    private static void validate(Command input) {
        if (input == null || input.requestId() == null || !input.requestId().matches("[A-Za-z0-9._:-]{1,96}")
                || input.items() == null || input.items().isEmpty() || input.items().size() > 20) throw invalid();
        var seen = new HashSet<Long>();
        Instant now = Instant.now();
        for (Entry item : input.items()) {
            if (item == null || !validSource(item.listingId(), item.expectedListingVersion(), item.occurredAt(), now)
                    || !seen.add(item.listingId())
                    || !CustomerActualViewingService.validRating(item.rating()) || tooLong(item.intention(), 240) || tooLong(item.liked(), 1000)
                    || tooLong(item.concerns(), 1000) || tooLong(item.nextStep(), 1000)
                    || item.anomalyReason() != null && (item.anomalyReason().isBlank() || tooLong(item.anomalyReason(), 1000))) throw invalid();
        }
    }

    private static boolean validSource(long listing, Long version, Instant occurredAt, Instant now) {
        return listing > 0 && version != null && version >= 0 && occurredAt != null
                && occurredAt.isAfter(Instant.EPOCH) && !occurredAt.isAfter(now) && occurredAt.getNano() % 1_000_000 == 0;
    }

    private static boolean tooLong(String value, int max) { return value != null && value.length() > max; }

    private static byte[] hash(String buyer, List<Entry> items) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            field(digest, "temporary-actual-viewing:v1");
            field(digest, buyer);
            for (var item : items) {
                field(digest, Long.toString(item.listingId()));
                field(digest, Long.toString(item.expectedListingVersion()));
                field(digest, Long.toString(item.occurredAt().toEpochMilli()));
                field(digest, item.intention());
                field(digest, item.liked());
                field(digest, item.concerns());
                field(digest, item.nextStep());
            }
            // 旧请求不含异常原因，保持原摘要与回执。
            if (items.stream().anyMatch(item -> item.anomalyReason() != null)) {
                field(digest, "anomaly-reason:v1");
                for (var item : items) field(digest, item.anomalyReason());
            }
            // 星级和旧反馈文字独立，含星级的请求才追加摘要字段。
            if (items.stream().anyMatch(item -> item.rating() != null)) {
                field(digest, "rating:v1");
                for (var item : items) field(digest, item.rating() == null ? null : item.rating().toString());
            }
            return digest.digest();
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static void field(MessageDigest digest, String text) {
        if (text == null) { digest.update((byte) 0); return; }
        var bytes = text.getBytes(StandardCharsets.UTF_8);
        digest.update((byte) 1);
        digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
        digest.update(bytes);
    }

    private static AuthzException invalid() { return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT); }
    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }

    public record PrecheckRequest(long listingId, Long expectedListingVersion, Instant occurredAt) {}
    public record Command(String requestId, List<Entry> items) {}
    public record Entry(long listingId, Long expectedListingVersion, Instant occurredAt, String intention,
                        String liked, String concerns, String nextStep, String anomalyReason, @com.fasterxml.jackson.databind.annotation.JsonDeserialize(using = ViewingFeedbackRating.class) Integer rating) {
        public Entry(long listingId, Long expectedListingVersion, Instant occurredAt, String intention,
                     String liked, String concerns, String nextStep) {
            this(listingId, expectedListingVersion, occurredAt, intention, liked, concerns, nextStep, null, null);
        }
    }
    private Trip withHistory(Trip original) {
        var moved=ViewingHistoryReviewService.moved(jdbc,"TEMPORARY",UUID.fromString(original.tripId()));
        return moved==null?original:new Trip(original.tripId(),original.temporaryBuyerRef(),original.recordedByUserId(),
                original.recordedAt(),original.items(),moved.historyCaseId(),moved.historyState(),moved.historyBusinessMonth());
    }
    public record Trip(String tripId, String temporaryBuyerRef, long recordedByUserId, Instant recordedAt, List<Viewed> items,
                       @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) UUID historyCaseId,@com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String historyState,@com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String historyBusinessMonth) {
        public Trip(String tripId,String temporaryBuyerRef,long recordedByUserId,Instant recordedAt,List<Viewed> items) {
            this(tripId,temporaryBuyerRef,recordedByUserId,recordedAt,items,null,null,null);
        }
    }
    public record Viewed(long listingId, long verifiedListingVersion, Instant occurredAt, String timeBasis,
                         String intention, String liked, String concerns, String nextStep,
                         Boolean businessCountEligible, String anomalyReason, Integer rating,
                         Long timeVersion,Instant effectiveOccurredAt,String effectiveTimeBasis,Boolean effectiveBusinessCountEligible,String effectiveAnomalyReason) {}
    private record Owner(long actor, long broker) {}
    private record TripRow(String tripId, String buyerRef, long actor, long broker, long ms, byte[] hash) {}
}
