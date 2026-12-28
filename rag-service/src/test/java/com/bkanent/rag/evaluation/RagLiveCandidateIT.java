package com.bkanent.rag.evaluation;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;
import static com.bkanent.rag.evaluation.RagDataset.JSON;

/** 独立候选只做入口映射核对，不能签发原版或实跑证据。 */
class RagLiveCandidateIT {
    private static final java.util.Set<String> BUSINESS = java.util.Set.of(
            "common/src/main/java/com/bkanent/common/rag/RagListingIdFilter.java",
            "common/src/main/java/com/bkanent/common/rpc/RagFilteredListingRpcService.java",
            "agent-service/src/main/java/com/bkanent/agent/controller/AgentController.java",
            "agent-service/src/main/java/com/bkanent/agent/controller/FilteredListingController.java",
            "agent-service/src/main/java/com/bkanent/agent/milvus/listing/ListingMilvusService.java",
            "listing-master-service/src/main/java/com/bkanent/listing/rpc/RagFilteredListingRpcServiceImpl.java",
            "memory-service/src/main/java/com/bkanent/memory/service/PrivatePreferencePolicy.java",
            "memory-service/src/main/java/com/bkanent/memory/service/MemoryRagSearchFacade.java",
            "listing-master-service/src/main/java/com/bkanent/listing/rag/ListingProjectionSource.java",
            "listing-master-service/src/main/java/com/bkanent/listing/rag/ListingRagOutbox.java",
            "listing-master-service/src/main/java/com/bkanent/listing/rag/ListingRagFacade.java");

    @Test void checkCandidate(@TempDir Path tmp) throws Exception {
        var root = Path.of(System.getProperty("rag.live.candidate")).toRealPath();
        var inventory = JSON.readTree(root.resolve("inventory.json").toFile());
        assertEquals("T05-LIVE-CANDIDATE", inventory.required("gate").textValue());
        assertEquals("REVIEW_REQUIRED", inventory.required("status").textValue());
        assertFalse(inventory.required("authorized").asBoolean(true));
        assertFalse(inventory.has("sourceSha"));
        assertEquals(RagLiveBusiness.BASE, inventory.required("parent").textValue());
        assertTrue(inventory.required("sourceDigest").asText().matches("[a-f0-9]{64}"));
        var original = Path.of(System.getProperty("rag.live.original")).toRealPath();
        var changed = new java.util.TreeSet<String>();
        for (var module : java.util.List.of("common", "agent-service", "auth-service", "memory-service",
                "listing-master-service", "rag-service")) {
            var tree = module.equals("rag-service") ? "src/main/java/com/bkanent/rag/retrieval" : "src/main/java";
            var before = sources(original.resolve(module).resolve(tree));
            var after = sources(root.resolve(module).resolve(tree));
            assertTrue(after.keySet().containsAll(before.keySet()));
            for (var entry : after.entrySet()) {
                if (entry.getValue().equals(before.get(entry.getKey()))) continue;
                var path = module + "/" + tree + "/" + entry.getKey().replace('\\', '/');
                assertTrue(BUSINESS.contains(path), path);
                assertEquals(inventory.required("adapters").required(path).textValue(), entry.getValue(), path);
                assertTrue(changed.add(path));
            }
        }
        assertEquals(BUSINESS, changed);
        RagLiveEntryIT.checkJars(tmp, root, inventory, true);
    }

    private static java.util.Map<String, String> sources(Path root) throws java.io.IOException {
        var hashes = new java.util.TreeMap<String, String>();
        try (var files = java.nio.file.Files.walk(root)) {
            for (var path : files.filter(java.nio.file.Files::isRegularFile).toList()) {
                var source = java.nio.file.Files.readString(path).replace("\r\n", "\n");
                hashes.put(root.relativize(path).toString(), RagDataset.digest(source.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            }
        }
        assertFalse(hashes.isEmpty());
        return hashes;
    }
}
