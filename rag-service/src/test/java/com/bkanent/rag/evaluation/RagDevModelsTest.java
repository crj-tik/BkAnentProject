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
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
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
        var guard = new RagDevModels(data, journal, 3, clock, clock.instant().plusSeconds(10));
        String key = UUID.randomUUID().toString();
        var env = new MockEnvironment().withProperty("SILICONFLOW_API_KEY", key);
        new YamlPropertySourceLoader().load("rag", new FileSystemResource("../nacos/rag-service.yaml"))
                .forEach(env.getPropertySources()::addLast);
        var builder = RestClient.builder().requestFactory((uri, method) -> new MockClientHttpRequest(method, uri) {
            @Override protected MockClientHttpResponse executeInternal() throws IOException {
                assertFalse(getBodyAsString().contains("private"));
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
                .withBean("ragProtectedRestClientBuilder", RestClient.Builder.class, () -> builder)
                .run(ctx -> {
                    var model = ctx.getBean(EmbeddingModel.class);
                    assertEquals(1024, model.embed(new Document(document, Map.of("owner", "private"))).length);
                    assertEquals(1024, model.embed(query).length);
                    var rerank = new BgeRerankService(builder, new RerankEndpoint(BgeRerankService.SILICONFLOW_URI,
                            key, "BAAI/bge-reranker-v2-m3", RerankEndpoint.Protocol.SILICONFLOW));
                    var c = new RagCandidate("id", "listing", "1", document, 1, "1", List.of(RagRecallMode.VECTOR),
                            null, 1d, 1d, null, null, RagScoreKind.RANK_SINGLE, "rrf-v1", Map.of());
                    assertEquals(.75, rerank.rerank(query, List.of(c), BgeRerankService.SILICONFLOW_PROFILE)
                            .get(0).relevanceScore());
                    assertThrows(RagException.class, () -> rerank.rerank(query, List.of(c),
                            BgeRerankService.SILICONFLOW_PROFILE));
                });
        assertEquals(new RagDevModels.Totals(2, 1), guard.totals());
        assertEquals(3, Files.readAllLines(journal).size());
        for (String sensitive : List.of(key, query, document)) assertFalse(Files.readString(journal).contains(sensitive));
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
