package com.bkanent.rag.evaluation;

import com.bkanent.common.rag.*;
import com.bkanent.rag.config.RagProperties;
import com.bkanent.rag.evaluation.RagDataset.Listing;
import com.bkanent.rag.evaluation.RagDataset.Revision;
import com.bkanent.rag.index.IndexDocument;
import com.bkanent.rag.index.JdbcRagIndexRepository;
import com.bkanent.rag.index.RagIndexService;
import com.bkanent.rag.retrieval.RecallHit;
import com.bkanent.rag.storage.*;
import org.h2.jdbcx.JdbcDataSource;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;

import static com.bkanent.rag.evaluation.RagDataset.SPACE;

/** 仅加载开发组。账本由 H2 承载，双路固定输入与标注隔离，不连接真实集群。 */
final class RagReplayFixture implements AutoCloseable, RagSpaceRegistry {
    private final JdbcDataSource db = new JdbcDataSource();
    private final Connection lifetime;
    private final JdbcTemplate jdbc;
    private final RagSpaceDefinition space;
    private final Map<String, RagSpaceDefinition> templates;
    private final Map<String, RagSpaceDefinition> memorySpaces = new HashMap<>();
    private record Projection(RecallHit hit, String neighborhood) { }
    private final Map<RagRecallMode, List<Projection>> projections = new EnumMap<>(RagRecallMode.class);
    final RagIndexService ledger;

    RagReplayFixture(Path root) throws IOException, SQLException {
        new RagDatasetAudit().audit(root, "dev");
        var config = new YamlPropertySourceLoader().load("rag", new FileSystemResource("../nacos/rag-service.yaml"));
        templates = new Binder(ConfigurationPropertySources.from(config)).bind("rag", RagProperties.class).get().spaces();
        space = Objects.requireNonNull(templates.get(SPACE));
        var execution = RagDataset.JSON.readTree(root.resolve("execution.json").toFile());
        var schema = space.vectorSchema();
        String endpoint = Objects.toString(config.get(0).getProperty("spring.ai.openai.base-url"))
                + config.get(0).getProperty("spring.ai.openai.embedding.embeddings-path");
        if (!endpoint.equals(execution.required("endpoint").asText())
                || !execution.required("rerankEndpoint").asText().equals(config.get(0).getProperty("rag.rerank.endpoint"))
                || !space.rerankProfile().modelVersion().equals(execution.required("reranker").asText())
                || !space.rerankProfile().scale().name().equals(execution.required("scale").asText())
                || !space.rerankProfile().scoringVersion().equals(execution.required("scoringVersion").asText())
                || !schema.modelVersion().equals(execution.required("embedding").asText())
                || schema.dimension() != execution.required("dimension").asInt()
                || !schema.collection().equals(execution.required("collection").asText())
                || !RagDataset.digest(root.resolve("dev/manifest.json"))
                        .equals(execution.required("manifests").required("dev").asText())) {
            throw new IllegalStateException("运行条件与开发组或空间配置不一致");
        }
        db.setURL("jdbc:h2:mem:replay_" + UUID.randomUUID() + ";MODE=MySQL;QUERY_STATISTICS=TRUE");
        lifetime = db.getConnection();
        jdbc = new JdbcTemplate(db);
        ledger = new RagIndexService(new JdbcRagIndexRepository(db));
        try {
            // 只在全新内存库使用原迁移的账本表结构，避免与真实数据库或其他用例共享状态。
            String ddl = Files.readString(Path.of("../sql/migrations/20261012_rag_control.sql"));
            int start = ddl.indexOf("CREATE TABLE IF NOT EXISTS rag_document_state");
            int end = ddl.indexOf(" ENGINE=InnoDB", start);
            jdbc.execute(ddl.substring(start, end));
            for (var mode : RagRecallMode.values()) projections.put(mode, new ArrayList<>());
            for (Listing listing : RagDataset.JSON.readValue(root.resolve("dev/listings.json").toFile(), Listing[].class)) {
                load(listing);
            }
            verifyWatermarks();
        } catch (IOException | RuntimeException | Error e) {
            close();
            throw e;
        }
    }

    private void load(Listing home) {
        Revision target = home.history().get(home.history().size() - 1);
        boolean synced = home.esRevision() == target.revision() && home.vectorRevision() == target.revision();
        jdbc.update("""
                INSERT INTO rag_document_state (space_id, document_id, latest_revision, latest_hash,
                    schema_version, tombstone, state, keyword_applied_revision, vector_applied_revision, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, CURRENT_TIMESTAMP)
                """, SPACE, home.documentId(), target.revision(), target.contentHash(), space.schemaVersion(),
                target.document() == null, synced ? "APPLIED" : "APPLYING", home.esRevision(), home.vectorRevision());
        for (var mode : RagRecallMode.values()) {
            int version = mode == RagRecallMode.KEYWORD ? home.esRevision() : home.vectorRevision();
            Revision source = home.history().get(version - 1);
            if (source.document() == null) continue;
            var event = new RagIndexEvent(1, source.eventId(), source.eventId(), SPACE, home.documentId(),
                    version, space.schemaVersion(), source.operation(), source.contentHash(), source.document(),
                    Instant.parse(source.createdAt()));
            var metadata = ProjectionCodec.metadata(new IndexDocument(event, ""), space);
            double score = mode == RagRecallMode.KEYWORD ? 1000 - projections.get(mode).size()
                    : (projections.get(mode).size() + 1) / 120.0;
            var hit = ProjectionCodec.hit(ProjectionCodec.physicalId(home.documentId()),
                    source.document().content(), metadata, score, mode, space);
            // 只提取当前投影自己的静态标题字段。不得跨路借用较新修订，也不缓存查询或授权结果。
            String neighborhood = hit.candidate().metadata().get("title").scalar().split("·")[0];
            projections.get(mode).add(new Projection(hit, neighborhood));
        }
    }

