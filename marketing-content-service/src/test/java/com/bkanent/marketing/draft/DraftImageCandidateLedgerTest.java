package com.bkanent.marketing.draft;

import com.bkanent.common.authz.AuthorizationContext;
import com.bkanent.common.authz.AuthorizationSnapshot;
import com.bkanent.common.authz.AuthorizationStatus;
import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzFreshness;
import com.bkanent.common.authz.AuthzOperationPolicy;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.authz.AuthzSignature;
import com.bkanent.common.authz.RequestBinding;
import com.bkanent.marketing.draft.DraftImageCandidateLedger.DraftRef;
import com.bkanent.marketing.draft.DraftImageCandidateLedger.WorkerSuccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.bkanent.marketing.draft.MarketingDraftWorkflowHandler.REVIEW;
import static com.bkanent.marketing.draft.MarketingDraftWorkflowHandler.WRITE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DraftImageCandidateLedgerTest {
    private static final long OWNER = 7L;
    private static final long LISTING = 21L;
    private static final String DRAFT_HASH = "a".repeat(64);
    private static final String IMAGE_HASH = "b".repeat(64);
    private static final String OTHER_HASH = "c".repeat(64);
    private static final Instant NOW = Instant.parse("2026-12-04T12:00:00Z");
    private static final String SERVICE = "marketing-content-service";
    private static final String PATH = "/fixture";
    private static final String KEY = "auth-fixture";
    private static final String TOKEN = "fixture-token";
    private static final byte[] BODY = new byte[0];
    private static final String NONCE = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);

    private final ObjectMapper json = new ObjectMapper();
    private JdbcTemplate jdbc;
    private MarketingDraftJdbcStore drafts;
    private DraftImageCandidateLedger ledger;
    private TransactionTemplate tx;
    private AnnotationConfigApplicationContext context;
    private KeyPair key;

    @BeforeEach
    void setUp() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        var migration = new ResourceDatabasePopulator(migration("20261203_marketing_workflow_drafts.sql"),
                migration("20261204_marketing_draft_image_candidates.sql"),
                migration("20261204_marketing_draft_image_selection.sql"));
        migration.execute(ds);
        migration.execute(ds);
        jdbc = new JdbcTemplate(ds);
        drafts = new MarketingDraftJdbcStore(jdbc, json);
        var manager = new DataSourceTransactionManager(ds);
        tx = new TransactionTemplate(manager);
        context = new AnnotationConfigApplicationContext();
        context.register(TxConfig.class);
        context.registerBean(PlatformTransactionManager.class, () -> manager);
        context.registerBean(DraftImageCandidateLedger.class,
                () -> new DraftImageCandidateLedger(jdbc, drafts, Clock.fixed(NOW, ZoneOffset.UTC)));
        context.refresh();
        ledger = context.getBean(DraftImageCandidateLedger.class);
        key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
    }

    @AfterEach
    void close() {
        if (context != null) context.close();
        if (jdbc != null) jdbc.execute("SHUTDOWN");
    }

    @Test
    void onlyOriginDraftSeesTheCandidateEvenWhenAnotherDraftHasTheSameListing() {
        var a = createDraft(OWNER);
        var b = createDraft(OWNER);
        var fromA = UUID.randomUUID();
        var independentWithListing = UUID.randomUUID();
        var independent = UUID.randomUUID();
        try (var ignored = signed(OWNER, WRITE)) {
            var association = ledger.startFromDraft(fromA, a);
            assertThat(association.draft()).isEqualTo(a);
            assertThat(association.listingId()).isEqualTo(LISTING);
            assertThat(ledger.startFromDraft(fromA, a)).isEqualTo(association);
            var unbound = ledger.startIndependent(independentWithListing, LISTING);
            assertThat(unbound.draft()).isNull();
            assertThat(ledger.startIndependent(independentWithListing, LISTING)).isEqualTo(unbound);
            assertThat(ledger.startIndependent(independent, null).listingId()).isNull();
            assertThat(ledger.candidates(a)).isEmpty();
            rejected(AuthzErrorCode.CONTEXT_CONFLICT, () -> ledger.startFromDraft(fromA, b));
            rejected(AuthzErrorCode.CONTEXT_CONFLICT, () -> ledger.startFromDraft(independentWithListing, b));
            rejected(AuthzErrorCode.CONTEXT_CONFLICT, () -> ledger.startIndependent(fromA, LISTING));
            rejected(AuthzErrorCode.CONTEXT_CONFLICT, () -> ledger.startIndependent(independent, LISTING));
        }
        var worker = success(fromA, LISTING);
        var saved = ledger.recordSuccess(worker);
        assertThat(saved.imageUuid()).isEqualTo(worker.imageUuid());
        assertThat(saved.imageRevision()).isEqualTo(worker.imageRevision());
        assertThat(saved.imageHash()).isEqualTo(worker.imageHash());
        assertThat(ledger.recordSuccess(worker)).isEqualTo(saved);
        ledger.recordSuccess(success(independentWithListing, LISTING));
        ledger.recordSuccess(success(independent, null));
        var anotherLedger = new DraftImageCandidateLedger(jdbc, drafts, Clock.fixed(NOW, ZoneOffset.UTC));
        try (var ignored = signed(OWNER, WRITE)) {
            var reloaded = tx.execute(status -> anotherLedger.candidates(a));
            assertThat(reloaded).containsExactly(saved);
            assertThat(ledger.candidates(b)).isEmpty();
        }
        assertThat(count("marketing_draft_image_success")).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_draft_image_batch WHERE draft_content_id IS NULL",
                Long.class)).isEqualTo(2);
        assertThat(jdbc.queryForList("SELECT draft_json FROM marketing_workflow_draft_revision", String.class))
                .containsExactlyInAnyOrder(draftView().toString(), draftView().toString());
        assertThat(count("marketing_workflow_draft_approval")).isZero();
    }

    @Test
    void signedGenerationRemainsSeparateFromPrivatePublicationAndExplicitSelection() throws Exception {
        var a = createDraft(OWNER);
        var b = createDraft(OWNER);
        var fromA = UUID.randomUUID();
        var independent = UUID.randomUUID();
        var mediaKey = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var importer = new DraftImageCandidateLedger(jdbc, drafts, Clock.fixed(NOW, ZoneOffset.UTC),
                "media-test", mediaKey.getPublic());
        var selection = new DraftImageSelectionService(jdbc, drafts);
        try (var ignored = signed(OWNER, WRITE)) {
            ledger.startFromDraft(fromA, a);
            ledger.startIndependent(independent, LISTING);
            var aImage = tx.execute(status -> importer.acceptEvidence(workerProof(fromA, mediaKey)));
            var freeImage = tx.execute(status -> importer.acceptEvidence(workerProof(independent, mediaKey)));
            assertThat(ledger.candidates(a)).containsExactly(aImage);
            assertThat(ledger.candidates(b)).isEmpty();
            var freeRef = new DraftImageSelectionService.ImageRef(freeImage.imageUuid(), freeImage.imageRevision(), freeImage.imageHash());
            rejected(AuthzErrorCode.PERMISSION_DENIED, () -> tx.execute(status -> selection.select(b, freeRef)));
            tx.execute(status -> selection.publishPrivate(freeRef));
            var before = tx.execute(status -> selection.selected(b));
            assertThat(before).isEmpty();
            tx.execute(status -> selection.select(b, freeRef));
            var chosenA = tx.execute(status -> selection.selected(a));
            var chosenB = tx.execute(status -> selection.selected(b));
            assertThat(chosenA).isEmpty();
            assertThat(chosenB).containsExactly(freeRef);
            assertThat(ledger.candidates(a)).containsExactly(aImage);
            assertThat(ledger.candidates(b)).isEmpty();
        }
        assertThat(jdbc.queryForList("SELECT draft_json FROM marketing_workflow_draft_revision", String.class))
                .containsExactlyInAnyOrder(draftView().toString(), draftView().toString());
        assertThat(count("marketing_workflow_draft_approval")).isZero();
    }

    private com.bkanent.common.model.MediaImageEvidence workerProof(UUID batch, KeyPair key) {
        var item = new com.bkanent.common.model.MediaImageFact(UUID.randomUUID().toString(), UUID.randomUUID().toString(), 1, IMAGE_HASH);
        return new com.bkanent.common.model.MediaImageEvidence(batch.toString(), Long.toString(OWNER), LISTING,
                NOW.toEpochMilli(), item, "media-test", null).sign(key.getPrivate());
    }

    @Test
    void workerProofBindsActorListingAndGenerationAfterBatchAdmission() throws Exception {
        var draft = createDraft(OWNER);
        var batch = UUID.randomUUID();
        var mediaKey = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var signedMedia = new DraftImageCandidateLedger(jdbc, drafts, Clock.fixed(NOW, ZoneOffset.UTC),
                "media-test", mediaKey.getPublic());
        var image = new com.bkanent.common.model.MediaImageFact(UUID.randomUUID().toString(), UUID.randomUUID().toString(), 1, IMAGE_HASH);
        var evidence = new com.bkanent.common.model.MediaImageEvidence(batch.toString(), Long.toString(OWNER), LISTING,
                NOW.toEpochMilli(), image, "media-test", null).sign(mediaKey.getPrivate());
        try (var ignored = signed(OWNER, WRITE)) {
            ledger.startFromDraft(batch, draft);
            var imported = tx.execute(status -> signedMedia.acceptEvidence(evidence));
            assertThat(imported.imageUuid().toString()).isEqualTo(image.imageUuid());
            var replayed = tx.execute(status -> signedMedia.acceptEvidence(evidence));
            assertThat(replayed).isEqualTo(imported);
            var changed = new com.bkanent.common.model.MediaImageEvidence(batch.toString(), Long.toString(OWNER), LISTING + 1,
                    NOW.toEpochMilli(), image, "media-test", evidence.signature());
            rejected(AuthzErrorCode.PERMISSION_DENIED, () -> tx.execute(status -> signedMedia.acceptEvidence(changed)));
            var earlier = new com.bkanent.common.model.MediaImageEvidence(batch.toString(), Long.toString(OWNER), LISTING,
                    NOW.minusMillis(1).toEpochMilli(), image, "media-test", null).sign(mediaKey.getPrivate());
            rejected(AuthzErrorCode.CONTEXT_CONFLICT, () -> tx.execute(status -> signedMedia.acceptEvidence(earlier)));
        }
        try (var ignored = signed(OWNER + 1, WRITE)) {
            rejected(AuthzErrorCode.PERMISSION_DENIED, () -> tx.execute(status -> signedMedia.acceptEvidence(evidence)));
        }
    }

    @Test
    void signedListingProofCannotAttachToAnIndependentReservationWithoutBusinessSource() throws Exception {
        var batch = UUID.randomUUID();
        var worker = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var producer = new DraftImageCandidateLedger(jdbc, drafts, Clock.fixed(NOW, ZoneOffset.UTC),
                "media-test", worker.getPublic());
        var fromListing = workerProof(batch, worker);
        assertThat(fromListing.verify(worker.getPublic())).isTrue();
        var zeroListing = new com.bkanent.common.model.MediaImageEvidence(batch.toString(), Long.toString(OWNER),
                0, NOW.toEpochMilli(), fromListing.image(), "media-test", fromListing.signature());
        assertThat(zeroListing.verify(worker.getPublic())).isFalse();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> zeroListing.sign(worker.getPrivate()))
                .isInstanceOf(IllegalArgumentException.class);
        try (var ignored = signed(OWNER, WRITE)) {
            // 此入口只预约独立批次；不能借合法的房源签名或伪造空房源签名填入原生出图事实。
            var reservation = ledger.startIndependent(batch, null);
            assertThat(reservation.listingId()).isNull();
            assertThat(reservation.draft()).isNull();
            rejected(AuthzErrorCode.CONTEXT_CONFLICT, () -> tx.execute(status -> producer.acceptEvidence(fromListing)));
            rejected(AuthzErrorCode.PERMISSION_DENIED, () -> tx.execute(status -> producer.acceptEvidence(zeroListing)));
        }
        assertThat(count("marketing_draft_image_success")).isZero();
        assertThat(count("marketing_draft_image_selection")).isZero();
    }

    @Test
    void missingAuthorizationWrongOwnerOrInexactDraftCannotStartOrRead() {
        var a = createDraft(OWNER);
        var fakeHash = new DraftRef(a.contentId(), a.revision(), OTHER_HASH);
        var fakeRevision = new DraftRef(a.contentId(), 2, DRAFT_HASH);
        var batchId = UUID.randomUUID();
        rejected(AuthzErrorCode.AUTHENTICATION_REQUIRED, () -> ledger.startFromDraft(batchId, a));
        rejected(AuthzErrorCode.AUTHENTICATION_REQUIRED, () -> ledger.startIndependent(batchId, null));
        rejected(AuthzErrorCode.AUTHENTICATION_REQUIRED, () -> ledger.candidates(a));
        try (var ignored = signed(OWNER, REVIEW)) {
            rejected(AuthzErrorCode.PERMISSION_DENIED, () -> ledger.startFromDraft(batchId, a));
            rejected(AuthzErrorCode.PERMISSION_DENIED, () -> ledger.candidates(a));
        }
        try (var ignored = signed(OWNER, WRITE)) {
            rejected(AuthzErrorCode.PERMISSION_DENIED, () -> ledger.startFromDraft(batchId, fakeHash));
            rejected(AuthzErrorCode.PERMISSION_DENIED, () -> ledger.startFromDraft(batchId, fakeRevision));
            ledger.startFromDraft(batchId, a);
        }
        ledger.recordSuccess(success(batchId, LISTING));
        try (var ignored = signed(OWNER + 1, WRITE)) {
            rejected(AuthzErrorCode.PERMISSION_DENIED, () -> ledger.startFromDraft(UUID.randomUUID(), a));
            assertThat(ledger.candidates(a)).isEmpty();
        }
        try (var ignored = signed(OWNER, WRITE)) {
            assertThat(ledger.candidates(fakeHash)).isEmpty();
            assertThat(ledger.candidates(fakeRevision)).isEmpty();
            assertThat(ledger.candidates(a)).hasSize(1);
        }
        assertThat(count("marketing_draft_image_batch")).isOne();
    }

    @Test
    void reviewedAndSupersededDraftsHideCandidatesWithoutChangingHistory() {
        var a = createDraft(OWNER);
        var frozen = createDraft(OWNER);
        var aBatch = UUID.randomUUID();
        var frozenBatch = UUID.randomUUID();
        try (var ignored = signed(OWNER, WRITE)) {
            ledger.startFromDraft(aBatch, a);
            ledger.startFromDraft(frozenBatch, frozen);
        }
        var preReview = ledger.recordSuccess(success(frozenBatch, LISTING));
        try (var ignored = signed(OWNER, WRITE)) {
            assertThat(ledger.candidates(frozen)).containsExactly(preReview);
            drafts.activeReview(frozen.contentId(), "review-task", NOW.plusSeconds(10));
            assertThat(ledger.candidates(frozen)).isEmpty();
            rejected(AuthzErrorCode.PERMISSION_DENIED, () -> ledger.startFromDraft(UUID.randomUUID(), frozen));
            drafts.activeReview(frozen.contentId(), "review-task", NOW.minusSeconds(1));
            assertThat(ledger.candidates(frozen)).containsExactly(preReview);
        }
        var aLate = success(aBatch, LISTING);
        var frozenLate = success(frozenBatch, LISTING);
        tx.executeWithoutResult(status -> drafts.revision(a.contentId(), 2, OTHER_HASH,
                json.createObjectNode().put("updated", true), json.createObjectNode(), NOW));
        approve(frozen);
        var revisionBefore = jdbc.queryForList("SELECT * FROM marketing_workflow_draft_revision ORDER BY content_id,revision_no");
        var draftBefore = jdbc.queryForList("SELECT * FROM marketing_workflow_draft ORDER BY content_id");
        var approvalBefore = jdbc.queryForList("SELECT * FROM marketing_workflow_draft_approval");
        ledger.recordSuccess(aLate);
        ledger.recordSuccess(frozenLate);
        try (var ignored = signed(OWNER, WRITE)) {
            assertThat(ledger.candidates(a)).isEmpty();
            assertThat(ledger.candidates(new DraftRef(a.contentId(), 2, OTHER_HASH))).isEmpty();
            assertThat(ledger.candidates(frozen)).isEmpty();
            rejected(AuthzErrorCode.PERMISSION_DENIED, () -> ledger.startFromDraft(UUID.randomUUID(), frozen));
        }
        assertThat(jdbc.queryForList("SELECT * FROM marketing_workflow_draft_revision ORDER BY content_id,revision_no"))
                .isEqualTo(revisionBefore);
        assertThat(jdbc.queryForList("SELECT * FROM marketing_workflow_draft ORDER BY content_id")).isEqualTo(draftBefore);
        assertThat(jdbc.queryForList("SELECT * FROM marketing_workflow_draft_approval")).isEqualTo(approvalBefore);
        assertThat(jdbc.queryForList("SELECT draft_revision_no FROM marketing_draft_image_batch", Long.class))
                .containsOnly(1L);
        assertThat(count("marketing_draft_image_success")).isEqualTo(3);
    }

    @Test
    void unknownBatchWrongListingAndConflictingWorkerReplayNeverAttach() {
        var a = createDraft(OWNER);
        var batchId = UUID.randomUUID();
        var worker = success(batchId, LISTING);
        rejected(AuthzErrorCode.CONTEXT_CONFLICT, () -> ledger.recordSuccess(worker));
        try (var ignored = signed(OWNER, WRITE)) {
            ledger.startFromDraft(batchId, a);
        }
        rejected(AuthzErrorCode.CONTEXT_CONFLICT, () -> ledger.recordSuccess(success(batchId, LISTING + 1)));
        rejected(AuthzErrorCode.CONTEXT_CONFLICT, () -> ledger.recordSuccess(success(batchId, null)));
        rejected(AuthzErrorCode.INVALID_ARGUMENT, () -> ledger.recordSuccess(
                new WorkerSuccess(batchId, worker.itemId(), LISTING, worker.imageUuid(), 1, "not-a-sha256")));
        var recorded = ledger.recordSuccess(worker);
        rejected(AuthzErrorCode.CONTEXT_CONFLICT, () -> ledger.recordSuccess(
                new WorkerSuccess(batchId, worker.itemId(), LISTING, worker.imageUuid(), 1, OTHER_HASH)));
        rejected(AuthzErrorCode.CONTEXT_CONFLICT, () -> ledger.recordSuccess(
                new WorkerSuccess(batchId, worker.itemId(), LISTING, UUID.randomUUID(), 1, IMAGE_HASH)));
        rejected(AuthzErrorCode.CONTEXT_CONFLICT, () -> ledger.recordSuccess(
                new WorkerSuccess(batchId, worker.itemId(), LISTING, worker.imageUuid(), 2, IMAGE_HASH)));
        rejected(AuthzErrorCode.CONTEXT_CONFLICT, () -> ledger.recordSuccess(
                new WorkerSuccess(batchId, UUID.randomUUID(), LISTING, worker.imageUuid(), 2, IMAGE_HASH)));
        try (var ignored = signed(OWNER, WRITE)) {
            assertThat(ledger.candidates(a)).containsExactly(recorded);
        }
        assertThat(count("marketing_draft_image_success")).isOne();
    }

    @Test
    void concurrentExactWorkerReplayReturnsTheSameDurableItem() throws Exception {
        var worker = success(UUID.randomUUID(), null);
        try (var ignored = signed(OWNER, WRITE)) {
            ledger.startIndependent(worker.batchId(), null);
        }
        var pool = Executors.newFixedThreadPool(2);
        var writing = new CountDownLatch(1);
        var replaying = new CountDownLatch(1);
        try {
            var original = pool.submit(() -> tx.execute(status -> {
                var candidate = ledger.recordSuccess(worker);
                writing.countDown();
                await(replaying);
                return candidate;
            }));
            var replay = pool.submit(() -> {
                await(writing);
                replaying.countDown();
                return ledger.recordSuccess(worker);
            });
            assertThat(replay.get(5, TimeUnit.SECONDS)).isEqualTo(original.get(5, TimeUnit.SECONDS));
            assertThat(count("marketing_draft_image_success")).isOne();
        } finally {
            pool.shutdownNow();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) throw new AssertionError("Replay contender did not reach the rendezvous");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    private DraftRef createDraft(long owner) {
        var id = "mwd-" + UUID.randomUUID();
        tx.executeWithoutResult(status -> {
            drafts.newDraft(id, owner);
            drafts.revision(id, 1, DRAFT_HASH, draftView(), json.createObjectNode(), NOW);
        });
        return new DraftRef(id, 1, DRAFT_HASH);
    }

    private ObjectNode draftView() {
        var view = json.createObjectNode();
        view.putArray("assetRefs");
        view.putObject("listingSnapshot").putObject("listingRef").put("sourceSystem", "legacy-local")
                .put("sourceId", Long.toString(LISTING));
        return view;
    }

    private void approve(DraftRef ref) {
        String task = "review-task";
        String approval = "approved";
        tx.executeWithoutResult(status -> {
            drafts.reserve(task, OTHER_HASH, OWNER, "run", "session", json.createObjectNode()
                    .put("workflowId", "workflow").put("action", "marketing.draft.submit"));
            jdbc.update("""
                    INSERT INTO marketing_workflow_draft_audit
                    (task_id,request_message_id,event_kind,owner_user_id,approval_id,details_json,recorded_at)
                    VALUES (?, 'human-message', 'HUMAN_DECISION', ?, ?, '{}', ?)
                    """, task, OWNER, approval, Timestamp.from(NOW));
            var draft = drafts.lockDraft(ref.contentId(), OWNER);
            drafts.approval(drafts.lockTask(task), draft, approval, json.createObjectNode(), NOW);
            drafts.activeReview(draft.id(), null, null);
        });
    }

    private static WorkerSuccess success(UUID batch, Long listing) {
        return new WorkerSuccess(batch, UUID.randomUUID(), listing, UUID.randomUUID(), 1, IMAGE_HASH);
    }

    private static FileSystemResource migration(String name) {
        Path relative = Path.of("sql", "migrations", name);
        return new FileSystemResource(Files.exists(relative) ? relative : Path.of("..").resolve(relative));
    }

    private long count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
    }

    private static void rejected(AuthzErrorCode expected, Runnable work) {
        assertThat(assertThrows(AuthzException.class, work::run).code()).isEqualTo(expected);
    }

    private AuthzRequestScope.Scope signed(long actor, String operation) {
        Instant now = Instant.now();
        long issued = now.getEpochSecond();
        String id = Long.toString(actor);
        String digest = AuthzCanonicalHash.bodyHash(BODY);
        var binding = new RequestBinding("gateway", SERVICE, "POST", PATH, PATH, List.of(), UUID.randomUUID().toString(),
                null, null, digest, digest, NONCE, issued, issued + 60);
        var operations = List.of(operation);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot(id, 1, 1, false,
                AuthzOperationPolicy.requiredPermissions(operations), null, Map.of(), AuthzContract.ALGORITHM, KEY, null),
                key.getPrivate());
        String hash = AuthzCanonicalHash.snapshotHash(snapshot);
        var signedContext = AuthzSignature.sign(new AuthorizationContext(id, 1, 0, hash,
                AuthzOperationPolicy.contextOperations(operations), SERVICE, binding.requestId(), null, null, digest,
                AuthzCanonicalHash.resolveRequestHash(TOKEN, binding), NONCE, issued, issued + 60, issued + 300,
                Map.of(), AuthzContract.ALGORITHM, KEY, null), key.getPrivate());
        var freshness = AuthzSignature.sign(new AuthzFreshness(id, 1, 0, AuthorizationStatus.ACTIVE, hash, issued,
                issued + 30, NONCE, AuthzContract.ALGORITHM, KEY, null), key.getPrivate());
        return AuthzRequestScope.verifyAndOpen(new AuthzResponse(snapshot, signedContext, freshness), binding, TOKEN,
                SERVICE, "POST", PATH, null, BODY, Map.of(KEY, key.getPublic()), now);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement(proxyTargetClass = true)
    static class TxConfig { }
}
