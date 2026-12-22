package com.bkanent.rag.evaluation;

import com.bkanent.common.rag.RagException;
import com.bkanent.rag.config.ManagedRagSpaceRegistry;
import com.bkanent.rag.config.RagRuntimeConfiguration;
import com.bkanent.rag.index.RagIndexService;
import com.bkanent.rag.index.JdbcRagIndexRepository;
import com.zaxxer.hikari.HikariDataSource;
import com.bkanent.rag.rerank.BgeRerankService;
import com.bkanent.rag.security.http.RagElasticsearchTransportConfiguration;
import com.bkanent.rag.security.http.RagHttpTransportConfiguration;
import com.bkanent.rag.storage.*;
import io.milvus.client.MilvusServiceClient;
import org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration;
import org.springframework.ai.retry.autoconfigure.SpringAiRetryAutoConfiguration;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.data.elasticsearch.ElasticsearchDataAutoConfiguration;
import org.springframework.boot.autoconfigure.elasticsearch.ElasticsearchClientAutoConfiguration;
import org.springframework.boot.autoconfigure.elasticsearch.ElasticsearchRestClientAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;

import javax.sql.DataSource;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Files;
import java.util.Map;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static com.bkanent.rag.evaluation.RagDataset.SPACE;

/** 只装配原版 RAG 后端。没有定时修复、注册中心、外部业务调用或自动建空间。 */
@Import({RagRuntimeConfiguration.class, RagHttpTransportConfiguration.class,
        RagElasticsearchTransportConfiguration.class, ElasticsearchProjectionStore.class,
        ElasticsearchDeadlineReader.class, SpringAiMilvusDocumentStore.class, BgeRerankService.class})
@ImportAutoConfiguration({ElasticsearchRestClientAutoConfiguration.class, ElasticsearchClientAutoConfiguration.class,
        ElasticsearchDataAutoConfiguration.class, JacksonAutoConfiguration.class,
        SpringAiRetryAutoConfiguration.class, OpenAiEmbeddingAutoConfiguration.class})
final class RagDevBaseline {
    private static final String URL = "jdbc:mysql://mysql:3306/bk_rag?sslMode=REQUIRED&connectTimeout=5000"
            + "&socketTimeout=10000&serverTimezone=Asia/Shanghai";
    private static final Path TEMPLATE = Path.of("../nacos/rag-service.yaml");

    private static void require(boolean ok) {
        if (!ok) throw new IllegalStateException("开发组前置条件不符");
    }

    record Window(String id, String tools, int limit, Instant end) {
        static Window parse(String[] args, Instant now) {
            if (args.length == 1 && List.of("PREFLIGHT", "VERIFY_LOADED").contains(args[0])) return null;
            require(args.length == 6 && "RAG-T05-001".equals(args[0])
                    && args[1].matches("[A-Za-z0-9_-]{1,48}") && args[2].matches("[0-9a-f]{40}")
                    && "r01-exclusive+restore+index+lag+stale+dev-export+free-models".equals(args[5]));
            int limit = Integer.parseInt(args[3]);
            Instant end = Instant.ofEpochSecond(Long.parseLong(args[4]));
            require(limit > 0 && limit <= RagDevModels.LIMIT && end.isAfter(now)
                    && !end.isAfter(now.plusSeconds(7200)));
            return new Window(args[1], args[2], limit, end);
        }
    }

