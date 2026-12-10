package com.bkanent.marketing.a2a;

import com.bkanent.marketing.campaign.DepartmentPublicationAuthority;
import com.bkanent.marketing.config.MarketingAgentProperties;
import com.bkanent.marketing.draft.DraftImageLibraryService;
import com.bkanent.marketing.draft.DraftImageSelectionService;
import com.bkanent.marketing.draft.MarketingDraftWorkflowHandler;
import com.bkanent.marketing.draft.ReviewedImageArtifacts;
import com.bkanent.marketing.draft.MarketingDraftWorkflowService;
import com.bkanent.marketing.tool.MarketingTools;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import java.nio.file.Path;
import java.util.UUID;
import java.util.function.Supplier;

import static org.mockito.Mockito.mock;

/** Real Marketing official executor and transactional draft workflow, without legacy services or channels. */
@Configuration(proxyBeanMethods = false)
@EnableTransactionManagement(proxyTargetClass = true)
@Import({MarketingOfficialA2aAgent.class, MarketingDraftWorkflowService.class, MarketingDraftWorkflowHandler.class,
        DraftImageSelectionService.class, DraftImageLibraryService.class, ReviewedImageArtifacts.class,
        DepartmentPublicationAuthority.class,
        com.bkanent.marketing.draft.TradeMarketingImageCandidateService.class,
        com.bkanent.marketing.draft.TradeMarketingImageFindingService.class,
        com.bkanent.marketing.draft.TradeMarketingDraftRecoveryService.class})
@ComponentScan(basePackageClasses = MarketingDraftWorkflowService.class, useDefaultFilters = false,
        includeFilters = @ComponentScan.Filter(type = FilterType.REGEX, pattern = "com\\.bkanent\\.marketing\\.draft\\.MarketingDraftJdbcStore"))
