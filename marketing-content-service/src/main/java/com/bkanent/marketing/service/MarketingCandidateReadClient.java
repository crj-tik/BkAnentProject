package com.bkanent.marketing.service;

import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.AuthorizationContext;
import com.bkanent.common.authz.AuthzFreshness;
import com.bkanent.common.a2a.A2aCredentialContext;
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

/** 仅用已验证的本人权限向房源权威查询，不猜测候选、不转发登录令牌。 */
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
        return fetch(input, authorization.context(), authorization.freshness(), () -> {
            AuthzRequestScope.requireOperation(WRITE);
            AuthzRequestScope.requireOperation(operation);
        });
    }

    private ListingMarketingCandidatePage fetch(JsonNode input, AuthorizationContext context, AuthzFreshness freshness,
                                                 Runnable authorize) {
        authorize.run();
        if (listings == null || signingKey.length < 32) throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);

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
        authorize.run();
        if (page == null) throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        return page;
    }

    public ListingMarketingCandidatePage exact(ListingRef ref, String use) {
        AuthzRequestScope.requireOperation("listing.read");
        var page = fetch(exactQuery(ref, use));
        exactCandidate(ref, use, page);
        AuthzRequestScope.requireOperation("listing.read");
        return page;
    }

    public com.bkanent.common.listing.ListingMarketingCaseAlternatives caseAlternatives(ListingMarketingCandidateCheckInput input) {
        if (input == null || !"COMPLETED_CASE".equals(input.marketingUse())) throw new RagException(RagErrorCode.INVALID_ARGUMENT);
        var authorization = AuthzRequestScope.requireCurrent();
        AuthzRequestScope.requireOperation(WRITE);
        AuthzRequestScope.requireOperation("listing.read");
        if (listings == null || signingKey.length < 32) throw unavailable();
        var context = authorization.context();
        var freshness = authorization.freshness();
        String requestId = UUID.randomUUID().toString();
        var request = new com.bkanent.common.rag.RagContextAuthorizedMarketingCaseAlternativesRequest(
                1, requestId, input, context, freshness);
        long now = Instant.now().getEpochSecond();
        long expires = Math.min(now + 25, Math.min(context.expiresAtEpochSecond(),
                Math.min(context.runHardDeadlineEpochSecond(), freshness.notAfterEpochSecond())));
        if (expires <= now) throw new RagException(RagErrorCode.AUTHENTICATION_EXPIRED);
        var envelope = RagRequestSigner.sign(new RagAuthEnvelope(1, keyId, "listing-master-service", "marketing-content-service",
                RagOperation.READ, requestId, RagCanonicalHash.requestHash(request), RagActorMode.USER,
                context.actorId(), now, expires, null, null), signingKey);
        com.bkanent.common.listing.ListingMarketingCaseAlternatives page;
        try {
            page = listings.marketingCaseAlternatives(request, envelope);
        } catch (RagException failure) {
            throw failure;
        } catch (RuntimeException failure) {
            throw unavailable();
        }
        AuthzRequestScope.requireOperation(WRITE);
        AuthzRequestScope.requireOperation("listing.read");
        if (page == null || page.items().stream().anyMatch(i -> input.listingRef().equals(i.listingRef())
                || !"legacy-local".equals(i.listingRef().sourceSystem()))) throw unavailable();
        return page;
    }

    public ListingMarketingCandidateCheckInput findOwnTradeListing(ListingRef ref, String use) {
        AuthzRequestScope.requireOperation("listing.read");
        var result = fetch(exactQuery(ref, use));
        AuthzRequestScope.requireOperation("listing.read");
        return exactCandidate(ref, use, result);
    }

    public ListingMarketingCandidateCheckInput findWorkflowShowcase(ListingRef ref, A2aCredentialContext.Lease lease) {
        var result = fetch(exactQuery(ref, "SHOWCASE"), lease.authorizationContext(), lease.freshness(),
                () -> authorizeWorkflow(lease));
        return exactCandidate(ref, "SHOWCASE", result);
    }

    public ListingMarketingCandidatePage.Item checkWorkflowShowcase(ListingMarketingCandidateCheckInput input,
                                                                      A2aCredentialContext.Lease lease) {
        if (input == null || !"SHOWCASE".equals(input.marketingUse())) throw new RagException(RagErrorCode.INVALID_ARGUMENT);
        return check(input, lease.authorizationContext(), lease.freshness(), () -> authorizeWorkflow(lease));
    }

    public ListingMarketingCandidatePage.Item checkWorkflowTradeReview(ListingMarketingCandidateCheckInput input,
                                                                        A2aCredentialContext.Lease lease) {
        return check(input, lease.authorizationContext(), lease.freshness(), () -> authorizeWorkflow(lease));
    }

    public ListingMarketingCandidatePage.Item checkWorkflowTradeDecision(ListingMarketingCandidateCheckInput input,
                                                                          A2aCredentialContext.Lease lease) {
        return check(input, lease.authorizationContext(), lease.freshness(),
                () -> authorizeWorkflow(lease, "marketing.draft.review.own"));
    }

    private static void authorizeWorkflow(A2aCredentialContext.Lease lease) {
        authorizeWorkflow(lease, WRITE);
    }

    private static void authorizeWorkflow(A2aCredentialContext.Lease lease, String delegated) {
        // 直接沿用已验证的 A2A 委派及其签名；不能把父令牌当成 HTTP 用户，也不能用全量房源读权。
        if (!delegated.equals(lease.requireDelegatedOperation())
                || lease.authorizationContext().allowedOperations().contains("listing.read.all")) {
            throw new RagException(RagErrorCode.FORBIDDEN);
        }
        lease.requireOperation(WRITE);
        lease.requireOperation("listing.read");
    }

    private static JsonNode exactQuery(ListingRef ref, String use) {
        var query = JsonNodeFactory.instance.objectNode().put("marketingUse", use);
        query.putObject("ownListingRef").put("sourceSystem", ref.sourceSystem()).put("sourceId", ref.sourceId());
        return query;
    }

    private static ListingMarketingCandidateCheckInput exactCandidate(ListingRef ref, String use,
                                                                       ListingMarketingCandidatePage result) {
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
        return check(input, authorization.context(), authorization.freshness(), () -> {
            AuthzRequestScope.requireOperation(WRITE);
            AuthzRequestScope.requireOperation(operation);
        });
    }

    private ListingMarketingCandidatePage.Item check(ListingMarketingCandidateCheckInput input, AuthorizationContext context,
                                                      AuthzFreshness freshness, Runnable authorize) {
        authorize.run();
        if (listings == null || signingKey.length < 32) throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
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
        authorize.run();
        if (current == null || !input.listingRef().equals(current.listingRef())
                || !input.marketingUse().equals(current.marketingUse())
                || !input.expectedListingVersion().equals(current.listingVersion()) || !input.expectedBasisRef().equals(current.basisRef())) {
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        return current;
    }
}
