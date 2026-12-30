package com.bkanent.listing.service;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

@Service
public class ListingAppointmentLifecycleService {
    public static final String READ = "listing.viewing.appointment.read.own";
    public static final String CANCEL = "listing.viewing.appointment.cancel.own";

    public enum Source {
        FORMAL("listing_viewing_appointment"), TEMPORARY("listing_temporary_viewing_appointment");
        private final String table;
        Source(String table) { this.table = table; }
        String table() { return table; }
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private ListingHrAppointmentResponsibility hrAppointments;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindHrAppointmentResponsibility(ListingHrAppointmentResponsibility scope) { hrAppointments=scope; }

    public ListingAppointmentLifecycleService(JdbcTemplate jdbc, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(manager);
    }

    public Current current(Source source, long listing, UUID appointment) {
        long broker = authorize(READ, listing);
        var access=appointmentAccess(source,listing,appointment,AuthzRequestScope.actorId(),broker,false);
        Row row = access.adopted() ? findAdopted(source,listing,appointment,AuthzRequestScope.actorId(),broker,access.narrowListingRead()) : find(source, listing, appointment, broker);
        return new Current(appointment.toString(), listing, source, row.status(), at(row.plannedMs()),
                at(row.createdMs()), row.cancelledMs() == null ? null : at(row.cancelledMs()));
    }

    /** 仅回读原授权详情和本人本次实际取消账；不通过状态猜测取消责任或实看。 */
    public com.bkanent.common.viewing.StudioViewingAppointment.Fact studioRead(
            com.bkanent.common.viewing.StudioViewingAppointment.Request request){
        var ref=request.ref();Source source=Source.valueOf(ref.source().name());var appointment=UUID.fromString(ref.appointmentId());
        return transaction.execute(tx->{
            var current=current(source,ref.listingId(),appointment);
            var versions=jdbc.queryForList("SELECT listing_version FROM "+source.table+" WHERE listing_id=? AND appointment_id=?",
                    Long.class,ref.listingId(),ref.appointmentId());
            if(versions.size()!=1||versions.get(0)==null||versions.get(0)<0)throw denied();
            long version=versions.get(0);
            if(request.bookedListingVersion()!=null&&request.bookedListingVersion()!=version)
                throw new com.bkanent.common.rag.RagException(com.bkanent.common.rag.RagErrorCode.SOURCE_VERSION_CONFLICT);
            String cancellation=null;
            if(request.cancellationRequestId()!=null){
                // 手工原键、同预约及当前经纪必须一致；历史自动取消或另一请求不产生本工作回执。
                long actor=AuthzRequestScope.actorId(),broker=AuthzRequestScope.requireBrokerIdentity();
                var record=journal(actor,request.cancellationRequestId(),false);
                if(record!=null){
                    if(!source.name().equals(record.source())||record.listing()!=ref.listingId()||!ref.appointmentId().equals(record.appointment())
                            ||broker!=record.broker()||!"CANCELLED".equals(current.status())||current.cancelledAt()==null
                            ||current.cancelledAt().toEpochMilli()!=record.cancelledMs())throw conflict();
                    cancellation=record.id();
                }
            }
            AuthzRequestScope.requireOperation(READ);
            return new com.bkanent.common.viewing.StudioViewingAppointment.Fact(ref,version,current.status(),current.plannedAt().toEpochMilli(),
                    current.createdAt().toEpochMilli(),current.cancelledAt()==null?null:current.cancelledAt().toEpochMilli(),cancellation);
        });
    }

