package com.bkanent.customer.rpc;

import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.rag.ListingTemporaryAppointmentRequest;
import com.bkanent.common.rag.RagAuthEnvelope;
import com.bkanent.common.rag.RagCanonicalHash;
import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.bkanent.common.rpc.ListingTemporaryAppointmentRpcService;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;

@DubboService(serialization = "fastjson2ctor", preferSerialization = "fastjson2ctor")
public class ListingTemporaryAppointmentRpcServiceImpl implements ListingTemporaryAppointmentRpcService {
    private final CustomerRpcIdentity identity;
    private final JdbcTemplate jdbc;

    public ListingTemporaryAppointmentRpcServiceImpl(CustomerRpcIdentity identity, JdbcTemplate jdbc) {
        this.identity = identity;
        this.jdbc = jdbc;
    }

    @Override
    public Proof confirmSource(ListingTemporaryAppointmentRequest request, RagAuthEnvelope envelope,
                               AuthzResponse authorization) {
        if (request == null) throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        String hash = RagCanonicalHash.requestHash(request);
        var caller = identity.verifyListingCommandCaller(request.requestId(), hash, request.authorizationEvidenceHash(),
                ListingTemporaryAppointmentRequest.LISTING_OPERATION, ListingTemporaryAppointmentRequest.CUSTOMER_OPERATION,
                envelope, authorization);
        requireTemporary(caller,request.temporaryBuyerRef());
        if (Instant.now().getEpochSecond() >= envelope.expiresAtEpochSecond()) {
            throw new RagException(RagErrorCode.AUTHENTICATION_EXPIRED);
        }
        return new Proof(ListingTemporaryAppointmentRequest.VERSION, request.requestId(), hash, envelope.expiresAtEpochSecond());
    }
    void requireTemporary(CustomerRpcIdentity.VerifiedProfileCaller caller,String subject){
        if (caller.brokerId() == null || caller.brokerId() <= 0) throw new RagException(RagErrorCode.FORBIDDEN);
        try {
            if (jdbc.queryForList("""
                    SELECT buyer_ref FROM customer_temporary_buyer_owner
                    WHERE buyer_ref=? AND owner_user_id=? AND broker_id=? AND verified_ms>0
                    """, String.class, subject, caller.actorUserId(), caller.brokerId()).size() != 1) {
                throw new RagException(RagErrorCode.FORBIDDEN);
            }
        } catch (DataAccessException unavailable) {
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        }
    }
}
