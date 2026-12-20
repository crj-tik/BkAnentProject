package com.bkanent.rag.rerank;

import com.bkanent.common.rag.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.*;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import static com.bkanent.rag.rerank.BgeRerankService.*;
import static com.bkanent.rag.retrieval.RetrievalTestFixtures.hit;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class SiliconFlowRerankTest {
    private final List<RagCandidate> candidates = List.of(hit("a", 1, RagRecallMode.KEYWORD).candidate(),
            hit("b", 2, RagRecallMode.VECTOR).candidate());
    private final String key = UUID.randomUUID().toString();
    private final RestClient.Builder builder = RestClient.builder();
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

    private BgeRerankService client(URI uri, String apiKey) {
        return new BgeRerankService(builder, new RerankEndpoint(uri, apiKey, "BAAI/bge-reranker-v2-m3",
                RerankEndpoint.Protocol.SILICONFLOW));
    }

    private List<RagCandidate> request() {
        return client(SILICONFLOW_URI, key).rerank("合成查询", candidates, SILICONFLOW_PROFILE);
    }

    @Test
    void mapsAllIndicesToOriginalDocumentsWithoutDoubleNormalization() {
        server.expect(requestTo("https://api.siliconflow.cn/v1/rerank"))
                .andExpect(method(HttpMethod.POST)).andExpect(header("Authorization", "Bearer " + key))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(content().json("""
                        {"model":"BAAI/bge-reranker-v2-m3","query":"合成查询","documents":["text a","text b"],
                         "top_n":2,"return_documents":false}
                        """, org.springframework.test.json.JsonCompareMode.STRICT))
                .andRespond(withSuccess("""
                        {"id":"fixture","results":[
                          {"index":1,"document":{"text":"不可用于替换原文"},"relevance_score":0.769},
                          {"index":0,"relevance_score":0.01}],"meta":{"tokens":{"input_tokens":12}}}
                        """, MediaType.APPLICATION_JSON));
        var ranked = request();
        assertEquals(2, ranked.size());
        assertEquals("b", ranked.get(0).documentId());
        assertEquals("text b", ranked.get(0).content());
        assertEquals(0.769, ranked.get(0).rawRerankScore());
        assertEquals(0.769, ranked.get(0).relevanceScore());
        assertEquals(0.01, ranked.get(1).relevanceScore());
        assertEquals(RagScoreKind.SEMANTIC_NORMALIZED, ranked.get(0).scoreKind());
        assertEquals("siliconflow-bge-reranker-v2-m3-relevance-v1", ranked.get(0).scoringVersion());
        server.verify();
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"results\":[]}", "{\"results\":[{\"index\":0,\"relevance_score\":1}]}",
            "{\"results\":[{\"index\":0,\"relevance_score\":1},{\"index\":0,\"relevance_score\":0}]}",
            "{\"results\":[{\"index\":0,\"relevance_score\":1},{\"index\":2,\"relevance_score\":0}]}",
            "{\"results\":[{\"index\":0,\"relevance_score\":1},{\"index\":1.2,\"relevance_score\":0}]}",
            "{\"results\":[{\"index\":0,\"relevance_score\":1},{\"index\":1,\"relevance_score\":\"0\"}]}"})
    void rejectsIncompleteOrInvalidResponses(String json) {
        server.expect(requestTo(SILICONFLOW_URI)).andRespond(withSuccess(json, MediaType.APPLICATION_JSON));
        assertEquals(RagErrorCode.RERANK_PROTOCOL_ERROR, assertThrows(RagException.class, this::request).code());
        server.verify();
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"model\":\"different\",\"results\":[]}",
            "{\"results\":[{\"index\":0,\"relevance_score\":2.5},{\"index\":1,\"relevance_score\":0}]}"})
    void rejectsUnexpectedModelOrUnboundedScore(String json) {
        server.expect(requestTo(SILICONFLOW_URI)).andRespond(withSuccess(json, MediaType.APPLICATION_JSON));
        assertEquals(RagErrorCode.SCORING_PROFILE_MISMATCH, assertThrows(RagException.class, this::request).code());
        server.verify();
    }

    @ParameterizedTest
    @CsvSource({"400,INVALID_ARGUMENT", "401,AUTHENTICATION_FAILED", "403,FORBIDDEN", "404,SCORING_PROFILE_MISMATCH",
            "429,DEPENDENCY_UNAVAILABLE", "503,DEPENDENCY_UNAVAILABLE", "504,TIMEOUT"})
    void mapsProviderErrorsWithoutReturningBody(int status, RagErrorCode expected) {
        server.expect(requestTo(SILICONFLOW_URI)).andRespond(withStatus(HttpStatus.valueOf(status)).body("private"));
        var error = assertThrows(RagException.class, this::request);
        assertEquals(expected, error.code());
        assertFalse(String.valueOf(error.getMessage()).contains("private"));
        server.verify();
    }

    @Test
    void invalidConfigurationAndEmptyInputsDoNotSendText() {
        assertTrue(client(SILICONFLOW_URI, key).rerank("q", List.of(), SILICONFLOW_PROFILE).isEmpty());
        assertEquals(RagErrorCode.AUTHENTICATION_FAILED, assertThrows(RagException.class,
                () -> client(SILICONFLOW_URI, "").rerank("q", candidates, SILICONFLOW_PROFILE)).code());
        assertEquals(RagErrorCode.SCORING_PROFILE_MISMATCH, assertThrows(RagException.class,
                () -> client(URI.create("https://other.invalid"), key).rerank("q", candidates, SILICONFLOW_PROFILE)).code());
        var stale = new RerankProfile("siliconflow", SILICONFLOW_PROFILE.modelVersion(), "old", RerankProfile.Scale.LOGIT);
        assertEquals(RagErrorCode.SCORING_PROFILE_MISMATCH, assertThrows(RagException.class,
                () -> client(SILICONFLOW_URI, key).rerank("q", candidates, stale)).code());
        server.verify();
    }
}