    public HistoryPage temporaryHistory(UUID buyerRef, int limit, String after) {
        long broker = authorize(READ);
        long actor = AuthzRequestScope.actorId();
        boolean allListings = AuthzRequestScope.hasOperation("listing.read.all");
        if (limit < 1 || limit > 25 || (after != null && !after.isEmpty()
                && !after.matches("[1-9][0-9]{0,17}~[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"))) {
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }
        var args = new ArrayList<Object>(List.of(buyerRef.toString(), actor, broker));
        String scope = "";
        if (!allListings) {
            scope = " AND (l.owner_user_id=? OR (l.owner_user_id IS NULL AND l.broker_id=?)) ";
            args.add(actor);
            args.add(broker);
        }
        String cursor = "";
        if (after != null && !after.isEmpty()) {
            String[] fields = after.split("~", 2);
            long created = Long.parseLong(fields[0]);
            cursor = " AND (a.created_ms < ? OR (a.created_ms = ? AND a.appointment_id < ?)) ";
            args.addAll(List.of(created, created, fields[1]));
        }
        args.add(limit + 1);
        // Authorization precedes LIMIT; even an explicit listing-wide reader cannot see other brokers' appointments.
        var found = jdbc.query("""
                SELECT a.appointment_id,a.listing_id,a.status,a.planned_ms,a.created_ms,COALESCE(c.cancelled_ms,sa.cancelled_ms)
                FROM listing_temporary_viewing_appointment a JOIN listing_info l ON l.id=a.listing_id AND l.deleted=0
                LEFT JOIN listing_viewing_appointment_cancellation c ON c.source_type='TEMPORARY'
                    AND c.appointment_id=a.appointment_id AND c.listing_id=a.listing_id
                    AND c.actor_user_id=a.actor_user_id AND c.broker_id=a.broker_id
                LEFT JOIN listing_signing_appointment_cancellation sa ON sa.source_type='TEMPORARY'
                    AND sa.appointment_id=a.appointment_id AND sa.listing_id=a.listing_id
                    AND sa.appointment_actor_user_id=a.actor_user_id AND sa.broker_id=a.broker_id
                WHERE a.temporary_buyer_ref=? AND a.actor_user_id=? AND a.broker_id=?
                """ + scope + cursor + " ORDER BY a.created_ms DESC,a.appointment_id DESC LIMIT ?",
                (r, n) -> new Current(r.getString(1), r.getLong(2), Source.TEMPORARY, r.getString(3), at(r.getLong(4)),
                        at(r.getLong(5)), r.getObject(6, Long.class) == null ? null : at(r.getLong(6))), args.toArray());
        authorize(READ);
        var items = List.copyOf(found.subList(0, Math.min(found.size(), limit)));
        if (found.size() <= limit) return new HistoryPage(items, null);
        var last = items.get(items.size() - 1);
        return new HistoryPage(items, last.createdAt().toEpochMilli() + "~" + last.appointmentId());
    }

