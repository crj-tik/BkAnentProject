package com.bkanent.rag.evaluation;

import com.bkanent.common.rag.*;
import com.bkanent.rag.evaluation.RagDataset.Listing;
import com.bkanent.rag.evaluation.RagDataset.Query;
import com.bkanent.rag.evaluation.RagDevBaseline.Window;
import com.bkanent.rag.rerank.BgeRerankService;
import com.bkanent.rag.rerank.RerankEndpoint;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration;
import org.springframework.ai.retry.autoconfigure.SpringAiRetryAutoConfiguration;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.annotation.Primary;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.*;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.net.URI;
import java.nio.file.*;
import java.time.*;
import java.util.*;

import static com.bkanent.rag.evaluation.RagDataset.JSON;
import static org.junit.jupiter.api.Assertions.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RagDevModelsTest {
    private final Clock clock = Clock.fixed(RagDataset.CLOCK, ZoneOffset.UTC);
    private Path data;
    private String query;
    private String document;
    private String forbidden;

    // 沿用原版的延迟委托和 Bean 名，确认采集器确实经过 Spring 装配。
    static class TestEmbeddingConfig {
        @Bean @Primary
        EmbeddingModel ragEmbeddingModel(@Lazy @Qualifier("openAiEmbeddingModel") EmbeddingModel target) {
            return target;
        }
    }

    @BeforeAll
    void data(@TempDir Path dir) throws IOException {
        data = dir.resolve("data");
        RagDataset.main(new String[]{data.toString(), "dev"});
        query = JSON.readValue(data.resolve("dev/queries.json").toFile(), Query[].class)[0].request().query();
        var homes = Arrays.asList(JSON.readValue(data.resolve("dev/listings.json").toFile(), Listing[].class));
        document = homes.stream().filter(h -> h.state().equals("VISIBLE")).findFirst().orElseThrow()
                .history().get(0).document().content();
        forbidden = homes.stream().filter(h -> !h.state().equals("VISIBLE")).findFirst().orElseThrow()
                .history().get(0).document().content();
    }

    @Test
    void bothOriginalClientsShareBudgetAndNeverForwardMetadata(@TempDir Path dir) throws Exception {
        Path journal = dir.resolve("attempts");
        var guard = new RagDevModels(data, journal, 5, clock, clock.instant().plusSeconds(10));
        var sent = new ArrayList<String>();
        String key = UUID.randomUUID().toString();
        var env = new MockEnvironment().withProperty("SILICONFLOW_API_KEY", key);
        new YamlPropertySourceLoader().load("rag", new FileSystemResource("../nacos/rag-service.yaml"))
                .forEach(env.getPropertySources()::addLast);
        var builder = RestClient.builder().requestFactory((uri, method) -> new MockClientHttpRequest(method, uri) {
            @Override protected MockClientHttpResponse executeInternal() throws IOException {
                assertFalse(getBodyAsString().contains("private"));
                sent.add(RagDataset.digest(getBodyAsBytes()));
                var result = uri.getPath().endsWith("/rerank")
                        ? Map.of("results", List.of(Map.of("index", 0, "relevance_score", .75)))
                        : Map.of("object", "list", "model", "BAAI/bge-m3", "data", List.of(
                                Map.of("index", 0, "object", "embedding", "embedding", new float[1024])));
                var response = new MockClientHttpResponse(JSON.writeValueAsBytes(result), HttpStatus.OK);
                response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
                return response;
            }
        });
        new ApplicationContextRunner(() -> {
            var ctx = new AnnotationConfigApplicationContext();
            ctx.setEnvironment(env);
            ctx.getBeanFactory().addBeanPostProcessor(guard);
            return ctx;
        }).withConfiguration(AutoConfigurations.of(SpringAiRetryAutoConfiguration.class,
                        OpenAiEmbeddingAutoConfiguration.class))
                .withUserConfiguration(TestEmbeddingConfig.class)
                .withBean("ragProtectedRestClientBuilder", RestClient.Builder.class, () -> builder)
                .run(ctx -> {
                    var model = ctx.getBean(EmbeddingModel.class);
                    assertEquals(1024, model.embed(new Document(document, Map.of("owner", "private"))).length);
                    guard.beginQuery(query);
                    assertEquals(1024, model.embed("RAG capability diagnostic").length);
                    assertEquals(1024, model.embed(query).length);
                    var rerank = new BgeRerankService(builder, new RerankEndpoint(BgeRerankService.SILICONFLOW_URI,
                            key, "BAAI/bge-reranker-v2-m3", RerankEndpoint.Protocol.SILICONFLOW));
                    var c = new RagCandidate("id", "listing", "1", document, 1, "1", List.of(RagRecallMode.VECTOR),
                            null, 1d, 1d, null, null, RagScoreKind.RANK_SINGLE, "rrf-v1", Map.of());
                    guard.expectRerank(query, List.of(c));
                    assertEquals(.75, rerank.rerank(query, List.of(c), BgeRerankService.SILICONFLOW_PROFILE)
                            .get(0).relevanceScore());
                    var evidence = guard.finishQuery(query, true);
                    guard.beginQuery(query);
                    model.embed(query);
                    var emptyPool = guard.finishQuery(query, false);
                    assertEquals(List.of(sent.get(2)), evidence.embeddingRequests());
                    assertEquals(List.of(sent.get(3)), evidence.rerankRequests());
                    assertEquals(List.of(RagDataset.digest(new byte[4096])), evidence.queryVectors());
                    assertEquals(evidence.queryVectors(), emptyPool.queryVectors());
                    assertEquals(evidence.embeddingRequests(), emptyPool.embeddingRequests());
                    assertTrue(emptyPool.rerankRequests().isEmpty());
                    for (String sensitive : List.of(key, query, document)) {
                        assertFalse(JSON.writeValueAsString(evidence).contains(sensitive));
                    }
                    assertThrows(RagException.class, () -> rerank.rerank(query, List.of(c),
                            BgeRerankService.SILICONFLOW_PROFILE));
                });
        assertEquals(new RagDevModels.Totals(4, 1), guard.totals());
        assertEquals(5, Files.readAllLines(journal).size());
        for (String sensitive : List.of(key, query, document)) assertFalse(Files.readString(journal).contains(sensitive));
    }

    @Test
    void vectorDigestPreservesFloatBitsAndPosition() {
        float[] vector = new float[1024];
        vector[0] = 1f;
        byte[] encoded = new byte[4096];
        encoded[0] = 0x3f;
        encoded[1] = (byte) 0x80;
        String first = RagDevModels.vectorDigest(vector);
        assertEquals(RagDataset.digest(encoded), first);
        vector[0] = Math.nextUp(1f);
        assertNotEquals(first, RagDevModels.vectorDigest(vector));
        vector[0] = 0;
        vector[1] = 1f;
        assertNotEquals(first, RagDevModels.vectorDigest(vector));
        vector[1] = Float.NaN;
        assertThrows(IllegalArgumentException.class, () -> RagDevModels.vectorDigest(vector));
        assertThrows(IllegalArgumentException.class, () -> RagDevModels.vectorDigest(new float[1023]));
    }

    @Test
    void missingOrCrossQuestionEvidenceCannotBeReused(@TempDir Path dir) throws IOException {
        var guard = new RagDevModels(data, dir.resolve("missing"), 2, clock, clock.instant().plusSeconds(10));
        guard.beginQuery(query);
        assertThrows(RagException.class, () -> guard.finishQuery(query, false));
        assertThrows(RagException.class, guard::checkWindow);
        var second = new RagDevModels(data, dir.resolve("other"), 2, clock, clock.instant().plusSeconds(10));
        var another = Arrays.stream(JSON.readValue(data.resolve("dev/queries.json").toFile(), Query[].class))
                .map(q -> q.request().query()).filter(text -> !text.equals(query)).findFirst().orElseThrow();
        second.beginQuery(another);
        var req = new MockClientHttpRequest(HttpMethod.POST, URI.create("https://api.siliconflow.cn/v1/embeddings"));
        assertThrows(RagException.class, () -> second.intercept(req, embedding(), (r, b) -> fail()));
        assertEquals(0, Files.size(dir.resolve("other")));
    }

    @Test
    void visibleDocumentsMustStillMatchTheActualPoolOrder(@TempDir Path dir) throws IOException {
        var guard = new RagDevModels(data, dir.resolve("swapped"), 2, clock, clock.instant().plusSeconds(10));
        var docs = Arrays.stream(JSON.readValue(data.resolve("dev/listings.json").toFile(), Listing[].class))
                .filter(home -> "VISIBLE".equals(home.state())).limit(2)
                .map(home -> home.history().get(0).document().content()).toList();
        var pool = docs.stream().map(text -> new RagCandidate(UUID.randomUUID().toString(), "listing", "1",
                text, 1, "1", List.of(RagRecallMode.VECTOR), null, 1d, 1d, null, null,
                RagScoreKind.RANK_SINGLE, "rrf-v1", Map.of())).toList();
        guard.beginQuery(query);
        guard.expectRerank(query, pool);
        var request = new MockClientHttpRequest(HttpMethod.POST, BgeRerankService.SILICONFLOW_URI);
        var bytes = JSON.writeValueAsBytes(Map.of("model", "BAAI/bge-reranker-v2-m3", "query", query,
                "documents", List.of(docs.get(1), docs.get(0)), "top_n", 2, "return_documents", false));
        assertThrows(RagException.class, () -> guard.intercept(request, bytes, (r, b) -> fail()));
        assertEquals(0, Files.size(dir.resolve("swapped")));
    }

    @Test
    void unknownTargetsBodiesAndInvisibleCandidatesFailBeforeSend(@TempDir Path dir) throws IOException {
        var request = new MockClientHttpRequest(HttpMethod.POST, BgeRerankService.SILICONFLOW_URI);
        for (String text : List.of(forbidden, "unknown")) {
            var guard = new RagDevModels(data, dir.resolve(UUID.randomUUID().toString()), 3, clock,
                    clock.instant().plusSeconds(20));
            var bytes = JSON.writeValueAsBytes(Map.of("model", "BAAI/bge-reranker-v2-m3", "query", query,
                    "documents", List.of(text), "top_n", 1, "return_documents", false));
            assertThrows(RagException.class, () -> guard.intercept(request, bytes, (r, b) -> fail()));
            assertThrows(RagException.class, guard::checkWindow);
            assertEquals(new RagDevModels.Totals(0, 0), guard.totals());
        }
        request.setURI(URI.create("https://example.invalid/v1/embeddings"));
        var guard = new RagDevModels(data, dir.resolve("unknown"), 3, clock, clock.instant().plusSeconds(20));
        assertThrows(RagException.class, () -> guard.intercept(request, embedding(), (r, b) -> fail()));
    }

    private byte[] embedding() throws IOException {
        return JSON.writeValueAsBytes(Map.of("model", "BAAI/bge-m3", "input", List.of(query), "encoding_format", "float"));
    }

    @Test
    void noRefundNoResumptionAndNoImplicitOutbound(@TempDir Path dir) throws IOException {
        Path path = dir.resolve("attempts");
        var now = clock.instant();
        var guard = new RagDevModels(data, path, 3, clock, now.plusSeconds(1));
        var req = new MockClientHttpRequest(HttpMethod.POST, URI.create("https://api.siliconflow.cn/v1/embeddings"));
        assertThrows(IOException.class, () -> guard.intercept(req, embedding(), (r, b) -> { throw new IOException(); }));
        assertThrows(RagException.class, () -> guard.intercept(req, embedding(), (r, b) -> fail()));
        assertEquals(1, Files.readAllLines(path).size());
        assertThrows(FileAlreadyExistsException.class, () -> new RagDevModels(data, path, 3, clock, now.plusSeconds(1)));
        var expired = new RagDevModels(data, dir.resolve("late"), 3, clock, now);
        assertThrows(RagException.class, () -> expired.intercept(req, embedding(), (r, b) -> fail()));
        var closed = new RagDevModels(data, dir.resolve("preflight"), 0, clock, now.plusSeconds(1));
        assertThrows(RagException.class, () -> closed.intercept(req, embedding(), (r, b) -> fail()));
    }

    @Test
    void explicitBoundedApprovalOnly() {
        Instant now = clock.instant();
        assertNull(Window.parse(new String[]{"PREFLIGHT"}, now));
        assertNull(Window.parse(new String[]{"VERIFY_LOADED"}, now));
        assertThrows(IllegalStateException.class, () -> Window.parse(new String[]{"VERIFY_LOADED", "other"}, now));
        String[] args = {"RAG-T05-001", "approved", "a".repeat(40), "1300",
                Long.toString(now.plusSeconds(7200).getEpochSecond()),
                "r01-exclusive+restore+index+lag+stale+dev-export+free-models"};
        assertEquals(1300, Window.parse(args, now).limit());
        for (int i = 0; i < args.length; i++) {
            var bad = args.clone();
            bad[i] = switch (i) {
                case 1 -> "../unknown";
                case 3 -> "1301";
                case 4 -> Long.toString(now.plusSeconds(7201).getEpochSecond());
                default -> "";
            };
            assertThrows(IllegalStateException.class, () -> Window.parse(bad, now));
        }
        assertThrows(IllegalStateException.class, () -> Window.parse(args, now.plusSeconds(7200)));
    }
}
