package com.bkanent.rag.evaluation;

import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.RagRetrievalRpcService;
import com.bkanent.rag.rerank.BgeRerankService;
import com.bkanent.rag.retrieval.RagRetrievalService;
import com.bkanent.rag.retrieval.RecallHit;
import com.bkanent.rag.storage.ElasticsearchProjectionStore;
import com.bkanent.rag.storage.ProjectionFilters;
import com.bkanent.rag.storage.RagSpaceDefinition;
import com.bkanent.rag.storage.SpringAiMilvusDocumentStore;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** T20 只替换存储和模型边界，直接走生产构造器的批读、分支派发、排除与重排。 */
final class ListingTrace {
    private final RagReplayFixture fixture;
    private final String query;
    private final Map<String, RagDataset.Revision> visible = new HashMap<>();
    private final String firstDocument;
    private final String neighborhood;
    private final List<String> revocationChecks = new ArrayList<>();
    private volatile boolean withdrawn;
    private volatile Call current;
    private int rejected;
    private int expanded;
    private int modes;
    private int faults;

    ListingTrace(RagReplayFixture fixture, RagDataset.Listing[] homes, String query, Map<String, String> config) {
        this.fixture = fixture;
        this.query = query;
        neighborhood = query.substring(1, query.indexOf("同一套房"));
        var hits = fixture.recall(RagRecallMode.KEYWORD, query,
                List.of(new RagFilter("active", RagFilterOperator.EQ, RagValue.bool(true))), 500);
        var first = hits.get(0).candidate();
        firstDocument = first.documentId();
        // 按开发库原始状态独立确定可见版本，避免拿被测账本的结论作为期望。
        for (var home : homes) {
            if (!home.state().equals("VISIBLE")) continue;
            var revision = home.history().get(home.history().size() - 1);
            if (revision.document().attributes().get("title").scalar().startsWith(neighborhood + "·")) {
                visible.put(home.documentId(), revision);
            }
        }
        assertEquals(4, visible.size());
        assertTrue(visible.containsKey(firstDocument));
        assertTrue(visible.containsKey(hits.get(1).candidate().documentId()));
        assertTrue(hits.size() > visible.size());
        config.put("allowed", first.sourceId());
        config.put("outside", hits.get(1).candidate().sourceId());
        assertNotEquals(first.sourceId(), config.get("outside"));
    }

    RagRetrievalService enhanced(RagRetrievalService.Recall keyword, RagRetrievalService.Recall vector,
                                 RagRetrievalService.Rerank rerank, RagRetrievalService.CandidateAuthorizer permit) {
        var es = mock(ElasticsearchProjectionStore.class);
        var milvus = mock(SpringAiMilvusDocumentStore.class);
        var model = mock(BgeRerankService.class);
        var ledger = spy(fixture.ledger);
        doAnswer(c -> {
            var call = Objects.requireNonNull(current);
            if (call.checks.incrementAndGet() == 2 && call.is("fault-ledger")) {
                throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
            }
            return c.callRealMethod();
        }).when(ledger).visibleBatch(anyString(), anyList(), any(Runnable.class));
        when(es.search(any(), anyString(), anyList(), anyInt(), any())).thenAnswer(c ->
                recall(RagRecallMode.KEYWORD, keyword, c.getArgument(0), c.getArgument(1), c.getArgument(2),
                        c.getArgument(3), Set.of()));
        when(es.searchExcluding(any(), anyString(), anyList(), anyInt(), any(), anySet())).thenAnswer(c ->
                recall(RagRecallMode.KEYWORD, keyword, c.getArgument(0), c.getArgument(1), c.getArgument(2),
                        c.getArgument(3), c.getArgument(5)));
        when(milvus.search(any(), anyString(), anyList(), anyInt())).thenAnswer(c ->
                recall(RagRecallMode.VECTOR, vector, c.getArgument(0), c.getArgument(1), c.getArgument(2),
                        c.getArgument(3), Set.of()));
        when(milvus.searchExcluding(any(), anyString(), anyList(), anyInt(), anySet())).thenAnswer(c ->
                recall(RagRecallMode.VECTOR, vector, c.getArgument(0), c.getArgument(1), c.getArgument(2),
                        c.getArgument(3), c.getArgument(4)));
        when(model.rerank(anyString(), anyList(), any())).thenAnswer(c -> {
            String text = c.getArgument(0);
            List<RagCandidate> pool = c.getArgument(1);
            var call = current;
            if (call != null) call.rerank(text, pool);
            var result = rerank.apply(text, pool, c.getArgument(2));
            // 在重排和返回前的身份复核之间撤回账号，不能提前拒绝来代替复核。
            if (call != null && call.request.requestId().equals("t20-withdraw")) withdrawn = true;
            return result;
        });
        return new RagRetrievalService(fixture, es, milvus, model, ledger, permit, 4, "batch-v1", "gap-v1");
    }