    public CancellationNoticePage cancellationNotices(int limit, String after) {
        long broker = authorize(READ);
        long actor = AuthzRequestScope.actorId();
        if (limit < 1 || limit > 25 || after == null || !after.isEmpty()
                && !after.matches("[1-9][0-9]{0,17}~(FORMAL|TEMPORARY)~[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")) {
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }
        var args = new ArrayList<Object>(List.of(actor, broker));
        String scope = "";
        if (!AuthzRequestScope.hasOperation("listing.read.all")) {
            scope = " AND (l.owner_user_id=? OR (l.owner_user_id IS NULL AND l.broker_id=?)) ";
            args.add(actor);
            args.add(broker);
        }
        String cursor = "";
        if (!after.isEmpty()) {
            var fields = after.split("~", 3);
            long time = Long.parseLong(fields[0]);
            cursor = " AND (n.cancelled_ms<? OR (n.cancelled_ms=? AND (n.source_type<? "
                    + "OR (n.source_type=? AND n.appointment_id<?)))) ";
            args.addAll(List.of(time, time, fields[1], fields[1], fields[2]));
        }
        args.add(limit + 1);
        // 只投影签约批准事务留下的本人取消凭据，先过滤原经办与现权限，再分页；不写送达状态。
        var rows = jdbc.query("""
                SELECT n.appointment_id,n.listing_id,n.source_type,n.planned_ms,n.cancelled_ms
                FROM listing_signing_appointment_cancellation n
                JOIN listing_info l ON l.id=n.listing_id AND l.deleted=0
                JOIN listing_signing_approval a ON a.approval_id=n.approval_id AND a.listing_id=n.listing_id
                LEFT JOIN listing_viewing_appointment f ON n.source_type='FORMAL' AND f.appointment_id=n.appointment_id
                    AND f.listing_id=n.listing_id AND f.actor_user_id=n.appointment_actor_user_id AND f.broker_id=n.broker_id
                    AND f.planned_ms=n.planned_ms AND f.status='CANCELLED'
                LEFT JOIN listing_temporary_viewing_appointment t ON n.source_type='TEMPORARY' AND t.appointment_id=n.appointment_id
                    AND t.listing_id=n.listing_id AND t.actor_user_id=n.appointment_actor_user_id AND t.broker_id=n.broker_id
                    AND t.planned_ms=n.planned_ms AND t.status='CANCELLED'
                WHERE n.appointment_actor_user_id=? AND n.broker_id=?
                    AND (f.appointment_id IS NOT NULL OR t.appointment_id IS NOT NULL)
                """ + scope + cursor + " ORDER BY n.cancelled_ms DESC,n.source_type DESC,n.appointment_id DESC LIMIT ?",
                (r, n) -> new CancellationNotice(r.getString(1), r.getLong(2), Source.valueOf(r.getString(3)),
                        at(r.getLong(4)), at(r.getLong(5)), "SIGNING_APPROVED_NEXT_DAY"), args.toArray());
        authorize(READ);
        var items = List.copyOf(rows.subList(0, Math.min(rows.size(), limit)));
        if (rows.size() <= limit) return new CancellationNoticePage(items, null);
        var last = items.get(items.size() - 1);
        return new CancellationNoticePage(items,
                last.cancelledAt().toEpochMilli() + "~" + last.source().name() + "~" + last.appointmentId());
    }

    public Cancellation cancel(Source source, long listing, UUID appointment, CancelInput input) {
        long broker = authorize(CANCEL, listing);
        long actor = AuthzRequestScope.actorId();
        if (input == null || input.requestId() == null || !input.requestId().matches("[A-Za-z0-9._:-]{1,96}")
                || input.reason() == null || input.reason().isBlank() || input.reason().length() > 600
                || input.reason().codePoints().anyMatch(Character::isISOControl)) {
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }
        String reason = input.reason().strip();
        byte[] hash = HexFormat.of().parseHex(AuthzCanonicalHash.bodyHash(("appointment-cancel:v1\n" + source
                + "\n" + listing + "\n" + appointment + "\n" + reason).getBytes(StandardCharsets.UTF_8)));
        return transaction.execute(ignored -> {
            // Same lock order as appointment creation, without its new-booking or signing fence.
            var listingRows = jdbc.query("""
                    SELECT owner_user_id,broker_id FROM listing_info WHERE id=? AND deleted=0 FOR UPDATE
                    """, (r, n) -> new ListingOwner(r.getObject(1, Long.class), r.getObject(2, Long.class)), listing);
            if (listingRows.size() != 1) throw denied();
            authorize(CANCEL, listing);
            var access=appointmentAccess(source,listing,appointment,actor,broker,true);
            if(!access.narrowListingRead())requireListing(listingRows.get(0));
            var locked=access.adopted()
                    ? jdbc.queryForList("SELECT appointment_id FROM "+source.table+" WHERE appointment_id=? AND listing_id=? FOR UPDATE",
                        String.class,appointment.toString(),listing)
                    : jdbc.queryForList("SELECT appointment_id FROM " + source.table
                        + " WHERE appointment_id=? AND listing_id=? AND actor_user_id=? AND broker_id=? FOR UPDATE",
                        String.class,appointment.toString(),listing,actor,broker);
            if (locked.size()!=1) throw denied();
            Row row=access.adopted()?findAdopted(source,listing,appointment,actor,broker,access.narrowListingRead()):find(source,listing,appointment,broker);
            Journal prior = journal(actor, input.requestId(), false);
            if (prior != null) return replay(prior, source, listing, appointment, broker, hash);
            if (!"SCHEDULED".equals(row.status())) throw conflict();
            if(hrAppointments!=null)hrAppointments.requirePartialFormalWrite(source,listing,appointment);

            String cancellationId = UUID.randomUUID().toString();
            jdbc.update("""
                    INSERT INTO listing_viewing_appointment_cancellation
                        (cancellation_id,source_type,appointment_id,listing_id,actor_user_id,broker_id,request_id,
                         request_hash,reason,cancelled_ms)
                    VALUES (?,?,?,?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE cancellation_id=cancellation_id
                    """, cancellationId, source.name(), appointment.toString(), listing, actor, broker,
                    input.requestId(), hash, reason, System.currentTimeMillis());
            Journal accepted = journal(actor, input.requestId(), true);
            if (accepted == null) throw conflict();
            Cancellation receipt = replay(accepted, source, listing, appointment, broker, hash);
            if (cancellationId.equals(receipt.cancellationId()) && jdbc.update(
                    "UPDATE " + source.table + " SET status='CANCELLED' WHERE appointment_id=? AND listing_id=? AND status='SCHEDULED'",
                    appointment.toString(), listing) != 1) throw conflict();
            return receipt;
        });
    }

