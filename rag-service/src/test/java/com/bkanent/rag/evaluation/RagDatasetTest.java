package com.bkanent.rag.evaluation;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

import static org.junit.jupiter.api.Assertions.*;

class RagDatasetTest {
    @Test
    void developerRunCreatesOnlyPinnedDevelopmentInputs(@TempDir Path dir) throws IOException {
        Path target = dir.resolve("corpus");
        String[] args = {target.toString(), "dev"};
        RagDataset.main(args);
        new RagDatasetAudit().audit(target, "dev");
        var execution = RagDataset.JSON.readTree(target.resolve("execution.json").toFile());
        assertEquals("https://api.siliconflow.cn/v1/embeddings", execution.required("endpoint").asText());
        assertEquals("BAAI/bge-m3", execution.required("embedding").asText());
        assertEquals(1024, execution.required("dimension").asInt());
        assertEquals("rag_listing_knowledge_sf_bge_m3_v1", execution.required("collection").asText());
        assertEquals("https://api.siliconflow.cn/v1/rerank", execution.required("rerankEndpoint").asText());
        assertEquals("BAAI/bge-reranker-v2-m3", execution.required("reranker").asText());
        assertEquals("BOUNDED_0_1", execution.required("scale").asText());
        assertEquals("siliconflow-bge-reranker-v2-m3-relevance-v1", execution.required("scoringVersion").asText());
        assertEquals(1, execution.required("manifests").size());
        assertEquals(RagDataset.digest(target.resolve("dev/manifest.json")),
                execution.required("manifests").required("dev").asText());
        assertFalse(Files.exists(target.resolve("first")));
        assertFalse(Files.exists(target.resolve("reserve")));
        assertThrows(FileAlreadyExistsException.class, () -> RagDataset.main(args));
    }

    @Test
    void replayRejectsMismatchedProviderBeforeLoading(@TempDir Path dir) throws IOException {
        Path target = dir.resolve("corpus");
        RagDataset.main(new String[]{target.toString(), "dev"});
        Path execution = target.resolve("execution.json");
        Files.writeString(execution, Files.readString(execution).replace("BAAI/bge-m3", "different"));
        var failure = assertThrows(IllegalStateException.class, () -> new RagReplayFixture(target));
        assertTrue(failure.getMessage().contains("运行条件"));
    }

    @Test
    void auditRejectsChangedEvidenceBeforeScoring(@TempDir Path dir) throws IOException {
        Path target = dir.resolve("corpus");
        RagDataset.main(new String[]{target.toString(), "dev"});
        Files.writeString(target.resolve("dev/queries.json"), "\n", StandardOpenOption.APPEND);
        var failure = assertThrows(IllegalStateException.class, () -> new RagDatasetAudit().audit(target, "dev"));
        assertTrue(failure.getMessage().contains("文件摘要"));
    }
}
