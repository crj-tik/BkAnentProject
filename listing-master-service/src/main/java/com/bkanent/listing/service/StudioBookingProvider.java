package com.bkanent.listing.service;
import com.bkanent.common.authz.*;
import com.bkanent.common.authz.StudioScopedAction.*;
import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.*;
import com.bkanent.common.viewing.StudioBookingTarget;
import static com.bkanent.common.viewing.StudioBookingTarget.*;
import com.bkanent.listing.config.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.Instant;
import java.util.*;
import org.apache.dubbo.config.annotation.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;

/** 一次受限委托仅执行原正式或临客预约；工作台原直连路径和校验保持不变。 */
@DubboService(serialization="fastjson2ctor",preferSerialization="fastjson2ctor")
public class StudioBookingProvider implements StudioBookingRpc{
    private final ListingRagProperties peers;private final ListingAuthorizationProperties auth;private final boolean enabled;
    private final ListingViewingAppointmentService formal;private final ListingTemporaryAppointmentService temporary;
    private final ListingCommandReceiptService receipts;private final String kid;private final byte[] secret;
    @DubboReference(check=false,retries=0,timeout=3500,parameters={"serialization=fastjson2ctor"}) private StudioBookingCustomerRpc customers;
    public StudioBookingProvider(@Value("${listing.studio.v3.enabled:false}") boolean enabled,ListingRagProperties peers,ListingAuthorizationProperties auth,
            ListingViewingAppointmentService formal,ListingTemporaryAppointmentService temporary,ListingCommandReceiptService receipts,
            @Value("${listing.customer-verify.key-id:customer-verify-current}") String kid,@Value("${listing.customer-verify.signing-secret:}") String secret){
        this.enabled=enabled;this.peers=peers;this.auth=auth;this.formal=formal;this.temporary=temporary;this.receipts=receipts;
        this.kid=kid;this.secret=secret.getBytes(StandardCharsets.UTF_8);}
    public Result book(Command c,RagAuthEnvelope call,Delegation d){
        if(!enabled||!auth.isEnabled()||c==null||call==null||d==null||customers==null)throw denied();
        var t=StudioBookingTarget.parse(c.targetId(),c.version());t.require(c);var keys=auth.decodedAuthorityPublicKeys();
        d.verify(c,keys,Instant.now());var p=peers.getTrustedCallers().get(call.keyId());
        if(p==null||!AGENT.equals(p.getCallerService())||p.getSecret()==null||!HrRolePolicyEvidence.permitsBoundVerified(d.ingress(),d.bound().context(),d.bound().snapshot()))throw denied();
        byte[] key=p.getSecret().getBytes(StandardCharsets.UTF_8);String actor=d.ingress().context().actorId();
        verify(call,key,LISTING,AGENT,RagOperation.SUBMIT,c.requestId(),c.digest(),actor,d.issuerProof().issued(),d.deadline());
        try(var scope=AuthzRequestScope.verifyAndOpenForwarded(d.ingress(),AGENT,keys,Instant.now())){
            c.action().permissions().forEach(AuthzRequestScope::requireOperation);AuthzRequestScope.requireBrokerIdentity();
            AuthzRequestScope.requireOperation("listing.viewing.appointment.read.own");
            AuthzRequestScope.requireOperation(AuthzRequestScope.hasOperation("listing.read.all")?"listing.read.all":"listing.read");
            AuthzRequestScope.requireOperation(AuthzRequestScope.hasOperation("customer.read.all")?"customer.read.all":"customer.read");
            String cid=UUID.randomUUID().toString();long until=call.expiresAtEpochSecond();
            var req=sign(kid,secret,CUSTOMER,LISTING,RagOperation.READ,cid,t.askHash(c,cid),actor,until);
            var s=customers.confirm(c,req,d);
            if(s==null||s.proof()==null||!kid.equals(s.proof().keyId())||!s.originalRequestHash().matches("[0-9a-f]{64}")||
                    (t.formal()?s.buyerId()<=0:s.buyerId()!=0)||s.proof().expiresAtEpochSecond()!=until)throw denied();
            verify(s.proof(),secret,LISTING,CUSTOMER,RagOperation.READ,cid,t.replyHash(c,cid,s.originalRequestHash(),s.buyerId()),actor,req.issuedAtEpochSecond(),until);
            String expected=t.formal()?RagCanonicalHash.requestHash(new ListingViewingAppointmentRequest(1,cid,t.businessKey(c),t.listingId(),t.listingVersion(),Long.parseLong(t.subject()),t.plannedMs(),c.authHash())):
                RagCanonicalHash.requestHash(new ListingTemporaryAppointmentRequest(1,cid,t.businessKey(c),t.listingId(),t.listingVersion(),t.subject(),t.plannedMs(),c.authHash()));
            if(!expected.equals(s.originalRequestHash()))throw denied();
            var g=new Verified(c,t,d,s,keys,until,receipts);g.live();
            String id=t.formal()?formal.schedule(t.listingId(),new ListingViewingAppointmentService.Input(Long.valueOf(t.subject()),t.listingVersion(),t.plannedAt(),t.businessKey(c)),g).appointmentId():
                temporary.schedule(t.listingId(),new ListingTemporaryAppointmentService.Input(UUID.fromString(t.subject()),t.listingVersion(),t.plannedAt(),t.businessKey(c)),g).appointmentId();
            g.live();return new Result(id,sign(call.keyId(),key,AGENT,LISTING,RagOperation.SUBMIT,c.requestId(),hash("studio.viewing.book.result.v1",c.digest(),t.receiptId(id)),actor,until));
        }
    }
    static final class Verified{
        final Command c;final StudioBookingTarget t;final Delegation d;final StudioBookingCustomerRpc.Result s;
        private final Map<String,PublicKey> keys;private final long until;private final ListingCommandReceiptService receipts;
        private Verified(Command c,StudioBookingTarget t,Delegation d,StudioBookingCustomerRpc.Result s,Map<String,PublicKey> keys,long until,ListingCommandReceiptService receipts){
            this.c=c;this.t=t;this.d=d;this.s=s;this.keys=keys;this.until=until;this.receipts=receipts;}
        void live(){var now=Instant.now();d.verify(c,keys,now);t.require(c);if(now.getEpochSecond()>=until||!AuthzRequestScope.requireCurrent().equals(d.ingress()))throw denied();}
        ListingViewingAppointmentSource formal(){live();if(!t.formal())throw denied();return new ListingViewingAppointmentSource(1,s.proof().requestId(),s.originalRequestHash(),until,s.buyerId());}
        ListingTemporaryAppointmentRpcService.Proof temporary(){live();if(t.formal())throw denied();return new ListingTemporaryAppointmentRpcService.Proof(1,s.proof().requestId(),s.originalRequestHash(),until);}
        void receipt(String id,boolean replay){
            live();long who=AuthzRequestScope.actorId();String op="studio.viewing.booking",key=t.businessKey(c);
            byte[] witness=receipts.requestHash(List.of(c.workId(),c.runId(),c.sessionId(),t.id(),t.listingVersion(),who,d.ingress().context().companyId(),id));
            if(!replay)receipts.insertSameTransaction(who,op,key,witness,t.listingId(),"COMPLETED");
            else{var r=receipts.find(who,op,key).orElseThrow(StudioBookingTarget::denied);if(!Long.valueOf(t.listingId()).equals(r.listingId())||!"COMPLETED".equals(r.status())||!MessageDigest.isEqual(witness,r.requestHash()))throw denied();}
        }
        void recordDay(JdbcTemplate jdbc,String id){
            live();var origin=d.issuerProof();var day=origin.dayStore();if(!t.formal()||day==null)throw denied();
            var a=day.attributed();var b=day.current();var ctx=d.ingress().context();String key=t.businessKey(c);
            if(jdbc.update("""
                INSERT INTO listing_viewing_appointment_day_store_origin(appointment_id,listing_id,listing_version,inquiry_id,planned_ms,command_id,
                command_digest,customer_evidence_digest,business_date,company_id,actor_user_id,broker_id,attributed_membership_id,attributed_store_org_id,
                attributed_store_business_id,attributed_mapping_version,current_membership_id,current_store_org_id,current_store_business_id,
                current_mapping_version,operation_digest,ingress_body_hash,receipt_digest,verified_at_epoch)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,id,t.listingId(),t.listingVersion(),Long.valueOf(t.subject()),t.plannedMs(),key,t.commandHash(key),hash("studio.viewing.book.customer.evidence.v1",s.proof().requestHash(),s.proof().signature()),
                java.sql.Date.valueOf(day.day()),ctx.companyId(),AuthzRequestScope.actorId(),AuthzRequestScope.requireBrokerIdentity(),a.membership(),a.organization(),a.business(),a.mappingVersion(),
                b.membership(),b.organization(),b.business(),b.mappingVersion(),c.digest(),origin.ingressBodyHash(),AuthzCanonicalHash.bodyHash(origin.signature().getBytes(StandardCharsets.US_ASCII)),origin.issued())!=1)throw denied();
        }
    }
}
