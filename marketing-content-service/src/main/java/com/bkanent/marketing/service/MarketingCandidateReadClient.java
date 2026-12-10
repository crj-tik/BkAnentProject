package com.bkanent.marketing.service;

import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.listing.ListingMarketingCandidatePage;
import com.bkanent.common.listing.ListingMarketingCandidateCheckInput;
import com.bkanent.common.listing.ListingRef;
import com.bkanent.common.rag.RagActorMode;
import com.bkanent.common.rag.RagAuthEnvelope;
import com.bkanent.common.rag.RagCanonicalHash;
import com.bkanent.common.rag.RagContextAuthorizedMarketingCandidatesRequest;
import com.bkanent.common.rag.RagContextAuthorizedMarketingCandidateCheckRequest;
import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.bkanent.common.rag.RagOperation;
import com.bkanent.common.rag.RagRequestSigner;
import com.bkanent.common.rpc.ListingBusinessSourceRpcService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;

/** Calls the Listing authority for the verified HTTP user; never synthesizes candidates or sends bearer tokens. */
@Component
public class MarketingCandidateReadClient {
    private static final String WRITE = "marketing.draft.write.own";
    private final String keyId;
    private final byte[] signingKey;

    @DubboReference(check = false, timeout = 2500, retries = 0, parameters = {"serialization=fastjson2ctor"})
    private ListingBusinessSourceRpcService listings;

    public MarketingCandidateReadClient(@Value("${marketing.listing-read.key-id:marketing-read-current}") String keyId,
                                        @Value("${marketing.listing-read.signing-secret:}") String secret) {
        this.keyId = keyId;
        this.signingKey = secret.getBytes(StandardCharsets.UTF_8);
    }

    public ListingMarketingCandidatePage search(JsonNode input) {
        if (input != null && input.has("ownListingRef")) throw new RagException(RagErrorCode.INVALID_ARGUMENT);
        return fetch(input);
    }

    private ListingMarketingCandidatePage fetch(JsonNode input) {
        if (input == null || !input.isObject() || input.toString().length() > 4096) throw new RagException(RagErrorCode.INVALID_ARGUMENT);
        var authorization = AuthzRequestScope.requireCurrent();
        AuthzRequestScope.requireOperation(WRITE);
        String operation = AuthzRequestScope.hasOperation("listing.read.all") ? "listing.read.all" : "listing.read";
        AuthzRequestScope.requireOperation(operation);
        if (listings == null || signingKey.length < 32) throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);

        var context = authorization.context();
        var freshness = authorization.freshness();
        String requestId = UUID.randomUUID().toString();
        var request = new RagContextAuthorizedMarketingCandidatesRequest(1, requestId, input.toString(), context, freshness);
        long now = Instant.now().getEpochSecond();
        long expires = Math.min(now + 25, Math.min(context.expiresAtEpochSecond(),
                Math.min(context.runHardDeadlineEpochSecond(), freshness.notAfterEpochSecond())));
        if (expires <= now) throw new RagException(RagErrorCode.AUTHENTICATION_EXPIRED);
        var envelope = RagRequestSigner.sign(new RagAuthEnvelope(1, keyId, "listing-master-service", "marketing-content-service",
                RagOperation.READ, requestId, RagCanonicalHash.requestHash(request), RagActorMode.USER,
                context.actorId(), now, expires, null, null), signingKey);
        ListingMarketingCandidatePage page;
        try {
            page = listings.marketingCandidates(request, envelope);
        } catch (RagException failure) {
            throw failure;
        } catch (RuntimeException unavailable) {
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        AuthzRequestScope.requireOperation(WRITE);
        AuthzRequestScope.requireOperation(operation);
        if (page == null) throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        return page;
    }

    public ListingMarketingCandidateCheckInput findOwnTradeListing(ListingRef ref, String use) {
        AuthzRequestScope.requireOperation("listing.read");
        var query = JsonNodeFactory.instance.objectNode().put("marketingUse", use);
        query.putObject("ownListingRef").put("sourceSystem", ref.sourceSystem()).put("sourceId", ref.sourceId());
        var result = fetch(query);
        AuthzRequestScope.requireOperation("listing.read");
        if (result.nextCursor() != null || result.items().size() > 1) throw unavailable();
        if (result.items().isEmpty()) return null;
        var item = result.items().get(0);
        if (item == null || !ref.equals(item.listingRef()) || !use.equals(item.marketingUse())) throw unavailable();
        try {
            return new ListingMarketingCandidateCheckInput(ref, use, item.listingVersion(), item.basisRef());
        } catch (IllegalArgumentException invalidEvidence) {
            throw unavailable();
        }
    }

    private static RagException unavailable() {
        return new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
    }

    public ListingMarketingCandidatePage.Item check(ListingMarketingCandidateCheckInput input) {
        if (input == null) throw new RagException(RagErrorCode.INVALID_ARGUMENT);
        var authorization = AuthzRequestScope.requireCurrent();
        AuthzRequestScope.requireOperation(WRITE);
        String operation = AuthzRequestScope.hasOperation("listing.read.all") ? "listing.read.all" : "listing.read";
        AuthzRequestScope.requireOperation(operation);
        if (listings == null || signingKey.length < 32) throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        var context = authorization.context();
        var freshness = authorization.freshness();
        String requestId = UUID.randomUUID().toString();
        var request = new RagContextAuthorizedMarketingCandidateCheckRequest(1, requestId, input, context, freshness);
        long now = Instant.now().getEpochSecond();
        long expires = Math.min(now + 25, Math.min(context.expiresAtEpochSecond(),
                Math.min(context.runHardDeadlineEpochSecond(), freshness.notAfterEpochSecond())));
        if (expires <= now) throw new RagException(RagErrorCode.AUTHENTICATION_EXPIRED);
        var envelope = RagRequestSigner.sign(new RagAuthEnvelope(1, keyId, "listing-master-service", "marketing-content-service",
                RagOperation.READ, requestId, RagCanonicalHash.requestHash(request), RagActorMode.USER,
                context.actorId(), now, expires, null, null), signingKey);
        ListingMarketingCandidatePage.Item current;
        try {
            current = listings.checkMarketingCandidate(request, envelope);
        } catch (RagException failure) {
            throw failure;
        } catch (RuntimeException unavailable) {
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        AuthzRequestScope.requireOperation(WRITE);
        AuthzRequestScope.requireOperation(operation);
        if (current == null || !input.listingRef().equals(current.listingRef())
                || !input.marketingUse().equals(current.marketingUse())
                || !input.expectedListingVersion().equals(current.listingVersion()) || !input.expectedBasisRef().equals(current.basisRef())) {
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        return current;
    }
}
