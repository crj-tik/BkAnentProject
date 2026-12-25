package com.bkanent.customer.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.rpc.ListingInquiryVerifyResponse;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Objects;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@ConditionalOnProperty(prefix="customer.inquiry-verification-v1", name="enabled", havingValue="true")
public class CustomerInquiryOwnerVerification {
    private final JdbcTemplate jdbc;
    private final ListingInquiryVerifyClient listing;
    private final TransactionTemplate tx;
    private CustomerHrCaseBusinessFence caseFence;
    private BuyerProjectAttributionStore buyerProjects;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindBuyerProjects(BuyerProjectAttributionStore actual){this.buyerProjects=actual;}
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindHrCaseFence(CustomerHrCaseBusinessFence fence){this.caseFence=fence;}

    public CustomerInquiryOwnerVerification(JdbcTemplate jdbc, ListingInquiryVerifyClient listing,
                                            PlatformTransactionManager transactions) {
        this.jdbc=jdbc;
        this.listing=listing;
        this.tx=new TransactionTemplate(transactions);
    }

    public Eligibility eligibility(long id) {
        var actor=actor(id,"GET");
        var row=own(id,actor,null);
        requireOrigin(row,actor);
        var verified=verify(row.listingId());
        if (!row.equals(own(id,actor,null)) || !actor.equals(actor(id,"GET"))) throw conflict();
        requireOrigin(row,actor);
        return new Eligibility(Long.toString(id),Long.toString(row.generation()),row.version(),verified.listingVersion());
    }

    public Receipt confirm(long id,Command command) {
        if (command==null || !valid(command.requestId(),96) || !valid(command.expectedGeneration(),19)
                || !valid(command.expectedCheckedListingVersion(),255) || !valid(command.expectedListingVersion(),255)) {
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }
        var actor=actor(id,"POST");
        var prior=own(id,actor,null);
        var replay=receipt(id,actor,command.requestId());
        if (replay!=null) return replay;
        requireOrigin(prior,actor);
        if (!Long.toString(prior.generation()).equals(command.expectedGeneration())
                || !prior.version().equals(command.expectedCheckedListingVersion())) throw conflict();
        var verified=verify(prior.listingId());
        if (!verified.listingVersion().equals(command.expectedListingVersion())) throw conflict();
        return Objects.requireNonNull(tx.execute(ignored->{
            // 房源取证在锁外做；锁顺序仍为客户、咨询，锁内重验业务快照和当前授权。
            var current=own(id,actor,prior.customerId());
            if (!actor.equals(actor(id,"POST"))) throw denied();
            var existing=receipt(id,actor,command.requestId());
            if (existing!=null) return existing;
            if(caseFence!=null)caseFence.requireInquiryWrite(id,actor.user(),actor.broker());
            if (!prior.equals(current) || current.generation()==Long.MAX_VALUE) throw conflict();
            requireOrigin(current,actor);
            long now=Instant.now().toEpochMilli(), next=current.generation()+1;
            if (jdbc.update("""
                    UPDATE customer_listing_inquiry SET validation_state='CONFIRMED',checked_listing_version=?,
                        checked_at=?,verification_generation=? WHERE id=? AND verification_generation=?
                        AND validation_state='NEEDS_RECHECK' AND status<>'CLOSED' AND deleted=0
                    """,verified.listingVersion(),Timestamp.from(Instant.ofEpochMilli(now)),next,id,current.generation())!=1) throw conflict();
            jdbc.update("""
                    INSERT INTO customer_inquiry_verification_receipt(inquiry_id,request_key,generation_before,generation_after,
                        company_id,actor_user_id,broker_id,listing_id,previous_version,confirmed_version,ingress_sha256,
                        scope_sha256,listing_request_id,confirmed_ms)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """,id,command.requestId(),current.generation(),next,actor.company(),actor.user(),actor.broker(),
                    current.listingId(),current.version(),verified.listingVersion(),actor.binding().bodyHash(),
                    actor.scopeHash(),verified.requestId(),now);
            if(buyerProjects!=null)buyerProjects.confirmEffective(id,current.customerId(),actor.user(),actor.broker(),verified);
            if (!actor.equals(actor(id,"POST"))) throw denied();
            return new Receipt(Long.toString(id),Long.toString(next),verified.listingVersion(),now);
        }));
    }

    private ListingInquiryVerifyResponse verify(long listingId) {
        var response=listing.verify(listingId);
        if (response==null || !ListingInquiryVerifyResponse.ACCESSIBLE.equals(response.result())
                || !Long.valueOf(listingId).equals(response.listingId()) || !"ON_SALE".equals(response.status())
                || !valid(response.listingVersion(),255)) throw conflict();
        return response;
    }