    // 只将显式生成的记忆样本装入本次内存账本，不向房源回放开放其余模板。
    Map<RagRecallMode, RecallHit> addMemory(String spaceId, String id, RagDocument document) {
        var definition = Objects.requireNonNull(templates.get(spaceId));
        if (!"memory-service".equals(definition.ownerDomain())) throw new IllegalArgumentException("仅可装载记忆样本");
        String hash = RagCanonicalHash.documentHash(RagIndexOperation.UPSERT, document);
        var event = new RagIndexEvent(1, id, id, spaceId, id, 1, definition.schemaVersion(),
                RagIndexOperation.UPSERT, hash, document, RagDataset.CLOCK);
        var metadata = ProjectionCodec.metadata(new IndexDocument(event, ""), definition);
        jdbc.update("""
                INSERT INTO rag_document_state (space_id, document_id, latest_revision, latest_hash,
                    schema_version, tombstone, state, keyword_applied_revision, vector_applied_revision, updated_at)
                VALUES (?, ?, 1, ?, ?, FALSE, 'APPLIED', 1, 1, CURRENT_TIMESTAMP)
                """, spaceId, id, hash, definition.schemaVersion());
        Map<RagRecallMode, RecallHit> hits = new EnumMap<>(RagRecallMode.class);
        for (var mode : RagRecallMode.values()) {
            hits.put(mode, ProjectionCodec.hit(ProjectionCodec.physicalId(id), document.content(), metadata,
                    0.9, mode, definition));
        }
        memorySpaces.put(spaceId, definition);
        return hits;
    }

    private void verifyWatermarks() {
        if (jdbc.queryForObject("SELECT COUNT(*) FROM rag_document_state", Integer.class) != 120) {
            throw new IllegalStateException("开发组装载不全");
        }
        for (List<Projection> route : projections.values()) {
            long visible = route.stream().map(Projection::hit).map(RecallHit::candidate).filter(c -> ledger.visible(SPACE, c))
                    .filter(c -> "true".equals(c.metadata().get("active").scalar())).count();
            if (route.size() != 110 || visible != 80) throw new IllegalStateException("离线双路水位不符");
        }
    }

    /** 供本地负载测试对只读账本逐次计数，仍使用本轮的隔离 H2 数据库。 */
    javax.sql.DataSource ledgerSource() { return db; }

    long pointReads() {
        return jdbc.queryForObject("""
                SELECT COALESCE(SUM(EXECUTION_COUNT),0) FROM INFORMATION_SCHEMA.QUERY_STATISTICS
                WHERE SQL_STATEMENT LIKE 'SELECT % FROM rag_document_state WHERE space_id=? AND document_id=?'
                """, Long.class);
    }

    long ledgerReads() {
        return jdbc.queryForObject("""
                SELECT COALESCE(SUM(EXECUTION_COUNT),0) FROM INFORMATION_SCHEMA.QUERY_STATISTICS
                WHERE SQL_STATEMENT LIKE 'SELECT % FROM rag_document_state WHERE space_id=? AND document_id%'
                  AND SQL_STATEMENT NOT LIKE '%INFORMATION_SCHEMA.QUERY_STATISTICS%'
                """, Long.class);
    }

    static RagSearchRequest modeRequest(RagSearchRequest q, RagSearchMode mode, RagFailurePolicy failure) {
        boolean ranked = mode.name().endsWith("_RERANK");
        boolean keyword = !mode.name().startsWith("VECTOR");
        boolean vector = !mode.name().startsWith("KEYWORD");
        var recall = new RagRecallOptions(keyword && vector, keyword && vector ? null
                : keyword ? RagRecallMode.KEYWORD : RagRecallMode.VECTOR, keyword ? 100 : null, vector ? 100 : null);
        return new RagSearchRequest(1, q.requestId(), q.spaceId(), q.query(), q.filters(), recall,
                q.fusion(), ranked, ranked ? 100 : null, 5, failure).normalized();
    }

    List<RecallHit> recall(RagRecallMode mode, String query, List<RagFilter> filters, int limit) {
        // 刻意使用相反的路内顺序，只用小区文本匹配与原过滤，禁止按标准答案决定召回或次序。
        List<RecallHit> selected = new ArrayList<>();
        for (var entry : projections.get(mode)) {
            var hit = entry.hit();
            if (query.contains(entry.neighborhood()) && ProjectionFilters.matches(hit.candidate().metadata(), filters)) {
                selected.add(hit);
            }
        }
        if (mode == RagRecallMode.VECTOR) Collections.reverse(selected);
        return selected.stream().limit(limit).toList();
    }

    @Override public RagSpaceDefinition require(String spaceId) {
        if (SPACE.equals(spaceId)) return space;
        RagSpaceDefinition memory = memorySpaces.get(spaceId);
        if (memory == null) throw new RagException(RagErrorCode.SPACE_NOT_READY);
        return memory;
    }

    @Override public RagSpaceDefinition requireReady(String spaceId) { return require(spaceId); }

    @Override public void close() throws SQLException { lifetime.close(); }
}
