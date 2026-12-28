package com.bkanent.rag.evaluation;

import com.bkanent.common.rag.*;
import com.bkanent.rag.storage.ProjectionCodec;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static com.bkanent.rag.evaluation.RagDataset.*;
import static org.junit.jupiter.api.Assertions.*;

/** 输出分离的源数据、答案和预期水位。绝不从候选或向量生成源数据。 */
class RagLiveSourceIT {
    static final String EXECUTION = "08a5ca189128421c4149356eaa3c23031910b6bbf0bc395970edc184e78cc90e";
    static final String DEV = "56160bc5ce5edfed6eca5cd975408d8c3288302a089dd03b056287f8dba4d277";

    record Row(long id, int revision, String operation, Map<String, String> fields) { }
    record Target(String question, String subtype, String subject, List<String> forbidden) { }
    record Route(long listingId, String state, String documentId, String physicalId, int target,
                 String status, String contentHash, Integer es, Integer milvus) { }

    static List<Row> rows() {
        var rows = new ArrayList<Row>();
        devSource((id, revision, home) -> {
            var fields = new TreeMap<String, String>();
            if (home != null) {
                assertEquals(id, home.id());
                fields.put("title", home.title());
                fields.put("address", home.address());
                fields.put("layout", home.layout());
                fields.put("area", Integer.toString(home.area()));
                fields.put("totalPrice", home.priceWan().toPlainString());
                fields.put("status", home.status());
                fields.put("floorLevel", home.floorLevel());
                fields.put("decoration", home.finish());
                fields.put("schoolZone", home.school());
                fields.put("traffic", home.traffic());
                fields.put("description", home.description());
                fields.put("verificationStatus", home.verificationStatus());
            }
            rows.add(new Row(id, revision, home == null ? "DELETE" : "UPSERT", fields));
        });
        return rows;
    }

    static List<Target> answers(Query[] queries, Map<String, Listing> homes) {
        var targets = new ArrayList<Target>();
        for (var q : queries) {
            assertTrue(homes.keySet().containsAll(q.grades().keySet()));
            assertTrue(homes.keySet().containsAll(q.forbidden()));
            if (!q.request().requestId().startsWith("dev-access-")) continue;
            assertEquals("EXCLUDE", q.expected());
            assertTrue(q.grades().isEmpty());
            assertEquals(1, q.facts().size());
            var fact = q.facts().get(0);
            assertEquals("FORBIDDEN", fact.verdict());
            assertTrue(q.forbidden().contains(fact.object()));
            var home = Objects.requireNonNull(homes.get(fact.object()));
            var sourceId = home.history().get(0).document().sourceId();
            // 原题带有精确过滤；独立核对题面与负例，不把答案变成业务入参。
            assertEquals(List.of(new RagFilter("listingId", RagFilterOperator.EQ, RagValue.string(sourceId))),
                    q.request().filters());
            assertTrue(RagLiveBusiness.agentBody(q.request()).isEmpty());
            assertEquals(Map.of("denied", "RESTRICTED", "deleted", "DELETED", "stale", "STALE", "lagging", "LAG")
                    .get(q.subtype()), home.state());
            targets.add(new Target(q.request().requestId(), q.subtype(), fact.object(), q.forbidden()));
        }
        assertEquals(20, targets.size());
        assertEquals(20, targets.stream().map(Target::subject).distinct().count());
        return targets;
    }

    static List<RagSearchRequest> filteredRequests(Query[] questions) {
        // 路由仅从原请求判断，绝不访问题号、评分、事实或答案来补写条件。
        var requests = Arrays.stream(questions).map(Query::request)
                .filter(q -> RagLiveBusiness.agentBody(q).isEmpty()).toList();
        assertEquals(20, requests.size());
        requests.forEach(RagListingIdFilter::require);
        return requests;
    }

