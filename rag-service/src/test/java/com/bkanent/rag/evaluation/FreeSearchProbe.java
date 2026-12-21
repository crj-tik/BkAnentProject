package com.bkanent.rag.evaluation;

import com.bkanent.rag.security.http.RagHttpDeadline;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.springframework.http.HttpMethod.*;

/** 只验证托管检索的协议与过滤边界。合成向量不参与质量评测。 */
final class FreeSearchProbe {
    static final String ZILLIZ = "/v2/vectordb/";
    private static final int MAX_RESPONSE = 64 * 1024;
    private static final int DIMENSION = 1024;

    record Row(int id, String place, boolean active, int yuan) {
        static Row from(int id, RagDataset.Listing listing) {
            var fields = listing.history().get(0).document().attributes();
            String place = fields.get("title").scalar().split("·")[0];
            boolean active = Boolean.parseBoolean(fields.get("active").scalar());
            int yuan = new BigDecimal(fields.get("totalPrice").scalar()).movePointRight(4).intValueExact();
            return new Row(id, place, active, yuan);
        }

        float[] vector() {
            float[] vector = new float[DIMENSION];
            vector[0] = 1;
            vector[1] = id - 1;
            return vector;
        }
    }

    static List<Row> prepare(Path target) throws IOException {
        RagDataset.main(new String[]{target.toString(), "dev"});
        new RagDatasetAudit().audit(target, "dev");
        var homes = RagDataset.JSON.readValue(target.resolve("dev/listings.json").toFile(), RagDataset.Listing[].class);
        // 同小区的预算边界、超出一元、已下架。样本变化时拒绝发起云端校验。
        var rows = List.of(Row.from(1, homes[6]), Row.from(2, homes[9]), Row.from(3, homes[10]));
        require(rows.stream().map(Row::place).distinct().count() == 1 && !rows.get(0).place().isBlank()
                && rows.get(0).active() && rows.get(1).active() && !rows.get(2).active()
                && rows.get(0).yuan() == 3510000 && rows.get(1).yuan() == 3510001);
        return rows;
    }

    private final RestClient client;
    private final List<Row> rows;
    final String name = "rag_probe_" + UUID.randomUUID().toString().replace("-", "");
    private String stage = "check";
    private String cleanup = "none";
    private String failureCode = "";

    FreeSearchProbe(RestClient client, List<Row> rows) {
        this.client = client;
        this.rows = rows;
    }

    String report() {
        return "stage=" + stage + " resource=" + name + " cleanup=" + cleanup + failureCode;
    }

    void run(boolean zilliz, boolean smoke) throws IOException {
        if (zilliz) {
            var names = vectorCall("collections/list", Map.of());
            require(names.isArray());
            // 创建可能幂等，写入仅限空的专用测试库。
            if (smoke) require(names.isEmpty());
        } else {
            require("opensearch".equals(call(GET, "/", null).at("/version/distribution").asText()));
        }
        if (!smoke) return;

        stage = "create";
        cleanup = "inspect";
        if (zilliz) {
            vectorCall("collections/create", Map.of("collectionName", name, "dimension", DIMENSION,
                    "metricType", "COSINE", "idType", "Int64", "autoID", false,
                    "primaryFieldName", "id", "vectorFieldName", "vector"));
        } else {
            var mapping = Map.of("dynamic", "strict", "properties", Map.of(
                    "active", Map.of("type", "boolean"), "yuan", Map.of("type", "long"),
                    "place", Map.of("type", "text")));
            var settings = Map.of("number_of_shards", 1, "number_of_replicas", 0);
            var created = call(PUT, "/" + name, Map.of("settings", settings, "mappings", mapping));
            require(created.path("acknowledged").booleanValue() && name.equals(created.path("index").asText()));
        }
        // 只有本次确认创建成功的资源才允许清理。超时或冲突时不推断所有权。
        try {
            stage = "insert";
            if (zilliz) {
                var data = rows.stream().map(r -> Map.of("id", r.id(), "vector", r.vector(),
                        "active", r.active(), "yuan", r.yuan())).toList();
                var inserted = vectorCall("entities/insert", Map.of("collectionName", name, "data", data));
                require(inserted.path("insertCount").asInt() == rows.size());
            } else {
                for (Row row : rows) {
                    var result = call(PUT, "/" + name + "/_create/" + row.id() + "?refresh=wait_for",
                            Map.of("place", row.place(), "active", row.active(), "yuan", row.yuan()));
                    require("created".equals(result.path("result").asText()));
                }
            }
            stage = "all";
            verify(zilliz, Set.of("1", "2", "3"), false, false);
            stage = "active";
            verify(zilliz, Set.of("1", "2"), true, false);
            stage = "budget";
            verify(zilliz, Set.of("1"), true, true);
            stage = "cleanup";
        } finally {
            cleanup = "failed";
            if (zilliz) {
                vectorCall("collections/drop", Map.of("collectionName", name));
            } else {
                require(call(DELETE, "/" + name, null).path("acknowledged").booleanValue());
            }
            cleanup = "done";
        }
        stage = "complete";
    }

