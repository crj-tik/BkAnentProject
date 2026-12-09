package com.bkanent.marketing.draft;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipFile;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfSystemProperty(named = "rollbackLegacyMarketingJar", matches = ".+")
class PackagedMarketingRollbackTest {
    @TempDir Path work;

    @Test
    void isolatedUpgradeDatabaseSurvivesBootedCandidateBaselineCandidate() throws Exception {
        var current = Path.of(System.getProperty("rollbackCurrentMarketingJar"));
        var baseline = Path.of(System.getProperty("rollbackLegacyMarketingJar"));
        assertThat(current).isRegularFile();
        assertThat(baseline).isRegularFile();
        assertThat(Files.mismatch(current, baseline)).isNotEqualTo(-1);
        Path incumbent = unpack(current, work.resolve("candidate"));
        Path legacy = unpack(baseline, work.resolve("baseline"));
        Path probe = work.resolve("probe");
        String classFile = PackagedMarketingRollbackProbe.class.getName().replace('.', '/') + ".class";
        var target = probe.resolve(classFile);
        Files.createDirectories(target.getParent());
        try (var in = PackagedMarketingRollbackProbe.class.getResourceAsStream("/" + classFile)) {
            assertThat(in).isNotNull();
            Files.copy(in, target);
        }

        String host = System.getenv("BK_ROLLBACK_MYSQL_HOST");
        String h2Url = null;
        if (host == null) {
            h2Url = "jdbc:h2:file:" + work.resolve("history") + ";MODE=MySQL";
            var fixture = new DriverManagerDataSource(h2Url, "sa", "");
            new ResourceDatabasePopulator(new ClassPathResource("draft/image-selection-fixture.sql")).execute(fixture);
            var jdbc = new JdbcTemplate(fixture);
            jdbc.update("INSERT INTO marketing_workflow_draft(content_id,owner_user_id,current_revision) VALUES(?,?,1)",
                    PackagedMarketingRollbackProbe.CONTENT, 77);
            jdbc.update("""
                    INSERT INTO marketing_workflow_draft_revision(content_id,revision_no,content_hash,draft_json,listing_snapshot_json)
                    VALUES(?,1,?,?,?)
                    """, PackagedMarketingRollbackProbe.CONTENT, "a".repeat(64), "{\"body\":\"synthetic legacy sample\"}",
                    "{\"listingId\":\"101\",\"askingPriceYuan\":\"3200000.01\"}");
        }
        run(probe, incumbent, "candidate-first", h2Url);
        run(probe, legacy, "baseline", h2Url);
        run(probe, incumbent, "candidate-restored", h2Url);
    }

    private void run(Path probe, Path artifact, String stage, String h2Url) throws Exception {
        String classpath = probe + File.pathSeparator + artifact.resolve("BOOT-INF/classes") + File.pathSeparator
                + artifact.resolve("BOOT-INF/lib/*");
        if (h2Url != null) {
            classpath += File.pathSeparator + Path.of(org.h2.Driver.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        }
        Path log = work.resolve(stage + ".log");
        var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", classpath, PackagedMarketingRollbackProbe.class.getName(),
                artifact.resolve("BOOT-INF/classes").toString(), stage)
                .directory(work.toFile()).redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().clear();
        if (h2Url == null) {
            builder.environment().put("BK_ROLLBACK_MYSQL_HOST", System.getenv("BK_ROLLBACK_MYSQL_HOST"));
            builder.environment().put("BK_ROLLBACK_MYSQL_SECRET", System.getenv("BK_ROLLBACK_MYSQL_SECRET"));
        } else {
            builder.environment().put("BK_ROLLBACK_H2_URL", h2Url);
        }
        var process = builder.start();
        try {
            if (!process.waitFor(90, TimeUnit.SECONDS)) throw new AssertionError("Packaged Marketing process did not finish: " + stage);
            if (process.exitValue() != 0) {
                // Capture only relevant exception types, never process arguments, DB URLs or credentials.
                var diagnostics = Files.readAllLines(log).stream()
                        .filter(line -> line.startsWith("Caused by: ") || line.startsWith("Exception in thread "))
                        .map(line -> line.split(": ", 3)).filter(parts -> parts.length >= 2)
                        .map(parts -> parts[1].split(":", 2)[0]).limit(12).toList();
                throw new AssertionError("Packaged Marketing process failed at " + stage + ": " + diagnostics);
            }
            assertThat(Files.readAllLines(log)).contains("Verified packaged Marketing: " + stage);
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                process.waitFor(10, TimeUnit.SECONDS);
            }
        }
    }

    private static Path unpack(Path jar, Path out) throws Exception {
        Path directory = Files.createDirectory(out);
        try (var zip = new ZipFile(jar.toFile())) {
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                var entry = entries.nextElement();
                if (entry.isDirectory() || !(entry.getName().startsWith("BOOT-INF/classes/")
                        || entry.getName().startsWith("BOOT-INF/lib/"))) continue;
                var target = directory.resolve(entry.getName()).normalize();
                assertThat(target.startsWith(directory)).isTrue();
                Files.createDirectories(target.getParent());
                try (var stream = zip.getInputStream(entry)) {
                    Files.copy(stream, target);
                }
            }
        }
        assertThat(directory.resolve("BOOT-INF/lib")).isDirectory();
        return directory;
    }
}
