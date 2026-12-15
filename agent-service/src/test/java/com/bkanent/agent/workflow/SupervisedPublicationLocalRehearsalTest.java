package com.bkanent.agent.workflow;

import com.bkanent.agent.authorization.AgentExecutionBindingCoordinator;
import com.bkanent.agent.authorization.LocalDraftBoundAuthorization;
import com.bkanent.agent.client.SupervisedWorkflowTransport;
import com.bkanent.agent.config.AgentAuthorizationProperties;
import com.bkanent.agent.orchestration.OrchestrationStore;
import com.bkanent.common.a2a.A2aBeaconAuthentication;
import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

import static com.bkanent.agent.authorization.LocalDraftBoundAuthorization.ACTOR;
import static com.bkanent.agent.authorization.LocalDraftBoundAuthorization.AUTH_KEY_ID;
import static com.bkanent.agent.authorization.LocalDraftBoundAuthorization.CALLER_KEY_ID;
import static com.bkanent.agent.client.SupervisedWorkflowTransport.PUBLICATION_PREPARE;
import static com.bkanent.agent.client.SupervisedWorkflowTransport.PUBLICATION_PUBLISH;
import static com.bkanent.agent.client.SupervisedWorkflowTransport.PUBLICATION_READ;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Opt-in; run from the repository root with a fresh ID shared by both commands:
 * <pre>
 * mvn -o -gs .mvn-settings.xml -s .mvn-settings.xml -pl marketing-content-service -am test -Dtest=LocalDraftProviderClasspathTest -Dsurefire.failIfNoSpecifiedTests=false -DlocalDraftRehearsalId=publication
 * mvn -o -gs .mvn-settings.xml -s .mvn-settings.xml -pl agent-service -am test -Dtest=SupervisedPublicationLocalRehearsalTest -Dsurefire.failIfNoSpecifiedTests=false -DlocalPublicationRehearsalId=publication
 * </pre>
 * Starts at an already-bound Supervisor command and uses real signed HTTPS/A2A ingress and the official Marketing
 * executor. Separate H2 databases and a purely local channel port replace deployment dependencies and live I/O.
 */
