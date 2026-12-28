package com.bkanent.common.rag;

import com.bkanent.common.authz.AuthorizationContext;
import com.bkanent.common.authz.AuthzFreshness;
import com.bkanent.common.listing.ListingMarketingCandidateCheckInput;

import java.io.Serializable;

public record RagContextAuthorizedMarketingCaseAlternativesRequest(int contractVersion, String requestId,
        ListingMarketingCandidateCheckInput input, AuthorizationContext authorizationContext, AuthzFreshness freshness) implements Serializable {
    public RagContextAuthorizedMarketingCaseAlternativesRequest {
        RagContract.version(contractVersion);
        RagContract.require(requestId != null && requestId.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}"), "requestId");
        RagContract.require(input != null && authorizationContext != null && freshness != null, "check");
    }
}
