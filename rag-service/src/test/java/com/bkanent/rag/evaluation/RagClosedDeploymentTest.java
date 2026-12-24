package com.bkanent.rag.evaluation;

import com.bkanent.common.rag.*;
import com.bkanent.rag.config.RagProperties;
import com.bkanent.rag.index.RagIndexService;
import com.bkanent.rag.rerank.BgeRerankService;
import com.bkanent.rag.rerank.RerankValidator;
import com.bkanent.rag.retrieval.RagRetrievalService;
import com.bkanent.rag.storage.ElasticsearchProjectionStore;
import com.bkanent.rag.storage.RagSpaceRegistry;
import com.bkanent.rag.storage.SpringAiMilvusDocumentStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static com.bkanent.rag.evaluation.RagDataset.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** T24 在两份制品各自的类路径上验证关闭态。只读本地模板，禁止加载宿主环境或启动远程客户端。 */
class RagClosedDeploymentTest {
    private static final String DISPATCH = "rag.execution.listing-dispatch";
    private static final String LEDGER = "rag.execution.listing-ledger";

    static void requireClosed(MockEnvironment env) {
        // 各层分别检查。不能让高优先级的关闭值掩盖下层开启、拼错或未解析的开关。
        for (var source : env.getPropertySources()) {
            if (!(source instanceof EnumerablePropertySource<?> properties)) throw new IllegalStateException("未知配置层");
            for (String key : properties.getPropertyNames()) {
                String expected = switch (key.toLowerCase(Locale.ROOT).replaceAll("[._-]", "")) {
                    case "ragexecutionlistingdispatch" -> "legacy";
                    case "ragexecutionlistingledger" -> "single";
                    default -> null;
                };
                if (expected != null && !expected.equals(source.getProperty(key))) {
                    throw new IllegalStateException("关闭态配置不符");
                }
            }
        }
        assertEquals("legacy", env.getProperty(DISPATCH, "legacy"));
        assertEquals("single", env.getProperty(LEDGER, "single"));
        assertEquals(8, env.getProperty("rag.execution.max-concurrency", Integer.class, 8));
    }

    @Test void refuseOverridesAndHiddenSwitches() {
        for (String key : List.of(DISPATCH, LEDGER, "rag.execution.listingDispatch", "RAG_EXECUTION_LISTING_LEDGER")) {
            for (String value : List.of("fixed-v1", "factors-v1", "gap-v1", "batch-v1", "typo", "")) {
                assertThrows(IllegalStateException.class, () -> requireClosed(new MockEnvironment().withProperty(key, value)));
            }
        }
        var env = new MockEnvironment().withProperty(DISPATCH, "legacy").withProperty(LEDGER, "single");
        requireClosed(env);
        env.getPropertySources().addLast(new org.springframework.core.env.MapPropertySource(
                "hidden", Map.of(DISPATCH, "gap-v1")));
        assertThrows(IllegalStateException.class, () -> requireClosed(env));
    }

    private static MockEnvironment configuration() throws Exception {
        var env = new MockEnvironment();
        var loader = new YamlPropertySourceLoader();
        var sources = env.getPropertySources();
        var app = loader.load("jar", new ClassPathResource("application.yml"));
        assertEquals(1, app.size());
        sources.addLast(app.get(0));
        assertEquals("optional:nacos:rag-service.yaml?group=DEFAULT_GROUP", env.getProperty("spring.config.import"));
        assertEquals("DEFAULT_GROUP", env.getProperty("spring.cloud.nacos.config.group"));
        assertEquals("yaml", env.getProperty("spring.cloud.nacos.config.file-extension"));
        assertEquals("${NACOS_NAMESPACE:}", app.get(0).getProperty("spring.cloud.nacos.config.namespace"));
        var remote = loader.load("template", new FileSystemResource("../nacos/rag-service.yaml"));
        assertEquals(1, remote.size());
        sources.addFirst(remote.get(0));
        requireClosed(env);
        // 宿主调试配置只做静态核对，不把禁止导出的调试进程当作可部署实例。
        var debug = new ClassPathResource("application-host-r01.yml");
        if (debug.exists()) {
            var host = new MockEnvironment();
            loader.load("host", debug).forEach(host.getPropertySources()::addLast);
            requireClosed(host);
        }
        assertEquals("optional:nacos:rag-service.yaml?group=DEFAULT_GROUP", env.getProperty("spring.config.import"));
        assertEquals("DEFAULT_GROUP", env.getProperty("spring.cloud.nacos.config.group"));
        assertEquals(1, env.getProperty("spring.ai.retry.max-attempts", Integer.class));
        assertEquals("BAAI/bge-m3", env.getProperty("spring.ai.openai.embedding.options.model"));
        return env;
    }