@EnabledIfSystemProperty(named = "localPublicationRehearsalId", matches = "[A-Za-z0-9_-]{1,50}")
class SupervisedPublicationLocalRehearsalTest {
    @Test
    @Timeout(value = 150, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @org.junit.jupiter.api.condition.DisabledIfSystemProperty(named = "localPublicationMqTestTopic", matches = ".+")
    void officialSignedPublicationRequiresFreshClickAndRecoversOnlyTheExactAttempt() throws Exception {
        try (var processes = new LocalDraftProcesses()) {
            processes.createTls();
            var keygen = KeyPairGenerator.getInstance("Ed25519");
            processes.keys(keygen.generateKeyPair(), keygen.generateKeyPair());
            processes.provider("publication", "marketing-content-service", System.getProperty("localPublicationRehearsalId"));
            var agent = processes.runAgent(Rehearsal.class.getName(),
                    processes.migration("20261204_supervised_publication_workflow.sql").toString());
            boolean completed = agent.waitFor(80, TimeUnit.SECONDS);
            assertThat(completed && agent.exitValue() == 0).withFailMessage(
                    "Publication fixture failed (%s). Agent:%n%s%nMarketing:%n%s",
                    completed ? "exit " + agent.exitValue() : "timeout", processes.log("agent"), processes.log("publication")).isTrue();
            assertThat(processes.directory.resolve("publication/error")).doesNotExist();
        }
    }

    @Test
    @Timeout(value = 150, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @EnabledIfSystemProperty(named = "localPublicationMqTestTopic", matches = "bk-marketing-publication-it-[A-Za-z0-9_-]{1,65}")
    void signedPublicationCompletesAtTheRealMqAcknowledgment() throws Exception {
        try (var processes = new LocalDraftProcesses()) {
            processes.createTls();
            var keygen = KeyPairGenerator.getInstance("Ed25519");
            processes.keys(keygen.generateKeyPair(), keygen.generateKeyPair());
            String namesrv = System.getProperty("publicationMqTestNamesrv", "127.0.0.1:19876");
            if (!namesrv.matches("127[.]0[.]0[.]1:[0-9]{4,5}")) throw new IllegalArgumentException("需使用隔离回环 MQ");
            Files.writeString(processes.directory.resolve("mq-namesrv"), namesrv);
            Files.writeString(processes.directory.resolve("mq-topic"), System.getProperty("localPublicationMqTestTopic"));
            processes.provider("publication-mq", "marketing-content-service", System.getProperty("localPublicationRehearsalId"));
            var agent = processes.runAgent(Rehearsal.class.getName(),
                    processes.migration("20261204_supervised_publication_workflow.sql").toString());
            boolean completed = agent.waitFor(80, TimeUnit.SECONDS);
            assertThat(completed && agent.exitValue() == 0).withFailMessage(
                    "MQ 联验未通过 (%s)。Agent:%n%s%nMarketing:%n%s",
                    completed ? "exit " + agent.exitValue() : "timeout", processes.log("agent"), processes.log("publication-mq")).isTrue();
            assertThat(processes.directory.resolve("publication-mq/error")).doesNotExist();
            assertThat(processes.log("agent")).contains("SIGNED_PUBLICATION_ROCKETMQ_OK", "SHARED_IMAGE_MQ_FOLLOWUP_OK",
                    "SHARED_IMAGE_MQ_CONSECUTIVE_UPGRADE_OK");
        }
    }

    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @EnabledIfSystemProperty(named = "localNativePrepareOrigin", matches = "true")
    void signedNativePrepareMatchesAgentAndMarketingReceipts() throws Exception {
        try (var processes = new LocalDraftProcesses()) {
            processes.createTls();
            var keygen = KeyPairGenerator.getInstance("Ed25519");
            processes.keys(keygen.generateKeyPair(), keygen.generateKeyPair());
            String port = Objects.requireNonNull(System.getenv("BK_PREPARE_ORIGIN_MYSQL_PORT"));
            if (!port.matches("[0-9]{1,5}")) throw new IllegalArgumentException("Invalid loopback fixture");
            Files.write(processes.directory.resolve("native-prepare-fixture"), List.of(
                    port, Objects.requireNonNull(System.getenv("BK_PREPARE_ORIGIN_MYSQL_SECRET")),
                    Objects.requireNonNull(System.getenv("BK_PREPARE_ORIGIN_FIXTURE"))));
            if ("1".equals(System.getenv("BK_TEST_LOGIN_IMAGE_UPGRADE"))) {
                Files.createFile(processes.directory.resolve("native-login-image-upgrade"));
            }
            if ("1".equals(System.getenv("BK_TEST_MANUAL_PUBLISH_ORIGIN"))) {
                Files.createFile(processes.directory.resolve("native-click-wait-login"));
                if ("1".equals(System.getenv("BK_TEST_NATIVE_LOGIN_ORIGIN"))) {
                    Files.createFile(processes.directory.resolve("native-login-origin"));
                }
                if ("1".equals(System.getenv("BK_TEST_MARKETING_PUBLISH_UNKNOWN")))
                    Files.createFile(processes.directory.resolve("native-click-unknown"));
            }
            if ("1".equals(System.getenv("BK_EXTERNAL_LIVE_RECEIPT"))) Files.createFile(processes.directory.resolve("prepare-external-live-enabled"));
            String clickProofPath=System.getenv("BK_CLICK_ENUM_PROOF_FILE");
            if (clickProofPath!=null) Files.writeString(processes.directory.resolve("native-click-enum-proof-path"),clickProofPath);
            if ("1".equals(System.getenv("BK_PREPARE_LIVE_RECEIPT"))) Files.createFile(processes.directory.resolve("prepare-live-enabled"));
            String proofPath=System.getenv("BK_PREPARE_ENUM_PROOF_FILE");
            if (proofPath!=null) Files.writeString(processes.directory.resolve("prepare-enum-proof-path"),proofPath);
            String mqNamesrv=System.getenv("BK_NATIVE_SINGLE_BROKER_NAMESRV");
            if (mqNamesrv!=null) {
                String mqTopic=Objects.requireNonNull(System.getenv("BK_NATIVE_SINGLE_BROKER_TOPIC"));
                if (!mqNamesrv.matches("127[.]0[.]0[.]1:[0-9]{4,5}")
                        || !mqTopic.matches("bk-marketing-publication-it-[A-Za-z0-9_-]{1,65}")) throw new IllegalArgumentException();
                Files.writeString(processes.directory.resolve("mq-namesrv"),mqNamesrv);
                Files.writeString(processes.directory.resolve("mq-topic"),mqTopic);
                Files.writeString(processes.directory.resolve("native-single-broker-output"),
                        Objects.requireNonNull(System.getenv("BK_NATIVE_SINGLE_BROKER_OUTPUT")));
            }
            processes.provider(mqNamesrv==null?"publication":"publication-mq", "marketing-content-service",
                    System.getProperty("localPublicationRehearsalId"));
            var agent = processes.runAgent(Rehearsal.class.getName(), "native-prepare");
            boolean completed = agent.waitFor(55, TimeUnit.SECONDS);
            assertThat(completed && agent.exitValue() == 0).withFailMessage("Agent:%n%s%nMarketing:%n%s",
                    processes.log("agent"), processes.log("publication")).isTrue();
            assertThat(processes.log("agent")).contains("SIGNED_NATIVE_PREPARE_WAITING_ORIGINAL_OK");
        }
    }

    /** TLS trust and direct endpoint configuration stay in the isolated Supervisor JVM. */
    public static final class Rehearsal {
        private static final long DEPARTMENT = 17;
        private static final String SESSION = "offline-publication-session";
        private static final String RUN = "offline-publication";
        private static final String TIMEOUT_RUN = "offline-publication-timeout";
        private static final String REVIEW_RUN = "offline-review";
        private static final String RESEND_RUN = "offline-resend";
        private static final String DUPLICATE_RUN = "offline-duplicate-target";
        private static final String CONTENT_HASH = "a".repeat(64);
        private static final List<String> PERMISSIONS = List.of(PUBLICATION_PREPARE, PUBLICATION_PUBLISH, PUBLICATION_READ);
        private final ObjectMapper json = new ObjectMapper();
        private final Path provider;
        private final KeyPair authority;
        private final LocalDraftBoundAuthorization authorization;
        private final SupervisedWorkflowTransport transport;
        private final JdbcTemplate jdbc;
        private final OrchestrationStore hashes;
        private final DataSourceTransactionManager manager;
        private SupervisedPublicationCoordinator lane;

        private Rehearsal(Path work, JdbcTemplate jdbc) throws Exception {
            provider = work.resolve(Files.isRegularFile(work.resolve("mq-topic")) ? "publication-mq" : "publication");
            String endpoint = LocalDraftProcesses.endpoint(provider);
            System.setProperty("javax.net.ssl.trustStore", work.resolve("trust.p12").toString());
            System.setProperty("javax.net.ssl.trustStorePassword", Objects.requireNonNull(System.getenv("LOCAL_DRAFT_TLS_SECRET")));
            System.setProperty("javax.net.ssl.trustStoreType", "PKCS12");
            String publicKey = Files.readString(work.resolve("authority.pub"));
            authority = new KeyPair(ServiceIdentityCrypto.decodePublicKey(publicKey),
                    ServiceIdentityCrypto.loadPrivateKey(work.resolve("authority.pem")));
            authorization = signedDepartment(DEPARTMENT);
            var properties = new AgentAuthorizationProperties();
            properties.setEnabled(true);
            properties.setKeyId(CALLER_KEY_ID);
            properties.setPrivateKeyPath(work.resolve("caller.pem").toString());
            properties.setPublicKey(Files.readString(work.resolve("caller.pub")));
            properties.setAuthorityPublicKeys(Map.of(AUTH_KEY_ID, publicKey));
            properties.validate();
            var environment = new StandardEnvironment();
            environment.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
            transport = new SupervisedWorkflowTransport(json, properties, new A2aBeaconAuthentication(environment), "", endpoint);
            assertThat(transport.publicationConfigured()).isTrue();
            assertThat(transport.configured()).as("no Listing endpoint is configured for publishing").isFalse();
            this.jdbc = jdbc;
            hashes = new OrchestrationStore(jdbc, json);
            manager = new DataSourceTransactionManager(jdbc.getDataSource());
            lane = coordinator(Clock.systemUTC());
        }

        public static void main(String[] args) throws Exception {
            if (args.length != 2) throw new IllegalArgumentException("Expected fixture directory and Supervisor migration");
            if ("native-prepare".equals(args[1])) {
                Path work = Path.of(args[0]);
                var fixture = Files.readAllLines(work.resolve("native-prepare-fixture"));
                var source = new org.springframework.jdbc.datasource.DriverManagerDataSource(
                        "jdbc:mysql://127.0.0.1:" + fixture.get(0) + "/bk_agent?sslMode=DISABLED&allowPublicKeyRetrieval=true",
                        "bk_publication_agent_probe", fixture.get(1));
                var jdbc = new JdbcTemplate(source);
                assertThat(jdbc.queryForObject("SELECT nonce FROM bk_publication_prepare_fixture", String.class))
                        .isEqualTo(fixture.get(2));
                var rehearsal = new Rehearsal(work, jdbc);
                if (Files.isRegularFile(work.resolve("native-login-image-upgrade"))) {
                    rehearsal.nativeOldLoginAfterGalleryUpgrade();
                    System.out.println("SIGNED_NATIVE_PREPARE_WAITING_ORIGINAL_OK");
                    return;
                }
                var prepare = rehearsal.prepare();
                var waiting = rehearsal.command(RUN, "native-exact-prepare", prepare);
                assertThat(waiting.path("status").textValue()).isEqualTo("WAITING_CONFIRMATION");
                assertThat(rehearsal.command(RUN, "native-exact-prepare", prepare)).isEqualTo(waiting);
                var wrong = rehearsal.prepare();
                wrong.withObject("/approvedDraft").put("contentHash", "b".repeat(64));
                assertThatThrownBy(() -> rehearsal.command(RUN, "native-exact-prepare", wrong))
                        .isInstanceOf(IllegalStateException.class).hasMessage("PUBLICATION_REQUEST_CONFLICT");
                if (Files.exists(work.resolve("prepare-enum-proof-path"))) verifyNativePrepareEnumeration(work,jdbc,rehearsal.json);
                if (Files.exists(work.resolve("native-single-broker-output"))) {
                    assertThat(waiting.at("/plan/deliveryMode").textValue()).isEqualTo("ROCKETMQ");
                    var click=rehearsal.decision("PUBLISH",waiting);
                    var queued=rehearsal.command(RUN,"native-broker-publish",click);
                    assertThat(queued.path("status").textValue()).isEqualTo("ENQUEUED");
                    assertThat(queued.at("/receipt/externalPublishId").isMissingNode()).isTrue();
                    assertThat(rehearsal.command(RUN,"native-broker-publish",click)).isEqualTo(queued);
                    var inventory=new SupervisedPublicationStore(jdbc,rehearsal.json,new DataSourceTransactionManager(source));
                    // 还没有独立 Broker 原证接入盘点；已入队不会被归为未发、UNKNOWN 或可重投。
                    assertThat(inventory.originalPublicationClicks("42",11,17,System.currentTimeMillis()+20000,64)).isNull();
                    var expected=rehearsal.json.createObjectNode().put("preview","c".repeat(64));
                    expected.set("receipt",queued.path("receipt"));
                    expected.set("plan",waiting.path("plan"));
                    Files.writeString(Path.of(Files.readString(work.resolve("native-single-broker-output"))),expected.toString());
                    System.out.println("SIGNED_NATIVE_SINGLE_BROKER_ENQUEUED_NOT_EXTERNAL_OK");
                }
                if (Files.exists(work.resolve("native-click-wait-login"))) {
                    var click=rehearsal.decision("PUBLISH",waiting);
                    var next=rehearsal.command(RUN,"native-click-original",click);
                    assertThat(next.path("status").textValue()).isEqualTo("WAITING_LOGIN");
                    assertThat(rehearsal.command(RUN,"native-click-original",click)).isEqualTo(next);
                    System.out.println("SIGNED_NATIVE_EXPLICIT_CLICK_WAIT_LOGIN_NO_SEND_OK");
                    if (Files.exists(work.resolve("native-login-origin"))) {
                        assertThat(rehearsal.evidence().path("sends").intValue()).isZero();
                        Files.createFile(rehearsal.provider.resolve("channel-ready"));
                        var check=rehearsal.decision("CHECK_LOGIN",next);
                        var ready=rehearsal.command(RUN,"native-check-login",check);
                        assertThat(ready.path("status").textValue()).isEqualTo("WAITING_CONFIRMATION");
                        assertThat(ready.at("/plan/ref")).isEqualTo(waiting.at("/plan/ref"));
                        assertThat(rehearsal.command(RUN,"native-check-login",check)).isEqualTo(ready);
                        assertThatThrownBy(()->rehearsal.command(RUN,"native-stale-wait",check))
                                .isInstanceOf(IllegalStateException.class).hasMessage("PUBLICATION_APPROVAL_NOT_CURRENT");
                        assertThat(rehearsal.evidence().path("sends").intValue()).isZero();
                        System.out.println("SIGNED_NATIVE_CHECK_LOGIN_SEPARATE_FROM_PUBLISH_OK");
                    }
                    if (Files.exists(work.resolve("native-click-unknown"))) {
                        if (Files.exists(work.resolve("native-click-enum-proof-path"))) {
                            var more=rehearsal.command("native-wait-sibling","native-second-prepare",rehearsal.prepare("mwd-enum-wait"));
                            assertThat(more.path("status").textValue()).isEqualTo("WAITING_CONFIRMATION");
                            var pending=rehearsal.command("native-wait-sibling","native-second-click",rehearsal.decision("PUBLISH",more));
                            assertThat(pending.path("status").textValue()).isEqualTo("WAITING_LOGIN");
                        }
                        assertThat(rehearsal.evidence().path("sends").intValue()).isZero();
                        Files.createFile(rehearsal.provider.resolve("channel-ready"));
                        var current=rehearsal.command(RUN,"native-check-login",rehearsal.decision("CHECK_LOGIN",next));
                        assertThat(current.path("status").textValue()).isEqualTo("WAITING_CONFIRMATION");
                        Files.createFile(rehearsal.provider.resolve("channel-timeout"));
                        var fresh=rehearsal.decision("PUBLISH",current);
                        var unknown=rehearsal.command(RUN,"native-click-unknown",fresh);
                        assertThat(unknown.path("status").textValue()).isEqualTo("OUTCOME_UNKNOWN");
                        assertThat(rehearsal.command(RUN,"native-click-unknown",fresh)).isEqualTo(unknown);
                        assertThat(rehearsal.evidence().path("sends").intValue()).isEqualTo(1);
                        assertThat(unknown.at("/receipt/externalPublishId").isMissingNode()).isTrue();
                        if (Files.exists(work.resolve("native-click-enum-proof-path"))) exportNativeClickProof(work,jdbc,rehearsal.json);
                        System.out.println("SIGNED_NATIVE_EXPLICIT_CLICK_TIMEOUT_NOT_REDELIVERED_OK");
                    }
                }
                System.out.println("SIGNED_NATIVE_PREPARE_WAITING_ORIGINAL_OK");
                return;
            }
            var database = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build();
            try {
                var jdbc = new JdbcTemplate(database);
                jdbc.execute("SET MODE MySQL");
                new ResourceDatabasePopulator(new FileSystemResource(args[1])).execute(database);
                new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                        new org.springframework.core.io.ClassPathResource("workflow/supervised-publication-origin-fixture.sql"),
                        new org.springframework.core.io.ClassPathResource("workflow/supervised-publication-click-fixture.sql"))
                        .execute(database);
                var work = Path.of(args[0]);
                var rehearsal = new Rehearsal(work, jdbc);
                if (Files.isRegularFile(work.resolve("mq-topic"))) {
                    rehearsal.publishToQueue(work);
                    rehearsal.sharedImageUpgradeQueuesOnlyTheStillLicensedPlan(work);
                    return;
                }
                rehearsal.publishAfterScanAndRecoverLostResponse();
                rehearsal.channelTimeoutRequiresManualReviewAndNewConfirmation();
                rehearsal.aSeparateRunCannotRepublishAnAlreadySentTarget();
                rehearsal.verifiedPublishedDoesNotRewriteOrResendAnUnknownAttempt();
                var positive = rehearsal.openThreeTargets("mwd-triad", true);
                var negative = rehearsal.openThreeTargets("mwd-triad-negative", false);
                rehearsal.newImageRequiresANewApprovedPlanLinkedToTheOriginalAttempt();
                rehearsal.checkThreeTargets(positive, true);
                rehearsal.checkThreeTargets(negative, false);
                rehearsal.licensedReviewCannotPrepareForADifferentAccount();
            } finally {
                database.shutdown();
            }
        }

        private static void exportNativeClickProof(Path work,JdbcTemplate jdbc,ObjectMapper mapper) throws Exception {
            var gen=KeyPairGenerator.getInstance("Ed25519");
            var marketing=gen.generateKeyPair();
            var agent=gen.generateKeyPair();
            var source=new MarketingRecoveryInventorySource(jdbc,mapper,Clock.systemUTC(),"marketing-click",
                    marketing.getPublic(),"agent-click",agent.getPrivate());
            var scope=new com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.Scope(
                    11,17,42,43,44,new java.util.UUID(11,42),1,1,1,"a".repeat(64));
            long at=java.time.Instant.now().getEpochSecond();
            var request=new com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.Request(
                    scope,java.util.UUID.randomUUID(),at,at+20);
            var signed=com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.clickInventoryRequest(
                    request,"marketing-click",marketing.getPrivate());
            var reply=source.observeOriginalClicks(signed);
            assertThat(reply.coverage().name()).isEqualTo("EXACT_ITEMS");
            assertThat(reply.items()).extracting(item->item.state().name())
                    .containsExactlyInAnyOrder("WAIT_LOGIN_NO_ATTEMPT","OUTCOME_UNKNOWN");
            var dao=new SupervisedPublicationStore(jdbc,mapper,new DataSourceTransactionManager(jdbc.getDataSource()));
            assertThat(dao.originalPublicationClicks("42",11,99,(at+20)*1000,64)).isEmpty();
            assertThat(dao.originalPublicationClicks("42",11,17,(at+20)*1000,1)).isNull();
            assertThat(mapper.writeValueAsString(reply)).doesNotContain("mwd-publication","native-second-click");
            var wire=mapper.createObjectNode().put("key",ServiceIdentityCrypto.encodePublicKey(agent.getPublic()));
            wire.set("request",mapper.valueToTree(signed));
            wire.set("reply",mapper.valueToTree(reply));
            var target=Path.of(Files.readString(work.resolve("native-click-enum-proof-path")));
            Files.writeString(target,wire.toString());
            if (Files.isRegularFile(work.resolve("prepare-external-live-enabled"))) exercisePrepareLiveCase(work,jdbc,mapper,agent,target,true);
        }

        private static void verifyNativePrepareEnumeration(Path work,JdbcTemplate jdbc,ObjectMapper mapper) throws Exception {
            var gen=KeyPairGenerator.getInstance("Ed25519");
            var marketing=gen.generateKeyPair();
            var agent=gen.generateKeyPair();
            var source=new MarketingRecoveryInventorySource(jdbc,mapper,Clock.systemUTC(),"marketing-prepare",
                    marketing.getPublic(),"agent-prepare",agent.getPrivate());
            var scope=new com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.Scope(
                    11,17,42,43,44,new java.util.UUID(11,42),1,1,1,"a".repeat(64));
            var now=java.time.Instant.now();
            var request=new com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.Request(
                    scope,java.util.UUID.randomUUID(),now.getEpochSecond(),now.getEpochSecond()+20);
            var signed=com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.prepareInventoryRequest(
                    request,"marketing-prepare",marketing.getPrivate());
            var result=source.observeOriginalPrepare(signed);
            assertThat(result.coverage().name()).isEqualTo("EXACT_ITEMS");
            assertThat(result.items()).hasSize(1);
            var dao=new SupervisedPublicationStore(jdbc,mapper,new DataSourceTransactionManager(jdbc.getDataSource()));
            long cutoff=java.time.Instant.ofEpochSecond(request.expiresAt()).toEpochMilli();
            assertThat(dao.originalPendingPrepare("42",11,19,cutoff,64)).isEmpty();
            assertThat(dao.originalPendingPrepare("42",11,17,cutoff,0)).isNull();
            jdbc.update("UPDATE agent_supervised_publication_workflow SET lease_until_ms=? WHERE actor_id='42'",cutoff);
            assertThat(dao.originalPendingPrepare("42",11,17,cutoff,64)).isNull();
            jdbc.update("UPDATE agent_supervised_publication_workflow SET lease_until_ms=0 WHERE actor_id='42'");
            // 不拿可读清单冒充写入授权；重新签本次确切收讫挑战，Agent 真读本域原命令。
            long signedAt=java.time.Instant.now().getEpochSecond();
            var fresh=new com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.Request(
                    scope,java.util.UUID.randomUUID(),signedAt,signedAt+12);
            var item=result.items().get(0);
            var selected=new com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.PrepareReceiptSelection(
                    fresh,item.opaqueRef(),item.versionDigest(),"b".repeat(64));
            var selector=com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.prepareReceiptRequest(
                    selected,"marketing-prepare",marketing.getPrivate());
            var exact=source.observePrepareReceipt(selector);
            assertThat(exact.item().opaqueRef()).isEqualTo(item.opaqueRef());
            var different=new com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.PrepareReceiptSelection(
                    fresh,item.opaqueRef(),"c".repeat(64),"b".repeat(64));
            var wrong=com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.prepareReceiptRequest(
                    different,"marketing-prepare",marketing.getPrivate());
            org.assertj.core.api.Assertions.assertThatThrownBy(()->source.observePrepareReceipt(wrong))
                    .isInstanceOf(com.bkanent.common.authz.AuthzException.class);
            var otherCommand=new com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.PrepareReceiptSelection(
                    fresh,item.opaqueRef(),item.versionDigest(),"c".repeat(64));
            var another=com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.prepareReceiptRequest(
                    otherCommand,"marketing-prepare",marketing.getPrivate());
            org.assertj.core.api.Assertions.assertThatThrownBy(()->
                    com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.verifyPrepareReceiptProof(
                            another,exact,"agent-prepare",agent.getPublic(),java.time.Instant.now()))
                    .isInstanceOf(com.bkanent.common.authz.AuthzException.class);
            jdbc.update("UPDATE agent_supervised_publication_workflow SET lease_until_ms=? WHERE actor_id='42'",cutoff);
            try {
                org.assertj.core.api.Assertions.assertThatThrownBy(()->source.observePrepareReceipt(selector))
                        .isInstanceOf(com.bkanent.common.authz.AuthzException.class);
            } finally {
                jdbc.update("UPDATE agent_supervised_publication_workflow SET lease_until_ms=0 WHERE actor_id='42'");
            }
            System.out.println("HANDOFF_PREPARE_RECEIPT_CHALLENGE_AGENT_ORIGINAL_LIVE_OK");
            String encoded=mapper.writeValueAsString(result);
            assertThat(encoded).doesNotContain("offline-publication","mwd-publication","native-exact-prepare");
            var target=Path.of(Files.readString(work.resolve("prepare-enum-proof-path")));
            var wire=mapper.createObjectNode().put("key",ServiceIdentityCrypto.encodePublicKey(agent.getPublic()));
            wire.set("request",mapper.valueToTree(signed));
            wire.set("reply",mapper.valueToTree(result));
            wire.set("receiptRequest",mapper.valueToTree(selector));
            wire.set("receiptProof",mapper.valueToTree(exact));
            wire.put("marketingKey",ServiceIdentityCrypto.encodePublicKey(marketing.getPublic()));
            Files.writeString(target,wire.toString());
            if (Files.isRegularFile(work.resolve("prepare-live-enabled"))) exercisePrepareLiveCase(work,jdbc,mapper,agent,target,false);
        }

        private static void exercisePrepareLiveCase(Path work,JdbcTemplate jdbc,ObjectMapper mapper,
                java.security.KeyPair agent,Path target,boolean external) throws Exception {
            var key=work.resolve("prepare-live-marketing-key");
            var done=work.resolve("prepare-live-result");
            var failed=work.resolve("prepare-live-failed");
            long until=System.nanoTime()+java.time.Duration.ofSeconds(34).toNanos();
            while (!Files.isRegularFile(key) && System.nanoTime()<until) Thread.sleep(20);
            var source=new MarketingRecoveryInventorySource(jdbc,mapper,Clock.systemUTC(),"marketing-live",
                    ServiceIdentityCrypto.decodePublicKey(Files.readString(key)),external?"agent-click":"agent-prepare",agent.getPrivate());
            publishLive(work.resolve("prepare-live-agent-key"),ServiceIdentityCrypto.encodePublicKey(agent.getPublic()));
            for (int index=1;System.nanoTime()<until && !Files.isRegularFile(done);) {
                assertThat(Files.isRegularFile(failed)).as("Marketing native same-case receipt did not complete").isFalse();
                var input=work.resolve("prepare-live-request-"+index);
                if (!Files.isRegularFile(input)) { Thread.sleep(20); continue; }
                var request=mapper.readTree(input.toFile());
                Object result;
                try {
                    result=external?source.observeOriginalClicks(mapper.treeToValue(request,
                            com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.RequestProof.class)):
                            request.has("selection")?source.observePrepareReceipt(mapper.treeToValue(request,
                            com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.PrepareReceiptRequest.class)):
                            source.observeOriginalPrepare(mapper.treeToValue(request,
                                    com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.RequestProof.class));
                } catch (com.bkanent.common.authz.AuthzException denied) {
                    result=java.util.Map.of("denied",true);
                }
                publishLive(work.resolve("prepare-live-reply-"+index),mapper.writeValueAsString(result));
                index++;
            }
            assertThat(Files.isRegularFile(done)).isTrue();
            Files.writeString(target.resolveSibling(external?"external-live-original-receipt":"prepare-live-original-receipt"),Files.readString(done));
            System.out.println("HANDOFF_PREPARE_NATIVE_LIVE_CASE_AGENT_CALLBACK_FINISHED_OK");
        }

        private static void publishLive(Path target,String contents) throws Exception {
            var tmp=Files.createTempFile(target.getParent(),"prepare-live-agent-",".tmp");
            Files.writeString(tmp,contents);
            Files.move(tmp,target,java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        }

        private void publishToQueue(Path work) throws Exception {
            String namesrv = Files.readString(work.resolve("mq-namesrv"));
            String topic = Files.readString(work.resolve("mq-topic"));
            var consumer = new org.apache.rocketmq.client.consumer.DefaultMQPullConsumer("test-signed-mkt-" + java.util.UUID.randomUUID());
            consumer.setNamesrvAddr(namesrv);
            consumer.setVipChannelEnabled(false);
            consumer.start();
            try {
                var queue = consumer.fetchSubscribeMessageQueues(topic).iterator().next();
                long before = consumer.maxOffset(queue);
                var prepared = command(RUN, "prepare", prepare());
                assertStatus(prepared, "WAITING_CONFIRMATION");
                assertThat(prepared.at("/plan/deliveryMode").asText()).isEqualTo("ROCKETMQ");
                assertThat(consumer.maxOffset(queue)).isEqualTo(before);
                var input = decision("PUBLISH", prepared);
                var result = command(RUN, "mq-click", input);
                assertStatus(result, "ENQUEUED");
                assertThat(result.at("/receipt/externalPublishId").isMissingNode()).isTrue();
                assertThat(result.at("/receipt/queueMessageKey")).isEqualTo(result.at("/receipt/attemptId"));
                assertThat(command(RUN, "mq-click", input)).isEqualTo(result);
                assertThat(read(RUN)).isEqualTo(result);
                var pull = consumer.pullBlockIfNotFound(queue, "*", before, 10);
                assertThat(pull.getMsgFoundList()).singleElement().satisfies(message -> {
                    assertThat(message.getKeys()).isEqualTo(result.at("/receipt/queueMessageKey").asText());
                    var body = json.readTree(message.getBody());
                    assertThat(body.path("draft")).isEqualTo(prepared.at("/plan/approvedDraft/draft/ref"));
                    assertThat(body.path("images")).isEqualTo(prepared.at("/plan/approvedDraft/draft/assetRefs"));
                    assertThat(body.path("snapshotHash")).isEqualTo(prepared.at("/plan/ref/snapshotHash"));
                });
                assertThat(consumer.maxOffset(queue)).isEqualTo(before + 1);
                var ledger = evidence();
                assertThat(ledger.path("loginChecks").asInt()).isZero();
                assertThat(ledger.path("qrRequests").asInt()).isZero();
                assertThat(ledger.path("sends").asInt()).isZero();
                assertThat(ledger.at("/attempts/0/status").asText()).isEqualTo("ENQUEUED");
                System.out.println("SIGNED_PUBLICATION_ROCKETMQ_OK");
            } finally {
                consumer.shutdown();
            }
        }

        private void nativeOldLoginAfterGalleryUpgrade() throws Exception {
            Files.createFile(provider.resolve("real-test-library-share"));
            var authorPlan=commandAs(41,"native-upgrade-owner","prepare",prepare("mwd-shared-owner"));
            var memberPlan=commandAs(42,"native-upgrade-member","prepare",prepare("mwd-shared-member"));
            assertStatus(authorPlan,"WAITING_CONFIRMATION");
            assertStatus(memberPlan,"WAITING_CONFIRMATION");
            var authorClick=decision("PUBLISH",authorPlan);
            var memberClick=decision("PUBLISH",memberPlan);
            var authorWait=commandAs(41,"native-upgrade-owner","original-click",authorClick);
            var memberWait=commandAs(42,"native-upgrade-member","original-click",memberClick);
            assertStatus(authorWait,"WAITING_LOGIN");
            assertStatus(memberWait,"WAITING_LOGIN");
            var authorOriginal=storedCommand("native-upgrade-owner","original-click").response().deepCopy();
            var memberOriginal=storedCommand("native-upgrade-member","original-click").response().deepCopy();
            var before=evidence();
            assertThat(before.path("loginChecks").intValue()).isEqualTo(2);
            assertThat(before.path("qrRequests").intValue()).isEqualTo(2);
            assertThat(before.path("sends").intValue()).isZero();
            Files.createFile(provider.resolve("real-test-library-upgrade"));
            Files.createFile(provider.resolve("channel-ready"));
            var authorCheck=decision("CHECK_LOGIN",authorWait);
            var memberCheck=decision("CHECK_LOGIN",memberWait);
            var authorRejected=commandAs(41,"native-upgrade-owner","late-restore",authorCheck);
            var memberRejected=commandAs(42,"native-upgrade-member","late-restore",memberCheck);
            for (var result: List.of(authorRejected,memberRejected)) {
                assertThat(result.path("failureCode").asText()).isEqualTo("PLAN_VERSION_CONFLICT");
            }
            assertThat(commandAs(41,"native-upgrade-owner","late-restore",authorCheck)).isEqualTo(authorRejected);
            assertThat(commandAs(42,"native-upgrade-member","late-restore",memberCheck)).isEqualTo(memberRejected);
            // 历史确认重放只确认原命令存在，不复活失效的登录等待；原正式回执依旧不改。
            assertStatus(commandAs(41,"native-upgrade-owner","original-click",authorClick),"COMMAND_RECORDED");
            assertStatus(commandAs(42,"native-upgrade-member","original-click",memberClick),"COMMAND_RECORDED");
            assertThat(storedCommand("native-upgrade-owner","original-click").response()).isEqualTo(authorOriginal);
            assertThat(storedCommand("native-upgrade-member","original-click").response()).isEqualTo(memberOriginal);
            assertThat(evidence().path("sends").intValue()).isZero();
            assertThat(evidence().path("loginChecks")).isEqualTo(before.path("loginChecks"));
            assertThat(evidence().path("qrRequests")).isEqualTo(before.path("qrRequests"));
            System.out.println("NATIVE_TWO_ACTORS_OLD_WAIT_LOGIN_STOPS_BEFORE_CHANNEL_OK");
        }

        private void sharedImageUpgradeQueuesOnlyTheStillLicensedPlan(Path work) throws Exception {
            String namesrv = Files.readString(work.resolve("mq-namesrv"));
            String topic = Files.readString(work.resolve("mq-topic"));
            var consumer = new org.apache.rocketmq.client.consumer.DefaultMQPullConsumer("test-shared-mkt-" + java.util.UUID.randomUUID());
            consumer.setNamesrvAddr(namesrv);
            consumer.setVipChannelEnabled(false);
            consumer.start();
            try {
                var queue = consumer.fetchSubscribeMessageQueues(topic).iterator().next();
                long before = consumer.maxOffset(queue);
                var originalAttempts = evidence().path("attempts");
                String ownerRun = "mq-shared-owner";
                String memberRun = "mq-shared-member";
                var ownerOld = commandAs(41, ownerRun, "prepare", prepare("mwd-shared-owner"));
                var memberOld = commandAs(42, memberRun, "prepare", prepare("mwd-shared-member"));
                assertStatus(ownerOld, "WAITING_CONFIRMATION");
                assertStatus(memberOld, "WAITING_CONFIRMATION");
                assertThat(ownerOld.at("/plan/approvedDraft/draft/assetRefs"))
                        .isEqualTo(memberOld.at("/plan/approvedDraft/draft/assetRefs"));
                String ownerTask = storedCommand(ownerRun, "prepare").outbound().path("messageId").asText();
                String memberTask = storedCommand(memberRun, "prepare").outbound().path("messageId").asText();
                var ownerUpdate = sharedUpgrade("mwd-shared-owner", ownerTask);
                var memberUpdate = sharedUpgrade("mwd-shared-member", memberTask);

                Files.createFile(provider.resolve("advance-shared-mq-image"));
                var unapproved = commandAs(41, "mq-shared-no-approval", "prepare", ownerUpdate);
                assertThat(unapproved.path("failureCode").asText()).isEqualTo("CONTENT_NOT_APPROVED");
                Files.createFile(provider.resolve("approve-shared-mq-v2"));
                var borrowed = commandAs(42, "mq-shared-other-plan", "prepare", ownerUpdate);
                assertThat(borrowed.path("failureCode").asText()).isEqualTo("PERMISSION_DENIED");

                var oldClicks = java.util.concurrent.Executors.newFixedThreadPool(2);
                try {
                    var a = oldClicks.submit(() -> commandAs(41, ownerRun, "old-click", decision("PUBLISH", ownerOld)));
                    var b = oldClicks.submit(() -> commandAs(42, memberRun, "old-click", decision("PUBLISH", memberOld)));
                    assertThat(a.get(15, TimeUnit.SECONDS).path("failureCode").asText()).isEqualTo("PLAN_VERSION_CONFLICT");
                    assertThat(b.get(15, TimeUnit.SECONDS).path("failureCode").asText()).isEqualTo("PLAN_VERSION_CONFLICT");
                } finally {
                    oldClicks.shutdownNow();
                }
                assertThat(consumer.maxOffset(queue)).isEqualTo(before);
                assertThat(evidence().path("attempts")).isEqualTo(originalAttempts);

                String newOwnerRun = ownerRun + "-v2";
                String newMemberRun = memberRun + "-v2";
                var ownerNew = commandAs(41, newOwnerRun, "prepare", ownerUpdate);
                var memberNew = commandAs(42, newMemberRun, "prepare", memberUpdate);
                assertStatus(ownerNew, "WAITING_CONFIRMATION");
                assertStatus(memberNew, "WAITING_CONFIRMATION");
                assertThat(ownerNew.at("/plan/approvedDraft/draft/assetRefs/0/version").asLong()).isEqualTo(4);
                assertThat(memberNew.at("/plan/approvedDraft/draft/assetRefs"))
                        .isEqualTo(ownerNew.at("/plan/approvedDraft/draft/assetRefs"));
                assertThat(ownerNew.at("/plan/approvedDraft/draft/listingSnapshot"))
                        .isEqualTo(ownerOld.at("/plan/approvedDraft/draft/listingSnapshot"));
                assertThat(memberNew.at("/plan/approvedDraft/draft/listingSnapshot"))
                        .isEqualTo(memberOld.at("/plan/approvedDraft/draft/listingSnapshot"));
                assertThat(memberNew.at("/plan/approvedDraft/approvalId"))
                        .isNotEqualTo(memberOld.at("/plan/approvedDraft/approvalId"));

                // 第二次升版必须从各自上一份冻结计划续办，不能从第一份过时入口重复接续。
                String ownerV2Task = storedCommand(newOwnerRun, "prepare").outbound().path("messageId").textValue();
                String memberV2Task = storedCommand(newMemberRun, "prepare").outbound().path("messageId").textValue();
                Files.createFile(provider.resolve("advance-shared-mq-v3"));
                var oldLink = sharedUpgrade("mwd-shared-owner", ownerTask, 3);
                var retired = commandAs(41, ownerRun + "-retired-link", "prepare", oldLink);
                assertThat(retired.path("failureCode").asText()).isEqualTo("PERMISSION_DENIED");
                var v2Receipt = storedCommand(newOwnerRun, "prepare").response();
                var late = commandAs(41, newOwnerRun, "late-v2-click", decision("PUBLISH", ownerNew));
                assertThat(late.path("failureCode").asText()).isEqualTo("PLAN_VERSION_CONFLICT");
                assertStatus(commandAs(41, newOwnerRun, "prepare", ownerUpdate), "COMMAND_RECORDED");
                assertThat(storedCommand(newOwnerRun, "prepare").response()).isEqualTo(v2Receipt);
                assertThat(consumer.maxOffset(queue)).isEqualTo(before);
                assertThat(evidence().path("attempts")).isEqualTo(originalAttempts);
                var ownerV3 = commandAs(41, ownerRun + "-v3", "prepare",
                        sharedUpgrade("mwd-shared-owner", ownerV2Task, 3));
                var memberV3 = commandAs(42, memberRun + "-v3", "prepare",
                        sharedUpgrade("mwd-shared-member", memberV2Task, 3));
                assertStatus(ownerV3, "WAITING_CONFIRMATION");
                assertStatus(memberV3, "WAITING_CONFIRMATION");
                assertThat(ownerV3.at("/plan/approvedDraft/draft/assetRefs/0/version").asLong()).isEqualTo(5);
                assertThat(memberV3.at("/plan/approvedDraft/draft/assetRefs")).isEqualTo(ownerV3.at("/plan/approvedDraft/draft/assetRefs"));
                assertThat(ownerV3.at("/plan/approvedDraft/draft/listingSnapshot"))
                        .isEqualTo(ownerOld.at("/plan/approvedDraft/draft/listingSnapshot"));
                String finalOwnerRun = ownerRun + "-v3";
                String finalMemberRun = memberRun + "-v3";

                // 只撤该成员对这份新方案的独立营销用权，不连带停掉作者的方案。
                Files.createFile(provider.resolve("revoke-shared-mq-right"));
                var denied = commandAs(42, finalMemberRun, "click", decision("PUBLISH", memberV3));
                assertThat(denied.path("failureCode").asText()).isEqualTo("PERMISSION_DENIED");
                assertThat(consumer.maxOffset(queue)).isEqualTo(before);
                var confirm = decision("PUBLISH", ownerV3);
                var accepted = commandAs(41, finalOwnerRun, "click", confirm);
                assertStatus(accepted, "ENQUEUED");
                assertThat(commandAs(41, finalOwnerRun, "click", confirm)).isEqualTo(accepted);
                var messages = consumer.pullBlockIfNotFound(queue, "*", before, 10).getMsgFoundList();
                assertThat(messages).singleElement().satisfies(message -> {
                    assertThat(message.getKeys()).isEqualTo(accepted.at("/receipt/queueMessageKey").asText());
                    var body = json.readTree(message.getBody());
                    assertThat(body.path("draft")).isEqualTo(ownerV3.at("/plan/approvedDraft/draft/ref"));
                    assertThat(body.path("images")).isEqualTo(ownerV3.at("/plan/approvedDraft/draft/assetRefs"));
                    assertThat(body.path("snapshotHash")).isEqualTo(ownerV3.at("/plan/ref/snapshotHash"));
                });
                assertThat(consumer.maxOffset(queue)).isEqualTo(before + 1);
                var after = evidence();
                assertThat(after.path("attempts").size()).isEqualTo(originalAttempts.size() + 1);
                String attemptId = accepted.at("/receipt/attemptId").asText();
                assertThat(attempt(after, attemptId).path("actorId").asLong()).isEqualTo(41);
                for (var original : originalAttempts) {
                    assertThat(attempt(after, original.path("attemptId").asText())).isEqualTo(original);
                }
                assertThat(after.path("loginChecks").asInt()).isZero();
                assertThat(after.path("qrRequests").asInt()).isZero();
                assertThat(after.path("sends").asInt()).isZero();
                System.out.println("SHARED_IMAGE_MQ_FOLLOWUP_OK");
                System.out.println("SHARED_IMAGE_MQ_CONSECUTIVE_UPGRADE_OK");
            } finally {
                consumer.shutdown();
            }
        }

        private ObjectNode sharedUpgrade(String content, String originalTask) {
            return sharedUpgrade(content, originalTask, 2);
        }

        private ObjectNode sharedUpgrade(String content, String originalTask, int revision) {
            var result = prepare(content).put("followUpTaskId", originalTask);
            result.withObject("/approvedDraft").put("revision", revision).put("contentHash", (revision == 2 ? "d" : "f").repeat(64));
            return result;
        }

        private void licensedReviewCannotPrepareForADifferentAccount() throws Exception {
            var before = evidence();
            var rejected = commandAs(43, "offline-wrong-licensed-target", "prepare", prepare());
            assertStatus(rejected, "FAILED");
            var after = evidence();
            assertThat(after.path("attempts")).isEqualTo(before.path("attempts"));
        }

        private void publishAfterScanAndRecoverLostResponse() throws Exception {
            var prepared = command(RUN, "prepare", prepare());
            assertStatus(prepared, "WAITING_CONFIRMATION");
            assertThat(prepared.at("/plan/target/platform").asText()).isEqualTo("XIAOHONGSHU");
            assertThat(prepared.at("/plan/target/accountId").asText()).isEqualTo("7");
            assertThat(prepared.at("/plan/target/departmentId").asText()).isEqualTo("17");
            assertThat(prepared.at("/plan/approvedDraft/approvalId").asText()).isEqualTo("fixture-draft-approval");
            assertThat(prepared.at("/plan/approvedDraft/draft/body").asText()).isEqualTo("Frozen offline publication copy");
            assertThat(prepared.has("receipt")).isFalse();
            var initial = evidence();
            assertCounts(initial, 1, 1, 0, 0, 0);
            assertThat(initial.path("attempts")).isEmpty();

            var firstClick = decision("PUBLISH", prepared);
            var expiry = Instant.parse(prepared.at("/approval/expiresAt").asText());
            lane = coordinator(Clock.fixed(expiry, ZoneOffset.UTC));
            assertStatus(read(RUN), "APPROVAL_EXPIRED");
            assertThatThrownBy(() -> command(RUN, "expired-click", firstClick)).hasMessage("PUBLICATION_APPROVAL_NOT_CURRENT");
            lane = coordinator(Clock.systemUTC());
            assertThat(read(RUN)).isEqualTo(prepared);
            assertThatThrownBy(() -> command(signedDepartment(18), 18, RUN, "other-department", firstClick))
                    .hasMessage("PUBLICATION_NOT_FOUND");
            assertThat(evidence()).isEqualTo(initial);

            var qr = command(RUN, "first-click", firstClick);
            assertStatus(qr, "WAITING_LOGIN");
            assertThat(qr.at("/login/qrRef").asText()).isEqualTo("offline-opaque-qr");
            assertThat(qr.path("plan")).isEqualTo(prepared.path("plan"));
            var waiting = evidence();
            assertCounts(waiting, 2, 2, 1, 1, 0);
            assertThat(waiting.path("attempts")).isEmpty();

            Files.createFile(provider.resolve("channel-ready"));
            var checked = command(RUN, "check-login", decision("CHECK_LOGIN", qr));
            assertStatus(checked, "WAITING_CONFIRMATION");
            assertThat(checked.path("plan")).isEqualTo(prepared.path("plan"));
            assertThat(checked.at("/approval/approvalId")).isNotEqualTo(prepared.at("/approval/approvalId"));
            assertThat(checked.has("login") || checked.has("receipt")).isFalse();
            var afterLogin = evidence();
            assertCounts(afterLogin, 3, 3, 2, 1, 0);
            assertThat(afterLogin.path("attempts")).isEmpty();
            assertThatThrownBy(() -> command(RUN, "stale-click", firstClick)).hasMessage("PUBLICATION_APPROVAL_NOT_CURRENT");
            assertStatus(command(RUN, "first-click", firstClick), "COMMAND_RECORDED");
            assertThat(evidence()).isEqualTo(afterLogin);

            var freshClick = decision("PUBLISH", checked);
            Files.createFile(provider.resolve("drop-delivery-response"));
            assertThatThrownBy(() -> command(RUN, "fresh-click", freshClick))
                    .isInstanceOf(SupervisedWorkflowTransport.TransportException.class);
            assertThat(provider.resolve("drop-delivery-response")).doesNotExist();
            var afterDrop = evidence();
            assertCounts(afterDrop, 4, 4, 3, 1, 1);
            assertThat(afterDrop.path("attempts")).hasSize(1);
            var attempt = afterDrop.at("/attempts/0");
            var pending = storedCommand(RUN, "fresh-click");
            assertThat(pending.response()).isNull();
            assertAttempt(attempt, checked, pending, RUN, "SUCCEEDED");
            assertThat(attempt.path("externalId").asText()).isEqualTo("offline-post-1");

            lane = coordinator(Clock.systemUTC()); // New coordinator and store, same Supervisor H2 data.
            var recovery = read(RUN);
            assertStatus(recovery, "RECOVERY_REQUIRED");
            assertThat(recovery.path("recoveryRequestId").asText()).isEqualTo("fresh-click");
            assertThatThrownBy(() -> command(RUN, "duplicate-new-key", freshClick)).hasMessage("PUBLICATION_COMMAND_BUSY");
            assertThatThrownBy(() -> command(RUN, "fresh-click", freshClick.deepCopy().put("approvalId", "changed")))
                    .hasMessage("PUBLICATION_REQUEST_CONFLICT");
            assertThat(evidence()).isEqualTo(afterDrop);

            var complete = command(RUN, recovery.path("recoveryRequestId").asText(), freshClick);
            assertStatus(complete, "SUCCEEDED");
            var persisted = storedCommand(RUN, "fresh-click");
            assertThat(persisted.outbound()).isEqualTo(pending.outbound());
            assertThat(persisted.response().path("inReplyTo")).isEqualTo(pending.outbound().path("messageId"));
            assertReceipt(complete, attempt, checked);
            var recovered = evidence();
            assertCounts(recovered, 5, 4, 3, 1, 1); // Fresh signed SDK task; same Marketing command/attempt, no provider I/O.
            assertThat(recovered.path("attempts")).isEqualTo(afterDrop.path("attempts"));
            assertThat(command(RUN, "fresh-click", freshClick)).isEqualTo(complete);
            assertThat(read(RUN)).isEqualTo(complete);
            assertThatThrownBy(() -> command(RUN, "second-new-key", freshClick)).hasMessage("PUBLICATION_APPROVAL_NOT_CURRENT");
            assertThat(evidence()).isEqualTo(recovered);
        }

        private void channelTimeoutRequiresManualReviewAndNewConfirmation() throws Exception {
            var prepared = command(TIMEOUT_RUN, "prepare", prepare("mwd-timeout"));
            assertStatus(prepared, "WAITING_CONFIRMATION");
            Files.createFile(provider.resolve("channel-timeout"));
            var click = decision("PUBLISH", prepared);
            var unknown = command(TIMEOUT_RUN, "click", click);
            assertStatus(unknown, "OUTCOME_UNKNOWN");
            assertThat(unknown.at("/receipt/externalPublishId").isMissingNode()).isTrue();
            var proof = evidence();
            assertCounts(proof, 7, 6, 4, 1, 2);
            assertThat(proof.path("attempts")).hasSize(2);
            var attempt = proof.at("/attempts/1");
            assertAttempt(attempt, prepared, storedCommand(TIMEOUT_RUN, "click"), TIMEOUT_RUN, "OUTCOME_UNKNOWN");
            assertThat(attempt.path("externalId").isNull()).isTrue();
            assertReceipt(unknown, attempt, prepared);
            assertThat(command(TIMEOUT_RUN, "click", click)).isEqualTo(unknown);
            assertThat(proof.path("corrections")).isEmpty();
            assertThat(evidence()).isEqualTo(proof);

            String reason = "Reviewed the offline account; no matching post was found";
            var mark = json.createObjectNode().put("type", "MARK_NOT_PUBLISHED").put("reason", reason)
                    .put("attemptId", attempt.path("attemptId").textValue())
                    .put("expectedAttemptVersion", attempt.path("attemptVersion").longValue());
            var marked = command(REVIEW_RUN, "mark", mark);
            assertStatus(marked, "NOT_PUBLISHED");
            var correction = marked.path("correction");
            assertThat(correction.path("operatorUserId").asText()).isEqualTo(ACTOR);
            assertThat(correction.path("reason").asText()).isEqualTo(reason);
            assertThat(correction.path("previousStatus").asText()).isEqualTo("OUTCOME_UNKNOWN");
            assertThat(correction.path("decision").asText()).isEqualTo("NOT_PUBLISHED");
            assertThat(correction.path("plan")).isEqualTo(prepared.at("/plan/ref"));
            var afterReview = evidence();
            assertCounts(afterReview, 8, 6, 4, 1, 2);
            assertThat(afterReview.path("attempts")).isEqualTo(proof.path("attempts"));
            assertThat(afterReview.path("corrections")).hasSize(1);
            var stored = afterReview.at("/corrections/0");
            for (String field : List.of("correctionId", "attemptId", "attemptVersion", "previousStatus", "decision",
                    "operatorUserId", "reason", "recordedAt")) {
                assertThat(stored.path(field)).as("durable correction %s", field).isEqualTo(correction.path(field));
            }
            assertThat(stored.path("resendAttemptId").isNull()).isTrue();
            assertThat(command(REVIEW_RUN, "mark", mark)).isEqualTo(marked);
            assertThat(evidence()).isEqualTo(afterReview);

            Files.delete(provider.resolve("channel-timeout"));
            var resend = command(RESEND_RUN, "prepare", json.createObjectNode().put("type", "PREPARE_RESEND")
                    .put("correctionId", correction.path("correctionId").textValue()));
            assertStatus(resend, "WAITING_CONFIRMATION");
            assertThat(resend.path("plan")).isEqualTo(prepared.path("plan"));
            assertThat(resend.path("correction")).isEqualTo(correction);
            assertThat(resend.at("/approval/allowedDecisions/0").asText()).isEqualTo("REPUBLISH");
            var ready = evidence();
            assertCounts(ready, 9, 7, 4, 1, 2);
            assertThat(ready.path("corrections")).isEqualTo(afterReview.path("corrections"));
            assertThat(ready.path("attempts")).isEqualTo(afterReview.path("attempts"));
            assertThatThrownBy(() -> command(RESEND_RUN, "old-click", decision("REPUBLISH", prepared)))
                    .hasMessage("PUBLICATION_APPROVAL_NOT_CURRENT");
            assertThat(evidence()).isEqualTo(ready);

            var republish = decision("REPUBLISH", resend);
            var republished = command(RESEND_RUN, "republish", republish);
            assertStatus(republished, "SUCCEEDED");
            var delivered = evidence();
            assertCounts(delivered, 10, 8, 5, 1, 3);
            assertThat(delivered.path("attempts")).hasSize(3);
            var newAttempt = delivered.at("/attempts/2");
            assertAttempt(newAttempt, resend, storedCommand(RESEND_RUN, "republish"), RESEND_RUN, "SUCCEEDED");
            assertReceipt(republished, newAttempt, resend);
            assertThat(republished.at("/receipt/previousAttemptId")).isEqualTo(attempt.path("attemptId"));
            assertThat(newAttempt.path("attemptId")).isNotEqualTo(attempt.path("attemptId"));
            assertThat(delivered.at("/attempts/1")).isEqualTo(attempt);
            assertThat(delivered.at("/corrections/0/resendAttemptId")).isEqualTo(newAttempt.path("attemptId"));
            assertThat(read(TIMEOUT_RUN)).isEqualTo(unknown);
            assertThat(command(RESEND_RUN, "republish", republish)).isEqualTo(republished);
            assertThat(evidence()).isEqualTo(delivered);
        }

        private void aSeparateRunCannotRepublishAnAlreadySentTarget() throws Exception {
            var before = evidence();
            var prepared = command(DUPLICATE_RUN, "prepare", prepare());
            assertStatus(prepared, "WAITING_CONFIRMATION");
            var click = decision("PUBLISH", prepared);
            var blocked = command(DUPLICATE_RUN, "click", click);
            assertStatus(blocked, "FAILED");
            assertThat(blocked.path("failureCode").asText()).isEqualTo("PUBLICATION_TARGET_ALREADY_SENT");
            assertThat(blocked.has("receipt")).isFalse();
            assertThat(read(DUPLICATE_RUN)).isEqualTo(blocked);
            assertThat(command(DUPLICATE_RUN, "click", click)).isEqualTo(blocked);
            var after = evidence();
            assertThat(after.path("loginChecks")).isEqualTo(before.path("loginChecks"));
            assertThat(after.path("sends")).isEqualTo(before.path("sends"));
            assertThat(after.path("attempts")).isEqualTo(before.path("attempts"));
            assertThat(after.path("corrections")).isEqualTo(before.path("corrections"));
        }

        private void verifiedPublishedDoesNotRewriteOrResendAnUnknownAttempt() throws Exception {
            String originalRun = "offline-verify-origin";
            String reviewRun = "offline-verify-review";
            var input = prepare("mwd-verification");
            var prepared = command(originalRun, "prepare", input);
            Files.createFile(provider.resolve("channel-timeout"));
            var click = decision("PUBLISH", prepared);
            var unknown = command(originalRun, "click", click);
            assertStatus(unknown, "OUTCOME_UNKNOWN");
            Files.delete(provider.resolve("channel-timeout"));
            var original = unknown.path("receipt");
            String id = original.path("attemptId").asText();
            var before = evidence();
            var verify = json.createObjectNode().put("type", "MARK_PUBLISHED").put("attemptId", id)
                    .put("expectedAttemptVersion", original.path("attemptVersion").longValue())
                    .put("reason", "Manually matched the fixture post to the original account and content")
                    .put("externalPublishId", "verified-fixture-post-1");
            var verified = command(reviewRun, "verify", verify);
            assertStatus(verified, "PUBLISHED_VERIFIED");
            assertThat(verified.at("/verification/attemptId").asText()).isEqualTo(id);
            assertThat(verified.at("/verification/previousStatus").asText()).isEqualTo("OUTCOME_UNKNOWN");
            assertThat(verified.at("/verification/externalPublishId").asText()).isEqualTo("verified-fixture-post-1");
            assertThat(verified.has("receipt")).isFalse();
            assertThat(command(reviewRun, "verify", verify)).isEqualTo(verified);
            assertThat(command(originalRun, "click", click)).isEqualTo(unknown);
            var negative = verify.deepCopy().put("type", "MARK_NOT_PUBLISHED");
            negative.remove("externalPublishId");
            var denied = command("offline-verify-opposite", "mark", negative);
            assertThat(denied.path("failureCode").asText()).isEqualTo("REQUEST_ID_CONFLICT");
            var duplicate = command("offline-verify-duplicate", "prepare", input);
            var blocked = command("offline-verify-duplicate", "click", decision("PUBLISH", duplicate));
            assertThat(blocked.path("failureCode").asText()).isEqualTo("PUBLICATION_TARGET_ALREADY_SENT");
            var after = evidence();
            assertThat(after.path("sends")).isEqualTo(before.path("sends"));
            assertThat(after.path("attempts")).isEqualTo(before.path("attempts"));
            assertThat(after.path("corrections")).isEqualTo(before.path("corrections"));
            assertThat(after.path("verifications")).hasSize(1);
            var saved = after.at("/verifications/0");
            for (String field : List.of("verificationId", "attemptId", "attemptVersion", "externalPublishId", "operatorUserId")) {
                assertThat(saved.path(field)).isEqualTo(verified.path("verification").path(field));
            }
        }

        private void newImageRequiresANewApprovedPlanLinkedToTheOriginalAttempt() throws Exception {
            String originalRun = "offline-replace-origin";
            String waitingRun = "offline-followup-origin";
            var waitingInput = prepare("mwd-followup");
            var undelivered = command(waitingRun, "prepare", waitingInput);
            assertStatus(undelivered, "WAITING_CONFIRMATION");
            String waitingTask = storedCommand(waitingRun, "prepare").outbound().path("messageId").asText();
            var prep = prepare("mwd-replacement");
            var original = command(originalRun, "prepare", prep);
            Files.createFile(provider.resolve("channel-timeout"));
            var originalClick = decision("PUBLISH", original);
            var unknown = command(originalRun, "click", originalClick);
            assertStatus(unknown, "OUTCOME_UNKNOWN");
            Files.delete(provider.resolve("channel-timeout"));
            var receipt = unknown.path("receipt");
            String originalId = receipt.path("attemptId").asText();
            var marked = command("offline-replace-review", "mark", json.createObjectNode().put("type", "MARK_NOT_PUBLISHED")
                    .put("attemptId", originalId).put("expectedAttemptVersion", receipt.path("attemptVersion").longValue())
                    .put("reason", "Checked the original fixture; no matching post"));
            assertStatus(marked, "NOT_PUBLISHED");
            var correction = marked.path("correction");
            var resend = json.createObjectNode().put("type", "PREPARE_RESEND").put("correctionId", correction.path("correctionId").asText());
            var wrong = resend.deepCopy();
            wrong.set("approvedDraft", prepare().path("approvedDraft"));
            assertStatus(command("offline-replace-wrong-scheme", "prepare", wrong), "FAILED");
            var exact = resend.putObject("approvedDraft").put("contentId", "mwd-replacement").put("revision", 2).put("contentHash", "d".repeat(64));
            var before = evidence();
            assertStatus(command("offline-replace-unapproved", "prepare", resend), "FAILED");
            // The fixture advances the image and its independent approval before the next request.
            Files.createFile(provider.resolve("advance-approved-revision"));
            var oldPlan = resend.deepCopy();
            oldPlan.remove("approvedDraft");
            var stale = command("offline-replace-stale", "prepare", oldPlan);
            assertStatus(stale, "FAILED");
            assertThat(stale.path("failureCode").asText()).isEqualTo("CONFIRMATION_EXPIRED");
            var duplicate = prep.deepCopy();
            duplicate.set("approvedDraft", exact);
            var otherPlan = command("offline-replace-bypass", "prepare", duplicate);
            var denied = command("offline-replace-bypass", "click", decision("PUBLISH", otherPlan));
            assertThat(denied.path("failureCode").asText()).isEqualTo("PUBLICATION_TARGET_NEEDS_REVIEW");
            String run = "offline-replace-successor";
            var waiting = command(run, "prepare", resend);
            assertStatus(waiting, "WAITING_CONFIRMATION");
            assertThat(waiting.path("correction")).isEqualTo(correction);
            assertThat(waiting.at("/plan/ref/planId")).isNotEqualTo(original.at("/plan/ref/planId"));
            assertThat(waiting.at("/plan/target")).isEqualTo(original.at("/plan/target"));
            assertThat(waiting.at("/plan/approvedDraft/draft/ref/revision").longValue()).isEqualTo(2);
            assertThat(waiting.at("/plan/approvedDraft/draft/assetRefs/0/version").longValue()).isEqualTo(4);
            assertThatThrownBy(() -> command(run, "stale-click", decision("REPUBLISH", original)))
                    .hasMessage("PUBLICATION_APPROVAL_NOT_CURRENT");
            assertThat(evidence().path("sends")).isEqualTo(before.path("sends"));
            var click = decision("REPUBLISH", waiting);
            var delivered = command(run, "click", click);
            assertStatus(delivered, "SUCCEEDED");
            assertThat(delivered.at("/receipt/previousAttemptId").asText()).isEqualTo(originalId);
            assertThat(delivered.at("/receipt/plan")).isEqualTo(waiting.at("/plan/ref"));
            assertThat(command(run, "click", click)).isEqualTo(delivered);
            assertThat(command(originalRun, "click", originalClick)).isEqualTo(unknown);
            var after = evidence();
            assertThat(after.path("sends").intValue()).isEqualTo(before.path("sends").intValue() + 1);
            assertThat(after.path("attempts").size()).isEqualTo(before.path("attempts").size() + 1);
            assertThat(attempt(after, originalId)).isEqualTo(attempt(before, originalId));
            var successor = attempt(after, delivered.at("/receipt/attemptId").asText());
            assertThat(successor.path("rightId").asText()).isEqualTo("70fef8ca-db9f-453e-a478-9309da43b7ac");

            var oldConfirmation = command(waitingRun, "click", decision("PUBLISH", undelivered));
            assertThat(oldConfirmation.path("failureCode").asText()).isEqualTo("PLAN_VERSION_CONFLICT");
            var follow = waitingInput.deepCopy().put("followUpTaskId", waitingTask);
            follow.putObject("approvedDraft").put("contentId", "mwd-followup").put("revision", 2).put("contentHash", "d".repeat(64));
            String followRun = "offline-followup-successor";
            var plan = command(followRun, "prepare", follow);
            assertStatus(plan, "WAITING_CONFIRMATION");
            assertThat(plan.at("/plan/target")).isEqualTo(undelivered.at("/plan/target"));
            assertThat(plan.at("/plan/ref/planId")).isNotEqualTo(undelivered.at("/plan/ref/planId"));
            assertThat(plan.at("/plan/approvedDraft/draft/assetRefs/0/version").longValue()).isEqualTo(4);
            assertThat(evidence().path("sends")).isEqualTo(after.path("sends"));
            var followClick = decision("PUBLISH", plan);
            var firstDelivery = command(followRun, "click", followClick);
            assertStatus(firstDelivery, "SUCCEEDED");
            assertThat(firstDelivery.at("/receipt/previousAttemptId").isMissingNode()).isTrue();
            assertThat(command(followRun, "click", followClick)).isEqualTo(firstDelivery);
            var finalEvidence = evidence();
            assertThat(finalEvidence.path("sends").intValue()).isEqualTo(after.path("sends").intValue() + 1);
            assertThat(attempt(finalEvidence, firstDelivery.at("/receipt/attemptId").asText()).path("rightId").asText())
                    .isEqualTo("70fef8ca-db9f-453e-a478-9309da43b7a9");
        }

        private ThreeTargets openThreeTargets(String scheme, boolean postedBeforeTimeout) throws Exception {
            var initial = prepare(scheme);
            var a = command(scheme + "-a", "prepare", initial);
            var posted = command(scheme + "-a", "click", decision("PUBLISH", a));
            assertStatus(posted, "SUCCEEDED");
            var b = commandAs(43, scheme + "-b", "prepare", initial);
            var c = commandAs(44, scheme + "-c", "prepare", initial);
            assertThat(List.of(a, b, c)).extracting(view -> view.at("/plan/target/accountId").asText())
                    .containsExactly("7", "8", "9");
            assertStatus(b, "WAITING_CONFIRMATION");
            Files.createFile(provider.resolve("channel-timeout"));
            var postedFlag = provider.resolve("channel-posted-before-timeout");
            if (postedBeforeTimeout) Files.createFile(postedFlag);
            var unknown = commandAs(44, scheme + "-c", "click", decision("PUBLISH", c));
            Files.deleteIfExists(postedFlag);
            Files.delete(provider.resolve("channel-timeout"));
            assertStatus(unknown, "OUTCOME_UNKNOWN");
            var evidence = evidence();
            String cPostId = "offline-post-" + evidence.path("sends").asInt();
            assertThat(evidence.path("posts").has(cPostId)).isEqualTo(postedBeforeTimeout);
            String source = storedCommand(scheme + "-b", "prepare").outbound().path("messageId").asText();
            return new ThreeTargets(scheme, a, posted, b, source, c, unknown, cPostId);
        }

        private void checkThreeTargets(ThreeTargets triad, boolean published) throws Exception {
            String scheme = triad.scheme();
            var before = evidence();
            var ref = prepare(scheme).path("approvedDraft").deepCopy();
            ((ObjectNode) ref).put("revision", 2).put("contentHash", "d".repeat(64));
            var next = prepare(scheme);
            next.set("approvedDraft", ref);
            var follow = next.deepCopy().put("followUpTaskId", triad.source());
            var old = commandAs(43, scheme + "-b", "old-click", decision("PUBLISH", triad.b()));
            assertThat(old.path("failureCode").asText()).isEqualTo("PLAN_VERSION_CONFLICT");
            assertStatus(command(scheme + "-other-owner", "prepare", follow), "FAILED");
            var b = commandAs(43, scheme + "-new-b", "prepare", follow);
            assertStatus(b, "WAITING_CONFIRMATION");
            assertThat(b.at("/plan/target")).isEqualTo(triad.b().at("/plan/target"));
            assertThat(b.at("/plan/approvedDraft/draft/assetRefs/0/version").longValue()).isEqualTo(4L);
            var c = commandAs(44, scheme + "-blocked-c", "prepare", next);
            var held = commandAs(44, scheme + "-blocked-c", "click", decision("PUBLISH", c));
            assertThat(held.path("failureCode").asText()).isEqualTo("PUBLICATION_TARGET_NEEDS_REVIEW");
            var a = command(scheme + "-blocked-a", "prepare", next);
            assertThat(command(scheme + "-blocked-a", "click", decision("PUBLISH", a)).path("failureCode").asText())
                    .isEqualTo("PUBLICATION_TARGET_ALREADY_SENT");
            assertThat(evidence().path("sendsByTarget")).isEqualTo(before.path("sendsByTarget"));
            var bClick = decision("PUBLISH", b);
            var delivered = commandAs(43, scheme + "-new-b", "click", bClick);
            assertStatus(delivered, "SUCCEEDED");
            assertThat(commandAs(43, scheme + "-new-b", "click", bClick)).isEqualTo(delivered);

            var originalC = triad.unknown().path("receipt");
            String cAttempt = originalC.path("attemptId").asText();
            var review = json.createObjectNode().put("attemptId", cAttempt)
                    .put("expectedAttemptVersion", originalC.path("attemptVersion").longValue())
                    .put("reason", "Checked the original channel fixture and its frozen image");
            if (published) {
                review.put("type", "MARK_PUBLISHED").put("externalPublishId", triad.cPostId());
                assertStatus(commandAs(44, scheme + "-review", "mark", review), "PUBLISHED_VERIFIED");
                var afterReview = commandAs(44, scheme + "-verified-c", "prepare", next);
                assertThat(commandAs(44, scheme + "-verified-c", "click", decision("PUBLISH", afterReview))
                        .path("failureCode").asText()).isEqualTo("PUBLICATION_TARGET_ALREADY_SENT");
            } else {
                review.put("type", "MARK_NOT_PUBLISHED");
                var corrected = commandAs(44, scheme + "-review", "mark", review);
                assertStatus(corrected, "NOT_PUBLISHED");
                var resend = json.createObjectNode().put("type", "PREPARE_RESEND")
                        .put("correctionId", corrected.at("/correction/correctionId").asText());
                resend.set("approvedDraft", ref);
                var fresh = commandAs(44, scheme + "-new-c", "prepare", resend);
                assertStatus(fresh, "WAITING_CONFIRMATION");
                assertThat(fresh.at("/plan/target")).isEqualTo(triad.c().at("/plan/target"));
                var click = decision("REPUBLISH", fresh);
                var result = commandAs(44, scheme + "-new-c", "click", click);
                assertStatus(result, "SUCCEEDED");
                assertThat(result.at("/receipt/previousAttemptId").asText()).isEqualTo(cAttempt);
                assertThat(commandAs(44, scheme + "-new-c", "click", click)).isEqualTo(result);
            }
            var after = evidence();
            assertThat(sendCount(after, 7)).isEqualTo(sendCount(before, 7));
            assertThat(sendCount(after, 8)).isEqualTo(sendCount(before, 8) + 1);
            assertThat(sendCount(after, 9)).isEqualTo(sendCount(before, 9) + (published ? 0 : 1));
            String aAttempt = triad.posted().at("/receipt/attemptId").asText();
            assertThat(noticeRecipients(before, scheme)).containsExactly(42L);
            if (published) assertThat(noticeRecipients(after, scheme)).containsExactlyInAnyOrder(42L, 44L);
            else assertThat(noticeRecipients(after, scheme)).containsExactly(42L);
            assertThat(after.path("imageNotices").findValuesAsText("attemptId")).contains(aAttempt);
            assertThat(after.path("imageNotices").findValuesAsText("attemptId").contains(cAttempt)).isEqualTo(published);
            assertThat(attempt(after, aAttempt)).isEqualTo(attempt(before, aAttempt));
            assertThat(attempt(after, cAttempt)).isEqualTo(attempt(before, cAttempt));
            String originalPost = triad.posted().at("/receipt/externalPublishId").asText();
            assertThat(after.path("posts").path(originalPost)).isEqualTo(triad.a().at("/plan/approvedDraft/draft"));
            assertThat(after.path("posts").path(triad.cPostId())).isEqualTo(before.path("posts").path(triad.cPostId()));
            if (published) assertThat(after.path("posts").path(triad.cPostId())).isEqualTo(triad.c().at("/plan/approvedDraft/draft"));
            assertThat(command(scheme + "-a", "click", decision("PUBLISH", triad.a()))).isEqualTo(triad.posted());
            assertThat(commandAs(44, scheme + "-c", "click", decision("PUBLISH", triad.c()))).isEqualTo(triad.unknown());
        }

        private JsonNode commandAs(long actor, String run, String request, ObjectNode input) throws Exception {
            String id = Long.toString(actor);
            var issuer = new LocalDraftBoundAuthorization(authority, id, SESSION, PERMISSIONS,
                    Files.isRegularFile(provider.getParent().resolve("native-login-image-upgrade"))
                            ? Map.of(AuthzContract.DEPARTMENT_IDENTITY, DEPARTMENT, AuthzContract.COMPANY_IDENTITY, 11L)
                            : Map.of(AuthzContract.DEPARTMENT_IDENTITY, DEPARTMENT));
            var action = SupervisedPublicationCoordinator.Action.valueOf(input.path("type").asText());
            String hash = AgentExecutionBindingCoordinator.publicationExecutionHash(hashes, id, DEPARTMENT, run, SESSION, request, input);
            try (var ignored = issuer.open(run, request, hash, List.of(action.operation()))) {
                return lane.command(id, DEPARTMENT, run, SESSION, request, input);
            }
        }

        private static List<Long> noticeRecipients(JsonNode evidence, String scheme) {
            var recipients = new java.util.ArrayList<Long>();
            for (var row : evidence.path("imageNotices")) {
                if (scheme.equals(row.path("contentId").asText())) recipients.add(row.path("recipient").asLong());
            }
            return recipients;
        }

        private static int sendCount(JsonNode evidence, long account) {
            return evidence.path("sendsByTarget").path(Long.toString(account)).asInt();
        }

        private record ThreeTargets(String scheme, JsonNode a, JsonNode posted, JsonNode b, String source,
                                    JsonNode c, JsonNode unknown, String cPostId) { }

        private static JsonNode attempt(JsonNode evidence, String id) {
            for (var row : evidence.path("attempts")) if (id.equals(row.path("attemptId").asText())) return row;
            throw new AssertionError("Expected exact fixture attempt");
        }

        private void assertAttempt(JsonNode attempt, JsonNode view, SupervisedPublicationStore.Command command,
                                   String run, String status) {
            assertThat(attempt.path("runId").asText()).isEqualTo(run);
            assertThat(attempt.path("messageId")).isEqualTo(command.outbound().path("messageId"));
            assertThat(attempt.path("snapshotHash")).isEqualTo(view.at("/plan/ref/snapshotHash"));
            assertThat(attempt.path("imageId")).isEqualTo(view.at("/plan/approvedDraft/draft/assetRefs/0/assetId"));
            assertThat(attempt.path("imageVersion")).isEqualTo(view.at("/plan/approvedDraft/draft/assetRefs/0/version"));
            String expectedRight = run.equals(RUN) ? "70fef8ca-db9f-453e-a478-9309da43b7af" : "70fef8ca-db9f-453e-a478-9309da43b7aa";
            assertThat(attempt.path("rightId").asText()).isEqualTo(expectedRight);
            assertThat(attempt.path("actorId").asLong()).isEqualTo(42);
            assertThat(attempt.path("departmentId").asLong()).isEqualTo(DEPARTMENT);
            assertThat(attempt.path("accountId").asLong()).isEqualTo(7);
            assertThat(attempt.path("bindingVersion").asLong()).isEqualTo(2);
            assertThat(attempt.path("draftRevision").asLong()).isEqualTo(1);
            assertThat(attempt.path("attemptVersion").asLong()).isEqualTo(3);
            assertStatus(attempt, status);
        }

        private void assertReceipt(JsonNode result, JsonNode attempt, JsonNode view) {
            assertThat(result.at("/receipt/plan")).isEqualTo(view.at("/plan/ref"));
            for (String field : List.of("attemptId", "receiptId", "attemptVersion", "status", "recordedAt")) {
                assertThat(result.path("receipt").path(field)).as("durable %s", field).isEqualTo(attempt.path(field));
            }
            if (!attempt.path("externalId").isNull()) {
                assertThat(result.at("/receipt/externalPublishId")).isEqualTo(attempt.path("externalId"));
            }
        }

        private static void assertStatus(JsonNode result, String status) {
            assertThat(result.path("status").asText()).as("status of %s", result).isEqualTo(status);
        }

        private static void assertCounts(JsonNode result, int tasks, int receipts, int logins, int qrs, int sends) {
            assertThat(result.path("verifiedTasks").asInt(-1)).as("signed SDK tasks").isEqualTo(tasks);
            assertThat(result.path("receipts").asInt(-1)).as("Marketing command receipts").isEqualTo(receipts);
            assertThat(result.path("loginChecks").asInt(-1)).as("channel login checks").isEqualTo(logins);
            assertThat(result.path("qrRequests").asInt(-1)).as("channel QR requests").isEqualTo(qrs);
            assertThat(result.path("sends").asInt(-1)).as("channel sends").isEqualTo(sends);
        }

        private JsonNode evidence() throws Exception {
            return json.readTree(Files.readString(provider.resolve("evidence.json")));
        }

        private SupervisedPublicationCoordinator coordinator(Clock clock) {
            return new SupervisedPublicationCoordinator(new SupervisedPublicationStore(jdbc, json, manager), hashes, json, transport, clock);
        }

        private SupervisedPublicationStore.Command storedCommand(String run, String request) {
            return new SupervisedPublicationStore(jdbc, json, manager).command(run, request);
        }

        private LocalDraftBoundAuthorization signedDepartment(long department) {
            return new LocalDraftBoundAuthorization(authority, ACTOR, SESSION, PERMISSIONS,
                    Map.of(AuthzContract.DEPARTMENT_IDENTITY, department, AuthzContract.COMPANY_IDENTITY, 11L));
        }

        private JsonNode read(String run) throws Exception {
            try (var ignored = authorization.open(run, "read", CONTENT_HASH, List.of(PUBLICATION_READ))) {
                return lane.get(ACTOR, DEPARTMENT, run);
            }
        }

        private JsonNode command(String run, String request, ObjectNode input) throws Exception {
            return command(authorization, DEPARTMENT, run, request, input);
        }

        private JsonNode command(LocalDraftBoundAuthorization issuer, long department, String run,
                                 String request, ObjectNode input) throws Exception {
            var action = SupervisedPublicationCoordinator.Action.valueOf(input.path("type").asText());
            String hash = AgentExecutionBindingCoordinator.publicationExecutionHash(hashes, ACTOR, department, run, SESSION, request, input);
            try (var ignored = issuer.open(run, request, hash, List.of(action.operation()))) {
                return lane.command(ACTOR, department, run, SESSION, request, input);
            }
        }

        private ObjectNode prepare() {
            return prepare("mwd-publication");
        }

        private ObjectNode prepare(String contentId) {
            var input = json.createObjectNode().put("type", "PREPARE").put("platform", "XIAOHONGSHU");
            input.putObject("approvedDraft").put("contentId", contentId).put("revision", 1).put("contentHash", CONTENT_HASH);
            return input;
        }

        private ObjectNode decision(String type, JsonNode view) {
            var input = json.createObjectNode().put("type", type).put("approvalId", view.at("/approval/approvalId").textValue());
            input.set("subject", view.at("/approval/subject"));
            return input;
        }
    }
}
