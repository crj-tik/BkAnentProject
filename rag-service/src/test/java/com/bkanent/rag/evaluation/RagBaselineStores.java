package com.bkanent.rag.evaluation;

import com.bkanent.common.rag.RagRecallMode;
import com.bkanent.rag.evaluation.RagBaselineFlow.Stored;
import com.bkanent.rag.storage.ProjectionCodec;
import com.bkanent.rag.storage.ProjectionFilters;
import com.bkanent.rag.storage.ElasticsearchDeadlineReader;
import org.elasticsearch.client.Request;
import com.fasterxml.jackson.databind.JsonNode;
import com.google.gson.JsonObject;
import io.milvus.client.MilvusServiceClient;
import io.milvus.common.clientenum.ConsistencyLevelEnum;
import io.milvus.param.ConnectParam;
import io.milvus.param.dml.QueryParam;
import io.milvus.response.QueryResultsWrapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** 读取隔离后端的版本元数据。读取失败、超限或部分分片失败均不能当成空库。 */
final class RagBaselineStores implements RagBaselineFlow.Stores, AutoCloseable {
    private static final String COLLECTION = "rag_listing_knowledge_sf_bge_m3_v1";
    private final MilvusServiceClient milvus;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4))
            .proxy(HttpClient.Builder.NO_PROXY).followRedirects(HttpClient.Redirect.NEVER).build();
    private final int esPort;
    private final ElasticsearchDeadlineReader reader;
    private final Map<String, RagDataset.Listing> dev = new HashMap<>();

    RagBaselineStores(ElasticsearchDeadlineReader reader, MilvusServiceClient milvus, Path data) throws IOException {
        this.reader = java.util.Objects.requireNonNull(reader);
        this.milvus = milvus;
        this.esPort = 0;
        for (var home : RagDataset.JSON.readValue(data.resolve("dev/listings.json").toFile(), RagDataset.Listing[].class)) {
            dev.put(home.documentId(), home);
        }
    }

    RagBaselineStores(int esPort, int vectorPort, String token) {
        this.esPort = esPort;
        reader = null;
        milvus = new MilvusServiceClient(ConnectParam.newBuilder().withHost("127.0.0.1").withPort(vectorPort)
                .withAuthorization(token).withConnectTimeout(4, TimeUnit.SECONDS)
                .withRpcDeadline(8, TimeUnit.SECONDS).build());
    }

    @Override public Map<String, Stored> read(RagRecallMode route) throws IOException {
        return switch (route) {
            case KEYWORD -> keyword();
            case VECTOR -> vector();
        };
    }

    @Override public void awaitRefresh() throws IOException {
        // 仅在写入批次后刷新本次获准的专用索引；账本按主键回读成功不保证全量搜索已可见。
        if (reader == null) throw new IOException("不允许刷新外部索引");
        var response = reader.read(new Request("POST", "/rag_listing_knowledge_v1/_refresh"),
                Duration.ofSeconds(8), 65536);
        try (var input = response.getEntity().getContent()) {
            if (RagDataset.JSON.readTree(input).at("/_shards/failed").asInt(-1) != 0) {
                throw new IOException("开发组索引刷新失败");
            }
        }
    }

    private Map<String, Stored> keyword() throws IOException {
        if (reader != null) {
            var request = new Request("GET", "/rag_listing_knowledge_v1/_search");
            request.addParameter("size", "121");
            request.addParameter("track_total_hits", "true");
            request.addParameter("allow_partial_search_results", "false");
            request.addParameter("_source", "documentId,content,metadata");
            var result = reader.read(request, Duration.ofSeconds(8), 1024 * 1024);
            try (var input = result.getEntity().getContent()) {
                var json = RagDataset.JSON.readTree(input);
                var snapshot = decode(json);
                for (var hit : json.at("/hits/hits")) {
                    var source = hit.required("_source");
                    String id = hit.get("_id").textValue();
                    if (!id.equals(source.path("documentId").textValue())) throw new IOException("关键词逻辑主键不符");
                    verify(dev.get(id), source.required("metadata"), source.path("content").textValue());
                }
                return snapshot;
            }
        }
        URI uri = URI.create("http://127.0.0.1:" + esPort + "/rag_listing_knowledge_v1/_search"
                + "?size=121&track_total_hits=true&allow_partial_search_results=false"
                + "&_source=metadata.documentId,metadata.projectionVersion,metadata.contentHash");
        var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(8)).GET().build();
        try {
            var response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200) throw new IOException("关键词快照读取失败");
            return decode(RagDataset.JSON.readTree(response.body()));
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IOException("快照读取中断");
        }
    }

    static Map<String, Stored> decode(JsonNode result) throws IOException {
        var hits = result.at("/hits/hits");
        if (!result.path("timed_out").isBoolean() || result.path("timed_out").booleanValue()
                || result.at("/_shards/failed").asInt(-1) != 0 || !hits.isArray() || hits.size() > 120
                || !"eq".equals(result.at("/hits/total/relation").asText())
                || hits.size() != result.at("/hits/total/value").asInt(-1)) {
            throw new IOException("关键词快照不完整");
        }
        Map<String, Stored> rows = new HashMap<>();
        for (var row : hits) {
            var meta = row.at("/_source/metadata");
            String id = row.required("_id").asText();
            if (!id.equals(meta.required("documentId").asText())) throw new IOException("关键词主键不符");
            put(rows, id, meta);
        }
        return rows;
    }

    private Map<String, Stored> vector() throws IOException {
        var response = milvus.query(QueryParam.newBuilder().withDatabaseName("default")
                .withCollectionName(COLLECTION).withConsistencyLevel(ConsistencyLevelEnum.STRONG)
                .withExpr("doc_id >= \"\"").withOutFields(reader == null ? List.of("doc_id", "metadata")
                        : List.of("doc_id", "metadata", "content")).withLimit(121L).build());
        if (response == null || response.getStatus() != 0 || response.getData() == null) {
            throw new IOException("向量快照读取失败");
        }
        Map<String, Stored> rows = new HashMap<>();
        for (var row : new QueryResultsWrapper(response.getData()).getRowRecords()) {
            if (!(row.get("metadata") instanceof JsonObject obj)) throw new IOException("缺少向量元数据");
            var meta = RagDataset.JSON.readTree(obj.toString());
            String id = meta.required("documentId").asText();
            if (!ProjectionCodec.physicalId(id).equals(row.get("doc_id"))) throw new IOException("向量主键不符");
            put(rows, id, meta);
            if (reader != null) verify(dev.get(id), meta, (String) row.get("content"));
        }
        return rows;
    }

    // 不能只信随记录一起写入的摘要。按实际版本逐字段核实正文、硬过滤和可见性。
    static void verify(RagDataset.Listing home, JsonNode meta, String content) throws IOException {
        int revision = meta.path("projectionVersion").asInt();
        if (home == null || revision < 1 || revision > home.history().size()) throw new IOException("开发组版本不符");
        var event = home.history().get(revision - 1);
        var doc = event.document();
        if (doc == null || !doc.content().equals(content) || !event.contentHash().equals(meta.path("contentHash").textValue())
                || !"1".equals(meta.path("schemaVersion").textValue())
                || !meta.path("tombstone").isBoolean() || meta.get("tombstone").booleanValue()) {
            throw new IOException("开发组物理正文或状态不符");
        }
        for (var attribute : doc.attributes().entrySet()) {
            var field = meta.path(attribute.getKey());
            Object raw = ProjectionFilters.raw(attribute.getValue());
            if (raw instanceof Double number ? !field.isNumber() || number.doubleValue() != field.doubleValue()
                    : !field.equals(RagDataset.JSON.valueToTree(raw))) throw new IOException("开发组投影字段不符");
        }
    }

    private static void put(Map<String, Stored> rows, String id, JsonNode meta) throws IOException {
        var revision = meta.required("projectionVersion");
        String hash = meta.required("contentHash").asText();
        if (!revision.isIntegralNumber() || !revision.canConvertToLong() || revision.asLong() < 1 || !hash.matches("[0-9a-f]{64}")
                || rows.putIfAbsent(id, new Stored(revision.asLong(), hash)) != null || rows.size() > 120) {
            throw new IOException("物理修订、摘要或记录数不符");
        }
    }

    @Override public void close() { milvus.close(); }
}
