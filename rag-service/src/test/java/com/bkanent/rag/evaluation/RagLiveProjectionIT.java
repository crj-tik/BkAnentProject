package com.bkanent.rag.evaluation;

import com.bkanent.common.rag.*;
import com.bkanent.rag.config.RagProperties;
import com.bkanent.rag.index.IndexDocument;
import com.bkanent.rag.storage.ProjectionCodec;
import com.bkanent.rag.storage.RagSpaceDefinition;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.FileSystemResource;

import java.nio.file.Path;
import java.util.*;

import static com.bkanent.rag.evaluation.RagDataset.*;
import static org.junit.jupiter.api.Assertions.*;

/** 只核对本地出站事件和预期物理版本，任何结果均不构成正式库水位或 DOMAIN 证据。 */
class RagLiveProjectionIT {
    record Key(String documentId, long revision) { }
    record Proof(long id, long revision, String status, String operation, String documentId, String hash,
                 String eventId, String databaseHash, String unboundHash) { }

    @Test void verifySourceProjectionAndClassifyDatabaseDrift() throws Exception {
        Path root = Path.of(System.getProperty("rag.live.fixture"));
        var input = root.resolve("listing");
        var evaluation = root.resolve("evaluation");
        var dev = evaluation.resolve("dev");
        assertEquals(RagLiveSourceIT.DEV, digest(dev.resolve("manifest.json")));
        assertEquals(RagLiveSourceIT.EXECUTION, digest(evaluation.resolve("execution.json")));
        assertEquals(digest(JSON.writeValueAsBytes(RagLiveSourceIT.rows())), digest(input.resolve("source.json")));
        var manifest = JSON.readTree(dev.resolve("manifest.json").toFile());
        for (var file : List.of("queries.json", "listings.json")) {
            assertEquals(manifest.required("sha256").required(file).asText(), digest(dev.resolve(file)));
        }
        var homes = new LinkedHashMap<String, Listing>();
        for (var item : JSON.readValue(dev.resolve("listings.json").toFile(), Listing[].class)) {
            assertNull(homes.put(item.documentId(), item));
        }
        var queries = JSON.readValue(dev.resolve("queries.json").toFile(), Query[].class);
        assertEquals(digest(JSON.writeValueAsBytes(RagLiveSourceIT.filteredRequests(queries))),
                digest(root.resolve("entry/requests.json")));
        assertEquals(digest(JSON.writeValueAsBytes(RagLiveSourceIT.answers(queries, homes))),
                digest(evaluation.resolve("exclude.json")));
        var events = new HashMap<Key, RagIndexEvent>();
        var ids = new HashSet<String>();
        for (var event : JSON.copy().findAndRegisterModules().readValue(input.resolve("events.json").toFile(), RagIndexEvent[].class)) {
            assertTrue(ids.add(event.eventId()));
            assertNull(events.put(new Key(event.documentId(), event.revision()), event));
        }
        var proofs = new HashMap<Key, Proof>();
        for (var proof : JSON.readValue(input.resolve("proofs.json").toFile(), Proof[].class)) {
            assertNull(proofs.put(new Key(proof.documentId(), proof.revision()), proof));
        }
        assertEquals(140, events.size());
        assertEquals(events.keySet(), proofs.keySet());
        int drift = 0;
        for (var item : homes.values()) {
            for (Revision expected : item.history()) {
                var key = new Key(item.documentId(), expected.revision());
                var event = events.get(key);
                var proof = proofs.remove(key);
                assertNotNull(proof);
                assertEquals(RagDocumentIds.listing(proof.id()), event.documentId());
                assertEquals(SPACE, event.spaceId());
                assertEquals("1", event.schemaVersion());
                assertEquals(proof.eventId(), event.eventId());
                assertEquals(expected.operation(), event.operation());
                assertEquals(expected.operation().name(), proof.operation());
                assertEquals(expected.document(), event.document());
                assertEquals(expected.contentHash(), event.contentHash());
                assertEquals(expected.contentHash(), proof.hash());
                assertEquals(expected.contentHash(), proof.databaseHash());
                assertEquals(proof.hash(), RagCanonicalHash.documentHash(event.operation(), event.document()));
                if (event.document() == null) {
                    assertNull(proof.status());
                    assertEquals(proof.hash(), proof.unboundHash());
                } else {
                    assertEquals(proof.status(), event.document().attributes().get("status").scalar());
                    if (!proof.hash().equals(proof.unboundHash())) drift++;
                }
            }
        }
        assertTrue(proofs.isEmpty());
        // 未启用绑定的对照组必须继续复现 KI-441，防止误用源对象替代存取后的行。
        assertEquals(130, drift);
        var config = new YamlPropertySourceLoader().load("rag", new FileSystemResource("../nacos/rag-service.yaml"));
        var space = new Binder(ConfigurationPropertySources.from(config)).bind("rag", RagProperties.class)
                .get().spaces().get(SPACE);
        var states = RagLiveReview.expected(List.copyOf(homes.values()));
        for (var state : states) {
            checkRoute(space, events, state, state.es(), RagRecallMode.KEYWORD);
            checkRoute(space, events, state, state.milvus(), RagRecallMode.VECTOR);
        }
        var result = java.nio.file.Files.createDirectory(root.resolve("review"));
        write(result.resolve("expected-state.json"), states);
        write(result.resolve("local-result.json"), Map.of("scope", "OFFLINE_ONLY", "liveReady", false,
                "sourceMatched", events.size(), "databaseHashMismatch", 0, "unboundHashMismatch", drift, "actualLiveRoutes", 0,
                "sourceSha256", digest(input.resolve("source.json")), "proofsSha256", digest(input.resolve("proofs.json")),
                "eventsSha256", digest(input.resolve("events.json")), "expectedStateSha256", digest(result.resolve("expected-state.json"))));
    }

    private static void checkRoute(RagSpaceDefinition space, Map<Key, RagIndexEvent> events,
                                   RagLiveReview.State state, RagLiveReview.Projection expected, RagRecallMode mode) {
        if (state.deleted()) {
            assertNull(expected);
            return;
        }
        var event = events.get(new Key(state.documentId(), expected.revision()));
        var metadata = ProjectionCodec.metadata(new IndexDocument(event, ""), space);
        var hit = ProjectionCodec.hit(ProjectionCodec.physicalId(state.documentId()), event.document().content(),
                metadata, 1.0, mode, space);
        assertEquals(expected.hash(), hit.contentHash());
        assertEquals(expected.revision(), hit.candidate().projectionVersion());
        assertEquals(state.documentId(), hit.candidate().documentId());
        assertEquals(hit.candidate().sourceId(), hit.candidate().metadata().get("listingId").scalar());
        assertEquals(state.documentId(), RagDocumentIds.listing(Long.parseLong(hit.candidate().sourceId())));
        assertEquals("LISTING", hit.candidate().sourceType());
    }
}