    private Row own(long id,Actor actor,Long lockedCustomer) {
        boolean lock=lockedCustomer!=null;
        if (lock && !customerOwned(lockedCustomer,actor,true)) throw denied();
        var row=jdbc.query("""
                SELECT customer_id,listing_id,status,validation_state,checked_listing_version,checked_at,verification_generation
                FROM customer_listing_inquiry WHERE id=? AND owner_user_id=? AND broker_id=? AND deleted=0
                """+(lock?" FOR UPDATE":""),(r,n)->new Row(id,r.getLong(1),r.getLong(2),r.getString(3),r.getString(4),
                r.getString(5),r.getTimestamp(6),r.getLong(7)),id,actor.user(),actor.broker())
                .stream().findFirst().orElseThrow(CustomerInquiryOwnerVerification::denied);
        if (lock ? !lockedCustomer.equals(row.customerId()) : !customerOwned(row.customerId(),actor,false)) throw denied();
        if(caseFence!=null)caseFence.inquiry(id,actor.user(),actor.broker());
        return row;
    }

    private boolean customerOwned(long id,Actor actor,boolean lock) {
        return jdbc.query("""
                SELECT id FROM customer_profile WHERE id=? AND owner_user_id=? AND broker_id=? AND deleted=0
                  AND profile_type='CUSTOMER'
                """+(lock?" FOR UPDATE":""),r->{ return r.next(); },id,actor.user(),actor.broker());
    }

    private void requireOrigin(Row row,Actor actor) {
        // 仅接有前向来源的待复查记录，旧无证记录不补造起点。
        if ("CLOSED".equals(row.status()) || !"NEEDS_RECHECK".equals(row.validation()) || row.version()==null
                || row.checkedAt()==null || !jdbc.query("""
                SELECT previous_version FROM customer_inquiry_verification_origin
                WHERE inquiry_id=? AND generation=? AND company_id=? AND actor_user_id=? AND responsible_broker_id=?
                    AND listing_id=? AND previous_checked_at=?
                """,r->r.next() && row.version().equals(r.getString(1)),row.id(),row.generation(),actor.company(),
                actor.user(),actor.broker(),row.listingId(),row.checkedAt())) throw conflict();
    }

    private Receipt receipt(long id,Actor actor,String key) {
        return jdbc.query("""
                SELECT ingress_sha256,generation_after,confirmed_version,confirmed_ms
                FROM customer_inquiry_verification_receipt WHERE inquiry_id=? AND actor_user_id=? AND company_id=?
                   AND broker_id=? AND request_key=?
                """,(r,n)->{
                    if (!actor.binding().bodyHash().equals(r.getString(1))) throw conflict();
                    return new Receipt(Long.toString(id),Long.toString(r.getLong(2)),r.getString(3),r.getLong(4));
                },id,actor.user(),actor.company(),actor.broker(),key).stream().findFirst().orElse(null);
    }

    private Actor actor(long id,String method) {
        var auth=AuthzRequestScope.requireCurrent();
        AuthzRequestScope.requireOperation("customer.inquiry.read.own");
        AuthzRequestScope.requireOperation("customer.inquiry.write.own");
        AuthzRequestScope.requireOperation("listing.read");
        var b=AuthzRequestScope.requireOriginalIngress().binding();
        Long company=AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
        if (company==null || company<=0 || !method.equals(b.method()) || !b.query().isEmpty()
                || !"gateway".equals(b.callerService()) || !"customer-service".equals(b.audience())
                || !("/customers/inquiries/"+id+"/verification/v1").equals(b.targetPath())) throw denied();
        return new Actor(AuthzRequestScope.actorId(),company,AuthzRequestScope.requireBrokerIdentity(),
                b,AuthzCanonicalHash.signedResponseHash(auth));
    }

    private static boolean valid(String value,int max) { return value!=null && !value.isBlank() && value.length()<=max; }
    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }
    private record Actor(long user,long company,long broker,RequestBinding binding,String scopeHash) {}
    private record Row(long id,long customerId,long listingId,String status,String validation,String version,
                       Timestamp checkedAt,long generation) {}
    public record Eligibility(String inquiryId,String expectedGeneration,String expectedCheckedListingVersion,
                              String expectedListingVersion) {}
    public record Command(String requestId,String expectedGeneration,String expectedCheckedListingVersion,
                          String expectedListingVersion) {}
    public record Receipt(String inquiryId,String verificationGeneration,String checkedListingVersion,long confirmedMs) {}
}
