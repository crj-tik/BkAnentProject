package com.bkanent.rag.model;

import com.bkanent.common.rag.RagException;
import com.bkanent.rag.config.ManagedRagSpaceRegistry;
import com.bkanent.rag.config.RagProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;

import static com.bkanent.rag.model.QwenModelsTest.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class QwenLiveModelsTest extends ListingLedgerFixture {
    private static final String PROFILE = "RAG_QWEN_EMBEDDING_PROFILE";
    private final MockEnvironment env = environment("fresh").withProperty(PROFILE, "base64-2560");
    private final ListingModelPlan plan = SelfHostedModelsTest.plan(env);
    private final RestClient.Builder builder = RestClient.builder();
    private final MockRestServiceServer http = MockRestServiceServer.bindTo(builder).build();
    private final PairedRagModels models = new PairedRagModels(plan, builder, env);

    private static String binary(float first, float second) {
        byte[] bytes = ByteBuffer.allocate(2560 * Float.BYTES).order(ByteOrder.LITTLE_ENDIAN)
                .putFloat(first).putFloat(second).array();
        return "\"" + Base64.getEncoder().encodeToString(bytes) + "\"";
    }

    private void round(String first) {
        http.expect(requestTo(EMBED)).andExpect(content().json("""
                {"model":"qwen3.7-text-embedding","input":["RAG synthetic listing diagnostic",
                "RAG synthetic document a","RAG synthetic document b"],"dimensions":2560,"encoding_format":"base64"}
                """, true)).andRespond(withSuccess("""
                {"model":"qwen3.7-text-embedding","id":"one","data":[
                {"index":2,"embedding":%s},{"index":0,"embedding":%s},{"index":1,"embedding":%s}]}
                """.formatted(binary(-1, 0), first, binary(0, 1)), MediaType.APPLICATION_JSON));
        http.expect(requestTo(RANK)).andRespond(withSuccess(SCORES, MediaType.APPLICATION_JSON));
    }

    @Test void exactProbeAndTargetsMatchFrozenDevMapping() throws java.io.IOException {
        round(binary(1, 0));
        round(binary(1, 0));
        var proof = ListingModelCheck.verify(models, plan);
        http.verify();
        assertThat(plan.pair()).isEqualTo("3ff056002cdf36a4629a8f1d10550c9bf9f00c855f1bb7f29cfef803622e3cc0");
        assertThat(plan.target()).isEqualTo("rag_qwen37_b64_2560_v1_98e10b8bf48b47c55e569658cb391787e7572a8f1a1a74ac65bea82504bb5ab8");
        assertThat(ListingModelCheck.Proof.parse(plan.pair(), proof.token())).isEqualTo(proof);
        var old = SelfHostedModelsTest.plan(environment("fresh"));
        assertThatThrownBy(() -> ListingModelCheck.Proof.parse(old.pair(), proof.token())).isInstanceOf(RagException.class);
        // 启动使用完整 Nacos 白名单和内网约束，单机探针的单域名单不能覆盖它。
        var runtime = new MockEnvironment();
        runtime.setProperty("RAG_MODEL_PROVIDER", "qwen");
        runtime.setProperty(PROFILE, "base64-2560");
        runtime.setProperty("RAG_QWEN_API_KEY", java.util.UUID.randomUUID().toString());
        runtime.setProperty(plan.proofKey(), proof.token());
        instance(runtime).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            var registry = ctx.getBean(ManagedRagSpaceRegistry.class);
            var targets = new HashSet<String>();
            assertThat(registry.snapshot()).hasSize(33);
            ctx.getBean(RagProperties.class).spaces().keySet().forEach(id -> {
                var space = registry.require(id);
                assertThat(space.vectorSchema().dimension()).isEqualTo(2560);
                assertThat(space.vectorSchema().modelVersion()).isEqualTo(ListingModelPlan.QWEN_BINARY_VECTOR);
                assertThat(space.elasticsearchIndex()).isEqualTo(plan.target(id)).isNotEqualTo(old.target(id));
                assertThat(space.vectorSchema().collection()).isEqualTo(plan.target(id));
                assertThat(targets.add(space.elasticsearchIndex())).isTrue();
                models.requireTarget(space);
            });
        });
    }

    @Test void oneFloatStepStillStopsTheSecondProbe() {
        round(binary(1, 0));
        round(binary(Math.nextDown(1f), 0));
        assertThatThrownBy(() -> ListingModelCheck.verify(models, plan)).hasMessageContaining("embeddingRepeat");
        http.verify();
    }

    @ParameterizedTest
    @ValueSource(strings = {"array", "size", "invalid", "nan", "non-unit", "padding"})
    void malformedVectorsCannotFallBackToJson(String fault) {
        String raw = switch (fault) {
            case "array" -> "[1" + ",0".repeat(2559) + "]";
            case "size" -> "\"AAAA\"";
            case "invalid" -> binary(1, 0).replace('A', '*');
            case "nan" -> binary(Float.NaN, 0);
            case "non-unit" -> binary(.5f, 0);
            default -> binary(1, 0).replace("==", "");
        };
        http.expect(requestTo(EMBED)).andRespond(withSuccess("""
                {"model":"qwen3.7-text-embedding","id":"bad","data":[{"index":0,"embedding":%s}]}
                """.formatted(raw), MediaType.APPLICATION_JSON));
        assertThatThrownBy(() -> models.embed(List.of("合成探针"))).isInstanceOf(RagException.class);
        http.verify();
    }

    @Test void invalidProfilesAndCrossProviderSelectionStopBeforeCalls() {
        assertThatThrownBy(() -> ListingModelPlan.read(env.withProperty(PROFILE, "base64-1024"))).isInstanceOf(RagException.class);
        assertThatThrownBy(() -> ListingModelPlan.read(new MockEnvironment().withProperty(PROFILE, "base64-2560")))
                .isInstanceOf(RagException.class);
        http.verify();
    }
}
