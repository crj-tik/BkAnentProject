package com.bkanent.customer.service;

import com.bkanent.common.authz.*;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
@Profile(ViewingHistoryReviewProof.PROFILE)
@ConditionalOnProperty(prefix="customer.viewing-history.rehearsal",name={"enabled","anomaly-read-enabled"},havingValue="true")
public class ViewingAnomalyService {
    static final String ANOMALY="AFTER_SIGNING_APPROVAL_DAY_ANOMALY";
    private final JdbcTemplate jdbc;
    private final ViewingHistoryAuthorityClient auth;
    ViewingAnomalyService(JdbcTemplate jdbc,ViewingHistoryAuthorityClient auth) { this.jdbc=jdbc; this.auth=auth; }
    public record View(String classification,long occurredMs,String anomalyReason,boolean businessCountEligible) { }
    private record Source(long actor,long broker,long occurred,long recorded,String reason,String version,
                          String receipt,String ingress,String scope,String signedVersion) { }

    public View read(ViewingHistoryReviewService.BuyerKind kind,UUID trip,long listing) {
        AuthzRequestScope.requireOperation(ViewingHistoryReviewProof.ANOMALY_READ);
        Long company=AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
        if(kind==null || trip==null || listing<=0 || company==null || company<=0) throw denied();
        var first=source(kind,trip,listing,company);
        String material=kind+":"+trip+":"+listing+":"+company+":"+first.actor+":"+first.broker+":"+first.occurred+":"
                +first.recorded+":"+first.receipt+":"+first.ingress+":"+first.scope+":"+plain(first.version)+":"+plain(first.reason);
        var proof=auth.verify(new ViewingHistoryReviewProof.Target(ViewingHistoryReviewProof.Phase.READ_ANOMALY,first.actor,
                first.broker,trip,1,List.of(first.occurred),AuthzCanonicalHash.bodyHash(material.getBytes(StandardCharsets.US_ASCII)),kind.name(),listing));
        // 第二次读取不能借旧票返还换版或已消失条目；不持 Customer 锁调用 Auth。
        if(!first.equals(source(kind,trip,listing,company))) throw denied();
        auth.finish(proof);
        return new View(ANOMALY,first.occurred,first.reason,false);
    }

    private Source source(ViewingHistoryReviewService.BuyerKind kind,UUID trip,long listing,long company) {
        String sql=kind==ViewingHistoryReviewService.BuyerKind.FORMAL ? """
            SELECT o.actor_user_id,o.broker_id,o.occurred_claim_ms,o.recorded_ms,i.anomaly_reason,i.checked_listing_version,
                   o.request_digest,o.ingress_body_sha256,o.signed_scope_sha256,o.inquiry_listing_version
            FROM customer_formal_viewing_registration_origin o
            JOIN customer_actual_viewing_item i ON i.trip_id=o.trip_id AND i.listing_id=o.listing_id
            JOIN customer_actual_viewing_trip t ON t.trip_id=i.trip_id
            WHERE o.trip_id=? AND o.listing_id=? AND o.company_id=? AND i.time_basis=?
              AND o.actor_user_id=t.owner_user_id AND o.broker_id=t.broker_id
              AND o.profile_id_at_registration=t.buyer_id AND o.profile_identity_revision_at_registration>=0
              AND o.inquiry_id=i.source_inquiry_id
              AND o.recorded_ms=t.recorded_ms AND o.occurred_claim_ms=i.occurred_ms AND o.request_digest=t.request_hash
            """ : """
            SELECT o.actor_user_id,o.broker_id,o.occurred_ms,o.recorded_ms,i.anomaly_reason,i.verified_listing_version,
                   o.request_digest,o.ingress_body_sha256,o.signed_scope_sha256,o.listing_version
            FROM rehearsal_temporary_viewing_anomaly_origin o
            JOIN customer_temporary_actual_viewing_item i ON i.listing_id=o.listing_id
            JOIN customer_temporary_actual_viewing_trip t ON t.trip_id=i.trip_id
            WHERE o.trip_id=? AND i.trip_id=? AND o.listing_id=? AND o.company_id=? AND i.time_basis=? AND i.business_count_eligible=0
              AND o.actor_user_id=t.owner_user_id AND o.broker_id=t.broker_id
              AND o.recorded_ms=t.recorded_ms AND o.occurred_ms=i.occurred_ms
              AND o.listing_version=i.verified_listing_version AND o.request_digest=t.request_hash
            """;
        Object[] args=kind==ViewingHistoryReviewService.BuyerKind.FORMAL ? new Object[]{trip.toString(),listing,company,ANOMALY}
                : new Object[]{trip.toString(),trip.toString(),listing,company,ANOMALY};
        var rows=jdbc.query(sql,(r,i)->new Source(r.getLong(1),r.getLong(2),r.getLong(3),r.getLong(4),r.getString(5),r.getString(6),
                HexFormat.of().formatHex(r.getBytes(7)),r.getString(8),r.getString(9),r.getString(10)),args);
        if(rows.size()!=1) throw denied();
        var result=rows.get(0);
        if(result.actor<=0 || result.broker<=0 || result.occurred<=0 || result.recorded<result.occurred
                || result.reason==null || result.reason.isBlank() || result.version==null || result.version.isBlank()
                // 原版本按确切字符串复核，不由库级字符排序规则把不同版本归一。
                || !result.version.equals(result.signedVersion)
                || !hex(result.receipt) || !hex(result.ingress) || !hex(result.scope)) throw denied();
        return result;
    }

    void freezeTemporary(String trip,String buyer,long actor,long broker,long listing,long version,long occurred,long recorded,byte[] fingerprint) {
        Long company=AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
        if(company==null || company<=0) return;
        final RequestBinding binding;
        try { binding=AuthzRequestScope.requireOriginalIngress().binding(); }
        catch(AuthzException e) { if(e.code()==AuthzErrorCode.PERMISSION_DENIED) return; throw e; }
        String path="/customers/temporary-buyers/"+buyer+"/actual-viewings";
        if(!"gateway".equals(binding.callerService()) || !ViewingHistoryReviewProof.APP.equals(binding.audience())
                || !"POST".equals(binding.method()) || !path.equals(binding.targetPath()) || !path.equals(binding.originalPath())
                || !binding.query().isEmpty()) return;
        jdbc.update("""
            INSERT INTO rehearsal_temporary_viewing_anomaly_origin(trip_id,listing_id,company_id,actor_user_id,broker_id,
                listing_version,occurred_ms,recorded_ms,request_digest,ingress_body_sha256,signed_scope_sha256)
            VALUES(?,?,?,?,?,?,?,?,?,?,?)
            """,trip,listing,company,actor,broker,version,occurred,recorded,fingerprint,binding.bodyHash(),
                AuthzCanonicalHash.signedResponseHash(AuthzRequestScope.requireCurrent()));
    }
    private static boolean hex(String x) { return x!=null && x.matches("[0-9a-f]{64}"); }
    private static String plain(String x) { return Base64.getEncoder().encodeToString(x.getBytes(StandardCharsets.UTF_8)); }
    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
}
