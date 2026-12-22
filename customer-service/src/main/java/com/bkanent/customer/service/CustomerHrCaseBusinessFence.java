package com.bkanent.customer.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.nio.file.Path;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.UUID;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;

/** 业务本人鉴权之外只挡处于本案生效窗的本项数据，不增加任何权限。 */
public final class CustomerHrCaseBusinessFence {
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(CustomerHrCaseBusinessFence.class);
    private final JdbcTemplate jdbc;
    private final HrHandoffEffectiveVisibilityRpc marketing;
    private final Pin pin;
    private final String id;
    private final PrivateKey key;
    private final Clock clock;
    private final boolean coldVisibilityDiagnostic;
    private CustomerHrCaseAdmission admission;
    void bindAdmission(CustomerHrCaseAdmission source){this.admission=source;}
    CustomerHrCaseAdmission nativeAdmission(){return admission;}
    public void lockNativeAdmission(){if(admission!=null)admission.lockSignedActor();}
    public void checkProfileAdmission(){if(admission!=null)admission.allowProfile();}
    public void checkInquiryAdmission(long profile){if(admission!=null)admission.allowInquiry(profile);}
    CustomerHrCaseBusinessFence(JdbcTemplate jdbc,HrHandoffEffectiveVisibilityRpc marketing,Pin pin,String id,PrivateKey key,Clock clock) {
        this(jdbc,marketing,pin,id,key,clock,false);
    }
    CustomerHrCaseBusinessFence(JdbcTemplate jdbc,HrHandoffEffectiveVisibilityRpc marketing,Pin pin,String id,PrivateKey key,
            Clock clock,boolean coldVisibilityDiagnostic) {
        this.jdbc=jdbc; this.marketing=marketing; this.pin=pin; this.id=id; this.key=key; this.clock=clock;
        this.coldVisibilityDiagnostic=coldVisibilityDiagnostic;
    }
    public boolean profile(long resource,Long owner,Long broker) { return check("PROFILE",resource,owner,broker,false); }
    public boolean inquiry(long resource,Long owner,Long broker) { return check("INQUIRY",resource,owner,broker,false); }
    public boolean visibleProfile(long resource,Long owner,Long broker) { return visibleInList("PROFILE",resource,owner,broker); }
    public boolean visibleInquiry(long resource,Long owner,Long broker) { return visibleInList("INQUIRY",resource,owner,broker); }
    public void requireProfileWrite(long resource,Long owner,Long broker) { write("PROFILE",resource,owner,broker); }
    public void requireInquiryWrite(long resource,Long owner,Long broker) { write("INQUIRY",resource,owner,broker); }
    private boolean visibleInList(String kind,long resource,Long owner,Long broker) {
        try { check(kind,resource,owner,broker,true); return true; }
        catch (PendingResource fenced) { return false; }
    }
    private void write(String kind,long resource,Long owner,Long broker) {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()
                || org.springframework.transaction.support.TransactionSynchronizationManager.isCurrentTransactionReadOnly()) throw denied();
        releaseReservationIfSafe(kind,resource);
        check(kind,resource,owner,broker,false);
    }
    void releaseReservationIfSafe(String kind,long resource) {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()
                || org.springframework.transaction.support.TransactionSynchronizationManager.isCurrentTransactionReadOnly()) throw denied();
        var holds=jdbc.query("""
                SELECT h.case_ref,h.version_no,p.target_digest,p.receipt_id FROM customer_hr_case_reservation h
                JOIN customer_hr_case_prepared p ON p.case_ref=h.case_ref AND p.version_no=h.version_no
                WHERE h.resource_kind=? AND h.resource_id=? FOR UPDATE
                """,(r,n)->new Row(UUID.fromString(r.getString(1)),r.getLong(2),r.getString(3),r.getString(4),0,0),kind,resource);
        if (holds.isEmpty()) return;
        if (holds.size()!=1) throw denied();
        var held=holds.get(0);
        var q=HrHandoffEffectiveVisibilityRpc.Query.sign(HrHandoffEffectiveVisibilityRpc.Purpose.RELEASE_PREPARED,Domain.CUSTOMER,
                held.ref(),held.version(),held.target(),held.receipt(),clock.instant(),id,key);
        var signed=marketing.check(q);
        if (signed==null) throw denied();
        signed.verify(q,pin,clock.instant());
        if (jdbc.update("DELETE FROM customer_hr_case_reservation WHERE resource_kind=? AND resource_id=? AND case_ref=? AND version_no=?",
                kind,resource,held.ref().toString(),held.version())!=1) throw denied();
    }
    private static final class PendingResource extends RuntimeException { }
    private record Row(UUID ref,long version,String target,String receipt,long owner,long broker) { }
    private boolean check(String kind,long resource,Long observedOwner,Long observedBroker,boolean inList) {
        if (resource<=0) throw denied();
        try {
            final var rows=jdbc.query("""
                    SELECT f.case_ref,f.version_no,e.target_digest,e.receipt_id,f.next_owner,f.next_broker
                    FROM customer_hr_case_fence f JOIN customer_hr_case_effect e ON e.case_ref=f.case_ref AND e.version_no=f.version_no
                    WHERE f.resource_kind=? AND f.resource_id=? ORDER BY e.applied_seq DESC LIMIT 17
                    """,(r,n)->new Row(UUID.fromString(r.getString(1)),r.getLong(2),r.getString(3),r.getString(4),r.getLong(5),r.getLong(6)),kind,resource);
            if (rows.isEmpty()) return false;
            try {
                if (rows.size()>16 || observedOwner==null || observedBroker==null || observedOwner!=rows.get(0).owner() || observedBroker!=rows.get(0).broker()) throw denied();
                for (var row:rows) {
                var req=HrHandoffEffectiveVisibilityRpc.Query.sign(Domain.CUSTOMER,row.ref(),row.version(),row.target(),row.receipt(),clock.instant(),id,key);
                var proof=checkedVisibilityRpc(req);
                if (proof==null) throw denied();
                    proof.verify(req,pin,clock.instant());
                }
                return true;
            } catch (RuntimeException pending) {
                if (inList) throw new PendingResource();
                throw pending;
            }
        } catch (PendingResource|AuthzException invalid) { throw invalid; }
        catch (RuntimeException unavailable) { throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE); }
    }
    private HrHandoffEffectiveVisibilityRpc.Proof checkedVisibilityRpc(HrHandoffEffectiveVisibilityRpc.Query request) {
        try {
            return marketing.check(request);
        } catch (RuntimeException failed) {
            if(coldVisibilityDiagnostic) {
                // 仅隔离冷验收区分真实传输超时；不输出异常正文、身份、请求或凭据，也不改变拒绝。
                Throwable cause=failed;
                for(int i=0;i<8 && cause!=null;i++,cause=cause.getCause()) {
                    if(cause instanceof org.apache.dubbo.remoting.TimeoutException timeout) {
                        if(timeout.isClientSide())LOG.warn("HR_CUSTOMER_COLD_VISIBILITY_RPC_CHECK_TIMEOUT CLIENT_SEND");
                        else if(timeout.isServerSide())LOG.warn("HR_CUSTOMER_COLD_VISIBILITY_RPC_CHECK_TIMEOUT SERVER_RESPONSE");
                        break;
                    }
                }
            }
            throw failed;
        }
    }
    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }
}
@Configuration(proxyBeanMethods=false)
@Profile(HrHandoffIngress.PROFILE)
@ConditionalOnProperty(name={HrHandoffIngress.SWITCH,HrHandoffEffectiveVisibilityRpc.SWITCH},havingValue="true")
class CustomerHrCaseBusinessFenceConfiguration {
    private static final String P="handoff.hr-rehearsal.case-authority.";
    @DubboReference(group=HrHandoffEffectiveVisibilityRpc.GROUP,version=HrHandoffEffectiveVisibilityRpc.VERSION,retries=0,timeout=900,check=false)
    private HrHandoffEffectiveVisibilityRpc visibility;
    @Bean
    CustomerHrCaseBusinessFence customerHrCaseFence(JdbcTemplate jdbc,Environment env) {
        HandoffIsolatedAdminSupport.requireLoopback(env);
        var pin=new Pin(env.getRequiredProperty(P+"marketing.key-id"),ServiceIdentityCrypto.decodePublicKey(env.getRequiredProperty(P+"marketing.public-key")));
        var id=env.getRequiredProperty(P+"source-customer.key-id");
        var key=ServiceIdentityCrypto.loadPrivateKey(Path.of(env.getRequiredProperty(P+"source-customer.private-key-file")));
        var clock=Clock.systemUTC();
        var f=new CustomerHrCaseBusinessFence(jdbc,visibility,pin,id,key,clock,
                env.getProperty("handoff.hr-rehearsal.customer-cold-visibility-diagnostic",Boolean.class,false));
        if(env.getProperty(HrHandoffCustomerDomainRpc.SWITCH,Boolean.class,false))
            f.bindAdmission(new CustomerHrCaseAdmission(jdbc,env.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class),
                    visibility,pin,id,key,clock));
        return f;
    }
}
