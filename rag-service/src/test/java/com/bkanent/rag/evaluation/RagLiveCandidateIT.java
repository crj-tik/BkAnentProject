package com.bkanent.rag.evaluation;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;
import static com.bkanent.rag.evaluation.RagDataset.JSON;

/** 独立候选只做入口映射核对，不能签发原版或实跑证据。 */
class RagLiveCandidateIT {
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
        for (var module : java.util.List.of("common", "agent-service", "auth-service", "memory-service",
                "listing-master-service", "rag-service")) {
            var tree = module.equals("rag-service") ? "src/main/java/com/bkanent/rag/retrieval" : "src/main/java";
            assertEquals(sources(original.resolve(module).resolve(tree)), sources(root.resolve(module).resolve(tree)));
        }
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
