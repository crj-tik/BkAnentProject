package com.bkanent.customer.rpc;

import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.rag.ListingViewingAppointmentRequest;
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
        if (caller.brokerId() == null || caller.brokerId() <= 0) throw new RagException(RagErrorCode.FORBIDDEN);
        List<Long> buyers;
        try {
            // Broad customer read cannot replace direct responsibility for both the current buyer and inquiry.
            buyers = jdbc.queryForList("""
                    SELECT p.id FROM customer_profile p JOIN customer_listing_inquiry i ON i.customer_id=p.id
                    WHERE i.id=? AND i.listing_id=? AND i.deleted=0 AND i.validation_state='CONFIRMED'
                      AND i.checked_at IS NOT NULL AND TRIM(i.checked_listing_version)<>''
                      AND (i.owner_user_id=? OR (i.owner_user_id IS NULL AND i.broker_id=?))
                      AND p.profile_type='CUSTOMER' AND p.deleted=0
                      AND (p.owner_user_id=? OR (p.owner_user_id IS NULL AND p.broker_id=?))
                    """, Long.class, request.inquiryId(), request.listingId(), caller.actorUserId(), caller.brokerId(),
                    caller.actorUserId(), caller.brokerId());
        } catch (RuntimeException unavailable) {
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        if (buyers.size() != 1 || buyers.get(0) <= 0) throw new RagException(RagErrorCode.FORBIDDEN);
        if (Instant.now().getEpochSecond() >= envelope.expiresAtEpochSecond()) {
            throw new RagException(RagErrorCode.AUTHENTICATION_EXPIRED);
        }
        return new ListingViewingAppointmentSource(ListingViewingAppointmentRequest.VERSION, request.requestId(), hash,
                envelope.expiresAtEpochSecond(), buyers.get(0));
    }
}
