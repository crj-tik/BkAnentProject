package com.bkanent.marketing.a2a;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.nio.file.Files;
import java.nio.file.Path;

import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.WRITE;
import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfSystemProperty(named = "localDraftRehearsalId", matches = "[A-Za-z0-9_-]{1,50}")
class LocalDraftProviderClasspathTest {
    @Test
    void exportsThisProvidersMavenTestClasspath() throws Exception {
        String classpath = System.getProperty("surefire.test.class.path");
        assertThat(classpath).as("Maven Surefire test runtime classpath").isNotBlank();
        Files.writeString(Path.of("target", "local-draft-" + System.getProperty("localDraftRehearsalId") + ".classpath"),
                classpath, CREATE_NEW, WRITE);
    }
}
