package com.bkanent.marketing.campaign;

import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzIngressFilter;
import com.bkanent.common.authz.AuthzRestExceptionHandler;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.marketing.controller.PublicationLossController;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static com.bkanent.marketing.campaign.PublicationOnSiteDisplay.Mode.*;
import static com.bkanent.marketing.campaign.PublicationOnSiteDisplay.*;
import static com.bkanent.marketing.campaign.PublicationRightsDispositionLedger.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PublicationOnSiteDisplayTest {
    private static final long ACCOUNT = 41;
    private static final long EXTERNAL_ACCOUNT = 42;
    private static final long OTHER_SITE = 43;
    private static final String EXTERNAL = "XIAOHONGSHU";
    private static final String TARGET = "Platform_Post-1";
    private static final String IMAGE = "1e37040e-2e72-4f22-b117-00bc1580dc88";
    private static final String OTHER_IMAGE = "ecbd0f66-407c-47f1-9a74-f49a61daba1f";
    private static final String SNAPSHOT = "a".repeat(64);
    private static final String CONTENT = "b".repeat(64);
    private static final String HASH = "c".repeat(64);
    private static final String PURPOSE = "SALES_PROMOTION";
    private static final Instant PUBLISHED = Instant.parse("2026-10-30T09:01:02.123456Z");
    private static final Instant LOST = PUBLISHED.plusSeconds(60);
    private static final Instant DUE = LOST.plus(Duration.ofDays(3));

    private static final boolean LOOPBACK_MYSQL = Boolean.getBoolean("isolatedSiteRaceMysql");
    private EmbeddedDatabase database;
    private JdbcTemplate jdbc;
    private TransactionTemplate transaction;
    private PublicationRightsDispositionLedger ledger;
    private DepartmentPublicationDeliveryLedger delivery;
    private PublicationOnSiteDisplay display;

    @BeforeEach
    void setUp() {
        if (LOOPBACK_MYSQL) {
            int port = Integer.parseInt(System.getenv("BK_HANDOFF_MATERIAL_TEST_PORT"));
            assertThat(port).isBetween(1025, 65535);
            var source = new org.springframework.jdbc.datasource.DriverManagerDataSource("jdbc:mysql://127.0.0.1:"
                    + port + "/bk_marketing?connectTimeout=5000&socketTimeout=10000&sslMode=DISABLED"
                    + "&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true",
                    "bk_handoff_material_probe", java.util.Objects.requireNonNull(System.getenv("BK_HANDOFF_MATERIAL_TEST_SECRET")));
            jdbc = new JdbcTemplate(source);
            assertThat(jdbc.queryForObject("SELECT VERSION()", String.class)).startsWith("8.4.");
            assertThat(jdbc.queryForObject("SELECT nonce FROM bk_handoff_material_probe_marker", String.class))
                    .isEqualTo(java.util.Objects.requireNonNull(System.getenv("BK_HANDOFF_MATERIAL_TEST_MARKER")));
            transaction = new TransactionTemplate(new JdbcTransactionManager(source));
            if ("1".equals(System.getenv("BK_V1_COLD_AUTH_READ"))) {
                ledger = new PublicationRightsDispositionLedger(jdbc);
                return;
            }
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_campaign_account", Integer.class)).isZero();
            initializeScenario();
            return;
        }
        if (Boolean.getBoolean("isolatedSiteMysql")) {
            String host = System.getenv("BK_SITE_PROBE_HOST");
            String secret = System.getenv("BK_SITE_PROBE_SECRET");
            assertThat(host).matches("(?:10[.]|172[.](?:1[6-9]|2[0-9]|3[01])[.]|192[.]168[.])[0-9.]+");
            assertThat(secret != null && secret.matches("[a-f0-9]{64}")).isTrue();
            var source = new org.springframework.jdbc.datasource.DriverManagerDataSource("jdbc:mysql://" + host
                    + ":3306/bk_initcheck_site?connectTimeout=5000&socketTimeout=5000&sslMode=DISABLED"
                    + "&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true",
                    "bk_initcheck_site_probe", secret);
            jdbc = new JdbcTemplate(source);
            assertThat(jdbc.queryForObject("SELECT VERSION()", String.class)).startsWith("8.4.");
            assertThat(jdbc.queryForObject("SELECT DATABASE()", String.class)).isEqualTo("bk_initcheck_site");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_campaign_account", Integer.class)).isZero();
            transaction = new TransactionTemplate(new JdbcTransactionManager(source));
            initializeScenario();
            return;
        }
        database = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2)
                .addScript("classpath:campaign/department-publication-authority-fixture.sql").build();
        jdbc = new JdbcTemplate(database);
        jdbc.execute("SET MODE MySQL");
        for (String suffix : List.of("delivery", "review", "disposition", "on_site_display", "on_site_display")) {
            Path path = Path.of("sql/migrations/20261204_marketing_publication_" + suffix + ".sql");
            if (!Files.isRegularFile(path)) path = Path.of("..").resolve(path);
            new ResourceDatabasePopulator(new FileSystemResource(path)).execute(database);
        }
        transaction = new TransactionTemplate(new JdbcTransactionManager(database));
        initializeScenario();
    }

    private void initializeScenario() {
        ledger = new PublicationRightsDispositionLedger(jdbc);
        delivery = new DepartmentPublicationDeliveryLedger(jdbc);
        display = new PublicationOnSiteDisplay(jdbc, delivery);
        account(ACCOUNT, ON_SITE);
        account(EXTERNAL_ACCOUNT, EXTERNAL);
        account(OTHER_SITE, ON_SITE);
    }

    @AfterEach
    void tearDown() {
        if (database != null) database.shutdown();
    }

    @Test
    void onlyTheOptInLocalWorkerCanDiscoverTheAdapter() {
        var context = new ApplicationContextRunner().withUserConfiguration(PublicationOnSiteDisplay.class)
                .withBean(JdbcTemplate.class, () -> jdbc)
                .withBean(DepartmentPublicationDeliveryLedger.class, () -> delivery);
        context.run(ctx -> assertThat(ctx).doesNotHaveBean(OnSiteDisplay.class));
        context.withPropertyValues("marketing.publication-loss.worker-enabled=true")
                .run(ctx -> assertThat(ctx).hasSingleBean(OnSiteDisplay.class));
    }

    @Test
    void dueImageLossHidesOnlyTheExactImageOnItsTargetAndKeepsFrozenFacts() {
        var old = success(ACCOUNT, ON_SITE, TARGET, PUBLISHED, 1, 7, IMAGE, OTHER_IMAGE);
        var siblingTarget = success(ACCOUNT, ON_SITE, "another-post", PUBLISHED, 3, 7, IMAGE);
        var sameTargetOtherAccount = success(OTHER_SITE, ON_SITE, TARGET, PUBLISHED, 1, 7, IMAGE);
        var first = register(old, IMAGE_ROWS);
        register(siblingTarget, IMAGE_ROWS);
        register(sameTargetOtherAccount, IMAGE_ROWS);
        var lostImage = use(old, IMAGE);
        var goodImage = use(old, OTHER_IMAGE);
        revoke(lostImage);
        var loss = track(old, IMAGE);

        assertThat(tx(() -> ledger.disposeDue(loss.lossId(), LOST.minusNanos(1000), display))).isEmpty();
        assertThat(visible(ACCOUNT, TARGET)).containsExactlyInAnyOrder(IMAGE, OTHER_IMAGE);
        var disposed = tx(() -> ledger.disposeDue(loss.lossId(), LOST, display)).orElseThrow();
        assertThat(disposed.status()).isEqualTo(Status.IMAGE_REMOVED);
        var current = display.readCurrent(ACCOUNT, TARGET).orElseThrow();
        assertThat(current.revision().number()).isEqualTo(first.number() + 1);
        assertThat(current.revision().token()).isEqualTo(disposed.dispositionEvidence());
        assertThat(current.images()).containsExactly(new VisibleImage(OTHER_IMAGE, 7, HASH));
        assertThat(visible(ACCOUNT, siblingTarget.targetId())).containsExactly(IMAGE);
        assertThat(visible(OTHER_SITE, TARGET)).containsExactly(IMAGE);
        assertThat(use(old, IMAGE)).isEqualTo(lostImage);
        assertThat(use(old, OTHER_IMAGE)).isEqualTo(goodImage);
        assertThat(tx(() -> ledger.disposeDue(loss.lossId(), DUE, display))).isEmpty();
        assertThat(tx(() -> display.inspect(lostImage)))
                .isEqualTo(new DisplayObservation(DisplayState.ALREADY_ABSENT, null, disposed.dispositionEvidence()));
        assertThat(tx(() -> display.register(old, Optional.empty()))).contains(current.revision());
        assertThat(visible(ACCOUNT, TARGET)).containsExactly(OTHER_IMAGE);
    }

    @Test
    void signedLossDetailAndDueWorkerReconcileTheSameDisplayAndReceipt() throws Exception {
        if (database != null) PublicationRightsDispositionLedgerTest.installH2LossScanSchema(database);
        var original = success(ACCOUNT, ON_SITE, TARGET, PUBLISHED, 1, 7, IMAGE, OTHER_IMAGE);
        var other = success(OTHER_SITE, ON_SITE, TARGET, PUBLISHED, 1, 7, IMAGE);
        var noRegistration = success(ACCOUNT, ON_SITE, "unregistered-display", PUBLISHED, 2, 7, IMAGE);
        register(original, IMAGE_ROWS);
        register(other, IMAGE_ROWS);
        var originalUse = use(original, IMAGE);
        var siblingUse = use(original, OTHER_IMAGE);
        revoke(originalUse);
        revoke(use(noRegistration, IMAGE));
        var loss = track(original, IMAGE);
        var unconfirmed = track(noRegistration, IMAGE);
        jdbc.update("""
                INSERT INTO marketing_department_channel_grant(account_id,actor_user_id,operation,binding_version,active,assigned_by)
                VALUES (?,17,'PUBLISH',1,1,1),(?,18,'PUBLISH',1,1,1)
                """, ACCOUNT, ACCOUNT);

        var beans = new StaticListableBeanFactory();
        beans.addBean("registeredDisplay", display);
        var proxy = new ProxyFactory(ledger);
        proxy.setProxyTargetClass(true);
        proxy.addAdvice(new TransactionInterceptor(new JdbcTransactionManager(jdbc.getDataSource()),
                new AnnotationTransactionAttributeSource()));
        var lossWorker = new PublicationLossWorker(new PublicationLossScanStore(jdbc), new PublicationRightsReviewLedger(jdbc),
                (PublicationRightsDispositionLedger) proxy.getProxy(),
                beans.getBeanProvider(PublicationLossNoticeSender.class), beans.getBeanProvider(OnSiteDisplay.class),
                beans.getBeanProvider(PublicationLossWorker.ConfirmedFollowUp.class), jdbc);
        var json = new ObjectMapper();
        var query = new PublicationLossQuery(ledger, new DepartmentPublicationAuthority(jdbc, json),
                beans.getBeanProvider(PublicationLossWorker.ConfirmedFollowUp.class));
        var keys = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var filter = new AuthzIngressFilter("/marketing", "marketing-content-service", AuthzContract.MAX_BODY_BYTES,
                java.util.Map.of("fixture-auth", ServiceIdentityCrypto.encodePublicKey(keys.getPublic())));
        var mvc = MockMvcBuilders.standaloneSetup(new PublicationLossController(query))
                .setControllerAdvice(new AuthzRestExceptionHandler()).addFilters(filter).build();
        var path = "/marketing/publication/losses/" + loss.lossId();
        var http = org.springframework.test.web.servlet.result.MockMvcResultMatchers.status();
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path)).andExpect(http.isUnauthorized());
        mvc.perform(PublicationRightsDispositionLedgerTest.signedRead(path, 18, 8, keys)).andExpect(http.isNotFound());

        // 处置时间由领域时钟决定；HTTP 仍走现时签名，不移动凭据时钟。
        assertThat(loss.deadline()).isEqualTo(LOST.plusSeconds(72 * 3600));
        lossWorker.scanDue(LOST.minusNanos(1000));
        var before = readSignedLoss(mvc, json, keys, loss.lossId());
        assertThat(before.path("status").asText()).isEqualTo("PENDING");
        assertThat(before.path("receiptId").asText()).isEqualTo(original.receiptId());
        assertThat(visible(ACCOUNT, TARGET)).containsExactlyInAnyOrder(IMAGE, OTHER_IMAGE);

        lossWorker.scanDue(LOST);
        var after = readSignedLoss(mvc, json, keys, loss.lossId());
        assertThat(after.path("status").asText()).isEqualTo("IMAGE_REMOVED");
        assertThat(after.path("evidence").asText()).isEqualTo(display.readRevision(ACCOUNT, TARGET).orElseThrow().token());
        for (String key : List.of("lossId", "receiptId", "attemptId", "planId", "imageUuid", "lostAt", "deadline")) {
            assertThat(after.path(key)).isEqualTo(before.path(key));
        }
        assertThat(readSignedLoss(mvc, json, keys, unconfirmed.lossId()).path("status").asText()).isEqualTo("PENDING");
        assertThat(display.readCurrent(ACCOUNT, noRegistration.targetId())).isEmpty();
        assertThat(visible(ACCOUNT, TARGET)).containsExactly(OTHER_IMAGE);
        assertThat(visible(OTHER_SITE, TARGET)).containsExactly(IMAGE);
        assertThat(use(original, IMAGE)).isEqualTo(originalUse);
        assertThat(use(original, OTHER_IMAGE)).isEqualTo(siblingUse);
        // 新许可用于后续另行申请，不得复活已撤图片或改写原回执。
        right(ACCOUNT, originalUse.contentRevision(), IMAGE, originalUse.imageVersion(), LOST.plusSeconds(1));
        lossWorker.scanDue(DUE.plusSeconds(1));
        assertThat(visible(ACCOUNT, TARGET)).containsExactly(OTHER_IMAGE);
        assertThat(readSignedLoss(mvc, json, keys, loss.lossId())).isEqualTo(after);
        var historyExport = System.getenv("BK_V1_ORIGINAL_HISTORICAL_JSON");
        if (LOOPBACK_MYSQL && historyExport != null) {
            // 记录迁移前签名详情的完整数据形状，与冷启后的只读数据比较。
            Files.writeString(Path.of(historyExport), json.createArrayNode()
                    .add(after).add(readSignedLoss(mvc, json, keys, unconfirmed.lossId())).toString(),
                    java.nio.file.StandardOpenOption.CREATE_NEW);
        }
        var export = System.getProperty("packagedSiteLossFixtureDir", "");
        if (!export.isBlank()) {
            var dir = Path.of(export);
            org.junit.jupiter.api.Assertions.assertTrue(database != null && dir.isAbsolute() && Files.isDirectory(dir));
            // 只导出刚创建的合成场景，映射到专用网关演习的两名同门店账号。
            jdbc.update("UPDATE marketing_department_channel SET department_id=81 WHERE department_id=8");
            jdbc.update("UPDATE marketing_publication_delivery_attempt SET actor_user_id=103,department_id=81 WHERE actor_user_id=17");
            jdbc.update("UPDATE marketing_department_channel_grant SET actor_user_id=103 WHERE actor_user_id=17");
            jdbc.update("UPDATE marketing_department_channel_grant SET actor_user_id=105 WHERE actor_user_id=18");
            Files.writeString(dir.resolve("fixture.sql"), String.join("\n", jdbc.queryForList("SCRIPT", String.class)),
                    java.nio.file.StandardOpenOption.CREATE_NEW);
            var target = json.createObjectNode().put("accountId", ACCOUNT)
                    .put("removed", loss.lossId()).put("pending", unconfirmed.lossId())
                    .put("removedReceipt", original.receiptId()).put("pendingReceipt", noRegistration.receiptId())
                    .put("deadline", loss.deadline().toString());
            Files.writeString(dir.resolve("target.json"), target.toString(), java.nio.file.StandardOpenOption.CREATE_NEW);
        }
        if (LOOPBACK_MYSQL) System.out.println("MARKETING_SITE_SIGNED_LOSS_DISPOSITION_MYSQL_OK");
    }

    @Test
    void externalNoticeCompletionKeepsOriginalPublishAndDoesNotClaimDown() throws Exception {
        if (database != null) {
            var path = Path.of("sql/migrations/20261216_marketing_external_loss_notice_completion.sql");
            if (!Files.isRegularFile(path)) path = Path.of("..").resolve(path);
            for (var statement : Files.readString(path).split(";")) {
                if (statement.contains("ALTER TABLE")) jdbc.execute(statement);
            }
        }
        var original = success(EXTERNAL_ACCOUNT, EXTERNAL, TARGET, PUBLISHED, 1, 7, IMAGE);
        var unverified = success(EXTERNAL_ACCOUNT, EXTERNAL, "unverified", PUBLISHED, 2, 7, IMAGE);
        jdbc.update("UPDATE marketing_publication_delivery_attempt SET external_id=NULL WHERE attempt_id=?", unverified.attemptId());
        var covered = success(EXTERNAL_ACCOUNT, EXTERNAL, "covered", PUBLISHED, 3, 7, IMAGE);
        var use = use(original, IMAGE);
        revoke(use);
        revoke(use(unverified, IMAGE));
        var coveredUse = use(covered, IMAGE);
        revoke(coveredUse);
        right(EXTERNAL_ACCOUNT, coveredUse.contentRevision(), IMAGE, 7, LOST.minusSeconds(1));
        var loss = track(original, IMAGE);
        var pending = track(unverified, IMAGE);
        assertThat(tx(() -> ledger.trackFromHistory(covered.attemptId(), IMAGE, LOST))).isEmpty();
        jdbc.update("""
                INSERT INTO marketing_department_channel_grant(account_id,actor_user_id,operation,binding_version,active,assigned_by)
                VALUES (?,17,'PUBLISH',1,1,1),(?,18,'PUBLISH',1,1,1)
                """, EXTERNAL_ACCOUNT, EXTERNAL_ACCOUNT);

        assertThat(tx(() -> ledger.completeExternalNotice(loss, 18, 73, "PUBLISH", LOST))).isEmpty();
        assertThat(tx(() -> ledger.completeExternalNotice(loss, 17, 0, "PUBLISH", LOST))).isEmpty();
        assertThat(tx(() -> ledger.completeExternalNotice(pending, 17, 73, "PUBLISH", LOST))).isEmpty();
        jdbc.update("UPDATE marketing_department_channel_grant SET active=0 WHERE account_id=? AND actor_user_id=17", EXTERNAL_ACCOUNT);
        assertThat(tx(() -> ledger.completeExternalNotice(loss, 17, 73, "PUBLISH", LOST))).isEmpty();
        jdbc.update("UPDATE marketing_department_channel_grant SET active=1 WHERE account_id=? AND actor_user_id=17", EXTERNAL_ACCOUNT);
        var completion = tx(() -> ledger.completeExternalNotice(loss, 17, 73, "PUBLISH", LOST)).orElseThrow();
        assertThat(completion.status()).isEqualTo(Status.NOTICE_COMPLETED);
        assertThat(completion.dispositionEvidence()).isEqualTo("station:73");
        assertThat(completion.disposedAt()).isBefore(completion.deadline());
        assertThat(use(original, IMAGE)).isEqualTo(use);
        assertThat(tx(() -> ledger.completeExternalNotice(loss, 17, 74, "PUBLISH", LOST))).isEmpty();
        assertThat(ledger.find(loss.lossId())).contains(completion);
        assertThat(ledger.find(pending.lossId()).orElseThrow().status()).isEqualTo(Status.MANUAL_REQUIRED);
        assertThat(display.readCurrent(EXTERNAL_ACCOUNT, TARGET)).isEmpty();
        if (LOOPBACK_MYSQL) System.out.println("MARKETING_EXTERNAL_NOTICE_COMPLETION_MYSQL_OK");
    }

    @Test
    void existingV1ReceiptIsReadOnlyAfterV2Migration() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(LOOPBACK_MYSQL && "1".equals(System.getenv("BK_V1_COLD_AUTH_READ")));
        var json = new ObjectMapper();
        var originals = json.readTree(Files.readString(Path.of(System.getenv("BK_V1_ORIGINAL_HISTORICAL_JSON"))));
        assertThat(originals.size()).isEqualTo(2);
        var beans = new StaticListableBeanFactory();
        var query = new PublicationLossQuery(ledger, new DepartmentPublicationAuthority(jdbc, json),
                beans.getBeanProvider(PublicationLossWorker.ConfirmedFollowUp.class));
        var keys = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var filter = new AuthzIngressFilter("/marketing", "marketing-content-service", AuthzContract.MAX_BODY_BYTES,
                java.util.Map.of("fixture-auth", ServiceIdentityCrypto.encodePublicKey(keys.getPublic())));
        var mvc = MockMvcBuilders.standaloneSetup(new PublicationLossController(query))
                .setControllerAdvice(new AuthzRestExceptionHandler()).addFilters(filter).build();
        for (var original : originals) {
            String id = original.path("lossId").asText();
            assertThat(readSignedLoss(mvc, json, keys, id).toString()).isEqualTo(original.toString());
            mvc.perform(PublicationRightsDispositionLedgerTest.signedRead(
                    "/marketing/publication/losses/" + id, 18, 8, keys))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isNotFound());
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_right", Integer.class)).isPositive();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_work_grant", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_v2_publication_application", Integer.class)).isZero();
        System.out.println("V1_HISTORY_SIGNED_COLD_NO_V2_CREDENTIAL_OK");
    }

    private JsonNode readSignedLoss(MockMvc mvc, ObjectMapper json, java.security.KeyPair keys, String id) throws Exception {
        var result = mvc.perform(PublicationRightsDispositionLedgerTest.signedRead(
                        "/marketing/publication/losses/" + id, 17, 8, keys))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header().string("Cache-Control", "no-store"))
                .andReturn().getResponse();
        return json.readTree(result.getContentAsString()).path("data");
    }

    /** Uses the same production readers and disposition ledger on H2 or the isolated MySQL runner. */
    @Test
    void displayReadAndDeadlineKeepExactChannelAndIndependentCoverage() {
        var original = success(ACCOUNT, ON_SITE, TARGET, PUBLISHED, 1, 7, IMAGE, OTHER_IMAGE);
        var sibling = success(OTHER_SITE, ON_SITE, TARGET, PUBLISHED, 1, 7, IMAGE);
        var originalFence = register(original, IMAGE_ROWS);
        register(sibling, IMAGE_ROWS);
        var lost = use(original, IMAGE);
        var covered = use(original, OTHER_IMAGE);
        assertThat(visible(ACCOUNT, TARGET)).containsExactlyInAnyOrder(IMAGE, OTHER_IMAGE);

        jdbc.update("UPDATE marketing_campaign_account SET external_account_ref=? WHERE id=?", "ACCOUNT-" + ACCOUNT, ACCOUNT);
        // Assert the database really sees the alias as equal before checking the application's exact comparison.
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_campaign_account WHERE id=? AND external_account_ref=?",
                Integer.class, ACCOUNT, "account-" + ACCOUNT)).isOne();
        assertThat(display.readCurrent(ACCOUNT, TARGET)).isEmpty();
        assertThat(display.readRevision(ACCOUNT, TARGET)).contains(originalFence);
        jdbc.update("UPDATE marketing_campaign_account SET external_account_ref=? WHERE id=?", "account-" + ACCOUNT, ACCOUNT);

        right(ACCOUNT, covered.contentRevision(), OTHER_IMAGE, covered.imageVersion(), LOST.minusSeconds(1));
        revoke(covered);
        revoke(lost);
        assertThat(tx(() -> ledger.trackFromHistory(original.attemptId(), OTHER_IMAGE, LOST))).isEmpty();
        var loss = track(original, IMAGE);
        assertThat(loss.deadline()).isEqualTo(DUE);
        assertThat(tx(() -> ledger.disposeDue(loss.lossId(), LOST.minusNanos(1000), display))).isEmpty();
        assertThat(visible(ACCOUNT, TARGET)).containsExactlyInAnyOrder(IMAGE, OTHER_IMAGE);
        var disposed = tx(() -> ledger.disposeDue(loss.lossId(), LOST, display)).orElseThrow();
        assertThat(disposed.status()).isEqualTo(Status.IMAGE_REMOVED);
        assertThat(visible(ACCOUNT, TARGET)).containsExactly(OTHER_IMAGE);
        assertThat(visible(OTHER_SITE, TARGET)).containsExactly(IMAGE);
        assertThat(use(original, IMAGE)).isEqualTo(lost);
        assertThat(use(original, OTHER_IMAGE)).isEqualTo(covered);
        assertThat(tx(() -> ledger.disposeDue(loss.lossId(), DUE, display))).isEmpty();
        if (Boolean.getBoolean("isolatedSiteMysql")) {
            System.out.println("Verified MySQL 8.4 on-site exact binding, deadline, independent coverage and frozen receipts.");
        }
    }

    @Test
    void indivisibleVersionIsRetainedAndASecondLossHasPositiveAbsenceProof() {
        var old = success(ACCOUNT, ON_SITE, TARGET, PUBLISHED, 1, 7, IMAGE, OTHER_IMAGE);
        register(old, INDIVISIBLE_VERSION);
        revoke(use(old, IMAGE));
        revoke(use(old, OTHER_IMAGE));
        var one = track(old, IMAGE);
        var two = track(old, OTHER_IMAGE);

        var hidden = tx(() -> ledger.disposeDue(one.lossId(), DUE, display)).orElseThrow();
        assertThat(hidden.status()).isEqualTo(Status.VERSION_RETAINED_HIDDEN);
        assertThat(display.readCurrent(ACCOUNT, TARGET)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT hidden_reason FROM marketing_publication_site_version WHERE attempt_id=?",
                String.class, old.attemptId())).isEqualTo("RIGHTS_LOSS");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_site_image WHERE attempt_id=? AND hidden_at IS NULL",
                Integer.class, old.attemptId())).isEqualTo(2);
        assertThat(tx(() -> display.register(old, Optional.empty()))).isEmpty();
        var second = tx(() -> ledger.disposeDue(two.lossId(), DUE, display)).orElseThrow();
        assertThat(second.status()).isEqualTo(Status.ALREADY_ABSENT);
        assertThat(second.dispositionEvidence()).isEqualTo(hidden.dispositionEvidence());
        assertThat(use(old, IMAGE).receiptId()).isEqualTo(old.receiptId());
        var replacement = success(ACCOUNT, ON_SITE, TARGET, LOST.plusSeconds(5), 2, 8, IMAGE);
        assertThat(tx(() -> display.register(replacement, display.readRevision(ACCOUNT, TARGET)))).isPresent();
        assertThat(display.readCurrent(ACCOUNT, TARGET).orElseThrow().images()).containsExactly(new VisibleImage(IMAGE, 8, HASH));
        assertThat(tx(() -> display.inspect(use(old, IMAGE))).evidenceRef()).isEqualTo(hidden.dispositionEvidence());
    }

    @Test
    void staleRevisionAndCrossImageObservationCannotHideTheCurrentDisplay() {
        var old = success(ACCOUNT, ON_SITE, TARGET, PUBLISHED, 1, 7, IMAGE, OTHER_IMAGE);
        var originalFence = register(old, IMAGE_ROWS);
        var oldUse = use(old, IMAGE);
        var otherUse = use(old, OTHER_IMAGE);
        var observed = tx(() -> display.inspect(oldUse));
        assertThat(observed.state()).isEqualTo(DisplayState.EXACT_IMAGE);
        assertThat(tx(() -> display.removeExact(otherUse, observed))).isEmpty();
        var wrongImageVersion = new ExactUse(oldUse.attemptId(), oldUse.receiptId(), oldUse.originalPublisherId(),
                oldUse.departmentId(), oldUse.accountId(), oldUse.bindingVersion(), oldUse.platform(), oldUse.planId(),
                oldUse.planVersion(), oldUse.snapshotHash(), oldUse.contentId(), oldUse.contentRevision(), oldUse.contentHash(),
                oldUse.imageUuid(), oldUse.imageVersion() + 1, oldUse.imageHash(), oldUse.purpose(), oldUse.originalRightId(),
                oldUse.externalId(), oldUse.publishedAt());
        assertThat(tx(() -> display.inspect(wrongImageVersion)).state()).isEqualTo(DisplayState.UNKNOWN);

        // A different row changing the same display invalidates the old comparison even though its item is still visible.
        revoke(otherUse);
        var siblingLoss = track(old, OTHER_IMAGE);
        assertThat(tx(() -> ledger.disposeDue(siblingLoss.lossId(), DUE, display)).orElseThrow().status())
                .isEqualTo(Status.IMAGE_REMOVED);
        assertThat(tx(() -> display.removeExact(oldUse, observed))).isEmpty();
        assertThat(visible(ACCOUNT, TARGET)).containsExactly(IMAGE);
        var newObservation = tx(() -> display.inspect(oldUse));
        var replacement = success(ACCOUNT, ON_SITE, TARGET, LOST.plusSeconds(5), 2, 8, IMAGE);
        var liveFence = display.readRevision(ACCOUNT, TARGET).orElseThrow();
        assertThat(tx(() -> display.register(replacement, Optional.of(originalFence)))).isEmpty();
        assertThat(tx(() -> display.register(replacement, Optional.of(new Revision(liveFence.number(), uuid()))))).isEmpty();
        var next = tx(() -> display.register(replacement, Optional.of(liveFence))).orElseThrow();
        assertThat(tx(() -> display.removeExact(oldUse, newObservation))).isEmpty();
        assertThat(tx(() -> display.register(old, Optional.of(next)))).isEmpty();
        revoke(oldUse);
        var oldLoss = track(old, IMAGE);
        var closed = tx(() -> ledger.disposeDue(oldLoss.lossId(), DUE, display)).orElseThrow();
        assertThat(closed.status()).isEqualTo(Status.ALREADY_ABSENT);
        assertThat(closed.dispositionEvidence()).isEqualTo(next.token());
        assertThat(display.readCurrent(ACCOUNT, TARGET).orElseThrow().images()).containsExactly(new VisibleImage(IMAGE, 8, HASH));
    }

    @Test
    void replacementCommitsAfterWorkerReadsOldSnapshotWithoutHidingTheNewDisplay() throws Exception {
        var original = success(ACCOUNT, ON_SITE, TARGET, PUBLISHED, 1, 7, IMAGE, OTHER_IMAGE);
        var oldFence = register(original, IMAGE_ROWS);
        var lost = use(original, IMAGE);
        var unaffected = use(original, OTHER_IMAGE);
        revoke(lost);
        var loss = track(original, IMAGE);
        var replacement = success(ACCOUNT, ON_SITE, TARGET, DUE.minusSeconds(1), 2, 8, IMAGE, OTHER_IMAGE);
        var oldSnapshotRead = new CountDownLatch(1);
        var pool = Executors.newSingleThreadExecutor();
        try {
            // 先持有换版事务；并发处置先读到旧展示，再以锁定读判断当前版。
            var worker = tx(() -> {
                var next = display.register(replacement, Optional.of(oldFence)).orElseThrow();
                var pending = pool.submit(() -> tx(() -> {
                    var oldSnapshot = display.readCurrent(ACCOUNT, TARGET).orElseThrow();
                    assertThat(oldSnapshot.revision()).isEqualTo(oldFence);
                    assertThat(oldSnapshot.receiptId()).isEqualTo(original.receiptId());
                    oldSnapshotRead.countDown();
                    return ledger.disposeDue(loss.lossId(), DUE, display).orElseThrow();
                }));
                await(oldSnapshotRead);
                return new ReplacementRace(next, pending);
            });
            var result = worker.dispose().get(12, TimeUnit.SECONDS);
            assertThat(result.status()).isEqualTo(Status.ALREADY_ABSENT);
            assertThat(result.deadline()).isEqualTo(DUE);
            assertThat(result.dispositionEvidence()).isEqualTo(worker.revision().token());
            var current = display.readCurrent(ACCOUNT, TARGET).orElseThrow();
            assertThat(current.revision()).isEqualTo(worker.revision());
            assertThat(current.receiptId()).isEqualTo(replacement.receiptId());
            assertThat(current.images()).containsExactlyInAnyOrder(
                    new VisibleImage(IMAGE, 8, HASH), new VisibleImage(OTHER_IMAGE, 8, HASH));
            assertThat(use(original, IMAGE)).isEqualTo(lost);
            assertThat(use(original, OTHER_IMAGE)).isEqualTo(unaffected);
            assertThat(tx(() -> ledger.disposeDue(loss.lossId(), DUE, display))).isEmpty();
            if (LOOPBACK_MYSQL) System.out.println("MARKETING_SITE_REPLACEMENT_COMMIT_FENCE_MYSQL_OK");
        } finally {
            pool.shutdownNow();
            assertThat(pool.awaitTermination(12, TimeUnit.SECONDS)).isTrue();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(8, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    private record ReplacementRace(Revision revision, java.util.concurrent.Future<Loss> dispose) {}

    @Test
    void noDisplayOrUnregisteredUseDoesNotProveAbsenceAndExternalCannotRegister() {
        var old = success(ACCOUNT, ON_SITE, TARGET, PUBLISHED, 1, 7, IMAGE);
        var oldUse = use(old, IMAGE);
        revoke(oldUse);
        var loss = track(old, IMAGE);
        assertThat(tx(() -> ledger.disposeDue(loss.lossId(), DUE, display))).contains(loss);
        var newer = success(ACCOUNT, ON_SITE, TARGET, LOST.plusSeconds(5), 2, 8, IMAGE);
        register(newer, IMAGE_ROWS);
        assertThat(tx(() -> ledger.disposeDue(loss.lossId(), DUE, display))).contains(loss);
        var external = success(EXTERNAL_ACCOUNT, EXTERNAL, TARGET, PUBLISHED, 1, 7, IMAGE);
        assertThat(tx(() -> display.register(external, Optional.empty()))).isEmpty();
        assertThat(tx(() -> display.inspect(use(external, IMAGE))).state()).isEqualTo(DisplayState.UNKNOWN);
        var wrongReceipt = new Registration(ACCOUNT, TARGET, newer.attemptId(), uuid(), IMAGE_ROWS);
        var wrongTarget = new Registration(ACCOUNT, TARGET.toLowerCase(java.util.Locale.ROOT), newer.attemptId(), newer.receiptId(), IMAGE_ROWS);
        var wrongAccount = new Registration(OTHER_SITE, TARGET, newer.attemptId(), newer.receiptId(), IMAGE_ROWS);
        assertThat(tx(() -> display.register(wrongReceipt, Optional.empty()))).isEmpty();
        assertThat(tx(() -> display.register(wrongTarget, Optional.empty()))).isEmpty();
        assertThat(tx(() -> display.register(wrongAccount, Optional.empty()))).isEmpty();
        assertThat(display.readCurrent(ACCOUNT, TARGET).orElseThrow().attemptId()).isEqualTo(newer.attemptId());
    }

    @Test
    void correctionAndInactiveOrMisboundAccountCannotSupplyRegistrationEvidence() {
        var corrected = success(ACCOUNT, ON_SITE, TARGET, PUBLISHED, 1, 7, IMAGE);
        correct(corrected);
        assertThat(tx(() -> display.register(corrected, Optional.empty()))).isEmpty();
        var onSite = success(ACCOUNT, ON_SITE, TARGET, PUBLISHED, 1, 7, IMAGE);
        jdbc.update("UPDATE marketing_campaign_account SET data_mode='SIMULATED' WHERE id=?", ACCOUNT);
        assertThat(tx(() -> display.register(onSite, Optional.empty()))).isEmpty();
        jdbc.update("UPDATE marketing_campaign_account SET data_mode='REAL' WHERE id=?", ACCOUNT);
        jdbc.update("UPDATE marketing_department_channel SET binding_version=2 WHERE account_id=?", ACCOUNT);
        assertThat(tx(() -> display.register(onSite, Optional.empty()))).isEmpty();
        jdbc.update("UPDATE marketing_department_channel SET binding_version=1 WHERE account_id=?", ACCOUNT);
        register(onSite, IMAGE_ROWS);
        var exact = use(onSite, IMAGE);
        correct(onSite);
        assertThat(tx(() -> display.inspect(exact)).state()).isEqualTo(DisplayState.UNKNOWN);
        assertThat(display.readCurrent(ACCOUNT, TARGET)).isEmpty();
    }

    @Test
    void currentDisplayRejectsCaseFoldedLegacyAccountBindingWithoutMutatingHistory() {
        var original = success(ACCOUNT, ON_SITE, TARGET, PUBLISHED, 1, 7, IMAGE, OTHER_IMAGE);
        var fence = register(original, IMAGE_ROWS);
        var exactUse = use(original, IMAGE);
        assertThat(visible(ACCOUNT, TARGET)).containsExactlyInAnyOrder(IMAGE, OTHER_IMAGE);

        // The legacy account table folds case in SQL. The trusted binding and target are exact identifiers.
        jdbc.update("UPDATE marketing_campaign_account SET external_account_ref=? WHERE id=?", "ACCOUNT-" + ACCOUNT, ACCOUNT);
        assertThat(tx(() -> display.inspect(exactUse)).state()).isEqualTo(DisplayState.UNKNOWN);
        assertThat(display.readCurrent(ACCOUNT, TARGET)).isEmpty();
        assertThat(display.readRevision(ACCOUNT, TARGET)).contains(fence);

        jdbc.update("UPDATE marketing_campaign_account SET external_account_ref=?,data_mode='real' WHERE id=?",
                "account-" + ACCOUNT, ACCOUNT);
        assertThat(display.readCurrent(ACCOUNT, TARGET)).isEmpty();
        jdbc.update("UPDATE marketing_campaign_account SET data_mode='REAL',platform='on_site' WHERE id=?", ACCOUNT);
        assertThat(display.readCurrent(ACCOUNT, TARGET)).isEmpty();
        jdbc.update("UPDATE marketing_campaign_account SET platform='ON_SITE' WHERE id=?", ACCOUNT);
        assertThat(display.readCurrent(ACCOUNT, TARGET.toLowerCase(java.util.Locale.ROOT))).isEmpty();
        assertThat(visible(ACCOUNT, TARGET)).containsExactlyInAnyOrder(IMAGE, OTHER_IMAGE);
        assertThat(use(original, IMAGE)).isEqualTo(exactUse);
        assertThat(display.readRevision(ACCOUNT, TARGET)).contains(fence);
    }

    @Test
    void independentCoverageKeepsTheProjectionAndCannotLeaveHideEvidence() {
        var original = success(ACCOUNT, ON_SITE, TARGET, PUBLISHED, 1, 7, IMAGE);
        var fence = register(original, IMAGE_ROWS);
        var exact = use(original, IMAGE);
        revoke(exact);
        var loss = track(original, IMAGE);
        right(ACCOUNT, exact.contentRevision(), IMAGE, exact.imageVersion(), LOST.plusSeconds(1));
        assertThat(tx(() -> ledger.disposeDue(loss.lossId(), DUE, display))).isEmpty();
        assertThat(ledger.find(loss.lossId()).orElseThrow().status()).isEqualTo(Status.COVERAGE_RESTORED);
        assertThat(display.readRevision(ACCOUNT, TARGET)).contains(fence);
        assertThat(visible(ACCOUNT, TARGET)).containsExactly(IMAGE);
    }

    @Test
    void shareWithdrawalCannotStartDeadlineWhileIndependentCoverageRemains() {
        Path migration = Path.of("sql/migrations/20261207_marketing_publication_library_share_withdrawal.sql");
        if (!Files.isRegularFile(migration)) migration = Path.of("..").resolve(migration);
        new ResourceDatabasePopulator(new FileSystemResource(migration)).execute(database);
        var original = success(ACCOUNT, ON_SITE, TARGET, PUBLISHED, 1, 7, IMAGE);
        var fence = register(original, IMAGE_ROWS);
        var exact = use(original, IMAGE);
        String independent = right(ACCOUNT, exact.contentRevision(), IMAGE, exact.imageVersion(), PUBLISHED.minusSeconds(1));
        jdbc.update("""
                INSERT INTO marketing_publication_library_share_withdrawal
                    (withdrawal_id,image_uuid,withdrawn_by,previous_scope,previous_scope_id,withdrawn_at)
                VALUES (?,?,17,'STORE',8,?)
                """, uuid(), IMAGE, Timestamp.from(PUBLISHED.plusSeconds(1)));
        revoke(exact);

        assertThat(tx(() -> ledger.trackFromHistory(original.attemptId(), IMAGE, DUE))).isEmpty();
        assertThat(ledger.listDueAfter("", 20, DUE)).isEmpty();
        assertThat(display.readRevision(ACCOUNT, TARGET)).contains(fence);
        assertThat(visible(ACCOUNT, TARGET)).containsExactly(IMAGE);

        Instant actualLoss = DUE.plusSeconds(1);
        jdbc.update("UPDATE marketing_publication_right SET revoked_at=? WHERE right_id=?", Timestamp.from(actualLoss), independent);
        var loss = tx(() -> ledger.trackFromHistory(original.attemptId(), IMAGE, actualLoss)).orElseThrow();
        assertThat(loss.lossInstant()).isEqualTo(actualLoss);
        assertThat(loss.deadline()).isEqualTo(actualLoss.plus(Duration.ofDays(3)));
        assertThat(tx(() -> ledger.disposeDue(loss.lossId(), actualLoss.minusNanos(1000), display))).isEmpty();
        assertThat(tx(() -> ledger.disposeDue(loss.lossId(), actualLoss, display)).orElseThrow().status())
                .isEqualTo(Status.IMAGE_REMOVED);
        assertThat(use(original, IMAGE)).isEqualTo(exact);
    }

    @Test
    void rollbackRestoresDisplayFenceAndLossTogether() {
        var original = success(ACCOUNT, ON_SITE, TARGET, PUBLISHED, 1, 7, IMAGE);
        var fence = register(original, IMAGE_ROWS);
        var exact = use(original, IMAGE);
        revoke(exact);
        var loss = track(original, IMAGE);
        assertThrows(IllegalTransactionStateException.class, () -> display.inspect(exact));
        transaction.executeWithoutResult(status -> {
            var changed = ledger.disposeDue(loss.lossId(), DUE, display).orElseThrow();
            assertThat(changed.status()).isEqualTo(Status.IMAGE_REMOVED);
            assertThat(visible(ACCOUNT, TARGET)).isEmpty();
            assertThat(display.readRevision(ACCOUNT, TARGET).orElseThrow()).isNotEqualTo(fence);
            status.setRollbackOnly();
        });
        assertThat(ledger.find(loss.lossId())).contains(loss);
        assertThat(display.readRevision(ACCOUNT, TARGET)).contains(fence);
        assertThat(visible(ACCOUNT, TARGET)).containsExactly(IMAGE);
        assertThat(tx(() -> ledger.disposeDue(loss.lossId(), DUE, display)).orElseThrow().status()).isEqualTo(Status.IMAGE_REMOVED);
    }

    private List<String> visible(long account, String target) {
        return display.readCurrent(account, target).orElseThrow().images().stream().map(VisibleImage::imageUuid).toList();
    }

    private Revision register(Registration record, Mode mode) {
        return tx(() -> display.register(new Registration(record.accountId(), record.targetId(), record.attemptId(),
                record.receiptId(), mode), Optional.empty())).orElseThrow();
    }

    private Registration success(long account, String platform, String target, Instant publishedAt, long contentRevision,
                                 long imageVersion, String... images) {
        String attempt = uuid(), receipt = uuid();
        jdbc.update("""
                INSERT INTO marketing_publication_delivery_attempt(attempt_id,receipt_id,task_id,message_id,actor_user_id,
                    department_id,account_id,binding_version,platform,plan_id,plan_version,snapshot_hash,content_id,
                    content_revision,content_hash,status,attempt_version,lease_expires_at,external_id,created_at,recorded_at)
                VALUES (?,?,?,'click',17,8,?,1,?,'sale-plan',?,?,'draft',?,?,'SUCCEEDED',3,?,?,?,?)
                """, attempt, receipt, attempt, account, platform, contentRevision, SNAPSHOT, contentRevision, CONTENT,
                Timestamp.from(publishedAt.plusSeconds(5)), target, Timestamp.from(publishedAt.minusSeconds(5)), Timestamp.from(publishedAt));
        for (String image : images) {
            String grant = right(account, contentRevision, image, imageVersion, publishedAt.minusSeconds(10));
            jdbc.update("""
                    INSERT INTO marketing_publication_delivery_use(attempt_id,image_uuid,image_version,image_hash,purpose,right_id)
                    VALUES (?,?,?,?,?,?)
                    """, attempt, image, imageVersion, HASH, PURPOSE, grant);
        }
        return new Registration(account, target, attempt, receipt, IMAGE_ROWS);
    }

    private String right(long account, long contentRevision, String image, long imageVersion, Instant approvedAt) {
        String grant = uuid();
        jdbc.update("""
                INSERT INTO marketing_publication_right(right_id,account_id,binding_version,content_id,content_revision,
                    content_hash,image_uuid,image_version,image_hash,purpose,approved_by,evidence_ref,approved_at)
                VALUES (?,?,1,'draft',?,?,?,?,?,?,1,'approved',?)
                """, grant, account, contentRevision, CONTENT, image, imageVersion, HASH, PURPOSE, Timestamp.from(approvedAt));
        return grant;
    }

    private void revoke(ExactUse exact) {
        jdbc.update("UPDATE marketing_publication_right SET revoked_at=? WHERE right_id=?", Timestamp.from(LOST), exact.originalRightId());
    }

    private ExactUse use(Registration attempt, String image) {
        return ledger.findExactUse(attempt.attemptId(), image).orElseThrow();
    }

    private Loss track(Registration attempt, String image) {
        return tx(() -> ledger.trackFromHistory(attempt.attemptId(), image, LOST)).orElseThrow();
    }

    private void correct(Registration attempt) {
        String correction = uuid();
        jdbc.update("""
                INSERT INTO marketing_publication_delivery_correction(correction_id,attempt_id,attempt_version,previous_status,
                    decision,operator_user_id,task_id,message_id,reason)
                VALUES (?,?,3,'SUCCEEDED','NOT_PUBLISHED',92,?,'verify','confirmed missing')
                """, correction, attempt.attemptId(), correction);
    }

    private void account(long account, String platform) {
        if (LOOPBACK_MYSQL || Boolean.getBoolean("isolatedSiteMysql")) {
            jdbc.update("""
                    INSERT INTO marketing_campaign_account (id,platform,external_account_ref,permission_code,data_mode,active)
                    VALUES (?,?,?,'fixture-only','REAL',1)
                    """, account, platform, "account-" + account);
        } else {
            jdbc.update("INSERT INTO marketing_campaign_account VALUES (?,?,?,'REAL',1)", account, platform, "account-" + account);
        }
        jdbc.update("""
                INSERT INTO marketing_department_channel(account_id,department_id,external_user_id,endpoint_key,bound_by)
                VALUES (?,8,?,?,1)
                """, account, "account-" + account, "endpoint-" + account);
    }

    private <T> T tx(Supplier<T> supplier) { return transaction.execute(status -> supplier.get()); }

    private static String uuid() { return UUID.randomUUID().toString(); }
}
