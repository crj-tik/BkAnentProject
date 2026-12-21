package com.bkanent.rag.evaluation;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static com.bkanent.rag.evaluation.FreeSearchProbe.ZILLIZ;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.http.HttpMethod.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class FreeSearchProbeTest {
    private static final String VECTOR = "https://test.serverless.region.cloud.zilliz.com.cn";
    private static final String TEXT = "https://test.example.aivencloud.com:12345";
    private static final String OK = "{\"code\":0,\"data\":{}}";
    private static final String EMPTY = "{\"code\":0,\"data\":[]}";
    private static final String ROOT = "{\"version\":{\"distribution\":\"opensearch\"}}";
    private static List<FreeSearchProbe.Row> rows;

    private final RestClient.Builder builder = RestClient.builder();
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
    private final Map<String, String> env = new HashMap<>(Map.of(
            "RAG_FREE_PLAN_CONFIRMED", "true", "RAG_FREE_TEMP_WRITES", "true",
            "RAG_FREE_ZILLIZ_URL", VECTOR, "RAG_FREE_ZILLIZ_TOKEN", "test-token",
            "RAG_FREE_AIVEN_URL", TEXT, "RAG_FREE_AIVEN_USER", "u", "RAG_FREE_AIVEN_PASSWORD", "p"));
    private String base;
    private String auth;

    @BeforeAll
    static void generate(@TempDir Path temp) throws IOException {
        rows = FreeSearchProbe.prepare(temp.resolve("corpus"));
    }

    private FreeSearchProbe probe(String provider) {
        var endpoint = FreeSearchCloudIT.endpoint(provider, "check", env);
        base = endpoint.toString();
        auth = provider.equals("zilliz") ? "Bearer test-token" : "Basic dTpw";
        return new FreeSearchProbe(FreeSearchCloudIT.client(builder, provider, endpoint, env), rows);
    }

    private void expect(HttpMethod verb, String path, String response, Consumer<JsonNode> check) {
        server.expect(requestTo(base + path)).andExpect(method(verb)).andExpect(header("Authorization", auth))
                .andExpect(request -> check.accept(RagDataset.JSON.readTree(
                        ((MockClientHttpRequest) request).getBodyAsBytes())))
                .andRespond(withSuccess(response, MediaType.APPLICATION_JSON));
    }

    private void expect(HttpMethod verb, String path, String response) {
        expect(verb, path, response, ignored -> {});
    }

    @Test
    void noImplicitAccessOrCredentials() {
        env.remove("RAG_FREE_TEMP_WRITES");
        assertThrows(IllegalArgumentException.class, () -> FreeSearchCloudIT.endpoint("aiven", "smoke", env));
        assertThrows(IllegalArgumentException.class, () -> FreeSearchCloudIT.endpoint("aiven", "", env));
        assertThrows(IllegalArgumentException.class, () -> FreeSearchCloudIT.endpoint("other", "check", env));
        env.remove("RAG_FREE_ZILLIZ_TOKEN");
        env.put("SILICONFLOW_API_KEY", "unrelated");
        assertThrows(IllegalArgumentException.class, () -> probe("zilliz"));
        env.remove("RAG_FREE_PLAN_CONFIRMED");
        assertThrows(IllegalArgumentException.class, () -> probe("aiven"));
        server.verify();
    }

    @Test
    void rejectsWrongHostPathsAndEmbeddedSecrets() {
        for (String url : List.of(TEXT, VECTOR + "/prod", VECTOR + "?token=x", VECTOR + "#x",
                VECTOR.replace("https", "http"), VECTOR.replace("//", "//u:p@"), VECTOR + ".example.org",
                "https://localhost", "https://127.0.0.1")) {
            env.put("RAG_FREE_ZILLIZ_URL", url);
            assertThrows(IllegalArgumentException.class, () -> probe("zilliz"));
        }
        server.verify();
    }

    @Test
    void readOnlyZillizNeverCreatesEvenWithPermission() throws IOException {
        var probe = probe("zilliz");
        expect(POST, ZILLIZ + "collections/list", EMPTY);
        probe.run(true, false);
        server.verify();
    }

    @Test
    void readOnlyAivenNeverCreatesEvenWithPermission() throws IOException {
        var probe = probe("aiven");
        expect(GET, "/", ROOT);
        probe.run(false, false);
        server.verify();
    }

    @Test
    void nonEmptyVectorDatabaseStopsBeforeCreate() {
        var probe = probe("zilliz");
        expect(POST, ZILLIZ + "collections/list", "{\"code\":0,\"data\":[\"existing\"]}");
        assertThrows(IllegalStateException.class, () -> probe.run(true, true));
        server.verify();
    }

    @Test
    void ambiguousCreationNeverTriggersDelete() {
        var probe = probe("aiven");
        expect(GET, "/", ROOT);
        expect(PUT, "/" + probe.name, "{\"acknowledged\":false}");
        assertThrows(IllegalStateException.class, () -> probe.run(false, true));
        assertTrue(probe.report().contains("cleanup=inspect"));
        server.verify();
    }

    private void createVector(FreeSearchProbe probe) {
        assertTrue(probe.name.matches("rag_probe_[a-f0-9]{32}"));
        expect(POST, ZILLIZ + "collections/list", EMPTY);
        expect(POST, ZILLIZ + "collections/create", OK, body -> {
            assertEquals(probe.name, body.path("collectionName").textValue());
            assertEquals(1024, body.path("dimension").intValue());
            assertEquals("COSINE", body.path("metricType").textValue());
        });
    }

    private void dropVector(FreeSearchProbe probe, String response) {
        expect(POST, ZILLIZ + "collections/drop", response,
                body -> assertEquals(probe.name, body.path("collectionName").textValue()));
    }

    @Test
    void providerFailureOnHttpSuccessStillCleansOwnCollection() {
        var probe = probe("zilliz");
        createVector(probe);
        expect(POST, ZILLIZ + "entities/insert", "{\"code\":1100,\"message\":\"private\"}");
        dropVector(probe, OK);
        assertThrows(IllegalStateException.class, () -> probe.run(true, true));
        assertEquals("stage=insert resource=" + probe.name + " cleanup=done providerCode=1100", probe.report());
        server.verify();
    }

    @Test
    void incompleteSearchAndFailedCleanupRemainVisible() {
        var probe = probe("zilliz");
        createVector(probe);
        expect(POST, ZILLIZ + "entities/insert", "{\"code\":0,\"data\":{\"insertCount\":3}}");
        expect(POST, ZILLIZ + "entities/search", EMPTY);
        dropVector(probe, "{\"code\":1}");
        assertThrows(IllegalStateException.class, () -> probe.run(true, true));
        assertEquals("stage=all resource=" + probe.name + " cleanup=failed providerCode=1", probe.report());
        server.verify();
    }

    @Test
    void matchingCountDoesNotHideOffMarketHit() {
        var probe = probe("zilliz");
        createVector(probe);
        expect(POST, ZILLIZ + "entities/insert", "{\"code\":0,\"data\":{\"insertCount\":3}}");
        String one = "{\"id\":1,\"distance\":1}";
        String two = "{\"id\":2,\"distance\":0.7}";
        String three = "{\"id\":3,\"distance\":0.4}";
        expect(POST, ZILLIZ + "entities/search", "{\"code\":0,\"data\":[" + one + "," + two + "," + three + "]}");
        expect(POST, ZILLIZ + "entities/search", "{\"code\":0,\"data\":[" + one + "," + three + "]}");
        dropVector(probe, OK);
        assertThrows(IllegalStateException.class, () -> probe.run(true, true));
        assertEquals("stage=active resource=" + probe.name + " cleanup=done", probe.report());
        server.verify();
    }

    @Test
    void httpDenialDoesNotExposeResponseOrStartCleanup() {
        var probe = probe("aiven");
        server.expect(requestTo(TEXT + "/")).andRespond(
                org.springframework.test.web.client.response.MockRestResponseCreators.withUnauthorizedRequest());
        assertThrows(IllegalStateException.class, () -> probe.run(false, true));
        assertEquals("stage=check resource=" + probe.name + " cleanup=none httpStatus=401", probe.report());
        server.verify();
    }

    @Test
    void zillizChecksVectorShapeAndProgressiveFilters() throws IOException {
        var probe = probe("zilliz");
        createVector(probe);
        expect(POST, ZILLIZ + "entities/insert", "{\"code\":0,\"data\":{\"insertCount\":3}}", body -> {
            assertEquals(3, body.path("data").size());
            assertEquals(1024, body.at("/data/0/vector").size());
            assertEquals(3510001, body.at("/data/1/yuan").intValue());
            assertEquals("false", body.at("/data/2/active").asText());
        });
        for (String filter : List.of("", "active == true", "active == true && yuan <= 3510000")) {
            int count = filter.isEmpty() ? 3 : filter.contains("yuan") ? 1 : 2;
            var hits = rows.stream().limit(count).map(r -> Map.of("id", r.id(), "distance", 0.8)).toList();
            expect(POST, ZILLIZ + "entities/search", RagDataset.JSON.writeValueAsString(Map.of("code", 0, "data", hits)),
                    body -> {
                        assertEquals(filter, body.path("filter").textValue());
                        assertEquals(1024, body.at("/data/0").size());
                        assertEquals("Strong", body.path("consistencyLevel").textValue());
                    });
        }
        dropVector(probe, OK);
        probe.run(true, true);
        assertTrue(probe.report().endsWith("cleanup=done"));
        server.verify();
    }

    @Test
    void aivenChecksMappingCreatesAndProgressiveFilters() throws IOException {
        var probe = probe("aiven");
        String path = "/" + probe.name;
        expect(GET, "/", ROOT);
        expect(PUT, path, "{\"acknowledged\":true,\"index\":\"" + probe.name + "\"}", body -> {
            assertEquals(1, body.at("/settings/number_of_shards").asInt());
            assertEquals(0, body.at("/settings/number_of_replicas").asInt(-1));
            assertEquals("long", body.at("/mappings/properties/yuan/type").textValue());
        });
        for (var row : rows) {
            expect(PUT, path + "/_create/" + row.id() + "?refresh=wait_for", "{\"result\":\"created\"}", body -> {
                assertEquals(row.place(), body.path("place").asText());
                assertEquals(row.yuan(), body.path("yuan").intValue());
            });
        }
        for (int n : List.of(0, 1, 2)) {
            var hits = rows.stream().limit(3 - n).map(r -> Map.of("_id", "" + r.id(), "_score", 1)).toList();
            var result = Map.of("timed_out", false, "_shards", Map.of("failed", 0), "hits", Map.of("hits", hits));
            expect(POST, path + "/_search", RagDataset.JSON.writeValueAsString(result), body -> {
                assertEquals(rows.get(0).place(), body.at("/query/bool/must/match/place").textValue());
                var filters = body.at("/query/bool/filter");
                assertEquals(n, filters.size());
                if (n > 0) assertTrue(filters.at("/0/term/active").booleanValue());
                if (n > 1) assertEquals(3510000, filters.at("/1/range/yuan/lte").intValue());
            });
        }
        expect(DELETE, path, "{\"acknowledged\":true}");
        probe.run(false, true);
        server.verify();
    }
}
