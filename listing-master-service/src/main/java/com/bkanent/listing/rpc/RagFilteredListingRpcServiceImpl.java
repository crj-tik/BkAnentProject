package com.bkanent.listing.rpc;

import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.RagFilteredListingRpcService;
import com.bkanent.listing.rag.ListingRagFacade;
import com.bkanent.listing.rag.ListingRagIdentity;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.context.annotation.Profile;

@Profile("t05-live-candidate & !local")
@DubboService
public class RagFilteredListingRpcServiceImpl implements RagFilteredListingRpcService {
    private final ListingRagIdentity identity;
    private final ListingRagFacade facade;

    public RagFilteredListingRpcServiceImpl(ListingRagIdentity identity, ListingRagFacade facade) {
        this.identity = identity;
        this.facade = facade;
    }

    @Override
    public RagListingSearchResponse search(RagSearchRequest request, RagAuthEnvelope authentication,
                                           RagCredentialContext credentials) {
        identity.verifyCaller(request, request.requestId(), RagOperation.SEARCH, authentication, credentials);
        if (authentication.actorMode() != RagActorMode.USER || !"agent-service".equals(authentication.callerService())) {
            throw new RagException(RagErrorCode.FORBIDDEN);
        }
        return facade.searchFiltered(request, credentials, authentication.actorId());
    }
}
