package com.bkanent.rag.evaluation;

import com.bkanent.common.rag.*;
import com.bkanent.rag.rerank.RerankValidator;
import com.bkanent.rag.retrieval.RagRetrievalService;
import com.bkanent.rag.retrieval.RecallHit;
import com.bkanent.rag.storage.ProjectionFilters;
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
    private static final String DENIED = "已撤回的偏好";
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
        history("a", "7", "marketing", "marketing-agent", true, ALLOWED);
        history("b", "7", "marketing", "marketing-agent", true, DENIED);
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

    private enum Grant { PARTIAL, NONE, UNAVAILABLE, UNKNOWN_ID }

    private final class Attempt {
        final AtomicInteger recalls = new AtomicInteger();
        final List<String> steps = new ArrayList<>();
        final List<String> reranked = new ArrayList<>();

        private RagRetrievalService.Recall route(RagRecallMode mode) {
            return (space, query, filters, limit, remaining) -> {
                recalls.incrementAndGet();
                return data.get(space.spaceId()).stream().map(row -> row.get(mode))
                        .filter(hit -> ProjectionFilters.matches(hit.candidate().metadata(), filters))
                        .limit(limit).toList();
            };
        }

        private Set<String> permit(RagCandidateAuthorizationRequest check, MemoryRagAuthorizationScope scope,
                                   RagSearchRequest request, Grant grant) {
            steps.add("permit");
            assertEquals(request, check.search());
            assertEquals(RagCanonicalHash.requestHash(request), scope.requestHash());
            assertEquals("7", scope.ownerId());
            var expected = data.get(HISTORY).subList(0, 2).stream().map(row -> row.get(RagRecallMode.KEYWORD))
                    .map(hit -> {
                        var c = hit.candidate();
                        return new RagCandidateReference(c.documentId(), c.sourceType(), c.sourceId(),
                                c.projectionVersion(), c.schemaVersion(), hit.contentHash());
                    }).toList();
            assertEquals(2, check.candidates().size());
            assertEquals(Set.copyOf(expected), Set.copyOf(check.candidates()));
            return switch (grant) {
                case PARTIAL -> Set.of(expected.get(0).documentId());
                case NONE -> Set.of();
                case UNAVAILABLE -> throw new IllegalStateException("模拟许可服务不可用");
                case UNKNOWN_ID -> Set.of(expected.get(0).documentId(), "unknown");
            };
        }

        RagSearchResponse run(String space, boolean versioned, long actor, Grant grant, RagFailurePolicy policy) {
            var request = new RagSearchRequest(1, "dev-memory-" + grant, space, "交通", List.of(),
                    null, null, true, 10, 5, policy).normalized();
            var retrieval = new RagRetrievalService(fixture, route(RagRecallMode.KEYWORD), route(RagRecallMode.VECTOR),
                    (query, candidates, profile) -> {
                        steps.add("rerank");
                        candidates.forEach(c -> reranked.add(c.content()));
                        var scores = IntStream.range(0, candidates.size())
                                .mapToObj(i -> new RerankValidator.RankedIndex(i, 0.8)).toList();
                        return new RerankValidator().apply(candidates, scores, profile);
                    }, fixture.ledger::visible, (check, scope) -> permit(check, scope, request, grant), 2);
            try {
                if (HISTORY.equals(space)) {
                    var auth = RagReplayAuthorization.memory(versioned, actor, RagOperation.MEMORY_SEARCH);
                    return auth.searchPrivate(fixture, retrieval, request);
                }
                var auth = RagReplayAuthorization.memory(versioned, actor, RagOperation.SEARCH);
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
        var response = attempt.run(PREFERENCE, versioned, 7, Grant.UNAVAILABLE, RagFailurePolicy.STRICT);
        assertEquals(List.of("rerank"), attempt.steps);
        assertSingle(attempt, response, ALLOWED);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void crossOwnerRejectedBeforeRecall(boolean versioned) {
        var attempt = new Attempt();
        long reads = fixture.ledgerReads();
        var error = assertThrows(RagException.class, () ->
                attempt.run(PREFERENCE, versioned, 8, Grant.UNAVAILABLE, RagFailurePolicy.STRICT));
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
        var response = attempt.run(CONSTRAINT, versioned, 7, Grant.UNAVAILABLE, RagFailurePolicy.STRICT);
        assertEquals(List.of("rerank"), attempt.steps);
        assertSingle(attempt, response, "合成约束");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void permissionCheckedAfterFusionBeforeAnyRerank(boolean versioned) {
        assertTrue(fixture.require(HISTORY).candidateAuthorizationRequired());
        var attempt = new Attempt();
        var response = attempt.run(HISTORY, versioned, 7, Grant.PARTIAL, RagFailurePolicy.STRICT);
        assertEquals(List.of("permit", "rerank"), attempt.steps);
        assertSingle(attempt, response, ALLOWED);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void revokedPoolNeverReachesRerank(boolean versioned) {
        var attempt = new Attempt();
        var response = attempt.run(HISTORY, versioned, 7, Grant.NONE, RagFailurePolicy.STRICT);
        assertEquals(List.of("permit"), attempt.steps);
        assertTrue(response.candidates().isEmpty());
        assertTrue(attempt.reranked.isEmpty());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void brokenGrantCannotDegradeIntoUnfilteredResults(boolean versioned) {
        for (var grant : List.of(Grant.UNAVAILABLE, Grant.UNKNOWN_ID)) {
            for (var policy : RagFailurePolicy.values()) {
                var attempt = new Attempt();
                var error = assertThrows(RagException.class, () -> attempt.run(HISTORY, versioned, 7, grant, policy));
                assertEquals(RagErrorCode.DEPENDENCY_UNAVAILABLE, error.code());
                assertEquals(List.of("permit"), attempt.steps);
                assertTrue(attempt.reranked.isEmpty());
            }
        }
    }
}
