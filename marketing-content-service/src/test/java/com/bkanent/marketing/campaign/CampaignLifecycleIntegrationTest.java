package com.bkanent.marketing.campaign;

import com.bkanent.common.marketing.campaign.CampaignConfirmRequest;
import com.bkanent.common.marketing.campaign.CampaignDataMode;
import com.bkanent.common.marketing.campaign.CampaignPlanPrepareRequest;
import com.bkanent.common.marketing.campaign.CampaignTargetRequest;
import com.bkanent.common.marketing.campaign.MarketingContentDraftResponse;
import com.bkanent.common.marketing.campaign.MarketingContentDraftsResponse;
import com.bkanent.common.authz.AuthorizationContext;
import com.bkanent.common.authz.AuthorizationSnapshot;
import com.bkanent.common.authz.AuthorizationStatus;
import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzFreshness;
import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.authz.AuthzRestExceptionHandler;
import com.bkanent.common.authz.AuthzSignature;
import com.bkanent.common.authz.AuthzTransportHeaders;
import com.bkanent.common.authz.AuthzWireCodec;
import com.bkanent.common.authz.DelegationBinding;
import com.bkanent.common.authz.RequestBinding;
import com.bkanent.marketing.config.MarketingAuthorizationProperties;
import com.bkanent.marketing.controller.CampaignController;
import com.bkanent.marketing.controller.CampaignExceptionHandler;
import com.bkanent.marketing.controller.LegacyPromotionsController;
import com.bkanent.marketing.security.MarketingAuthorizationIngressFilter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import com.bkanent.common.mcp.authz.McpAuthorizationContract;
import com.bkanent.common.mcp.authz.McpAuthorizationScope;
import com.bkanent.common.model.MarketingContentDTO;
import com.bkanent.common.rag.RagCredentialContext;
import com.bkanent.common.rpc.AuthPermissionRpcService;
import com.bkanent.common.rpc.AuthenticatedPrincipal;
import com.bkanent.marketing.entity.MarketingContentEntity;
import com.bkanent.marketing.service.MarketingAssetService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CampaignLifecycleIntegrationTest {
    private JdbcDataSource dataSource;
    private JdbcTemplate jdbc;
    private MarketingAssetService marketingAssets;
    private CampaignRuntimeProperties properties;
    private CampaignJdbcRepository repository;
    private CampaignLifecycleService campaigns;
    private CampaignAssetAdminService campaignAssets;
    private CampaignActorResolver actorResolver;
    private CampaignAuthorizationService authorization;
    private MockHttpServletRequest request;
    private AutoCloseable authorizationScope;

    @BeforeEach
    void setUp() throws Exception {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:campaign_flow_" + System.nanoTime() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        Path migration = repoPath("sql/migrations/20261026_marketing_campaign_lifecycle.sql");
        new ResourceDatabasePopulator(new FileSystemResource(migration)).execute(dataSource);
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE marketing_content(id BIGINT PRIMARY KEY,status VARCHAR(32),publish_message VARCHAR(1024),external_publish_id VARCHAR(128),publish_time TIMESTAMP)");
        jdbc.update("INSERT INTO marketing_campaign_account(platform,external_account_ref,permission_code,revision_no,data_mode,active,default_account) VALUES('DOUYIN','fixture-account','marketing.channel.douyin.publish',1,'SIMULATED',1,1)");
        jdbc.update("INSERT INTO marketing_campaign_account(platform,external_account_ref,permission_code,revision_no,data_mode,active,default_account) VALUES('BEIKE','fixture-beike','marketing.channel.beike.publish',1,'SIMULATED',1,0)");
        jdbc.update("INSERT INTO marketing_campaign_account(platform,external_account_ref,permission_code,revision_no,data_mode,active,default_account) VALUES('XIAOHONGSHU','fixture-xiaohongshu','marketing.channel.xiaohongshu.publish',1,'SIMULATED',1,0)");
        jdbc.update("INSERT INTO marketing_content(id,status) VALUES(5,'DRAFT')");

        marketingAssets = mock(MarketingAssetService.class);
        MarketingContentEntity content = new MarketingContentEntity();
        content.setId(5L); content.setListingId(50L); content.setPlatform("DOUYIN");
        content.setTitle("Fixture content"); content.setContentType("TEXT"); content.setCopywriting("approved fixture copy");
        content.setAssetUrls(""); content.setVersionNo(1); content.setAuditStatus("APPROVED"); content.setStatus("DRAFT");
        when(marketingAssets.getById(5L)).thenReturn(content);

        @SuppressWarnings("unchecked") ObjectProvider<AuthPermissionRpcService> provider = mock(ObjectProvider.class);
        actorResolver = new CampaignActorResolver(provider);
        authorization = new CampaignAuthorizationService(provider);
        properties = new CampaignRuntimeProperties();
        properties.setMode(CampaignRuntimeProperties.Mode.SIMULATED);
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        // Use the production transaction annotations so outbox locks span the entire result write.
        var repositoryProxy = new ProxyFactory(new CampaignJdbcRepository(jdbc, mapper));
        repositoryProxy.setProxyTargetClass(true);
        repositoryProxy.addAdvice(new TransactionInterceptor(
                new DataSourceTransactionManager(dataSource), new AnnotationTransactionAttributeSource()));
        repository = (CampaignJdbcRepository) repositoryProxy.getProxy();
        campaignAssets = new CampaignAssetAdminService(repository, actorResolver, authorization);
        CampaignListingSnapshotClient listings = new CampaignListingSnapshotClient(properties, mapper);
        campaigns = new CampaignLifecycleService(repository, actorResolver, authorization, properties, listings,
                marketingAssets, mapper, List.of(new SimulatedCampaignPlatformProvider()));

        request = new MockHttpServletRequest();
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        authorizationScope = McpAuthorizationScope.open(verifiedMarketingContext());
    }

    @AfterEach void cleanRequest() throws Exception {
        RequestContextHolder.resetRequestAttributes();
        if (authorizationScope != null) authorizationScope.close();
    }

    private McpAuthorizationContract.Verified verifiedMarketingContext() {
        return verifiedMarketingContext(verifiedMarketingOperations());
    }

    private List<String> verifiedMarketingOperations() {
        return List.of("marketing.campaign.prepare", "marketing.campaign.read", "marketing.campaign.publish",
                "marketing.campaign.effects.read", "marketing.campaign.assets.manage",
                "marketing.content.read.own", "marketing.content.read.all",
                "marketing.content.review.own", "marketing.content.review.all", "listing.read.all",
                "marketing.channel.douyin.publish", "marketing.channel.beike.publish",
                "marketing.channel.xiaohongshu.publish");
    }

    private McpAuthorizationContract.Verified verifiedMarketingContext(List<String> operations) {
        return verifiedMarketingContext(operations, operations.contains("marketing.campaign.prepare")
                ? "marketing.campaign.prepare" : "marketing.campaign.read");
    }

    private McpAuthorizationContract.Verified verifiedMarketingContext(List<String> operations, String operation) {
        long now = Instant.now().getEpochSecond();
        String hash = "0".repeat(64);
        String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        var context = new AuthorizationContext("42", 1, 1, hash, operations, "agent-service",
                "req-campaign", "run-campaign", "session-campaign", hash, hash, nonce,
                now - 1, now + 90, now + 90, Map.of("BROKER", 7L), "Ed25519", "auth-current", null);
        var freshness = new AuthzFreshness("42", 1, 1, AuthorizationStatus.ACTIVE, hash,
                now - 1, now + 29, nonce, "Ed25519", "auth-current", null);
        var binding = new DelegationBinding("agent-service", "marketing-content-service", "42", List.of(operation),
                "run-campaign", null, "req-campaign", hash, hash, nonce, now - 1, now + 59);
        return new McpAuthorizationContract.Verified("42", "agent-service", "marketing-content-service", operation,
                "req-campaign", "marketing.campaign.publish".equals(operation)
                        ? "confirmMarketingCampaign" : "prepareMarketingCampaign", context, freshness, binding);
    }

    @Test
    void prepareConfirmDispatchReconcileEffectAndRoiKeepStableSimulatedIdentity() {
        var prepared = campaigns.prepare(new CampaignPlanPrepareRequest(5L, List.of(),
                List.of(new CampaignTargetRequest("douyin", 1L, Map.of())), null));
        assertEquals(CampaignDataMode.SIMULATED, prepared.dataMode());
        assertEquals(64, prepared.snapshotHash().length());
        assertEquals(prepared.createdAt(), campaigns.getPlan(prepared.planId()).createdAt());
        assertEquals(prepared.createdAt().plusSeconds(properties.getPlanTtlSeconds()), prepared.expiresAt());

        var accepted = campaigns.confirm(prepared.planId(), new CampaignConfirmRequest("confirm-1", 1, prepared.snapshotHash()));
        assertEquals("ACCEPTED", accepted.status());
        assertEquals(1, accepted.attempts().size());
        String attemptId = accepted.attempts().get(0).attemptId();
        var repeated = campaigns.confirm(prepared.planId(), new CampaignConfirmRequest("confirm-1", 1, prepared.snapshotHash()));
        assertEquals(accepted.receiptId(), repeated.receiptId());
        assertTrue(campaigns.dispatchOne());

        var published = campaigns.findReceipt(prepared.planId(), "confirm-1");
        assertEquals("SUCCESS", published.status());
        assertEquals(attemptId, published.attempts().get(0).attemptId());
        assertEquals("sim-" + attemptId, published.attempts().get(0).externalPublishId());

        var effect1 = campaigns.readEffect(attemptId, true);
        var effect2 = campaigns.readEffect(attemptId, true);
        assertEquals(CampaignDataMode.SIMULATED, effect1.dataMode());
        assertEquals(effect1.sourceEventId(), effect2.sourceEventId());
        assertNull(effect1.attributableRevenue());
        assertNull(effect1.roi());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM marketing_campaign_effect_observation", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM marketing_campaign_effect_revision", Integer.class));

        var corrected = new CampaignEffectObservation("SIMULATED_FIXTURE", effect1.sourceEventId(), 2,
                effect1.windowStart(), effect1.windowEnd(), effect1.observedAt(), effect1.exposureCount() + 2,
                effect1.clickCount(), effect1.privateMessageCount(), effect1.leadCount(), null,
                java.math.BigDecimal.TEN, "CNY", null, "SIMULATED fixture correction");
        var revision = repository.saveEffect(repository.findAttempt(attemptId), 5L, 50L, corrected);
        assertEquals(2, revision.sourceVersion());
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM marketing_campaign_effect_revision", Integer.class));
        assertEquals(2L, repository.saveEffect(repository.findAttempt(attemptId), 5L, 50L,
                new CampaignEffectObservation("SIMULATED_FIXTURE", effect1.sourceEventId(), 1,
                        effect1.windowStart(), effect1.windowEnd(), effect1.observedAt(), effect1.exposureCount(),
                        effect1.clickCount(), effect1.privateMessageCount(), effect1.leadCount(), null,
                        java.math.BigDecimal.TEN, "CNY", null, "SIMULATED fixture: revenue attribution is unavailable"))
                .sourceVersion());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM marketing_campaign_effect_observation", Integer.class));
        assertNull(campaigns.roiReport(null).get(0).roi());
        assertNull(campaigns.roiReport(null).get(0).totalAttributableRevenue());
    }

    @Test
    void listingEffectsReturnsOnlySavedObservationsForTheSignedOwnerAndListing() throws Exception {
        String own = saveListingEffect("listing-own");
        String other = saveListingEffect("listing-other");
        jdbc.update("UPDATE marketing_campaign_plan SET owner_user_id=43 WHERE plan_id=(SELECT plan_id FROM marketing_campaign_publish_attempt WHERE attempt_id=?)", other);
        jdbc.update("UPDATE marketing_campaign_effect_observation SET listing_id=51 WHERE attempt_id=?", own);
        // An observation without a matching attempt must not break the reader or reveal data.
        jdbc.update("INSERT INTO marketing_campaign_effect_observation(attempt_id,content_id,listing_id,platform,source_system,source_event_id,source_version,payload_hash,window_start,window_end,observed_at,data_mode) " +
                        "SELECT 'orphan',content_id,listing_id,platform,source_system,'orphan-event',source_version,payload_hash,window_start,window_end,observed_at,data_mode " +
                        "FROM marketing_campaign_effect_observation WHERE attempt_id=?", other);

        var legacy = new LegacyPromotionsController(campaigns, campaignAssets, new ObjectMapper());
        assertEquals(List.of(own), legacy.effects(51L).data().stream().map(effect -> effect.attemptId()).toList());
        authorizationScope.close();
        authorizationScope = null;
        KeyPair key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        MockMvc mvc = listingEffectsMvc(key);
        String base = "/marketing/campaigns/listings/";
        mvc.perform(signedListingRequest(base + "50/effects", "42", true, key))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.length()").value(0));
        mvc.perform(signedListingRequest(base + "50/effects", "43", true, key))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.length()").value(1))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data[0].attemptId").value(other));
        mvc.perform(signedListingRequest(base + "51/effects", "42", true, key))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.length()").value(1))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data[0].attemptId").value(own))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data[0].dataMode").value("SIMULATED"));
        assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM marketing_campaign_effect_observation", Integer.class));
    }

    @Test
    void listingEffectsRejectsMissingAccessAndInvalidIdsBeforeReading() throws Exception {
        authorizationScope.close();
        authorizationScope = null;
        KeyPair key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        MockMvc mvc = listingEffectsMvc(key);
        String base = "/marketing/campaigns/listings/";
        jdbc.execute("DROP TABLE marketing_campaign_effect_observation");
        mvc.perform(signedListingRequest(base + "0/effects", "42", true, key))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isBadRequest());
        mvc.perform(signedListingRequest(base + "50/effects", "42", false, key))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isForbidden());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(base + "50/effects"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isUnauthorized());
    }

    @Test
    void listingEffectsDoesNotTreatStorageFailuresAsEmptyResults() {
        jdbc.execute("DROP TABLE marketing_campaign_effect_observation");
        assertThrows(org.springframework.dao.DataAccessException.class, () -> campaigns.effectsForListing(50L));
    }

    private String saveListingEffect(String requestId) {
        var plan = campaigns.prepare(new CampaignPlanPrepareRequest(5L, List.of(),
                List.of(new CampaignTargetRequest("douyin", 1L, Map.of())), null));
        var receipt = campaigns.confirm(plan.planId(), new CampaignConfirmRequest(requestId, 1, plan.snapshotHash()));
        String attemptId = receipt.attempts().get(0).attemptId();
        campaigns.readEffect(attemptId, true);
        return attemptId;
    }

    @Test
    void mcpCampaignKeepsContentOwnAsASecondaryPermission() throws Exception {
        var content = marketingAssets.getById(5L);
        content.setOwnerUserId(42L);
        content.setOwnerBrokerId(8L);
        var own = List.of("marketing.campaign.prepare", "marketing.campaign.publish",
                "marketing.content.read.own", "marketing.channel.douyin.publish");
        var mapper = new ObjectMapper().findAndRegisterModules();
        var tools = new com.bkanent.marketing.mcp.MarketingMcpTools(marketingAssets, campaigns, mapper);
        String targets = mapper.writeValueAsString(List.of(new CampaignTargetRequest("DOUYIN", accountId("DOUYIN"), Map.of())));
        com.bkanent.common.marketing.campaign.CampaignPlanResponse plan;
        try (var ignored = McpAuthorizationScope.open(verifiedMarketingContext(own, "marketing.campaign.prepare"))) {
            McpAuthorizationScope.requireOperation("marketing.campaign.prepare");
            plan = tools.prepareMarketingCampaign(5L, targets, null);
        }
        try (var ignored = McpAuthorizationScope.open(verifiedMarketingContext(own, "marketing.campaign.publish"))) {
            McpAuthorizationScope.requireOperation("marketing.campaign.publish");
            var receipt = tools.confirmMarketingCampaign(plan.planId(), "mcp-ucid-owner", plan.planVersion(), plan.snapshotHash());
            assertEquals("ACCEPTED", receipt.status());
        }
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM marketing_campaign_outbox", Integer.class));
    }

    @Test
    void signedCampaignPrepareAndConfirmPreferUcidAndKeepExactHistoricalReplay() throws Exception {
        var content = marketingAssets.getById(5L);
        content.setOwnerUserId(42L);
        content.setOwnerBrokerId(7L);
        var key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var mvc = listingEffectsMvc(key);
        var mapper = new ObjectMapper().findAndRegisterModules();
        byte[] prepare = mapper.writeValueAsBytes(new CampaignPlanPrepareRequest(5L, List.of(),
                List.of(new CampaignTargetRequest("douyin", 1L, Map.of())), null));
        String preparePath = "/marketing/campaigns/prepare";
        var own = List.of("marketing.campaign.prepare", "marketing.campaign.publish",
                "marketing.content.read.own", "marketing.channel.douyin.publish");
        var wide = List.of("marketing.campaign.prepare", "marketing.campaign.publish",
                "marketing.content.read.all", "marketing.channel.douyin.publish");
        var noContent = List.of("marketing.campaign.prepare", "marketing.campaign.publish",
                "marketing.channel.douyin.publish");
        // 历史经纪人编号改绑后不授予已有 UCID 的内容；仅有同一 UCID 也不能代替业务权限。
        assertEquals(403, mvc.perform(signedCampaignPost(preparePath, "43", 7L, own, prepare, key)).andReturn().getResponse().getStatus());
        assertEquals(403, mvc.perform(signedCampaignPost(preparePath, "42", 7L, noContent, prepare, key)).andReturn().getResponse().getStatus());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM marketing_campaign_plan", Integer.class));
        var prepared = mvc.perform(signedCampaignPost(preparePath, "42", null, own, prepare, key)).andReturn().getResponse();
        assertEquals(200, prepared.getStatus(), prepared.getContentAsString());
        var plan = mapper.readTree(prepared.getContentAsByteArray()).path("data");
        assertEquals("SIMULATED", plan.path("dataMode").asText());
        String confirmPath = "/marketing/campaigns/plans/" + plan.path("planId").asText() + "/confirm";
        byte[] confirm = mapper.writeValueAsBytes(new CampaignConfirmRequest("signed-own-confirm",
                plan.path("planVersion").asInt(), plan.path("snapshotHash").asText()));
        assertEquals(403, mvc.perform(signedCampaignPost(confirmPath, "43", 7L, own, confirm, key)).andReturn().getResponse().getStatus());
        content.setOwnerUserId(43L);
        // 计划仍属于 42，但当前稿件不属于 42；旧经纪人匹配不能让新确认落账。
        assertEquals(403, mvc.perform(signedCampaignPost(confirmPath, "42", 7L, own, confirm, key)).andReturn().getResponse().getStatus());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM marketing_campaign_publish_attempt", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM marketing_campaign_outbox", Integer.class));
        content.setOwnerUserId(42L);
        var accepted = mvc.perform(signedCampaignPost(confirmPath, "42", 8L, own, confirm, key)).andReturn().getResponse();
        assertEquals(200, accepted.getStatus(), accepted.getContentAsString());
        var original = mapper.readTree(accepted.getContentAsByteArray()).path("data");
        assertEquals("ACCEPTED", original.path("status").asText());
        content.setOwnerUserId(43L);
        var replay = mvc.perform(signedCampaignPost(confirmPath, "42", 8L, own, confirm, key)).andReturn().getResponse();
        assertEquals(200, replay.getStatus(), replay.getContentAsString());
        assertEquals(original.path("receiptId"), mapper.readTree(replay.getContentAsByteArray()).path("data").path("receiptId"));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM marketing_campaign_publish_attempt", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM marketing_campaign_outbox", Integer.class));

        // 显式全量权限维持原能力，并不需要伪造旧经纪人关系。
        assertEquals(200, mvc.perform(signedCampaignPost(preparePath, "44", null, wide, prepare, key)).andReturn().getResponse().getStatus());
        content.setOwnerUserId(null);
        assertEquals(403, mvc.perform(signedCampaignPost(preparePath, "42", 8L, own, prepare, key)).andReturn().getResponse().getStatus());
        assertEquals(403, mvc.perform(signedCampaignPost(preparePath, "42", null, own, prepare, key)).andReturn().getResponse().getStatus());
        assertEquals(200, mvc.perform(signedCampaignPost(preparePath, "42", 7L, own, prepare, key)).andReturn().getResponse().getStatus());
    }

    @Test
    void signedPromotionAliasPreservesOwnerPermissionsAndOriginalReceiptWithoutChangingLegacyDto() throws Exception {
        var content = marketingAssets.getById(5L);
        content.setOwnerUserId(42L);
        content.setOwnerBrokerId(7L);
        var key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var mvc = listingEffectsMvc(key);
        var mapper = new ObjectMapper().findAndRegisterModules();
        byte[] draft = mapper.writeValueAsBytes(new CampaignPlanPrepareRequest(5L, List.of(),
                List.of(new CampaignTargetRequest("douyin", 1L, Map.of())), null));
        var permissions = List.of("marketing.campaign.prepare", "marketing.campaign.publish",
                "marketing.campaign.read", "marketing.content.read.own", "marketing.channel.douyin.publish");
        String alias = "/promotions/publish";

        assertEquals(401, mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(alias)
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content(draft)
                .header("X-User-Id", "42")).andReturn().getResponse().getStatus());
        assertEquals(403, mvc.perform(signedCampaignPost(alias, "43", 7L, permissions, draft, key))
                .andReturn().getResponse().getStatus());
        assertEquals(403, mvc.perform(signedCampaignPost(alias, "42", 7L,
                List.of("marketing.campaign.read", "marketing.content.read.own"), draft, key))
                .andReturn().getResponse().getStatus());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM marketing_campaign_plan", Integer.class));

        byte[] legacy = "{\"listingId\":50,\"platforms\":[\"douyin\"]}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var obsolete = mvc.perform(signedCampaignPost(alias, "42", 7L, permissions, legacy, key))
                .andReturn().getResponse();
        assertEquals(410, obsolete.getStatus());
        assertEquals("LEGACY_CONTRACT_UNSUPPORTED", mapper.readTree(obsolete.getContentAsByteArray()).path("code").asText());
        var prepared = mvc.perform(signedCampaignPost(alias, "42", 8L, permissions, draft, key))
                .andReturn().getResponse();
        assertEquals(200, prepared.getStatus(), prepared.getContentAsString());
        var plan = mapper.readTree(prepared.getContentAsByteArray()).path("data");
        assertEquals("SIMULATED", plan.path("dataMode").asText());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM marketing_campaign_publish_attempt", Integer.class));

        String confirm = "/promotions/" + plan.path("planId").asText() + "/confirm";
        byte[] command = mapper.writeValueAsBytes(new CampaignConfirmRequest("signed-alias",
                plan.path("planVersion").asInt(), plan.path("snapshotHash").asText()));
        var accepted = mvc.perform(signedCampaignPost(confirm, "42", 8L, permissions, command, key))
                .andReturn().getResponse();
        assertEquals(200, accepted.getStatus(), accepted.getContentAsString());
        var original = mapper.readTree(accepted.getContentAsByteArray()).path("data");
        assertEquals("ACCEPTED", original.path("status").asText());
        String receipt = "/promotions/receipts/" + original.path("receiptId").asText();
        var same = mvc.perform(signedListingRequest(receipt, "42", false, key)).andReturn().getResponse();
        assertEquals(200, same.getStatus(), same.getContentAsString());
        assertEquals(original, mapper.readTree(same.getContentAsByteArray()).path("data"));
        assertEquals(403, mvc.perform(signedListingRequest(receipt, "43", false, key))
                .andReturn().getResponse().getStatus());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM marketing_campaign_publish_attempt", Integer.class));
    }

    private MockHttpServletRequestBuilder signedCampaignPost(String path, String actor, Long broker,
            List<String> permissions, byte[] body, KeyPair key) {
        long now = Instant.now().getEpochSecond();
        String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        String requestId = java.util.UUID.randomUUID().toString();
        String bodyHash = AuthzCanonicalHash.bodyHash(body);
        String emptyHash = AuthzCanonicalHash.bodyHash(new byte[0]);
        String audience = "marketing-content-service";
        Map<String, Long> identities = broker == null ? Map.of() : Map.of("BROKER", broker);
        var binding = new RequestBinding("gateway", audience, "POST", path, path, List.of(),
                requestId, null, null, bodyHash, emptyHash, nonce, now - 1, now + 59);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot(actor, 1, 1, false, permissions,
                null, identities, AuthzContract.ALGORITHM, "auth-key", null), key.getPrivate());
        String hash = AuthzCanonicalHash.snapshotHash(snapshot);
        var context = AuthzSignature.sign(new AuthorizationContext(actor, 1, 1, hash, permissions, audience,
                requestId, null, null, emptyHash, AuthzCanonicalHash.resolveRequestHash("fixture-token", binding), nonce,
                now - 1, now + 60, now + 60, identities, AuthzContract.ALGORITHM, "auth-key", null), key.getPrivate());
        var freshness = AuthzSignature.sign(new AuthzFreshness(actor, 1, 1, AuthorizationStatus.ACTIVE, hash,
                now - 1, now + 29, nonce, AuthzContract.ALGORITHM, "auth-key", null), key.getPrivate());
        return org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path)
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content(body)
                .header("Authorization", "Bearer fixture-token")
                .header(AuthzTransportHeaders.RESPONSE_HEADER, AuthzWireCodec.encodeResponse(new AuthzResponse(snapshot, context, freshness)))
                .header(AuthzTransportHeaders.REQUEST_BINDING_HEADER, AuthzWireCodec.encodeBinding(binding));
    }

    private MockMvc listingEffectsMvc(KeyPair key) {
        var properties = new MarketingAuthorizationProperties();
        properties.setAuthorityPublicKeys(Map.of("auth-key", Base64.getEncoder().encodeToString(key.getPublic().getEncoded())));
        return MockMvcBuilders.standaloneSetup(new CampaignController(campaigns, campaignAssets,
                        new CampaignContentReviewService(actorResolver, authorization, marketingAssets)),
                        new LegacyPromotionsController(campaigns, campaignAssets, new ObjectMapper().findAndRegisterModules()))
                .setControllerAdvice(new AuthzRestExceptionHandler(), new CampaignExceptionHandler())
                .addFilters(new MarketingAuthorizationIngressFilter(properties)).build();
    }

    private MockHttpServletRequestBuilder signedListingRequest(String path, String actor, boolean canRead, KeyPair key) {
        long now = Instant.now().getEpochSecond();
        String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        String emptyHash = AuthzCanonicalHash.bodyHash(new byte[0]);
        String audience = "marketing-content-service";
        List<String> permissions = List.of(canRead ? "marketing.campaign.effects.read" : "marketing.campaign.read");
        var binding = new RequestBinding("gateway", audience, "GET", path, path, List.of(),
                "listing-request", null, null, emptyHash, emptyHash, nonce, now - 1, now + 59);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot(actor, 1, 1, false, permissions,
                null, AuthzContract.ALGORITHM, "auth-key", null), key.getPrivate());
        String hash = AuthzCanonicalHash.snapshotHash(snapshot);
        var context = AuthzSignature.sign(new AuthorizationContext(actor, 1, 1, hash, permissions, audience,
                "listing-request", null, null, emptyHash, AuthzCanonicalHash.resolveRequestHash("fixture-token", binding), nonce,
                now - 1, now + 60, now + 60, AuthzContract.ALGORITHM, "auth-key", null), key.getPrivate());
        var freshness = AuthzSignature.sign(new AuthzFreshness(actor, 1, 1, AuthorizationStatus.ACTIVE, hash,
                now - 1, now + 29, nonce, AuthzContract.ALGORITHM, "auth-key", null), key.getPrivate());
        return org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path)
                .header("Authorization", "Bearer fixture-token")
                .header(AuthzTransportHeaders.RESPONSE_HEADER, AuthzWireCodec.encodeResponse(new AuthzResponse(snapshot, context, freshness)))
                .header(AuthzTransportHeaders.REQUEST_BINDING_HEADER, AuthzWireCodec.encodeBinding(binding));
    }

    @Test
    void brandAssetAndAllFixtureChannelsCompleteTheUnifiedCampaignFlowAsSimulated() throws Exception {
        var brandAsset = campaignAssets.create(new CampaignBrandAssetRequest("LOGO", "营销品牌标识",
                "https://example.test/brand.svg", "ALL", List.of("brand", "fixture"), "ACTIVE", "acceptance fixture"));
        assertEquals(brandAsset.id(), campaignAssets.list("LOGO", "品牌").get(0).id());

        MarketingContentEntity content = marketingAssets.getById(5L);
        content.setAuditStatus("DRAFT");
        when(marketingAssets.saveContents(any())).thenAnswer(invocation -> {
            List<MarketingContentDTO> drafts = invocation.getArgument(0);
            MarketingContentDTO draft = drafts.get(0);
            return List.of(new MarketingContentDTO(5L, draft.listingId(), draft.platform(), draft.title(),
                    draft.contentType(), draft.copywriting(), draft.assetUrls(), draft.coverImageUrl(), draft.videoUrl(),
                    draft.versionNo(), draft.platformVariant(), draft.tags(), "DRAFT", "DRAFT"));
        });
        var marketingMcp = new com.bkanent.marketing.mcp.MarketingMcpTools(marketingAssets, campaigns,
                new ObjectMapper().findAndRegisterModules());
        MarketingContentDraftsResponse drafts;
        try (var ignored = McpAuthorizationScope.open(marketingCreateContext())) {
            drafts = marketingMcp.createMarketingContentDraft(50L, "DOUYIN", "待审核草稿");
        }
        MarketingContentDraftResponse draft = drafts.contents().get(0);
        assertEquals(5L, draft.contentId());
        assertEquals("DRAFT", draft.status());
        when(marketingAssets.updateAuditStatus(5L, "APPROVED")).thenAnswer(invocation -> {
            content.setAuditStatus("APPROVED");
            return null;
        });
        new CampaignContentReviewService(actorResolver, authorization, marketingAssets)
                .review(draft.contentId(), new CampaignContentReviewRequest("APPROVED"));

        List<CampaignTargetRequest> targets = List.of(
                new CampaignTargetRequest("BEIKE", accountId("BEIKE"), Map.of()),
                new CampaignTargetRequest("DOUYIN", accountId("DOUYIN"), Map.of()),
                new CampaignTargetRequest("XIAOHONGSHU", accountId("XIAOHONGSHU"), Map.of()));
        String targetsJson = "[{\"platform\":\"BEIKE\",\"accountId\":" + accountId("BEIKE") +
                "},{\"platform\":\"DOUYIN\",\"accountId\":" + accountId("DOUYIN") +
                "},{\"platform\":\"XIAOHONGSHU\",\"accountId\":" + accountId("XIAOHONGSHU") + "}]";
        var prepared = marketingMcp.prepareMarketingCampaign(draft.contentId(), targetsJson, Long.toString(brandAsset.id()));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM marketing_campaign_publish_attempt", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM marketing_campaign_outbox", Integer.class));

        var accepted = marketingMcp.confirmMarketingCampaign(prepared.planId(), "all-fixture-channels",
                prepared.planVersion(), prepared.snapshotHash());
        for (int i = 0; i < targets.size(); i++) assertTrue(campaigns.dispatchOne());
        var receipt = marketingMcp.getMarketingCampaignReceipt(accepted.receiptId());
        assertEquals(3, receipt.attempts().size());
        assertTrue(receipt.attempts().stream().allMatch(attempt -> "SUCCESS".equals(attempt.status())
                && CampaignDataMode.SIMULATED == attempt.dataMode()));
        assertEquals(List.of("BEIKE", "DOUYIN", "XIAOHONGSHU"), receipt.attempts().stream()
                .map(com.bkanent.common.marketing.campaign.CampaignAttemptReceipt::platform).sorted().toList());

        var effects = receipt.attempts().stream().map(attempt -> campaigns.readEffect(attempt.attemptId(), true)).toList();
        assertTrue(effects.stream().allMatch(effect -> CampaignDataMode.SIMULATED == effect.dataMode()
                && effect.roi() == null && effect.attributableRevenue() == null));
        assertTrue(campaigns.roiReport(null).stream().allMatch(report -> report.roi() == null));
    }

    @Test
    void draftCannotPrepareUntilAuthorizedReviewerApprovesIt() {
        MarketingContentEntity content = marketingAssets.getById(5L);
        content.setAuditStatus("DRAFT");
        var failure = assertThrows(CampaignDomainException.class, () -> campaigns.prepare(new CampaignPlanPrepareRequest(5L,
                List.of(), List.of(new CampaignTargetRequest("DOUYIN", 1L, Map.of())), null)));
        assertEquals(com.bkanent.common.marketing.campaign.CampaignErrorCode.CONTENT_NOT_APPROVED, failure.code());

        when(marketingAssets.updateAuditStatus(5L, "APPROVED")).thenAnswer(invocation -> {
            content.setAuditStatus("APPROVED");
            return null;
        });
        var reviews = new CampaignContentReviewService(actorResolver, authorization, marketingAssets);
        reviews.review(5L, new CampaignContentReviewRequest("APPROVED"));
        assertEquals("APPROVED", content.getAuditStatus());
        assertEquals("PREPARED", campaigns.prepare(new CampaignPlanPrepareRequest(5L,
                List.of(), List.of(new CampaignTargetRequest("DOUYIN", 1L, Map.of())), null)).status());
    }

    @Test
    void legacyRealPreparationIsDisabledBeforeCreatingReceiptOrOutbox() {
        properties.setMode(CampaignRuntimeProperties.Mode.REAL);
        jdbc.update("UPDATE marketing_campaign_account SET data_mode='REAL'");
        var failure = assertThrows(CampaignDomainException.class, () -> campaigns.prepare(new CampaignPlanPrepareRequest(5L,
                List.of(), List.of(new CampaignTargetRequest("BEIKE", accountId("BEIKE"), Map.of())), null)));
        assertEquals(com.bkanent.common.marketing.campaign.CampaignErrorCode.PROVIDER_NOT_CONFIGURED, failure.code());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM marketing_campaign_publish_attempt", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM marketing_campaign_outbox", Integer.class));
    }

    @Test
    void legacyRealConfirmationAndHistoricalQueuedWorkCannotCallAProvider() {
        var prepared = campaigns.prepare(new CampaignPlanPrepareRequest(5L, List.of(),
                List.of(new CampaignTargetRequest("douyin", 1L, Map.of())), null));
        jdbc.update("UPDATE marketing_campaign_plan SET data_mode='REAL' WHERE plan_id=?", prepared.planId());
        var rejected = assertThrows(CampaignDomainException.class, () -> campaigns.confirm(prepared.planId(),
                new CampaignConfirmRequest("closed", 1, prepared.snapshotHash())));
        assertEquals(com.bkanent.common.marketing.campaign.CampaignErrorCode.PROVIDER_NOT_CONFIGURED, rejected.code());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM marketing_campaign_outbox", Integer.class));

        jdbc.update("UPDATE marketing_campaign_plan SET data_mode='SIMULATED' WHERE plan_id=?", prepared.planId());
        var accepted = campaigns.confirm(prepared.planId(), new CampaignConfirmRequest("historical", 1, prepared.snapshotHash()));
        var id = accepted.attempts().get(0).attemptId();
        jdbc.update("UPDATE marketing_campaign_publish_attempt SET data_mode='REAL' WHERE attempt_id=?", id);
        var provider = mock(CampaignPlatformProvider.class);
        ReflectionTestUtils.setField(campaigns, "providers", List.of(provider));
        assertTrue(campaigns.dispatchOne());
        assertEquals("OUTCOME_UNKNOWN", repository.findAttempt(id).status());
        assertFalse(campaigns.reconcileOne());
        assertThrows(CampaignDomainException.class, () -> campaigns.reconcile(id));
        verifyNoInteractions(provider);
    }

    @Test
    void incompleteEffectObservationIsReturnedAsUnknownAndNotStored() {
        var prepared = campaigns.prepare(new CampaignPlanPrepareRequest(5L, List.of(),
                List.of(new CampaignTargetRequest("douyin", 1L, Map.of())), null));
        var accepted = campaigns.confirm(prepared.planId(), new CampaignConfirmRequest("incomplete-effect", 1, prepared.snapshotHash()));
        String attemptId = accepted.attempts().get(0).attemptId();
        CampaignPlatformProvider incompleteProvider = new CampaignPlatformProvider() {
            @Override public boolean simulated() { return true; }
            @Override public boolean supports(String platform) { return true; }
            @Override public CampaignProviderResult publish(CampaignAttemptData attempt, CampaignTargetData target) {
                return new CampaignProviderResult("SUCCESS", "sim-" + attempt.attemptId(), "fixture", CampaignDataMode.SIMULATED);
            }
            @Override public CampaignProviderResult reconcile(CampaignAttemptData attempt) {
                return publish(attempt, null);
            }
            @Override public CampaignEffectObservation readEffect(CampaignAttemptData attempt) {
                var start = java.time.Instant.parse("2026-01-01T00:00:00Z");
                return new CampaignEffectObservation("SIMULATED_FIXTURE", "missing-observed-at", 1,
                        start, start.plusSeconds(86400), null, 10L, null, null, null,
                        null, null, null, null, "source observation time is unavailable");
            }
        };
        ReflectionTestUtils.setField(campaigns, "providers", List.of(incompleteProvider));

        var unknown = campaigns.readEffect(attemptId, true);

        assertEquals(CampaignDataMode.UNKNOWN, unknown.dataMode());
        assertEquals("effect source returned an incomplete observation", unknown.unavailableReason());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM marketing_campaign_effect_observation", Integer.class));
    }

    @Test
    void changedAccountRevisionInvalidatesPreparedPlanAndRepeatedRequestBodyCannotChange() {
        var prepared = campaigns.prepare(new CampaignPlanPrepareRequest(5L, List.of(),
                List.of(new CampaignTargetRequest("douyin", 1L, Map.of())), null));
        jdbc.update("UPDATE marketing_campaign_account SET revision_no=2 WHERE id=1");
        var failure = assertThrows(CampaignDomainException.class, () -> campaigns.confirm(prepared.planId(),
                new CampaignConfirmRequest("confirm-account-change", 1, prepared.snapshotHash())));
        assertEquals(com.bkanent.common.marketing.campaign.CampaignErrorCode.PLAN_VERSION_CONFLICT, failure.code());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM marketing_campaign_publish_attempt", Integer.class));
    }

    @Test
    void existingSimulatedPendingPlanSurvivesObjectOrderOnlyWithoutRewritingItsDigest() throws Exception {
        var prepared = campaigns.prepare(new CampaignPlanPrepareRequest(5L, List.of(),
                List.of(new CampaignTargetRequest("douyin", 1L, Map.of())), null));
        var original = repository.findPlan(prepared.planId());
        var json = new ObjectMapper();
        var snapshot = json.readTree(original.contentSnapshotJson()).path("listingSnapshot");
        var facts = snapshot.path("facts");
        var keys = new java.util.ArrayList<String>();
        facts.fieldNames().forEachRemaining(keys::add);
        java.util.Collections.reverse(keys);
        var reorderedFacts = json.createObjectNode();
        keys.forEach(name -> reorderedFacts.set(name, facts.get(name)));
        assertNotEquals(facts.toString(), reorderedFacts.toString());
        var reordered = (com.fasterxml.jackson.databind.node.ObjectNode) snapshot.deepCopy();
        reordered.set("facts", reorderedFacts);
        var nextProcess = mock(CampaignListingSnapshotClient.class);
        when(nextProcess.read(50L, CampaignDataMode.SIMULATED)).thenReturn(reordered);
        ReflectionTestUtils.setField(campaigns, "listingSnapshots", nextProcess);
        var command = new CampaignConfirmRequest("cross-jvm-original-snapshot", 1, prepared.snapshotHash());
        var accepted = campaigns.confirm(prepared.planId(), command);
        assertEquals(accepted, campaigns.confirm(prepared.planId(), command));
        var after = repository.findPlan(prepared.planId());
        assertEquals(original.contentHash(), after.contentHash());
        assertEquals(original.snapshotHash(), after.snapshotHash());
        assertEquals(original.contentSnapshotJson(), after.contentSnapshotJson());

        var pending = campaigns.prepare(new CampaignPlanPrepareRequest(5L, List.of(),
                List.of(new CampaignTargetRequest("douyin", 1L, Map.of())), null));
        reordered.put("revision", "different-source-version");
        assertEquals(com.bkanent.common.marketing.campaign.CampaignErrorCode.PLAN_VERSION_CONFLICT,
                assertThrows(CampaignDomainException.class, () -> campaigns.confirm(pending.planId(),
                        new CampaignConfirmRequest("changed-snapshot-version", 1, pending.snapshotHash()))).code());
        reordered.put("revision", snapshot.path("revision").asText());
        jdbc.update("UPDATE marketing_campaign_plan SET content_hash=? WHERE plan_id=?",
                "f".repeat(64), pending.planId());
        assertEquals(com.bkanent.common.marketing.campaign.CampaignErrorCode.PLAN_VERSION_CONFLICT,
                assertThrows(CampaignDomainException.class, () -> campaigns.confirm(pending.planId(),
                        new CampaignConfirmRequest("mismatched-frozen-bytes", 1, pending.snapshotHash()))).code());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM marketing_campaign_publish_attempt", Integer.class));
    }

    @Test
    void contentChangeAndExpiredPlanRequireFreshPreparation() {
        var prepared = campaigns.prepare(new CampaignPlanPrepareRequest(5L, List.of(),
                List.of(new CampaignTargetRequest("douyin", 1L, Map.of())), null));
        MarketingContentEntity content = marketingAssets.getById(5L);
        content.setCopywriting("changed after approval");
        var changed = assertThrows(CampaignDomainException.class, () -> campaigns.confirm(prepared.planId(),
                new CampaignConfirmRequest("content-changed", 1, prepared.snapshotHash())));
        assertEquals(com.bkanent.common.marketing.campaign.CampaignErrorCode.PLAN_VERSION_CONFLICT, changed.code());

        content.setCopywriting("approved fixture copy");
        jdbc.update("UPDATE marketing_campaign_plan SET created_at=TIMESTAMP '2000-01-01 00:00:00' WHERE plan_id=?", prepared.planId());
        var expired = assertThrows(CampaignDomainException.class, () -> campaigns.confirm(prepared.planId(),
                new CampaignConfirmRequest("expired-confirm", 1, prepared.snapshotHash())));
        assertEquals(com.bkanent.common.marketing.campaign.CampaignErrorCode.CONFIRMATION_EXPIRED, expired.code());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM marketing_campaign_publish_attempt", Integer.class));
    }

    @Test
    void partialSuccessAndUnknownReconciliationKeepPerTargetAttemptIds() {
        jdbc.update("INSERT INTO marketing_campaign_account(platform,external_account_ref,permission_code,revision_no,data_mode,active,default_account) VALUES('DOUYIN','fixture-account-2','marketing.channel.douyin.publish',1,'SIMULATED',1,0)");
        var prepared = campaigns.prepare(new CampaignPlanPrepareRequest(5L, List.of(), List.of(
                new CampaignTargetRequest("douyin", 1L, Map.of()),
                new CampaignTargetRequest("douyin", jdbc.queryForObject("SELECT id FROM marketing_campaign_account WHERE external_account_ref='fixture-account-2'", Long.class), Map.of("fixtureOutcome", "FAILED"))), null));
        var accepted = campaigns.confirm(prepared.planId(), new CampaignConfirmRequest("partial-request", 1, prepared.snapshotHash()));
        String successId = accepted.attempts().get(0).attemptId();
        String failedId = accepted.attempts().get(1).attemptId();
        assertTrue(campaigns.dispatchOne());
        assertTrue(campaigns.dispatchOne());
        var result = campaigns.findReceipt(prepared.planId(), "partial-request");
        assertEquals("PARTIAL_SUCCESS", result.status());
        assertEquals(List.of(successId, failedId), result.attempts().stream().map(a -> a.attemptId()).toList());
        assertEquals(CampaignDataMode.SIMULATED, campaigns.readEffect(successId, true).dataMode());

        var unknownPlan = campaigns.prepare(new CampaignPlanPrepareRequest(5L, List.of(),
                List.of(new CampaignTargetRequest("douyin", 1L, Map.of("fixtureOutcome", "UNKNOWN"))), null));
        var unknownReceipt = campaigns.confirm(unknownPlan.planId(),
                new CampaignConfirmRequest("unknown-request", 1, unknownPlan.snapshotHash()));
        String originalAttemptId = unknownReceipt.attempts().get(0).attemptId();
        assertTrue(campaigns.dispatchOne());
        assertEquals("OUTCOME_UNKNOWN", campaigns.findReceipt(unknownPlan.planId(), "unknown-request").status());
        var reconciled = new com.bkanent.marketing.mcp.MarketingMcpTools(marketingAssets,
                campaigns, new ObjectMapper().findAndRegisterModules())
                .reconcileMarketingCampaignAttempt(originalAttemptId);
        assertEquals("SUCCESS", reconciled.status());
        assertEquals(originalAttemptId, reconciled.attempts().get(0).attemptId());
        assertEquals(CampaignDataMode.SIMULATED, campaigns.readEffect(originalAttemptId, true).dataMode());
        assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM marketing_campaign_publish_attempt", Integer.class));
    }

    @Test
    void deniedScopeAndRequestIdReuseWithDifferentBodyAreRejected() throws Exception {
        List<String> withoutPrepare = new java.util.ArrayList<>(verifiedMarketingOperations());
        withoutPrepare.remove("marketing.campaign.prepare");
        try (var ignored = McpAuthorizationScope.open(verifiedMarketingContext(withoutPrepare))) {
            AuthzException denied = assertThrows(AuthzException.class, () -> campaigns.prepare(new CampaignPlanPrepareRequest(5L,
                    List.of(), List.of(new CampaignTargetRequest("douyin", 1L, Map.of())), null)));
            assertEquals(AuthzErrorCode.PERMISSION_DENIED, denied.code());
        }

        List<String> withoutChannelPublish = new java.util.ArrayList<>(verifiedMarketingOperations());
        withoutChannelPublish.remove("marketing.channel.douyin.publish");
        try (var ignored = McpAuthorizationScope.open(verifiedMarketingContext(withoutChannelPublish))) {
            AuthzException deniedTarget = assertThrows(AuthzException.class, () -> campaigns.prepare(new CampaignPlanPrepareRequest(5L,
                    List.of(), List.of(new CampaignTargetRequest("douyin", 1L, Map.of())), null)));
            assertEquals(AuthzErrorCode.PERMISSION_DENIED, deniedTarget.code());
        }

        var preparedBeforeRevocation = campaigns.prepare(new CampaignPlanPrepareRequest(5L, List.of(),
                List.of(new CampaignTargetRequest("douyin", 1L, Map.of())), null));
        try (var ignored = McpAuthorizationScope.open(verifiedMarketingContext(withoutChannelPublish))) {
            AuthzException revoked = assertThrows(AuthzException.class, () -> campaigns.confirm(preparedBeforeRevocation.planId(),
                    new CampaignConfirmRequest("revoked-target", 1, preparedBeforeRevocation.snapshotHash())));
            assertEquals(AuthzErrorCode.PERMISSION_DENIED, revoked.code());
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM marketing_campaign_publish_attempt", Integer.class));
        }

        var first = campaigns.prepare(new CampaignPlanPrepareRequest(5L, List.of(),
                List.of(new CampaignTargetRequest("douyin", 1L, Map.of())), null));
        campaigns.confirm(first.planId(), new CampaignConfirmRequest("same-key", 1, first.snapshotHash()));
        var second = campaigns.prepare(new CampaignPlanPrepareRequest(5L, List.of(),
                List.of(new CampaignTargetRequest("douyin", 1L, Map.of("different", "body"))), null));
        var reused = assertThrows(CampaignDomainException.class, () -> campaigns.confirm(second.planId(),
                new CampaignConfirmRequest("same-key", 1, second.snapshotHash())));
        assertEquals(com.bkanent.common.marketing.campaign.CampaignErrorCode.REQUEST_ID_CONFLICT, reused.code());
    }

    @Test
    void crashedDispatcherLeaseBecomesUnknownAndLateSuccessCannotOverwriteReconciliation() {
        var prepared = campaigns.prepare(new CampaignPlanPrepareRequest(5L, List.of(),
                List.of(new CampaignTargetRequest("douyin", 1L, Map.of())), null));
        var accepted = campaigns.confirm(prepared.planId(), new CampaignConfirmRequest("crash-request", 1, prepared.snapshotHash()));
        String attemptId = accepted.attempts().get(0).attemptId();
        CampaignAttemptData claimed = repository.claimPending("crashed-lease", 30);
        assertEquals("DISPATCHING", claimed.status());
        expireLease(attemptId);
        assertFalse(repository.finishAttempt(claimed, "crashed-lease", "SUCCESS", "late-real-id", "late callback", CampaignDataMode.SIMULATED));
        assertEquals(claimed, repository.findAttempt(attemptId));
        assertEquals("LEASED", repository.outboxState(attemptId));
        assertEquals("DRAFT", jdbc.queryForObject("SELECT status FROM marketing_content WHERE id=5", String.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM marketing_campaign_event WHERE attempt_id=?", Integer.class, attemptId));
        repository.recoverExpiredDispatches();
        assertEquals("OUTCOME_UNKNOWN", repository.findAttempt(attemptId).status());
        assertFalse(repository.finishAttempt(claimed, "crashed-lease", "SUCCESS", "late-real-id", "late callback", CampaignDataMode.SIMULATED));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM marketing_campaign_publish_attempt WHERE external_publish_id='late-real-id'", Integer.class));
        var reconciled = campaigns.reconcile(attemptId);
        assertEquals("SUCCESS", reconciled.status());
        assertEquals(attemptId, reconciled.attempts().get(0).attemptId());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM marketing_campaign_publish_attempt", Integer.class));
    }

    @Test
    void lateScheduledReconcilerCannotBorrowReplacementLeaseOrOverwriteNewerResult() {
        var prepared = campaigns.prepare(new CampaignPlanPrepareRequest(5L, List.of(),
                List.of(new CampaignTargetRequest("douyin", 1L, Map.of("fixtureOutcome", "UNKNOWN"))), null));
        var accepted = campaigns.confirm(prepared.planId(), new CampaignConfirmRequest("late-reconciler", 1, prepared.snapshotHash()));
        assertTrue(campaigns.dispatchOne());
        String attemptId = accepted.attempts().get(0).attemptId();
        CampaignAttemptData pending = repository.findAttempt(attemptId);
        String replacementToken = "replacement-lease";

        CampaignPlatformProvider delayedProvider = mock(CampaignPlatformProvider.class);
        when(delayedProvider.simulated()).thenReturn(true);
        when(delayedProvider.supports("DOUYIN")).thenReturn(true);
        when(delayedProvider.reconcile(pending)).thenAnswer(call -> {
            expireLease(attemptId);
            repository.recoverExpiredDispatches();
            assertEquals("RECONCILE", repository.outboxState(attemptId));
            assertEquals(pending, repository.claimReconciliation(attemptId, replacementToken, 30));
            return new CampaignProviderResult("SUCCESS", "sim-stale", "late result", CampaignDataMode.SIMULATED);
        });
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        CampaignLifecycleService delayedWorker = new CampaignLifecycleService(repository, actorResolver, authorization,
                properties, new CampaignListingSnapshotClient(properties, mapper), marketingAssets, mapper, List.of(delayedProvider));

        assertTrue(delayedWorker.reconcileOne());
        verify(delayedProvider).reconcile(pending);
        assertEquals(pending, repository.findAttempt(attemptId));
        assertEquals("LEASED", repository.outboxState(attemptId));
        assertEquals("OUTCOME_UNKNOWN", repository.findReceiptById(accepted.receiptId()).status());
        assertEquals("DRAFT", jdbc.queryForObject("SELECT status FROM marketing_content WHERE id=5", String.class));
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM marketing_campaign_event WHERE attempt_id=?", Integer.class, attemptId));

        CampaignAttemptData staleVersion = new CampaignAttemptData(pending.attemptId(), pending.receiptId(), pending.planId(),
                pending.targetIndex(), pending.platform(), pending.accountId(), pending.status(), pending.dataMode(),
                pending.externalPublishId(), pending.message(), pending.attemptVersion() - 1, pending.updatedAt());
        assertFalse(repository.finishAttempt(staleVersion, replacementToken, "SUCCESS", "sim-stale-version", "stale version", CampaignDataMode.SIMULATED));
        assertTrue(repository.finishAttempt(pending, replacementToken, "SUCCESS", "sim-current", "current result", CampaignDataMode.SIMULATED));
        assertFalse(repository.finishAttempt(pending, replacementToken, "FAILED", null, "duplicate old result", CampaignDataMode.SIMULATED));
        assertEquals("sim-current", repository.findAttempt(attemptId).externalPublishId());
        assertEquals("COMPLETED", repository.outboxState(attemptId));
        var completed = repository.findReceiptById(accepted.receiptId());
        assertEquals("SUCCESS", completed.status());
        assertEquals("sim-current", completed.attempts().get(0).externalPublishId());
        assertEquals("sim-current", jdbc.queryForObject("SELECT external_publish_id FROM marketing_content WHERE id=5", String.class));
        assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM marketing_campaign_event WHERE attempt_id=?", Integer.class, attemptId));
    }

    @Test
    void completedOutboxPreventsReconciliationEvenWhenOriginalAttemptRemainsUnknown() {
        var prepared = campaigns.prepare(new CampaignPlanPrepareRequest(5L, List.of(),
                List.of(new CampaignTargetRequest("douyin", 1L, Map.of("fixtureOutcome", "UNKNOWN"))), null));
        var accepted = campaigns.confirm(prepared.planId(), new CampaignConfirmRequest("manual-correction", 1, prepared.snapshotHash()));
        assertTrue(campaigns.dispatchOne());
        String attemptId = accepted.attempts().get(0).attemptId();
        CampaignAttemptData original = repository.findAttempt(attemptId);
        assertEquals("OUTCOME_UNKNOWN", original.status());
        assertEquals(1, jdbc.update("UPDATE marketing_campaign_outbox SET state='COMPLETED' WHERE attempt_id=? AND state='RECONCILE'", attemptId));

        repository.recoverExpiredDispatches();
        assertFalse(campaigns.reconcileOne());
        assertNull(repository.claimReconciliation(attemptId, "after-manual-correction", 30));
        assertEquals(original, repository.findAttempt(attemptId));
        assertEquals("COMPLETED", repository.outboxState(attemptId));
    }

    private void expireLease(String attemptId) {
        jdbc.update("UPDATE marketing_campaign_outbox SET lease_until=TIMESTAMP '2000-01-01 00:00:00' WHERE attempt_id=?", attemptId);
    }

    @Test
    void realRoiNeedsAttributableRevenueAndSameCurrencyEvidence() {
        var prepared = campaigns.prepare(new CampaignPlanPrepareRequest(5L, List.of(),
                List.of(new CampaignTargetRequest("douyin", 1L, Map.of())), null));
        var accepted = campaigns.confirm(prepared.planId(), new CampaignConfirmRequest("roi-request", 1, prepared.snapshotHash()));
        assertTrue(campaigns.dispatchOne());
        CampaignAttemptData stored = repository.findAttempt(accepted.attempts().get(0).attemptId());
        CampaignAttemptData realAttempt = new CampaignAttemptData(stored.attemptId(), stored.receiptId(), stored.planId(),
                stored.targetIndex(), stored.platform(), stored.accountId(), stored.status(), CampaignDataMode.REAL,
                stored.externalPublishId(), stored.message(), stored.attemptVersion(), stored.updatedAt());
        var start = java.time.Instant.parse("2026-01-01T00:00:00Z");
        var observation = new CampaignEffectObservation("REAL_CHANNEL", "roi-event", 1, start, start.plusSeconds(86400),
                start.plusSeconds(86400), 100L, 20L, 3L, 10L, null, new java.math.BigDecimal("20.00"),
                "CNY", "roi-v1", null);
        var costOnly = repository.saveEffect(realAttempt, 5L, 50L, observation);
        assertNull(costOnly.attributableRevenue());
        assertNull(costOnly.roi());
        var report = campaigns.roiReport("DOUYIN").stream().filter(row -> row.dataMode() == CampaignDataMode.REAL).findFirst().orElseThrow();
        assertEquals(new java.math.BigDecimal("2.0000"), report.leadCost());
        assertNull(report.roi());
        assertNull(report.totalAttributableRevenue());

        var noCurrency = new CampaignEffectObservation("REAL_CHANNEL", "roi-event", 2, start, start.plusSeconds(86400),
                start.plusSeconds(86400), 100L, 20L, 3L, 10L, null,
                new java.math.BigDecimal("20.00"), null, null, "currency is unavailable");
        repository.saveEffect(realAttempt, 5L, 50L, noCurrency);
        report = campaigns.roiReport("DOUYIN").stream().filter(row -> row.dataMode() == CampaignDataMode.REAL).findFirst().orElseThrow();
        assertNull(report.leadCost());
        assertNull(report.roi());

        var mixedMode = new CampaignEffectObservation("REAL_CHANNEL", "roi-event", 3, start, start.plusSeconds(86400),
                start.plusSeconds(86400), 100L, 20L, 3L, 10L, new java.math.BigDecimal("120.00"),
                new java.math.BigDecimal("20.00"), "CNY", "roi-v1", null);
        repository.saveEffect(realAttempt, 5L, 50L, mixedMode);
        jdbc.update("UPDATE marketing_campaign_effect_observation SET data_mode='MIXED' WHERE source_event_id='roi-event'");
        report = campaigns.roiReport("DOUYIN").stream().filter(row -> row.dataMode() == CampaignDataMode.MIXED).findFirst().orElseThrow();
        assertNull(report.roi());
        assertNull(report.totalAttributableRevenue());

        var corrected = new CampaignEffectObservation("REAL_CHANNEL", "roi-event", 4, start, start.plusSeconds(86400),
                start.plusSeconds(86400), 100L, 20L, 3L, 10L, new java.math.BigDecimal("120.00"),
                new java.math.BigDecimal("20.00"), "CNY", "roi-v1", null);
        repository.saveEffect(realAttempt, 5L, 50L, corrected);
        report = campaigns.roiReport("DOUYIN").stream().filter(row -> row.dataMode() == CampaignDataMode.REAL).findFirst().orElseThrow();
        assertEquals(new java.math.BigDecimal("5.000000"), report.roi());
        assertEquals("CNY", report.currency());
        assertEquals("roi-v1", report.roiDefinitionVersion());
    }

    private Path repoPath(String relative) {
        Path path = Path.of(relative);
        if (Files.exists(path)) return path;
        Path parent = Path.of("..", relative);
        if (Files.exists(parent)) return parent;
        throw new IllegalStateException("Cannot locate repository file: " + relative);
    }

    private long accountId(String platform) {
        return jdbc.queryForObject("SELECT id FROM marketing_campaign_account WHERE platform=?", Long.class, platform);
    }

    private McpAuthorizationContract.Verified marketingCreateContext() {
        long now = Instant.now().getEpochSecond();
        String operation = "marketing.content.create.own";
        String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        String hash = "0".repeat(64);
        var context = new AuthorizationContext("42", 1, 1, hash, List.of(operation),
                "marketing-content-service", "request-1", "run-1", "session-1", hash, hash, nonce,
                now - 1, now + 60, now + 60, Map.of("BROKER", 42L), "Ed25519", "auth-current", null);
        var freshness = new AuthzFreshness("42", 1, 1, AuthorizationStatus.ACTIVE,
                hash, now - 1, now + 20, nonce, "Ed25519", "auth-current", null);
        var binding = new DelegationBinding("agent-service", "marketing-content-service", "42",
                List.of(operation), "run-1", null, "request-1", hash, hash, nonce, now - 1, now + 20);
        return new McpAuthorizationContract.Verified("42", "agent-service", "marketing-content-service",
                operation, "request-1", "createMarketingContentDraft", context, freshness, binding);
    }
}
