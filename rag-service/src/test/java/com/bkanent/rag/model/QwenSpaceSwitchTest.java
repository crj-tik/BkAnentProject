package com.bkanent.rag.model;

import com.bkanent.common.rag.*;
import com.bkanent.rag.config.*;
import com.bkanent.rag.index.*;
import com.bkanent.rag.rerank.BgeRerankService;
import com.bkanent.rag.storage.RagSpaceDefinition;
import java.io.IOException;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.document.Document;
import org.springframework.http.MediaType;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.client.MockRestServiceServer;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class QwenSpaceSwitchTest extends ListingLedgerFixture {
    private static final String MEMORY = "memory.v2.session.marketing.marketing-agent";
    private final QwenModelsTest fixture = new QwenModelsTest();
    private final ListingModelPlan plan = fixture.plan;

    private MockEnvironment qwen(String mode) {
        return new MockEnvironment().withProperty("RAG_MODEL_PROVIDER", "qwen")
                .withProperty("RAG_QWEN_LEDGER_MODE", mode)
                .withProperty("RAG_QWEN_API_KEY", UUID.randomUUID().toString())
                .withProperty("RAG_QWEN_VERIFIED_PAIR", plan.pair() + "." + "a".repeat(64) + "." + "b".repeat(64));
    }

    private MockRestServiceServer probes(int rounds) {
        var http = MockRestServiceServer.bindTo(client).build();
        for (int i = 0; i < rounds; i++) {
            http.expect(requestTo(QwenModelsTest.EMBED)).andRespond(withSuccess(QwenModelsTest.SAMPLE, MediaType.APPLICATION_JSON));
            http.expect(requestTo(QwenModelsTest.RANK)).andRespond(withSuccess(QwenModelsTest.SCORES, MediaType.APPLICATION_JSON));
        }
        return http;
    }

    @Test void everySpaceSwitchesTogetherAndPreservesItsOriginalSecurityPolicy() throws IOException {
        instance(qwen("fresh")).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            var registry = ctx.getBean(ManagedRagSpaceRegistry.class);
            var original = ctx.getBean(RagProperties.class).spaces();
            assertThat(registry.snapshot()).hasSize(33);
            assertThat(ctx.getBean(EmbeddingModel.class)).isInstanceOf(PairedRagModels.class);
            var targets = new HashSet<String>();
            original.forEach((id, before) -> {
                var after = registry.require(id);
                assertThat(after).usingRecursiveComparison().ignoringFields("elasticsearchIndex", "vectorSchema", "rerankProfile")
                        .isEqualTo(before);
                assertThat(after.vectorSchema()).usingRecursiveComparison().ignoringFields("collection", "modelVersion")
                        .isEqualTo(before.vectorSchema());
                assertThat(after.vectorSchema().modelVersion()).isEqualTo(plan.vectorVersion());
                assertThat(after.vectorSchema().collection()).isEqualTo(plan.target(id)).isNotEqualTo(before.vectorSchema().collection());
                assertThat(after.elasticsearchIndex()).isEqualTo(plan.target(id)).isNotEqualTo(before.elasticsearchIndex());
                assertThat(targets.add(after.elasticsearchIndex())).isTrue();
                assertThat(after.rerankProfile()).isEqualTo(plan.profile());
                ctx.getBean(ListingModelSwitch.class).models().requireTarget(after);
            });
            assertThat(registry.require(MEMORY).candidateAuthorizationRequired()).isTrue();
            assertThatThrownBy(() -> ctx.getBean(RagIndexWorker.class).apply("unknown", "x"))
                    .hasMessageContaining("listingBinding");
        });
        instance(new MockEnvironment().withProperty("RAG_MODEL_PROVIDER", "siliconflow")).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            var registry = ctx.getBean(ManagedRagSpaceRegistry.class);
            assertThat(registry.snapshot()).hasSize(33);
            assertThat(registry.require(SPACE).rerankProfile()).isEqualTo(BgeRerankService.SILICONFLOW_PROFILE);
            assertThat(registry.require(MEMORY).vectorSchema().modelVersion()).isEqualTo("BAAI/bge-m3");
            assertThat(ctx.getBean(ListingModelSwitch.class).models()).isNull();
        });
    }

    @Test void memoryUsesOnlyTextAndMapsEveryRerankedResultByOriginalIndex() throws IOException {
        var http = MockRestServiceServer.bindTo(client).build();
        http.expect(requestTo(QwenModelsTest.EMBED)).andExpect(content().json("""
                {"model":"qwen3.7-text-embedding","input":["已许可的模拟正文"],"encoding_format":"float","dimensions":1024}
                """, true)).andRespond(withSuccess("""
                {"model":"qwen3.7-text-embedding","id":"write-1","data":[{"index":0,"embedding":%s}]}
                """.formatted(QwenModelsTest.UNIT), MediaType.APPLICATION_JSON));
        http.expect(requestTo(QwenModelsTest.RANK)).andExpect(content().json("""
                {"model":"qwen3.7-text-rerank","query":"模拟查询","documents":["选项一","选项二"],
                 "top_n":2,"return_documents":false}
                """, true)).andRespond(withSuccess(QwenModelsTest.SCORES, MediaType.APPLICATION_JSON));
        instance(qwen("fresh")).run(ctx -> {
            var space = ctx.getBean(ManagedRagSpaceRegistry.class).require(MEMORY);
            var clientModel = ctx.getBean(ListingModelSwitch.class).models();
            String digest = clientModel.captureWrite(() -> clientModel.embed(
                    new Document("已许可的模拟正文", Map.of("ownerId", "must-stay-local"))));
            float[] vector = new float[1024];
            vector[0] = 1;
            assertThat(digest).isEqualTo(PairedRagModels.vectorDigest(vector));
            var candidates = List.of("选项一", "选项二").stream().map(text -> new RagCandidate(
                    "id-" + text, "memory", "id", text, 1, space.schemaVersion(), List.of(RagRecallMode.KEYWORD),
                    1.0, null, null, null, null, RagScoreKind.RANK_SINGLE, "sample",
                    Map.of("ownerId", RagValue.string("must-stay-local")))).toList();
            var reranker = ctx.getBean(BgeRerankService.class);
            assertThatThrownBy(() -> reranker.rerank("模拟查询", candidates, BgeRerankService.SILICONFLOW_PROFILE))
                    .hasMessageContaining("SCORING_PROFILE_MISMATCH");
            var ranked = reranker.rerank("模拟查询", candidates, space.rerankProfile());
            assertThat(ranked).extracting(RagCandidate::content).containsExactly("选项二", "选项一");
            assertThat(ranked.get(0).rawRerankScore()).isEqualTo(0.8);
            assertThat(ranked.get(0).scoringVersion()).isEqualTo("qwen3.7-text-rerank-relevance-v1");
        });
        http.verify();
    }

    @Test void emptyTargetCheckIsPerBackendAndPerSpace() throws IOException {
        instance(qwen("fresh")).run(ctx -> {
            var registry = ctx.getBean(ManagedRagSpaceRegistry.class);
            var listing = registry.require(SPACE);
            var memory = registry.require(MEMORY);
            var es = ctx.getBean("keywordCapability", RagCapabilityProbe.class);
            var milvus = ctx.getBean("vectorCapability", RagCapabilityProbe.class);
            es.inspect(listing);
            milvus.inspect(listing);
            when(keyword.listingCount(memory)).thenReturn(1L, 0L);
            when(vector.listingCount(memory)).thenReturn(1L, 0L);
            assertThatThrownBy(() -> es.inspect(memory)).hasMessageContaining("listingKeywordCount");
            assertThatThrownBy(() -> milvus.inspect(memory)).hasMessageContaining("listingVectorCount");
            es.inspect(memory);
            milvus.inspect(memory);
            verify(keyword, times(2)).listingCount(memory);
            verify(vector, times(2)).listingCount(memory);
        });
    }

    @ParameterizedTest @ValueSource(strings = {"old", "missing", "credential", "discovery"})
    void invalidSwitchCannotFallBackToOriginalClient(String fault) throws IOException {
        var env = qwen("fresh");
        switch (fault) {
            case "old" -> env.setProperty("RAG_QWEN_VERIFIED_PAIR", proof);
            case "missing" -> env.setProperty("RAG_QWEN_VERIFIED_PAIR", "");
            case "credential" -> env.setProperty("RAG_QWEN_API_KEY", "");
            default -> env.setProperty("RAG_QWEN_LEDGER_MODE", "recover");
        }
        instance(env).run(ctx -> assertThat(ctx).hasFailed());
        verifyNoInteractions(keyword, vector);
    }

    @Test void mixedLedgerRecoveryRequiresAnInspectionForTheSpecificSpaceBeforeResume() throws IOException {
        var http = probes(5);
        String verified = ListingModelCheck.verify(new PairedRagModels(plan, client, fixture.env), plan).token();
        var env = qwen("fresh").withProperty("RAG_QWEN_VERIFIED_PAIR", verified);
        var memory = new RagIndexEvent(1, "req", "second", MEMORY, "two", 1, "memory-v2.1", RagIndexOperation.DELETE,
                RagCanonicalHash.documentHash(RagIndexOperation.DELETE, null), null, first.createdAt());
        instance(env).run(ctx -> {
            var index = ctx.getBean(RagIndexService.class);
            index.submit(first);
            index.submit(memory);
            ctx.getBean(RagIndexWorker.class).apply(SPACE, "one");
            assertThat(index.submit(first).state()).isEqualTo(RagIndexState.APPLIED);
        });
        when(keyword.listingCount(any())).thenAnswer(c -> count(c.getArgument(0), textRows));
        when(vector.listingCount(any())).thenAnswer(c -> count(c.getArgument(0), vectorRows));
        when(keyword.inspect(MEMORY, "two")).thenReturn(Optional.empty());
        when(vector.inspect(MEMORY, "two")).thenReturn(Optional.empty());
        instance(qwen("fresh").withProperty("RAG_QWEN_VERIFIED_PAIR", verified)).run(ctx -> assertThat(ctx).hasFailed());
        instance(qwen("resume").withProperty("RAG_QWEN_VERIFIED_PAIR", verified)).run(ctx -> assertThat(ctx).hasFailed());
        instance(qwen("recover").withProperty("RAG_QWEN_VERIFIED_PAIR", verified)
                .withProperty("dubbo.registry.address", "N/A")
                .withProperty("spring.cloud.nacos.discovery.enabled", "false")).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            var registry = ctx.getBean(ManagedRagSpaceRegistry.class);
            var index = ctx.getBean(RagIndexService.class);
            var request = new RagReplayRequest(1, "r", MEMORY, memory.eventId(), null);
            assertThat(registry.inspect("one", SPACE).ready()).isFalse();
            assertThatThrownBy(() -> index.replay(request)).hasMessageContaining("listingRecoveryPlan");
            assertThat(registry.inspect("two", MEMORY).failedStages().get(0).stage()).isEqualTo(RagStage.LEDGER);
            assertThat(index.replay(request).state()).isEqualTo(RagIndexState.APPLIED);
            assertThat(registry.inspect("done", MEMORY).failedStages().get(0).stage()).isEqualTo(RagStage.SPACE);
        });
        http.verify();
        instance(qwen("resume").withProperty("RAG_QWEN_VERIFIED_PAIR", verified)).run(ctx -> assertThat(ctx).hasNotFailed());
        sql.update("UPDATE rag_document_state SET listing_binding_sha256=NULL WHERE space_id=?", MEMORY);
        instance(qwen("resume").withProperty("RAG_QWEN_VERIFIED_PAIR", verified)).run(ctx -> assertThat(ctx).hasFailed());
    }

    private static long count(RagSpaceDefinition space, Map<String, ?> rows) {
        return SPACE.equals(space.spaceId()) ? rows.size() : 0;
    }
}
