package com.bkanent.customer.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.rpc.ListingActualViewingRpcService.Disposition;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** 当前经理异常专权：同一有效逐套真源，只投影异常事实，不返回客户档案或写操作。 */
@Service
@Profile("!viewing-history-rehearsal")
@ConditionalOnProperty(prefix="customer.viewing-history",name="enabled",havingValue="true")
public final class ViewingAnomalyLiveService {
    private static final String CLASSIFICATION="AFTER_SIGNING_APPROVAL_DAY_ANOMALY";
    private final JdbcTemplate jdbc;
    private final ViewingHistoryAuthorityClient auth;
    private final ObjectMapper json;
    ViewingAnomalyLiveService(JdbcTemplate jdbc,ViewingHistoryAuthorityClient auth,ObjectMapper json){
        this.jdbc=jdbc;this.auth=auth;this.json=json;
    }
    public record Summary(String kind,UUID tripId,String listingId,long occurredMs,String classification,
                          boolean businessCountEligible,UUID historyCaseId) {}
    public record Page(List<Summary> items,String nextBefore) {}
    public record Detail(String kind,UUID tripId,String listingId,long occurredMs,String classification,
                         boolean businessCountEligible,String anomalyReason,UUID historyCaseId) {}
    private record Source(String kind,String trip,long listing,long occurred,long company,long actor,long broker,
                          long recorded,long revision,String reason,String originalDigest,String bodyDigest,String scopeDigest,
                          String historyId,String material,int ordinal,String originalTrip,String sealedDigest) {
        Summary summary(){return new Summary(kind,UUID.fromString(trip),Long.toString(listing),occurred,CLASSIFICATION,false,
            historyId==null?null:UUID.fromString(historyId));}
        String cursor(){return occurred+"~"+kind+"~"+trip+"~"+listing;}
    }
    // 原登记和有效时间修订始终同一原房、同一买方；进入跨月流程后只接受已封存投影。
    private static final String FACTS="""
      SELECT 'FORMAL' kind,t.trip_id trip_id,i.listing_id listing_id,COALESCE(e.occurred_ms,i.occurred_ms) occurred_ms,
        o.company_id company_id,o.actor_user_id actor_id,o.broker_id broker_id, t.recorded_ms recorded_ms,
        COALESCE(e.time_version,0) revision_no,COALESCE(e.anomaly_reason,i.anomaly_reason) reason,
        o.request_digest request_digest,o.ingress_body_sha256 body_digest,o.signed_scope_sha256 scope_digest,
        NULL history_id,NULL material,0 ordinal_no,
        NULL original_trip,NULL sealed_digest
      FROM customer_formal_viewing_registration_origin o
      JOIN customer_actual_viewing_item i ON i.trip_id=o.trip_id AND i.listing_id=o.listing_id
      JOIN customer_actual_viewing_trip t ON t.trip_id=i.trip_id
      LEFT JOIN customer_viewing_effective_time e ON e.source_kind='FORMAL' AND e.trip_id=i.trip_id AND e.listing_id=i.listing_id
      WHERE o.actor_user_id=t.owner_user_id AND o.broker_id=t.broker_id AND o.recorded_ms=t.recorded_ms
        AND o.profile_id_at_registration=t.buyer_id AND o.profile_identity_revision_at_registration>=0
        AND o.inquiry_id=i.source_inquiry_id AND o.inquiry_listing_version=i.checked_listing_version
        AND o.occurred_claim_ms=i.occurred_ms AND o.occurred_claim_ms<=o.recorded_ms AND o.request_digest=t.request_hash
        AND COALESCE(e.time_basis,i.time_basis)='AFTER_SIGNING_APPROVAL_DAY_ANOMALY'
        AND (e.time_version IS NULL OR e.business_count_eligible=0)
        AND NOT EXISTS(SELECT 1 FROM customer_viewing_history_month_correction m WHERE m.original_kind='FORMAL' AND m.original_trip_id=t.trip_id)
      UNION ALL
      SELECT 'TEMPORARY',t.trip_id,i.listing_id,COALESCE(e.occurred_ms,i.occurred_ms),
        o.company_id,o.actor_user_id,o.broker_id,t.recorded_ms,COALESCE(e.time_version,0),COALESCE(e.anomaly_reason,i.anomaly_reason),
        o.request_digest,o.ingress_body_sha256,o.signed_scope_sha256,NULL,NULL,0,NULL,NULL
      FROM customer_temporary_viewing_registration_origin o
      JOIN customer_temporary_actual_viewing_item i ON i.trip_id=o.trip_id AND i.listing_id=o.listing_id
      JOIN customer_temporary_actual_viewing_trip t ON t.trip_id=i.trip_id
      LEFT JOIN customer_viewing_effective_time e ON e.source_kind='TEMPORARY' AND e.trip_id=i.trip_id AND e.listing_id=i.listing_id
      WHERE o.actor_user_id=t.owner_user_id AND o.broker_id=t.broker_id AND o.recorded_ms=t.recorded_ms
        AND o.temporary_buyer_ref=t.temporary_buyer_ref AND o.listing_version=i.verified_listing_version
        AND o.occurred_ms=i.occurred_ms AND o.occurred_ms<=o.recorded_ms AND o.request_digest=t.request_hash
        AND COALESCE(e.time_basis,i.time_basis)='AFTER_SIGNING_APPROVAL_DAY_ANOMALY'
        AND COALESCE(e.business_count_eligible,i.business_count_eligible)=0
        AND NOT EXISTS(SELECT 1 FROM customer_viewing_history_month_correction m WHERE m.original_kind='TEMPORARY' AND m.original_trip_id=t.trip_id)
      UNION ALL
      SELECT c.buyer_kind,COALESCE(m.original_trip_id,c.case_id),s.listing_id,s.occurred_ms,
        c.company_id,c.broker_actor,c.broker_id,c.recorded_ms,c.revision_no,NULL,NULL,NULL,NULL,
        c.case_id,r.material,s.ordinal_no,m.original_trip_id,r.digest
      FROM customer_viewing_history_case c
      JOIN customer_viewing_history_revision r ON r.case_id=c.case_id AND r.revision_no=c.revision_no
      JOIN customer_viewing_history_sealed_item s ON s.case_id=c.case_id AND s.revision_no=c.revision_no
      JOIN customer_viewing_history_decision d ON d.case_id=c.case_id AND d.revision_no=c.revision_no
      LEFT JOIN customer_viewing_history_month_correction m ON m.case_id=c.case_id
      WHERE c.record_state='SEALED' AND c.sealed_ms=d.decided_ms AND d.verdict='APPROVE'
        AND s.company_id=c.company_id AND s.business_month=r.business_month
        AND s.counted_day_class='AFTER_SIGNING_APPROVAL_DAY_ANOMALY'
        AND (m.case_id IS NULL OR (m.original_kind=c.buyer_kind AND m.original_recorded_ms=c.recorded_ms))
      """;

