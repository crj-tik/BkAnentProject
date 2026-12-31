package com.bkanent.customer.rpc;

import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.rag.ListingViewingAppointmentRequest;
import com.bkanent.common.rag.ListingViewingAppointmentEligibilityRequest;
import com.bkanent.common.rag.RagAuthEnvelope;
import com.bkanent.common.rag.RagCanonicalHash;
import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.bkanent.common.rpc.ListingViewingAppointmentRpcService;
import com.bkanent.common.rpc.ListingViewingAppointmentSource;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.List;

@DubboService(serialization = "fastjson2ctor", preferSerialization = "fastjson2ctor")
public class ListingViewingAppointmentRpcServiceImpl implements ListingViewingAppointmentRpcService {
    private final CustomerRpcIdentity identity;
    private com.bkanent.customer.service.CustomerHrCaseBusinessFence caseFence;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindHrCaseFence(com.bkanent.customer.service.CustomerHrCaseBusinessFence fence) { this.caseFence=fence; }

    private final JdbcTemplate jdbc;

    public ListingViewingAppointmentRpcServiceImpl(CustomerRpcIdentity identity, JdbcTemplate jdbc) {
        this.identity = identity;
        this.jdbc = jdbc;
    }

    @Override
    public ListingViewingAppointmentSource confirmSource(ListingViewingAppointmentRequest request, RagAuthEnvelope envelope,
                                                         AuthzResponse authorization) {
        if (request == null) throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        String hash = RagCanonicalHash.requestHash(request);
        var caller = identity.verifyListingCommandCaller(request.requestId(), hash, request.authorizationEvidenceHash(),
                ListingViewingAppointmentRequest.OPERATION, ListingViewingAppointmentRequest.CUSTOMER_OPERATION, envelope, authorization);
        long buyer=requireFormal(caller,request.listingId(),request.inquiryId(),false);
        if (Instant.now().getEpochSecond() >= envelope.expiresAtEpochSecond()) {
            throw new RagException(RagErrorCode.AUTHENTICATION_EXPIRED);
        }
        return new ListingViewingAppointmentSource(ListingViewingAppointmentRequest.VERSION, request.requestId(), hash,
                envelope.expiresAtEpochSecond(), buyer);
    }

    long requireFormal(CustomerRpcIdentity.VerifiedProfileCaller caller,long listing,long inquiry,boolean open){
        if (caller.brokerId() == null || caller.brokerId() <= 0) throw new RagException(RagErrorCode.FORBIDDEN);
        List<Long> buyers;
        try {
            // 全客户读不替代本人经办；V3 仅可选择原列表中仍开放的问询。
            buyers = jdbc.queryForList("""
                    SELECT p.id FROM customer_profile p JOIN customer_listing_inquiry i ON i.customer_id=p.id
                    WHERE i.id=? AND i.listing_id=? AND i.deleted=0 AND i.validation_state='CONFIRMED'
                      AND i.checked_at IS NOT NULL AND TRIM(i.checked_listing_version)<>''
                      AND (i.owner_user_id=? OR (i.owner_user_id IS NULL AND i.broker_id=?))
                      AND p.profile_type='CUSTOMER' AND p.deleted=0
                      AND (p.owner_user_id=? OR (p.owner_user_id IS NULL AND p.broker_id=?))
                    """+(open?" AND i.status IN ('OPEN','FOLLOWING') AND i.owner_user_id=p.owner_user_id AND i.broker_id=p.broker_id":""), Long.class, inquiry, listing, caller.actorUserId(), caller.brokerId(),
                    caller.actorUserId(), caller.brokerId());
        } catch (RuntimeException unavailable) {
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        if (buyers.size() != 1 || buyers.get(0) <= 0) throw new RagException(RagErrorCode.FORBIDDEN);
        if (caseFence!=null) {
            try { caseFence.profile(buyers.get(0),caller.actorUserId(),caller.brokerId()); caseFence.inquiry(inquiry,caller.actorUserId(),caller.brokerId()); }
            catch (com.bkanent.common.authz.AuthzException pending) { throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE); }
        }
        return buyers.get(0);
    }

    @Override
    public Eligibility confirmEligibility(ListingViewingAppointmentEligibilityRequest request,RagAuthEnvelope envelope,
                                          AuthzResponse authorization) {
        if (request==null) throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        var hash=RagCanonicalHash.requestHash(request);
        var caller=identity.verifyListingCommandCaller(request.requestId(),hash,request.authorizationEvidenceHash(),
                ListingViewingAppointmentRequest.OPERATION,ListingViewingAppointmentRequest.CUSTOMER_OPERATION,envelope,authorization);
        if (caller.brokerId()==null || caller.brokerId()<=0 || !com.bkanent.common.authz.AuthzOperationPolicy.allows(
                ListingViewingAppointmentEligibilityRequest.APPOINTMENT_READ,authorization.context().allowedOperations(),
                authorization.snapshot().permissions())) throw new RagException(RagErrorCode.FORBIDDEN);
        final Integer matches;
        try {
            // 只证仍开放的本人正式咨询。已确认的是历史核验，不在此决定 Listing 现版。
            matches=jdbc.queryForObject("""
                    SELECT COUNT(*) FROM customer_listing_inquiry i JOIN customer_profile p ON p.id=i.customer_id
                    WHERE i.id=? AND i.listing_id=? AND i.deleted=0 AND i.status IN ('OPEN','FOLLOWING')
                        AND i.validation_state='CONFIRMED' AND i.checked_at IS NOT NULL AND TRIM(i.checked_listing_version)<>''
                        AND i.owner_user_id=? AND i.broker_id=? AND p.owner_user_id=i.owner_user_id AND p.broker_id=i.broker_id
                        AND p.profile_type='CUSTOMER' AND p.deleted=0
                    """,Integer.class,request.inquiryId(),request.listingId(),caller.actorUserId(),caller.brokerId());
        } catch (org.springframework.dao.DataAccessException unavailable) {
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        if (!Integer.valueOf(1).equals(matches)) throw new RagException(RagErrorCode.FORBIDDEN);
        if (caseFence!=null) try { caseFence.inquiry(request.inquiryId(),caller.actorUserId(),caller.brokerId()); }
            catch (com.bkanent.common.authz.AuthzException pending) { throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE); }
        if (Instant.now().getEpochSecond()>=envelope.expiresAtEpochSecond()) throw new RagException(RagErrorCode.AUTHENTICATION_EXPIRED);
        return new Eligibility(ListingViewingAppointmentEligibilityRequest.VERSION,request.requestId(),hash,envelope.expiresAtEpochSecond());
    }
}
