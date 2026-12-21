package com.bkanent.rag.evaluation;

import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.MemoryRagRpcService;
import com.bkanent.common.rpc.RagListingDomainRpcService;
import com.bkanent.rag.rpc.RagRetrievalRpcServiceImpl;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;

import static com.bkanent.rag.evaluation.RagBusinessContract.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RagBusinessContractTest {
    private RagBusinessContract contract;
    private RagReplayFixture fixture;
    private final Map<String, RagSearchRequest> devRequests = new HashMap<>();
    private final Map<String, RagDataset.Listing> homes = new HashMap<>();

    @BeforeAll
    void prepare(@TempDir Path dir) throws Exception {
        contract = RagBusinessContract.load();
        Path data = dir.resolve("data");
        RagDataset.main(new String[]{data.toString(), "dev"});
        fixture = new RagReplayFixture(data);
        for (var q : RagDataset.JSON.readValue(data.resolve("dev/queries.json").toFile(), RagDataset.Query[].class))
            devRequests.put(q.request().requestId(), q.request());
        for (var row : RagDataset.JSON.readValue(data.resolve("dev/listings.json").toFile(), RagDataset.Listing[].class))
            homes.put(row.documentId(), row);
    }

    @AfterAll
    void close() throws Exception { if (fixture != null) fixture.close(); }

    @ParameterizedTest
    @ValueSource(strings = {"agent.listing", "agent.memory"})
    void agentProofIsForTheDomainDtoAndAudience(String id) {
        JsonNode input = contract.input(id), expected = contract.expected(id);
        boolean listing = id.equals("agent.listing");
        Object request = listing ? dto(input, RagListingSearchRequest.class) : dto(input, MemoryRagSearchRequest.class);
        String requestId = listing ? ((RagListingSearchRequest) request).requestId() : ((MemoryRagSearchRequest) request).search().requestId();
        String target = listing ? "listing-master-service" : "memory-service";
        var token = new RagCredentialContext(UUID.randomUUID().toString(), null);
        var key = new RagSigningKey("agent", "agent-service", null, Set.of(RagOperation.SEARCH),
                UUID.randomUUID().toString().getBytes(StandardCharsets.UTF_8));
        long now = RagDataset.CLOCK.getEpochSecond();
        String hash = RagCanonicalHash.requestHash(request);
        var proof = RagRequestSigner.sign(new RagAuthEnvelope(1, key.keyId(), target, key.callerService(), RagOperation.SEARCH,
                requestId, hash, RagActorMode.USER, "7", now, now + 30, RagCanonicalHash.credentialDigest(token), null), key.secret());
        assertEquals(expected.required("caller").asText(), proof.callerService());
        assertEquals(expected.required("audience").asText(), proof.audience());
        assertEquals(expected.required("operation").asText(), proof.operation().name());
        assertEquals(expected.required("actorMode").asText(), proof.actorMode().name());
        assertEquals(expected.required("actorId").asText(), proof.actorId());
        // 分别走真实 RPC 签名；领域业务包和检索包不可共用证明，Agent 的证明不能直达 RAG。
        if (listing) {
            var domain = mock(RagListingDomainRpcService.class);
            when(domain.search(any(), any(), any())).thenAnswer(call -> {
                RagListingSearchRequest q = call.getArgument(0);
                RagRequestSigner.verify(call.getArgument(1), RagCanonicalHash.requestHash(q), target, RagOperation.SEARCH,
                        q.requestId(), call.getArgument(2), key, RagDataset.CLOCK);
                return new RagListingSearchResponse(1, q.requestId(), List.of(), "", empty(q.requestId(), RagDataset.SPACE));
            });
            assertEquals(requestId, domain.search((RagListingSearchRequest) request, proof, token).requestId());
        } else {
            MemoryRagRpcService domain = (q, auth, credentials) -> {
                RagRequestSigner.verify(auth, RagCanonicalHash.requestHash(q), target, RagOperation.SEARCH,
                        q.search().requestId(), credentials, key, RagDataset.CLOCK);
                return new MemoryRagSearchResponse(empty(q.search().requestId(), q.search().spaceId()), List.of(), "contract");
            };
            assertEquals(requestId, domain.search((MemoryRagSearchRequest) request, proof, token).retrieval().requestId());
        }
        var direct = assertThrows(RagException.class, () -> RagRequestSigner.verify(proof, hash, "rag-service",
                RagOperation.SEARCH, requestId, token, key, RagDataset.CLOCK));
        assertEquals(expected.required("directRagError").asText(), direct.code().name());
    }

    @Test
    void listingMappingPreservesSignedFilterOrderAndDevelopmentQuestion() {
        var input = contract.input("listing.request");
        var domain = dto(contract.input(input.required("domainCase").asText()), RagListingSearchRequest.class);
        var actual = listingRequest(domain);
        var expected = dto(contract.expected("listing.request"), RagSearchRequest.class).normalized();
        assertEquals(expected, actual);
        var dev = devRequests.get(input.required("devQueryId").asText());
        assertEquals(dev.query(), actual.query());
        // 开发题的硬过滤相同，但生成器的顺序不是 Listing 的签名顺序。
        assertEquals(Set.copyOf(dev.filters()), Set.copyOf(actual.filters()));
        assertNotEquals(RagCanonicalHash.requestHash(domain), RagCanonicalHash.requestHash(actual));
    }

    @ParameterizedTest
    @ValueSource(strings = {"listing.maxCounts", "listing.routeOverflow", "listing.poolOverflow", "listing.outputOverflow"})
    void listingCounts(String id) {
        var expected = contract.expected(id);
        var req = dto(contract.input(id), RagListingSearchRequest.class);
        if (!expected.required("error").isNull()) {
            assertError(expected, assertThrows(RagException.class, () -> listingRequest(req)).code());
            return;
        }
        var mapped = listingRequest(req);
        assertEquals(expected.required("candidateLimit").intValue(), mapped.candidateLimit());
        assertEquals(expected.required("rerankCandidates").intValue(), mapped.rerankCandidates());
    }

    private RagSearchResponse empty(String id, String space) {
        return new RagSearchResponse(1, id, space, "contract", RagSearchMode.HYBRID_RERANK,
                RagSearchMode.HYBRID_RERANK, false, List.of(), List.of(), List.of());
    }

    @ParameterizedTest
    @ValueSource(strings = {"listing.readback", "listing.filteredReadback"})
    void domainRebuildsFromCurrentRowsNotFromReturnedBodies(String id) {
        var input = contract.input(id);
        boolean filtered = input.has("domainCase");
        var req = dto(filtered ? contract.input(input.required("domainCase").asText()) : input.required("request"),
                RagListingSearchRequest.class);
        var current = List.of(dto((filtered ? contract.input(input.required("rowsCase").asText()) : input).required("current"), Current[].class));
        assertEquals(devRequests.get(req.requestId()).query(), req.query());
        var candidates = strings(input.required("returnIds")).stream().map(key -> {
            var rev = homes.get(key).history().get(0);
            var d = rev.document();
            return new RagCandidate(key, d.sourceType(), d.sourceId(), d.content(), rev.revision(), "1", List.of(RagRecallMode.KEYWORD),
                    1.0, null, 0.1, 0.8, 0.8, RagScoreKind.SEMANTIC_NORMALIZED, "offline-score", d.attributes());
        }).toList();
        var returned = new RagSearchResponse(1, req.requestId(), RagDataset.SPACE, "offline", RagSearchMode.HYBRID_RERANK,
                RagSearchMode.HYBRID_RERANK, false, List.of(), candidates, List.of());
        var actual = readback(req, returned, current);
        assertListing(contract.expected(id), actual);
        assertEquals(req.requestId(), actual.requestId());
        for (var m : actual.matches()) {
            assertTrue(current.stream().anyMatch(r -> r.listing().equals(m.listing()) && r.revision() == m.candidate().projectionVersion()));
            var hint = candidates.stream().filter(c -> c.documentId().equals(m.candidate().documentId())).findFirst().orElseThrow();
            assertEquals(hint.rawRerankScore(), m.rerankScore());
            assertNotEquals(hint.content(), m.candidate().content());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"listing.expandOnce", "listing.noExpansionBudget"})
    void expandsOnlyWithinTheOriginalDomainBudget(String id) {
        var input = contract.input(id);
        var expected = contract.expected(id);
        var request = dto(input.required("request"), RagListingSearchRequest.class);
        var rows = List.of(dto(contract.input(input.required("rowsCase").asText()).required("current"), Current[].class));
        var batches = input.required("batches").elements();
        var calls = new ArrayList<RagSearchRequest>();
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        var result = searchBatches(request, q -> {
            calls.add(q);
            var candidates = strings(batches.next()).stream().map(key -> {
                var rev = homes.get(key).history().get(0);
                return new RagCandidate(key, "LISTING", rev.document().sourceId(), "索引中的旧正文", rev.revision(), "1",
                        List.of(RagRecallMode.KEYWORD), 1.0, null, null, null, 1.0, RagScoreKind.RANK_SINGLE, "offline", Map.of());
            }).toList();
            return new RagSearchResponse(1, q.requestId(), q.spaceId(), "offline", RagSearchMode.HYBRID_RERANK,
                    RagSearchMode.HYBRID_RERANK, false, List.of(), candidates, List.of());
        }, () -> { reads.incrementAndGet(); return rows; });
        assertFalse(batches.hasNext());
        assertEquals(calls.size(), reads.get());
        assertEquals(calls.size(), calls.stream().map(RagSearchRequest::requestId).distinct().count());
        assertEquals(List.of(dto(expected.required("limits"), Integer[].class)), calls.stream().map(RagSearchRequest::candidateLimit).toList());
        assertEquals(List.of(dto(expected.required("keywordBudgets"), Integer[].class)), calls.stream().map(q -> q.recall().keywordCandidates()).toList());
        assertEquals(request.requestId(), result.requestId());
        assertListing(expected, result);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void injectableListingBoundaryUsesOriginalRetrieval(boolean versioned) {
        var req = dto(contract.input("agent.listing"), RagListingSearchRequest.class);
        var rows = List.of(dto(contract.input("listing.readback").required("current"), Current[].class));
        var service = new RagLocalReplay(fixture, RagLocalReplay.Fault.NONE).service();
        try {
            var actual = searchListing(req, fixture, service, versioned, () -> rows);
            assertListing(contract.expected("listing.filteredReadback"), actual);
        } finally { service.close(); }
    }

    @ParameterizedTest
    @ValueSource(strings = {"auth.legacy", "auth.versioned", "auth.tampered", "auth.expired", "auth.withdrawn"})
    void listingCallsSignedRetrievalWithTheExpectedAuthorization(String id) {
        var input = contract.input(id);
        var expected = contract.expected(id);
        var scenario = RagReplayAuthorization.Scenario.valueOf(input.required("scenario").asText());
        boolean versioned = input.required("versioned").booleanValue();
        var auth = new RagReplayAuthorization(versioned);
        var request = devRequests.get(input.required("devQueryId").asText());
        var service = new RagLocalReplay(fixture, RagLocalReplay.Fault.NONE).service();
        var rpc = new RagRetrievalRpcServiceImpl(auth.access(fixture), service);
        List<String> ids = List.of();
        RagErrorCode error = null;
        try {
            var result = auth.search((q, proof, token, scope) -> {
                assertEquals(expected.required("bearerForwarded").booleanValue(), token != null);
                assertEquals(versioned, scope.versionedAuthorization());
                if (versioned) {
                    assertEquals(17, scope.authPrincipal().permissionRevision());
                    assertEquals(4, scope.authPrincipal().credentialEpoch());
                    assertEquals(List.of("listing.read"), scope.authPrincipal().permissions());
                    assertNotNull(scope.authPrincipal().attestation());
                }
                return rpc.search(q, proof, token, scope);
            }, request, scenario);
            ids = result.candidates().stream().map(RagCandidate::documentId).toList();
        } catch (RagException ex) {
            error = ex.code();
        } finally { service.close(); }
        assertError(expected, error);
        assertEquals(expected.required("resolutions").intValue(), auth.resolutions());
        assertEquals(strings(expected.required("ids")), ids);
    }
}
