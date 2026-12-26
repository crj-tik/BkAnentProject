package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.Target;
import com.bkanent.listing.model.ListingApplicationResponse;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** 首上架/再次上架申请的真实入站版本与原店；旧申请不能从挂牌人或当前店倒推。 */
@Component
@Profile(HrHandoffIngress.PROFILE)
@ConditionalOnProperty(name={HrHandoffIngress.SWITCH,"handoff.hr-rehearsal.listing-application-origin-enabled"},havingValue="true")
final class ListingHrApplicationOrigin {
    private final JdbcTemplate jdbc;
    private final long company;
    @org.springframework.beans.factory.annotation.Autowired
    ListingHrApplicationOrigin(JdbcTemplate jdbc,Environment env){
        this(jdbc,env.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class));
        HandoffIsolatedAdminSupport.requireLoopback(env);
    }
    ListingHrApplicationOrigin(JdbcTemplate jdbc,long company){
        this.jdbc=jdbc;this.company=company;if(company<1)throw denied();
    }
    void record(long listing,ListingApplicationResponse created,long actor,byte[] command){
        if(!TransactionSynchronizationManager.isActualTransactionActive()||TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                ||!TransactionSynchronizationManager.hasResource(Objects.requireNonNull(jdbc.getDataSource())))throw denied();
        var auth=AuthzRequestScope.requireCurrent();var scope=auth.context();
        Long store=scope.orgStoreId(),broker=scope.businessIdentities().get("BROKER");
        if(!Long.valueOf(company).equals(scope.companyId())||store==null||store<1||broker==null||broker<1||scope.departmentId()!=null
                ||!com.bkanent.common.authz.HrRolePolicyEvidence.permitsVerified(auth)||actor!=AuthzRequestScope.actorId())return;
        RequestBinding b;
        try{b=AuthzRequestScope.requireOriginalIngress().binding();}
        catch(AuthzException bad){if(bad.code()==AuthzErrorCode.PERMISSION_DENIED)return;throw bad;}
        var path="/listings/"+listing+"/listing-applications";
        if(!"gateway".equals(b.callerService())||!"listing-master-service".equals(b.audience())||!"POST".equals(b.method())
                ||!path.equals(b.originalPath())||!path.equals(b.targetPath())||!b.query().isEmpty())return;
        var rows=jdbc.query("""
             SELECT p.receipt_digest,a.owner_customer_id,a.title,a.address,a.layout,a.area,a.asking_price_yuan FROM listing_registration_store_origin p JOIN listing_application a
                ON a.listing_id=p.listing_id AND a.actor_user_id=p.actor_user_id AND a.submitted_owner_user_id=p.actor_user_id
                AND a.submitted_broker_id=p.broker_id AND a.submitted_company_id=p.company_id AND a.binding_recorded=TRUE
             WHERE a.application_id=? AND p.listing_id=? AND p.listing_version=0 AND p.verified_at_epoch>0 AND p.company_id=?
                AND p.store_org_id=? AND p.actor_user_id=? AND p.broker_id=? AND a.submitted_version=? AND a.status='PENDING' AND a.request_hash=?
             """,(r,n)->List.of(r.getString(1),facts(r,2)),created.applicationId(),listing,company,store,actor,broker,Long.parseLong(created.submittedVersion()),command);
        if(rows.size()!=1||!hex(rows.get(0).get(0))||Boolean.TRUE.equals(created.historyIncomparable()))return;
        if(jdbc.update("""
            INSERT INTO listing_hr_application_origin(application_id,listing_id,submitted_version,company_id,original_store,actor_user_id,
               broker_id,command_digest,ingress_digest,authority_digest,listing_origin,facts_digest)
            VALUES(?,?,?,?,?,?,?,?,?,?,?,?)
            """,created.applicationId(),listing,Long.parseLong(created.submittedVersion()),company,store,actor,broker,HexFormat.of().formatHex(command),
               b.bodyHash(),AuthzCanonicalHash.signedResponseHash(auth),rows.get(0).get(0),rows.get(0).get(1))!=1)throw denied();
    }
    String source(Target t,long listing,UUID application){
        if(t==null||t.source().company()!=company)throw denied();
        var rows=jdbc.query("""
            SELECT a.request_hash,a.type,a.submitted_version,a.delist_record_id,a.snapshot_version,a.owner_identity_revision,
                   a.status,o.command_digest,o.ingress_digest,o.authority_digest,o.listing_origin,r.review_id,r.request_hash,r.resulting_version,
                   a.owner_customer_id,a.title,a.address,a.layout,a.area,a.asking_price_yuan,o.facts_digest
            FROM listing_application a JOIN listing_hr_application_origin o ON o.application_id=a.application_id AND o.listing_id=a.listing_id
              AND o.submitted_version=a.submitted_version AND o.actor_user_id=a.actor_user_id AND o.actor_user_id=a.submitted_owner_user_id
              AND o.broker_id=a.submitted_broker_id AND o.company_id=a.submitted_company_id
            JOIN listing_registration_store_origin p ON p.listing_id=a.listing_id AND p.listing_version=0 AND p.verified_at_epoch>0
              AND p.company_id=o.company_id AND p.store_org_id=o.original_store AND p.actor_user_id=o.actor_user_id
              AND p.broker_id=o.broker_id AND p.receipt_digest=o.listing_origin
            JOIN listing_info l ON l.id=a.listing_id AND l.deleted=0 AND l.version=a.submitted_version AND l.status IN ('PENDING_REVIEW','OFFLINE')
              AND l.owner_user_id=o.actor_user_id AND l.broker_id=o.broker_id AND l.owner_customer_id=a.owner_customer_id
            LEFT JOIN listing_application_review r ON r.application_id=a.application_id AND r.listing_id=a.listing_id
             WHERE a.application_id=? AND a.listing_id=? AND a.actor_user_id=? AND o.company_id=? AND o.original_store=?
                AND a.binding_recorded=TRUE AND a.history_incomparable=FALSE AND
                 ((a.status='PENDING' AND r.review_id IS NULL) OR
                  (a.status='RETURNED' AND r.decision='RETURN' AND r.application_status='RETURNED' AND r.reviewer_user_id<>a.actor_user_id
                      AND r.reviewed_submitted_version=a.submitted_version AND r.resulting_version=l.version))
                AND NOT EXISTS(SELECT 1 FROM listing_application another WHERE another.listing_id=a.listing_id
                     AND another.application_id<>a.application_id AND another.submitted_version>=a.submitted_version)
            """,(r,n)->{
                var payload=r.getBytes(1);var reviewHash=r.getBytes(13);
                var args=new ArrayList<String>(List.of(application.toString(),Long.toString(listing)));
                if(payload==null||!Arrays.asList(r.getString(8),r.getString(9),r.getString(10),r.getString(11)).stream().allMatch(ListingHrApplicationOrigin::hex)
                        ||!HexFormat.of().formatHex(payload).equals(r.getString(8))||!facts(r,15).equals(r.getString(21))
                        ||"RETURNED".equals(r.getString(7))&&(reviewHash==null||reviewHash.length!=32))throw denied();
                for(int i=2;i<=14;i++)args.add(i==13?reviewHash==null?"-":HexFormat.of().formatHex(reviewHash):Objects.toString(r.getString(i),"-"));
                args.add(r.getString(21));
                return HrHandoffCompletionEvidence.digest("listing-hr-market-application:v1\n"+String.join("\n",args));
            },application.toString(),listing,t.source().outgoing(),company,t.originalStore());
        return rows.size()==1?rows.get(0):null;
    }
    private static String facts(java.sql.ResultSet r,int offset) throws java.sql.SQLException {
        // 原申请事实只产生摘要。金额用 SQL Decimal 规范值，不读取任何原图、证件或私人会话。
        var value=new StringBuilder();
        for(int i=0;i<6;i++){
            String s=i<4?r.getString(offset+i):r.getBigDecimal(offset+i).stripTrailingZeros().toPlainString();
            if(s==null)throw denied();
            value.append(s.length()).append(':').append(s);
        }
        return AuthzCanonicalHash.bodyHash(value.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
    private static boolean hex(String x){return x!=null&&x.matches("[0-9a-f]{64}");}
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
}