    private List<RecallHit> recall(RagRecallMode mode, RagRetrievalService.Recall other, RagSpaceDefinition space,
                                   String text, List<RagFilter> filters, int limit, Set<String> excluded) {
        if (!RagDataset.SPACE.equals(space.spaceId())) {
            assertNull(current);
            assertTrue(excluded.isEmpty());
            return other.search(space, text, filters, limit, Duration.ZERO);
        }
        var call = Objects.requireNonNull(current);
        assertEquals(call.filters, filters);
        call.branches.add(new Branch(mode, text, limit, Set.copyOf(excluded)));
        if (mode == RagRecallMode.KEYWORD && call.is("fault-timeout") && !excluded.isEmpty()) {
            throw new RagException(RagErrorCode.TIMEOUT);
        }
        if (mode == RagRecallMode.VECTOR) {
            if (call.is("fault-vector")) throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
            if (call.is("fault-denied")) throw new RagException(RagErrorCode.FORBIDDEN);
        }
        // 模式矩阵保留完整投影和旧修订。领域补取等用例固定稀疏首轮，补检按实际排除集查询。
        return fixture.recall(mode, text, filters, 500).stream()
                .filter(hit -> !call.sparse || !excluded.isEmpty() || firstDocument.equals(hit.candidate().documentId()))
                .filter(hit -> !excluded.contains(hit.candidate().documentId())).limit(limit).toList();
    }

    RagRetrievalRpcService observe(RagRetrievalRpcService provider) {
        return (request, signature, token, scope) -> {
            if (!RagDataset.SPACE.equals(request.spaceId())) return provider.search(request, signature, token, scope);
            // 旧端逐个发起 RPC。两个召回线程只记录本请求的实际调用，拒绝跨请求复用。
            assertNull(current);
            var call = new Call(request, scope);
            current = call;
            long reads = fixture.ledgerReads();
            try {
                var response = provider.search(request, signature, token, scope);
                for (var candidate : response.candidates()) checkVersion(candidate);
                if (request.requestId().startsWith("mode-")) {
                    assertEquals(visible.keySet(), new HashSet<>(response.candidates().stream()
                            .map(RagCandidate::documentId).toList()));
                }
                return response;
            } finally {
                current = null;
                if (request.requestId().startsWith("reject-")) {
                    assertTrue(call.branches.isEmpty());
                    assertEquals(0, call.ranks.get());
                    assertEquals(0, call.checks.get());
                    assertEquals(reads, fixture.ledgerReads());
                    rejected++;
                } else {
                    if (request.requestId().startsWith("mode-")) modes++;
                    if (request.requestId().startsWith("fault-")) faults++;
                    else if (call.gap) expanded++;
                    call.check(fixture.ledgerReads() - reads);
                }
            }
        };
    }

    private void checkVersion(RagCandidate candidate) {
        var original = visible.get(candidate.documentId());
        assertNotNull(original);
        assertEquals(original.revision(), candidate.projectionVersion());
        assertEquals(original.document().sourceId(), candidate.sourceId());
        assertEquals(original.document().content(), candidate.content());
    }

    boolean accountActive(String caller) {
        if (!withdrawn) return true;
        revocationChecks.add(caller);
        return false;
    }

    void verify(boolean versioned) {
        assertEquals(List.of(versioned ? "listing-master-service" : "rag-service"), revocationChecks);
        assertEquals(12, modes);
        assertEquals(4, rejected);
        assertEquals(6, faults);
        // 两次领域检索、一个模式、受限及空交集、返回前撤权。
        assertEquals(6, expanded);
        System.out.printf("T20 versioned=%s modes=%d rejectedBeforeRecall=%d gapRequests=%d faults=%d revokedAt=%s PASS%n",
                versioned, modes, rejected, expanded, faults, revocationChecks.get(0));
    }

