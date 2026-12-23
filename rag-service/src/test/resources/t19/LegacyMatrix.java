package com.bkanent.memory.service;

import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.RagRetrievalRpcService;
import com.bkanent.listing.config.ListingRagProperties;
import com.bkanent.listing.converter.ListingConverter;
import com.bkanent.listing.mapper.ListingMapper;
import com.bkanent.listing.rag.*;
import com.bkanent.listing.search.ListingKnowledgeDocumentAssembler;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

import java.nio.charset.StandardCharsets;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** T20 只依赖冻结版接口，独立检查评分、阶段、可见字段、授权失败和领域复核。 */
final class LegacyMatrix {
    private static final Set<String> PUBLIC_FIELDS = Set.of("listingId", "active", "title", "address",
            "region", "layout", "area", "totalPrice", "status", "verified");
    private final ListingRagIdentity identity;
    private final ListingRagProperties properties;
    private final RagCredentialContext token;
    private final RagRetrievalRpcService endpoint;
    private final Map<String, String> config;
    private final ListingRagOutbox outbox = mock(ListingRagOutbox.class);
    private final ListingRagGrantService grants;
    private final AuthRagPrincipal principal;

    LegacyMatrix(ListingRagIdentity identity, ListingRagProperties properties, RagCredentialContext token,
                 RagRetrievalRpcService endpoint, Map<String, String> config) {
        this.identity = identity;
        this.properties = properties;
        this.token = token;
        this.endpoint = endpoint;
        this.config = config;
        grants = new ListingRagGrantService(null, identity, outbox, properties);
        principal = identity.requireReader(token);
    }

    void exercise() {
        for (var mode : RagSearchMode.values()) {
            for (var policy : RagFailurePolicy.values()) {
                var req = request("mode-" + mode + "-" + policy, mode, policy, List.of());
                var result = search(req, req, grants.scope(principal, req));
                assertEquals(4, result.candidates().size());
                checkResponse(req, result, mode == RagSearchMode.HYBRID_RERANK && policy == RagFailurePolicy.STRICT);
            }
        }
        restricted();
        rejected();
        failures();
        withdrawBeforeReturn();
    }

    private RagSearchRequest request(String id, RagSearchMode mode, RagFailurePolicy policy, List<RagFilter> filters) {
        boolean ranked = mode.name().endsWith("_RERANK");
        boolean keyword = !mode.name().startsWith("VECTOR");
        boolean vector = !mode.name().startsWith("KEYWORD");
        // 模式矩阵采用 dev-same-11 的兼容配额，保留旧客户端小池用例以检验领域补取。
        boolean matrix = id.startsWith("mode-");
        int cap = matrix ? 100 : 20;
        var options = new RagRecallOptions(keyword && vector, keyword && vector ? null
                : keyword ? RagRecallMode.KEYWORD : RagRecallMode.VECTOR, keyword ? cap : null, vector ? cap : null);
        return new RagSearchRequest(1, id, ListingRagIdentity.SPACE, config.get("query"), filters,
                options, null, ranked, ranked ? cap : null, matrix ? 5 : 2, policy).normalized();
    }

    private RagSearchRequest strict(String id, List<RagFilter> filters) {
        return request(id, RagSearchMode.HYBRID_RERANK, RagFailurePolicy.STRICT, filters);
    }

    private RagSearchResponse search(RagSearchRequest request, RagSearchRequest signed, RagAuthorizationScope scope) {
        var credentials = principal.versionedAuthorization() ? null : token;
        var signature = identity.sign("rag-service", RagOperation.SEARCH, signed.requestId(),
                RagCanonicalHash.requestHash(signed), RagActorMode.USER, "42", credentials);
        return endpoint.search(request, signature, credentials, scope);
    }

