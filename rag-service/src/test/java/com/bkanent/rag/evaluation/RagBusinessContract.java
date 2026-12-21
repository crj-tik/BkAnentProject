package com.bkanent.rag.evaluation;

import com.bkanent.common.model.ListingDTO;
import com.bkanent.common.rag.*;
import com.bkanent.rag.config.RagMemoryCandidateAuthorizationProperties;
import com.bkanent.rag.retrieval.RagMemoryCandidateAuthorizer;
import com.bkanent.rag.retrieval.RagRetrievalService;
import com.bkanent.rag.rpc.RagRetrievalRpcServiceImpl;
import com.bkanent.rag.storage.RagSpaceRegistry;
import com.bkanent.common.rpc.RagCandidateAuthorizationRpcService;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/** 共享业务契约。样本、断言、业务替身相互独立；真实运行可只使用前两者。 */
public final class RagBusinessContract {
    private final JsonNode root;

    private RagBusinessContract(JsonNode root) { this.root = root; }

    public static RagBusinessContract load() throws IOException {
        try (var stream = RagBusinessContract.class.getResourceAsStream("/rag-contract/business-v1.json")) {
            var root = RagDataset.JSON.readTree(Objects.requireNonNull(stream));
            assertEquals(1, root.required("schemaVersion").intValue());
            assertEquals("OFFLINE_CONTRACT", root.required("source").textValue());
            assertEquals(RagDataset.VERSION, root.required("dataset").textValue());
            return new RagBusinessContract(root);
        }
    }

    public JsonNode input(String id) { return root.required("cases").required(id).required("input").deepCopy(); }
    public JsonNode expected(String id) { return root.required("cases").required(id).required("expected").deepCopy(); }
    public JsonNode privateMemory() { return root.required("privateMemory").deepCopy(); }

    public static <T> T dto(JsonNode node, Class<T> type) { return RagDataset.JSON.convertValue(node, type); }

    public static List<String> strings(JsonNode node) { return List.of(dto(node, String[].class)); }

    public static void assertError(JsonNode expected, RagErrorCode actual) {
        assertEquals(expected.required("error").textValue(), actual == null ? null : actual.name());
    }

    public static void assertMemory(JsonNode expected, RagErrorCode error, List<String> steps,
                                    List<String> rerankSources, List<String> returnSources) {
        assertError(expected, error);
        assertEquals(strings(expected.required("steps")), steps);
        assertEquals(strings(expected.required("rerankSources")), rerankSources);
        assertEquals(strings(expected.required("returnSources")), returnSources);
    }

    public static void assertListing(JsonNode expected, RagListingSearchResponse actual) {
        assertEquals(strings(expected.required("orderedIds")), actual.matches().stream()
                .map(m -> RagDocumentIds.listing(m.listing().id())).toList());
        assertEquals(strings(expected.required("titles")), actual.matches().stream().map(m -> m.listing().title()).toList());
        var candidates = actual.matches().stream().map(RagListingMatch::candidate).toList();
        assertEquals(candidates, actual.retrieval().candidates());
        assertTrue(actual.retrieval().stageStats().isEmpty());
        for (var match : actual.matches()) {
            var c = match.candidate();
            assertEquals(RagDocumentIds.listing(match.listing().id()), c.documentId());
            assertEquals(body(match.listing()), c.content());
            assertTrue(c.metadata().isEmpty());
        }
        assertEquals(candidates.stream().map(RagCandidate::content).collect(Collectors.joining("\n")), actual.context());
    }

    // 此替身仅对应 Listing 首次有界检索；保留原过滤顺序（影响签名），金额单位始终为万元。
    public static RagSearchRequest listingRequest(RagListingSearchRequest input) {
        var filters = new ArrayList<RagFilter>();
        if (input.region() != null && !input.region().isBlank())
            filters.add(new RagFilter("region", RagFilterOperator.CONTAINS_CI, RagValue.string(input.region())));
        if (input.layout() != null && !input.layout().isBlank())
            filters.add(new RagFilter("layout", RagFilterOperator.EQ, RagValue.string(input.layout())));
        range(filters, "area", input.minArea(), input.maxArea());
        range(filters, "totalPrice", input.minTotalPrice(), input.maxTotalPrice());
        int k = Objects.requireNonNullElse(input.keywordTopK(), 20), v = Objects.requireNonNullElse(input.vectorTopK(), 20);
        return new RagSearchRequest(1, input.requestId(), RagDataset.SPACE, input.query(), filters,
                new RagRecallOptions(true, null, k, v), null, true, Math.min(500, k + v),
                Objects.requireNonNullElse(input.topK(), 10), RagFailurePolicy.STRICT).normalized();
    }

