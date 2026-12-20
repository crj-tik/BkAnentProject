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
        assertFalse(Files.exists(target.resolve("first")));
        assertFalse(Files.exists(target.resolve("reserve")));
        assertThrows(FileAlreadyExistsException.class, () -> RagDataset.main(args));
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