    public Page list(String before,int limit){
        AuthzRequestScope.requireOperation(ViewingHistoryReviewProof.ANOMALY_READ);
        long company=company();
        if(limit<1||limit>20||before==null)throw invalid();
        var proof=auth.verify(ViewingHistoryReviewProof.Target.anomalyQueue());
        var members=proof.receipt().managerBrokers();
        if(members.isEmpty()){auth.finish(proof);return new Page(List.of(),null);}
        var args=new ArrayList<Object>();args.add(company);
        var membersSql=new ArrayList<String>();
        for(var m:members){membersSql.add("(actor_id=? AND broker_id=?)");args.add(m.actor());args.add(m.brokerId());}
        String boundary="";
        if(!before.isEmpty()){
            if(!before.matches("[1-9][0-9]{0,18}~(?:FORMAL|TEMPORARY)~[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}~[1-9][0-9]{0,18}"))throw invalid();
            var p=before.split("~");
            long time,id;try{time=Long.parseLong(p[0]);id=Long.parseLong(p[3]);}catch(NumberFormatException invalid){throw invalid();}
            boundary=" AND (occurred_ms<? OR (occurred_ms=? AND (kind<? OR (kind=? AND (trip_id<? OR (trip_id=? AND listing_id<?))))))";
            Collections.addAll(args,time,time,p[1],p[1],p[2],p[2],id);
        }
        args.add(limit+1);
        var rows=jdbc.query("SELECT * FROM ("+FACTS+") facts WHERE company_id=? AND ("+String.join(" OR ",membersSql)+")"+boundary
            +" ORDER BY occurred_ms DESC,kind DESC,trip_id DESC,listing_id DESC LIMIT ?",this::map,args.toArray());
        var result=new ArrayList<Summary>();
        for(var s:rows.subList(0,Math.min(limit,rows.size()))){validate(s);result.add(s.summary());}
        auth.finish(proof);
        return new Page(List.copyOf(result),rows.size()>limit?rows.get(limit-1).cursor():null);
    }