    public static void main(String[] args) {
        String stage = "INPUT";
        try {
            Window window = Window.parse(args, Instant.now());
            boolean loaded = "VERIFY_LOADED".equals(args[0]);
            var input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
            String password = input.readLine();
            String apiKey = window == null ? null : input.readLine();
            require(password != null && !password.isBlank() && input.readLine() == null);
            if (window != null) require(apiKey != null && !apiKey.isBlank());
            Path data = Path.of("target/dev-input");
            RagDataset.main(new String[]{data.toString(), "dev"});
            var models = new RagDevModels(data, Path.of("target/models.log"), window == null ? 0 : window.limit(),
                    Clock.systemUTC(), window == null ? Instant.now().plusSeconds(120) : window.end());
            stage = "CONFIG";
            // 仅允许固定的 Docker 服务名，拒绝从宿主环境重定向后端或继承模型凭据。
            var env = new MockEnvironment().withProperty("RAG_ELASTICSEARCH_URIS", "http://elasticsearch:9200")
                    .withProperty("RAG_MILVUS_HOST", "milvus");
            if (window != null) env.setProperty("SILICONFLOW_API_KEY", apiKey);
            for (String key : List.of("RAG_AUTH_RPC_SECRET", "AUTH_RAG_RPC_RESPONSE_SECRET",
                    "LISTING_RAG_RPC_SECRET", "MEMORY_RAG_RPC_SECRET", "AGENT_RAG_RPC_SECRET")) {
                env.setProperty(key, UUID.randomUUID().toString());
            }
            new YamlPropertySourceLoader().load("baseline", new FileSystemResource(TEMPLATE))
                    .forEach(env.getPropertySources()::addLast);
            try (var db = new HikariDataSource(); var ctx = new AnnotationConfigApplicationContext()) {
                db.setJdbcUrl(URL);
                db.setMaximumPoolSize(4);
                db.setConnectionTimeout(5000);
                db.setUsername("rag_runtime");
                db.setPassword(password);
                db.setReadOnly(window == null);
                ctx.setEnvironment(env);
                ctx.getBeanFactory().addBeanPostProcessor(models);
                ctx.registerBean(DataSource.class, () -> db);
                ctx.register(RagDevBaseline.class);
                ctx.refresh();
                var registry = ctx.getBean(ManagedRagSpaceRegistry.class);
                var space = registry.require(SPACE);
                require("rag_listing_knowledge_v1".equals(space.elasticsearchIndex())
                        && "rag_listing_knowledge_sf_bge_m3_v1".equals(space.vectorSchema().collection())
                        && RagBaselineFlow.SCORE.equals(space.rerankProfile().scoringVersion()));
                stage = "MYSQL";
                var jdbc = new JdbcTemplate(db);
                require(jdbc.queryForObject("SELECT COUNT(*) FROM rag_document_state", Long.class) == (loaded ? 120 : 0)
                        && jdbc.queryForObject("SELECT COUNT(*) FROM rag_index_event", Long.class) == (loaded ? 140 : 0));
                stage = "ES_SCHEMA";
                ctx.getBean(ElasticsearchProjectionStore.class).inspectSchema(space);
                stage = "MILVUS_SCHEMA";
                ctx.getBean(SpringAiMilvusDocumentStore.class).verifySchema(space);
                stage = "WATERMARK";
                try (var stores = new RagBaselineStores(ctx.getBean(ElasticsearchDeadlineReader.class),
                        ctx.getBean("ragActualMilvusClient", MilvusServiceClient.class), data)) {
                    var client = new RagDevCaller().client(registry, ctx.getBean(RagIndexService.class), null, false, 7);
                    var flow = new RagBaselineFlow(data, client, stores);
                    // 已装载复核只查账本与物理存储，不触发能力续期、重派或补偿。
                    var before = flow.inspect(loaded ? RagBaselineFlow.Step.VERIFY : RagBaselineFlow.Step.SEED);
                    require(models.totals().equals(new RagDevModels.Totals(0, 0)));
                    RagDataset.write(Path.of("target/preflight.json"), before);
                    System.out.println("T05 " + (loaded ? "VERIFY_LOADED " : "PREFLIGHT ") + before + " probes=0");
                    if (window != null) {
                        stage = "DEV";
                        execute(ctx, window, stores, data, models, jdbc);
                    }
                }
            }
        } catch (Exception | AssertionError failure) {
            // 驱动异常可能包含连接参数。仅输出阶段名、类型和已知错误码。
            Throwable cause = failure;
            while (cause.getCause() != null && cause != cause.getCause()) cause = cause.getCause();
            System.out.println("T05 FAILED " + stage + " "
                    + (cause instanceof RagException ex ? ex.code() : cause.getClass().getSimpleName())
                    + (cause.getStackTrace().length == 0 ? "" : " at " + cause.getStackTrace()[0]));
            System.exit(1);
        }
    }

