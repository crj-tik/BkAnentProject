package com.bkanent.marketing.a2a;

import com.bkanent.marketing.campaign.*;
import com.bkanent.marketing.campaign.xiaohongshu.LocalPublicationChannel;
import com.bkanent.marketing.draft.LocalJourneyReviewedImages;
import com.bkanent.marketing.draft.DraftImageLibraryService;
import com.bkanent.marketing.draft.DraftImageSelectionService.ImageRef;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.AuthorizationContext;
import org.springframework.beans.factory.ObjectProvider;
import com.bkanent.marketing.draft.ReviewedImageArtifacts;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.UUID;
import java.util.function.Supplier;

import static com.bkanent.marketing.campaign.xiaohongshu.LocalPublicationChannel.ACCOUNT;

/** No prefabricated Marketing approvals or delivery rows. Media and department bootstrap data are synthetic. */
@Configuration(proxyBeanMethods = false)
@Import({LocalDraftMarketingFixture.class, ApprovedPublicationContent.class, DepartmentPublicationDeliveryLedger.class,
        DepartmentPublicationHandler.class, DepartmentPublicationWorkflow.class, DepartmentPublicationReviewService.class})
class LocalJourneyMarketingFixture {
    private static final String IMAGE = "40fef8ca-db9f-453e-a478-9309da43b7af";

    @Bean
    LocalJourneyReviewedImages localJourneyImages() throws Exception { return new LocalJourneyReviewedImages(); }

    @Bean
    @Primary
    ReviewedImageArtifacts journeyArtifacts(JdbcTemplate jdbc, LocalJourneyReviewedImages source,
            ObjectProvider<DraftImageLibraryService> library) {
        return source.artifacts(jdbc, library);
    }

    @Bean
    LocalPublicationChannel journeyChannel(JdbcTemplate jdbc, ApprovedPublicationContent approved,
            @Qualifier("journeyArtifacts") ReviewedImageArtifacts artifacts, @Qualifier("rehearsalRoot") Path root,
            @Qualifier("rehearsalWork") Path work, LocalJourneyReviewedImages source, ObjectMapper json) throws Exception {
        Files.writeString(work.resolve("asset-spec.json"), json.createObjectNode().put("assetId", IMAGE)
                .put("version", 1).put("contentHash", source.hash()).toString());
        var populator = new ResourceDatabasePopulator();
        for (String migration : new String[]{"20261204_marketing_draft_image_candidates.sql",
                "20261204_marketing_draft_image_selection.sql", "20261204_marketing_draft_image_library.sql",
                "20261204_marketing_reviewed_image_artifacts.sql",
                "20261204_campaign_department_authority.sql", "20261204_marketing_publication_workflow.sql",
                "20261215_marketing_publication_prepare_origin.sql",
                "20261204_marketing_publication_delivery.sql", "20261215_marketing_publication_click_origin.sql",
                "20261215_marketing_publication_login_origin.sql",
                "20261204_marketing_publication_review.sql",
                "20261205_marketing_publication_verification.sql", "20261205_marketing_publication_image_update.sql",
                "20261209_marketing_publication_resend_origin.sql"}) {
            populator.addScript(new FileSystemResource(root.resolve("sql/migrations").resolve(migration)));
        }
        populator.execute(jdbc.getDataSource());
        jdbc.execute("""
                CREATE TABLE marketing_campaign_account (id BIGINT PRIMARY KEY,platform VARCHAR(32),
                  external_account_ref VARCHAR(128),data_mode VARCHAR(16),active TINYINT)
                """);
        jdbc.update("INSERT INTO marketing_campaign_account VALUES (?,'XIAOHONGSHU',?,'REAL',1)",
                ACCOUNT.accountId(), ACCOUNT.externalUserId());
        jdbc.update("""
                INSERT INTO marketing_department_channel
                  (account_id,department_id,external_user_id,endpoint_key,binding_version,bound_by) VALUES (?,?,?,?,?,1)
                """, ACCOUNT.accountId(), ACCOUNT.departmentId(), ACCOUNT.externalUserId(), ACCOUNT.endpointKey(), ACCOUNT.version());
        jdbc.update("""
                INSERT INTO marketing_department_channel_grant
                  (account_id,actor_user_id,operation,binding_version,assigned_by) VALUES (?,42,'PUBLISH',?,1)
                """, ACCOUNT.accountId(), ACCOUNT.version());
        return new LocalPublicationChannel(Files.createDirectory(work.resolve("staging")), approved, artifacts,
                () -> Files.isRegularFile(work.resolve("channel-timeout")));
    }

