package com.bkanent.rag.model;

import com.bkanent.common.rag.*;
import com.bkanent.rag.rerank.BgeRerankService;
import com.bkanent.rag.security.http.RagHttpTransportConfiguration;
import com.bkanent.rag.security.http.RagModelBudget;
import java.io.IOException;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.*;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class SelfHostedModelsTest {
    static final String EMBED = "https://embedding.internal/v1/embeddings";
    static final String RANK = "https://rerank.internal/v1/rerank";
    static final String VECTORS = """
            {"model":"listing-embedding-v1","data":[{"index":2,"embedding":[-1,0]},
              {"index":0,"embedding":[1,0]},{"index":1,"embedding":[0,1]}]}
            """;
    static final String SCORES = """
            {"model":"listing-rerank-v1","results":[{"index":1,"relevance_score":0.8},{"index":0,"relevance_score":0.1}]}
            """;
    final MockEnvironment env = manifest();
    final ListingModelPlan plan = plan(env);
    final RestClient.Builder builder = RestClient.builder();
    final MockRestServiceServer http = MockRestServiceServer.bindTo(builder).build();
    final SelfHostedModels models = new SelfHostedModels(plan, builder, env);
    final Set<String> ids = new HashSet<>();

    SelfHostedModelsTest() throws IOException { }

    static MockEnvironment manifest() throws IOException {
        var env = new MockEnvironment()
                .withProperty("RAG_LISTING_EMBEDDING_ARTIFACT_SHA256", "a".repeat(64))
                .withProperty("RAG_LISTING_EMBEDDING_INFERENCE_SHA256", "b".repeat(64))
                .withProperty("RAG_LISTING_RERANK_ARTIFACT_SHA256", "c".repeat(64))
                .withProperty("RAG_LISTING_RERANK_INFERENCE_SHA256", "d".repeat(64))
                .withProperty("rag.listing-models.dimension", "2")
                .withProperty("RAG_LISTING_EMBEDDING_API_KEY", UUID.randomUUID().toString())
                .withProperty("RAG_LISTING_RERANK_API_KEY", UUID.randomUUID().toString())
                .withProperty("SILICONFLOW_API_KEY", UUID.randomUUID().toString());
        new YamlPropertySourceLoader().load("overlay", new FileSystemResource("../docs/examples/rag-listing-self-hosted.yml"))
                .forEach(env.getPropertySources()::addLast);
        return env;
    }

    static ListingModelPlan plan(MockEnvironment env) {
        var p = ListingModelPlan.read(env).orElseThrow();
        p.validate(new RagHttpTransportConfiguration(env).ragEndpointPolicy(env));
        return p;
    }

    void round(String vectors, String scores) {
        http.expect(requestTo(EMBED)).andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", "Bearer " + env.getProperty("RAG_LISTING_EMBEDDING_API_KEY")))
                .andExpect(req -> assertThat(ids.add(UUID.fromString(req.getHeaders().getFirst("X-Request-ID")).toString())).isTrue())
                .andExpect(content().json("""
                        {"model":"listing-embedding-v1","encoding_format":"float",
                        "input":["RAG synthetic listing diagnostic","RAG synthetic document a","RAG synthetic document b"]}
                        """, true))
                .andRespond(withSuccess(vectors, MediaType.APPLICATION_JSON));
        http.expect(requestTo(RANK)).andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", "Bearer " + env.getProperty("RAG_LISTING_RERANK_API_KEY")))
                .andExpect(req -> assertThat(ids.add(UUID.fromString(req.getHeaders().getFirst("X-Request-ID")).toString())).isTrue())
                .andExpect(content().json("""
                        {"model":"listing-rerank-v1","query":"RAG synthetic listing diagnostic",
                        "documents":["RAG synthetic document a","RAG synthetic document b"],"top_n":2,"return_documents":false}
                        """, true))
                .andRespond(withSuccess(scores, MediaType.APPLICATION_JSON));
    }

    @Test void twoIndependentRoundsAndRenewalRequireNumericIdentity() {
        round(VECTORS, SCORES);
        round(VECTORS, SCORES.replace("0.8", "0.80"));
        round(VECTORS.replace("[-1,0]", "[0,-1]"), SCORES.replace("0.8", "0.799999999999"));
        var proof = ListingModelCheck.verify(models, plan);
        assertThat(ListingModelCheck.Proof.parse(plan.pair(), proof.token())).isEqualTo(proof);
        assertThatThrownBy(() -> proof.inspectEmbedding(models)).hasMessageContaining("embeddingDrift");
        assertThatThrownBy(() -> proof.inspectRerank(models::rerank, plan.profile())).hasMessageContaining("rerankDrift");
        assertThat(ids).hasSize(6);
        http.verify();
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void unchangedOrderCannotHideRawDrift(boolean vector) {
        round(VECTORS, SCORES);
        round(vector ? VECTORS.replace("[0,1]", "[0,-1]") : VECTORS,
                vector ? SCORES : SCORES.replace("0.1", "0.10000001"));
        assertThatThrownBy(() -> ListingModelCheck.verify(models, plan))
                .hasMessageContaining(vector ? "embeddingRepeat" : "rerankRepeat");
        http.verify();
    }

    @ParameterizedTest @ValueSource(strings = {"[]", "[0,0]", "[1]", "[1,0,0]", "[1,1]", "[1e99,0]", "[\"1\",0]"})
    void rejectsMalformedDimensionsNumbersAndNorm(String vector) {
        http.expect(requestTo(EMBED)).andRespond(withSuccess(VECTORS.replace("[-1,0]", vector), MediaType.APPLICATION_JSON));
        assertThatThrownBy(() -> models.embed(List.of("a", "b", "c"))).hasMessageContaining("embeddingVector");
        http.verify();
    }

    @Test void indexesMustCoverInputAndEchoedModelMustMatch() {
        for (String body : List.of(VECTORS.replace(":2,", ":1,"), VECTORS.replace(":2,", ":1.5,"),
                VECTORS.replace("listing-embedding-v1", "other"), VECTORS.replace("\"data\"", "\"ignored\""))) {
            http.expect(requestTo(EMBED)).andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
        }
        http.expect(requestTo(EMBED)).andRespond(withSuccess(VECTORS, MediaType.APPLICATION_JSON));
        for (int i = 0; i < 4; i++) {
            assertThatThrownBy(() -> models.embed(List.of("a", "b", "c"))).hasMessageContaining("SPACE_NOT_READY");
        }
        assertThat(models.embed(List.of("a", "b", "c"))).containsExactly(new float[]{1, 0}, new float[]{0, 1}, new float[]{-1, 0});
        http.verify();
    }

    @ParameterizedTest @ValueSource(strings = {"missing", "duplicate", "fraction", "range", "string", "alias", "empty"})
    void rejectsRerankProtocolDrift(String problem) {
        String bad = switch (problem) {
            case "missing" -> SCORES.replaceFirst("\\{.index.:1,.*?},", "");
            case "duplicate" -> SCORES.replace(":1,", ":0,");
            case "fraction" -> SCORES.replace(":1,", ":1.2,");
            case "range" -> SCORES.replace("0.8", "1.1");
            case "string" -> SCORES.replace("0.8", "\"0.8\"");
            case "alias" -> SCORES.replace("listing-rerank-v1", "other");
            default -> "{}";
        };
        round(VECTORS, bad);
        assertThatThrownBy(() -> ListingModelCheck.verify(models, plan)).isInstanceOf(RagException.class);
        http.verify();
    }

    @Test void refusesWrongProfileAndCredentialsBeforeSendingAndDoesNotRetryOrLeakErrorBody() {
        assertThatThrownBy(() -> models.rerank("q", List.of(), BgeRerankService.SILICONFLOW_PROFILE))
                .hasMessageContaining("SCORING_PROFILE_MISMATCH");
        env.setProperty("RAG_LISTING_EMBEDDING_API_KEY", env.getProperty("SILICONFLOW_API_KEY"));
        assertThatThrownBy(() -> new SelfHostedModels(plan, builder, env)).hasMessageContaining("AUTHENTICATION_FAILED");
        env.setProperty("RAG_LISTING_EMBEDDING_API_KEY", "");
        assertThatThrownBy(() -> new SelfHostedModels(plan, builder, env)).hasMessageContaining("AUTHENTICATION_FAILED");
        http.expect(requestTo(EMBED)).andRespond(withStatus(HttpStatus.UNAUTHORIZED).body("sensitive diagnostic"));
        http.expect(requestTo(EMBED)).andRespond(withStatus(HttpStatus.FOUND).location(BgeRerankService.SILICONFLOW_URI));
        assertThatThrownBy(() -> models.embed("sample")).hasMessageContaining("AUTHENTICATION_FAILED")
                .hasMessageNotContaining("sensitive").hasNoCause();
        assertThatThrownBy(() -> models.embed("sample")).hasMessageContaining("ENDPOINT_POLICY_DENIED");
        http.verify();
    }

    @ParameterizedTest @ValueSource(strings = {"mode=unknown", "ledger-mode=auto", "metric=IP", "normalization=raw", "dimension=0",
            "score-scale=LOGIT", "embedding.artifact-sha256=bad", "rerank.revision=", "embedding.precision=unknown",
            "rerank.endpoint=https://another.internal/v1/rerank", "rerank.endpoint=https://rerank.internal/v1/rerank?q=x",
            "embedding.endpoint=http://embedding.internal/v1/embeddings", "embedding.endpoint=https://embedding.internal/v1/rerank",
            "embedding.endpoint=https://user@embedding.internal/v1/embeddings"})
    void rejectsIncompleteOrUntrustedManifest(String value) {
        String[] fields = value.split("=", 2);
        env.setProperty("rag.listing-models." + fields[0], fields[1]);
        assertThatThrownBy(() -> plan(env)).isInstanceOf(RagException.class);
    }

    @Test void identitySeparatesSpaceScoringAndRouteButAllowsSecretRotation() {
        env.setProperty("RAG_LISTING_RERANK_API_KEY", UUID.randomUUID().toString());
        assertThat(plan(env).pair()).isEqualTo(plan.pair());
        env.setProperty("rag.listing-models.rerank.endpoint", "https://rerank.internal:9443/v1/rerank");
        var moved = plan(env);
        assertThat(moved.pair()).isNotEqualTo(plan.pair());
        assertThat(moved.profile()).isEqualTo(plan.profile());
        env.setProperty("rag.listing-models.rerank.precision", "bf16");
        var changedScores = plan(env);
        assertThat(changedScores.target()).isEqualTo(plan.target());
        assertThat(changedScores.profile()).isNotEqualTo(plan.profile());
        env.setProperty("RAG_LISTING_EMBEDDING_INFERENCE_SHA256", "e".repeat(64));
        assertThat(plan(env).target()).isNotEqualTo(plan.target());
        assertThat(plan(env).dimension()).isEqualTo(plan.dimension());
        assertThatThrownBy(() -> plan(env.withProperty(RagModelBudget.CONFIG, "reserved"))).isInstanceOf(RagException.class);
    }
}