    private static void execute(AnnotationConfigApplicationContext ctx, Window window, RagBaselineStores stores,
                                Path data, RagDevModels models, JdbcTemplate jdbc) throws Exception {
        // 跨临时构建目录保留同号拒绝标记。中断不自动补发，也不自动清理现场。
        var out = Files.createDirectory(Path.of("target", "reports"));
        var shared = Path.of("/workspace/rag-service/target").toRealPath();
        require(out.toRealPath().startsWith(shared));
        Files.createFile(shared.resolve("RAG-T05-001-" + window.id() + ".started"));
        var registry = ctx.getBean(ManagedRagSpaceRegistry.class);
        var es = ctx.getBean(ElasticsearchProjectionStore.class);
        var milvus = ctx.getBean(SpringAiMilvusDocumentStore.class);
        var ledger = ctx.getBean(RagIndexService.class);
        var run = new RagDevRun(data, out, models, registry, ledger, stores);
        models.checkWindow();
        registry.requireReady(SPACE, java.util.EnumSet.of(com.bkanent.common.rag.RagStage.KEYWORD,
                com.bkanent.common.rag.RagStage.VECTOR, com.bkanent.common.rag.RagStage.EMBEDDING,
                com.bkanent.common.rag.RagStage.RERANK));
        require(models.totals().equals(new RagDevModels.Totals(1, 1)));
        models.verifyCalls();
        run.load(ctx.getBean(JdbcRagIndexRepository.class), es, milvus);
        models.verifyCalls();
        require(jdbc.queryForObject("SELECT COUNT(*) FROM rag_document_state", Long.class) == 120
                && jdbc.queryForObject("SELECT COUNT(*) FROM rag_index_event", Long.class) == 140);
        var file = out.resolve("conditions.json");
        RagDataset.write(file, Map.of("base", RagBaselineFlow.BASE, "tools", window.tools(), "window", window.id(),
                "modelEvidence", "sha256-f32be-milvus-v2",
                "config", RagDataset.digest(TEMPLATE), "execution", RagBaselineFlow.EXECUTION,
                "watermark", RagDataset.digest(out.resolve("loaded.json")),
                "contract", RagDataset.digest(Path.of("src/test/resources/rag-contract/business-v1.json")),
                "budget", window.limit(), "deadline", window.end().toString()));
        RagDataset.write(out.resolve("provenance.json"), Map.of(
                "RAG", "A / MySQL / ES / Milvus / SiliconFlow",
                "RECALL", "融合后重排输入，原始路内顺序见 attempts",
                "RERANK", "重排输出", "RETURN", "原版 RPC 提供者经 fastjson2ctor 编解码返回",
                "Auth", "合成 BROKER 双协议签名替身", "DOMAIN", "未实测，业务契约另见离线套件",
                "Memory", "仅离线许可与撤回契约", "SQL", "只计可见性校验，不计驱动重试"));
        for (boolean versioned : List.of(false, true)) {
            var capture = new RagDevCapture(models);
            var service = capture.observe(registry, es::search, (s, q, f, n, t) -> milvus.search(s, q, f, n),
                    ctx.getBean(BgeRerankService.class)::rerank, ledger);
            try {
                run.replay(versioned, service, capture, RagDataset.digest(file));
            } finally {
                service.close();
            }
        }
        models.checkWindow();
        models.verifyCalls();
        RagDataset.write(out.resolve("models.json"), models.totals());
        System.out.println("T05 DEV recorded " + models.totals());
    }
}