    private static byte[] watermarks(RagReplayFixture fixture) throws Exception {
        // 不只比最大修订。任一文档的删除标记、双路应用版本或写入目标改变都要中止。
        var rows = new JdbcTemplate(fixture.ledgerSource()).queryForList("""
                SELECT space_id, document_id, latest_revision, latest_hash, schema_version, tombstone,
                       state, keyword_applied_revision, vector_applied_revision
                FROM rag_document_state ORDER BY space_id, document_id
                """);
        assertEquals(120, rows.size());
        return JSON.writeValueAsBytes(rows);
    }

    private static Map<String, Object> probe(Path root, Path snapshot, boolean candidate) throws Exception {
        var env = configuration();
        var spaces = Binder.get(env).bind("rag", RagProperties.class).get().spaces();
        assertEquals(33, spaces.size());
        var space = spaces.get(SPACE);
        assertEquals("listing-v2", space.policyVersion());
        assertEquals("1", space.schemaVersion());
        assertEquals("rag_listing_knowledge_v1", space.elasticsearchIndex());
        var schema = space.vectorSchema();
        assertEquals("default", schema.database());
        assertEquals("COSINE", schema.metricType());
        assertEquals(1024, schema.dimension());
        assertEquals(List.of("doc_id", "content", "metadata", "embedding"),
                List.of(schema.idField(), schema.contentField(), schema.metadataField(), schema.vectorField()));
        assertEquals(Set.of("listingId", "active"), space.fields().entrySet().stream()
                .filter(e -> e.getValue().required()).map(Map.Entry::getKey).collect(java.util.stream.Collectors.toSet()));
        assertEquals(Set.of(RagFilterOperator.EQ), space.fields().get("active").operators());
        assertEquals(Set.of(RagFilterOperator.EQ, RagFilterOperator.IN), space.fields().get("listingId").operators());
        assertEquals(Set.of("listingId", "active", "title", "address", "region", "layout", "area", "totalPrice",
                "status", "verified"), space.returnFields());
        RagDataset.main(new String[]{root.toString(), "dev"});
        var sample = Arrays.stream(JSON.readValue(root.resolve("dev/queries.json").toFile(), Query[].class))
                .map(Query::request).filter(q -> q.requestId().equals("dev-same-11")).findFirst().orElseThrow();
        assertEquals(RagSearchMode.HYBRID_RERANK, sample.requestedMode());
        assertEquals(RagFailurePolicy.STRICT, sample.failurePolicy());
        try (var fixture = new RagReplayFixture(root);
             var ctx = new AnnotationConfigApplicationContext()) {
            assertEquals(space, fixture.requireReady(SPACE));
            byte[] rows = watermarks(fixture);
            Files.write(snapshot, rows, StandardOpenOption.CREATE_NEW);
            var before = digest(rows);
            var hits = new AtomicInteger();
            var es = mock(ElasticsearchProjectionStore.class);
            var vector = mock(SpringAiMilvusDocumentStore.class);
            var rank = mock(BgeRerankService.class);
            when(es.search(eq(space), eq(sample.query()), anyList(), anyInt(), any())).thenAnswer(call -> {
                var result = fixture.recall(RagRecallMode.KEYWORD, sample.query(), call.getArgument(2), call.getArgument(3));
                assertFalse(result.isEmpty());
                hits.addAndGet(result.size());
                return result;
            });
            when(vector.search(eq(space), eq(sample.query()), anyList(), anyInt())).thenAnswer(call -> {
                var result = fixture.recall(RagRecallMode.VECTOR, sample.query(), call.getArgument(2), call.getArgument(3));
                assertFalse(result.isEmpty());
                hits.addAndGet(result.size());
                return result;
            });
            when(rank.rerank(eq(sample.query()), anyList(), eq(space.rerankProfile()))).thenAnswer(call -> {
                List<RagCandidate> candidates = call.getArgument(1);
                var scores = IntStream.range(0, candidates.size()).mapToObj(i -> new RerankValidator.RankedIndex(i, .8)).toList();
                return new RerankValidator().apply(candidates, scores, space.rerankProfile());
            });
            ctx.setEnvironment(env);
            ctx.registerBean(RagSpaceRegistry.class, () -> fixture, bean -> bean.setDestroyMethodName(""));
            ctx.registerBean(RagIndexService.class, () -> fixture.ledger);
            ctx.registerBean(ElasticsearchProjectionStore.class, () -> es);
            ctx.registerBean(SpringAiMilvusDocumentStore.class, () -> vector);
            ctx.registerBean(BgeRerankService.class, () -> rank);
            ctx.registerBean(RagRetrievalService.CandidateAuthorizer.class, () -> (request, scope) -> {
                throw new AssertionError("房源检索不得调用私有许可");
            });
            ctx.register(RagRetrievalService.class);
            ctx.refresh();
            var retrieval = ctx.getBean(RagRetrievalService.class);
            if (candidate) {
                // 固定调度也可能返回 rrf-v1。核实实际分支和批读对象，不能只根据响应推断开关。
                assertEquals("LEGACY", String.valueOf(ReflectionTestUtils.getField(retrieval, "listingMode")));
                assertNull(ReflectionTestUtils.getField(retrieval, "dispatcher"));
                var visibility = Objects.requireNonNull(ReflectionTestUtils.getField(retrieval, "visibility"));
                assertNull(ReflectionTestUtils.getField(visibility, "batch"));
            }
            var observations = new TreeMap<String, Object>();
            for (boolean versioned : List.of(false, true)) {
                clearInvocations(es, vector, rank);
                hits.set(0);
                long reads = fixture.pointReads();
                var client = new RagDevCaller().client(fixture, fixture.ledger, retrieval, versioned, 7);
                var response = client.search(sample);
                assertEquals(sample.requestId(), response.requestId());
                assertEquals(sample.requestedMode(), response.effectiveMode());
                assertFalse(response.degraded());
                assertTrue(response.failedStages().isEmpty());
                assertFalse(response.candidates().isEmpty());
                assertEquals("rrf-v1", response.strategyVersion());
                verify(es).search(eq(space), eq(sample.query()), anyList(), anyInt(), any());
                verify(vector).search(eq(space), eq(sample.query()), anyList(), anyInt());
                verify(rank).rerank(eq(sample.query()), anyList(), eq(space.rerankProfile()));
                verifyNoMoreInteractions(es, vector, rank);
                assertEquals(hits.get(), fixture.pointReads() - reads);
                assertEquals(before, digest(watermarks(fixture)));
                observations.put(versioned ? "versioned" : "legacy", Map.of("strategy", response.strategyVersion(),
                        "pointReads", fixture.pointReads() - reads, "hits", hits.get(),
                        "keywordCalls", mockingDetails(es).getInvocations().size(),
                        "vectorCalls", mockingDetails(vector).getInvocations().size(),
                        "reranks", mockingDetails(rank).getInvocations().size(),
                        "orderedCandidates", digest(JSON.writeValueAsBytes(response.candidates()))));
            }
            return Map.of("before", before, "after", digest(watermarks(fixture)), "spaces", spaces.size(),
                    "es", space.elasticsearchIndex(), "collection", space.vectorSchema().collection(),
                    "scoring", space.rerankProfile().scoringVersion(), "auth", observations,
                    "dev", digest(root.resolve("dev/manifest.json")));
        }
    }

    @Test void checkDefaults(@TempDir Path folder) throws Exception {
        probe(folder.resolve("dev-only"), folder.resolve("watermarks.json"), false);
    }

    public static void main(String[] args) throws Exception {
        var classes = Path.of(args[0]).toRealPath();
        for (var type : List.of(RagRetrievalService.class, RagIndexService.class)) {
            assertEquals(classes, Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath());
        }
        assertEquals(classes.resolve("application.yml"), Path.of(new ClassPathResource("application.yml").getURI()).toRealPath());
        assertTrue(Set.of("A", "candidate").contains(args[4]));
        JSON.writeValue(Path.of(args[1]).toFile(), probe(Path.of(args[2]), Path.of(args[3]), args[4].equals("candidate")));
    }
}