    private void verify(boolean zilliz, Set<String> expected, boolean active, boolean budget) throws IOException {
        int cap = rows.get(0).yuan();
        JsonNode hits;
        if (zilliz) {
            String filter = active ? "active == true" : "";
            if (budget) filter += " && yuan <= " + cap;
            hits = vectorCall("entities/search", Map.of("collectionName", name, "limit", 10,
                    "data", List.of(rows.get(0).vector()), "filter", filter, "consistencyLevel", "Strong"));
        } else {
            var filters = new ArrayList<Object>();
            if (active) filters.add(Map.of("term", Map.of("active", true)));
            if (budget) filters.add(Map.of("range", Map.of("yuan", Map.of("lte", cap))));
            var query = Map.of("must", Map.of("match", Map.of("place", rows.get(0).place())), "filter", filters);
            var result = call(POST, "/" + name + "/_search", Map.of("_source", false,
                    "size", 10, "query", Map.of("bool", query)));
            require(result.path("timed_out").isBoolean() && !result.path("timed_out").booleanValue()
                    && result.at("/_shards/failed").asInt(-1) == 0);
            hits = result.at("/hits/hits");
        }
        require(hits.isArray() && hits.size() == expected.size());
        Set<String> ids = new HashSet<>();
        for (var hit : hits) {
            ids.add(hit.path(zilliz ? "id" : "_id").asText());
            var score = hit.path(zilliz ? "distance" : "_score");
            require(score.isNumber() && Double.isFinite(score.doubleValue()));
        }
        require(expected.equals(ids));
    }

    private JsonNode vectorCall(String action, Object body) throws IOException {
        JsonNode result = call(POST, ZILLIZ + action, body);
        JsonNode code = result.path("code");
        require(code.isIntegralNumber() && code.canConvertToInt());
        if (code.intValue() != 0) {
            failureCode = " providerCode=" + code.intValue();
            throw new IllegalStateException("托管服务返回失败");
        }
        return result.path("data");
    }

    private JsonNode call(HttpMethod method, String path, Object body) throws IOException {
        try (var ignored = RagHttpDeadline.open(Duration.ofSeconds(8))) {
            var request = client.method(method).uri(path);
            if (body != null) request.contentType(MediaType.APPLICATION_JSON).body(RagDataset.JSON.writeValueAsBytes(body));
            return request.exchange((req, res) -> {
                if (!res.getStatusCode().is2xxSuccessful()) {
                    failureCode = " httpStatus=" + res.getStatusCode().value();
                    throw new IllegalStateException("托管服务请求失败");
                }
                byte[] response = res.getBody().readNBytes(MAX_RESPONSE + 1);
                require(response.length <= MAX_RESPONSE);
                return RagDataset.JSON.readTree(response);
            });
        }
    }

    private static void require(boolean ok) {
        if (!ok) throw new IllegalStateException("托管检索验证未通过");
    }
}
