package com.bkanent.rag.evaluation;

import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import com.bkanent.rag.index.IndexDocument;
import com.bkanent.rag.storage.ElasticsearchProjectionStore;
import com.bkanent.rag.storage.ProjectionCodec;
import com.bkanent.common.rag.RagIndexEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.bkanent.rag.evaluation.RagDataset.*;
import static org.junit.jupiter.api.Assertions.*;

/** T07 仅对照本地索引映射及已生成的投影。不派发查询、不改变正式 content 匹配与授权。 */
class RagListingExactFieldTest {
    @Test
    void keywordExperimentDistinguishesExactValuesFromPrefixes(@TempDir Path temp) throws Exception {
        Path root = temp.resolve("dev-only");
        RagDataset.main(new String[]{root.toString(), "dev"});
        try (var fixture = new RagReplayFixture(root)) {
            var space = fixture.require(SPACE);
            var store = new ElasticsearchProjectionStore(fixture, null, JSON, null);
            var properties = JSON.valueToTree(store.mapping(space)).required("properties");
            assertEquals("text", properties.at("/content/type").asText());
            var fields = properties.at("/metadata/properties");
            var documents = new ArrayList<Map<String, Object>>();
            for (var home : JSON.readValue(root.resolve("dev/listings.json").toFile(), Listing[].class)) {
                if (!"VISIBLE".equals(home.state())) continue;
                var source = home.history().get(0);
                var event = new RagIndexEvent(1, source.eventId(), source.eventId(), SPACE, home.documentId(),
                        source.revision(), space.schemaVersion(), source.operation(), source.contentHash(),
                        source.document(), Instant.parse(source.createdAt()));
                documents.add(ProjectionCodec.metadata(new IndexDocument(event, ""), space));
            }
            assertEquals(80, documents.size());
            for (String field : List.of("title", "address")) {
                assertEquals("keyword", fields.required(field).required("type").asText());
                for (var row : documents) {
                    String value = (String) row.get(field);
                    String prefix = value.substring(0, value.length() - 1);
                    assertTrue(matches(field, value, documents).contains(row));
                    assertFalse(matches(field, prefix, documents).contains(row));
                    assertFalse(matches(field, value + "附近", documents).contains(row));
                }
            }
        }
    }

    private List<Map<String, Object>> matches(String name, String value, List<Map<String, Object>> documents) {
        var term = Query.of(q -> q.term(t -> t.field("metadata." + name).value(value))).term();
        assertEquals("metadata." + name, term.field());
        return documents.stream().filter(row -> term.value().stringValue().equals(row.get(name))).toList();
    }
}
