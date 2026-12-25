package com.bkanent.rag.model;

import com.bkanent.common.rag.*;
import com.bkanent.rag.config.*;
import com.bkanent.rag.index.IndexSink;
import com.bkanent.rag.rerank.BgeRerankService;
import com.bkanent.rag.security.http.*;
import com.bkanent.rag.storage.*;
import io.milvus.client.MilvusServiceClient;
import io.milvus.grpc.*;
import io.milvus.param.R;
import io.milvus.param.dml.SearchParam;
import java.io.IOException;
import java.util.*;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingOptions;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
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
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class ListingModelSwitchTest {
    private static final String SPACE = "listing.knowledge";
    private final EmbeddingModel cloud = mock(EmbeddingModel.class);
    private final DataSource db = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
    private final JdbcTemplate jdbc = new JdbcTemplate(db);
    private final RestClient.Builder builder = RestClient.builder();
    private final MockRestServiceServer http = MockRestServiceServer.bindTo(builder).build();

    ListingModelSwitchTest() {
        jdbc.execute("CREATE TABLE rag_document_state (id INT, listing_binding_sha256 CHAR(64), listing_vector_sha256 CHAR(64))");
        jdbc.execute("CREATE TABLE rag_index_event (id INT)");
    }

    private ApplicationContextRunner application(MockEnvironment env) throws IOException {
        for (String service : List.of("LISTING", "AGENT", "MEMORY")) {
            env.setProperty(service + "_RAG_RPC_SECRET", UUID.randomUUID().toString());
        }
        new YamlPropertySourceLoader().load("defaults", new FileSystemResource("../nacos/rag-service.yaml"))
                .forEach(env.getPropertySources()::addLast);
        var keyword = mock(ElasticsearchProjectionStore.class);
        when(keyword.backend()).thenReturn(IndexSink.Backend.KEYWORD);
        return new ApplicationContextRunner(() -> {
            var context = new AnnotationConfigApplicationContext();
            context.setEnvironment(env);
            return context;
        }).withUserConfiguration(RagRuntimeConfiguration.class, BgeRerankService.class, SpringAiMilvusDocumentStore.class)
                .withBean(DataSource.class, () -> db)
                .withBean(ElasticsearchProjectionStore.class, () -> keyword)
                .withBean("openAiEmbeddingModel", EmbeddingModel.class, () -> cloud)
                .withBean("ragProtectedRestClientBuilder", RestClient.Builder.class, () -> builder)
                .withBean(RagEndpointPolicy.class, () -> new RagHttpTransportConfiguration(env).ragEndpointPolicy(env));
    }

    private void verifyDefault() throws IOException {
        application(new MockEnvironment()).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            var registry = ctx.getBean(ManagedRagSpaceRegistry.class);
            assertThat(registry.snapshot()).hasSize(33);
            var space = registry.require(SPACE);
            assertThat(space.rerankProfile()).isEqualTo(BgeRerankService.SILICONFLOW_PROFILE);
            assertThat(space.vectorSchema().collection()).isEqualTo("rag_listing_knowledge_sf_bge_m3_v1");
            assertThat(space.elasticsearchIndex()).isEqualTo("rag_listing_knowledge_v1");
            assertThat(ctx.getBean(ListingModelSwitch.class).models()).isNull();
        });
    }

    @Test @ExtendWith(OutputCaptureExtension.class)
    void switchAndRollbackUseDistinctRegistriesAndRealSpringAiVectorPath(CapturedOutput output) throws IOException {
        verifyDefault();
        var fixture = new SelfHostedModelsTest();
        fixture.round(VECTORS, SCORES);
        fixture.round(VECTORS, SCORES);
        var proof = ListingModelCheck.verify(fixture.models, fixture.plan);
        fixture.http.verify();
        var env = manifest().withProperty("RAG_LISTING_VERIFIED_PAIR", proof.token());
        var expected = plan(env);
        http.expect(requestTo(EMBED)).andRespond(withSuccess(VECTORS, MediaType.APPLICATION_JSON));
        http.expect(requestTo(RANK)).andRespond(withSuccess(SCORES, MediaType.APPLICATION_JSON));
        for (String input : List.of("document", "search", "search-error")) {
            http.expect(requestTo(EMBED)).andExpect(content().json("""
                    {"model":"listing-embedding-v1","encoding_format":"float","input":["%s"]}
                    """.formatted(input), true)).andRespond(withSuccess("""
                    {"model":"listing-embedding-v1","data":[{"index":0,"embedding":[0.6,0.8]}]}
                    """, MediaType.APPLICATION_JSON));
        }
        application(env).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            var registry = ctx.getBean(ManagedRagSpaceRegistry.class);
            assertThat(registry.snapshot()).hasSize(1);
            var space = registry.require(SPACE);
            var original = ctx.getBean(RagProperties.class).spaces().get(SPACE);
            assertThat(space.allowedClients()).isEqualTo(original.allowedClients());
            assertThat(space.limits()).isEqualTo(original.limits());
            assertThat(space.fields()).isEqualTo(original.fields());
            assertThat(space.searchRoles()).isEqualTo(original.searchRoles());
            assertThat(space.rerankProfile()).isEqualTo(expected.profile());
            assertThat(space.vectorSchema().modelVersion()).isEqualTo(expected.vectorVersion());
            assertThat(space.vectorSchema().collection()).isEqualTo(expected.target());
            assertThat(space.elasticsearchIndex()).isEqualTo(expected.target());
            assertThatThrownBy(() -> registry.require("memory.other")).hasMessageContaining("NOT_FOUND");
            ctx.getBean("embeddingCapability", RagCapabilityProbe.class).inspect(space);
            ctx.getBean("rerankCapability", RagCapabilityProbe.class).inspect(space);
            var model = ctx.getBean(EmbeddingModel.class);
            assertThat(model).isSameAs(ctx.getBean(ListingModelSwitch.class).models());
            var docs = List.of(new Document("document", Map.of("ownerId", "must-not-leak")));
            assertThat(model.embed(docs, EmbeddingOptions.builder().build(), List::of)).containsExactly(new float[]{.6f, .8f});
            // 用 SDK 替身核对实际搜索参数，禁止访问真实集合。
            var sdk = mock(MilvusServiceClient.class);
            when(sdk.search(any(SearchParam.class))).thenAnswer(call -> {
                SearchParam param = call.getArgument(0);
                assertThat(param.getCollectionName()).isEqualTo(expected.target());
                assertThat(param.getVectors()).isEqualTo(List.of(List.of(.6f, .8f)));
                return R.success(SearchResults.newBuilder().setStatus(Status.getDefaultInstance()).setResults(
                        SearchResultData.newBuilder().setNumQueries(1).setTopK(0).addTopks(0)).build());
            });
            var store = new SpringAiMilvusDocumentStore(registry, sdk, model);
            assertThatThrownBy(() -> store.verifySchema(original)).hasMessageContaining("embeddingModelVersion");
            assertThatThrownBy(() -> new SpringAiMilvusDocumentStore(registry, sdk, cloud).verifySchema(space))
                    .hasMessageContaining("embeddingModelVersion");
            verifyNoInteractions(sdk);
            when(sdk.withRetry(any(io.milvus.param.RetryParam.class))).thenReturn(sdk);
            when(sdk.withTimeout(anyLong(), any())).thenReturn(sdk);
            when(sdk.describeCollection(any())).thenReturn(R.success(collection()));
            for (var index : List.of(index("IP", "IVF_FLAT", IndexState.Finished),
                    index("COSINE", "FLAT", IndexState.Finished), index("COSINE", "IVF_FLAT", IndexState.InProgress))) {
                when(sdk.describeIndex(any())).thenReturn(R.success(index));
                assertThatThrownBy(() -> store.verifySchema(space)).hasMessageContaining("vectorIndex");
            }
            when(sdk.describeIndex(any())).thenReturn(R.success(index("COSINE", "IVF_FLAT", IndexState.Finished)));
            assertThat(store.search(space, "search", List.of(), 1)).isEmpty();
            verify(sdk).search(any(SearchParam.class));
            when(sdk.search(any(SearchParam.class))).thenThrow(new IllegalStateException("synthetic failure"));
            assertThatThrownBy(() -> store.search(space, "search-error", List.of(), 1)).isInstanceOf(RuntimeException.class);
            assertThat(org.slf4j.MDC.get(SelfHostedModels.SEARCH_ID)).isNull();
        });
        http.verify();
        var logs = output.getAll();
        var ids = java.util.regex.Pattern.compile("listing-vector search=([0-9a-f-]+) topK=1 status=started")
                .matcher(logs).results().map(match -> match.group(1)).toList();
        assertThat(ids).hasSize(2).doesNotHaveDuplicates();
        for (String id : ids) assertThat(logs).contains("stage=embedding search=" + id);
        assertThat(logs).contains("search=" + ids.get(0) + " status=returned count=0",
                "search=" + ids.get(1) + " status=failed", "valuesSha256=")
                .doesNotContain(env.getProperty("RAG_LISTING_EMBEDDING_API_KEY"), env.getProperty("RAG_LISTING_RERANK_API_KEY"),
                        "RAG synthetic listing diagnostic", "must-not-leak");
        verifyDefault();
        verifyNoInteractions(cloud);
    }

    private static KeyValuePair param(String key, String value) {
        return KeyValuePair.newBuilder().setKey(key).setValue(value).build();
    }

    private static DescribeCollectionResponse collection() {
        var schema = CollectionSchema.newBuilder()
                .addFields(FieldSchema.newBuilder().setName("doc_id").setDataType(DataType.VarChar)
                        .setIsPrimaryKey(true).addTypeParams(param("max_length", "64")))
                .addFields(FieldSchema.newBuilder().setName("embedding").setDataType(DataType.FloatVector)
                        .addTypeParams(param("dim", "2")))
                .addFields(FieldSchema.newBuilder().setName("content").setDataType(DataType.VarChar)
                        .addTypeParams(param("max_length", "32768")))
                .addFields(FieldSchema.newBuilder().setName("metadata").setDataType(DataType.JSON));
        return DescribeCollectionResponse.newBuilder().setSchema(schema).build();
    }

    private static DescribeIndexResponse index(String metric, String type, IndexState state) {
        return DescribeIndexResponse.newBuilder().addIndexDescriptions(IndexDescription.newBuilder()
                .setFieldName("embedding").setState(state).addParams(param("metric_type", metric))
                .addParams(param("index_type", type))).build();
    }

    @ParameterizedTest @ValueSource(strings = {"rag_document_state", "rag_index_event"})
    void existingLedgerBlocksStartupWithoutChangingIt(String table) throws IOException {
        var env = manifest();
        var plan = plan(env);
        env.setProperty("RAG_LISTING_VERIFIED_PAIR", plan.pair() + ("." + "f".repeat(64)).repeat(2));
        jdbc.update("INSERT INTO " + table + " (id) VALUES (1)");
        application(env).run(ctx -> assertThat(ctx.getStartupFailure()).hasRootCauseMessage("SPACE_NOT_READY (listingLedger)"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class)).isOne();
        http.verify();
        verifyNoInteractions(cloud);
    }

    @ParameterizedTest @ValueSource(strings = {"missing", "planOnly", "differentPair", "registry", "discovery", "orphan"})
    void unsafeOrPartialSelectionCannotStart(String reason) throws IOException {
        var env = manifest();
        String pair = plan(env).pair();
        env.setProperty("RAG_LISTING_VERIFIED_PAIR", pair + ("." + "a".repeat(64)).repeat(2));
        switch (reason) {
            case "missing" -> env.setProperty("RAG_LISTING_VERIFIED_PAIR", "");
            case "planOnly" -> env.setProperty("RAG_LISTING_VERIFIED_PAIR", pair);
            case "differentPair" -> env.setProperty("rag.listing-models.rerank.revision", "other");
            case "registry" -> env.setProperty("dubbo.registry.address", "shared");
            case "discovery" -> env.setProperty("spring.cloud.nacos.discovery.enabled", "true");
            case "orphan" -> env = new MockEnvironment().withProperty("RAG_LISTING_VERIFIED_PAIR", pair);
        }
        application(env).run(ctx -> assertThat(ctx.getStartupFailure()).hasRootCauseMessage("INVALID_ARGUMENT (listingModels)"));
        http.verify();
        verifyNoInteractions(cloud);
    }
}
