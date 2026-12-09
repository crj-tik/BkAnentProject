package com.bkanent.common.rpc;

import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.rag.ListingViewingAppointmentRequest;
import com.bkanent.common.rag.RagAuthEnvelope;

public interface ListingViewingAppointmentRpcService {
    ListingViewingAppointmentSource confirmSource(ListingViewingAppointmentRequest request, RagAuthEnvelope envelope,
                                                  AuthzResponse authorization);
}