    static void checkResponse(RagSearchRequest request, RagSearchResponse result, boolean expanded) {
        assertEquals(1, result.contractVersion());
        assertEquals(request.requestId(), result.requestId());
        assertEquals(request.spaceId(), result.spaceId());
        assertEquals(expanded ? "listing-gap-v1" : "rrf-v1", result.strategyVersion());
        assertEquals(request.requestedMode(), result.requestedMode());
        assertEquals(request.requestedMode(), result.effectiveMode());
        assertFalse(result.degraded());
        assertTrue(result.failedStages().isEmpty());
        var stages = new ArrayList<RagStage>();
        if (request.recall().keywordCandidates() != null) stages.add(RagStage.KEYWORD);
        if (request.recall().vectorCandidates() != null) stages.add(RagStage.VECTOR);
        stages.add(RagStage.FUSION);
        if (request.semanticRerank() && !result.candidates().isEmpty()) stages.add(RagStage.RERANK);
        assertEquals(stages, result.stageStats().stream().map(RagStageStats::stage).toList());
        var ids = new HashSet<String>();
        for (var hit : result.candidates()) {
            assertTrue(ids.add(hit.documentId()));
            assertTrue(PUBLIC_FIELDS.containsAll(hit.metadata().keySet()));
            assertEquals(RagValue.string(hit.sourceId()), hit.metadata().get("listingId"));
            assertEquals(RagValue.bool(true), hit.metadata().get("active"));
            assertEquals(request.semanticRerank() ? LegacyConsumers.SCORING : "rrf-v1", hit.scoringVersion());
            assertEquals(request.semanticRerank() ? RagScoreKind.SEMANTIC_NORMALIZED
                    : request.recall().hybrid() ? RagScoreKind.RANK_FUSION : RagScoreKind.RANK_SINGLE, hit.scoreKind());
            if (request.semanticRerank()) {
                assertEquals(.8, hit.rawRerankScore(), 1e-12);
                assertEquals(.8, hit.relevanceScore(), 1e-12);
            } else assertNull(hit.rawRerankScore());
        }
    }

    private void restricted() {
        String allowed = config.get("allowed");
        for (boolean outside : List.of(false, true)) {
            var filter = new RagFilter("listingId", RagFilterOperator.EQ,
                    RagValue.string(outside ? config.get("outside") : allowed));
            var request = strict(outside ? "t20-outside" : "t20-allowed", List.of(filter));
            var scope = limited(request, List.of(allowed), false);
            var result = search(request, request, scope);
            assertEquals(outside ? List.of() : List.of(allowed),
                    result.candidates().stream().map(RagCandidate::sourceId).toList());
            checkResponse(request, result, true);
        }
    }

    private RagAuthorizationScope limited(RagSearchRequest request, List<String> ids, boolean expired) {
        // 老版领域默认签发业务范围。使用原契约的资源范围夹具，仍由本次临时领域密钥签发。
        var base = grants.scope(principal, request);
        long start = base.issuedAtEpochSecond();
        return RagScopeSigner.sign(new RagAuthorizationScope(1, base.keyId(), base.issuerService(), base.ownerDomain(),
                base.spaceId(), base.actorId(), base.operation(), base.requestHash(), base.policyVersion(),
                expired ? start - 31 : start, expired ? start - 1 : base.expiresAtEpochSecond(), null, ids, true,
                false, base.authorizationVersion(), base.permissionRevision(), base.credentialEpoch(), base.businessAdmin(),
                base.operationCode(), base.authPrincipal(), base.authorizationContext(), null),
                properties.getSecret().getBytes(StandardCharsets.UTF_8));
    }

    private void rejected() {
        var original = strict("reject-mismatch", List.of());
        var changed = strict(original.requestId(), List.of(new RagFilter("active", RagFilterOperator.EQ, RagValue.bool(true))));
        assertEquals(RagErrorCode.AUTHENTICATION_FAILED, assertThrows(RagException.class,
                () -> search(changed, original, grants.scope(principal, original))).code());
        var expired = strict("reject-expired", List.of());
        assertEquals(RagErrorCode.AUTHENTICATION_EXPIRED, assertThrows(RagException.class,
                () -> search(expired, expired, limited(expired, List.of(config.get("allowed")), true))).code());
        var empty = strict("reject-empty", List.of());
        assertEquals(RagErrorCode.FORBIDDEN, assertThrows(RagException.class,
                () -> search(empty, empty, limited(empty, List.of(), false))).code());
        var invalid = strict("reject-invalid", List.of(new RagFilter("active", RagFilterOperator.EQ, RagValue.string("true"))));
        assertEquals(RagErrorCode.INVALID_ARGUMENT, assertThrows(RagException.class,
                () -> search(invalid, invalid, grants.scope(principal, invalid))).code());
    }

