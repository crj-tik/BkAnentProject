package com.bkanent.marketing.campaign;

import com.bkanent.common.authz.AuthorizationContext;
import com.bkanent.common.authz.AuthorizationSnapshot;
import com.bkanent.common.authz.AuthorizationStatus;
import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzFreshness;
import com.bkanent.common.authz.AuthzOperationPolicy;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.authz.AuthzSignature;
import com.bkanent.common.authz.RequestBinding;
import com.bkanent.common.marketing.campaign.CampaignErrorCode;
import com.bkanent.marketing.campaign.DepartmentPublicationDeliveryLedger.Attempt;
import com.bkanent.marketing.campaign.DepartmentPublicationDeliveryLedger.Facts;
import com.bkanent.marketing.campaign.DepartmentPublicationDeliveryLedger.Key;
import com.bkanent.marketing.campaign.DepartmentPublicationDeliveryLedger.Outcome;
import com.bkanent.marketing.campaign.DepartmentPublicationDeliveryLedger.RightUse;
import com.bkanent.marketing.campaign.DepartmentPublicationDeliveryLedger.Status;
import com.bkanent.marketing.campaign.DepartmentPublicationReviewService.Correction;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static com.bkanent.marketing.campaign.CampaignAuthorizationService.PLAN_CONFIRM;
import static com.bkanent.marketing.campaign.DepartmentPublicationAuthority.MANAGE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DepartmentPublicationReviewServiceTest {
    private static final long OWNER = 11L;
    private static final long MANAGER = 12L;
    private static final long DEPARTMENT = 81L;
    private static final long ACCOUNT = 7L;
    private static final String PLAN_HASH = "a".repeat(64);
    private static final String CONTENT_HASH = "b".repeat(64);
    private static final String IMAGE_HASH = "c".repeat(64);
    private static final String CONFIRM_HASH = "d".repeat(64);
    private static final RightUse USE = new RightUse("3b648e15-ceb1-4d00-a375-14454bcfcc1c",
            "3b648e15-ceb1-4d00-a375-14454bcfcc1b", 5L, IMAGE_HASH, "SALES_PROMOTION");
    private static final String REASON = "人工按原外部编号和渠道账号核对无刊登";
    private static final Key REVIEW = new Key("mark-task", "mark-message");
    private static final Key RESEND = new Key("republish-task", "resend-click");
    private static final Duration LEASE = Duration.ofSeconds(30);

    private EmbeddedDatabase database;
    private JdbcTemplate jdbc;
    private TransactionTemplate transactions;
    private DepartmentPublicationDeliveryLedger delivery;
    private DepartmentPublicationReviewService service;
    private KeyPair signingKey;

    @BeforeEach
    void setUp() throws Exception {
        database = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2)
                .addScript("classpath:campaign/department-publication-authority-fixture.sql").build();
        jdbc = new JdbcTemplate(database);
        jdbc.execute("SET MODE MySQL");
        DepartmentPublicationDeliveryLedgerTest.loadSchema(database);
        Path migration = Path.of("sql/migrations/20261204_marketing_publication_review.sql");
        if (!Files.isRegularFile(migration)) migration = Path.of("..").resolve(migration);
        var verification = migration.resolveSibling("20261205_marketing_publication_verification.sql");
        var scripts = new ResourceDatabasePopulator(new FileSystemResource(migration), new FileSystemResource(verification));
        scripts.execute(database);
        scripts.execute(database);
        transactions = new TransactionTemplate(new DataSourceTransactionManager(database));
        delivery = new DepartmentPublicationDeliveryLedger(jdbc);
        service = new DepartmentPublicationReviewService(jdbc, new DepartmentPublicationAuthority(jdbc, new ObjectMapper()), delivery);
        signingKey = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        jdbc.update("INSERT INTO marketing_campaign_account VALUES (?, 'XIAOHONGSHU', 'ext-one', 'REAL', 1)", ACCOUNT);
        jdbc.update("INSERT INTO marketing_department_channel(account_id,department_id,external_user_id,endpoint_key,bound_by) VALUES (?,?,'ext-one','ep-one',1)", ACCOUNT, DEPARTMENT);
        grant(OWNER, "PUBLISH");
        grant(MANAGER, "MANAGE");
        jdbc.update("""
                INSERT INTO marketing_publication_right(right_id,account_id,binding_version,content_id,content_revision,
                    content_hash,image_uuid,image_version,image_hash,purpose,approved_by,evidence_ref)
                VALUES (?,?,1,'draft',2,?,?,?,?,?,1,'evidence')
                """, USE.rightId(), ACCOUNT, CONTENT_HASH, USE.imageUuid(), USE.imageVersion(), USE.imageHash(), USE.purpose());
    }

    @AfterEach
    void tearDown() {
        if (database != null) database.shutdown();
    }

    @Test
    void exactOriginalConfirmerReviewRetainsSuccessfulResultAndEvidence() throws Exception {
        Attempt original = terminal("initial-success", Outcome.SUCCEEDED);
        assertThrows(AuthzException.class, () -> tx(() -> service.markNotPublished(REVIEW, original.attemptId(), 3, REASON)));
        try (var scope = signed(OWNER, DEPARTMENT, PLAN_CONFIRM)) {
            assertCode(CampaignErrorCode.PLAN_VERSION_CONFLICT, () -> mark(REVIEW, original, 2, REASON));
            assertCode(CampaignErrorCode.REQUEST_ID_CONFLICT, () -> mark(original.key(), original, 3, REASON));
            assertCode(CampaignErrorCode.INVALID_ARGUMENT, () -> mark(REVIEW, original, 3, " "));
            Correction correction = mark(REVIEW, original, 3, REASON);
            assertThat(correction.previousStatus()).isEqualTo(Status.SUCCEEDED);
            assertThat(correction.original()).isEqualTo(original);
            assertThat(correction.operatorUserId()).isEqualTo(OWNER);
            assertThat(correction.reason()).isEqualTo(REASON);
            assertThat(correction.recordedAt()).isNotNull();
            assertThat(correction.decision()).isEqualTo("NOT_PUBLISHED");
            assertThat(mark(REVIEW, original, 3, REASON)).isEqualTo(correction);
            assertThat(tx(() -> service.requireCorrection(correction.correctionId()))).isEqualTo(correction);
            assertCode(CampaignErrorCode.REQUEST_ID_CONFLICT, () -> mark(REVIEW, original, 3, "other reason"));
            var other = terminal("other-original", Outcome.FAILED);
            assertCode(CampaignErrorCode.REQUEST_ID_CONFLICT, () -> mark(REVIEW, other, 3, REASON));
        }
        assertThat(delivery.find(original.key())).contains(original);
        assertThat(original.externalId()).isEqualTo("published-123");
        assertThat(count("correction")).isEqualTo(1);
        assertThat(count("resend")).isZero();
    }

    @Test
    void onlySignedOriginalOrCurrentExactAccountManagerCanReviewTerminalAttempt() throws Exception {
        var original = terminal("initial-unknown", Outcome.OUTCOME_UNKNOWN);
        try (var scope = signed(MANAGER, DEPARTMENT, PLAN_CONFIRM)) {
            assertCode(CampaignErrorCode.PERMISSION_DENIED, () -> mark(REVIEW, original, 3, REASON));
        }
        try (var scope = signed(MANAGER, DEPARTMENT + 1, MANAGE)) {
            assertCode(CampaignErrorCode.PERMISSION_DENIED, () -> mark(REVIEW, original, 3, REASON));
        }
        try (var scope = signed(MANAGER + 1, DEPARTMENT, MANAGE)) {
            assertCode(CampaignErrorCode.PERMISSION_DENIED, () -> mark(REVIEW, original, 3, REASON));
        }
        try (var scope = signed(MANAGER, DEPARTMENT, MANAGE)) {
            var active = tx(() -> delivery.createOrRead(new Key("task", "unclaimed"), facts(OWNER, ACCOUNT)));
            assertCode(CampaignErrorCode.PLAN_VERSION_CONFLICT, () -> mark(REVIEW, active, 1, REASON));
            tx(() -> delivery.claim(active.key(), LEASE));
            assertCode(CampaignErrorCode.PLAN_VERSION_CONFLICT, () -> mark(REVIEW, active, 2, REASON));
            jdbc.update("UPDATE marketing_department_channel_grant SET binding_version=2 WHERE actor_user_id=?", MANAGER);
            assertCode(CampaignErrorCode.PERMISSION_DENIED, () -> mark(REVIEW, original, 3, REASON));
            jdbc.update("UPDATE marketing_department_channel_grant SET binding_version=1 WHERE actor_user_id=?", MANAGER);
            var correction = mark(REVIEW, original, 3, REASON);
            assertThat(correction.original()).isEqualTo(original);
            assertThat(correction.operatorUserId()).isEqualTo(MANAGER);
            assertCode(CampaignErrorCode.PERMISSION_DENIED, () -> tx(() -> service.requireCorrection(correction.correctionId())));
        }
    }

    @Test
    void managerNeedsCurrentPublishAndManageGrantsAndNewConfirmationCreatesOnlyOneLinkedAttempt() throws Exception {
        Attempt original = terminal("initial-failure", Outcome.FAILED);
        Correction correction;
        try (var scope = signed(MANAGER, DEPARTMENT, MANAGE)) {
            correction = mark(REVIEW, original, 3, REASON);
            assertCode(CampaignErrorCode.PERMISSION_DENIED, () -> accept(correction, RESEND, CONFIRM_HASH, MANAGER));
        }
        try (var scope = signed(MANAGER, DEPARTMENT, PLAN_CONFIRM)) {
            assertCode(CampaignErrorCode.PERMISSION_DENIED, () -> accept(correction, RESEND, CONFIRM_HASH, MANAGER));
            grant(MANAGER, "PUBLISH");
            assertCode(CampaignErrorCode.REQUEST_ID_CONFLICT, () -> accept(correction, REVIEW, CONFIRM_HASH, MANAGER));
            var attempt = accept(correction, RESEND, CONFIRM_HASH, MANAGER);
            assertThat(attempt.status()).isEqualTo(Status.PENDING);
            assertThat(attempt.attemptId()).isNotEqualTo(original.attemptId());
            assertThat(attempt.receiptId()).isNotEqualTo(original.receiptId());
            assertThat(attempt.facts()).isEqualTo(facts(MANAGER, ACCOUNT));
            assertThat(tx(() -> service.acceptResend(RESEND, correction.correctionId(), CONFIRM_HASH,
                    ignored -> { throw new AssertionError("exact replay must not re-verify"); }))).isEqualTo(attempt);
            assertCode(CampaignErrorCode.REQUEST_ID_CONFLICT, () -> accept(correction, RESEND, PLAN_HASH, MANAGER));
            assertCode(CampaignErrorCode.REQUEST_ID_CONFLICT, () -> accept(correction, new Key(RESEND.taskId(), "different-click"), CONFIRM_HASH, MANAGER));
            assertCode(CampaignErrorCode.PERMISSION_DENIED, () -> tx(() -> service.requireForResend(attempt)));
            var claim = tx(() -> delivery.claim(attempt.key(), LEASE)).orElseThrow();
            assertThat(tx(() -> service.requireForResend(attempt)).accountId()).isEqualTo(ACCOUNT);
            jdbc.update("UPDATE marketing_department_channel_grant SET active=0 WHERE actor_user_id=? AND operation='MANAGE'", MANAGER);
            assertCode(CampaignErrorCode.PERMISSION_DENIED, () -> tx(() -> service.requireForResend(attempt)));
            jdbc.update("UPDATE marketing_department_channel_grant SET active=1 WHERE actor_user_id=? AND operation='MANAGE'", MANAGER);
            // Simulated ledger finalization only; no channel adapter or live IO exists in this test.
            assertThat(tx(() -> delivery.finalizeClaim(claim, Outcome.OUTCOME_UNKNOWN, null))).isTrue();
            assertThat(accept(correction, RESEND, CONFIRM_HASH, MANAGER).status()).isEqualTo(Status.OUTCOME_UNKNOWN);
        }
        assertThat(count("attempt")).isEqualTo(2);
        assertThat(count("resend")).isEqualTo(1);
        assertThat(delivery.find(original.key())).contains(original);
    }

    @Test
    void rejectsUncorrectedAttemptMismatchedPlanRevokedRightAndOccupiedLedgerKeyWithoutNewRows() throws Exception {
        var original = terminal("failed", Outcome.FAILED);
        try (var scope = signed(OWNER, DEPARTMENT, PLAN_CONFIRM)) {
            assertCode(CampaignErrorCode.ATTEMPT_NOT_FOUND, () -> tx(() -> service.acceptResend(RESEND,
                    original.attemptId(), CONFIRM_HASH, ignored -> { throw new AssertionError("no review"); })));
            var correction = mark(REVIEW, original, 3, REASON);
            assertCode(CampaignErrorCode.PLAN_VERSION_CONFLICT, () -> tx(() -> service.acceptResend(RESEND,
                    correction.correctionId(), CONFIRM_HASH, ignored -> facts(OWNER, ACCOUNT + 1))));
            assertCode(CampaignErrorCode.CONFIRMATION_EXPIRED, () -> tx(() -> service.acceptResend(RESEND,
                    correction.correctionId(), CONFIRM_HASH, ignored -> { throw CampaignDomainException.conflict(
                            CampaignErrorCode.CONFIRMATION_EXPIRED, "expired verifier"); })));
            jdbc.update("UPDATE marketing_publication_right SET revoked_at=CURRENT_TIMESTAMP WHERE right_id=?", USE.rightId());
            assertCode(CampaignErrorCode.PERMISSION_DENIED, () -> accept(correction, RESEND, CONFIRM_HASH, OWNER));
            assertThat(count("attempt")).isEqualTo(1);
            assertThat(count("resend")).isZero();
            jdbc.update("UPDATE marketing_publication_right SET revoked_at=NULL WHERE right_id=?", USE.rightId());
            tx(() -> delivery.createOrRead(RESEND, facts(OWNER, ACCOUNT)));
            assertCode(CampaignErrorCode.REQUEST_ID_CONFLICT, () -> accept(correction, RESEND, CONFIRM_HASH, OWNER));
            assertThat(count("attempt")).isEqualTo(2);
            assertThat(count("resend")).isZero();
        }
    }

    @Test
    void racingExactResendReplaysShareOneAttemptAndDoNotRunVerificationTwice() throws Exception {
        var original = terminal("failed", Outcome.FAILED);
        Correction correction;
        try (var scope = signed(OWNER, DEPARTMENT, PLAN_CONFIRM)) {
            correction = mark(REVIEW, original, 3, REASON);
        }
        var start = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var pool = Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.Callable<Attempt> accept = () -> {
                if (!start.await(5, TimeUnit.SECONDS)) throw new AssertionError("race did not start");
                try (var scope = signed(OWNER, DEPARTMENT, PLAN_CONFIRM)) {
                    return tx(() -> service.acceptResend(RESEND, correction.correctionId(), CONFIRM_HASH, ignored -> {
                        calls.incrementAndGet();
                        return facts(OWNER, ACCOUNT);
                    }));
                }
            };
            var first = pool.submit(accept);
            var second = pool.submit(accept);
            start.countDown();
            assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(second.get(10, TimeUnit.SECONDS));
            assertThat(calls.get()).isEqualTo(1);
            assertThat(count("attempt")).isEqualTo(2);
            assertThat(count("resend")).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void verifiesAnExactUnknownWithoutChangingItsOriginalReceiptOrEnablingResend() throws Exception {
        var original = terminal("unknown-for-verification", Outcome.OUTCOME_UNKNOWN);
        var negative = terminal("already-reviewed-negative", Outcome.OUTCOME_UNKNOWN);
        var succeeded = terminal("already-succeeded", Outcome.SUCCEEDED);
        var verifyKey = new Key("verify-task", "verification");
        try (var scope = signed(MANAGER, DEPARTMENT, PLAN_CONFIRM)) {
            assertCode(CampaignErrorCode.PERMISSION_DENIED, () -> verify(verifyKey, original, 3, "post_123"));
        }
        try (var scope = signed(MANAGER, DEPARTMENT + 1, MANAGE)) {
            assertCode(CampaignErrorCode.PERMISSION_DENIED, () -> verify(verifyKey, original, 3, "post_123"));
        }
        try (var scope = signed(OWNER, DEPARTMENT, PLAN_CONFIRM)) {
            assertCode(CampaignErrorCode.INVALID_ARGUMENT, () -> verify(verifyKey, original, 3, "https://example.invalid/post"));
            assertCode(CampaignErrorCode.PLAN_VERSION_CONFLICT, () -> verify(verifyKey, original, 2, "post_123"));
            assertCode(CampaignErrorCode.PLAN_VERSION_CONFLICT, () -> verify(verifyKey, succeeded, 3, "post_123"));
            mark(REVIEW, negative, 3, REASON);
            assertCode(CampaignErrorCode.REQUEST_ID_CONFLICT, () -> verify(verifyKey, negative, 3, "post_123"));
        }
        try (var scope = signed(MANAGER, DEPARTMENT, MANAGE)) {
            var verified = verify(verifyKey, original, 3, "post_123");
            assertThat(verified.original()).isEqualTo(original);
            assertThat(verified.operatorUserId()).isEqualTo(MANAGER);
            assertThat(verified.externalPublishId()).isEqualTo("post_123");
            assertThat(verify(verifyKey, original, 3, "post_123")).isEqualTo(verified);
            assertCode(CampaignErrorCode.REQUEST_ID_CONFLICT, () -> verify(verifyKey, original, 3, "changed"));
            assertCode(CampaignErrorCode.REQUEST_ID_CONFLICT,
                    () -> mark(new Key("mark-task", "contradicts"), original, 3, REASON));
        }
        assertThat(delivery.find(original.key())).contains(original);
        assertThat(count("verification")).isOne();
        assertThat(count("correction")).isOne();
        assertThat(count("resend")).isZero();
    }

    @Test
    void bothUnknownConclusionsRequireCurrentAccountGrantAndOriginalBinding() throws Exception {
        var original = terminal("unknown-before-rebind", Outcome.OUTCOME_UNKNOWN);
        jdbc.update("UPDATE marketing_department_channel_grant SET active=0 WHERE account_id=? AND actor_user_id=?", ACCOUNT, OWNER);
        try (var scope = signed(OWNER, DEPARTMENT, PLAN_CONFIRM)) {
            assertCode(CampaignErrorCode.PERMISSION_DENIED, () -> mark(REVIEW, original, 3, REASON));
            assertCode(CampaignErrorCode.PERMISSION_DENIED, () -> verify(REVIEW, original, 3, "post_123"));
        }
        jdbc.update("UPDATE marketing_department_channel SET binding_version=2 WHERE account_id=?", ACCOUNT);
        jdbc.update("UPDATE marketing_department_channel_grant SET binding_version=2,active=1 WHERE account_id=?", ACCOUNT);
        try (var scope = signed(MANAGER, DEPARTMENT, MANAGE)) {
            assertCode(CampaignErrorCode.PERMISSION_DENIED, () -> mark(REVIEW, original, 3, REASON));
            assertCode(CampaignErrorCode.PERMISSION_DENIED, () -> verify(REVIEW, original, 3, "post_123"));
        }
        assertThat(count("verification") + count("correction")).isZero();
        assertThat(delivery.find(original.key())).contains(original);
    }

    @Test
    void concurrentOppositeConclusionsAcceptOnlyOne() throws Exception {
        var original = terminal("racing-review", Outcome.OUTCOME_UNKNOWN);
        var begin = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var positive = pool.submit(() -> raceReview(begin,
                    () -> verify(new Key("verify-task", "positive"), original, 3, "post_123")));
            var negative = pool.submit(() -> raceReview(begin, () -> mark(REVIEW, original, 3, REASON)));
            begin.countDown();
            assertThat(List.of(positive.get(5, TimeUnit.SECONDS), negative.get(5, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder("RECORDED", "REQUEST_ID_CONFLICT");
            assertThat(count("verification") + count("correction")).isOne();
            assertThat(delivery.find(original.key())).contains(original);
        } finally {
            pool.shutdownNow();
        }
    }

    private String raceReview(CountDownLatch begin, Runnable record) throws Exception {
        assertThat(begin.await(3, TimeUnit.SECONDS)).isTrue();
        try (var scope = signed(OWNER, DEPARTMENT, PLAN_CONFIRM)) {
            record.run();
            return "RECORDED";
        } catch (CampaignDomainException conflict) {
            return conflict.code().name();
        }
    }

    private DepartmentPublicationReviewService.Verification verify(Key key, Attempt attempt, long version, String externalId) {
        return tx(() -> service.markPublished(key, attempt.attemptId(), version, REASON, externalId));
    }

    private Correction mark(Key key, Attempt attempt, long version, String reason) {
        return tx(() -> service.markNotPublished(key, attempt.attemptId(), version, reason));
    }

    private Attempt accept(Correction correction, Key click, String hash, long actor) {
        return tx(() -> service.acceptResend(click, correction.correctionId(), hash, ignored -> facts(actor, ACCOUNT)));
    }

    private Attempt terminal(String click, Outcome outcome) {
        var key = new Key("original-task", click);
        var claim = tx(() -> {
            delivery.createOrRead(key, facts(OWNER, ACCOUNT));
            return delivery.claim(key, LEASE).orElseThrow();
        });
        assertThat(tx(() -> delivery.finalizeClaim(claim, outcome, outcome == Outcome.SUCCEEDED ? "published-123" : null))).isTrue();
        return delivery.find(key).orElseThrow();
    }

    private void grant(long actor, String operation) {
        jdbc.update("INSERT INTO marketing_department_channel_grant(account_id,actor_user_id,operation,binding_version,assigned_by) VALUES (?,?,?,1,1)",
                ACCOUNT, actor, operation);
    }

    private static Facts facts(long actor, long account) {
        return new Facts(actor, DEPARTMENT, account, 1L, "XIAOHONGSHU", "plan", 1L, PLAN_HASH,
                "draft", 2L, CONTENT_HASH, List.of(USE));
    }

    private int count(String relation) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_" + relation, Integer.class);
    }

    private <T> T tx(Supplier<T> work) {
        return transactions.execute(ignored -> work.get());
    }

    private static void assertCode(CampaignErrorCode code, Runnable work) {
        assertThat(assertThrows(CampaignDomainException.class, work::run).code()).isEqualTo(code);
    }

    private AuthzRequestScope.Scope signed(long actor, long department, String operation) throws Exception {
        Instant now = Instant.now();
        long issued = now.getEpochSecond();
        String user = Long.toString(actor);
        String service = "marketing-content-service";
        String path = "/marketing/publication/review";
        String token = "fixture-token";
        String key = "auth-fixture";
        String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        byte[] body = new byte[0];
        String digest = AuthzCanonicalHash.bodyHash(body);
        var binding = new RequestBinding("gateway", service, "POST", path, path, List.of(), "request", null, null,
                digest, digest, nonce, issued, issued + 60);
        var permissions = List.of(operation);
        var identities = Map.of(AuthzContract.DEPARTMENT_IDENTITY, department);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot(user, 1, 1, false,
                AuthzOperationPolicy.requiredPermissions(permissions), null, identities, AuthzContract.ALGORITHM, key, null), signingKey.getPrivate());
        String hash = AuthzCanonicalHash.snapshotHash(snapshot);
        var context = AuthzSignature.sign(new AuthorizationContext(user, 1, 0, hash,
                AuthzOperationPolicy.contextOperations(permissions), service, binding.requestId(), null, null, digest,
                AuthzCanonicalHash.resolveRequestHash(token, binding), nonce, issued, issued + 60, issued + 300,
                identities, AuthzContract.ALGORITHM, key, null), signingKey.getPrivate());
        var freshness = AuthzSignature.sign(new AuthzFreshness(user, 1, 0, AuthorizationStatus.ACTIVE, hash,
                issued, issued + 30, nonce, AuthzContract.ALGORITHM, key, null), signingKey.getPrivate());
        return AuthzRequestScope.verifyAndOpen(new AuthzResponse(snapshot, context, freshness), binding, token,
                service, "POST", path, null, body, Map.of(key, signingKey.getPublic()), now);
    }
}