    private static void range(List<RagFilter> filters, String field, BigDecimal min, BigDecimal max) {
        if (min != null && min.signum() < 0 || max != null && max.signum() < 0 || min != null && max != null && min.compareTo(max) > 0)
            throw new RagException(RagErrorCode.INVALID_ARGUMENT, "range");
        if (min != null) filters.add(new RagFilter(field, RagFilterOperator.GTE, RagValue.number(min)));
        if (max != null) filters.add(new RagFilter(field, RagFilterOperator.LTE, RagValue.number(max)));
    }

    public record Current(long revision, ListingDTO listing) { }

    /** 仅替换领域与身份；召回、重排、账本由注入的 RAG 服务执行，每批重新签名。 */
    public static RagListingSearchResponse searchListing(RagListingSearchRequest request, RagSpaceRegistry spaces,
                                                         RagRetrievalService retrieval, boolean versioned,
                                                         Supplier<Collection<Current>> currentRows) {
        var auth = new RagReplayAuthorization(versioned);
        var rpc = new RagRetrievalRpcServiceImpl(auth.access(spaces), retrieval);
        return searchBatches(request, q -> auth.search(rpc, q, RagReplayAuthorization.Scenario.VALID), currentRows);
    }

    static RagListingSearchResponse searchBatches(RagListingSearchRequest input,
            java.util.function.Function<RagSearchRequest, RagSearchResponse> search, Supplier<Collection<Current>> rows) {
        var first = listingRequest(input);
        var returned = search.apply(first);
        verifyBatch(first, returned);
        var result = domainResult(input, returned, returned.candidates(), rows.get());
        int k = first.recall().keywordCandidates(), v = first.recall().vectorCandidates();
        int perRoute = Math.min(200, (Math.max(500, k + v) - k - v) / 2);
        // 与原版 Listing 一致：只有满池回查不足且两路均能扩展，才签新的请求；总共最多两批。
        if (result.matches().size() == first.candidateLimit() || returned.candidates().size() < first.candidateLimit()
                || perRoute <= k || perRoute <= v) return result;
        var next = new RagSearchRequest(1, UUID.randomUUID().toString(), first.spaceId(), first.query(), first.filters(),
                new RagRecallOptions(true, null, perRoute, perRoute), null, true, 2 * perRoute,
                Math.min(200, first.candidateLimit() * 2), RagFailurePolicy.STRICT).normalized();
        var more = search.apply(next);
        verifyBatch(next, more);
        Map<String, RagCandidate> pool = new LinkedHashMap<>();
        returned.candidates().forEach(c -> pool.put(c.documentId(), c));
        more.candidates().forEach(c -> pool.put(c.documentId(), c));
        return domainResult(input, more, pool.values(), rows.get());
    }

    private static void verifyBatch(RagSearchRequest sent, RagSearchResponse returned) {
        if (returned == null || !sent.requestId().equals(returned.requestId()) || !sent.spaceId().equals(returned.spaceId())
                || returned.candidates().size() > sent.candidateLimit()) throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
    }

    // 单批采集没有第二次 RPC；遇到满池失效时不能把中间值记为最终 DOMAIN。
    public static RagListingSearchResponse readback(RagListingSearchRequest input, RagSearchResponse returned,
                                                    Collection<Current> current) {
        var sent = listingRequest(input);
        verifyBatch(sent, returned);
        var result = domainResult(input, returned, returned.candidates(), current);
        if (returned.candidates().size() == sent.candidateLimit() && result.matches().size() < sent.candidateLimit())
            throw new UnsupportedOperationException("满池回查失效请用 searchListing 驱动有界补取");
        return result;
    }

