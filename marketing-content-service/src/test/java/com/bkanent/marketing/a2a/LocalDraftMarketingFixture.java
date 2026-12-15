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
        DraftImageSelectionService.class, DraftImageLibraryService.class,
        DepartmentPublicationAuthority.class,
        com.bkanent.marketing.draft.TradeMarketingImageCandidateService.class,
        com.bkanent.marketing.draft.TradeMarketingImageFindingService.class,
        com.bkanent.marketing.draft.TradeMarketingDraftRecoveryService.class})
@ComponentScan(basePackageClasses = MarketingDraftWorkflowService.class, useDefaultFilters = false,
        includeFilters = @ComponentScan.Filter(type = FilterType.REGEX, pattern = "com\\.bkanent\\.marketing\\.draft\\.MarketingDraftJdbcStore"))
class LocalDraftMarketingFixture {
    @Bean
    JdbcTemplate rehearsalJdbc(@Qualifier("rehearsalRoot") Path root, @Qualifier("rehearsalWork") Path work) throws Exception {
        var nativeFixture = work.getParent().resolve("native-prepare-fixture");
        if (java.nio.file.Files.isRegularFile(nativeFixture)) {
            var fixture = java.nio.file.Files.readAllLines(nativeFixture);
            if (fixture.size() != 3 || !fixture.get(0).matches("[0-9]{1,5}")) throw new IllegalStateException();
            var ds = new org.springframework.jdbc.datasource.DriverManagerDataSource("jdbc:mysql://127.0.0.1:" + fixture.get(0)
                    + "/bk_marketing?sslMode=DISABLED&allowPublicKeyRetrieval=true", "bk_publication_marketing_probe", fixture.get(1));
            var nativeJdbc = new JdbcTemplate(ds);
            if (!fixture.get(2).equals(nativeJdbc.queryForObject("SELECT nonce FROM bk_publication_prepare_fixture", String.class))) {
                throw new IllegalStateException("Incorrect native publication fixture");
            }
            return nativeJdbc;
        }
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new FileSystemResource(
                root.resolve("sql/migrations/20261203_marketing_workflow_drafts.sql"))).execute(db);
        var jdbc = new JdbcTemplate(db);
        if (java.nio.file.Files.exists(work.getParent().resolve("trade-preflight-only"))) {
            for (String file : new String[]{"20261209_marketing_trade_draft.sql",
                    "20261213_marketing_trade_draft_original_scope.sql", "20261209_marketing_trade_draft_sale_origin.sql",
                    "20261209_marketing_trade_draft_review.sql", "20261209_marketing_trade_draft_decision.sql",
                    "20261210_marketing_trade_draft_return_reason.sql",
                    "20261204_marketing_draft_image_candidates.sql", "20261204_marketing_draft_image_selection.sql",
                    "20261204_marketing_draft_image_library.sql",
                    "20261209_marketing_trade_image_candidate.sql", "20261209_marketing_trade_image_review_packet.sql",
                    "20261209_marketing_trade_image_finding.sql", "20261209_marketing_trade_draft_correction.sql",
                    "20261210_marketing_trade_image_internal_confirmation.sql", "20261212_marketing_trade_image_group_evidence.sql",
                    "20261212_marketing_trade_image_group_submission.sql",
                    "20261212_marketing_trade_image_group_confirmation.sql",
                    "20261212_marketing_trade_image_group_decision.sql", "20261212_marketing_trade_image_group_right.sql", "20261212_marketing_trade_image_group_source_proof.sql", "20261212_marketing_trade_image_group_preview_handoff.sql", "20261212_marketing_trade_image_group_final_approval.sql"}) {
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
            if (java.nio.file.Files.isRegularFile(work.getParent().resolve("trade-rpc-port"))) {
                seedSaleSource(jdbc, "mwd-33333333-3333-4333-8333-333333333333", "c".repeat(64), 11);
                seedSaleSource(jdbc, "mwd-44444444-4444-4444-8444-444444444444", "e".repeat(64), 13);
                seedSaleSource(jdbc, "mwd-77777777-7777-4777-8777-777777777777", "f".repeat(64), 11);
            }
            java.nio.file.Files.writeString(work.resolve("trade-draft-input.json"), new ObjectMapper().createObjectNode()
                    .put("draftId", id).put("contentDigest", digest).put("reviewId", review)
                    .put("packetId", packet).put("previewSha256", labeled.sha256())
                    .put("originalContentId", original).put("originalContentHash", originalHash).toString());
        }
        return jdbc;
    }

