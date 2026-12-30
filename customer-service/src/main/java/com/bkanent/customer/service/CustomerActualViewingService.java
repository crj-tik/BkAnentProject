package com.bkanent.customer.service;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.customer.enums.CustomerProfileTypeEnum;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** The initial write path accepts only previously verified Customer inquiry references, not arbitrary Listing IDs. */
@Service
public class CustomerActualViewingService {
    public static final String READ = "customer.viewing.read.own";
    public static final String WRITE = com.bkanent.common.rag.ListingActualViewingCheckRequest.CUSTOMER_OPERATION;
    private final JdbcTemplate jdbc;
    private final ListingActualViewingClient listings;
    private final TransactionTemplate transaction;
    private final ViewingRegistrationMonthPolicy months;
    private ViewingHistoryReviewService isolatedHistory;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void useIsolatedViewingHistory(ViewingHistoryReviewService enabled){ isolatedHistory=enabled; }

    public CustomerActualViewingService(JdbcTemplate jdbc, ListingActualViewingClient listings,
                                        PlatformTransactionManager manager, ViewingRegistrationMonthPolicy months) {
        this.jdbc = jdbc;
        this.listings = listings;
        this.transaction = new TransactionTemplate(manager);
        this.months = months;
    }

    public Trip record(long buyerId, Registration request) {
        AuthzRequestScope.requireOperation(WRITE);
        long actor = AuthzRequestScope.actorId();
        long broker = AuthzRequestScope.requireBrokerIdentity();
        check(request);
        var command = new Registration(request.requestId(), List.copyOf(request.items()));
        byte[] hash = hash(buyerId, command.items());
        // Exact historical receipts never re-execute Listing policy; current Buyer ownership is still required.
        if (findRequest(actor, command.requestId(), false) != null) {
            return transaction.execute(status -> {
                authorizeBuyer(buyerId, actor, broker, true);
                return replay(findRequest(actor, command.requestId(), true), hash);
            });
        }
        List<Source> checked;
        var classifications = new ArrayList<com.bkanent.common.rpc.ListingActualViewingRpcService.Disposition>();
        try {
            requireFormalBuyer(authorizeBuyer(buyerId, actor, broker, false));
            checked = sources(buyerId, actor, broker, command.items(), false);
            months.requireOrdinaryMonth(command.items().stream().map(Entry::occurredAt), Instant.now());
            // No Customer database transaction/locks across Listing calls.
            for (int i = 0; i < checked.size(); i++) {
                var item = command.items().get(i);
                var timeBasis = listings.requireEligible(checked.get(i).listingId(), item.occurredAt().toEpochMilli());
                // 次日起只能登记实际发生的异常；用独立原因字段，不把预约或普通反馈充当证据。
                boolean anomaly = timeBasis == com.bkanent.common.rpc.ListingActualViewingRpcService.Disposition
                        .AFTER_SIGNING_APPROVAL_DAY_ANOMALY;
                if (anomaly != (item.anomalyReason() != null)) throw invalid();
                classifications.add(timeBasis);
            }
        } catch (AuthzException | ViewingRegistrationMonthPolicy.HistoryReviewRequired failure) {
            return transaction.execute(status -> {
                authorizeBuyer(buyerId, actor, broker, true);
                var previous = findRequest(actor, command.requestId(), true);
                if (previous != null) return replay(previous, hash);
                throw failure;
            });
        }
        return transaction.execute(status -> save(buyerId, command, actor, broker, hash, checked, classifications));
    }

