package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.Target;
import com.bkanent.common.rag.ListingTemporaryAppointmentRequest;
import com.bkanent.common.rag.RagCanonicalHash;
import com.bkanent.common.rpc.ListingTemporaryAppointmentRpcService.Proof;
import java.time.Clock;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 仅真实临客登记时同事务锁定原作业店及 Customer 回执；旧预约、重放均不补证。 */
final class ListingHrTemporaryAppointmentOrigin {
    private final JdbcTemplate jdbc;
    private final long company;
    ListingHrTemporaryAppointmentOrigin(JdbcTemplate jdbc,long company){this.jdbc=jdbc;this.company=company;}
    void append(long listing,long version,UUID appointment,ListingTemporaryAppointmentService.Input request,Proof proof){append(listing,version,appointment,request,proof,null);}
    void append(long listing,long version,UUID appointment,ListingTemporaryAppointmentService.Input request,Proof proof,StudioBookingProvider.Verified grant){
        if(!TransactionSynchronizationManager.isActualTransactionActive()
                ||!TransactionSynchronizationManager.hasResource(Objects.requireNonNull(jdbc.getDataSource())))throw denied();
        var sealed=AuthzRequestScope.requireCurrent();var c=sealed.context();
        var store=c.orgStoreId();long actor=AuthzRequestScope.actorId(),broker=AuthzRequestScope.requireBrokerIdentity();
        if(!Long.valueOf(company).equals(c.companyId())||store==null||store<1||c.departmentId()!=null||!com.bkanent.common.authz.HrRolePolicyEvidence.permitsVerified(sealed))return;
        String ingressDigest;
        if(grant!=null){grant.live();ingressDigest=grant.d.issuerProof().ingressBodyHash();}
        else{final RequestBinding b;
        try{b=AuthzRequestScope.requireOriginalIngress().binding();}
        catch(AuthzException failed){if(failed.code()==AuthzErrorCode.PERMISSION_DENIED)return;throw failed;}
        var path="/listings/"+listing+"/temporary-viewing-appointments";
        if(!"gateway".equals(b.callerService())||!"listing-master-service".equals(b.audience())||!"POST".equals(b.method())
                ||!path.equals(b.originalPath())||!path.equals(b.targetPath())||!b.query().isEmpty())return;
            ingressDigest=b.bodyHash();}
        var original=jdbc.queryForList("""
                SELECT p.receipt_digest FROM listing_registration_store_origin p JOIN listing_info l ON l.id=p.listing_id
                  AND l.owner_user_id=p.actor_user_id AND l.broker_id=p.broker_id
                WHERE p.listing_id=? AND p.listing_version=0 AND p.verified_at_epoch>0 AND p.company_id=? AND p.store_org_id=?
                  AND p.actor_user_id=? AND p.broker_id=? AND l.version=? AND l.deleted=0
                """,String.class,listing,company,store,actor,broker,version);
        if(original.size()!=1||!hex(original.get(0)))return;
        String auth=AuthzCanonicalHash.signedResponseHash(sealed);
        var exact=new ListingTemporaryAppointmentRequest(1,proof.requestId(),request.requestId(),listing,version,
                request.temporaryBuyerRef().toString(),request.plannedAt().toEpochMilli(),auth);
        if(proof.contractVersion()!=1||!RagCanonicalHash.requestHash(exact).equals(proof.requestHash()))throw denied();
        if(jdbc.update("""
              INSERT INTO listing_hr_temporary_appointment_origin(appointment_id,listing_id,listing_version,company_id,original_store,
                     actor_user_id,broker_id,customer_request,customer_digest,authorization_digest,ingress_digest,listing_origin)
              VALUES(?,?,?,?,?,?,?,?,?,?,?,?)
              """,appointment.toString(),listing,version,company,store,actor,broker,proof.requestId(),proof.requestHash(),
                auth,ingressDigest,original.get(0))!=1)throw denied();
    }
    ListingHrAppointmentResponsibility.SourceFact source(Target t,long listing,UUID appointment,Clock clock){
        if(t.source().company()!=company)throw denied();
        var rows=jdbc.query("""
            SELECT a.actor_user_id,a.broker_id,a.listing_version,a.temporary_buyer_ref,a.request_id,a.request_hash,a.planned_ms,a.created_ms,
                   o.customer_request,o.customer_digest,o.authorization_digest,o.ingress_digest,o.listing_origin
              FROM listing_temporary_viewing_appointment a
              JOIN listing_hr_temporary_appointment_origin o ON o.appointment_id=a.appointment_id AND o.listing_id=a.listing_id
                   AND o.listing_version=a.listing_version AND o.actor_user_id=a.actor_user_id AND o.broker_id=a.broker_id
              JOIN listing_info l ON l.id=a.listing_id AND l.deleted=0 AND l.version=a.listing_version AND l.owner_user_id=a.actor_user_id AND l.broker_id=a.broker_id
              JOIN listing_registration_store_origin p ON p.listing_id=l.id AND p.company_id=o.company_id AND p.store_org_id=o.original_store
                   AND p.listing_version=0 AND p.actor_user_id=a.actor_user_id AND p.broker_id=a.broker_id
                   AND p.verified_at_epoch>0 AND p.receipt_digest=o.listing_origin
             WHERE a.appointment_id=? AND a.listing_id=? AND a.actor_user_id=? AND o.company_id=? AND o.original_store=?
               AND a.status='SCHEDULED' AND a.planned_ms>? AND a.planned_ms>a.created_ms
               AND NOT EXISTS(SELECT 1 FROM listing_viewing_appointment_cancellation c WHERE c.source_type='TEMPORARY' AND c.appointment_id=a.appointment_id)
               AND NOT EXISTS(SELECT 1 FROM listing_signing_appointment_cancellation c WHERE c.source_type='TEMPORARY' AND c.appointment_id=a.appointment_id)
            """,(r,n)->{
            var raw=r.getBytes(6);
            String expected=digest("temporary-appointment:v1\n"+listing+"\n"+r.getLong(3)+"\n"+r.getString(4)+"\n"+r.getLong(7));
            if(raw==null||!expected.equals(HexFormat.of().formatHex(raw)))throw denied();
            var request=new ListingTemporaryAppointmentRequest(1,r.getString(9),r.getString(5),listing,r.getLong(3),r.getString(4),r.getLong(7),r.getString(11));
            if(!RagCanonicalHash.requestHash(request).equals(r.getString(10))||!hex(r.getString(12))||!hex(r.getString(13)))throw denied();
            return new ListingHrAppointmentResponsibility.SourceFact(r.getLong(1),r.getLong(2),digest(appointment+"\n"+listing+"\n"+expected+"\n"
                    +r.getLong(1)+"\n"+r.getLong(2)+"\n"+r.getLong(8)+"\n"+r.getString(10)+"\n"+r.getString(12)+"\n"+r.getString(13)));
        },appointment.toString(),listing,t.source().outgoing(),company,t.originalStore(),clock.millis());
        if(rows.size()>1)throw denied();return rows.isEmpty()?null:rows.get(0);
    }
    private static boolean hex(String s){return s!=null&&s.matches("[0-9a-f]{64}");}
    private static String digest(String s){return HrHandoffCompletionEvidence.digest(s);}
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
}