    private Row find(Source source, long listing, UUID appointment, long broker) {
        // The only interpolated identifier is the fixed enum table; request values are bound parameters.
        var rows = jdbc.query("""
                SELECT a.status,a.planned_ms,a.created_ms,l.owner_user_id,l.broker_id,COALESCE(c.cancelled_ms,sa.cancelled_ms)
                FROM %s a JOIN listing_info l ON l.id=a.listing_id AND l.deleted=0
                LEFT JOIN listing_viewing_appointment_cancellation c ON c.source_type=? AND c.appointment_id=a.appointment_id
                    AND c.listing_id=a.listing_id AND c.actor_user_id=a.actor_user_id AND c.broker_id=a.broker_id
                LEFT JOIN listing_signing_appointment_cancellation sa ON sa.source_type=?
                    AND sa.appointment_id=a.appointment_id AND sa.listing_id=a.listing_id
                    AND sa.appointment_actor_user_id=a.actor_user_id AND sa.broker_id=a.broker_id
                WHERE a.listing_id=? AND a.appointment_id=? AND a.actor_user_id=? AND a.broker_id=?
                """.formatted(source.table), (r, n) ->
                new Row(r.getString(1), r.getLong(2), r.getLong(3),
                        new ListingOwner(r.getObject(4, Long.class), r.getObject(5, Long.class)), r.getObject(6, Long.class)),
                source.name(), source.name(), listing, appointment.toString(), AuthzRequestScope.actorId(), broker);
        if (rows.size() != 1) throw denied();
        Row row = rows.get(0);
        requireListing(row.owner());
        return row;
    }

