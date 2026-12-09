package com.bkanent.common.rpc;

import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.rag.ListingSigningIdentityRequest;
import com.bkanent.common.rag.RagAuthEnvelope;

/** Private Listing→Customer RPC; never takes or returns document data. */
public interface ListingSigningIdentityRpcService {
    ListingSigningIdentityReceipt precheck(ListingSigningIdentityRequest request, RagAuthEnvelope envelope, AuthzResponse authorization);
}
