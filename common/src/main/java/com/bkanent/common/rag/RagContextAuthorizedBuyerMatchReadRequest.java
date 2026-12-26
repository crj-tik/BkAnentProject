package com.bkanent.common.rag;

import com.bkanent.common.authz.AuthorizationContext;
import com.bkanent.common.authz.AuthzFreshness;
import com.bkanent.common.listing.ListingBuyerMatchRead;
import java.io.Serializable;

/** 原 Customer A2A 已核 run/session 及真实双操作范围的窄读取；不是旧通用 RPC。 */
public record RagContextAuthorizedBuyerMatchReadRequest(int contractVersion,String requestId,long customerId,
        String matchOperation, ListingBuyerMatchRead.Query query, AuthorizationContext authorizationContext,
        AuthzFreshness freshness) implements Serializable {
    public RagContextAuthorizedBuyerMatchReadRequest {
        RagContract.version(contractVersion);
        RagContract.require(requestId!=null&&requestId.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}"),"requestId");
        RagContract.require(customerId>0&&("customer.match.own".equals(matchOperation)||"customer.match.all".equals(matchOperation)),"matchOperation");
        RagContract.require(query!=null&&authorizationContext!=null&&freshness!=null,"authorization");
        RagContract.require(authorizationContext.runId()!=null&&authorizationContext.sessionId()!=null,"executionBinding");
    }
    @Override public String toString(){return "BuyerMatchReadRequest[REDACTED]";}
}