    private static RagListingSearchResponse domainResult(RagListingSearchRequest input, RagSearchResponse returned,
                                                         Collection<RagCandidate> pool, Collection<Current> current) {
        int limit = Objects.requireNonNullElse(input.topK(), 10);
        Map<String, Current> rows = current.stream().collect(Collectors.toMap(r -> r.listing().id().toString(), r -> r));
        var matches = new ArrayList<RagListingMatch>();
        Set<String> seen = new HashSet<>();
        for (var c : pool) {
            if (matches.size() == limit) break;
            Current row = rows.get(c.sourceId());
            if (row == null || !"LISTING".equals(c.sourceType()) || !RagDocumentIds.listing(row.listing().id()).equals(c.documentId())
                    || !seen.add(c.documentId()) || row.revision() != c.projectionVersion()) continue;
            ListingDTO listing = row.listing();
            if (!"ON_SALE".equals(listing.status()) || !matches(input, listing)) continue;
            var safe = new RagCandidate(c.documentId(), c.sourceType(), c.sourceId(), body(listing), c.projectionVersion(),
                    c.schemaVersion(), c.sources(), c.keywordScore(), c.vectorScore(), c.fusionScore(), c.rawRerankScore(),
                    c.relevanceScore(), c.scoreKind(), c.scoringVersion(), Map.of());
            matches.add(new RagListingMatch(listing, safe.keywordScore(), safe.vectorScore(), safe.rawRerankScore(),
                    safe.relevanceScore(), safe.sources(), safe));
        }
        var safe = new RagSearchResponse(returned.contractVersion(), returned.requestId(), returned.spaceId(), returned.strategyVersion(),
                returned.requestedMode(), returned.effectiveMode(), returned.degraded(), returned.failedStages(),
                matches.stream().map(RagListingMatch::candidate).toList(), List.of());
        return new RagListingSearchResponse(1, input.requestId(), matches,
                matches.stream().map(m -> m.candidate().content()).collect(Collectors.joining("\n")), safe);
    }

    private static boolean matches(RagListingSearchRequest r, ListingDTO row) {
        return (r.layout() == null || r.layout().isBlank() || r.layout().equals(row.layout()))
                && (r.region() == null || r.region().isBlank() || row.address() != null
                && row.address().toLowerCase(Locale.ROOT).contains(r.region().toLowerCase(Locale.ROOT)))
                && within(row.area(), r.minArea(), r.maxArea()) && within(row.totalPrice(), r.minTotalPrice(), r.maxTotalPrice());
    }

    private static boolean within(BigDecimal v, BigDecimal min, BigDecimal max) {
        return (min == null || v != null && v.compareTo(min) >= 0) && (max == null || v != null && v.compareTo(max) <= 0);
    }

    private static String body(ListingDTO d) {
        return "房源标题: " + d.title() + "；地址: " + d.address() + "；户型: " + d.layout() + "；面积: " + d.area()
                + "；总价: " + d.totalPrice() + "；状态: " + d.status() + "；楼层: " + d.floorLevel() + "；装修: " + d.decoration()
                + "；学区: " + d.schoolZone() + "；交通: " + d.traffic() + "；核验状态: " + d.verificationStatus();
    }

    /** 只替换 Memory RPC，保留生产适配器的签名、响应请求号与候选子集校验。 */
    public static RagRetrievalService.CandidateAuthorizer memoryAuthorizer(RagCandidateAuthorizationRpcService callback,
                                                                          String temporaryKey) {
        var properties = new RagMemoryCandidateAuthorizationProperties("contract-callback", temporaryKey);
        var adapter = new RagMemoryCandidateAuthorizer(properties);
        ReflectionTestUtils.setField(adapter, "memory", callback);
        return adapter;
    }

    public static void verifyCallback(RagCandidateAuthorizationRequest request, RagAuthEnvelope proof, String temporaryKey) {
        var key = new RagSigningKey("contract-callback", "rag-service", null, Set.of(RagOperation.AUTHORIZE_CANDIDATES),
                temporaryKey.getBytes(StandardCharsets.UTF_8));
        RagRequestSigner.verify(proof, RagCanonicalHash.requestHash(request), "memory-service", RagOperation.AUTHORIZE_CANDIDATES,
                request.search().requestId(), null, key, Instant.now());
        if (proof.actorMode() != RagActorMode.SERVICE) throw new RagException(RagErrorCode.FORBIDDEN);
    }
}
