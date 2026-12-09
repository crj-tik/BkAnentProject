package com.bkanent.common.rpc;

import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.rag.ListingDirectActualViewingCheckRequest;
import com.bkanent.common.rag.RagAuthEnvelope;
import com.bkanent.common.rag.RagException;

public interface ListingDirectActualViewingRpcService {
    ListingActualViewingRpcService.Result check(ListingDirectActualViewingCheckRequest request, RagAuthEnvelope envelope,
                                                AuthzResponse authorization) throws RagException;
}