    public Detail read(ViewingHistoryReviewService.BuyerKind kind,UUID trip,long listing){
        AuthzRequestScope.requireOperation(ViewingHistoryReviewProof.ANOMALY_READ);
        long company=company();
        if(kind==null||trip==null||listing<=0)throw denied();
        var first=source(kind,trip,listing,company);
        String reason=validate(first);
        String bound=hash(first);
        // 权限与原记录实际签名再核；无论历史归属还是当前经纪人其他档案均不自动授权。
        var proof=auth.verify(new ViewingHistoryReviewProof.Target(ViewingHistoryReviewProof.Phase.READ_ANOMALY,
                first.actor(),first.broker(),trip,1,List.of(first.occurred()),bound,kind.name(),listing));
        var second=source(kind,trip,listing,company);
        if(!first.equals(second)||!reason.equals(validate(second)))throw denied();
        auth.finish(proof);
        var v=first.summary();
        return new Detail(v.kind(),v.tripId(),v.listingId(),v.occurredMs(),v.classification(),false,reason,v.historyCaseId());
    }

    private Source source(ViewingHistoryReviewService.BuyerKind kind,UUID trip,long listing,long company){
        var rows=jdbc.query("SELECT * FROM ("+FACTS+") facts WHERE company_id=? AND kind=? AND trip_id=? AND listing_id=?",
                this::map,company,kind.name(),trip.toString(),listing);
        if(rows.size()!=1)throw denied();return rows.get(0);
    }
    private Source map(java.sql.ResultSet r,int n)throws java.sql.SQLException{
        byte[] digest=r.getBytes("request_digest");
        return new Source(r.getString("kind"),r.getString("trip_id"),r.getLong("listing_id"),r.getLong("occurred_ms"),
                r.getLong("company_id"),r.getLong("actor_id"),r.getLong("broker_id"),r.getLong("recorded_ms"),r.getLong("revision_no"),
                r.getString("reason"),digest==null?null:HexFormat.of().formatHex(digest),r.getString("body_digest"),r.getString("scope_digest"),
                r.getString("history_id"),r.getString("material"),r.getInt("ordinal_no"),r.getString("original_trip"),r.getString("sealed_digest"));
    }
    private String validate(Source s){
        if(s.actor()<1||s.broker()<1||s.company()<1||s.listing()<1||s.occurred()<1||s.recorded()<1||s.revision()<0||s.occurred()>System.currentTimeMillis())throw denied();
        if(s.historyId()==null){
            if(!hex(s.originalDigest())||!hex(s.bodyDigest())||!hex(s.scopeDigest())||!reason(s.reason()))throw denied();
            return s.reason();
        }
        try{
            var m=json.readValue(s.material(),ViewingHistoryReviewService.Material.class);
            if(s.revision()<1||s.ordinal()<1||s.ordinal()>m.items().size()||!hex(s.sealedDigest())
                || !s.sealedDigest().equals(AuthzCanonicalHash.bodyHash(json.writeValueAsBytes(new Object[]{"material",UUID.fromString(s.historyId()),s.revision(),m}))))
                throw denied();
            if(s.originalTrip()==null ? m.origin()!=null : m.origin()==null||!s.originalTrip().equals(m.origin().trip().toString())
                    ||s.recorded()!=m.origin().recordedMs())throw denied();
            var i=m.items().get(s.ordinal()-1);
            if(i.listing()!=s.listing()||i.occurred()!=s.occurred()||!CLASSIFICATION.equals(i.timeBasis())||i.eligible()
                    ||i.listingReceipt()==null||i.listingReceipt().listingId()!=s.listing()||i.listingReceipt().occurredMs()!=s.occurred()
                    ||i.listingReceipt().disposition()!=Disposition.AFTER_SIGNING_APPROVAL_DAY_ANOMALY||!reason(i.anomalyReason()))throw denied();
            return i.anomalyReason();
        }catch(AuthzException e){throw e;}catch(Exception invalid){throw denied();}
    }
    private String hash(Source s){
        try{return AuthzCanonicalHash.bodyHash(json.writeValueAsBytes(s));}catch(Exception e){throw denied();}
    }
    private static boolean reason(String r){return r!=null&&!r.isBlank()&&r.length()<=1000;}
    private static boolean hex(String s){return s!=null&&s.matches("[a-f0-9]{64}");}
    private static long company(){Long c=AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);if(c==null||c<1)throw denied();return c;}
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    private static AuthzException invalid(){return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);}
}
