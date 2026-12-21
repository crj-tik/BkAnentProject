package com.bkanent.rag.security.http;

import com.bkanent.common.rag.RagCandidate;
import com.bkanent.common.rag.RagException;
import com.bkanent.common.rag.RagRecallMode;
import com.bkanent.common.rag.RagScoreKind;
import com.bkanent.rag.rerank.BgeRerankService;
import com.bkanent.rag.rerank.RerankEndpoint;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.client5.http.io.ConnectionEndpoint;
import org.apache.hc.client5.http.io.LeaseRequest;
import org.apache.hc.core5.http.ClassicHttpRequest;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.hc.core5.http.message.BasicClassicHttpResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.retry.autoconfigure.SpringAiRetryAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RagModelProbeGateTest {
    private static final String BASE = "https://api.siliconflow.cn";
    private static final String EMBED = BASE + "/v1/embeddings";
    private static final String RERANK = BASE + "/v1/rerank";
    private static final String TEXT = "RAG capability diagnostic";
    private static final String EMBED_BODY = "{\"model\":\"BAAI/bge-m3\",\"encoding_format\":\"float\",\"input\":[\"" + TEXT + "\"]}";
    private static final String RERANK_BODY = "{\"model\":\"BAAI/bge-reranker-v2-m3\",\"query\":\"" + TEXT
            + "\",\"documents\":[\"" + TEXT + "\"],\"return_documents\":false,\"top_n\":1}";
    private final PoolingHttpClientConnectionManager manager = mock(PoolingHttpClientConnectionManager.class);
    private final java.util.concurrent.ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    private org.apache.hc.client5.http.impl.classic.CloseableHttpClient http;
    @TempDir Path dir;

    @AfterEach void close() throws IOException {
        scheduler.shutdownNow();
        if (http != null) http.close();
    }

    private RestClient.Builder builder(String path) {
        var env = new MockEnvironment();
        if (path != null) env.setProperty(RagModelBudget.CONFIG, path);
        var config = new RagHttpTransportConfiguration(env);
        var policy = new RagEndpointPolicy();
        http = config.ragProtectedHttpClient(policy, manager);
        return config.ragProtectedRestClientBuilder(http, policy, scheduler);
    }

    @Test
    void productionClientsSerializeBothDiagnosticsAndReserveBeforeTheWire() throws Exception {
        Path ledger = Files.writeString(dir.resolve("slots"), "1".repeat(130) + "00");
        var rest = builder(ledger.toString());
        var lease = mock(LeaseRequest.class);
        var endpoint = mock(ConnectionEndpoint.class);
        when(manager.lease(any(), any(), any(), any())).thenReturn(lease);
        when(lease.get(any())).thenReturn(endpoint);
        when(endpoint.isConnected()).thenReturn(true);
        var calls = new AtomicInteger();
        var json = new ObjectMapper();
        when(endpoint.execute(anyString(), any(), any(ConnectionEndpoint.RequestExecutor.class), any())).thenAnswer(call -> {
            ClassicHttpRequest sent = call.getArgument(1);
            assertEquals(130 + calls.incrementAndGet(), RagModelBudget.consumed(ledger));
            assertEquals("Bearer fixture", sent.getFirstHeader("Authorization").getValue());
            assertEquals("api.siliconflow.cn", sent.getFirstHeader("Host").getValue());
            assertEquals("application/json", ContentType.parse(sent.getFirstHeader("Content-Type").getValue()).getMimeType());
            assertEquals(sent.getEntity().getContentLength(), Long.parseLong(sent.getFirstHeader("Content-Length").getValue()));
            boolean embed = sent.getPath().equals("/v1/embeddings");
            assertEquals(json.readTree(embed ? EMBED_BODY : RERANK_BODY), json.readTree(sent.getEntity().getContent()));
            BasicClassicHttpResponse response = new BasicClassicHttpResponse(200);
            response.setHeader("Content-Type", "application/json");
            response.setEntity(new StringEntity(embed ? """
                    {"object":"list","model":"BAAI/bge-m3","data":[{"object":"embedding","index":0,"embedding":[0.5]}],
                     "usage":{"prompt_tokens":1,"total_tokens":1}}
                    """ : "{\"results\":[{\"index\":0,\"relevance_score\":0.5}]}", ContentType.APPLICATION_JSON));
            return response;
        });
        new ApplicationContextRunner().withBean(RestClient.Builder.class, () -> rest)
                .withConfiguration(AutoConfigurations.of(OpenAiEmbeddingAutoConfiguration.class, SpringAiRetryAutoConfiguration.class))
                .withPropertyValues("spring.ai.openai.api-key=fixture", "spring.ai.openai.base-url=" + BASE,
                        "spring.ai.openai.embedding.options.model=BAAI/bge-m3", "spring.ai.openai.embedding.options.encoding-format=float",
                        "spring.ai.retry.max-attempts=1")
                .run(context -> assertEquals(1, context.getBean(OpenAiEmbeddingModel.class).embed(TEXT).length));
        var profile = BgeRerankService.SILICONFLOW_PROFILE;
        var service = new BgeRerankService(rest, new RerankEndpoint(BgeRerankService.SILICONFLOW_URI,
                "fixture", profile.modelVersion(), RerankEndpoint.Protocol.SILICONFLOW));
        var diagnostic = new RagCandidate("diagnostic", "diagnostic", "diagnostic", TEXT, 1, "schema", List.of(RagRecallMode.KEYWORD),
                null, null, null, null, null, RagScoreKind.RANK_SINGLE, "diagnostic", Map.of());
        assertEquals(1, service.rerank(TEXT, List.of(diagnostic), profile).size());
        assertEquals("modelBudgetExhausted", assertThrows(RagException.class,
                () -> service.rerank(TEXT, List.of(diagnostic), profile)).field());
        assertEquals(2, calls.get());
        verify(manager, times(2)).lease(any(), any(), any(), any());
    }

    @Test
    void otherTargetsModelsAndBodiesAreBlockedBeforeAnyConnectionOrCharge() throws Exception {
        Path ledger = Files.writeString(dir.resolve("slots"), "0".repeat(132));
        var client = builder(ledger.toString()).build();
        for (String uri : List.of(EMBED + "?key=extra", BASE + "/v1/chat/completions", EMBED.replace(".cn", ".com"),
                EMBED.replace("https://", "http://"), EMBED.replace(".cn", ".cn:8443"), EMBED + "/")) {
            assertThrows(RagException.class, () -> send(client, uri, EMBED_BODY));
        }
        assertThrows(RagException.class, () -> client.method(HttpMethod.PUT).uri(EMBED).body(EMBED_BODY).retrieve().toBodilessEntity());
        for (String body : List.of(RERANK_BODY, EMBED_BODY.replace("BAAI/", "Pro/BAAI/"), EMBED_BODY.replace(TEXT, "private"),
                EMBED_BODY.replace("[", "[\"private\","), EMBED_BODY.replace("{", "{\"user\":\"extra\","),
                EMBED_BODY.replace("{", "{\"model\":\"premium\","), EMBED_BODY + "{}", "x".repeat(513), "")) {
            assertThrows(RagException.class, () -> send(client, EMBED, body));
        }
        for (String body : List.of(EMBED_BODY, RERANK_BODY.replace("BAAI/", "Pro/BAAI/"), RERANK_BODY.replaceFirst(TEXT, "private"),
                RERANK_BODY.replace("[\"" + TEXT, "[\"private"), RERANK_BODY.replace("false", "true"),
                RERANK_BODY.replace(":1}", ":1.0}"), RERANK_BODY.replace("{", "{\"input\":\"extra\","))) {
            assertThrows(RagException.class, () -> send(client, RERANK, body));
        }
        assertEquals(0, RagModelBudget.consumed(ledger));
        verifyNoInteractions(manager);
    }

    @Test
    void invalidLedgerNeverReachesConnectionAndTransportFailureKeepsSlot() throws Exception {
        Path ledger = dir.resolve("slots");
        var client = builder(ledger.toString()).build();
        assertThrows(RagException.class, () -> send(client, EMBED, EMBED_BODY));
        assertTrue(Files.notExists(ledger));
        Files.writeString(ledger, "0".repeat(131));
        assertThrows(RagException.class, () -> send(client, RERANK, RERANK_BODY));
        verifyNoInteractions(manager);
        Files.writeString(ledger, "0".repeat(132));
        when(manager.lease(any(), any(), any(), any())).thenThrow(new IllegalStateException("offline"));
        assertThrows(IllegalStateException.class, () -> send(client, EMBED, EMBED_BODY));
        assertEquals(1, RagModelBudget.consumed(ledger));
    }

    @Test
    void unsetDoesNotRestrictOrdinaryTrafficButBlankDoesNotDisableTheGate() {
        assertThrows(RagException.class, () -> builder(""));
        assertThrows(RagException.class, () -> builder("relative"));
        var client = builder(null).build();
        when(manager.lease(any(), any(), any(), any())).thenThrow(new IllegalStateException("offline"));
        assertThrows(IllegalStateException.class, () -> send(client, "https://normal.invalid/custom", "ordinary"));
        verify(manager).lease(any(), any(), any(), any());
    }

    private static void send(RestClient client, String uri, String body) {
        client.post().uri(java.net.URI.create(uri)).contentType(MediaType.APPLICATION_JSON).body(body).retrieve().toBodilessEntity();
    }
}