    private static void seedSaleSource(JdbcTemplate jdbc, String content, String hash, int listing) {
        var json = new ObjectMapper();
        var draft = json.createObjectNode().put("body", "这套房还在出售并接受带看");
        draft.putObject("listingSnapshot").put("status", "ON_SALE").putObject("listingRef")
                .put("sourceSystem", "legacy-local").put("sourceId", Integer.toString(listing));
        jdbc.update("INSERT INTO marketing_workflow_draft(content_id,owner_user_id,current_revision) VALUES (?,123,1)", content);
        jdbc.update("INSERT INTO marketing_workflow_draft_revision VALUES (?,1,?,?,?,CURRENT_TIMESTAMP)", content, hash,
                draft.toString(), json.createObjectNode().put("listingId", Integer.toString(listing))
                        .put("listingStatus", "ON_SALE").toString());
    }

    @Bean
    com.bkanent.marketing.draft.TradeMarketingDraftService rehearsalTradeDraft(JdbcTemplate jdbc,
            DataSourceTransactionManager tx, ObjectMapper json, @Qualifier("rehearsalWork") Path work) throws Exception {
        var parent = work.getParent();
        var portFile = parent.resolve("trade-rpc-port");
        if (!java.nio.file.Files.exists(portFile)) {
            return new com.bkanent.marketing.draft.TradeMarketingDraftService(jdbc, tx,
                    mock(com.bkanent.marketing.service.MarketingCandidateReadClient.class), json);
        }
        int port = Integer.parseInt(java.nio.file.Files.readString(portFile));
        var client = java.net.http.HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(2)).build();
        var base = java.net.URI.create("http://127.0.0.1:" + port);
        var fence = java.nio.file.Files.readString(parent.resolve("trade-rpc-fence"));
        var rpc = mock(com.bkanent.common.rpc.ListingBusinessSourceRpcService.class);
        org.mockito.Mockito.when(rpc.marketingCandidates(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenAnswer(call -> tradeAuthority(client, base, fence, json, "/candidates",
                        call.getArgument(0), call.getArgument(1), com.bkanent.common.listing.ListingMarketingCandidatePage.class));
        org.mockito.Mockito.when(rpc.checkMarketingCandidate(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenAnswer(call -> tradeAuthority(client, base, fence, json, "/check",
                        call.getArgument(0), call.getArgument(1), com.bkanent.common.listing.ListingMarketingCandidatePage.Item.class));
        var candidates = new com.bkanent.marketing.service.MarketingCandidateReadClient("trade-key",
                java.nio.file.Files.readString(parent.resolve("trade-rpc-secret")));
        org.springframework.test.util.ReflectionTestUtils.setField(candidates, "listings", rpc);
        return new com.bkanent.marketing.draft.TradeMarketingDraftService(jdbc, tx, candidates, json);
    }

    private static <T> T tradeAuthority(java.net.http.HttpClient client, java.net.URI base, String fence,
                                         ObjectMapper json, String path, Object request, Object envelope, Class<T> type) throws Exception {
        // 只适配隔离进程之间的测试传输，不改 DTO、签名、授权或权威业务答复。
        org.junit.jupiter.api.Assertions.assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
        var wire = java.net.http.HttpRequest.newBuilder(base.resolve(path)).timeout(java.time.Duration.ofSeconds(7))
                .header("X-Trade-Rehearsal", fence).POST(java.net.http.HttpRequest.BodyPublishers.ofString(
                        json.writeValueAsString(java.util.Map.of("request", request, "envelope", envelope)))).build();
        java.net.http.HttpResponse<String> response;
        try {
            response = client.send(wire, java.net.http.HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new com.bkanent.common.rag.RagException(com.bkanent.common.rag.RagErrorCode.DEPENDENCY_UNAVAILABLE);
        } catch (java.io.IOException failure) {
            throw new com.bkanent.common.rag.RagException(com.bkanent.common.rag.RagErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        if (response.statusCode() == 422) throw new com.bkanent.common.rag.RagException(
                com.bkanent.common.rag.RagErrorCode.valueOf(json.readTree(response.body()).path("error").asText()));
        if (response.statusCode() != 200) throw new com.bkanent.common.rag.RagException(
                com.bkanent.common.rag.RagErrorCode.DEPENDENCY_UNAVAILABLE);
        return json.readValue(response.body(), type);
    }

    @Bean
    ReviewedImageArtifacts rehearsalArtifacts(JdbcTemplate jdbc,
            org.springframework.beans.factory.ObjectProvider<DraftImageLibraryService> library,
            @Qualifier("rehearsalWork") Path work) throws Exception {
        if (java.nio.file.Files.exists(work.getParent().resolve("trade-preflight-only"))) {
            return new com.bkanent.marketing.draft.LocalJourneyReviewedImages().artifacts(jdbc, library);
        }
        return new ReviewedImageArtifacts(jdbc, library, "", "", "", "", "");
    }

    private void seedSelectedTradeImage(JdbcTemplate jdbc, ObjectMapper json, Path work, JsonNode evidence) {
        Path marker = work.getParent().resolve("trade-selected-test-image");
        if (!java.nio.file.Files.isRegularFile(marker)) return;
        try {
            String draftId = java.nio.file.Files.readString(marker);
            String image = "11223344-1122-4122-8122-112233445566";
            String batch = "11223344-1122-4122-8122-112233445567";
            String candidate = "mti-" + draftId.substring(4);
            var source = new com.bkanent.marketing.draft.LocalJourneyReviewedImages();
            var font = Path.of(getClass().getResource("/imagelabel/MarketingLabelFixture.ttf").toURI());
            var labeled = new com.bkanent.marketing.imagelabel.AiImageLabelService(font).label(source.original(), source.hash());
            if (jdbc.queryForObject("SELECT COUNT(*) FROM marketing_trade_image_candidate WHERE candidate_id=?", Long.class,
                    candidate) == 0) {
                // 只预置合成候选；选图、带标重算、来源复查与冻结由真实写入口完成。
                if (jdbc.queryForObject("SELECT COUNT(*) FROM marketing_draft_image_batch WHERE batch_id=?", Long.class, batch) == 0) {
                    jdbc.update("INSERT INTO marketing_draft_image_batch(batch_id,owner_user_id,listing_id) VALUES (?,123,11)", batch);
                    jdbc.update("""
                            INSERT INTO marketing_draft_image_success(batch_id,item_id,image_uuid,image_revision,image_hash)
                            VALUES (?,?,?,1,?)
                            """, batch, UUID.randomUUID().toString(), image, source.hash());
                    jdbc.update("""
                            INSERT INTO marketing_draft_image_publication(image_uuid,image_revision,image_hash,owner_user_id)
                            VALUES (?,1,?,123)
                            """, image, source.hash());
                }
                int staged = jdbc.update("""
                        INSERT INTO marketing_trade_image_candidate(candidate_id,draft_id,revision,actor_user_id,request_id,
                            request_hash,content_digest,image_uuid,image_revision,image_hash,marketing_use,listing_version,basis_ref,saved_ms)
                        SELECT ?,draft_id,revision,123,?,?,content_digest,?,1,?,
                            marketing_use,listing_version,basis_ref,saved_ms
                        FROM marketing_trade_draft_revision WHERE draft_id=? AND revision=1 AND actor_user_id=123
                        """, candidate, "selected-graphic:" + draftId, new byte[32], image, source.hash(), draftId);
                if (staged != 1) throw new IllegalStateException("Unexpected fixture image draft");
            }
            ((com.fasterxml.jackson.databind.node.ObjectNode) evidence).putObject("selectedImage")
                    .put("candidateId", candidate).put("imageUuid", image).put("imageVersion", 1)
                    .put("imageHash", source.hash()).put("previewSha256", labeled.sha256());
            ((com.fasterxml.jackson.databind.node.ObjectNode) evidence).put("selectedPackets", jdbc.queryForObject(
                    "SELECT COUNT(*) FROM marketing_trade_image_review_packet WHERE draft_id=?", Long.class, draftId));
        } catch (Exception e) {
            throw new IllegalStateException("Selected fixture image was not prepared", e);
        }
    }

    private static void applyPendingReadFixture(JdbcTemplate jdbc, Path work) {
        Path marker = work.getParent().resolve("trade-pending-read-transition");
        if (!java.nio.file.Files.isRegularFile(marker)) return;
        try {
            String transition = java.nio.file.Files.readString(marker);
            String draftId = java.nio.file.Files.readString(work.getParent().resolve(transition.contains("TEXT")
                    ? "trade-selected-test-text" : "trade-selected-test-image"));
            java.nio.file.Files.delete(marker);
            String imageId = "11223344-1122-4122-8122-112233445566";
            // 明确的合成持久状态变化只用于确认列表投影，不作为真实审批操作的证明。
            switch (transition) {
                case "STALE_IMAGE" -> jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=2 WHERE image_uuid=?", imageId);
                case "RESTORE_IMAGE" -> jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=1 WHERE image_uuid=?", imageId);
                case "NEW_DRAFT_REVISION", "NEW_TEXT_DRAFT_REVISION" -> {
                    jdbc.update("""
                            INSERT INTO marketing_trade_draft_revision(draft_id,revision,actor_user_id,request_id,request_hash,
                                source_system,source_id,marketing_use,listing_version,basis_ref,title,body,content_digest,saved_ms)
                            SELECT draft_id,2,actor_user_id,'fixture-new-head',request_hash,source_system,source_id,marketing_use,
                                listing_version,basis_ref,title,body,content_digest,saved_ms+1
                            FROM marketing_trade_draft_revision WHERE draft_id=? AND revision=1
                            """, draftId);
                    jdbc.update("UPDATE marketing_trade_draft SET current_revision=2 WHERE draft_id=?", draftId);
                }
                case "RESTORE_DRAFT_REVISION", "RESTORE_TEXT_DRAFT_REVISION" -> {
                    jdbc.update("UPDATE marketing_trade_draft SET current_revision=1 WHERE draft_id=?", draftId);
                    jdbc.update("DELETE FROM marketing_trade_draft_revision WHERE draft_id=? AND revision=2", draftId);
                }
                default -> throw new IllegalArgumentException("Unknown pending read fixture");
            }
        } catch (java.io.IOException unavailable) {
            throw new IllegalStateException("Pending read fixture is unavailable", unavailable);
        }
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
    Supplier<JsonNode> rehearsalEvidence(JdbcTemplate jdbc, ObjectMapper json, @Qualifier("rehearsalWork") Path work) {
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
            if (jdbc.queryForObject("SELECT COUNT(*) FROM marketing_workflow_draft WHERE owner_user_id=123", Integer.class) > 0) {
                evidence.put("showcaseWrites", jdbc.queryForObject(
                        "SELECT COUNT(*) FROM marketing_trade_draft_revision WHERE actor_user_id=123", Integer.class));
                evidence.put("showcaseApprovals", jdbc.queryForObject(
                        "SELECT COUNT(*) FROM marketing_trade_draft_review WHERE actor_user_id=123", Integer.class));
                evidence.put("showcaseDecisions", jdbc.queryForObject(
                        "SELECT COUNT(*) FROM marketing_trade_draft_decision WHERE actor_user_id=123", Integer.class));
                var reasons = evidence.putArray("showcaseReturnReasons");
                jdbc.query("""
                        SELECT n.reason FROM marketing_trade_draft_return_reason n JOIN marketing_trade_draft_decision d
                        ON d.decision_id=n.decision_id WHERE d.actor_user_id=123 ORDER BY n.decision_id
                        """, row -> { reasons.add(row.getString(1)); });
                var imageFindings = evidence.putArray("showcaseImageFindings");
                jdbc.query("""
                        SELECT finding_id,reason_code FROM marketing_trade_image_finding WHERE actor_user_id=123 ORDER BY finding_id
                        """, row -> { imageFindings.addObject().put("findingId", row.getString(1)).put("reason", row.getString(2)); });
                var imageConfirmations = evidence.putArray("showcaseImageConfirmations");
                jdbc.query("""
                        SELECT confirmation_id,packet_id FROM marketing_trade_image_internal_confirmation WHERE actor_user_id=123
                        ORDER BY confirmation_id
                        """, row -> { imageConfirmations.addObject().put("confirmationId", row.getString(1)).put("packetId", row.getString(2)); });
                var saved = evidence.putArray("showcases");
                jdbc.query("SELECT draft_id,title,body FROM marketing_trade_draft_revision WHERE actor_user_id=123 ORDER BY draft_id",
                        row -> { saved.addObject().put("draftId", row.getString(1)).put("title", row.getString(2)).put("body", row.getString(3)); });
            }
            seedSelectedTradeImage(jdbc, json, work, evidence);
            applyPendingReadFixture(jdbc, work);
            return evidence;
        };
    }
}
