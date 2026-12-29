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
        if (args.length != 2 || !args[1].matches("candidate-first|baseline|candidate-restored|semantic-readonly")) throw new IllegalArgumentException();
        Path classes = Path.of(args[0]).toRealPath();
        origin(MarketingContentServiceApplication.class, classes);
        origin(MarketingDraftJdbcStore.class, classes);
        boolean semantic="1".equals(System.getenv("BK_ROLLBACK_SEMANTIC_CURRENT"));
        boolean readonly=semantic&&"semantic-readonly".equals(args[1]);
        String host = System.getenv("BK_ROLLBACK_MYSQL_HOST");
        String jdbc;
        String user;
        String secret;
        if (host != null) {
            jdbc = mysqlUrl(host, System.getenv("BK_ROLLBACK_MYSQL_LOOPBACK_PORT"));
            user = "bk_initcheck_probe";
            secret = mysqlPassword();
        } else {
            jdbc = System.getenv("BK_ROLLBACK_H2_URL");
            if (jdbc == null || !jdbc.startsWith("jdbc:h2:file:")) throw new IllegalArgumentException("Require disposable H2 history");
            user = semantic?(readonly?"semantic_reader":"semantic_writer"):"sa";
            secret = semantic?(readonly?"isolated-reader":"isolated-writer"):"";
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
        var authPair=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        String authKey=com.bkanent.common.security.ServiceIdentityCrypto.encodePublicKey(authPair.getPublic());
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
                        "--marketing.campaign.dispatch-enabled=false", "--marketing.campaign.publication-mq.enabled=false",
                        "--marketing.campaign.xiaohongshu.login.enabled=false", "--marketing.campaign.xiaohongshu.delivery.enabled=false",
                        "--marketing.publication-loss.worker-enabled=false", "--marketing.publication-loss.notices-enabled=false",
                        "--spring.ai.deepseek.api-key=local-read-probe",
                        "--a2a.memory.key-id=isolated-rollback", "--a2a.memory.private-key-file=" + key,
                        "--spring.ai.deepseek.base-url=http://127.0.0.1:1",
                        "--management.health.elasticsearch.enabled=false", "--logging.level.root=WARN",
                        "--marketing.authorization.enabled="+semantic,
                        "--marketing.authorization.authority-public-keys[isolated-current]="+authKey,
                        "--marketing.publication-image-update.notices-enabled=false",
                        "--marketing.publication-image-update.share-withdrawal-notices-enabled=false",
                        "--marketing.derivative-withdrawal.notice-preparation-enabled=false",
                        "--marketing.derivative-withdrawal.notice-dispatch-enabled=false")) {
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
            if(semantic){
                // 版本化签名入口依然启动，未经授权请求不进入业务；SQL账号实际拒写。
                if(!app.getBean(com.bkanent.marketing.config.MarketingAuthorizationProperties.class).isEnabled())
                    throw new AssertionError("Current authorization must stay enabled");
                var denied=http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"
                        +boot.getWebServer().getPort()+"/marketing/drafts/v2/trade/"+CONTENT)).timeout(Duration.ofSeconds(5)).build(),
                        HttpResponse.BodyHandlers.discarding());
                if(denied.statusCode()!=401 && denied.statusCode()!=403)throw new AssertionError("Unsigned request accepted");
                var signedDenied=sendNoRole(http,boot.getWebServer().getPort(),authPair);
                if(signedDenied!=403)throw new AssertionError("Current signed user without role was not denied: "+signedDenied);
                try {
                    int rows=jdbcTemplate.update("UPDATE marketing_workflow_draft SET current_revision=current_revision WHERE 1=0");
                    if(readonly||rows!=0)throw new AssertionError("Unexpected writable/read-only stage");
                } catch(org.springframework.dao.DataAccessException expected) {
                    Throwable cause=expected.getMostSpecificCause();
                    if(!readonly||!(cause instanceof java.sql.SQLException sql)||sql.getErrorCode()!=90096)
                        throw new AssertionError("Not a database permission denial",expected);
                }
                System.out.println("Verified current authorization and SQL mode: "+args[1]+(readonly?":READ_ONLY":":WRITER"));
            }
            if ("1".equals(System.getenv("BK_ROLLBACK_MQ_RECEIPTS"))) {
                verifyQueueRollback(app, jdbcTemplate, json, classes, args[1]);
            }
        } catch (Exception failure) {
            // 仅记录 SQL 状态和错误号，便于区分环境只读限制与应用回归，不输出连接配置。
            for (Throwable t = failure; t != null && t.getCause() != t; t = t.getCause()) {
                if (t instanceof java.sql.SQLException sqlFailure) {
                    System.err.println("MYSQL_SQL_STATE_CODE:" + sqlFailure.getSQLState() + ":" + sqlFailure.getErrorCode());
                    break;
                }
            }
            throw failure;
        } finally {
            Files.deleteIfExists(key);
            Files.deleteIfExists(config);
        }
        System.out.println("Verified packaged Marketing: " + args[1]);
    }

    private static int sendNoRole(HttpClient http,int port,java.security.KeyPair authPair)throws Exception{
        String path="/marketing/drafts/v2/trade/"+CONTENT;
        String actor="77",token="synthetic-isolation-session",keyId="isolated-current";
        long now=java.time.Instant.now().getEpochSecond();
        byte[] random=new byte[32];new java.security.SecureRandom().nextBytes(random);
        String nonce=Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        String digest=com.bkanent.common.authz.AuthzCanonicalHash.bodyHash(new byte[0]);
        var b=new com.bkanent.common.authz.RequestBinding("gateway","marketing-content-service","GET",path,path,
                java.util.List.of(),java.util.UUID.randomUUID().toString(),null,null,digest,digest,nonce,now,now+60);
        var ids=java.util.Map.of("BROKER",41L);
        var snap=com.bkanent.common.authz.AuthzSignature.sign(new com.bkanent.common.authz.AuthorizationSnapshot(actor,1,1,false,
                java.util.List.of(),null,ids,com.bkanent.common.authz.AuthzContract.ALGORITHM,keyId,null),authPair.getPrivate());
        String hash=com.bkanent.common.authz.AuthzCanonicalHash.snapshotHash(snap);
        var context=com.bkanent.common.authz.AuthzSignature.sign(new com.bkanent.common.authz.AuthorizationContext(actor,1,0,hash,
                java.util.List.of(),"marketing-content-service",b.requestId(),null,null,digest,
                com.bkanent.common.authz.AuthzCanonicalHash.resolveRequestHash(token,b),nonce,now,now+60,now+300,ids,
                com.bkanent.common.authz.AuthzContract.ALGORITHM,keyId,null),authPair.getPrivate());
        var fresh=com.bkanent.common.authz.AuthzSignature.sign(new com.bkanent.common.authz.AuthzFreshness(actor,1,0,
                com.bkanent.common.authz.AuthorizationStatus.ACTIVE,hash,now,now+20,nonce,
                com.bkanent.common.authz.AuthzContract.ALGORITHM,keyId,null),authPair.getPrivate());
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path))
                .timeout(Duration.ofSeconds(5)).header("Authorization","Bearer "+token)
                .header(com.bkanent.common.authz.AuthzTransportHeaders.REQUEST_BINDING_HEADER,
                        com.bkanent.common.authz.AuthzWireCodec.encodeBinding(b))
                .header(com.bkanent.common.authz.AuthzTransportHeaders.RESPONSE_HEADER,
                        com.bkanent.common.authz.AuthzWireCodec.encodeResponse(new com.bkanent.common.authz.AuthzResponse(snap,context,fresh)))
                .build(),HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    static String mysqlUrl(String host, String loopbackPort) {
        int port = 3306;
        if ("127.0.0.1".equals(host)) {
            // 本地隔离演练必须显式给本次临时端口；缺端口不回落到机器默认 MySQL。
            if (loopbackPort == null || !loopbackPort.matches("[0-9]{4,5}")) {
                throw new IllegalArgumentException("Require explicit disposable MySQL loopback port");
            }
            port = Integer.parseInt(loopbackPort);
            if (port < 1024 || port > 65535 || port == 3306) {
                throw new IllegalArgumentException("Require non-default disposable MySQL loopback port");
            }
        } else if (loopbackPort != null || !host.matches("(?:10[.]|172[.](?:1[6-9]|2[0-9]|3[01])[.]|192[.]168[.])[0-9.]+")) {
            throw new IllegalArgumentException("Require isolated private bridge");
        }
        return "jdbc:mysql://" + host + ":" + port + "/bk_marketing"
                + "?connectTimeout=5000&socketTimeout=5000&sslMode=DISABLED&allowPublicKeyRetrieval=true";
    }

    static String mysqlPassword() {
        String secret = System.getenv("BK_ROLLBACK_MYSQL_SECRET");
        if (secret == null || !secret.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("Require probe credential");
        return secret;
    }

    static com.fasterxml.jackson.databind.node.ObjectNode queueFixtureCommand(ObjectMapper json, String label) {
        var command = json.createObjectNode().put("schemaVersion", "1.0").put("contractVersion", "1.0")
                .put("sourceAgent", "supervisor").put("targetAgent", "marketing-agent")
                .put("sentAt", "2026-12-11T06:00:00Z").put("action", "marketing.publish.prepare").put("kind", "RESUME_HUMAN")
                .put("messageId", "mq-cutover-command-" + label).put("workflowId", "mq-cutover-run-" + label)
                .put("inReplyTo", "mq-cutover-wait-" + label);
        var payload = command.putObject("payload").put("agentTaskId", "mq-cutover-task-" + label)
                .put("challengeId", "mq-cutover-challenge-" + label).put("approvalId", "mq-cutover-approval-" + label)
                .put("decisionId", "mq-cutover-decision-" + label).put("decision", "PUBLISH")
                .put("humanAction", "marketing.confirm-publish");
        payload.putObject("subject").put("resourceType", "marketing-publication")
                .put("resourceId", "mq-cutover-plan").put("revision", "1");
        payload.putObject("answers");
        return command;
    }

    private static void verifyQueueRollback(org.springframework.context.ConfigurableApplicationContext app, JdbcTemplate jdbc,
            ObjectMapper json, Path classes, String stage) throws Exception {
        String pkg = "com.bkanent.marketing.campaign.";
        var workflow = Class.forName(pkg + "DepartmentPublicationWorkflow");
        var port = Class.forName(pkg + "VerifiedPublicationPort");
        var history = Class.forName(pkg + "PublicationTargetHistory");
        origin(workflow, classes);
        origin(history, classes);
        // 回退只读，旧版与恢复版都不加载任何实际渠道或 MQ 生产者。
        if (!app.getBeansOfType(port).isEmpty()) throw new AssertionError("Publish adapters must remain off throughout rollback");
        var apply = workflow.getMethod("apply", com.fasterxml.jackson.databind.JsonNode.class, long.class, long.class,
                String.class, String.class, Runnable.class);
        var service = app.getBean(workflow);
        var target = Class.forName(pkg + "PublicationTargetHistory$Target");
        var construct = target.getDeclaredConstructor(String.class, long.class, String.class, String.class, long.class, long.class);
        construct.setAccessible(true);
        var inspect = history.getDeclaredMethod("inspect", target);
        inspect.setAccessible(true);
        var projection = app.getBean(history);
        for (String label : new String[]{"old-post", "mq-acked", "mq-unknown"}) {
            var command = queueFixtureCommand(json, label);
            String task = command.at("/payload/agentTaskId").asText();
            String run = command.path("workflowId").asText();
            var before = json.readTree(jdbc.queryForObject(
                    "SELECT result_json FROM marketing_publication_workflow_receipt WHERE task_id=?", String.class, task));
            for (int repeat = 0; repeat < 2; repeat++) {
                var result = apply.invoke(service, command, 77L, 8L, run, "mq-cutover-session", (Runnable) () -> { });
                if (!before.equals(result)) throw new AssertionError("Original receipt changed: " + label);
            }
            rejectFixtureReplay(apply, service, command.deepCopy().put("messageId", "mq-cutover-new-click-" + label), 77L, run);
            rejectFixtureReplay(apply, service, command.deepCopy().put("inReplyTo", "changed-same-command"), 77L, run);
            rejectFixtureReplay(apply, service, command, 78L, run);
            final var directView = inspect.invoke(projection,
                    construct.newInstance("mwd-cutover-" + label, 1L, "a".repeat(64), "XIAOHONGSHU", 7L, 1L));
            var published = directView.getClass().getDeclaredMethod("published");
            published.setAccessible(true);
            int expected = "old-post".equals(label) ? 1 : 0;
            if (((java.util.List<?>) published.invoke(directView)).size() != expected) {
                throw new AssertionError("Queue state leaked into direct publication history");
            }
        }
        if (!Objects.equals(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_attempt", Integer.class), 3)
                || !Objects.equals(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_workflow_receipt", Integer.class), 3)) {
            throw new AssertionError("Replay modified the attempts or receipts");
        }
        System.out.println("Verified MQ read-only rollback receipts: " + stage);
    }

    private static void rejectFixtureReplay(java.lang.reflect.Method apply, Object service, com.fasterxml.jackson.databind.JsonNode command,
            long actor, String run) throws Exception {
        try {
            apply.invoke(service, command, actor, 8L, run, "mq-cutover-session", (Runnable) () -> { });
            throw new AssertionError("An unrelated publication command was accepted");
        } catch (java.lang.reflect.InvocationTargetException rejected) {
            if (!(rejected.getCause() instanceof IllegalArgumentException)) throw rejected;
        }
    }

    private static void origin(Class<?> type, Path classes) throws Exception {
        var actual = Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath();
        if (!actual.equals(classes)) throw new AssertionError("A tested class did not come from the selected artifact");
    }
}
