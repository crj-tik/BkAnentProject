package com.bkanent.common.rpc;

import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.rag.ListingSigningIdentityRequest;
import com.bkanent.common.rag.ListingSigningBuyerRequest;
import com.bkanent.common.rag.RagException;
import com.bkanent.common.rag.RagAuthEnvelope;

/** Private Listing→Customer RPC; never takes or returns document data. */
public interface ListingSigningIdentityRpcService {
    ListingSigningIdentityReceipt precheck(ListingSigningIdentityRequest request, RagAuthEnvelope envelope, AuthzResponse authorization);

    /** 单侧协作核验不沿用旧双档案预检方法。 */
    ListingSigningBuyerReceipt checkOwnBuyer(ListingSigningBuyerRequest request, RagAuthEnvelope envelope,
                                            AuthzResponse authorization) throws RagException;
}
