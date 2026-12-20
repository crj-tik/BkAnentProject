package com.bkanent.rag.config;

import com.bkanent.common.rag.RagException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingOptions;
import org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration;
import org.springframework.ai.retry.autoconfigure.SpringAiRetryAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.*;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.time.Clock;
import java.util.*;

import static org.assertj.core.api.Assertions.*;

class SiliconFlowEmbeddingTest {
    private static final String APP = "src/main/resources/application.yml";
    private static final String NACOS = "../nacos/rag-service.yaml";
    private static final String MODEL = "BAAI/bge-m3";
    private static final ObjectMapper JSON = new ObjectMapper();

    private MockEnvironment environment(String path) throws IOException {
        var env = new MockEnvironment();
        new YamlPropertySourceLoader().load("source", new FileSystemResource(path))
                .forEach(env.getPropertySources()::addLast);
        return env;
    }

    @ParameterizedTest
    @ValueSource(strings = {APP, NACOS})
    void usesOnlyDedicatedKeyAndSendsTextWithTheOfficialSpringClient(String path) throws Exception {
        var env = environment(path).withProperty("SYSTEM_EMBEDDING_API_KEY", "unused")
                .withProperty("SYSTEM_MODEL_API_KEY", "unused");
        assertThat(env.getProperty("spring.ai.openai.api-key")).isEmpty();
        String key = UUID.randomUUID().toString();
        env.setProperty("SILICONFLOW_API_KEY", key);
        // 先生成合成输入和固定响应；请求在内存中终止，不读取真实凭据或访问外部接口。
        var texts = List.of("合成房源查询", "合成文档正文", "合成批量入库");
        var vector = new float[1024];
        vector[0] = 1f;
        byte[] fixture = JSON.writeValueAsBytes(Map.of("object", "list", "model", MODEL,
                "data", List.of(Map.of("index", 0, "embedding", vector, "object", "embedding")),
                "usage", Map.of("prompt_tokens", 4, "total_tokens", 4)));
        var seen = new ArrayList<String>();
        var client = RestClient.builder().requestFactory((uri, method) -> new MockClientHttpRequest(method, uri) {
            @Override protected ClientHttpResponse executeInternal() throws IOException {
                assertThat(method).isEqualTo(HttpMethod.POST);
                assertThat(uri.toString()).isEqualTo("https://api.siliconflow.cn/v1/embeddings");
                assertThat(getHeaders().getFirst(HttpHeaders.AUTHORIZATION)).isEqualTo("Bearer " + key);
                assertThat(getHeaders().getContentType().isCompatibleWith(MediaType.APPLICATION_JSON)).isTrue();
                var body = JSON.readTree(getBodyAsBytes());
                assertThat(body.path("model").asText()).isEqualTo(MODEL);
                assertThat(body.path("encoding_format").asText()).isEqualTo("float");
                assertThat(body.has("dimensions")).isFalse();
                assertThat(body.path("input").size()).isOne();
                // Spring AI 的文档格式器可能保留空的元数据分隔行，正文外不能带出字段值。
                seen.add(body.path("input").get(0).asText().strip());
                var response = new MockClientHttpResponse(fixture, HttpStatus.OK);
                response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
                return response;
            }
        });
        new ApplicationContextRunner(() -> {
            var context = new AnnotationConfigApplicationContext();
            context.setEnvironment(env);
            return context;
        }).withConfiguration(AutoConfigurations.of(SpringAiRetryAutoConfiguration.class,
                OpenAiEmbeddingAutoConfiguration.class))
                .withBean(RestClient.Builder.class, () -> client)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    var model = context.getBean(EmbeddingModel.class);
                    assertThat(model.embed(texts.get(0))).containsExactly(vector);
                    assertThat(model.embed(new Document(texts.get(1), Map.of("ownerId", "private"))))
                            .containsExactly(vector);
                    var documents = List.of(new Document(texts.get(2), Map.of("ownerId", "private")));
                    assertThat(model.embed(documents, EmbeddingOptions.builder().build(), List::of))
                            .singleElement().satisfies(result -> assertThat(result).containsExactly(vector));
                    assertThat(seen).containsExactlyElementsOf(texts);
                });
    }

    private ManagedRagSpaceRegistry registry(MockEnvironment env) {
        var properties = Binder.get(env).bind("rag", RagProperties.class).get();
        return new ManagedRagSpaceRegistry(properties, List::of, Clock.systemUTC());
    }

    @Test
    void everySpaceUsesAnIsolatedCollectionWithTheSameModelAndDimension() throws IOException {
        var env = environment(NACOS);
        var registry = registry(env);
        try {
            assertThat(registry.snapshot()).hasSize(33).allSatisfy(space -> {
                assertThat(space.embeddingModelVersion()).isEqualTo(MODEL);
                assertThat(space.dimension()).isEqualTo(1024);
                assertThat(registry.require(space.spaceId()).rerankProfile())
                        .isEqualTo(com.bkanent.rag.rerank.BgeRerankService.SILICONFLOW_PROFILE);
                assertThat(registry.require(space.spaceId()).vectorSchema().collection()).endsWith("_sf_bge_m3_v1");
            });
        } finally {
            registry.close();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"collection=rag_listing_knowledge_v1", "model-version=other",
            "model-version=BAAI/other", "dimension=768"})
    void cannotMixModelGenerationsOrDimensions(String change) throws IOException {
        var setting = change.split("=");
        var env = environment(NACOS).withProperty("rag.spaces[listing.knowledge].vector-schema." + setting[0], setting[1]);
        assertThatThrownBy(() -> registry(env)).isInstanceOf(RagException.class);
    }
}
