package com.bkanent.common.rpc;

import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.rag.ListingViewingAppointmentRequest;
import com.bkanent.common.rag.ListingViewingAppointmentEligibilityRequest;
import com.bkanent.common.rag.RagAuthEnvelope;

public interface ListingViewingAppointmentRpcService {
    ListingViewingAppointmentSource confirmSource(ListingViewingAppointmentRequest request, RagAuthEnvelope envelope,
                                                  AuthzResponse authorization);

    /** 独立只读协议；旧服务不能成功退化成正式安排。 */
    default Eligibility confirmEligibility(ListingViewingAppointmentEligibilityRequest request,RagAuthEnvelope envelope,
                                           AuthzResponse authorization) {
        throw new com.bkanent.common.rag.RagException(com.bkanent.common.rag.RagErrorCode.DEPENDENCY_UNAVAILABLE);
    }

    record Eligibility(int contractVersion,String requestId,String requestHash,long expiresAtEpochSecond)
            implements java.io.Serializable { }
}
