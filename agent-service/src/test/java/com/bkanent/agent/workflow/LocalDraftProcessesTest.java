package com.bkanent.agent.workflow;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class LocalDraftProcessesTest {
    @TempDir
    Path work;

    @Test
    void stripsSurefireSeparatorsWithoutAddingTheWorkingDirectoryOrChangingOrder() {
        String sep = File.pathSeparator;
        String classes = work.resolve("test classes").toString();
        String dependency = work.resolve("dependency.jar").toString();
        assertThat(LocalDraftProcesses.resolvedClasspath(sep + classes + sep + sep + dependency + sep))
                .isEqualTo(classes + sep + dependency);
    }

    @Test
    void stillRejectsNonemptyRelativeEntriesAndMissingClasspath() {
        String absolute = work.resolve("test-classes").toString();
        assertThatIllegalArgumentException()
                .isThrownBy(() -> LocalDraftProcesses.resolvedClasspath(absolute + File.pathSeparator + "relative"));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> LocalDraftProcesses.resolvedClasspath(File.pathSeparator));
    }
}
