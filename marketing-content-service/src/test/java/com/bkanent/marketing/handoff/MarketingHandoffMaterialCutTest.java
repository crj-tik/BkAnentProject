package com.bkanent.marketing.handoff;
import static com.bkanent.common.authz.MarketingHandoffOperations.ACCEPT_WORK_RECEIPT;
import static com.bkanent.common.authz.MarketingHandoffOperations.AUTHORIZE_WORK_RECEIPT;

import static com.bkanent.marketing.handoff.MarketingHandoffEvidenceLedger.Kind.ASSIGNMENT;
import static com.bkanent.marketing.handoff.MarketingHandoffEvidenceLedger.Kind.DUTY;
import static com.bkanent.marketing.handoff.MarketingHandoffIntegrity.Review.EVIDENCE_MATCHED_FOR_REVIEW;
import static com.bkanent.marketing.handoff.MarketingHandoffIntegrity.Review.INCOMPLETE_INVENTORY;
import static com.bkanent.marketing.handoff.MarketingHandoffIntegrity.Review.INELIGIBLE_RECEIVER;
import static com.bkanent.marketing.handoff.MarketingHandoffIntegrity.Review.INVENTORY_CHANGED;
import static com.bkanent.marketing.handoff.MarketingHandoffIntegrity.Review.MISSING_ACCEPTANCE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.bkanent.common.authz.AuthorizationContext;
import com.bkanent.common.authz.AuthorizationSnapshot;
import com.bkanent.common.authz.AuthorizationStatus;
import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzFreshness;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.authz.AuthzSignature;
import com.bkanent.common.authz.CallerProof;
import com.bkanent.common.authz.AuthzRpcOperation;
import com.bkanent.common.authz.ListingHandoffTransferRequest;
import com.bkanent.common.authz.RequestBinding;
import com.bkanent.marketing.campaign.DepartmentPublicationDeliveryLedger;
import com.bkanent.marketing.campaign.PublicationHandoffBeforeSend;
import com.bkanent.marketing.campaign.ApprovedPublicationContent;
import com.bkanent.marketing.campaign.CampaignHash;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority;
import com.bkanent.marketing.campaign.PublicationHandoffCaseLedger;
import com.bkanent.marketing.campaign.PublicationHandoffListingQueueLossLedger;
import com.bkanent.marketing.campaign.PublicationHandoffQueueLedger;
import com.bkanent.marketing.campaign.PublicationHandoffQueueLedger.State;
import com.bkanent.marketing.campaign.PublicationHandoffQueueLedger.Target;
import com.bkanent.marketing.campaign.PublicationHandoffSingleQueueLossLedger.Item;
import com.bkanent.marketing.campaign.PublicationVerificationQuery.GroupQueueLossView;
import com.bkanent.marketing.campaign.PublicationRightsDispositionLedger;
import com.bkanent.marketing.draft.MarketingOwnedMaterialInventory.Entry;
import com.bkanent.marketing.handoff.MarketingHandoffEvidenceLedger.Subject;
import com.bkanent.marketing.handoff.MarketingHandoffIntegrity.Eligibility;
import com.bkanent.marketing.handoff.MarketingHandoffMaterialCut.CutRef;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import javax.imageio.ImageIO;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

class MarketingHandoffMaterialCutTest {
    private static final long COMPANY = 11;
    private static final long OWNER = 41;
    private static final long RECEIVER = 42;
    private static final long ADMIN = 99;
    private static final UUID ORIGINAL = new UUID(0, 10);
    private static final UUID IMPORTED = new UUID(0, 20);
    private static final UUID LATER = new UUID(0, 21);
    private static final UUID LATEST_PRIVATE = new UUID(0, 22);
    private static final UUID UNUSED_ORIGINAL = new UUID(0, 23);
    private static final UUID DERIVED = new UUID(0, 30);
    private static final UUID FOREIGN = new UUID(0, 40);
    private static final UUID DERIVED_PARENT = new UUID(0, 45);
    private static final UUID GRANT = new UUID(0, 50);
    private static final Instant NOW = Instant.parse("2026-12-12T03:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final Subject ASSIGNED = new Subject(COMPANY, OWNER, RECEIVER, 142);
    private static final Subject ON_DUTY = new Subject(COMPANY, 0, RECEIVER, 142);
    private static final String HASH = "a".repeat(64);
    private static final String NEW_HASH = "b".repeat(64);
    private static final String TOKEN = "material-cut-test-session";
    private static final String KEY = "material-cut-test-signer";
    private static final String AUDIENCE = "marketing-content-service";

    private EmbeddedDatabase h2;
    private JdbcTemplate jdbc;
    private MarketingHandoffEvidenceLedger ledger;
    private MarketingHandoffMaterialCut cuts;
    private KeyPair auth;
    private byte[] png;
    private boolean nativeDb;

    @BeforeEach
    void database() throws Exception {
        auth = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var buffer = new ByteArrayOutputStream();
        ImageIO.write(new java.awt.image.BufferedImage(16, 16, java.awt.image.BufferedImage.TYPE_INT_RGB), "PNG", buffer);
        png = buffer.toByteArray();
        String port = System.getenv("BK_HANDOFF_MATERIAL_TEST_PORT");
        DataSource data;
        nativeDb = port != null && !port.isBlank();
        if (nativeDb) {
            int loopbackPort = Integer.parseInt(port);
            assertThat(loopbackPort).isBetween(1025, 65535);
            var local = new com.mysql.cj.jdbc.MysqlDataSource();
            local.setUrl("jdbc:mysql://127.0.0.1:" + loopbackPort + "/bk_marketing"
                    + "?sslMode=DISABLED&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true");
            local.setUser("bk_handoff_material_probe");
            local.setPassword(System.getenv("BK_HANDOFF_MATERIAL_TEST_SECRET"));
            data = local;
        } else {
            h2 = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build();
            jdbc = new JdbcTemplate(h2);
            jdbc.execute("SET MODE MySQL");
            var migrations = new ResourceDatabasePopulator();
            for (String file : List.of("20261203_marketing_workflow_drafts.sql", "20261204_marketing_draft_image_candidates.sql",
                    "20261204_marketing_draft_image_selection.sql", "20261204_marketing_draft_image_library.sql",
                    "20261209_marketing_derivative_root_grant.sql", "20261209_marketing_root_derivative_draft.sql",
                    "20261209_marketing_root_derivative_publication.sql", "20261209_marketing_root_derivative_edit.sql",
                    "20261211_marketing_handoff_evidence.sql", "20261212_marketing_private_image_import.sql",
                    "20261212_marketing_handoff_material_cut.sql", "20261212_marketing_handoff_joint_cut.sql",
                    "20261212_marketing_handoff_private_receipt.sql", "20261212_marketing_handoff_work_receipt.sql",
                    "20261215_marketing_handoff_customer_supplement_receipt.sql", "20261215_marketing_handoff_listing_supplement_receipt.sql",
                    "20261209_marketing_trade_draft.sql", "20261213_marketing_trade_draft_original_scope.sql",
                    "20261209_marketing_trade_draft_review.sql", "20261209_marketing_trade_draft_decision.sql",
                    "20261209_marketing_trade_image_candidate.sql", "20261209_marketing_trade_image_review_packet.sql",
                    "20261209_marketing_trade_image_finding.sql", "20261210_marketing_trade_image_internal_confirmation.sql",
                    "20261212_marketing_trade_image_group_evidence.sql", "20261212_marketing_trade_image_group_submission.sql",
                    "20261212_marketing_trade_image_group_confirmation.sql", "20261212_marketing_trade_image_group_decision.sql",
                    "20261204_marketing_publication_workflow.sql", "20261204_marketing_publication_delivery.sql",
                    "20261204_marketing_publication_review.sql", "20261205_marketing_publication_image_update.sql",
                    "20261205_marketing_publication_verification.sql",
                    "20261209_marketing_publication_resend_origin.sql", "20261211_marketing_publication_mq.sql",
                    "20261204_campaign_department_authority.sql", "20261211_marketing_case_final_approval.sql",
                    "20261212_marketing_trade_image_group_right.sql", "20261212_marketing_trade_image_group_source_proof.sql",
                    "20261212_marketing_trade_image_group_preview_handoff.sql",
                    "20261212_marketing_trade_image_group_final_approval.sql", "20261026_marketing_campaign_lifecycle.sql",
                    "20261204_marketing_publication_disposition.sql")) {
                var path = Path.of("sql/migrations", file);
                migrations.addScript(new FileSystemResource(Files.isRegularFile(path) ? path : Path.of("..").resolve(path)));
            }
            migrations.execute(h2);
            // H2 的 ALTER 语法不同；受管迁移和原行保持另在原生 MySQL 联验。
            jdbc.execute("ALTER TABLE marketing_handoff_work_receipt DROP CONSTRAINT ck_mhwr_kind");
            jdbc.execute("ALTER TABLE marketing_handoff_work_receipt ADD CONSTRAINT ck_mhwr_receipt_kind_v6 "
                    + "CHECK (item_kind IN ('TRADE_DRAFT','SITE_LOSS','LISTING_MQ','CASE_MQ','QUEUE_LOSS','LISTING_WAIT','CASE_WAIT'))");
            jdbc.execute("ALTER TABLE marketing_handoff_listing_supplement_receipt DROP CONSTRAINT chk_listing_supplement_kind");
            jdbc.execute("ALTER TABLE marketing_handoff_listing_supplement_receipt ADD CONSTRAINT chk_listing_supplement_kind "
                    + "CHECK (item_kind IN ('LISTING_PENDING_SIGNING','LISTING_UNSUBMITTED_SIGNING_DRAFT','LISTING_RETURNED_SIGNING','LISTING_RETURNED_TRANSFER','LISTING_FUTURE_FORMAL_APPOINTMENT','LISTING_PENDING_TRANSFER'))");
            data = h2;
        }
        jdbc = new JdbcTemplate(data);
        if (nativeDb) {
            // 只运行在由专用探针新建的回环实例；连接任意其他业务库不能写测试记录。
            assertThat(jdbc.queryForObject("SELECT nonce FROM bk_handoff_material_probe_marker", String.class))
                    .isEqualTo(System.getenv("BK_HANDOFF_MATERIAL_TEST_MARKER"));
        }
        ledger = new MarketingHandoffEvidenceLedger(jdbc, CLOCK);
        cuts = new MarketingHandoffMaterialCut(jdbc, new DataSourceTransactionManager(data), CLOCK);
    }

    @AfterEach
    void close() {
        if (h2 != null) h2.shutdown();
    }

    @Test
    void frozenSourcesIncludeUnusedPrivateImagesAndNewUploadInvalidatesOnlyTheComparison() throws Exception {
        assertThat(count("marketing_handoff_material_cut")).isZero();
        seedPair();
        seedAssets();
        assertThat(com.bkanent.marketing.draft.MarketingOwnedMaterialInventory.read(jdbc, OWNER, null, 10))
                .extracting(row -> row.id()).containsExactly(DERIVED, IMPORTED, ORIGINAL);
        try (var ignored = signed(ADMIN, COMPANY, MarketingHandoffStation.ASSIGN)) {
            var frozen = cuts.capture(OWNER);
            assertThat(frozen.count()).isEqualTo(3);
            assertThat(cuts.capture(OWNER)).isEqualTo(frozen);

            var first = cuts.page(OWNER, frozen.ref(), null, 1);
            var second = cuts.page(OWNER, frozen.ref(), first.nextAfter(), 1);
            var last = cuts.page(OWNER, frozen.ref(), second.nextAfter(), 1);
            assertThat(first.items().get(0).id()).isEqualTo(DERIVED);
            assertThat(first.items().get(0).lineage().directSource()).isEqualTo(DERIVED_PARENT);
            assertThat(second.items().get(0).id()).isEqualTo(IMPORTED);
            assertThat(second.items().get(0).published()).isNull();
            assertThat(last.items().get(0).id()).isEqualTo(ORIGINAL);
            assertThat(last.items().get(0).published()).isNull();
            assertThat(last.nextAfter()).isNull();
            assertFailure(AuthzErrorCode.INVALID_ARGUMENT,
                    () -> cuts.page(OWNER, frozen.ref(), "EXTERNAL_UPLOAD:" + FOREIGN, 1));
            assertThat(cuts.compare(OWNER, frozen.ref()))
                    .isEqualTo(MarketingHandoffMaterialCut.Recheck.CURRENT_MATERIAL_ONLY);
            var evidence = cuts.partialInventory(OWNER, frozen.ref());
            assertThat(evidence.completeMaterialLibrary()).isTrue();
            assertThat(evidence.completeOpenWork()).isFalse();
            assertThat(evidence.items()).hasSize(3);
            var assignment = new MarketingHandoffIntegrity.Assignment(frozen.ref().assignment().toString(), 1, OWNER,
                    RECEIVER, NOW.minusSeconds(30), NOW.plusSeconds(120));
            var eligibility = new Eligibility(RECEIVER, true, true, NOW, NOW.plusSeconds(120), Set.copyOf(evidence.items()));
            var allReceived = evidence.items().stream()
                    .map(entry -> new MarketingHandoffIntegrity.Acceptance(entry.ref(), assignment.ref(), assignment.version(),
                            evidence.ref(), evidence.version(), RECEIVER, entry, NOW)).toList();
            assertThat(MarketingHandoffIntegrity.review(assignment, evidence, evidence, eligibility, allReceived, NOW))
                    .isEqualTo(MarketingHandoffIntegrity.Review.INCOMPLETE_INVENTORY);
            // 仅为纯校验器模拟已齐备未结业务；少签一张外来私图依然不能通过，线上快照绝不设置此标记。
            var syntheticComplete = new MarketingHandoffIntegrity.Inventory(evidence.ref(), evidence.version(), OWNER,
                    true, true, evidence.checkedAt(), evidence.evidenceExpiresAt(), evidence.items());
            var missingPrivate = allReceived.stream().filter(item -> !item.item().ref().startsWith("EXTERNAL_UPLOAD:")).toList();
            assertThat(MarketingHandoffIntegrity.review(assignment, syntheticComplete, syntheticComplete, eligibility,
                    missingPrivate, NOW)).isEqualTo(MarketingHandoffIntegrity.Review.MISSING_ACCEPTANCE);

            privateImage(LATER, OWNER, 2);
            assertThat(cuts.page(OWNER, frozen.ref(), first.nextAfter(), 1)).isEqualTo(second);
            assertThat(cuts.page(OWNER, frozen.ref(), second.nextAfter(), 1)).isEqualTo(last);
            assertThat(cuts.compare(OWNER, frozen.ref())).isEqualTo(MarketingHandoffMaterialCut.Recheck.MATERIAL_CHANGED);
            assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> cuts.partialInventory(OWNER, frozen.ref()));
            var newCut = cuts.capture(OWNER);
            assertThat(newCut.count()).isEqualTo(4);
            assertThat(newCut.ref().version()).isEqualTo(2);
            assertThat(cuts.compare(OWNER, frozen.ref())).isEqualTo(MarketingHandoffMaterialCut.Recheck.SUPERSEDED);
            assertThat(cuts.capture(OWNER)).isEqualTo(newCut);
        }
        assertThat(count("marketing_handoff_material_cut")).isEqualTo(2);
        assertThat(count("marketing_draft_image_publication")).isZero();
        assertThat(count("marketing_draft_image_share")).isZero();
        if (nativeDb) System.out.println("HANDOFF_MATERIAL_CUT_NATIVE_GENERIC_OK");
    }

    @Test
    void materialChangePreservesFrozenHeadPublishedVersionAndScopeAndRejectsRevokedEvidence() throws Exception {
        seedPair();
        seedAssets();
        CutRef frozen;
        try (var ignored = signed(ADMIN, COMPANY, MarketingHandoffStation.ASSIGN)) {
            frozen = cuts.capture(OWNER).ref();
            jdbc.update("INSERT INTO marketing_draft_image_publication(image_uuid,image_revision,image_hash,owner_user_id)"
                    + " VALUES (?,?,?,?)", ORIGINAL.toString(), 1, HASH, OWNER);
            jdbc.update("INSERT INTO marketing_draft_image_share(image_uuid,share_scope,scope_id) VALUES (?,'STORE',?)",
                    ORIGINAL.toString(), 511);
            jdbc.update("INSERT INTO marketing_draft_image_edit(image_uuid,image_revision,image_hash) VALUES (?,?,?)",
                    ORIGINAL.toString(), 2, NEW_HASH);
            assertThat(cuts.compare(OWNER, frozen)).isEqualTo(MarketingHandoffMaterialCut.Recheck.MATERIAL_CHANGED);
            var next = cuts.capture(OWNER).ref();
            var v2 = cuts.page(OWNER, next, "EXTERNAL_UPLOAD:" + IMPORTED, 1).items().get(0);
            assertThat(v2.head().version()).isEqualTo(2);
            assertThat(v2.published().version()).isOne();
            assertThat(v2.scope()).isEqualTo("STORE");
            assertThat(v2.organization()).isEqualTo(511);
            assertThat(cuts.page(OWNER, frozen, "EXTERNAL_UPLOAD:" + IMPORTED, 1).items().get(0).published()).isNull();
            jdbc.update("UPDATE marketing_draft_image_publication SET owner_user_id=? WHERE image_uuid=?",
                    RECEIVER, ORIGINAL.toString());
            assertFailure(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE, () -> cuts.capture(OWNER));
            jdbc.update("UPDATE marketing_draft_image_publication SET owner_user_id=? WHERE image_uuid=?",
                    OWNER, ORIGINAL.toString());
            var beforeCorruption = cuts.capture(OWNER);
            assertThat(beforeCorruption.ref()).isEqualTo(next);
            jdbc.update("UPDATE marketing_handoff_material_cut SET item_count=0 WHERE cut_version=?", next.version());
            assertFailure(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE, () -> cuts.page(OWNER, next, null, 50));
            jdbc.update("UPDATE marketing_handoff_material_cut SET item_count=? WHERE cut_version=?",
                    beforeCorruption.count(), next.version());
            assertThat(count("marketing_handoff_material_cut")).isEqualTo(2);
        }
        try (var ignored = signed(RECEIVER, COMPANY, MarketingHandoffStation.ASSIGN)) {
            assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> cuts.page(OWNER, frozen, null, 20));
        }
        try (var ignored = signed(ADMIN, COMPANY + 1, MarketingHandoffStation.ASSIGN)) {
            assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> cuts.capture(OWNER));
        }
        try (var ignored = signed(ADMIN, COMPANY, MarketingHandoffStation.VERIFY_DUTY)) {
            assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> cuts.capture(OWNER));
        }
        try (var ignored = signed(ADMIN, COMPANY, MarketingHandoffStation.ASSIGN)) {
            ledger.revoke(MarketingHandoffEvidenceLedger.canonicalKey(DUTY, COMPANY, RECEIVER), 1, ON_DUTY,
                    ADMIN, "isolated-duty-revoked");
            assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> cuts.page(OWNER, frozen, null, 20));
        }
        assertThat(count("marketing_handoff_material_cut")).isEqualTo(2);
    }

    @Test
    void concurrentSameCutIsUniqueAndOverflowCannotPretendToBeComplete() throws Exception {
        seedPair();
        seedAssets();
        var pool = Executors.newFixedThreadPool(2);
        var go = new CountDownLatch(1);
        try {
            var first = pool.submit(() -> {
                assertThat(go.await(5, TimeUnit.SECONDS)).isTrue();
                try (var ignored = signed(ADMIN, COMPANY, MarketingHandoffStation.ASSIGN)) {
                    return cuts.capture(OWNER);
                }
            });
            var second = pool.submit(() -> {
                assertThat(go.await(5, TimeUnit.SECONDS)).isTrue();
                try (var ignored = signed(ADMIN, COMPANY, MarketingHandoffStation.ASSIGN)) {
                    return cuts.capture(OWNER);
                }
            });
            go.countDown();
            assertThat(first.get(15, TimeUnit.SECONDS)).isEqualTo(second.get(15, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        var batch = new UUID(1, OWNER).toString();
        List<Object[]> rows = new ArrayList<>();
        for (int i = 1; i <= 498; i++) rows.add(new Object[] {batch, new UUID(3, i).toString(), new UUID(4, i).toString(), HASH});
        jdbc.batchUpdate("INSERT INTO marketing_draft_image_success(batch_id,item_id,image_uuid,image_revision,image_hash)"
                + " VALUES (?,?,?,1,?)", rows);
        try (var ignored = signed(ADMIN, COMPANY, MarketingHandoffStation.ASSIGN)) {
            assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> cuts.capture(OWNER));
        }
        assertThat(count("marketing_handoff_material_cut")).isOne();
    }

    @Test
    void aPausedOlderInventoryReadCannotReplaceTheWinnerWithANewerCutVersion() throws Exception {
        seedPair();
        seedAssets();
        var oldRead = new CountDownLatch(1);
        var releaseOld = new CountDownLatch(1);
        var dataSource = Objects.requireNonNull(jdbc.getDataSource());
        var delayed = new JdbcTemplate(dataSource) {
            @Override
            public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
                var rows = super.query(sql, mapper, args);
                if (sql.startsWith("SELECT inventory_ref,image_uuid,asset_kind")) {
                    // 真实旧素材行已经读出，但等另一事务保存更完整的新快照后才让旧事务写入。
                    oldRead.countDown();
                    try {
                        if (!releaseOld.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("等待并发验收超时");
                    } catch (InterruptedException stopped) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(stopped);
                    }
                }
                return rows;
            }
        };
        var lateCut = new MarketingHandoffMaterialCut(delayed, new DataSourceTransactionManager(dataSource), CLOCK);
        var executor = Executors.newSingleThreadExecutor();
        try {
            var oldResult = executor.submit(() -> {
                try (var ignored = signed(ADMIN, COMPANY, MarketingHandoffStation.ASSIGN)) {
                    return assertThrows(AuthzException.class, () -> lateCut.capture(OWNER)).code();
                }
            });
            assertThat(oldRead.await(10, TimeUnit.SECONDS)).isTrue();
            try (var ignored = signed(ADMIN, COMPANY, MarketingHandoffStation.ASSIGN)) {
                privateImage(LATER, OWNER, 2);
                var winner = cuts.capture(OWNER);
                assertThat(winner.count()).isEqualTo(4);
                releaseOld.countDown();
                assertThat(oldResult.get(10, TimeUnit.SECONDS)).isEqualTo(AuthzErrorCode.CONTEXT_CONFLICT);
                assertThat(cuts.capture(OWNER)).isEqualTo(winner);
                assertThat(count("marketing_handoff_material_cut")).isOne();
            }
        } finally {
            releaseOld.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void nativeProcessRestartReadsBothCutsWithoutRebuildingOrUsingLivePages() throws Exception {
        Assumptions.assumeTrue(nativeDb, "只在同一专用 MySQL 重启后验收");
        var key = MarketingHandoffEvidenceLedger.canonicalKey(ASSIGNMENT, COMPANY, OWNER).ref();
        try (var ignored = signed(ADMIN, COMPANY, MarketingHandoffStation.ASSIGN)) {
            var first = new CutRef(key, 1);
            var second = new CutRef(key, 2);
            assertThat(cuts.page(OWNER, first, null, 50).items()).extracting(e -> e.id())
                    .containsExactly(DERIVED, IMPORTED, ORIGINAL);
            var rebuiltService = cuts.page(OWNER, second, null, 50);
            assertThat(rebuiltService.items()).extracting(e -> e.id()).containsExactly(DERIVED, IMPORTED, LATER, ORIGINAL);
            assertThat(cuts.capture(OWNER)).isEqualTo(rebuiltService.summary());
            assertThat(cuts.compare(OWNER, first)).isEqualTo(MarketingHandoffMaterialCut.Recheck.SUPERSEDED);
            assertThat(cuts.compare(OWNER, second)).isEqualTo(MarketingHandoffMaterialCut.Recheck.CURRENT_MATERIAL_ONLY);
        }
        assertThat(count("marketing_handoff_material_cut")).isEqualTo(2);
        System.out.println("HANDOFF_MATERIAL_CUT_MYSQL_COLD_READBACK_OK");
    }

    @Test
    void draftCutIsOneItemPerHeadAndNeverTreatsOldReceiptAsCurrent() throws Exception {
        seedPair();
        String a = "mtd-" + new UUID(0, 101);
        String b = "mtd-" + new UUID(0, 102);
        String other = "mtd-" + new UUID(0, 103);
        String receipt = "mtr-" + new UUID(0, 104);
        var digest = AuthzCanonicalHash.bodyHash(new byte[]{1});
        var bytes = java.util.HexFormat.of().parseHex(digest);
        for (String id : List.of(a, b, other)) {
            long owner = id.equals(other) ? RECEIVER : OWNER;
            jdbc.update("""
                    INSERT INTO marketing_trade_draft(draft_id,actor_user_id,source_system,source_id,marketing_use,current_revision)
                    VALUES (?,?,'legacy-local','1','SHOWCASE',1)
                    """, id, owner);
            seedTradeRevision(id, owner, 1, bytes);
        }
        var work = new MarketingHandoffTradeWork(jdbc, CLOCK);
        try (var ignored = signed(ADMIN, COMPANY + 1, MarketingHandoffStation.ASSIGN)) {
            assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> work.read(OWNER));
        }
        try (var ignored = signed(RECEIVER, COMPANY, MarketingHandoffStation.ASSIGN)) {
            assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> work.read(OWNER));
        }
        try (var ignored = signed(ADMIN, COMPANY, MarketingHandoffStation.ASSIGN)) {
            var authoring = work.read(OWNER);
            assertThat(authoring.drafts()).hasSize(2).allMatch(row -> row.pending() == null);
            jdbc.update("""
                    INSERT INTO marketing_trade_draft_review(review_id,draft_id,revision,actor_user_id,request_id,request_hash,
                        content_digest,source_system,source_id,marketing_use,listing_version,basis_ref,
                        listing_status,source_observed_ms,submitted_ms)
                    VALUES (?,?,1,?,'isolated-trade-review',?,?,'legacy-local','1','SHOWCASE','v1','basis-fixture',
                        'ACTIVE',1,1)
                    """, receipt, a, OWNER, bytes, bytes);
            var queued = work.read(OWNER);
            assertThat(queued.drafts()).extracting(row -> row.draftId()).containsExactly(a, b);
            var pending = queued.drafts().get(0).pending();
            assertThat(pending.ref()).isEqualTo(receipt);
            assertThat(pending.revision()).isEqualTo(1);
            assertThat(pending.evidenceDigest()).isEqualTo(digest);
            assertThat(work.unchanged(queued)).isTrue();
            assertThat(work.unchanged(authoring)).isFalse();
            seedTradeRevision(a, OWNER, 2, java.util.HexFormat.of().parseHex(NEW_HASH));
            jdbc.update("UPDATE marketing_trade_draft SET current_revision=2 WHERE draft_id=?", a);
            var newer = work.read(OWNER);
            assertThat(newer.drafts()).extracting(row -> row.draftId()).containsExactly(a, b);
            assertThat(newer.drafts().get(0).revision()).isEqualTo(2);
            assertThat(newer.drafts().get(0).contentDigest()).isEqualTo(NEW_HASH);
            assertThat(newer.drafts().get(0).pending()).isNull();
            assertThat(work.unchanged(queued)).isFalse();
            assertThat(jdbc.queryForObject("SELECT review_id FROM marketing_trade_draft_review WHERE draft_id=?",
                    String.class, a)).isEqualTo(receipt);
            ledger.revoke(MarketingHandoffEvidenceLedger.canonicalKey(DUTY, COMPANY, RECEIVER), 1,
                    ON_DUTY, ADMIN, "isolated-duty-revoked");
            assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> work.unchanged(newer));
        }
        if (nativeDb) System.out.println("HANDOFF_TRADE_WORK_MYSQL_PROJECTION_OK");
    }

    @Test
    void nativeQueueCutRetainsOccupiedKeyAndExpiryDoesNotWriteBack() throws Exception {
        seedPair();
        String task = "isolated-handoff-queue-main";
        String alternative = "isolated-handoff-queue-alternate";
        String message = new UUID(0, 160).toString();
        String receipt = new UUID(0, 161).toString();
        for (String id : List.of(task, alternative)) {
            jdbc.update("""
                    INSERT INTO marketing_publication_workflow(task_id,actor_user_id,department_id,run_id,session_id,stage,expires_ms)
                    VALUES (?,?,8,?,'isolated-queue-session','WAITING_CONFIRM',?)
                    """, id, OWNER, id, NOW.plusSeconds(300).toEpochMilli());
            jdbc.update("""
                    INSERT INTO marketing_publication_plan_image_ref(task_id,image_uuid,image_revision,image_hash,content_id,content_revision,
                      content_hash,actor_user_id,department_id,platform,account_id,binding_version,plan_id,plan_version,snapshot_hash)
                    VALUES (?,?,1,?,'mwd-fixture',1,?,?,8,'PUBLICATION_MQ',7,1,?,1,?)
                    """, id, ORIGINAL.toString(), HASH, HASH, OWNER, id, HASH);
        }
        var work = new MarketingHandoffQueueWork(jdbc, CLOCK);
        try (var ignored = signed(ADMIN, COMPANY, MarketingHandoffStation.ASSIGN)) {
            assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> work.read(OWNER));
        }
        try (var ignored = signed(ADMIN, COMPANY, MarketingHandoffStation.ASSIGN, 9L)) {
            assertThat(work.read(OWNER)).isEmpty();
        }
        try (var ignored = signed(ADMIN, COMPANY, MarketingHandoffStation.ASSIGN, 8L)) {
            assertThat(work.read(OWNER)).singleElement().satisfies(waiting -> {
                assertThat(waiting.state()).isEqualTo(State.WAITING_RECHECK);
                assertThat(waiting.plans()).hasSize(2);
            });
            jdbc.update("""
                    INSERT INTO marketing_publication_delivery_attempt(attempt_id,receipt_id,task_id,message_id,actor_user_id,
                      department_id,account_id,binding_version,platform,plan_id,plan_version,snapshot_hash,
                      content_id,content_revision,content_hash,status,attempt_version,lease_token,lease_expires_at)
                    VALUES (?,?,?,'isolated-confirm-command',?,8,7,1,'PUBLICATION_MQ',?,1,?,'mwd-fixture',1,?,
                      'CLAIMED',2,?,?)
                    """, message, receipt, task, OWNER, task, HASH, HASH, new UUID(0, 162).toString(),
                    Timestamp.from(Instant.now().plusSeconds(60)));
            var active = work.read(OWNER).get(0);
            assertThat(active.state()).isEqualTo(State.DISPATCH_IN_PROGRESS);
            assertThat(active.attempt().messageKey()).isEqualTo(message);
            assertThat(active.attempt().receiptId()).isEqualTo(receipt);
            assertThat(active.plans()).singleElement().satisfies(plan -> assertThat(plan.taskId()).isEqualTo(task));
            jdbc.update("UPDATE marketing_publication_delivery_attempt SET lease_expires_at=? WHERE attempt_id=?",
                    Timestamp.from(Instant.now().minusSeconds(5)), message);
            var expired = work.read(OWNER).get(0);
            assertThat(expired.state()).isEqualTo(State.QUEUE_OUTCOME_UNKNOWN);
            assertThat(expired.attempt().messageKey()).isEqualTo(message);
            assertThat(expired.attempt().receiptId()).isEqualTo(receipt);
            assertThat(expired.attempt().version()).isEqualTo(2);
            assertThat(jdbc.queryForObject("SELECT status FROM marketing_publication_delivery_attempt WHERE attempt_id=?",
                    String.class, message)).isEqualTo("CLAIMED");
            jdbc.update("""
                    UPDATE marketing_publication_delivery_attempt SET status='ENQUEUED',attempt_version=3,
                      lease_token=NULL,recorded_at=CURRENT_TIMESTAMP(6) WHERE attempt_id=?
                    """, message);
            assertThat(work.read(OWNER)).isEmpty();
            ledger.revoke(MarketingHandoffEvidenceLedger.canonicalKey(DUTY, COMPANY, RECEIVER), 1,
                    ON_DUTY, ADMIN, "isolated-duty-revoked");
            assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> work.read(OWNER));
        }
        if (nativeDb) System.out.println("HANDOFF_QUEUE_WORK_MYSQL_PROJECTION_OK");
    }

    @Test
    void beforeSendDiagnosticsKeepListingSingleAndGroupSeparateFromActualAttempts() throws Exception {
        var clock = Clock.systemUTC();
        seedCurrentPrivatePair(clock);
        var archive = new MarketingHandoffJointArchive(jdbc, clock);
        var listing = "mwd-before-send";
        var task = "listing-before-send";
        var single = "mtd-" + new UUID(0, 741);
        var group = "mtd-" + new UUID(0, 742);
        var hex = java.util.HexFormat.of();
        var expires = clock.instant().plusSeconds(160).toEpochMilli();
        for (var account : List.of(7L, 73L)) {
            var external = account == 7 ? "isolated-joint-channel" : "isolated-waiting-listing-channel";
            jdbc.update("""
                    INSERT INTO marketing_campaign_account(id,platform,external_account_ref,permission_code,data_mode,active)
                    VALUES (?,'XIAOHONGSHU',?,?,'REAL',1)
                    """, account, external, "isolated-before-send-" + account);
            if (account == 73L) jdbc.update("""
                    INSERT INTO marketing_department_channel(account_id,department_id,external_user_id,endpoint_key,bound_by)
                    VALUES (?,8,?,'isolated-before-send-endpoint',?)
                    """, account, external, ADMIN);
        }
        original(ORIGINAL, OWNER);
        appendOriginal(OWNER, UNUSED_ORIGINAL, new UUID(3, 23));
        seedOpenCase(single, hex.parseHex(HASH));
        var groupDecision = seedCaseReceiptGroup(group, hex.parseHex(HASH), hex.parseHex(NEW_HASH));
        seedListingReceiptPlan(task, listing, expires);
        var json = new ObjectMapper();
        var frozen = json.createObjectNode().put("bindingVersion", 1);
        frozen.putArray("rightIds").add(GRANT.toString());
        var view = frozen.putObject("view").put("deliveryMode", "ROCKETMQ");
        view.putObject("ref").put("planId", task).put("planVersion", 1).put("snapshotHash", HASH);
        view.putObject("target").put("accountId", "73").put("departmentId", "8");
        var draft = view.putObject("approvedDraft").putObject("draft");
        draft.putObject("ref").put("contentId", listing).put("revision", 1).put("contentHash", HASH);
        draft.putArray("assetRefs").addObject().put("assetId", ORIGINAL.toString())
                .put("version", 1).put("contentHash", HASH);
        jdbc.update("UPDATE marketing_publication_workflow SET frozen_state_json=? WHERE task_id=?", frozen.toString(), task);
        var original = captureBeforeSend(archive);
        var matched = readBeforeSend(archive, original);
        assertThat(matched).hasSize(3).allMatch(item -> item.finding() == PublicationHandoffBeforeSend.Finding.FROZEN_EVIDENCE_MATCHED);
        assertThat(matched).extracting(PublicationHandoffBeforeSend.Item::kind)
                .containsExactlyInAnyOrder(PublicationHandoffBeforeSend.Kind.LISTING,
                        PublicationHandoffBeforeSend.Kind.CASE_SINGLE, PublicationHandoffBeforeSend.Kind.CASE_GROUP);
        try (var ignored = signed(ADMIN, COMPANY, MarketingHandoffStation.ASSIGN, 9L)) {
            assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> archive.diagnoseBeforeSend(OWNER, original));
        }
        jdbc.update("UPDATE marketing_department_channel SET binding_version=2 WHERE account_id=73");
        assertThat(readBeforeSend(archive, original).get(0).finding()).isEqualTo(PublicationHandoffBeforeSend.Finding.BINDING_CHANGED);
        jdbc.update("UPDATE marketing_department_channel SET binding_version=1 WHERE account_id=73");
        jdbc.update("UPDATE marketing_publication_plan_image_ref SET image_revision=2 WHERE task_id=?", task);
        assertThat(readBeforeSend(archive, original).get(0).finding()).isEqualTo(PublicationHandoffBeforeSend.Finding.NEEDS_FROZEN_EVIDENCE);
        jdbc.update("UPDATE marketing_publication_plan_image_ref SET image_revision=1 WHERE task_id=?", task);
        var groupRef = "mtg-" + new UUID(0, 923);
        var a = "mtc-" + new UUID(0, 921);
        var b = "mtc-" + new UUID(0, 922);
        jdbc.update("UPDATE marketing_trade_image_group_evidence SET candidate_a_id=?,candidate_b_id=? WHERE group_id=?", b, a, groupRef);
        assertThat(readBeforeSend(archive, original)).anyMatch(item -> item.kind() == PublicationHandoffBeforeSend.Kind.CASE_GROUP
                && item.finding() == PublicationHandoffBeforeSend.Finding.NEEDS_FROZEN_EVIDENCE);
        jdbc.update("UPDATE marketing_trade_image_group_evidence SET candidate_a_id=?,candidate_b_id=? WHERE group_id=?", a, b, groupRef);

        seedListingReceiptPlan("duplicate-before-send", listing, expires);
        assertThat(readBeforeSend(archive, captureBeforeSend(archive)).get(0).finding())
                .isEqualTo(PublicationHandoffBeforeSend.Finding.AMBIGUOUS_TARGET);
        jdbc.update("UPDATE marketing_publication_workflow SET expires_ms=1 WHERE task_id='duplicate-before-send'");
        var waiting = captureBeforeSend(archive);
        assertThat(readBeforeSend(archive, waiting)).hasSize(3);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_attempt", Integer.class)).isZero();
        var delivery = new DepartmentPublicationDeliveryLedger(jdbc);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
        var listKey = new DepartmentPublicationDeliveryLedger.Key(task, "isolate-first-listing");
        var groupKey = caseKey(group);
        tx.executeWithoutResult(s -> {
            delivery.createOrRead(listKey, listingReceiptFacts(task, listing));
            delivery.claim(listKey, Duration.ofSeconds(80)).orElseThrow();
            delivery.createOrRead(groupKey, new DepartmentPublicationDeliveryLedger.Facts(OWNER, 8, 7, 1,
                    "PUBLICATION_MQ", groupDecision, 1, HASH, group, 1, NEW_HASH, List.of(
                    new DepartmentPublicationDeliveryLedger.RightUse(groupRightId(1), ORIGINAL.toString(), 1, HASH, "TRADE_COMPLETED_CASE"),
                    new DepartmentPublicationDeliveryLedger.RightUse(groupRightId(2), UNUSED_ORIGINAL.toString(), 1, NEW_HASH, "TRADE_COMPLETED_CASE"))));
            delivery.claim(groupKey, Duration.ofSeconds(80)).orElseThrow();
        });
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> readBeforeSend(archive, waiting));
        assertThat(readBeforeSend(archive, captureBeforeSend(archive))).singleElement()
                .satisfies(row -> assertThat(row.kind()).isEqualTo(PublicationHandoffBeforeSend.Kind.CASE_SINGLE));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_handoff_work_receipt", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_attempt", Integer.class)).isEqualTo(2);
        if (nativeDb) System.out.println("HANDOFF_BEFORE_SEND_THREE_MODES_MYSQL_OK");
    }

    @Test
    void beforeSendCaseAuthorityDistinguishesHistoricalTransferFromCurrentRights() throws Exception {
        var clock = Clock.systemUTC();
        var until = seedCurrentPrivatePair(clock);
        var now = clock.instant().getEpochSecond();
        var single = "mtd-" + new UUID(0, 741);
        var group = "mtd-" + new UUID(0, 742);
        var singleDecision = new UUID(0, 178).toString();
        var singleImageRight = new UUID(0, 180).toString();
        var hex = java.util.HexFormat.of();
        original(ORIGINAL, OWNER);
        appendOriginal(OWNER, UNUSED_ORIGINAL, new UUID(3, 23));
        appendOriginal(OWNER, new UUID(3, 24), new UUID(3, 25));
        jdbc.update("UPDATE marketing_draft_image_success SET image_hash=? WHERE image_uuid=?",
                NEW_HASH, UNUSED_ORIGINAL.toString());
        jdbc.update("""
                INSERT INTO marketing_campaign_account(id,platform,external_account_ref,permission_code,data_mode,active)
                VALUES (7,'XIAOHONGSHU','isolated-joint-channel','isolated-case-current','REAL',1)
                """);
        seedOpenCase(single, hex.parseHex(HASH));
        String groupDecision = seedCaseReceiptGroup(group, hex.parseHex(HASH), hex.parseHex(NEW_HASH));
        var archive = new MarketingHandoffJointArchive(jdbc, clock);
        var ref = captureBeforeSend(archive);
        assertThat(readBeforeSend(archive, ref)).hasSize(2).allMatch(row ->
                row.caseAuthority() == PublicationHandoffBeforeSend.CaseAuthority.ORIGINAL_GRANT_MISSING);
        jdbc.update("""
                INSERT INTO marketing_department_channel_grant(account_id,actor_user_id,operation,binding_version,assigned_by)
                VALUES (7,?,'PUBLISH',1,?),(7,?,'RIGHTS_REVIEW',1,?)
                """, OWNER, ADMIN, ADMIN, OWNER);
        assertThat(readBeforeSend(archive, ref)).allMatch(row ->
                row.caseAuthority() == PublicationHandoffBeforeSend.CaseAuthority.ORIGINAL_RIGHTS_OR_IMAGES_CHANGED);
        for (var image : List.of(ORIGINAL, UNUSED_ORIGINAL)) {
            jdbc.update("""
                    INSERT INTO marketing_draft_image_publication(image_uuid,image_revision,image_hash,owner_user_id)
                    VALUES (?,1,?,?)
                    """, image.toString(), image.equals(ORIGINAL) ? HASH : NEW_HASH, OWNER);
        }
        jdbc.update("""
                INSERT INTO marketing_publication_right(right_id,account_id,binding_version,content_id,content_revision,
                    content_hash,image_uuid,image_version,image_hash,purpose,approved_by,evidence_ref)
                VALUES (?,7,1,?,1,?,?,1,?,'TRADE_COMPLETED_CASE',?,'isolated-case-original-image')
                """, singleImageRight, single, HASH, ORIGINAL.toString(), HASH, ADMIN);
        jdbc.update("INSERT INTO marketing_case_image_expiry(right_id,expires_epoch) VALUES (?,?)", singleImageRight, now + 120);
        ref = captureBeforeSend(archive);
        var verified = readBeforeSend(archive, ref);
        assertThat(caseGate(verified, PublicationHandoffBeforeSend.Kind.CASE_SINGLE))
                .isEqualTo(PublicationHandoffBeforeSend.CaseAuthority.REQUIRES_CURRENT_TRANSFER);
        assertThat(caseGate(verified, PublicationHandoffBeforeSend.Kind.CASE_GROUP))
                .isEqualTo(PublicationHandoffBeforeSend.CaseAuthority.HISTORICAL_TRANSFER_UNVERIFIED);

        // 合成只读凭据准确指向原稿、原确认和终审时点；即使完全相符也不是现在的过户核验。
        boolean transferChain = "1".equals(System.getenv("BK_HANDOFF_TRANSFER_CHAIN"));
        var basis = transferChain ? HandoffTransferListingFixture.BASIS : "transfer-completion:" + HASH;
        boolean groupWait = "1".equals(System.getenv("BK_HANDOFF_GROUP_WAIT_RECEIPT"));
        long groupListing = groupWait ? 1 : 2;
        if (groupWait) {
            // 单图与双图共用同一套过户事实，但稿件、图位和原终审不同，证明不可互借。
            jdbc.update("UPDATE marketing_trade_draft SET source_id='1' WHERE draft_id=?", group);
            jdbc.update("UPDATE marketing_trade_draft_revision SET source_id='1' WHERE draft_id=?", group);
        }
        var prior = ref;
        jdbc.update("UPDATE marketing_trade_draft_revision SET basis_ref=?,listing_version='listing-v1' WHERE draft_id IN (?,?)",
                basis, group, single);
        jdbc.update("UPDATE marketing_case_final_approval SET basis_ref=? WHERE decision_id=?", basis, singleDecision);
        jdbc.update("""
                UPDATE marketing_trade_image_candidate SET basis_ref=?,listing_version='listing-v1' WHERE draft_id IN (?,?)
                """, basis, single, group);
        jdbc.update("""
                UPDATE marketing_trade_image_group_submission SET basis_ref=?,listing_version='listing-v1' WHERE draft_id=?
                """, basis, group);
        ref = captureBeforeSend(archive);
        var groupTarget = new com.bkanent.marketing.draft.TradeCaseGroupRightSubject.Target(group, 1,
                "mtg-" + new UUID(0, 923), NEW_HASH, "mgs-" + new UUID(0, 924), "mgc-" + new UUID(0, 925));
        var groupSubject = new com.bkanent.marketing.draft.TradeCaseGroupRightSubject.Subject(HASH, List.of(), groupListing, "listing-v1", basis);
        var digest = com.bkanent.marketing.draft.TradeCaseGroupRightSubject.sourceHash(OWNER, groupTarget, groupSubject);
        jdbc.update("UPDATE marketing_trade_image_group_source_proof SET evidence_hash=? WHERE confirmation_id=?",
                digest, groupTarget.confirmationId());
        assertThat(caseGate(readBeforeSend(archive, ref), PublicationHandoffBeforeSend.Kind.CASE_GROUP))
                .isEqualTo(PublicationHandoffBeforeSend.CaseAuthority.HISTORICAL_TRANSFER_ONLY);
        try (var ignored = signed(ADMIN, COMPANY, MarketingHandoffStation.ASSIGN, 8L)) {
            var frozen = archive.read(OWNER, ref);
            var prepared = archive.prepareTransferCheck(OWNER, ref, RECEIVER, singleDecision);
            var subject = prepared.subject();
            assertThat(subject.assignment()).isEqualTo(ref.assignment());
            assertThat(subject.assignmentVersion()).isEqualTo(1);
            assertThat(subject.dutyVersion()).isEqualTo(1);
            assertThat(subject.archiveVersion()).isEqualTo(ref.version());
            assertThat(subject.archiveDigest()).isEqualTo(frozen.digest());
            assertThat(subject.company()).isEqualTo(COMPANY);
            assertThat(subject.department()).isEqualTo(8);
            assertThat(subject.outgoing()).isEqualTo(OWNER);
            assertThat(subject.receiver()).isEqualTo(RECEIVER);
            assertThat(subject.draftId()).isEqualTo(single);
            assertThat(subject.draftRevision()).isEqualTo(1);
            assertThat(subject.draftDigest()).isEqualTo(HASH);
            assertThat(subject.decisionId()).isEqualTo(singleDecision);
            assertThat(subject.accountId()).isEqualTo(7);
            assertThat(subject.bindingVersion()).isEqualTo(1);
            assertThat(subject.listingId()).isEqualTo(1);
            assertThat(subject.listingVersion()).isEqualTo(1);
            assertThat(subject.transferBasis()).isEqualTo(basis);
            assertThat(prepared.until()).isAfter(clock.instant()).isBeforeOrEqualTo(clock.instant().plusSeconds(5));
            var second = archive.prepareTransferCheck(OWNER, ref, RECEIVER, singleDecision);
            assertThat(second.subject().requestNonce()).isNotEqualTo(subject.requestNonce());
            var groupCheck = archive.prepareTransferCheck(OWNER, ref, RECEIVER, groupDecision);
            assertThat(groupCheck.subject().decisionId()).isEqualTo(groupDecision);
            assertThat(groupCheck.subject().listingId()).isEqualTo(groupListing);

            assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> archive.prepareTransferCheck(OWNER, prior, RECEIVER, singleDecision));
            var current = ref;
            assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> archive.prepareTransferCheck(OWNER, current, RECEIVER + 1, singleDecision));
            assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> archive.prepareTransferCheck(OWNER, current, RECEIVER, "not-original-approval"));
            jdbc.update("UPDATE marketing_trade_draft SET source_id='9' WHERE draft_id=?", single);
            assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> archive.prepareTransferCheck(OWNER, current, RECEIVER, singleDecision));
            jdbc.update("UPDATE marketing_trade_draft SET source_id='1' WHERE draft_id=?", single);
        }
        var current = ref;
        var signedCase = transferChain ? verifySignedTransferChain(archive, current, singleDecision, groupWait ? groupDecision : null, clock) : null;
        try (var ignored = signed(ADMIN, COMPANY, MarketingHandoffStation.VERIFY_DUTY, 8L)) {
            assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> archive.prepareTransferCheck(OWNER, current, RECEIVER, singleDecision));
        }
        try (var ignored = signed(ADMIN, COMPANY, MarketingHandoffStation.ASSIGN, 8L)) {
            var expiredDuty = new MarketingHandoffJointArchive(jdbc, Clock.offset(clock, Duration.ofMinutes(5)));
            assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> expiredDuty.prepareTransferCheck(OWNER, current, RECEIVER, singleDecision));
            jdbc.update("UPDATE marketing_trade_image_candidate SET listing_version='listing-v2' WHERE draft_id=?", single);
            assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> archive.prepareTransferCheck(OWNER, current, RECEIVER, singleDecision));
            jdbc.update("UPDATE marketing_trade_image_candidate SET listing_version='listing-v1' WHERE draft_id=?", single);
        }
        jdbc.update("UPDATE marketing_trade_image_group_source_proof SET evidence_hash=? WHERE confirmation_id=?",
                hex.parseHex(HASH), groupTarget.confirmationId());
        assertThat(caseGate(readBeforeSend(archive, ref), PublicationHandoffBeforeSend.Kind.CASE_GROUP))
                .isEqualTo(PublicationHandoffBeforeSend.CaseAuthority.HISTORICAL_TRANSFER_UNVERIFIED);
        jdbc.update("UPDATE marketing_trade_image_group_source_proof SET evidence_hash=? WHERE confirmation_id=?",
                digest, groupTarget.confirmationId());
        jdbc.update("UPDATE marketing_trade_image_group_right SET revoked_epoch=?,revoked_by=? WHERE right_id=?",
                now, ADMIN, groupRightId(2));
        assertThat(caseGate(readBeforeSend(archive, ref), PublicationHandoffBeforeSend.Kind.CASE_GROUP))
                .isEqualTo(PublicationHandoffBeforeSend.CaseAuthority.ORIGINAL_RIGHTS_OR_IMAGES_CHANGED);
        jdbc.update("UPDATE marketing_case_image_expiry SET expires_epoch=? WHERE right_id=?", now - 1, singleImageRight);
        assertThat(caseGate(readBeforeSend(archive, ref), PublicationHandoffBeforeSend.Kind.CASE_SINGLE))
                .isEqualTo(PublicationHandoffBeforeSend.CaseAuthority.ORIGINAL_RIGHTS_OR_IMAGES_CHANGED);
        try (var ignored = signed(ADMIN, COMPANY, MarketingHandoffStation.ASSIGN, 8L)) {
            assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> archive.prepareTransferCheck(OWNER, current, RECEIVER, singleDecision));
            assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> archive.prepareTransferCheck(OWNER, current, RECEIVER, groupDecision));
        }
        var checked = privateCut(archive);
        assertThat(checked.supportedReceiptRefs()).noneMatch(key -> key.startsWith("CASE_MQ"));
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> authorizeListingReceipt(new MarketingHandoffItemReceipt(jdbc, clock),
                mqReceiptTarget(checked, MarketingHandoffItemReceipt.Kind.CASE_MQ, singleDecision, HASH), until, "not-case-attempt"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_handoff_work_receipt", Integer.class))
                .isEqualTo(signedCase == null ? 0 : groupWait ? 2 : 1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_attempt", Integer.class)).isZero();
        jdbc.update("UPDATE marketing_case_image_expiry SET expires_epoch=? WHERE right_id=?", now + 120, singleImageRight);
        try (var ignored = signed(ADMIN, COMPANY, MarketingHandoffStation.ASSIGN, 8L)) {
            assertThat(archive.prepareTransferCheck(OWNER, current, RECEIVER, singleDecision).subject().decisionId())
                    .isEqualTo(singleDecision);
            String attempted = seedCaseLossAttempt(7, single, singleDecision, HASH, clock.instant());
            assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> archive.prepareTransferCheck(OWNER, current, RECEIVER, singleDecision));
            assertThat(jdbc.queryForList("SELECT attempt_id FROM marketing_publication_delivery_attempt", String.class))
                    .containsExactly(attempted);
            if (signedCase != null) assertFailure(AuthzErrorCode.CONTEXT_CONFLICT,
                    () -> acceptCaseWait(signedCase.service(), signedCase.intent(), signedCase.transfer(), RECEIVER, 8));
        }
        jdbc.update("UPDATE marketing_trade_image_group_right SET revoked_epoch=NULL,revoked_by=NULL WHERE right_id=?",
                groupRightId(2));
        var evidence = new MarketingHandoffEvidenceLedger(jdbc, clock);
        var at = clock.instant();
        evidence.recordCanonical(ASSIGNMENT, 1, new Subject(COMPANY, OWNER, RECEIVER + 1, 143), ADMIN,
                "isolated-assignment-changed", at.minusSeconds(1), at.plusSeconds(60));
        evidence.recordCanonical(DUTY, 0, new Subject(COMPANY, 0, RECEIVER + 1, 143), ADMIN,
                "isolated-duty-changed", at.minusSeconds(1), at.plusSeconds(60));
        try (var ignored = signed(ADMIN, COMPANY, MarketingHandoffStation.ASSIGN, 8L)) {
            assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> archive.prepareTransferCheck(OWNER, current, RECEIVER, singleDecision));
            assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> archive.prepareTransferCheck(OWNER, current, RECEIVER + 1, groupDecision));
        }
        if (nativeDb) System.out.println("HANDOFF_BEFORE_SEND_CASE_AUTHORITY_MYSQL_OK");
        if (transferChain) System.out.println(nativeDb ? "HANDOFF_TRANSFER_CHAIN_MYSQL_OK" : "HANDOFF_TRANSFER_CHAIN_H2_OK");
        if (signedCase != null) System.out.println(nativeDb ? "HANDOFF_CASE_WAIT_RECEIPT_MYSQL_OK" : "HANDOFF_CASE_WAIT_RECEIPT_H2_OK");
    }

    private CaseWaitProbe verifySignedTransferChain(MarketingHandoffJointArchive archive, MarketingHandoffJointArchive.Ref ref,
            String decision, String groupDecision, Clock clock) throws Exception {
        var origin = new HandoffTransferListingFixture(nativeDb, OWNER);
        var marketingKeys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var listingKeys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var wrongMarketing = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var operation = AuthzRpcOperation.CHECK_MARKETING_HANDOFF_TRANSFER;
        String marketingId = "marketing-handoff-rehearsal", listingId = "listing-handoff-rehearsal";
        var issuer = origin.issuer(auth, marketingKeys, listingKeys, KEY, marketingId, listingId, Set.of(operation), clock);
        var secondIssuer = origin.issuer(auth, marketingKeys, listingKeys, KEY, marketingId, listingId, Set.of(operation), clock);
        var wrongService = origin.issuer(auth, wrongMarketing, listingKeys, KEY, marketingId, listingId, Set.of(operation), clock);
        var deniedOperation = origin.issuer(auth, marketingKeys, listingKeys, KEY, marketingId, listingId, Set.of(), clock);
        var selection = new ListingHandoffTransferRequest.Selection(OWNER, RECEIVER, ref.assignment(), 8, ref.version(), decision);
        var trusted = Map.of(listingId, listingKeys.getPublic());
        var roundTrip = new MarketingHandoffTransferCheck(archive, (request, original, digest, ingress, proof) -> {
            assertFailure(AuthzErrorCode.AUTHENTICATION_FAILED, () -> wrongService.check(request, original, digest, ingress, proof));
            assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> deniedOperation.check(request, original, digest, ingress, proof));
            assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> issuer.check(request, original, NEW_HASH, ingress, proof));
            assertThat(origin.consumed()).isZero();
            var receipt = issuer.check(request, original, digest, ingress, proof);
            // 重启一个签发对象仍共享数据库防重记录；替换外层 nonce 不会生成第二张证明。
            byte[] salt = new byte[32];
            new SecureRandom().nextBytes(salt);
            var replay = AuthzSignature.sign(new CallerProof(proof.callerService(), proof.audience(), proof.operation(),
                    proof.requestId(), proof.requestHash(), Base64.getUrlEncoder().withoutPadding().encodeToString(salt),
                    proof.issuedAtEpochSecond(), proof.expiresAtEpochSecond(), proof.algorithm(), proof.keyId(), null),
                    marketingKeys.getPrivate());
            assertFailure(AuthzErrorCode.REPLAY_DETECTED, () -> secondIssuer.check(request, original, digest, ingress, replay));
            return receipt;
        }, trusted, marketingId, marketingKeys.getPrivate(), clock);
        runTransferCheck(roundTrip, selection, MarketingHandoffStation.ASSIGN);
        assertThat(origin.consumed()).isEqualTo(1);
        assertFailure(AuthzErrorCode.PERMISSION_DENIED,
                () -> runTransferCheck(roundTrip, selection, MarketingHandoffStation.VERIFY_DUTY));
        assertThat(origin.consumed()).isEqualTo(1);

        var straight = new MarketingHandoffTransferCheck(archive, issuer, trusted, marketingId, marketingKeys.getPrivate(), clock);
        origin.listingVersion(2);
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> runTransferCheck(straight, selection, MarketingHandoffStation.ASSIGN));
        origin.listingVersion(1);
        var revokedDuringCall = new MarketingHandoffTransferCheck(archive, (request, original, digest, ingress, proof) -> {
            var receipt = issuer.check(request, original, digest, ingress, proof);
            jdbc.update("UPDATE marketing_department_channel_grant SET active=0 WHERE account_id=7 AND actor_user_id=? AND operation='PUBLISH'", OWNER);
            return receipt;
        }, trusted, marketingId, marketingKeys.getPrivate(), clock);
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT,
                () -> runTransferCheck(revokedDuringCall, selection, MarketingHandoffStation.ASSIGN));
        jdbc.update("UPDATE marketing_department_channel_grant SET active=1 WHERE account_id=7 AND actor_user_id=? AND operation='PUBLISH'", OWNER);
        assertThat(count("marketing_handoff_work_receipt")).isZero();
        assertThat(count("marketing_publication_delivery_attempt")).isZero();
        if (!"1".equals(System.getenv("BK_HANDOFF_CASE_WAIT_RECEIPT_ONLY"))) return null;
        var signed = verifyCaseWaitReceipt(archive, ref, clock, straight, selection);
        verifyCaseWaitAudit(archive, ref, clock, straight, revokedDuringCall, selection, origin);
        if (groupDecision != null) {
            var group = new ListingHandoffTransferRequest.Selection(OWNER, RECEIVER, ref.assignment(), 8, ref.version(), groupDecision);
            verifyGroupWaitReceiptAndAudit(archive, ref, clock, straight, selection, group, origin);
        }
        return signed;
    }

    private CaseWaitProbe verifyCaseWaitReceipt(MarketingHandoffJointArchive archive, MarketingHandoffJointArchive.Ref ref,
            Clock clock, MarketingHandoffTransferCheck checker, ListingHandoffTransferRequest.Selection selection) throws Exception {
        var checked = privateCut(archive);
        var target = mqReceiptTarget(checked, MarketingHandoffItemReceipt.Kind.CASE_WAIT, selection.decisionId(), null);
        assertThat(target.cut()).isEqualTo(ref);
        var service = new MarketingHandoffItemReceipt(jdbc, clock);
        var until = clock.instant().plusSeconds(70);
        var accept = authorizeListingReceipt(service, target, until, "case-wait-accept");
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> authorizeListingReceipt(service, target, until, "different-permit"));
        assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> acceptListingReceipt(service, accept, RECEIVER, 8));
        var proof = runTransferCheck(checker, selection, MarketingHandoffStation.ASSIGN);
        assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> acceptCaseWait(service, accept, proof, ADMIN, 8));
        assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> acceptCaseWait(service, accept, proof, RECEIVER, 9));
        assertFailure(AuthzErrorCode.EXPIRED, () -> acceptCaseWait(
                new MarketingHandoffItemReceipt(jdbc, Clock.offset(clock, Duration.ofSeconds(6))), accept, proof, RECEIVER, 8));

        int changed = jdbc.update("UPDATE marketing_department_channel_grant SET active=0 WHERE account_id=7 AND actor_user_id=? AND operation='PUBLISH'", OWNER);
        assertThat(changed).isOne();
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> acceptCaseWait(service, accept, proof, RECEIVER, 8));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_handoff_work_receipt WHERE receipt_ref IS NOT NULL",
                Integer.class)).isZero();
        jdbc.update("UPDATE marketing_department_channel_grant SET active=1 WHERE account_id=7 AND actor_user_id=? AND operation='PUBLISH'", OWNER);
        var accountProof = runTransferCheck(checker, selection, MarketingHandoffStation.ASSIGN);
        jdbc.update("UPDATE marketing_campaign_account SET active=0 WHERE id=7");
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> acceptCaseWait(service, accept, accountProof, RECEIVER, 8));
        jdbc.update("UPDATE marketing_campaign_account SET active=1 WHERE id=7");
        var currentProof = runTransferCheck(checker, selection, MarketingHandoffStation.ASSIGN);
        var receipt = acceptCaseWait(service, accept, currentProof, RECEIVER, 8);
        var repeatedProof = runTransferCheck(checker, selection, MarketingHandoffStation.ASSIGN);
        assertThat(acceptCaseWait(service, accept, repeatedProof, RECEIVER, 8)).isEqualTo(receipt);
        var differentRequest = receiptIntent(MarketingHandoffItemReceipt.Action.ACCEPT, accept.permit(), target, "different-id");
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> acceptCaseWait(service, differentRequest, repeatedProof, RECEIVER, 8));
        assertThat(jdbc.queryForList("SELECT receipt_ref FROM marketing_handoff_work_receipt WHERE item_kind='CASE_WAIT'", String.class))
                .containsExactly(receipt.ref().toString());
        assertThat(count("marketing_publication_delivery_attempt")).isZero();
        try (var ignored = signedAudit(8)) {
            var stats = new MarketingHandoffReceiptAudit(jdbc, clock).inspect(OWNER, ref);
            assertThat(stats.validReceipts()).isZero();
            assertThat(stats.closureBlocker()).isEqualTo(INCOMPLETE_INVENTORY);
        }
        return new CaseWaitProbe(service, accept, repeatedProof);
    }

    private void verifyCaseWaitAudit(MarketingHandoffJointArchive archive, MarketingHandoffJointArchive.Ref ref,
            Clock clock, MarketingHandoffTransferCheck checker, MarketingHandoffTransferCheck revokedDuringCall,
            ListingHandoffTransferRequest.Selection selection, HandoffTransferListingFixture origin) throws Exception {
        var service = new MarketingHandoffItemReceipt(jdbc, clock);
        var privateIntent = authorizePrivate(service, privateTarget(privateCut(archive), "ORIGINAL", new UUID(3, 24)),
                clock.instant().plusSeconds(70), "unaffected-private-audit");
        acceptPrivate(service, privateIntent);
        var audit = new MarketingHandoffReceiptAudit(jdbc, clock);
        MarketingHandoffReceiptAudit.Result base;
        try (var ignored = signedAudit(8)) {
            base = audit.inspect(OWNER, ref);
        }
        assertThat(base.validReceipts()).isOne();
        assertThat(base.uncoveredItems()).isGreaterThan(1);
        assertThat(inspectTransfer(audit, checker, selection)).isEqualTo(new MarketingHandoffReceiptAudit.Result(
                base.validReceipts() + 1, base.awaitingReceipt(), base.invalidPermit(), base.uncoveredItems() - 1,
                INCOMPLETE_INVENTORY));
        assertFailure(AuthzErrorCode.EXPIRED, () -> inspectTransfer(
                new MarketingHandoffReceiptAudit(jdbc, Clock.offset(clock, Duration.ofSeconds(6))), checker, selection));
        origin.listingVersion(2);
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> inspectTransfer(audit, checker, selection));
        origin.listingVersion(1);
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> inspectTransfer(audit, revokedDuringCall, selection));
        jdbc.update("UPDATE marketing_department_channel_grant SET active=1 WHERE account_id=7 AND actor_user_id=? AND operation='PUBLISH'", OWNER);
        try (var ignored = signedAudit(8)) {
            assertThat(audit.inspect(OWNER, ref)).isEqualTo(base);
        }
        assertThat(count("marketing_handoff_work_receipt")).isOne();
        assertThat(count("marketing_handoff_private_receipt")).isOne();
        assertThat(count("marketing_publication_delivery_attempt")).isZero();
        System.out.println(nativeDb ? "HANDOFF_CASE_WAIT_AUDIT_MYSQL_OK" : "HANDOFF_CASE_WAIT_AUDIT_H2_OK");
    }

    private void verifyGroupWaitReceiptAndAudit(MarketingHandoffJointArchive archive, MarketingHandoffJointArchive.Ref ref,
            Clock clock, MarketingHandoffTransferCheck checker, ListingHandoffTransferRequest.Selection single,
            ListingHandoffTransferRequest.Selection group, HandoffTransferListingFixture origin) throws Exception {
        var service = new MarketingHandoffItemReceipt(jdbc, clock);
        var target = mqReceiptTarget(privateCut(archive), MarketingHandoffItemReceipt.Kind.CASE_WAIT, group.decisionId(), null);
        var intent = authorizeListingReceipt(service, target, clock.instant().plusSeconds(60), "case-wait-group-accept");
        var audit = new MarketingHandoffReceiptAudit(jdbc, clock);
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> inspectTransfer(audit, checker, group));
        var singleProof = runTransferCheck(checker, single, MarketingHandoffStation.ASSIGN);
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> acceptCaseWait(service, intent, singleProof, RECEIVER, 8));
        var groupProof = runTransferCheck(checker, group, MarketingHandoffStation.ASSIGN);
        assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> acceptCaseWait(service, intent, groupProof, ADMIN, 8));
        var receipt = acceptCaseWait(service, intent, groupProof, RECEIVER, 8);
        var freshGroupProof = runTransferCheck(checker, group, MarketingHandoffStation.ASSIGN);
        assertThat(acceptCaseWait(service, intent, freshGroupProof, RECEIVER, 8)).isEqualTo(receipt);
        var otherKey = receiptIntent(MarketingHandoffItemReceipt.Action.ACCEPT, intent.permit(), target, "group-different-key");
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> acceptCaseWait(service, otherKey, freshGroupProof, RECEIVER, 8));

        MarketingHandoffReceiptAudit.Result base;
        try (var ignored = signedAudit(8)) {
            base = audit.inspect(OWNER, ref);
        }
        assertThat(base.validReceipts()).isOne();
        var expected = new MarketingHandoffReceiptAudit.Result(base.validReceipts() + 1, base.awaitingReceipt(),
                base.invalidPermit(), base.uncoveredItems() - 1, INCOMPLETE_INVENTORY);
        assertThat(inspectTransfer(audit, checker, group)).isEqualTo(expected);
        var batch = new ListingHandoffTransferRequest.Batch(List.of(single, group));
        assertThat(new ListingHandoffTransferRequest.Batch(List.of(group, single)).ingressBody())
                .isEqualTo(batch.ingressBody());
        assertFailure(AuthzErrorCode.INVALID_ARGUMENT, () -> new ListingHandoffTransferRequest.Batch(List.of(single, single)));
        var otherReceiver = new ListingHandoffTransferRequest.Selection(group.outgoing(), group.receiver() + 1,
                group.assignment(), group.department(), group.archiveVersion(), group.decisionId());
        assertFailure(AuthzErrorCode.INVALID_ARGUMENT,
                () -> new ListingHandoffTransferRequest.Batch(List.of(single, otherReceiver)));
        var batchExpected = new MarketingHandoffReceiptAudit.Result(base.validReceipts() + 2, base.awaitingReceipt(),
                base.invalidPermit(), base.uncoveredItems() - 2, INCOMPLETE_INVENTORY);
        assertThat(inspectTransfers(audit, checker, batch)).isEqualTo(batchExpected);
        // 单项原签名不能换成批签名；签收账本和已核素材都不改。
        var wrongBinding = new java.util.concurrent.atomic.AtomicReference<RequestBinding>();
        try (var ignored = signed(ADMIN, COMPANY, List.of(MarketingHandoffStation.ASSIGN,
                com.bkanent.common.authz.MarketingHandoffOperations.AUTHORIZE_PRIVATE_RECEIPT,
                com.bkanent.common.authz.MarketingHandoffOperations.AUTHORIZE_WORK_RECEIPT), 8L,
                single.ingressBody(), ListingHandoffTransferRequest.PATH, wrongBinding::set)) {
            assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> audit.inspectWithTransfers(batch,
                    wrongBinding.get(), AuthzCanonicalHash.credentialDigest(TOKEN), checker));
        }
        for (int position : List.of(1, 2)) {
            var live = runTransferCheck(checker, group, MarketingHandoffStation.ASSIGN);
            assertThat(jdbc.update("UPDATE marketing_trade_image_group_right SET revoked_epoch=?,revoked_by=? WHERE right_id=?",
                    clock.instant().getEpochSecond(), ADMIN, groupRightId(position))).isOne();
            assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> acceptCaseWait(service, intent, live, RECEIVER, 8));
            assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> inspectTransfer(audit, checker, group));
            assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> inspectTransfers(audit, checker, batch));
            assertThat(inspectTransfer(audit, checker, single)).isEqualTo(expected);
            jdbc.update("UPDATE marketing_trade_image_group_right SET revoked_epoch=NULL,revoked_by=NULL WHERE right_id=?",
                    groupRightId(position));
        }
        jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=2 WHERE image_uuid=?", UNUSED_ORIGINAL.toString());
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> inspectTransfer(audit, checker, group));
        jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=1 WHERE image_uuid=?", UNUSED_ORIGINAL.toString());
        origin.listingVersion(2);
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> inspectTransfer(audit, checker, group));
        origin.listingVersion(1);
        assertThat(inspectTransfer(audit, checker, group)).isEqualTo(expected);
        assertThat(jdbc.queryForList("SELECT receipt_ref FROM marketing_handoff_work_receipt WHERE work_ref=?", String.class,
                group.decisionId())).containsExactly(receipt.ref().toString());
        assertThat(count("marketing_handoff_work_receipt")).isEqualTo(2);
        assertThat(count("marketing_publication_delivery_attempt")).isZero();
        assertThat(inspectTransfers(audit, checker, batch)).isEqualTo(batchExpected);
        System.out.println(nativeDb ? "HANDOFF_BATCH_WAIT_RECEIPT_AUDIT_MYSQL_OK" : "HANDOFF_BATCH_WAIT_RECEIPT_AUDIT_H2_OK");
        System.out.println(nativeDb ? "HANDOFF_GROUP_WAIT_RECEIPT_AUDIT_MYSQL_OK" : "HANDOFF_GROUP_WAIT_RECEIPT_AUDIT_H2_OK");
    }

    private MarketingHandoffReceiptAudit.Result inspectTransfers(MarketingHandoffReceiptAudit audit,
            MarketingHandoffTransferCheck checker, ListingHandoffTransferRequest.Batch batch) {
        var binding = new java.util.concurrent.atomic.AtomicReference<RequestBinding>();
        try (var ignored = signed(ADMIN, COMPANY, List.of(MarketingHandoffStation.ASSIGN,
                com.bkanent.common.authz.MarketingHandoffOperations.AUTHORIZE_PRIVATE_RECEIPT,
                com.bkanent.common.authz.MarketingHandoffOperations.AUTHORIZE_WORK_RECEIPT), 8L,
                batch.ingressBody(), ListingHandoffTransferRequest.Batch.PATH, binding::set)) {
            return audit.inspectWithTransfers(batch, binding.get(), AuthzCanonicalHash.credentialDigest(TOKEN), checker);
        }
    }

    private MarketingHandoffReceiptAudit.Result inspectTransfer(MarketingHandoffReceiptAudit audit,
            MarketingHandoffTransferCheck checker, ListingHandoffTransferRequest.Selection selection) {
        var binding = new java.util.concurrent.atomic.AtomicReference<RequestBinding>();
        try (var ignored = signed(ADMIN, COMPANY, List.of(MarketingHandoffStation.ASSIGN,
                com.bkanent.common.authz.MarketingHandoffOperations.AUTHORIZE_PRIVATE_RECEIPT,
                com.bkanent.common.authz.MarketingHandoffOperations.AUTHORIZE_WORK_RECEIPT), 8L,
                selection.ingressBody(), ListingHandoffTransferRequest.PATH, binding::set)) {
            return audit.inspectWithTransfer(selection, binding.get(), AuthzCanonicalHash.credentialDigest(TOKEN), checker);
        }
    }

    private MarketingHandoffItemReceipt.Receipt acceptCaseWait(MarketingHandoffItemReceipt service,
            MarketingHandoffItemReceipt.Intent accept, MarketingHandoffTransferCheck.Verified proof, long actor,
            long department) throws Exception {
        return signedReceipt(actor, com.bkanent.common.authz.MarketingHandoffOperations.ACCEPT_WORK_RECEIPT, department,
                accept, b -> service.accept(accept, b, AuthzCanonicalHash.credentialDigest(TOKEN), proof));
    }

    private record CaseWaitProbe(MarketingHandoffItemReceipt service, MarketingHandoffItemReceipt.Intent intent,
                                 MarketingHandoffTransferCheck.Verified transfer) { }

    private MarketingHandoffTransferCheck.Verified runTransferCheck(MarketingHandoffTransferCheck checker, ListingHandoffTransferRequest.Selection selection,
            String permission) {
        var binding = new java.util.concurrent.atomic.AtomicReference<RequestBinding>();
        try (var ignored = signed(ADMIN, COMPANY, permission, 8L, selection.ingressBody(), ListingHandoffTransferRequest.PATH,
                binding::set)) {

            return checker.verify(selection, binding.get(), AuthzCanonicalHash.credentialDigest(TOKEN));
        }
    }

    private static PublicationHandoffBeforeSend.CaseAuthority caseGate(List<PublicationHandoffBeforeSend.Item> rows,
            PublicationHandoffBeforeSend.Kind kind) {
        return rows.stream().filter(row -> row.kind() == kind).findFirst().orElseThrow().caseAuthority();
    }

    private MarketingHandoffJointArchive.Ref captureBeforeSend(MarketingHandoffJointArchive archive) {
        try (var ignored = signed(ADMIN, COMPANY, MarketingHandoffStation.ASSIGN, 8L)) {
            return archive.capture(OWNER).ref();
        }
    }

    private List<PublicationHandoffBeforeSend.Item> readBeforeSend(MarketingHandoffJointArchive archive,
            MarketingHandoffJointArchive.Ref ref) {
        try (var ignored = signed(ADMIN, COMPANY, MarketingHandoffStation.ASSIGN, 8L)) {
            return archive.diagnoseBeforeSend(OWNER, ref);
        }
    }

    @Test
    void waitingListingReceiptRequiresOriginalPlanApprovalAndRightsWithoutSending() throws Exception {
        var clock = Clock.systemUTC();
        var authority = new MarketingHandoffEvidenceLedger(jdbc, clock);
        var until = authority.findCanonicalPair(COMPANY, OWNER)
                .map(pair -> authority.latest(pair.duty().key()).orElseThrow().until().minusSeconds(10))
                .orElseGet(() -> seedCurrentPrivatePair(clock));
        var archive = new MarketingHandoffJointArchive(jdbc, clock);
        var receipts = new MarketingHandoffItemReceipt(jdbc, clock);
        var task = "listing-wait-receipt-task";
        var content = "mwd-wait-receipt";
        var plan = UUID.randomUUID().toString();
        var expires = clock.instant().plusSeconds(155).toEpochMilli();
        var snapshot = seedSignableWaitingListing(task, content, plan, expires);
        var checked = privateCut(archive);
        assertThat(checked.supportedReceiptRefs()).contains("LISTING_WAIT:" + plan);
        var target = mqReceiptTarget(checked, MarketingHandoffItemReceipt.Kind.LISTING_WAIT, plan, null);
        var wrongKind = mqReceiptTarget(checked, MarketingHandoffItemReceipt.Kind.LISTING_MQ, plan, target.itemDigest());
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> authorizeListingReceipt(receipts, wrongKind, until, "not-an-attempt"));
        var intent = authorizeListingReceipt(receipts, target, until, "waiting-receive");
        assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> acceptListingReceipt(receipts, intent, ADMIN, 8));
        assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> acceptListingReceipt(receipts, intent, RECEIVER, 9));
        var signed = acceptListingReceipt(receipts, intent, RECEIVER, 8);
        assertThat(acceptListingReceipt(receipts, intent, RECEIVER, 8)).isEqualTo(signed);
        try (var ignored = signedAudit(8)) {
            assertThat(new MarketingHandoffReceiptAudit(jdbc, clock).inspect(OWNER, target.cut()).validReceipts()).isEqualTo(1);
        }

        // 只变原稿冻结正文、原图指针、发布委托或原许可，旧签收都不能继续作为现行凭据。
        String raw = jdbc.queryForObject("SELECT frozen_state_json FROM marketing_publication_workflow WHERE task_id=?", String.class, task);
        jdbc.update("UPDATE marketing_publication_workflow SET frozen_state_json=? WHERE task_id=?",
                raw.replace("隔离原稿", "被改写的稿"), task);
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> acceptListingReceipt(receipts, intent, RECEIVER, 8));
        jdbc.update("UPDATE marketing_publication_workflow SET frozen_state_json=? WHERE task_id=?", raw, task);
        jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=2 WHERE image_uuid=?", ORIGINAL.toString());
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> acceptListingReceipt(receipts, intent, RECEIVER, 8));
        jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=1 WHERE image_uuid=?", ORIGINAL.toString());
        jdbc.update("UPDATE marketing_department_channel_grant SET active=0 WHERE account_id=73 AND actor_user_id=?", OWNER);
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> acceptListingReceipt(receipts, intent, RECEIVER, 8));
        jdbc.update("UPDATE marketing_department_channel_grant SET active=1 WHERE account_id=73 AND actor_user_id=?", OWNER);
        jdbc.update("UPDATE marketing_publication_right SET revoked_at=CURRENT_TIMESTAMP(6),revoked_by=? WHERE right_id=?",
                ADMIN, GRANT.toString());
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> acceptListingReceipt(receipts, intent, RECEIVER, 8));
        jdbc.update("UPDATE marketing_publication_right SET revoked_at=NULL,revoked_by=NULL WHERE right_id=?", GRANT.toString());
        jdbc.update("UPDATE marketing_publication_workflow SET expires_ms=1 WHERE task_id=?", task);
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> acceptListingReceipt(receipts, intent, RECEIVER, 8));
        jdbc.update("UPDATE marketing_publication_workflow SET expires_ms=? WHERE task_id=?", expires, task);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_attempt", Integer.class)).isZero();

        // 测试独立建立真实原投递尝试；它不是签收生成的，也不能借接任收据确认。
        var delivery = new DepartmentPublicationDeliveryLedger(jdbc);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
        var key = new DepartmentPublicationDeliveryLedger.Key(task, "isolated-first-after-wait-receipt");
        tx.executeWithoutResult(status -> {
            delivery.createOrRead(key, new DepartmentPublicationDeliveryLedger.Facts(OWNER, 8, 73, 1,
                    "PUBLICATION_MQ", plan, 1, snapshot, content, 1, HASH,
                    List.of(new DepartmentPublicationDeliveryLedger.RightUse(GRANT.toString(), ORIGINAL.toString(),
                            1, HASH, "SALES_PROMOTION"))));
            delivery.claim(key, Duration.ofSeconds(100)).orElseThrow();
        });
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> acceptListingReceipt(receipts, intent, RECEIVER, 8));
        assertThat(jdbc.queryForObject("SELECT receipt_ref FROM marketing_handoff_work_receipt WHERE item_kind='LISTING_WAIT'",
                String.class)).isEqualTo(signed.ref().toString());
        assertThat(jdbc.queryForObject("SELECT stage FROM marketing_publication_workflow WHERE task_id=?", String.class, task))
                .isEqualTo("WAITING_CONFIRM");
        if (nativeDb) System.out.println("HANDOFF_WAITING_LISTING_RECEIPT_MYSQL_OK");
    }

    private String seedSignableWaitingListing(String task, String content, String plan, long expires) {
        original(ORIGINAL, OWNER);
        jdbc.update("""
                INSERT INTO marketing_draft_image_publication(image_uuid,image_revision,image_hash,owner_user_id)
                VALUES (?,1,?,?)
                """, ORIGINAL.toString(), HASH, OWNER);
        jdbc.update("""
                INSERT INTO marketing_campaign_account(id,platform,external_account_ref,permission_code,data_mode,active)
                VALUES (73,'XIAOHONGSHU','isolated-current-listing','isolated-waiting-receipt','REAL',1)
                """);
        jdbc.update("""
                INSERT INTO marketing_department_channel(account_id,department_id,external_user_id,endpoint_key,bound_by)
                VALUES (73,8,'isolated-current-listing','isolated-current-endpoint',?)
                """, ADMIN);
        jdbc.update("""
                INSERT INTO marketing_department_channel_grant(account_id,actor_user_id,operation,binding_version,active,assigned_by)
                VALUES (73,?,'PUBLISH',1,1,?)
                """, OWNER, ADMIN);
        jdbc.update("""
                INSERT INTO marketing_publication_right(right_id,account_id,binding_version,content_id,content_revision,
                    content_hash,image_uuid,image_version,image_hash,purpose,approved_by,evidence_ref)
                VALUES (?,73,1,?,1,?,?,1,?,'SALES_PROMOTION',?,'isolated-original-right')
                """, GRANT.toString(), content, HASH, ORIGINAL.toString(), HASH, ADMIN);
        var json = new ObjectMapper();
        var draft = json.createObjectNode().put("title", "隔离原稿");
        var ref = draft.putObject("ref").put("contentId", content).put("revision", 1).put("contentHash", HASH);
        draft.putArray("assetRefs").addObject().put("assetId", ORIGINAL.toString())
                .put("version", 1).put("contentHash", HASH);
        jdbc.update("INSERT INTO marketing_workflow_draft(content_id,owner_user_id,current_revision) VALUES (?,?,1)", content, OWNER);
        jdbc.update("INSERT INTO marketing_workflow_draft_revision(content_id,revision_no,content_hash,draft_json,listing_snapshot_json,created_at)"
                + " VALUES (?,1,?,?,'{}',CURRENT_TIMESTAMP(6))", content, HASH, draft.toString());
        var reviewTask = "isolated-wait-review";
        jdbc.update("""
                INSERT INTO marketing_workflow_draft_task(task_id,idempotency_scope,owner_user_id,run_id,session_id,workflow_id,
                    action_name,initial_request_json,stage)
                VALUES (?,?,?,'isolated-run','isolated-session','isolated-workflow','marketing.draft.submit','{}','DONE')
                """, reviewTask, HASH, OWNER);
        jdbc.update("""
                INSERT INTO marketing_workflow_draft_audit(task_id,request_message_id,event_kind,owner_user_id,approval_id,details_json,recorded_at)
                VALUES (?,'isolated-decision','APPROVED',?,'isolated-wait-approval','{}',CURRENT_TIMESTAMP(6))
                """, reviewTask, OWNER);
        jdbc.update("""
                INSERT INTO marketing_workflow_draft_approval(approval_id,content_id,revision_no,task_id,owner_user_id,
                    confirmed_listing_snapshot_json,approved_at)
                VALUES ('isolated-wait-approval',?,1,?,?,'{}',CURRENT_TIMESTAMP(6))
                """, content, reviewTask, OWNER);
        var approved = new ApprovedPublicationContent(jdbc, json).find(ref,
                new DepartmentPublicationAuthority.Channel(73, 8, "isolated-current-listing", "isolated-current-endpoint", 1, true));
        var view = json.createObjectNode().put("deliveryMode", "ROCKETMQ");
        view.putObject("target").put("accountId", "73").put("departmentId", "8");
        var planRef = view.putObject("ref").put("planId", plan).put("planVersion", 1);
        view.set("approvedDraft", approved.approvedDraft());
        var root = json.createObjectNode().put("bindingVersion", 1).put("expiresMs", expires).put("deliveryMode", "ROCKETMQ");
        root.set("plan", view.deepCopy());
        root.putArray("rights").add(GRANT.toString());
        var snapshot = CampaignHash.sha256(CampaignHash.canonicalJson(json.convertValue(root, java.util.Map.class), json));
        planRef.put("snapshotHash", snapshot);
        var frozen = json.createObjectNode().put("bindingVersion", 1);
        frozen.set("view", view);
        frozen.putArray("rightIds").add(GRANT.toString());
        seedListingReceiptPlan(task, content, expires);
        jdbc.update("UPDATE marketing_publication_workflow SET frozen_state_json=? WHERE task_id=?", frozen.toString(), task);
        jdbc.update("UPDATE marketing_publication_plan_image_ref SET plan_id=?,snapshot_hash=? WHERE task_id=?", plan, snapshot, task);
        return snapshot;
    }

    @Test
    void listingAttemptReceiptsRequireCurrentOriginalAttemptAndNeverGrantSend() throws Exception {
        var clock = Clock.systemUTC();
        var current = new MarketingHandoffEvidenceLedger(jdbc, clock);
        if (!nativeDb) seedCurrentPrivatePair(clock);
        var pair = current.findCanonicalPair(COMPANY, OWNER).orElseThrow();
        var until = current.latest(pair.duty().key()).orElseThrow().until().minusSeconds(10);
        assertThat(until).isAfter(clock.instant());
        var archive = new MarketingHandoffJointArchive(jdbc, clock);
        var receipts = new MarketingHandoffItemReceipt(jdbc, clock);
        var source = new DepartmentPublicationDeliveryLedger(jdbc);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
        var id = "listing-receipt-original";
        var alt = "listing-receipt-alternate";
        var targetContent = "mwd-listing-receipt";
        var waitingExpires = clock.instant().plusSeconds(600).toEpochMilli();
        seedListingReceiptPlan(id, targetContent, waitingExpires);
        seedListingReceiptPlan(alt, targetContent, waitingExpires);
        var pending = privateCut(archive);
        var pendingItem = pending.frozen().items().stream().filter(item -> item.ref().startsWith("LISTING_MQ_PENDING:"))
                .findFirst().orElseThrow();
        assertThat(pending.supportedReceiptRefs()).doesNotContain(pendingItem.ref());
        var noAttempt = listingReceiptTarget(pending, UUID.randomUUID().toString(), pendingItem.version());
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> authorizeListingReceipt(receipts, noAttempt, until, "only-a-plan"));
        jdbc.update("UPDATE marketing_publication_workflow SET expires_ms=1 WHERE task_id IN (?,?)", id, alt);
        assertThat(privateCut(archive).frozen().items()).noneMatch(item -> item.ref().startsWith("LISTING_MQ_PENDING:"));
        jdbc.update("UPDATE marketing_publication_workflow SET expires_ms=? WHERE task_id IN (?,?)", waitingExpires, id, alt);

        var original = new DepartmentPublicationDeliveryLedger.Key(id, "listing-receipt-real-command");
        var facts = listingReceiptFacts(id, targetContent);
        tx.executeWithoutResult(status -> {
            source.createOrRead(original, facts);
            source.claim(original, Duration.ofSeconds(150)).orElseThrow();
        });
        var occupied = source.find(original).orElseThrow();
        assertThat(occupied.status()).isEqualTo(DepartmentPublicationDeliveryLedger.Status.CLAIMED);
        var activeCut = privateCut(archive);
        var active = listingReceiptTarget(activeCut, occupied.attemptId(), null);
        assertThat(activeCut.supportedReceiptRefs()).contains("LISTING_MQ:" + occupied.attemptId());
        var incoming = authorizeListingReceipt(receipts, active, until, "occupied-ack");
        assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> acceptListingReceipt(receipts, incoming, ADMIN, 8));
        assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> acceptListingReceipt(receipts, incoming, RECEIVER, 9));
        assertThat(acceptListingReceipt(receipts, incoming, RECEIVER, 8)).isEqualTo(acceptListingReceipt(receipts, incoming, RECEIVER, 8));
        assertThat(source.find(original)).contains(occupied);

        // 改写图版索引或同目标出现第二条竞争记录时，旧签收不再是当前凭据。
        jdbc.update("UPDATE marketing_publication_plan_image_ref SET content_revision=2 WHERE task_id=?", id);
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> acceptListingReceipt(receipts, incoming, RECEIVER, 8));
        jdbc.update("UPDATE marketing_publication_plan_image_ref SET content_revision=1 WHERE task_id=?", id);
        var other = new DepartmentPublicationDeliveryLedger.Key(alt, "isolated-conflicting-command");
        tx.executeWithoutResult(status -> {
            source.createOrRead(other, listingReceiptFacts(alt, targetContent));
            // 只在未提交的探针事务内模拟重复目标，真实账本仍只有原尝试。
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_attempt WHERE content_id=?",
                    Integer.class, targetContent)).isEqualTo(2);
            assertThat(PublicationHandoffQueueLedger.matchesCurrentReceiptAttempt(jdbc, OWNER, 8,
                    PublicationHandoffQueueLedger.read(jdbc, OWNER, 8, clock.instant()).stream()
                            .filter(item -> item.target().contentId().equals(targetContent)).findFirst().orElseThrow())).isFalse();
            status.setRollbackOnly();
        });
        assertThat(source.find(other)).isEmpty();

        jdbc.update("UPDATE marketing_publication_delivery_attempt SET lease_expires_at=? WHERE attempt_id=?",
                Timestamp.from(clock.instant().minusSeconds(5)), occupied.attemptId());
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> acceptListingReceipt(receipts, incoming, RECEIVER, 8));
        var expired = privateCut(archive);
        var notYetRecorded = listingReceiptTarget(expired, occupied.attemptId(), null);
        assertThat(expired.supportedReceiptRefs()).doesNotContain("LISTING_MQ:" + occupied.attemptId());
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () ->
                authorizeListingReceipt(receipts, notYetRecorded, until, "elapsed-not-durable"));
        assertThat(source.find(original).orElseThrow().status()).isEqualTo(DepartmentPublicationDeliveryLedger.Status.CLAIMED);

        // 由原投递账本独立记录未知；重新盘点并独立签收，消息键和业务回执仍是原来的。
        tx.executeWithoutResult(status -> assertThat(source.expireClaim(original)).isTrue());
        var resolvedScope = privateCut(archive);
        var unknown = listingReceiptTarget(resolvedScope, occupied.attemptId(), null);
        assertThat(unknown.itemDigest()).isNotEqualTo(active.itemDigest()).isNotEqualTo(notYetRecorded.itemDigest());
        var later = authorizeListingReceipt(receipts, unknown, until, "unknown-ack");
        var exactUnknown = source.find(original).orElseThrow();
        assertThat(exactUnknown.status()).isEqualTo(DepartmentPublicationDeliveryLedger.Status.OUTCOME_UNKNOWN);
        assertThat(exactUnknown.receiptId()).isEqualTo(occupied.receiptId());
        assertThat(exactUnknown.facts()).isEqualTo(occupied.facts());
        var signedUnknown = acceptListingReceipt(receipts, later, RECEIVER, 8);
        assertThat(acceptListingReceipt(receipts, later, RECEIVER, 8)).isEqualTo(signedUnknown);
        assertThat(source.find(original)).contains(exactUnknown);
        try (var ignored = signedAudit(8)) {
            assertThat(new MarketingHandoffReceiptAudit(jdbc, clock).inspect(OWNER, unknown.cut()).validReceipts()).isEqualTo(1);
        }

        String doneTask = "listing-already-enqueued";
        String doneContent = "mwd-already-enqueued";
        seedListingReceiptPlan(doneTask, doneContent, waitingExpires);
        var done = new DepartmentPublicationDeliveryLedger.Key(doneTask, "isolated-enqueue-ack");
        var lastClaim = tx.execute(status -> {
            source.createOrRead(done, listingReceiptFacts(doneTask, doneContent));
            return source.claim(done, Duration.ofSeconds(120)).orElseThrow();
        });
        var lastActive = privateCut(archive);
        var definitiveSubject = source.find(done).orElseThrow().attemptId();
        var beforeDefinite = authorizeListingReceipt(receipts, listingReceiptTarget(lastActive, definitiveSubject, null),
                until, "known-result-before");
        // 兼容升级的组合夹具不制造缺少入队用权证据的历史目标。
        var known = "1".equals(System.getenv("BK_HANDOFF_LISTING_COMPAT_FIXTURE_ONLY"))
                ? DepartmentPublicationDeliveryLedger.Outcome.FAILED : DepartmentPublicationDeliveryLedger.Outcome.ENQUEUED;
        tx.executeWithoutResult(status -> assertThat(source.finalizeClaim(lastClaim, known, null)).isTrue());
        var definite = source.find(done).orElseThrow();
        assertThat(PublicationHandoffQueueLedger.read(jdbc, OWNER, 8, clock.instant()))
                .noneMatch(item -> item.target().contentId().equals(doneContent));
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> acceptListingReceipt(receipts, beforeDefinite, RECEIVER, 8));
        var revoke = receiptIntent(MarketingHandoffItemReceipt.Action.REVOKE, later.permit(), later.target(), null);
        signedReceipt(ADMIN, com.bkanent.common.authz.MarketingHandoffOperations.AUTHORIZE_WORK_RECEIPT, 8, revoke,
                b -> { receipts.revoke(revoke, b, AuthzCanonicalHash.credentialDigest(TOKEN)); return null; });
        assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> acceptListingReceipt(receipts, later, RECEIVER, 8));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_handoff_work_receipt WHERE item_kind='LISTING_MQ' "
                + "AND receipt_ref IS NOT NULL", Integer.class)).isEqualTo(2);
        assertThat(source.find(original)).contains(exactUnknown);
        assertThat(source.find(done)).contains(definite);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_attempt WHERE platform='PUBLICATION_MQ'",
                Integer.class)).isEqualTo(2);
        if (nativeDb) System.out.println("HANDOFF_LISTING_MQ_ATTEMPT_RECEIPTS_MYSQL_OK");
    }

    @Test
    void signedCaseReceiptBindsSingleAndOrderedGroupWithoutSendingOrReusingAnotherMode() throws Exception {
        var clock = Clock.systemUTC();
        var current = new MarketingHandoffEvidenceLedger(jdbc, clock);
        if (!nativeDb) seedCurrentPrivatePair(clock);
        var pair = current.findCanonicalPair(COMPANY, OWNER).orElseThrow();
        var until = current.latest(pair.duty().key()).orElseThrow().until().minusSeconds(10);
        assertThat(until).isAfter(clock.instant());
        var archive = new MarketingHandoffJointArchive(jdbc, clock);
        var receiptService = new MarketingHandoffItemReceipt(jdbc, clock);
        var delivery = new DepartmentPublicationDeliveryLedger(jdbc);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
        original(ORIGINAL, OWNER);
        appendOriginal(OWNER, UNUSED_ORIGINAL, new UUID(3, 23));
        var singleDraft = "mtd-" + new UUID(0, 172);
        var groupDraft = "mtd-" + new UUID(0, 920);
        var hex = java.util.HexFormat.of();
        seedOpenCase(singleDraft, hex.parseHex(HASH));
        var singleId = new UUID(0, 178).toString();
        var groupId = seedCaseReceiptGroup(groupDraft, hex.parseHex(HASH), hex.parseHex(NEW_HASH));
        var waiting = privateCut(archive);
        assertThat(waiting.frozen().items().stream().filter(i -> i.ref().startsWith("CASE_MQ_PENDING:"))).hasSize(2);
        assertThat(waiting.supportedReceiptRefs()).noneMatch(ref -> ref.startsWith("CASE_MQ"));
        var caseKind = MarketingHandoffItemReceipt.Kind.CASE_MQ;
        var originalKey = caseKey(singleDraft);
        var groupKey = caseKey(groupDraft);
        var singleFacts = new DepartmentPublicationDeliveryLedger.Facts(OWNER, 8, 7, 1, "PUBLICATION_MQ", singleId, 1,
                NEW_HASH, singleDraft, 1, HASH, List.of(new DepartmentPublicationDeliveryLedger.RightUse(
                new UUID(0, 180).toString(), ORIGINAL.toString(), 1, HASH, "TRADE_COMPLETED_CASE")));
        var groupFacts = new DepartmentPublicationDeliveryLedger.Facts(OWNER, 8, 7, 1, "PUBLICATION_MQ", groupId, 1,
                HASH, groupDraft, 1, NEW_HASH, List.of(
                new DepartmentPublicationDeliveryLedger.RightUse(groupRightId(1), ORIGINAL.toString(), 1, HASH, "TRADE_COMPLETED_CASE"),
                new DepartmentPublicationDeliveryLedger.RightUse(groupRightId(2), UNUSED_ORIGINAL.toString(), 1, NEW_HASH, "TRADE_COMPLETED_CASE")));
        var originalClaim = tx.execute(status -> {
            delivery.createOrRead(originalKey, singleFacts);
            return delivery.claim(originalKey, Duration.ofSeconds(140)).orElseThrow();
        });
        tx.executeWithoutResult(status -> {
            delivery.createOrRead(groupKey, groupFacts);
            delivery.claim(groupKey, Duration.ofSeconds(140)).orElseThrow();
        });
        var single = delivery.find(originalKey).orElseThrow();
        var group = delivery.find(groupKey).orElseThrow();
        var active = privateCut(archive);
        assertThat(active.supportedReceiptRefs()).contains("CASE_MQ:" + single.attemptId(), "CASE_MQ:" + group.attemptId());
        var singleTarget = mqReceiptTarget(active, caseKind, single.attemptId(), null);
        var groupTarget = mqReceiptTarget(active, caseKind, group.attemptId(), null);
        var forged = mqReceiptTarget(active, caseKind, group.attemptId(), singleTarget.itemDigest());
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> authorizeListingReceipt(receiptService, forged, until, "swapped-mode"));
        var wrongKind = mqReceiptTarget(active, MarketingHandoffItemReceipt.Kind.LISTING_MQ, group.attemptId(), groupTarget.itemDigest());
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> authorizeListingReceipt(receiptService, wrongKind, until, "swapped-source"));
        var singleReceive = authorizeListingReceipt(receiptService, singleTarget, until, "case-single-occupied");
        var groupReceive = authorizeListingReceipt(receiptService, groupTarget, until, "case-group-occupied");
        assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> acceptListingReceipt(receiptService, groupReceive, ADMIN, 8));
        assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> acceptListingReceipt(receiptService, groupReceive, RECEIVER, 9));
        var r = acceptListingReceipt(receiptService, singleReceive, RECEIVER, 8);
        assertThat(acceptListingReceipt(receiptService, singleReceive, RECEIVER, 8)).isEqualTo(r);
        assertThat(delivery.find(originalKey)).contains(single);
        assertThat(delivery.find(groupKey)).contains(group);
        // 终审决定和消息号即使仍在，后台一条错版本的账也不能借用原组许可。
        jdbc.update("UPDATE marketing_publication_delivery_use SET image_version=2 WHERE attempt_id=? AND image_uuid=?",
                group.attemptId(), UNUSED_ORIGINAL.toString());
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> acceptListingReceipt(receiptService, groupReceive, RECEIVER, 8));
        jdbc.update("UPDATE marketing_publication_delivery_use SET image_version=1 WHERE attempt_id=? AND image_uuid=?",
                group.attemptId(), UNUSED_ORIGINAL.toString());
        var groupRef = "mtg-" + new UUID(0, 923);
        var first = "mtc-" + new UUID(0, 921);
        var second = "mtc-" + new UUID(0, 922);
        jdbc.update("UPDATE marketing_trade_image_group_evidence SET candidate_a_id=?,candidate_b_id=? WHERE group_id=?",
                second, first, groupRef);
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> acceptListingReceipt(receiptService, groupReceive, RECEIVER, 8));
        jdbc.update("UPDATE marketing_trade_image_group_evidence SET candidate_a_id=?,candidate_b_id=? WHERE group_id=?",
                first, second, groupRef);
        jdbc.update("UPDATE marketing_publication_delivery_attempt SET plan_id=? WHERE attempt_id=?",
                "missing-final-decision", group.attemptId());
        assertFailure(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE, () -> privateCut(archive));
        jdbc.update("UPDATE marketing_publication_delivery_attempt SET plan_id=? WHERE attempt_id=?", groupId, group.attemptId());
        assertThat(delivery.find(groupKey)).contains(group);

        tx.executeWithoutResult(status -> assertThat(delivery.finalizeClaim(originalClaim,
                DepartmentPublicationDeliveryLedger.Outcome.FAILED, null)).isTrue());
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> acceptListingReceipt(receiptService, singleReceive, RECEIVER, 8));
        jdbc.update("UPDATE marketing_publication_delivery_attempt SET lease_expires_at=? WHERE attempt_id=?",
                Timestamp.from(clock.instant().minusSeconds(5)), group.attemptId());
        var elapsed = privateCut(archive);
        assertThat(elapsed.supportedReceiptRefs()).doesNotContain("CASE_MQ:" + group.attemptId());
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> authorizeListingReceipt(receiptService,
                mqReceiptTarget(elapsed, caseKind, group.attemptId(), null), until, "elapsed-case"));
        assertThat(delivery.find(groupKey).orElseThrow().status()).isEqualTo(DepartmentPublicationDeliveryLedger.Status.CLAIMED);
        tx.executeWithoutResult(status -> assertThat(delivery.expireClaim(groupKey)).isTrue());
        var renewed = privateCut(archive);
        var unknownTarget = mqReceiptTarget(renewed, caseKind, group.attemptId(), null);
        assertThat(unknownTarget.itemDigest()).isNotEqualTo(groupTarget.itemDigest());
        var unknown = authorizeListingReceipt(receiptService, unknownTarget, until, "case-group-unknown");
        var business = delivery.find(groupKey).orElseThrow();
        assertThat(business.status()).isEqualTo(DepartmentPublicationDeliveryLedger.Status.OUTCOME_UNKNOWN);
        assertThat(business.receiptId()).isEqualTo(group.receiptId());
        assertThat(business.facts()).isEqualTo(group.facts());
        var rr = acceptListingReceipt(receiptService, unknown, RECEIVER, 8);
        assertThat(acceptListingReceipt(receiptService, unknown, RECEIVER, 8)).isEqualTo(rr);
        try (var ignored = signedAudit(8)) {
            assertThat(new MarketingHandoffReceiptAudit(jdbc, clock).inspect(OWNER, unknownTarget.cut()).validReceipts()).isEqualTo(1);
        }
        var revoke = receiptIntent(MarketingHandoffItemReceipt.Action.REVOKE, unknown.permit(), unknown.target(), null);
        signedReceipt(ADMIN, com.bkanent.common.authz.MarketingHandoffOperations.AUTHORIZE_WORK_RECEIPT, 8, revoke,
                b -> { receiptService.revoke(revoke, b, AuthzCanonicalHash.credentialDigest(TOKEN)); return null; });
        assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> acceptListingReceipt(receiptService, unknown, RECEIVER, 8));
        assertThat(delivery.find(groupKey)).contains(business);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_attempt WHERE task_id LIKE 'trade-case-mq:%'",
                Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_case_final_approval", Integer.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_trade_image_group_final_approval", Integer.class)).isOne();
        if (nativeDb) System.out.println("HANDOFF_CASE_MQ_SINGLE_AND_GROUP_RECEIPTS_MYSQL_OK");
    }

    private static DepartmentPublicationDeliveryLedger.Key caseKey(String draft) {
        return new DepartmentPublicationDeliveryLedger.Key("trade-case-mq:7:" + draft, "first-send");
    }

    private static String groupRightId(int position) { return groupRightId(position, 0); }

    private static String groupRightId(int position, long offset) { return new UUID(0, 951 + position + offset).toString(); }

    private String seedCaseReceiptGroup(String draft, byte[] body, byte[] groupHash) {
        return seedCaseReceiptGroup(draft, body, groupHash, 7, 0);
    }

    private String seedCaseReceiptGroup(String draft, byte[] body, byte[] groupHash, long account, long offset) {
        String a = "mtc-" + new UUID(0, 921 + offset), b = "mtc-" + new UUID(0, 922 + offset);
        String group = "mtg-" + new UUID(0, 923 + offset);
        String sent = "mgs-" + new UUID(0, 924 + offset), confirmed = "mgc-" + new UUID(0, 925 + offset);
        String source = "mgl-" + new UUID(0, 926 + offset), seen = "mgh-" + new UUID(0, 927 + offset);
        String decision = "mgd-" + new UUID(0, 928 + offset);
        jdbc.update("""
                INSERT INTO marketing_trade_draft(draft_id,actor_user_id,source_system,source_id,marketing_use,current_revision)
                VALUES (?,?,'legacy-local','2','COMPLETED_CASE',1)
                """, draft, OWNER);
        jdbc.update("""
                INSERT INTO marketing_trade_draft_revision(draft_id,revision,actor_user_id,request_id,request_hash,
                   source_system,source_id,marketing_use,listing_version,basis_ref,title,body,content_digest,saved_ms)
                VALUES (?,1,?,?,?,'legacy-local','2','COMPLETED_CASE','v1','group-basis','合成标题','合成正文',?,1)
                """, draft, OWNER, "isolated-case-group-rev-" + offset, body, body);
        for (int index = 0; index < 2; index++) {
            boolean first = index == 0;
            jdbc.update("""
                    INSERT INTO marketing_trade_image_candidate(candidate_id,draft_id,revision,actor_user_id,request_id,request_hash,
                       content_digest,image_uuid,image_revision,image_hash,marketing_use,listing_version,basis_ref,saved_ms)
                    VALUES (?,?,1,?,?,?,?,?,1,?,'COMPLETED_CASE','v1','group-basis',1)
                    """, first ? a : b, draft, OWNER, "isolated-case-group-image-" + offset + "-" + index, body, body,
                    (first ? ORIGINAL : UNUSED_ORIGINAL).toString(), first ? HASH : NEW_HASH);
        }
        jdbc.update("""
                INSERT INTO marketing_trade_image_group_evidence(group_id,draft_id,revision,actor_user_id,request_id,group_hash,
                   candidate_a_id,preview_a_hash,preview_a_png,candidate_b_id,preview_b_hash,preview_b_png,saved_ms)
                VALUES (?,?,1,?,?,?,?,?,?,?,?,?,1)
                """, group, draft, OWNER, "isolated-case-group-" + offset, groupHash, a, body, png, b, groupHash, png);
        jdbc.update("""
                INSERT INTO marketing_trade_image_group_submission(submission_id,group_id,draft_id,revision,actor_user_id,request_id,
                   group_hash,content_digest,listing_version,basis_ref,submitted_ms)
                VALUES (?,?,?,1,?,?,?,?,'v1','group-basis',1)
                """, sent, group, draft, OWNER, "isolated-case-group-submission-" + offset, groupHash, body);
        jdbc.update("""
                INSERT INTO marketing_trade_image_group_confirmation(confirmation_id,submission_id,group_id,draft_id,revision,
                   actor_user_id,request_id,group_hash,content_digest,preview_a_hash,preview_b_hash,confirmed_ms)
                VALUES (?,?,?,?,1,?,?,?,?,?,?,2)
                """, confirmed, sent, group, draft, OWNER, "isolated-case-group-confirmation-" + offset, groupHash, body, body, groupHash);
        for (int pos = 0; pos < 3; pos++) {
            jdbc.update("""
                    INSERT INTO marketing_trade_image_group_right(right_id,account_id,binding_version,confirmation_id,
                       part_position,purpose,part_hash,reviewer_user_id,evidence_ref,expires_epoch)
                    VALUES (?,?,1,?,?,'TRADE_COMPLETED_CASE',?,?,'isolated-group-right',?)
                    """, groupRightId(pos, offset), account, confirmed, pos, pos == 0 ? hex(body) :
                    AuthzCanonicalHash.bodyHash(String.join("\n", "trade-case:group-image-right:v1", hex(groupHash),
                        Integer.toString(pos), pos == 1 ? a : b, (pos == 1 ? ORIGINAL : UNUSED_ORIGINAL).toString(),
                        "1", pos == 1 ? HASH : NEW_HASH, pos == 1 ? hex(body) : hex(groupHash))
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8)), ADMIN,
                    Instant.now().plusSeconds(600).getEpochSecond());
        }
        jdbc.update("""
                INSERT INTO marketing_trade_image_group_source_proof(proof_id,confirmation_id,actor_user_id,request_id,
                   evidence_hash,checked_ms,expires_ms)
                VALUES (?,?,?,?,?,2,3000)
                """, source, confirmed, OWNER, "isolated-group-source-proof-" + offset, body);
        jdbc.update("""
                INSERT INTO marketing_trade_image_group_preview_handoff(handoff_id,account_id,binding_version,owner_user_id,
                   reviewer_user_id,request_id,confirmation_id,group_hash,created_ms,expires_ms)
                VALUES (?,?,1,?,?,?,?,?,2,3000)
                """, seen, account, OWNER, ADMIN, "isolated-group-preview-" + offset, confirmed, groupHash);
        jdbc.update("""
                INSERT INTO marketing_trade_image_group_final_approval(decision_id,account_id,binding_version,owner_user_id,
                   reviewer_user_id,confirmation_id,handoff_id,source_proof_id,request_id,evidence_hash,
                   body_right_id,first_image_right_id,second_image_right_id,approved_ms)
                VALUES (?,?,1,?,?,?,?,?,?,?,?,?,?,3)
                """, decision, account, OWNER, ADMIN, confirmed, seen, source, "isolated-group-final-" + offset, body,
                groupRightId(0, offset), groupRightId(1, offset), groupRightId(2, offset));
        return decision;
    }

    private MarketingHandoffItemReceipt.Target mqReceiptTarget(MarketingHandoffJointArchive.ReviewEvidence checked,
            MarketingHandoffItemReceipt.Kind kind, String key, String overrideDigest) {
        var parts = checked.frozen().ref().split(":");
        var cut = new MarketingHandoffJointArchive.Ref(UUID.fromString(parts[0]), Long.parseLong(parts[1]), checked.frozen().version());
        var digest = overrideDigest == null ? checked.frozen().items().stream()
                .filter(item -> item.ref().equals(kind.name() + ":" + key)).findFirst().orElseThrow().version() : overrideDigest;
        return new MarketingHandoffItemReceipt.Target(cut, 1, 1, RECEIVER, kind, key, digest);
    }

    private void seedListingReceiptPlan(String task, String content, long expires) {
        jdbc.update("""
                INSERT INTO marketing_publication_workflow(task_id,actor_user_id,department_id,run_id,session_id,stage,expires_ms)
                VALUES (?,?,8,?,'listing-handoff-session','WAITING_CONFIRM',?)
                """, task, OWNER, task, expires);
        jdbc.update("""
                INSERT INTO marketing_publication_plan_image_ref(task_id,image_uuid,image_revision,image_hash,content_id,
                    content_revision,content_hash,actor_user_id,department_id,platform,account_id,binding_version,plan_id,
                    plan_version,snapshot_hash)
                VALUES (?,?,1,?,?,1,?,?,8,'PUBLICATION_MQ',73,1,?,1,?)
                """, task, ORIGINAL.toString(), HASH, content, HASH, OWNER, task, HASH);
    }

    private static DepartmentPublicationDeliveryLedger.Facts listingReceiptFacts(String task, String content) {
        return new DepartmentPublicationDeliveryLedger.Facts(OWNER, 8, 73, 1, "PUBLICATION_MQ", task, 1, HASH,
                content, 1, HASH, List.of(new DepartmentPublicationDeliveryLedger.RightUse(GRANT.toString(),
                ORIGINAL.toString(), 1, HASH, "SALES_PROMOTION")));
    }

    private MarketingHandoffItemReceipt.Target listingReceiptTarget(MarketingHandoffJointArchive.ReviewEvidence checked,
            String key, String overrideDigest) {
        var parts = checked.frozen().ref().split(":");
        var cut = new MarketingHandoffJointArchive.Ref(UUID.fromString(parts[0]), Long.parseLong(parts[1]),
                checked.frozen().version());
        var item = overrideDigest == null ? checked.frozen().items().stream().filter(row -> row.ref().equals("LISTING_MQ:" + key))
                .findFirst().orElseThrow().version() : overrideDigest;
        return new MarketingHandoffItemReceipt.Target(cut, 1, 1, RECEIVER, MarketingHandoffItemReceipt.Kind.LISTING_MQ, key, item);
    }

    private MarketingHandoffItemReceipt.Intent authorizeListingReceipt(MarketingHandoffItemReceipt service,
            MarketingHandoffItemReceipt.Target target, Instant until, String key) throws Exception {
        var permit = UUID.randomUUID();
        var issue = new MarketingHandoffItemReceipt.Intent(MarketingHandoffItemReceipt.Action.AUTHORIZE,
                permit, target, until.getEpochSecond(), null);
        signedReceipt(ADMIN, com.bkanent.common.authz.MarketingHandoffOperations.AUTHORIZE_WORK_RECEIPT, 8, issue,
                b -> { service.authorize(issue, b, AuthzCanonicalHash.credentialDigest(TOKEN)); return null; });
        return receiptIntent(MarketingHandoffItemReceipt.Action.ACCEPT, permit, target, key);
    }

    private MarketingHandoffItemReceipt.Receipt acceptListingReceipt(MarketingHandoffItemReceipt service,
            MarketingHandoffItemReceipt.Intent accept, long actor, long department) throws Exception {
        return signedReceipt(actor, com.bkanent.common.authz.MarketingHandoffOperations.ACCEPT_WORK_RECEIPT, department,
                accept, b -> service.accept(accept, b, AuthzCanonicalHash.credentialDigest(TOKEN)));
    }

    @Test
    void openWorkCutUsesOneSnapshotAndDoesNotHideNewerEvidence() throws Exception {
        seedPair();
        seedAssets();
        appendOriginal(OWNER, UNUSED_ORIGINAL, new UUID(3, 23));
        String draft = "mtd-" + new UUID(0, 171);
        String caseDraft = "mtd-" + new UUID(0, 172);
        String task = "isolated-handoff-joint-plan";
        String message = new UUID(0, 173).toString();
        String receipt = new UUID(0, 174).toString();
        byte[] digest = java.util.HexFormat.of().parseHex(HASH);
        jdbc.update("""
                INSERT INTO marketing_trade_draft(draft_id,actor_user_id,source_system,source_id,marketing_use,current_revision)
                VALUES (?,?,'legacy-local','1','SHOWCASE',1)
                """, draft, OWNER);
        seedTradeRevision(draft, OWNER, 1, digest);
        seedOpenCase(caseDraft, digest);
        Instant future = Instant.now().plusSeconds(300);
        jdbc.update("""
                INSERT INTO marketing_publication_workflow(task_id,actor_user_id,department_id,run_id,session_id,stage,expires_ms)
                VALUES (?,?,8,?,'isolated-joint-session','WAITING_CONFIRM',?)
                """, task, OWNER, task, future.toEpochMilli());
        jdbc.update("""
                INSERT INTO marketing_publication_plan_image_ref(task_id,image_uuid,image_revision,image_hash,content_id,content_revision,
                  content_hash,actor_user_id,department_id,platform,account_id,binding_version,plan_id,plan_version,snapshot_hash)
                VALUES (?,?,1,?,'mwd-joint-fixture',1,?,?,8,'PUBLICATION_MQ',7,1,?,1,?)
                """, task, ORIGINAL.toString(), HASH, HASH, OWNER, task, HASH);
        var dataSource = Objects.requireNonNull(jdbc.getDataSource());
        var normal = new MarketingHandoffOpenWorkCut(jdbc, CLOCK);
        try (var wrongCompany = signed(ADMIN, COMPANY + 1, MarketingHandoffStation.ASSIGN, 8L)) {
            assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> normal.read(OWNER));
        }
        try (var ignored = signed(ADMIN, COMPANY, MarketingHandoffStation.ASSIGN, 8L)) {
            var before = normal.read(OWNER);
            assertThat(before.rows().materials()).extracting(Entry::id).containsExactly(DERIVED, IMPORTED, ORIGINAL, UNUSED_ORIGINAL);
            assertThat(before.rows().materials()).allMatch(item -> "OWNER".equals(item.scope())
                    && item.organization() == null && item.published() == null);
            assertThat(before.rows().materials().get(0).lineage().directSource()).isEqualTo(DERIVED_PARENT);
            assertThat(before.rows().drafts()).extracting(row -> row.draftId()).containsExactly(draft, caseDraft);
            assertThat(before.rows().listings()).singleElement()
                    .satisfies(row -> assertThat(row.state()).isEqualTo(State.WAITING_RECHECK));
            assertThat(before.rows().cases()).singleElement().satisfies(row -> {
                assertThat(row.target().contentId()).isEqualTo(caseDraft);
                assertThat(row.state()).isEqualTo(State.WAITING_RECHECK);
            });
            normal.requireCurrent(before);
            try (var otherDepartment = signed(ADMIN, COMPANY, MarketingHandoffStation.ASSIGN, 9L)) {
                assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> normal.requireCurrent(before));
            }

            // 冲突的确切发布键不能作为两项，也不能任选一份丢弃。
            jdbc.update("UPDATE marketing_publication_plan_image_ref SET content_id=? WHERE task_id=?", caseDraft, task);
            assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> normal.read(OWNER));
            jdbc.update("UPDATE marketing_publication_plan_image_ref SET content_id='mwd-joint-fixture' WHERE task_id=?", task);

            // 先读旧素材，再由另一连接同时提交新私图、新稿和投递占用，旧快照不能混入新工作。
            var old = whileSourceReadIsPaused("SELECT inventory_ref,image_uuid,asset_kind", delayed -> delayed.read(OWNER), () -> {
                var write = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
                write.executeWithoutResult(tx -> {
                    privateImage(LATER, OWNER, 2);
                    seedTradeRevision(draft, OWNER, 2, java.util.HexFormat.of().parseHex(NEW_HASH));
                    jdbc.update("UPDATE marketing_trade_draft SET current_revision=2 WHERE draft_id=?", draft);
                    jdbc.update("UPDATE marketing_department_channel SET active=0 WHERE account_id=7");
                    jdbc.update("""
                            INSERT INTO marketing_publication_delivery_attempt(attempt_id,receipt_id,task_id,message_id,actor_user_id,
                              department_id,account_id,binding_version,platform,plan_id,plan_version,snapshot_hash,
                              content_id,content_revision,content_hash,status,attempt_version,lease_token,lease_expires_at)
                            VALUES (?,?,?,'isolated-joint-confirm',?,8,7,1,'PUBLICATION_MQ',?,1,?,'mwd-joint-fixture',1,?,
                              'CLAIMED',2,?,?)
                            """, message, receipt, task, OWNER, task, HASH, HASH, new UUID(0, 175).toString(),
                            Timestamp.from(future));
                });
            });
            assertThat(old).isEqualTo(before);
            assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> normal.requireCurrent(old));
            var newer = normal.read(OWNER);
            assertThat(newer.rows().materials()).extracting(Entry::id)
                    .containsExactly(DERIVED, IMPORTED, LATER, ORIGINAL, UNUSED_ORIGINAL);
            assertThat(newer.rows().materials()).allMatch(item -> "OWNER".equals(item.scope())
                    && item.organization() == null && item.published() == null);
            assertThat(newer.rows().drafts().get(0).revision()).isEqualTo(2);
            assertThat(newer.rows().cases()).isEmpty();
            assertThat(newer.rows().listings()).singleElement().satisfies(row -> {
                assertThat(row.state()).isEqualTo(State.DISPATCH_IN_PROGRESS);
                assertThat(row.attempt().messageKey()).isEqualTo(message);
                assertThat(row.attempt().receiptId()).isEqualTo(receipt);
            });

            // 只改素材、不改未结状态，也不能继续用旧联合清单。
            privateImage(LATEST_PRIVATE, OWNER, 3);
            assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> normal.requireCurrent(newer));
            assertThat(normal.read(OWNER).rows().listings()).isEqualTo(newer.rows().listings());

            // 撤岗在业务快照开始后提交；独立复核不能交付旧读面。
            var denied = whileSourceReadIsPaused("SELECT draft_id,revision,draft_state",
                    delayed -> assertThrows(AuthzException.class, () -> delayed.read(OWNER)).code(),
                    () -> ledger.revoke(MarketingHandoffEvidenceLedger.canonicalKey(DUTY, COMPANY, RECEIVER), 1,
                            ON_DUTY, ADMIN, "isolated-joint-duty-revoked"));
            assertThat(denied).isEqualTo(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        assertThat(count("marketing_publication_delivery_attempt")).isOne();
        assertThat(count("marketing_handoff_material_cut")).isZero();
        if (nativeDb) {
            System.out.println("HANDOFF_OPEN_WORK_MYSQL_CONSISTENT_SNAPSHOT_OK");
            System.out.println("HANDOFF_MATERIAL_OPEN_WORK_MYSQL_SAME_VERSION_OK");
        }
    }

    @Test
    void jointArchiveFreezesPartialEvidenceAndRejectsLateOrRevokedUse() throws Exception {
        seedPair();
        seedAssets();
        seedArchiveDraft();
        seedArchiveQueue();
        var archive = new MarketingHandoffJointArchive(jdbc, CLOCK);
        try (var ignored = signed(ADMIN, COMPANY, MarketingHandoffStation.ASSIGN, 8L)) {
            // 两次同版盘点交错完成，只允许一条历史记录。
            var expected = new java.util.concurrent.atomic.AtomicReference<MarketingHandoffJointArchive.Snapshot>();
            var first = whileJointReadIsPaused("SELECT inventory_ref,image_uuid,asset_kind",
                    delayed -> delayed.capture(OWNER), () -> expected.set(archive.capture(OWNER)));
            assertThat(first).isEqualTo(expected.get());
            assertThat(first.ref().version()).isOne();
            assertThat(first.payload().coverage()).isEqualTo("PARTIAL_V1");
            assertThat(first.payload().materials()).extracting(Entry::id).containsExactly(DERIVED, IMPORTED, ORIGINAL);
            assertThat(first.payload().tradeDrafts()).singleElement().satisfies(draft -> {
                assertThat(draft.draftId()).isEqualTo(archiveDraftId());
                assertThat(draft.revision()).isEqualTo(1);
            });
            assertArchiveQueue(first, State.DISPATCH_IN_PROGRESS);
            archive.requireCurrent(OWNER, first.ref());
            assertThat(archive.read(OWNER, first.ref())).isEqualTo(first);
            try (var wrongDepartment = signed(ADMIN, COMPANY, MarketingHandoffStation.ASSIGN, 9L)) {
                assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> archive.read(OWNER, first.ref()));
            }

            var current = new java.util.concurrent.atomic.AtomicReference<MarketingHandoffJointArchive.Snapshot>();
            var late = whileJointReadIsPaused("SELECT inventory_ref,image_uuid,asset_kind",
                    delayed -> assertThrows(AuthzException.class, () -> delayed.capture(OWNER)).code(), () -> {
                        privateImage(LATER, OWNER, 2);
                        seedTradeRevision(archiveDraftId(), OWNER, 2, java.util.HexFormat.of().parseHex(NEW_HASH));
                        jdbc.update("UPDATE marketing_trade_draft SET current_revision=2 WHERE draft_id=?", archiveDraftId());
                        jdbc.update("UPDATE marketing_publication_delivery_attempt SET lease_expires_at=? WHERE attempt_id=?",
                                Timestamp.from(Instant.now().minusSeconds(10)), archiveMessageKey());
                        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> archive.requireCurrent(OWNER, first.ref()));
                        current.set(archive.capture(OWNER));
                    });
            assertThat(late).isEqualTo(AuthzErrorCode.CONTEXT_CONFLICT);
            var second = current.get();
            assertThat(second.ref().version()).isEqualTo(2);
            assertArchiveQueue(second, State.QUEUE_OUTCOME_UNKNOWN);
            assertThat(archive.read(OWNER, second.ref())).isEqualTo(second);
            assertThat(archive.read(OWNER, first.ref())).isEqualTo(first);
            assertThat(archive.capture(OWNER)).isEqualTo(second);
            assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> archive.requireCurrent(OWNER, first.ref()));
            archive.requireCurrent(OWNER, second.ref());
            var payload = jdbc.queryForObject("SELECT item_json FROM marketing_handoff_joint_cut WHERE cut_version=2", String.class);
            assertThat(payload).doesNotContain("合成标题", "合成正文", "png_bytes", "basis-fixture", TOKEN, "isolated-assignment", "archive-queue-session", "leaseToken",
                    new UUID(0, 343).toString());

            if (!nativeDb) {
                var revoked = whileJointReadIsPaused("SELECT inventory_ref,image_uuid,asset_kind",
                        delayed -> assertThrows(AuthzException.class, () -> delayed.capture(OWNER)).code(), () ->
                                ledger.revoke(MarketingHandoffEvidenceLedger.canonicalKey(DUTY, COMPANY, RECEIVER), 1,
                                        ON_DUTY, ADMIN, "isolated-archive-duty-revoked"));
                assertThat(revoked).isEqualTo(AuthzErrorCode.CONTEXT_CONFLICT);
                assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> archive.read(OWNER, second.ref()));
            }
        }
        assertThat(count("marketing_handoff_joint_cut")).isEqualTo(2);
        assertThat(count("marketing_handoff_material_cut")).isZero();
        assertThat(count("marketing_publication_delivery_attempt")).isOne();
        if (nativeDb) System.out.println("HANDOFF_JOINT_ARCHIVE_MYSQL_CAPTURE_OK");
    }

    @Test
    void nativeJointArchiveColdReadDoesNotRebuildHistoricalEvidence() throws Exception {
        Assumptions.assumeTrue(nativeDb, "仅冷启后读取同一专用数据库");
        var archive = new MarketingHandoffJointArchive(jdbc, CLOCK);
        var assignment = MarketingHandoffEvidenceLedger.canonicalKey(ASSIGNMENT, COMPANY, OWNER).ref();
        try (var ignored = signed(ADMIN, COMPANY, MarketingHandoffStation.ASSIGN, 8L)) {
            var old = new MarketingHandoffJointArchive.Ref(assignment, 8L, 1L);
            var head = new MarketingHandoffJointArchive.Ref(assignment, 8L, 2L);
            var first = archive.read(OWNER, old);
            var second = archive.read(OWNER, head);
            assertThat(first.payload().tradeDrafts().get(0).revision()).isEqualTo(1);
            assertThat(second.payload().tradeDrafts().get(0).revision()).isEqualTo(2);
            assertThat(first.payload().materials()).extracting(Entry::id).containsExactly(DERIVED, IMPORTED, ORIGINAL);
            assertThat(second.payload().materials()).extracting(Entry::id).containsExactly(DERIVED, IMPORTED, LATER, ORIGINAL);
            assertArchiveQueue(first, State.DISPATCH_IN_PROGRESS);
            assertArchiveQueue(second, State.QUEUE_OUTCOME_UNKNOWN);
            assertThat(first.digest()).isNotEqualTo(second.digest());
            assertThat(archive.capture(OWNER)).isEqualTo(second);
            archive.requireCurrent(OWNER, head);
            assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> archive.requireCurrent(OWNER, old));
            jdbc.update("UPDATE marketing_handoff_joint_cut SET item_hash=? WHERE cut_version=1", HASH);
            assertFailure(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE, () -> archive.read(OWNER, old));
            assertThat(archive.read(OWNER, head)).isEqualTo(second);
        }
        assertThat(count("marketing_handoff_joint_cut")).isEqualTo(2);
        assertThat(count("marketing_publication_delivery_attempt")).isOne();
        System.out.println("HANDOFF_JOINT_ARCHIVE_MYSQL_COLD_READBACK_OK");
    }

    private static String archiveDraftId() { return "mtd-" + new UUID(0, 340); }

    private void seedArchiveDraft() {
        jdbc.update("""
                INSERT INTO marketing_trade_draft(draft_id,actor_user_id,source_system,source_id,marketing_use,current_revision)
                VALUES (?,?,'legacy-local','1','SHOWCASE',1)
                """, archiveDraftId(), OWNER);
        seedTradeRevision(archiveDraftId(), OWNER, 1, java.util.HexFormat.of().parseHex(HASH));
    }

    private static String archiveMessageKey() { return new UUID(0, 341).toString(); }

    private static String archiveQueueReceipt() { return new UUID(0, 342).toString(); }

    private void seedArchiveQueue() {
        String task = "isolated-archive-queue";
        var future = Instant.now().plusSeconds(3600);
        jdbc.update("""
                INSERT INTO marketing_publication_workflow(task_id,actor_user_id,department_id,run_id,session_id,stage,expires_ms)
                VALUES (?,?,8,?,'archive-queue-session','WAITING_CONFIRM',?)
                """, task, OWNER, task, future.toEpochMilli());
        jdbc.update("""
                INSERT INTO marketing_publication_plan_image_ref(task_id,image_uuid,image_revision,image_hash,content_id,
                    content_revision,content_hash,actor_user_id,department_id,platform,account_id,binding_version,plan_id,
                    plan_version,snapshot_hash)
                VALUES (?,?,1,?,'mwd-archive',1,?,?,8,'PUBLICATION_MQ',7,1,?,1,?)
                """, task, ORIGINAL.toString(), HASH, HASH, OWNER, task, HASH);
        jdbc.update("""
                INSERT INTO marketing_publication_delivery_attempt(attempt_id,receipt_id,task_id,message_id,actor_user_id,
                    department_id,account_id,binding_version,platform,plan_id,plan_version,snapshot_hash,
                    content_id,content_revision,content_hash,status,attempt_version,lease_token,lease_expires_at)
                VALUES (?,?,?,'isolated-archive-confirm',?,8,7,1,'PUBLICATION_MQ',?,1,?,'mwd-archive',1,?,
                    'CLAIMED',2,?,?)
                """, archiveMessageKey(), archiveQueueReceipt(), task, OWNER, task, HASH, HASH,
                new UUID(0, 343).toString(), Timestamp.from(future));
    }

    private static void assertArchiveQueue(MarketingHandoffJointArchive.Snapshot archive, State state) {
        assertThat(archive.payload().listingWork()).singleElement().satisfies(row -> {
            assertThat(row.state()).isEqualTo(state);
            assertThat(row.attempt().messageKey()).isEqualTo(archiveMessageKey());
            assertThat(row.attempt().receiptId()).isEqualTo(archiveQueueReceipt());
            assertThat(row.attempt().version()).isEqualTo(2);
        });
    }

    @Test
    void openWorkCutDeniesIfAnySourceCannotBeRead() throws Exception {
        Assumptions.assumeFalse(nativeDb, "仅在隔离 H2 模拟源表不可用");
        seedPair();
        jdbc.execute("ALTER TABLE marketing_case_final_approval RENAME TO unavailable_case_final_approval");
        try (var ignored = signed(ADMIN, COMPANY, MarketingHandoffStation.ASSIGN, 8L)) {
            var work = new MarketingHandoffOpenWorkCut(jdbc, CLOCK);
            assertFailure(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE, () -> work.read(OWNER));
            jdbc.execute("ALTER TABLE unavailable_case_final_approval RENAME TO marketing_case_final_approval");
            jdbc.execute("ALTER TABLE marketing_private_image_import RENAME TO unavailable_private_image_import");
            assertFailure(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE, () -> work.read(OWNER));
        }
    }

    @Test
    void openWorkCutDoesNotTruncateMaterialsAtTheInventoryLimit() throws Exception {
        seedPair();
        original(ORIGINAL, OWNER);
        try (var ignored = signed(ADMIN, COMPANY, MarketingHandoffStation.ASSIGN, 8L)) {
            for (int i = 2; i <= 500; i++) appendOriginal(OWNER, new UUID(4, i), new UUID(5, i));
            var work = new MarketingHandoffOpenWorkCut(jdbc, CLOCK);
            var atLimit = work.read(OWNER);
            assertThat(atLimit.rows().materials()).hasSize(500);
            work.requireCurrent(atLimit);
            appendOriginal(OWNER, new UUID(4, 501), new UUID(5, 501));
            assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> work.read(OWNER));
            assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> work.requireCurrent(atLimit));
        }
        assertThat(count("marketing_handoff_material_cut")).isZero();
        if (nativeDb) System.out.println("HANDOFF_MATERIAL_OPEN_WORK_MYSQL_LIMIT_OK");
    }

    @Test
    void externalUnresolvedAndVerifiedAbsentNeverReuseAnOldCaseCut() {
        var clock=Clock.systemUTC();
        var now=clock.instant();
        var ledger=new MarketingHandoffEvidenceLedger(jdbc,clock);
        ledger.recordCanonical(ASSIGNMENT,0,ASSIGNED,ADMIN,"external-cut-assign",now.minusSeconds(60),now.plusSeconds(300));
        ledger.recordCanonical(DUTY,0,ON_DUTY,ADMIN,"external-cut-duty",now.minusSeconds(60),now.plusSeconds(300));
        var archive=new MarketingHandoffJointArchive(jdbc,clock);
        var attempt=new UUID(0,3901).toString();
        var positive=new UUID(0,3902).toString();
        var foreign=new UUID(0,3903).toString();
        putExternalUnknown(attempt,OWNER,8,now);
        putExternalUnknown(positive,OWNER,8,now);
        putExternalUnknown(foreign,OWNER,9,now);
        jdbc.update("""
                INSERT INTO marketing_publication_delivery_verification(verification_id,attempt_id,attempt_version,
                    previous_status,operator_user_id,task_id,message_id,reason,external_publish_id,recorded_at)
                VALUES (?, ?,3,'OUTCOME_UNKNOWN',99,'confirmed-outbound','positive','不进归档','PRIVATE-EXTERNAL-REF',?)
                """,new UUID(0,3910).toString(),positive,java.sql.Timestamp.from(now.minusSeconds(5)));
        try (var sign=signed(ADMIN,COMPANY,MarketingHandoffStation.ASSIGN,8L)) {
            var first=archive.capture(OWNER);
            assertThat(first.payload().externalResolution()).extracting(MarketingHandoffExternalResolution.Item::attemptId)
                    .containsExactly(attempt);
            assertThat(first.payload().externalResolution().get(0).state())
                    .isEqualTo(MarketingHandoffExternalResolution.State.NEEDS_RESULT_VERIFICATION);
            String correction=new UUID(0,3911).toString();
            jdbc.update("""
                    INSERT INTO marketing_publication_delivery_correction(correction_id,attempt_id,attempt_version,previous_status,decision,
                        operator_user_id,task_id,message_id,reason,recorded_at)
                    VALUES (?,?,3,'OUTCOME_UNKNOWN','NOT_PUBLISHED',99,'manual-outbound','negative',
                        '人工核实细节不进案卷',?)
                    """,correction,attempt,java.sql.Timestamp.from(now.minusSeconds(5)));
            assertFailure(AuthzErrorCode.CONTEXT_CONFLICT,()->archive.requireCurrent(OWNER,first.ref()));
            var second=archive.capture(OWNER);
            assertThat(second.ref().version()).isGreaterThan(first.ref().version());
            assertThat(second.payload().externalResolution().get(0).state())
                    .isEqualTo(MarketingHandoffExternalResolution.State.NEEDS_NEW_RESEND_CONFIRMATION);
            assertThat(second.payload().externalResolution().get(0).digest())
                    .isNotEqualTo(first.payload().externalResolution().get(0).digest());
            assertThat(jdbc.queryForObject("SELECT item_json FROM marketing_handoff_joint_cut WHERE cut_version=?",
                    String.class,second.ref().version())).doesNotContain("PRIVATE-EXTERNAL-REF","人工核实细节","external-task-");
            jdbc.update("UPDATE marketing_publication_delivery_correction SET attempt_version=2 WHERE correction_id=?",correction);
            assertFailure(AuthzErrorCode.CONTEXT_CONFLICT,()->archive.requireCurrent(OWNER,second.ref()));
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_resend",Integer.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT status FROM marketing_publication_delivery_attempt WHERE attempt_id=?",String.class,attempt))
                    .isEqualTo("OUTCOME_UNKNOWN");
        }
        System.out.println("HANDOFF_HISTORICAL_EXTERNAL_SCOPE_CUT_NO_SEND_OK");
    }

    @Test
    void externalUnknownIsReceivedByTheSameExistingAccountManagerOnlyWithoutRecordingAnOutcome() throws Exception {
        var clock=Clock.systemUTC();
        var now=clock.instant();
        if (!nativeDb) {
            jdbc.execute("ALTER TABLE marketing_handoff_work_receipt DROP CONSTRAINT ck_mhwr_receipt_kind_v6");
            jdbc.execute("ALTER TABLE marketing_handoff_work_receipt ADD CHECK (item_kind='EXTERNAL_RESULT')");
        }
        seedCurrentPrivatePair(clock);
        var ledger=new MarketingHandoffEvidenceLedger(jdbc,clock);
        var pair=ledger.findCanonicalPair(COMPANY,OWNER).orElseThrow();
        var archive=new MarketingHandoffJointArchive(jdbc,clock);
        var service=new MarketingHandoffItemReceipt(jdbc,clock);
        var attempt=new UUID(0,3941).toString();
        putExternalUnknown(attempt,OWNER,8,now);
        if (!nativeDb) {
            var migration=java.nio.file.Path.of("sql/migrations/20261215_marketing_publication_click_origin.sql");
            if (!java.nio.file.Files.isRegularFile(migration)) migration=java.nio.file.Path.of("..").resolve(migration);
            new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                    new org.springframework.core.io.FileSystemResource(migration)).execute(jdbc.getDataSource());
        }
        seedExactExternalOrigin(attempt,COMPANY);
        var keygen=KeyPairGenerator.getInstance("Ed25519");
        var key=keygen.generateKeyPair();
        var boardService=new MarketingHandoffRecoveryInventory(jdbc,new com.fasterxml.jackson.databind.ObjectMapper(),
                clock,"external-source-board",key.getPublic(),key.getPrivate(),"agent-unused",keygen.generateKeyPair().getPublic());
        // 人工核实合同读原权利使用明细；合成真实形态，不放宽缺原账的拒绝。
        jdbc.update("""
                INSERT INTO marketing_publication_delivery_use(attempt_id,image_uuid,image_version,image_hash,purpose,right_id)
                VALUES (?,?,1,?,'SALES_PROMOTION',?)
                """,attempt,new UUID(0,3942).toString(),HASH,new UUID(0,3943).toString());
        jdbc.update("""
                INSERT INTO marketing_campaign_account(id,platform,external_account_ref,permission_code,data_mode,active)
                VALUES (71,'XIAOHONGSHU','synthetic-receipt-manager','fake-no-channel','REAL',1)
                """);
        jdbc.update("""
                INSERT INTO marketing_department_channel(account_id,department_id,external_user_id,endpoint_key,bound_by)
                VALUES (71,8,'synthetic-receipt-manager','not-configured-for-dispatch',?)
                """,ADMIN);
        var frozen=privateCut(archive);
        String ref="EXTERNAL_RESULT:"+attempt;
        assertThat(frozen.supportedReceiptRefs()).contains(ref);
        var digest=frozen.frozen().items().stream().filter(x->x.ref().equals(ref)).findFirst().orElseThrow().version();
        MarketingHandoffJointArchive.Ref cut;
        try (var signed=signed(ADMIN,COMPANY,MarketingHandoffStation.ASSIGN,8L)) { cut=archive.capture(OWNER).ref(); }
        var pendingBoard=readPrivateSourceBoard(boardService,cut);
        var pendingRow=materialSource(pendingBoard,"MARKETING_EXTERNAL_NEEDS_RESULT_VERIFICATION");
        assertThat(pendingRow.coverage()).isEqualTo(MarketingHandoffReceiptAudit.SourceCoverage.EXACT_ITEMS);
        assertThat(pendingRow.items()).hasSize(1);
        assertThat(pendingRow.missingRefs()).containsExactly(pendingRow.items().get(0).opaqueRef());
        assertThat(pendingBoard.toString()).doesNotContain(attempt,"private-session","synthetic-receipt-manager");
        var target=new MarketingHandoffItemReceipt.Target(cut,pair.assignment().version(),pair.duty().version(),RECEIVER,
                MarketingHandoffItemReceipt.Kind.EXTERNAL_RESULT,attempt,digest);
        var permit=UUID.randomUUID();
        var issue=new MarketingHandoffItemReceipt.Intent(MarketingHandoffItemReceipt.Action.AUTHORIZE,permit,target,
                now.plusSeconds(60).getEpochSecond(),null);
        var issueBinding=new java.util.concurrent.atomic.AtomicReference<RequestBinding>();
        try (var independent=signed(44,COMPANY,List.of(com.bkanent.common.authz.MarketingHandoffOperations.FINALIZE,
                com.bkanent.common.authz.MarketingHandoffOperations.AUTHORIZE_WORK_RECEIPT),8L,issue.body(),
                MarketingHandoffItemReceipt.WORK_PATH,issueBinding::set)) {
            service.authorize(issue,issueBinding.get(),AuthzCanonicalHash.credentialDigest(TOKEN));
        }
        var accept=new MarketingHandoffItemReceipt.Intent(MarketingHandoffItemReceipt.Action.ACCEPT,permit,target,0,"external-result-receive");
        var acceptOp=com.bkanent.common.authz.MarketingHandoffOperations.ACCEPT_WORK_RECEIPT;
        var manager="marketing.campaign.publish.manage";
        var binding=new java.util.concurrent.atomic.AtomicReference<RequestBinding>();
        var secret=AuthzCanonicalHash.credentialDigest(TOKEN);
        assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->acceptListingReceipt(service,accept,RECEIVER,8));
        try (var signed=signed(RECEIVER,COMPANY,List.of(acceptOp,manager),8L,accept.body(),MarketingHandoffItemReceipt.WORK_PATH,binding::set)) {
            assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->service.accept(accept,binding.get(),secret));
        }
        jdbc.update("""
                INSERT INTO marketing_department_channel_grant(account_id,actor_user_id,operation,binding_version,active,assigned_by)
                VALUES (71,?,'MANAGE',1,1,?)
                """,RECEIVER,ADMIN);
        jdbc.update("""
                INSERT INTO marketing_department_channel_grant(account_id,actor_user_id,operation,binding_version,active,assigned_by)
                VALUES (71,43,'MANAGE',1,1,?)
                """,ADMIN);
        try (var signed=signed(43,COMPANY,List.of(acceptOp,manager),8L,accept.body(),MarketingHandoffItemReceipt.WORK_PATH,binding::set)) {
            assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->service.accept(accept,binding.get(),secret));
        }
        var acknowledged=new java.util.concurrent.atomic.AtomicReference<MarketingHandoffItemReceipt.Receipt>();
        try (var signed=signed(RECEIVER,COMPANY,List.of(acceptOp,manager),8L,accept.body(),MarketingHandoffItemReceipt.WORK_PATH,binding::set)) {
            var eligibility=new com.bkanent.marketing.campaign.DepartmentPublicationReviewService(jdbc,
                    new com.bkanent.marketing.campaign.DepartmentPublicationAuthority(jdbc,new com.fasterxml.jackson.databind.ObjectMapper()),
                    new com.bkanent.marketing.campaign.DepartmentPublicationDeliveryLedger(jdbc));
            var tx=new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
            tx.executeWithoutResult(status->eligibility.requireHandoffVerification(attempt,3));
            acknowledged.set(service.accept(accept,binding.get(),secret));
            assertThat(service.accept(accept,binding.get(),secret)).isEqualTo(acknowledged.get());
        }
        assertThat(acknowledged.get().target().receiver()).isEqualTo(RECEIVER);
        var completedRow=materialSource(readPrivateSourceBoard(boardService,cut),"MARKETING_EXTERNAL_NEEDS_RESULT_VERIFICATION");
        assertThat(completedRow.items()).singleElement().satisfies(item->assertThat(item.received()).isTrue());
        assertThat(completedRow.missingRefs()).isEmpty();
        // 同原尝试和同业务回执的 Agent 只读证明不得让这一条外部工作又缺一次签。
        var request=new com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.Request(
                new com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.Scope(COMPANY,8,OWNER,RECEIVER,44,
                        new UUID(COMPANY,OWNER),1,1,1,HASH),UUID.randomUUID(),now.getEpochSecond(),now.getEpochSecond()+20);
        String receipt=jdbc.queryForObject("SELECT receipt_id FROM marketing_publication_delivery_attempt WHERE attempt_id=?",String.class,attempt);
        var anchor=new com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.ClickAnchor(
                com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.ClickState.OUTCOME_UNKNOWN,
                new com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.PrepareAnchor(
                        "test-task",HASH,"test-draft",1,HASH,"test-plan",1,HASH,"test-result"),
                "test-click","test-wait",attempt,receipt);
        var item=com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.clickItem(request,anchor,key.getPrivate());
        var response=new com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.ClickProof(HASH,now.getEpochSecond(),
                com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.ReviewCoverage.EXACT_ITEMS,List.of(item),"fixture",null);
        var rows=MarketingClickInventory.reconcile(request,List.of(anchor),List.of(anchor),response);
        assertThat(MarketingClickInventory.withoutExternalDuplicates(request,List.of(anchor),response,rows,
                List.of(new MarketingHandoffReceiptAudit.ExternalJoin(attempt,receipt))).stream()
                .filter(row->row.source().endsWith("OUTCOME_UNKNOWN")).findFirst().orElseThrow().items()).isEmpty();
        jdbc.update("UPDATE marketing_department_channel_grant SET active=0 WHERE account_id=71 AND actor_user_id=?",RECEIVER);
        assertThat(materialSource(readPrivateSourceBoard(boardService,cut),"MARKETING_EXTERNAL_NEEDS_RESULT_VERIFICATION")
                .missingRefs()).hasSize(1);
        try (var signed=signed(RECEIVER,COMPANY,List.of(acceptOp,manager),8L,accept.body(),MarketingHandoffItemReceipt.WORK_PATH,binding::set)) {
            assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->service.accept(accept,binding.get(),secret));
        }
        jdbc.update("UPDATE marketing_department_channel_grant SET active=1 WHERE account_id=71 AND actor_user_id=?",RECEIVER);
        jdbc.update("UPDATE marketing_department_channel SET binding_version=2 WHERE account_id=71");
        try (var signed=signed(RECEIVER,COMPANY,List.of(acceptOp,manager),8L,accept.body(),MarketingHandoffItemReceipt.WORK_PATH,binding::set)) {
            assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->service.accept(accept,binding.get(),secret));
        }
        jdbc.update("UPDATE marketing_department_channel SET binding_version=1 WHERE account_id=71");
        jdbc.update("UPDATE marketing_publication_delivery_attempt SET snapshot_hash=? WHERE attempt_id=?","f".repeat(64),attempt);
        try (var signed=signed(RECEIVER,COMPANY,List.of(acceptOp,manager),8L,accept.body(),MarketingHandoffItemReceipt.WORK_PATH,binding::set)) {
            assertFailure(AuthzErrorCode.CONTEXT_CONFLICT,()->service.accept(accept,binding.get(),secret));
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_handoff_work_receipt WHERE item_kind='EXTERNAL_RESULT' AND receipt_ref IS NOT NULL",Integer.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT status FROM marketing_publication_delivery_attempt WHERE attempt_id=?",String.class,attempt))
                .isEqualTo("OUTCOME_UNKNOWN");
        assertThat(count("marketing_publication_delivery_correction")).isZero();
        assertThat(count("marketing_publication_delivery_verification")).isZero();
        assertThat(count("marketing_publication_delivery_resend")).isZero();
        if (nativeDb) System.out.println("HANDOFF_EXTERNAL_RESULT_MANAGER_RECEIPT_NO_SEND_MYSQL_OK");
        if (nativeDb) System.out.println("HANDOFF_EXTERNAL_RESULT_SOURCE_BOARD_SAME_RECEIVER_DIFF_OK");
    }

    private void seedExactExternalOrigin(String attempt,long company) {
        // 独占夹具复用实际 2530 与原域回执形状，权限和接手人仍由真实验签流程校验。
        var a=jdbc.queryForMap("""
                SELECT task_id,message_id,receipt_id,department_id,actor_user_id,plan_id,plan_version,snapshot_hash,
                       content_id,content_revision,content_hash FROM marketing_publication_delivery_attempt WHERE attempt_id=?
                """,attempt);
        var json=new com.fasterxml.jackson.databind.ObjectMapper();
        var plan=json.createObjectNode().put("planId",a.get("PLAN_ID").toString()).put("planVersion",1).put("snapshotHash","a".repeat(64));
        var prior=json.createObjectNode().put("bindingVersion",1);
        var view=prior.putObject("view");
        view.set("ref",plan);
        view.putObject("target").put("accountId","71").put("departmentId",a.get("DEPARTMENT_ID").toString());
        view.putObject("approvedDraft").putObject("draft").putObject("ref").put("contentId",a.get("CONTENT_ID").toString())
                .put("revision",1).put("contentHash","b".repeat(64));
        jdbc.update("UPDATE marketing_publication_workflow SET frozen_state_json=? WHERE task_id=?",prior.toString(),a.get("TASK_ID"));
        var result=json.createObjectNode().put("action","marketing.publish.prepare").put("status","SUCCEEDED")
                .put("inReplyTo",a.get("MESSAGE_ID").toString());
        result.putObject("payload").put("status","OUTCOME_UNKNOWN").put("attemptId",attempt)
                .put("receiptId",a.get("RECEIPT_ID").toString()).put("attemptVersion",3).set("plan",plan);
        jdbc.update("INSERT INTO marketing_publication_workflow_receipt(task_id,message_id,command_hash,result_json) VALUES (?,?,?,?)",
                a.get("TASK_ID"),a.get("MESSAGE_ID"),HASH,result.toString());
        jdbc.update("""
                INSERT INTO marketing_publication_click_origin(task_id,message_id,company_id,department_id,actor_user_id,
                   operation,command_hash,wait_message_id,content_id,content_revision,content_hash,plan_id,plan_version,
                   snapshot_hash,admission_kind,attempt_id,attempt_receipt_id)
                VALUES (?,?,?,?,?,'marketing.campaign.publish',?,'fixture-wait',?,?,?,?,?,?,'ATTEMPT_CLAIM',?,?)
                """,a.get("TASK_ID"),a.get("MESSAGE_ID"),company,a.get("DEPARTMENT_ID"),a.get("ACTOR_USER_ID"),HASH,
                a.get("CONTENT_ID"),1,"b".repeat(64),a.get("PLAN_ID"),1,"a".repeat(64),attempt,a.get("RECEIPT_ID"));
    }

    private void putExternalUnknown(String id,long actor,long department,Instant now) {
        var task="external-task-"+id;
        jdbc.update("""
                INSERT INTO marketing_publication_workflow(task_id,actor_user_id,department_id,run_id,session_id,stage)
                VALUES (?,?,?,?,?,'COMPLETED')
                """,task,actor,department,"run-"+id,"private-session");
        jdbc.update("""
                INSERT INTO marketing_publication_delivery_attempt(attempt_id,receipt_id,task_id,message_id,actor_user_id,department_id,
                    account_id,binding_version,platform,plan_id,plan_version,snapshot_hash,content_id,content_revision,content_hash,status,
                    attempt_version,lease_expires_at,recorded_at)
                VALUES (?,?,?,?,?,?,71,1,'XIAOHONGSHU',?,1,?,?,1,?,'OUTCOME_UNKNOWN',3,?,?)
                """,id,UUID.randomUUID().toString(),task,"attempt-"+id,actor,department,"plan-"+id,"a".repeat(64),"listing-"+id.substring(30),
                "b".repeat(64),java.sql.Timestamp.from(now.minusSeconds(20)),java.sql.Timestamp.from(now.minusSeconds(15)));
    }

    @Test
    void siteLossCutPreservesOriginalReceiptsAndDeadlinesWithoutClosingOrRenewing() throws Exception {
        seedPair();
        long account = 71;
        jdbc.update("""
                INSERT INTO marketing_campaign_account(id,platform,external_account_ref,permission_code,data_mode,active)
                VALUES (?,'ON_SITE','isolated-site-account','isolated-site-key','REAL',1)
                """, account);
        jdbc.update("""
                INSERT INTO marketing_department_channel(account_id,department_id,external_user_id,endpoint_key,bound_by)
                VALUES (?,8,'isolated-site-account','isolated-site-endpoint',?)
                """, account, ADMIN);
        var at = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        var published = at.minus(Duration.ofDays(6));
        var firstLost = at.minus(Duration.ofDays(4));
        var secondLost = at.minus(Duration.ofDays(1));
        String first = new UUID(6, 1).toString();
        String other = new UUID(6, 2).toString();
        String historical = new UUID(6, 3).toString();
        String foreign = new UUID(6, 4).toString();
        String mq = new UUID(6, 5).toString();
        var firstRight = seedSiteRight(account, ORIGINAL, 1, published.minusSeconds(30), firstLost);
        var secondRight = seedSiteRight(account, DERIVED, 3, published.minusSeconds(30), secondLost);
        seedLossAttempt(first, OWNER, account, "ON_SITE", "SUCCEEDED", "site-original", published);
        seedLossAttempt(other, OWNER, account, "ON_SITE", "SUCCEEDED", "site-independent", published);
        seedLossAttempt(historical, OWNER, account, "ON_SITE", "SUCCEEDED", "site-closed", published);
        seedLossAttempt(foreign, RECEIVER, account, "ON_SITE", "SUCCEEDED", "site-foreign", published);
        seedLossAttempt(mq, OWNER, account, "PUBLICATION_MQ", "ENQUEUED", null, published);
        seedLossUse(first, ORIGINAL, 1, firstRight);
        for (String id : List.of(first, other, historical, foreign)) seedLossUse(id, DERIVED, 3, secondRight);
        var rights = new PublicationRightsDispositionLedger(jdbc);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
        var work = new MarketingHandoffOpenWorkCut(jdbc, CLOCK);
        try (var ignored = signed(ADMIN, COMPANY, MarketingHandoffStation.ASSIGN, 8L)) {
            assertFailure(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE, () -> work.read(OWNER));
            assertFailure(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE, () -> new MarketingHandoffJointArchive(jdbc, CLOCK).capture(OWNER));
        }
        assertThat(count("marketing_publication_right_loss")).isZero();
        assertThat(count("marketing_handoff_joint_cut")).isZero();
        if (nativeDb) System.out.println("HANDOFF_FIRST_UNRECORDED_SITE_LOSS_MYSQL_BLOCKED");
        var oldFirst = tx.execute(x -> rights.trackFromHistory(first, ORIGINAL.toString(), at).orElseThrow());
        var second = tx.execute(x -> rights.trackFromHistory(first, DERIVED.toString(), at).orElseThrow());
        var otherLoss = tx.execute(x -> rights.trackFromHistory(other, DERIVED.toString(), at).orElseThrow());
        var closed = tx.execute(x -> rights.trackFromHistory(historical, DERIVED.toString(), at).orElseThrow());
        tx.execute(x -> rights.trackFromHistory(foreign, DERIVED.toString(), at).orElseThrow());
        jdbc.update("""
                UPDATE marketing_publication_right_loss SET status='ALREADY_ABSENT',
                       disposition_evidence='isolated-history',disposed_at=? WHERE loss_id=?
                """, Timestamp.from(at), closed.lossId());
        var noPublishedLoss = tx.execute(x -> rights.trackFromHistory(mq, DERIVED.toString(), at));
        assertThat(noPublishedLoss).isEmpty();

        try (var ignored = signed(ADMIN, COMPANY, MarketingHandoffStation.ASSIGN, 9L)) {
            assertThat(work.read(OWNER).rows().siteLosses()).isEmpty();
        }
        try (var ignored = signed(ADMIN, COMPANY, MarketingHandoffStation.ASSIGN, 8L)) {
            var before = work.read(OWNER);
            assertThat(before.rows().siteLosses()).extracting(item -> item.attemptId()).containsExactly(first, other);
            var target = before.rows().siteLosses().get(0);
            assertThat(target.receiptId()).isEqualTo(oldFirst.use().receiptId());
            assertThat(target.targetId()).isEqualTo("site-original");
            assertThat(target.accountId()).isEqualTo(account);
            assertThat(target.affectedImages()).extracting(item -> item.loss()).containsExactly(oldFirst, second);
            assertThat(target.affectedImages()).extracting(item -> item.due()).containsExactly(true, false);
            assertThat(oldFirst.deadline()).isEqualTo(firstLost.plus(Duration.ofDays(3)));
            assertThat(second.deadline()).isEqualTo(secondLost.plus(Duration.ofDays(3)));
            assertThat(second.use().imageVersion()).isEqualTo(3);
            assertThat(before.rows().siteLosses().get(1).affectedImages().get(0).loss()).isEqualTo(otherLoss);
            work.requireCurrent(before);

            var archive = new MarketingHandoffJointArchive(jdbc, CLOCK);
            var frozen = archive.capture(OWNER);
            var frozenTarget = frozen.payload().siteLoss().get(0);
            assertThat(frozenTarget.receipt()).isEqualTo(target.receiptId());
            assertThat(frozenTarget.affectedImages().get(0).deadline()).isEqualTo(oldFirst.deadline());
            assertThat(jdbc.queryForObject("SELECT item_json FROM marketing_handoff_joint_cut", String.class))
                    .doesNotContain("site-original", "dispositionEvidence", "externalId");

            // 旧快照已读素材时才提交确切补授，不能让旧清单混入新授权。
            var restoredRight = new java.util.concurrent.atomic.AtomicReference<String>();
            var old = whileSourceReadIsPaused("SELECT inventory_ref,image_uuid,asset_kind", reader -> reader.read(OWNER),
                    () -> restoredRight.set(seedSiteRight(account, ORIGINAL, 1, at.minusSeconds(120), null)));
            assertThat(old).isEqualTo(before);
            assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> work.requireCurrent(old));
            var restored = work.read(OWNER);
            assertThat(restored.rows().siteLosses().get(0).affectedImages()).singleElement()
                    .satisfies(item -> assertThat(item.loss()).isEqualTo(second));
            assertThat(restored.rows().siteLosses().get(1)).isEqualTo(before.rows().siteLosses().get(1));
            assertThat(rights.find(oldFirst.lossId())).contains(oldFirst);
            assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> archive.requireCurrent(OWNER, frozen.ref()));
            assertThat(archive.read(OWNER, frozen.ref())).isEqualTo(frozen);

            // 后一次失权未落账时，不拿旧回执或旧截止冒充，也不返回空。
            var laterLoss = at.minusSeconds(30);
            jdbc.update("UPDATE marketing_publication_right SET revoked_at=?,revoked_by=? WHERE right_id=?",
                    Timestamp.from(laterLoss), ADMIN, restoredRight.get());
            assertFailure(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE, () -> work.read(OWNER));
            var renewedEpisode = tx.execute(x -> rights.trackFromHistory(first, ORIGINAL.toString(), at).orElseThrow());
            var latest = work.read(OWNER);
            assertThat(latest.rows().siteLosses().get(0).affectedImages()).extracting(item -> item.loss())
                    .containsExactly(renewedEpisode, second);
            assertThat(renewedEpisode.lossId()).isNotEqualTo(oldFirst.lossId());
            assertThat(renewedEpisode.deadline()).isEqualTo(laterLoss.plus(Duration.ofDays(3)));
            assertThat(rights.find(oldFirst.lossId())).contains(oldFirst);
            jdbc.update("UPDATE marketing_department_channel SET binding_version=2 WHERE account_id=?", account);
            assertFailure(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE, () -> work.requireCurrent(latest));
        }
        assertThat(count("marketing_publication_right_loss")).isEqualTo(6);
        assertThat(count("marketing_publication_delivery_attempt")).isEqualTo(5);
        assertThat(count("marketing_handoff_material_cut")).isZero();
        if (nativeDb) System.out.println("HANDOFF_SITE_LOSS_MYSQL_DEADLINE_AND_COVERAGE_OK");
    }

    @Test
    void signedPrivateReceiptUsesExplicitPermitNeverImageAccessAndSurvivesReplay() throws Exception {
        var realClock = Clock.systemUTC();
        var at = realClock.instant().truncatedTo(ChronoUnit.SECONDS);
        var current = new MarketingHandoffEvidenceLedger(jdbc, realClock);
        current.recordCanonical(ASSIGNMENT, 0, ASSIGNED, ADMIN, "isolated-private-receipt", at.minusSeconds(30), at.plusSeconds(300));
        current.recordCanonical(DUTY, 0, ON_DUTY, ADMIN, "isolated-private-duty", at.minusSeconds(30), at.plusSeconds(300));
        privateImage(IMPORTED, OWNER, 1);
        var archive = new MarketingHandoffJointArchive(jdbc, realClock);
        MarketingHandoffItemReceipt.Target target;
        try (var ignored = signed(ADMIN, COMPANY, MarketingHandoffStation.ASSIGN, 8L)) {
            var cut = archive.capture(OWNER).ref();
            var checked = archive.reviewEvidence(OWNER, cut);
            var item = checked.frozen().items().get(0);
            assertThat(item.ref()).isEqualTo("EXTERNAL_UPLOAD:" + IMPORTED);
            target = new MarketingHandoffItemReceipt.Target(cut, 1, 1, RECEIVER, IMPORTED, item.version());
        }
        var service = new MarketingHandoffItemReceipt(jdbc, realClock);
        var permit = UUID.randomUUID();
        var authorize = new MarketingHandoffItemReceipt.Intent(MarketingHandoffItemReceipt.Action.AUTHORIZE,
                permit, target, at.plusSeconds(180).getEpochSecond(), null);
        var accept = receiptIntent(MarketingHandoffItemReceipt.Action.ACCEPT, permit, target, "isolated-receive-one");
        var revoke = receiptIntent(MarketingHandoffItemReceipt.Action.REVOKE, permit, target, null);
        String authz = com.bkanent.common.authz.MarketingHandoffOperations.AUTHORIZE_PRIVATE_RECEIPT;
        String receive = com.bkanent.common.authz.MarketingHandoffOperations.ACCEPT_PRIVATE_RECEIPT;
        assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> signedReceipt(RECEIVER, receive, 8, accept,
                b -> service.accept(accept, b, AuthzCanonicalHash.credentialDigest(TOKEN))));
        assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> signedReceipt(ADMIN, MarketingHandoffStation.ASSIGN,
                8, authorize, b -> { service.authorize(authorize, b, AuthzCanonicalHash.credentialDigest(TOKEN)); return null; }));
        signedReceipt(ADMIN, authz, 8, authorize, b -> {
            service.authorize(authorize, b, AuthzCanonicalHash.credentialDigest(TOKEN));
            return null;
        });
        assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> signedReceipt(RECEIVER, "marketing.draft.write.own", 8, accept,
                b -> service.accept(accept, b, AuthzCanonicalHash.credentialDigest(TOKEN))));
        assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> signedReceipt(ADMIN, receive, 8, accept,
                b -> service.accept(accept, b, AuthzCanonicalHash.credentialDigest(TOKEN))));
        assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> signedReceipt(RECEIVER, receive, 9, accept,
                b -> service.accept(accept, b, AuthzCanonicalHash.credentialDigest(TOKEN))));
        var changed = receiptIntent(MarketingHandoffItemReceipt.Action.ACCEPT, permit, target, "different-key");
        assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> signedReceipt(RECEIVER, receive, 8, accept,
                b -> service.accept(changed, b, AuthzCanonicalHash.credentialDigest(TOKEN))));
        assertThat(jdbc.queryForObject("SELECT COUNT(receipt_ref) FROM marketing_handoff_private_receipt", Integer.class)).isZero();
        MarketingHandoffItemReceipt.Receipt receipt;
        var pool = Executors.newFixedThreadPool(2);
        try {
            var ready = new CountDownLatch(2);
            java.util.concurrent.Callable<MarketingHandoffItemReceipt.Receipt> sameRequest = () -> {
                ready.countDown();
                if (!ready.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("等待并发签收超时");
                return signedReceipt(RECEIVER, receive, 8, accept,
                        b -> service.accept(accept, b, AuthzCanonicalHash.credentialDigest(TOKEN)));
            };
            var first = pool.submit(sameRequest);
            var replay = pool.submit(sameRequest);
            receipt = first.get(15, TimeUnit.SECONDS);
            assertThat(replay.get(15, TimeUnit.SECONDS)).isEqualTo(receipt);
        } finally {
            pool.shutdownNow();
        }
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> signedReceipt(RECEIVER, receive, 8, changed,
                b -> service.accept(changed, b, AuthzCanonicalHash.credentialDigest(TOKEN))));
        var library = new com.bkanent.marketing.draft.DraftImageLibraryService(jdbc);
        try (var ignored = signed(RECEIVER, COMPANY, "marketing.draft.write.own", 8L)) {
            assertThat(library.importedHead(IMPORTED)).isNull();
        }
        try (var ignored = signed(OWNER, COMPANY, "marketing.draft.write.own", 8L)) {
            assertThat(library.importedHead(IMPORTED)).isNotNull();
        }
        // 错图摘要或新版盘点不可沿用旧回执。先复验图源漂移，再还原隔离夹具测试撤权。
        jdbc.update("UPDATE marketing_private_image_import SET content_hash=? WHERE image_uuid=?", NEW_HASH, IMPORTED.toString());
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> signedReceipt(RECEIVER, receive, 8, accept,
                b -> service.accept(accept, b, AuthzCanonicalHash.credentialDigest(TOKEN))));
        jdbc.update("UPDATE marketing_private_image_import SET content_hash=? WHERE image_uuid=?", HASH, IMPORTED.toString());
        signedReceipt(ADMIN, authz, 8, revoke, b -> { service.revoke(revoke, b, AuthzCanonicalHash.credentialDigest(TOKEN)); return null; });
        assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> signedReceipt(RECEIVER, receive, 8, accept,
                b -> service.accept(accept, b, AuthzCanonicalHash.credentialDigest(TOKEN))));
        // 撤岗独立拒绝新版本的签收；原正式回执依然可作为历史证据盘查。
        privateImage(LATER, OWNER, 2);
        MarketingHandoffItemReceipt.Target nextTarget;
        try (var ignored = signed(ADMIN, COMPANY, MarketingHandoffStation.ASSIGN, 8L)) {
            var next = archive.capture(OWNER).ref();
            assertThat(next.version()).isEqualTo(2);
            nextTarget = new MarketingHandoffItemReceipt.Target(next, 1, 1, RECEIVER, IMPORTED, target.itemDigest());
        }
        var nextPermit = UUID.randomUUID();
        var nextAuthorization = new MarketingHandoffItemReceipt.Intent(MarketingHandoffItemReceipt.Action.AUTHORIZE,
                nextPermit, nextTarget, authorize.expiry(), null);
        signedReceipt(ADMIN, authz, 8, nextAuthorization, b -> {
            service.authorize(nextAuthorization, b, AuthzCanonicalHash.credentialDigest(TOKEN));
            return null;
        });
        current.revoke(MarketingHandoffEvidenceLedger.canonicalKey(DUTY, COMPANY, RECEIVER), 1L, ON_DUTY,
                ADMIN, "isolated-private-duty-revoked");
        var nextAccept = receiptIntent(MarketingHandoffItemReceipt.Action.ACCEPT, nextPermit, nextTarget, "isolated-next");
        assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> signedReceipt(RECEIVER, receive, 8, nextAccept,
                b -> service.accept(nextAccept, b, AuthzCanonicalHash.credentialDigest(TOKEN))));
        assertThat(jdbc.queryForObject("SELECT receipt_ref FROM marketing_handoff_private_receipt WHERE received_at IS NOT NULL",
                String.class)).isEqualTo(receipt.ref().toString());
        assertThat(count("marketing_draft_image_share")).isZero();
        assertThat(count("marketing_draft_image_publication")).isZero();
        if (nativeDb) System.out.println("HANDOFF_PRIVATE_RECEIPT_REAL_LEDGER_OK");
    }

    @Test
    void nativeAgentWaitingInventoryPreservesUnprovenAndLocalPrivateImages() throws Exception {
        String directory=System.getenv("BK_AGENT_WAITING_ENUM_BRIDGE");
        org.junit.jupiter.api.Assumptions.assumeTrue(directory!=null && nativeDb);
        var bridge=java.nio.file.Path.of(directory);
        var clock=Clock.systemUTC();
        var now=clock.instant();
        var ledger=new MarketingHandoffEvidenceLedger(jdbc,clock);
        ledger.recordCanonical(ASSIGNMENT,0,ASSIGNED,ADMIN,"agent-wait-assign",now.minusSeconds(5),now.plusSeconds(180));
        ledger.recordCanonical(DUTY,0,ON_DUTY,ADMIN,"agent-wait-duty",now.minusSeconds(5),now.plusSeconds(180));
        original(UNUSED_ORIGINAL,OWNER);
        var archive=new MarketingHandoffJointArchive(jdbc,clock);
        MarketingHandoffJointArchive.Ref exact;
        try (var actor=signed(ADMIN,COMPANY,MarketingHandoffStation.ASSIGN,8L)) { exact=archive.capture(OWNER).ref(); }
        var keys=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var crypto=com.bkanent.common.security.ServiceIdentityCrypto.decodePublicKey(readFinalize(bridge.resolve("wait-agent-pub"),1400));
        writeFinalize(bridge.resolve("wait-marketing-pub"),com.bkanent.common.security.ServiceIdentityCrypto.encodePublicKey(keys.getPublic()));
        var json=new com.fasterxml.jackson.databind.ObjectMapper();
        var inventory=new MarketingHandoffRecoveryInventory(jdbc,json,clock,"wait-marketing",keys.getPublic(),keys.getPrivate(),"wait-agent",crypto);
        for (var stage:List.of("exact","legacy","lease","version","empty")) {
            try (var reviewer=signed(97,COMPANY,List.of(com.bkanent.common.authz.MarketingHandoffOperations.FINALIZE,
                    com.bkanent.common.authz.MarketingHandoffOperations.READ_RECOVERY_SCOPE),8L,new byte[0],"/internal-synthetic/agent-inventory",ignored->{})) {
                var domain=inventory.issueDepartmentCase(OWNER,exact);
                var board=inventory.inspectUnifiedEnumeratedBusinessSources(OWNER,exact,domain,null,null,null,null,null,request->{
                    try {
                        writeFinalize(bridge.resolve("review-"+stage+".request"),json.writeValueAsString(request));
                        return json.readValue(readFinalize(bridge.resolve("review-"+stage+".response"),30),
                                com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.ReviewInventoryProof.class);
                    } catch (Exception invalid) { throw new IllegalStateException(invalid); }
                });
                var row=materialSource(board,"AGENT_ORIGINAL_PENDING_REVIEW");
                assertThat(row.coverage()).isEqualTo(switch(stage){
                    case "exact" -> MarketingHandoffReceiptAudit.SourceCoverage.EXACT_ITEMS;
                    case "empty" -> MarketingHandoffReceiptAudit.SourceCoverage.PROVEN_EMPTY;
                    default -> MarketingHandoffReceiptAudit.SourceCoverage.UNPROVEN;
                });
                if (stage.equals("exact")) assertThat(row.missingRefs()).containsExactly(row.items().get(0).opaqueRef());
                else assertThat(row.items()).isEmpty();
                assertThat(materialSource(board,"AGENT_RECOVERY").coverage()).isEqualTo(MarketingHandoffReceiptAudit.SourceCoverage.UNPROVEN);
                assertThat(materialSource(board,"PRIVATE_ORIGINAL").missingRefs()).hasSize(1);
                assertThat(board.status()).isEqualTo("INCOMPLETE_INVENTORY");
            }
        }
        assertThat(count("marketing_handoff_work_receipt")).isZero();
        System.out.println("HANDOFF_AGENT_LIVE_REVIEW_REAL_BOARD_PARTIAL_OK");
    }

    @Test
    void pendingTransferReceiptRequiresOwnCurrentVersionAndFreshReceiptSource() throws Exception {
        var wall=Clock.systemUTC();
        var now=wall.instant();
        var ledger=new MarketingHandoffEvidenceLedger(jdbc,wall);
        ledger.recordCanonical(ASSIGNMENT,0,ASSIGNED,ADMIN,"transfer-assign",now.minusSeconds(10),now.plusSeconds(180));
        ledger.recordCanonical(DUTY,0,ON_DUTY,ADMIN,"transfer-duty",now.minusSeconds(10),now.plusSeconds(180));
        var archive=new MarketingHandoffJointArchive(jdbc,wall);
        MarketingHandoffJointArchive.Ref ref;
        try (var actor=signed(ADMIN,COMPANY,MarketingHandoffStation.ASSIGN,8L)) { ref=archive.capture(OWNER).ref(); }
        var clock=Clock.fixed(java.time.Instant.now(),java.time.ZoneOffset.UTC);
        var keys=KeyPairGenerator.getInstance("Ed25519");
        var marketing=keys.generateKeyPair();
        var auth=keys.generateKeyPair();
        var listing=keys.generateKeyPair();
        var inventory=new MarketingHandoffRecoveryInventory(jdbc,new com.fasterxml.jackson.databind.ObjectMapper(),clock,
                "m",marketing.getPublic(),marketing.getPrivate(),"other",keys.generateKeyPair().getPublic());
        var receipts=new MarketingHandoffSupplementalReceipt(jdbc,clock);
        var at=clock.instant().getEpochSecond();
        var store=new com.bkanent.common.authz.HandoffFinalizeCaseEvidence.FrozenStore(101,501,7,14,"2026-12-15");
        var grant=UUID.randomUUID();
        com.bkanent.common.authz.HandoffFinalizeCaseEvidence.DepartmentProof department;
        try (var reviewer=signed(97,COMPANY,com.bkanent.common.authz.MarketingHandoffOperations.FINALIZE,8L)) {
            department=inventory.issueDepartmentCase(OWNER,ref);
        }
        var oldTicket=com.bkanent.common.authz.HandoffFinalizeCaseEvidence.issueListingFiveReadPermit(department,store,grant,1,
                6,at,at+5,"a",auth.getPrivate());
        var old=com.bkanent.common.authz.HandoffFinalizeCaseEvidence.issueListingFiveProof(oldTicket,"1".repeat(64),"l",listing.getPrivate());
        var names=List.of("LISTING_PENDING_SIGNING","LISTING_UNSUBMITTED_SIGNING_DRAFT","LISTING_RETURNED_SIGNING",
                "LISTING_RETURNED_TRANSFER","LISTING_FUTURE_FORMAL_APPOINTMENT");
        var groups=names.stream().map(kind->new com.bkanent.common.authz.ListingDraftItemsEvidence.Group(kind,List.of())).toList();
        var rawItem=new com.bkanent.common.authz.ListingDraftItemsEvidence.Item("b".repeat(64),"c".repeat(64));
        var item=new MarketingHandoffRecoveryInventory.SupplementalItem(
                com.bkanent.common.authz.ListingDraftItemsEvidence.PENDING_TRANSFER_KIND,rawItem.opaqueRef(),rawItem.versionDigest());
        var ready=new MarketingHandoffSupplementalReceipt.Intent(
                MarketingHandoffRecoveryInventory.listingPendingTransferSupplementVersion(department.scope(),item),
                item.opaqueRef(),item.versionDigest(),"pending-transfer-accepted-one");
        var state=new java.util.concurrent.atomic.AtomicInteger();
        var current=new java.util.concurrent.atomic.AtomicReference<>(rawItem);
        MarketingHandoffSupplementalReceipt.Reviewer review=attempt->{
            var renewed=com.bkanent.common.authz.HandoffFinalizeCaseEvidence.issueListingFiveReadPermit(department,store,grant,1,
                    6,at,at+5,"a",auth.getPrivate());
            var cut=com.bkanent.common.authz.HandoffFinalizeCaseEvidence.issueListingFiveProof(renewed,old.sameSnapshotDigest(),
                    "l",listing.getPrivate());
            try (var officer=signed(97,COMPANY,List.of(com.bkanent.common.authz.MarketingHandoffOperations.FINALIZE,AUTHORIZE_WORK_RECEIPT),
                    8L,new byte[0],"/internal-synthetic/listing-pending-transfer",ignored->{})) {
                return inventory.authorizeListingPendingTransferSupplement(OWNER,ref,department,renewed,old,ready.itemRef(),
                        ready.itemVersion(),attempt,"a",auth.getPublic(),"l",listing.getPublic(),asked->{
                            if (state.get()==2) throw new AuthzException(AuthzErrorCode.EXPIRED);
                            var frozen=current.get();
                            var items=frozen==null?List.<com.bkanent.common.authz.ListingDraftItemsEvidence.Item>of():List.of(frozen);
                            var signedOld=com.bkanent.common.authz.ListingDraftItemsEvidence.fiveItemsProof(asked.five(),groups,"l",listing.getPrivate());
                            if (state.get()==3) {
                                var original=com.bkanent.common.authz.ListingDraftItemsEvidence.pendingTransferRequest(renewed,
                                        old.sameSnapshotDigest(),"m",marketing.getPrivate());
                                var notReceipt=com.bkanent.common.authz.ListingDraftItemsEvidence.pendingTransferProof(original,items,"l",listing.getPrivate());
                                return new com.bkanent.common.authz.ListingDraftItemsEvidence.PendingTransferBundle(cut,signedOld,notReceipt);
                            }
                            org.junit.jupiter.api.Assertions.assertEquals(attempt,asked.pending().nonce());
                            return new com.bkanent.common.authz.ListingDraftItemsEvidence.PendingTransferBundle(cut,signedOld,
                                    com.bkanent.common.authz.ListingDraftItemsEvidence.pendingTransferReceiptProof(asked.pending(),items,"l",listing.getPrivate()));
                        },(challenge,mark)->{
                            if (state.get()==4) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
                            return com.bkanent.common.authz.HandoffFinalizeCaseEvidence.attestListingFiveAuthCurrent(renewed,challenge,
                                    clock.instant(),"a",auth.getPrivate());
                        });
            }
        };
        var first=acceptPendingTransferFixture(receipts,ready,RECEIVER,review);
        assertThat(acceptPendingTransferFixture(receipts,ready,RECEIVER,review)).isEqualTo(first);
        assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->acceptPendingTransferFixture(receipts,ready,RECEIVER+2,review));
        current.set(null);
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT,()->acceptPendingTransferFixture(receipts,ready,RECEIVER,review));
        current.set(new com.bkanent.common.authz.ListingDraftItemsEvidence.Item(rawItem.opaqueRef(),"d".repeat(64)));
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT,()->acceptPendingTransferFixture(receipts,ready,RECEIVER,review));
        current.set(rawItem);
        state.set(2);
        assertFailure(AuthzErrorCode.EXPIRED,()->acceptPendingTransferFixture(receipts,ready,RECEIVER,review));
        state.set(3);
        assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->acceptPendingTransferFixture(receipts,ready,RECEIVER,review));
        state.set(4);
        assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->acceptPendingTransferFixture(receipts,ready,RECEIVER,review));
        state.set(0);
        var changed=new MarketingHandoffSupplementalReceipt.Intent(ready.supplementVersion(),ready.itemRef(),"d".repeat(64),ready.requestKey());
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT,()->acceptPendingTransferFixture(receipts,changed,RECEIVER,review));
        assertThat(count("marketing_handoff_listing_supplement_receipt")).isEqualTo(1);
        assertThat(count("marketing_handoff_work_receipt")).isZero();
        assertThat(count("marketing_handoff_customer_supplement_receipt")).isZero();
        System.out.println("HANDOFF_LISTING_PENDING_TRANSFER_RECEIPT_TYPED_FRESH_OWN_ONLY_OK");
    }

    private MarketingHandoffSupplementalReceipt.Receipt acceptPendingTransferFixture(MarketingHandoffSupplementalReceipt service,
            MarketingHandoffSupplementalReceipt.Intent intent,long actor,MarketingHandoffSupplementalReceipt.Reviewer review) {
        var binding=new java.util.concurrent.atomic.AtomicReference<RequestBinding>();
        try (var receiver=signed(actor,COMPANY,ACCEPT_WORK_RECEIPT,8L,intent.listingPendingTransferBody(),
                MarketingHandoffSupplementalReceipt.LISTING_PENDING_TRANSFER_PATH,binding::set)) {
            return service.acceptListingPendingTransfer(intent,binding.get(),AuthzCanonicalHash.credentialDigest(TOKEN),review);
        }
    }

    @Test
    void listingFiveDistinguishesSignedEmptyFromMissingAndRejectsDrift() throws Exception {
        var captureClock=Clock.systemUTC();
        var now=captureClock.instant();
        var ledger=new MarketingHandoffEvidenceLedger(jdbc,captureClock);
        ledger.recordCanonical(ASSIGNMENT,0,ASSIGNED,ADMIN,"aggregate-assign",now.minusSeconds(10),now.plusSeconds(180));
        ledger.recordCanonical(DUTY,0,ON_DUTY,ADMIN,"aggregate-duty",now.minusSeconds(10),now.plusSeconds(180));
        var archive=new MarketingHandoffJointArchive(jdbc,captureClock);
        MarketingHandoffJointArchive.Ref ref;
        try (var scope=signed(ADMIN,COMPANY,MarketingHandoffStation.ASSIGN,8L)) { ref=archive.capture(OWNER).ref(); }
        var clock=Clock.fixed(java.time.Instant.now(),java.time.ZoneOffset.UTC);
        var keys=KeyPairGenerator.getInstance("Ed25519");
        var marketing=keys.generateKeyPair();
        var auth=keys.generateKeyPair();
        var listing=keys.generateKeyPair();
        var inventory=new MarketingHandoffRecoveryInventory(jdbc,new com.fasterxml.jackson.databind.ObjectMapper(),clock,
                "m",marketing.getPublic(),marketing.getPrivate(),"other",keys.generateKeyPair().getPublic());
        try (var scope=signed(97,COMPANY,com.bkanent.common.authz.MarketingHandoffOperations.FINALIZE,8L)) {
            var domain=inventory.issueDepartmentCase(OWNER,ref);
            long at=clock.instant().getEpochSecond();
            var store=new com.bkanent.common.authz.HandoffFinalizeCaseEvidence.FrozenStore(101,501,7,14,"2026-12-15");
            var permit=com.bkanent.common.authz.HandoffFinalizeCaseEvidence.issueListingFiveReadPermit(domain,store,UUID.randomUUID(),
                    1,6,at,at+5,"a",auth.getPrivate());
            var snapshot=com.bkanent.common.authz.HandoffFinalizeCaseEvidence.issueListingFiveProof(permit,"1".repeat(64),"l",listing.getPrivate());
            var groupNames=List.of("LISTING_PENDING_SIGNING","LISTING_UNSUBMITTED_SIGNING_DRAFT","LISTING_RETURNED_SIGNING",
                    "LISTING_RETURNED_TRANSFER","LISTING_FUTURE_FORMAL_APPOINTMENT");
            var empty=groupNames.stream().map(kind->new com.bkanent.common.authz.ListingDraftItemsEvidence.Group(kind,List.of())).toList();
            var explicit=inventory.inspectCaseListingFiveItems(OWNER,ref,domain,permit,snapshot,"a",auth.getPublic(),"l",listing.getPublic(),
                    request->com.bkanent.common.authz.ListingDraftItemsEvidence.fiveItemsProof(request,empty,"l",listing.getPrivate()));
            for (var kind:groupNames) {
                assertThat(materialSource(explicit,kind).coverage()).isEqualTo(MarketingHandoffReceiptAudit.SourceCoverage.PROVEN_EMPTY);
                assertThat(materialSource(explicit,kind).missingRefs()).isEmpty();
            }
            assertThat(explicit.status()).isEqualTo("INCOMPLETE_INVENTORY");
            var transferKind=com.bkanent.common.authz.ListingDraftItemsEvidence.PENDING_TRANSFER_KIND;
            assertThat(materialSource(explicit,transferKind).coverage()).isEqualTo(MarketingHandoffReceiptAudit.SourceCoverage.UNPROVEN);
            MarketingHandoffRecoveryInventory.ListingFiveItemsReader guaranteedFive=request->
                    com.bkanent.common.authz.ListingDraftItemsEvidence.fiveItemsProof(request,empty,"l",listing.getPrivate());
            var transferItem=new com.bkanent.common.authz.ListingDraftItemsEvidence.Item("b".repeat(64),"c".repeat(64));
            var freshPermit=com.bkanent.common.authz.HandoffFinalizeCaseEvidence.issueListingFiveReadPermit(domain,store,
                    permit.grantId(),permit.grantVersion(),permit.permissionRevision(),at,at+5,"a",auth.getPrivate());
            var freshCut=com.bkanent.common.authz.HandoffFinalizeCaseEvidence.issueListingFiveProof(freshPermit,
                    snapshot.sameSnapshotDigest(),"l",listing.getPrivate());
            MarketingHandoffRecoveryInventory.ListingPendingTransferReader freshRead=request->
                    new com.bkanent.common.authz.ListingDraftItemsEvidence.PendingTransferBundle(freshCut,guaranteedFive.read(request.five()),
                            com.bkanent.common.authz.ListingDraftItemsEvidence.pendingTransferProof(
                                    request.pending(),List.of(transferItem),"l",listing.getPrivate()));
            var signedPending=inventory.inspectCaseListingPendingTransfers(OWNER,ref,domain,freshPermit,snapshot,"a",auth.getPublic(),
                    "l",listing.getPublic(),freshRead);
            assertThat(materialSource(signedPending,transferKind).coverage()).isEqualTo(MarketingHandoffReceiptAudit.SourceCoverage.EXACT_ITEMS);
            assertThat(materialSource(signedPending,transferKind).missingRefs()).containsExactly(transferItem.opaqueRef());
            assertThat(materialSource(signedPending,"LISTING_RETURNED_TRANSFER").missingRefs()).isEmpty();
            assertThat(signedPending.status()).isEqualTo("INCOMPLETE_INVENTORY");
            var sourceScope=domain.scope();
            var exactItem=new MarketingHandoffRecoveryInventory.SupplementalItem(transferKind,transferItem.opaqueRef(),transferItem.versionDigest());
            var oldItem=new MarketingHandoffRecoveryInventory.SupplementalItem(transferKind,transferItem.opaqueRef(),"d".repeat(64));
            seedTransferBoardReceipt(sourceScope,exactItem,sourceScope.receiver()+2,"receipt-other");
            seedTransferBoardReceipt(sourceScope,oldItem,sourceScope.receiver(),"receipt-old");
            var wrong=inventory.inspectCaseListingPendingTransfers(OWNER,ref,domain,freshPermit,snapshot,"a",auth.getPublic(),
                    "l",listing.getPublic(),freshRead);
            assertThat(materialSource(wrong,transferKind).missingRefs()).containsExactly(transferItem.opaqueRef());
            // 真实唯一键按同一精确项隔离；移除本测试只用于错接手人的样本，再模拟正式正确回执。
            assertThat(jdbc.update("""
                    DELETE FROM marketing_handoff_listing_supplement_receipt
                    WHERE receiver_id=? AND item_kind=? AND assignment_ref=?
                    """,sourceScope.receiver()+2,transferKind,sourceScope.assignment().toString())).isOne();
            seedTransferBoardReceipt(sourceScope,exactItem,sourceScope.receiver(),"receipt-exact");
            var confirmed=inventory.inspectCaseListingPendingTransfers(OWNER,ref,domain,freshPermit,snapshot,"a",auth.getPublic(),
                    "l",listing.getPublic(),freshRead);
            assertThat(materialSource(confirmed,transferKind).items()).containsExactly(
                    new MarketingHandoffReceiptAudit.SourceItem(transferItem.opaqueRef(),transferItem.versionDigest(),true));
            assertThat(materialSource(confirmed,transferKind).missingRefs()).isEmpty();
            assertFailure(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,()->inventory.inspectCaseListingPendingTransfers(OWNER,ref,domain,
                    freshPermit,snapshot,"a",auth.getPublic(),"l",listing.getPublic(),
                    request->{throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}));
            assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->inventory.inspectCaseListingPendingTransfers(OWNER,ref,domain,
                    freshPermit,snapshot,"a",auth.getPublic(),"l",listing.getPublic(),
                    request->{throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}));
            // 后续原五类并发用例的初始台账为空；只清本测试手工写入的两个待审过户样本。
            assertThat(jdbc.update("""
                    DELETE FROM marketing_handoff_listing_supplement_receipt WHERE assignment_ref=? AND item_kind=?
                    """,sourceScope.assignment().toString(),transferKind)).isEqualTo(2);
            var staleRequest=com.bkanent.common.authz.ListingDraftItemsEvidence.pendingTransferRequest(freshPermit,snapshot.sameSnapshotDigest(),
                    "m",marketing.getPrivate());
            var stale=com.bkanent.common.authz.ListingDraftItemsEvidence.pendingTransferProof(staleRequest,List.of(transferItem),
                    "l",listing.getPrivate());
            assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->inventory.inspectCaseListingPendingTransfers(OWNER,ref,domain,freshPermit,snapshot,
                    "a",auth.getPublic(),"l",listing.getPublic(),request->
                            new com.bkanent.common.authz.ListingDraftItemsEvidence.PendingTransferBundle(freshCut,guaranteedFive.read(request.five()),stale)));
            assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->inventory.inspectCaseListingFiveItems(OWNER,ref,domain,permit,snapshot,
                    "a",auth.getPublic(),"l",listing.getPublic(),request->
                            com.bkanent.common.authz.ListingDraftItemsEvidence.fiveItemsProof(request,empty.subList(0,4),"l",listing.getPrivate())));
            assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->inventory.inspectCaseListingFiveItems(OWNER,ref,domain,permit,snapshot,
                    "a",auth.getPublic(),"l",listing.getPublic(),request->{throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}));
            assertFailure(AuthzErrorCode.EXPIRED,()->inventory.inspectCaseListingFiveItems(OWNER,ref,domain,permit,snapshot,
                    "a",auth.getPublic(),"l",listing.getPublic(),request->{throw new AuthzException(AuthzErrorCode.EXPIRED);}));
            assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->inventory.inspectCaseListingFiveItems(OWNER,ref,domain,permit,snapshot,
                    "a",auth.getPublic(),"l",listing.getPublic(),request->{
                        var alien=com.bkanent.common.authz.ListingDraftItemsEvidence.fiveItemsRequest(permit,"5".repeat(64),"m",marketing.getPrivate());
                        return com.bkanent.common.authz.ListingDraftItemsEvidence.fiveItemsProof(alien,empty,"l",listing.getPrivate());
                    }));
            assertFailure(AuthzErrorCode.CONTEXT_CONFLICT,()->inventory.inspectCaseListingFiveItems(OWNER,ref,domain,permit,snapshot,
                    "a",auth.getPublic(),"l",listing.getPublic(),request->{
                        var locked=domain.scope();
                        jdbc.update("""
                                INSERT INTO marketing_handoff_listing_supplement_receipt
                                (company_id,department_id,outgoing_id,receiver_id,reviewer_id,assignment_ref,assignment_version,
                                 duty_version,archive_version,cut_digest,supplement_version,item_ref,item_version,request_key,command_digest,
                                 receipt_ref,received_at,item_kind) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                                """,locked.company(),locked.department(),locked.outgoing(),locked.receiver(),locked.reviewer(),locked.assignment().toString(),
                                locked.assignmentVersion(),locked.dutyVersion(),locked.archiveVersion(),locked.cutDigest(),"6".repeat(64),
                                "7".repeat(64),"8".repeat(64),"concurrent-before-reconcile","9".repeat(64),UUID.randomUUID().toString(),
                                java.sql.Timestamp.from(now),groupNames.get(0));
                        return com.bkanent.common.authz.ListingDraftItemsEvidence.fiveItemsProof(request,empty,"l",listing.getPrivate());
                    }));
            assertThat(count("marketing_handoff_listing_supplement_receipt")).isEqualTo(1);
            assertThat(count("marketing_handoff_work_receipt")).isZero();
        }
    }

    @Test
    void sourceBoardFiltersUnsharedPrivateItemsAndRejectsSplitOrDrift() throws Exception {
        var clock=Clock.systemUTC();
        var end=seedCurrentPrivatePair(clock);
        var archive=new MarketingHandoffJointArchive(jdbc,clock);
        var generator=KeyPairGenerator.getInstance("Ed25519");
        var market=generator.generateKeyPair();
        var json=new com.fasterxml.jackson.databind.ObjectMapper();
        var review=new MarketingHandoffRecoveryInventory(jdbc,json,clock,"board",market.getPublic(),market.getPrivate(),
                "unused-agent",generator.generateKeyPair().getPublic());
        MarketingHandoffJointArchive.Ref zero;
        try (var assigner=signed(ADMIN,COMPANY,MarketingHandoffStation.ASSIGN,8L)) { zero=archive.capture(OWNER).ref(); }
        var start=readPrivateSourceBoard(review,zero);
        assertThat(materialSource(start,"PRIVATE_ORIGINAL").coverage()).isEqualTo(MarketingHandoffReceiptAudit.SourceCoverage.PROVEN_EMPTY);
        assertThat(materialSource(start,"PRIVATE_DERIVATIVE").coverage()).isEqualTo(MarketingHandoffReceiptAudit.SourceCoverage.PROVEN_EMPTY);
        assertThat(materialSource(start,"PRIVATE_EXTERNAL_UPLOAD").coverage()).isEqualTo(MarketingHandoffReceiptAudit.SourceCoverage.PROVEN_EMPTY);
        assertThat(materialSource(start,"AGENT_RECOVERY").coverage()).isEqualTo(MarketingHandoffReceiptAudit.SourceCoverage.UNPROVEN);
        assertThat(materialSource(start,"MARKETING_TRADE_DRAFTS").coverage())
                .isEqualTo(MarketingHandoffReceiptAudit.SourceCoverage.PROVEN_EMPTY);
        var knownDraft="mtd-"+new UUID(0,811);
        var foreignDraft="mtd-"+new UUID(0,812);
        var legacyDraft="mtd-"+new UUID(0,813);
        for (String draft : List.of(knownDraft,foreignDraft,legacyDraft)) {
            jdbc.update("""
                    INSERT INTO marketing_trade_draft(draft_id,actor_user_id,source_system,source_id,marketing_use,current_revision)
                    VALUES (?,?,'legacy-local','1','SHOWCASE',1)
                    """,draft,OWNER);
            byte[] digest=java.util.HexFormat.of().parseHex(HASH);
            seedTradeRevision(draft,OWNER,1,digest);
            if (!legacyDraft.equals(draft)) jdbc.update("""
                    INSERT INTO marketing_trade_draft_original_scope
                        (draft_id,revision,actor_user_id,company_id,department_id,content_digest)
                    VALUES (?,1,?,?,?,?)
                    """,draft,OWNER,COMPANY,foreignDraft.equals(draft)?9:8,digest);
        }
        original(UNUSED_ORIGINAL,OWNER);
        privateImage(IMPORTED,OWNER,1);
        assertThat(materialSource(start,"MARKETING_RECORDED_SITE_LOSS").coverage())
                .isEqualTo(MarketingHandoffReceiptAudit.SourceCoverage.UNPROVEN);
        long siteAccount=82L;
        jdbc.update("""
                INSERT INTO marketing_campaign_account(id,platform,external_account_ref,permission_code,data_mode,active)
                VALUES (?,'ON_SITE','board-site','board-site-access','REAL',1)
                """,siteAccount);
        jdbc.update("""
                INSERT INTO marketing_department_channel(account_id,department_id,external_user_id,endpoint_key,bound_by)
                VALUES (?,8,'board-site','board-site-endpoint',?)
                """,siteAccount,ADMIN);
        var at=clock.instant().truncatedTo(ChronoUnit.MICROS);
        var published=at.minus(Duration.ofDays(6));
        var lost=at.minus(Duration.ofDays(4));
        var attempt=new UUID(0,814).toString();
        var right=seedSiteRight(siteAccount,ORIGINAL,1,published.minusSeconds(30),lost);
        seedLossAttempt(attempt,OWNER,siteAccount,"ON_SITE","SUCCEEDED","board-site-content",published);
        seedLossUse(attempt,ORIGINAL,1,right);
        var rights=new PublicationRightsDispositionLedger(jdbc);
        var tx=new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
        var loss=tx.execute(run->rights.trackFromHistory(attempt,ORIGINAL.toString(),at).orElseThrow());
        var checked=privateCut(archive);
        var original=privateTarget(checked,"ORIGINAL",UNUSED_ORIGINAL);
        var imported=privateTarget(checked,"EXTERNAL_UPLOAD",IMPORTED);
        var ref=original.cut();
        assertThat(ref.assignment()).isEqualTo(zero.assignment());
        assertThat(ref.version()).isGreaterThan(zero.version());
        var receipts=new MarketingHandoffItemReceipt(jdbc,clock);
        var first=authorizePrivate(receipts,original,end,"board-first");
        var second=authorizePrivate(receipts,imported,end,"board-second");
        acceptPrivate(receipts,first);
        var incomplete=readPrivateSourceBoard(review,ref);
        var station=materialSource(incomplete,"MARKETING_RECORDED_SITE_LOSS");
        assertThat(station.coverage()).isEqualTo(MarketingHandoffReceiptAudit.SourceCoverage.UNPROVEN);
        assertThat(station.items()).singleElement().satisfies(item->{
            assertThat(item.deadlineMs()).isEqualTo(loss.deadline().toEpochMilli());
            assertThat(item.due()).isTrue();
            assertThat(item.received()).isFalse();
        });
        assertThat(station.missingRefs()).containsExactly(station.items().get(0).opaqueRef());
        assertThat(json.writeValueAsString(station)).doesNotContain(loss.lossId(),attempt,"board-site-content");
        var stationItem=checked.frozen().items().stream().filter(item->item.ref().equals("SITE_LOSS:"+loss.lossId()))
                .findFirst().orElseThrow();
        var stationTarget=new MarketingHandoffItemReceipt.Target(ref,1,1,RECEIVER,MarketingHandoffItemReceipt.Kind.SITE_LOSS,
                loss.lossId(),stationItem.version());
        var issue=new MarketingHandoffItemReceipt.Intent(MarketingHandoffItemReceipt.Action.AUTHORIZE,
                UUID.randomUUID(),stationTarget,end.minusSeconds(30).getEpochSecond(),null);
        var credentials=AuthzCanonicalHash.credentialDigest(TOKEN);
        var issueOp=com.bkanent.common.authz.MarketingHandoffOperations.AUTHORIZE_WORK_RECEIPT;
        var acceptOp=com.bkanent.common.authz.MarketingHandoffOperations.ACCEPT_WORK_RECEIPT;
        signedReceipt(ADMIN,issueOp,8,issue,b->{ receipts.authorize(issue,b,credentials); return null; });
        var receive=receiptIntent(MarketingHandoffItemReceipt.Action.ACCEPT,issue.permit(),stationTarget,"board-site-receipt");
        assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->signedReceipt(RECEIVER+1,acceptOp,8,receive,
                b->receipts.accept(receive,b,credentials)));
        var stationReceipt=signedReceipt(RECEIVER,acceptOp,8,receive,b->receipts.accept(receive,b,credentials));
        var stationReplay=signedReceipt(RECEIVER,acceptOp,8,receive,b->receipts.accept(receive,b,credentials));
        assertThat(stationReplay).isEqualTo(stationReceipt);
        var afterStation=readPrivateSourceBoard(review,ref);
        var receivedLoss=materialSource(afterStation,"MARKETING_RECORDED_SITE_LOSS");
        assertThat(receivedLoss.items()).singleElement().satisfies(item->{
            assertThat(item.deadlineMs()).isEqualTo(loss.deadline().toEpochMilli());
            assertThat(item.due()).isTrue();
            assertThat(item.received()).isTrue();
        });
        assertThat(receivedLoss.missingRefs()).isEmpty();
        assertThat(materialSource(afterStation,"PRIVATE_EXTERNAL_UPLOAD").missingRefs()).hasSize(1);
        assertThat(afterStation.status()).isEqualTo("INCOMPLETE_INVENTORY");
        assertThat(count("marketing_handoff_work_receipt")).isEqualTo(1);
        var confirmed=materialSource(incomplete,"PRIVATE_ORIGINAL");
        var drafts=materialSource(incomplete,"MARKETING_TRADE_DRAFTS");
        assertThat(drafts.coverage()).isEqualTo(MarketingHandoffReceiptAudit.SourceCoverage.UNPROVEN);
        assertThat(drafts.items()).hasSize(1).noneMatch(MarketingHandoffReceiptAudit.SourceItem::received);
        assertThat(drafts.missingRefs()).containsExactly(drafts.items().get(0).opaqueRef());
        assertThat(json.writeValueAsString(drafts)).doesNotContain(knownDraft,foreignDraft,legacyDraft,HASH);
        var missing=materialSource(incomplete,"PRIVATE_EXTERNAL_UPLOAD");
        assertThat(incomplete.status()).isEqualTo("INCOMPLETE_INVENTORY");
        assertThat(confirmed.coverage()).isEqualTo(MarketingHandoffReceiptAudit.SourceCoverage.EXACT_ITEMS);
        assertThat(confirmed.items()).hasSize(1).allMatch(MarketingHandoffReceiptAudit.SourceItem::received);
        assertThat(confirmed.missingRefs()).isEmpty();
        assertThat(missing.coverage()).isEqualTo(MarketingHandoffReceiptAudit.SourceCoverage.EXACT_ITEMS);
        assertThat(missing.items()).hasSize(1).noneMatch(MarketingHandoffReceiptAudit.SourceItem::received);
        assertThat(missing.missingRefs()).containsExactly(missing.items().get(0).opaqueRef());
        assertThat(materialSource(incomplete,"PRIVATE_DERIVATIVE").coverage()).isEqualTo(MarketingHandoffReceiptAudit.SourceCoverage.PROVEN_EMPTY);
        assertThat(materialSource(incomplete,"LISTING_OPEN_WORK").coverage()).isEqualTo(MarketingHandoffReceiptAudit.SourceCoverage.UNPROVEN);
        assertThat(json.writeValueAsString(incomplete)).doesNotContain(UNUSED_ORIGINAL.toString(),IMPORTED.toString(),HASH);
        assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->signedReceipt(RECEIVER+1,
                com.bkanent.common.authz.MarketingHandoffOperations.ACCEPT_PRIVATE_RECEIPT,8,second,
                binding->receipts.accept(second,binding,AuthzCanonicalHash.credentialDigest(TOKEN))));
        acceptPrivate(receipts,second);
        jdbc.update("UPDATE marketing_handoff_private_receipt SET receiver_id=? WHERE permit_ref=?",RECEIVER+1,second.permit().toString());
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT,()->readPrivateSourceBoard(review,ref));
        jdbc.update("UPDATE marketing_handoff_private_receipt SET receiver_id=? WHERE permit_ref=?",RECEIVER,second.permit().toString());
        var repaired=readPrivateSourceBoard(review,ref);
        assertThat(materialSource(repaired,"PRIVATE_EXTERNAL_UPLOAD").missingRefs()).isEmpty();
        assertThat(repaired.status()).isEqualTo("INCOMPLETE_INVENTORY");
        editUnusedOriginal();
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT,()->readPrivateSourceBoard(review,ref));
        assertThat(count("marketing_handoff_private_receipt")).isEqualTo(2);
        assertThat(count("marketing_draft_image_publication")).isZero();
        assertThat(count("marketing_draft_image_share")).isZero();
        System.out.println("HANDOFF_MATERIAL_BOARD_EMPTY_EXACT_MISSING_SPLIT_DRIFT_OK");
    }

    private MarketingHandoffReceiptAudit.SourceBoard readPrivateSourceBoard(MarketingHandoffRecoveryInventory review,
            MarketingHandoffJointArchive.Ref ref) {
        try (var auditor=signed(97,COMPANY,com.bkanent.common.authz.MarketingHandoffOperations.FINALIZE,8L)) {
            var dept=review.issueDepartmentCase(OWNER,ref);
            return review.inspectReadableCaseSources(OWNER,ref,dept);
        }
    }

    private static MarketingHandoffReceiptAudit.SourceItems materialSource(MarketingHandoffReceiptAudit.SourceBoard board,String source) {
        return board.sources().stream().filter(x->x.source().equals(source)).findFirst().orElseThrow();
    }

    @Test
    void unusedOriginalAloneIsVisibleAndACollidingImportCannotBorrowItsPermit() throws Exception {
        var clock = Clock.systemUTC();
        var end = seedCurrentPrivatePair(clock);
        original(UNUSED_ORIGINAL, OWNER);
        var archive = new MarketingHandoffJointArchive(jdbc, clock);
        var checked = privateCut(archive);
        assertThat(checked.supportedReceiptRefs()).containsExactly("ORIGINAL:" + UNUSED_ORIGINAL);
        var target = privateTarget(checked, "ORIGINAL", UNUSED_ORIGINAL);
        var service = new MarketingHandoffItemReceipt(jdbc, clock);
        var accept = authorizePrivate(service, target, end, "original-alone");
        assertThat(acceptPrivate(service, accept).target()).isEqualTo(target);
        try (var ignored = signedAudit(8)) {
            assertThat(new MarketingHandoffReceiptAudit(jdbc, clock).inspect(OWNER, target.cut()))
                    .isEqualTo(new MarketingHandoffReceiptAudit.Result(1, 0, 0, 0, INCOMPLETE_INVENTORY));
        }
        // 两表可出现同 UUID；即便内容摘要相同，也不能把旧原作签收用于另一类别。
        privateImage(UNUSED_ORIGINAL, OWNER, 1);
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> acceptPrivate(service, accept));
        assertFailure(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE, () -> privateCut(archive));
        assertThat(jdbc.queryForObject("SELECT COUNT(receipt_ref) FROM marketing_handoff_private_receipt", Integer.class)).isOne();
    }

    @Test
    void threeUnusedPrivateKindsUseOneSignedReceiptFlowWithoutImageRights() throws Exception {
        var clock = Clock.systemUTC();
        var end = seedCurrentPrivatePair(clock);
        seedAssets();
        appendOriginal(OWNER, UNUSED_ORIGINAL, new UUID(3, 23));
        for (var image : List.of(ORIGINAL, DERIVED_PARENT)) {
            jdbc.update("""
                    INSERT INTO marketing_draft_image_publication(image_uuid,image_revision,image_hash,owner_user_id)
                    VALUES (?,1,?,?)
                    """, image.toString(), HASH, image.equals(ORIGINAL) ? OWNER : RECEIVER);
        }
        var archive = new MarketingHandoffJointArchive(jdbc, clock);
        var checked = privateCut(archive);
        var cut = privateTarget(checked, "ORIGINAL", UNUSED_ORIGINAL).cut();
        assertThat(checked.supportedReceiptRefs()).containsExactlyInAnyOrder("ORIGINAL:" + UNUSED_ORIGINAL,
                "DERIVATIVE:" + DERIVED, "EXTERNAL_UPLOAD:" + IMPORTED);
        var service = new MarketingHandoffItemReceipt(jdbc, clock);
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () ->
                authorizePrivate(service, privateTarget(checked, "ORIGINAL", ORIGINAL), end, "published-not-private"));
        var imported = privateTarget(checked, "EXTERNAL_UPLOAD", IMPORTED);
        var wrongKind = new MarketingHandoffItemReceipt.Target(cut, 1, 1, RECEIVER, DERIVED, imported.itemDigest());
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> authorizePrivate(service, wrongKind, end, "borrow-hash"));
        var unknownForeign = new MarketingHandoffItemReceipt.Target(cut, 1, 1, RECEIVER, FOREIGN, imported.itemDigest());
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> authorizePrivate(service, unknownForeign, end, "foreign-import"));
        var original = authorizePrivate(service, privateTarget(checked, "ORIGINAL", UNUSED_ORIGINAL), end, "batch-original");
        var derived = authorizePrivate(service, privateTarget(checked, "DERIVATIVE", DERIVED), end, "batch-derived");
        var upload = authorizePrivate(service, imported, end, "batch-import");
        for (var accept : List.of(original, derived, upload)) {
            assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> signedReceipt(43,
                    com.bkanent.common.authz.MarketingHandoffOperations.ACCEPT_PRIVATE_RECEIPT, 8, accept,
                    b -> service.accept(accept, b, AuthzCanonicalHash.credentialDigest(TOKEN))));
            var receipt = acceptPrivate(service, accept);
            assertThat(acceptPrivate(service, accept)).isEqualTo(receipt);
        }
        try (var ignored = signedAudit(8)) {
            assertThat(new MarketingHandoffReceiptAudit(jdbc, clock).inspect(OWNER, cut))
                    .isEqualTo(new MarketingHandoffReceiptAudit.Result(3, 0, 0, 1, INCOMPLETE_INVENTORY));
        }
        try (var ignored = signed(RECEIVER, COMPANY, "marketing.draft.write.own", 8L)) {
            var library = new com.bkanent.marketing.draft.DraftImageLibraryService(jdbc);
            assertThat(library.ownedImageInventory(null, 20).items()).extracting(item -> item.imageUuid())
                    .doesNotContain(UNUSED_ORIGINAL, DERIVED, IMPORTED);
            assertThat(library.importedHead(IMPORTED)).isNull();
            assertThat(new com.bkanent.marketing.draft.RootDerivativeDraftService(jdbc, null).get(DERIVED)).isNull();
        }
        assertThat(count("marketing_draft_image_publication")).isEqualTo(2);
        assertThat(count("marketing_draft_image_share")).isZero();
        assertThat(count("marketing_root_derivative_publication")).isZero();
        assertThat(count("marketing_publication_delivery_attempt")).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(receipt_ref) FROM marketing_handoff_private_receipt", Integer.class))
                .isEqualTo(3);

        if (nativeDb) {
            rejectOriginalWhileAnotherTransactionCommitsItsNewHead(original);
        } else {
            editUnusedOriginal();
            assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> acceptPrivate(service, original));
        }
        var revoke = receiptIntent(MarketingHandoffItemReceipt.Action.REVOKE, derived.permit(), derived.target(), null);
        signedReceipt(ADMIN, com.bkanent.common.authz.MarketingHandoffOperations.AUTHORIZE_PRIVATE_RECEIPT, 8, revoke,
                b -> { service.revoke(revoke, b, AuthzCanonicalHash.credentialDigest(TOKEN)); return null; });
        assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> acceptPrivate(service, derived));
        if (nativeDb) System.out.println("HANDOFF_UNUSED_PRIVATE_KINDS_MYSQL_LEDGER_OK");
    }

    private void editUnusedOriginal() {
        jdbc.update("INSERT INTO marketing_draft_image_edit(image_uuid,image_revision,image_hash) VALUES (?,2,?)",
                UNUSED_ORIGINAL.toString(), NEW_HASH);
    }

    private void rejectOriginalWhileAnotherTransactionCommitsItsNewHead(MarketingHandoffItemReceipt.Intent original)
            throws Exception {
        var db = Objects.requireNonNull(jdbc.getDataSource());
        var reachedLock = new CountDownLatch(1);
        var observing = new JdbcTemplate(db) {
            @Override
            public <T> List<T> queryForList(String sql, Class<T> type, Object... args) {
                if (sql.stripLeading().startsWith("SELECT s.image_uuid FROM marketing_draft_image_success")) {
                    reachedLock.countDown();
                }
                return super.queryForList(sql, type, args);
            }
        };
        var writer = new TransactionTemplate(new DataSourceTransactionManager(db));
        var recheck = Executors.newSingleThreadExecutor();
        try {
            var pending = writer.execute(tx -> {
                jdbc.queryForList("SELECT image_uuid FROM marketing_draft_image_success WHERE image_uuid=? FOR UPDATE",
                        String.class, UNUSED_ORIGINAL.toString());
                editUnusedOriginal();
                // 原作写入未提交时签收人已走到取锁点，提交后只能核对新版，不能返旧回执。
                var attempt = recheck.submit(() -> acceptPrivate(new MarketingHandoffItemReceipt(observing, Clock.systemUTC()),
                        original));
                try {
                    if (!reachedLock.await(10, TimeUnit.SECONDS) || attempt.isDone()) throw new IllegalStateException("签收未等待原作锁");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("等待原作锁被中断", interrupted);
                }
                return attempt;
            });
            var rejected = assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> Objects.requireNonNull(pending).get(15, TimeUnit.SECONDS));
            assertThat(rejected.getCause()).isInstanceOfSatisfying(AuthzException.class,
                    denied -> assertThat(denied.code()).isEqualTo(AuthzErrorCode.CONTEXT_CONFLICT));
        } finally {
            recheck.shutdownNow();
        }
    }

    private Instant seedCurrentPrivatePair(Clock clock) {
        var at = clock.instant().truncatedTo(ChronoUnit.SECONDS);
        var end = at.plusSeconds(240);
        var current = new MarketingHandoffEvidenceLedger(jdbc, clock);
        current.recordCanonical(ASSIGNMENT, 0, ASSIGNED, ADMIN, "isolated-asset-assignment", at.minusSeconds(30), end);
        current.recordCanonical(DUTY, 0, ON_DUTY, ADMIN, "isolated-asset-duty", at.minusSeconds(30), end);
        return at.plusSeconds(180);
    }

    private MarketingHandoffJointArchive.ReviewEvidence privateCut(MarketingHandoffJointArchive archive) {
        try (var ignored = signed(ADMIN, COMPANY, MarketingHandoffStation.ASSIGN, 8L)) {
            return archive.reviewEvidence(OWNER, archive.capture(OWNER).ref());
        }
    }

    private MarketingHandoffItemReceipt.Target privateTarget(MarketingHandoffJointArchive.ReviewEvidence checked,
            String kind, UUID image) {
        var parts = checked.frozen().ref().split(":");
        var cut = new MarketingHandoffJointArchive.Ref(UUID.fromString(parts[0]), Long.parseLong(parts[1]),
                checked.frozen().version());
        var item = checked.frozen().items().stream().filter(row -> row.ref().equals(kind + ":" + image))
                .findFirst().orElseThrow();
        return new MarketingHandoffItemReceipt.Target(cut, 1, 1, RECEIVER, image, item.version());
    }

    private MarketingHandoffItemReceipt.Intent authorizePrivate(MarketingHandoffItemReceipt service,
            MarketingHandoffItemReceipt.Target target, Instant until, String request) throws Exception {
        var permit = UUID.randomUUID();
        var issue = new MarketingHandoffItemReceipt.Intent(MarketingHandoffItemReceipt.Action.AUTHORIZE,
                permit, target, until.getEpochSecond(), null);
        signedReceipt(ADMIN, com.bkanent.common.authz.MarketingHandoffOperations.AUTHORIZE_PRIVATE_RECEIPT, 8, issue,
                b -> { service.authorize(issue, b, AuthzCanonicalHash.credentialDigest(TOKEN)); return null; });
        return receiptIntent(MarketingHandoffItemReceipt.Action.ACCEPT, permit, target, request);
    }

    private MarketingHandoffItemReceipt.Receipt acceptPrivate(MarketingHandoffItemReceipt service,
            MarketingHandoffItemReceipt.Intent accept) throws Exception {
        return signedReceipt(RECEIVER, com.bkanent.common.authz.MarketingHandoffOperations.ACCEPT_PRIVATE_RECEIPT, 8,
                accept, b -> service.accept(accept, b, AuthzCanonicalHash.credentialDigest(TOKEN)));
    }

    private static MarketingHandoffItemReceipt.Intent receiptIntent(MarketingHandoffItemReceipt.Action action,
            UUID permit, MarketingHandoffItemReceipt.Target target, String key) {
        return new MarketingHandoffItemReceipt.Intent(action, permit, target, 0L, key);
    }

    private <T> T signedReceipt(long user, String operation, long department, MarketingHandoffItemReceipt.Intent intent,
            Function<RequestBinding, T> call) {
        var bindingRef = new java.util.concurrent.atomic.AtomicReference<RequestBinding>();
        var path = intent.target().kind() == MarketingHandoffItemReceipt.Kind.PRIVATE_IMAGE
                ? MarketingHandoffItemReceipt.PATH : MarketingHandoffItemReceipt.WORK_PATH;
        try (var ignored = signed(user, COMPANY, operation, department, intent.body(), path, bindingRef::set)) {
            return call.apply(bindingRef.get());
        }
    }

    @Test
    @org.junit.jupiter.api.Timeout(45)
    void authenticatedDirectoryAndCurrentReceiverSignSamePendingTradeItem(
            @org.junit.jupiter.api.io.TempDir Path logs) throws Exception {
        String classpath = System.getenv("HANDOFF_AUTH_TEST_CLASSPATH");
        Assumptions.assumeTrue(classpath != null && !classpath.isBlank(), "需要同版隔离 Auth 验收进程");
        var key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        boolean nativeRpc = "1".equals(System.getenv("BK_HANDOFF_SIGNED_TRADE_LOOPBACK_RPC"));
        if (nativeRpc && java.net.NetworkInterface.networkInterfaces().anyMatch(it -> !"lo".equals(it.getName()))) {
            throw new IllegalStateException("跨进程签收演习只在单独的环回网络中运行");
        }
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", classpath, "com.bkanent.auth.authorization.MarketingHandoffIdentityRehearsal",
                com.bkanent.common.security.ServiceIdentityCrypto.encodePublicKey(key.getPublic()),
                nativeRpc ? "trade-receipt-loopback" : "trade-receipt")
                .redirectError(logs.resolve("auth-directory.log").toFile());
        if (nativeRpc) {
            process.environment().put("DUBBO_IP_TO_BIND", "::1");
            process.environment().put("DUBBO_IP_TO_REGISTRY", "::1");
        }
        var child = process.start();
        try (var bridge = new MarketingHandoffEvidenceLedgerTest.AuthBridge(child, nativeRpc)) {
            var clock = Clock.systemUTC();
            var at = clock.instant().truncatedTo(ChronoUnit.SECONDS);
            var until = at.plusSeconds(210);
            var evidence = new MarketingHandoffEvidenceLedger(jdbc, clock);
            var station = new MarketingHandoffStation(evidence, bridge::check, Map.of(bridge.receiptKeyId, bridge.receiptKey),
                    "marketing-rehearsal", key.getPrivate(), clock);
            var assign = new com.bkanent.common.authz.MarketingHandoffIdentityCommand(
                    com.bkanent.common.authz.MarketingHandoffIdentityCommand.Action.ASSIGN,
                    1, 2, 0, "isolated-signed-designation", at.minusSeconds(30), until);
            var duty = new com.bkanent.common.authz.MarketingHandoffIdentityCommand(
                    com.bkanent.common.authz.MarketingHandoffIdentityCommand.Action.VERIFY_DUTY,
                    0, 2, 0, "isolated-signed-duty", at.minusSeconds(30), until);
            if (nativeRpc) {
                var wrongService = new MarketingHandoffStation(evidence, (command, binding, digest, ingress, proof) -> {
                    var claim = AuthzSignature.sign(new CallerProof("listing-master-service", proof.audience(),
                            proof.operation(), proof.requestId(), proof.requestHash(), proof.nonce(), proof.issuedAtEpochSecond(),
                            proof.expiresAtEpochSecond(), proof.algorithm(), proof.keyId(), null), key.getPrivate());
                    return bridge.check(command, binding, digest, ingress, claim);
                }, Map.of(bridge.receiptKeyId, bridge.receiptKey), "marketing-rehearsal", key.getPrivate(), clock);
                assertFailure(AuthzErrorCode.AUTHENTICATION_FAILED, () -> bridge.register(wrongService, assign));
                assertThat(count("marketing_handoff_evidence")).isZero();
            }
            bridge.register(station, assign);
            assertThat(evidence.findCanonicalPair(100, 1)).isEmpty();
            bridge.register(station, duty);
            assertThat(evidence.findCanonicalPair(100, 1).orElseThrow().subject()).isEqualTo(new Subject(100, 1, 2, 102));

            String draft = "mtd-" + new UUID(0, 901);
            byte[] digest = java.util.HexFormat.of().parseHex(HASH);
            // 合成未结稿有真实受管头、修订与原待审回执；不启动外部房源或发布。
            jdbc.update("""
                    INSERT INTO marketing_trade_draft(draft_id,actor_user_id,source_system,source_id,marketing_use,current_revision)
                    VALUES (?,1,'legacy-local','1','SHOWCASE',1)
                    """, draft);
            seedTradeRevision(draft, 1, 1, digest);
            String review = "mtr-" + new UUID(0, 902);
            jdbc.update("""
                    INSERT INTO marketing_trade_draft_review(review_id,draft_id,revision,actor_user_id,request_id,request_hash,
                        content_digest,source_system,source_id,marketing_use,listing_version,basis_ref,
                        listing_status,source_observed_ms,submitted_ms)
                    VALUES (?,?,1,1,'isolated-signed-review',?,?,'legacy-local','1','SHOWCASE','v1','basis-fixture','ACTIVE',1,1)
                    """, review, draft, digest, digest);
            var archive = new MarketingHandoffJointArchive(jdbc, clock);
            var signerKeys = Map.of("test-handoff-signer", bridge.ingressKey);
            String capturePath = "/internal-synthetic/handoff-cut";
            var proof = directoryProof(bridge, 3, MarketingHandoffStation.ASSIGN, capturePath, new byte[0]);
            MarketingHandoffJointArchive.Ref cut;
            MarketingHandoffIntegrity.Item item;
            try (var ignored = AuthzRequestScope.verifyAndOpen(proof.auth(), proof.binding(), tradeSession(3), AUDIENCE,
                    "POST", capturePath, null, new byte[0], signerKeys, clock.instant())) {
                cut = archive.capture(1).ref();
                var frozen = archive.reviewEvidence(1, cut).frozen();
                assertThat(frozen.items()).extracting(MarketingHandoffIntegrity.Item::ref).containsExactly("TRADE_DRAFT:" + draft);
                item = frozen.items().get(0);
            }
            var entry = new MarketingHandoffTradeReceiptAdmission(jdbc, signerKeys, clock);
            var target = new MarketingHandoffItemReceipt.Target(cut, 1, 1, 2, MarketingHandoffItemReceipt.Kind.TRADE_DRAFT,
                    draft, item.version());
            var authorizer = com.bkanent.common.authz.MarketingHandoffOperations.AUTHORIZE_WORK_RECEIPT;
            var acceptor = com.bkanent.common.authz.MarketingHandoffOperations.ACCEPT_WORK_RECEIPT;
            var issue = new MarketingHandoffItemReceipt.Intent(MarketingHandoffItemReceipt.Action.AUTHORIZE, UUID.randomUUID(),
                    target, until.minusSeconds(30).getEpochSecond(), null);
            assertThat(enterTrade(bridge, entry, 3, authorizer, issue.body())).isEmpty();
            var intent = receiptIntent(MarketingHandoffItemReceipt.Action.ACCEPT, issue.permit(), target, "signed-trade-receipt-one");
            // 目录确认及许可都不能隐式授予接手操作。先拒绝，再用明确赋予的隔离角色和接手人本人凭据。
            assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> enterTrade(bridge, entry, 2, acceptor, intent.body()));
            assertThat(bridge.call(Map.of("op", "grant-trade-receipt")).path("granted").asBoolean()).isTrue();
            var receipt = enterTrade(bridge, entry, 2, acceptor, intent.body()).orElseThrow();
            assertThat(receipt.target()).isEqualTo(target);
            assertThat(enterTrade(bridge, entry, 2, acceptor, intent.body())).contains(receipt);
            assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> enterTrade(bridge, entry, 1, acceptor, intent.body()));
            assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> enterTrade(bridge, entry, 3, acceptor, intent.body()));
            var changedKey = receiptIntent(MarketingHandoffItemReceipt.Action.ACCEPT, issue.permit(), target, "different-receipt");
            assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> enterTrade(bridge, entry, 2, acceptor, changedKey.body()));
            var old = directoryProof(bridge, 2, acceptor, MarketingHandoffItemReceipt.WORK_PATH, intent.body());
            assertThrows(AuthzException.class, () -> entry.receive(changedKey.body(), old.binding(), tradeSession(2), old.auth()));
            assertThrows(AuthzException.class, () -> entry.receive(intent.body(), old.binding(), tradeSession(3), old.auth()));
            String wire = new String(intent.body(), java.nio.charset.StandardCharsets.US_ASCII);
            var nonCanonical = wire.replace("\n102\n1\n", "\n0102\n1\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII);
            assertFailure(AuthzErrorCode.INVALID_ARGUMENT, () -> enterTrade(bridge, entry, 2, acceptor, nonCanonical));

            if (nativeRpc) {
                assertThat(bridge.call(Map.of("op", "revoke-trade-receipt")).path("revoked").asBoolean()).isTrue();
                assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> enterTrade(bridge, entry, 2, acceptor, intent.body()));
                assertThat(bridge.call(Map.of("op", "restore-trade-receipt")).path("granted").asBoolean()).isTrue();
            }
            // 模拟稿主合法更新；此前的原签收永久留档，但不能成为新版的签收或办理凭证。
            seedTradeRevision(draft, 1, 2, java.util.HexFormat.of().parseHex(NEW_HASH));
            jdbc.update("UPDATE marketing_trade_draft SET current_revision=2 WHERE draft_id=? AND actor_user_id=1", draft);
            assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> enterTrade(bridge, entry, 2, acceptor, intent.body()));
            assertThat(jdbc.queryForObject("SELECT receipt_ref FROM marketing_handoff_work_receipt WHERE work_ref=?", String.class,
                    draft)).isEqualTo(receipt.ref().toString());
            assertThat(jdbc.queryForObject("SELECT actor_user_id FROM marketing_trade_draft WHERE draft_id=?", Long.class, draft)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT review_id FROM marketing_trade_draft_review WHERE draft_id=?", String.class, draft)).isEqualTo(review);
            assertThat(count("marketing_publication_delivery_attempt")).isZero();
            assertThat(count("marketing_handoff_private_receipt")).isZero();
            if (nativeRpc) System.out.println("HANDOFF_TRADE_IDENTITY_NATIVE_LOOPBACK_OK");
            System.out.println("HANDOFF_SIGNED_TRADE_DIRECTORY_RECEIPT_OK");
        } finally {
            child.destroyForcibly();
            assertThat(child.waitFor(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    private static String tradeSession(long user) { return "isolated-trade-handoff-session-" + user; }

    private static DirectoryProof directoryProof(MarketingHandoffEvidenceLedgerTest.AuthBridge bridge,
            long user, String operation, String path, byte[] body) throws Exception {
        var record = bridge.call(Map.of("op", "trade-proof", "user", user, "operation", operation, "path", path, "body", body));
        var json = new ObjectMapper();
        return new DirectoryProof(json.treeToValue(record.get("binding"), RequestBinding.class),
                json.treeToValue(record.get("auth"), AuthzResponse.class));
    }

    private static java.util.Optional<MarketingHandoffItemReceipt.Receipt> enterTrade(
            MarketingHandoffEvidenceLedgerTest.AuthBridge bridge, MarketingHandoffTradeReceiptAdmission entry,
            long user, String operation, byte[] body) throws Exception {
        var proof = directoryProof(bridge, user, operation, MarketingHandoffItemReceipt.WORK_PATH, body);
        return entry.receive(body, proof.binding(), tradeSession(user), proof.auth());
    }

    private record DirectoryProof(RequestBinding binding, AuthzResponse auth) { }

    @Test
    void sameReceiverSignsOnlyCurrentOriginalScopeUnsubmittedAndReturnedTradeDrafts() throws Exception {
        var clock = Clock.systemUTC();
        var end = seedCurrentPrivatePair(clock);
        var unsubmitted = "mtd-" + new UUID(0, 701);
        var returned = "mtd-" + new UUID(0, 702);
        var legacy = "mtd-" + new UUID(0, 703);
        var otherStore = "mtd-" + new UUID(0, 704);
        var originalReview = "mtr-" + new UUID(0, 705);
        var returnDecision = "mrc-" + new UUID(0, 706);
        byte[] bytes = java.util.HexFormat.of().parseHex(HASH);
        for (String draft : List.of(unsubmitted, returned, legacy, otherStore)) {
            jdbc.update("""
                    INSERT INTO marketing_trade_draft(draft_id,actor_user_id,source_system,source_id,marketing_use,current_revision)
                    VALUES (?,?,'legacy-local','1','SHOWCASE',1)
                    """, draft, OWNER);
            seedTradeRevision(draft, OWNER, 1, bytes);
            if (!legacy.equals(draft)) jdbc.update("""
                    INSERT INTO marketing_trade_draft_original_scope
                        (draft_id,revision,actor_user_id,company_id,department_id,content_digest)
                    VALUES (?,1,?,?,?,?)
                    """, draft, OWNER, COMPANY, otherStore.equals(draft) ? 9 : 8, bytes);
        }
        jdbc.update("""
                INSERT INTO marketing_trade_draft_review(review_id,draft_id,revision,actor_user_id,request_id,request_hash,
                    content_digest,source_system,source_id,marketing_use,listing_version,basis_ref,
                    listing_status,source_observed_ms,submitted_ms)
                VALUES (?,?,1,?,'isolated-open-receipt-review',?,?,'legacy-local','1','SHOWCASE','v1','basis-fixture','ACTIVE',1,1)
                """, originalReview, returned, OWNER, bytes, bytes);
        jdbc.update("""
                INSERT INTO marketing_trade_draft_decision(decision_id,review_id,actor_user_id,request_id,
                    request_hash,outcome,observed_ms,decided_ms)
                VALUES (?,?,?,'isolated-open-receipt-decision',?,'REQUEST_CHANGES',1,1)
                """, returnDecision, originalReview, OWNER, bytes);
        var archive = new MarketingHandoffJointArchive(jdbc, clock);
        var reviewed = privateCut(archive);
        assertThat(reviewed.supportedReceiptRefs()).containsExactlyInAnyOrder("TRADE_DRAFT:" + unsubmitted,
                "TRADE_DRAFT:" + returned);
        var parts = reviewed.frozen().ref().split(":");
        var cut = new MarketingHandoffJointArchive.Ref(UUID.fromString(parts[0]), 8, reviewed.frozen().version());
        var service = new MarketingHandoffItemReceipt(jdbc, clock);
        var accepted = new ArrayList<MarketingHandoffItemReceipt.Intent>();
        String issueOp = com.bkanent.common.authz.MarketingHandoffOperations.AUTHORIZE_WORK_RECEIPT;
        String acceptOp = com.bkanent.common.authz.MarketingHandoffOperations.ACCEPT_WORK_RECEIPT;
        var key = AuthzCanonicalHash.credentialDigest(TOKEN);
        for (String draft : List.of(unsubmitted, returned, legacy, otherStore)) {
            var item = reviewed.frozen().items().stream().filter(row -> row.ref().equals("TRADE_DRAFT:" + draft))
                    .findFirst().orElseThrow();
            var target = new MarketingHandoffItemReceipt.Target(cut, 1, 1, RECEIVER,
                    MarketingHandoffItemReceipt.Kind.TRADE_DRAFT, draft, item.version());
            var permit = UUID.randomUUID();
            var issue = new MarketingHandoffItemReceipt.Intent(MarketingHandoffItemReceipt.Action.AUTHORIZE,
                    permit, target, end.getEpochSecond(), null);
            Runnable grant = () -> signedReceipt(ADMIN, issueOp, 8, issue,
                    b -> { service.authorize(issue, b, key); return null; });
            if (List.of(legacy, otherStore).contains(draft)) {
                assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, grant::run);
                continue;
            }
            grant.run();
            var accept = receiptIntent(MarketingHandoffItemReceipt.Action.ACCEPT, permit, target, "open-work-" + draft);
            assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> signedReceipt(43, acceptOp, 8,
                    accept, b -> service.accept(accept, b, key)));
            assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> signedReceipt(RECEIVER, acceptOp, 9,
                    accept, b -> service.accept(accept, b, key)));
            var receipt = signedReceipt(RECEIVER, acceptOp, 8, accept, b -> service.accept(accept, b, key));
            var replay = signedReceipt(RECEIVER, acceptOp, 8, accept, b -> service.accept(accept, b, key));
            assertThat(replay).isEqualTo(receipt);
            var differentKey = receiptIntent(MarketingHandoffItemReceipt.Action.ACCEPT, permit, target, "another-open-request");
            assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> signedReceipt(RECEIVER, acceptOp, 8,
                    differentKey, b -> service.accept(differentKey, b, key)));
            accepted.add(accept);
        }
        try (var ignored = signedAudit(8)) {
            assertThat(new MarketingHandoffReceiptAudit(jdbc, clock).inspect(OWNER, cut))
                    .isEqualTo(new MarketingHandoffReceiptAudit.Result(2, 0, 0, 2, INCOMPLETE_INVENTORY));
        }
        assertThat(jdbc.queryForObject("SELECT outcome FROM marketing_trade_draft_decision WHERE decision_id=?",
                String.class, returnDecision)).isEqualTo("REQUEST_CHANGES");
        seedTradeRevision(returned, OWNER, 2, java.util.HexFormat.of().parseHex(NEW_HASH));
        jdbc.update("UPDATE marketing_trade_draft SET current_revision=2 WHERE draft_id=?", returned);
        var obsolete = accepted.get(1);
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> signedReceipt(RECEIVER, acceptOp, 8,
                obsolete, b -> service.accept(obsolete, b, key)));
        assertThat(jdbc.queryForObject("SELECT COUNT(receipt_ref) FROM marketing_handoff_work_receipt", Integer.class)).isEqualTo(2);
        if (nativeDb) System.out.println("HANDOFF_OPEN_TRADE_ORIGINAL_SCOPE_RECEIPTS_MYSQL_OK");
    }

    @Test
    void sameBrokerPersistsPrivateDraftAndOriginalSiteLossReceiptsWithoutClosingOrMovingDeadline() throws Exception {
        var clock = Clock.systemUTC();
        var at = clock.instant().truncatedTo(ChronoUnit.MICROS);
        var current = new MarketingHandoffEvidenceLedger(jdbc, clock);
        var start = at.minusSeconds(45);
        var end = at.plusSeconds(240);
        current.recordCanonical(ASSIGNMENT, 0, ASSIGNED, ADMIN, "isolated-joint-receipt", start, end);
        current.recordCanonical(DUTY, 0, ON_DUTY, ADMIN, "isolated-joint-duty", start, end);
        privateImage(IMPORTED, OWNER, 1);
        seedArchiveDraft();
        var originalReview = "mtr-" + new UUID(0, 443);
        var bytes = java.util.HexFormat.of().parseHex(HASH);
        jdbc.update("""
                INSERT INTO marketing_trade_draft_review(review_id,draft_id,revision,actor_user_id,request_id,request_hash,
                    content_digest,source_system,source_id,marketing_use,listing_version,basis_ref,
                    listing_status,source_observed_ms,submitted_ms)
                VALUES (?,?,1,?,'isolated-receipt-review',?,?,'legacy-local','1','SHOWCASE','v1','basis-fixture','ACTIVE',1,1)
                """, originalReview, archiveDraftId(), OWNER, bytes, bytes);
        long account = 82L;
        jdbc.update("""
                INSERT INTO marketing_campaign_account(id,platform,external_account_ref,permission_code,data_mode,active)
                VALUES (?,'ON_SITE','fixture-receipt-site','fixture-site-permission','REAL',1)
                """, account);
        jdbc.update("""
                INSERT INTO marketing_department_channel(account_id,department_id,external_user_id,endpoint_key,bound_by)
                VALUES (?,8,'fixture-receipt-site','fixture-site-endpoint',?)
                """, account, ADMIN);
        var attempt = new UUID(0, 444).toString();
        var published = at.minus(Duration.ofDays(4));
        var lostAt = at.minus(Duration.ofDays(2));
        var right = seedSiteRight(account, ORIGINAL, 1, published.minusSeconds(30), lostAt);
        seedLossAttempt(attempt, OWNER, account, "ON_SITE", "SUCCEEDED", "fixture-receipt-target", published);
        seedLossUse(attempt, ORIGINAL, 1, right);
        var rights = new PublicationRightsDispositionLedger(jdbc);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
        var loss = tx.execute(x -> rights.trackFromHistory(attempt, ORIGINAL.toString(), at).orElseThrow());
        assertThat(loss.deadline()).isEqualTo(lostAt.plus(Duration.ofDays(3)));

        var archive = new MarketingHandoffJointArchive(jdbc, clock);
        MarketingHandoffJointArchive.Ref cut;
        MarketingHandoffJointArchive.ReviewEvidence evidence;
        try (var ignored = signed(ADMIN, COMPANY, MarketingHandoffStation.ASSIGN, 8L)) {
            cut = archive.capture(OWNER).ref();
            evidence = archive.reviewEvidence(OWNER, cut);
        }
        var items = evidence.frozen().items();
        assertThat(items).extracting(MarketingHandoffIntegrity.Item::ref).containsExactly("EXTERNAL_UPLOAD:" + IMPORTED,
                "TRADE_DRAFT:" + archiveDraftId(), "SITE_LOSS:" + loss.lossId());
        var service = new MarketingHandoffItemReceipt(jdbc, clock);
        var audit = new MarketingHandoffReceiptAudit(jdbc, clock);
        try (var ignored = signedAudit(8)) {
            assertThat(audit.inspect(OWNER, cut)).isEqualTo(new MarketingHandoffReceiptAudit.Result(0, 3, 0, 0,
                    INCOMPLETE_INVENTORY));
        }
        var credentials = AuthzCanonicalHash.credentialDigest(TOKEN);
        var kinds = List.of(MarketingHandoffItemReceipt.Kind.PRIVATE_IMAGE, MarketingHandoffItemReceipt.Kind.TRADE_DRAFT,
                MarketingHandoffItemReceipt.Kind.SITE_LOSS);
        var authorizers = List.of(com.bkanent.common.authz.MarketingHandoffOperations.AUTHORIZE_PRIVATE_RECEIPT,
                com.bkanent.common.authz.MarketingHandoffOperations.AUTHORIZE_WORK_RECEIPT,
                com.bkanent.common.authz.MarketingHandoffOperations.AUTHORIZE_WORK_RECEIPT);
        var receivers = List.of(com.bkanent.common.authz.MarketingHandoffOperations.ACCEPT_PRIVATE_RECEIPT,
                com.bkanent.common.authz.MarketingHandoffOperations.ACCEPT_WORK_RECEIPT,
                com.bkanent.common.authz.MarketingHandoffOperations.ACCEPT_WORK_RECEIPT);
        var subjects = List.of(IMPORTED.toString(), archiveDraftId(), loss.lossId());
        var acceptIntents = new ArrayList<MarketingHandoffItemReceipt.Intent>();
        var accepted = new ArrayList<MarketingHandoffIntegrity.Acceptance>();
        for (int i = 0; i < kinds.size(); i++) {
            var item = items.get(i);
            var target = new MarketingHandoffItemReceipt.Target(cut, 1, 1, RECEIVER, kinds.get(i), subjects.get(i), item.version());
            var issue = new MarketingHandoffItemReceipt.Intent(MarketingHandoffItemReceipt.Action.AUTHORIZE,
                    UUID.randomUUID(), target, end.minusSeconds(30).getEpochSecond(), null);
            signedReceipt(ADMIN, authorizers.get(i), 8, issue, b -> { service.authorize(issue, b, credentials); return null; });
            var receive = receiptIntent(MarketingHandoffItemReceipt.Action.ACCEPT, issue.permit(), target, "joint-receipt-" + i);
            acceptIntents.add(receive);
            String permission = receivers.get(i);
            assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> signedReceipt(43, permission, 8, receive,
                    b -> service.accept(receive, b, credentials)));
            assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> signedReceipt(RECEIVER, permission, 9, receive,
                    b -> service.accept(receive, b, credentials)));
            if (i != 0) assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> signedReceipt(RECEIVER, receivers.get(0), 8,
                    receive, b -> service.accept(receive, b, credentials)));
            var receipt = signedReceipt(RECEIVER, permission, 8, receive, b -> service.accept(receive, b, credentials));
            var replay = signedReceipt(RECEIVER, permission, 8, receive, b -> service.accept(receive, b, credentials));
            assertThat(replay).isEqualTo(receipt);
            accepted.add(new MarketingHandoffIntegrity.Acceptance(receipt.ref().toString(), cut.assignment().toString(), 1,
                    evidence.frozen().ref(), cut.version(), receipt.target().receiver(), item, receipt.receivedAt()));
        }
        var draftPermitAsLoss = receiptIntent(MarketingHandoffItemReceipt.Action.ACCEPT, acceptIntents.get(1).permit(),
                acceptIntents.get(2).target(), "join-swapped-type");
        assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> signedReceipt(RECEIVER, receivers.get(2), 8, draftPermitAsLoss,
                b -> service.accept(draftPermitAsLoss, b, credentials)));
        assertThat(accepted).hasSize(3).allMatch(a -> a.receiver() == RECEIVER);
        try (var ignored = signedAudit(8)) {
            assertThat(audit.inspect(OWNER, cut)).isEqualTo(new MarketingHandoffReceiptAudit.Result(3, 0, 0, 0,
                    INCOMPLETE_INVENTORY));
        }
        try (var ignored = signedAudit(9)) {
            assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> audit.inspect(OWNER, cut));
        }
        try (var ignored = signed(ADMIN, COMPANY, MarketingHandoffStation.ASSIGN, 8L)) {
            assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> audit.inspect(OWNER, cut));
        }
        if (nativeDb && "1".equals(System.getenv("BK_HANDOFF_RECEIPT_AUDIT_COLD_ONLY"))) {
            System.out.println("HANDOFF_RECEIPT_AUDIT_MYSQL_INITIAL_OK");
            return;
        }
        // 已经读到旧回执，再用另一连接切稿头；后续复核必须拒绝旧资料。
        seedTradeRevision(archiveDraftId(), OWNER, 2, java.util.HexFormat.of().parseHex(NEW_HASH));
        var race = assertThrows(java.util.concurrent.ExecutionException.class, () ->
                whileJdbcReadIsPaused("SELECT image_ref AS subject,", delayed -> {
                    try (var ignored = signedAudit(8)) {
                        return new MarketingHandoffReceiptAudit(delayed, clock).inspect(OWNER, cut);
                    }
                }, () -> jdbc.update("UPDATE marketing_trade_draft SET current_revision=2 WHERE draft_id=?", archiveDraftId())));
        assertThat(race.getCause()).isInstanceOfSatisfying(AuthzException.class,
                rejected -> assertThat(rejected.code()).isEqualTo(AuthzErrorCode.CONTEXT_CONFLICT));
        jdbc.update("UPDATE marketing_trade_draft SET current_revision=1 WHERE draft_id=?", archiveDraftId());
        var privatePermit = acceptIntents.get(0);
        var revoke = receiptIntent(MarketingHandoffItemReceipt.Action.REVOKE, privatePermit.permit(), privatePermit.target(), null);
        signedReceipt(ADMIN, authorizers.get(0), 8, revoke, b -> { service.revoke(revoke, b, credentials); return null; });
        try (var ignored = signedAudit(8)) {
            assertThat(audit.inspect(OWNER, cut)).isEqualTo(new MarketingHandoffReceiptAudit.Result(2, 0, 1, 0,
                    INCOMPLETE_INVENTORY));
        }

        try (var ignored = signed(ADMIN, COMPANY, MarketingHandoffStation.ASSIGN, 8L)) {
            var checked = archive.reviewEvidence(OWNER, cut);
            var assign = new MarketingHandoffIntegrity.Assignment(cut.assignment().toString(), 1, OWNER, RECEIVER, start, end);
            var eligibility = new Eligibility(RECEIVER, true, true, checked.rechecked().checkedAt(), end, Set.copyOf(items));
            assertThat(MarketingHandoffIntegrity.review(assign, checked.frozen(), checked.rechecked(), eligibility, accepted,
                    clock.instant())).isEqualTo(INCOMPLETE_INVENTORY);
        }
        // 已经签收仍不等于处理。恢复独立授权时不等处置表写回就拒绝继续签收。
        seedSiteRight(account, ORIGINAL, 1, at.minusSeconds(5), null);
        var siteReceipt = acceptIntents.get(2);
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> signedReceipt(RECEIVER, receivers.get(2), 8, siteReceipt,
                b -> service.accept(siteReceipt, b, credentials)));
        assertThat(rights.find(loss.lossId())).contains(loss);
        var draftReceipt = acceptIntents.get(1);
        jdbc.update("""
                INSERT INTO marketing_trade_draft_decision(decision_id,review_id,actor_user_id,request_id,request_hash,
                    outcome,observed_ms,decided_ms) VALUES (?,?,?,'isolated-later-decision',?,'APPROVE_INTERNAL',1,1)
                """, "mtd-" + new UUID(0, 446), originalReview, OWNER, bytes);
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> signedReceipt(RECEIVER, receivers.get(1), 8, draftReceipt,
                b -> service.accept(draftReceipt, b, credentials)));
        jdbc.update("UPDATE marketing_trade_draft SET current_revision=2 WHERE draft_id=?", archiveDraftId());
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> signedReceipt(RECEIVER, receivers.get(1), 8, draftReceipt,
                b -> service.accept(draftReceipt, b, credentials)));
        assertThat(jdbc.queryForObject("SELECT COUNT(receipt_ref) FROM marketing_handoff_work_receipt", Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(receipt_ref) FROM marketing_handoff_private_receipt", Integer.class)).isOne();
        assertThat(count("marketing_draft_image_share")).isZero();
        assertThat(count("marketing_publication_delivery_attempt")).isOne();
        if (nativeDb) System.out.println("HANDOFF_THREE_KINDS_REAL_LEDGER_OK");
    }

    private AuthzRequestScope.Scope signedAudit(long department) {
        return signed(ADMIN, COMPANY, List.of(MarketingHandoffStation.ASSIGN,
                com.bkanent.common.authz.MarketingHandoffOperations.AUTHORIZE_PRIVATE_RECEIPT,
                com.bkanent.common.authz.MarketingHandoffOperations.AUTHORIZE_WORK_RECEIPT),
                department, new byte[0], "/internal-synthetic/receipt-audit", ignored -> { });
    }

    @Test
    void nativeReceiptAuditColdReadsCurrentAuthoritiesAndOriginalManagedReceipts() {
        Assumptions.assumeTrue(nativeDb && "1".equals(System.getenv("BK_HANDOFF_RECEIPT_AUDIT_COLD_ONLY")));
        var cut = jdbc.queryForObject("""
                SELECT assignment_ref,department_id,cut_version FROM marketing_handoff_joint_cut
                """, (rs, row) -> new MarketingHandoffJointArchive.Ref(UUID.fromString(rs.getString(1)),
                        rs.getLong(2), rs.getLong(3)));
        try (var ignored = signedAudit(8)) {
            assertThat(new MarketingHandoffReceiptAudit(jdbc, Clock.systemUTC()).inspect(OWNER, cut))
                    .isEqualTo(new MarketingHandoffReceiptAudit.Result(3, 0, 0, 0, INCOMPLETE_INVENTORY));
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(receipt_ref) FROM marketing_handoff_work_receipt", Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(receipt_ref) FROM marketing_handoff_private_receipt", Integer.class)).isOne();
        System.out.println("HANDOFF_RECEIPT_AUDIT_MYSQL_COLD_OK");
    }

    @Test
    void partialBusinessEvidenceNeedsTheSameExactArchiveTwoDomainGrantsAndNewLiveChallenges() throws Exception {
        var clock=Clock.systemUTC();
        var now=clock.instant();
        var ledger=new MarketingHandoffEvidenceLedger(jdbc,clock);
        ledger.recordCanonical(ASSIGNMENT,0,new MarketingHandoffEvidenceLedger.Subject(100,1,6,406),3,
                "case-partial-assign",now.minusSeconds(5),now.plusSeconds(90));
        ledger.recordCanonical(DUTY,0,new MarketingHandoffEvidenceLedger.Subject(100,0,6,406),3,
                "case-partial-duty",now.minusSeconds(5),now.plusSeconds(90));
        var journal=new MarketingHandoffJointArchive(jdbc,clock);
        MarketingHandoffJointArchive.Ref ref;
        try (var signed=signed(3,100,MarketingHandoffStation.ASSIGN,105L)) { ref=journal.capture(1).ref(); }
        var k=java.security.KeyPairGenerator.getInstance("Ed25519");
        var market=k.generateKeyPair();
        var auth=k.generateKeyPair();
        var listing=k.generateKeyPair();
        var customer=k.generateKeyPair();
        var e=new MarketingHandoffRecoveryInventory(jdbc,new com.fasterxml.jackson.databind.ObjectMapper(),clock,
                "m",market.getPublic(),market.getPrivate(),"unused",k.generateKeyPair().getPublic());
        var trust=new MarketingHandoffRecoveryInventory.BusinessTrust("a",auth.getPublic(),"l",listing.getPublic(),"c",customer.getPublic());
        try (var signed=signed(2,100,com.bkanent.common.authz.MarketingHandoffOperations.FINALIZE,105L)) {
            var dept=e.issueDepartmentCase(1,ref);
            long at=clock.instant().getEpochSecond();
            var frozen=new com.bkanent.common.authz.HandoffFinalizeCaseEvidence.FrozenStore(101,501,7,14,"2026-12-15");
            var observed=new com.bkanent.common.authz.HandoffFinalizeCaseEvidence.Store(101,501,7,14,"2026-12-15","1".repeat(64));
            var id=java.util.UUID.randomUUID();
            var a=com.bkanent.common.authz.HandoffFinalizeCaseEvidence.issueReadPermit(dept,frozen,id,1,6,at,at+5,"a",auth.getPrivate());
            var b=com.bkanent.common.authz.HandoffFinalizeCaseEvidence.issueCustomerReadPermit(dept,frozen,id,1,6,at,at+5,"a",auth.getPrivate());
            var l=com.bkanent.common.authz.HandoffFinalizeCaseEvidence.issueListing(dept,observed,"l",listing.getPrivate());
            var c=com.bkanent.common.authz.HandoffFinalizeCaseEvidence.issueCustomerInquiryProof(b,"2".repeat(64),"c",customer.getPrivate());
            java.util.concurrent.atomic.AtomicInteger calls=new java.util.concurrent.atomic.AtomicInteger();
            MarketingHandoffRecoveryInventory.BusinessGrantCheck live=(la,lm,ca,cm)->{
                calls.incrementAndGet();
                assertThat(la).isNotEqualTo(ca);
                var tick=clock.instant();
                com.bkanent.common.authz.HandoffFinalizeCaseEvidence.verifyLiveMarketing(a,la,lm,tick,"m",market.getPublic());
                com.bkanent.common.authz.HandoffFinalizeCaseEvidence.verifyCustomerLiveMarketing(b,ca,cm,tick,"m",market.getPublic());
                return new MarketingHandoffRecoveryInventory.BusinessLive(
                        com.bkanent.common.authz.HandoffFinalizeCaseEvidence.attestAuthCurrent(a,la,tick,"a",auth.getPrivate()),
                        com.bkanent.common.authz.HandoffFinalizeCaseEvidence.attestCustomerAuthCurrent(b,ca,tick,"a",auth.getPrivate()));
            };
            var verified=e.inspectBusinessEvidence(1,ref,dept,a,l,b,c,trust,live);
            assertThat(verified.coverage()).isEqualTo("PARTIAL_LISTING_THREE_AND_CUSTOMER_INQUIRY");
            assertThat(verified.digest()).matches("[a-f0-9]{64}");
            var another=com.bkanent.common.authz.HandoffFinalizeCaseEvidence.issueCustomerReadPermit(dept,frozen,java.util.UUID.randomUUID(),
                    1,6,at,at+5,"a",auth.getPrivate());
            var wrongGrant=com.bkanent.common.authz.HandoffFinalizeCaseEvidence.issueCustomerInquiryProof(another,"2".repeat(64),"c",customer.getPrivate());
            assertFailure(AuthzErrorCode.CONTEXT_CONFLICT,()->e.inspectBusinessEvidence(1,ref,dept,a,l,another,wrongGrant,trust,live));
            assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->e.inspectBusinessEvidence(1,ref,e.issueDepartmentCase(1,ref),a,l,b,c,trust,live));
            assertThat(calls).hasValue(1);
            assertFailure(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,()->e.inspectBusinessEvidence(1,ref,dept,a,l,b,c,trust,
                    (x,m,y,n)->null));
            assertFailure(AuthzErrorCode.CONTEXT_CONFLICT,()->e.inspectBusinessEvidence(1,ref,dept,a,l,b,c,trust,(x,m,y,n)->{
                var proofs=live.confirm(x,m,y,n);
                ledger.recordCanonical(ASSIGNMENT,dept.scope().assignmentVersion(),new MarketingHandoffEvidenceLedger.Subject(100,1,6,406),3,
                        "case-partial-reallocated",now.minusSeconds(2),now.plusSeconds(100));
                return proofs;
            }));
        }
    }

    @Test
    void diagnosticNeverMergesIndependentCutsOrClearsAgentAndClosureBlockers() throws Exception {
        // 本例验证清单与授权边界，不让构建机负载把五秒内的独立断言变成过期断言。
        var clock=Clock.fixed(Instant.now(),ZoneOffset.UTC);
        var now=clock.instant();
        var history=new MarketingHandoffEvidenceLedger(jdbc,clock);
        history.recordCanonical(ASSIGNMENT,0,ASSIGNED,ADMIN,"diagnostic-assign",now.minusSeconds(4),now.plusSeconds(90));
        history.recordCanonical(DUTY,0,ON_DUTY,ADMIN,"diagnostic-duty",now.minusSeconds(4),now.plusSeconds(90));
        var archive=new MarketingHandoffJointArchive(jdbc,clock);
        MarketingHandoffJointArchive.Ref cut;
        try (var scope=signed(ADMIN,COMPANY,MarketingHandoffStation.ASSIGN,8L)) { cut=archive.capture(OWNER).ref(); }
        var fixture=KeyPairGenerator.getInstance("Ed25519");
        var market=fixture.generateKeyPair();
        var auth=fixture.generateKeyPair();
        var listing=fixture.generateKeyPair();
        var customer=fixture.generateKeyPair();
        var agent=fixture.generateKeyPair();
        var source=new MarketingHandoffRecoveryInventory(jdbc,new com.fasterxml.jackson.databind.ObjectMapper(),clock,
                "m",market.getPublic(),market.getPrivate(),"agent",agent.getPublic());
        var trust=new MarketingHandoffRecoveryInventory.BusinessTrust("a",auth.getPublic(),"l",listing.getPublic(),"c",customer.getPublic());
        try (var ignored=signed(97,COMPANY,com.bkanent.common.authz.MarketingHandoffOperations.FINALIZE,8L)) {
            var dept=source.issueDepartmentCase(OWNER,cut);
            var bare=source.diagnoseCaseDomains(OWNER,cut,dept,null,null,null,null);
            assertThat(bare.status()).isEqualTo("INCOMPLETE_INVENTORY");
            assertThat(bare.domains().values()).containsOnly(MarketingHandoffRecoveryInventory.DomainState.UNPROVEN);
            assertThat(bare.blockers()).contains(MarketingHandoffRecoveryInventory.CaseBlocker.LISTING_BASE_UNPROVEN,
                    MarketingHandoffRecoveryInventory.CaseBlocker.AGENT_SCAN_UNPROVEN);
            long at=clock.instant().getEpochSecond();
            UUID grant=UUID.randomUUID();
            var location=new com.bkanent.common.authz.HandoffFinalizeCaseEvidence.FrozenStore(101,501,7,14,"2026-12-15");
            var old=com.bkanent.common.authz.HandoffFinalizeCaseEvidence.issueReadPermit(dept,location,grant,1,6,at,at+5,"a",auth.getPrivate());
            var extra=com.bkanent.common.authz.HandoffFinalizeCaseEvidence.issueListingAdditionalReadPermit(dept,location,grant,1,6,at,at+5,"a",auth.getPrivate());
            var buyers=com.bkanent.common.authz.HandoffFinalizeCaseEvidence.issueCustomerReadPermit(dept,location,grant,1,6,at,at+5,"a",auth.getPrivate());
            var proof=com.bkanent.common.authz.HandoffFinalizeCaseEvidence.issueListing(dept,
                    new com.bkanent.common.authz.HandoffFinalizeCaseEvidence.Store(101,501,7,14,"2026-12-15","1".repeat(64)),"l",listing.getPrivate());
            var addition=com.bkanent.common.authz.HandoffFinalizeCaseEvidence.issueListingAdditionalProof(extra,
                    "2".repeat(64),"3".repeat(64),"l",listing.getPrivate());
            var inquiry=com.bkanent.common.authz.HandoffFinalizeCaseEvidence.issueCustomerInquiryProof(buyers,"4".repeat(64),"c",customer.getPrivate());
            var sameCut=com.bkanent.common.authz.HandoffFinalizeCaseEvidence.issueListingFiveReadPermit(dept,location,grant,1,6,
                    at,at+5,"a",auth.getPrivate());
            var five=com.bkanent.common.authz.HandoffFinalizeCaseEvidence.issueListingFiveProof(sameCut,"5".repeat(64),"l",listing.getPrivate());
            var inputs=new MarketingHandoffRecoveryInventory.CaseDomainInputs(new MarketingHandoffRecoveryInventory.DiagnosticListing(old,proof),
                    new MarketingHandoffRecoveryInventory.DiagnosticAdditional(extra,addition),new MarketingHandoffRecoveryInventory.DiagnosticCustomer(buyers,inquiry));
            var nonce=new java.util.HashSet<UUID>();
            MarketingHandoffRecoveryInventory.DomainGrantCheck live=(domain,challenge,mark)->{
                assertThat(nonce.add(challenge)).isTrue();
                var tick=clock.instant();
                return switch (domain) {
                    case LISTING_BASE_THREE -> {
                        com.bkanent.common.authz.HandoffFinalizeCaseEvidence.verifyLiveMarketing(old,challenge,mark,tick,"m",market.getPublic());
                        yield com.bkanent.common.authz.HandoffFinalizeCaseEvidence.attestAuthCurrent(old,challenge,tick,"a",auth.getPrivate());
                    }
                    case LISTING_ADDITIONAL_TWO -> {
                        com.bkanent.common.authz.HandoffFinalizeCaseEvidence.verifyListingAdditionalLiveMarketing(extra,challenge,mark,tick,"m",market.getPublic());
                        yield com.bkanent.common.authz.HandoffFinalizeCaseEvidence.attestListingAdditionalAuthCurrent(extra,challenge,tick,"a",auth.getPrivate());
                    }
                    case CUSTOMER_OPEN_INQUIRY -> {
                        com.bkanent.common.authz.HandoffFinalizeCaseEvidence.verifyCustomerLiveMarketing(buyers,challenge,mark,tick,"m",market.getPublic());
                        yield com.bkanent.common.authz.HandoffFinalizeCaseEvidence.attestCustomerAuthCurrent(buyers,challenge,tick,"a",auth.getPrivate());
                    }
                    case LISTING_FIVE_COMMON_CUT -> {
                        com.bkanent.common.authz.HandoffFinalizeCaseEvidence.verifyListingFiveLiveMarketing(sameCut,challenge,mark,tick,"m",market.getPublic());
                        yield com.bkanent.common.authz.HandoffFinalizeCaseEvidence.attestListingFiveAuthCurrent(sameCut,challenge,tick,"a",auth.getPrivate());
                    }
                    case AGENT_BLOCKER_SCAN -> throw new AssertionError("Agent 不得沿用业务读票");
                };
            };
            var result=source.diagnoseCaseDomains(OWNER,cut,dept,inputs,trust,live,request->
                    com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.blockerResponse(request,false,clock.instant(),"agent",agent.getPrivate()));
            assertThat(nonce).hasSize(3);
            assertThat(result.domains()).containsEntry(MarketingHandoffRecoveryInventory.CaseDomain.LISTING_BASE_THREE,MarketingHandoffRecoveryInventory.DomainState.VERIFIED_PARTIAL)
                    .containsEntry(MarketingHandoffRecoveryInventory.CaseDomain.LISTING_ADDITIONAL_TWO,MarketingHandoffRecoveryInventory.DomainState.VERIFIED_PARTIAL)
                    .containsEntry(MarketingHandoffRecoveryInventory.CaseDomain.CUSTOMER_OPEN_INQUIRY,MarketingHandoffRecoveryInventory.DomainState.VERIFIED_PARTIAL)
                    .containsEntry(MarketingHandoffRecoveryInventory.CaseDomain.AGENT_BLOCKER_SCAN,MarketingHandoffRecoveryInventory.DomainState.NO_BLOCKER_IN_CHECKED_SLICE);
            assertThat(result.status()).isEqualTo("INCOMPLETE_INVENTORY");
            assertThat(result.blockers()).containsExactly(MarketingHandoffRecoveryInventory.CaseBlocker.LISTING_COMMON_SNAPSHOT_UNPROVEN,
                    MarketingHandoffRecoveryInventory.CaseBlocker.ALL_OPEN_WORK_SOURCES_UNPROVEN,
                    MarketingHandoffRecoveryInventory.CaseBlocker.COMPLETE_ITEMIZED_RECEIPTS_UNPROVEN,
                    MarketingHandoffRecoveryInventory.CaseBlocker.FORMAL_SUCCESSION_UNVERIFIED);
            var withFive=new MarketingHandoffRecoveryInventory.CaseDomainInputs(inputs.listing(),inputs.additional(),
                    inputs.customer(),new MarketingHandoffRecoveryInventory.DiagnosticFive(sameCut,five));
            var accepted=source.diagnoseCaseDomains(OWNER,cut,dept,withFive,trust,live,request->
                    com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.blockerResponse(request,false,
                            clock.instant(),"agent",agent.getPrivate()));
            assertThat(accepted.status()).isEqualTo("INCOMPLETE_INVENTORY");
            assertThat(accepted.domains()).containsEntry(MarketingHandoffRecoveryInventory.CaseDomain.LISTING_FIVE_COMMON_CUT,
                    MarketingHandoffRecoveryInventory.DomainState.VERIFIED_PARTIAL);
            assertThat(accepted.blockers()).containsExactlyElementsOf(result.blockers().stream()
                    .filter(b->b!=MarketingHandoffRecoveryInventory.CaseBlocker.LISTING_COMMON_SNAPSHOT_UNPROVEN).toList());
            var copiedPermit=com.bkanent.common.authz.HandoffFinalizeCaseEvidence.issueListingFiveReadPermit(dept,location,grant,1,6,
                    at,at+5,"a",auth.getPrivate());
            var copied=new MarketingHandoffRecoveryInventory.CaseDomainInputs(null,null,null,
                    new MarketingHandoffRecoveryInventory.DiagnosticFive(copiedPermit,five));
            assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->source.diagnoseCaseDomains(OWNER,cut,dept,copied,trust,live,null));
            var tampered=new com.bkanent.common.authz.HandoffFinalizeCaseEvidence.ListingFiveProof(five.permitHash(),"0".repeat(64),
                    five.keyId(),five.signature());
            assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->source.diagnoseCaseDomains(OWNER,cut,dept,
                    new MarketingHandoffRecoveryInventory.CaseDomainInputs(null,null,null,
                            new MarketingHandoffRecoveryInventory.DiagnosticFive(sameCut,tampered)),trust,live,null));
            assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->source.diagnoseCaseDomains(OWNER,cut,source.issueDepartmentCase(OWNER,cut),
                    withFive,trust,live,null));
            assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->source.diagnoseCaseDomains(OWNER,cut,dept,withFive,trust,
                    (domain,challenge,mark)->{
                        if (domain==MarketingHandoffRecoveryInventory.CaseDomain.LISTING_FIVE_COMMON_CUT) {
                            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
                        }
                        return live.confirm(domain,challenge,mark);
                    },null));
            var invalid=new MarketingHandoffRecoveryInventory.CaseDomainInputs(null,
                    new MarketingHandoffRecoveryInventory.DiagnosticAdditional(old,addition),null);
            assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->source.diagnoseCaseDomains(OWNER,cut,dept,invalid,trust,live,null));
            var blocked=source.diagnoseCaseDomains(OWNER,cut,dept,null,null,null,request->
                    com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.blockerResponse(request,true,clock.instant(),"agent",agent.getPrivate()));
            assertThat(blocked.blockers()).contains(MarketingHandoffRecoveryInventory.CaseBlocker.AGENT_CURRENT_BLOCKER);
            assertThat(count("marketing_handoff_work_receipt")).isZero();
        }
    }

    @Test
    void listingPendingSigningReceiptIsTypedFreshAndOwnOnly() throws Exception {
        var captureClock=Clock.systemUTC();
        var now=captureClock.instant();
        var ledger=new MarketingHandoffEvidenceLedger(jdbc,captureClock);
        ledger.recordCanonical(ASSIGNMENT,0,ASSIGNED,ADMIN,"listing-receipt-assign",now.minusSeconds(3),now.plusSeconds(120));
        ledger.recordCanonical(DUTY,0,ON_DUTY,ADMIN,"listing-receipt-duty",now.minusSeconds(3),now.plusSeconds(120));
        var archive=new MarketingHandoffJointArchive(jdbc,captureClock);
        MarketingHandoffJointArchive.Ref ref;
        try (var scope=signed(ADMIN,COMPANY,MarketingHandoffStation.ASSIGN,8L)) { ref=archive.capture(OWNER).ref(); }
        var cut=jdbc.queryForObject("SELECT item_hash FROM marketing_handoff_joint_cut",String.class);
        var clock=Clock.fixed(Instant.now(),java.time.ZoneOffset.UTC);
        var generator=KeyPairGenerator.getInstance("Ed25519");
        var market=generator.generateKeyPair();
        var auth=generator.generateKeyPair();
        var listing=generator.generateKeyPair();
        var inventory=new MarketingHandoffRecoveryInventory(jdbc,new com.fasterxml.jackson.databind.ObjectMapper(),clock,
                "m",market.getPublic(),market.getPrivate(),"unused",generator.generateKeyPair().getPublic());
        var receipts=new MarketingHandoffSupplementalReceipt(jdbc,clock);
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        var withdrawn=new java.util.concurrent.atomic.AtomicBoolean();
        var replayedSource=new java.util.concurrent.atomic.AtomicBoolean();
        MarketingHandoffSupplementalReceipt.Reviewer reviewer=attempt->{
            var roles=List.of(com.bkanent.common.authz.MarketingHandoffOperations.FINALIZE,AUTHORIZE_WORK_RECEIPT);
            try (var scope=signed(97,COMPANY,roles,8L,new byte[0],"/internal-synthetic/listing-receipt-review",b->{})) {
                var dept=withFreshListingFinalize(() -> inventory.issueDepartmentCase(OWNER,ref));
                long at=clock.instant().getEpochSecond();
                var store=new com.bkanent.common.authz.HandoffFinalizeCaseEvidence.FrozenStore(101,501,7,14,"2026-12-15");
                var permit=com.bkanent.common.authz.HandoffFinalizeCaseEvidence.issueListingFiveReadPermit(dept,store,UUID.randomUUID(),
                        1,6,at,at+5,"a",auth.getPrivate());
                var five=com.bkanent.common.authz.HandoffFinalizeCaseEvidence.issueListingFiveProof(permit,"1".repeat(64),
                        "l",listing.getPrivate());
                var selection=new com.bkanent.common.authz.HandoffFinalizeCaseEvidence.ListingPendingSigningItemSelection(
                        "pending-test",991,"hold-test",1,5,"2".repeat(64),"2026-12-15",five.sameSnapshotDigest());
                var original=withFreshListingFinalize(() -> inventory.selectPendingSigningEvidence(OWNER,ref,dept,permit,five,selection,
                        "a",auth.getPublic(),"l",listing.getPublic()));
                var opaque=com.bkanent.common.authz.HandoffFinalizeCaseEvidence.listingPendingSigningOpaqueRef(
                        dept,selection.signingId(),"l",listing.getPrivate());
                var proof=com.bkanent.common.authz.HandoffFinalizeCaseEvidence.issueListingPendingSigningItemProof(
                        original,opaque,selection.versionDigest(),"l",listing.getPrivate());
                return inventory.authorizeListingPendingSupplementReceipt(OWNER,ref,dept,permit,five,original,proof,
                        "a",auth.getPublic(),"l",listing.getPublic(),fresh->{
                            calls.incrementAndGet();
                            assertThat(fresh.requestNonce()).isNotEqualTo(original.requestNonce());
                            com.bkanent.common.authz.HandoffFinalizeCaseEvidence.verifyListingPendingSigningItemRequest(
                                    permit,fresh,"m",market.getPublic());
                            return replayedSource.get()?proof:com.bkanent.common.authz.HandoffFinalizeCaseEvidence.issueListingPendingSigningItemProof(
                                    fresh,opaque,selection.versionDigest(),"l",listing.getPrivate());
                        },(challenge,mark)->{
                            if (withdrawn.get()) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
                            var tick=clock.instant();
                            com.bkanent.common.authz.HandoffFinalizeCaseEvidence.verifyListingFiveLiveMarketing(
                                    permit,challenge,mark,tick,"m",market.getPublic());
                            return com.bkanent.common.authz.HandoffFinalizeCaseEvidence.attestListingFiveAuthCurrent(
                                    permit,challenge,tick,"a",auth.getPrivate());
                        },attempt);
            }
        };
        var opaque=reviewer.recheck(UUID.randomUUID());
        var intent=new MarketingHandoffSupplementalReceipt.Intent(opaque.version,opaque.item.opaqueRef(),
                opaque.item.versionDigest(),"listing-accepted-one");
        var changed=new MarketingHandoffSupplementalReceipt.Intent(opaque.version,opaque.item.opaqueRef(),
                "8".repeat(64),"listing-accepted-one");
        var binding=new java.util.concurrent.atomic.AtomicReference<RequestBinding>();
        try (var scope=signed(RECEIVER,COMPANY,ACCEPT_WORK_RECEIPT,8L,intent.body(),MarketingHandoffSupplementalReceipt.PATH,binding::set)) {
            assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->receipts.acceptListingPending(intent,binding.get(),
                    AuthzCanonicalHash.credentialDigest(TOKEN),reviewer));
            assertFailure(AuthzErrorCode.CONTEXT_CONFLICT,()->receipts.accept(intent,binding.get(),
                    AuthzCanonicalHash.credentialDigest(TOKEN),reviewer));
        }
        assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->acceptListingSupplement(receipts,intent,RECEIVER,MarketingHandoffStation.ASSIGN,reviewer));
        assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->acceptListingSupplement(receipts,intent,RECEIVER+1,ACCEPT_WORK_RECEIPT,reviewer));
        assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->acceptListingSupplement(receipts,intent,RECEIVER,ACCEPT_WORK_RECEIPT,c->opaque));
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT,()->acceptListingSupplement(receipts,changed,RECEIVER,ACCEPT_WORK_RECEIPT,reviewer));
        replayedSource.set(true);
        assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->acceptListingSupplement(receipts,intent,RECEIVER,ACCEPT_WORK_RECEIPT,reviewer));
        replayedSource.set(false);
        assertThat(count("marketing_handoff_listing_supplement_receipt")).isZero();
        var first=acceptListingSupplement(receipts,intent,RECEIVER,ACCEPT_WORK_RECEIPT,reviewer);
        assertThat(acceptListingSupplement(receipts,intent,RECEIVER,ACCEPT_WORK_RECEIPT,reviewer)).isEqualTo(first);
        assertThat(jdbc.queryForObject("SELECT item_kind FROM marketing_handoff_listing_supplement_receipt",String.class))
                .isEqualTo(MarketingHandoffSupplementalReceipt.LISTING_PENDING_KIND);
        {
            var dept=withFreshListingFinalize(() -> inventory.issueDepartmentCase(OWNER,ref));
            long at=clock.instant().getEpochSecond();
            var store=new com.bkanent.common.authz.HandoffFinalizeCaseEvidence.FrozenStore(101,501,7,14,"2026-12-15");
            var permit=com.bkanent.common.authz.HandoffFinalizeCaseEvidence.issueListingFiveReadPermit(dept,store,UUID.randomUUID(),
                    1,6,at,at+5,"a",auth.getPrivate());
            var five=com.bkanent.common.authz.HandoffFinalizeCaseEvidence.issueListingFiveProof(permit,"1".repeat(64),"l",listing.getPrivate());
            var selected=withFreshListingFinalize(() -> inventory.selectPendingSigningEvidence(OWNER,ref,dept,permit,five,
                    new com.bkanent.common.authz.HandoffFinalizeCaseEvidence.ListingPendingSigningItemSelection(
                            "pending-test",991,"hold-test",1,5,"2".repeat(64),"2026-12-15","1".repeat(64)),
                    "a",auth.getPublic(),"l",listing.getPublic()));
            var proof=com.bkanent.common.authz.HandoffFinalizeCaseEvidence.issueListingPendingSigningItemProof(
                    selected,intent.itemRef(),intent.itemVersion(),"l",listing.getPrivate());
            var count=new java.util.concurrent.atomic.AtomicInteger();
            MarketingHandoffRecoveryInventory.ListingPendingItemReader current=request->{
                assertThat(request.requestNonce()).isNotEqualTo(selected.requestNonce());
                return com.bkanent.common.authz.HandoffFinalizeCaseEvidence.issueListingPendingSigningItemProof(
                        request,intent.itemRef(),intent.itemVersion(),"l",listing.getPrivate());
            };
            MarketingHandoffRecoveryInventory.SupplementalGrantCheck live=(challenge,mark)->{
                count.incrementAndGet();
                var tick=clock.instant();
                com.bkanent.common.authz.HandoffFinalizeCaseEvidence.verifyListingFiveLiveMarketing(permit,challenge,mark,tick,"m",market.getPublic());
                return com.bkanent.common.authz.HandoffFinalizeCaseEvidence.attestListingFiveAuthCurrent(permit,challenge,tick,"a",auth.getPrivate());
            };
            var board=withFreshListingFinalize(() -> inventory.inspectReadableCaseSourcesWithListingPending(OWNER,ref,dept,permit,five,selected,proof,
                    "a",auth.getPublic(),"l",listing.getPublic(),current,live));
            var sign=materialSource(board,"LISTING_PENDING_SIGNING");
            assertThat(sign.items()).containsExactly(new MarketingHandoffReceiptAudit.SourceItem(intent.itemRef(),intent.itemVersion(),true));
            assertThat(sign.missingRefs()).isEmpty();
            assertThat(sign.coverage()).isEqualTo(MarketingHandoffReceiptAudit.SourceCoverage.UNPROVEN);
            assertThat(materialSource(board,"LISTING_OPEN_WORK").coverage()).isEqualTo(MarketingHandoffReceiptAudit.SourceCoverage.UNPROVEN);
            assertThat(board.status()).isEqualTo("INCOMPLETE_INVENTORY");
            assertThat(count).hasValue(2);
            jdbc.update("UPDATE marketing_handoff_listing_supplement_receipt SET receiver_id=?",RECEIVER+2);
            var missing=withFreshListingFinalize(() -> inventory.inspectReadableCaseSourcesWithListingPending(OWNER,ref,dept,permit,five,selected,proof,
                    "a",auth.getPublic(),"l",listing.getPublic(),current,live));
            assertThat(materialSource(missing,"LISTING_PENDING_SIGNING").missingRefs()).containsExactly(intent.itemRef());
            jdbc.update("UPDATE marketing_handoff_listing_supplement_receipt SET receiver_id=?,item_version=?",RECEIVER,"8".repeat(64));
            assertThat(withFreshListingFinalize(() -> inventory.reviewListingPendingSupplementReceipt(OWNER,ref,dept,permit,five,selected,proof,
                    "a",auth.getPublic(),"l",listing.getPublic(),current,live)).receiptState()).isEqualTo("NOT_RECEIVED");
            jdbc.update("UPDATE marketing_handoff_listing_supplement_receipt SET item_version=?",intent.itemVersion());
            assertFailure(AuthzErrorCode.CONTEXT_CONFLICT,()->withFreshListingFinalize(() -> inventory.reviewListingPendingSupplementReceipt(OWNER,ref,dept,permit,
                    five,selected,proof,"a",auth.getPublic(),"l",listing.getPublic(),request->{
                        throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
                    },live)));
            assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->withFreshListingFinalize(() -> inventory.reviewListingPendingSupplementReceipt(OWNER,ref,dept,permit,
                    five,selected,proof,"a",auth.getPublic(),"l",listing.getPublic(),request->proof,live)));
            int allowed=count.get();
            assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->withFreshListingFinalize(() -> inventory.reviewListingPendingSupplementReceipt(OWNER,ref,dept,permit,
                    five,selected,proof,"a",auth.getPublic(),"l",listing.getPublic(),current,(challenge,mark)->{
                        if (count.get()>allowed) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
                        return live.confirm(challenge,mark);
                    })));
            var unsubmitted=new com.bkanent.common.authz.ListingDraftItemsEvidence.Item("d".repeat(64),"e".repeat(64));
            var drafts=com.bkanent.common.authz.ListingDraftItemsEvidence.request(permit,five.sameSnapshotDigest(),"m",market.getPrivate());
            var summary=com.bkanent.common.authz.ListingDraftItemsEvidence.proof(drafts,List.of(unsubmitted),"l",listing.getPrivate());
            MarketingHandoffRecoveryInventory.DraftItemsReader draftsCurrent=fresh->{
                assertThat(fresh.nonce()).isNotEqualTo(drafts.nonce());
                return com.bkanent.common.authz.ListingDraftItemsEvidence.proof(fresh,List.of(unsubmitted),"l",listing.getPrivate());
            };
            var draftInput=new MarketingHandoffRecoveryInventory.ListingDraftBoardInput(permit,five,drafts,summary,
                    unsubmitted.opaqueRef(),"l",listing.getPublic(),draftsCurrent,live);
            var pendingInput=new MarketingHandoffRecoveryInventory.ListingBoardInput(permit,five,selected,proof,"l",listing.getPublic(),current,live);
            var missingDraft=withFreshListingFinalize(() -> inventory.inspectUnifiedCaseSourceBoard(OWNER,ref,dept,"a",auth.getPublic(),pendingInput,null,null,draftInput));
            String kind=com.bkanent.common.authz.ListingDraftItemsEvidence.KIND;
            assertThat(materialSource(missingDraft,kind).missingRefs()).containsExactly(unsubmitted.opaqueRef());
            assertThat(materialSource(missingDraft,"LISTING_PENDING_SIGNING").missingRefs()).isEmpty();
            var target=new MarketingHandoffRecoveryInventory.SupplementalItem(kind,unsubmitted.opaqueRef(),unsubmitted.versionDigest());
            var version=MarketingHandoffRecoveryInventory.listingDraftSupplementVersion(dept.scope(),target);
            jdbc.update("""
                    INSERT INTO marketing_handoff_listing_supplement_receipt
                        (company_id,department_id,outgoing_id,receiver_id,reviewer_id,assignment_ref,assignment_version,
                         duty_version,archive_version,cut_digest,supplement_version,item_ref,item_version,request_key,command_digest,
                         receipt_ref,received_at,item_kind)
                    SELECT company_id,department_id,outgoing_id,receiver_id,reviewer_id,assignment_ref,assignment_version,
                           duty_version,archive_version,cut_digest,?,?,?,'read-only-draft-fixture',command_digest,?,received_at,?
                    FROM marketing_handoff_listing_supplement_receipt WHERE item_kind='LISTING_PENDING_SIGNING'
                    """,version,unsubmitted.opaqueRef(),"a".repeat(64),UUID.randomUUID().toString(),kind);
            assertThat(withFreshListingFinalize(() -> inventory.reviewListingDraftSupplementReceipt(OWNER,ref,dept,"a",auth.getPublic(),draftInput)).receiptState())
                    .isEqualTo("NOT_RECEIVED");
            jdbc.update("UPDATE marketing_handoff_listing_supplement_receipt SET item_version=?,receiver_id=? WHERE item_kind=?",
                    unsubmitted.versionDigest(),RECEIVER+1,kind);
            assertThat(withFreshListingFinalize(() -> inventory.reviewListingDraftSupplementReceipt(OWNER,ref,dept,"a",auth.getPublic(),draftInput)).receiptState())
                    .isEqualTo("NOT_RECEIVED");
            jdbc.update("UPDATE marketing_handoff_listing_supplement_receipt SET receiver_id=? WHERE item_kind=?",RECEIVER,kind);
            var reviewedDraft=withFreshListingFinalize(() -> inventory.inspectUnifiedCaseSourceBoard(OWNER,ref,dept,"a",auth.getPublic(),pendingInput,null,null,draftInput));
            assertThat(materialSource(reviewedDraft,kind).missingRefs()).isEmpty();
            assertThat(materialSource(reviewedDraft,"LISTING_PENDING_SIGNING")).isEqualTo(materialSource(missingDraft,"LISTING_PENDING_SIGNING"));
            assertThat(reviewedDraft.status()).isEqualTo("INCOMPLETE_INVENTORY");
            assertFailure(AuthzErrorCode.CONTEXT_CONFLICT,()->withFreshListingFinalize(() -> inventory.reviewListingDraftSupplementReceipt(OWNER,ref,dept,"a",auth.getPublic(),
                    new MarketingHandoffRecoveryInventory.ListingDraftBoardInput(permit,five,drafts,summary,unsubmitted.opaqueRef(),"l",
                            listing.getPublic(),fresh->com.bkanent.common.authz.ListingDraftItemsEvidence.proof(fresh,List.of(),"l",listing.getPrivate()),live))));
            assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->withFreshListingFinalize(() -> inventory.reviewListingDraftSupplementReceipt(OWNER,ref,dept,"a",auth.getPublic(),
                    new MarketingHandoffRecoveryInventory.ListingDraftBoardInput(permit,five,drafts,summary,unsubmitted.opaqueRef(),"l",
                            listing.getPublic(),draftsCurrent,(q,m)->{throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}))));
            var returnedItem=new com.bkanent.common.authz.ListingDraftItemsEvidence.Item("6".repeat(64),"7".repeat(64));
            var returned=com.bkanent.common.authz.ListingDraftItemsEvidence.returnedRequest(permit,five.sameSnapshotDigest(),"m",market.getPrivate());
            var returnedProof=com.bkanent.common.authz.ListingDraftItemsEvidence.returnedProof(returned,List.of(returnedItem),"l",listing.getPrivate());
            try (var specialist=signed(97,COMPANY,List.of(com.bkanent.common.authz.MarketingHandoffOperations.FINALIZE,AUTHORIZE_WORK_RECEIPT),
                    8L,new byte[0],"/internal-synthetic/listing-returned-signing-review",ignored->{})) {
                assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->inventory.authorizeListingReturnedSupplement(OWNER,ref,dept,permit,five,
                        drafts,summary,unsubmitted.opaqueRef(),"a",auth.getPublic(),"l",listing.getPublic(),
                        ignored->{throw new AssertionError("草稿用途不能触达 Listing");},live,UUID.randomUUID()));
                assertFailure(AuthzErrorCode.CONTEXT_CONFLICT,()->inventory.authorizeListingReturnedSupplement(OWNER,ref,dept,permit,five,
                        returned,returnedProof,returnedItem.opaqueRef(),"a",auth.getPublic(),"l",listing.getPublic(),
                        fresh->com.bkanent.common.authz.ListingDraftItemsEvidence.returnedProof(fresh,List.of(),"l",listing.getPrivate()),
                        live,UUID.randomUUID()));
                assertFailure(AuthzErrorCode.CONTEXT_CONFLICT,()->inventory.authorizeListingReturnedSupplement(OWNER,ref,dept,permit,five,
                        returned,returnedProof,returnedItem.opaqueRef(),"a",auth.getPublic(),"l",listing.getPublic(),
                        fresh->com.bkanent.common.authz.ListingDraftItemsEvidence.returnedProof(fresh,List.of(
                                new com.bkanent.common.authz.ListingDraftItemsEvidence.Item(returnedItem.opaqueRef(),"8".repeat(64))),
                                "l",listing.getPrivate()),live,UUID.randomUUID()));
                assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->inventory.authorizeListingReturnedSupplement(OWNER,ref,dept,permit,five,
                        returned,returnedProof,returnedItem.opaqueRef(),"a",auth.getPublic(),"l",listing.getPublic(),
                        fresh->com.bkanent.common.authz.ListingDraftItemsEvidence.returnedProof(fresh,List.of(returnedItem),"l",listing.getPrivate()),
                        (q,m)->{throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);},UUID.randomUUID()));
            }
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_handoff_listing_supplement_receipt WHERE item_kind=?",
                    Long.class,com.bkanent.common.authz.ListingDraftItemsEvidence.RETURNED_KIND)).isZero();
            var returnedKind=com.bkanent.common.authz.ListingDraftItemsEvidence.RETURNED_KIND;
            var returnInput=new MarketingHandoffRecoveryInventory.ListingDraftBoardInput(permit,five,returned,returnedProof,
                    returnedItem.opaqueRef(),"l",listing.getPublic(),fresh->{
                        assertThat(fresh.nonce()).isNotEqualTo(returned.nonce());
                        return com.bkanent.common.authz.ListingDraftItemsEvidence.returnedProof(fresh,List.of(returnedItem),"l",listing.getPrivate());
                    },live);
            var beforeReturn=withFreshListingFinalize(() -> inventory.inspectUnifiedCaseSourceBoard(OWNER,ref,dept,"a",auth.getPublic(),pendingInput,null,null,draftInput,returnInput));
            assertThat(materialSource(beforeReturn,returnedKind).missingRefs()).containsExactly(returnedItem.opaqueRef());
            var scope=dept.scope();
            var returnVersion=MarketingHandoffRecoveryInventory.listingReturnedSupplementVersion(scope,
                    new MarketingHandoffRecoveryInventory.SupplementalItem(returnedKind,returnedItem.opaqueRef(),returnedItem.versionDigest()));
            jdbc.update("""
                    INSERT INTO marketing_handoff_listing_supplement_receipt
                        (company_id,department_id,outgoing_id,receiver_id,reviewer_id,assignment_ref,assignment_version,
                         duty_version,archive_version,cut_digest,supplement_version,item_ref,item_version,request_key,command_digest,
                         receipt_ref,received_at,item_kind)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """,COMPANY,8,OWNER,RECEIVER+1,97,ref.assignment().toString(),scope.assignmentVersion(),scope.dutyVersion(),
                    scope.archiveVersion(),scope.cutDigest(),returnVersion,returnedItem.opaqueRef(),returnedItem.versionDigest(),
                    "read-only-return-fixture","9".repeat(64),UUID.randomUUID().toString(),java.sql.Timestamp.from(now),returnedKind);
            assertThat(withFreshListingFinalize(() -> inventory.reviewListingReturnedSupplementReceipt(OWNER,ref,dept,"a",auth.getPublic(),returnInput)).receiptState())
                    .isEqualTo("NOT_RECEIVED");
            jdbc.update("UPDATE marketing_handoff_listing_supplement_receipt SET receiver_id=?,item_version=? WHERE item_kind=?",
                    RECEIVER,"9".repeat(64),returnedKind);
            assertThat(withFreshListingFinalize(() -> inventory.reviewListingReturnedSupplementReceipt(OWNER,ref,dept,"a",auth.getPublic(),returnInput)).receiptState())
                    .isEqualTo("NOT_RECEIVED");
            jdbc.update("UPDATE marketing_handoff_listing_supplement_receipt SET item_version=? WHERE item_kind=?",
                    returnedItem.versionDigest(),returnedKind);
            var afterReturn=withFreshListingFinalize(() -> inventory.inspectUnifiedCaseSourceBoard(OWNER,ref,dept,"a",auth.getPublic(),pendingInput,null,null,draftInput,returnInput));
            assertThat(afterReturn.status()).isEqualTo("INCOMPLETE_INVENTORY");
            assertThat(materialSource(afterReturn,returnedKind).missingRefs()).isEmpty();
            assertThat(afterReturn.sources().stream().filter(row->!row.source().equals(returnedKind)).toList())
                    .isEqualTo(beforeReturn.sources().stream().filter(row->!row.source().equals(returnedKind)).toList());
            assertFailure(AuthzErrorCode.CONTEXT_CONFLICT,()->withFreshListingFinalize(() -> inventory.reviewListingReturnedSupplementReceipt(OWNER,ref,dept,"a",auth.getPublic(),
                    new MarketingHandoffRecoveryInventory.ListingDraftBoardInput(permit,five,returned,returnedProof,
                            returnedItem.opaqueRef(),"l",listing.getPublic(),fresh->
                                    com.bkanent.common.authz.ListingDraftItemsEvidence.returnedProof(fresh,List.of(),"l",listing.getPrivate()),live))));
            var transferItem=new com.bkanent.common.authz.ListingDraftItemsEvidence.Item("5".repeat(64),"4".repeat(64));
            var transfer=com.bkanent.common.authz.ListingDraftItemsEvidence.returnedTransferRequest(permit,five.sameSnapshotDigest(),"m",market.getPrivate());
            var transferProof=com.bkanent.common.authz.ListingDraftItemsEvidence.returnedTransferProof(transfer,List.of(transferItem),"l",listing.getPrivate());
            try (var specialist=signed(97,COMPANY,List.of(com.bkanent.common.authz.MarketingHandoffOperations.FINALIZE,AUTHORIZE_WORK_RECEIPT),
                    8L,new byte[0],"/internal-synthetic/listing-returned-transfer-review",ignored->{})) {
                assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->inventory.authorizeListingReturnedTransferSupplement(OWNER,ref,dept,permit,five,
                        returned,returnedProof,returnedItem.opaqueRef(),"a",auth.getPublic(),"l",listing.getPublic(),
                        ignored->{throw new AssertionError("签约退回用途不能触达过户源");},live,UUID.randomUUID()));
                assertFailure(AuthzErrorCode.CONTEXT_CONFLICT,()->inventory.authorizeListingReturnedTransferSupplement(OWNER,ref,dept,permit,five,
                        transfer,transferProof,transferItem.opaqueRef(),"a",auth.getPublic(),"l",listing.getPublic(),fresh->
                                com.bkanent.common.authz.ListingDraftItemsEvidence.returnedTransferProof(fresh,List.of(),"l",listing.getPrivate()),
                    live,UUID.randomUUID()));
                assertFailure(AuthzErrorCode.CONTEXT_CONFLICT,()->inventory.authorizeListingReturnedTransferSupplement(OWNER,ref,dept,permit,five,
                        transfer,transferProof,transferItem.opaqueRef(),"a",auth.getPublic(),"l",listing.getPublic(),
                        fresh->com.bkanent.common.authz.ListingDraftItemsEvidence.returnedTransferProof(fresh,List.of(
                                new com.bkanent.common.authz.ListingDraftItemsEvidence.Item(transferItem.opaqueRef(),"8".repeat(64))),
                                "l",listing.getPrivate()),live,UUID.randomUUID()));
                assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->inventory.authorizeListingReturnedTransferSupplement(OWNER,ref,dept,permit,five,
                        transfer,transferProof,transferItem.opaqueRef(),"a",auth.getPublic(),"l",listing.getPublic(),fresh->
                                com.bkanent.common.authz.ListingDraftItemsEvidence.returnedTransferProof(fresh,List.of(transferItem),"l",listing.getPrivate()),
                        (q,m)->{throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);},UUID.randomUUID()));
            }
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_handoff_listing_supplement_receipt WHERE item_kind=?",
                    Long.class,com.bkanent.common.authz.ListingDraftItemsEvidence.RETURNED_TRANSFER_KIND)).isZero();
            var transferKind=com.bkanent.common.authz.ListingDraftItemsEvidence.RETURNED_TRANSFER_KIND;
            var transferInput=new MarketingHandoffRecoveryInventory.ListingDraftBoardInput(permit,five,transfer,transferProof,
                    transferItem.opaqueRef(),"l",listing.getPublic(),fresh->
                    com.bkanent.common.authz.ListingDraftItemsEvidence.returnedTransferProof(fresh,List.of(transferItem),"l",listing.getPrivate()),live);
            var beforeTransfer=withFreshListingFinalize(() -> inventory.inspectUnifiedCaseSourceBoard(OWNER,ref,dept,"a",auth.getPublic(),pendingInput,null,null,draftInput,returnInput,transferInput));
            assertThat(materialSource(beforeTransfer,transferKind).missingRefs()).containsExactly(transferItem.opaqueRef());
            var transferVersion=MarketingHandoffRecoveryInventory.listingReturnedTransferSupplementVersion(scope,
                    new MarketingHandoffRecoveryInventory.SupplementalItem(transferKind,transferItem.opaqueRef(),transferItem.versionDigest()));
            jdbc.update("""
                    INSERT INTO marketing_handoff_listing_supplement_receipt
                        (company_id,department_id,outgoing_id,receiver_id,reviewer_id,assignment_ref,assignment_version,
                         duty_version,archive_version,cut_digest,supplement_version,item_ref,item_version,request_key,command_digest,
                         receipt_ref,received_at,item_kind)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """,COMPANY,8,OWNER,RECEIVER+1,97,ref.assignment().toString(),scope.assignmentVersion(),scope.dutyVersion(),
                    scope.archiveVersion(),scope.cutDigest(),transferVersion,transferItem.opaqueRef(),transferItem.versionDigest(),
                    "read-only-transfer-fixture","9".repeat(64),UUID.randomUUID().toString(),java.sql.Timestamp.from(now),transferKind);
            assertThat(withFreshListingFinalize(() -> inventory.reviewListingReturnedTransferSupplementReceipt(OWNER,ref,dept,"a",auth.getPublic(),transferInput)).receiptState())
                    .isEqualTo("NOT_RECEIVED");
            jdbc.update("UPDATE marketing_handoff_listing_supplement_receipt SET receiver_id=?,item_version=? WHERE item_kind=?",
                    RECEIVER,"9".repeat(64),transferKind);
            assertThat(withFreshListingFinalize(() -> inventory.reviewListingReturnedTransferSupplementReceipt(OWNER,ref,dept,"a",auth.getPublic(),transferInput)).receiptState())
                    .isEqualTo("NOT_RECEIVED");
            jdbc.update("UPDATE marketing_handoff_listing_supplement_receipt SET item_version=? WHERE item_kind=?",
                    transferItem.versionDigest(),transferKind);
            // 用原签名请求的签发时刻进入 scope；实际查询时其 30 秒新鲜度已过期。
            try (var expired = signedAt(97, COMPANY, List.of(com.bkanent.common.authz.MarketingHandoffOperations.FINALIZE),
                    8L, new byte[0], "/internal-synthetic/material-cut", ignored -> {}, Instant.now().minusSeconds(35))) {
                assertFailure(AuthzErrorCode.EXPIRED, () -> inventory.inspectUnifiedCaseSourceBoard(
                        OWNER,ref,dept,"a",auth.getPublic(),pendingInput,null,null,draftInput,returnInput,transferInput));
            }
            var afterTransfer=withFreshListingFinalize(() -> inventory.inspectUnifiedCaseSourceBoard(OWNER,ref,dept,"a",auth.getPublic(),pendingInput,null,null,draftInput,returnInput,transferInput));
            assertThat(afterTransfer.status()).isEqualTo("INCOMPLETE_INVENTORY");
            assertThat(materialSource(afterTransfer,transferKind).missingRefs()).isEmpty();
            assertThat(afterTransfer.sources().stream().filter(row->!row.source().equals(transferKind)).toList())
                    .isEqualTo(beforeTransfer.sources().stream().filter(row->!row.source().equals(transferKind)).toList());
            assertFailure(AuthzErrorCode.CONTEXT_CONFLICT,()->withFreshListingFinalize(() -> inventory.reviewListingReturnedTransferSupplementReceipt(OWNER,ref,dept,"a",auth.getPublic(),
                    new MarketingHandoffRecoveryInventory.ListingDraftBoardInput(permit,five,transfer,transferProof,
                            transferItem.opaqueRef(),"l",listing.getPublic(),fresh->
                                    com.bkanent.common.authz.ListingDraftItemsEvidence.returnedTransferProof(fresh,List.of(),"l",listing.getPrivate()),live))));
            assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->withFreshListingFinalize(() -> inventory.reviewListingReturnedTransferSupplementReceipt(
                    OWNER,ref,dept,"a",auth.getPublic(),new MarketingHandoffRecoveryInventory.ListingDraftBoardInput(
                    permit,five,transfer,transferProof,transferItem.opaqueRef(),"l",listing.getPublic(),transferInput.source(),
                    (q,m)->{throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}))));
            var appt= new com.bkanent.common.authz.ListingDraftItemsEvidence.Item("a".repeat(64),"b".repeat(64));
            var kindAppt=com.bkanent.common.authz.ListingDraftItemsEvidence.FORMAL_APPOINTMENT_KIND;
            var apptRequest=com.bkanent.common.authz.ListingDraftItemsEvidence.formalAppointmentRequest(permit,five.sameSnapshotDigest(),"m",market.getPrivate());
            var apptProof=com.bkanent.common.authz.ListingDraftItemsEvidence.formalAppointmentProof(apptRequest,List.of(appt),"l",listing.getPrivate());
            var apptBoardInput=new MarketingHandoffRecoveryInventory.ListingDraftBoardInput(permit,five,apptRequest,apptProof,
                    appt.opaqueRef(),"l",listing.getPublic(),fresh->
                    com.bkanent.common.authz.ListingDraftItemsEvidence.formalAppointmentProof(fresh,List.of(appt),"l",listing.getPrivate()),live);
            {
                var beforeAppt=withFreshListingFinalize(() -> inventory.inspectUnifiedCaseSourceBoard(OWNER,ref,dept,"a",auth.getPublic(),pendingInput,null,null,draftInput,returnInput,transferInput,apptBoardInput));
                assertThat(materialSource(beforeAppt,kindAppt).missingRefs()).containsExactly(appt.opaqueRef());
                var testApptVersion=MarketingHandoffRecoveryInventory.listingFormalAppointmentSupplementVersion(scope,
                        new MarketingHandoffRecoveryInventory.SupplementalItem(kindAppt,appt.opaqueRef(),appt.versionDigest()));
                jdbc.update("""
                        INSERT INTO marketing_handoff_listing_supplement_receipt
                            (company_id,department_id,outgoing_id,receiver_id,reviewer_id,assignment_ref,assignment_version,
                             duty_version,archive_version,cut_digest,supplement_version,item_ref,item_version,request_key,command_digest,
                             receipt_ref,received_at,item_kind)
                        VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                        """,COMPANY,8,OWNER,RECEIVER+1,97,ref.assignment().toString(),scope.assignmentVersion(),scope.dutyVersion(),
                        scope.archiveVersion(),scope.cutDigest(),testApptVersion,appt.opaqueRef(),appt.versionDigest(),
                        "read-only-appt-fixture","9".repeat(64),UUID.randomUUID().toString(),java.sql.Timestamp.from(now),kindAppt);
                assertThat(withFreshListingFinalize(() -> inventory.reviewListingFormalAppointmentSupplementReceipt(OWNER,ref,dept,"a",auth.getPublic(),apptBoardInput)).receiptState())
                        .isEqualTo("NOT_RECEIVED");
                jdbc.update("UPDATE marketing_handoff_listing_supplement_receipt SET receiver_id=?,item_version=? WHERE item_kind=?",
                        RECEIVER,"9".repeat(64),kindAppt);
                assertThat(withFreshListingFinalize(() -> inventory.reviewListingFormalAppointmentSupplementReceipt(OWNER,ref,dept,"a",auth.getPublic(),apptBoardInput)).receiptState())
                        .isEqualTo("NOT_RECEIVED");
                jdbc.update("UPDATE marketing_handoff_listing_supplement_receipt SET item_version=? WHERE item_kind=?",
                        appt.versionDigest(),kindAppt);
                var afterAppt=withFreshListingFinalize(() -> inventory.inspectUnifiedCaseSourceBoard(OWNER,ref,dept,"a",auth.getPublic(),pendingInput,null,null,draftInput,returnInput,transferInput,apptBoardInput));
                assertThat(afterAppt.status()).isEqualTo("INCOMPLETE_INVENTORY");
                assertThat(materialSource(afterAppt,kindAppt).missingRefs()).isEmpty();
                assertThat(afterAppt.sources().stream().filter(row->!row.source().equals(kindAppt)).toList())
                        .isEqualTo(beforeAppt.sources().stream().filter(row->!row.source().equals(kindAppt)).toList());
                assertFailure(AuthzErrorCode.CONTEXT_CONFLICT,()->withFreshListingFinalize(() -> inventory.reviewListingFormalAppointmentSupplementReceipt(OWNER,ref,dept,"a",auth.getPublic(),
                        new MarketingHandoffRecoveryInventory.ListingDraftBoardInput(permit,five,apptRequest,apptProof,
                                appt.opaqueRef(),"l",listing.getPublic(),fresh->
                                        com.bkanent.common.authz.ListingDraftItemsEvidence.formalAppointmentProof(fresh,List.of(),"l",listing.getPrivate()),live))));
                assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->withFreshListingFinalize(() -> inventory.reviewListingFormalAppointmentSupplementReceipt(
                        OWNER,ref,dept,"a",auth.getPublic(),new MarketingHandoffRecoveryInventory.ListingDraftBoardInput(
                        permit,five,apptRequest,apptProof,appt.opaqueRef(),"l",listing.getPublic(),apptBoardInput.source(),
                        (q,m)->{throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}))));

                assertFailure(AuthzErrorCode.EXPIRED,()->withFreshListingFinalize(() -> inventory.reviewListingFormalAppointmentSupplementReceipt(
                        OWNER,ref,dept,"a",auth.getPublic(),new MarketingHandoffRecoveryInventory.ListingDraftBoardInput(
                        permit,five,apptRequest,apptProof,appt.opaqueRef(),"l",listing.getPublic(),
                        fresh->{throw new AuthzException(AuthzErrorCode.EXPIRED);},live))));
                assertFailure(AuthzErrorCode.CONTEXT_CONFLICT,()->withFreshListingFinalize(() -> inventory.reviewListingFormalAppointmentSupplementReceipt(
                        OWNER,ref,dept,"a",auth.getPublic(),new MarketingHandoffRecoveryInventory.ListingDraftBoardInput(
                        permit,five,apptRequest,apptProof,appt.opaqueRef(),"l",listing.getPublic(),
                        fresh->com.bkanent.common.authz.ListingDraftItemsEvidence.formalAppointmentProof(fresh,List.of(
                                new com.bkanent.common.authz.ListingDraftItemsEvidence.Item(appt.opaqueRef(),"6".repeat(64))),
                                "l",listing.getPrivate()),live))));
                // 撤掉仅用于错接手人与错版的原生测试夹具，再让原写入场景自己建账。
                assertThat(jdbc.update("DELETE FROM marketing_handoff_listing_supplement_receipt WHERE item_kind=?",kindAppt)).isOne();
                var changedSource=new java.util.concurrent.atomic.AtomicInteger();
                MarketingHandoffSupplementalReceipt.Reviewer resolveAppt=challenge->{
                    try (var specialist=signed(97,COMPANY,List.of(com.bkanent.common.authz.MarketingHandoffOperations.FINALIZE,AUTHORIZE_WORK_RECEIPT),
                            8L,new byte[0],"/internal-synthetic/listing-formal-appointment-review",ignored->{})) {
                        return inventory.authorizeListingFormalAppointmentSupplement(OWNER,ref,dept,permit,five,
                                apptRequest,apptProof,appt.opaqueRef(),"a",auth.getPublic(),"l",listing.getPublic(),fresh->{
                                    if (changedSource.get()==2) throw new AuthzException(AuthzErrorCode.EXPIRED);
                                    return com.bkanent.common.authz.ListingDraftItemsEvidence.formalAppointmentProof(
                                            fresh,changedSource.get()==1?List.of():List.of(appt),"l",listing.getPrivate());
                                },(nonce,mark)->{
                                    if (changedSource.get()==3) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
                                    return live.confirm(nonce,mark);
                                },challenge);
                    }
                };
                var apptVersion=MarketingHandoffRecoveryInventory.listingFormalAppointmentSupplementVersion(dept.scope(),
                        new MarketingHandoffRecoveryInventory.SupplementalItem(kindAppt,appt.opaqueRef(),appt.versionDigest()));
                var originalAppt=new MarketingHandoffSupplementalReceipt.Intent(apptVersion,appt.opaqueRef(),appt.versionDigest(),"formal-same-key");
                var changedAppt=new MarketingHandoffSupplementalReceipt.Intent(apptVersion,appt.opaqueRef(),"c".repeat(64),"formal-same-key");
                var deterministicReceipts=new MarketingHandoffSupplementalReceipt(jdbc,clock);
                try (var act=signed(RECEIVER,COMPANY,ACCEPT_WORK_RECEIPT,8L,originalAppt.listingFormalAppointmentBody(),
                        MarketingHandoffSupplementalReceipt.LISTING_FORMAL_APPOINTMENT_PATH,binding::set)) {
                    var credential=AuthzCanonicalHash.credentialDigest(TOKEN);
                    var stored=deterministicReceipts.acceptListingFormalAppointment(originalAppt,binding.get(),credential,resolveAppt);
                    assertThat(deterministicReceipts.acceptListingFormalAppointment(originalAppt,binding.get(),credential,resolveAppt)).isEqualTo(stored);
                    var failures=List.of(AuthzErrorCode.CONTEXT_CONFLICT,AuthzErrorCode.EXPIRED,AuthzErrorCode.PERMISSION_DENIED);
                    for (int i=0;i<failures.size();i++) {
                        changedSource.set(i+1);
                        assertFailure(failures.get(i),()->deterministicReceipts.acceptListingFormalAppointment(originalAppt,binding.get(),credential,resolveAppt));
                    }
                }
                changedSource.set(0);
                try (var act=signed(RECEIVER,COMPANY,ACCEPT_WORK_RECEIPT,8L,changedAppt.listingFormalAppointmentBody(),
                        MarketingHandoffSupplementalReceipt.LISTING_FORMAL_APPOINTMENT_PATH,binding::set)) {
                    assertFailure(AuthzErrorCode.CONTEXT_CONFLICT,()->deterministicReceipts.acceptListingFormalAppointment(
                            changedAppt,binding.get(),AuthzCanonicalHash.credentialDigest(TOKEN),resolveAppt));
                }
                assertThat(jdbc.update("DELETE FROM marketing_handoff_listing_supplement_receipt WHERE item_kind=?",kindAppt)).isOne();
            }
            jdbc.update("DELETE FROM marketing_handoff_listing_supplement_receipt WHERE item_kind=?",transferKind);
            jdbc.update("DELETE FROM marketing_handoff_listing_supplement_receipt WHERE item_kind=?",returnedKind);
            jdbc.update("DELETE FROM marketing_handoff_listing_supplement_receipt WHERE item_kind=?",kind);
        }
        var otherKey=new MarketingHandoffSupplementalReceipt.Intent(intent.supplementVersion(),intent.itemRef(),intent.itemVersion(),"listing-other-key");
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT,()->acceptListingSupplement(receipts,otherKey,RECEIVER,ACCEPT_WORK_RECEIPT,reviewer));
        var unknown=assertThrows(org.springframework.dao.DataAccessException.class,()->jdbc.update(
                "UPDATE marketing_handoff_listing_supplement_receipt SET item_kind='UNKNOWN_LISTING_WORK'"));
        var cause=(java.sql.SQLException)unknown.getMostSpecificCause();
        assertThat(cause.getMessage()).containsIgnoringCase("chk_listing_supplement_kind");
        if (nativeDb) assertThat(cause.getErrorCode()).isEqualTo(3819);
        else assertThat(cause.getSQLState()).isEqualTo("23513");
        withdrawn.set(true);
        assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->acceptListingSupplement(receipts,intent,RECEIVER,ACCEPT_WORK_RECEIPT,reviewer));
        withdrawn.set(false);
        ledger.recordCanonical(ASSIGNMENT,1,new Subject(COMPANY,OWNER,RECEIVER+2,143),ADMIN,
                "listing-supplement-reassigned",now.minusSeconds(2),now.plusSeconds(120));
        assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->acceptListingSupplement(receipts,intent,RECEIVER,ACCEPT_WORK_RECEIPT,reviewer));
        assertThat(count("marketing_handoff_listing_supplement_receipt")).isEqualTo(1);
        assertThat(count("marketing_handoff_customer_supplement_receipt")).isZero();
        assertThat(count("marketing_handoff_work_receipt")).isZero();
        assertThat(jdbc.queryForObject("SELECT item_hash FROM marketing_handoff_joint_cut",String.class)).isEqualTo(cut);
        assertThat(calls.get()).isGreaterThan(3);
        System.out.println("HANDOFF_LISTING_PENDING_TYPED_RECEIPT_ONLY_NO_APPROVAL_OK");
    }

    private MarketingHandoffSupplementalReceipt.Receipt acceptListingSupplement(MarketingHandoffSupplementalReceipt service,
            MarketingHandoffSupplementalReceipt.Intent intent,long actor,String operation,MarketingHandoffSupplementalReceipt.Reviewer reviewer) {
        var binding=new java.util.concurrent.atomic.AtomicReference<RequestBinding>();
        try (var scope=signed(actor,COMPANY,operation,8L,intent.listingPendingBody(),MarketingHandoffSupplementalReceipt.LISTING_PENDING_PATH,binding::set)) {
            return service.acceptListingPending(intent,binding.get(),AuthzCanonicalHash.credentialDigest(TOKEN),reviewer);
        }
    }

    @Test
    void supplementOnlyAcceptsOpaqueItemFromIndependentReviewerAndOriginalReceiver() throws Exception {
        var clock=Clock.systemUTC();
        var now=clock.instant();
        var evidence=new MarketingHandoffEvidenceLedger(jdbc,clock);
        evidence.recordCanonical(ASSIGNMENT,0,ASSIGNED,ADMIN,"supplement-assign",now.minusSeconds(10),now.plusSeconds(180));
        evidence.recordCanonical(DUTY,0,ON_DUTY,ADMIN,"supplement-duty",now.minusSeconds(10),now.plusSeconds(180));
        var archive=new MarketingHandoffJointArchive(jdbc,clock);
        MarketingHandoffJointArchive.Ref ref;
        try (var scope=signed(ADMIN,COMPANY,MarketingHandoffStation.ASSIGN,8L)) { ref=archive.capture(OWNER).ref(); }
        String cut=jdbc.queryForObject("SELECT item_hash FROM marketing_handoff_joint_cut",String.class);
        var keys=KeyPairGenerator.getInstance("Ed25519");
        var market=keys.generateKeyPair();
        var auth=keys.generateKeyPair();
        var customer=keys.generateKeyPair();
        var inventory=new MarketingHandoffRecoveryInventory(jdbc,new com.fasterxml.jackson.databind.ObjectMapper(),clock,
                "m",market.getPublic(),market.getPrivate(),"unused",keys.generateKeyPair().getPublic());
        var service=new MarketingHandoffSupplementalReceipt(jdbc,clock);
        var allow=List.of(com.bkanent.common.authz.MarketingHandoffOperations.FINALIZE,AUTHORIZE_WORK_RECEIPT);
        long reviewer=97;
        var operations=new java.util.concurrent.atomic.AtomicInteger();
        var revoked=new java.util.concurrent.atomic.AtomicBoolean();
        MarketingHandoffSupplementalReceipt.Reviewer approval=challenge->{
            operations.incrementAndGet();
            try (var scope=signed(reviewer,COMPANY,allow,8L,new byte[0],"/internal-synthetic/supplement-review",b->{})) {
                var dept=inventory.issueDepartmentCase(OWNER,ref);
                long at=clock.instant().getEpochSecond();
                var frozen=new com.bkanent.common.authz.HandoffFinalizeCaseEvidence.FrozenStore(101,501,7,14,"2026-12-15");
                var ticket=com.bkanent.common.authz.HandoffFinalizeCaseEvidence.issueCustomerReadPermit(dept,frozen,UUID.randomUUID(),1,6,
                        at,at+5,"a",auth.getPrivate());
                var selected=inventory.selectCustomerInquiryEvidence(OWNER,ref,dept,ticket,
                        new com.bkanent.common.authz.HandoffFinalizeCaseEvidence.CustomerInquiryItemSelection(
                                9901,9101,"5","OPEN","2026-12-15","1".repeat(64)),"a",auth.getPublic());
                var item=com.bkanent.common.authz.HandoffFinalizeCaseEvidence.issueCustomerInquiryItemProof(selected,
                        "2".repeat(64),"3".repeat(64),"c",customer.getPrivate());
                return inventory.authorizeCustomerSupplementReceipt(OWNER,ref,dept,ticket,selected,item,"a",auth.getPublic(),
                        "c",customer.getPublic(),(fresh,mark)->{
                            var tick=clock.instant();
                            com.bkanent.common.authz.HandoffFinalizeCaseEvidence.verifyCustomerLiveMarketing(ticket,fresh,mark,tick,"m",market.getPublic());
                            if (revoked.get()) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
                            return com.bkanent.common.authz.HandoffFinalizeCaseEvidence.attestCustomerAuthCurrent(ticket,fresh,tick,"a",auth.getPrivate());
                        },challenge);
            }
        };
        var exact=approval.recheck(UUID.randomUUID());
        var body=new MarketingHandoffSupplementalReceipt.Intent(exact.version,exact.item.opaqueRef(),exact.item.versionDigest(),"accepted-one");
        var wrong=new MarketingHandoffSupplementalReceipt.Intent(exact.version,exact.item.opaqueRef(),"4".repeat(64),"accepted-one");
        assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->acceptSupplement(service,body,RECEIVER,MarketingHandoffStation.ASSIGN,approval));
        assertThat(operations).hasValue(1);
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT,()->acceptSupplement(service,wrong,RECEIVER,ACCEPT_WORK_RECEIPT,approval));
        assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->acceptSupplement(service,body,RECEIVER,ACCEPT_WORK_RECEIPT,nonce->exact));
        assertThat(count("marketing_handoff_customer_supplement_receipt")).isZero();
        var first=acceptSupplement(service,body,RECEIVER,ACCEPT_WORK_RECEIPT,approval);
        assertThat(acceptSupplement(service,body,RECEIVER,ACCEPT_WORK_RECEIPT,approval)).isEqualTo(first);
        var secondKey=new MarketingHandoffSupplementalReceipt.Intent(exact.version,exact.item.opaqueRef(),exact.item.versionDigest(),"different-key");
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT,()->acceptSupplement(service,secondKey,RECEIVER,ACCEPT_WORK_RECEIPT,approval));
        revoked.set(true);
        assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->acceptSupplement(service,body,RECEIVER,ACCEPT_WORK_RECEIPT,approval));
        revoked.set(false);
        evidence.recordCanonical(ASSIGNMENT,1,new Subject(COMPANY,OWNER,RECEIVER+2,143),ADMIN,
                "supplement-reassigned",now.minusSeconds(5),now.plusSeconds(150));
        assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->acceptSupplement(service,body,RECEIVER,ACCEPT_WORK_RECEIPT,approval));
        assertThat(count("marketing_handoff_customer_supplement_receipt")).isEqualTo(1);
        assertThat(count("marketing_handoff_work_receipt")).isZero();
        assertThat(jdbc.queryForObject("SELECT item_hash FROM marketing_handoff_joint_cut",String.class)).isEqualTo(cut);
        System.out.println("HANDOFF_CUSTOMER_SUPPLEMENT_OPAQUE_RECEIPT_NO_EFFECT_OK");
    }

    private MarketingHandoffSupplementalReceipt.Receipt acceptSupplement(MarketingHandoffSupplementalReceipt service,
            MarketingHandoffSupplementalReceipt.Intent intent,long actor,String operation,MarketingHandoffSupplementalReceipt.Reviewer reviewer) {
        var binding=new java.util.concurrent.atomic.AtomicReference<RequestBinding>();
        try (var scope=signed(actor,COMPANY,operation,8L,intent.body(),MarketingHandoffSupplementalReceipt.PATH,binding::set)) {
            return service.accept(intent,binding.get(),AuthzCanonicalHash.credentialDigest(TOKEN),reviewer);
        }
    }

    @Test
    void supplementalReceiptReadIgnoresWrongItemVersionAndOtherRecipient() throws Exception {
        var captureClock=Clock.systemUTC();
        var now=captureClock.instant();
        var evidence=new MarketingHandoffEvidenceLedger(jdbc,captureClock);
        evidence.recordCanonical(ASSIGNMENT,0,ASSIGNED,ADMIN,"supplement-read-assign",now.minusSeconds(4),now.plusSeconds(120));
        evidence.recordCanonical(DUTY,0,ON_DUTY,ADMIN,"supplement-read-duty",now.minusSeconds(4),now.plusSeconds(120));
        privateImage(IMPORTED,OWNER,1);
        var journal=new MarketingHandoffJointArchive(jdbc,captureClock);
        MarketingHandoffJointArchive.Ref ref;
        try (var scope=signed(ADMIN,COMPANY,MarketingHandoffStation.ASSIGN,8L)) { ref=journal.capture(OWNER).ref(); }
        var clock=Clock.fixed(Instant.now(),java.time.ZoneOffset.UTC);
        var k=KeyPairGenerator.getInstance("Ed25519");
        var market=k.generateKeyPair();
        var auth=k.generateKeyPair();
        var customer=k.generateKeyPair();
        var agent=k.generateKeyPair();
        var inventory=new MarketingHandoffRecoveryInventory(jdbc,new com.fasterxml.jackson.databind.ObjectMapper(),clock,"m",
                market.getPublic(),market.getPrivate(),"agent-board",agent.getPublic());
        try (var scope=signed(97,COMPANY,List.of(com.bkanent.common.authz.MarketingHandoffOperations.FINALIZE,
                com.bkanent.common.authz.MarketingHandoffOperations.READ_RECOVERY_SCOPE),8L,new byte[0],"/internal-synthetic/combined-board",ignored->{})) {
            var dept=inventory.issueDepartmentCase(OWNER,ref);
            long at=clock.instant().getEpochSecond();
            var frozen=new com.bkanent.common.authz.HandoffFinalizeCaseEvidence.FrozenStore(101,501,7,14,"2026-12-15");
            var ticket=com.bkanent.common.authz.HandoffFinalizeCaseEvidence.issueCustomerReadPermit(dept,frozen,UUID.randomUUID(),
                    1,6,at,at+5,"a",auth.getPrivate());
            var selected=inventory.selectCustomerInquiryEvidence(OWNER,ref,dept,ticket,
                    new com.bkanent.common.authz.HandoffFinalizeCaseEvidence.CustomerInquiryItemSelection(
                            9901,9101,"5","OPEN","2026-12-15","1".repeat(64)),"a",auth.getPublic());
            var item=com.bkanent.common.authz.HandoffFinalizeCaseEvidence.issueCustomerInquiryItemProof(selected,
                    "2".repeat(64),"3".repeat(64),"c",customer.getPrivate());
            var calls=new java.util.concurrent.atomic.AtomicInteger();
            MarketingHandoffRecoveryInventory.SupplementalGrantCheck live=(fresh,mark)->{
                calls.incrementAndGet();
                var tick=clock.instant();
                com.bkanent.common.authz.HandoffFinalizeCaseEvidence.verifyCustomerLiveMarketing(ticket,fresh,mark,tick,"m",market.getPublic());
                return com.bkanent.common.authz.HandoffFinalizeCaseEvidence.attestCustomerAuthCurrent(ticket,fresh,tick,"a",auth.getPrivate());
            };
            var preview=inventory.previewCustomerSupplement(OWNER,ref,dept,ticket,selected,item,"a",auth.getPublic(),"c",customer.getPublic(),live);
            var a=dept.scope();
            // 这两条夹具只模拟历史错版和别人收讫，不允许在核验中补成当前项。
            for (int n=0;n<2;n++) {
                jdbc.update("""
                        INSERT INTO marketing_handoff_customer_supplement_receipt(
                            company_id,department_id,outgoing_id,receiver_id,reviewer_id,assignment_ref,assignment_version,
                            duty_version,archive_version,cut_digest,supplement_version,item_ref,item_version,request_key,
                            command_digest,receipt_ref,received_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                        """,COMPANY,8,OWNER,n==0?RECEIVER+2:RECEIVER,97,ref.assignment().toString(),a.assignmentVersion(),
                        a.dutyVersion(),a.archiveVersion(),a.cutDigest(),n==0?preview.version():"4".repeat(64),item.opaqueRef(),
                        n==0?item.versionDigest():"4".repeat(64),"fixture-"+n,"9".repeat(64),UUID.randomUUID().toString(),java.sql.Timestamp.from(now));
            }
            MarketingHandoffRecoveryInventory.SupplementalItemReader freshSource=request->{
                assertThat(request.requestNonce()).isNotEqualTo(selected.requestNonce());
                assertThat(request.selection()).isEqualTo(selected.selection());
                com.bkanent.common.authz.HandoffFinalizeCaseEvidence.verifyCustomerInquiryItemRequest(ticket,request,"m",market.getPublic());
                return com.bkanent.common.authz.HandoffFinalizeCaseEvidence.issueCustomerInquiryItemProof(request,
                        item.opaqueRef(),item.versionDigest(),"c",customer.getPrivate());
            };
            int prior=calls.get();
            var listing=k.generateKeyPair();
            var listingPermit=com.bkanent.common.authz.HandoffFinalizeCaseEvidence.issueListingFiveReadPermit(dept,frozen,
                    UUID.randomUUID(),1,6,at,at+5,"a",auth.getPrivate());
            var five=com.bkanent.common.authz.HandoffFinalizeCaseEvidence.issueListingFiveProof(listingPermit,"a".repeat(64),"l",listing.getPrivate());
            var lp=inventory.selectPendingSigningEvidence(OWNER,ref,dept,listingPermit,five,
                    new com.bkanent.common.authz.HandoffFinalizeCaseEvidence.ListingPendingSigningItemSelection(
                            "fixture-pending",991,"fixture-hold",1,5,"b".repeat(64),"2026-12-15","a".repeat(64)),
                    "a",auth.getPublic(),"l",listing.getPublic());
            var pendingOriginal=com.bkanent.common.authz.HandoffFinalizeCaseEvidence.issueListingPendingSigningItemProof(lp,
                    "e".repeat(64),lp.selection().versionDigest(),"l",listing.getPrivate());
            var listingInput=new MarketingHandoffRecoveryInventory.ListingBoardInput(listingPermit,five,lp,pendingOriginal,
                    "l",listing.getPublic(),request->com.bkanent.common.authz.HandoffFinalizeCaseEvidence.issueListingPendingSigningItemProof(
                            request,pendingOriginal.opaqueRef(),pendingOriginal.versionDigest(),"l",listing.getPrivate()),
                    (challenge,mark)->{
                        var tick=clock.instant();
                        com.bkanent.common.authz.HandoffFinalizeCaseEvidence.verifyListingFiveLiveMarketing(
                                listingPermit,challenge,mark,tick,"m",market.getPublic());
                        return com.bkanent.common.authz.HandoffFinalizeCaseEvidence.attestListingFiveAuthCurrent(
                                listingPermit,challenge,tick,"a",auth.getPrivate());
                    });
            var customerInput=new MarketingHandoffRecoveryInventory.CustomerBoardInput(ticket,selected,item,"c",customer.getPublic(),freshSource,live);
            var base=inventory.inspectReadableCaseSources(OWNER,ref,dept);
            var board=inventory.inspectUnifiedCaseSourceBoard(OWNER,ref,dept,"a",auth.getPublic(),listingInput,customerInput,request->{
                var bound=com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.verifyRequest(request,"m",market.getPublic(),clock.instant());
                assertThat(bound.scope().operator()).isEqualTo(97);
                assertThat(bound.scope().receiver()).isEqualTo(RECEIVER);
                return com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.response(request,List.of(),List.of(),
                        1,clock.instant(),"agent-board",agent.getPrivate());
            });
            assertThat(materialSource(board,"AGENT_RECOVERY").coverage()).isEqualTo(MarketingHandoffReceiptAudit.SourceCoverage.UNPROVEN);
            assertThat(materialSource(board,"AGENT_RECOVERY").items()).isEmpty();
            assertThat(materialSource(board,"PRIVATE_EXTERNAL_UPLOAD").missingRefs()).hasSize(1);
            assertThat(materialSource(board,"MARKETING_RECORDED_SITE_LOSS")).isEqualTo(materialSource(base,"MARKETING_RECORDED_SITE_LOSS"));
            assertThat(board.sources()).containsAll(base.sources());
            assertThat(board.status()).isEqualTo("INCOMPLETE_INVENTORY");
            assertThat(materialSource(board,"LISTING_PENDING_SIGNING").missingRefs()).containsExactly(pendingOriginal.opaqueRef());
            var result=materialSource(board,"CUSTOMER_OPEN_INQUIRY");
            assertThat(result.coverage()).isEqualTo(MarketingHandoffReceiptAudit.SourceCoverage.UNPROVEN);
            assertThat(result.items()).containsExactly(new MarketingHandoffReceiptAudit.SourceItem(item.opaqueRef(),item.versionDigest(),false));
            assertThat(result.missingRefs()).containsExactly(item.opaqueRef());
            assertThat(calls).hasValue(prior+2);
            assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->inventory.inspectUnifiedCaseSourceBoard(
                    OWNER,ref,dept,"a",auth.getPublic(),listingInput,
                    new MarketingHandoffRecoveryInventory.CustomerBoardInput(ticket,selected,item,"l",listing.getPublic(),
                            request->{throw new AssertionError("同一密钥不可跨域访问");},live),null));
            assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->inventory.reviewCustomerSupplementReceipt(
                    OWNER,ref,dept,ticket,selected,item,"a",auth.getPublic(),"c",customer.getPublic(),(fresh,mark)->{
                        if (calls.get()==prior+3) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
                        return live.confirm(fresh,mark);
                    },freshSource));
            assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->inventory.reviewCustomerSupplementReceipt(
                    OWNER,ref,dept,ticket,selected,item,"a",auth.getPublic(),"c",customer.getPublic(),live,request->item));
            assertFailure(AuthzErrorCode.CONTEXT_CONFLICT,()->inventory.reviewCustomerSupplementReceipt(
                    OWNER,ref,dept,ticket,selected,item,"a",auth.getPublic(),"c",customer.getPublic(),live,request->
                            com.bkanent.common.authz.HandoffFinalizeCaseEvidence.issueCustomerInquiryItemProof(request,
                                    item.opaqueRef(),"8".repeat(64),"c",customer.getPrivate())));
            assertThat(count("marketing_handoff_customer_supplement_receipt")).isEqualTo(2);
        }
    }

    @Test
    void isolatedMarketingIssuesActualDepartmentCutForFinalizeScope() throws Exception {
        String directory=System.getenv("BK_HANDOFF_REAL_CASE_BRIDGE");
        org.junit.jupiter.api.Assumptions.assumeTrue(directory!=null);
        var bridge=java.nio.file.Path.of(directory);
        boolean assetBridge="1".equals(System.getenv("BK_HANDOFF_CUSTOMER_ASSET_ENUM"));
        var runTime=new java.util.concurrent.atomic.AtomicReference<Instant>();
        var clock=assetBridge?new Clock() {
            @Override public Instant instant() {
                var pinned=runTime.get();
                return pinned==null?Instant.now():pinned;
            }
            @Override public java.time.ZoneId getZone() { return java.time.ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return Clock.fixed(instant(),zone); }
        }:Clock.systemUTC();
        var now=clock.instant();
        var ledger=new MarketingHandoffEvidenceLedger(jdbc,clock);
        ledger.recordCanonical(ASSIGNMENT,0,new MarketingHandoffEvidenceLedger.Subject(100,1,6,406),3,
                "fixture-case-assignment",now.minusSeconds(10),now.plusSeconds(240));
        ledger.recordCanonical(DUTY,0,new MarketingHandoffEvidenceLedger.Subject(100,0,6,406),3,
                "fixture-case-duty",now.minusSeconds(10),now.plusSeconds(240));
        var journal=new MarketingHandoffJointArchive(jdbc,clock);
        MarketingHandoffJointArchive.Ref exact;
        try (var ignored=signed(3,100,MarketingHandoffStation.ASSIGN,105L)) { exact=journal.capture(1).ref(); }
        var authority=java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var isolated=java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var json=new com.fasterxml.jackson.databind.ObjectMapper();
        var source=new MarketingHandoffRecoveryInventory(jdbc,json,clock,"fixture-marketing-case",authority.getPublic(),
                authority.getPrivate(),"unused-agent",isolated.getPublic());
        String finalize=com.bkanent.common.authz.MarketingHandoffOperations.FINALIZE;
        try (var ignored=signed(2,100,finalize,106L)) {
            assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->source.issueDepartmentCase(1,exact));
        }
        writeFinalize(bridge.resolve("marketing-case-public"),
                com.bkanent.common.security.ServiceIdentityCrypto.encodePublicKey(authority.getPublic()));
        readFinalize(bridge.resolve("auth-case-armed"),2400);
        // 只给合成桥冻结签发时点，让跨进程调度不消耗逻辑短票。
        if (assetBridge) runTime.set(Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS));
        Runnable trueSupplementAfterReassign=null;
        Runnable trueListingReviewAfterReassign=null;
        try (var ignored=signed(2,100,finalize,105L)) {
            var proof=source.issueDepartmentCase(1,exact);
            assertThat(proof.scope().archiveVersion()).isEqualTo(exact.version());
            assertThat(proof.scope().department()).isEqualTo(105L);
            writeFinalize(bridge.resolve("marketing-case-proof.json"),json.writeValueAsString(proof));
            if ("1".equals(System.getenv("BK_HANDOFF_JOINT_CASE"))) {
                runRealJointBusinessCase(bridge,clock,source,exact,proof);
            } else {
                var auth=com.bkanent.common.security.ServiceIdentityCrypto.decodePublicKey(readFinalize(bridge.resolve("case-auth-public"),50));
                var permit=json.readValue(readFinalize(bridge.resolve("case-read-permit.json"),50),
                        com.bkanent.common.authz.HandoffFinalizeCaseEvidence.ReadPermit.class);
                boolean enumerateCustomer="1".equals(System.getenv("BK_HANDOFF_CUSTOMER_OPEN_ENUM"));
                boolean customerAssets=assetBridge;
                boolean selected="1".equals(System.getenv("BK_HANDOFF_CUSTOMER_ITEM"));
                com.bkanent.common.authz.HandoffFinalizeCaseEvidence.CustomerInquiryItemRequest exactRead=null;
                if (selected) {
                    var selection=new com.bkanent.common.authz.HandoffFinalizeCaseEvidence.CustomerInquiryItemSelection(
                            99101,92001,"5","OPEN",permit.store().businessDate(),"11".repeat(32));
                    var mismatch=new com.bkanent.common.authz.HandoffFinalizeCaseEvidence.CustomerInquiryItemSelection(
                            99101,92001,"6","OPEN",permit.store().businessDate(),"11".repeat(32));
                    exactRead=source.selectCustomerInquiryEvidence(1,exact,proof,permit,selection,"scope",auth);
                    var wrongRead=source.selectCustomerInquiryEvidence(1,exact,proof,permit,mismatch,"scope",auth);
                    writeFinalize(bridge.resolve("customer-selected-request.json"),json.writeValueAsString(exactRead));
                    writeFinalize(bridge.resolve("customer-wrong-request.json"),json.writeValueAsString(wrongRead));
                }
                boolean five="1".equals(System.getenv("BK_HANDOFF_LISTING_FIVE"));
                boolean pendingItem="1".equals(System.getenv("BK_HANDOFF_LISTING_PENDING_ITEM"));
                boolean pendingReceipt="1".equals(System.getenv("BK_HANDOFF_LISTING_PENDING_RECEIPT"));
                boolean additional="1".equals(System.getenv("BK_HANDOFF_LISTING_ADDITIONAL"));
                for (int i=1;i<=((enumerateCustomer||customerAssets)?0:pendingItem?2:five?("1".equals(System.getenv("BK_HANDOFF_LISTING_DRAFT_ITEMS"))?2:10):additional?4:selected?3:2);i++) {
                    var challenge=java.util.UUID.fromString(readFinalize(bridge.resolve("read-challenge-"+i),50));
                    var actual="1".equals(System.getenv("BK_HANDOFF_CUSTOMER_CASE"))
                            ? source.recheckDepartedCustomerRead(1,exact,proof,permit,challenge,"scope",auth)
                            : five ? source.recheckDepartedListingFiveRead(1,exact,proof,permit,challenge,"scope",auth)
                            : additional ? source.recheckDepartedListingAdditionalRead(1,exact,proof,permit,challenge,"scope",auth)
                                         : source.recheckDepartedListingRead(1,exact,proof,permit,challenge,"scope",auth);
                    writeFinalize(bridge.resolve("read-marketing-"+i+".json"),json.writeValueAsString(actual));
                }
                if (pendingItem) {
                    var listing=com.bkanent.common.security.ServiceIdentityCrypto.decodePublicKey(readFinalize(bridge.resolve("listing-case-public"),4));
                    var total=json.readValue(readFinalize(bridge.resolve("listing-case-proof.json"),4),
                            com.bkanent.common.authz.HandoffFinalizeCaseEvidence.ListingFiveProof.class);
                    String day=permit.store().businessDate();
                    String cutDigest=total.sameSnapshotDigest();
                    var choices=List.of(
                            new com.bkanent.common.authz.HandoffFinalizeCaseEvidence.ListingPendingSigningItemSelection(
                                    "pending-si",91104,"hold-si",1,5,"1".repeat(64),day,cutDigest),
                            new com.bkanent.common.authz.HandoffFinalizeCaseEvidence.ListingPendingSigningItemSelection(
                                    "pending-si",91104,"hold-si",2,5,"1".repeat(64),day,cutDigest),
                            new com.bkanent.common.authz.HandoffFinalizeCaseEvidence.ListingPendingSigningItemSelection(
                                    "sign-correct",91102,"hold-sign",2,5,"1".repeat(64),day,cutDigest),
                            new com.bkanent.common.authz.HandoffFinalizeCaseEvidence.ListingPendingSigningItemSelection(
                                    "pending-di",91105,"hold-di",1,5,"1".repeat(64),day,cutDigest));
                    var file=List.of("request","wrong-revision","returned","other-store");
                    com.bkanent.common.authz.HandoffFinalizeCaseEvidence.ListingPendingSigningItemRequest current=null;
                    for (int i=0;i<(pendingReceipt?1:choices.size());i++) {
                        var item=source.selectPendingSigningEvidence(1,exact,proof,permit,total,choices.get(i),"scope",auth,
                                "fixture-listing-case",listing);
                        if (i==0) current=item;
                        writeFinalize(bridge.resolve("pending-item-"+file.get(i)+".json"),json.writeValueAsString(item));
                    }
                    for (int i=3;i<=(pendingReceipt?4:7);i++) {
                        var challenge=UUID.fromString(readFinalize(bridge.resolve("read-challenge-"+i),4));
                        var checked=source.recheckDepartedListingFiveRead(1,exact,proof,permit,challenge,"scope",auth);
                        writeFinalize(bridge.resolve("read-marketing-"+i+".json"),json.writeValueAsString(checked));
                    }
                    var item=json.readValue(readFinalize(bridge.resolve("pending-item-proof.json"),4),
                            com.bkanent.common.authz.HandoffFinalizeCaseEvidence.ListingPendingSigningItemProof.class);
                    assertThat(com.bkanent.common.authz.HandoffFinalizeCaseEvidence.verifyListingPendingSigningItemProof(proof,permit,current,item,
                            "scope",auth,"fixture-marketing-case",authority.getPublic(),"fixture-listing-case",listing,clock.instant())).isEqualTo(item);
                    assertThat(item.versionDigest()).isNotEqualTo(cutDigest);
                    assertThat(count("marketing_handoff_work_receipt")).isZero();
                    System.out.println("HANDOFF_LISTING_PENDING_SIGNING_MARKETING_EXACT_ITEM_NO_RECEIPT_OK");
                    if (pendingReceipt) {
                        assertThat(nativeDb).isTrue();
                        var original=current;
                        var service=new MarketingHandoffSupplementalReceipt(jdbc,clock);
                        var inputItem=new MarketingHandoffRecoveryInventory.SupplementalItem(
                                MarketingHandoffSupplementalReceipt.LISTING_PENDING_KIND,item.opaqueRef(),item.versionDigest());
                        var command=new MarketingHandoffSupplementalReceipt.Intent(
                                MarketingHandoffRecoveryInventory.listingPendingSupplementVersion(proof.scope(),inputItem),
                                item.opaqueRef(),item.versionDigest(),"true-listing-pending-ack");
                        var attemptNumber=new java.util.concurrent.atomic.AtomicInteger();
                        MarketingHandoffSupplementalReceipt.Reviewer readSource=attempt->{
                            int n=attemptNumber.incrementAndGet();
                            try (var reviewer=signed(2,100,List.of(finalize,AUTHORIZE_WORK_RECEIPT),105L,new byte[0],
                                    "/internal-synthetic/listing-supplement-review",b->{})) {
                                return source.authorizeListingPendingSupplementReceipt(1,exact,proof,permit,total,original,item,
                                        "scope",auth,"fixture-listing-case",listing,fresh->{
                                            try {
                                                writeFinalize(bridge.resolve("pending-item-receipt-request-"+n+".json"),json.writeValueAsString(fresh));
                                                for (int sequence=2+3*n;sequence<=3+3*n;sequence++) {
                                                    var challenge=UUID.fromString(readFinalize(bridge.resolve("read-challenge-"+sequence),4));
                                                    var mark=source.recheckDepartedListingFiveRead(1,exact,proof,permit,challenge,"scope",auth);
                                                    writeFinalize(bridge.resolve("read-marketing-"+sequence+".json"),json.writeValueAsString(mark));
                                                }
                                                return json.readValue(readFinalize(bridge.resolve("pending-item-receipt-proof-"+n+".json"),4),
                                                        com.bkanent.common.authz.HandoffFinalizeCaseEvidence.ListingPendingSigningItemProof.class);
                                            } catch (Exception failed) { throw new IllegalStateException(failed); }
                                        },(challenge,mark)->{
                                            try {
                                                int sequence=4+3*n;
                                                assertThat(challenge).isEqualTo(attempt);
                                                writeFinalize(bridge.resolve("read-challenge-"+sequence),challenge.toString());
                                                writeFinalize(bridge.resolve("read-marketing-"+sequence+".json"),json.writeValueAsString(mark));
                                                return json.readValue(readFinalize(bridge.resolve("read-auth-"+sequence+".json"),4),
                                                        com.bkanent.common.authz.HandoffFinalizeCaseEvidence.LiveCheck.class);
                                            } catch (Exception failed) { throw new IllegalStateException(failed); }
                                        },attempt);
                            }
                        };
                        var first=acceptTrueListingCaseSupplement(service,command,readSource);
                        if ("1".equals(System.getenv("BK_HANDOFF_LISTING_PENDING_REVIEW"))) {
                            var next=new java.util.concurrent.atomic.AtomicInteger(9);
                            var board=source.inspectReadableCaseSourcesWithListingPending(1,exact,proof,permit,total,original,item,
                                    "scope",auth,"fixture-listing-case",listing,fresh->{
                                        try {
                                            writeFinalize(bridge.resolve("pending-item-review-request.json"),json.writeValueAsString(fresh));
                                            for (int seq=8;seq<=9;seq++) {
                                                var challenge=UUID.fromString(readFinalize(bridge.resolve("read-challenge-"+seq),4));
                                                var mark=source.recheckDepartedListingFiveRead(1,exact,proof,permit,challenge,"scope",auth);
                                                writeFinalize(bridge.resolve("read-marketing-"+seq+".json"),json.writeValueAsString(mark));
                                            }
                                            return json.readValue(readFinalize(bridge.resolve("pending-item-review-proof.json"),4),
                                                    com.bkanent.common.authz.HandoffFinalizeCaseEvidence.ListingPendingSigningItemProof.class);
                                        } catch (Exception failed) { throw new IllegalStateException(failed); }
                                    },(challenge,mark)->{
                                        int seq=next.incrementAndGet();
                                        try {
                                            writeFinalize(bridge.resolve("read-challenge-"+seq),challenge.toString());
                                            writeFinalize(bridge.resolve("read-marketing-"+seq+".json"),json.writeValueAsString(mark));
                                            return json.readValue(readFinalize(bridge.resolve("read-auth-"+seq+".json"),4),
                                                    com.bkanent.common.authz.HandoffFinalizeCaseEvidence.LiveCheck.class);
                                        } catch (Exception failed) { throw new IllegalStateException(failed); }
                                    });
                            var listingBoard=materialSource(board,"LISTING_PENDING_SIGNING");
                            assertThat(listingBoard.items()).containsExactly(new MarketingHandoffReceiptAudit.SourceItem(
                                    inputItem.opaqueRef(),inputItem.versionDigest(),true));
                            assertThat(listingBoard.missingRefs()).isEmpty();
                            assertThat(listingBoard.coverage()).isEqualTo(MarketingHandoffReceiptAudit.SourceCoverage.UNPROVEN);
                            assertThat(materialSource(board,"LISTING_OPEN_WORK").items()).isEmpty();
                            assertThat(board.status()).isEqualTo("INCOMPLETE_INVENTORY");
                            assertThat(attemptNumber).hasValue(1);
                            trueListingReviewAfterReassign=()->assertFailure(AuthzErrorCode.CONTEXT_CONFLICT,
                                    ()->source.reviewListingPendingSupplementReceipt(1,exact,proof,permit,total,original,item,
                                            "scope",auth,"fixture-listing-case",listing,q->{throw new AssertionError("改派不得触达 Listing");},
                                            (q,m)->{throw new AssertionError("改派不得触达 Auth");}));
                            System.out.println("HANDOFF_LISTING_PENDING_INDEPENDENT_RECEIPT_REVIEW_PARTIAL_OK");
                            System.out.println("HANDOFF_LISTING_PENDING_CASE_BOARD_REAL_RECEIPT_PARTIAL_OK");
                        } else {
                            assertThat(acceptTrueListingCaseSupplement(service,command,readSource)).isEqualTo(first);
                            assertThat(attemptNumber).hasValue(2);
                        }
                        assertThat(count("marketing_handoff_listing_supplement_receipt")).isEqualTo(1);
                        assertThat(count("marketing_handoff_customer_supplement_receipt")).isZero();
                        assertThat(count("marketing_handoff_work_receipt")).isZero();
                        System.out.println("HANDOFF_LISTING_PENDING_TYPED_ACTUAL_RECEIVER_AND_REVIEWER_OK");
                    }
                } else if (five) {
                    var listing=com.bkanent.common.security.ServiceIdentityCrypto.decodePublicKey(
                            readFinalize(bridge.resolve("listing-case-public"),4));
                    var sealed=json.readValue(readFinalize(bridge.resolve("listing-case-proof.json"),4),
                            com.bkanent.common.authz.HandoffFinalizeCaseEvidence.ListingFiveProof.class);
                    assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->source.recheckDepartedListingAdditionalRead(1,exact,proof,
                            permit,UUID.randomUUID(),"scope",auth));
                    if ("1".equals(System.getenv("BK_HANDOFF_LISTING_PENDING_TRANSFER_BOARD"))) {
                        var overall=new java.util.concurrent.atomic.AtomicInteger();
                        writeFinalize(bridge.resolve("pending-transfer-refresh"),"ready");
                        var renewed=json.readValue(readFinalize(bridge.resolve("pending-transfer-fresh-permit.json"),4),
                                com.bkanent.common.authz.HandoffFinalizeCaseEvidence.ReadPermit.class);
                        assertThat(renewed.nonce()).isNotEqualTo(permit.nonce());
                        assertThat(renewed.store()).isEqualTo(permit.store());
                        var core=new MarketingHandoffRecoveryInventory.ListingEnumerationBoardInput(renewed,sealed,"fixture-listing-case",listing,
                                old->{throw new AssertionError("独立双签不再另走原五类 RPC");},request->{
                            overall.incrementAndGet();
                            try {
                                writeFinalize(bridge.resolve("pending-transfer-board-request.json"),json.writeValueAsString(request));
                                for (int n=3;n<=4;n++) {
                                    var challenge=UUID.fromString(readFinalize(bridge.resolve("read-challenge-"+n),4));
                                    var current=source.recheckDepartedListingFiveRead(1,exact,proof,renewed,challenge,"scope",auth);
                                    writeFinalize(bridge.resolve("read-marketing-"+n+".json"),json.writeValueAsString(current));
                                }
                                return decodePendingTransferFixture(json,readFinalize(bridge.resolve("pending-transfer-board-proof.json"),4),
                                        com.bkanent.common.authz.ListingDraftItemsEvidence.PendingTransferBundle.class);
                            } catch (Exception failed) { throw new IllegalStateException(failed); }
                        });
                        var result=source.inspectUnifiedEnumeratedCaseSources(1,exact,proof,"scope",auth,core,null,null);
                        var item=materialSource(result,"LISTING_PENDING_TRANSFER");
                        assertThat(item.coverage()).isEqualTo(MarketingHandoffReceiptAudit.SourceCoverage.EXACT_ITEMS);
                        assertThat(item.items()).hasSize(1);
                        assertThat(item.missingRefs()).containsExactly(item.items().get(0).opaqueRef());
                        assertThat(materialSource(result,"LISTING_RETURNED_TRANSFER").items()).hasSize(1);
                        assertThat(materialSource(result,"AGENT_RECOVERY").coverage()).isEqualTo(MarketingHandoffReceiptAudit.SourceCoverage.UNPROVEN);
                        assertThat(result.status()).isEqualTo("INCOMPLETE_INVENTORY");
                        assertThat(overall).hasValue(1);
                        assertThat(count("marketing_handoff_listing_supplement_receipt")).isZero();
                        trueListingReviewAfterReassign=()->assertFailure(AuthzErrorCode.CONTEXT_CONFLICT,()->
                                source.inspectUnifiedEnumeratedCaseSources(1,exact,proof,"scope",auth,core,null,null));
                        System.out.println("HANDOFF_LISTING_PENDING_TRANSFER_CASE_BOARD_PARTIAL_OK");
                        if ("1".equals(System.getenv("BK_HANDOFF_PENDING_TRANSFER_REAL_ACK"))) {
                            assertThat(nativeDb).isTrue();
                            var identified=item.items().get(0);
                            var typed=new MarketingHandoffRecoveryInventory.SupplementalItem("LISTING_PENDING_TRANSFER",
                                    identified.opaqueRef(),identified.version());
                            var command=new MarketingHandoffSupplementalReceipt.Intent(
                                    MarketingHandoffRecoveryInventory.listingPendingTransferSupplementVersion(proof.scope(),typed),
                                    identified.opaqueRef(),identified.version(),"real-pending-transfer-receipt");
                            var service=new MarketingHandoffSupplementalReceipt(jdbc,clock);
                            var round=new java.util.concurrent.atomic.AtomicInteger();
                            MarketingHandoffSupplementalReceipt.Reviewer verify=attempt->{
                                int n=round.incrementAndGet();
                                try (var reviewer=signed(2,100,List.of(finalize,AUTHORIZE_WORK_RECEIPT),105L,new byte[0],
                                        "/internal-synthetic/pending-transfer-real-review",ignoredCheck->{})) {
                                    writeFinalize(bridge.resolve("pending-transfer-ack-renew-"+n),"ready");
                                    var receiptPermit=json.readValue(readFinalize(bridge.resolve("pending-transfer-ack-permit-"+n+".json"),4),
                                            com.bkanent.common.authz.HandoffFinalizeCaseEvidence.ReadPermit.class);
                                    assertThat(receiptPermit.store()).isEqualTo(renewed.store());
                                    assertThat(receiptPermit.nonce()).isNotEqualTo(renewed.nonce());
                                    int first=n==1?5:n==2?8:"1".equals(System.getenv("BK_HANDOFF_PENDING_TRANSFER_NATIVE_REVIEW"))?13:11;
                                    return source.authorizeListingPendingTransferSupplement(1,exact,proof,receiptPermit,sealed,
                                            command.itemRef(),command.itemVersion(),attempt,"scope",auth,"fixture-listing-case",listing,
                                            selectedReceipt->{
                                                try {
                                                    writeFinalize(bridge.resolve("pending-transfer-ack-request-"+n+".json"),json.writeValueAsString(selectedReceipt));
                                                    for (int j=first;j<=first+1;j++) {
                                                        var challenge=UUID.fromString(readFinalize(bridge.resolve("read-challenge-"+j),4));
                                                        var live=source.recheckDepartedListingFiveRead(1,exact,proof,receiptPermit,challenge,"scope",auth);
                                                        writeFinalize(bridge.resolve("read-marketing-"+j+".json"),json.writeValueAsString(live));
                                                    }
                                                    if (n==3) {
                                                        var denied=readFinalize(bridge.resolve("pending-transfer-ack-drift-denied"),4);
                                                        if (!AuthzErrorCode.AUTHORIZATION_UNAVAILABLE.name().equals(denied)) throw new AssertionError(denied);
                                                        throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
                                                    }
                                                    return decodePendingTransferFixture(json,readFinalize(bridge.resolve("pending-transfer-ack-proof-"+n+".json"),4),
                                                            com.bkanent.common.authz.ListingDraftItemsEvidence.PendingTransferBundle.class);
                                                } catch (Exception failed) { throw new IllegalStateException(failed); }
                                            },(nonce,live)->{
                                                try {
                                                    writeFinalize(bridge.resolve("read-challenge-"+(first+2)),nonce.toString());
                                                    writeFinalize(bridge.resolve("read-marketing-"+(first+2)+".json"),json.writeValueAsString(live));
                                                    return json.readValue(readFinalize(bridge.resolve("read-auth-"+(first+2)+".json"),4),
                                                            com.bkanent.common.authz.HandoffFinalizeCaseEvidence.LiveCheck.class);
                                                } catch (Exception failed) { throw new IllegalStateException(failed); }
                                            });
                                } catch (AuthzException denied) { throw denied; }
                                catch (InterruptedException failed) { Thread.currentThread().interrupt(); throw new IllegalStateException(failed); }
                                catch (Exception failed) { throw new IllegalStateException(failed); }
                            };
                            var binding=new java.util.concurrent.atomic.AtomicReference<RequestBinding>();
                            try (var receiver=signed(6,100,ACCEPT_WORK_RECEIPT,105L,command.listingPendingTransferBody(),
                                    MarketingHandoffSupplementalReceipt.LISTING_PENDING_TRANSFER_PATH,binding::set)) {
                                var cred=AuthzCanonicalHash.credentialDigest(TOKEN);
                                var ack=service.acceptListingPendingTransfer(command,binding.get(),cred,verify);
                                assertThat(service.acceptListingPendingTransfer(command,binding.get(),cred,verify)).isEqualTo(ack);
                            }
                            if ("1".equals(System.getenv("BK_HANDOFF_PENDING_TRANSFER_NATIVE_REVIEW"))) {
                                // 接手人写完后，独立审核人只读重验同一仍在案的原件和回执。
                                writeFinalize(bridge.resolve("pending-transfer-read-review-renew"),"ready");
                                var reviewPermit=json.readValue(readFinalize(bridge.resolve("pending-transfer-read-review-permit.json"),4),
                                        com.bkanent.common.authz.HandoffFinalizeCaseEvidence.ReadPermit.class);
                                var input=new MarketingHandoffRecoveryInventory.ListingEnumerationBoardInput(reviewPermit,sealed,
                                        "fixture-listing-case",listing,oldRequest->{throw new AssertionError("不单独回用旧五类查询");},request->{
                                            try {
                                                writeFinalize(bridge.resolve("pending-transfer-read-review-request.json"),json.writeValueAsString(request));
                                                for (int n=11;n<=12;n++) {
                                                    var challenge=UUID.fromString(readFinalize(bridge.resolve("read-challenge-"+n),4));
                                                    var live=source.recheckDepartedListingFiveRead(1,exact,proof,reviewPermit,challenge,"scope",auth);
                                                    writeFinalize(bridge.resolve("read-marketing-"+n+".json"),json.writeValueAsString(live));
                                                }
                                                return decodePendingTransferFixture(json,readFinalize(bridge.resolve("pending-transfer-read-review-proof.json"),4),
                                                        com.bkanent.common.authz.ListingDraftItemsEvidence.PendingTransferBundle.class);
                                            } catch (Exception failed) { throw new IllegalStateException(failed); }
                                        });
                                var reviewed=source.inspectUnifiedEnumeratedCaseSources(1,exact,proof,"scope",auth,input,null,null);
                                var received=materialSource(reviewed,"LISTING_PENDING_TRANSFER");
                                assertThat(received.items()).containsExactly(new MarketingHandoffReceiptAudit.SourceItem(
                                        identified.opaqueRef(),identified.version(),true));
                                assertThat(received.missingRefs()).isEmpty();
                                assertThat(reviewed.sources().stream().filter(row->!row.source().equals(received.source())).toList())
                                        .isEqualTo(result.sources().stream().filter(row->!row.source().equals(received.source())).toList());
                                assertThat(reviewed.status()).isEqualTo("INCOMPLETE_INVENTORY");
                                assertThat(count("marketing_handoff_listing_supplement_receipt")).isEqualTo(1);
                                System.out.println("HANDOFF_LISTING_PENDING_TRANSFER_READONLY_MATCHED_ONE_ACK_OK");
                            }
                            boolean drift="1".equals(System.getenv("BK_HANDOFF_PENDING_TRANSFER_ACK_DRIFT"));
                            if (drift) {
                                try (var receiver=signed(6,100,ACCEPT_WORK_RECEIPT,105L,command.listingPendingTransferBody(),
                                        MarketingHandoffSupplementalReceipt.LISTING_PENDING_TRANSFER_PATH,binding::set)) {
                                    assertFailure(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,()->service.acceptListingPendingTransfer(command,
                                            binding.get(),AuthzCanonicalHash.credentialDigest(TOKEN),verify));
                                }
                            }
                            assertThat(round).hasValue(drift?3:2);
                            assertThat(count("marketing_handoff_listing_supplement_receipt")).isEqualTo(1);
                            assertThat(count("marketing_handoff_work_receipt")).isZero();
                            assertThat(count("marketing_handoff_customer_supplement_receipt")).isZero();
                            System.out.println("HANDOFF_LISTING_PENDING_TRANSFER_REAL_RECEIVER_ORIGINAL_ACK_OK");
                        }
                    } else if ("1".equals(System.getenv("BK_HANDOFF_LISTING_FIVE_ITEMS"))) {
                        var overall=new java.util.concurrent.atomic.AtomicInteger();
                        MarketingHandoffRecoveryInventory.ListingFiveItemsReader read=request->{
                            int sample=overall.incrementAndGet();
                            try {
                                writeFinalize(bridge.resolve("all-five-request-"+sample+".json"),json.writeValueAsString(request));
                                for (int n=1+2*sample;n<=2+2*sample;n++) {
                                    var challenge=UUID.fromString(readFinalize(bridge.resolve("read-challenge-"+n),4));
                                    var current=source.recheckDepartedListingFiveRead(1,exact,proof,permit,challenge,"scope",auth);
                                    writeFinalize(bridge.resolve("read-marketing-"+n+".json"),json.writeValueAsString(current));
                                }
                                return json.readValue(readFinalize(bridge.resolve("all-five-proof-"+sample+".json"),4),
                                        com.bkanent.common.authz.ListingDraftItemsEvidence.FiveItemsProof.class);
                            } catch (Exception failed) { throw new IllegalStateException(failed); }
                        };
                        var enumerated=new MarketingHandoffRecoveryInventory.ListingEnumerationBoardInput(permit,sealed,"fixture-listing-case",listing,read);
                        var before=source.inspectUnifiedEnumeratedCaseSources(1,exact,proof,"scope",auth,enumerated,null,null);
                        assertThat(materialSource(before,"AGENT_RECOVERY").coverage()).isEqualTo(MarketingHandoffReceiptAudit.SourceCoverage.UNPROVEN);
                        assertThat(materialSource(before,"LISTING_OPEN_WORK").coverage()).isEqualTo(MarketingHandoffReceiptAudit.SourceCoverage.UNPROVEN);
                        var kinds=List.of("LISTING_PENDING_SIGNING","LISTING_UNSUBMITTED_SIGNING_DRAFT","LISTING_RETURNED_SIGNING",
                                "LISTING_RETURNED_TRANSFER","LISTING_FUTURE_FORMAL_APPOINTMENT");
                        for (var kind:kinds) {
                            var group=materialSource(before,kind);
                            assertThat(group.coverage()).isEqualTo(MarketingHandoffReceiptAudit.SourceCoverage.EXACT_ITEMS);
                            assertThat(group.items()).hasSize(1);
                            assertThat(group.missingRefs()).containsExactly(group.items().get(0).opaqueRef());
                        }
                        var domain=proof.scope();
                        // 合成台账包含一张准确收讫，以及另一人的回执和当前人的错误版本。产品读入口不写。
                        for (int n=0;n<3;n++) {
                            String kind=kinds.get(n);
                            var row=materialSource(before,kind).items().get(0);
                            var item=new MarketingHandoffRecoveryInventory.SupplementalItem(kind,row.opaqueRef(),row.version());
                            String bound=switch(n) {
                                case 0 -> MarketingHandoffRecoveryInventory.listingPendingSupplementVersion(domain,item);
                                case 1 -> MarketingHandoffRecoveryInventory.listingDraftSupplementVersion(domain,item);
                                default -> MarketingHandoffRecoveryInventory.listingReturnedSupplementVersion(domain,item);
                            };
                            jdbc.update("""
                                    INSERT INTO marketing_handoff_listing_supplement_receipt
                                    (company_id,department_id,outgoing_id,receiver_id,reviewer_id,assignment_ref,assignment_version,
                                     duty_version,archive_version,cut_digest,supplement_version,item_ref,item_version,request_key,command_digest,
                                     receipt_ref,received_at,item_kind) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                                    """,domain.company(),domain.department(),domain.outgoing(),n==1?domain.receiver()+2:domain.receiver(),
                                    domain.reviewer(),domain.assignment().toString(),domain.assignmentVersion(),domain.dutyVersion(),
                                    domain.archiveVersion(),domain.cutDigest(),bound,row.opaqueRef(),n==2?"7".repeat(64):row.version(),
                                    "five-test-ledger-"+n,"8".repeat(64),UUID.randomUUID().toString(),java.sql.Timestamp.from(clock.instant()),kind);
                        }
                        var after=source.inspectUnifiedEnumeratedCaseSources(1,exact,proof,"scope",auth,enumerated,null,null);
                        assertThat(materialSource(after,kinds.get(0)).missingRefs()).isEmpty();
                        assertThat(after.sources().stream().filter(row->!row.source().equals(kinds.get(0))).toList())
                                .isEqualTo(before.sources().stream().filter(row->!row.source().equals(kinds.get(0))).toList());
                        assertThat(after.status()).isEqualTo("INCOMPLETE_INVENTORY");
                        assertThat(overall).hasValue(2);
                        if (!"1".equals(System.getenv("BK_HANDOFF_LISTING_FIVE_UNIFIED_ONLY"))) {
                            assertFailure(AuthzErrorCode.CONTEXT_CONFLICT,()->source.inspectCaseListingFiveItems(1,exact,proof,permit,sealed,
                                    "scope",auth,"fixture-listing-case",listing,request->{
                                try {
                                    writeFinalize(bridge.resolve("all-five-drift-request.json"),json.writeValueAsString(request));
                                    var challenge=UUID.fromString(readFinalize(bridge.resolve("read-challenge-7"),4));
                                    var current=source.recheckDepartedListingFiveRead(1,exact,proof,permit,challenge,"scope",auth);
                                    writeFinalize(bridge.resolve("read-marketing-7.json"),json.writeValueAsString(current));
                                    assertThat(readFinalize(bridge.resolve("all-five-drift-denied"),4)).isEqualTo("CONTEXT_CONFLICT");
                                } catch (Exception failed) { throw new IllegalStateException(failed); }
                                throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
                            }));
                            for (int n=8;n<=9;n++) {
                                var challenge=UUID.fromString(readFinalize(bridge.resolve("read-challenge-"+n),4));
                                var current=source.recheckDepartedListingFiveRead(1,exact,proof,permit,challenge,"scope",auth);
                                writeFinalize(bridge.resolve("read-marketing-"+n+".json"),json.writeValueAsString(current));
                            }
                            var emptyCut=json.readValue(readFinalize(bridge.resolve("all-five-empty-cut.json"),4),
                                    com.bkanent.common.authz.HandoffFinalizeCaseEvidence.ListingFiveProof.class);
                            var afterEmpty=source.inspectCaseListingFiveItems(1,exact,proof,permit,emptyCut,"scope",auth,"fixture-listing-case",listing,request->{
                                try {
                                    writeFinalize(bridge.resolve("all-five-empty-request.json"),json.writeValueAsString(request));
                                    for (int n=10;n<=11;n++) {
                                        var challenge=UUID.fromString(readFinalize(bridge.resolve("read-challenge-"+n),4));
                                        var current=source.recheckDepartedListingFiveRead(1,exact,proof,permit,challenge,"scope",auth);
                                        writeFinalize(bridge.resolve("read-marketing-"+n+".json"),json.writeValueAsString(current));
                                    }
                                    return json.readValue(readFinalize(bridge.resolve("all-five-empty-proof.json"),4),
                                            com.bkanent.common.authz.ListingDraftItemsEvidence.FiveItemsProof.class);
                                } catch (Exception failed) { throw new IllegalStateException(failed); }
                            });
                            assertThat(materialSource(afterEmpty,kinds.get(1)).coverage())
                                    .isEqualTo(MarketingHandoffReceiptAudit.SourceCoverage.PROVEN_EMPTY);
                            assertThat(afterEmpty.sources().stream().filter(row->!row.source().equals(kinds.get(1))).toList())
                                    .isEqualTo(after.sources().stream().filter(row->!row.source().equals(kinds.get(1))).toList());
                            var challenge=UUID.fromString(readFinalize(bridge.resolve("read-challenge-12"),4));
                            var stillAuthorized=source.recheckDepartedListingFiveRead(1,exact,proof,permit,challenge,"scope",auth);
                            writeFinalize(bridge.resolve("read-marketing-12.json"),json.writeValueAsString(stillAuthorized));
                            assertThat(readFinalize(bridge.resolve("all-five-cross-store-denied"),4)).isEqualTo("AUTHORIZATION_UNAVAILABLE");
                        }
                        assertThat(count("marketing_handoff_listing_supplement_receipt")).isEqualTo(3);
                        trueListingReviewAfterReassign=()->{
                            assertFailure(AuthzErrorCode.CONTEXT_CONFLICT,()->source.inspectCaseListingFiveItems(1,exact,proof,permit,sealed,
                                    "scope",auth,"fixture-listing-case",listing,q->{throw new AssertionError("案卷改版不得触达 Listing");}));
                        };
                        System.out.println("HANDOFF_LISTING_EXACT_DIFF_FROM_ONE_NATIVE_FIVE_SOURCE_OK");
                    } else if ("1".equals(System.getenv("BK_HANDOFF_LISTING_DRAFT_ITEMS"))) {
                        boolean returned="1".equals(System.getenv("BK_HANDOFF_LISTING_RETURNED_SIGN_ITEMS"));
                        boolean transfer="1".equals(System.getenv("BK_HANDOFF_LISTING_RETURNED_TRANSFER_ITEMS"));
                        boolean appointment="1".equals(System.getenv("BK_HANDOFF_LISTING_FORMAL_APPOINTMENT_ITEMS"));
                        var wrong=appointment?com.bkanent.common.authz.ListingDraftItemsEvidence.formalAppointmentRequest(permit,"9".repeat(64),
                                "fixture-marketing-case",authority.getPrivate()):transfer?com.bkanent.common.authz.ListingDraftItemsEvidence.returnedTransferRequest(permit,"9".repeat(64),
                                "fixture-marketing-case",authority.getPrivate()):returned?com.bkanent.common.authz.ListingDraftItemsEvidence.returnedRequest(permit,"9".repeat(64),
                                "fixture-marketing-case",authority.getPrivate())
                                :com.bkanent.common.authz.ListingDraftItemsEvidence.request(permit,"9".repeat(64),
                                "fixture-marketing-case",authority.getPrivate());
                        var request=appointment?com.bkanent.common.authz.ListingDraftItemsEvidence.formalAppointmentRequest(permit,sealed.sameSnapshotDigest(),
                                "fixture-marketing-case",authority.getPrivate()):transfer?com.bkanent.common.authz.ListingDraftItemsEvidence.returnedTransferRequest(permit,sealed.sameSnapshotDigest(),
                                "fixture-marketing-case",authority.getPrivate()):returned?com.bkanent.common.authz.ListingDraftItemsEvidence.returnedRequest(permit,sealed.sameSnapshotDigest(),
                                "fixture-marketing-case",authority.getPrivate())
                                :com.bkanent.common.authz.ListingDraftItemsEvidence.request(permit,sealed.sameSnapshotDigest(),
                                "fixture-marketing-case",authority.getPrivate());
                        boolean draftReview="1".equals(System.getenv("BK_HANDOFF_LISTING_DRAFT_REVIEW"));
                        int readBase=draftReview?4:5;
                        if (!draftReview) writeFinalize(bridge.resolve("draft-items-wrong.json"),json.writeValueAsString(wrong));
                        writeFinalize(bridge.resolve("draft-items-request.json"),json.writeValueAsString(request));
                        for (int sequence=3;sequence<=readBase;sequence++) {
                            var challenge=UUID.fromString(readFinalize(bridge.resolve("read-challenge-"+sequence),4));
                            var live=source.recheckDepartedListingFiveRead(1,exact,proof,permit,challenge,"scope",auth);
                            writeFinalize(bridge.resolve("read-marketing-"+sequence+".json"),json.writeValueAsString(live));
                        }
                        var rows=json.readValue(readFinalize(bridge.resolve("draft-items-proof.json"),4),
                                com.bkanent.common.authz.ListingDraftItemsEvidence.Proof.class);
                        if (appointment) {
                            assertThat(com.bkanent.common.authz.ListingDraftItemsEvidence.verifyFormalAppointmentProof(proof,permit,sealed,request,rows,
                                    "scope",auth,"fixture-marketing-case",authority.getPublic(),"fixture-listing-case",listing,clock.instant()).items()).hasSize(1);
                            assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->com.bkanent.common.authz.ListingDraftItemsEvidence.verifyReturnedTransferProof(
                                    proof,permit,sealed,request,rows,"scope",auth,"fixture-marketing-case",authority.getPublic(),
                                    "fixture-listing-case",listing,clock.instant()));
                            assertFailure(AuthzErrorCode.EXPIRED,()->com.bkanent.common.authz.ListingDraftItemsEvidence.verifyFormalAppointmentProof(
                                    proof,permit,sealed,request,rows,"scope",auth,"fixture-marketing-case",authority.getPublic(),
                                    "fixture-listing-case",listing,java.time.Instant.ofEpochSecond(permit.expiresAt())));
                            System.out.println("HANDOFF_LISTING_FORMAL_APPOINTMENT_TYPED_PROOF_VERIFIED_OK");
                        } else if (transfer) {
                            assertThat(com.bkanent.common.authz.ListingDraftItemsEvidence.verifyReturnedTransferProof(proof,permit,sealed,request,rows,
                                    "scope",auth,"fixture-marketing-case",authority.getPublic(),"fixture-listing-case",listing,clock.instant()).items()).hasSize(1);
                            assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->com.bkanent.common.authz.ListingDraftItemsEvidence.verifyReturnedProof(
                                    proof,permit,sealed,request,rows,"scope",auth,"fixture-marketing-case",authority.getPublic(),
                                    "fixture-listing-case",listing,clock.instant()));
                            System.out.println("HANDOFF_LISTING_TRANSFER_RETURN_TYPED_PROOF_VERIFIED_OK");
                        } else if (returned) {
                            assertThat(com.bkanent.common.authz.ListingDraftItemsEvidence.verifyReturnedProof(proof,permit,sealed,request,rows,
                                    "scope",auth,"fixture-marketing-case",authority.getPublic(),"fixture-listing-case",listing,clock.instant()).items()).hasSize(1);
                            assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->com.bkanent.common.authz.ListingDraftItemsEvidence.verifyProof(
                                    proof,permit,sealed,request,rows,"scope",auth,"fixture-marketing-case",authority.getPublic(),
                                    "fixture-listing-case",listing,clock.instant()));
                            System.out.println("HANDOFF_LISTING_CURRENT_RETURN_TYPED_PROOF_VERIFIED_OK");
                        } else {
                        assertThat(com.bkanent.common.authz.ListingDraftItemsEvidence.verifyProof(proof,permit,sealed,request,rows,
                                "scope",auth,"fixture-marketing-case",authority.getPublic(),"fixture-listing-case",listing,clock.instant()).items()).hasSize(1);
                        assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->com.bkanent.common.authz.ListingDraftItemsEvidence.verifyProof(
                                proof,permit,sealed,wrong,rows,"scope",auth,"fixture-marketing-case",authority.getPublic(),
                                "fixture-listing-case",listing,clock.instant()));
                        System.out.println("HANDOFF_LISTING_UNSUBMITTED_2330_TYPED_PROOF_VERIFIED_OK");
                        }
                        if ("1".equals(System.getenv("BK_HANDOFF_LISTING_DRAFT_RECEIPT"))) {
                            assertThat(nativeDb).isTrue();
                            var row=rows.items().get(0);
                            var typed=new MarketingHandoffRecoveryInventory.SupplementalItem(
                                    rows.kind(),row.opaqueRef(),row.versionDigest());
                            var command=new MarketingHandoffSupplementalReceipt.Intent(
                                    appointment?MarketingHandoffRecoveryInventory.listingFormalAppointmentSupplementVersion(proof.scope(),typed)
                                            :transfer?MarketingHandoffRecoveryInventory.listingReturnedTransferSupplementVersion(proof.scope(),typed)
                                            :returned?MarketingHandoffRecoveryInventory.listingReturnedSupplementVersion(proof.scope(),typed)
                                            : MarketingHandoffRecoveryInventory.listingDraftSupplementVersion(proof.scope(),typed),
                                    row.opaqueRef(),row.versionDigest(),"true-listing-unsubmitted-draft-ack");
                            var ack=new MarketingHandoffSupplementalReceipt(jdbc,clock);
                            var counter=new java.util.concurrent.atomic.AtomicInteger();
                            MarketingHandoffSupplementalReceipt.Reviewer readDraft=attempt->{
                                int n=counter.incrementAndGet();
                                try (var reviewer=signed(2,100,List.of(finalize,AUTHORIZE_WORK_RECEIPT),105L,new byte[0],
                                        "/internal-synthetic/listing-unsubmitted-draft-review",b->{})) {
                                    MarketingHandoffRecoveryInventory.DraftItemsReader reader=fresh->{
                                                try {
                                                    writeFinalize(bridge.resolve("draft-receipt-request-"+n+".json"),json.writeValueAsString(fresh));
                                                    for (int seq=readBase-2+3*n;seq<=readBase-1+3*n;seq++) {
                                                        var challenge=UUID.fromString(readFinalize(bridge.resolve("read-challenge-"+seq),4));
                                                        var mark=source.recheckDepartedListingFiveRead(1,exact,proof,permit,challenge,"scope",auth);
                                                        writeFinalize(bridge.resolve("read-marketing-"+seq+".json"),json.writeValueAsString(mark));
                                                    }
                                                    return json.readValue(readFinalize(bridge.resolve("draft-receipt-proof-"+n+".json"),4),
                                                            com.bkanent.common.authz.ListingDraftItemsEvidence.Proof.class);
                                                } catch (Exception failed) { throw new IllegalStateException(failed); }
                                            };
                                    MarketingHandoffRecoveryInventory.SupplementalGrantCheck grant=(challenge,mark)->{
                                                try {
                                                    int seq=readBase+3*n;
                                                    writeFinalize(bridge.resolve("read-challenge-"+seq),challenge.toString());
                                                    writeFinalize(bridge.resolve("read-marketing-"+seq+".json"),json.writeValueAsString(mark));
                                                    return json.readValue(readFinalize(bridge.resolve("read-auth-"+seq+".json"),4),
                                                            com.bkanent.common.authz.HandoffFinalizeCaseEvidence.LiveCheck.class);
                                                } catch (Exception failed) { throw new IllegalStateException(failed); }
                                            };
                                    return appointment ? source.authorizeListingFormalAppointmentSupplement(1,exact,proof,permit,sealed,request,rows,row.opaqueRef(),
                                            "scope",auth,"fixture-listing-case",listing,reader,grant,attempt)
                                            : transfer ? source.authorizeListingReturnedTransferSupplement(1,exact,proof,permit,sealed,request,rows,row.opaqueRef(),
                                            "scope",auth,"fixture-listing-case",listing,reader,grant,attempt)
                                            : returned ? source.authorizeListingReturnedSupplement(1,exact,proof,permit,sealed,request,rows,row.opaqueRef(),
                                            "scope",auth,"fixture-listing-case",listing,reader,grant,attempt)
                                            : source.authorizeListingDraftSupplement(1,exact,proof,permit,sealed,request,rows,row.opaqueRef(),
                                                    "scope",auth,"fixture-listing-case",listing,reader,grant,attempt);
                                }
                            };
                            var first=acceptTrueDraftSupplement(ack,command,readDraft,returned,transfer,appointment);
                            if (!draftReview) {
                                assertThat(acceptTrueDraftSupplement(ack,command,readDraft,returned,transfer,appointment)).isEqualTo(first);
                                assertThat(counter).hasValue(2);
                            } else {
                                var number=new java.util.concurrent.atomic.AtomicInteger(readBase+5);
                                var input=new MarketingHandoffRecoveryInventory.ListingDraftBoardInput(permit,sealed,request,rows,row.opaqueRef(),
                                                "fixture-listing-case",listing,fresh->{
                                                    try {
                                                        writeFinalize(bridge.resolve("draft-review-request.json"),json.writeValueAsString(fresh));
                                                        for (int seq=readBase+4;seq<=readBase+5;seq++) {
                                                            var challenge=UUID.fromString(readFinalize(bridge.resolve("read-challenge-"+seq),4));
                                                            var mark=source.recheckDepartedListingFiveRead(1,exact,proof,permit,challenge,"scope",auth);
                                                            writeFinalize(bridge.resolve("read-marketing-"+seq+".json"),json.writeValueAsString(mark));
                                                        }
                                                        return json.readValue(readFinalize(bridge.resolve("draft-review-proof.json"),4),
                                                                com.bkanent.common.authz.ListingDraftItemsEvidence.Proof.class);
                                                    } catch (Exception failed) { throw new IllegalStateException(failed); }
                                                },(challenge,mark)->{
                                                    try {
                                                        int seq=number.incrementAndGet();
                                                        writeFinalize(bridge.resolve("read-challenge-"+seq),challenge.toString());
                                                        writeFinalize(bridge.resolve("read-marketing-"+seq+".json"),json.writeValueAsString(mark));
                                                        return json.readValue(readFinalize(bridge.resolve("read-auth-"+seq+".json"),4),
                                                                com.bkanent.common.authz.HandoffFinalizeCaseEvidence.LiveCheck.class);
                                                    } catch (Exception failed) { throw new IllegalStateException(failed); }
                                                });
                                var reviewed=source.inspectUnifiedCaseSourceBoard(1,exact,proof,"scope",auth,null,null,null,
                                        returned||transfer||appointment?null:input,returned?input:null,transfer?input:null,appointment?input:null);
                                var draftRow=materialSource(reviewed,typed.kind());
                                assertThat(draftRow.items()).containsExactly(new MarketingHandoffReceiptAudit.SourceItem(
                                        row.opaqueRef(),row.versionDigest(),true));
                                assertThat(draftRow.missingRefs()).isEmpty();
                                assertThat(draftRow.coverage()).isEqualTo(MarketingHandoffReceiptAudit.SourceCoverage.UNPROVEN);
                                assertThat(reviewed.status()).isEqualTo("INCOMPLETE_INVENTORY");
                                assertThat(counter).hasValue(1);
                                System.out.println(appointment?"HANDOFF_LISTING_FORMAL_APPOINTMENT_FRESH_REVIEW_SINGLE_2490_BOARD_PARTIAL_OK"
                                        :transfer?"HANDOFF_LISTING_TRANSFER_RETURN_FRESH_REVIEW_SINGLE_2480_BOARD_PARTIAL_OK"
                                        :returned?"HANDOFF_LISTING_RETURN_FRESH_REVIEW_SINGLE_2470_BOARD_PARTIAL_OK"
                                        :"HANDOFF_LISTING_DRAFT_FRESH_REVIEW_SINGLE_2450_BOARD_PARTIAL_OK");
                            }
                            var badType=assertThrows(org.springframework.dao.DataAccessException.class,()->jdbc.update(
                                    "UPDATE marketing_handoff_listing_supplement_receipt SET item_kind='UNKNOWN_LISTING_WORK'"));
                            assertThat(((java.sql.SQLException)badType.getMostSpecificCause()).getErrorCode()).isEqualTo(3819);
                            assertThat(jdbc.queryForObject("SELECT item_kind FROM marketing_handoff_listing_supplement_receipt",String.class))
                                    .isEqualTo(typed.kind());
                            assertThat(count("marketing_handoff_listing_supplement_receipt")).isEqualTo(1);
                            assertThat(count("marketing_handoff_customer_supplement_receipt")).isZero();
                            trueListingReviewAfterReassign=()->{
                                try (var reviewer=signed(2,100,List.of(finalize,AUTHORIZE_WORK_RECEIPT),105L,new byte[0],
                                        "/internal-synthetic/listing-unsubmitted-draft-review",b->{})) {
                                    MarketingHandoffRecoveryInventory.DraftItemsReader blocked=q->{throw new AssertionError("改派不得触达 Listing");};
                                    MarketingHandoffRecoveryInventory.SupplementalGrantCheck blockedGrant=(q,m)->{
                                        throw new AssertionError("改派不得触达 Auth");
                                    };
                                    assertFailure(AuthzErrorCode.CONTEXT_CONFLICT,()->{
                                        if (appointment) source.authorizeListingFormalAppointmentSupplement(1,exact,proof,permit,sealed,request,rows,
                                                row.opaqueRef(),"scope",auth,"fixture-listing-case",listing,blocked,blockedGrant,UUID.randomUUID());
                                        else if (transfer) source.authorizeListingReturnedTransferSupplement(1,exact,proof,permit,sealed,request,rows,
                                                row.opaqueRef(),"scope",auth,"fixture-listing-case",listing,blocked,blockedGrant,UUID.randomUUID());
                                        else if (returned) source.authorizeListingReturnedSupplement(1,exact,proof,permit,sealed,request,rows,
                                                row.opaqueRef(),"scope",auth,"fixture-listing-case",listing,blocked,blockedGrant,UUID.randomUUID());
                                        else source.authorizeListingDraftSupplement(1,exact,proof,permit,sealed,request,rows,
                                                row.opaqueRef(),"scope",auth,"fixture-listing-case",listing,blocked,blockedGrant,UUID.randomUUID());
                                    });
                                }
                            };
                            System.out.println(appointment?"HANDOFF_LISTING_FORMAL_APPOINTMENT_REAL_TYPED_ACK_REPLAY_OK"
                                    :transfer?"HANDOFF_LISTING_RETURNED_TRANSFER_REAL_TYPED_ACK_REPLAY_OK"
                                    :returned?"HANDOFF_LISTING_RETURNED_SIGNING_REAL_TYPED_ACK_REPLAY_OK"
                                    :"HANDOFF_LISTING_UNSUBMITTED_DRAFT_REAL_2450_ACK_REPLAY_OK");
                        }
                    } else {
                    // 本轮直达诊断消费，独立 proof 消费已另验；不串跑两个消费以延长真实短票。
                    var customerKey=isolated.getPublic();
                    var diag=source.diagnoseCaseDomains(1,exact,proof,
                            new MarketingHandoffRecoveryInventory.CaseDomainInputs(null,null,null,
                                    new MarketingHandoffRecoveryInventory.DiagnosticFive(permit,sealed)),
                            new MarketingHandoffRecoveryInventory.BusinessTrust("scope",auth,"fixture-listing-case",listing,
                                    "unused-customer",customerKey),(domain,challenge,mark)->{
                                assertThat(domain).isEqualTo(MarketingHandoffRecoveryInventory.CaseDomain.LISTING_FIVE_COMMON_CUT);
                                try {
                                    writeFinalize(bridge.resolve("read-challenge-11"),challenge.toString());
                                    writeFinalize(bridge.resolve("read-marketing-11.json"),json.writeValueAsString(mark));
                                    return json.readValue(readFinalize(bridge.resolve("read-auth-11.json"),4),
                                            com.bkanent.common.authz.HandoffFinalizeCaseEvidence.LiveCheck.class);
                                } catch (Exception failed) { throw new IllegalStateException(failed); }
                            },null);
                    assertThat(diag.status()).isEqualTo("INCOMPLETE_INVENTORY");
                    assertThat(diag.domains()).containsEntry(MarketingHandoffRecoveryInventory.CaseDomain.LISTING_FIVE_COMMON_CUT,
                            MarketingHandoffRecoveryInventory.DomainState.VERIFIED_PARTIAL);
                    assertThat(diag.blockers()).doesNotContain(MarketingHandoffRecoveryInventory.CaseBlocker.LISTING_COMMON_SNAPSHOT_UNPROVEN)
                            .contains(MarketingHandoffRecoveryInventory.CaseBlocker.ALL_OPEN_WORK_SOURCES_UNPROVEN,
                                    MarketingHandoffRecoveryInventory.CaseBlocker.COMPLETE_ITEMIZED_RECEIPTS_UNPROVEN,
                                    MarketingHandoffRecoveryInventory.CaseBlocker.FORMAL_SUCCESSION_UNVERIFIED);
                    System.out.println("HANDOFF_LISTING_FIVE_ONLY_RELIEVES_LOCAL_CUT_BLOCKER_OK");
                    }
                }
                if (additional) {
                    var listing=com.bkanent.common.security.ServiceIdentityCrypto.decodePublicKey(
                            readFinalize(bridge.resolve("listing-case-public"),4));
                    var additionalProof=json.readValue(readFinalize(bridge.resolve("listing-case-proof.json"),4),
                            com.bkanent.common.authz.HandoffFinalizeCaseEvidence.ListingAdditionalProof.class);
                    assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->source.recheckDepartedListingRead(1,exact,proof,permit,
                            UUID.randomUUID(),"scope",auth));
                    var result=source.inspectListingAdditionalEvidence(1,exact,proof,permit,additionalProof,"scope",auth,
                            "fixture-listing-case",listing,(challenge,mark)->{
                                try {
                                    writeFinalize(bridge.resolve("read-challenge-5"),challenge.toString());
                                    writeFinalize(bridge.resolve("read-marketing-5.json"),json.writeValueAsString(mark));
                                    return json.readValue(readFinalize(bridge.resolve("read-auth-5.json"),4),
                                            com.bkanent.common.authz.HandoffFinalizeCaseEvidence.LiveCheck.class);
                                } catch (Exception failed) { throw new IllegalStateException(failed); }
                            });
                    assertThat(result.coverage()).isEqualTo("PARTIAL_LISTING_PENDING_SIGNING_AND_FORMAL_APPOINTMENT");
                    assertThat(result.digest()).matches("[a-f0-9]{64}");
                    System.out.println("HANDOFF_LISTING_ADDITIONAL_MARKETING_SAME_CASE_PARTIAL_OK");
                    var key=KeyPairGenerator.getInstance("Ed25519").generateKeyPair().getPublic();
                    var domains=source.diagnoseCaseDomains(1,exact,proof,
                            new MarketingHandoffRecoveryInventory.CaseDomainInputs(null,
                                    new MarketingHandoffRecoveryInventory.DiagnosticAdditional(permit,additionalProof),null),
                            new MarketingHandoffRecoveryInventory.BusinessTrust("scope",auth,"fixture-listing-case",listing,"unused-customer",key),
                            (domain,challenge,mark)->{
                                assertThat(domain).isEqualTo(MarketingHandoffRecoveryInventory.CaseDomain.LISTING_ADDITIONAL_TWO);
                                try {
                                    writeFinalize(bridge.resolve("read-challenge-6"),challenge.toString());
                                    writeFinalize(bridge.resolve("read-marketing-6.json"),json.writeValueAsString(mark));
                                    return json.readValue(readFinalize(bridge.resolve("read-auth-6.json"),4),
                                            com.bkanent.common.authz.HandoffFinalizeCaseEvidence.LiveCheck.class);
                                } catch (Exception failed) { throw new IllegalStateException(failed); }
                            },null);
                    assertThat(domains.status()).isEqualTo("INCOMPLETE_INVENTORY");
                    assertThat(domains.domains()).containsEntry(MarketingHandoffRecoveryInventory.CaseDomain.LISTING_ADDITIONAL_TWO,
                            MarketingHandoffRecoveryInventory.DomainState.VERIFIED_PARTIAL);
                    assertThat(domains.domains().values()).containsExactlyInAnyOrder(
                            MarketingHandoffRecoveryInventory.DomainState.VERIFIED_PARTIAL,MarketingHandoffRecoveryInventory.DomainState.UNPROVEN,
                            MarketingHandoffRecoveryInventory.DomainState.UNPROVEN,MarketingHandoffRecoveryInventory.DomainState.UNPROVEN,
                            MarketingHandoffRecoveryInventory.DomainState.UNPROVEN);
                    assertThat(domains.blockers()).contains(MarketingHandoffRecoveryInventory.CaseBlocker.LISTING_COMMON_SNAPSHOT_UNPROVEN,
                            MarketingHandoffRecoveryInventory.CaseBlocker.COMPLETE_ITEMIZED_RECEIPTS_UNPROVEN,
                            MarketingHandoffRecoveryInventory.CaseBlocker.FORMAL_SUCCESSION_UNVERIFIED);
                    System.out.println("HANDOFF_REAL_PARTIAL_DIAGNOSTIC_DOES_NOT_MERGE_CUTS_OK");
                }
                if (customerAssets) {
                    boolean moved="1".equals(System.getenv("BK_HANDOFF_CUSTOMER_ASSET_MOVE"));
                    var customerKey=com.bkanent.common.security.ServiceIdentityCrypto.decodePublicKey(
                            readFinalize(bridge.resolve("customer-case-public"),4));
                    var requestNumber=new java.util.concurrent.atomic.AtomicInteger();
                    MarketingHandoffRecoveryInventory.CustomerEnumerationReader nativeRead=request->{
                        boolean missing=requestNumber.getAndIncrement()>0;
                        try {
                            if (missing) readFinalize(bridge.resolve("customer-assets-source-missing"),4);
                            writeFinalize(bridge.resolve(missing?"customer-assets-invalid-request.json":"customer-assets-request.json"),
                                    json.writeValueAsString(request));
                            for (int i=missing?3:1;i<=(missing?3:2);i++) {
                                var challenge=UUID.fromString(readFinalize(bridge.resolve("read-challenge-"+i),16));
                                var checked=moved?source.recheckMovedCustomerAssetRead(1,exact,proof,permit,challenge,"scope",auth)
                                        :source.recheckDepartedCustomerRead(1,exact,proof,permit,challenge,"scope",auth);
                                writeFinalize(bridge.resolve("read-marketing-"+i+".json"),json.writeValueAsString(checked));
                            }
                            if (missing) {
                                assertThat(readFinalize(bridge.resolve("customer-assets-invalid-denied"),16)).isEqualTo("AUTHORIZATION_UNAVAILABLE");
                                throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
                            }
                            return json.readValue(readFinalize(bridge.resolve("customer-assets-proof.json"),16),
                                    com.bkanent.common.authz.HandoffFinalizeCaseEvidence.CustomerOpenInquiryProof.class);
                        } catch (AuthzException refused) { throw refused; }
                        catch (Exception failed) { throw new IllegalStateException(failed); }
                    };
                    var input=new MarketingHandoffRecoveryInventory.CustomerEnumerationBoardInput(permit,"fixture-customer-case",customerKey,nativeRead);
                    if (moved) {
                        assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->source.inspectCaseCustomerOpenInquiryAssets(1,exact,proof,
                                permit,"scope",auth,"fixture-customer-case",customerKey,ignoredRequest->{throw new AssertionError("旧离职读不得触及调店来源");}));
                        var old=proof.scope();
                        var other=com.bkanent.common.authz.HandoffFinalizeCaseEvidence.issueDepartment(new com.bkanent.common.authz.HandoffFinalizeCaseEvidence.Case(old.company(),old.department(),
                                old.outgoing(),old.receiver(),old.reviewer(),old.assigner(),old.assignment(),old.assignmentVersion(),old.dutyVersion(),
                                old.archiveVersion()+1,old.cutDigest(),old.nonce(),old.issuedAt(),old.expiresAt()),"fixture-marketing-case",authority.getPrivate());
                        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT,()->source.inspectMovedCaseCustomerOpenInquiryAssets(1,exact,other,permit,
                                "scope",auth,"fixture-customer-case",customerKey,ignoredRequest->{throw new AssertionError("移用案版不得触及来源");}));
                    }
                    var board=moved?source.inspectMovedCaseCustomerOpenInquiryAssets(1,exact,proof,permit,"scope",auth,"fixture-customer-case",customerKey,nativeRead)
                            :source.inspectUnifiedEnumeratedBusinessSources(1,exact,proof,"scope",auth,null,input,null,true);
                    var asset=materialSource(board,"CUSTOMER_OPEN_INQUIRY_ORIGINAL_ASSET");
                    assertThat(asset.coverage()).isEqualTo(MarketingHandoffReceiptAudit.SourceCoverage.UNPROVEN);
                    assertThat(asset.items()).hasSize(1);
                    assertThat(asset.missingRefs()).containsExactly(asset.items().get(0).opaqueRef());
                    assertThat(board.status()).isEqualTo("INCOMPLETE_INVENTORY");
                    assertThat(materialSource(board,"CUSTOMER_OPEN_WORK").coverage()).isEqualTo(MarketingHandoffReceiptAudit.SourceCoverage.UNPROVEN);
                    if (moved) {
                        assertFailure(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,()->source.inspectMovedCaseCustomerOpenInquiryAssets(
                                1,exact,proof,permit,"scope",auth,"fixture-customer-case",customerKey,nativeRead));
                    } else assertFailure(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,()->source.inspectUnifiedEnumeratedBusinessSources(
                            1,exact,proof,"scope",auth,null,input,null,true));
                    assertThat(count("marketing_handoff_customer_supplement_receipt")).isZero();
                    assertThat(count("marketing_handoff_work_receipt")).isZero();
                    System.out.println("HANDOFF_CUSTOMER_ORIGINAL_ASSET_EXISTING_CASE_BOARD_INCOMPLETE_OK");
                    if (moved) System.out.println("HANDOFF_MARKETING_ACTIVE_STORE_MOVE_ASSET_CASE_STILL_INCOMPLETE_OK");
                } else if (enumerateCustomer) {
                    assertThat(nativeDb).isTrue();
                    var customerKey=com.bkanent.common.security.ServiceIdentityCrypto.decodePublicKey(
                            readFinalize(bridge.resolve("customer-case-public"),4));
                    var rounds=new java.util.concurrent.atomic.AtomicInteger();
                    MarketingHandoffRecoveryInventory.CustomerEnumerationReader nativeRead=request->{
                        int currentRound=rounds.incrementAndGet();
                        try {
                            writeFinalize(bridge.resolve("customer-open-request-"+currentRound+".json"),json.writeValueAsString(request));
                            for (int step=currentRound*2-1;step<=currentRound*2;step++) {
                                var challenge=UUID.fromString(readFinalize(bridge.resolve("read-challenge-"+step),16));
                                var checked=source.recheckDepartedCustomerRead(1,exact,proof,permit,challenge,"scope",auth);
                                writeFinalize(bridge.resolve("read-marketing-"+step+".json"),json.writeValueAsString(checked));
                            }
                            return json.readValue(readFinalize(bridge.resolve("customer-open-proof-"+currentRound+".json"),16),
                                    com.bkanent.common.authz.HandoffFinalizeCaseEvidence.CustomerOpenInquiryProof.class);
                        } catch (Exception failed) { throw new IllegalStateException(failed); }
                    };
                    var input=new MarketingHandoffRecoveryInventory.CustomerEnumerationBoardInput(permit,"fixture-customer-case",customerKey,nativeRead);
                    var open=source.inspectUnifiedEnumeratedBusinessSources(1,exact,proof,"scope",auth,null,input,null);
                    var group=materialSource(open,"CUSTOMER_OPEN_INQUIRY");
                    assertThat(group.items()).hasSize(2);
                    assertThat(group.missingRefs()).hasSize(2);
                    var scope=proof.scope();
                    for (int j=0;j<2;j++) {
                        var item=group.items().get(j);
                        String fingerprint=MarketingHandoffRecoveryInventory.customerSupplementVersion(scope,item.opaqueRef(),item.version());
                        jdbc.update("""
                                INSERT INTO marketing_handoff_customer_supplement_receipt
                                (company_id,department_id,outgoing_id,receiver_id,reviewer_id,assignment_ref,assignment_version,
                                 duty_version,archive_version,cut_digest,supplement_version,item_ref,item_version,request_key,command_digest,
                                 receipt_ref,received_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                                """,scope.company(),scope.department(),scope.outgoing(),j==0?scope.receiver():scope.receiver()+2,scope.reviewer(),
                                scope.assignment().toString(),scope.assignmentVersion(),scope.dutyVersion(),scope.archiveVersion(),scope.cutDigest(),
                                fingerprint,item.opaqueRef(),item.version(),"customer-open-enum-fixture-"+j,"8".repeat(64),UUID.randomUUID().toString(),
                                java.sql.Timestamp.from(clock.instant()));
                    }
                    var received=source.inspectUnifiedEnumeratedBusinessSources(1,exact,proof,"scope",auth,null,input,null);
                    assertThat(materialSource(received,"CUSTOMER_OPEN_INQUIRY").missingRefs()).containsExactly(group.items().get(1).opaqueRef());
                    var empty=source.inspectCaseCustomerOpenInquiries(1,exact,proof,permit,"scope",auth,"fixture-customer-case",customerKey,nativeRead);
                    assertThat(materialSource(empty,"CUSTOMER_OPEN_INQUIRY").coverage()).isEqualTo(MarketingHandoffReceiptAudit.SourceCoverage.PROVEN_EMPTY);
                    assertThat(materialSource(empty,"CUSTOMER_OPEN_INQUIRY").items()).isEmpty();
                    assertThat(empty.sources().stream().filter(row->!"CUSTOMER_OPEN_INQUIRY".equals(row.source())).toList())
                            .isEqualTo(open.sources().stream().filter(row->!"CUSTOMER_OPEN_INQUIRY".equals(row.source())).toList());
                    assertThat(empty.status()).isEqualTo("INCOMPLETE_INVENTORY");
                    assertFailure(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,()->source.inspectCaseCustomerOpenInquiries(1,exact,proof,permit,
                            "scope",auth,"fixture-customer-case",customerKey,request->{
                                try {
                                    writeFinalize(bridge.resolve("customer-open-invalid-request.json"),json.writeValueAsString(request));
                                    var mark=UUID.fromString(readFinalize(bridge.resolve("read-challenge-7"),16));
                                    var checked=source.recheckDepartedCustomerRead(1,exact,proof,permit,mark,"scope",auth);
                                    writeFinalize(bridge.resolve("read-marketing-7.json"),json.writeValueAsString(checked));
                                    assertThat(readFinalize(bridge.resolve("customer-open-invalid-denied"),16)).isEqualTo("AUTHORIZATION_UNAVAILABLE");
                                } catch (Exception failed) { throw new IllegalStateException(failed); }
                                throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
                            }));
                    trueSupplementAfterReassign=()->assertFailure(AuthzErrorCode.CONTEXT_CONFLICT,()->source.inspectCaseCustomerOpenInquiries(1,exact,proof,
                            permit,"scope",auth,"fixture-customer-case",customerKey,request->{throw new AssertionError("旧案不可触达Customer");}));
                    System.out.println("HANDOFF_CUSTOMER_OPEN_ENUM_EXACT_DIFF_AND_PROVEN_EMPTY_OK");
                } else if (selected) {
                    var picked=json.readValue(readFinalize(bridge.resolve("customer-case-proof.json"),4),
                            com.bkanent.common.authz.HandoffFinalizeCaseEvidence.CustomerInquiryItemProof.class);
                    var customer=com.bkanent.common.security.ServiceIdentityCrypto.decodePublicKey(
                            readFinalize(bridge.resolve("customer-case-public"),4));
                    var exactItem=exactRead;
                    var view=source.previewCustomerSupplement(1,exact,proof,permit,exactItem,picked,"scope",auth,
                            "fixture-customer-case",customer,(challenge,mark)->{
                                try {
                                    writeFinalize(bridge.resolve("read-challenge-4"),challenge.toString());
                                    writeFinalize(bridge.resolve("read-marketing-4.json"),json.writeValueAsString(mark));
                                    return json.readValue(readFinalize(bridge.resolve("read-auth-4.json"),4),
                                            com.bkanent.common.authz.HandoffFinalizeCaseEvidence.LiveCheck.class);
                                } catch (Exception failed) { throw new IllegalStateException(failed); }
                            });
                    assertThat(view.coverage()).isEqualTo("PARTIAL");
                    assertThat(view.version()).matches("[a-f0-9]{64}");
                    assertThat(view.items()).containsExactly(new MarketingHandoffRecoveryInventory.SupplementalItem(
                            "CUSTOMER_OPEN_INQUIRY",picked.opaqueRef(),picked.versionDigest()));
                    var payload=json.valueToTree(view);
                    assertThat(payload.get("items").get(0).properties()).hasSize(3);
                    assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->source.previewCustomerSupplement(1,exact,proof,permit,
                            exactItem,picked,"scope",auth,"fixture-customer-case",isolated.getPublic(),(a,b)->{
                                throw new AssertionError("伪造来源不能触发实时复核");
                            }));
                    if ("1".equals(System.getenv("BK_HANDOFF_CUSTOMER_RECEIPT"))) {
                        assertThat(nativeDb).isTrue();
                        var ack=new MarketingHandoffSupplementalReceipt(jdbc,clock);
                        var command=new MarketingHandoffSupplementalReceipt.Intent(view.version(),picked.opaqueRef(),
                                picked.versionDigest(),"real-case-supplement");
                        var changed=new MarketingHandoffSupplementalReceipt.Intent(view.version(),picked.opaqueRef(),
                                "3".repeat(64),"real-case-supplement");
                        var next=new java.util.concurrent.atomic.AtomicInteger(4);
                        var approve=new java.util.concurrent.atomic.AtomicBoolean(true);
                        MarketingHandoffRecoveryInventory.SupplementalGrantCheck actualLive=(challenge,mark)->{
                            if (!approve.get()) throw new AssertionError("旧案不得打开跨域查询");
                            int sequence=next.incrementAndGet();
                            try {
                                var path=bridge.resolve("read-challenge-"+sequence);
                                if (!java.nio.file.Files.isRegularFile(path)) writeFinalize(path,challenge.toString());
                                else assertThat(readFinalize(path,4)).isEqualTo(challenge.toString());
                                writeFinalize(bridge.resolve("read-marketing-"+sequence+".json"),json.writeValueAsString(mark));
                                return json.readValue(readFinalize(bridge.resolve("read-auth-"+sequence+".json"),4),
                                        com.bkanent.common.authz.HandoffFinalizeCaseEvidence.LiveCheck.class);
                            } catch (Exception failed) { throw new IllegalStateException(failed); }
                        };
                        MarketingHandoffSupplementalReceipt.Reviewer sourceNow=attempt->{
                            try (var reviewer=signed(2,100,List.of(finalize,AUTHORIZE_WORK_RECEIPT),105L,new byte[0],
                                    "/internal-synthetic/supplement-review",b->{})) {
                                return source.authorizeCustomerSupplementReceipt(1,exact,proof,permit,exactItem,picked,"scope",auth,
                                        "fixture-customer-case",customer,actualLive,attempt);
                            }
                        };
                        var unusable=new java.util.concurrent.atomic.AtomicReference<RequestBinding>();
                        try (var receiver=signed(6,100,ACCEPT_WORK_RECEIPT,105L,command.body(),
                                MarketingHandoffSupplementalReceipt.PATH,unusable::set)) {
                            assertFailure(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,()->ack.accept(command,unusable.get(),
                                    AuthzCanonicalHash.credentialDigest(TOKEN),null));
                            assertThat(count("marketing_handoff_customer_supplement_receipt")).isZero();
                        }
                        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT,()->acceptTrueCaseSupplement(ack,changed,sourceNow));
                        var receipt=acceptTrueCaseSupplement(ack,command,sourceNow);
                        assertThat(acceptTrueCaseSupplement(ack,command,sourceNow)).isEqualTo(receipt);
                        assertThat(count("marketing_handoff_customer_supplement_receipt")).isEqualTo(1);
                        assertThat(count("marketing_handoff_work_receipt")).isZero();
                        MarketingHandoffRecoveryInventory.SupplementalItemReader refresh=request->{
                            try {
                                writeFinalize(bridge.resolve("customer-review-selected.json"),json.writeValueAsString(request));
                                for (int i=8;i<=9;i++) {
                                    var challenge=UUID.fromString(readFinalize(bridge.resolve("read-challenge-"+i),4));
                                    var mark=source.recheckDepartedCustomerRead(1,exact,proof,permit,challenge,"scope",auth);
                                    actualLive.confirm(challenge,mark);
                                }
                                return json.readValue(readFinalize(bridge.resolve("customer-review-proof.json"),4),
                                        com.bkanent.common.authz.HandoffFinalizeCaseEvidence.CustomerInquiryItemProof.class);
                            } catch (Exception failed) { throw new IllegalStateException(failed); }
                        };
                        var board=source.inspectCaseSourceSupplements(1,exact,proof,"scope",auth,null,
                                new MarketingHandoffRecoveryInventory.CustomerBoardInput(permit,exactItem,picked,
                                        "fixture-customer-case",customer,refresh,actualLive));
                        var customerRow=materialSource(board,"CUSTOMER_OPEN_INQUIRY");
                        assertThat(customerRow.coverage()).isEqualTo(MarketingHandoffReceiptAudit.SourceCoverage.UNPROVEN);
                        assertThat(customerRow.items()).containsExactly(new MarketingHandoffReceiptAudit.SourceItem(
                                view.items().get(0).opaqueRef(),view.items().get(0).versionDigest(),true));
                        assertThat(customerRow.missingRefs()).isEmpty();
                        assertThat(board.status()).isEqualTo("INCOMPLETE_INVENTORY");
                        assertThat(materialSource(board,"CUSTOMER_OPEN_WORK").items()).isEmpty();
                        assertThat(materialSource(board,"LISTING_OPEN_WORK").items()).isEmpty();
                        System.out.println("HANDOFF_CUSTOMER_OPEN_INQUIRY_CASE_BOARD_REAL_RECEIPT_PARTIAL_OK");
                        assertFailure(AuthzErrorCode.PERMISSION_DENIED,()->source.reviewCustomerSupplementReceipt(
                                1,exact,proof,permit,exactItem,picked,"scope",auth,"fixture-customer-case",isolated.getPublic(),actualLive,refresh));
                        approve.set(false);
                        // 留给尾段真改派复核：旧版必须在任何源调用前拒绝。
                        trueSupplementAfterReassign=()->{
                            assertFailure(AuthzErrorCode.CONTEXT_CONFLICT,()->acceptTrueCaseSupplement(ack,command,sourceNow));
                            assertFailure(AuthzErrorCode.CONTEXT_CONFLICT,()->source.reviewCustomerSupplementReceipt(
                                    1,exact,proof,permit,exactItem,picked,"scope",auth,"fixture-customer-case",customer,actualLive,refresh));
                        };
                        System.out.println("HANDOFF_CUSTOMER_SUPPLEMENT_ACTUAL_PARTIAL_RECEIPT_REVIEW_OK");
                    }
                    System.out.println("HANDOFF_CUSTOMER_SUPPLEMENT_PARTIAL_PREVIEW_LIVE_NO_FINALIZATION_OK");
                }

            }
            assertThat(readFinalize(bridge.resolve("auth-case-complete"),30)).isEqualTo("范围通过，不办结");
            source.requireDepartmentCaseCurrent(1,exact,proof);
            assertThat(new MarketingHandoffReceiptAudit(jdbc,clock).inspectBeforeFinalize(1,exact)).isEqualTo(INCOMPLETE_INVENTORY);
            ledger.recordCanonical(ASSIGNMENT,proof.scope().assignmentVersion(),new MarketingHandoffEvidenceLedger.Subject(100,1,6,406),3,
                    "fixture-case-reassigned",now.minusSeconds(5),now.plusSeconds(200));
            assertFailure(AuthzErrorCode.CONTEXT_CONFLICT,()->source.requireDepartmentCaseCurrent(1,exact,proof));
            if ("1".equals(System.getenv("BK_HANDOFF_LISTING_PENDING_RECEIPT"))) {
                if (trueListingReviewAfterReassign!=null) trueListingReviewAfterReassign.run();
                assertThat(count("marketing_handoff_listing_supplement_receipt")).isEqualTo(1);
                writeFinalize(bridge.resolve("listing-pending-receipt-complete"),"已收讫，未批准未办结");
            }
            if ("1".equals(System.getenv("BK_HANDOFF_LISTING_DRAFT_RECEIPT"))) {
                assertThat(trueListingReviewAfterReassign).isNotNull();
                trueListingReviewAfterReassign.run();
                assertThat(count("marketing_handoff_listing_supplement_receipt"))
                        .isEqualTo("1".equals(System.getenv("BK_HANDOFF_LISTING_FIVE_ITEMS"))?3:1);
                writeFinalize(bridge.resolve("draft-receipt-complete"),"已收讫，未批准未办结");
            }
            if (trueSupplementAfterReassign!=null) {
                trueSupplementAfterReassign.run();
                assertThat(count("marketing_handoff_customer_supplement_receipt"))
                        .isEqualTo("1".equals(System.getenv("BK_HANDOFF_CUSTOMER_OPEN_ENUM"))?2:1);
                writeFinalize(bridge.resolve("customer-supplement-receipt-complete"),"已收讫，未办结");
                System.out.println("HANDOFF_CUSTOMER_SUPPLEMENT_ACTUAL_REVIEWER_RECEIVER_RECEIPT_OK");
            }
        }
        if ("1".equals(System.getenv("BK_HANDOFF_PENDING_TRANSFER_REAL_ACK"))) {
            writeFinalize(bridge.resolve("pending-transfer-native-ack-complete"),"真实同案收讫原回执已验证");
        }
        System.out.println("HANDOFF_REAL_MARKETING_DEPARTMENT_CUT_NO_FINALIZATION_OK");
    }

    private MarketingHandoffSupplementalReceipt.Receipt acceptTrueDraftSupplement(MarketingHandoffSupplementalReceipt service,
            MarketingHandoffSupplementalReceipt.Intent intent,MarketingHandoffSupplementalReceipt.Reviewer reviewer,boolean returned,boolean transfer,boolean appointment) {
        var binding=new java.util.concurrent.atomic.AtomicReference<RequestBinding>();
        try (var scope=signed(6,100,ACCEPT_WORK_RECEIPT,105L,appointment?intent.listingFormalAppointmentBody():transfer?intent.listingReturnedTransferBody():returned?intent.listingReturnedBody():intent.listingDraftBody(),
                appointment?MarketingHandoffSupplementalReceipt.LISTING_FORMAL_APPOINTMENT_PATH
                    :transfer?MarketingHandoffSupplementalReceipt.LISTING_RETURNED_TRANSFER_PATH
                    :returned?MarketingHandoffSupplementalReceipt.LISTING_RETURNED_PATH:MarketingHandoffSupplementalReceipt.LISTING_DRAFT_PATH,
                binding::set)) {
            return appointment ? service.acceptListingFormalAppointment(intent,binding.get(),AuthzCanonicalHash.credentialDigest(TOKEN),reviewer)
                    :transfer ? service.acceptListingReturnedTransfer(intent,binding.get(),AuthzCanonicalHash.credentialDigest(TOKEN),reviewer)
                    : returned ? service.acceptListingReturned(intent,binding.get(),AuthzCanonicalHash.credentialDigest(TOKEN),reviewer)
                    : service.acceptListingDraft(intent,binding.get(),AuthzCanonicalHash.credentialDigest(TOKEN),reviewer);
        }
    }

    private MarketingHandoffSupplementalReceipt.Receipt acceptTrueListingCaseSupplement(MarketingHandoffSupplementalReceipt service,
            MarketingHandoffSupplementalReceipt.Intent intent,MarketingHandoffSupplementalReceipt.Reviewer reviewer) {
        var binding=new java.util.concurrent.atomic.AtomicReference<RequestBinding>();
        try (var scope=signed(6,100,ACCEPT_WORK_RECEIPT,105L,intent.listingPendingBody(),
                MarketingHandoffSupplementalReceipt.LISTING_PENDING_PATH,binding::set)) {
            return service.acceptListingPending(intent,binding.get(),AuthzCanonicalHash.credentialDigest(TOKEN),reviewer);
        }
    }

    private MarketingHandoffSupplementalReceipt.Receipt acceptTrueCaseSupplement(MarketingHandoffSupplementalReceipt service,
            MarketingHandoffSupplementalReceipt.Intent intent,MarketingHandoffSupplementalReceipt.Reviewer reviewer) {
        var binding=new java.util.concurrent.atomic.AtomicReference<RequestBinding>();
        try (var scope=signed(6,100,ACCEPT_WORK_RECEIPT,105L,intent.body(),MarketingHandoffSupplementalReceipt.PATH,binding::set)) {
            return service.accept(intent,binding.get(),AuthzCanonicalHash.credentialDigest(TOKEN),reviewer);
        }
    }

    @Test
    void isolatedMarketingVerifiesFinalizeBlockerAcrossProcesses() throws Exception {
        String directory = System.getenv("BK_FINALIZE_BLOCKER_TEST_BRIDGE");
        org.junit.jupiter.api.Assumptions.assumeTrue(directory != null);
        var bridge = java.nio.file.Path.of(directory);
        var clock = Clock.systemUTC();
        var at = clock.instant();
        var ledger = new MarketingHandoffEvidenceLedger(jdbc, clock);
        ledger.recordCanonical(ASSIGNMENT, 0, ASSIGNED, ADMIN, "fixture-process-assignment",
                at.minusSeconds(20), at.plusSeconds(240));
        ledger.recordCanonical(DUTY, 0, ON_DUTY, ADMIN, "fixture-process-duty",
                at.minusSeconds(20), at.plusSeconds(240));
        var archive = new MarketingHandoffJointArchive(jdbc, clock);
        MarketingHandoffJointArchive.Ref ref;
        try (var ignored = signed(ADMIN, COMPANY, MarketingHandoffStation.ASSIGN, 8L)) {
            ref = archive.capture(OWNER).ref();
        }
        var keys = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        writeFinalize(bridge.resolve("marketing-public"),
                com.bkanent.common.security.ServiceIdentityCrypto.encodePublicKey(keys.getPublic()));
        var agent = com.bkanent.common.security.ServiceIdentityCrypto.decodePublicKey(
                readFinalize(bridge.resolve("agent-public"), 3600));
        var closure = new MarketingHandoffRecoveryInventory(jdbc, json, clock, "marketing-finalize",
                keys.getPublic(), keys.getPrivate(), "agent-finalize", agent);
        String finalize = com.bkanent.common.authz.MarketingHandoffOperations.FINALIZE;
        try (var ignored = signed(97, COMPANY, finalize, 9L)) {
            assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> closure.inspectFinalize(OWNER, ref, request -> {
                throw new AssertionError("异部门不得调用 Agent");
            }));
        }
        try (var ignored = signed(97, COMPANY, finalize, 8L)) {
            var clear = new java.util.concurrent.atomic.AtomicReference<com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.BlockerProof>();
            var original = new java.util.concurrent.atomic.AtomicReference<com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.RequestProof>();
            assertThat(closure.inspectFinalize(OWNER, ref, request -> {
                var reply = exchangeFinalize(bridge, json, "clear", request);
                clear.set(reply);
                original.set(request);
                return reply;
            })).isEqualTo(INCOMPLETE_INVENTORY);
            assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> closure.inspectFinalize(OWNER, ref, request -> clear.get()));
            assertFailure(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,
                    () -> closure.inspectFinalize(OWNER, ref, request -> exchangeFinalize(bridge, json, "blocked", request)));
            assertFailure(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE, () -> closure.inspectFinalize(OWNER, ref, request -> null));
            var actual = original.get().request();
            var scope = actual.scope();
            var proof = com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.request(
                    actual, "marketing-finalize", keys.getPrivate());
            writeFinalize(bridge.resolve("old-purpose.request"), json.writeValueAsString(proof));
            assertThat(readFinalize(bridge.resolve("old-purpose.response"), 30)).isEqualTo("denied");
            var otherCut = new com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.Scope(
                    scope.company(), scope.department(), scope.outgoing(), scope.receiver(), scope.operator(),
                    scope.assignment(), scope.assignmentVersion(), scope.dutyVersion(), scope.cutVersion() + 1, scope.cutDigest());
            var altered = new com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.RequestProof(
                    new com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.Request(otherCut,
                            actual.nonce(), actual.issuedAt(), actual.expiresAt()), original.get().keyId(), original.get().signature());
            writeFinalize(bridge.resolve("wrong-cut.request"), json.writeValueAsString(altered));
            assertThat(readFinalize(bridge.resolve("wrong-cut.response"), 30)).isEqualTo("denied");
            long earlier = clock.instant().minusSeconds(20).getEpochSecond();
            var expired = com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.blockerRequest(
                    new com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.Request(scope,
                            UUID.randomUUID(), earlier, earlier + 4), "marketing-finalize", keys.getPrivate());
            writeFinalize(bridge.resolve("expired.request"), json.writeValueAsString(expired));
            assertThat(readFinalize(bridge.resolve("expired.response"), 30)).isEqualTo("denied");
        }
        assertThat(count("marketing_handoff_work_receipt")).isZero();
        System.out.println("HANDOFF_FINALIZE_MARKETING_CROSS_PROCESS_INCOMPLETE_OK");
    }

    private static com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.BlockerProof exchangeFinalize(
            java.nio.file.Path bridge, com.fasterxml.jackson.databind.ObjectMapper json, String scenario,
            com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.RequestProof request) {
        try {
            writeFinalize(bridge.resolve(scenario + ".request"), json.writeValueAsString(request));
            return json.readValue(readFinalize(bridge.resolve(scenario + ".response"), 30),
                    com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.BlockerProof.class);
        } catch (Exception failure) {
            throw new IllegalStateException("隔离办结签名回包未收到", failure);
        }
    }

    private void runRealJointBusinessCase(java.nio.file.Path bridge,Clock clock,MarketingHandoffRecoveryInventory source,
            MarketingHandoffJointArchive.Ref exact,com.bkanent.common.authz.HandoffFinalizeCaseEvidence.DepartmentProof dept) throws Exception {
        var json=new com.fasterxml.jackson.databind.ObjectMapper();
        var auth=com.bkanent.common.security.ServiceIdentityCrypto.decodePublicKey(readFinalize(bridge.resolve("case-auth-public"),50));
        var listing=com.bkanent.common.security.ServiceIdentityCrypto.decodePublicKey(readFinalize(bridge.resolve("listing-case-public"),50));
        var customer=com.bkanent.common.security.ServiceIdentityCrypto.decodePublicKey(readFinalize(bridge.resolve("customer-case-public"),50));
        var a=json.readValue(readFinalize(bridge.resolve("case-read-permit.json"),50),
                com.bkanent.common.authz.HandoffFinalizeCaseEvidence.ReadPermit.class);
        var b=json.readValue(readFinalize(bridge.resolve("customer-case-read-permit.json"),50),
                com.bkanent.common.authz.HandoffFinalizeCaseEvidence.ReadPermit.class);
        for (int i=1;i<=2;i++) {
            for (String prefix:List.of("","customer-")) {
                var challenge=java.util.UUID.fromString(readFinalize(bridge.resolve(prefix+"read-challenge-"+i),35));
                var actual=prefix.isEmpty()?source.recheckDepartedListingRead(1,exact,dept,a,challenge,"scope",auth)
                        :source.recheckDepartedCustomerRead(1,exact,dept,b,challenge,"scope",auth);
                writeFinalize(bridge.resolve(prefix+"read-marketing-"+i+".json"),json.writeValueAsString(actual));
            }
        }
        var l=json.readValue(readFinalize(bridge.resolve("listing-case-proof.json"),35),
                com.bkanent.common.authz.HandoffFinalizeCaseEvidence.ListingProof.class);
        var c=json.readValue(readFinalize(bridge.resolve("customer-case-proof.json"),35),
                com.bkanent.common.authz.HandoffFinalizeCaseEvidence.CustomerInquiryProof.class);
        var trust=new MarketingHandoffRecoveryInventory.BusinessTrust("scope",auth,"fixture-listing-case",listing,"fixture-customer-case",customer);
        var merged=source.inspectBusinessEvidence(1,exact,dept,a,l,b,c,trust,(lc,lm,cc,cm)->{
            try {
                writeFinalize(bridge.resolve("joint-live-request.json"),json.writeValueAsString(Map.of(
                        "listingChallenge",lc,"listingMarketing",lm,"customerChallenge",cc,"customerMarketing",cm)));
                return json.readValue(readFinalize(bridge.resolve("joint-live-auth.json"),35),
                        MarketingHandoffRecoveryInventory.BusinessLive.class);
            } catch (Exception e1) { throw new IllegalStateException("真实双域确认超时",e1); }
        });
        assertThat(merged.coverage()).isEqualTo("PARTIAL_LISTING_THREE_AND_CUSTOMER_INQUIRY");
        assertThat(merged.digest()).matches("[a-f0-9]{64}");
        assertThat(new MarketingHandoffReceiptAudit(jdbc,clock).inspectBeforeFinalize(1,exact)).isEqualTo(INCOMPLETE_INVENTORY);
        writeFinalize(bridge.resolve("joint-current-result.json"),json.writeValueAsString(merged));
        System.out.println("HANDOFF_REAL_JOINT_LISTING_CUSTOMER_SOURCE_PARTIAL_NO_FINALIZATION_OK");
    }

    private static String readFinalize(java.nio.file.Path path, int attempts) throws Exception {
        for (int n = 0; n < attempts && !java.nio.file.Files.exists(path); ++n) Thread.sleep(100);
        return java.nio.file.Files.readString(path);
    }

    private static void writeFinalize(java.nio.file.Path path, String content) throws Exception {
        var temp = java.nio.file.Files.createTempFile(path.getParent(), "fixture-finalize-", ".tmp");
        java.nio.file.Files.writeString(temp, content);
        java.nio.file.Files.move(temp, path, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    }

    @Test
    void minimalSignedHandoffUsesRealArchiveAndRealDeadlinesButPartialCoverageBlocksClosure() throws Exception {
        var actualClock = Clock.systemUTC();
        var at = actualClock.instant().truncatedTo(ChronoUnit.MICROS);
        var currentEvidence = new MarketingHandoffEvidenceLedger(jdbc, actualClock);
        var start = at.minusSeconds(45);
        var end = at.plusSeconds(240);
        currentEvidence.recordCanonical(ASSIGNMENT, 0, ASSIGNED, ADMIN, "fixture-minimal-assignment", start, end);
        currentEvidence.recordCanonical(DUTY, 0, ON_DUTY, ADMIN, "fixture-minimal-duty", start, end);
        privateImage(IMPORTED, OWNER, 1);
        seedArchiveDraft();
        String review = "mtr-" + new UUID(0, 441);
        var bytes = java.util.HexFormat.of().parseHex(HASH);
        jdbc.update("""
                INSERT INTO marketing_trade_draft_review(review_id,draft_id,revision,actor_user_id,request_id,request_hash,
                    content_digest,source_system,source_id,marketing_use,listing_version,basis_ref,
                    listing_status,source_observed_ms,submitted_ms)
                VALUES (?,?,1,?,'fixture-minimal-review',?,?,'legacy-local','1','SHOWCASE','v1','basis-fixture',
                    'ACTIVE',1,1)
                """, review, archiveDraftId(), OWNER, bytes, bytes);
        long account = 81L;
        jdbc.update("""
                INSERT INTO marketing_campaign_account(id,platform,external_account_ref,permission_code,data_mode,active)
                VALUES (?,'ON_SITE','fixture-minimal-site','fixture-site-permission','REAL',1)
                """, account);
        jdbc.update("""
                INSERT INTO marketing_department_channel(account_id,department_id,external_user_id,endpoint_key,bound_by)
                VALUES (?,8,'fixture-minimal-site','fixture-site-endpoint',?)
                """, account, ADMIN);
        String attempt = new UUID(0, 442).toString();
        var published = at.minus(Duration.ofDays(4));
        var lostAt = at.minus(Duration.ofDays(2));
        var right = seedSiteRight(account, ORIGINAL, 1, published.minusSeconds(30), lostAt);
        seedLossAttempt(attempt, OWNER, account, "ON_SITE", "SUCCEEDED", "fixture-minimal-target", published);
        seedLossUse(attempt, ORIGINAL, 1, right);
        var rights = new PublicationRightsDispositionLedger(jdbc);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
        var loss = tx.execute(x -> rights.trackFromHistory(attempt, ORIGINAL.toString(), at).orElseThrow());
        assertThat(loss.deadline()).isEqualTo(lostAt.plus(Duration.ofDays(3)));
        if (!nativeDb) {
            jdbc.execute("""
                    CREATE TABLE bk_handoff_fixture_acceptance (receipt CHAR(36) PRIMARY KEY, item_ref VARCHAR(240) UNIQUE,
                        item_version CHAR(64), receiver BIGINT, accepted_at TIMESTAMP(6), assignment_ref CHAR(36),
                        assignment_version BIGINT, inventory_ref VARCHAR(80), inventory_version BIGINT)
                    """);
        }

        var archive = new MarketingHandoffJointArchive(jdbc, actualClock);
        var assignmentKey = currentEvidence.findCanonicalPair(COMPANY, OWNER).orElseThrow().assignment().key();
        var assignment = new MarketingHandoffIntegrity.Assignment(assignmentKey.ref().toString(), 1L, OWNER, RECEIVER,
                start, end);
        MarketingHandoffJointArchive.Snapshot captured;
        MarketingHandoffJointArchive.ReviewEvidence evidence;
        try (var ignored = signed(ADMIN, COMPANY, MarketingHandoffStation.ASSIGN, 8L)) {
            captured = archive.capture(OWNER);
            evidence = archive.reviewEvidence(OWNER, captured.ref());
            assertThat(captured.payload().tradeDrafts()).singleElement()
                    .satisfies(draft -> assertThat(draft.pending().ref()).isEqualTo(review));
            assertThat(captured.payload().siteLoss().get(0).receipt()).isEqualTo(loss.use().receiptId());
        }
        var items = evidence.frozen().items();
        assertThat(items).extracting(MarketingHandoffIntegrity.Item::ref).containsExactly(
                "EXTERNAL_UPLOAD:" + IMPORTED, "TRADE_DRAFT:" + archiveDraftId(), "SITE_LOSS:" + loss.lossId());
        // 正式权限链和演习分开：确切在岗记录与同部门签名存在，仍不能替代专项盘点或私图授权。
        assertThat(currentEvidence.matchesCurrentPair(evidence.pair().assignment(), evidence.pair().duty(),
                evidence.pair().subject())).isTrue();
        var library = new com.bkanent.marketing.draft.DraftImageLibraryService(jdbc);
        try (var ignored = signed(OWNER, COMPANY, "marketing.draft.write.own", 8L)) {
            assertThat(library.importedHead(IMPORTED)).isNotNull();
        }
        try (var ignored = signed(RECEIVER, COMPANY, "marketing.draft.write.own", 8L)) {
            assertThat(AuthzRequestScope.actorId()).isEqualTo(RECEIVER);
            assertThat(AuthzRequestScope.requireBrokerIdentity()).isEqualTo(evidence.pair().subject().broker());
            assertThat(MarketingHandoffScope.department()).isEqualTo(captured.ref().department());
            assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> archive.reviewEvidence(OWNER, captured.ref()));
            assertThat(library.ownedImageInventory(null, 10).items()).isEmpty();
            assertThat(library.importedHead(IMPORTED)).isNull();
        }
        for (String registrationOperation : List.of(MarketingHandoffStation.ASSIGN, MarketingHandoffStation.VERIFY_DUTY)) {
            // 即使错误给接手人发了登记权限，归档仍不能作为本人接单或取原图的旁路。
            try (var ignored = signed(RECEIVER, COMPANY, registrationOperation, 8L)) {
                assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> archive.reviewEvidence(OWNER, captured.ref()));
            }
        }
        assertThat(rights.find(loss.lossId())).contains(loss);
        assertThat(count("bk_handoff_fixture_acceptance")).isZero();

        String finalize = com.bkanent.common.authz.MarketingHandoffOperations.FINALIZE;
        var closure = new MarketingHandoffReceiptAudit(jdbc, actualClock);
        try (var ignored = signed(ADMIN, COMPANY, MarketingHandoffStation.ASSIGN, 8L)) {
            assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> closure.inspectBeforeFinalize(OWNER, captured.ref()));
        }
        for (long user : List.of(ADMIN, OWNER, RECEIVER)) {
            try (var ignored = signed(user, COMPANY, finalize, 8L)) {
                assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> closure.inspectBeforeFinalize(OWNER, captured.ref()));
            }
        }
        try (var ignored = signed(97, COMPANY, finalize, 9L)) {
            assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> closure.inspectBeforeFinalize(OWNER, captured.ref()));
        }
        try (var ignored = signed(97, COMPANY, finalize, 8L)) {
            assertThat(closure.inspectBeforeFinalize(OWNER, captured.ref())).isEqualTo(INCOMPLETE_INVENTORY);
            var sender = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            var provider = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            var bridge = new MarketingHandoffRecoveryInventory(jdbc, new com.fasterxml.jackson.databind.ObjectMapper(),
                    actualClock, "marketing-finalize", sender.getPublic(), sender.getPrivate(), "agent-finalize", provider.getPublic());
            var reply = new java.util.concurrent.atomic.AtomicReference<com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.BlockerProof>();
            assertThat(bridge.inspectFinalize(OWNER, captured.ref(), request -> {
                var verified = com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.verifyBlockerRequest(
                        request, "marketing-finalize", sender.getPublic(), actualClock.instant());
                assertThat(verified.scope().cutVersion()).isEqualTo(captured.ref().version());
                assertThat(verified.scope().cutDigest()).isEqualTo(captured.digest());
                assertThat(verified.scope().receiver()).isEqualTo(RECEIVER);
                var proof = com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.blockerResponse(
                        request, false, actualClock.instant(), "agent-finalize", provider.getPrivate());
                reply.set(proof);
                return proof;
            })).isEqualTo(INCOMPLETE_INVENTORY);
            assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> bridge.inspectFinalize(OWNER, captured.ref(), request -> reply.get()));
            assertFailure(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE, () -> bridge.inspectFinalize(OWNER, captured.ref(),
                    request -> com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.blockerResponse(
                            request, true, actualClock.instant(), "agent-finalize", provider.getPrivate())));
            assertFailure(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE, () -> bridge.inspectFinalize(OWNER, captured.ref(), request -> null));
            assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> archive.reviewEvidence(OWNER, captured.ref()));
        }

        var allowed = Set.copyOf(items);
        var picture = items.get(0);
        assertFailure(AuthzErrorCode.PERMISSION_DENIED, () ->
                fixtureAccept(43, 8, picture, captured.ref(), allowed, currentEvidence, evidence.pair(), actualClock));
        assertFailure(AuthzErrorCode.PERMISSION_DENIED, () ->
                fixtureAccept(RECEIVER, 9, picture, captured.ref(), allowed, currentEvidence, evidence.pair(), actualClock));
        assertThat(count("bk_handoff_fixture_acceptance")).isZero();
        for (var item : items.subList(1, 3)) {
            fixtureAccept(RECEIVER, 8, item, captured.ref(), allowed, currentEvidence, evidence.pair(), actualClock);
        }
        try (var ignored = signed(ADMIN, COMPANY, MarketingHandoffStation.ASSIGN, 8L)) {
            var checked = archive.reviewEvidence(OWNER, captured.ref());
            var eligibility = fixtureEligibility(RECEIVER, allowed, end, actualClock);
            var receipts = fixtureReceipts(checked.frozen());
            assertThat(MarketingHandoffIntegrity.review(assignment, checked.frozen(), checked.rechecked(),
                    eligibility, receipts, actualClock.instant())).isEqualTo(INCOMPLETE_INVENTORY);
            // 仅本场景可证明三件测试夹具就是全集；运行码永远不把这份留档标为全部未结。
            assertThat(MarketingHandoffIntegrity.review(assignment, fixtureComplete(checked.frozen()),
                    fixtureComplete(checked.rechecked()), eligibility, receipts, actualClock.instant()))
                    .isEqualTo(MISSING_ACCEPTANCE);
        }
        fixtureAccept(RECEIVER, 8, picture, captured.ref(), allowed, currentEvidence, evidence.pair(), actualClock);
        try (var ignored = signed(ADMIN, COMPANY, MarketingHandoffStation.ASSIGN, 8L)) {
            var checked = archive.reviewEvidence(OWNER, captured.ref());
            var eligibility = fixtureEligibility(RECEIVER, allowed, end, actualClock);
            var accepted = fixtureReceipts(checked.frozen());
            assertThat(accepted).hasSize(3).allMatch(row -> row.receiver() == RECEIVER);
            assertThat(MarketingHandoffIntegrity.review(assignment, fixtureComplete(checked.frozen()),
                    fixtureComplete(checked.rechecked()), eligibility, accepted, actualClock.instant()))
                    .isEqualTo(EVIDENCE_MATCHED_FOR_REVIEW);
            assertThat(MarketingHandoffIntegrity.review(assignment, checked.frozen(), checked.rechecked(),
                    eligibility, accepted, actualClock.instant())).isEqualTo(INCOMPLETE_INVENTORY);
            var missingRight = fixtureEligibility(RECEIVER, Set.of(items.get(1), items.get(2)), end, actualClock);
            assertThat(MarketingHandoffIntegrity.review(assignment, fixtureComplete(checked.frozen()),
                    fixtureComplete(checked.rechecked()), missingRight, accepted, actualClock.instant()))
                    .isEqualTo(INELIGIBLE_RECEIVER);

            seedTradeRevision(archiveDraftId(), OWNER, 2, java.util.HexFormat.of().parseHex(NEW_HASH));
            jdbc.update("UPDATE marketing_trade_draft SET current_revision=2 WHERE draft_id=?", archiveDraftId());
            assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> archive.reviewEvidence(OWNER, captured.ref()));
            var newer = archive.capture(OWNER);
            var fresh = archive.reviewEvidence(OWNER, newer.ref());
            assertThat(MarketingHandoffIntegrity.review(assignment, fixtureComplete(checked.frozen()),
                    fixtureComplete(fresh.rechecked()), eligibility, accepted, actualClock.instant()))
                    .isEqualTo(INVENTORY_CHANGED);
            currentEvidence.revoke(MarketingHandoffEvidenceLedger.canonicalKey(DUTY, COMPANY, RECEIVER), 1L, ON_DUTY,
                    ADMIN, "fixture-minimal-duty-revoked");
            assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> archive.reviewEvidence(OWNER, newer.ref()));
            assertFailure(AuthzErrorCode.PERMISSION_DENIED, () ->
                    fixtureAccept(RECEIVER, 8, picture, captured.ref(), allowed, currentEvidence, evidence.pair(), actualClock));
        }
        assertThat(rights.find(loss.lossId())).contains(loss);
        assertThat(count("marketing_publication_delivery_attempt")).isOne();
        assertThat(count("marketing_draft_image_share")).isZero();
        assertThat(count("bk_handoff_fixture_acceptance")).isEqualTo(3);
        if (nativeDb) {
            System.out.println("HANDOFF_CURRENT_OPERATIONS_DO_NOT_GRANT_ACCEPTANCE");
            System.out.println("HANDOFF_MINIMAL_MYSQL_REHEARSAL_ONLY_OK");
        }
    }

    private void fixtureAccept(long actor, long department, MarketingHandoffIntegrity.Item item,
            MarketingHandoffJointArchive.Ref ref, Set<MarketingHandoffIntegrity.Item> allowed,
            MarketingHandoffEvidenceLedger current, MarketingHandoffEvidenceLedger.EvidencePair pair, Clock clock) {
        String permission = "marketing.handoff.fixture.accept";
        byte[] body = (ref + "\n" + pair.assignment().version() + "\n" + item.kind() + "\n" + item.ref() + "\n" + item.version())
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        try (var ignored = signed(actor, COMPANY, permission, department, body)) {
            AuthzRequestScope.requireOperation(permission);
            // 合成的逐项权限由演习独立提供；签名请求绑定原清单、确切事项及摘要，不冒充已接 Auth。
            if (AuthzRequestScope.actorId() != pair.subject().receiver()
                    || AuthzRequestScope.requireBrokerIdentity() != pair.subject().broker()
                    || !Long.valueOf(pair.subject().company()).equals(AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY))
                    || MarketingHandoffScope.department() != ref.department() || !allowed.contains(item)
                    || !current.matchesCurrentPair(pair.assignment(), pair.duty(), pair.subject())) {
                throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            }
            jdbc.update("""
                    INSERT INTO bk_handoff_fixture_acceptance(receipt,item_ref,item_version,receiver,accepted_at,
                        assignment_ref,assignment_version,inventory_ref,inventory_version)
                    VALUES (?,?,?,?,?,?,?,?,?)
                    """, UUID.randomUUID().toString(), item.ref(), item.version(), actor,
                    Timestamp.from(clock.instant().truncatedTo(ChronoUnit.MICROS)), ref.assignment().toString(),
                    pair.assignment().version(), ref.assignment() + ":" + ref.department(), ref.version());
        }
    }

    private List<MarketingHandoffIntegrity.Acceptance> fixtureReceipts(MarketingHandoffIntegrity.Inventory frozen) {
        return jdbc.query("""
                SELECT receipt,item_ref,item_version,receiver,accepted_at,assignment_ref,assignment_version,
                    inventory_ref,inventory_version FROM bk_handoff_fixture_acceptance ORDER BY item_ref
                """, (rs, n) -> {
            String ref = rs.getString(2);
            String ver = rs.getString(3);
            var item = frozen.items().stream().filter(row -> row.ref().equals(ref) && row.version().equals(ver))
                    .findFirst().orElseThrow();
            return new MarketingHandoffIntegrity.Acceptance(rs.getString(1), rs.getString(6), rs.getLong(7),
                    rs.getString(8), rs.getLong(9), rs.getLong(4), item, rs.getTimestamp(5).toInstant());
        });
    }

    private static Eligibility fixtureEligibility(long receiver, Set<MarketingHandoffIntegrity.Item> allowed,
            Instant until, Clock clock) {
        return new Eligibility(receiver, true, true, clock.instant(), until, allowed);
    }

    private static MarketingHandoffIntegrity.Inventory fixtureComplete(MarketingHandoffIntegrity.Inventory partial) {
        return new MarketingHandoffIntegrity.Inventory(partial.ref(), partial.version(), partial.owner(),
                true, true, partial.checkedAt(), partial.evidenceExpiresAt(), partial.items());
    }

    private String seedSiteRight(long account, UUID image, long version, Instant approved, Instant revoked) {
        String right = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO marketing_publication_right(right_id,account_id,binding_version,content_id,content_revision,
                   content_hash,image_uuid,image_version,image_hash,purpose,approved_by,evidence_ref,approved_at,revoked_by,revoked_at)
                VALUES (?,?,1,'isolated-site-content',1,?,?,?,?,'SALES_PROMOTION',?,'isolated-site-evidence',?,?,?)
                """, right, account, HASH, image.toString(), version, HASH, ADMIN, Timestamp.from(approved),
                revoked == null ? null : ADMIN, revoked == null ? null : Timestamp.from(revoked));
        return right;
    }

    private void seedLossAttempt(String id, long actor, long account, String platform, String status, String target, Instant recorded) {
        jdbc.update("""
                INSERT INTO marketing_publication_delivery_attempt(attempt_id,receipt_id,task_id,message_id,actor_user_id,
                   department_id,account_id,binding_version,platform,plan_id,plan_version,snapshot_hash,content_id,
                   content_revision,content_hash,status,attempt_version,lease_expires_at,external_id,recorded_at)
                VALUES (?,?,?,'isolated-site-message',?,8,?,1,?,'isolated-site-plan',1,?,'isolated-site-content',1,?,?,3,?,?,?)
                """, id, UUID.randomUUID().toString(), id, actor, account, platform, HASH, HASH, status,
                Timestamp.from(recorded.plusSeconds(30)), target, Timestamp.from(recorded));
    }

    private void seedLossUse(String attempt, UUID image, long version, String right) {
        jdbc.update("""
                INSERT INTO marketing_publication_delivery_use(attempt_id,image_uuid,image_version,image_hash,purpose,right_id)
                VALUES (?,?,?,?,'SALES_PROMOTION',?)
                """, attempt, image.toString(), version, HASH, right);
    }

    @Test
    void singleAndGroupLossDoNotCountTheSameAccountAndDraftTwice() {
        var group = new GroupQueueLossView(
                "group-message", "group-receipt", OWNER, 7, 1, "same-draft", 1, "group", "group-decision",
                "ENQUEUED", "NOT_VERIFIED", List.of());
        var single = new Item(
                new Target("PUBLICATION_MQ", 7, "same-draft"),
                "single-message", "single-receipt", OWNER, 1, 2, "single-decision", "packet", "ENQUEUED", "NOT_VERIFIED", null);
        var anotherAccount = new Item(
                new Target("PUBLICATION_MQ", 8, "same-draft"),
                "other-message", "other-receipt", OWNER, 1, 2, "other-decision", "packet", "ENQUEUED", "NOT_VERIFIED", null);
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT,
                () -> MarketingHandoffOpenWorkCut.assertDistinctQueueLosses(List.of(group), List.of(single), List.of()));
        MarketingHandoffOpenWorkCut.assertDistinctQueueLosses(List.of(group), List.of(anotherAccount), List.of());
        var listing = new PublicationHandoffListingQueueLossLedger.Item(new Target("PUBLICATION_MQ", 7, "same-draft"),
                "listing-message", "listing-receipt", OWNER, 1, "plan", 1, 1, "ENQUEUED", "NOT_VERIFIED", List.of());
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT,
                () -> MarketingHandoffOpenWorkCut.assertDistinctQueueLosses(List.of(group), List.of(anotherAccount), List.of(listing)));
    }

    @Test
    void listingQueueLossKeepsOriginalImagePositionAndReadVersionWithoutExternalDisposition() throws Exception {
        seedPair();
        var ackAt = Instant.now().minusSeconds(3600).truncatedTo(ChronoUnit.MICROS);
        var first = seedListingLossAttempt(71, ackAt);
        var other = seedListingLossAttempt(72, ackAt);
        var revokedAt = ackAt.plusSeconds(200);
        var reader = new MarketingHandoffOpenWorkCut(jdbc, CLOCK);
        try (var otherDepartment = signed(ADMIN, COMPANY, MarketingHandoffStation.ASSIGN, 9L)) {
            assertThat(reader.read(OWNER).rows().listingQueueLosses()).isEmpty();
        }
        try (var ignored = signed(ADMIN, COMPANY, MarketingHandoffStation.ASSIGN, 8L)) {
            var before = reader.read(OWNER);
            assertThat(before.rows().listingQueueLosses()).isEmpty();
            // 另一连接撤回第二图；旧快照已读素材，必须保持原图文和原授权的读版本。
            var old = whileSourceReadIsPaused("SELECT inventory_ref,image_uuid,asset_kind", r -> r.read(OWNER),
                    () -> revokeListingRight(first.secondRight(), revokedAt));
            assertThat(old).isEqualTo(before);
            assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> reader.requireCurrent(old));
            var after = reader.read(OWNER);
            assertThat(after.rows().listingQueueLosses()).singleElement().satisfies(item -> {
                assertThat(item.target().accountId()).isEqualTo(71);
                assertThat(item.queueMessageKey()).isEqualTo(first.attempt());
                assertThat(item.receiptId()).isEqualTo(first.receipt());
                assertThat(item.externalStatus()).isEqualTo("NOT_VERIFIED");
                assertThat(item.affectedImages()).singleElement().satisfies(image -> {
                    assertThat(image.position()).isEqualTo(2);
                    assertThat(image.imageUuid()).isEqualTo(ORIGINAL.toString());
                    assertThat(image.imageVersion()).isEqualTo(1);
                    assertThat(image.originalRightId()).isEqualTo(first.secondRight());
                    assertThat(image.endedAt()).isEqualTo(revokedAt);
                    assertThat(image.coverageStatus()).isEqualTo("NO_CURRENT_EXACT_RIGHT");
                });
            });
            seedListingRight(72, ORIGINAL, 1, revokedAt.plusSeconds(1));
            assertThat(reader.read(OWNER)).isEqualTo(after);
            seedListingRight(71, ORIGINAL, 1, revokedAt.plusSeconds(1));
            assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> reader.requireCurrent(after));
            revokeListingRight(other.firstRight(), revokedAt.plusSeconds(20));
            var both = reader.read(OWNER).rows().listingQueueLosses();
            assertThat(both).extracting(item -> item.receiptId()).containsExactly(first.receipt(), other.receipt());
            assertThat(both.get(0).affectedImages().get(0).coverageStatus()).isEqualTo("ALTERNATE_RIGHT_RECHECK_REQUIRED");
            assertThat(both.get(1).affectedImages().get(0).position()).isEqualTo(1);
            assertThat(both.get(1).affectedImages().get(0).imageUuid()).isEqualTo(DERIVED.toString());
            assertThat(both.get(1).affectedImages().get(0).endedAt()).isEqualTo(revokedAt.plusSeconds(20));

            jdbc.update("UPDATE marketing_publication_plan_image_ref SET image_revision=99 WHERE task_id=? AND image_uuid=?",
                    first.task(), DERIVED.toString());
            assertFailure(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE, () -> reader.read(OWNER));
            jdbc.update("UPDATE marketing_publication_plan_image_ref SET image_revision=2 WHERE task_id=? AND image_uuid=?",
                    first.task(), DERIVED.toString());
            jdbc.update("UPDATE marketing_department_channel SET binding_version=2 WHERE account_id=71");
            assertFailure(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE, () -> reader.read(OWNER));
        }
        assertThat(count("marketing_publication_delivery_attempt")).isEqualTo(2);
        assertThat(count("marketing_publication_right_loss")).isZero();
        assertThat(count("marketing_handoff_material_cut")).isZero();
        if (nativeDb) System.out.println("HANDOFF_LISTING_QUEUE_LOSS_MYSQL_ORIGINAL_POSITION_OK");
    }

    @Test
    void confirmedQueueLossAllowsOnlyTheSameImageEpisodeAcrossListingAndBothCaseModes() throws Exception {
        var clock = Clock.systemUTC();
        var evidence = new MarketingHandoffEvidenceLedger(jdbc, clock);
        var now = clock.instant().truncatedTo(ChronoUnit.SECONDS);
        for (var kind : List.of(ASSIGNMENT, DUTY)) {
            var subject = kind == ASSIGNMENT ? ASSIGNED : ON_DUTY;
            var key = MarketingHandoffEvidenceLedger.canonicalKey(kind, COMPANY, kind == ASSIGNMENT ? OWNER : RECEIVER);
            long prior = evidence.latest(key).map(MarketingHandoffEvidenceLedger.Evidence::version).orElse(0L);
            evidence.recordCanonical(kind, prior, subject, ADMIN, "isolated-queue-loss-" + kind.name(),
                    now.minusSeconds(5), now.plusSeconds(240));
        }
        if (jdbc.queryForObject("SELECT COUNT(*) FROM marketing_draft_image_success WHERE image_uuid=?",
                Integer.class, ORIGINAL.toString()) == 0) {
            original(ORIGINAL, OWNER);
            appendOriginal(OWNER, UNUSED_ORIGINAL, new UUID(3, 23));
        }
        var ackAt = now.minusSeconds(600);
        var lossAt = now.minusSeconds(20);
        var listing = seedListingLossAttempt(71, ackAt);
        var single = seedSingleLossReceipt(74, ackAt, lossAt);
        long offset = 100L;
        long groupAccount = 75L;
        seedLossChannel(groupAccount);
        String groupDraft = "mtd-" + new UUID(0, 1060);
        String groupFinal = seedCaseReceiptGroup(groupDraft, java.util.HexFormat.of().parseHex(HASH),
                java.util.HexFormat.of().parseHex(NEW_HASH), groupAccount, offset);
        String group = seedCaseLossAttempt(groupAccount, groupDraft, groupFinal, NEW_HASH, ackAt);
        seedCaseLossUse(group, ORIGINAL, HASH, groupRightId(1, offset));
        seedCaseLossUse(group, UNUSED_ORIGINAL, NEW_HASH, groupRightId(2, offset));
        revokeListingRight(listing.secondRight(), lossAt);
        jdbc.update("UPDATE marketing_trade_image_group_right SET revoked_epoch=?,revoked_by=? WHERE right_id=?",
                lossAt.getEpochSecond(), ADMIN, groupRightId(2, offset));

        var archive = new MarketingHandoffJointArchive(jdbc, clock);
        var original = privateCut(archive);
        var receipts = new MarketingHandoffItemReceipt(jdbc, clock);
        var originalKeys = List.of(listing.attempt() + ":2", single + ":1", group + ":2");
        assertThat(original.supportedReceiptRefs()).containsAll(originalKeys.stream().map(k -> "QUEUE_LOSS:" + k).toList());
        assertThat(original.frozen().items().stream().filter(row -> row.ref().startsWith("QUEUE_LOSS:"))).hasSize(3);
        var absent = lossTarget(original, group + ":1", lossTarget(original, group + ":2", null).itemDigest());
        var until = now.plusSeconds(160);
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> authorizeListingReceipt(receipts, absent, until, "other-group-position"));
        var previous = new ArrayList<MarketingHandoffItemReceipt.Intent>();
        for (var key : originalKeys) {
            var accept = authorizeListingReceipt(receipts, lossTarget(original, key, null), until, "loss-" + key);
            assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> acceptListingReceipt(receipts, accept, ADMIN, 8));
            assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> acceptListingReceipt(receipts, accept, RECEIVER, 9));
            var signed = acceptListingReceipt(receipts, accept, RECEIVER, 8);
            assertThat(acceptListingReceipt(receipts, accept, RECEIVER, 8)).isEqualTo(signed);
            previous.add(accept);
        }
        try (var ignored = signedAudit(8)) {
            assertThat(new MarketingHandoffReceiptAudit(jdbc, clock).inspect(OWNER, previous.get(0).target().cut()).validReceipts()).isEqualTo(3);
        }
        // 另一账号的替代许可不影响本图位；同账号的替代登记只进入待复核，不再签旧事件。
        seedLossChannel(72);
        seedListingRight(72, ORIGINAL, 1, lossAt.plusSeconds(1));
        assertThat(acceptListingReceipt(receipts, previous.get(0), RECEIVER, 8).target()).isEqualTo(previous.get(0).target());
        seedListingRight(71, ORIGINAL, 1, lossAt.plusSeconds(2));
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> acceptListingReceipt(receipts, previous.get(0), RECEIVER, 8));
        // 单图的真实失效时刻变化时，原签收即使保留也不能重新作为凭据。
        jdbc.update("""
                UPDATE marketing_publication_right SET revoked_at=? WHERE right_id=(
                    SELECT right_id FROM marketing_publication_delivery_use WHERE attempt_id=?)
                """, Timestamp.from(lossAt.plusSeconds(3)), single);
        assertFailure(AuthzErrorCode.CONTEXT_CONFLICT, () -> acceptListingReceipt(receipts, previous.get(1), RECEIVER, 8));
        var changed = privateCut(archive);
        assertThat(changed.supportedReceiptRefs()).doesNotContain("QUEUE_LOSS:" + listing.attempt() + ":2");
        assertThat(lossTarget(changed, single + ":1", null).itemDigest()).isNotEqualTo(previous.get(1).target().itemDigest());
        var revoke = receiptIntent(MarketingHandoffItemReceipt.Action.REVOKE, previous.get(2).permit(), previous.get(2).target(), null);
        signedReceipt(ADMIN, com.bkanent.common.authz.MarketingHandoffOperations.AUTHORIZE_WORK_RECEIPT, 8, revoke,
                b -> { receipts.revoke(revoke, b, AuthzCanonicalHash.credentialDigest(TOKEN)); return null; });
        assertFailure(AuthzErrorCode.PERMISSION_DENIED, () -> acceptListingReceipt(receipts, previous.get(2), RECEIVER, 8));

        assertThat(jdbc.queryForList("SELECT status FROM marketing_publication_delivery_attempt WHERE attempt_id IN (?,?,?)",
                String.class, listing.attempt(), single, group)).containsExactly("ENQUEUED", "ENQUEUED", "ENQUEUED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_handoff_work_receipt WHERE item_kind='QUEUE_LOSS' "
                + "AND receipt_ref IS NOT NULL", Integer.class)).isEqualTo(3);
        if (nativeDb) System.out.println("HANDOFF_QUEUE_IMAGE_LOSS_EXACT_RECEIPTS_MYSQL_OK");
    }

    private MarketingHandoffItemReceipt.Target lossTarget(MarketingHandoffJointArchive.ReviewEvidence checked,
            String key, String digest) {
        var parts = checked.frozen().ref().split(":");
        var cut = new MarketingHandoffJointArchive.Ref(UUID.fromString(parts[0]), Long.parseLong(parts[1]),
                checked.frozen().version());
        var version = digest != null ? digest : checked.frozen().items().stream()
                .filter(row -> row.ref().equals("QUEUE_LOSS:" + key)).findFirst().orElseThrow().version();
        return new MarketingHandoffItemReceipt.Target(cut, checked.pair().assignment().version(),
                checked.pair().duty().version(), RECEIVER, MarketingHandoffItemReceipt.Kind.QUEUE_LOSS, key, version);
    }

    private void seedLossChannel(long account) {
        String ref = "isolated-case-loss-" + account;
        jdbc.update("""
                INSERT INTO marketing_campaign_account(id,platform,external_account_ref,permission_code,data_mode,active)
                VALUES (?,'XIAOHONGSHU',?,'isolated-case-loss-channel','REAL',1)
                """, account, ref);
        jdbc.update("""
                INSERT INTO marketing_department_channel(account_id,department_id,external_user_id,endpoint_key,bound_by)
                VALUES (?,8,?,?,?)
                """, account, ref, ref, ADMIN);
    }

    private String seedSingleLossReceipt(long account, Instant ack, Instant loss) {
        seedLossChannel(account);
        String draft = "mtd-" + new UUID(0, 1010), candidate = "mtc-" + new UUID(0, 1011);
        String packet = "mtp-" + new UUID(0, 1012), confirmation = "mtf-" + new UUID(0, 1013);
        String decision = new UUID(0, 1014).toString(), body = new UUID(0, 1015).toString(), right = new UUID(0, 1016).toString();
        var bytes = java.util.HexFormat.of().parseHex(HASH);
        var frozen = com.bkanent.marketing.draft.TradeCaseImageRightSubject.frozenHash(draft, packet, 1, HASH, HASH,
                ORIGINAL.toString(), 1, HASH, "case-loss-basis", confirmation);
        jdbc.update("""
                INSERT INTO marketing_trade_draft(draft_id,actor_user_id,source_system,source_id,marketing_use,current_revision)
                VALUES (?,?,'legacy-local','3','COMPLETED_CASE',1)
                """, draft, OWNER);
        jdbc.update("""
                INSERT INTO marketing_trade_draft_revision(draft_id,revision,actor_user_id,request_id,request_hash,
                  source_system,source_id,marketing_use,listing_version,basis_ref,title,body,content_digest,saved_ms)
                VALUES (?,1,?,'isolated-single-loss-draft',?,'legacy-local','3','COMPLETED_CASE','v1','case-loss-basis','合成标题','合成正文',?,1)
                """, draft, OWNER, bytes, bytes);
        jdbc.update("""
                INSERT INTO marketing_trade_image_candidate(candidate_id,draft_id,revision,actor_user_id,request_id,request_hash,
                   content_digest,image_uuid,image_revision,image_hash,marketing_use,listing_version,basis_ref,saved_ms)
                VALUES (?,?,1,?,'isolated-single-loss-candidate',?,?,?,1,?,'COMPLETED_CASE','v1','case-loss-basis',1)
                """, candidate, draft, OWNER, bytes, bytes, ORIGINAL.toString(), HASH);
        jdbc.update("""
                INSERT INTO marketing_trade_image_review_packet(packet_id,candidate_id,draft_id,revision,actor_user_id,request_id,
                   request_hash,preview_hash,preview_png,source_observed_ms,saved_ms)
                VALUES (?,?,?,1,?,'isolated-single-loss-packet',?,?,?,1,1)
                """, packet, candidate, draft, OWNER, bytes, bytes, png);
        jdbc.update("""
                INSERT INTO marketing_trade_image_internal_confirmation(confirmation_id,packet_id,actor_user_id,request_id,
                   request_hash,preview_hash,recorded_ms) VALUES (?,?,?,'isolated-single-loss-confirmation',?,?,2)
                """, confirmation, packet, OWNER, bytes, bytes);
        jdbc.update("""
                INSERT INTO marketing_case_body_right(right_id,account_id,binding_version,owner_user_id,draft_id,revision,
                   body_hash,reviewer_user_id,evidence_ref,expires_epoch)
                VALUES (?,?,1,?,?,1,?,?,'isolated-single-loss-body',?)
                """, body, account, OWNER, draft, HASH, ADMIN, loss.plusSeconds(300).getEpochSecond());
        jdbc.update("""
                INSERT INTO marketing_case_final_approval(decision_id,account_id,binding_version,owner_user_id,reviewer_user_id,
                   draft_id,packet_id,revision,preview_hash,body_hash,frozen_hash,basis_ref,body_right_id,image_right_id)
                VALUES (?,?,1,?,?,?,?,1,?,?,?,'case-loss-basis',?,?)
                """, decision, account, OWNER, ADMIN, draft, packet, HASH, HASH, frozen, body, right);
        jdbc.update("""
                INSERT INTO marketing_publication_right(right_id,account_id,binding_version,content_id,content_revision,
                  content_hash,image_uuid,image_version,image_hash,purpose,approved_by,evidence_ref,approved_at,revoked_at,revoked_by)
                VALUES (?,?,1,?,1,?,?,1,?,'TRADE_COMPLETED_CASE',?,'isolated-case-right',?,?,?)
                """, right, account, draft, frozen, ORIGINAL.toString(), HASH, ADMIN, Timestamp.from(ack.minusSeconds(60)),
                Timestamp.from(loss), ADMIN);
        jdbc.update("INSERT INTO marketing_case_image_expiry(right_id,expires_epoch) VALUES (?,?)",
                right, loss.plusSeconds(300).getEpochSecond());
        var attempt = seedCaseLossAttempt(account, draft, decision, frozen, ack);
        seedCaseLossUse(attempt, ORIGINAL, HASH, right);
        return attempt;
    }

    private String seedCaseLossAttempt(long account, String draft, String plan, String hash, Instant ack) {
        String key = new UUID(10, account).toString();
        jdbc.update("""
                INSERT INTO marketing_publication_delivery_attempt(attempt_id,receipt_id,task_id,message_id,actor_user_id,
                    department_id,account_id,binding_version,platform,plan_id,plan_version,snapshot_hash,content_id,
                    content_revision,content_hash,status,attempt_version,lease_expires_at,recorded_at)
                VALUES (?,?,?,'first-send',?,8,?,1,'PUBLICATION_MQ',?,1,?,?,1,?,'ENQUEUED',3,?,?)
                """, key, new UUID(11, account).toString(), "trade-case-mq:" + account + ":" + draft, OWNER, account, plan,
                HASH, draft, hash, Timestamp.from(ack.plusSeconds(30)), Timestamp.from(ack));
        return key;
    }

    private void seedCaseLossUse(String attempt, UUID image, String hash, String right) {
        jdbc.update("""
                INSERT INTO marketing_publication_delivery_use(attempt_id,image_uuid,image_version,image_hash,purpose,right_id)
                VALUES (?,?,1,?,'TRADE_COMPLETED_CASE',?)
                """, attempt, image.toString(), hash, right);
    }

    private static String hex(byte[] raw) { return java.util.HexFormat.of().formatHex(raw); }

    private ListingLossFixture seedListingLossAttempt(long account, Instant ackAt) {
        var accountRef = "isolated-listing-account-" + account;
        jdbc.update("""
                INSERT INTO marketing_campaign_account(id,platform,external_account_ref,permission_code,data_mode,active)
                VALUES (?,'XIAOHONGSHU',?,'isolated-listing-channel','REAL',1)
                """, account, accountRef);
        jdbc.update("""
                INSERT INTO marketing_department_channel(account_id,department_id,external_user_id,endpoint_key,bound_by)
                VALUES (?,8,?,?,?)
                """, account, accountRef, accountRef, ADMIN);
        String firstRight = seedListingRight(account, DERIVED, 2, ackAt.minusSeconds(60));
        String secondRight = seedListingRight(account, ORIGINAL, 1, ackAt.minusSeconds(60));
        String attempt = new UUID(8, account).toString();
        String receipt = new UUID(9, account).toString();
        String task = "isolated-listing-task-" + account;
        String plan = "isolated-listing-plan-" + account;
        String message = "isolated-listing-message-" + account;
        var frozen = new ObjectMapper().createObjectNode().put("bindingVersion", 1).put("deliveryMessage", message);
        List.of(firstRight, secondRight).stream().sorted().forEach(frozen.putArray("rightIds")::add);
        var view = frozen.putObject("view").put("deliveryMode", "ROCKETMQ");
        view.putObject("target").put("platform", "XIAOHONGSHU").put("departmentId", "8").put("accountId", Long.toString(account));
        view.putObject("ref").put("planId", plan).put("planVersion", 1).put("snapshotHash", HASH);
        var draft = view.putObject("approvedDraft").putObject("draft");
        draft.putObject("ref").put("contentId", "mwd-isolated-loss").put("revision", 1).put("contentHash", HASH);
        var images = draft.putArray("assetRefs");
        images.addObject().put("assetId", DERIVED.toString()).put("version", 2).put("contentHash", HASH);
        images.addObject().put("assetId", ORIGINAL.toString()).put("version", 1).put("contentHash", HASH);

        jdbc.update("""
                INSERT INTO marketing_publication_workflow(task_id,actor_user_id,department_id,run_id,session_id,stage,
                  frozen_state_json,expires_ms) VALUES (?,?,8,?,'isolated-loss-session','DONE',?,?)
                """, task, OWNER, task, frozen.toString(), ackAt.plusSeconds(30).toEpochMilli());
        jdbc.update("""
                INSERT INTO marketing_publication_delivery_attempt(attempt_id,receipt_id,task_id,message_id,actor_user_id,
                  department_id,account_id,binding_version,platform,plan_id,plan_version,snapshot_hash,content_id,
                  content_revision,content_hash,status,attempt_version,lease_expires_at,recorded_at)
                VALUES (?,?,?,?,?,8,?,1,'PUBLICATION_MQ',?,1,?,'mwd-isolated-loss',1,?,'ENQUEUED',3,?,?)
                """, attempt, receipt, task, message, OWNER, account, plan, HASH, HASH,
                Timestamp.from(ackAt.plusSeconds(30)), Timestamp.from(ackAt));
        for (var image : images) {
            String id = image.path("assetId").textValue();
            long version = image.path("version").longValue();
            jdbc.update("""
                    INSERT INTO marketing_publication_plan_image_ref(task_id,image_uuid,image_revision,image_hash,content_id,
                    content_revision,content_hash,actor_user_id,department_id,platform,account_id,binding_version,plan_id,plan_version,snapshot_hash)
                    VALUES (?,?,?,?,'mwd-isolated-loss',1,?,?,8,'PUBLICATION_MQ',?,1,?,1,?)
                    """, task, id, version, HASH, HASH, OWNER, account, plan, HASH);
            seedLossUse(attempt, UUID.fromString(id), version, version == 2 ? firstRight : secondRight);
        }
        return new ListingLossFixture(task, attempt, receipt, firstRight, secondRight);
    }

    private String seedListingRight(long account, UUID image, long version, Instant approvedAt) {
        String id = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO marketing_publication_right(right_id,account_id,binding_version,content_id,content_revision,
                   content_hash,image_uuid,image_version,image_hash,purpose,approved_by,evidence_ref,approved_at)
                VALUES (?,?,1,'mwd-isolated-loss',1,?,?,?,?,'SALES_PROMOTION',?,'isolated-original-right',?)
                """, id, account, HASH, image.toString(), version, HASH, ADMIN, Timestamp.from(approvedAt));
        return id;
    }

    private void revokeListingRight(String right, Instant revokedAt) {
        jdbc.update("UPDATE marketing_publication_right SET revoked_at=?,revoked_by=? WHERE right_id=?",
                Timestamp.from(revokedAt), ADMIN, right);
    }

    private record ListingLossFixture(String task, String attempt, String receipt, String firstRight, String secondRight) { }

    private <T> T whileSourceReadIsPaused(String sqlPrefix, Function<MarketingHandoffOpenWorkCut, T> read, Runnable write)
            throws Exception {
        return whileJdbcReadIsPaused(sqlPrefix, delayed -> read.apply(new MarketingHandoffOpenWorkCut(delayed, CLOCK)), write);
    }

    private <T> T whileJointReadIsPaused(String sqlPrefix, Function<MarketingHandoffJointArchive, T> read, Runnable write)
            throws Exception {
        return whileJdbcReadIsPaused(sqlPrefix, delayed -> read.apply(new MarketingHandoffJointArchive(delayed, CLOCK)), write);
    }

    private <T> T whileJdbcReadIsPaused(String sqlPrefix, Function<JdbcTemplate, T> read, Runnable write)
            throws Exception {
        var readStarted = new CountDownLatch(1);
        var proceed = new CountDownLatch(1);
        var delayedJdbc = new JdbcTemplate(Objects.requireNonNull(jdbc.getDataSource())) {
            @Override
            public <R> List<R> query(String sql, RowMapper<R> mapper, Object... args) {
                var rows = super.query(sql, mapper, args);
                if (sql.startsWith(sqlPrefix)) {
                    readStarted.countDown();
                    try {
                        if (!proceed.await(15, TimeUnit.SECONDS)) throw new IllegalStateException("等待并发验收超时");
                    } catch (InterruptedException stopped) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(stopped);
                    }
                }
                return rows;
            }
        };
        var executor = Executors.newSingleThreadExecutor();
        try {
            var reader = executor.submit(() -> {
                try (var ignored = signed(ADMIN, COMPANY, MarketingHandoffStation.ASSIGN, 8L)) {
                    return read.apply(delayedJdbc);
                }
            });
            assertThat(readStarted.await(15, TimeUnit.SECONDS)).isTrue();
            write.run();
            proceed.countDown();
            return reader.get(15, TimeUnit.SECONDS);
        } finally {
            proceed.countDown();
            executor.shutdownNow();
        }
    }

    private void seedOpenCase(String draft, byte[] digest) {
        var candidate = "mtc-" + new UUID(0, 176);
        var packet = "mtp-" + new UUID(0, 177);
        var decision = new UUID(0, 178).toString();
        var right = new UUID(0, 179).toString();
        var imageRight = new UUID(0, 180).toString();
        jdbc.update("""
                INSERT INTO marketing_department_channel(account_id,department_id,external_user_id,endpoint_key,bound_by)
                VALUES (7,8,'isolated-joint-channel','isolated-joint-endpoint',?)
                """, ADMIN);
        jdbc.update("""
                INSERT INTO marketing_trade_draft(draft_id,actor_user_id,source_system,source_id,marketing_use,current_revision)
                VALUES (?,?,'legacy-local','1','COMPLETED_CASE',1)
                """, draft, OWNER);
        jdbc.update("""
                INSERT INTO marketing_trade_draft_revision(draft_id,revision,actor_user_id,request_id,request_hash,
                   source_system,source_id,marketing_use,listing_version,basis_ref,title,body,content_digest,saved_ms)
                VALUES (?,1,?,'isolated-case-rev',?,'legacy-local','1','COMPLETED_CASE','v1','basis-fixture','合成标题','合成正文',?,1)
                """, draft, OWNER, digest, digest);
        jdbc.update("""
                INSERT INTO marketing_trade_image_candidate(candidate_id,draft_id,revision,actor_user_id,request_id,request_hash,
                   content_digest,image_uuid,image_revision,image_hash,marketing_use,listing_version,basis_ref,saved_ms)
                VALUES (?,?,1,?,'isolated-case-candidate',?,?,?,1,?,'COMPLETED_CASE','v1','basis-fixture',1)
                """, candidate, draft, OWNER, digest, digest, ORIGINAL.toString(), HASH);
        jdbc.update("""
                INSERT INTO marketing_trade_image_review_packet(packet_id,candidate_id,draft_id,revision,actor_user_id,request_id,
                   request_hash,preview_hash,preview_png,source_observed_ms,saved_ms)
                VALUES (?,?,?,1,?,'isolated-case-packet',?,?,?,1,1)
                """, packet, candidate, draft, OWNER, digest, digest, png);
        jdbc.update("""
                INSERT INTO marketing_case_body_right(right_id,account_id,binding_version,owner_user_id,draft_id,revision,
                   body_hash,reviewer_user_id,evidence_ref,expires_epoch)
                VALUES (?,7,1,?,?,1,?,?,'isolated-case-body',?)
                """, right, OWNER, draft, HASH, ADMIN, Instant.now().plusSeconds(300).getEpochSecond());
        jdbc.update("""
                INSERT INTO marketing_case_final_approval(decision_id,account_id,binding_version,owner_user_id,reviewer_user_id,
                   draft_id,packet_id,revision,preview_hash,body_hash,frozen_hash,basis_ref,body_right_id,image_right_id)
                VALUES (?,7,1,?,?,?,?,1,?,?,?,'basis-fixture',?,?)
                """, decision, OWNER, ADMIN, draft, packet, HASH, HASH, HASH, right, imageRight);
    }

    private void seedTradeRevision(String id, long owner, long revision, byte[] digest) {
        jdbc.update("""
                INSERT INTO marketing_trade_draft_revision(draft_id,revision,actor_user_id,request_id,request_hash,
                    source_system,source_id,marketing_use,listing_version,basis_ref,title,body,content_digest,saved_ms)
                VALUES (?,?,?,?,?,'legacy-local','1','SHOWCASE','v1','basis-fixture','合成标题','合成正文',?,1)
                """, id, revision, owner, id + ":" + revision, digest, digest);
    }

    private void seedPair() {
        ledger.recordCanonical(ASSIGNMENT, 0, ASSIGNED, ADMIN, "isolated-assignment", NOW.minusSeconds(30), NOW.plusSeconds(120));
        ledger.recordCanonical(DUTY, 0, ON_DUTY, ADMIN, "isolated-on-duty", NOW.minusSeconds(30), NOW.plusSeconds(120));
    }

    private void seedAssets() {
        original(ORIGINAL, OWNER);
        original(DERIVED_PARENT, RECEIVER);
        privateImage(IMPORTED, OWNER, 1);
        privateImage(FOREIGN, RECEIVER, 1);
        String app = new UUID(0, 51).toString();
        String decision = new UUID(0, 52).toString();
        jdbc.update("INSERT INTO marketing_derivative_application(application_id,requester_id,request_id,source_uuid,"
                + "source_revision,source_hash,requested_use,requested_at) VALUES (?,?,?,?,1,?,?,?)",
                app, OWNER, "isolated-material-app", DERIVED_PARENT.toString(), HASH, "站内使用", Timestamp.from(NOW));
        jdbc.update("INSERT INTO marketing_derivative_decision(decision_id,application_id,decided_by,decided_at,outcome)"
                + " VALUES (?,?,?,?,'APPROVE')", decision, app, RECEIVER, Timestamp.from(NOW));
        jdbc.update("INSERT INTO marketing_derivative_root_grant(grant_id,decision_id) VALUES (?,?)", GRANT.toString(), decision);
        jdbc.update("INSERT INTO marketing_root_derivative_draft(image_uuid,creator_id,request_id,source_uuid,source_revision,"
                + "source_hash,direct_grant_id,requested_use,content_hash,png_bytes,created_at) VALUES (?,?,?,?,1,?,?,?,?,?,?)",
                DERIVED.toString(), OWNER, "isolated-material-derived", DERIVED_PARENT.toString(), HASH,
                GRANT.toString(), "站内使用", HASH, png, Timestamp.from(NOW));
    }

    private void original(UUID image, long owner) {
        var batch = new UUID(1, owner).toString();
        jdbc.update("INSERT INTO marketing_draft_image_batch(batch_id,owner_user_id) VALUES (?,?)", batch, owner);
        appendOriginal(owner, image, new UUID(2, owner));
    }

    private void appendOriginal(long owner, UUID image, UUID item) {
        jdbc.update("INSERT INTO marketing_draft_image_success(batch_id,item_id,image_uuid,image_revision,image_hash)"
                + " VALUES (?,?,?,1,?)", new UUID(1, owner).toString(), item.toString(), image.toString(), HASH);
    }

    private void privateImage(UUID image, long owner, int slot) {
        jdbc.update("INSERT INTO marketing_private_image_import(image_uuid,owner_user_id,owner_slot,request_id,request_hash,"
                + "content_hash,png_bytes) VALUES (?,?,?,?,?,?,?)", image.toString(), owner, slot, image.toString(), HASH, HASH, png);
    }

    private <T> T withFreshListingFinalize(java.util.function.Supplier<T> action) {
        // 每次独立读取模拟同一审核员的新入站请求，不延长任何一条请求的授权。
        try (var ignored = signed(97, COMPANY, com.bkanent.common.authz.MarketingHandoffOperations.FINALIZE, 8L)) {
            return action.get();
        }
    }

    private AuthzRequestScope.Scope signed(long user, long company, String permission) {
        return signed(user, company, permission, null);
    }

    private AuthzRequestScope.Scope signed(long user, long company, String permission, Long department) {
        return signed(user, company, permission, department, new byte[0]);
    }

    private AuthzRequestScope.Scope signed(long user, long company, String permission, Long department, byte[] body) {
        return signed(user, company, permission, department, body, "/internal-synthetic/material-cut", ignored -> { });
    }

    private AuthzRequestScope.Scope signed(long user, long company, String permission, Long department, byte[] body,
            String path, java.util.function.Consumer<RequestBinding> capture) {
        return signed(user, company, List.of(permission), department, body, path, capture);
    }

    private AuthzRequestScope.Scope signed(long user, long company, List<String> operations, Long department, byte[] body,
            String path, java.util.function.Consumer<RequestBinding> capture) {
        return signedAt(user, company, operations, department, body, path, capture, Instant.now());
    }

    private AuthzRequestScope.Scope signedAt(long user, long company, List<String> operations, Long department, byte[] body,
            String path, java.util.function.Consumer<RequestBinding> capture, Instant now) {
        long epoch = now.getEpochSecond();
        var identities = new java.util.HashMap<String, Long>();
        identities.put(AuthzContract.COMPANY_IDENTITY, company);
        if (department != null) identities.put(AuthzContract.DEPARTMENT_IDENTITY, department);
        if (user == RECEIVER) identities.put("BROKER", ASSIGNED.broker());
        if (user==6 && company==100 && (MarketingHandoffSupplementalReceipt.PATH.equals(path)
                || MarketingHandoffSupplementalReceipt.LISTING_PENDING_PATH.equals(path)
                || MarketingHandoffSupplementalReceipt.LISTING_DRAFT_PATH.equals(path)
                || MarketingHandoffSupplementalReceipt.LISTING_RETURNED_PATH.equals(path)
                || MarketingHandoffSupplementalReceipt.LISTING_RETURNED_TRANSFER_PATH.equals(path)
                || MarketingHandoffSupplementalReceipt.LISTING_PENDING_TRANSFER_PATH.equals(path)
                || MarketingHandoffSupplementalReceipt.LISTING_FORMAL_APPOINTMENT_PATH.equals(path))) identities.put("BROKER",406L);
        var digest = AuthzCanonicalHash.bodyHash(body);
        byte[] random = new byte[32];
        new SecureRandom().nextBytes(random);
        String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        String actor = Long.toString(user);
        var binding = new RequestBinding("gateway", AUDIENCE, "POST", path, path, List.of(), UUID.randomUUID().toString(),
                null, null, digest, digest, nonce, epoch, epoch + 60);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot(actor, 1, 1, true, operations, null, identities,
                AuthzContract.ALGORITHM, KEY, null), auth.getPrivate());
        var hash = AuthzCanonicalHash.snapshotHash(snapshot);
        var context = AuthzSignature.sign(new AuthorizationContext(actor, 1, 0, hash, operations, AUDIENCE,
                binding.requestId(), null, null, digest, AuthzCanonicalHash.resolveRequestHash(TOKEN, binding), nonce,
                epoch, epoch + 60, epoch + 300, identities, AuthzContract.ALGORITHM, KEY, null), auth.getPrivate());
        var fresh = AuthzSignature.sign(new AuthzFreshness(actor, 1, 0, AuthorizationStatus.ACTIVE, hash, epoch, epoch + 30,
                nonce, AuthzContract.ALGORITHM, KEY, null), auth.getPrivate());
        capture.accept(binding);
        return AuthzRequestScope.verifyAndOpen(new AuthzResponse(snapshot, context, fresh), binding, TOKEN,
                AUDIENCE, "POST", path, null, body, Map.of(KEY, auth.getPublic()), now);
    }

    private static void assertFailure(AuthzErrorCode code, org.junit.jupiter.api.function.Executable action) {
        assertThat(assertThrows(AuthzException.class, action).code()).isEqualTo(code);
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }
    private static <T> T decodePendingTransferFixture(com.fasterxml.jackson.databind.ObjectMapper json,String wire,Class<T> type) {
        try { return json.readValue(wire,type); }
        catch (java.io.IOException malformed) { throw new IllegalStateException(malformed); }
    }

    private void seedTransferBoardReceipt(com.bkanent.common.authz.HandoffFinalizeCaseEvidence.Case scope,
            MarketingHandoffRecoveryInventory.SupplementalItem item,long receiver,String key) {
        jdbc.update("""
                INSERT INTO marketing_handoff_listing_supplement_receipt
                (company_id,department_id,outgoing_id,receiver_id,reviewer_id,assignment_ref,assignment_version,
                 duty_version,archive_version,cut_digest,supplement_version,item_ref,item_version,request_key,command_digest,
                 receipt_ref,received_at,item_kind) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,scope.company(),scope.department(),scope.outgoing(),receiver,scope.reviewer(),scope.assignment().toString(),
                scope.assignmentVersion(),scope.dutyVersion(),scope.archiveVersion(),scope.cutDigest(),
                MarketingHandoffRecoveryInventory.listingPendingTransferSupplementVersion(scope,item),
                item.opaqueRef(),item.versionDigest(),key,"3".repeat(64),UUID.randomUUID().toString(),
                java.sql.Timestamp.from(java.time.Instant.now()),item.kind());
    }

}
