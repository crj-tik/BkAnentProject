package com.bkanent.rag.model;

import com.bkanent.common.rag.*;
import com.bkanent.rag.security.http.RagEndpointPolicy;
import com.bkanent.rag.security.http.RagModelBudget;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.*;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class QwenModelsTest {
    static final String EMBED = "https://cn-beijing.maas.qianwenaiapi.com/compatible-mode/v1/embeddings";
    static final String RANK = "https://cn-beijing.maas.qianwenaiapi.com/compatible-api/v1/reranks";
    static final String UNIT = "[1" + ",0".repeat(1023) + "]";
    static final String SAMPLE = """
            {"model":"qwen3.7-text-embedding","id":"embed-trace","object":"list","data":[
            {"index":2,"embedding":%s},{"index":0,"embedding":%s},{"index":1,"embedding":%s}]}
            """.formatted(UNIT.replace("[1", "[-1"), UNIT, UNIT.replace("[1,0", "[0,1"));
    static final String SCORES = """
            {"model":"qwen3.7-text-rerank","id":"rank-trace","object":"list","results":[
            {"index":1,"relevance_score":0.8},{"index":0,"relevance_score":0.1}]}
            """;
    final MockEnvironment env = environment("fresh");
    final ListingModelPlan plan = SelfHostedModelsTest.plan(env);
    final RestClient.Builder builder = RestClient.builder();
    final MockRestServiceServer http = MockRestServiceServer.bindTo(builder).build();
    final PairedRagModels models = new PairedRagModels(plan, builder, env);

    static MockEnvironment environment(String mode) {
        return new MockEnvironment().withProperty("RAG_MODEL_PROVIDER", "qwen")
                .withProperty("RAG_QWEN_API_KEY", UUID.randomUUID().toString())
                .withProperty("RAG_QWEN_LEDGER_MODE", mode)
                .withProperty("rag.http.allowed-hosts[0]", "cn-beijing.maas.qianwenaiapi.com");
    }

    private void round(String sample, String scores) {
        String auth = "Bearer " + env.getProperty("RAG_QWEN_API_KEY");
        http.expect(requestTo(EMBED)).andExpect(method(HttpMethod.POST)).andExpect(header("Authorization", auth))
                .andExpect(content().json("""
                        {"model":"qwen3.7-text-embedding","input":["RAG synthetic listing diagnostic",
                        "RAG synthetic document a","RAG synthetic document b"],"dimensions":1024,"encoding_format":"float"}
                        """, true)).andRespond(withSuccess(sample, MediaType.APPLICATION_JSON));
        http.expect(requestTo(RANK)).andExpect(method(HttpMethod.POST)).andExpect(header("Authorization", auth))
                .andExpect(content().json("""
                        {"model":"qwen3.7-text-rerank","query":"RAG synthetic listing diagnostic",
                        "documents":["RAG synthetic document a","RAG synthetic document b"],"top_n":2,"return_documents":false}
                        """, true)).andRespond(withSuccess(scores, MediaType.APPLICATION_JSON));
    }

    @Test @ExtendWith(OutputCaptureExtension.class)
    void bothCompatibleEndpointsPreserveDigestAndCorrelationWithoutDisclosingData(CapturedOutput output) {
        round(SAMPLE, SCORES);
        round(SAMPLE, SCORES.replace("rank-trace", "second-rank-trace"));
        var proof = ListingModelCheck.verify(models, plan);
        http.verify();
        assertThat(ListingModelCheck.Proof.parse(plan.pair(), proof.token())).isEqualTo(proof);
        assertThat(plan.proofKey()).isEqualTo("RAG_QWEN_VERIFIED_PAIR");
        assertThat(output.getAll()).contains("responseIdSha256=" + ListingModelPlan.hash("embed-trace"),
                "responseIdSha256=" + ListingModelPlan.hash("rank-trace"), "valuesSha256=", "requestSha256=")
                .doesNotContain(env.getProperty("RAG_QWEN_API_KEY"), "embed-trace", "rank-trace", "RAG synthetic document");
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void exactNumericGateStillRejectsDrift(boolean embedding) {
        round(SAMPLE, SCORES);
        round(embedding ? SAMPLE.replace("[-1,", "[1,") : SAMPLE,
                embedding ? SCORES : SCORES.replace("0.8", "0.800000000001"));
        assertThatThrownBy(() -> ListingModelCheck.verify(models, plan))
                .hasMessageContaining(embedding ? "embeddingRepeat" : "rerankRepeat");
        http.verify();
    }

    @ParameterizedTest @ValueSource(strings = {"model", "id", "error", "dimension", "duplicate"})
    void invalidProviderResponseIsRejected(String problem) {
        String body = switch (problem) {
            case "model" -> SAMPLE.replace("qwen3.7-text-embedding", "text-embedding-v4");
            case "id" -> SAMPLE.replace("embed-trace", "");
            case "error" -> SAMPLE.replace("\"object\"", "\"error\":{},\"object\"");
            case "dimension" -> SAMPLE.replace(UNIT, "[1,0]");
            default -> SAMPLE.replace("\"index\":2", "\"index\":0");
        };
        http.expect(requestTo(EMBED)).andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
        assertThatThrownBy(() -> models.embed(List.of("a", "b", "c"))).isInstanceOf(RagException.class);
        http.verify();
    }

    @Test void noOtherCredentialsOrProtocolFallbackAndNoOversizeBatch() {
        assertThatThrownBy(() -> models.embed(Collections.nCopies(21, "x"))).isInstanceOf(RagException.class);
        assertThatThrownBy(() -> plan.validate(new RagEndpointPolicy(() -> Set.of("api.siliconflow.cn"))))
                .hasMessageContaining("ENDPOINT_POLICY_DENIED");
        env.setProperty("SILICONFLOW_API_KEY", env.getProperty("RAG_QWEN_API_KEY"));
        assertThatThrownBy(() -> new PairedRagModels(plan, builder, env)).hasMessageContaining("AUTHENTICATION_FAILED");
        env.setProperty("RAG_QWEN_API_KEY", "");
        env.setProperty("DASHSCOPE_API_KEY", UUID.randomUUID().toString());
        assertThatThrownBy(() -> new PairedRagModels(plan, builder, env)).hasMessageContaining("AUTHENTICATION_FAILED");
        http.verify();
    }

    @ParameterizedTest @ValueSource(strings = {"unknown", "mixed", "leftover", "budget", "self", "mode"})
    void invalidProviderCombinationsNeverSelectLegacy(String scenario) {
        switch (scenario) {
            case "unknown" -> env.setProperty("RAG_MODEL_PROVIDER", "qwn");
            case "mixed" -> env.setProperty("rag.listing-models.mode", "self-hosted");
            case "leftover" -> env.setProperty("RAG_MODEL_PROVIDER", "siliconflow");
            case "budget" -> env.setProperty(RagModelBudget.CONFIG, "existing");
            case "self" -> env.setProperty("RAG_LISTING_VERIFIED_PAIR", "old");
            default -> env.setProperty("RAG_QWEN_LEDGER_MODE", "typo");
        }
        assertThatThrownBy(() -> SelfHostedModelsTest.plan(env)).hasMessageContaining("listingModels");
        http.verify();
    }
}
