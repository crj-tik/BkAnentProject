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

@EnabledIfSystemProperty(named = "rollbackCurrentMarketingJar", matches = ".+")
class PackagedMarketingRollbackTest {
    @TempDir Path work;
    private final boolean mq = Boolean.getBoolean("rollbackMqReceiptsProbe");

    @Test
    @EnabledIfSystemProperty(named = "rollbackLegacyMarketingJar", matches = ".+")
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
        DriverManagerDataSource fixture;
        if (host == null) {
            h2Url = "jdbc:h2:file:" + work.resolve("history") + ";MODE=MySQL";
            fixture = new DriverManagerDataSource(h2Url, "sa", "");
            new ResourceDatabasePopulator(new ClassPathResource("draft/image-selection-fixture.sql")).execute(fixture);
            var jdbc = new JdbcTemplate(fixture);
            jdbc.update("INSERT INTO marketing_workflow_draft(content_id,owner_user_id,current_revision) VALUES(?,?,1)",
                    PackagedMarketingRollbackProbe.CONTENT, 77);
            jdbc.update("""
                    INSERT INTO marketing_workflow_draft_revision(content_id,revision_no,content_hash,draft_json,listing_snapshot_json)
                    VALUES(?,1,?,?,?)
                    """, PackagedMarketingRollbackProbe.CONTENT, "a".repeat(64), "{\"body\":\"synthetic legacy sample\"}",
                    "{\"listingId\":\"101\",\"askingPriceYuan\":\"3200000.01\"}");
            if (mq) seedQueueFixtures(fixture, jdbc);
        } else {
            // MySQL 夹具由外部隔离脚本准备；此处与子进程使用同一个只能读取的探针账号。
            String url = PackagedMarketingRollbackProbe.mysqlUrl(host, System.getenv("BK_ROLLBACK_MYSQL_LOOPBACK_PORT"));
            fixture = new DriverManagerDataSource(url, "bk_initcheck_probe", PackagedMarketingRollbackProbe.mysqlPassword());
        }
        var queueHistory = mq ? queueSnapshot(fixture) : null;
        if (mq) assertThat(queueHistory).hasSize(3);
        for (String stage : new String[]{"candidate-first", "baseline", "candidate-restored"}) {
            run(probe, "baseline".equals(stage) ? legacy : incumbent, stage, h2Url);
            if (mq) assertThat(queueSnapshot(fixture)).isEqualTo(queueHistory);
        }
        if (mq) System.out.println("PACKAGED_MQ_RECEIPTS_ROLLBACK_OK");
    }

    @Test
    @EnabledIfSystemProperty(named = "rollbackSemanticCurrentOnly", matches = "true")
    void exactCurrentArtifactRestartsUnderSelectOnlyPrincipalWithoutRevertingAuthorization() throws Exception {
        assertThat(System.getenv("BK_ROLLBACK_MYSQL_HOST")).isNull();
        Path current = Path.of(System.getProperty("rollbackCurrentMarketingJar"));
        Path artifact = unpack(current, work.resolve("current-exact"));
        Path probe = work.resolve("probe");
        String classFile = PackagedMarketingRollbackProbe.class.getName().replace('.', '/') + ".class";
        Path target = probe.resolve(classFile);
        Files.createDirectories(target.getParent());
        try (var in = PackagedMarketingRollbackProbe.class.getResourceAsStream("/" + classFile)) {
            assertThat(in).isNotNull();
            Files.copy(in, target);
        }
        String url = "jdbc:h2:file:" + work.resolve("semantic-history") + ";MODE=MySQL";
        var fixture = new DriverManagerDataSource(url,"sa","");
        new ResourceDatabasePopulator(new ClassPathResource("draft/image-selection-fixture.sql")).execute(fixture);
        var jdbc = new JdbcTemplate(fixture);
        jdbc.update("INSERT INTO marketing_workflow_draft(content_id,owner_user_id,current_revision) VALUES(?,?,1)",
                PackagedMarketingRollbackProbe.CONTENT,77);
        jdbc.update("""
                INSERT INTO marketing_workflow_draft_revision(content_id,revision_no,content_hash,draft_json,listing_snapshot_json)
                VALUES(?,1,?,?,?)
                """,PackagedMarketingRollbackProbe.CONTENT,"a".repeat(64),"{\"body\":\"synthetic legacy sample\"}",
                "{\"listingId\":\"101\",\"askingPriceYuan\":\"3200000.01\"}");
        seedQueueFixtures(fixture,jdbc);
        // 实际数据库权限守门；不是仅在连接上设置 readOnly 提示。
        jdbc.execute("CREATE USER IF NOT EXISTS semantic_reader PASSWORD 'isolated-reader'");
        jdbc.execute("GRANT SELECT ON SCHEMA PUBLIC TO semantic_reader");
        jdbc.execute("CREATE USER IF NOT EXISTS semantic_writer PASSWORD 'isolated-writer'");
        jdbc.execute("GRANT SELECT ON SCHEMA PUBLIC TO semantic_writer");
        jdbc.execute("GRANT UPDATE ON marketing_workflow_draft TO semantic_writer");
        var queueHistory=queueSnapshot(fixture);
        var draftHistory=jdbc.queryForList("SELECT * FROM marketing_workflow_draft_revision");
        for(String stage:new String[]{"candidate-first","semantic-readonly","candidate-restored"}){
            run(probe,artifact,stage,url,true);
            assertThat(queueSnapshot(fixture)).isEqualTo(queueHistory);
            assertThat(jdbc.queryForList("SELECT * FROM marketing_workflow_draft_revision")).isEqualTo(draftHistory);
        }
        System.out.println("PACKAGED_CURRENT_SEMANTIC_READONLY_RESTART_OK");
    }

    private void run(Path probe, Path artifact, String stage, String h2Url) throws Exception {
        run(probe,artifact,stage,h2Url,false);
    }

    private void run(Path probe, Path artifact, String stage, String h2Url, boolean semantic) throws Exception {
        String classpath = probe + File.pathSeparator + artifact.resolve("BOOT-INF/classes") + File.pathSeparator
                + artifact.resolve("BOOT-INF/lib/*");
        if (h2Url != null) {
            classpath += File.pathSeparator + Path.of(org.h2.Driver.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        }
        Path log = work.resolve(stage + ".log");
        var command=new java.util.ArrayList<String>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        if(semantic)command.addAll(java.util.List.of("-XX:ActiveProcessorCount=2","-Xmx650m"));
        command.addAll(java.util.List.of("-cp",classpath,PackagedMarketingRollbackProbe.class.getName(),
                artifact.resolve("BOOT-INF/classes").toString(),stage));
        var builder = new ProcessBuilder(command)
                .directory(work.toFile()).redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().clear();
        if (h2Url == null) {
            builder.environment().put("BK_ROLLBACK_MYSQL_HOST", System.getenv("BK_ROLLBACK_MYSQL_HOST"));
            String port = System.getenv("BK_ROLLBACK_MYSQL_LOOPBACK_PORT");
            if (port != null) builder.environment().put("BK_ROLLBACK_MYSQL_LOOPBACK_PORT", port);
            builder.environment().put("BK_ROLLBACK_MYSQL_SECRET", System.getenv("BK_ROLLBACK_MYSQL_SECRET"));
        } else {
            builder.environment().put("BK_ROLLBACK_H2_URL", h2Url);
        }
        if (mq || semantic) builder.environment().put("BK_ROLLBACK_MQ_RECEIPTS", "1");
        if (semantic) builder.environment().put("BK_ROLLBACK_SEMANTIC_CURRENT", "1");
        var process = builder.start();
        try {
            if (!process.waitFor(90, TimeUnit.SECONDS)) throw new AssertionError("Packaged Marketing process did not finish: " + stage);
            if (process.exitValue() != 0) {
                // Capture only relevant exception types, never process arguments, DB URLs or credentials.
                var diagnostics = Files.readAllLines(log).stream()
                        .filter(line -> line.startsWith("Caused by: ") || line.startsWith("Exception in thread "))
                        .map(line -> line.split(": ", 3)).filter(parts -> parts.length >= 2)
                        .map(parts -> parts[1].split(":", 2)[0]).limit(12).toList();
                var sqlStates = Files.readAllLines(log).stream()
                        .filter(line -> line.matches("MYSQL_SQL_STATE_CODE:[A-Z0-9]{5}:[0-9]+")).toList();
                throw new AssertionError("Packaged Marketing process failed at " + stage + ": " + diagnostics + " " + sqlStates);
            }
            assertThat(Files.readAllLines(log)).contains("Verified packaged Marketing: " + stage);
            if (mq || semantic) assertThat(Files.readAllLines(log)).contains("Verified MQ read-only rollback receipts: " + stage);
            if (semantic) {
                String marker="Verified current authorization and SQL mode: "+stage+("semantic-readonly".equals(stage)?":READ_ONLY":":WRITER");
                assertThat(Files.readAllLines(log)).contains(marker);
                System.out.println(marker);
            }
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                process.waitFor(10, TimeUnit.SECONDS);
            }
        }
    }

    private static void seedQueueFixtures(DriverManagerDataSource db, JdbcTemplate jdbc) throws Exception {
        migration("20261204_marketing_publication_workflow.sql", db);
        migration("20261204_marketing_publication_delivery.sql", db);
        migration("20261204_marketing_publication_review.sql", db);
        migration("20261205_marketing_publication_verification.sql", db);
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        seedQueueReceipt(jdbc, json, "old-post", "XIAOHONGSHU", "SUCCEEDED", "fixture-external-id");
        migration("20261211_marketing_publication_mq.sql", db);
        assertThat(jdbc.queryForList("SELECT external_id FROM marketing_publication_delivery_attempt", String.class))
                .containsExactly("fixture-external-id");
        seedQueueReceipt(jdbc, json, "mq-acked", "PUBLICATION_MQ", "ENQUEUED", null);
        seedQueueReceipt(jdbc, json, "mq-unknown", "PUBLICATION_MQ", "OUTCOME_UNKNOWN", null);
    }

    private static java.util.List<java.util.List<String>> queueSnapshot(DriverManagerDataSource source) {
        var jdbc = new JdbcTemplate(source);
        return jdbc.query("""
                SELECT w.stage, a.attempt_id, a.message_id, a.receipt_id, a.platform, a.status, a.external_id,
                       a.attempt_version, a.recorded_at, r.command_hash, r.result_json
                FROM marketing_publication_delivery_attempt a
                JOIN marketing_publication_workflow w ON w.task_id=a.task_id
                JOIN marketing_publication_workflow_receipt r ON r.task_id=a.task_id AND r.message_id=a.message_id
                ORDER BY a.task_id
                """, (row, n) -> {
            var values = new java.util.ArrayList<String>();
            for (int i = 1; i <= 11; i++) values.add(row.getString(i));
            return values;
        });
    }

    private static void migration(String name, DriverManagerDataSource db) {
        Path path = Path.of("sql/migrations", name);
        if (!Files.isRegularFile(path)) path = Path.of("..").resolve(path);
        new ResourceDatabasePopulator(new org.springframework.core.io.FileSystemResource(path)).execute(db);
    }

    private static void seedQueueReceipt(JdbcTemplate jdbc, com.fasterxml.jackson.databind.ObjectMapper json,
            String label, String platform, String status, String external) {
        var command = PackagedMarketingRollbackProbe.queueFixtureCommand(json, label);
        String task = command.at("/payload/agentTaskId").asText();
        String msg = command.path("messageId").asText();
        String run = command.path("workflowId").asText();
        var attempt = java.util.UUID.randomUUID().toString();
        var receipt = java.util.UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO marketing_publication_workflow(task_id,actor_user_id,department_id,run_id,session_id,stage)
                VALUES(?,77,8,?,'mq-cutover-session','DONE')
                """, task, run);
        jdbc.update("""
                INSERT INTO marketing_publication_delivery_attempt(attempt_id,receipt_id,task_id,message_id,actor_user_id,
                    department_id,account_id,binding_version,platform,plan_id,plan_version,snapshot_hash,
                    content_id,content_revision,content_hash,status,attempt_version,lease_expires_at,external_id,recorded_at)
                VALUES(?,?,?,?,77,8,7,1,?,'mq-cutover-plan',1,? ,?,1,?,?,3,CURRENT_TIMESTAMP,?,CURRENT_TIMESTAMP)
                """, attempt, receipt, task, msg, platform, "b".repeat(64), "mwd-cutover-" + label,
                "a".repeat(64), status, external);
        String hash = com.bkanent.marketing.campaign.CampaignHash.sha256(
                com.bkanent.marketing.campaign.CampaignHash.canonicalJson(json.convertValue(command, Object.class), json));
        boolean unknown = "OUTCOME_UNKNOWN".equals(status);
        var result = json.createObjectNode().put("schemaVersion", "1.0").put("contractVersion", "1.0")
                .put("sourceAgent", "marketing-agent").put("targetAgent", "supervisor").put("kind", "RESULT")
                .put("sentAt", "2026-12-11T06:00:01Z").put("action", "marketing.publish.prepare")
                .put("messageId", "mq-cutover-result-" + label).put("inReplyTo", msg).put("workflowId", run)
                .put("status", unknown ? "FAILED" : "SUCCEEDED");
        var payload = result.putObject("payload");
        if (unknown) {
            payload.put("code", "PUBLICATION_QUEUE_OUTCOME_UNKNOWN").put("message", "Publication is not available for this request")
                    .put("recovery", "HUMAN_RECONCILIATION").put("diagnosticId", attempt);
        } else {
            payload.put("status", status).put("attemptId", attempt).put("receiptId", receipt).put("attemptVersion", 3)
                    .put("recordedAt", "2026-12-11T06:00:01Z");
            payload.putObject("plan").put("planId", "mq-cutover-plan").put("planVersion", 1).put("snapshotHash", "b".repeat(64));
            if (external != null) payload.put("externalPublishId", external);
            else payload.put("queueMessageKey", attempt);
        }
        new com.bkanent.common.a2a.workflow.WorkflowContractRegistry()
                .validateResponse("marketing-agent", "marketing.publish.prepare", "1.0", command, result);
        jdbc.update("""
                INSERT INTO marketing_publication_workflow_receipt(task_id,message_id,command_hash,result_json)
                VALUES(?,?,?,?)
                """, task, msg, hash, result.toString());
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