    private void failures() {
        failed("fault-timeout", RagFailurePolicy.STRICT, RagErrorCode.TIMEOUT);
        failed("fault-ledger", RagFailurePolicy.STRICT, RagErrorCode.DEPENDENCY_UNAVAILABLE);
        failed("fault-profile", RagFailurePolicy.STRICT, RagErrorCode.SCORING_PROFILE_MISMATCH);
        failed("fault-denied", RagFailurePolicy.ALLOW_DEGRADED, RagErrorCode.FORBIDDEN);
        degraded("fault-vector", RagStage.VECTOR, RagErrorCode.DEPENDENCY_UNAVAILABLE,
                RagSearchMode.KEYWORD_RERANK, RagScoreKind.SEMANTIC_NORMALIZED);
        degraded("fault-rerank", RagStage.RERANK, RagErrorCode.RERANK_PROTOCOL_ERROR,
                RagSearchMode.HYBRID, RagScoreKind.RANK_FUSION);
    }

    private void failed(String id, RagFailurePolicy policy, RagErrorCode expected) {
        var req = request(id, RagSearchMode.HYBRID_RERANK, policy, List.of());
        assertEquals(expected, assertThrows(RagException.class,
                () -> search(req, req, grants.scope(principal, req))).code(), id);
    }

    private void degraded(String id, RagStage stage, RagErrorCode error, RagSearchMode effective, RagScoreKind kind) {
        var req = request(id, RagSearchMode.HYBRID_RERANK, RagFailurePolicy.ALLOW_DEGRADED, List.of());
        var result = search(req, req, grants.scope(principal, req));
        assertEquals(id, result.requestId());
        assertEquals("rrf-v1", result.strategyVersion());
        assertTrue(result.degraded());
        assertEquals(req.requestedMode(), result.requestedMode());
        assertEquals(effective, result.effectiveMode());
        assertEquals(List.of(new RagStageFailure(stage, error)), result.failedStages());
        assertEquals(2, result.candidates().size());
        for (var hit : result.candidates()) {
            assertEquals(kind, hit.scoreKind());
            assertTrue(PUBLIC_FIELDS.containsAll(hit.metadata().keySet()));
            if (stage == RagStage.VECTOR) {
                assertEquals(List.of(RagRecallMode.KEYWORD), hit.sources());
                assertNull(hit.vectorScore());
                assertEquals(LegacyConsumers.SCORING, hit.scoringVersion());
            } else {
                assertNull(hit.rawRerankScore());
                assertEquals("rrf-v1", hit.scoringVersion());
            }
        }
    }

    private void withdrawBeforeReturn() {
        var beans = new DefaultListableBeanFactory();
        beans.registerSingleton("retrieval", endpoint);
        var listings = mock(ListingMapper.class);
        var facade = new ListingRagFacade(identity, grants, beans.getBeanProvider(RagRetrievalRpcService.class),
                listings, new ListingConverter(), new ListingKnowledgeDocumentAssembler(), outbox);
        var request = new RagListingSearchRequest(1, "t20-withdraw", config.get("query"),
                null, null, null, null, null, null, 20, 20, 2);
        var failure = assertThrows(RagException.class, () -> facade.search(request, token, "42"));
        // 旧授权在 RAG 的第二次身份查询拒绝。版本化证明仍在有效期内，由 Listing 回查前复验拒绝。
        assertEquals(principal.versionedAuthorization() ? RagErrorCode.FORBIDDEN
                : RagErrorCode.AUTHENTICATION_FAILED, failure.code());
        verifyNoInteractions(outbox, listings);
    }
}
