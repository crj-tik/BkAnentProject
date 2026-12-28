package com.bkanent.customer.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.rpc.ListingActualViewingRpcService;
import com.bkanent.common.rpc.ListingActualViewingRpcService.Disposition;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@Profile(ViewingHistoryReviewProof.PROFILE)
@ConditionalOnProperty(prefix="customer.viewing-history.rehearsal",name="enabled",havingValue="true")
public class ViewingHistoryReviewService {
    private static final long KEEP = 10_000;
    private final JdbcTemplate jdbc;
    private final ViewingHistoryAuthorityClient auth;
    private final ListingActualViewingClient formal;
    private final ListingDirectActualViewingClient temporary;
    private final TransactionTemplate tx;
    private final ObjectMapper json;

    ViewingHistoryReviewService(JdbcTemplate jdbc,ViewingHistoryAuthorityClient auth,ListingActualViewingClient formal,
            ListingDirectActualViewingClient temporary,PlatformTransactionManager tx,ObjectMapper json) {
        this.jdbc=jdbc;this.auth=auth;this.formal=formal;this.temporary=temporary;this.tx=new TransactionTemplate(tx);
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);this.json=json;
    }

    public enum BuyerKind { FORMAL,TEMPORARY }
    public record Entry(Long inquiryId,Long listingId,Long listingVersion,Long occurredMs,String intention,String concerns) { }
    public record Submit(String requestId,Long expectedRevision,BuyerKind buyerKind,String buyerRef,
                         Boolean actualConfirmed,List<Entry> items,UUID sourceTripId,Long sourceRecordedMs,String correctionReason) {
        public Submit(String requestId,Long expectedRevision,BuyerKind buyerKind,String buyerRef,Boolean actualConfirmed,List<Entry> items) {
            this(requestId,expectedRevision,buyerKind,buyerRef,actualConfirmed,items,null,null,null);
        }
    }
    public record Decision(String requestId,Long expectedRevision,String action,String reason) { }
    public record View(UUID caseId,long revision,String state,String businessMonth,long recordedMs,Long sealedMs,String reason) { }
    private record CaseRow(UUID id,long company,long actor,long broker,BuyerKind kind,String buyer,long recorded,long revision,String state,Long sealed) { }
    private record Source(long listing,long version,String inputDigest) { }
    public record Item(long sourceId,long listing,long version,long occurred,String timeBasis,long attributedStore,long workingStore,
                       long attributedMembership,long workingMembership,String sourceDigest,String intention,String concerns,
                       ListingActualViewingRpcService.Result listingReceipt) { }
    public record Material(String businessMonth,List<Item> items,OriginalLink origin,String correctionReason) { }
    public record OriginalLink(UUID trip,long recordedMs,String digest) { }
    private record OrdinaryRow(long recorded,long ordinal,long property,long inquiry,String version,long occurred,
                               String classification,String anomaly,String intention,String concerns,Boolean eligible) { }
    private record Ordinary(OriginalLink link,List<OrdinaryRow> items) { }
    private record Revision(String digest,Material material) { }
    private record Replay(String hash,String body) { }

    public View submit(UUID existing,Submit raw) {
        AuthzRequestScope.requireOperation(ViewingHistoryReviewProof.SUBMIT);
        var command=normalize(raw);
        long actor=AuthzRequestScope.actorId(), broker=AuthzRequestScope.requireBrokerIdentity(), company=company();
        String key=command.requestId();
        long expected=command.expectedRevision();
        if ((existing==null)!=(expected==0)) throw invalid();
        var previous=existing==null?null:load(existing,false);
        if(previous!=null) own(previous,actor,broker,company);
        if(previous!=null && (!previous.kind().equals(command.buyerKind()) || !previous.buyer().equals(command.buyerRef()))) throw denied();
        String hash=hash("submit",existing,command);
        var replay=existingAction(actor,key,hash);
        if(replay!=null) return replay;
        if(previous!=null && (!"RETURNED".equals(previous.state()) || expected!=previous.revision())) throw conflict();
        var times=command.items().stream().map(Entry::occurredMs).toList();
        var checked=resolveSources(command,actor,broker,company,false);
        requireNoOrdinaryDuplicate(command,checked,actor);
        var ordinary=checkOrdinaryCorrection(command,checked,existing,actor,broker,false);
        var listingReceipts=new ArrayList<ListingActualViewingRpcService.Result>();
        for(int i=0;i<checked.size();i++) {
            var src=checked.get(i);var occurrence=times.get(i);
            var receipt=command.buyerKind()==BuyerKind.FORMAL ? formal.evidence(src.listing(),occurrence)
                    : temporary.evidence(src.listing(),src.version(),occurrence);
            if(!eligibleReceipt(receipt,src.listing(),occurrence,command.buyerKind()==BuyerKind.TEMPORARY?src.version():null)) throw denied();
            listingReceipts.add(receipt);
        }
        var proof=auth.verify(new ViewingHistoryReviewProof.Target(ViewingHistoryReviewProof.Phase.SUBMIT,
                actor,broker,existing,expected+1,times,hash));
        var items=new ArrayList<Item>();
        for(int i=0;i<checked.size();i++) {
            var day=proof.receipt().days().get(i);var src=checked.get(i);var input=command.items().get(i);
            items.add(new Item(input.inquiryId()==null?0:input.inquiryId(),src.listing(),src.version(),times.get(i),
                    listingReceipts.get(i).disposition().name(),day.attributed().organization(),day.workingAtEvent().organization(),
                    day.attributed().membership(),day.workingAtEvent().membership(),src.inputDigest(),
                    ordinary==null?input.intention():ordinary.items().get(i).intention(),
                    ordinary==null?input.concerns():ordinary.items().get(i).concerns(),listingReceipts.get(i)));
        }
        var material=new Material(ViewingHistoryReviewProof.month(times.get(0)).toString(),List.copyOf(items),ordinary==null?null:ordinary.link(),command.correctionReason());
        return Objects.requireNonNull(tx.execute(status-> {
            guard(actor);
            var old=existingAction(actor,key,hash); if(old!=null) return old;
            auth.finish(proof);
            long now=System.currentTimeMillis();
            UUID id=existing==null?UUID.randomUUID():existing;
            CaseRow row=existing==null?null:load(existing,true);
            if(row!=null) {
                own(row,actor,broker,company);
                if(!"RETURNED".equals(row.state()) || row.revision()!=expected) throw conflict();
            }
            if(!checked.equals(resolveSources(command,actor,broker,company,true))) throw conflict();
            requireNoOrdinaryDuplicate(command,checked,actor);
            if(!Objects.equals(ordinary,checkOrdinaryCorrection(command,checked,existing,actor,broker,true))) throw conflict();
            long recorded=row!=null?row.recorded():ordinary==null?now:ordinary.link().recordedMs();
            if(row==null) jdbc.update("""
                INSERT INTO customer_viewing_history_case(case_id,company_id,broker_actor,broker_id,buyer_kind,buyer_ref,
                       recorded_ms,revision_no,record_state) VALUES(?,?,?,?,?,?,?,?, 'PENDING')
                """,id.toString(),company,actor,broker,command.buyerKind().name(),command.buyerRef(),recorded,expected+1);
            else one(jdbc.update("UPDATE customer_viewing_history_case SET revision_no=?,record_state='PENDING' WHERE case_id=? AND revision_no=? AND record_state='RETURNED'",
                    expected+1,id.toString(),expected));
            if(row==null && ordinary!=null) jdbc.update("""
                INSERT INTO customer_viewing_history_month_correction(original_kind,original_trip_id,case_id,original_recorded_ms,original_digest)
                VALUES(?,?,?,?,?)
                """,command.buyerKind().name(),ordinary.link().trip().toString(),id.toString(),recorded,ordinary.link().digest());
            for(var item:items.stream().sorted(java.util.Comparator.comparingLong(Item::listing).thenComparingLong(Item::occurred)).toList()) {
                String stamp=hash("occurrence",company,actor,command.buyerKind().name(),command.buyerRef(),item.listing(),item.occurred());
                jdbc.update("INSERT INTO customer_viewing_history_occurrence(occurrence_digest,case_id) VALUES(?,?) ON DUPLICATE KEY UPDATE case_id=case_id",stamp,id.toString());
                if(!id.toString().equals(jdbc.queryForObject("SELECT case_id FROM customer_viewing_history_occurrence WHERE occurrence_digest=? FOR UPDATE",String.class,stamp))) throw conflict();
            }
            jdbc.update("INSERT INTO customer_viewing_history_revision(case_id,revision_no,business_month,material,digest,recorded_ms) VALUES(?,?,?,?,?,?)",
                    id.toString(),expected+1,material.businessMonth(),encode(material),hash("material",id,expected+1,material),now);
            var outcome=new View(id,expected+1,"PENDING",material.businessMonth(),recorded,null,null);
            if(row==null && ordinary!=null && ordinary.items().stream().anyMatch(item->!ViewingHistoryReviewProof.month(item.occurred())
                    .equals(ViewingHistoryReviewProof.month(System.currentTimeMillis())))) throw conflict();
            saveAction(actor,key,id,hash,outcome);return outcome;
        }));
    }

    public View decide(UUID id,Decision raw) {
        AuthzRequestScope.requireOperation(ViewingHistoryReviewProof.REVIEW);
        if(raw==null || raw.expectedRevision()==null || raw.expectedRevision()<1 || raw.expectedRevision()>KEEP) throw invalid();
        String key=requestKey(raw.requestId());boolean approve="APPROVE".equals(raw.action());
        if(!approve && !"RETURN".equals(raw.action())) throw invalid();
        String reason=approve?null:optional(raw.reason(),500);
        if((approve && raw.reason()!=null) || (!approve && reason==null)) throw invalid();
        long reviewer=AuthzRequestScope.actorId(),company=company(); var row=load(id,false);
        if(row.company()!=company || row.actor()==reviewer) throw denied();
        var frozen=revision(id,raw.expectedRevision());
        var proof=auth.verify(new ViewingHistoryReviewProof.Target(ViewingHistoryReviewProof.Phase.REVIEW,row.actor(),row.broker(),id,
                raw.expectedRevision(),frozen.material().items().stream().map(Item::occurred).toList(),frozen.digest()));
        String hash=hash("decide",id,raw.expectedRevision(),raw.action(),reason,frozen.digest());
        return Objects.requireNonNull(tx.execute(status-> {
            // 同一原经办和审核人按编号顺序串行，避免两个同月批准抢同一版本。
            guard(Math.min(reviewer,row.actor()));guard(Math.max(reviewer,row.actor()));auth.finish(proof);
            var old=existingAction(reviewer,key,hash); if(old!=null) return old;
            var live=load(id,true);var original=revision(id,raw.expectedRevision());
            if(!row.equals(live) || !frozen.equals(original)
                    || !hash("material",id,raw.expectedRevision(),original.material()).equals(original.digest())
                    || live.revision()!=raw.expectedRevision() || !"PENDING".equals(live.state())) throw conflict();
            var items=original.material().items();var days=proof.receipt().days();
            for(int i=0;i<items.size();i++) {
                var item=items.get(i);var day=days.get(i);
                if (item.attributedStore()!=day.attributed().organization() || item.workingStore()!=day.workingAtEvent().organization()
                        || item.attributedMembership()!=day.attributed().membership() || item.workingMembership()!=day.workingAtEvent().membership()) throw conflict();
            }
            var rawItems=items.stream().map(item->new Entry(live.kind()==BuyerKind.FORMAL?item.sourceId():null,
                    live.kind()==BuyerKind.TEMPORARY?item.listing():null,live.kind()==BuyerKind.TEMPORARY?item.version():null,
                    item.occurred(),null,null)).toList();
            var linked=original.material().origin();
            var sameSource=new Submit(key,live.revision(),live.kind(),live.buyer(),true,rawItems,
                    linked==null?null:linked.trip(),linked==null?null:linked.recordedMs(),original.material().correctionReason());
            var checked=resolveSources(sameSource,live.actor(),live.broker(),company,true);
            var source=checkOrdinaryCorrection(sameSource,checked,id,live.actor(),live.broker(),true);
            if(!Objects.equals(linked,source==null?null:source.link())) throw conflict();
            if(approve) requireNoOrdinaryDuplicate(sameSource,checked,live.actor());
            for(int i=0;i<checked.size();i++) if(!checked.get(i).inputDigest().equals(items.get(i).sourceDigest())) throw conflict();
            long now=System.currentTimeMillis();String state=approve?"SEALED":"RETURNED";
            auth.finish(proof);
            jdbc.update("""
                INSERT INTO customer_viewing_history_decision(case_id,revision_no,reviewer_id,reviewer_store_org,decided_ms,verdict,reason,signed_evidence_digest)
                VALUES(?,?,?,?,?,?,?,?)
                """,id.toString(),live.revision(),reviewer,proof.receipt().currentBrokerStoreOrg(),now,raw.action(),reason,
                    hash("auth-proof",proof.receipt().signature(),proof.receipt().requestHash()));
            one(jdbc.update("UPDATE customer_viewing_history_case SET record_state=?,sealed_ms=? WHERE case_id=? AND revision_no=? AND record_state='PENDING'",
                    state,approve?now:null,id.toString(),live.revision()));
            if(approve) {
                for(int i=0;i<items.size();i++) {
                    var item=items.get(i);
                    // 实看异常只能留在既有异常事实，不由历史审核转为可计数。
                    if(!eligibleReceipt(item.listingReceipt(),item.listing(),item.occurred(),live.kind()==BuyerKind.TEMPORARY?item.version():null)
                            || !item.timeBasis().equals(item.listingReceipt().disposition().name())) throw denied();
                    jdbc.update("""
                        INSERT INTO customer_viewing_history_sealed_item(case_id,revision_no,ordinal_no,listing_id,company_id,
                         occurred_store_org,business_month,occurred_ms,counted_day_class) VALUES(?,?,?,?,?,?,?,?,?)
                        """,id.toString(),live.revision(),i+1,item.listing(),company,item.attributedStore(),original.material().businessMonth(),item.occurred(),item.timeBasis());
                }
                ViewingMonthReportVersions.publish(jdbc,company,live.actor(),live.broker(),original.material().businessMonth(),
                        id,live.revision(),now,items.size());
            }
            var result=new View(id,live.revision(),state,original.material().businessMonth(),live.recorded(),approve?now:null,reason);
            saveAction(reviewer,key,id,hash,result);return result;
        }));
    }

    public View readOwn(UUID id) {
        AuthzRequestScope.requireOperation(CustomerActualViewingService.READ);
        var row=load(id,false);own(row,AuthzRequestScope.actorId(),AuthzRequestScope.requireBrokerIdentity(),company());
        var material=revision(id,row.revision()).material();
        var reasons=jdbc.query("SELECT reason FROM customer_viewing_history_decision WHERE case_id=? AND revision_no=?",
                (r,n)->r.getString(1),id.toString(),row.revision());
        return new View(id,row.revision(),row.state(),material.businessMonth(),row.recorded(),row.sealed(),reasons.isEmpty()?null:reasons.get(0));
    }

    void requireNoShiftedOrdinaryRepeat(BuyerKind kind,long actor,Object buyer,long listing,long occurred) {
        String sql=kind==BuyerKind.FORMAL?"""
            SELECT 1 FROM customer_actual_viewing_trip t JOIN customer_actual_viewing_item i ON i.trip_id=t.trip_id
            LEFT JOIN customer_viewing_effective_time vt ON vt.source_kind='FORMAL' AND vt.trip_id=i.trip_id AND vt.listing_id=i.listing_id
            JOIN customer_viewing_history_month_correction x ON x.original_kind='FORMAL' AND x.original_trip_id=t.trip_id
            WHERE t.owner_user_id=? AND t.buyer_id=? AND i.listing_id=? AND (i.occurred_ms=? OR vt.occurred_ms=?) LIMIT 1
            """:"""
            SELECT 1 FROM customer_temporary_actual_viewing_trip t JOIN customer_temporary_actual_viewing_item i ON i.trip_id=t.trip_id
            LEFT JOIN customer_viewing_effective_time vt ON vt.source_kind='TEMPORARY' AND vt.trip_id=i.trip_id AND vt.listing_id=i.listing_id
            JOIN customer_viewing_history_month_correction x ON x.original_kind='TEMPORARY' AND x.original_trip_id=t.trip_id
            WHERE t.owner_user_id=? AND t.temporary_buyer_ref=? AND i.listing_id=? AND (i.occurred_ms=? OR vt.occurred_ms=?) LIMIT 1
            """;
        if(!jdbc.queryForList(sql,Integer.class,actor,buyer,listing,occurred,occurred).isEmpty()) throw conflict();
    }

    void requireNewOrdinaryFeedback(String kind,UUID trip,Instant occurred) {
        // 调用者已持同一买方和原实看行锁。北京月末后普通事实封存，既有精确反馈回执仍由调用方读回。
        if(!ordinaryFeedbackEditable(kind,trip,occurred)) throw conflict();
    }

    boolean ordinaryFeedbackEditable(String kind,UUID trip,Instant occurred) {
        return ViewingHistoryReviewProof.month(occurred.toEpochMilli()).equals(ViewingHistoryReviewProof.month(System.currentTimeMillis()))
                && !hasOrdinaryMonthCorrection(kind,trip);
    }

    boolean hasOrdinaryMonthCorrection(String kind,UUID trip) {
        return !jdbc.queryForList("SELECT 1 FROM customer_viewing_history_month_correction WHERE original_kind=? AND original_trip_id=?",
                    Integer.class,kind,trip.toString()).isEmpty();
    }

    private static boolean eligibleReceipt(ListingActualViewingRpcService.Result r,long listing,long occurred,Long exactVersion) {
        // 只读提交时的真实 Listing 批准日判定和原回执，经理不能改日、状态、号码或批准来源。
        return r!=null && r.requestId()!=null && r.listingId()==listing && r.occurredMs()==occurred && r.listingVersion()>=0
                && (exactVersion==null || exactVersion.equals(r.listingVersion()))
                && (r.disposition()==Disposition.ON_SALE_AT_CHECK || r.disposition()==Disposition.BEFORE_SIGNING_APPROVAL
                     || r.disposition()==Disposition.SIGNING_APPROVAL_DAY);
    }

    private Ordinary checkOrdinaryCorrection(Submit command,List<Source> checked,UUID existing,long actor,long broker,boolean lock) {
        String suffix=lock?" FOR UPDATE":"";
        var inCase=existing==null?List.<OriginalLink>of():jdbc.query("""
            SELECT original_trip_id,original_recorded_ms,original_digest FROM customer_viewing_history_month_correction WHERE case_id=?
            """+suffix,(rs,i)->new OriginalLink(UUID.fromString(rs.getString(1)),rs.getLong(2),rs.getString(3)),existing.toString());
        if(command.sourceTripId()==null) { if(!inCase.isEmpty()) throw conflict();return null; }
        if(existing!=null && (inCase.size()!=1 || !inCase.get(0).trip().equals(command.sourceTripId())
                || inCase.get(0).recordedMs()!=command.sourceRecordedMs())) throw conflict();
        boolean formal=command.buyerKind()==BuyerKind.FORMAL;
        String sql=formal?"""
            SELECT t.recorded_ms,i.ordinal_no,i.listing_id,i.source_inquiry_id,i.checked_listing_version,i.occurred_ms,
                   i.time_basis,i.anomaly_reason,i.intention,i.concerns,NULL
            FROM customer_actual_viewing_trip t JOIN customer_actual_viewing_item i ON i.trip_id=t.trip_id
            WHERE t.trip_id=? AND t.owner_user_id=? AND t.broker_id=? AND t.buyer_id=? ORDER BY i.ordinal_no
            """:"""
            SELECT t.recorded_ms,i.ordinal_no,i.listing_id,0,i.verified_listing_version,i.occurred_ms,
                   i.time_basis,i.anomaly_reason,i.intention,i.concerns,i.business_count_eligible
            FROM customer_temporary_actual_viewing_trip t JOIN customer_temporary_actual_viewing_item i ON i.trip_id=t.trip_id
            WHERE t.trip_id=? AND t.owner_user_id=? AND t.broker_id=? AND t.temporary_buyer_ref=? ORDER BY i.ordinal_no
            """;
        Object buyer=formal?Long.valueOf(command.buyerRef()):command.buyerRef();
        var actual=jdbc.query(sql+suffix,(rs,i)->new OrdinaryRow(rs.getLong(1),rs.getLong(2),rs.getLong(3),rs.getLong(4),
                rs.getString(5),rs.getLong(6),rs.getString(7),rs.getString(8),rs.getString(9),rs.getString(10),rs.getObject(11,Boolean.class)),
                command.sourceTripId().toString(),actor,broker,buyer);
        if(actual.isEmpty()) throw denied();
        // 原行仍持锁；若有效时间已在当月更正，沿用修订值进入既有供审批来源校验。
        var effective=new ArrayList<OrdinaryRow>(actual.size());
        for(var old:actual) {
            var revised=jdbc.query("""
                    SELECT occurred_ms,time_basis,anomaly_reason,business_count_eligible FROM customer_viewing_effective_time
                    WHERE source_kind=? AND trip_id=? AND listing_id=?
                    """,(r,n)->new OrdinaryRow(old.recorded(),old.ordinal(),old.property(),old.inquiry(),old.version(),
                    r.getLong(1),r.getString(2),r.getString(3),old.intention(),old.concerns(),formal?null:r.getObject(4,Boolean.class)),
                    command.buyerKind().name(),command.sourceTripId().toString(),old.property());
            if(revised.size()>1)throw conflict();
            effective.add(revised.isEmpty()?old:revised.get(0));
        }
        actual=effective;
        if(actual.size()!=command.items().size()) throw conflict();
        var current=ViewingHistoryReviewProof.month(System.currentTimeMillis());
        for(int i=0;i<actual.size();i++) {
            var old=actual.get(i);var item=command.items().get(i);var newSource=checked.get(i);
            // 只移动原有逐套记录；旧月已封存、未知和异常不被重新包装成可计数。
            if(old.recorded()!=command.sourceRecordedMs() || old.ordinal()!=i+1 || old.property()!=newSource.listing()
                    || existing==null && !current.equals(ViewingHistoryReviewProof.month(old.occurred()))
                    || old.classification()==null || !List.of("ON_SALE_AT_CHECK","BEFORE_SIGNING_APPROVAL","SIGNING_APPROVAL_DAY").contains(old.classification())
                    || old.anomaly()!=null || (formal?old.inquiry()!=item.inquiryId():!Boolean.TRUE.equals(old.eligible())
                    || !Long.toString(newSource.version()).equals(old.version()))) throw conflict();
        }
        var basis=new OriginalLink(command.sourceTripId(),command.sourceRecordedMs(),hash("ordinary-trip",command.buyerKind().name(),
                command.sourceTripId(),actor,broker,command.buyerRef(),actual));
        if(existing!=null && !basis.equals(inCase.get(0))) throw conflict();
        if(existing==null && !jdbc.queryForList("SELECT 1 FROM customer_viewing_history_month_correction WHERE original_kind=? AND original_trip_id=?"+suffix,
                Integer.class,command.buyerKind().name(),command.sourceTripId().toString()).isEmpty()) throw conflict();
        return new Ordinary(basis,List.copyOf(actual));
    }

    private void requireNoOrdinaryDuplicate(Submit command,List<Source> checked,long actor) {
        // 原实看可能早于新历史入口：按原人员与同一类买方确切标识核物理行，不依赖可变经纪编号去判断是另一人。
        boolean formal=command.buyerKind()==BuyerKind.FORMAL;
        String sql=formal?"""
                SELECT 1 FROM customer_actual_viewing_trip t JOIN customer_actual_viewing_item i ON i.trip_id=t.trip_id
                LEFT JOIN customer_viewing_effective_time vt ON vt.source_kind='FORMAL' AND vt.trip_id=i.trip_id AND vt.listing_id=i.listing_id
                WHERE t.owner_user_id=? AND t.buyer_id=? AND i.listing_id=? AND (i.occurred_ms=? OR vt.occurred_ms=?) LIMIT 1
                """:"""
                SELECT 1 FROM customer_temporary_actual_viewing_trip t JOIN customer_temporary_actual_viewing_item i ON i.trip_id=t.trip_id
                LEFT JOIN customer_viewing_effective_time vt ON vt.source_kind='TEMPORARY' AND vt.trip_id=i.trip_id AND vt.listing_id=i.listing_id
                WHERE t.owner_user_id=? AND t.temporary_buyer_ref=? AND i.listing_id=? AND (i.occurred_ms=? OR vt.occurred_ms=?) LIMIT 1
                """;
        Object buyer=formal?Long.valueOf(command.buyerRef()):command.buyerRef();
        for(int i=0;i<checked.size();i++) if(!jdbc.queryForList(sql,Integer.class,actor,buyer,checked.get(i).listing(),command.items().get(i).occurredMs(),command.items().get(i).occurredMs()).isEmpty()) throw conflict();
    }

    private List<Source> resolveSources(Submit c,long actor,long broker,long company,boolean lock) {
        String suffix=lock?" FOR UPDATE":"";var result=new ArrayList<Source>();var listings=new HashSet<Long>();
        if(c.buyerKind()==BuyerKind.FORMAL) {
            long buyer=Long.parseLong(c.buyerRef());
            // 当前仍可办理，且可信原建档在发生前；不使用旧档、手填来源或当前门店回推历史。
            var profile=jdbc.query("""
                SELECT o.created_ms,o.initial_identity_revision,p.identity_revision,o.ingress_binding_sha256
                FROM customer_profile p JOIN customer_profile_original_store o ON o.profile_id=p.id
                WHERE p.id=? AND p.deleted=0 AND p.profile_type='CUSTOMER' AND p.owner_user_id=? AND p.broker_id=?
                  AND o.profile_type='CUSTOMER' AND o.company_id=? AND o.initial_owner_user_id=? AND o.initial_broker_id=?
                """+suffix,(r,n)->new Profile(r.getLong(1),r.getLong(2),r.getLong(3),r.getString(4)),buyer,actor,broker,company,actor,broker);
            if(profile.size()!=1 || profile.get(0).initialRevision()!=profile.get(0).currentRevision()) throw denied();
            for(var e:c.items()) {
                var rows=jdbc.query("""
                    SELECT q.listing_id,q.checked_listing_version,o.verified_at_epoch,o.receipt_digest,q.verification_generation
                    FROM customer_listing_inquiry q JOIN customer_inquiry_day_store_origin o ON o.inquiry_id=q.id
                    WHERE q.id=? AND q.customer_id=? AND q.deleted=0 AND q.validation_state='CONFIRMED' AND q.checked_at IS NOT NULL
                      AND q.owner_user_id=? AND q.broker_id=? AND o.actor_user_id=? AND o.broker_id=? AND o.company_id=?
                      AND q.listing_id=o.listing_id
                    """+suffix,(r,n)->new Inquiry(r.getLong(1),r.getString(2),r.getLong(3),r.getString(4),r.getLong(5)),
                        e.inquiryId(),buyer,actor,broker,actor,broker,company);
                if(rows.size()!=1 || rows.get(0).listing()<=0 || profile.get(0).created()>e.occurredMs()
                        || rows.get(0).verifiedSecond()>Math.floorDiv(e.occurredMs(),1000)) throw denied();
                var q=rows.get(0);var p=profile.get(0);long version;
                try { version=Long.parseLong(q.version()); }catch(RuntimeException malformed){ throw denied(); }
                var source=new Source(q.listing(),version,hash("formal-source",buyer,actor,broker,company,e.inquiryId(),q.listing(),
                        q.version(),q.verifiedSecond(),q.receipt(),q.generation(),p.created(),p.initialRevision(),p.currentRevision(),p.origin()));
                if(!listings.add(source.listing())) throw invalid();result.add(source);
            }
        } else {
            var verified=jdbc.queryForList("SELECT verified_ms FROM customer_temporary_buyer_owner WHERE buyer_ref=? AND owner_user_id=? AND broker_id=?"+suffix,
                    Long.class,c.buyerRef(),actor,broker);
            if(verified.size()!=1) throw denied();
            for(var e:c.items()) {
                if(verified.get(0)>e.occurredMs()) throw denied();
                if(!listings.add(e.listingId())) throw invalid();
                result.add(new Source(e.listingId(),e.listingVersion(),hash("temporary-source",c.buyerRef(),actor,broker,verified.get(0),e.listingId(),e.listingVersion())));
            }
        }
        return List.copyOf(result);
    }
    private record Profile(long created,long initialRevision,long currentRevision,String origin) { }
    private record Inquiry(long listing,String version,long verifiedSecond,String receipt,long generation) { }

    private CaseRow load(UUID id,boolean lock) {
        if(id==null) throw invalid();
        return jdbc.query("SELECT * FROM customer_viewing_history_case WHERE case_id=?"+(lock?" FOR UPDATE":""),
                (r,n)->new CaseRow(id,r.getLong("company_id"),r.getLong("broker_actor"),r.getLong("broker_id"),
                        BuyerKind.valueOf(r.getString("buyer_kind")),r.getString("buyer_ref"),r.getLong("recorded_ms"),
                        r.getLong("revision_no"),r.getString("record_state"),r.getObject("sealed_ms",Long.class)),id.toString())
                .stream().findFirst().orElseThrow(ViewingHistoryReviewService::denied);
    }
    private Revision revision(UUID id,long version) {
        return jdbc.query("SELECT material,digest FROM customer_viewing_history_revision WHERE case_id=? AND revision_no=?",
                (r,n)->new Revision(r.getString(2),decode(r.getString(1),Material.class)),id.toString(),version)
                .stream().findFirst().orElseThrow(ViewingHistoryReviewService::conflict);
    }
    private void guard(long actor) {
        jdbc.update("INSERT INTO customer_viewing_history_operator_guard(actor_id) VALUES(?) ON DUPLICATE KEY UPDATE actor_id=actor_id",actor);
        jdbc.queryForObject("SELECT actor_id FROM customer_viewing_history_operator_guard WHERE actor_id=? FOR UPDATE",Long.class,actor);
    }
    private View existingAction(long actor,String key,String exact) {
        var receipts=jdbc.query("SELECT command_digest,response FROM customer_viewing_history_action WHERE actor_id=? AND request_id=?",
                (r,n)->new Replay(r.getString(1),r.getString(2)),actor,key);
        if(receipts.isEmpty()) return null;
        var prior=receipts.get(0);if(!prior.hash().equals(exact)) throw conflict();return decode(prior.body(),View.class);
    }
    private void saveAction(long actor,String key,UUID id,String exact,View view) {
        jdbc.update("INSERT INTO customer_viewing_history_action(actor_id,request_id,case_id,command_digest,response) VALUES(?,?,?,?,?)",
                actor,key,id.toString(),exact,encode(view));
    }
    private Submit normalize(Submit raw) {
        if(raw==null || raw.buyerKind()==null || raw.buyerRef()==null || !Boolean.TRUE.equals(raw.actualConfirmed())
                || raw.expectedRevision()==null || raw.expectedRevision()<0 || raw.expectedRevision()>=KEEP || raw.items()==null
                || raw.items().isEmpty() || raw.items().size()>10) throw invalid();
        String key=requestKey(raw.requestId());String ref;
        try {
            if (raw.buyerKind()==BuyerKind.FORMAL) { long id=Long.parseLong(raw.buyerRef());if(id<=0) throw invalid();ref=Long.toString(id); }
            else ref=UUID.fromString(raw.buyerRef()).toString();
        } catch(IllegalArgumentException malformed){ throw invalid(); }
        if(!ref.equals(raw.buyerRef())) throw invalid();
        long now=System.currentTimeMillis();var cur=ViewingHistoryReviewProof.month(now);var items=new ArrayList<Entry>();
        YearMonth hist=null;
        for(var entry:raw.items()) {
            if(entry==null || entry.occurredMs()==null || entry.occurredMs()<=0 || entry.occurredMs()>=now) throw invalid();
            var m=ViewingHistoryReviewProof.month(entry.occurredMs());
            if(!m.isBefore(cur) || (hist!=null && !hist.equals(m))) throw invalid();hist=m;
            if(raw.buyerKind()==BuyerKind.FORMAL ? entry.inquiryId()==null || entry.inquiryId()<=0 || entry.listingId()!=null || entry.listingVersion()!=null
                    : entry.inquiryId()!=null || entry.listingId()==null || entry.listingId()<=0 || entry.listingVersion()==null || entry.listingVersion()<0) throw invalid();
            items.add(new Entry(entry.inquiryId(),entry.listingId(),entry.listingVersion(),entry.occurredMs(),optional(entry.intention(),240),optional(entry.concerns(),500)));
        }
        if((raw.sourceTripId()==null)!=(raw.sourceRecordedMs()==null) || raw.sourceRecordedMs()!=null && raw.sourceRecordedMs()<=0
                || raw.sourceTripId()!=null && items.stream().anyMatch(e->e.intention()!=null||e.concerns()!=null)) throw invalid();
        String reason=optional(raw.correctionReason(),500);
        if((raw.sourceTripId()==null)!=(reason==null)) throw invalid();
        return new Submit(key,raw.expectedRevision(),raw.buyerKind(),ref,true,List.copyOf(items),raw.sourceTripId(),raw.sourceRecordedMs(),reason);
    }
    private static String requestKey(String key) { if(key==null || !key.matches("[A-Za-z0-9_.:-]{1,80}")) throw invalid(); return key; }
    private static String optional(String text,int max) {
        if(text==null) return null; String value=text.strip();if(value.isEmpty() || value.length()>max) throw invalid();return value;
    }
    private String hash(Object... components) {return AuthzCanonicalHash.bodyHash(encode(components).getBytes(StandardCharsets.UTF_8));}
    private String encode(Object x) { try{return json.writeValueAsString(x);} catch(JsonProcessingException failure){throw new IllegalStateException(failure);} }
    private <T>T decode(String x,Class<T> t){try{return json.readValue(x,t);}catch(JsonProcessingException failure){throw new IllegalStateException(failure);} }
    private static long company() {Long c=AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);if(c==null||c<=0)throw denied();return c;}
    private static void own(CaseRow row,long actor,long broker,long company){if(row.actor()!=actor||row.broker()!=broker||row.company()!=company)throw denied();}
    private static void one(int changed){if(changed!=1)throw conflict();}
    private static AuthzException invalid(){return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
}
