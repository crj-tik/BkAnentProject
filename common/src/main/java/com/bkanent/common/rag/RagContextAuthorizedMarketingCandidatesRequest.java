package com.bkanent.common.rag;

import com.bkanent.common.authz.AuthorizationContext;
import com.bkanent.common.authz.AuthzFreshness;

import java.io.Serializable;

/** Exact candidate query and Auth-signed context, never an actor or scope supplied by the client. */
public record RagContextAuthorizedMarketingCandidatesRequest(int contractVersion, String requestId, String queryJson,
        AuthorizationContext authorizationContext, AuthzFreshness freshness) implements Serializable {
    public RagContextAuthorizedMarketingCandidatesRequest {
        RagContract.version(contractVersion);
        RagContract.require(requestId != null && requestId.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}"), "requestId");
        RagContract.require(queryJson != null && !queryJson.isBlank() && queryJson.length() <= 4096, "queryJson");
        RagContract.require(authorizationContext != null && freshness != null, "authorization");
    }
}
