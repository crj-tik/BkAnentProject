package com.bkanent.common.rpc;

import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.rag.ListingActualViewingCheckRequest;
import com.bkanent.common.rag.RagAuthEnvelope;
import com.bkanent.common.rag.RagException;

import java.io.Serializable;

public interface ListingActualViewingRpcService {
    Result check(ListingActualViewingCheckRequest request, RagAuthEnvelope envelope, AuthzResponse authorization)
            throws RagException;

    enum Disposition { ON_SALE_AT_CHECK, BEFORE_SIGNING_APPROVAL, SIGNING_APPROVAL_DAY, AFTER_SIGNING_APPROVAL_DAY_ANOMALY, RELISTED_GAP_VIEWING }

    record Result(int contractVersion, String requestId, long listingId, long listingVersion, long occurredMs,
                  Disposition disposition) implements Serializable { }
}
