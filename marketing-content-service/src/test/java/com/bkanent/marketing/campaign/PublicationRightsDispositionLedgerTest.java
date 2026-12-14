package com.bkanent.marketing.campaign;

import com.bkanent.common.authz.*;
import com.bkanent.common.rpc.AuthPermissionRpcService;
import com.bkanent.common.rpc.AuthorizedNotificationPermit;
import com.bkanent.common.rpc.AuthorizedNotificationPermitSignature;
import com.bkanent.common.rpc.NotificationRpcService;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.marketing.controller.PublicationLossController;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static com.bkanent.marketing.campaign.PublicationRightsDispositionLedger.ON_SITE;
import static com.bkanent.marketing.campaign.PublicationRightsDispositionLedger.DisplayState.COMPLIANT_REPLACEMENT;
import static com.bkanent.marketing.campaign.PublicationRightsDispositionLedger.DisplayState.EXACT_IMAGE;
import static com.bkanent.marketing.campaign.PublicationRightsDispositionLedger.DisplayState.EXACT_INDIVISIBLE_VERSION;
import static com.bkanent.marketing.campaign.PublicationRightsDispositionLedger.DisplayState.UNKNOWN;
import static com.bkanent.marketing.campaign.PublicationRightsDispositionLedger.Status.COVERAGE_RESTORED;
import static com.bkanent.marketing.campaign.PublicationRightsDispositionLedger.Status.IMAGE_REMOVED;
import static com.bkanent.marketing.campaign.PublicationRightsDispositionLedger.Status.MANUAL_REQUIRED;
import static com.bkanent.marketing.campaign.PublicationRightsDispositionLedger.Status.NOT_PUBLISHED;
import static com.bkanent.marketing.campaign.PublicationRightsDispositionLedger.Status.VERSION_RETAINED_HIDDEN;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class PublicationRightsDispositionLedgerTest {
    private static final String EXTERNAL = "XIAOHONGSHU";
    private static final String BUTTON = "display-revision-1";
    private static final String POST = "provider-post-1";
    private static final String IMAGE = "fcb71680-a336-4bd5-8292-a39a9e50cf1b";
    private static final String OTHER_IMAGE = "37bca83f-e8f6-4fcc-934f-23d615f5d371";
    private static final String CONTENT_HASH = "b".repeat(64);
    private static final String IMAGE_HASH = "c".repeat(64);
    private static final String PURPOSE = "SALES_PROMOTION";
    private static final Instant PUBLISHED = Instant.parse("2026-10-30T09:01:02.123456Z");
    private static final Instant APPROVED = PUBLISHED.minusSeconds(50);
    private static final Instant LOST = PUBLISHED.plusSeconds(60);
    private static final long INTERNAL_ACCOUNT = 41;
    private static final long EXTERNAL_ACCOUNT = 42;
    private EmbeddedDatabase database;
    private JdbcTemplate jdbc;
    private TransactionTemplate transactions;
    private PublicationRightsDispositionLedger ledger;

    @BeforeEach
    void setUp() {
        database = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2)
                .addScript("classpath:campaign/department-publication-authority-fixture.sql").build();
        jdbc = new JdbcTemplate(database);
        jdbc.execute("SET MODE MySQL");
        migration("delivery");
        migration("review");
        migration("disposition");
        migration("disposition");
        transactions = new TransactionTemplate(new JdbcTransactionManager(database));
        ledger = new PublicationRightsDispositionLedger(jdbc);
        jdbc.update("INSERT INTO marketing_campaign_account VALUES (?,?,'site-one','REAL',1)", INTERNAL_ACCOUNT, ON_SITE);
        jdbc.update("INSERT INTO marketing_campaign_account VALUES (?,?,'ext-one','REAL',1)", EXTERNAL_ACCOUNT, EXTERNAL);
        jdbc.update("""
                INSERT INTO marketing_department_channel(account_id,department_id,external_user_id,endpoint_key,bound_by)
                VALUES (?,8,'site-one','ep-site',1),(?,8,'ext-one','ep-ext',1)
                """, INTERNAL_ACCOUNT, EXTERNAL_ACCOUNT);
    }

    @AfterEach
    void tearDown() {
        if (database != null) database.shutdown();
    }

    @Test
    void actualGapStartsAtLastCoveringRightRevocationAndExactEvidenceIsRequired() {
        String originalRight = right(INTERNAL_ACCOUNT, IMAGE, APPROVED, LOST);
        Instant endOfOverlap = LOST.plus(Duration.ofDays(4));
        String overlap = right(INTERNAL_ACCOUNT, IMAGE, PUBLISHED, endOfOverlap);
        String attempt = success(31, INTERNAL_ACCOUNT, "plan-a", 5, IMAGE, originalRight);
        var use = ledger.findExactUse(attempt, IMAGE).orElseThrow();
        assertThat(tx(() -> ledger.trackFromHistory(attempt, IMAGE, LOST))).isEmpty();
        assertThat(tx(() -> ledger.track(new PublicationRightsDispositionLedger.LossEvidence(use, LOST), endOfOverlap))).isEmpty();
        var wrongPublisher = new PublicationRightsDispositionLedger.ExactUse(use.attemptId(), use.receiptId(), 3,
                use.departmentId(), use.accountId(), use.bindingVersion(), use.platform(), use.planId(), use.planVersion(),
                use.snapshotHash(), use.contentId(), use.contentRevision(), use.contentHash(), use.imageUuid(), use.imageVersion(),
                use.imageHash(), use.purpose(), use.originalRightId(), use.externalId(), use.publishedAt());
        assertThat(tx(() -> ledger.track(new PublicationRightsDispositionLedger.LossEvidence(wrongPublisher, endOfOverlap),
                endOfOverlap))).isEmpty();
        var loss = tx(() -> ledger.track(new PublicationRightsDispositionLedger.LossEvidence(use, endOfOverlap), endOfOverlap))
                .orElseThrow();
        assertThat(loss.lossRightId()).isEqualTo(overlap);
        assertThat(loss.use().originalRightId()).isEqualTo(originalRight);
        assertThat(loss.use().originalPublisherId()).isEqualTo(31);
        assertThat(loss.use().receiptId()).isEqualTo(receipt(attempt));
        assertThat(loss.use().externalId()).isEqualTo(POST);
        assertThat(loss.use().planVersion()).isEqualTo(5);
        assertThat(loss.lossInstant()).isEqualTo(endOfOverlap);
        assertThat(loss.deadline()).isEqualTo(endOfOverlap.plusSeconds(259200));
        var restarted = new PublicationRightsDispositionLedger(new JdbcTemplate(database));
        assertThat(tx(() -> restarted.trackFromHistory(attempt, IMAGE, endOfOverlap.plusSeconds(40)))).contains(loss);
        assertThat(restarted.listActiveAfter("", 1)).containsExactly(loss);
        assertThat(restarted.listActiveAfter(loss.lossId(), 1)).isEmpty();
        assertThat(restarted.listDueAfter("", 1, loss.deadline().minusNanos(1000))).isEmpty();
        assertThat(restarted.listDueAfter("", 1, loss.deadline())).containsExactly(loss);
    }

    @Test
    void interruptedLossCreatesNewEpisodeAndOldDeadlineCannotMutate() {
        String grant = right(INTERNAL_ACCOUNT, IMAGE, APPROVED, LOST);
        String attempt = success(21, INTERNAL_ACCOUNT, "plan-a", 1, IMAGE, grant);
        var first = track(attempt, IMAGE, LOST);
        Instant restored = LOST.plusSeconds(5);
        Instant secondLoss = LOST.plus(Duration.ofDays(4));
        String newRight = right(INTERNAL_ACCOUNT, IMAGE, restored, secondLoss);
        OnSiteStub display = new OnSiteStub(EXACT_IMAGE);
        assertThat(tx(() -> ledger.disposeDue(first.lossId(), secondLoss, display))).isEmpty();
        assertThat(display.inspections).isZero();
        assertThat(ledger.find(first.lossId()).orElseThrow().status()).isEqualTo(COVERAGE_RESTORED);
        assertThat(ledger.find(first.lossId()).orElseThrow().dispositionEvidence()).isEqualTo(newRight);
        var second = track(attempt, IMAGE, secondLoss);
        assertThat(second.lossId()).isNotEqualTo(first.lossId());
        assertThat(second.lossInstant()).isEqualTo(secondLoss);
        assertThat(second.deadline()).isEqualTo(secondLoss.plus(Duration.ofDays(3)));
        assertThat(tx(() -> ledger.disposeDue(second.lossId(), secondLoss, display))).contains(second);
        assertThat(display.inspections).isZero();
        assertThat(ledger.listActiveAfter("", 100)).containsExactly(second);
    }

    @Test
    void delayedScanUsesIntervalHistoryAndDoesNotTreatRecordedCursorAsLoss() {
        String grant = right(INTERNAL_ACCOUNT, IMAGE, APPROVED, LOST);
        Instant freshLoss = LOST.plus(Duration.ofDays(7));
        right(INTERNAL_ACCOUNT, IMAGE, LOST.plusSeconds(1), freshLoss);
        String attempt = success(21, INTERNAL_ACCOUNT, "plan-a", 1, IMAGE, grant);
        var loss = track(attempt, IMAGE, freshLoss.plusSeconds(60));
        assertThat(loss.lossInstant()).isEqualTo(freshLoss);
        assertThat(loss.deadline()).isEqualTo(freshLoss.plus(Duration.ofDays(3)));
        assertThat(ledger.listActiveAfter("", 100)).containsExactly(loss);
    }

    @Test
    void restoredIndependentCoverageAndCorrectedSuccessAreSuppressedBeforeDispatch() {
        String grant = right(INTERNAL_ACCOUNT, IMAGE, APPROVED, LOST);
        String attempt = success(21, INTERNAL_ACCOUNT, "plan-a", 1, IMAGE, grant);
        String correctedAttempt = success(56, INTERNAL_ACCOUNT, "plan-b", 2, IMAGE, grant);
        var loss = track(attempt, IMAGE, LOST);
        var correctionLoss = track(correctedAttempt, IMAGE, LOST);
        String correction = correct(correctedAttempt);
        assertThat(ledger.findExactUse(correctedAttempt, IMAGE)).isEmpty();
        assertThat(tx(() -> ledger.trackFromHistory(correctedAttempt, IMAGE, LOST))).isEmpty();
        String restored = right(INTERNAL_ACCOUNT, IMAGE, LOST.plusSeconds(1), null);
        Instant due = loss.deadline();
        var display = new OnSiteStub(EXACT_IMAGE);
        assertThat(tx(() -> ledger.disposeDue(loss.lossId(), due, display))).isEmpty();
        assertThat(display.inspections).isZero();
        assertThat(ledger.find(loss.lossId()).orElseThrow().dispositionEvidence()).isEqualTo(restored);
        assertThat(tx(() -> ledger.revalidateActive(correctionLoss.lossId(), due))).isEmpty();
        assertThat(ledger.find(correctionLoss.lossId()).orElseThrow().status()).isEqualTo(NOT_PUBLISHED);
        assertThat(ledger.find(correctionLoss.lossId()).orElseThrow().dispositionEvidence()).isEqualTo(correction);
        assertThat(ledger.listActiveAfter("", 100)).isEmpty();
        assertThat(attemptStatus(correctedAttempt)).isEqualTo("SUCCEEDED");
    }

    @Test
    void onlyExactHashVersionRevisionPurposeBindingAndChannelCanCoverUse() {
        String grant = right(INTERNAL_ACCOUNT, IMAGE, APPROVED, LOST);
        right(EXTERNAL_ACCOUNT, IMAGE, APPROVED, null);
        scopedRight(INTERNAL_ACCOUNT, 2, "draft", 3, CONTENT_HASH, IMAGE, 7, IMAGE_HASH, PURPOSE, APPROVED, null);
        scopedRight(INTERNAL_ACCOUNT, 1, "draft", 4, CONTENT_HASH, IMAGE, 7, IMAGE_HASH, PURPOSE, APPROVED, null);
        scopedRight(INTERNAL_ACCOUNT, 1, "draft", 3, CONTENT_HASH, IMAGE, 8, IMAGE_HASH, PURPOSE, APPROVED, null);
        scopedRight(INTERNAL_ACCOUNT, 1, "draft", 3, CONTENT_HASH, IMAGE, 7, IMAGE_HASH, "DEAL_CASE", APPROVED, null);
        scopedRight(INTERNAL_ACCOUNT, 1, "Draft", 3, CONTENT_HASH, IMAGE, 7, IMAGE_HASH, PURPOSE, APPROVED, null);
        scopedRight(INTERNAL_ACCOUNT, 1, "draft", 3, "B".repeat(64), IMAGE, 7, IMAGE_HASH, PURPOSE, APPROVED, null);
        scopedRight(INTERNAL_ACCOUNT, 1, "draft", 3, CONTENT_HASH, IMAGE, 7, "C".repeat(64), PURPOSE, APPROVED, null);
        String attempt = success(21, INTERNAL_ACCOUNT, "plan-a", 1, IMAGE, grant);
        assertThat(track(attempt, IMAGE, LOST).lossRightId()).isEqualTo(grant);
    }

    @Test
    void attemptAndImageScopeAreIndependentAndUnknownOrFailedCannotEnterLedger() {
        String firstRight = right(INTERNAL_ACCOUNT, IMAGE, APPROVED, LOST);
        String secondRight = right(INTERNAL_ACCOUNT, OTHER_IMAGE, APPROVED, LOST.plusSeconds(10));
        String original = success(21, INTERNAL_ACCOUNT, "plan-a", 1, IMAGE, firstRight);
        addUse(original, OTHER_IMAGE, secondRight);
        String otherPlanVersion = success(51, INTERNAL_ACCOUNT, "plan-a", 2, IMAGE, firstRight);
        String unknown = attempt(33, INTERNAL_ACCOUNT, "plan-a", 3, "OUTCOME_UNKNOWN");
        addUse(unknown, IMAGE, firstRight);
        String failed = attempt(68, INTERNAL_ACCOUNT, "plan-a", 4, "FAILED");
        addUse(failed, IMAGE, firstRight);
        assertThat(tx(() -> ledger.trackFromHistory(unknown, IMAGE, LOST))).isEmpty();
        assertThat(tx(() -> ledger.trackFromHistory(failed, IMAGE, LOST))).isEmpty();
        assertThat(tx(() -> ledger.trackFromHistory(original, OTHER_IMAGE, LOST))).isEmpty();
        var imageA = track(original, IMAGE, LOST.plusSeconds(10));
        var imageB = track(original, OTHER_IMAGE, LOST.plusSeconds(10));
        var other = track(otherPlanVersion, IMAGE, LOST.plusSeconds(10));
        assertThat(List.of(imageA.lossId(), imageB.lossId(), other.lossId())).doesNotHaveDuplicates();
        assertThat(imageA.use().originalPublisherId()).isEqualTo(21);
        assertThat(other.use().originalPublisherId()).isEqualTo(51);
        assertThat(ledger.listActiveAfter("", 100)).containsExactlyInAnyOrder(imageA, imageB, other);
    }

    @Test
    void scansRealLossAndResignsOneNoticeForTheActualPublisherAfterAReplyIsLost(@TempDir Path temp) throws Exception {
        String revoked = right(INTERNAL_ACCOUNT, IMAGE, APPROVED, LOST);
        String covered = right(INTERNAL_ACCOUNT, OTHER_IMAGE, APPROVED, LOST);
        right(INTERNAL_ACCOUNT, OTHER_IMAGE, PUBLISHED, null);
        String original = success(31, INTERNAL_ACCOUNT, "station-plan", 5, IMAGE, revoked);
        addUse(original, OTHER_IMAGE, covered);
        String receiptId = receipt(original);
        var auth = mock(AuthPermissionRpcService.class);
        when(auth.mayReceiveMarketingRightsLoss(any(), any(), any())).thenReturn(true);
        var notices = mock(NotificationRpcService.class);
        var out = new ArrayList<AuthorizedNotificationPermit>();
        var inbox = new LinkedHashMap<String, AuthorizedNotificationPermit>();
        var keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        doAnswer(invocation -> {
            var permit = invocation.getArgument(0, AuthorizedNotificationPermit.class);
            AuthorizedNotificationPermitSignature.verify(permit, keys.getPublic());
            assertThat(permit.matchesMarketingRightsLossScope()).isTrue();
            assertThat(permit.expiresAtEpochSecond() - permit.issuedAtEpochSecond()).isEqualTo(30);
            out.add(permit);
            var existing = inbox.putIfAbsent(permit.idempotencyKey(), permit);
            if (existing == null) throw new IllegalStateException("测试：站内已收件，响应丢失");
            assertThat(permit.recipientUserId()).isEqualTo(existing.recipientUserId());
            assertThat(permit.payloadHash()).isEqualTo(existing.payloadHash());
            return null;
        }).when(notices).sendAuthorizedReminder(any());
        var worker = noticeWorker(temp, auth, notices, keys.getPrivate());
        // 模拟同部门另有发布权的经纪人，但现有业务尚无已逐项接手的可信台账。
        noticeGrant(31);
        noticeGrant(32);
        for (int i = 0; i < 7; i++) worker.scanRights(LOST.plusSeconds(1));
        var losses = ledger.listActiveAfter("", 5);
        assertThat(losses).singleElement().satisfies(row -> {
            assertThat(row.use().imageUuid()).isEqualTo(IMAGE);
            assertThat(row.use().originalPublisherId()).isEqualTo(31);
            assertThat(row.deadline()).isEqualTo(LOST.plus(Duration.ofDays(3)));
        });
        var event = losses.get(0);
        var positions = new PublicationLossScanStore(jdbc);
        worker.scanNotices();
        assertThat(inbox).hasSize(1);
        assertThat(positions.acknowledged(event.lossId(), 31)).isFalse();
        worker.scanNotices(); // 游标完成一轮，再回到同一事件。
        worker.scanNotices();
        worker.scanNotices();
        worker.scanNotices();
        assertThat(out).hasSize(2);
        assertThat(inbox).containsOnlyKeys("marketing-rights-loss:" + event.lossId() + ":31");
        assertThat(out.get(0).content()).contains("方案 station-plan v5", "稿件 draft r3", "图片 " + IMAGE + " v7",
                "ON_SITE/" + INTERNAL_ACCOUNT, event.deadline().toString()).doesNotContain(OTHER_IMAGE);
        assertThat(positions.acknowledged(event.lossId(), 31)).isTrue();
        assertThat(positions.acknowledged(event.lossId(), 32)).isFalse();
        verify(auth, times(2)).mayReceiveMarketingRightsLoss(31L, 8L, CampaignAuthorizationService.PLAN_CONFIRM);
        verifyNoMoreInteractions(auth);
        assertThat(receipt(original)).isEqualTo(receiptId);
        assertThat(attemptStatus(original)).isEqualTo("SUCCEEDED");
        assertThat(ledger.listActiveAfter("", 5)).containsExactly(event);
    }

    @Test
    void independentCoverageRestoredWhileAuthAnswersCancelsTheSigningStep(@TempDir Path temp) throws Exception {
        String right = right(INTERNAL_ACCOUNT, IMAGE, APPROVED, LOST);
        String original = success(31, INTERNAL_ACCOUNT, "station-plan", 5, IMAGE, right);
        String receiptId = receipt(original);
        var event = track(original, IMAGE, LOST);
        var auth = mock(AuthPermissionRpcService.class);
        when(auth.mayReceiveMarketingRightsLoss(31L, 8L, CampaignAuthorizationService.PLAN_CONFIRM)).thenAnswer(call -> {
            // 在权限查询进行期间提交独立许可，模拟扫描完成后、签名前恢复覆盖。
            right(INTERNAL_ACCOUNT, IMAGE, Instant.now().minusSeconds(1), null);
            return true;
        });
        var notices = mock(NotificationRpcService.class);
        var worker = noticeWorker(temp, auth, notices, KeyPairGenerator.getInstance("Ed25519").generateKeyPair().getPrivate());
        noticeGrant(31);
        worker.scanNotices();

        verify(auth).mayReceiveMarketingRightsLoss(31L, 8L, CampaignAuthorizationService.PLAN_CONFIRM);
        verifyNoInteractions(notices);
        assertThat(ledger.find(event.lossId()).orElseThrow().status()).isEqualTo(COVERAGE_RESTORED);
        assertThat(new PublicationLossScanStore(jdbc).acknowledged(event.lossId(), 31)).isFalse();
        assertThat(receipt(original)).isEqualTo(receiptId);
    }

    private PublicationLossWorker noticeWorker(Path temp, AuthPermissionRpcService auth, NotificationRpcService notices,
                                               java.security.PrivateKey key) throws Exception {
        installH2LossScanSchema(database);
        String label = "PRIVATE KEY";
        var signingKey = Files.writeString(temp.resolve("isolated-ed25519"), "-----BEGIN " + label + "-----\n"
                + Base64.getEncoder().encodeToString(key.getEncoded()) + "\n-----END " + label + "-----\n");
        var sender = new PublicationLossNoticeSender("loss-test", signingKey.toString());
        org.springframework.test.util.ReflectionTestUtils.setField(sender, "permissions", auth);
        org.springframework.test.util.ReflectionTestUtils.setField(sender, "notifications", notices);
        var beans = new StaticListableBeanFactory();
        beans.addBean("publicationLossNoticeSender", sender);
        var proxy = new ProxyFactory(ledger);
        proxy.setProxyTargetClass(true);
        proxy.addAdvice(new TransactionInterceptor(new JdbcTransactionManager(database), new AnnotationTransactionAttributeSource()));
        return new PublicationLossWorker(new PublicationLossScanStore(jdbc), new PublicationRightsReviewLedger(jdbc),
                (PublicationRightsDispositionLedger) proxy.getProxy(), beans.getBeanProvider(PublicationLossNoticeSender.class),
                beans.getBeanProvider(PublicationRightsDispositionLedger.OnSiteDisplay.class),
                beans.getBeanProvider(PublicationLossWorker.ConfirmedFollowUp.class), jdbc);
    }

    static void installH2LossScanSchema(javax.sql.DataSource database) throws java.io.IOException {
        Path migration = Path.of("sql/migrations/20261204_marketing_publication_loss_notice.sql");
        if (!Files.isRegularFile(migration)) migration = Path.of("..").resolve(migration);
        // H2 只投影扫描台账结构，字符列的实际 MySQL 排序规则不改。
        var ddl = Files.readString(migration).replace(" CHARACTER SET ascii COLLATE ascii_bin", "");
        new ResourceDatabasePopulator(new ByteArrayResource(ddl.getBytes(java.nio.charset.StandardCharsets.UTF_8))).execute(database);
    }

    private void noticeGrant(long userId) {
        jdbc.update("""
                INSERT INTO marketing_department_channel_grant(account_id,actor_user_id,operation,binding_version,assigned_by)
                VALUES (?,?,'PUBLISH',1,1)
                """, INTERNAL_ACCOUNT, userId);
    }

    @Test
    void signedOnSiteLossReadHasExactAccountScopeWithoutOpeningPublication() throws Exception {
        var grant = right(INTERNAL_ACCOUNT, IMAGE, APPROVED, LOST);
        var attempt = success(21, INTERNAL_ACCOUNT, "signed", 1, IMAGE, grant);
        var loss = track(attempt, IMAGE, LOST);
        jdbc.update("""
                INSERT INTO marketing_department_channel_grant(account_id,actor_user_id,operation,binding_version,active,assigned_by)
                VALUES (?,21,'PUBLISH',1,1,1),(?,22,'PUBLISH',1,1,1)
                """, INTERNAL_ACCOUNT, INTERNAL_ACCOUNT);
        var authority = new DepartmentPublicationAuthority(jdbc, new ObjectMapper());
        var beans = new org.springframework.beans.factory.support.StaticListableBeanFactory();
        var query = new PublicationLossQuery(ledger, authority, beans.getBeanProvider(PublicationLossWorker.ConfirmedFollowUp.class));
        var keys = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var filter = new AuthzIngressFilter("/marketing", "marketing-content-service", AuthzContract.MAX_BODY_BYTES,
                java.util.Map.of("fixture-auth", ServiceIdentityCrypto.encodePublicKey(keys.getPublic())));
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(new PublicationLossController(query))
                .setControllerAdvice(new AuthzRestExceptionHandler()).addFilters(filter).build();
        String path = "/marketing/publication/losses";
        String list = path + "?accountId=" + INTERNAL_ACCOUNT;
        var http = org.springframework.test.web.servlet.result.MockMvcResultMatchers.status();
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(list)).andExpect(http.isUnauthorized());
        mvc.perform(signedRead(list, 21, 8, keys)).andExpect(http.isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header().string("Cache-Control", "no-store"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.items[0].lossId").value(loss.lossId()))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.items[0].platform").value(ON_SITE));
        mvc.perform(signedRead(path + "/" + loss.lossId(), 21, 8, keys)).andExpect(http.isOk());
        mvc.perform(signedRead(list, 22, 8, keys)).andExpect(http.isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.items").isEmpty());
        mvc.perform(signedRead(path + "/" + loss.lossId(), 22, 8, keys)).andExpect(http.isNotFound());
        mvc.perform(signedRead(list, 21, 9, keys)).andExpect(http.isForbidden());
        jdbc.update("UPDATE marketing_department_channel SET binding_version=2 WHERE account_id=?", INTERNAL_ACCOUNT);
        mvc.perform(signedRead(list, 21, 8, keys)).andExpect(http.isForbidden());
        jdbc.update("UPDATE marketing_department_channel_grant SET binding_version=2 WHERE account_id=?", INTERNAL_ACCOUNT);
        mvc.perform(signedRead(list, 21, 8, keys)).andExpect(http.isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.items").isEmpty());
        assertThat(ledger.find(loss.lossId())).contains(loss);
        assertThat(receipt(attempt)).isEqualTo(loss.use().receiptId());
    }

    @Test
    void signedOpenLossInventoryKeepsOverdueOriginalDeadlineAndDoesNotExposeEvidenceOrDispose() throws Exception {
        var right = right(INTERNAL_ACCOUNT, IMAGE, APPROVED, LOST);
        var open = track(success(21, INTERNAL_ACCOUNT, "site-open", 1, IMAGE, right), IMAGE, LOST);
        var done = track(success(21, INTERNAL_ACCOUNT, "site-done", 1, IMAGE, right), IMAGE, LOST);
        track(success(22, INTERNAL_ACCOUNT, "site-other-owner", 1, IMAGE, right), IMAGE, LOST);
        var display = new OnSiteStub(EXACT_IMAGE);
        var closed = tx(() -> ledger.disposeDue(done.lossId(), done.deadline(), display)).orElseThrow();
        var externalRight = right(EXTERNAL_ACCOUNT, IMAGE, APPROVED, LOST);
        var manual = track(success(21, EXTERNAL_ACCOUNT, "external-open", 1, IMAGE, externalRight), IMAGE, LOST);
        var corrected = track(success(21, EXTERNAL_ACCOUNT, "external-corrected", 1, IMAGE, externalRight), IMAGE, LOST);
        correct(corrected.use().attemptId());

        jdbc.update("""
                INSERT INTO marketing_department_channel_grant(account_id,actor_user_id,operation,binding_version,active,assigned_by)
                VALUES (?,21,'PUBLISH',1,1,1),(?,22,'PUBLISH',1,1,1),(?,21,'PUBLISH',1,1,1)
                """, INTERNAL_ACCOUNT, INTERNAL_ACCOUNT, EXTERNAL_ACCOUNT);

        var mapper = new ObjectMapper();
        var authority = new DepartmentPublicationAuthority(jdbc, mapper);
        var beans = new org.springframework.beans.factory.support.StaticListableBeanFactory();
        var query = new PublicationLossQuery(ledger, authority, beans.getBeanProvider(PublicationLossWorker.ConfirmedFollowUp.class));
        var keys = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var filter = new AuthzIngressFilter("/marketing", "marketing-content-service", AuthzContract.MAX_BODY_BYTES,
                java.util.Map.of("fixture-auth", ServiceIdentityCrypto.encodePublicKey(keys.getPublic())));
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(new PublicationLossController(query))
                .setControllerAdvice(new AuthzRestExceptionHandler()).addFilters(filter).build();
        var http = org.springframework.test.web.servlet.result.MockMvcResultMatchers.status();
        String base = "/marketing/publication/handoff-inventory/open-losses?accountId=";
        String sitePath = base + INTERNAL_ACCOUNT + "&limit=1";
        var itemId = org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.items[0].lossId");
        var itemStatus = org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.items[0].status");
        var empty = org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.items").isEmpty();
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(sitePath)).andExpect(http.isUnauthorized());
        mvc.perform(signedRead(sitePath, 21, 9, keys)).andExpect(http.isForbidden());
        mvc.perform(signedRead(sitePath, 99, 8, keys)).andExpect(http.isForbidden());
        String raw = mvc.perform(signedRead(sitePath, 21, 8, keys)).andExpect(http.isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header().string("Cache-Control", "no-store"))
                .andExpect(itemId.value(open.lossId())).andExpect(itemStatus.value("PENDING"))
                .andReturn().getResponse().getContentAsString();
        var result = mapper.readTree(raw).path("data");
        assertThat(result.path("items").size()).isOne();
        assertThat(result.path("nextAfter").isNull() || result.path("nextAfter").isMissingNode()).isTrue();

        String externalPath = base + EXTERNAL_ACCOUNT;
        mvc.perform(signedRead(externalPath, 22, 8, keys)).andExpect(http.isForbidden());
        String manualRaw = mvc.perform(signedRead(externalPath, 21, 8, keys)).andExpect(http.isOk())
                .andExpect(itemId.value(manual.lossId())).andExpect(itemStatus.value("MANUAL_REQUIRED"))
                .andReturn().getResponse().getContentAsString();
        assertThat(mapper.readTree(manualRaw).at("/data/items").size()).isOne();
        assertThat(manualRaw).doesNotContain(POST, externalRight, "targetId", "rightId", "private-session");
        var manualItem = mapper.readTree(manualRaw).at("/data/items/0");
        assertThat(manualItem.path("evidenceStatus").asText()).isEqualTo("RECHECK_REQUIRED");
        assertThat(manualItem.path("receiptId").asText()).isEqualTo(receipt(manual.use().attemptId()));
        var manualHistory = mvc.perform(signedRead("/marketing/publication/losses/" + manual.lossId(), 21, 8, keys))
                .andExpect(http.isOk()).andReturn().getResponse().getContentAsString();
        assertThat(manualItem.path("deadline")).isNotNull().isEqualTo(mapper.readTree(manualHistory).at("/data/deadline"));
        assertThat(manualItem.path("lostAt")).isNotNull().isEqualTo(mapper.readTree(manualHistory).at("/data/lostAt"));
        assertThat(manual.deadline()).isEqualTo(LOST.plus(Duration.ofDays(3))).isBefore(Instant.now());
        String again = mvc.perform(signedRead(externalPath, 21, 8, keys)).andExpect(http.isOk()).andReturn().getResponse().getContentAsString();
        assertThat(mapper.readTree(again).at("/data/items/0")).isEqualTo(manualItem);

        // 即使原授权证据后来无法复核，原案件仍待处理，不把盘点冒充重新确认或办结。
        jdbc.update("UPDATE marketing_publication_right SET approved_at=? WHERE right_id=?", Timestamp.from(LOST), externalRight);
        var unverified = mvc.perform(signedRead(externalPath, 21, 8, keys)).andExpect(http.isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(mapper.readTree(unverified).at("/data/items/0")).isEqualTo(manualItem);

        jdbc.update("UPDATE marketing_department_channel SET binding_version=2 WHERE account_id=?", EXTERNAL_ACCOUNT);
        mvc.perform(signedRead(externalPath, 21, 8, keys)).andExpect(http.isForbidden());
        jdbc.update("UPDATE marketing_department_channel_grant SET binding_version=2 WHERE account_id=?", EXTERNAL_ACCOUNT);
        mvc.perform(signedRead(externalPath, 21, 8, keys)).andExpect(http.isOk()).andExpect(empty);
        assertThat(ledger.find(open.lossId())).contains(open);
        assertThat(ledger.find(done.lossId())).contains(closed);
        assertThat(ledger.find(manual.lossId())).contains(manual);
        assertThat(ledger.find(corrected.lossId())).contains(corrected);
        assertThat(display.removals).isEqualTo(1);
    }

    @Test
    void signedVerificationInventoryIsolatesPublisherAndUsesExactEvidenceWithoutRewritingOriginal() throws Exception {
        Path verificationMigration = Path.of("sql/migrations/20261205_marketing_publication_verification.sql");
        if (!Files.isRegularFile(verificationMigration)) verificationMigration = Path.of("..").resolve(verificationMigration);
        new ResourceDatabasePopulator(new FileSystemResource(verificationMigration)).execute(database);

        String first = attempt(21, EXTERNAL_ACCOUNT, "first", 1, "OUTCOME_UNKNOWN");
        String second = attempt(21, EXTERNAL_ACCOUNT, "second", 1, "OUTCOME_UNKNOWN");
        String foreign = attempt(22, EXTERNAL_ACCOUNT, "foreign", 1, "OUTCOME_UNKNOWN");
        String genericFailure = attempt(21, EXTERNAL_ACCOUNT, "failed", 1, "FAILED");
        for (String separate : List.of(first, foreign, genericFailure)) {
            jdbc.update("UPDATE marketing_publication_delivery_attempt SET content_id=? WHERE attempt_id=?",
                    separate, separate);
        }
        attempt(21, INTERNAL_ACCOUNT, "another-platform", 1, "OUTCOME_UNKNOWN");
        jdbc.update("""
                INSERT INTO marketing_department_channel_grant(account_id,actor_user_id,operation,binding_version,active,assigned_by)
                VALUES (?,21,'PUBLISH',1,1,1),(?,22,'PUBLISH',1,1,1)
                """, EXTERNAL_ACCOUNT, EXTERNAL_ACCOUNT);

        var authority = new DepartmentPublicationAuthority(jdbc, new ObjectMapper());
        var query = new PublicationVerificationQuery(new PublicationTargetHistory(jdbc), authority);
        var keys = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var filter = new AuthzIngressFilter("/marketing", "marketing-content-service", AuthzContract.MAX_BODY_BYTES,
                java.util.Map.of("fixture-auth", ServiceIdentityCrypto.encodePublicKey(keys.getPublic())));
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(
                        new com.bkanent.marketing.controller.PublicationVerificationController(query))
                .setControllerAdvice(new AuthzRestExceptionHandler()).addFilters(filter).build();
        var http = org.springframework.test.web.servlet.result.MockMvcResultMatchers.status();
        var values = org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.items");
        String list = "/marketing/publication/unverified-attempts?accountId=" + EXTERNAL_ACCOUNT;
        String originalReceipt = receipt(first);
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(list)).andExpect(http.isUnauthorized());
        mvc.perform(signedRead(list, 21, 9, keys)).andExpect(http.isForbidden());
        mvc.perform(signedRead(list, 99, 8, keys)).andExpect(http.isForbidden());
        mvc.perform(signedRead(list, 22, 8, keys)).andExpect(http.isOk()).andExpect(values.isArray())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.items[0].attemptId").value(foreign));
        var order = java.util.stream.Stream.of(first, second).sorted().toList();
        var json = new ObjectMapper();
        String page = mvc.perform(signedRead(list + "&limit=1", 21, 8, keys)).andExpect(http.isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header().string("Cache-Control", "no-store"))
                .andReturn().getResponse().getContentAsString();
        assertThat(json.readTree(page).at("/data/items/0/attemptId").asText()).isEqualTo(order.get(0));
        assertThat(json.readTree(page).at("/data/nextAfter").asText()).isEqualTo(order.get(0));
        mvc.perform(signedRead(list + "&after=" + order.get(0), 21, 8, keys)).andExpect(http.isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.items[0].attemptId").value(order.get(1)));

        // 其他版本的导入证据不能核销这次未知回执。
        String positive = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO marketing_publication_delivery_verification (verification_id,attempt_id,attempt_version,previous_status,
                    operator_user_id,task_id,message_id,reason,external_publish_id)
                VALUES (?,?,2,'OUTCOME_UNKNOWN',21,?,'verify','synthetic evidence','synthetic-post')
                """, positive, first, positive);
        assertThat(json.readTree(mvc.perform(signedRead(list + "&limit=1", 21, 8, keys)).andExpect(http.isOk())
                .andReturn().getResponse().getContentAsString())).isEqualTo(json.readTree(page));
        jdbc.update("UPDATE marketing_publication_delivery_verification SET attempt_version=3 WHERE verification_id=?", positive);
        mvc.perform(signedRead(list, 21, 8, keys)).andExpect(http.isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.items[0].attemptId").value(second));
        String negative = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO marketing_publication_delivery_correction(correction_id,attempt_id,attempt_version,previous_status,
                    decision,operator_user_id,task_id,message_id,reason)
                VALUES (?,?,3,'OUTCOME_UNKNOWN','NOT_PUBLISHED',21,?,'verify','synthetic missing')
                """, negative, second, negative);
        mvc.perform(signedRead(list, 21, 8, keys)).andExpect(http.isOk()).andExpect(values.isEmpty());
        assertThat(receipt(first)).isEqualTo(originalReceipt);
        assertThat(attemptStatus(first)).isEqualTo("OUTCOME_UNKNOWN");
        assertThat(attemptStatus(second)).isEqualTo("OUTCOME_UNKNOWN");

        String correctedPath = "/marketing/publication/unlinked-not-published?accountId=" + EXTERNAL_ACCOUNT;
        var match = org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.items[0].correctionId");
        var status = org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.items[0].status");
        mvc.perform(signedRead(correctedPath, 22, 8, keys)).andExpect(http.isOk()).andExpect(values.isEmpty());
        mvc.perform(signedRead(correctedPath, 21, 8, keys)).andExpect(http.isOk())
                .andExpect(match.value(negative)).andExpect(status.value("NOT_PUBLISHED"));
        // 导入冲突证据也不能把已经核实已发的尝试重新列为待办。
        String conflicting = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO marketing_publication_delivery_correction(correction_id,attempt_id,attempt_version,previous_status,
                    decision,operator_user_id,task_id,message_id,reason)
                VALUES (?,?,3,'OUTCOME_UNKNOWN','NOT_PUBLISHED',21,?,'conflict','synthetic conflicting evidence')
                """, conflicting, first, conflicting);
        var visible = json.readTree(mvc.perform(signedRead(correctedPath, 21, 8, keys)).andExpect(http.isOk())
                .andExpect(match.value(negative)).andReturn().getResponse().getContentAsString()).at("/data/items");
        assertThat(visible.size()).isOne();

        // 同稿同账号跨修订不能用旧未发核对覆盖新未知；别的目标既不阻断，也不能替本次作证。
        String later = attempt(21, EXTERNAL_ACCOUNT, "later", 2, "OUTCOME_UNKNOWN");
        jdbc.update("UPDATE marketing_publication_delivery_attempt SET content_revision=4 WHERE attempt_id=?", later);
        mvc.perform(signedRead(list, 21, 8, keys)).andExpect(http.isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.items[0].attemptId").value(later));
        mvc.perform(signedRead(correctedPath, 21, 8, keys)).andExpect(http.isOk()).andExpect(values.isEmpty());
        String stale = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO marketing_publication_delivery_correction(correction_id,attempt_id,attempt_version,previous_status,
                    decision,operator_user_id,task_id,message_id,reason)
                VALUES (?,?,2,'OUTCOME_UNKNOWN','NOT_PUBLISHED',21,?,'verify','synthetic stale evidence')
                """, stale, later, stale);
        mvc.perform(signedRead(correctedPath, 21, 8, keys)).andExpect(http.isOk()).andExpect(values.isEmpty());
        String laterPositive = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO marketing_publication_delivery_verification(verification_id,attempt_id,attempt_version,previous_status,
                    operator_user_id,task_id,message_id,reason,external_publish_id)
                VALUES (?,?,3,'OUTCOME_UNKNOWN',21,?,'verify','private synthetic reason','other-synthetic-post')
                """, laterPositive, later, laterPositive);
        mvc.perform(signedRead(list, 21, 8, keys)).andExpect(http.isOk()).andExpect(values.isEmpty());
        mvc.perform(signedRead(correctedPath, 21, 8, keys)).andExpect(http.isOk()).andExpect(values.isEmpty());
        assertThat(attemptStatus(later)).isEqualTo("OUTCOME_UNKNOWN");

        // 只准确绑定本次未发核对；其他目标回执不能覆盖，同目标普通失败仍挡住。
        jdbc.update("UPDATE marketing_publication_delivery_attempt SET content_id='other-target' WHERE attempt_id=?", later);
        jdbc.update("UPDATE marketing_publication_delivery_attempt SET content_id='draft' WHERE attempt_id=?", genericFailure);
        mvc.perform(signedRead(correctedPath, 21, 8, keys)).andExpect(http.isOk()).andExpect(values.isEmpty());
        jdbc.update("UPDATE marketing_publication_delivery_attempt SET content_id=? WHERE attempt_id=?", genericFailure, genericFailure);
        String readBack = mvc.perform(signedRead(correctedPath, 21, 8, keys)).andExpect(http.isOk())
                .andExpect(match.value(negative)).andReturn().getResponse().getContentAsString();
        assertThat(readBack).doesNotContain("private synthetic reason", "other-synthetic-post", "synthetic missing");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_attempt", Integer.class)).isEqualTo(6);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_correction", Integer.class)).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_verification", Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_resend", Integer.class)).isZero();

        String linked = attempt(21, EXTERNAL_ACCOUNT, "linked-but-failed", 2, "FAILED");
        jdbc.update("UPDATE marketing_publication_delivery_attempt SET content_id='other-target' WHERE attempt_id=?", linked);
        jdbc.update("INSERT INTO marketing_publication_delivery_resend(correction_id,attempt_id,confirmation_hash) VALUES (?,?,?)",
                negative, linked, "d".repeat(64));
        mvc.perform(signedRead(correctedPath, 21, 8, keys)).andExpect(http.isOk()).andExpect(values.isEmpty());
        mvc.perform(signedRead(correctedPath, 21, 8, keys)).andExpect(http.isOk()).andExpect(values.isEmpty());
        assertThat(attemptStatus(second)).isEqualTo("OUTCOME_UNKNOWN");
        assertThat(attemptStatus(linked)).isEqualTo("FAILED");

        jdbc.update("UPDATE marketing_department_channel SET binding_version=2 WHERE account_id=?", EXTERNAL_ACCOUNT);
        mvc.perform(signedRead(correctedPath, 21, 8, keys)).andExpect(http.isForbidden());
        mvc.perform(signedRead(list, 21, 8, keys)).andExpect(http.isForbidden());
        jdbc.update("UPDATE marketing_department_channel_grant SET binding_version=2 WHERE account_id=?", EXTERNAL_ACCOUNT);
        mvc.perform(signedRead(list, 22, 8, keys)).andExpect(http.isOk()).andExpect(values.isEmpty());
    }

    @Test
    void signedWaitingPlansSeparateLoginFromConfirmationAndRecheckRightsWithoutCallingChannel() throws Exception {
        String right = waitingFixture();
        var now = System.currentTimeMillis();
        seedWaitingPlan("confirm", "WAITING_CONFIRM", now + 600000, right, true);
        seedWaitingPlan("login", "WAITING_LOGIN", now + 600000, right, true);
        seedWaitingPlan("expired", "WAITING_CONFIRM", now - 10000, right, true);
        seedWaitingPlan("legacy", "WAITING_CONFIRM", now + 600000, right, false);

        var mapper = new ObjectMapper();
        var keys = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var mvc = waitingMvc(mapper, keys);
        var http = org.springframework.test.web.servlet.result.MockMvcResultMatchers.status();
        var path = "/marketing/publication/waiting-plans?accountId=" + EXTERNAL_ACCOUNT;
        var match = org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.items");
        mvc.perform(signedRead(path, 99, 8, keys)).andExpect(http.isForbidden());
        mvc.perform(signedRead(path, 21, 9, keys)).andExpect(http.isForbidden());
        mvc.perform(signedRead(path, 22, 8, keys)).andExpect(http.isOk()).andExpect(match.isEmpty());
        var one = mvc.perform(signedRead(path + "&limit=1", 21, 8, keys)).andExpect(http.isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header().string("Cache-Control", "no-store"))
                .andReturn().getResponse().getContentAsString();
        assertThat(one).doesNotContain("sensitive-qr", "private-session", "rightIds");
        var first = mapper.readTree(one).path("data");
        assertThat(first.at("/items/0/status").asText()).isEqualTo("WAITING_CONFIRM");
        assertThat(first.path("nextAfter").asText()).isEqualTo("confirm");
        var following = mvc.perform(signedRead(path + "&after=confirm", 21, 8, keys)).andExpect(http.isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(mapper.readTree(following).at("/data/items/0/status").asText()).isEqualTo("WAITING_LOGIN");

        jdbc.update("UPDATE marketing_publication_right SET revoked_at=? WHERE right_id=?", Timestamp.from(LOST), right);
        // A replacement grant does not revive the frozen right of an old plan.
        right(EXTERNAL_ACCOUNT, IMAGE, LOST.plusSeconds(1), null);
        var changed = mvc.perform(signedRead(path, 21, 8, keys)).andExpect(http.isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(mapper.readTree(changed).at("/data/items").valueStream().map(row -> row.path("status").asText()).toList())
                .containsExactly("RECHECK_REQUIRED", "RECHECK_REQUIRED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_workflow_receipt", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_attempt", Integer.class)).isZero();

        attempt(21, EXTERNAL_ACCOUNT, "already-attempted", 1, "OUTCOME_UNKNOWN");
        mvc.perform(signedRead(path, 21, 8, keys)).andExpect(http.isOk()).andExpect(match.isEmpty());
        jdbc.update("UPDATE marketing_department_channel SET binding_version=2 WHERE account_id=?", EXTERNAL_ACCOUNT);
        mvc.perform(signedRead(path, 21, 8, keys)).andExpect(http.isForbidden());
    }

    @Test
    void signedWaitingResendsRespectExactOriginalOutcomeAndDoNotCreateAnAttempt() throws Exception {
        String right = waitingFixture();
        applyMigration("20261205_marketing_publication_verification.sql");
        long expiry = System.currentTimeMillis() + 600000;
        for (String id : List.of("active", "a-expired", "a-old", "a-foreign", "a-stale", "scan")) {
            seedWaitingPlan(id, id.equals("scan") ? "WAITING_LOGIN" : "WAITING_CONFIRM",
                    id.equals("a-expired") ? expiry - 700000 : expiry, right, true);
        }
        String original = attempt(21, EXTERNAL_ACCOUNT, "original", 1, "OUTCOME_UNKNOWN");
        jdbc.update("UPDATE marketing_publication_delivery_attempt SET content_revision=2 WHERE attempt_id=?", original);
        String correction = correct(original);
        jdbc.update("UPDATE marketing_publication_delivery_correction SET previous_status='OUTCOME_UNKNOWN' WHERE correction_id=?",
                correction);
        String foreign = attempt(22, EXTERNAL_ACCOUNT, "different-publisher", 1, "SUCCEEDED");
        String foreignCorrection = correct(foreign);
        String stale = attempt(21, EXTERNAL_ACCOUNT, "old-binding", 1, "SUCCEEDED");
        jdbc.update("UPDATE marketing_publication_delivery_attempt SET binding_version=2 WHERE attempt_id=?", stale);
        String staleCorrection = correct(stale);
        for (String id : List.of("active", "a-expired", "scan")) {
            jdbc.update("INSERT INTO marketing_publication_resend_origin VALUES (?,?)", id, correction);
        }
        jdbc.update("INSERT INTO marketing_publication_resend_origin VALUES ('a-foreign',?)", foreignCorrection);
        jdbc.update("INSERT INTO marketing_publication_resend_origin VALUES ('a-stale',?)", staleCorrection);

        var mapper = new ObjectMapper();
        var keys = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var mvc = waitingMvc(mapper, keys);
        var http = org.springframework.test.web.servlet.result.MockMvcResultMatchers.status();
        var match = org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.items");
        var path = "/marketing/publication/waiting-resend-plans?accountId=" + EXTERNAL_ACCOUNT;
        mvc.perform(signedRead(path, 99, 8, keys)).andExpect(http.isForbidden());
        mvc.perform(signedRead(path, 21, 9, keys)).andExpect(http.isForbidden());
        mvc.perform(signedRead(path, 22, 8, keys)).andExpect(http.isOk()).andExpect(match.isEmpty());
        mvc.perform(signedRead("/marketing/publication/waiting-plans?accountId=" + EXTERNAL_ACCOUNT, 21, 8, keys))
                .andExpect(http.isOk()).andExpect(match.isEmpty());
        var page = mvc.perform(signedRead(path + "&limit=1", 21, 8, keys)).andExpect(http.isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header().string("Cache-Control", "no-store"))
                .andReturn().getResponse().getContentAsString();
        assertThat(page).doesNotContain("sensitive-qr", "private-session", "confirmed missing", "rightIds");
        var data = mapper.readTree(page).path("data");
        assertThat(data.at("/items/0/status").asText()).isEqualTo("WAITING_CONFIRM");
        assertThat(data.at("/items/0/correctionId").asText()).isEqualTo(correction);
        assertThat(data.at("/items/0/contentRevision").asLong()).isEqualTo(3);
        assertThat(data.path("nextAfter").asText()).isEqualTo("active");
        mvc.perform(signedRead(path + "&after=active", 21, 8, keys)).andExpect(http.isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.items[0].status")
                        .value("WAITING_LOGIN"));

        jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=8");
        mvc.perform(signedRead(path, 21, 8, keys)).andExpect(http.isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.items[0].status")
                        .value("RECHECK_REQUIRED"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_workflow_receipt", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_attempt", Integer.class)).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_resend", Integer.class)).isZero();
        assertThat(attemptStatus(original)).isEqualTo("OUTCOME_UNKNOWN");

        String positive = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO marketing_publication_delivery_verification(verification_id,attempt_id,attempt_version,previous_status,
                    operator_user_id,task_id,message_id,reason,external_publish_id)
                VALUES (?,?,2,'OUTCOME_UNKNOWN',21,?,'verify','synthetic evidence','synthetic-post')
                """, positive, original, positive);
        mvc.perform(signedRead(path, 21, 8, keys)).andExpect(http.isOk()).andExpect(match.isNotEmpty());
        jdbc.update("UPDATE marketing_publication_delivery_verification SET attempt_version=3 WHERE verification_id=?", positive);
        mvc.perform(signedRead(path, 21, 8, keys)).andExpect(http.isOk()).andExpect(match.isEmpty());
        jdbc.update("DELETE FROM marketing_publication_delivery_verification WHERE verification_id=?", positive);
        String newer = attempt(21, EXTERNAL_ACCOUNT, "other-revision", 1, "FAILED");
        jdbc.update("UPDATE marketing_publication_delivery_attempt SET content_revision=4 WHERE attempt_id=?", newer);
        mvc.perform(signedRead(path, 21, 8, keys)).andExpect(http.isOk()).andExpect(match.isEmpty());
        String newerCorrection = correct(newer);
        jdbc.update("UPDATE marketing_publication_delivery_correction SET previous_status='FAILED' WHERE correction_id=?",
                newerCorrection);
        mvc.perform(signedRead(path, 21, 8, keys)).andExpect(http.isOk()).andExpect(match.isNotEmpty());
        jdbc.update("INSERT INTO marketing_publication_delivery_resend VALUES (?,?,?)", correction, newer, CONTENT_HASH);
        mvc.perform(signedRead(path, 21, 8, keys)).andExpect(http.isOk()).andExpect(match.isEmpty());
        jdbc.update("UPDATE marketing_department_channel SET binding_version=2 WHERE account_id=?", EXTERNAL_ACCOUNT);
        mvc.perform(signedRead(path, 21, 8, keys)).andExpect(http.isForbidden());
    }

    @Test
    void signedHandoffInventoryPaginatesFirstAndResendPlansTogetherWithoutPublishing() throws Exception {
        String resendRight = waitingFixture();
        applyMigration("20261205_marketing_publication_verification.sql");
        long expiry = System.currentTimeMillis() + 600000;
        String firstRight = scopedRight(EXTERNAL_ACCOUNT, 1, "first-draft", 3, CONTENT_HASH, IMAGE, 7, IMAGE_HASH,
                PURPOSE, APPROVED, null);
        seedWaitingPlan("a-confirm", "WAITING_CONFIRM", expiry, firstRight, true);
        seedWaitingPlan("a-expired", "WAITING_LOGIN", expiry - 700000, firstRight, true);
        seedWaitingPlan("a-legacy", "WAITING_CONFIRM", expiry, firstRight, false);
        seedWaitingPlan("b-unknown-first", "WAITING_CONFIRM", expiry, resendRight, true);
        seedWaitingPlan("c-wrong-binding", "WAITING_CONFIRM", expiry, firstRight, true);
        seedWaitingPlan("z-scan", "WAITING_LOGIN", expiry, resendRight, true);
        jdbc.update("UPDATE marketing_publication_plan_image_ref SET content_id='first-draft' WHERE task_id IN ('a-confirm','a-expired','c-wrong-binding')");
        jdbc.update("UPDATE marketing_publication_plan_image_ref SET binding_version=3 WHERE task_id='c-wrong-binding'");
        String original = attempt(21, EXTERNAL_ACCOUNT, "prior", 1, "OUTCOME_UNKNOWN");
        String correction = correct(original);
        jdbc.update("UPDATE marketing_publication_delivery_correction SET previous_status='OUTCOME_UNKNOWN' WHERE correction_id=?", correction);
        jdbc.update("INSERT INTO marketing_publication_resend_origin VALUES (?,?)", "z-scan", correction);

        var mapper = new ObjectMapper();
        var keys = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var mvc = waitingMvc(mapper, keys);
        var http = org.springframework.test.web.servlet.result.MockMvcResultMatchers.status();
        var header = org.springframework.test.web.servlet.result.MockMvcResultMatchers.header();
        var empty = org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.items").isEmpty();
        String endpoint = "/marketing/publication/handoff-inventory/waiting-plans?accountId=" + EXTERNAL_ACCOUNT;
        mvc.perform(signedRead(endpoint, 99, 8, keys)).andExpect(http.isForbidden());
        mvc.perform(signedRead(endpoint, 21, 9, keys)).andExpect(http.isForbidden());
        mvc.perform(signedRead(endpoint, 22, 8, keys)).andExpect(http.isOk()).andExpect(empty);
        mvc.perform(signedRead(endpoint.replace("accountId=" + EXTERNAL_ACCOUNT, "accountId=99999"), 21, 8, keys))
                .andExpect(http.isForbidden());
        mvc.perform(signedRead(endpoint + "&limit=51", 21, 8, keys)).andExpect(http.isBadRequest());

        String raw = mvc.perform(signedRead(endpoint + "&limit=1", 21, 8, keys)).andExpect(http.isOk())
                .andExpect(header.string("Cache-Control", "no-store")).andReturn().getResponse().getContentAsString();
        assertThat(raw).doesNotContain("sensitive-qr", "private-session", "rightIds", "runId", "correctionId", "snapshotHash");
        var first = mapper.readTree(raw).path("data");
        assertThat(first.path("scope").asText()).isEqualTo("OWNED_CURRENT_CHANNEL_WAITING_PLANS");
        assertThat(first.path("nextAfter").asText()).isEqualTo("a-confirm");
        assertThat(first.at("/items/0/taskId").asText()).isEqualTo("a-confirm");
        assertThat(first.at("/items/0/planId").asText()).isEqualTo("plan-a-confirm");
        assertThat(first.at("/items/0/kind").asText()).isEqualTo("FIRST_PUBLICATION");
        assertThat(first.at("/items/0/status").asText()).isEqualTo("WAITING_CONFIRM");
        var second = mapper.readTree(mvc.perform(signedRead(endpoint + "&after=a-confirm&limit=1", 21, 8, keys))
                .andExpect(http.isOk()).andReturn().getResponse().getContentAsString()).path("data");
        assertThat(second.path("items").size()).isOne();
        assertThat(second.has("nextAfter")).isFalse();
        assertThat(second.at("/items/0/taskId").asText()).isEqualTo("z-scan");
        assertThat(second.at("/items/0/contentRevision").asLong()).isEqualTo(3);
        assertThat(second.at("/items/0/kind").asText()).isEqualTo("LINKED_RESEND");
        assertThat(second.at("/items/0/status").asText()).isEqualTo("WAITING_LOGIN");

        // 新版本出现未知结果，旧未发核对不能将整个目标误列为可重发。
        String conflict = attempt(21, EXTERNAL_ACCOUNT, "new-result-unknown", 2, "OUTCOME_UNKNOWN");
        jdbc.update("UPDATE marketing_publication_delivery_attempt SET content_revision=4 WHERE attempt_id=?", conflict);
        mvc.perform(signedRead(endpoint + "&after=a-confirm", 21, 8, keys)).andExpect(http.isOk()).andExpect(empty);
        jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=8");
        var status = org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.items[0].status");
        mvc.perform(signedRead(endpoint, 21, 8, keys)).andExpect(http.isOk()).andExpect(status.value("RECHECK_REQUIRED"));
        jdbc.update("UPDATE marketing_department_channel SET binding_version=2 WHERE account_id=?", EXTERNAL_ACCOUNT);
        mvc.perform(signedRead(endpoint, 21, 8, keys)).andExpect(http.isForbidden());
        jdbc.update("UPDATE marketing_department_channel_grant SET binding_version=2 WHERE account_id=?", EXTERNAL_ACCOUNT);
        mvc.perform(signedRead(endpoint, 21, 8, keys)).andExpect(http.isOk()).andExpect(empty);

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_workflow_receipt", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_attempt", Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_resend", Integer.class)).isZero();
        assertThat(attemptStatus(original)).isEqualTo("OUTCOME_UNKNOWN");
        assertThat(attemptStatus(conflict)).isEqualTo("OUTCOME_UNKNOWN");
    }

    @Test
    void queueWaitingInventoryKeepsRealOwnerDepartmentAndCurrentBindingScope() throws Exception {
        String right = waitingFixture();
        applyMigration("20261205_marketing_publication_verification.sql");
        long expires = Instant.now().plusSeconds(60).toEpochMilli();
        seedWaitingPlan("original-queue", "WAITING_CONFIRM", expires, right, true);
        seedWaitingPlan("legacy-channel", "WAITING_CONFIRM", expires, right, true);
        jdbc.update("UPDATE marketing_publication_plan_image_ref SET platform='PUBLICATION_MQ' WHERE task_id='original-queue'");
        var mapper = new ObjectMapper();
        var keys = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var query = new PublicationWaitingQuery(jdbc, new DepartmentPublicationAuthority(jdbc, mapper), mapper);
        try (var scope = waitingScope(21, 8, keys)) {
            assertThat(query.queueInventory(EXTERNAL_ACCOUNT, "", 10).items())
                    .extracting(PublicationWaitingQuery.QueueItem::taskId).containsExactly("original-queue");
            assertThat(query.inventory(EXTERNAL_ACCOUNT, "", 10).items())
                    .extracting(PublicationWaitingQuery.InventoryItem::taskId).containsExactly("legacy-channel");
        }
        try (var scope = waitingScope(22, 8, keys)) {
            assertThat(query.queueInventory(EXTERNAL_ACCOUNT, "", 10).items()).isEmpty();
        }
        try (var scope = waitingScope(21, 9, keys)) {
            assertThatThrownBy(() -> query.queueInventory(EXTERNAL_ACCOUNT, "", 10))
                    .isInstanceOf(AuthzException.class);
        }
        // 绑定变更前的计划仍保留原账，但不返回给新绑定的读者。
        jdbc.update("UPDATE marketing_department_channel SET binding_version=2 WHERE account_id=?", EXTERNAL_ACCOUNT);
        jdbc.update("UPDATE marketing_department_channel_grant SET binding_version=2 WHERE account_id=?", EXTERNAL_ACCOUNT);
        try (var scope = waitingScope(21, 8, keys)) {
            assertThat(query.queueInventory(EXTERNAL_ACCOUNT, "", 10).items()).isEmpty();
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_workflow", Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_attempt", Integer.class)).isZero();
    }

    private static AuthzRequestScope.Scope waitingScope(long actor, long department, java.security.KeyPair keys) {
        String path = "/marketing/_fixture/waiting-queue-inventory";
        var request = signedRead(path, actor, department, keys).buildRequest(new org.springframework.mock.web.MockServletContext());
        var binding = AuthzWireCodec.decodeBinding(request.getHeader(AuthzTransportHeaders.REQUEST_BINDING_HEADER));
        var response = AuthzWireCodec.decodeResponse(request.getHeader(AuthzTransportHeaders.RESPONSE_HEADER));
        return AuthzRequestScope.verifyAndOpen(response, binding, "fixture-read", "marketing-content-service",
                "GET", path, null, new byte[0], java.util.Map.of("fixture-auth", keys.getPublic()), Instant.now());
    }

    private void applyMigration(String filename) {
        Path path = Path.of("sql/migrations").resolve(filename);
        if (!Files.isRegularFile(path)) path = Path.of("..").resolve(path);
        new ResourceDatabasePopulator(new FileSystemResource(path)).execute(database);
    }

    private String waitingFixture() {
        migration("workflow");
        applyMigration("20261209_marketing_publication_resend_origin.sql");
        Path imageUpdate = Path.of("sql/migrations/20261205_marketing_publication_image_update.sql");
        if (!Files.isRegularFile(imageUpdate)) imageUpdate = Path.of("..").resolve(imageUpdate);
        new ResourceDatabasePopulator(new FileSystemResource(imageUpdate)).execute(database);
        jdbc.execute("""
                CREATE TABLE marketing_draft_image_publication (image_uuid CHAR(36) PRIMARY KEY,
                    image_revision BIGINT NOT NULL,image_hash CHAR(64) NOT NULL)
                """);
        jdbc.update("INSERT INTO marketing_draft_image_publication VALUES (?,7,?)", IMAGE, IMAGE_HASH);
        jdbc.update("""
                INSERT INTO marketing_department_channel_grant(account_id,actor_user_id,operation,binding_version,active,assigned_by)
                VALUES (?,21,'PUBLISH',1,1,1),(?,22,'PUBLISH',1,1,1)
                """, EXTERNAL_ACCOUNT, EXTERNAL_ACCOUNT);
        return right(EXTERNAL_ACCOUNT, IMAGE, APPROVED, null);
    }

    private org.springframework.test.web.servlet.MockMvc waitingMvc(ObjectMapper mapper, java.security.KeyPair keys) {
        var authority = new DepartmentPublicationAuthority(jdbc, mapper);
        var query = new PublicationWaitingQuery(jdbc, authority, mapper);
        var filter = new AuthzIngressFilter("/marketing", "marketing-content-service", AuthzContract.MAX_BODY_BYTES,
                java.util.Map.of("fixture-auth", ServiceIdentityCrypto.encodePublicKey(keys.getPublic())));
        return org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(
                        new com.bkanent.marketing.controller.PublicationWaitingController(query))
                .setControllerAdvice(new AuthzRestExceptionHandler()).addFilters(filter).build();
    }

    private void seedWaitingPlan(String id, String stage, long expires, String right, boolean normalized) {
        jdbc.update("""
                INSERT INTO marketing_publication_workflow(task_id,actor_user_id,department_id,run_id,session_id,stage,
                  frozen_state_json,wait_json,expires_ms) VALUES (?,21,8,?,'private-session',?,?,?,?)
                """, id, "run-" + id, stage, "{\"rightIds\":[\"" + right + "\"]}", "{\"qrRef\":\"sensitive-qr\"}", expires);
        if (!normalized) return;
        jdbc.update("""
                INSERT INTO marketing_publication_plan_image_ref(task_id,image_uuid,image_revision,image_hash,content_id,
                  content_revision,content_hash,actor_user_id,department_id,platform,account_id,binding_version,
                  plan_id,plan_version,snapshot_hash) VALUES (?,?,7,?,'draft',3,?,21,8,'XIAOHONGSHU',?,1,?,1,?)
                """, id, IMAGE, IMAGE_HASH, CONTENT_HASH, EXTERNAL_ACCOUNT, "plan-" + id, "c".repeat(64));
    }

    static org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder signedRead(String url, long actor,
            long department, java.security.KeyPair keys) {
        var uri = java.net.URI.create(url);
        String path = uri.getPath(), service = "marketing-content-service", token = "fixture-read", key = "fixture-auth";
        long now = Instant.now().getEpochSecond();
        byte[] nonceBytes = new byte[32];
        new java.security.SecureRandom().nextBytes(nonceBytes);
        String nonce = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(nonceBytes);
        String body = AuthzCanonicalHash.bodyHash(new byte[0]);
        var binding = new RequestBinding("gateway", service, "GET", path, path, AuthzWireCodec.parseQuery(uri.getRawQuery()),
                UUID.randomUUID().toString(), null, null, body, body, nonce, now, now + 60);
        var operations = List.of(CampaignAuthorizationService.PLAN_CONFIRM);
        var identities = java.util.Map.of(AuthzContract.DEPARTMENT_IDENTITY, department);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot(Long.toString(actor), 1, 1, false,
                AuthzOperationPolicy.requiredPermissions(operations), null, identities, AuthzContract.ALGORITHM, key, null),
                keys.getPrivate());
        String digest = AuthzCanonicalHash.snapshotHash(snapshot);
        var context = AuthzSignature.sign(new AuthorizationContext(Long.toString(actor), 1, 0, digest,
                AuthzOperationPolicy.contextOperations(operations), service, binding.requestId(), null, null, body,
                AuthzCanonicalHash.resolveRequestHash(token, binding), nonce, now, now + 60, now + 300, identities,
                AuthzContract.ALGORITHM, key, null), keys.getPrivate());
        var freshness = AuthzSignature.sign(new AuthzFreshness(Long.toString(actor), 1, 0, AuthorizationStatus.ACTIVE, digest,
                now, now + 30, nonce, AuthzContract.ALGORITHM, key, null), keys.getPrivate());
        return org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(uri)
                .header("Authorization", "Bearer " + token)
                .header(AuthzTransportHeaders.REQUEST_BINDING_HEADER, AuthzWireCodec.encodeBinding(binding))
                .header(AuthzTransportHeaders.RESPONSE_HEADER, AuthzWireCodec.encodeResponse(new AuthzResponse(snapshot, context, freshness)));
    }

    @Test
    void publisherHistoryScopesBeforePaginationAndOmitsCorrectedNotPublishedAttempts() {
        String ownRight = right(INTERNAL_ACCOUNT, IMAGE, APPROVED, LOST);
        String otherRight = right(EXTERNAL_ACCOUNT, IMAGE, APPROVED, LOST);
        String ownAttempt = success(21, INTERNAL_ACCOUNT, "own", 1, IMAGE, ownRight);
        var first = track(ownAttempt, IMAGE, LOST);
        var second = track(success(21, INTERNAL_ACCOUNT, "own-second", 2, IMAGE, ownRight), IMAGE, LOST);
        track(success(51, INTERNAL_ACCOUNT, "other-publisher", 3, IMAGE, ownRight), IMAGE, LOST);
        track(success(21, EXTERNAL_ACCOUNT, "other-channel", 4, IMAGE, otherRight), IMAGE, LOST);
        String corrected = success(21, INTERNAL_ACCOUNT, "corrected", 5, IMAGE, ownRight);
        var correctedLoss = track(corrected, IMAGE, LOST);
        correct(corrected);

        var expected = java.util.stream.Stream.of(first, second)
                .sorted(java.util.Comparator.comparing(PublicationRightsDispositionLedger.Loss::lossId)).toList();
        assertThat(ledger.listPublisherHistory(21, 8, INTERNAL_ACCOUNT, 1, ON_SITE, "", 1)).containsExactly(expected.get(0));
        assertThat(ledger.listPublisherHistory(21, 8, INTERNAL_ACCOUNT, 1, ON_SITE, expected.get(0).lossId(), 1))
                .containsExactly(expected.get(1));
        assertThat(ledger.listPublisherHistory(21, 9, INTERNAL_ACCOUNT, 1, ON_SITE, "", 5)).isEmpty();
        assertThat(ledger.listPublisherHistory(21, 8, INTERNAL_ACCOUNT, 2, ON_SITE, "", 5)).isEmpty();
        assertThat(ledger.find(correctedLoss.lossId())).contains(correctedLoss);
    }

    @Test
    void deadlineIsThreeElapsedDaysAndOnlyExactAffectedItemOrIndivisibleVersionMayBeHidden() {
        String grant = right(INTERNAL_ACCOUNT, IMAGE, APPROVED, LOST);
        String otherRight = right(INTERNAL_ACCOUNT, OTHER_IMAGE, APPROVED, null);
        String original = success(21, INTERNAL_ACCOUNT, "plan-a", 1, IMAGE, grant);
        addUse(original, OTHER_IMAGE, otherRight);
        String indivisible = success(33, INTERNAL_ACCOUNT, "plan-b", 8, IMAGE, grant);
        var loss = track(original, IMAGE, LOST);
        var indivisibleLoss = track(indivisible, IMAGE, LOST);
        var display = new OnSiteStub(EXACT_IMAGE);
        assertThat(tx(() -> ledger.disposeDue(loss.lossId(), loss.deadline().minusNanos(1000), display))).contains(loss);
        assertThat(display.inspections).isZero();
        var removed = tx(() -> ledger.disposeDue(loss.lossId(), loss.deadline(), display)).orElseThrow();
        assertThat(removed.status()).isEqualTo(IMAGE_REMOVED);
        assertThat(removed.dispositionEvidence()).isEqualTo("local-display-change");
        assertThat(display.removedUse).isEqualTo(loss.use());
        assertThat(display.removedUse.imageUuid()).isNotEqualTo(OTHER_IMAGE);
        assertThat(tx(() -> ledger.disposeDue(loss.lossId(), loss.deadline().plusSeconds(1), display))).isEmpty();
        assertThat(display.removals).isEqualTo(1);
        var whole = new OnSiteStub(EXACT_INDIVISIBLE_VERSION);
        assertThat(tx(() -> ledger.disposeDue(indivisibleLoss.lossId(), indivisibleLoss.deadline(), whole)).orElseThrow().status())
                .isEqualTo(VERSION_RETAINED_HIDDEN);
        assertThat(whole.removedUse).isEqualTo(indivisibleLoss.use());
        assertThat(attemptStatus(original)).isEqualTo("SUCCEEDED");
        assertThat(ledger.findExactUse(original, IMAGE)).contains(loss.use());
        assertThat(ledger.findExactUse(original, OTHER_IMAGE)).isPresent();
    }

    @Test
    void compliantReplacementUnknownAndLostCasNeverRemoveTheNewDisplayOrClaimSuccess() {
        String grant = right(INTERNAL_ACCOUNT, IMAGE, APPROVED, LOST);
        var first = track(success(21, INTERNAL_ACCOUNT, "plan-a", 1, IMAGE, grant), IMAGE, LOST);
        var second = track(success(21, INTERNAL_ACCOUNT, "plan-b", 1, IMAGE, grant), IMAGE, LOST);
        var third = track(success(21, INTERNAL_ACCOUNT, "plan-c", 1, IMAGE, grant), IMAGE, LOST);
        var replaced = new OnSiteStub(COMPLIANT_REPLACEMENT);
        assertThat(tx(() -> ledger.disposeDue(first.lossId(), first.deadline(), replaced)).orElseThrow().status())
                .isEqualTo(PublicationRightsDispositionLedger.Status.COMPLIANT_REPLACEMENT);
        assertThat(replaced.removals).isZero();
        var unknown = new OnSiteStub(UNKNOWN);
        assertThat(tx(() -> ledger.disposeDue(second.lossId(), second.deadline(), unknown))).contains(second);
        assertThat(unknown.removals).isZero();
        var stale = new OnSiteStub(EXACT_IMAGE);
        stale.evidence = Optional.empty();
        assertThat(tx(() -> ledger.disposeDue(third.lossId(), third.deadline(), stale))).contains(third);
        assertThat(stale.removals).isOne();
        assertThat(ledger.find(third.lossId())).contains(third);
    }

    @Test
    void displayWriteAndDispositionReceiptRollBackTogether() {
        String grant = right(INTERNAL_ACCOUNT, IMAGE, APPROVED, LOST);
        String attempt = success(21, INTERNAL_ACCOUNT, "plan-a", 1, IMAGE, grant);
        var loss = track(attempt, IMAGE, LOST);
        jdbc.execute("CREATE TABLE test_display(attempt_id CHAR(36) PRIMARY KEY, visible BOOLEAN NOT NULL)");
        jdbc.update("INSERT INTO test_display VALUES (?,TRUE)", attempt);
        var display = new PublicationRightsDispositionLedger.OnSiteDisplay() {
            @Override
            public PublicationRightsDispositionLedger.DisplayObservation inspect(PublicationRightsDispositionLedger.ExactUse use) {
                return new PublicationRightsDispositionLedger.DisplayObservation(EXACT_IMAGE, BUTTON, null);
            }

            @Override
            public Optional<String> removeExact(PublicationRightsDispositionLedger.ExactUse use,
                                                PublicationRightsDispositionLedger.DisplayObservation observed) {
                assertThat(jdbc.update("UPDATE test_display SET visible=FALSE WHERE attempt_id=? AND visible=TRUE",
                        use.attemptId())).isEqualTo(1);
                return Optional.of("local-display-change");
            }
        };
        assertThrows(IllegalStateException.class, () -> tx(() -> {
            assertThat(ledger.disposeDue(loss.lossId(), loss.deadline(), display).orElseThrow().status()).isEqualTo(IMAGE_REMOVED);
            throw new IllegalStateException("caller rolled the transaction back");
        }));
        assertThat(jdbc.queryForObject("SELECT visible FROM test_display WHERE attempt_id=?", Boolean.class, attempt)).isTrue();
        assertThat(ledger.find(loss.lossId())).contains(loss);
        assertThat(tx(() -> ledger.disposeDue(loss.lossId(), loss.deadline(), display)).orElseThrow().status()).isEqualTo(IMAGE_REMOVED);
        assertThat(jdbc.queryForObject("SELECT visible FROM test_display WHERE attempt_id=?", Boolean.class, attempt)).isFalse();
    }

    @Test
    void noTrackWhenOriginalIntervalCannotProveCoverageAtTheSuccessfulReceipt() {
        String revokedBeforeReceipt = right(INTERNAL_ACCOUNT, IMAGE, APPROVED, PUBLISHED.minusSeconds(1));
        String attempt = success(21, INTERNAL_ACCOUNT, "plan-a", 1, IMAGE, revokedBeforeReceipt);
        assertThat(tx(() -> ledger.trackFromHistory(attempt, IMAGE, LOST))).isEmpty();
        String absent = success(21, INTERNAL_ACCOUNT, "plan-a", 2, IMAGE, UUID.randomUUID().toString());
        assertThat(tx(() -> ledger.trackFromHistory(absent, IMAGE, LOST))).isEmpty();
        assertThat(ledger.listActiveAfter("", 100)).isEmpty();
    }

    @Test
    void externalRemainsManualAndNeverGetsAnInspectionOrRemovalCall() {
        String grant = right(EXTERNAL_ACCOUNT, IMAGE, APPROVED, LOST);
        String posted = success(52, EXTERNAL_ACCOUNT, "plan-a", 1, IMAGE, grant);
        var item = track(posted, IMAGE, LOST);
        var display = new OnSiteStub(EXACT_IMAGE);
        assertThat(item.status()).isEqualTo(MANUAL_REQUIRED);
        assertThat(ledger.listDueAfter("", 100, item.deadline())).isEmpty();
        assertThat(tx(() -> ledger.disposeDue(item.lossId(), item.deadline(), display))).contains(item);
        assertThat(display.inspections).isZero();
        assertThat(display.removals).isZero();
        assertThat(ledger.find(item.lossId()).orElseThrow().dispositionEvidence()).isNull();
    }

    @Test
    void requiresWriteTransactionAndRejectsInvalidPageBounds() {
        assertThrows(org.springframework.transaction.IllegalTransactionStateException.class,
                () -> ledger.trackFromHistory(UUID.randomUUID().toString(), IMAGE, LOST));
        assertThrows(IllegalArgumentException.class, () -> ledger.listActiveAfter("", 101));
        assertThrows(IllegalArgumentException.class, () -> ledger.listActiveAfter("not-a-uuid", 1));
    }

    @Test
    void concurrentTrackersAgreeOnOneDurableIdentity() throws Exception {
        String grant = right(INTERNAL_ACCOUNT, IMAGE, APPROVED, LOST);
        String attempt = success(21, INTERNAL_ACCOUNT, "plan-a", 1, IMAGE, grant);
        var executor = Executors.newFixedThreadPool(2);
        var start = new CountDownLatch(1);
        try {
            var one = executor.submit(() -> {
                start.await();
                return track(attempt, IMAGE, LOST);
            });
            var two = executor.submit(() -> {
                start.await();
                return track(attempt, IMAGE, LOST);
            });
            start.countDown();
            assertThat(one.get(5, TimeUnit.SECONDS)).isEqualTo(two.get(5, TimeUnit.SECONDS));
            assertThat(ledger.listActiveAfter("", 100)).hasSize(1);
        } finally {
            executor.shutdownNow();
        }
    }

    private void migration(String suffix) {
        Path path = Path.of("sql/migrations/20261204_marketing_publication_" + suffix + ".sql");
        if (!Files.isRegularFile(path)) path = Path.of("..").resolve(path);
        new ResourceDatabasePopulator(new FileSystemResource(path)).execute(database);
    }

    private PublicationRightsDispositionLedger.Loss track(String attempt, String image, Instant now) {
        return tx(() -> ledger.trackFromHistory(attempt, image, now)).orElseThrow();
    }

    private String right(long account, String image, Instant approvedAt, Instant revokedAt) {
        return scopedRight(account, 1, "draft", 3, CONTENT_HASH, image, 7, IMAGE_HASH, PURPOSE, approvedAt, revokedAt);
    }

    private String scopedRight(long account, long binding, String content, long revision, String contentHash, String image,
                               long imageVersion, String imageHash, String purpose, Instant approvedAt, Instant revokedAt) {
        String id = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO marketing_publication_right(right_id,account_id,binding_version,content_id,content_revision,
                    content_hash,image_uuid,image_version,image_hash,purpose,approved_by,evidence_ref,approved_at,revoked_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,1,'approved',?,?)
                """, id, account, binding, content, revision, contentHash, image, imageVersion, imageHash, purpose,
                Timestamp.from(approvedAt), revokedAt == null ? null : Timestamp.from(revokedAt));
        return id;
    }

    private String success(long actor, long account, String plan, long planVersion, String image, String right) {
        String id = attempt(actor, account, plan, planVersion, "SUCCEEDED");
        addUse(id, image, right);
        return id;
    }

    private String attempt(long actor, long account, String plan, long planVersion, String status) {
        String id = UUID.randomUUID().toString();
        String platform = account == INTERNAL_ACCOUNT ? ON_SITE : EXTERNAL;
        jdbc.update("""
                INSERT INTO marketing_publication_delivery_attempt(attempt_id,receipt_id,task_id,message_id,actor_user_id,
                    department_id,account_id,binding_version,platform,plan_id,plan_version,snapshot_hash,content_id,
                    content_revision,content_hash,status,attempt_version,lease_expires_at,external_id,created_at,recorded_at)
                VALUES (?,?,?,'click',?,8,?,1,?,?,?,?,'draft',3,?,?,3,?,?,?,?)
                """, id, UUID.randomUUID().toString(), id, actor, account, platform, plan, planVersion, "a".repeat(64),
                CONTENT_HASH, status, Timestamp.from(PUBLISHED.plusSeconds(5)), "SUCCEEDED".equals(status) ? POST : null,
                Timestamp.from(PUBLISHED.minusSeconds(5)), Timestamp.from(PUBLISHED));
        return id;
    }

    private void addUse(String attempt, String image, String right) {
        jdbc.update("""
                INSERT INTO marketing_publication_delivery_use(attempt_id,image_uuid,image_version,image_hash,purpose,right_id)
                VALUES (?,?,7,?,?,?)
                """, attempt, image, IMAGE_HASH, PURPOSE, right);
    }

    private String correct(String attempt) {
        String id = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO marketing_publication_delivery_correction(correction_id,attempt_id,attempt_version,previous_status,
                    decision,operator_user_id,task_id,message_id,reason)
                VALUES (?,?,3,'SUCCEEDED','NOT_PUBLISHED',92,?,'verify','confirmed missing')
                """, id, attempt, id);
        return id;
    }

    private String attemptStatus(String id) {
        return jdbc.queryForObject("SELECT status FROM marketing_publication_delivery_attempt WHERE attempt_id=?", String.class, id);
    }

    private String receipt(String id) {
        return jdbc.queryForObject("SELECT receipt_id FROM marketing_publication_delivery_attempt WHERE attempt_id=?", String.class, id);
    }

    private <T> T tx(Supplier<T> work) {
        return transactions.execute(status -> work.get());
    }

    private static final class OnSiteStub implements PublicationRightsDispositionLedger.OnSiteDisplay {
        private final PublicationRightsDispositionLedger.DisplayState state;
        private int inspections;
        private int removals;
        private PublicationRightsDispositionLedger.ExactUse removedUse;
        private Optional<String> evidence = Optional.of("local-display-change");

        private OnSiteStub(PublicationRightsDispositionLedger.DisplayState state) {
            this.state = state;
        }

        @Override
        public PublicationRightsDispositionLedger.DisplayObservation inspect(PublicationRightsDispositionLedger.ExactUse use) {
            inspections++;
            return new PublicationRightsDispositionLedger.DisplayObservation(state, BUTTON, "local-display-observation");
        }

        @Override
        public Optional<String> removeExact(PublicationRightsDispositionLedger.ExactUse use,
                                            PublicationRightsDispositionLedger.DisplayObservation observed) {
            assertThat(observed.revisionFence()).isEqualTo(BUTTON);
            removedUse = use;
            removals++;
            return evidence;
        }
    }
}