class LocalDraftMarketingFixture {
    @Bean
    JdbcTemplate rehearsalJdbc(@Qualifier("rehearsalRoot") Path root, @Qualifier("rehearsalWork") Path work) throws Exception {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new FileSystemResource(
                root.resolve("sql/migrations/20261203_marketing_workflow_drafts.sql"))).execute(db);
        var jdbc = new JdbcTemplate(db);
        if (java.nio.file.Files.exists(work.getParent().resolve("trade-preflight-only"))) {
            for (String file : new String[]{"20261209_marketing_trade_draft.sql", "20261209_marketing_trade_draft_sale_origin.sql",
                    "20261209_marketing_trade_draft_review.sql", "20261209_marketing_trade_draft_decision.sql",
                    "20261210_marketing_trade_draft_return_reason.sql",
                    "20261204_marketing_draft_image_candidates.sql", "20261204_marketing_draft_image_selection.sql",
                    "20261204_marketing_draft_image_library.sql",
                    "20261209_marketing_trade_image_candidate.sql", "20261209_marketing_trade_image_review_packet.sql",
                    "20261209_marketing_trade_image_finding.sql", "20261209_marketing_trade_draft_correction.sql",
                    "20261210_marketing_trade_image_internal_confirmation.sql"}) {
                new ResourceDatabasePopulator(new FileSystemResource(root.resolve("sql/migrations/" + file))).execute(db);
            }
            String id = "mtd-55555555-5555-4555-8555-555555555555";
            var utf8 = java.nio.charset.StandardCharsets.UTF_8;
            String basis = "signing-approval:" + com.bkanent.common.authz.AuthzCanonicalHash.bodyHash(String.join("\n",
                    "listing-marketing-trade-candidate:v1","legacy-local","21","listing-v5","SHOWCASE",
                    "44444444-4444-4444-8444-444444444444","1234").getBytes(utf8));
            String title = "签约样板·内部草稿";
            String body = "历史签约流程示例，仅供内部草拟。本房源不作为在售房对外宣传，不接受购买咨询或带看预约。";
            String digest = com.bkanent.common.authz.AuthzCanonicalHash.bodyHash(String.join("\n","trade-marketing-content:v2",
                    "legacy-local","21","SHOWCASE","listing-v5",basis,title,body).getBytes(utf8));
            jdbc.update("INSERT INTO marketing_trade_draft VALUES (?,42,'legacy-local','21','SHOWCASE',1)",id);
            jdbc.update("""
                    INSERT INTO marketing_trade_draft_revision(draft_id,revision,actor_user_id,request_id,request_hash,
                      source_system,source_id,marketing_use,listing_version,basis_ref,title,body,content_digest,saved_ms)
                    VALUES (?,1,42,'trade-preflight-row',?,'legacy-local','21','SHOWCASE','listing-v5',?,?,?,?,1)
                    """,id,new byte[32],basis,title,body,java.util.HexFormat.of().parseHex(digest));
            String review = "mtr-55555555-5555-4555-8555-555555555555";
            jdbc.update("""
                    INSERT INTO marketing_trade_draft_review
                    VALUES (?, ?, 1, 42, 'fixture-review', ?, ?, 'legacy-local', '21', 'SHOWCASE',
                            'listing-v5', ?, 'ON_SALE', 1234, 2000)
                    """, review, id, new byte[32], java.util.HexFormat.of().parseHex(digest), basis);
            // 此只读联验预置提交历史，实际预览用同一个带标渲染器编码。
            var fixture = new com.bkanent.marketing.draft.LocalJourneyReviewedImages();
            var font = Path.of(getClass().getResource("/imagelabel/MarketingLabelFixture.ttf").toURI());
            var labeled = new com.bkanent.marketing.imagelabel.AiImageLabelService(font).label(fixture.original(), fixture.hash());
            String batch = UUID.randomUUID().toString();
            String image = UUID.randomUUID().toString();
            String candidate = "mti-" + UUID.randomUUID();
            String packet = "mtp-" + UUID.randomUUID();
            byte[] contentHash = java.util.HexFormat.of().parseHex(digest);
            byte[] previewHash = java.util.HexFormat.of().parseHex(labeled.sha256());
            jdbc.update("INSERT INTO marketing_draft_image_batch(batch_id,owner_user_id,listing_id) VALUES (?,42,21)", batch);
            jdbc.update("""
                    INSERT INTO marketing_draft_image_success(batch_id,item_id,image_uuid,image_revision,image_hash)
                    VALUES (?,?,?,1,?)
                    """, batch, UUID.randomUUID().toString(), image, fixture.hash());
            jdbc.update("""
                    INSERT INTO marketing_draft_image_publication(image_uuid,image_revision,image_hash,owner_user_id)
                    VALUES (?,1,?,42)
                    """, image, fixture.hash());
            jdbc.update("""
                    INSERT INTO marketing_trade_image_candidate
                    VALUES (?,?,1,42,'fixture-image',?,?,?,1,?,'SHOWCASE','listing-v5',?,2000)
                    """, candidate, id, new byte[32], contentHash, image, fixture.hash(), basis);
            jdbc.update("""
                    INSERT INTO marketing_trade_image_review_packet
                    VALUES (?,?,?,1,42,'fixture-packet',?,?,?,1234,2000)
                    """, packet, candidate, id, new byte[32], previewHash, labeled.bytes());
            String original = "mwd-55555555-5555-4555-8555-555555555555";
            String originalHash = "b".repeat(64);
            jdbc.update("INSERT INTO marketing_workflow_draft(content_id,owner_user_id,current_revision) VALUES (?,42,1)", original);
            jdbc.update("""
                    INSERT INTO marketing_workflow_draft_revision VALUES (?,1,?,'{}','{}',CURRENT_TIMESTAMP)
                    """, original, originalHash);
            jdbc.update("""
                    INSERT INTO marketing_trade_draft_sale_origin
                      (draft_id,actor_user_id,legacy_content_id,legacy_revision,legacy_hash)
                    VALUES (?,42,?,1,?)
                    """, id, original, originalHash);
            java.nio.file.Files.writeString(work.resolve("trade-draft-input.json"), new ObjectMapper().createObjectNode()
                    .put("draftId", id).put("contentDigest", digest).put("reviewId", review)
                    .put("packetId", packet).put("previewSha256", labeled.sha256())
                    .put("originalContentId", original).put("originalContentHash", originalHash).toString());
        }
        return jdbc;
    }

    @Bean
    com.bkanent.marketing.draft.TradeMarketingDraftService rehearsalTradeDraft(JdbcTemplate jdbc,
            DataSourceTransactionManager tx, ObjectMapper json) {
        return new com.bkanent.marketing.draft.TradeMarketingDraftService(jdbc,tx,
                mock(com.bkanent.marketing.service.MarketingCandidateReadClient.class),json);
    }

    @Bean
    DataSourceTransactionManager transactionManager(JdbcTemplate jdbc) {
        return new DataSourceTransactionManager(jdbc.getDataSource());
    }

    @Bean
    MarketingAgentProperties rehearsalMarketingProperties() { return new MarketingAgentProperties(); }

    @Bean
    MarketingTools rehearsalMarketingTools() {
        return mock(MarketingTools.class, call -> {
            if (call.getMethod().getDeclaringClass() == Object.class) return org.mockito.Mockito.RETURNS_DEFAULTS.answer(call);
            throw new AssertionError("Structured draft used a legacy Marketing tool");
        });
    }

    @Bean
    Supplier<JsonNode> rehearsalEvidence(JdbcTemplate jdbc, ObjectMapper json) {
        return () -> {
            var evidence = json.createObjectNode();
            for (String suffix : new String[]{"task", "revision", "receipt", "approval"}) {
                evidence.put(suffix, jdbc.queryForObject("SELECT COUNT(*) FROM marketing_workflow_draft_" + suffix, Integer.class));
            }
            evidence.put("verifiedTasks", jdbc.queryForObject("SELECT COUNT(*) FROM a2a_task_owner WHERE actor_id=42", Integer.class));
            evidence.put("priceNotices", jdbc.queryForObject("SELECT COUNT(*) FROM marketing_workflow_draft_audit WHERE event_kind='PRICE_NOTICE'", Integer.class));
            var revisions = evidence.putArray("revisionViews");
            jdbc.query("SELECT draft_json FROM marketing_workflow_draft_revision ORDER BY content_id,revision_no", row -> {
                try {
                    revisions.add(json.readTree(row.getString(1)));
                } catch (java.io.IOException failure) {
                    throw new java.io.UncheckedIOException(failure);
                }
            });
            var decisions = evidence.putArray("humanDecisions");
            jdbc.query("SELECT approval_id FROM marketing_workflow_draft_audit WHERE event_kind='HUMAN_DECISION' AND approval_id IS NOT NULL",
                    row -> { decisions.add(row.getString(1)); });
            var approvals = evidence.putArray("approvedRevisions");
            jdbc.query("SELECT approval_id, content_id, revision_no, confirmed_listing_snapshot_json FROM marketing_workflow_draft_approval", row -> {
                var approval = approvals.addObject().put("approvalId", row.getString(1)).put("contentId", row.getString(2))
                        .put("revision", row.getLong(3));
                try {
                    approval.set("listingSnapshot", json.readTree(row.getString(4)));
                } catch (java.io.IOException failure) {
                    throw new java.io.UncheckedIOException(failure);
                }
            });
            return evidence;
        };
    }
}