    @Test void exportDevOnly() throws Exception {
        var root = Path.of(System.getProperty("rag.live.fixture"));
        var archive = Path.of(System.getProperty("rag.t05.archive"));
        assertEquals(EXECUTION, digest(archive.resolve("execution.json")));
        assertEquals(DEV, JSON.readTree(archive.resolve("execution.json").toFile()).at("/manifests/dev").textValue());
        // 归档只保留响应校验摘要。能复核两条解析路径一致，不能据此声称重新读取了原始向量。
        int vectors = 0;
        int reranks = 0;
        var pending = new HashMap<String, String>();
        try (var stream = Files.newBufferedReader(archive.resolve("models.log.jsonl"))) {
            String line;
            while ((line = stream.readLine()) != null) {
                var item = JSON.readTree(line);
                String phase = item.required("phase").asText();
                if ("REQUEST".equals(phase)) {
                    assertNull(pending.put(item.required("callId").asText(), item.required("model").asText()));
                }
                if (!"OUTPUT".equals(phase)) continue;
                String model = pending.remove(item.required("callId").asText());
                if ("qwen3.7-text-rerank".equals(model)) {
                    assertTrue(RagLiveReview.sha(item.required("scoresSha256").textValue()));
                    reranks++;
                    continue;
                }
                assertEquals("qwen3.7-text-embedding", model);
                var check = item.required("vectorCheck");
                assertEquals(2560, item.required("size").intValue());
                assertTrue(RagLiveReview.sha(item.required("vectorSha256").textValue()));
                assertEquals(item.get("vectorSha256"), check.required("referenceSha256"));
                assertEquals(0, check.required("changedComponents").intValue());
                vectors++;
            }
        }
        assertEquals(623, vectors);
        assertEquals(419, reranks);
        assertTrue(pending.isEmpty());
        var watermark = new RagBaselineFlow.Watermark(120, 110, 110, 100, 10, 5, 5);
        for (String name : List.of("reports/loaded.json", "verify-loaded.json")) {
            assertEquals(watermark, JSON.readValue(archive.resolve(name).toFile(), RagBaselineFlow.Watermark.class));
        }
        Files.createDirectory(root);
        var evaluation = root.resolve("evaluation");
        RagDataset.main(new String[]{evaluation.toString(), "dev"});
        new RagDatasetAudit().audit(evaluation, "dev");
        // 生成器自带历史默认执行配置，不能把它用于千问。保留历史文件并分列已核对的 DEV 执行映射。
        Files.move(evaluation.resolve("execution.json"), evaluation.resolve("generator-default.json"));
        Files.copy(archive.resolve("execution.json"), evaluation.resolve("execution.json"));
        var dev = evaluation.resolve("dev");
        assertEquals(DEV, digest(dev.resolve("manifest.json")));
        var homes = new TreeMap<String, Listing>();
        var routes = new ArrayList<Route>();
        for (var listing : JSON.readValue(dev.resolve("listings.json").toFile(), Listing[].class)) {
            assertNull(homes.put(listing.documentId(), listing));
            var history = listing.history();
            var current = history.get(history.size() - 1);
            boolean deleted = current.operation() == RagIndexOperation.DELETE;
            var id = Long.parseLong(history.get(0).document().sourceId());
            assertEquals(RagDocumentIds.listing(id), listing.documentId());
            routes.add(new Route(id, listing.state(), listing.documentId(), ProjectionCodec.physicalId(listing.documentId()),
                    current.revision(), deleted ? null : current.document().attributes().get("status").scalar(),
                    current.contentHash(), deleted ? null : listing.esRevision(), deleted ? null : listing.vectorRevision()));
        }
        assertEquals(120, routes.stream().map(Route::physicalId).distinct().count());
        assertEquals(110, routes.stream().filter(r -> r.es() != null).count());
        assertEquals(110, routes.stream().filter(r -> r.milvus() != null).count());
        var questions = JSON.readValue(dev.resolve("queries.json").toFile(), Query[].class);
        write(Files.createDirectory(root.resolve("entry")).resolve("requests.json"), filteredRequests(questions));
        write(evaluation.resolve("exclude.json"), answers(questions, homes));
        write(evaluation.resolve("expected-routes.json"), routes);
        var input = Files.createDirectory(root.resolve("listing"));
        var rows = rows();
        assertEquals(140, rows.size());
        write(input.resolve("source.json"), rows);
        write(evaluation.resolve("binding.json"), Map.of("dev", DEV, "execution", EXECUTION,
                "source", digest(input.resolve("source.json")), "liveObserved", false));
    }
}
