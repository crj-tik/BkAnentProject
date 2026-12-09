package com.bkanent.marketing.draft;

import com.bkanent.marketing.MarketingContentServiceApplication;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.Objects;

/** Child entry starts the actual production Boot application from a specific packaged artifact. */
public final class PackagedMarketingRollbackProbe {
    static final String CONTENT = "mwd-12345678-01f1-4a11-b123-000000000009";

    public static void main(String[] args) throws Exception {
        if (args.length != 2 || !args[1].matches("candidate-first|baseline|candidate-restored")) throw new IllegalArgumentException();
        Path classes = Path.of(args[0]).toRealPath();
        origin(MarketingContentServiceApplication.class, classes);
        origin(MarketingDraftJdbcStore.class, classes);
        String host = System.getenv("BK_ROLLBACK_MYSQL_HOST");
        String jdbc;
        String user;
        String secret;
        if (host != null) {
            if (!host.matches("(?:10[.]|172[.](?:1[6-9]|2[0-9]|3[01])[.]|192[.]168[.])[0-9.]+")) {
                throw new IllegalArgumentException("Require isolated private bridge");
            }
            jdbc = "jdbc:mysql://" + host + ":3306/bk_marketing?connectTimeout=5000&socketTimeout=5000&sslMode=DISABLED&allowPublicKeyRetrieval=true";
            user = "bk_initcheck_probe";
            secret = System.getenv("BK_ROLLBACK_MYSQL_SECRET");
            if (secret == null || !secret.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("Require probe credential");
        } else {
            jdbc = System.getenv("BK_ROLLBACK_H2_URL");
            if (jdbc == null || !jdbc.startsWith("jdbc:h2:file:")) throw new IllegalArgumentException("Require disposable H2 history");
            user = "sa";
            secret = "";
        }

        // Dubbo is declared by the production app. Its direct probe references can only target a loopback sink.
        for (String service : new String[]{"ListingBusinessSourceRpcService", "ListingMasterRpcService",
                "AuthPermissionRpcService", "A2aBeaconRpcService", "MediaWorkerRpcService", "MemoryRpcService",
                "MemoryV2RpcService", "NotificationRpcService"}) {
            String name = "com.bkanent.common.rpc." + service;
            System.setProperty(name, "dubbo://127.0.0.1:1/" + name + "?check=false&lazy=true");
        }
        Path config = Files.createTempFile(Path.of(".").toAbsolutePath(), "rollback-empty-", ".properties");
        Path key = Files.createTempFile(Path.of(".").toAbsolutePath(), "rollback-ephemeral-", ".pem");
        var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        Files.writeString(key, "-----BEGIN PRIVATE KEY-----\n" + Base64.getEncoder().encodeToString(pair.getPrivate().getEncoded())
                + "\n-----END PRIVATE KEY-----\n");
        try (var app = new SpringApplicationBuilder(MarketingContentServiceApplication.class)
                .properties("spring.datasource.url=" + jdbc, "spring.datasource.username=" + user, "spring.datasource.password=" + secret)
                .run("--spring.config.location=file:" + config, "--server.address=127.0.0.1", "--server.port=0",
                        "--spring.application.name=marketing-content-service",
                        "--spring.cloud.nacos.config.enabled=false", "--spring.cloud.nacos.discovery.enabled=false",
                        "--spring.cloud.nacos.config.import-check.enabled=false", "--spring.cloud.service-registry.auto-registration.enabled=false",
                        "--spring.autoconfigure.exclude=com.alibaba.cloud.ai.a2a.autoconfigure.nacos.NacosA2aRegistryAutoConfiguration,"
                                + "com.alibaba.cloud.ai.a2a.autoconfigure.nacos.NacosA2aDiscoveryAutoConfiguration",
                        "--dubbo.registry.address=N/A", "--dubbo.consumer.check=false", "--dubbo.consumer.lazy=true",
                        "--dubbo.application.qos-enable=false", "--dubbo.protocol.host=127.0.0.1", "--dubbo.protocol.port=-1",
                        "--marketing.campaign.dispatch-enabled=false", "--spring.ai.deepseek.api-key=local-read-probe",
                        "--a2a.memory.key-id=isolated-rollback", "--a2a.memory.private-key-file=" + key,
                        "--spring.ai.deepseek.base-url=http://127.0.0.1:1",
                        "--management.health.elasticsearch.enabled=false", "--logging.level.root=WARN")) {
            var boot = (ServletWebServerApplicationContext) app;
            var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
            var health = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"
                    + boot.getWebServer().getPort() + "/marketing/health")).timeout(Duration.ofSeconds(5)).build(),
                    HttpResponse.BodyHandlers.ofString());
            var json = app.getBean(ObjectMapper.class);
            if (health.statusCode() != 200 || !health.body().contains("marketing-content-service")) {
                throw new AssertionError("Actual packaged health endpoint failed");
            }
            var jdbcTemplate = app.getBean(JdbcTemplate.class);
            if (!Objects.equals(jdbcTemplate.queryForObject("SELECT 1", Integer.class), 1)) throw new AssertionError("DataSource failed");
            var store = app.getBean(MarketingDraftJdbcStore.class);
            var draft = store.lockDraft(CONTENT, 77L);
            if (draft == null || draft.version() != 1 || !draft.hash().equals("a".repeat(64))
                    || !"synthetic legacy sample".equals(draft.view().path("body").asText())
                    || !"3200000.01".equals(draft.listingSnapshot().path("askingPriceYuan").asText())
                    || !json.readTree(health.body()).path("success").asBoolean() || store.lockDraft(CONTENT, 78L) != null) {
                throw new AssertionError("Packaged historical read or actor boundary failed");
            }
        } finally {
            Files.deleteIfExists(key);
            Files.deleteIfExists(config);
        }
        System.out.println("Verified packaged Marketing: " + args[1]);
    }

    private static void origin(Class<?> type, Path classes) throws Exception {
        var actual = Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath();
        if (!actual.equals(classes)) throw new AssertionError("A tested class did not come from the selected artifact");
    }
}
