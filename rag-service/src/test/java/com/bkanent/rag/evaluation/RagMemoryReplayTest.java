package com.bkanent.rag.evaluation;

import com.bkanent.common.rag.*;
import com.bkanent.rag.rerank.RerankValidator;
import com.bkanent.rag.retrieval.RagRetrievalService;
import com.bkanent.rag.retrieval.RecallHit;
import com.bkanent.rag.storage.ProjectionFilters;
import com.bkanent.common.rpc.RagCandidateAuthorizationRpcService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/** T05 记忆兼容回放。实际执行签名、权限、过滤、账本与融合，许可服务和外部模型只记录调用。 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RagMemoryReplayTest {
    private static final String PREFERENCE = "memory.preference";
    private static final String CONSTRAINT = "memory.constraint";
    private static final String HISTORY = MemoryRagSpaceIds.spaceId(MemoryRagRecordType.PREFERENCE_HISTORY,
            "marketing", "marketing-agent");
    private static final String ALLOWED = "偏好地铁";
    private RagBusinessContract contract;
    private final Map<String, List<Map<RagRecallMode, RecallHit>>> data = new HashMap<>();
    private RagReplayFixture fixture;

    @BeforeAll
    void prepare(@TempDir Path dir) throws Exception {
        Path root = dir.resolve("data");
        RagDataset.main(new String[]{root.toString(), "dev"});
        fixture = new RagReplayFixture(root);
        var scenarios = RagDataset.JSON.readValue(root.resolve("dev/compatibility.json").toFile(),
                RagDataset.Scenario[].class);
        Map<String, String> cases = new HashMap<>();
        for (var row : scenarios) {
            if ("auth".equals(row.category())) cases.put(row.key(), row.setup());
        }
        assertTrue(cases.get("private").contains(PREFERENCE));
        assertTrue(cases.get("wrong-owner").contains("owner-B"));
        // KI-413：封存说明中的旧约束空间不走候选许可，故障注入必须另用已注册的私有空间。
        assertTrue(cases.get("grant-down").contains(CONSTRAINT));
        preference("7", "traffic", true, ALLOWED);
        preference("8", "traffic", true, "其他用户偏好");
        preference("7", "old", false, "失效偏好");
        add(CONSTRAINT, RagDocumentIds.constraint("rule"), new RagDocument("system_constraint", "rule",
                "合成约束", Map.of("constraintKey", RagValue.string("rule"), "active", RagValue.bool(true))));
        contract = RagBusinessContract.load();
        var memory = contract.privateMemory();
        assertEquals(HISTORY, memory.required("spaceId").asText());
        for (var block : memory.required("blocks")) {
            history(block.required("id").asText(), memory.required("ownerId").asText(), memory.required("domainId").asText(),
                    memory.required("agentId").asText(), true, block.required("body").asText());
        }
        history("c", "8", "marketing", "marketing-agent", true, "跨主体");
        history("d", "7", "other", "marketing-agent", true, "跨领域");
        history("e", "7", "marketing", "other-agent", true, "跨助手");
        history("f", "7", "marketing", "marketing-agent", false, "已停用");
    }

    @AfterAll
    void close() throws Exception {
        if (fixture != null) fixture.close();
    }

    private void add(String space, String id, RagDocument doc) {
        data.computeIfAbsent(space, ignored -> new ArrayList<>()).add(fixture.addMemory(space, id, doc));
    }

    private void preference(String user, String key, boolean active, String content) {
        String id = RagDocumentIds.preference(user, key);
        add(PREFERENCE, id, new RagDocument("user_preference", id, content, Map.of(
                "userId", RagValue.string(user), "preferenceKey", RagValue.string(key), "active", RagValue.bool(active))));
    }

    private void history(String block, String owner, String domain, String agent, boolean active, String content) {
        String hash = block.repeat(64);
        add(HISTORY, "mph-" + hash + "-000", new RagDocument("memory_preference_history", block, content, Map.of(
                "ownerId", RagValue.string(owner), "domainId", RagValue.string(domain), "agentId", RagValue.string(agent),
                "active", RagValue.bool(active), "sourceVersion", RagValue.number(1), "sourceHash", RagValue.string(hash),
                "blockId", RagValue.string(block), "dimensionId", RagValue.string("traffic"),
                "fragmentIndex", RagValue.number(0), "fragmentCount", RagValue.number(1))));
    }

    private final class Attempt {
        final AtomicInteger recalls = new AtomicInteger();
        final List<String> steps = new ArrayList<>();
        final List<String> reranked = new ArrayList<>();
        final List<String> rerankSources = new ArrayList<>();

        private RagRetrievalService.Recall route(RagRecallMode mode) {
            return (space, query, filters, limit, remaining) -> {
                recalls.incrementAndGet();
                return data.get(space.spaceId()).stream().map(row -> row.get(mode))
                        .filter(hit -> ProjectionFilters.matches(hit.candidate().metadata(), filters))
                        .limit(limit).toList();
            };
        }

        private RagCandidateAuthorizationRpcService callback(RagSearchRequest request, RagReplayAuthorization auth,
                                                              JsonNode input, String temporaryKey) {
            return (check, proof, scope) -> {
                steps.add("permit");
                assertNotNull(input, "旧空间不应调用候选许可");
                RagBusinessContract.verifyCallback(check, proof, temporaryKey);
                auth.verifyPrivateScope(scope, check.search());
                assertEquals(request, check.search());
                var references = data.get(HISTORY).subList(0, 2).stream().map(row -> row.get(RagRecallMode.KEYWORD))
                        .map(hit -> {
                            var c = hit.candidate();
                            return new RagCandidateReference(c.documentId(), c.sourceType(), c.sourceId(),
                                    c.projectionVersion(), c.schemaVersion(), hit.contentHash());
                        }).toList();
                assertEquals(references, check.candidates());
                assertEquals(contract.privateMemory().required("conversationId").asText(), scope.conversationId());
                var readable = RagBusinessContract.strings(input.required("readable"));
                var ids = new ArrayList<>(references.stream().filter(r -> readable.contains(r.sourceId()))
                        .map(RagCandidateReference::documentId).toList());
                String id = request.requestId();
                switch (input.required("fault").asText()) {
                    case "WRONG_REQUEST" -> id += "-other";
                    case "OUTSIDE_POOL" -> ids.add("outside-pool");
                    case "UNAVAILABLE" -> throw new IllegalStateException("模拟许可服务不可用");
                    case "NONE" -> { }
                    default -> throw new AssertionError("未知故障");
                }
                return new RagCandidateAuthorizationResponse(1, id, ids);
            };
        }

        RagSearchResponse run(String space, boolean versioned, long actor, JsonNode input, RagFailurePolicy policy) {
            boolean privateSpace = HISTORY.equals(space);
            var auth = RagReplayAuthorization.memory(versioned, actor, privateSpace ? RagOperation.MEMORY_SEARCH : RagOperation.SEARCH);
            var sample = (ObjectNode) contract.privateMemory().required("search");
            sample.put("requestId", privateSpace ? input.required("requestId").asText() : "dev-memory-control");
            sample.put("spaceId", space);
            sample.put("failurePolicy", policy.name());
            var request = RagBusinessContract.dto(sample, RagSearchRequest.class).normalized();
            String temporaryKey = UUID.randomUUID().toString();
            var adapter = RagBusinessContract.memoryAuthorizer(callback(request, auth, input, temporaryKey), temporaryKey);
            var retrieval = new RagRetrievalService(fixture, route(RagRecallMode.KEYWORD), route(RagRecallMode.VECTOR),
                    (query, candidates, profile) -> {
                        steps.add("rerank");
                        candidates.forEach(c -> { reranked.add(c.content()); rerankSources.add(c.sourceId()); });
                        var scores = IntStream.range(0, candidates.size())
                                .mapToObj(i -> new RerankValidator.RankedIndex(i, 0.8)).toList();
                        return new RerankValidator().apply(candidates, scores, profile);
                    }, fixture.ledger::visible, adapter, 2);
            try {
                if (privateSpace) return auth.searchPrivate(fixture, retrieval, request);
                return auth.search(fixture, retrieval, request, RagReplayAuthorization.Scenario.VALID);
            } finally {
                retrieval.close();
            }
        }
    }

    private void assertSingle(Attempt attempt, RagSearchResponse response, String content) {
        assertEquals(2, attempt.recalls.get());
        assertEquals(List.of(content), attempt.reranked);
        assertFalse(response.degraded());
        assertEquals(List.of(content), response.candidates().stream().map(RagCandidate::content).toList());
        var candidate = response.candidates().get(0);
        var space = fixture.require(response.spaceId());
        assertTrue(space.returnFields().containsAll(candidate.metadata().keySet()));
        assertEquals(space.rerankProfile().scoringVersion(), candidate.scoringVersion());
        assertEquals(RagScoreKind.SEMANTIC_NORMALIZED, candidate.scoreKind());
        assertEquals(0.8, candidate.rawRerankScore());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void onlyActivePreferenceForSignedUser(boolean versioned) {
        var attempt = new Attempt();
        var response = attempt.run(PREFERENCE, versioned, 7, null, RagFailurePolicy.STRICT);
        assertEquals(List.of("rerank"), attempt.steps);
        assertSingle(attempt, response, ALLOWED);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void crossOwnerRejectedBeforeRecall(boolean versioned) {
        var attempt = new Attempt();
        long reads = fixture.ledgerReads();
        var error = assertThrows(RagException.class, () ->
                attempt.run(PREFERENCE, versioned, 8, null, RagFailurePolicy.STRICT));
        assertEquals(RagErrorCode.FORBIDDEN, error.code());
        assertEquals(0, attempt.recalls.get());
        assertEquals(reads, fixture.ledgerReads());
        assertTrue(attempt.steps.isEmpty());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void constraintDoesNotExerciseCandidateGrant(boolean versioned) {
        assertFalse(fixture.require(CONSTRAINT).candidateAuthorizationRequired());
        var attempt = new Attempt();
        var response = attempt.run(CONSTRAINT, versioned, 7, null, RagFailurePolicy.STRICT);
        assertEquals(List.of("rerank"), attempt.steps);
        assertSingle(attempt, response, "合成约束");
    }

    @ParameterizedTest
    @ValueSource(strings = {"memory.partial", "memory.withdrawn", "memory.wrongRequest", "memory.outsidePool", "memory.unavailable"})
    void verifyPrivateCallbackBeforeAnyBodyLeaves(String id) {
        assertTrue(fixture.require(HISTORY).candidateAuthorizationRequired());
        var expected = contract.expected(id);
        var bodies = new HashMap<String, String>();
        for (var block : contract.privateMemory().required("blocks")) bodies.put(block.required("id").asText(), block.required("body").asText());
        for (boolean versioned : List.of(false, true)) {
            for (var policy : RagFailurePolicy.values()) {
                var attempt = new Attempt();
                RagErrorCode error = null;
                List<RagCandidate> returned = List.of();
                try {
                    var response = attempt.run(HISTORY, versioned, 7, contract.input(id), policy);
                    assertFalse(response.degraded());
                    returned = response.candidates();
                    if (!returned.isEmpty()) assertSingle(attempt, response, bodies.get(returned.get(0).sourceId()));
                } catch (RagException failure) { error = failure.code(); }
                RagBusinessContract.assertMemory(expected, error, attempt.steps, attempt.rerankSources,
                        returned.stream().map(RagCandidate::sourceId).toList());
                assertEquals(2, attempt.recalls.get());
                assertEquals(RagBusinessContract.strings(expected.required("rerankSources")).stream().map(bodies::get).toList(), attempt.reranked);
            }
        }
    }
}
