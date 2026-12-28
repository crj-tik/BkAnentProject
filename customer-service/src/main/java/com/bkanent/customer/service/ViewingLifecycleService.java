package com.bkanent.customer.service;

import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.rpc.ListingActualViewingRpcService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

@Service
public class ViewingLifecycleService {
    private static final ZoneId BEIJING=ZoneId.of("Asia/Shanghai");
    private final JdbcTemplate jdbc;
    private final CustomerActualViewingService formalViewings;
    private final ListingActualViewingClient formal;
    private final ListingDirectActualViewingClient temporary;
    private final TransactionTemplate tx;
    private final Clock clock;
    private ViewingHistoryReviewService historical;

    @org.springframework.beans.factory.annotation.Autowired
    public ViewingLifecycleService(JdbcTemplate jdbc, CustomerActualViewingService formalViewings,
                ListingActualViewingClient formal, ListingDirectActualViewingClient temporary, PlatformTransactionManager tx) {
        this(jdbc,formalViewings,formal,temporary,tx,Clock.systemUTC());
    }

    ViewingLifecycleService(JdbcTemplate jdbc, CustomerActualViewingService formalViewings,
                ListingActualViewingClient formal, ListingDirectActualViewingClient temporary, PlatformTransactionManager manager, Clock clock) {
        this.jdbc=jdbc; this.formalViewings=formalViewings; this.formal=formal; this.temporary=temporary; this.clock=clock;
        this.tx=new TransactionTemplate(manager);
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void useIsolatedHistory(ViewingHistoryReviewService service) { this.historical=service; }

    public enum SourceKind { FORMAL,TEMPORARY,HISTORY }
    public enum EventKind { TIME_CORRECTION,PROBLEM_NOTE }

    public record Target(SourceKind sourceKind,String buyer,UUID tripId,long listing) {
        public static Target formal(long buyer,UUID trip,long listing){return new Target(SourceKind.FORMAL,Long.toString(buyer),trip,listing);}
        public static Target temporary(UUID buyer,UUID trip,long listing){return new Target(SourceKind.TEMPORARY,buyer.toString(),trip,listing);}
    }
    public record Correction(String requestId,Long expectedVersion,Instant occurredAt,String reason,String anomalyReason,Long expectedListingVersion) {}
    public record ProblemNote(String requestId,Long expectedVersion,String reason) {}
    public record Current(SourceKind sourceKind,String buyerId,String buyerRef,UUID tripId,String listingId,
                          String sourceInquiryId,String verifiedListingVersion,Instant recordedAt,Instant originalOccurredAt,
                          Instant occurredAt,long version,String timeBasis,Boolean businessCountEligible,String anomalyReason,
                          boolean sealed,Instant sealedAt,boolean canCorrect,boolean canAnnotate,UUID historyCaseId,String historyState,String historyBusinessMonth) {}
    public record Event(UUID eventId,SourceKind sourceKind,String buyerId,String buyerRef,UUID tripId,String listingId,
                        long eventNo,EventKind kind,long previousVersion,long version,Instant previousOccurredAt,Instant occurredAt,
                        String reason,String anomalyReason,Instant recordedAt,Instant eventAt,String actorUserId,
                        String timeBasis,Boolean businessCountEligible) {}
    public record Page(List<Event> items,String nextBefore) {}

    record Caller(long actor,long broker) {}
    private record Original(long recorded,long occurred,long inquiry,String listingVersion,String basis,Boolean eligible,String anomaly) {}
    private record State(long version,long occurred,String basis,Boolean eligible,String anomaly) {}
    private record Snapshot(Original original,State state,boolean historicalMove) {}
    private record Stored(UUID id,SourceKind source,UUID trip,long listing,long eventNo,EventKind kind,long before,long version,
                          long previousOccurred,long occurred,String reason,String anomaly,long recorded,long eventAt,long actor,
                          String timeBasis,Boolean eligible,byte[] hash) {}

    public Current current(Target target) {
        Caller caller=caller(target,CustomerActualViewingService.READ);
        return tx.execute(status -> {
            Snapshot s=snapshot(target,caller,true);
            Instant now=clock.instant();
            boolean sealed=sealed(s,now);
            boolean ownedWrite=AuthzRequestScope.hasOperation(CustomerActualViewingService.WRITE);
            boolean listingRead=target.sourceKind()==SourceKind.FORMAL || AuthzRequestScope.hasOperation("listing.read")
                    || AuthzRequestScope.hasOperation("listing.read.all");
            // 原月结束自动封存，无需定时任务先跑；历史纠正已有独立审批，普通入口不干预。
            var moved=ViewingHistoryReviewService.moved(jdbc,target.sourceKind().name(),target.tripId());
            boolean correct=ownedWrite && listingRead && !s.historicalMove() && !sealed && s.state().eligible()!=null;
            boolean note=ownedWrite && !s.historicalMove() && sealed;
            AuthzRequestScope.requireOperation(CustomerActualViewingService.READ);
            return new Current(target.sourceKind(),buyerId(target),buyerRef(target),target.tripId(),Long.toString(target.listing()),
                    s.original().inquiry()>0?Long.toString(s.original().inquiry()):null,
                    target.sourceKind()==SourceKind.TEMPORARY?s.original().listingVersion():null,
                    instant(s.original().recorded()),instant(s.original().occurred()),instant(s.state().occurred()),
                    s.state().version(),s.state().basis(),s.state().eligible(),s.state().anomaly(),sealed,
                    sealed?month(s.state().occurred()).plusMonths(1).atDay(1).atStartOfDay(BEIJING).toInstant():null,correct,note,moved==null?null:moved.historyCaseId(),moved==null?null:moved.historyState(),moved==null?null:moved.historyBusinessMonth());
        });
    }

    public Page history(Target target,String before,int limit) {
        Caller caller=caller(target,CustomerActualViewingService.READ);
        if(limit<1 || limit>25 || before==null) throw invalid();
        String prefix=target.sourceKind()+"~"+target.tripId()+"~"+target.listing()+"~";
        long bound=Long.MAX_VALUE;
        if(!before.isEmpty()) {
            if(!before.startsWith(prefix) || !before.substring(prefix.length()).matches("[1-9][0-9]{0,18}"))throw invalid();
            try {bound=Long.parseLong(before.substring(prefix.length()));}catch(NumberFormatException bad){throw invalid();}
        }
        final long cursor=bound;
        return tx.execute(status -> {
            snapshot(target,caller,true);
            var rows=jdbc.query(SELECT+" WHERE source_kind=? AND trip_id=? AND listing_id=? AND event_no<? ORDER BY event_no DESC LIMIT ?",
                    STORED,target.sourceKind().name(),target.tripId().toString(),target.listing(),cursor,limit+1);
            var page=rows.subList(0,Math.min(rows.size(),limit));
            AuthzRequestScope.requireOperation(CustomerActualViewingService.READ);
            return new Page(page.stream().map(r->event(target,r)).toList(),
                    rows.size()>limit?prefix+page.get(page.size()-1).eventNo():null);
        });
    }

    public Event correct(Target target,Correction command) {
        Caller caller=caller(target,CustomerActualViewingService.WRITE);
        if(command==null)throw invalid();
        String reason=reason(command.reason(),500);
        String anomaly=command.anomalyReason()==null?null:reason(command.anomalyReason(),1000);
        validKey(command.requestId(),command.expectedVersion());
        Instant proposed=command.occurredAt();
        if(proposed==null || !proposed.isAfter(Instant.EPOCH) || proposed.isAfter(clock.instant())
                || proposed.getNano()%1_000_000!=0
                || (target.sourceKind()==SourceKind.TEMPORARY)!=(command.expectedListingVersion()!=null)
                || command.expectedListingVersion()!=null && command.expectedListingVersion()<0)throw invalid();
        long occurred=proposed.toEpochMilli();
        byte[] hash=fingerprint(target,EventKind.TIME_CORRECTION,command.expectedVersion(),occurred,reason,anomaly,command.expectedListingVersion());

        // 原请求可在封存后按当前归属回放，不新调用 Listing，不新增修订。
        Event prior=findReplay(target,caller,command.requestId(),hash);
        if(prior!=null)return prior;
        Snapshot before=snapshot(target,caller,false);
        CustomerActualViewingService.CorrectionSource source;
        ListingActualViewingRpcService.Result proof;
        try {
            requireCorrectable(before,command.expectedVersion(),occurred,clock.instant());
            source=target.sourceKind()==SourceKind.FORMAL
                    ?formalViewings.requireCorrectionSource(Long.parseLong(target.buyer()),before.original().inquiry(),target.listing(),caller.actor(),caller.broker(),false)
                    :null;
            // 跨服务核实在锁外，签约日/次日分类只由现行 Listing 权威回执提供。
            proof=target.sourceKind()==SourceKind.FORMAL?formal.evidence(target.listing(),occurred)
                    :temporary.evidence(target.listing(),command.expectedListingVersion(),occurred);
            if(proof==null || proof.disposition()==null)throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            if((proof.disposition()==ListingActualViewingRpcService.Disposition.AFTER_SIGNING_APPROVAL_DAY_ANOMALY)!=(anomaly!=null))throw invalid();
        } catch(AuthzException failed) {
            Event concurrent=findReplay(target,caller,command.requestId(),hash);
            if(concurrent!=null)return concurrent;
            throw failed;
        }
        return tx.execute(status -> {
            Caller currentCaller=caller(target,CustomerActualViewingService.WRITE);
            if(!caller.equals(currentCaller))throw denied();
            Snapshot current=snapshot(target,caller,true);
            Stored previous=byRequest(caller.actor(),command.requestId());
            if(previous!=null)return replay(target,caller,previous,hash);
            if(!before.equals(current))throw conflict();
            if(source!=null && !source.equals(formalViewings.requireCorrectionSource(Long.parseLong(target.buyer()),
                    current.original().inquiry(),target.listing(),caller.actor(),caller.broker(),true)))throw conflict();
            // 实际提交瞬间再判月界，不可用早前预检许可跨月写入。
            Instant now=clock.instant();
            requireCorrectable(current,command.expectedVersion(),occurred,now);
            Boolean eligible=proof.disposition()!=ListingActualViewingRpcService.Disposition.AFTER_SIGNING_APPROVAL_DAY_ANOMALY;
            return append(target,caller,current,EventKind.TIME_CORRECTION,occurred,proof.disposition().name(),eligible,anomaly,reason,
                    command.requestId(),hash,proof.listingVersion(),proof.requestId(),now);
        });
    }

    public Event annotate(Target target,ProblemNote command) {
        Caller caller=caller(target,CustomerActualViewingService.WRITE);
        if(command==null)throw invalid();
        validKey(command.requestId(),command.expectedVersion());
        String reason=reason(command.reason(),500);
        byte[] hash=fingerprint(target,EventKind.PROBLEM_NOTE,command.expectedVersion(),0,reason,null,null);
        return tx.execute(status -> {
            Snapshot s=snapshot(target,caller,true);
            Stored previous=byRequest(caller.actor(),command.requestId());
            if(previous!=null)return replay(target,caller,previous,hash);
            Instant now=clock.instant();
            // 仅普通原记录跨北京月才可附说明，不写发生时间、分类、统计，也不重开审核。
            if(!sealed(s,now)||s.historicalMove()||s.state().version()!=command.expectedVersion())throw conflict();
            return append(target,caller,s,EventKind.PROBLEM_NOTE,s.state().occurred(),s.state().basis(),s.state().eligible(),
                    s.state().anomaly(),reason,command.requestId(),hash,null,null,now);
        });
    }

    private Event append(Target target,Caller caller,Snapshot snapshot,EventKind kind,long occurred,String basis,Boolean eligible,
                         String anomaly,String reason,String request,byte[] hash,Long proofVersion,String proofRequest,Instant now) {
        return appendRecord(jdbc,target,caller,snapshot,kind,occurred,basis,eligible,anomaly,reason,request,hash,proofVersion,proofRequest,now);
    }

    private static Event appendRecord(JdbcTemplate jdbc,Target target,Caller caller,Snapshot snapshot,EventKind kind,long occurred,String basis,Boolean eligible,
                         String anomaly,String reason,String request,byte[] hash,Long proofVersion,String proofRequest,Instant now) {
        // 原买方、原逐套和同源审核共锁；事件序号不取决于毫秒。问题说明不增加时间修订。
        long sequence=Objects.requireNonNull(jdbc.queryForObject("""
                SELECT COALESCE(MAX(event_no),0) FROM customer_viewing_lifecycle_event
                WHERE source_kind=? AND trip_id=? AND listing_id=?
                """,Long.class,target.sourceKind().name(),target.tripId().toString(),target.listing()))+1;
        long version=snapshot.state().version()+(kind==EventKind.TIME_CORRECTION?1:0);
        String id=UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO customer_viewing_lifecycle_event(event_id,source_kind,trip_id,listing_id,event_no,event_kind,
                    previous_version,time_version,recorded_ms,event_ms,previous_occurred_ms,occurred_ms,time_basis,anomaly_reason,
                    business_count_eligible,reason,actor_user_id,broker_id,request_id,request_hash,proof_listing_version,proof_request_id)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE event_id=event_id
                """,id,target.sourceKind().name(),target.tripId().toString(),target.listing(),sequence,kind.name(),snapshot.state().version(),
                version,snapshot.original().recorded(),now.toEpochMilli(),snapshot.state().occurred(),occurred,basis,anomaly,eligible,
                reason,caller.actor(),caller.broker(),request,hash,proofVersion,proofRequest);
        Stored actual=byRequest(jdbc,caller.actor(),request);
        if(actual==null)throw conflict();
        return replay(target,caller,actual,hash);
    }


    public record HistoricalProblem(UUID eventId,UUID caseId,String listingId,long version,Instant eventAt,String actorUserId,String reason) {}

    static HistoricalProblem annotateHistory(JdbcTemplate jdbc,UUID id,long listing,long recorded,long occurred,long version,
            String basis,Boolean eligible,String anomaly,long actor,long broker,String request,Long expected,String text) {
        validKey(request,expected);
        String note=reason(text,500);
        if(expected!=version || listing<=0)throw conflict();
        AuthzRequestScope.requireOperation(CustomerActualViewingService.WRITE);
        Target target=new Target(SourceKind.HISTORY,"",id,listing);
        Caller caller=new Caller(actor,broker);
        var snapshot=new Snapshot(new Original(recorded,occurred,0,null,basis,eligible,anomaly),
                new State(version,occurred,basis,eligible,anomaly),true);
        byte[] hash=fingerprint(target,EventKind.PROBLEM_NOTE,version,0,note,null,null);
        Stored prior=byRequest(jdbc,actor,request);
        Event event=prior==null?appendRecord(jdbc,target,caller,snapshot,EventKind.PROBLEM_NOTE,occurred,basis,eligible,anomaly,note,
                request,hash,null,null,Instant.now()):replay(target,caller,prior,hash);
        return new HistoricalProblem(event.eventId(),id,Long.toString(listing),event.version(),event.eventAt(),event.actorUserId(),event.reason());
    }

    static List<HistoricalProblem> historicalProblems(JdbcTemplate jdbc,UUID id,long version) {
        return jdbc.query("""
            SELECT event_id,listing_id,time_version,event_ms,actor_user_id,reason FROM customer_viewing_lifecycle_event
            WHERE source_kind='HISTORY' AND trip_id=? AND time_version=? AND event_kind='PROBLEM_NOTE'
            ORDER BY event_ms,event_id
            """,(r,n)->new HistoricalProblem(UUID.fromString(r.getString(1)),id,Long.toString(r.getLong(2)),r.getLong(3),
                    Instant.ofEpochMilli(r.getLong(4)),Long.toString(r.getLong(5)),r.getString(6)),id.toString(),version);
    }

    private Event findReplay(Target target,Caller caller,String request,byte[] hash) {
        return tx.execute(status -> {
            snapshot(target,caller,true);
            Stored prior=byRequest(caller.actor(),request);
            return prior==null?null:replay(target,caller,prior,hash);
        });
    }
    private static Event replay(Target target,Caller caller,Stored prior,byte[] hash) {
        if(!target.sourceKind().equals(prior.source()) || !target.tripId().equals(prior.trip())
                || target.listing()!=prior.listing() || !java.security.MessageDigest.isEqual(hash,prior.hash()))throw conflict();
        if(!caller.equals(caller(target,CustomerActualViewingService.WRITE)))throw denied();
        return event(target,prior);
    }

    private Snapshot snapshot(Target target,Caller caller,boolean lock) {
        if(target==null || target.sourceKind()==SourceKind.HISTORY || target.tripId()==null || target.listing()<=0)throw invalid();
        String suffix=lock?" FOR UPDATE":"";
        List<Integer> owner;
        String sql;
        Object buyer;
        if(target.sourceKind()==SourceKind.FORMAL) {
            buyer=Long.valueOf(target.buyer());
            if((long)buyer<=0)throw invalid();
            owner=jdbc.queryForList("""
                    SELECT 1 FROM customer_profile WHERE id=? AND deleted=0 AND profile_type='CUSTOMER'
                      AND (owner_user_id=? OR (owner_user_id IS NULL AND broker_id=?))
                    """+suffix,Integer.class,buyer,caller.actor(),caller.broker());
            sql="""
                    SELECT t.recorded_ms,i.occurred_ms,i.source_inquiry_id,i.checked_listing_version,i.time_basis,NULL,i.anomaly_reason
                    FROM customer_actual_viewing_trip t JOIN customer_actual_viewing_item i ON i.trip_id=t.trip_id
                    WHERE t.trip_id=? AND t.buyer_id=? AND t.owner_user_id=? AND t.broker_id=? AND i.listing_id=?
                    """;
        } else {
            buyer=target.buyer();
            owner=jdbc.queryForList("""
                    SELECT 1 FROM customer_temporary_buyer_owner WHERE buyer_ref=? AND owner_user_id=? AND broker_id=?
                    """+suffix,Integer.class,buyer,caller.actor(),caller.broker());
            sql="""
                    SELECT t.recorded_ms,i.occurred_ms,0,i.verified_listing_version,i.time_basis,i.business_count_eligible,i.anomaly_reason
                    FROM customer_temporary_actual_viewing_trip t JOIN customer_temporary_actual_viewing_item i ON i.trip_id=t.trip_id
                    WHERE t.trip_id=? AND t.temporary_buyer_ref=? AND t.owner_user_id=? AND t.broker_id=? AND i.listing_id=?
                    """;
        }
        if(owner.size()!=1)throw denied();
        var rows=jdbc.query(sql+suffix,(r,n)->new Original(r.getLong(1),r.getLong(2),r.getLong(3),r.getString(4),r.getString(5),
                target.sourceKind()==SourceKind.FORMAL?CustomerActualViewingService.businessCountEligible(r.getString(5)):r.getObject(6,Boolean.class),
                r.getString(7)),target.tripId().toString(),buyer,caller.actor(),caller.broker(),target.listing());
        if(rows.size()!=1)throw denied();
        Original original=rows.get(0);
        var effective=jdbc.query("""
                SELECT time_version,occurred_ms,time_basis,business_count_eligible,anomaly_reason
                FROM customer_viewing_effective_time WHERE source_kind=? AND trip_id=? AND listing_id=?
                """,(r,n)->new State(r.getLong(1),r.getLong(2),r.getString(3),r.getObject(4,Boolean.class),r.getString(5)),
                target.sourceKind().name(),target.tripId().toString(),target.listing());
        if(effective.size()>1)throw conflict();
        State state=effective.isEmpty()?new State(0,original.occurred(),original.basis(),original.eligible(),original.anomaly()):effective.get(0);
        boolean move=ViewingHistoryReviewService.moved(jdbc,target.sourceKind().name(),target.tripId())!=null;
        return new Snapshot(original,state,move);
    }

    private static void requireCorrectable(Snapshot s,long version,long occurred,Instant now) {
        if(s.historicalMove() || sealed(s,now) || s.state().eligible()==null || s.state().version()!=version
                || s.state().occurred()==occurred || occurred>now.toEpochMilli() || !month(s.state().occurred()).equals(month(occurred)))
            throw conflict();
    }
    private static boolean sealed(Snapshot s,Instant now) {
        return month(s.state().occurred()).isBefore(YearMonth.from(now.atZone(BEIJING)));
    }
    private static YearMonth month(long ms){return YearMonth.from(instant(ms).atZone(BEIJING));}
    private static Instant instant(long ms){return Instant.ofEpochMilli(ms);}
    private static String buyerId(Target t){return t.sourceKind()==SourceKind.FORMAL?t.buyer():null;}
    private static String buyerRef(Target t){return t.sourceKind()==SourceKind.TEMPORARY?t.buyer():null;}
    private static Caller caller(Target target,String permission) {
        AuthzRequestScope.requireOperation(permission);
        if(target==null || target.sourceKind()==null)throw invalid();
        if(target.sourceKind()==SourceKind.TEMPORARY)AuthzRequestScope.requireOperation(CustomerTemporaryBuyerService.READ);
        return new Caller(AuthzRequestScope.actorId(),AuthzRequestScope.requireBrokerIdentity());
    }
    private static void validKey(String id,Long version){
        if(id==null||!id.matches("[A-Za-z0-9._:-]{1,96}")||version==null||version<0||version==Long.MAX_VALUE)throw invalid();
    }
    private static String reason(String text,int max){if(text==null||text.isBlank()||text.length()>max)throw invalid();return text;}
    private static byte[] fingerprint(Target t,EventKind kind,long version,long occurred,String reason,String anomaly,Long sourceVersion){
        // 对每个字段单独长度编码，避免任意文本或换行组合出相同请求。
        var fields=new String[]{t.sourceKind().name(),t.buyer(),t.tripId().toString(),Long.toString(t.listing()),kind.name(),
                Long.toString(version),Long.toString(occurred),reason,anomaly,sourceVersion==null?null:sourceVersion.toString()};
        var bytes=new java.io.ByteArrayOutputStream();
        for(String field:fields) {
            if(field==null){bytes.write(0);continue;}
            var value=field.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            bytes.write(1);bytes.writeBytes(java.nio.ByteBuffer.allocate(4).putInt(value.length).array());bytes.writeBytes(value);
        }
        return HexFormat.of().parseHex(com.bkanent.common.authz.AuthzCanonicalHash.bodyHash(bytes.toByteArray()));
    }
    private Stored byRequest(long actor,String request) {return byRequest(jdbc,actor,request);}
    private static Stored byRequest(JdbcTemplate jdbc,long actor,String request) {
        var rows=jdbc.query(SELECT+" WHERE actor_user_id=? AND request_id=?",STORED,actor,request);
        return rows.isEmpty()?null:rows.get(0);
    }
    private static Event event(Target t,Stored r) {
        return new Event(r.id(),r.source(),buyerId(t),buyerRef(t),r.trip(),Long.toString(r.listing()),r.eventNo(),r.kind(),r.before(),r.version(),
                instant(r.previousOccurred()),instant(r.occurred()),r.reason(),r.anomaly(),instant(r.recorded()),instant(r.eventAt()),
                Long.toString(r.actor()),r.timeBasis(),r.eligible());
    }
    private static final String SELECT="""
        SELECT event_id,source_kind,trip_id,listing_id,event_no,event_kind,previous_version,time_version,
        previous_occurred_ms,occurred_ms,reason,anomaly_reason,recorded_ms,event_ms,actor_user_id,time_basis,business_count_eligible,request_hash
        FROM customer_viewing_lifecycle_event
        """;
    private static final RowMapper<Stored> STORED=(r,n)->new Stored(UUID.fromString(r.getString(1)),SourceKind.valueOf(r.getString(2)),
            UUID.fromString(r.getString(3)),r.getLong(4),r.getLong(5),EventKind.valueOf(r.getString(6)),r.getLong(7),r.getLong(8),
            r.getLong(9),r.getLong(10),r.getString(11),r.getString(12),r.getLong(13),r.getLong(14),r.getLong(15),r.getString(16),
            r.getObject(17,Boolean.class),r.getBytes(18));
    private static AuthzException invalid(){return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);}
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