    private record Branch(RagRecallMode mode, String text, int limit, Set<String> excluded) { }

    private final class Call {
        final RagSearchRequest request;
        final List<RagFilter> filters = new ArrayList<>();
        final Queue<Branch> branches = new ConcurrentLinkedQueue<>();
        final AtomicInteger ranks = new AtomicInteger();
        final AtomicInteger checks = new AtomicInteger();
        final boolean gap;
        final boolean sparse;

        Call(RagSearchRequest request, RagAuthorizationScope scope) {
            this.request = request;
            gap = request.failurePolicy() == RagFailurePolicy.STRICT
                    && request.requestedMode() == RagSearchMode.HYBRID_RERANK && query.equals(request.query());
            sparse = gap && !request.requestId().startsWith("mode-");
            if (!scope.businessWideRead() && !scope.allowedResourceIds().isEmpty()) {
                filters.add(new RagFilter("listingId", RagFilterOperator.IN, RagValue.strings(scope.allowedResourceIds())));
            }
            filters.add(new RagFilter("active", RagFilterOperator.EQ, RagValue.bool(true)));
            filters.addAll(request.filters());
        }

        boolean is(String id) { return id.equals(request.requestId()); }

        void rerank(String text, List<RagCandidate> pool) {
            assertEquals(request.query(), text);
            assertEquals(1, ranks.incrementAndGet());
            assertFalse(pool.isEmpty());
            for (var doc : pool) {
                assertTrue(ProjectionFilters.matches(doc.metadata(), filters));
                checkVersion(doc);
            }
            if (is("fault-rerank")) throw new RagException(RagErrorCode.RERANK_PROTOCOL_ERROR);
            if (is("fault-profile")) throw new RagException(RagErrorCode.SCORING_PROFILE_MISMATCH);
        }

        void check(long reads) {
            boolean empty = is("t20-outside");
            boolean stopped = is("fault-denied") || is("fault-timeout") || is("fault-ledger");
            assertEquals(request.semanticRerank() && !empty && !stopped ? 1 : 0, ranks.get());
            assertEquals(gap ? (is("fault-timeout") ? 1 : 2) : 0, checks.get());
            if (is("fault-denied")) assertEquals(0, reads);
            for (var mode : RagRecallMode.values()) {
                var sent = branches.stream().filter(b -> b.mode() == mode).toList();
                Integer cap = mode == RagRecallMode.KEYWORD ? request.recall().keywordCandidates()
                        : request.recall().vectorCandidates();
                if (cap == null) {
                    assertTrue(sent.isEmpty());
                    continue;
                }
                if (!gap) {
                    int attempts = is("fault-vector") && mode == RagRecallMode.VECTOR ? 2 : 1;
                    assertEquals(Collections.nCopies(attempts, new Branch(mode, request.query(), cap, Set.of())), sent);
                    continue;
                }
                // 关键词补查先超时，允许调度器在向量补查启动前取消它，仍须核对已发分支。
                boolean cancelled = is("fault-timeout") && mode == RagRecallMode.VECTOR && sent.size() == 4;
                var texts = List.of(query, neighborhood + " 交通", neighborhood + " 学区", neighborhood + " 装修", query);
                assertEquals(cancelled ? texts.subList(0, 4) : texts, sent.stream().map(Branch::text).toList());
                int factor = cap * 15 / 100, reserve = cap / 10;
                var limits = List.of(cap - 3 * factor - reserve, factor, factor, factor, reserve);
                assertEquals(cancelled ? limits.subList(0, 4) : limits, sent.stream().map(Branch::limit).toList());
                assertTrue(sent.subList(0, 4).stream().allMatch(b -> b.excluded().isEmpty()));
                if (cancelled) continue;
                var expected = empty ? Set.of() : sparse ? Set.of(firstDocument) : visible.keySet();
                assertEquals(expected, sent.get(4).excluded());
            }
            if (gap) assertEquals(empty ? 0 : stopped ? 1 : 2, reads);
        }
    }
}
