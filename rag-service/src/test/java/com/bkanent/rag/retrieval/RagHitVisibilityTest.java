package com.bkanent.rag.retrieval;

import com.bkanent.common.rag.*;
import com.bkanent.rag.index.RagIndexService;
import com.bkanent.rag.storage.RagSpaceDefinition;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.bkanent.rag.retrieval.RetrievalTestFixtures.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RagHitVisibilityTest {
    private final RagIndexService ledger = mock(RagIndexService.class);
    private final RagHitVisibility visibility = new RagHitVisibility(ledger, "batch-v1");
    private final RagSearchRequest query = request(true, RagFailurePolicy.STRICT);
    private final RecallHit keyword = hit("a", 2, RagRecallMode.KEYWORD);
    private final RecallHit vector = hit("a", .5, RagRecallMode.VECTOR);

    @Test
    void retainsOnlyMatchingHitsInTheirOriginalRoutes() {
        var mismatch = new RecallHit(keyword.candidate(), "wrong");
        var other = hit("b", .3, RagRecallMode.VECTOR);
        when(ledger.visibleBatch(query.spaceId(), List.of(keyword.candidate(), keyword.candidate(),
                vector.candidate(), other.candidate()))).thenReturn(List.of(true, true, false, true));
        var result = visibility.check(space(), query, List.of(mismatch, keyword), List.of(vector, other));
        assertEquals(List.of(keyword), result.keywords());
        assertEquals(List.of(other), result.vectors());
    }

    @Test
    void otherSpacesAndMemoryAuthorizationRemainOnPerHitChecks() {
        var definition = mock(RagSpaceDefinition.class);
        when(definition.spaceId()).thenReturn("memory.private");
        visibility.check(definition, query, List.of(keyword), List.of());
        verify(ledger).visible("memory.private", keyword.candidate());
        when(definition.spaceId()).thenReturn(query.spaceId());
        when(definition.candidateAuthorizationRequired()).thenReturn(true);
        visibility.check(definition, query, List.of(), List.of(vector));
        verify(ledger).visible(query.spaceId(), vector.candidate());
        verifyNoMoreInteractions(ledger);
    }

    @Test
    void privateHitsKeepIndependentDecisionsForTheSameDocumentInBothModes() {
        var definition = mock(RagSpaceDefinition.class);
        when(definition.spaceId()).thenReturn("memory.private");
        when(definition.candidateAuthorizationRequired()).thenReturn(true);
        var hits = List.of(keyword.candidate(), vector.candidate());
        when(ledger.visibleIndividually("memory.private", hits)).thenReturn(List.of(true, false));
        for (var mode : List.of("single", "batch-v1")) {
            var result = new RagHitVisibility(ledger, mode).check(definition, query, List.of(keyword), List.of(vector));
            assertEquals(List.of(keyword), result.keywords());
            assertTrue(result.vectors().isEmpty());
        }
        verify(ledger, times(2)).visibleIndividually("memory.private", hits);
        verifyNoMoreInteractions(ledger);
    }

    @Test
    void failedBatchStopsBeforeRerankWithoutRetryOrSingleReads() {
        when(ledger.visibleBatch(anyString(), anyList())).thenThrow(new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE));
        var reranker = mock(RagRetrievalService.Rerank.class);
        var service = new RagRetrievalService(registry(), (s, q, f, n, d) -> List.of(keyword),
                (s, q, f, n, d) -> List.of(vector), reranker, visibility, null, 2);
        try {
            var failure = assertThrows(RagException.class, () -> service.search(query, List.of()));
            assertEquals(RagErrorCode.DEPENDENCY_UNAVAILABLE, failure.code());
            verify(ledger).visibleBatch(query.spaceId(), List.of(keyword.candidate(), vector.candidate()));
            verifyNoMoreInteractions(ledger);
            verifyNoInteractions(reranker);
        } finally {
            service.close();
        }
    }
}
