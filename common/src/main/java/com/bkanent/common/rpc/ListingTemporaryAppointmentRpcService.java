package com.bkanent.common.rpc;

import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.rag.ListingTemporaryAppointmentRequest;
import com.bkanent.common.rag.RagAuthEnvelope;
import com.bkanent.common.rag.RagException;

public interface ListingTemporaryAppointmentRpcService {
    Proof confirmSource(ListingTemporaryAppointmentRequest request, RagAuthEnvelope envelope,
                        AuthzResponse authorization) throws RagException;

    record Proof(int contractVersion, String requestId, String requestHash, long expiresAtEpochSecond)
            implements java.io.Serializable {}
}