    @Bean
    VerifiedPublicationPort verifiedPublicationPort(LocalPublicationChannel channel) { return channel.port(); }

    @Bean
    org.springframework.test.web.servlet.MockMvc rehearsalDraftReads(
            com.bkanent.marketing.draft.MarketingDraftWorkflowService workflow, @Qualifier("rehearsalWork") Path work)
            throws IOException {
        var ingress = new com.bkanent.common.authz.AuthzIngressFilter("/marketing", "marketing-content-service",
                com.bkanent.common.authz.AuthzContract.MAX_BODY_BYTES,
                java.util.Map.of("fixture-auth", Files.readString(work.getParent().resolve("authority.pub"))));
        return org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(
                        new com.bkanent.marketing.draft.DraftImageController(null, null, workflow))
                .setControllerAdvice(new com.bkanent.common.authz.AuthzRestExceptionHandler()).addFilters(ingress).build();
    }

    @Bean
    Runnable rehearsalBeforeRequest(JdbcTemplate jdbc, ObjectMapper json, LocalJourneyReviewedImages source,
                                     DraftImageLibraryService library,
                                     @Qualifier("rehearsalWork") Path work) {
        return () -> {
            try {
                var select = work.resolve("select-fixture-image");
                if (Files.isRegularFile(select)) {
                    var ref = json.readTree(Files.readString(select));
                    Files.delete(select);
                    selectFixtureImage(jdbc, ref, source.hash());
                }
                if (Files.deleteIfExists(work.resolve("publish-fixture-image-v2"))) {
                    publishEditedImage(library, source.hash());
                }
                if (Files.deleteIfExists(work.resolve("allow-fixture-publication"))) {
                    // Provision only the simulated channel's right for the exact independently approved image revision.
                    int count = jdbc.update("""
                            INSERT INTO marketing_publication_right
                              (right_id,account_id,binding_version,content_id,content_revision,content_hash,image_uuid,image_version,
                               image_hash,purpose,approved_by,evidence_ref)
                            SELECT ?,?,?,a.content_id,a.revision_no,r.content_hash,i.image_uuid,i.image_version,i.source_hash,
                              'SALES_PROMOTION',1,'test-only-right'
                            FROM marketing_workflow_draft_approval a
                            JOIN marketing_workflow_draft_revision r ON r.content_id=a.content_id AND r.revision_no=a.revision_no
                            JOIN marketing_reviewed_image_artifact i ON i.content_id=a.content_id AND i.draft_revision=a.revision_no
                            JOIN marketing_draft_image_publication p ON p.image_uuid=i.image_uuid
                              AND p.image_revision=i.image_version AND p.image_hash=i.source_hash
                            WHERE a.owner_user_id=42 AND i.image_uuid=?
                            """, UUID.randomUUID().toString(), ACCOUNT.accountId(), ACCOUNT.version(), IMAGE);
                    if (count != 1) throw new IllegalStateException("Expected one normally approved image draft");
                }
            } catch (IOException failed) {
                throw new IllegalStateException("Could not read synthetic rehearsal input", failed);
            }
        };
    }