    private ListingHrAppointmentResponsibility.Access appointmentAccess(Source source,long listing,UUID appointment,long actor,long broker,boolean write){
        return hrAppointments==null?new ListingHrAppointmentResponsibility.Access(false,false):hrAppointments.access(source,listing,appointment,actor,broker,write);
    }
    private Row findAdopted(Source source,long listing,UUID appointment,long actualActor,long actualBroker,boolean narrowListingRead) {
        // 原预约和签约自动取消仍引用原人；手工业务取消回执只取这次真正办理人。
        var found=jdbc.query("""
                SELECT a.status,a.planned_ms,a.created_ms,l.owner_user_id,l.broker_id,COALESCE(c.cancelled_ms,sa.cancelled_ms)
                FROM %s a JOIN listing_info l ON l.id=a.listing_id AND l.deleted=0
                LEFT JOIN listing_viewing_appointment_cancellation c ON c.source_type=? AND c.appointment_id=a.appointment_id
                  AND c.listing_id=a.listing_id AND c.actor_user_id=? AND c.broker_id=?
                LEFT JOIN listing_signing_appointment_cancellation sa ON sa.source_type=? AND sa.appointment_id=a.appointment_id
                  AND sa.listing_id=a.listing_id AND sa.appointment_actor_user_id=a.actor_user_id AND sa.broker_id=a.broker_id
                WHERE a.listing_id=? AND a.appointment_id=?
                """.formatted(source.table),(r,n)->new Row(r.getString(1),r.getLong(2),r.getLong(3),new ListingOwner(r.getObject(4,Long.class),r.getObject(5,Long.class)),
                r.getObject(6,Long.class)),source.name(),actualActor,actualBroker,source.name(),listing,appointment.toString());
        if (found.size()!=1) throw denied();
        var row=found.get(0);
        // 仅由实际精确预约的正式后案办件校验建立的附带读取，不可复用为其它挂牌权限。
        if(!narrowListingRead)requireListing(row.owner());return row;
    }

    private Journal journal(long actor, String request, boolean locked) {
        var rows = jdbc.query("""
                SELECT cancellation_id,source_type,appointment_id,listing_id,broker_id,request_hash,cancelled_ms
                FROM listing_viewing_appointment_cancellation WHERE actor_user_id=? AND request_id=?
                """ + (locked ? " FOR UPDATE" : ""), (r, n) ->
                new Journal(r.getString(1), r.getString(2), r.getString(3), r.getLong(4), r.getLong(5),
                        r.getBytes(6), r.getLong(7)), actor, request);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static Cancellation replay(Journal row, Source source, long listing, UUID appointment, long broker, byte[] hash) {
        if (!source.name().equals(row.source()) || !appointment.toString().equals(row.appointment())
                || row.listing() != listing || row.broker() != broker || !MessageDigest.isEqual(row.hash(), hash)) {
            throw conflict();
        }
        return new Cancellation(row.id(), row.appointment(), listing, source, at(row.cancelledMs()), "CANCELLED");
    }

    private static long authorize(String operation, long listing) {
        if (listing <= 0) throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        return authorize(operation);
    }

    private static long authorize(String operation) {
        AuthzRequestScope.requireOperation(operation);
        AuthzRequestScope.requireOperation(AuthzRequestScope.hasOperation("listing.read.all") ? "listing.read.all" : "listing.read");
        return AuthzRequestScope.requireBrokerIdentity();
    }

    private static void requireListing(ListingOwner owner) {
        AuthzRequestScope.requireUserOrLegacyBrokerOwnership(owner.actor(), owner.broker(), "listing.read", "listing.read.all");
    }

    private static Instant at(long millis) { return Instant.ofEpochMilli(millis); }
    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }

    public record CancellationNoticePage(List<CancellationNotice> items, String nextAfter) {}
    public record CancellationNotice(String appointmentId, long listingId, Source source, Instant plannedAt,
                                     Instant cancelledAt, String reasonCode) {}
    public record HistoryPage(List<Current> items, String nextAfter) {}
    public record CancelInput(String requestId, String reason) {}
    public record Current(String appointmentId, long listingId, Source source, String status,
                          Instant plannedAt, Instant createdAt, Instant cancelledAt) {}
    public record Cancellation(String cancellationId, String appointmentId, long listingId, Source source,
                               Instant cancelledAt, String originalStatus) {}
    private record ListingOwner(Long actor, Long broker) {}
    private record Row(String status, long plannedMs, long createdMs, ListingOwner owner, Long cancelledMs) {}
    private record Journal(String id, String source, String appointment, long listing, long broker, byte[] hash, long cancelledMs) {}
}
