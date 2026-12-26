package com.bkanent.rag.model;

import com.bkanent.common.rag.*;
import com.bkanent.rag.config.*;
import com.bkanent.rag.index.*;
import java.io.IOException;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;

import static com.bkanent.rag.model.SelfHostedModelsTest.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class ListingRestartTest extends ListingLedgerFixture {

    @Test void readsAllPagesIncludingDeletesAndCanContinueWithoutReindexing() throws IOException {
        seed(33);
        var snapshot = sql.queryForList("SELECT * FROM rag_document_state ORDER BY document_id");
        assertThat(sql.queryForObject("SELECT COUNT(*) FROM rag_document_state WHERE listing_vector_sha256=?", Long.class, SHA)).isEqualTo(33L);
        instance("resume").run(ctx -> {
            assertThat(ctx).hasNotFailed();
            verify(keyword, times(2)).verifyListingPage(any(), anyMap());
            verify(vector, times(2)).verifyListingPage(any(), anyMap());
            verify(vector).verifyListingPage(any(), argThat(p -> p.containsKey("house0") && p.get("house0").deleted()));
            assertThat(sql.queryForList("SELECT * FROM rag_document_state ORDER BY document_id")).isEqualTo(snapshot);
            var service = ctx.getBean(RagIndexService.class);
            var worker = ctx.getBean(RagIndexWorker.class);
            assertThat(service.submit(first).state()).isEqualTo(RagIndexState.APPLIED);
            assertThat(worker.runBatch(10)).isZero();
            verify(vector, never()).upsertWithDigest(any());
            verify(keyword, never()).upsert(any());
            var next = event("second", "one", 2, false);
            assertThat(service.submit(next).state()).isEqualTo(RagIndexState.ACCEPTED);
            assertThat(sql.queryForObject("SELECT listing_vector_sha256 FROM rag_document_state WHERE document_id='one'", String.class)).isNull();
            worker.apply(SPACE, "one");
            assertThat(service.submit(next).state()).isEqualTo(RagIndexState.APPLIED);
            assertThat(service.submit(first).state()).isEqualTo(RagIndexState.STALE);
        });
        instance("resume").run(ctx -> assertThat(ctx).hasNotFailed());
    }

    @ParameterizedTest @ValueSource(strings = {
            "UPDATE rag_document_state SET listing_binding_sha256=NULL",
            "UPDATE rag_document_state SET listing_binding_sha256=REPEAT('c',64)",
            "UPDATE rag_document_state SET listing_vector_sha256=NULL",
            "UPDATE rag_document_state SET schema_version='other'",
            "UPDATE rag_document_state SET vector_applied_revision=0",
            "UPDATE rag_document_state SET keyword_applied_revision=2",
            "UPDATE rag_document_state SET state='RETRY_PENDING'",
            "UPDATE rag_document_state SET keyword_error='TIMEOUT'",
            "UPDATE rag_document_state SET vector_next_retry_at=CURRENT_TIMESTAMP",
            "UPDATE rag_document_state SET tombstone=TRUE",
            "UPDATE rag_index_event SET canonical_payload=NULL",
            "UPDATE rag_index_event SET canonical_payload=CONCAT(canonical_payload, '{}')",
            "UPDATE rag_index_event SET operation='DELETE'",
            "UPDATE rag_index_event SET content_hash=REPEAT('a',64)",
            "UPDATE rag_index_event SET payload_hash=REPEAT('a',64)",
            "UPDATE rag_index_event SET space_id='other'",
            "UPDATE rag_index_event SET document_id='foreign'",
            "UPDATE rag_document_state SET latest_event_id='missing'",
            "DELETE FROM rag_document_state",
            "DELETE FROM rag_index_event"})
    void corruptOrIncompleteLedgerFailsBeforeContactingStores(String mutation) throws IOException {
        seed(0);
        sql.update(mutation);
        var snapshot = sql.queryForList("SELECT * FROM rag_document_state");
        instance("resume").run(ctx -> assertThat(ctx).hasFailed());
        verify(keyword, never()).inspectSchema(any());
        verify(vector, never()).verifySchema(any());
        assertThat(sql.queryForList("SELECT * FROM rag_document_state")).isEqualTo(snapshot);
    }

    @Test void refusesEmptyResumeAndDifferentNumericalProof() throws IOException {
        instance("resume").run(ctx -> assertThat(ctx).hasFailed());
        seed(0);
        proof = proof.substring(0, 65) + "a".repeat(64) + proof.substring(129);
        instance("resume").run(ctx -> assertThat(ctx.getStartupFailure()).hasRootCauseMessage("SPACE_NOT_READY (listingBinding)"));
    }

    @ParameterizedTest @ValueSource(strings = {"missing", "extra", "concurrent", "unavailable", "replaced"})
    void noRepairOrReadyOnPhysicalDifferenceOrChangeDuringRestart(String problem) throws IOException {
        seed(0);
        switch (problem) {
            case "missing" -> textRows.clear();
            case "extra" -> vectorRows.put("unknown", vectorRows.get("one"));
            case "concurrent" -> doAnswer(call -> sql.update("UPDATE rag_document_state SET listing_vector_sha256=REPEAT('f',64)"))
                    .when(vector).verifyListingPage(any(), anyMap());
            case "unavailable" -> doThrow(new IllegalStateException("private")).when(vector).verifySchema(any());
            case "replaced" -> doThrow(new RagException(RagErrorCode.SPACE_NOT_READY)).when(keyword).verifyListingPage(any(), anyMap());
        }
        instance("resume").run(ctx -> assertThat(ctx).hasFailed());
        verify(vector, never()).upsertWithDigest(any());
        verify(keyword, never()).upsert(any());
        verify(vector, never()).delete(any());
        verify(keyword, never()).delete(any());
    }

    @Test void freshRequiresEmptyPhysicalTargetsBeforeFirstReadiness() throws IOException {
        instance("fresh").run(ctx -> {
            var space = ctx.getBean(ManagedRagSpaceRegistry.class).require(SPACE);
            var es = ctx.getBean("keywordCapability", RagCapabilityProbe.class);
            var milvus = ctx.getBean("vectorCapability", RagCapabilityProbe.class);
            when(keyword.listingCount(space)).thenReturn(1L, 0L);
            when(vector.listingCount(space)).thenReturn(1L, 0L);
            assertThatThrownBy(() -> es.inspect(space)).hasMessageContaining("listingKeywordCount");
            assertThatThrownBy(() -> milvus.inspect(space)).hasMessageContaining("listingVectorCount");
            es.inspect(space);
            milvus.inspect(space);
            es.inspect(space);
            milvus.inspect(space);
            verify(keyword, times(2)).listingCount(space);
            verify(vector, times(2)).listingCount(space);
        });
    }

    @Test void resumedSpaceCannotIgnoreChangedRerankResultsEvenForKeywordOnly() throws IOException {
        seed(0);
        var http = MockRestServiceServer.bindTo(client).build();
        http.expect(requestTo(EMBED)).andRespond(withSuccess(VECTORS, MediaType.APPLICATION_JSON));
        http.expect(requestTo(RANK)).andRespond(withSuccess(SCORES.replace("0.8", "0.79"), MediaType.APPLICATION_JSON));
        instance("resume").run(ctx -> {
            assertThat(ctx).hasNotFailed();
            var registry = ctx.getBean(ManagedRagSpaceRegistry.class);
            assertThat(registry.snapshot().get(0).ready()).isFalse();
            assertThat(registry.inspect("check", SPACE).ready()).isFalse();
            assertThatThrownBy(() -> registry.requireReady(SPACE, Set.of(RagStage.KEYWORD), RagFailurePolicy.ALLOW_DEGRADED))
                    .hasMessageContaining("SPACE_NOT_READY");
        });
        http.verify();
    }

    @ParameterizedTest @ValueSource(strings = {"listing_binding_sha256", "listing_vector_sha256"})
    void visibilityRequiresBindingAndConfirmedVectorAfterStartup(String column) throws IOException {
        seed(0);
        instance("resume").run(ctx -> {
            var service = ctx.getBean(RagIndexService.class);
            var hit = new RagCandidate("one", "listing", "one", first.document().content(), 1, "1",
                    List.of(RagRecallMode.KEYWORD), 1.0, null, null, null, null, RagScoreKind.RANK_SINGLE,
                    "sample", Map.of("contentHash", RagValue.string(first.contentHash())));
            assertThat(service.visible(SPACE, hit)).isTrue();
            assertThat(service.visibleBatch(SPACE, List.of(hit, hit))).containsExactly(true, true);
            assertThat(service.visibleIndividually(SPACE, List.of(hit, hit))).containsExactly(true, true);
            sql.update("UPDATE rag_document_state SET " + column + "=NULL");
            assertThat(service.visible(SPACE, hit)).isFalse();
            assertThat(service.visibleBatch(SPACE, List.of(hit, hit))).containsExactly(false, false);
            assertThat(service.visibleIndividually(SPACE, List.of(hit, hit))).containsExactly(false, false);
        });
    }

    @Test void refusesWriteAcknowledgementForDifferentVector() throws IOException {
        doReturn(Optional.of(new IndexSink.StoredRevision(1, first.contentHash(), false, "f".repeat(64))))
                .when(vector).inspect(SPACE, "one");
        instance("fresh").run(ctx -> {
            var service = ctx.getBean(RagIndexService.class);
            service.submit(first);
            ctx.getBean(RagIndexWorker.class).apply(SPACE, "one");
            var status = service.submit(first);
            assertThat(status.state()).isEqualTo(RagIndexState.RETRY_PENDING);
            assertThat(status.vector().appliedRevision()).isZero();
            assertThat(sql.queryForObject("SELECT listing_vector_sha256 FROM rag_document_state", String.class)).isNull();
        });
        instance("resume").run(ctx -> assertThat(ctx).hasFailed());
    }
}