    private static void publishEditedImage(DraftImageLibraryService library, String oldHash) throws IOException {
        var image = new java.awt.image.BufferedImage(640, 400, java.awt.image.BufferedImage.TYPE_INT_RGB);
        image.setRGB(42, 42, 0x00ff00);
        var bytes = new java.io.ByteArrayOutputStream();
        if (!javax.imageio.ImageIO.write(image, "png", bytes)) throw new IOException("Fixture PNG writer unavailable");
        var origin = new ImageRef(UUID.fromString(IMAGE), 1, oldHash);
        var identity = org.mockito.Mockito.mock(AuthorizationContext.class);
        var current = org.mockito.Mockito.mock(com.bkanent.common.authz.AuthzResponse.class);
        org.mockito.Mockito.when(identity.actorId()).thenReturn("42");
        org.mockito.Mockito.when(current.context()).thenReturn(identity);
        try (var scope = org.mockito.Mockito.mockStatic(AuthzRequestScope.class)) {
            scope.when(AuthzRequestScope::requireCurrent).thenReturn(current);
            var edit = library.saveEdited(origin, bytes.toByteArray());
            library.publish(edit);
            library.publish(edit); // Exact repeat does not add another upgrade event.
        }
    }

    private static void selectFixtureImage(JdbcTemplate jdbc, JsonNode ref, String hash) {
        String id = ref.path("contentId").textValue();
        long revision = ref.path("revision").longValue();
        var existing = jdbc.queryForList("""
                SELECT owner_user_id,image_revision,image_hash FROM marketing_draft_image_publication WHERE image_uuid=?
                """, IMAGE);
        if (existing.isEmpty()) {
            String batch = UUID.randomUUID().toString();
            int count = jdbc.update("""
                    INSERT INTO marketing_draft_image_batch(batch_id,owner_user_id,listing_id,draft_content_id,draft_revision_no,draft_content_hash)
                    SELECT ?,42,?,d.content_id,r.revision_no,r.content_hash FROM marketing_workflow_draft d
                    JOIN marketing_workflow_draft_revision r ON r.content_id=d.content_id AND r.revision_no=d.current_revision
                    WHERE d.owner_user_id=42 AND d.content_id=? AND r.revision_no=? AND r.content_hash=?
                    """, batch, ref.path("listingId").longValue(), id, revision, ref.path("contentHash").textValue());
            if (count != 1) throw new IllegalStateException("Expected exact current fixture draft");
            jdbc.update("""
                    INSERT INTO marketing_draft_image_success(batch_id,item_id,image_uuid,image_revision,image_hash) VALUES (?,?,?,1,?)
                    """, batch, UUID.randomUUID().toString(), IMAGE, hash);
            jdbc.update("""
                    INSERT INTO marketing_draft_image_publication(image_uuid,image_revision,image_hash,owner_user_id) VALUES (?,1,?,42)
                    """, IMAGE, hash);
        } else {
            // 第二份独立合成稿引用同一原图版，不重复创建图库事实。
            var head = existing.get(0);
            if (existing.size() != 1 || ((Number) head.get("OWNER_USER_ID")).longValue() != 42
                    || ((Number) head.get("IMAGE_REVISION")).longValue() != 1 || !hash.equals(head.get("IMAGE_HASH"))) {
                throw new IllegalStateException("不是本轮合成素材的原发布版");
            }
            int count = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM marketing_workflow_draft d
                    JOIN marketing_workflow_draft_revision r ON r.content_id=d.content_id AND r.revision_no=d.current_revision
                    WHERE d.owner_user_id=42 AND d.content_id=? AND r.revision_no=? AND r.content_hash=?
                    """, Integer.class, id, revision, ref.path("contentHash").textValue());
            if (count != 1) throw new IllegalStateException("第二份合成稿不是原经办人的当前修订");
        }
        jdbc.update("""
                INSERT INTO marketing_draft_image_selection(draft_content_id,draft_revision_no,image_uuid,selected_image_revision,
                  selected_image_hash,selected_by) VALUES (?,?,?,1,?,42)
                """, id, revision, IMAGE, hash);
    }

    @Bean
    Supplier<JsonNode> journeyMarketingEvidence(JdbcTemplate jdbc, LocalPublicationChannel channel,
            @Qualifier("rehearsalEvidence") Supplier<JsonNode> drafts) {
        return () -> {
            var result = (com.fasterxml.jackson.databind.node.ObjectNode) drafts.get();
            var attempts = result.putArray("attempts");
            jdbc.query("""
                    SELECT a.attempt_id,a.receipt_id,a.content_id,a.content_revision,a.content_hash,a.status,a.attempt_version,w.run_id
                    FROM marketing_publication_delivery_attempt a JOIN marketing_publication_workflow w ON w.task_id=a.task_id
                    """, row -> {
                attempts.addObject().put("attemptId", row.getString("attempt_id")).put("receiptId", row.getString("receipt_id"))
                        .put("contentId", row.getString("content_id")).put("revision", row.getLong("content_revision"))
                        .put("contentHash", row.getString("content_hash")).put("status", row.getString("status"))
                        .put("attemptVersion", row.getLong("attempt_version")).put("runId", row.getString("run_id"));
            });
            var corrections = result.putArray("corrections");
            jdbc.query("""
                    SELECT c.correction_id,c.attempt_id,c.previous_status,c.decision,c.operator_user_id,c.reason,
                           r.attempt_id AS resend_id
                    FROM marketing_publication_delivery_correction c
                    LEFT JOIN marketing_publication_delivery_resend r ON r.correction_id=c.correction_id
                    """, row -> {
                corrections.addObject().put("correctionId", row.getString("correction_id"))
                        .put("attemptId", row.getString("attempt_id")).put("previousStatus", row.getString("previous_status"))
                        .put("decision", row.getString("decision")).put("operatorUserId", row.getString("operator_user_id"))
                        .put("reason", row.getString("reason")).put("resendAttemptId", row.getString("resend_id"));
            });
            var origins = result.putArray("resendOrigins");
            jdbc.query("""
                    SELECT w.run_id,o.correction_id,c.attempt_id
                    FROM marketing_publication_resend_origin o
                    JOIN marketing_publication_workflow w ON w.task_id=o.task_id
                    JOIN marketing_publication_delivery_correction c ON c.correction_id=o.correction_id
                    ORDER BY w.run_id
                    """, row -> {
                origins.addObject().put("runId", row.getString(1)).put("correctionId", row.getString(2))
                        .put("originalAttemptId", row.getString(3));
            });
            var payloads = result.putArray("payloads");
            for (var submission : channel.submissions()) {
                var output = payloads.addObject().put("body", submission.body()).put("title", submission.title());
                var images = output.putArray("imageHashes");
                for (byte[] image : submission.images()) images.add(digest(image));
            }
            result.put("draftApprovals", jdbc.queryForObject("SELECT COUNT(*) FROM marketing_workflow_draft_approval", Integer.class));
            result.put("deliveredArtifacts", jdbc.queryForObject("""
                    SELECT COUNT(*) FROM marketing_reviewed_image_artifact i
                    JOIN marketing_publication_delivery_attempt a ON a.content_id=i.content_id AND a.content_revision=i.draft_revision
                    """, Integer.class));
            result.put("imageUpgrades", jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_image_upgrade", Integer.class));
            jdbc.query("SELECT run_id,task_id FROM marketing_publication_workflow WHERE run_id='registered-listing-stale-plan'",
                    row -> { result.put("stalePlanTaskId", row.getString("task_id")); });
            String renderedHash = jdbc.query("""
                    SELECT i.rendered_hash FROM marketing_reviewed_image_artifact i
                    JOIN marketing_draft_image_publication p ON p.image_uuid=i.image_uuid AND p.image_revision=i.image_version
                    WHERE i.image_uuid=?
                    """, rows -> rows.next() ? rows.getString(1) : null, IMAGE);
            result.put("fixtureAssetHash", renderedHash);
            return result;
        };
    }

    private static String digest(byte[] bytes) {
        try { return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (java.security.NoSuchAlgorithmException failed) { throw new AssertionError(failed); }
    }
}
