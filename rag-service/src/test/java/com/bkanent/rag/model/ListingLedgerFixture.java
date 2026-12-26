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
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.client.RestClient;

import static com.bkanent.rag.model.SelfHostedModelsTest.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

abstract class ListingLedgerFixture {
    static final String SPACE = "listing.knowledge";
    static final String SHA = PairedRagModels.vectorDigest(new float[]{.6f, .8f});
    final DataSource db = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
    final JdbcTemplate sql = new JdbcTemplate(db);
    final ElasticsearchProjectionStore keyword = mock(ElasticsearchProjectionStore.class);
    final SpringAiMilvusDocumentStore vector = mock(SpringAiMilvusDocumentStore.class);
    final Map<String, IndexSink.StoredRevision> textRows = new ConcurrentHashMap<>();
    final Map<String, IndexSink.StoredRevision> vectorRows = new ConcurrentHashMap<>();
    final RagIndexEvent first = event("first", "one", 1, false);
    String proof;
    final RestClient.Builder client = RestClient.builder().requestFactory((uri, method) -> {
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

    ApplicationContextRunner instance(String mode) throws IOException {
        var env = manifest().withProperty("RAG_LISTING_VERIFIED_PAIR", proof)
                .withProperty("rag.listing-models.ledger-mode", mode);
        return instance(env);
    }

    ApplicationContextRunner instance(MockEnvironment env) throws IOException {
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

    static RagIndexEvent event(String eventId, String id, long version, boolean deleted) {
        var op = deleted ? RagIndexOperation.DELETE : RagIndexOperation.UPSERT;
        var document = deleted ? null : new RagDocument("listing", id, "房源 " + id + " " + version,
                Map.of("listingId", RagValue.string(id), "active", RagValue.bool(true)));
        return new RagIndexEvent(1, "req", eventId, SPACE, id, version, "1", op,
                RagCanonicalHash.documentHash(op, document), document, Instant.parse("2026-12-24T00:00:00Z"));
    }

    void seed(int extra) throws IOException {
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
}