    public AnomalyPrecheck precheck(long buyerId, PrecheckRequest request) {
        AuthzRequestScope.requireOperation(WRITE);
        if (request == null || request.inquiryId() <= 0 || !validTime(request.occurredAt(), Instant.now())) throw invalid();
        long actor = AuthzRequestScope.actorId();
        long broker = AuthzRequestScope.requireBrokerIdentity();
        requireFormalBuyer(authorizeBuyer(buyerId, actor, broker, false));
        var original = source(buyerId, actor, broker, request.inquiryId(), false);
        ReasonStatus reasonStatus;
        com.bkanent.common.rpc.ListingActualViewingRpcService.Disposition basis=null;
        try {
            basis = listings.requireEligible(original.listingId(), request.occurredAt().toEpochMilli());
            reasonStatus = basis == com.bkanent.common.rpc.ListingActualViewingRpcService.Disposition.AFTER_SIGNING_APPROVAL_DAY_ANOMALY
                    ? ReasonStatus.REASON_REQUIRED : ReasonStatus.REASON_NOT_REQUIRED;
        } catch (AuthzException unavailable) {
            if (unavailable.code() != AuthzErrorCode.AUTHORIZATION_UNAVAILABLE) throw unavailable;
            reasonStatus = ReasonStatus.UNDETERMINED;
        }
        // 跨服务查询不跨持 Customer 锁；回包前复核原档与询盘，实看提交时仍重新执行规则。
        AuthzRequestScope.requireOperation(WRITE);
        requireFormalBuyer(authorizeBuyer(buyerId, actor, broker, false));
        if (!original.sameEligibility(source(buyerId, actor, broker, request.inquiryId(), false))) {
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        return AnomalyPrecheck.authoritative(reasonStatus,basis);
    }

    private Trip save(long buyerId, Registration request, long actor, long broker, byte[] hash,
                      List<Source> checked, List<com.bkanent.common.rpc.ListingActualViewingRpcService.Disposition> classifications) {
        AuthzRequestScope.requireOperation(WRITE);
        String profile = authorizeBuyer(buyerId, actor, broker, true);
        // Ordinary read after the Buyer lock; avoid a locking read on a missing unique key before insert.
        var previous = findRequest(actor, request.requestId(), false);
        if (previous != null) return replay(previous, hash);
        requireFormalBuyer(profile);
        // 旧文字只能从原记录读取；原请求重放在此之前返回。
        if (request.items().stream().anyMatch(item -> item.liked()!=null || item.nextStep()!=null)) throw invalid();

        var tripId = UUID.randomUUID().toString();
        long recorded = System.currentTimeMillis();
        // 原键先读取；新登记在持锁后以实际写入时刻复验，防止调用房源期间跨北京时间月界。
        months.requireOrdinaryMonth(request.items().stream().map(Entry::occurredAt), Instant.ofEpochMilli(recorded));
        jdbc.update("""
                INSERT INTO customer_actual_viewing_trip(trip_id,buyer_id,owner_user_id,broker_id,request_id,request_hash,recorded_ms)
                VALUES (?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE trip_id=trip_id
                """, tripId, buyerId, actor, broker, request.requestId(), hash, recorded);
        var accepted = findRequest(actor, request.requestId(), true);
        if (accepted == null) throw new IllegalStateException("Viewing receipt missing");
        if (!tripId.equals(accepted.id())) return replay(accepted, hash);
        var current = sources(buyerId, actor, broker, request.items(), true);
        for (int i = 0; i < current.size(); i++) {
            if (!checked.get(i).sameEligibility(current.get(i))) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        // 同房同咨询版但归属/核验时刻漂移时，保留旧登记规则，只是不签原来源。
        var registration = checked.equals(current) ? signedRegistration(buyerId, actor, broker, current) : null;
        for (int i = 0; i < current.size(); i++) {
            var item = request.items().get(i);
            var source = current.get(i);
            if(isolatedHistory!=null)isolatedHistory.requireNoShiftedOrdinaryRepeat(ViewingHistoryReviewService.BuyerKind.FORMAL,
                    actor,buyerId,source.listingId(),item.occurredAt().toEpochMilli());
            else ViewingHistoryReviewService.requireNoShiftedOrdinaryRepeat(jdbc,ViewingHistoryReviewService.BuyerKind.FORMAL,
                    actor,buyerId,source.listingId(),item.occurredAt().toEpochMilli());
            jdbc.update("""
                    INSERT INTO customer_actual_viewing_item(trip_id,ordinal_no,listing_id,source_inquiry_id,checked_listing_version,
                      occurred_ms,intention,liked,concerns,next_step,time_basis,anomaly_reason,rating) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """, tripId, i + 1, source.listingId(), item.inquiryId(), source.version(),
                    item.occurredAt().toEpochMilli(), item.intention(), item.liked(), item.concerns(), item.nextStep(), classifications.get(i).name(), item.anomalyReason(), item.rating());
            if (registration != null) {
                jdbc.update("""
                        INSERT INTO customer_formal_viewing_registration_origin
                            (trip_id,listing_id,inquiry_id,inquiry_listing_version,inquiry_checked_at,company_id,
                             actor_user_id,broker_id,recorded_ms,occurred_claim_ms,request_digest,ingress_body_sha256,signed_scope_sha256,
                             profile_id_at_registration,profile_identity_revision_at_registration)
                        VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                        """, tripId, source.listingId(), item.inquiryId(), source.version(), source.checkedAt(), registration.company(),
                        actor, broker, recorded, item.occurredAt().toEpochMilli(), hash, registration.bodyDigest(), registration.scopeDigest(),
                        buyerId, registration.profileIdentityRevision());
            }
        }
        AuthzRequestScope.requireOperation(WRITE);
        return load(accepted);
    }

    private RegistrationOrigin signedRegistration(long buyer, long actor, long broker, List<Source> current) {
        var auth = AuthzRequestScope.requireCurrent();
        Long company = AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
        if (company == null || company <= 0 || current.stream().anyMatch(source ->
                !Long.valueOf(actor).equals(source.owner()) || !Long.valueOf(broker).equals(source.broker()))) return null;
        final com.bkanent.common.authz.RequestBinding binding;
        try {
            binding = AuthzRequestScope.requireOriginalIngress().binding();
        } catch (AuthzException unavailable) {
            if (unavailable.code() != AuthzErrorCode.PERMISSION_DENIED) throw unavailable;
            return null;
        }
        // 仅引用本次 Gateway 已验登记请求；不保存凭据、私人资料、正文或会话。
        if (!"gateway".equals(binding.callerService()) || !"customer-service".equals(binding.audience())
                || !"POST".equals(binding.method()) || !binding.query().isEmpty()
                || !("/customers/" + buyer + "/actual-viewings").equals(binding.targetPath())) return null;
        // 仅读同一已加锁档案的身份修订；旧归属兜底不签，也不推断实际发生日的身份。
        var revisions = jdbc.queryForList("""
                SELECT identity_revision FROM customer_profile WHERE id=? AND owner_user_id=? AND broker_id=?
                    AND profile_type='CUSTOMER' AND deleted=0
                """, Long.class, buyer, actor, broker);
        if (revisions.size() != 1 || revisions.get(0) == null || revisions.get(0) < 0) return null;
        return new RegistrationOrigin(company, binding.bodyHash(), AuthzCanonicalHash.signedResponseHash(auth), revisions.get(0));
    }

    private List<Source> sources(long buyer, long actor, long broker, List<Entry> entries, boolean lock) {
        var result = new ArrayList<Source>(entries.size());
        var listings = new HashSet<Long>();
        for (var item : entries) {
            var source = source(buyer, actor, broker, item.inquiryId(), lock);
            if (!listings.add(source.listingId())) throw invalid();
            result.add(source);
        }
        return result;
    }

    private com.bkanent.customer.service.CustomerHrCaseBusinessFence caseFence;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindHrCaseFence(com.bkanent.customer.service.CustomerHrCaseBusinessFence fence) { this.caseFence=fence; }

    private Source source(long buyer, long actor, long broker, long inquiry, boolean lock) {
        var sources = jdbc.query("""
                SELECT listing_id,checked_listing_version,owner_user_id,broker_id,checked_at FROM customer_listing_inquiry
                WHERE id=? AND customer_id=? AND deleted=0 AND validation_state='CONFIRMED'
                  AND checked_at IS NOT NULL AND checked_listing_version IS NOT NULL
                  AND (owner_user_id=? OR (owner_user_id IS NULL AND broker_id=?))
                """ + (lock ? " FOR UPDATE" : ""), (row, n) -> new Source(row.getLong(1), row.getString(2),
                        row.getObject(3, Long.class), row.getObject(4, Long.class), row.getObject(5, LocalDateTime.class)),
                inquiry, buyer, actor, broker);
        if (sources.isEmpty() || sources.get(0).listingId() <= 0 || sources.get(0).version().isBlank()) throw denied();
        if (caseFence!=null) {
            if (lock) { caseFence.requireProfileWrite(buyer,actor,broker); caseFence.requireInquiryWrite(inquiry,actor,broker); }
            else { caseFence.profile(buyer,actor,broker); caseFence.inquiry(inquiry,actor,broker); }
        }
        return sources.get(0);
    }

    record CorrectionSource(String version,Long owner,Long broker,LocalDateTime checkedAt) {}

    CorrectionSource requireCorrectionSource(long buyer,long inquiry,long listing,long actor,long broker,boolean lock) {
        requireFormalBuyer(authorizeBuyer(buyer,actor,broker,lock));
        var checked=source(buyer,actor,broker,inquiry,lock);
        if(checked.listingId()!=listing) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        return new CorrectionSource(checked.version(),checked.owner(),checked.broker(),checked.checkedAt());
    }

    private static void requireFormalBuyer(String profile) {
        if (!CustomerProfileTypeEnum.CUSTOMER.name().equalsIgnoreCase(profile)) throw denied();
    }

    @Transactional(readOnly = true)
    /** 仅本人真实原询问及本工作原登记键。实际时间始终来自原登记结果。 */
    public com.bkanent.common.viewing.StudioViewingHuman.Fact studioActual(com.bkanent.common.viewing.StudioViewingHuman.Request request){
        var r=request.ref();long buyer=Long.parseLong(r.buyer()),inquiry=Long.parseLong(r.target());
        AuthzRequestScope.requireOperation(READ);long actor=AuthzRequestScope.actorId(),broker=AuthzRequestScope.requireBrokerIdentity();
        return transaction.execute(tx->{
            requireFormalBuyer(authorizeBuyer(buyer,actor,broker,false));var receipt=request.actionRequestId()==null?null:findRequest(actor,request.actionRequestId(),false);
            if(receipt!=null){
                // 同原键必须只有指定真实询问的一套; 原时间/版本只认已落库实际查看事实。
                if(receipt.buyerId()!=buyer||receipt.actor()!=actor||jdbc.queryForList(
                        "SELECT broker_id FROM customer_actual_viewing_trip WHERE trip_id=? AND owner_user_id=?",Long.class,receipt.id(),actor).stream().noneMatch(x->x==broker))
                    throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
                var trip=load(receipt);if(trip.items().size()!=1)throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
                var item=trip.items().get(0);
                if(item.sourceInquiryId()!=inquiry||!Objects.equals(request.frozenListingId(),item.listingId())
                        ||!Objects.equals(request.frozenSourceVersion(),item.checkedListingVersion()))throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
                AuthzRequestScope.requireOperation(READ);
                return new com.bkanent.common.viewing.StudioViewingHuman.Fact(r,item.listingId(),item.checkedListingVersion(),true,false,
                        item.occurredAt().toEpochMilli(),trip.tripId(),null);
            }
            var original=source(buyer,actor,broker,inquiry,false);
            if(request.frozenListingId()!=null&&(!request.frozenListingId().equals(original.listingId())||!request.frozenSourceVersion().equals(original.version())))
                throw new com.bkanent.common.rag.RagException(com.bkanent.common.rag.RagErrorCode.SOURCE_VERSION_CONFLICT);
            AuthzRequestScope.requireOperation(READ);
            return new com.bkanent.common.viewing.StudioViewingHuman.Fact(r,original.listingId(),original.version(),true,
                AuthzRequestScope.hasOperation(WRITE),null,null,null);
        });
    }

    public Trip read(long buyerId, UUID tripId) {
        AuthzRequestScope.requireOperation(READ);
        long actor = AuthzRequestScope.actorId();
        authorizeBuyer(buyerId, actor, AuthzRequestScope.requireBrokerIdentity(), false);
        var rows = jdbc.query("""
                SELECT trip_id,buyer_id,owner_user_id,recorded_ms,request_hash FROM customer_actual_viewing_trip
                WHERE trip_id=? AND buyer_id=? AND owner_user_id=?
                """, CustomerActualViewingService::row, tripId.toString(), buyerId, actor);
        if (rows.isEmpty()) throw denied();
        return load(rows.get(0),true);
    }

    @Transactional(readOnly = true)
    public History history(long buyerId, String after, int limit) {
        AuthzRequestScope.requireOperation(READ);
        if (limit < 1 || limit > 25) throw invalid();
        var cursor = cursor(after);
        long actor = AuthzRequestScope.actorId();
        authorizeBuyer(buyerId, actor, AuthzRequestScope.requireBrokerIdentity(), false);
        var sql = """
                SELECT trip_id,buyer_id,owner_user_id,recorded_ms,NULL AS request_hash FROM customer_actual_viewing_trip
                WHERE buyer_id=? AND owner_user_id=?
                """;
        // Use both keys, since two independently recorded trips can share the same millisecond.
        var rows = cursor == null
                ? jdbc.query(sql + " ORDER BY recorded_ms DESC, trip_id DESC LIMIT ?", CustomerActualViewingService::row,
                        buyerId, actor, limit + 1)
                : jdbc.query(sql + """
                         AND (recorded_ms<? OR (recorded_ms=? AND trip_id<?))
                         ORDER BY recorded_ms DESC, trip_id DESC LIMIT ?
                        """, CustomerActualViewingService::row, buyerId, actor, cursor.recorded(), cursor.recorded(),
                        cursor.id(), limit + 1);
        if (rows.isEmpty()) return new History(List.of(), null);
        var page = rows.subList(0, Math.min(rows.size(), limit));
        var trips = page.stream().map(TripRow::id).toArray(String[]::new);
        var byTrip = new HashMap<String, List<Viewed>>();
        var placeholders = String.join(",", java.util.Collections.nCopies(trips.length, "?"));
        jdbc.query("""
                SELECT i.listing_id,i.source_inquiry_id,i.checked_listing_version,i.occurred_ms,i.intention,i.liked,i.concerns,i.next_step,i.trip_id,i.time_basis,i.anomaly_reason,i.rating,
                    vt.time_version,vt.occurred_ms,vt.time_basis,vt.business_count_eligible,vt.anomaly_reason
                FROM customer_actual_viewing_item i LEFT JOIN customer_viewing_effective_time vt
                    ON vt.source_kind='FORMAL' AND vt.trip_id=i.trip_id AND vt.listing_id=i.listing_id
                WHERE i.trip_id IN (%s) ORDER BY i.trip_id,i.ordinal_no
                """.formatted(placeholders), item -> {
            byTrip.computeIfAbsent(item.getString(9), ignore -> new ArrayList<>()).add(viewed(item,true));
        }, (Object[]) trips);
        AuthzRequestScope.requireOperation(READ);
        var last = page.get(page.size() - 1);
        return new History(page.stream().map(r -> withHistory(trip(r, byTrip.getOrDefault(r.id(), List.of())))).toList(),
                rows.size() > limit ? last.recorded() + "~" + last.id() : null);
    }

    private static Cursor cursor(String after) {
        if (after != null && after.isEmpty()) return null;
        if (after == null || !after.matches("[1-9][0-9]{0,17}~[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}")) throw invalid();
        int split = after.indexOf('~');
        return new Cursor(Long.parseLong(after.substring(0, split)), after.substring(split + 1));
    }

    private String authorizeBuyer(long buyerId, long actor, long broker, boolean lock) {
        if (buyerId <= 0 || actor <= 0 || broker <= 0) throw denied();
        var rows = jdbc.query("""
                SELECT profile_type FROM customer_profile WHERE id=? AND deleted=0
                  AND (owner_user_id=? OR (owner_user_id IS NULL AND broker_id=?))
                """ + (lock ? " FOR UPDATE" : ""), (row, n) -> row.getString(1), buyerId, actor, broker);
        if (rows.isEmpty()) throw denied();
        return rows.get(0);
    }

    private TripRow findRequest(long actor, String requestId, boolean lock) {
        var rows = jdbc.query("""
                SELECT trip_id,buyer_id,owner_user_id,recorded_ms,request_hash FROM customer_actual_viewing_trip
                WHERE owner_user_id=? AND request_id=?
                """ + (lock ? " FOR UPDATE" : ""), CustomerActualViewingService::row, actor, requestId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Trip replay(TripRow prior, byte[] hash) {
        if (!MessageDigest.isEqual(prior.hash(), hash)) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        AuthzRequestScope.requireOperation(WRITE);
        return load(prior);
    }

    private static TripRow row(java.sql.ResultSet row, int index) throws java.sql.SQLException {
        return new TripRow(row.getString(1), row.getLong(2), row.getLong(3), row.getLong(4), row.getBytes(5));
    }

    private Trip load(TripRow row) { return load(row,false); }

    private Trip load(TripRow row,boolean current) {
        // 原登记回执只读原发生和原分类；当前详情额外投影有效修订，不覆盖原字段。
        String sql=current?"""
                SELECT i.listing_id,i.source_inquiry_id,i.checked_listing_version,i.occurred_ms,i.intention,i.liked,i.concerns,i.next_step,i.trip_id,i.time_basis,i.anomaly_reason,i.rating,
                    vt.time_version,vt.occurred_ms,vt.time_basis,vt.business_count_eligible,vt.anomaly_reason
                FROM customer_actual_viewing_item i LEFT JOIN customer_viewing_effective_time vt
                    ON vt.source_kind='FORMAL' AND vt.trip_id=i.trip_id AND vt.listing_id=i.listing_id
                WHERE i.trip_id=? ORDER BY i.ordinal_no
                """:"""
                SELECT listing_id,source_inquiry_id,checked_listing_version,occurred_ms,intention,liked,concerns,next_step,trip_id,time_basis,anomaly_reason,rating
                FROM customer_actual_viewing_item WHERE trip_id=? ORDER BY ordinal_no
                """;
        var original=trip(row,jdbc.query(sql,(item,n)->viewed(item,current),row.id()));
        return current?withHistory(original):original;
    }

    private static Viewed viewed(java.sql.ResultSet item,boolean current) throws java.sql.SQLException {
        var revision=current?item.getObject(13,Long.class):null;
        return new Viewed(item.getLong(1), item.getLong(2), item.getString(3), Instant.ofEpochMilli(item.getLong(4)),
                item.getString(5), item.getString(6), item.getString(7), item.getString(8), item.getString(10), businessCountEligible(item.getString(10)), item.getString(11), item.getObject(12,Integer.class),
                revision,revision==null?null:Instant.ofEpochMilli(item.getLong(14)),revision==null?null:item.getString(15),
                revision==null?null:item.getObject(16,Boolean.class),revision==null?null:item.getString(17));
    }

    static Boolean businessCountEligible(String timeBasis) {
        // 旧事实无批准日期分类，不补造历史或把未知计为零。
        return timeBasis == null ? null : !"AFTER_SIGNING_APPROVAL_DAY_ANOMALY".equals(timeBasis);
    }

    private static Trip trip(TripRow row, List<Viewed> items) {
        return new Trip(row.id(), row.buyerId(), row.actor(), Instant.ofEpochMilli(row.recorded()), List.copyOf(items));
    }

    private static void check(Registration req) {
        if (req == null || req.requestId() == null || !req.requestId().matches("[A-Za-z0-9._:-]{1,96}")
                || req.items() == null || req.items().isEmpty() || req.items().size() > 20) throw invalid();
        var now = Instant.now();
        for (var item : req.items()) {
            if (item == null || item.inquiryId() <= 0 || !validTime(item.occurredAt(), now)
                    || !validRating(item.rating()) || tooLong(item.intention(), 240) || tooLong(item.liked(), 1000)
                    || tooLong(item.concerns(), 1000) || tooLong(item.nextStep(), 1000)
                    || item.anomalyReason() != null && (item.anomalyReason().isBlank() || tooLong(item.anomalyReason(), 1000))) throw invalid();
        }
    }

    private static boolean validTime(Instant at, Instant now) {
        return at != null && at.isAfter(Instant.EPOCH) && !at.isAfter(now) && at.getNano() % 1_000_000 == 0;
    }

    static boolean validRating(Integer rating) { return rating == null || rating >= 1 && rating <= 5; }

    private static boolean tooLong(String text, int max) { return text != null && text.length() > max; }

    private static byte[] hash(long buyerId, List<Entry> entries) {
        try {
            var sha = MessageDigest.getInstance("SHA-256");
            field(sha, "actual-viewing:v1");
            field(sha, Long.toString(buyerId));
            for (var item : entries) {
                field(sha, Long.toString(item.inquiryId()));
                field(sha, Long.toString(item.occurredAt().toEpochMilli()));
                field(sha, item.intention());
                field(sha, item.liked());
                field(sha, item.concerns());
                field(sha, item.nextStep());
            }
            // 无异常原因的请求保持旧摘要，已有幂等回执不受影响。
            if (entries.stream().anyMatch(item -> item.anomalyReason() != null)) {
                field(sha, "anomaly-reason:v1");
                for (var item : entries) field(sha, item.anomalyReason());
            }
            // 非空星级参与新版请求摘要，无星级时旧历史的幂等摘要保持不变。
            if (entries.stream().anyMatch(item -> item.rating() != null)) {
                field(sha, "rating:v1");
                for (var item : entries) field(sha, item.rating() == null ? null : item.rating().toString());
            }
            return sha.digest();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void field(MessageDigest sha, String text) {
        if (text == null) { sha.update((byte) 0); return; }
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        sha.update((byte) 1);
        sha.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.length).array());
        sha.update(bytes);
    }

    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    private static AuthzException invalid() { return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT); }

    public record Registration(String requestId, List<Entry> items) {}
    public record PrecheckRequest(long inquiryId, Instant occurredAt) {}
    /** 预检只提示本次权威分类，提交仍按原发生时点重新核验，不给预约或写入凭据。 */
    public record AnomalyPrecheck(ReasonStatus reasonStatus,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String timeBasis,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) Boolean businessCountEligible) {
        public AnomalyPrecheck(ReasonStatus reasonStatus){this(reasonStatus,null,null);}
        public static AnomalyPrecheck authoritative(ReasonStatus status,com.bkanent.common.rpc.ListingActualViewingRpcService.Disposition basis){
            return basis==null?new AnomalyPrecheck(status):new AnomalyPrecheck(status,basis.name(),
                    basis!=com.bkanent.common.rpc.ListingActualViewingRpcService.Disposition.AFTER_SIGNING_APPROVAL_DAY_ANOMALY);
        }
    }
    public enum ReasonStatus { REASON_REQUIRED, REASON_NOT_REQUIRED, UNDETERMINED }

    public record Entry(long inquiryId, Instant occurredAt, String intention, String liked, String concerns,
                        String nextStep, String anomalyReason, @com.fasterxml.jackson.databind.annotation.JsonDeserialize(using = ViewingFeedbackRating.class) Integer rating) {
        public Entry(long inquiryId, Instant occurredAt, String intention, String liked, String concerns, String nextStep) {
            this(inquiryId, occurredAt, intention, liked, concerns, nextStep, null, null);
        }
    }
    public record Viewed(long listingId, long sourceInquiryId, String checkedListingVersion, Instant occurredAt,
                         String intention, String liked, String concerns, String nextStep,
                         String timeBasis, Boolean businessCountEligible, String anomalyReason, Integer rating,
                         Long timeVersion,Instant effectiveOccurredAt,String effectiveTimeBasis,Boolean effectiveBusinessCountEligible,String effectiveAnomalyReason) {}
    private Trip withHistory(Trip original) {
        var moved=ViewingHistoryReviewService.moved(jdbc,"FORMAL",UUID.fromString(original.tripId()));
        return moved==null?original:new Trip(original.tripId(),original.buyerId(),original.recordedByUserId(),
                original.recordedAt(),original.items(),moved.historyCaseId(),moved.historyState(),moved.historyBusinessMonth());
    }
    public record Trip(String tripId, long buyerId, long recordedByUserId, Instant recordedAt, List<Viewed> items,
                       @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) UUID historyCaseId,@com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String historyState,@com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String historyBusinessMonth) {
        public Trip(String tripId,long buyerId,long recordedByUserId,Instant recordedAt,List<Viewed> items) {
            this(tripId,buyerId,recordedByUserId,recordedAt,items,null,null,null);
        }
    }
    public record History(List<Trip> items, String nextAfter) {}
    private record Cursor(long recorded, String id) {}
    private record TripRow(String id, long buyerId, long actor, long recorded, byte[] hash) {}
    private record RegistrationOrigin(long company, String bodyDigest, String scopeDigest, long profileIdentityRevision) {}
    private record Source(long listingId, String version, Long owner, Long broker, LocalDateTime checkedAt) {
        boolean sameEligibility(Source other) { return listingId == other.listingId && version.equals(other.version); }
    }
}
