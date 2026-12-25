package com.bkanent.rag.model;

import com.bkanent.common.rag.*;
import com.bkanent.rag.config.*;
import com.bkanent.rag.index.*;
import com.bkanent.rag.rerank.BgeRerankService;
import com.bkanent.rag.security.http.*;
import com.bkanent.rag.storage.*;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import static com.bkanent.rag.model.SelfHostedModelsTest.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class ListingRestartTest {
    private static final String SPACE = "listing.knowledge";
    private static final String SHA = SelfHostedModels.vectorDigest(new float[]{.6f, .8f});
    private final DataSource db = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
    private final JdbcTemplate sql = new JdbcTemplate(db);
    private final ElasticsearchProjectionStore keyword = mock(ElasticsearchProjectionStore.class);
    private final SpringAiMilvusDocumentStore vector = mock(SpringAiMilvusDocumentStore.class);
    private final Map<String, IndexSink.StoredRevision> textRows = new ConcurrentHashMap<>();
    private final Map<String, IndexSink.StoredRevision> vectorRows = new ConcurrentHashMap<>();
    private final RagIndexEvent first = event("first", "one", 1, false);
    private String proof;
    private final RestClient.Builder client = RestClient.builder().requestFactory((uri, method) -> {
        throw new AssertionError("重启核对不得调用模型");
    });

    @BeforeEach void prepare() throws IOException {
        // 仅在 H2 中用生产建表语句及新迁移的两列；真实环境由受管清单独立执行。
        String ddl = Files.readString(Path.of("../sql/migrations/20261012_rag_control.sql"))
                .replaceAll("(?m)^--.*$", "").replaceAll("CREATE DATABASE[^;]*;|USE bk_rag;", "")
                .replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin", "");
        for (String statement : ddl.split(";")) if (!statement.isBlank()) sql.execute(statement);
        String migration = Files.readString(Path.of("../sql/migrations/20261224_rag_listing_binding.sql"));
        String columns = migration.split("'ALTER TABLE rag_document_state ")[1].split("'")[0];
        for (String column : columns.split(", ")) {
            sql.execute("ALTER TABLE rag_document_state " + column.replace(" CHARACTER SET ascii COLLATE ascii_bin", ""));
        }
        var fixture = new SelfHostedModelsTest();
        fixture.round(VECTORS, SCORES);
        fixture.round(VECTORS, SCORES);
        proof = ListingModelCheck.verify(fixture.models, fixture.plan).token();
        fixture.http.verify();
        when(keyword.backend()).thenReturn(IndexSink.Backend.KEYWORD);
        when(vector.backend()).thenReturn(IndexSink.Backend.VECTOR);
        when(keyword.listingCount(any())).thenAnswer(call -> (long) textRows.size());
        when(vector.listingCount(any())).thenAnswer(call -> (long) vectorRows.size());
        when(keyword.inspect(eq(SPACE), anyString())).thenAnswer(call -> Optional.ofNullable(textRows.get(call.getArgument(1))));
        when(vector.inspect(eq(SPACE), anyString())).thenAnswer(call -> Optional.ofNullable(vectorRows.get(call.getArgument(1))));
        doAnswer(call -> {
            IndexDocument d = call.getArgument(0);
            textRows.put(d.documentId(), new IndexSink.StoredRevision(d.revision(), d.contentHash(), false));
            return null;
        }).when(keyword).upsert(any());
        when(vector.upsertWithDigest(any())).thenAnswer(call -> {
            IndexDocument d = call.getArgument(0);
            vectorRows.put(d.documentId(), new IndexSink.StoredRevision(d.revision(), d.contentHash(), false, SHA));
            return SHA;
        });
        doAnswer(call -> textRows.remove(((IndexDocument) call.getArgument(0)).documentId())).when(keyword).delete(any());
        doAnswer(call -> vectorRows.remove(((IndexDocument) call.getArgument(0)).documentId())).when(vector).delete(any());
    }

    private ApplicationContextRunner instance(String mode) throws IOException {
        var env = manifest().withProperty("RAG_LISTING_VERIFIED_PAIR", proof)
                .withProperty("rag.listing-models.ledger-mode", mode);
        for (String service : List.of("LISTING", "AGENT", "MEMORY")) {
            env.setProperty(service + "_RAG_RPC_SECRET", UUID.randomUUID().toString());
        }
        new YamlPropertySourceLoader().load("defaults", new FileSystemResource("../nacos/rag-service.yaml"))
                .forEach(env.getPropertySources()::addLast);
        return new ApplicationContextRunner(() -> {
            var ctx = new AnnotationConfigApplicationContext();
            ctx.setEnvironment(env);
            return ctx;
        }).withUserConfiguration(RagRuntimeConfiguration.class, BgeRerankService.class)
                .withBean(DataSource.class, () -> db)
                .withBean(ElasticsearchProjectionStore.class, () -> keyword)
                .withBean(SpringAiMilvusDocumentStore.class, () -> vector)
                .withBean("openAiEmbeddingModel", EmbeddingModel.class, () -> mock(EmbeddingModel.class))
                .withBean("ragProtectedRestClientBuilder", RestClient.Builder.class, () -> client)
                .withBean(RagEndpointPolicy.class, () -> new RagHttpTransportConfiguration(env).ragEndpointPolicy(env));
    }

    private static RagIndexEvent event(String eventId, String id, long version, boolean deleted) {
        var op = deleted ? RagIndexOperation.DELETE : RagIndexOperation.UPSERT;
        var document = deleted ? null : new RagDocument("listing", id, "房源 " + id + " " + version,
                Map.of("listingId", RagValue.string(id), "active", RagValue.bool(true)));
        return new RagIndexEvent(1, "req", eventId, SPACE, id, version, "1", op,
                RagCanonicalHash.documentHash(op, document), document, Instant.parse("2026-12-24T00:00:00Z"));
    }

    private void seed(int extra) throws IOException {
        instance("fresh").run(ctx -> {
            assertThat(ctx).hasNotFailed();
            var service = ctx.getBean(RagIndexService.class);
            var worker = ctx.getBean(RagIndexWorker.class);
            service.submit(first);
            worker.apply(SPACE, first.documentId());
            for (int i = 0; i < extra; i++) {
                service.submit(event("e" + i, "house" + i, 1, false));
                worker.apply(SPACE, "house" + i);
            }
            if (extra > 0) {
                service.submit(event("remove", "house0", 2, true));
                worker.apply(SPACE, "house0");
            }
            assertThat(service.submit(first).state()).isEqualTo(RagIndexState.APPLIED);
        });
        clearInvocations(keyword, vector);
    }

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
