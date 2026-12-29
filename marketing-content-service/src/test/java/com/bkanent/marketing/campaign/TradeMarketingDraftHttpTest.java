package com.bkanent.marketing.campaign;

import com.bkanent.common.authz.*;
import com.bkanent.common.listing.ListingMarketingCandidatePage;
import com.bkanent.common.model.MediaImageEvidence;
import com.bkanent.common.model.MediaImageFact;
import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.ListingBusinessSourceRpcService;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.marketing.controller.TradeMarketingDraftController;
import com.bkanent.marketing.controller.MarketingCandidateController;
import com.bkanent.marketing.draft.TradeMarketingDraftService;
import com.bkanent.marketing.draft.TradeCaseGroupRightSubject;
import com.bkanent.marketing.draft.TradeMarketingDraftRecoveryService;
import com.bkanent.marketing.draft.TradeMarketingImageCandidateService;
import com.bkanent.marketing.draft.TradeMarketingImageFindingService;
import com.bkanent.marketing.draft.DraftImageCandidateLedger;
import com.bkanent.marketing.draft.DraftImageController;
import com.bkanent.marketing.draft.DraftImageLibraryController;
import com.bkanent.marketing.draft.DraftImageLibraryService;
import com.bkanent.marketing.draft.LocalJourneyReviewedImages;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;
import com.bkanent.marketing.service.MarketingCandidateReadClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.h2.jdbcx.JdbcDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class TradeMarketingDraftHttpTest {
    private static final String PATH = "/marketing/drafts/v2/trade";
    private static final String TOKEN = "test-token";
    private static final String SECRET = "test-only-marketing-trade-draft-signing-key";
    private static final List<String> OPS = List.of("listing.read", "marketing.draft.write.own");
    private static final List<String> REVIEW_OPS = List.of("listing.read", "marketing.draft.write.own", "marketing.draft.review.own");
    private final ObjectMapper json = new ObjectMapper();
    private final ListingBusinessSourceRpcService listings = mock(ListingBusinessSourceRpcService.class);
    // 区分冻结稿的原房源/材料读取与新领取所需的去敏成交状态检查。
    private final ListingBusinessSourceRpcService tradeStatusListings = mock(ListingBusinessSourceRpcService.class);
    private KeyPair authority;
    private KeyPair mediaAuthority;
    private LocalJourneyReviewedImages previewFixture;
    private LocalJourneyReviewedImages.TestObjectSource objectSource;
    private AtomicInteger sourceReads;
    private javax.sql.DataSource database;
    private boolean nativeGroupProbe;
    private JdbcTemplate jdbc;
    private MockMvc mvc;
    private TradeMarketingDraftService tradeService;
    private TradeMarketingImageCandidateService groupService;
    private TradeMarketingImageFindingService findingService;
    private static final String CASE_BODY = "/marketing/publication/channels/7/rights/trade-case-body";
    private static final String CASE_MQ = "/marketing/publication/channels/7/trade-cases/enqueue";
    private static final String CASE_FIRST = "/marketing/publication/channels/7/trade-cases/first-send";
    private static final String CASE_RESEND = "/marketing/publication/channels/7/trade-cases/resend";
    private static final String CASE_RESUME = CASE_FIRST + "/resume";
    private static final String CASE_PREP = "/marketing/publication/channels/7/trade-cases/preparation";
    private static final String CASE_FINAL = "/marketing/publication/channels/7/rights/trade-case-final";
    private static final String CASE_RIGHTS = "/marketing/publication/channels/7/rights/trade-case-image";
    private static final String CASE_ADMISSION = "/marketing/_fixture/case-image-right-admission";
    private static final long DEPARTMENT = 81L;
    private static final List<String> RIGHT_REVIEW = List.of("marketing.campaign.rights.review");
    private static final List<String> PUBLISH = List.of(CampaignAuthorizationService.PLAN_CONFIRM);
    private org.springframework.transaction.support.TransactionTemplate caseTransactions;
    private CasePublicationQueueWorkflow.RightsVerifier registeredCaseRights;
    private PublicationVerificationQuery publicationInventory;
    private DepartmentPublicationAuthority groupRights;


    private final org.springframework.beans.factory.support.StaticListableBeanFactory caseProbes =
            new org.springframework.beans.factory.support.StaticListableBeanFactory();

    @BeforeEach
    void setUp() throws Exception {
        authority = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        String nativePort = System.getenv("BK_CASE_GROUP_TEST_PORT");
        nativeGroupProbe = nativePort != null && !nativePort.isBlank();
        if (nativeGroupProbe) {
            // 只可连接专用临时实例，不能把默认测试投向现有业务库。
            int port = Integer.parseInt(nativePort);
            assertTrue(port > 1024 && port <= 65535);
            var nativeDataSource = new com.mysql.cj.jdbc.MysqlDataSource();
            nativeDataSource.setURL("jdbc:mysql://127.0.0.1:" + port
                    + "/bk_marketing?sslMode=DISABLED&allowPublicKeyRetrieval=true&connectionTimeZone=UTC"
                    + "&forceConnectionTimeZoneToSession=true");
            nativeDataSource.setUser("bk_case_group_probe");
            nativeDataSource.setPassword(java.util.Objects.requireNonNull(System.getenv("BK_CASE_GROUP_TEST_SECRET")));
            database = nativeDataSource;
        } else {
            var h2 = new JdbcDataSource();
            h2.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
            h2.setUser("sa");
            database = h2;
        }
        jdbc = new JdbcTemplate(database);
        if (nativeGroupProbe) {
            for (String table : List.of("marketing_trade_draft", "marketing_campaign_account",
                    "marketing_trade_image_group_evidence", "marketing_trade_image_group_submission", "marketing_trade_image_group_confirmation",
                    "marketing_trade_image_group_decision")) assertEquals(0, count(table));
        }
        if (!nativeGroupProbe) for (String file : List.of("20261203_marketing_workflow_drafts.sql", "20261209_marketing_trade_draft.sql",
                "20261213_marketing_trade_draft_original_scope.sql",
                "20261209_marketing_trade_draft_sale_origin.sql", "20261209_marketing_trade_draft_review.sql",
                "20261209_marketing_trade_draft_decision.sql", "20261210_marketing_trade_draft_return_reason.sql",
                "20261204_marketing_draft_image_candidates.sql",
                "20261204_marketing_draft_image_selection.sql", "20261204_marketing_draft_image_library.sql",
                "20261209_marketing_trade_image_candidate.sql", "20261209_marketing_trade_image_review_packet.sql", "20261209_marketing_trade_image_finding.sql", "20261209_marketing_trade_draft_correction.sql",
                "20261210_marketing_trade_image_internal_confirmation.sql",
                "20261212_marketing_trade_image_group_evidence.sql", "20261212_marketing_trade_image_group_submission.sql",
                    "20261212_marketing_trade_image_group_confirmation.sql",
                    "20261212_marketing_trade_image_group_decision.sql", "20261212_marketing_trade_image_group_right.sql", "20261212_marketing_trade_image_group_source_proof.sql", "20261212_marketing_trade_image_group_preview_handoff.sql", "20261212_marketing_trade_image_group_final_approval.sql")) {
            var migration = Path.of("sql/migrations", file);
            if (!Files.isRegularFile(migration)) migration = Path.of("..").resolve(migration);
            new ResourceDatabasePopulator(new FileSystemResource(migration)).execute(database);
        }
        var client = new MarketingCandidateReadClient("trade-key", SECRET);
        ReflectionTestUtils.setField(client, "listings", listings);
        var service = new TradeMarketingDraftService(jdbc, new DataSourceTransactionManager(database), client, json);
        tradeService = service;
        mediaAuthority = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var ledgerConstructor = DraftImageCandidateLedger.class.getDeclaredConstructor(JdbcTemplate.class,
                Class.forName("com.bkanent.marketing.draft.MarketingDraftJdbcStore"), String.class, String.class);
        ledgerConstructor.setAccessible(true);
        var ledger = ledgerConstructor.newInstance(jdbc, null, "test-worker",
                ServiceIdentityCrypto.encodePublicKey(mediaAuthority.getPublic()));
        previewFixture = new LocalJourneyReviewedImages();
        objectSource = key -> previewFixture.original();
        sourceReads = new AtomicInteger();
        var renderer = previewFixture.withObjectSource(jdbc, key -> {
            assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
            sourceReads.incrementAndGet();
            return objectSource.read(key);
        });
        var imageService = new TradeMarketingImageCandidateService(jdbc, service, new DataSourceTransactionManager(database), renderer);
        groupService = imageService;
        findingService = new TradeMarketingImageFindingService(jdbc, imageService, new DataSourceTransactionManager(database));
        var manager = new DataSourceTransactionManager(database);
        caseTransactions = new org.springframework.transaction.support.TransactionTemplate(manager);
        var rightsProxy = new org.springframework.aop.framework.ProxyFactory(new DepartmentPublicationAuthority(jdbc, json));
        rightsProxy.setProxyTargetClass(true);
        rightsProxy.addAdvice(new org.springframework.transaction.interceptor.TransactionInterceptor(manager,
                new org.springframework.transaction.annotation.AnnotationTransactionAttributeSource()));
        var publication = (DepartmentPublicationAuthority) rightsProxy.getProxy();
        groupRights = publication;
        publicationInventory = new PublicationVerificationQuery(new PublicationTargetHistory(jdbc), publication);
        registeredCaseRights = new RocketMqPublicationConfiguration().registeredCaseRightsVerifier(publication);
        var tradeSource=new TradeCaseListingStatusClient(jdbc);
        ReflectionTestUtils.setField(tradeSource,"listings",tradeStatusListings);
        ReflectionTestUtils.setField(tradeSource,"keyId","test-marketing");
        ReflectionTestUtils.setField(tradeSource,"secret","test-only-case-status-signing-material-32");
        // 本夹具验证真实本地原件、HTTP 授权和跨域调用边界；Listing 权威结论在原生跨进程另验。
        when(tradeStatusListings.tradeCaseStatus(any(),any())).thenAnswer(call->{
            com.bkanent.common.rag.ListingTradeCaseStatusCheck exact=call.getArgument(0);
            RagAuthEnvelope envelope=call.getArgument(1);
            assertEquals(com.bkanent.common.rag.RagActorMode.SERVICE,envelope.actorMode());
            RagRequestSigner.verify(envelope,RagCanonicalHash.requestHash(exact),"listing-master-service",RagOperation.GET_STATUS,
                    exact.requestId(),null,new RagSigningKey("test-marketing","marketing-content-service",null,
                    Set.of(RagOperation.GET_STATUS),"test-only-case-status-signing-material-32".getBytes(StandardCharsets.UTF_8)),Instant.now());
            return new com.bkanent.common.rag.ListingTradeCaseStatusCheck.Status("ACTIVE",null,System.currentTimeMillis());
        });
        caseQueueWorkflow = new CasePublicationQueueWorkflow(publication,new DepartmentPublicationDeliveryLedger(jdbc),manager,
                caseProbes.getBeanProvider(RocketMqPublicationQueue.class),caseProbes.getBeanProvider(CasePublicationQueueWorkflow.RightsVerifier.class),tradeSource);
        mvc = MockMvcBuilders.standaloneSetup(new TradeMarketingDraftController(service, new TradeMarketingDraftRecoveryService(jdbc),
                imageService, findingService, json),
                new DraftImageController(ledger, null, null), new DraftImageLibraryController(new DraftImageLibraryService(jdbc)),
                new MarketingCandidateController(client),
                new com.bkanent.marketing.controller.DepartmentPublicationAdminController(publication, json),
                new com.bkanent.marketing.controller.PublicationVerificationController(publicationInventory),
                new com.bkanent.marketing.controller.CaseFirstSendController(new CaseFirstSendWorkflow(jdbc, publication,
                        manager, caseProbes.getBeanProvider(CaseFirstSendWorkflow.IsolatedProbe.class)),
                        caseQueueWorkflow, json),
                new CaseAdmissionProbe(publication, caseTransactions))
                .setControllerAdvice(new com.bkanent.marketing.controller.CampaignExceptionHandler(), new CaseAuthorizationErrors())
                .addFilters(new AuthzIngressFilter("/marketing", "marketing-content-service", AuthzContract.MAX_BODY_BYTES,
                        Map.of("issuer", ServiceIdentityCrypto.encodePublicKey(authority.getPublic())))).build();
        when(listings.checkMarketingCandidate(any(), any())).thenAnswer(this::currentListingEvidence);
    }

    private CasePublicationQueueWorkflow caseQueueWorkflow;

    private ListingMarketingCandidatePage.Item currentListingEvidence(org.mockito.invocation.InvocationOnMock call) {
        RagContextAuthorizedMarketingCandidateCheckRequest request = call.getArgument(0);
        RagAuthEnvelope envelope = call.getArgument(1);
        assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
        RagRequestSigner.verify(envelope, RagCanonicalHash.requestHash(request), "listing-master-service", RagOperation.READ,
                request.requestId(), null, new RagSigningKey("trade-key", "marketing-content-service", null,
                        Set.of(RagOperation.READ), SECRET.getBytes(StandardCharsets.UTF_8)), Instant.now());
        assertEquals(request.authorizationContext().actorId(), envelope.actorId());
        var input = request.input();
        return new ListingMarketingCandidatePage.Item(input.listingRef(),
                "SHOWCASE".equals(input.marketingUse()) ? "ON_SALE" : "SOLD", input.marketingUse(),
                input.expectedListingVersion(), Instant.EPOCH.toString(), input.expectedBasisRef());
    }

    @AfterEach
    void close() { if (jdbc != null && !nativeGroupProbe) jdbc.execute("SHUTDOWN"); }

    @Test
    void exactCompletedTradeDraftContinuationUsesCurrentActorAndPreservesOldRevision() throws Exception {
        var fixtures=Path.of("scripts/verification/fixtures");
        if(!Files.isDirectory(fixtures)) fixtures=Path.of("../scripts/verification/fixtures");
        var paths=List.of("marketing-hr-handoff-ingress.sql","marketing-hr-handoff-case-workflow.sql","marketing-hr-trade-draft-origin.sql");
        for(String name:paths) new ResourceDatabasePopulator(new FileSystemResource(fixtures.resolve(name))).execute(database);
        bindManagedTradeOrigin();
        var from=saved(hrTradePost(body("real-original-hr-draft",null,0,"SHOWCASE","listing-v5"),"42",111,41));
        String id=from.path("draftId").asText();
        byte[] oldDigest=jdbc.queryForObject("SELECT content_digest FROM marketing_hr_trade_draft_store_origin WHERE draft_id=? AND revision_no=1 AND author_user_id=42 AND store_id=111",byte[].class,id);
        assertNotNull(oldDigest);
        var ref=UUID.randomUUID();String manifest="b".repeat(64),effect="c".repeat(64);
        var target=new HrHandoffCompletionEvidence.Target(new HrHandoffCustomerOriginRpc.CaseSource(ref,11,42,43,"a".repeat(64)),111,1,manifest);
        var next=(com.fasterxml.jackson.databind.node.ObjectNode)json.readTree(body("hr-successor-new-draft",null,0,"SHOWCASE","listing-v5"));
        next.putObject("handoff").put("caseRef",ref.toString()).put("caseVersion",1).put("manifestDigest",manifest)
                .put("originalDraft",id).put("originalRevision",1).put("originalContentDigest",java.util.HexFormat.of().formatHex(oldDigest));
        mvc.perform(hrTradePost(next.toString(),"43",111,88)).andExpect(status().isBadRequest());
        var permitted=new java.util.concurrent.atomic.AtomicBoolean(false);
        ReflectionTestUtils.invokeMethod(tradeService,"bindHrTradeContinuation",new com.bkanent.marketing.draft.MarketingHrTradeContinuation(jdbc,(c,v,t,e)->{
            if(!permitted.get() || !ref.equals(c) || v!=1 || !target.binding().equals(t) || !effect.equals(e))
                throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }));
        jdbc.update("INSERT INTO marketing_hr_handoff_request VALUES(?,?,?,?,?,?,?,?,?,?,?)","hr-system",UUID.randomUUID().toString(),ref.toString(),"a".repeat(64),"e".repeat(64),11L,"TRANSFER",42L,43L,"PENDING_SOURCE_VERIFICATION",1L);
        jdbc.update("INSERT INTO marketing_hr_case_version VALUES(?,?,?,?,?,?)",ref.toString(),1L,111L,manifest,"test-only-not-a-real-complete-manifest","APPLYING");
        jdbc.update("INSERT INTO marketing_hr_trade_draft_handler VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",id,1L,ref.toString(),1L,manifest,target.binding(),11L,111L,42L,43L,88L,effect);
        mvc.perform(hrTradePost(next.toString(),"43",111,88)).andExpect(status().isForbidden());
        jdbc.update("UPDATE marketing_hr_case_version SET phase='COMPLETE' WHERE case_ref=?",ref.toString());
        mvc.perform(hrTradePost(next.toString(),"43",111,88)).andExpect(status().isForbidden());
        permitted.set(true);
        mvc.perform(hrTradePost(next.toString(),"42",111,88)).andExpect(status().isForbidden());
        mvc.perform(hrTradePost(next.toString(),"43",222,88)).andExpect(status().isForbidden());
        mvc.perform(hrTradePost(next.toString(),"43",111,89)).andExpect(status().isForbidden());
        var mismatch=next.deepCopy(); ((com.fasterxml.jackson.databind.node.ObjectNode)mismatch.get("handoff")).put("originalContentDigest","d".repeat(64));
        mvc.perform(hrTradePost(mismatch.toString(),"43",111,88)).andExpect(status().isForbidden());
        assertEquals(0,count("marketing_hr_trade_draft_continuation"));
        var saved=saved(hrTradePost(next.toString(),"43",111,88));
        var newId=saved.path("draftId").asText();
        assertNotEquals(id,newId); assertEquals(1,saved.path("revision").asLong()); assertEquals("DRAFT",saved.path("status").asText());
        assertFalse(saved.path("publishable").asBoolean(true));
        assertEquals(saved,saved(hrTradePost(next.toString(),"43",111,88)));
        assertEquals(1,count("marketing_hr_trade_draft_continuation"));
        assertEquals(0,count("marketing_trade_draft_review")); assertEquals(0,count("marketing_trade_image_review_packet"));
        assertArrayEquals(oldDigest,jdbc.queryForObject("SELECT content_digest FROM marketing_trade_draft_revision WHERE draft_id=? AND revision=1 AND actor_user_id=42",byte[].class,id));
        assertEquals(43L,jdbc.queryForObject("SELECT actor_user_id FROM marketing_trade_draft WHERE draft_id=?",Long.class,newId));
        assertEquals(1L,jdbc.queryForObject("SELECT current_revision FROM marketing_trade_draft WHERE draft_id=?",Long.class,id));
        System.out.println("HR_TRADE_EXACT_SIGNED_EXPLICIT_NEW_DRAFT_REPLAY_PRIOR_ACTOR_VERSION_UNCHANGED_OK");
    }

    private MockHttpServletRequestBuilder hrTradePost(String body,String actor,long store,long broker) {
        return signWithIdentities(HttpMethod.POST,PATH,body,actor,OPS,null,null,
                Map.of("BROKER",broker,AuthzContract.COMPANY_IDENTITY,11L,"ORG_STORE",store));
    }

    @Test
    void scopedShowcaseAndCompletedCaseArePrivateDraftVersionsWithoutLegacyApproval() throws Exception {
        var original = body("sample", null, 0, "SHOWCASE", "listing-v5");
        var first = saved(post(original, "42", OPS));
        String id = first.path("draftId").asText();
        assertTrue(id.startsWith("mtd-"));
        assertEquals("DRAFT", first.path("status").asText());
        assertFalse(first.path("publishable").asBoolean(true));
        assertTrue(first.path("body").asText().contains("不接受购买咨询或带看预约"));
        assertFalse(first.has("reviewId"));
        assertFalse(first.has("publishPlan"));
        assertEquals(1, first.path("revision").asInt());

        var completed = body("case", id, 1, "COMPLETED_CASE", "listing-v6");
        var second = saved(post(completed, "42", OPS));
        assertEquals(id, second.path("draftId").asText());
        assertEquals(2, second.path("revision").asInt());
        assertEquals("COMPLETED_CASE", second.path("marketingUse").asText());
        assertTrue(second.path("body").asText().contains("已完成过户，不在售"));
        assertTrue(second.path("contentDigest").asText().matches("[a-f0-9]{64}"));
        assertNotEquals(first.path("contentDigest"), second.path("contentDigest"));
        assertEquals(first, saved(post(original, "42", OPS)));
        assertEquals(second, saved(post(completed, "42", OPS)));
        assertEquals(2, count("marketing_trade_draft_revision"));
        assertEquals(1, count("marketing_trade_draft"));

        var current = mvc.perform(signed(HttpMethod.GET, PATH + "/" + id, "", "42", OPS))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store")).andReturn();
        assertEquals(second, json.readTree(current.getResponse().getContentAsString()).path("data"));
        var history = mvc.perform(signed(HttpMethod.GET, PATH + "/" + id + "/revisions/1", "", "42", OPS))
                .andExpect(status().isOk()).andReturn();
        assertEquals(first, json.readTree(history.getResponse().getContentAsString()).path("data"));
        verify(listings, times(2)).checkMarketingCandidate(any(), any());
        mvc.perform(post(body("downgrade", id, 2, "SHOWCASE", "listing-v5"), "42", OPS)).andExpect(status().isConflict());
        mvc.perform(signed(HttpMethod.POST, PATH + "/" + id + "/publish", "{}", "42", OPS)).andExpect(status().isNotFound());
    }

    @Test
    void rejectsWrongOwnerLegacyDraftArbitraryBodyAndStaleOrUnavailableSource() throws Exception {
        var first = saved(post(body("own", null, 0, "SHOWCASE", "listing-v5"), "42", OPS));
        String id = first.path("draftId").asText();
        mvc.perform(signed(HttpMethod.GET, PATH + "/" + id, "", "43", OPS)).andExpect(status().isForbidden());
        mvc.perform(post(body("other-owner", id, 1, "COMPLETED_CASE", "listing-v6"), "43", OPS)).andExpect(status().isForbidden());
        mvc.perform(post(body("legacy", "mwd-" + UUID.randomUUID(), 1, "SHOWCASE", "listing-v5"), "42", OPS))
                .andExpect(status().isBadRequest());
        mvc.perform(post(body("ordinary", null, 0, "FOR_SALE", "listing-v5"), "42", OPS)).andExpect(status().isBadRequest());
        mvc.perform(post(body("raw", null, 0, "SHOWCASE", "listing-v5").replace("\"requestId\"", "\"title\":\"for sale now\",\"requestId\""),
                "42", OPS)).andExpect(status().isBadRequest());
        mvc.perform(post(body("no-write", null, 0, "SHOWCASE", "listing-v5"), "42", List.of("listing.read")))
                .andExpect(status().isForbidden());
        verify(listings, times(1)).checkMarketingCandidate(any(), any());

        doThrow(new RagException(RagErrorCode.SOURCE_VERSION_CONFLICT)).when(listings).checkMarketingCandidate(any(), any());
        mvc.perform(post(body("stale", id, 1, "SHOWCASE", "listing-v5"), "42", OPS)).andExpect(status().isConflict());
        doThrow(new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE)).when(listings).checkMarketingCandidate(any(), any());
        mvc.perform(post(body("offline", null, 0, "COMPLETED_CASE", "listing-v6"), "42", OPS)).andExpect(status().isServiceUnavailable());
        assertEquals(1, count("marketing_trade_draft"));
        assertEquals(1, count("marketing_trade_draft_revision"));
    }

    @Test
    void simultaneousExactCreationCreatesOneParentAndReturnsOneOriginalReceipt() throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        var ready = new CyclicBarrier(2);
        try {
            var body = body("simultaneous", null, 0, "SHOWCASE", "listing-v5");
            Callable<JsonNode> action = () -> {
                ready.await(5, TimeUnit.SECONDS);
                return saved(post(body, "42", OPS));
            };
            var a = pool.submit(action);
            var b = pool.submit(action);
            assertEquals(a.get(12, TimeUnit.SECONDS), b.get(12, TimeUnit.SECONDS));
            assertEquals(1, count("marketing_trade_draft"));
            assertEquals(1, count("marketing_trade_draft_revision"));
            mvc.perform(post(body("simultaneous", null, 0, "COMPLETED_CASE", "listing-v6"), "42", OPS))
                    .andExpect(status().isConflict());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void conversionPreservesLegacyLeaseAndImmutableOriginWithPrivateTradeRevisions() throws Exception {
        String id = oldDraft();
        var request = fromSale("convert", id, 1, "SHOWCASE", "10");
        var first = saved(convert(request, "42"));
        String newId = first.path("draftId").asText();
        assertEquals(id, first.at("/saleOrigin/contentId").asText());
        assertEquals(1, first.at("/saleOrigin/revision").asInt());
        assertEquals("a".repeat(64), first.at("/saleOrigin/contentHash").asText());
        assertFalse(first.path("publishable").asBoolean(true));
        assertFalse(first.toString().contains("old-private"));
        assertFalse(first.has("reviewId"));
        assertEquals("legacy-review", jdbc.queryForObject(
                "SELECT active_review_task_id FROM marketing_workflow_draft WHERE content_id=?", String.class, id));
        assertEquals(1, count("marketing_workflow_draft_revision"));
        assertEquals(1, count("marketing_trade_draft_sale_origin"));

        jdbc.update("UPDATE marketing_workflow_draft SET current_revision=2 WHERE content_id=?", id);
        assertEquals(first, saved(convert(request, "42")));
        mvc.perform(convert(fromSale("old-version", id, 1, "SHOWCASE", "10"), "42")).andExpect(status().isConflict());
        var completed = saved(post(body("case-update", newId, 1, "COMPLETED_CASE", "listing-v6"), "42", OPS));
        assertEquals(first.path("saleOrigin"), completed.path("saleOrigin"));
        assertEquals(1, count("marketing_trade_draft_sale_origin"));
        assertEquals(first, saved(convert(request, "42")));
        mvc.perform(post(body("convert", null, 0, "SHOWCASE", "listing-v5"), "42", OPS)).andExpect(status().isConflict());
        mvc.perform(signed(HttpMethod.GET, PATH + "/" + newId, "", "43", OPS)).andExpect(status().isForbidden());
    }

    @Test
    void rejectsWrongOwnerWrongFrozenRefInvalidHashAndAdvanceDuringRemoteCheck() throws Exception {
        String id = oldDraft();
        var original = fromSale("original", id, 1, "COMPLETED_CASE", "10");
        mvc.perform(convert(original, "43")).andExpect(status().isForbidden());
        mvc.perform(convert(fromSale("wrong-listing", id, 1, "SHOWCASE", "11"), "42")).andExpect(status().isConflict());
        mvc.perform(convert(original.replace("a".repeat(64), "b".repeat(64)), "42")).andExpect(status().isConflict());
        mvc.perform(convert(original.replace("\"origin\"", "\"assetRefs\":[\"old-private-image\"],\"origin\""), "42"))
                .andExpect(status().isBadRequest());
        jdbc.update("UPDATE marketing_workflow_draft_revision SET listing_snapshot_json=? WHERE content_id=?",
                "{\"listingId\":\"17\",\"listingStatus\":\"ON_SALE\"}", id);
        mvc.perform(convert(original, "42")).andExpect(status().isConflict());
        jdbc.update("UPDATE marketing_workflow_draft_revision SET listing_snapshot_json=? WHERE content_id=?",
                "{\"listingId\":\"10\",\"listingStatus\":\"ON_SALE\"}", id);
        verify(listings, never()).checkMarketingCandidate(any(), any());

        doAnswer(call -> {
            jdbc.update("UPDATE marketing_workflow_draft SET current_revision=2 WHERE content_id=?", id);
            return new ListingMarketingCandidatePage.Item(new com.bkanent.common.listing.ListingRef("legacy-local", "10"),
                    "SOLD", "COMPLETED_CASE", "listing-v5", Instant.EPOCH.toString(), "transfer-completion:" + "c".repeat(64));
        }).when(listings).checkMarketingCandidate(any(), any());
        mvc.perform(convert(original, "42")).andExpect(status().isConflict());
        assertEquals(0, count("marketing_trade_draft"));
        assertEquals(0, count("marketing_trade_draft_revision"));
        assertEquals(0, count("marketing_trade_draft_sale_origin"));
    }

    @Test
    void simultaneousConversionsWithSameRequestReturnOneCommittedLineage() throws Exception {
        String id = oldDraft();
        var pool = Executors.newFixedThreadPool(2);
        var ready = new CyclicBarrier(2);
        try {
            var input = fromSale("parallel-convert", id, 1, "COMPLETED_CASE", "10");
            Callable<JsonNode> act = () -> {
                ready.await(5, TimeUnit.SECONDS);
                return saved(convert(input, "42"));
            };
            var a = pool.submit(act);
            var b = pool.submit(act);
            assertEquals(a.get(12, TimeUnit.SECONDS), b.get(12, TimeUnit.SECONDS));
            assertEquals(1, count("marketing_trade_draft"));
            assertEquals(1, count("marketing_trade_draft_revision"));
            assertEquals(1, count("marketing_trade_draft_sale_origin"));
        } finally {
            pool.shutdownNow();
        }
    }

    private String oldDraft() {
        return oldDraft(42, "10", "old-private-address-and-price");
    }

    private String oldDraft(long owner, String listingId, String copy) {
        String id = "mwd-" + UUID.randomUUID();
        jdbc.update("""
                INSERT INTO marketing_workflow_draft VALUES (?,?,1,'legacy-review',CURRENT_TIMESTAMP)
                """, id, owner);
        var view = json.createObjectNode().put("body", copy);
        view.putArray("assetRefs").add("old-private-image");
        view.putObject("listingSnapshot").put("status", "ON_SALE").putObject("listingRef")
                .put("sourceSystem", "legacy-local").put("sourceId", listingId);
        var snapshot = json.createObjectNode().put("listingId", listingId)
                .put("listingStatus", "ON_SALE").put("askingPriceYuan", "2100000.00");
        jdbc.update("""
                INSERT INTO marketing_workflow_draft_revision VALUES (?,1,?,?,?,CURRENT_TIMESTAMP)
                """, id, "a".repeat(64), view.toString(), snapshot.toString());
        return id;
    }

    private String fromSale(String key, String id, long revision, String use, String listing) throws Exception {
        var node = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(body(key, null, 0, use, "listing-v5"));
        node.remove("expectedRevision");
        node.putObject("origin").put("contentId", id).put("revision", revision).put("contentHash", "a".repeat(64));
        ((com.fasterxml.jackson.databind.node.ObjectNode) node.at("/candidate/listingRef")).put("sourceId", listing);
        return node.toString();
    }

    private MockHttpServletRequestBuilder convert(String body, String actor) {
        return signed(HttpMethod.POST, PATH + "/from-sale", body, actor, OPS);
    }

    @Test
    void submitsOnlyExactPrivateVersionAndReadsSameReceiptAfterNewRevision() throws Exception {
        var draft = saved(post(body("review-draft", null, 0, "SHOWCASE", "listing-v5"), "42", OPS));
        String id = draft.path("draftId").asText();
        var submission = submitBody("review-request", draft);
        mvc.perform(submit(id, submission, "43", OPS)).andExpect(status().isForbidden());
        mvc.perform(submit(id, submission, "42", List.of("listing.read"))).andExpect(status().isForbidden());
        mvc.perform(submit(id, submission.replace("\"requestId\"", "\"assetRefs\":[\"fake\"],\"requestId\""), "42", OPS))
                .andExpect(status().isBadRequest());
        mvc.perform(submit(id, submission.replace(draft.path("contentDigest").asText(), "b".repeat(64)), "42", OPS))
                .andExpect(status().isConflict());
        verify(listings, times(1)).checkMarketingCandidate(any(), any());

        var receipt = saved(submit(id, submission, "42", OPS));
        assertTrue(receipt.path("reviewId").asText().startsWith("mtr-"));
        assertEquals("PENDING_REVIEW", receipt.path("status").asText());
        assertFalse(receipt.path("publishable").asBoolean(true));
        assertEquals(draft.path("contentDigest"), receipt.path("contentDigest"));
        assertEquals(draft.path("basisRef"), receipt.path("basisRef"));
        assertEquals("ON_SALE", receipt.path("listingStatus").asText());
        assertFalse(receipt.has("approvalId"));
        assertFalse(receipt.has("assetRefs"));
        assertEquals(receipt, saved(review(id, 1, "42")));
        mvc.perform(review(id, 1, "43")).andExpect(status().isForbidden());
        mvc.perform(submit(id, submitBody("second-request", draft), "42", OPS)).andExpect(status().isConflict());

        var newer = saved(post(body("review-case", id, 1, "COMPLETED_CASE", "listing-v6"), "42", OPS));
        assertEquals("DRAFT", newer.path("status").asText());
        mvc.perform(review(id, 2, "42")).andExpect(status().isForbidden());
        assertEquals(receipt, saved(submit(id, submission, "42", OPS)));
        mvc.perform(submit(id, submitBody("review-request", newer), "42", OPS)).andExpect(status().isConflict());
        var current = saved(submit(id, submitBody("review-case-revision", newer), "42", OPS));
        assertEquals("SOLD", current.path("listingStatus").asText());
        assertNotEquals(receipt.path("reviewId"), current.path("reviewId"));
        assertEquals(2, count("marketing_trade_draft_review"));
        assertEquals(receipt, saved(review(id, 1, "42")));
        mvc.perform(signed(HttpMethod.POST, PATH + "/" + id + "/reviews/approve", "{}", "42", OPS)).andExpect(status().isNotFound());
    }

    @Test
    void staleOrUnavailableAuthorityAndMalformedObservationNeverCreateTarget() throws Exception {
        var draft = saved(post(body("review-source", null, 0, "SHOWCASE", "listing-v5"), "42", OPS));
        String id = draft.path("draftId").asText();
        String input = submitBody("source-check", draft);
        doThrow(new RagException(RagErrorCode.SOURCE_VERSION_CONFLICT)).when(listings).checkMarketingCandidate(any(), any());
        mvc.perform(submit(id, input, "42", OPS)).andExpect(status().isConflict());
        doThrow(new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE)).when(listings).checkMarketingCandidate(any(), any());
        mvc.perform(submit(id, input, "42", OPS)).andExpect(status().isServiceUnavailable());
        doAnswer(call -> {
            var exact = ((RagContextAuthorizedMarketingCandidateCheckRequest) call.getArgument(0)).input();
            return new ListingMarketingCandidatePage.Item(exact.listingRef(), "ON_SALE", exact.marketingUse(),
                    exact.expectedListingVersion(), "not-a-time", exact.expectedBasisRef());
        }).when(listings).checkMarketingCandidate(any(), any());
        mvc.perform(submit(id, input, "42", OPS)).andExpect(status().isServiceUnavailable());
        assertEquals(0, count("marketing_trade_draft_review"));
    }

    @Test
    void submitRacesWithNewRevisionAndNeverAttachesToTheNewHead() throws Exception {
        var draft = saved(post(body("review-race", null, 0, "SHOWCASE", "listing-v5"), "42", OPS));
        String id = draft.path("draftId").asText();
        var seen = new CountDownLatch(1);
        var released = new CountDownLatch(1);
        doAnswer(call -> {
            var exact = ((RagContextAuthorizedMarketingCandidateCheckRequest) call.getArgument(0)).input();
            if ("SHOWCASE".equals(exact.marketingUse())) {
                seen.countDown();
                assertTrue(released.await(5, TimeUnit.SECONDS));
            }
            return new ListingMarketingCandidatePage.Item(exact.listingRef(),
                    "SHOWCASE".equals(exact.marketingUse()) ? "ON_SALE" : "SOLD", exact.marketingUse(),
                    exact.expectedListingVersion(), Instant.EPOCH.toString(), exact.expectedBasisRef());
        }).when(listings).checkMarketingCandidate(any(), any());
        var pool = Executors.newSingleThreadExecutor();
        try {
            var submitted = pool.submit(() -> mvc.perform(submit(id, submitBody("head-change", draft), "42", OPS))
                    .andExpect(status().isConflict()).andReturn());
            assertTrue(seen.await(5, TimeUnit.SECONDS));
            saved(post(body("new-head", id, 1, "COMPLETED_CASE", "listing-v6"), "42", OPS));
            released.countDown();
            submitted.get(8, TimeUnit.SECONDS);
            assertEquals(0, count("marketing_trade_draft_review"));
        } finally {
            released.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void simultaneousExactSubmissionGetsOneFrozenTargetAndOriginalReceipt() throws Exception {
        var draft = saved(post(body("parallel-review-draft", null, 0, "SHOWCASE", "listing-v5"), "42", OPS));
        var pool = Executors.newFixedThreadPool(2);
        var ready = new CyclicBarrier(2);
        String id = draft.path("draftId").asText();
        try {
            String input = submitBody("parallel-submit", draft);
            Callable<JsonNode> act = () -> {
                ready.await(5, TimeUnit.SECONDS);
                return saved(submit(id, input, "42", OPS));
            };
            var a = pool.submit(act);
            var b = pool.submit(act);
            assertEquals(a.get(12, TimeUnit.SECONDS), b.get(12, TimeUnit.SECONDS));
            assertEquals(1, count("marketing_trade_draft_review"));
            assertEquals(1, count("marketing_trade_draft_revision"));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void originalScopeCoversOnlyCurrentUnsubmittedAndReturnedDraftsFromSignedSaveChain() throws Exception {
        var legacy = saved(post(body("legacy-origin", null, 0, "SHOWCASE", "listing-v5"), "42", OPS));
        var unsubmitted = saved(caseSigned(HttpMethod.POST, PATH,
                body("scope-unsubmitted", null, 0, "SHOWCASE", "listing-v5"), "42", OPS, 8));
        var returned = saved(caseSigned(HttpMethod.POST, PATH,
                body("scope-returned", null, 0, "SHOWCASE", "listing-v5"), "42", OPS, 8));
        String draft = returned.path("draftId").asText();
        var review = saved(submit(draft, submitBody("scope-review", returned), "42", OPS));
        assertEquals(1, scopedUnfinished(8).size());
        saved(decide(draft, decisionBody("scope-return", review, "REQUEST_CHANGES"), "42", REVIEW_OPS));
        assertEquals(java.util.Set.of("UNSUBMITTED", "CHANGES_REQUESTED"),
                scopedUnfinished(8).stream().map(com.bkanent.marketing.draft.TradeMarketingDraftRecoveryService.HandoffDraft::state)
                        .collect(java.util.stream.Collectors.toSet()));
        assertTrue(scopedUnfinished(9).isEmpty());
        var edit = body("scope-edit", draft, 1, "COMPLETED_CASE", "listing-v6");
        var second = saved(caseSigned(HttpMethod.POST, PATH, edit, "42", OPS, 8));
        assertEquals(second, saved(caseSigned(HttpMethod.POST, PATH, edit, "42", OPS, 9)));
        assertTrue(scopedUnfinished(8).stream().anyMatch(row -> row.draftId().equals(draft) && row.revision() == 2));
        assertTrue(scopedUnfinished(9).isEmpty());
        saved(caseSigned(HttpMethod.POST, PATH,
                body("scope-unproven-edit", unsubmitted.path("draftId").asText(), 1,
                        "COMPLETED_CASE", "listing-v6"), "42", OPS, 9));
        saved(caseSigned(HttpMethod.POST, PATH,
                body("legacy-scope-edit", legacy.path("draftId").asText(), 1,
                        "COMPLETED_CASE", "listing-v6"), "42", OPS, 8));
        assertEquals(List.of(draft), scopedUnfinished(8).stream()
                .map(com.bkanent.marketing.draft.TradeMarketingDraftRecoveryService.HandoffDraft::draftId).toList());
        assertTrue(scopedUnfinished(9).isEmpty());
        assertEquals(3, count("marketing_trade_draft_original_scope"));
        if (nativeGroupProbe) System.out.println("HANDOFF_TRADE_DRAFT_ORIGINAL_SCOPE_MYSQL_OK");
    }

    private List<com.bkanent.marketing.draft.TradeMarketingDraftRecoveryService.HandoffDraft> scopedUnfinished(long department) {
        return com.bkanent.marketing.draft.TradeMarketingDraftRecoveryService
                .readScopedUnsubmittedOrReturned(jdbc, 42, 11, department, 20);
    }

    private String submitBody(String key, JsonNode draft) {
        return json.createObjectNode().put("requestId", key).put("revision", draft.path("revision").asLong())
                .put("contentDigest", draft.path("contentDigest").asText()).toString();
    }

    private MockHttpServletRequestBuilder submit(String id, String body, String actor, List<String> ops) {
        return signed(HttpMethod.POST, PATH + "/" + id + "/reviews", body, actor, ops);
    }

    private MockHttpServletRequestBuilder review(String id, long revision, String actor) {
        return signed(HttpMethod.GET, PATH + "/" + id + "/revisions/" + revision + "/review", "", actor, OPS);
    }

    @Test
    void explicitInternalDecisionBindsExactReviewAndNeverTransfersToReplacement() throws Exception {
        var draft = saved(post(body("decision-draft", null, 0, "SHOWCASE", "listing-v5"), "42", OPS));
        String id = draft.path("draftId").asText();
        var target = saved(submit(id, submitBody("decision-submit", draft), "42", OPS));
        String input = decisionBody("decide", target, "REQUEST_CHANGES");
        mvc.perform(decide(id, input, "42", OPS)).andExpect(status().isForbidden());
        mvc.perform(decide(id, input, "43", REVIEW_OPS)).andExpect(status().isForbidden());
        mvc.perform(decide(id, input.replace("\"REQUEST_CHANGES\"", "0"), "42", REVIEW_OPS)).andExpect(status().isBadRequest());
        mvc.perform(decide(id, input.replace("\"requestId\"", "\"approvedAssets\":[\"foreign\"],\"requestId\""), "42", REVIEW_OPS))
                .andExpect(status().isBadRequest());
        mvc.perform(decide(id, input.replace(target.path("reviewId").asText(), "mtr-" + UUID.randomUUID()), "42", REVIEW_OPS))
                .andExpect(status().isConflict());
        verify(listings, times(2)).checkMarketingCandidate(any(), any());

        var returned = saved(decide(id, input, "42", REVIEW_OPS));
        assertEquals("REQUEST_CHANGES", returned.path("decision").asText());
        assertEquals("案例表述需要去掉可定位细节", returned.path("reason").asText());
        assertFalse(returned.path("publishable").asBoolean(true));
        assertEquals(target.path("contentDigest"), returned.path("contentDigest"));
        assertEquals(target.path("reviewId"), returned.path("reviewId"));
        assertEquals(returned, saved(decision(id, 1, "42")));
        mvc.perform(decision(id, 1, "43")).andExpect(status().isForbidden()).andExpect(jsonPath("$.data.reason").doesNotExist());
        mvc.perform(decide(id, input.replace("案例表述需要去掉可定位细节", "另一条意见"), "42", REVIEW_OPS))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.data.reason").doesNotExist());
        assertFalse(saved(review(id, 1, "42")).has("reason"));
        assertFalse(saved(pending("42", REVIEW_OPS, 1, 20)).toString().contains(returned.path("reason").asText()));
        mvc.perform(decide(id, decisionBody("override", target, "APPROVE_INTERNAL"), "42", REVIEW_OPS)).andExpect(status().isConflict());

        var newer = saved(post(body("decision-case", id, 1, "COMPLETED_CASE", "listing-v6"), "42", OPS));
        var current = saved(submit(id, submitBody("decision-case-submit", newer), "42", OPS));
        mvc.perform(decision(id, 2, "42")).andExpect(status().isForbidden());
        assertEquals(returned, saved(decide(id, input, "42", REVIEW_OPS)));
        mvc.perform(decide(id, decisionBody("decide", current, "APPROVE_INTERNAL"), "42", REVIEW_OPS)).andExpect(status().isConflict());
        var approval = saved(decide(id, decisionBody("approve-case", current, "APPROVE_INTERNAL"), "42", REVIEW_OPS));
        assertEquals("APPROVE_INTERNAL", approval.path("decision").asText());
        assertEquals("COMPLETED_CASE", approval.path("marketingUse").asText());
        assertFalse(approval.has("reason"));
        assertFalse(approval.path("publishable").asBoolean(true));
        assertEquals(1, count("marketing_trade_draft_return_reason"));
        assertEquals(returned, saved(decision(id, 1, "42")));
        assertEquals(2, count("marketing_trade_draft_decision"));
        assertEquals(0, count("marketing_workflow_draft_approval"));
        mvc.perform(signed(HttpMethod.POST, PATH + "/" + id + "/publish", "{}", "42", REVIEW_OPS)).andExpect(status().isNotFound());
    }

    @Test
    void lostCurrentFactsAndChangedHeadNeverApproveTheOriginalTarget() throws Exception {
        var draft = saved(post(body("decision-source", null, 0, "SHOWCASE", "listing-v5"), "42", OPS));
        String id = draft.path("draftId").asText();
        var target = saved(submit(id, submitBody("decision-source-submit", draft), "42", OPS));
        String input = decisionBody("source-decision", target, "APPROVE_INTERNAL");
        doThrow(new RagException(RagErrorCode.SOURCE_VERSION_CONFLICT)).when(listings).checkMarketingCandidate(any(), any());
        mvc.perform(decide(id, input, "42", REVIEW_OPS)).andExpect(status().isConflict());
        doThrow(new RagException(RagErrorCode.FORBIDDEN)).when(listings).checkMarketingCandidate(any(), any());
        mvc.perform(decide(id, input, "42", REVIEW_OPS)).andExpect(status().isForbidden());
        doThrow(new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE)).when(listings).checkMarketingCandidate(any(), any());
        mvc.perform(decide(id, input, "42", REVIEW_OPS)).andExpect(status().isServiceUnavailable());
        var seen = new CountDownLatch(1);
        var released = new CountDownLatch(1);
        doAnswer(call -> {
            var exact = ((RagContextAuthorizedMarketingCandidateCheckRequest) call.getArgument(0)).input();
            boolean showcase = "SHOWCASE".equals(exact.marketingUse());
            if (showcase) {
                seen.countDown();
                assertTrue(released.await(5, TimeUnit.SECONDS));
            }
            return new ListingMarketingCandidatePage.Item(exact.listingRef(), showcase ? "ON_SALE" : "SOLD",
                    exact.marketingUse(), exact.expectedListingVersion(), Instant.EPOCH.toString(), exact.expectedBasisRef());
        }).when(listings).checkMarketingCandidate(any(), any());
        var pool = Executors.newSingleThreadExecutor();
        try {
            var decided = pool.submit(() -> mvc.perform(decide(id, input, "42", REVIEW_OPS))
                    .andExpect(status().isConflict()).andReturn());
            assertTrue(seen.await(5, TimeUnit.SECONDS));
            saved(post(body("decision-new-head", id, 1, "COMPLETED_CASE", "listing-v6"), "42", OPS));
            released.countDown();
            decided.get(8, TimeUnit.SECONDS);
            mvc.perform(decide(id, input, "42", REVIEW_OPS)).andExpect(status().isConflict());
            assertEquals(0, count("marketing_trade_draft_decision"));
        } finally {
            released.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void simultaneousExactDecisionsReturnTheSameReceiptOnlyOnce() throws Exception {
        var draft = saved(post(body("parallel-decision-draft", null, 0, "SHOWCASE", "listing-v5"), "42", OPS));
        String id = draft.path("draftId").asText();
        var target = saved(submit(id, submitBody("parallel-decision-submit", draft), "42", OPS));
        var pool = Executors.newFixedThreadPool(2);
        var barrier = new CyclicBarrier(2);
        try {
            String input = decisionBody("parallel-decision", target, "APPROVE_INTERNAL");
            Callable<JsonNode> act = () -> {
                barrier.await(5, TimeUnit.SECONDS);
                return saved(decide(id, input, "42", REVIEW_OPS));
            };
            var a = pool.submit(act);
            var b = pool.submit(act);
            assertEquals(a.get(12, TimeUnit.SECONDS), b.get(12, TimeUnit.SECONDS));
            assertEquals(1, count("marketing_trade_draft_decision"));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void rejectsInvalidReasonsButPreservesHistoryAndReplayFromBeforeTheReasonMigration() throws Exception {
        var draft = saved(post(body("legacy-reason-draft", null, 0, "SHOWCASE", "listing-v5"), "42", OPS));
        String id = draft.path("draftId").asText();
        var target = queued(draft, "legacy-reason-review", "42");
        var input = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(decisionBody("legacy-reason-write",
                target, "REQUEST_CHANGES"));
        var missing = input.deepCopy();
        missing.remove("reason");
        for (var bad : List.of(missing, input.deepCopy().put("reason", "　 "),
                input.deepCopy().put("reason", "过".repeat(501)), input.deepCopy().put("reason", "内\n部"),
                input.deepCopy().put("reason", 123), input.deepCopy().putNull("reason"),
                input.deepCopy().put("decision", "APPROVE_INTERNAL"))) {
            mvc.perform(decide(id, bad.toString(), "42", REVIEW_OPS)).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.data.reason").doesNotExist());
        }
        assertEquals(0, count("marketing_trade_draft_decision"));
        String legacyMaterial = String.join("\n", "trade-marketing-decision:v2", id, target.path("reviewId").asText(),
                "1", target.path("contentDigest").asText(), "REQUEST_CHANGES");
        byte[] oldHash = java.util.HexFormat.of().parseHex(com.bkanent.common.authz.AuthzCanonicalHash.bodyHash(
                legacyMaterial.getBytes(StandardCharsets.UTF_8)));
        jdbc.update("""
                INSERT INTO marketing_trade_draft_decision
                    (decision_id,review_id,actor_user_id,request_id,request_hash,outcome,observed_ms,decided_ms)
                VALUES (?,?,?,?,?,?,?,?)
                """, "mrc-" + UUID.randomUUID(), target.path("reviewId").asText(), 42L, "legacy-reason-write", oldHash,
                "REQUEST_CHANGES", 0L, 1L);
        var historical = saved(decision(id, 1, "42"));
        assertFalse(historical.has("reason"));
        assertEquals(historical, saved(decide(id, missing.toString(), "42", REVIEW_OPS)));
        mvc.perform(decide(id, input.toString(), "42", REVIEW_OPS)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.data.reason").doesNotExist());
        assertEquals(0, count("marketing_trade_draft_return_reason"));
    }

    private String decisionBody(String key, JsonNode review, String decision) {
        var body = json.createObjectNode().put("requestId", key).put("reviewId", review.path("reviewId").asText())
                .put("revision", review.path("revision").asLong()).put("contentDigest", review.path("contentDigest").asText())
                .put("decision", decision);
        if ("REQUEST_CHANGES".equals(decision)) body.put("reason", "案例表述需要去掉可定位细节");
        return body.toString();
    }

    private MockHttpServletRequestBuilder decide(String id, String body, String actor, List<String> ops) {
        return signed(HttpMethod.POST, PATH + "/" + id + "/reviews/decision", body, actor, ops);
    }

    private MockHttpServletRequestBuilder decision(String id, long revision, String actor) {
        return signed(HttpMethod.GET, PATH + "/" + id + "/revisions/" + revision + "/review/decision", "", actor, OPS);
    }

    @Test
    void workbenchFiltersOwnerCurrentRevisionAndUndecidedBeforePagingAndLinksToRealReview() throws Exception {
        var active = saved(post(body("queue-active", null, 0, "SHOWCASE", "listing-v5"), "42", OPS));
        var target = queued(active, "queue-active-review", "42");
        String id = active.path("draftId").asText();
        var other = saved(post(body("queue-other", null, 0, "SHOWCASE", "listing-v5"), "43", OPS));
        queued(other, "queue-other-review", "43");
        var obsolete = saved(post(body("queue-old", null, 0, "SHOWCASE", "listing-v5"), "42", OPS));
        queued(obsolete, "queue-old-review", "42");
        saved(post(body("queue-new", obsolete.path("draftId").asText(), 1, "COMPLETED_CASE", "listing-v6"), "42", OPS));
        var completed = saved(post(body("queue-done", null, 0, "SHOWCASE", "listing-v5"), "42", OPS));
        var completedReview = queued(completed, "queue-done-review", "42");
        saved(decide(completed.path("draftId").asText(), decisionBody("queue-done-decision", completedReview,
                "REQUEST_CHANGES"), "42", REVIEW_OPS));

        var first = saved(pending("42", REVIEW_OPS, 1, 1));
        var row = first.at("/items/0");
        assertEquals(1, first.path("items").size());
        assertFalse(first.path("hasMore").asBoolean(true));
        assertEquals("TRADE_DRAFT_TEXT_REVIEW", row.path("kind").asText());
        assertEquals(target.path("reviewId"), row.path("reviewId"));
        assertEquals(active.path("contentDigest"), row.path("contentDigest"));
        assertFalse(row.path("publishable").asBoolean(true));
        assertFalse(row.has("body"));
        assertFalse(row.has("basisRef"));
        assertFalse(row.has("saleOrigin"));
        assertFalse(row.has("approvalId"));
        assertEquals(active, saved(signed(HttpMethod.GET, row.path("draftPath").asText(), "", "42", OPS)));
        assertEquals(target, saved(signed(HttpMethod.GET, row.path("reviewPath").asText(), "", "42", OPS)));
        assertEquals(other.path("draftId"), saved(pending("43", REVIEW_OPS, 1, 1)).at("/items/0/draftId"));
        mvc.perform(pending("42", OPS, 1, 1)).andExpect(status().isForbidden());
        mvc.perform(pending("42", REVIEW_OPS, 1, 51)).andExpect(status().isBadRequest());
        mvc.perform(pending("42", REVIEW_OPS, 501, 1)).andExpect(status().isBadRequest());

        var otherPending = saved(post(body("queue-active-case", null, 0, "COMPLETED_CASE", "listing-v6"), "42", OPS));
        var otherTarget = queued(otherPending, "queue-active-case-review", "42");
        // Deterministic ordering verifies limit and offset without relying on the system clock resolution.
        jdbc.update("UPDATE marketing_trade_draft_review SET submitted_ms=CASE WHEN review_id=? THEN 1000 ELSE 100 END",
                otherTarget.path("reviewId").asText());
        var page1 = saved(pending("42", REVIEW_OPS, 1, 1));
        assertEquals(otherPending.path("draftId"), page1.at("/items/0/draftId"));
        assertTrue(page1.path("hasMore").asBoolean());
        assertEquals(active.path("draftId"), saved(pending("42", REVIEW_OPS, 2, 1)).at("/items/0/draftId"));

        String decisionPath = row.path("decisionPath").asText();
        String body = decisionBody("queue-link-decision", target, "APPROVE_INTERNAL");
        doThrow(new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE)).when(listings).checkMarketingCandidate(any(), any());
        mvc.perform(signed(HttpMethod.POST, decisionPath, body, "42", REVIEW_OPS)).andExpect(status().isServiceUnavailable());
        assertEquals(id, saved(pending("42", REVIEW_OPS, 2, 1)).at("/items/0/draftId").asText());
        doAnswer(call -> {
            var exact = ((RagContextAuthorizedMarketingCandidateCheckRequest) call.getArgument(0)).input();
            return new ListingMarketingCandidatePage.Item(exact.listingRef(), "ON_SALE", exact.marketingUse(),
                    exact.expectedListingVersion(), Instant.EPOCH.toString(), exact.expectedBasisRef());
        }).when(listings).checkMarketingCandidate(any(), any());
        var receipt = saved(signed(HttpMethod.POST, decisionPath, body, "42", REVIEW_OPS));
        assertEquals("APPROVE_INTERNAL", receipt.path("decision").asText());
        assertEquals(receipt, saved(signed(HttpMethod.GET, row.path("decisionReceiptPath").asText(), "", "42", OPS)));
        assertEquals(0, saved(pending("42", REVIEW_OPS, 2, 1)).path("items").size());
        assertEquals(otherPending.path("draftId"), saved(pending("42", REVIEW_OPS, 1, 1)).at("/items/0/draftId"));
    }

    @Test
    void unavailablePendingStoreIsNotAnEmptyQueue() throws Exception {
        jdbc.execute("DROP TABLE marketing_trade_draft_return_reason");
        jdbc.execute("DROP TABLE marketing_trade_draft_decision");
        mvc.perform(pending("42", REVIEW_OPS, 1, 20)).andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Cache-Control", "no-store"));
        verify(listings, never()).checkMarketingCandidate(any(), any());
    }

    private JsonNode queued(JsonNode draft, String key, String actor) throws Exception {
        return saved(submit(draft.path("draftId").asText(), submitBody(key, draft), actor, OPS));
    }

    private MockHttpServletRequestBuilder pending(String actor, List<String> ops, int page, int pageSize) {
        return signed(HttpMethod.GET, PATH + "/reviews/pending", "", actor, ops,
                "page=" + page + "&pageSize=" + pageSize);
    }

    @Test
    void originalSaleRevisionRecoversActualConversionReviewAndDecisionAfterRefresh() throws Exception {
        String origin = oldDraft();
        var empty = saved(conversions(origin, 1, "a".repeat(64), "42", OPS, 1));
        assertTrue(empty.path("sourceCurrent").asBoolean());
        assertEquals(0, empty.path("items").size());
        var converted = saved(convert(fromSale("recovery-convert", origin, 1, "SHOWCASE", "10"), "42"));
        var first = saved(conversions(origin, 1, "a".repeat(64), "42", OPS, 1)).at("/items/0");
        assertEquals("TRADE_DRAFT_FROM_SALE", first.path("kind").asText());
        assertEquals("SUBMIT_REVIEW", first.path("nextAction").asText());
        assertFalse(first.path("publishable").asBoolean(true));
        assertFalse(first.has("body"));
        assertFalse(first.has("askingPrice"));
        assertEquals(converted, saved(signed(HttpMethod.GET, first.path("draftPath").asText(), "", "42", OPS)));

        String id = converted.path("draftId").asText();
        var target = saved(signed(HttpMethod.POST, first.path("actionPath").asText(),
                submitBody("recovery-submit", converted), "42", OPS));
        var pending = saved(conversions(origin, 1, "a".repeat(64), "42", REVIEW_OPS, 1)).at("/items/0");
        assertEquals(target.path("reviewId"), pending.path("reviewId"));
        assertEquals("DECIDE_REVIEW", pending.path("nextAction").asText());
        assertEquals("VIEW_REVIEW", saved(conversions(origin, 1, "a".repeat(64), "42", OPS, 1))
                .at("/items/0/nextAction").asText());
        var outcome = saved(signed(HttpMethod.POST, pending.path("actionPath").asText(),
                decisionBody("recovery-decide", target, "APPROVE_INTERNAL"), "42", REVIEW_OPS));
        var decided = saved(conversions(origin, 1, "a".repeat(64), "42", REVIEW_OPS, 1)).at("/items/0");
        assertEquals("APPROVE_INTERNAL", decided.path("status").asText());
        assertEquals(outcome, saved(signed(HttpMethod.GET, decided.path("actionPath").asText(), "", "42", OPS)));

        saved(post(body("recovery-case", id, 1, "COMPLETED_CASE", "listing-v6"), "42", OPS));
        var newer = saved(conversions(origin, 1, "a".repeat(64), "42", REVIEW_OPS, 1)).at("/items/0");
        assertEquals("SUBMIT_REVIEW", newer.path("nextAction").asText());
        assertFalse(newer.has("reviewId"));
        assertEquals(1, newer.at("/previousReview/revision").asInt());
        assertEquals(outcome, saved(signed(HttpMethod.GET, newer.at("/previousReview/decisionReceiptPath").asText(), "", "42", OPS)));
        verify(listings, times(4)).checkMarketingCandidate(any(), any());
    }

    @Test
    void recoveryRequiresExactOwnedOriginalAndReturnsAllMatchingConversionsPageByPage() throws Exception {
        String origin = oldDraft();
        String otherOrigin = oldDraft();
        var a = saved(convert(fromSale("recover-a", origin, 1, "SHOWCASE", "10"), "42"));
        var b = saved(convert(fromSale("recover-b", origin, 1, "COMPLETED_CASE", "10"), "42"));
        saved(convert(fromSale("recover-other", otherOrigin, 1, "SHOWCASE", "10"), "42"));
        mvc.perform(conversions(origin, 1, "a".repeat(64), "43", REVIEW_OPS, 1)).andExpect(status().isForbidden());
        mvc.perform(conversions(origin, 1, "a".repeat(64), "42", List.of("marketing.draft.write.own"), 1)).andExpect(status().isForbidden());
        mvc.perform(conversions(origin, 1, "b".repeat(64), "42", OPS, 1)).andExpect(status().isConflict());
        mvc.perform(conversions(origin, 2, "a".repeat(64), "42", OPS, 1)).andExpect(status().isConflict());

        jdbc.update("""
                INSERT INTO marketing_workflow_draft_revision VALUES (?,2,?,'{}','{}',CURRENT_TIMESTAMP)
                """, origin, "b".repeat(64));
        jdbc.update("UPDATE marketing_workflow_draft SET current_revision=2 WHERE content_id=?", origin);
        var page1 = saved(conversions(origin, 1, "a".repeat(64), "42", OPS, 1));
        var page2 = saved(conversions(origin, 1, "a".repeat(64), "42", OPS, 2));
        assertFalse(page1.path("sourceCurrent").asBoolean(true));
        assertTrue(page1.path("hasMore").asBoolean());
        assertFalse(page2.path("hasMore").asBoolean(true));
        assertEquals(Set.of(a.path("draftId").asText(), b.path("draftId").asText()),
                Set.of(page1.at("/items/0/draftId").asText(), page2.at("/items/0/draftId").asText()));
        assertEquals(0, saved(conversions(origin, 2, "b".repeat(64), "42", OPS, 1)).path("items").size());
        jdbc.execute("DROP TABLE marketing_trade_draft_sale_origin");
        mvc.perform(conversions(origin, 1, "a".repeat(64), "42", OPS, 1)).andExpect(status().isServiceUnavailable());
        verify(listings, times(3)).checkMarketingCandidate(any(), any());
    }

    private MockHttpServletRequestBuilder conversions(String contentId, long revision, String hash, String actor,
                                                       List<String> ops, int page) {
        return signed(HttpMethod.GET, PATH + "/from-sale/" + contentId + "/revisions/" + revision + "/conversions",
                "", actor, ops, "contentHash=" + hash + "&page=" + page + "&pageSize=1");
    }

    @Test
    void privateImageCandidateBindsExactIndependentEditionWithoutChangingTheReviewedText() throws Exception {
        var draft = saved(post(body("image-draft", null, 0, "SHOWCASE", "listing-v5"), "42", OPS));
        String id = draft.path("draftId").asText();
        String uuid = admitWorkerImage(10);
        String input = nomination("pick-image", draft, uuid, "SHOWCASE");
        var receipt = saved(nominate(id, input, "42"));
        assertEquals("PRIVATE_CANDIDATE", receipt.path("status").asText());
        assertEquals("AI 示意图", receipt.path("label").asText());
        assertTrue(receipt.path("needsDeidentificationReview").asBoolean());
        assertFalse(receipt.path("publishable").asBoolean(true));
        assertEquals(draft.path("contentDigest"), receipt.path("contentDigest"));
        assertEquals(uuid, receipt.path("imageUuid").asText());
        assertFalse(receipt.has("imageUrl"));
        assertFalse(receipt.has("reviewId"));
        assertEquals(receipt, saved(nominate(id, input, "42")));
        var receiptPath = PATH + "/" + id + "/image-candidates/" + receipt.path("candidateId").asText();
        assertEquals(receipt, saved(signed(HttpMethod.GET, receiptPath, "", "42", OPS)));
        mvc.perform(signed(HttpMethod.GET, receiptPath, "", "43", OPS)).andExpect(status().isForbidden());
        mvc.perform(nominate(id, nomination("wrong-use", draft, uuid, "COMPLETED_CASE"), "42")).andExpect(status().isConflict());

        var text = queued(draft, "review-after-candidate", "42");
        assertEquals(draft.path("contentDigest"), text.path("contentDigest"));
        assertFalse(text.has("imageUuid"));
        mvc.perform(nominate(id, nomination("after-review", draft, image(42, null, 10L, 1), "SHOWCASE"), "42"))
                .andExpect(status().isConflict());
        var newer = saved(post(body("image-case-v2", id, 1, "COMPLETED_CASE", "listing-v6"), "42", OPS));
        assertEquals(receipt, saved(nominate(id, input, "42")));
        mvc.perform(nominate(id, nomination("stale-draft", draft, uuid, "SHOWCASE"), "42")).andExpect(status().isConflict());
        assertFalse(newer.has("imageUuid"));
        assertEquals(1, count("marketing_trade_image_candidate"));
        verify(listings, times(4)).checkMarketingCandidate(any(), any());
    }

    @Test
    void rawSharedLinkedUnpublishedOrReplacedImagesAreNotEligible() throws Exception {
        var draft = saved(post(body("image-policy", null, 0, "COMPLETED_CASE", "listing-v5"), "42", OPS));
        String id = draft.path("draftId").asText();
        String unshared = image(43, null, 10L, 1);
        jdbc.update("INSERT INTO marketing_draft_image_share VALUES (?,'COMPANY',10)", unshared);
        mvc.perform(nominate(id, nomination("shared", draft, unshared, "COMPLETED_CASE"), "42")).andExpect(status().isForbidden());
        mvc.perform(nominate(id, nomination("different-listing", draft, image(42, null, 11L, 1), "COMPLETED_CASE"), "42"))
                .andExpect(status().isForbidden());
        mvc.perform(nominate(id, nomination("unknown-listing", draft, image(42, null, null, 1), "COMPLETED_CASE"), "42"))
                .andExpect(status().isForbidden());
        mvc.perform(nominate(id, nomination("attached-old", draft, image(42, oldDraft(), 10L, 1), "COMPLETED_CASE"), "42"))
                .andExpect(status().isForbidden());
        mvc.perform(nominate(id, nomination("unpublished", draft, image(42, null, 10L, 0), "COMPLETED_CASE"), "42"))
                .andExpect(status().isForbidden());
        mvc.perform(nominate(id, nomination("old-edition", draft, image(42, null, 10L, 2), "COMPLETED_CASE"), "42"))
                .andExpect(status().isConflict());
        var valid = image(42, null, 10L, 1);
        mvc.perform(nominate(id, nomination("wrong-hash", draft, valid, "COMPLETED_CASE").replace("a".repeat(64), "b".repeat(64)),
                "42")).andExpect(status().isConflict());
        mvc.perform(nominate(id, nomination("injection", draft, valid, "COMPLETED_CASE")
                .replace("\"requestId\"", "\"imageUrl\":\"fake\",\"requestId\""), "42")).andExpect(status().isBadRequest());
        verify(listings, times(1)).checkMarketingCandidate(any(), any());
        doThrow(new RagException(RagErrorCode.SOURCE_VERSION_CONFLICT)).when(listings).checkMarketingCandidate(any(), any());
        mvc.perform(nominate(id, nomination("source-lost", draft, valid, "COMPLETED_CASE"), "42")).andExpect(status().isConflict());
        assertEquals(0, count("marketing_trade_image_candidate"));
    }

    @Test
    void imagePublicationChangeDuringAuthorityCheckCannotWriteCandidate() throws Exception {
        var draft = saved(post(body("image-race", null, 0, "SHOWCASE", "listing-v5"), "42", OPS));
        String id = draft.path("draftId").asText();
        String uuid = image(42, null, 10L, 1);
        doAnswer(call -> {
            jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=2,image_hash=? WHERE image_uuid=?",
                    "b".repeat(64), uuid);
            var exact = ((RagContextAuthorizedMarketingCandidateCheckRequest) call.getArgument(0)).input();
            return new ListingMarketingCandidatePage.Item(exact.listingRef(), "ON_SALE", exact.marketingUse(),
                    exact.expectedListingVersion(), Instant.EPOCH.toString(), exact.expectedBasisRef());
        }).when(listings).checkMarketingCandidate(any(), any());
        mvc.perform(nominate(id, nomination("image-race-submit", draft, uuid, "SHOWCASE"), "42")).andExpect(status().isConflict());
        assertEquals(0, count("marketing_trade_image_candidate"));
    }

    @Test
    void simultaneousImageNominationWritesOneExactPrivateReceipt() throws Exception {
        var draft = saved(post(body("parallel-image", null, 0, "SHOWCASE", "listing-v5"), "42", OPS));
        String id = draft.path("draftId").asText();
        String uuid = image(42, null, 10L, 1);
        String input = nomination("same-image-request", draft, uuid, "SHOWCASE");
        var pool = Executors.newFixedThreadPool(2);
        var ready = new CyclicBarrier(2);
        try {
            Callable<JsonNode> act = () -> {
                ready.await(5, TimeUnit.SECONDS);
                return saved(nominate(id, input, "42"));
            };
            var a = pool.submit(act);
            var b = pool.submit(act);
            assertEquals(a.get(12, TimeUnit.SECONDS), b.get(12, TimeUnit.SECONDS));
            assertEquals(1, count("marketing_trade_image_candidate"));
        } finally {
            pool.shutdownNow();
        }
    }

    private String admitWorkerImage(long listingId) throws Exception {
        return admitWorkerImage(listingId, "a".repeat(64));
    }

    private String admitWorkerImage(long listingId, String imageHash) throws Exception {
        return admitWorkerImage(listingId, imageHash, "42");
    }

    private String admitWorkerImage(long listingId, String imageHash, String actor) throws Exception {
        String base = "/marketing/draft-images";
        String batch = saved(signed(HttpMethod.POST, base + "/batches",
                json.createObjectNode().put("listingId", listingId).toString(), actor, OPS)).path("batchId").asText();
        String uuid = UUID.randomUUID().toString();
        var fact = new MediaImageFact(UUID.randomUUID().toString(), uuid, 1, imageHash);
        var evidence = new MediaImageEvidence(batch, actor, listingId, Instant.now().toEpochMilli(), fact, "test-worker", null)
                .sign(mediaAuthority.getPrivate());
        var changed = new MediaImageEvidence(batch, actor, listingId + 1, evidence.admittedAtMillis(), fact,
                "test-worker", evidence.signature());
        var rejected = assertThrows(jakarta.servlet.ServletException.class,
                () -> mvc.perform(signed(HttpMethod.POST, base + "/evidence", json.writeValueAsString(changed), actor, OPS)));
        assertEquals(AuthzErrorCode.PERMISSION_DENIED, assertInstanceOf(AuthzException.class, rejected.getCause()).code());
        assertEquals(uuid, saved(signed(HttpMethod.POST, base + "/evidence", json.writeValueAsString(evidence), actor, OPS))
                .path("imageUuid").asText());
        var ref = json.createObjectNode().put("imageUuid", uuid).put("version", 1).put("contentHash", imageHash);
        var publication = json.createObjectNode().put("version", 1).put("contentHash", imageHash);
        assertEquals(ref, saved(signed(HttpMethod.POST, base + "/library/" + uuid + "/publish",
                publication.toString(), actor, OPS)));
        return uuid;
    }

    @Test
    void privatePreviewUsesExactObjectAndReencodesWithVisibleLabelOnlyForOwner() throws Exception {
        var draft = saved(post(body("preview-good", null, 0, "SHOWCASE", "listing-v5"), "42", OPS));
        String id = draft.path("draftId").asText();
        String image = admitWorkerImage(10, previewFixture.hash());
        var receipt = saved(nominate(id, nomination("preview-image", draft, image, "SHOWCASE")
                .replace("a".repeat(64), previewFixture.hash()), "42"));
        String batch = jdbc.queryForObject("SELECT batch_id FROM marketing_draft_image_success WHERE image_uuid=?", String.class, image);
        objectSource = key -> {
            assertEquals("10/" + batch + "/" + image + "/v1.png", key);
            return previewFixture.original();
        };
        String path = previewPath(id, receipt);
        mvc.perform(signed(HttpMethod.GET, path, "", "43", OPS)).andExpect(status().isForbidden());
        assertEquals(0, sourceReads.get());

        var response = mvc.perform(signed(HttpMethod.GET, path, "", "42", OPS)).andExpect(status().isOk())
                .andExpect(content().contentType("image/png"))
                .andExpect(header().string("Cache-Control", "no-store, private"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().doesNotExist("Location")).andReturn().getResponse();
        byte[] rendered = response.getContentAsByteArray();
        assertFalse(java.util.Arrays.equals(previewFixture.original(), rendered));
        var png = javax.imageio.ImageIO.read(new ByteArrayInputStream(rendered));
        assertEquals(640, png.getWidth());
        assertEquals(400, png.getHeight());
        assertEquals(1, sourceReads.get());
        assertEquals(0, count("marketing_trade_draft_review"));
        verify(listings, times(4)).checkMarketingCandidate(any(), any());
    }

    @Test
    void previewRejectsHashMismatchStorageOutageAndEditionChangeWhileFetching() throws Exception {
        var draft = saved(post(body("preview-race", null, 0, "SHOWCASE", "listing-v5"), "42", OPS));
        String id = draft.path("draftId").asText();
        String malformed = image(42, null, 10L, 1);
        var broken = saved(nominate(id, nomination("preview-wrong-hash", draft, malformed, "SHOWCASE"), "42"));
        mvc.perform(signed(HttpMethod.GET, previewPath(id, broken), "", "42", OPS))
                .andExpect(status().isServiceUnavailable());

        String image = admitWorkerImage(10, previewFixture.hash());
        var receipt = saved(nominate(id, nomination("preview-other", draft, image, "SHOWCASE")
                .replace("a".repeat(64), previewFixture.hash()), "42"));
        String path = previewPath(id, receipt);
        objectSource = key -> { throw new IOException("synthetic storage unavailable"); };
        mvc.perform(signed(HttpMethod.GET, path, "", "42", OPS)).andExpect(status().isServiceUnavailable());
        objectSource = key -> {
            jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=2,image_hash=? WHERE image_uuid=?",
                    "b".repeat(64), image);
            return previewFixture.original();
        };
        mvc.perform(signed(HttpMethod.GET, path, "", "42", OPS)).andExpect(status().isConflict());
        assertEquals(3, sourceReads.get());

        saved(post(body("preview-new-case", id, 1, "COMPLETED_CASE", "listing-v6"), "42", OPS));
        mvc.perform(signed(HttpMethod.GET, path, "", "42", OPS)).andExpect(status().isConflict());
        assertEquals(3, sourceReads.get());
    }

    @Test
    void freezesTheExactLabelledPreviewWithTextAndReturnsPrivateHistoricalBytes() throws Exception {
        var draft = saved(post(body("packet-draft", null, 0, "SHOWCASE", "listing-v5"), "42", OPS));
        String id = draft.path("draftId").asText();
        var image = candidateWithValidPng(draft, "packet-image");
        var shown = mvc.perform(signed(HttpMethod.GET, previewPath(id, image), "", "42", OPS))
                .andExpect(status().isOk()).andReturn().getResponse();
        String hash = shown.getHeader("X-Marketing-Preview-SHA256");
        assertEquals(AuthzCanonicalHash.bodyHash(shown.getContentAsByteArray()), hash);
        String input = packetBody("freeze", image, hash);
        mvc.perform(packet(id, packetBody("wrong-preview", image, "b".repeat(64)), "42")).andExpect(status().isConflict());
        assertEquals(0, count("marketing_trade_image_review_packet"));
        mvc.perform(packet(id, input, "43")).andExpect(status().isForbidden());
        var frozen = saved(packet(id, input, "42"));
        assertEquals("PENDING_DEIDENTIFICATION_REVIEW", frozen.path("status").asText());
        assertFalse(frozen.path("publishable").asBoolean(true));
        assertEquals(draft.path("contentDigest"), frozen.path("contentDigest"));
        assertEquals(image.path("imageHash"), frozen.path("imageHash"));
        assertEquals(hash, frozen.path("previewSha256").asText());
        assertFalse(frozen.has("approvalId"));
        assertEquals(0, count("marketing_trade_draft_review"));
        assertEquals(0, count("marketing_trade_draft_decision"));

        String path = PATH + "/" + id + "/image-review-packets/" + frozen.path("packetId").asText();
        mvc.perform(signed(HttpMethod.GET, path + "/preview", "", "43", OPS)).andExpect(status().isForbidden());
        var changed = saved(post(body("packet-case", id, 1, "COMPLETED_CASE", "listing-v6"), "42", OPS));
        assertEquals("DRAFT", changed.path("status").asText());
        objectSource = key -> { throw new IOException("there must be no fetch for receipts or archived bytes"); };
        assertEquals(frozen, saved(packet(id, input, "42")));
        assertEquals(frozen, saved(signed(HttpMethod.GET, path, "", "42", OPS)));
        mvc.perform(packet(id, packetBody("different-key-stale", image, hash), "42")).andExpect(status().isConflict());
        mvc.perform(signed(HttpMethod.GET, path + "/preview", "", "42", OPS)).andExpect(status().isOk())
                .andExpect(header().string("X-Marketing-Preview-SHA256", hash)).andExpect(content().bytes(shown.getContentAsByteArray()));
        assertEquals(1, count("marketing_trade_image_review_packet"));
        jdbc.update("UPDATE marketing_trade_image_review_packet SET preview_png=? WHERE packet_id=?",
                new byte[1_100_000], frozen.path("packetId").asText());
        mvc.perform(signed(HttpMethod.GET, path + "/preview", "", "42", OPS)).andExpect(status().isServiceUnavailable());
    }

    @Test
    void packetRejectsTwoCandidatesEvenWhenTwoFieldsCollapseToOne() throws Exception {
        var draft = saved(post(body("packet-two-choices", null, 0, "COMPLETED_CASE", "listing-v6"), "42", OPS));
        String id = draft.path("draftId").asText();
        var first = candidateWithValidPng(draft, "packet-choice-one");
        var other = candidateWithValidPng(draft, "packet-choice-two");
        assertNotEquals(first.path("imageUuid"), other.path("imageUuid"));
        var shown = mvc.perform(signed(HttpMethod.GET, previewPath(id, first), "", "42", OPS))
                .andExpect(status().isOk()).andReturn().getResponse();
        String clean = packetBody("packet-choice-only", first, shown.getHeader("X-Marketing-Preview-SHA256"));
        // 正常两图组合不受理，重复图字段也不能在 JSON 解析时悄悄收敛至一张。
        var two = ((com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(clean)).deepCopy();
        two.putArray("candidateIds").add(first.path("candidateId").asText()).add(other.path("candidateId").asText());
        mvc.perform(packet(id, two.toString(), "42")).andExpect(status().isBadRequest());
        String repeated = clean.replace("\"candidateId\":", "\"candidateId\":\"" + other.path("candidateId").asText()
                + "\",\"candidateId\":");
        assertNotEquals(clean, repeated);
        mvc.perform(packet(id, repeated, "42")).andExpect(status().isBadRequest());
        assertEquals(0, count("marketing_trade_image_review_packet"));
        assertEquals(first.path("candidateId"), saved(packet(id, clean, "42")).path("candidateId"));
        assertEquals(1, count("marketing_trade_image_review_packet"));
    }

    @Test
    void proposedCaseImageGroupBindsOrderedLabeledPreviewsAndDoesNotCreateAnApproval() throws Exception {
        caseAccounts("42");
        var draft = saved(caseSigned(HttpMethod.POST, PATH,
                body("ordered-case", null, 0, "COMPLETED_CASE", "listing-v6"), "42", OPS, DEPARTMENT));
        String id = draft.path("draftId").asText();
        var first = candidateWithValidPng(draft, "ordered-one");
        // 两个预览必须真有不同的像素，才能证明调换预览字节会失败。
        var alternate = javax.imageio.ImageIO.read(new ByteArrayInputStream(previewFixture.original()));
        alternate.setRGB(30, 30, 0x00ff0000);
        byte[] alternateBytes;
        try (var output = new java.io.ByteArrayOutputStream()) {
            javax.imageio.ImageIO.write(alternate, "png", output);
            alternateBytes = output.toByteArray();
        }
        String alternateHash = AuthzCanonicalHash.bodyHash(alternateBytes);
        String alternateUuid = admitWorkerImage(10, alternateHash);
        var second = saved(nominate(id, nomination("ordered-two", draft, alternateUuid, "COMPLETED_CASE")
                .replace("a".repeat(64), alternateHash), "42"));
        objectSource = key -> key.endsWith("/" + alternateUuid + "/v1.png") ? alternateBytes : previewFixture.original();

        var shownFirst = groupPreview(id, first);
        var shownSecond = groupPreview(id, second);
        var scope = shownFirst.scope();
        var a = shownFirst.image();
        var b = shownSecond.image();
        assertNotEquals(a.previewSha256(), b.previewSha256());
        assertNotEquals(a.imageHash(), a.previewSha256());
        assertNotEquals(b.imageHash(), b.previewSha256());
        var trusted = Map.of(a.candidateId(), shownFirst, b.candidateId(), shownSecond);
        assertEquals(scope, shownSecond.scope());
        var proposed = CaseImageGroupContract.prepare(scope, scope, List.of(a, b), trusted);
        String digest = CaseImageGroupContract.digest(proposed);
        assertEquals(digest, CaseImageGroupContract.digest(CaseImageGroupContract.prepare(
                scope, scope, List.of(a, b), trusted)));
        assertNotEquals(digest, CaseImageGroupContract.digest(CaseImageGroupContract.prepare(
                scope, scope, List.of(b, a), trusted)));

        var versions = List.of(
                new CaseImageGroupContract.Image(b.candidateId(), b.imageUuid(), b.imageVersion() + 1,
                        b.imageHash(), b.previewSha256()),
                new CaseImageGroupContract.Image(b.candidateId(), b.imageUuid(), b.imageVersion(),
                        b.imageHash(), a.previewSha256()),
                new CaseImageGroupContract.Image(b.candidateId(), a.imageUuid(), b.imageVersion(),
                        b.imageHash(), b.previewSha256()));
        for (var invalid : versions) {
            assertThrows(IllegalArgumentException.class, () ->
                    CaseImageGroupContract.prepare(scope, scope, List.of(a, invalid), trusted));
        }
        assertThrows(IllegalArgumentException.class, () ->
                CaseImageGroupContract.prepare(scope, scope, List.of(a, a), trusted));
        assertThrows(IllegalArgumentException.class, () ->
                CaseImageGroupContract.prepare(scope, scope, List.of(a, b), Map.of(a.candidateId(), shownFirst)));
        var mixedBasis = new CaseImageGroupContract.Scope(scope.owner(), scope.draftId(), scope.revision(),
                scope.contentDigest(), "listing-other", scope.basisRef());
        var wrongOwner = new CaseImageGroupContract.Scope(43, scope.draftId(), scope.revision(),
                scope.contentDigest(), scope.listingVersion(), scope.basisRef());
        for (var wrongScope : List.of(mixedBasis, wrongOwner)) {
            assertThrows(IllegalArgumentException.class, () -> CaseImageGroupContract.prepare(scope, scope, List.of(a, b),
                    Map.of(a.candidateId(), shownFirst, b.candidateId(),
                            new CaseImageGroupContract.VerifiedImage(wrongScope, b, shownSecond.labeledPng()))));
        }
        mvc.perform(signed(HttpMethod.GET, previewPath(id, second), "", "43", OPS)).andExpect(status().isForbidden());
        var otherDraft = saved(post(body("ordered-other-same-owner", null, 0, "COMPLETED_CASE", "listing-v6"), "42", OPS));
        mvc.perform(signed(HttpMethod.GET, previewPath(otherDraft.path("draftId").asText(), second), "", "42", OPS))
                .andExpect(status().isForbidden());

        // 模拟只读历史证据回读。服务未写入任何双图组，序列化与预览字节都只是测试夹具。
        var bytes = json.writeValueAsBytes(proposed);
        assertEquals(proposed, CaseImageGroupContract.readEvidence(bytes, digest,
                List.of(shownFirst.labeledPng(), shownSecond.labeledPng()), json));
        assertThrows(IllegalArgumentException.class, () -> CaseImageGroupContract.readEvidence(bytes, digest,
                List.of(shownSecond.labeledPng(), shownFirst.labeledPng()), json));

        var selected = List.of(groupSelection(a), groupSelection(b));
        var input = new TradeMarketingImageCandidateService.GroupRequest("group-exact", 1, scope.contentDigest(), selected);
        var reordered = new TradeMarketingImageCandidateService.GroupRequest("group-exact", 1,
                scope.contentDigest(), List.of(selected.get(1), selected.get(0)));
        for (var invalid : List.of(List.of(selected.get(0)), List.of(selected.get(0), selected.get(0)))) {
            assertEquals(AuthzErrorCode.INVALID_ARGUMENT, assertThrows(AuthzException.class, () -> freezeGroup(id,
                    new TradeMarketingImageCandidateService.GroupRequest("group-invalid-selection", 1,
                            scope.contentDigest(), invalid))).code());
        }
        var wrongPreview = new TradeMarketingImageCandidateService.GroupRequest("group-wrong-preview", 1,
                scope.contentDigest(), List.of(selected.get(0), groupSelection(versions.get(1))));
        assertEquals(AuthzErrorCode.CONTEXT_CONFLICT, assertThrows(AuthzException.class,
                () -> freezeGroup(id, wrongPreview)).code());
        var normalSource = objectSource;
        objectSource = key -> {
            if (key.endsWith("/" + alternateUuid + "/v1.png")) throw new IOException("second synthetic image unavailable");
            return normalSource.read(key);
        };
        assertEquals(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE, assertThrows(AuthzException.class,
                () -> freezeGroup(id, input)).code());
        assertEquals(0, count("marketing_trade_image_group_evidence"));

        objectSource = key -> {
            if (key.endsWith("/" + alternateUuid + "/v1.png")) {
                jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=2 WHERE image_uuid=?",
                        a.imageUuid());
            }
            return normalSource.read(key);
        };
        assertEquals(AuthzErrorCode.CONTEXT_CONFLICT, assertThrows(AuthzException.class,
                () -> freezeGroup(id, input)).code());
        assertEquals(0, count("marketing_trade_image_group_evidence"));
        jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=1 WHERE image_uuid=?", a.imageUuid());

        // 两个相同请求都进入实际渲染再同时释放，只能写入一份证据。
        var bothRendering = new CountDownLatch(2);
        var releaseRendering = new CountDownLatch(1);
        objectSource = key -> {
            if (!key.endsWith("/" + alternateUuid + "/v1.png")) {
                bothRendering.countDown();
                try {
                    if (!releaseRendering.await(5, TimeUnit.SECONDS)) throw new IOException("render wait expired");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException(interrupted);
                }
            }
            return normalSource.read(key);
        };
        TradeMarketingImageCandidateService.GroupReceipt frozen;
        var pool = Executors.newFixedThreadPool(2);
        try {
            var one = pool.submit(() -> freezeGroup(id, input));
            var two = pool.submit(() -> freezeGroup(id, input));
            assertTrue(bothRendering.await(5, TimeUnit.SECONDS));
            releaseRendering.countDown();
            frozen = one.get(10, TimeUnit.SECONDS);
            assertEquals(frozen, two.get(10, TimeUnit.SECONDS));
        } finally {
            releaseRendering.countDown();
            pool.shutdownNow();
            objectSource = normalSource;
        }
        String group = frozen.groupId();
        assertEquals(digest, frozen.groupHash());
        assertEquals(selected, frozen.images());
        assertEquals("FROZEN_BEFORE_REVIEW", frozen.status());
        assertFalse(frozen.publishable());
        assertEquals(1, count("marketing_trade_image_group_evidence"));
        assertEquals(AuthzErrorCode.CONTEXT_CONFLICT, assertThrows(AuthzException.class,
                () -> freezeGroup(id, reordered)).code());
        assertEquals(AuthzErrorCode.CONTEXT_CONFLICT, assertThrows(AuthzException.class, () -> freezeGroup(id,
                new TradeMarketingImageCandidateService.GroupRequest("group-same-contents-new-key", 1,
                        scope.contentDigest(), selected))).code());
        var reverse = freezeGroup(id, new TradeMarketingImageCandidateService.GroupRequest("group-distinct-order", 1,
                scope.contentDigest(), reordered.images()));
        assertNotEquals(group, reverse.groupId());
        assertNotEquals(digest, reverse.groupHash());
        assertEquals(2, count("marketing_trade_image_group_evidence"));
        assertEquals(AuthzErrorCode.PERMISSION_DENIED, assertThrows(AuthzException.class,
                () -> readGroup(id, group, "43", OPS)).code());
        assertEquals(AuthzErrorCode.PERMISSION_DENIED, assertThrows(AuthzException.class, () -> readGroup(
                otherDraft.path("draftId").asText(), group, "42", OPS)).code());
        assertEquals(AuthzErrorCode.PERMISSION_DENIED, assertThrows(AuthzException.class,
                () -> readGroup(id, group, "42", List.of("listing.read"))).code());

        var updated = saved(post(body("ordered-new-revision", id, 1, "COMPLETED_CASE", "listing-v6"), "42", OPS));
        assertEquals(2, updated.path("revision").asInt());
        mvc.perform(signed(HttpMethod.GET, previewPath(id, first), "", "42", OPS)).andExpect(status().isConflict());
        mvc.perform(signed(HttpMethod.GET, previewPath(id, second), "", "42", OPS)).andExpect(status().isConflict());
        var newScope = new CaseImageGroupContract.Scope(scope.owner(), id, 2, updated.path("contentDigest").asText(),
                scope.listingVersion(), scope.basisRef());
        assertThrows(IllegalArgumentException.class, () ->
                CaseImageGroupContract.prepare(newScope, scope, List.of(a, b), trusted));
        assertEquals(proposed, CaseImageGroupContract.readEvidence(bytes, digest,
                List.of(shownFirst.labeledPng(), shownSecond.labeledPng()), json));

        objectSource = key -> { throw new IOException("no rerender for historical evidence"); };
        assertEquals(frozen, readGroup(id, group, "42", OPS));
        assertEquals(frozen, freezeGroup(id, input));
        assertEquals(AuthzErrorCode.CONTEXT_CONFLICT, assertThrows(AuthzException.class, () -> freezeGroup(id,
                new TradeMarketingImageCandidateService.GroupRequest("group-old-as-new", 1,
                        scope.contentDigest(), selected))).code());
        try (var signed = groupScope(HttpMethod.GET, "", "42", OPS)) {
            var refreshedService = new TradeMarketingImageCandidateService(new JdbcTemplate(database), tradeService,
                    new DataSourceTransactionManager(database), null);
            TradeMarketingImageCandidateService.GroupReceipt reread =
                    ReflectionTestUtils.invokeMethod(refreshedService, "readImageGroup", id, group);
            assertEquals(frozen, reread);
            TradeMarketingImageCandidateService.Preview readA =
                    ReflectionTestUtils.invokeMethod(refreshedService, "readImageGroupPreview", id, group, 1);
            TradeMarketingImageCandidateService.Preview readB =
                    ReflectionTestUtils.invokeMethod(refreshedService, "readImageGroupPreview", id, group, 2);
            assertArrayEquals(shownFirst.labeledPng(), readA.png());
            assertArrayEquals(shownSecond.labeledPng(), readB.png());
        }
        jdbc.update("UPDATE marketing_trade_image_group_evidence SET preview_b_png=? WHERE group_id=?",
                shownFirst.labeledPng(), group);
        assertEquals(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE, assertThrows(AuthzException.class,
                () -> readGroup(id, group, "42", OPS)).code());
        jdbc.update("UPDATE marketing_trade_image_group_evidence SET preview_b_png=? WHERE group_id=?",
                shownSecond.labeledPng(), group);
        assertEquals(frozen, readGroup(id, group, "42", OPS));
        assertEquals(2, count("marketing_trade_image_group_evidence"));

        assertEquals(0, count("marketing_trade_image_review_packet"));
        assertEquals(0, count("marketing_trade_image_finding"));
        assertEquals(0, count("marketing_trade_image_internal_confirmation"));
        assertEquals(0, count("marketing_case_body_right"));
        assertEquals(0, count("marketing_publication_right"));
        assertEquals(0, count("marketing_case_final_approval"));
        assertEquals(0, count("marketing_publication_delivery_attempt"));
    }

    @Test
    void signedGroupEvidenceRequiresExactWireAndDoesNotReuseSingleImageRoute() throws Exception {
        // 原稿按真实组织签名建立；后续回执查询不回填未记载的原组织。
        var draft = saved(caseSigned(HttpMethod.POST, PATH,
                body("group-http-contract", null, 0, "COMPLETED_CASE", "listing-v6"), "42", OPS, DEPARTMENT));
        String id = draft.path("draftId").asText();
        String path = PATH + "/" + id + "/image-group-evidence";
        var first = candidateWithValidPng(draft, "group-http-first");
        var second = candidateWithValidPng(draft, "group-http-second");
        var firstPreview = groupPreview(id, first);
        var secondPreview = groupPreview(id, second);
        var selected = List.of(groupSelection(firstPreview.image()), groupSelection(secondPreview.image()));
        var input = new TradeMarketingImageCandidateService.GroupRequest("group-http-confirmed", 1,
                draft.path("contentDigest").asText(), selected);
        String raw = json.writeValueAsString(input);
        String duplicate = raw.replace("\"candidateId\":", "\"candidateId\":\"" + selected.get(1).candidateId()
                + "\",\"candidateId\":");
        assertNotEquals(raw, duplicate);
        for (String malformed : List.of(duplicate, raw + " {}", raw.replace("\"imageVersion\":1",
                "\"imageVersion\":\"1\""), raw.replace("\"revision\":1", "\"revision\":1.0"),
                ("{\"publishable\":true," + raw.substring(1)))) {
            mvc.perform(signed(HttpMethod.POST, path, malformed, "42", OPS)).andExpect(status().isBadRequest());
        }
        mvc.perform(signed(HttpMethod.POST, path, raw, "43", OPS)).andExpect(status().isForbidden());
        mvc.perform(signed(HttpMethod.POST, path, raw, "42", List.of("listing.read")))
                .andExpect(status().isForbidden());
        mvc.perform(packet(id, raw, "42")).andExpect(status().isBadRequest());
        assertEquals(0, count("marketing_trade_image_group_evidence"));

        var frozen = mvc.perform(signed(HttpMethod.POST, path, raw, "42", OPS)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store, private")).andReturn().getResponse();
        var group = json.readTree(frozen.getContentAsString()).path("data");
        assertFalse(group.path("publishable").asBoolean(true));
        assertEquals("FROZEN_BEFORE_REVIEW", group.path("status").asText());
        String read = path + "/" + group.path("groupId").asText();
        var stored = mvc.perform(signed(HttpMethod.GET, read, "", "42", OPS)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store, private")).andReturn().getResponse();
        assertEquals(group, json.readTree(stored.getContentAsString()).path("data"));
        mvc.perform(signed(HttpMethod.GET, read + "/previews/2", "", "43", OPS)).andExpect(status().isForbidden());
        mvc.perform(signed(HttpMethod.GET, read + "/previews/2", "", "42", OPS)).andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.IMAGE_PNG))
                .andExpect(header().string("Cache-Control", "no-store, private"))
                .andExpect(header().string("X-Marketing-Preview-SHA256", selected.get(1).previewSha256()))
                .andExpect(content().bytes(secondPreview.labeledPng()));
        assertEquals(1, count("marketing_trade_image_group_evidence"));
        assertEquals(0, count("marketing_trade_image_review_packet"));

        String submission = read + "/review-submission";
        assertEquals("NOT_SUBMITTED", groupResponse(signed(HttpMethod.GET, submission, "", "42", OPS))
                .path("state").asText());
        assertEquals(0, count("marketing_trade_image_group_submission"));
        String tasks = PATH + "/" + id + "/image-group-review-tasks/current";
        assertEquals(0, groupResponse(signed(HttpMethod.GET, tasks, "", "42", REVIEW_OPS)).size());
        mvc.perform(signed(HttpMethod.GET, tasks, "", "42", OPS)).andExpect(status().isForbidden());
        var command = json.createObjectNode().put("requestId", "group-http-send")
                .put("revision", 1).put("contentDigest", group.path("contentDigest").asText())
                .put("groupHash", group.path("groupHash").asText()).put("confirmSubmit", true);
        String explicit = command.toString();
        var malformed = List.of(command.deepCopy().put("confirmSubmit", false).toString(),
                command.deepCopy().put("confirmSubmit", "true").toString(),
                command.deepCopy().put("confirmSubmit", 1).toString(),
                command.deepCopy().put("reviewerId", 42).toString(),
                explicit.replace("\"confirmSubmit\":", "\"confirmSubmit\":false,\"confirmSubmit\":"));
        for (var invalid : malformed) {
            mvc.perform(signed(HttpMethod.POST, submission, invalid, "42", OPS)).andExpect(status().isBadRequest());
        }
        mvc.perform(signed(HttpMethod.POST, submission, explicit, "43", REVIEW_OPS)).andExpect(status().isForbidden());
        mvc.perform(signed(HttpMethod.GET, submission, "", "43", REVIEW_OPS)).andExpect(status().isForbidden());
        mvc.perform(signed(HttpMethod.POST, submission, command.deepCopy().put("groupHash", "b".repeat(64)).toString(),
                "42", OPS)).andExpect(status().isConflict());
        jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=2 WHERE image_uuid=?",
                selected.get(1).imageUuid());
        mvc.perform(signed(HttpMethod.POST, submission, explicit, "42", OPS)).andExpect(status().isConflict());
        jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=1 WHERE image_uuid=?",
                selected.get(1).imageUuid());
        assertEquals(0, count("marketing_trade_image_group_submission"));

        var receipt = groupResponse(signed(HttpMethod.POST, submission, explicit, "42", OPS));
        assertEquals(group.path("groupId"), receipt.path("groupId"));
        assertEquals(group.path("groupHash"), receipt.path("groupHash"));
        assertEquals("SUBMITTED_AWAITING_REVIEW_ROUTING", receipt.path("status").asText());
        assertTrue(receipt.path("submissionId").asText().startsWith("mgs-"));
        assertFalse(receipt.path("publishable").asBoolean(true));
        assertEquals(receipt, groupResponse(signed(HttpMethod.POST, submission, explicit, "42", OPS)));
        var waiting = groupResponse(signed(HttpMethod.GET, submission, "", "42", OPS));
        assertEquals("AWAITING_REVIEW_ROUTING", waiting.path("state").asText());
        assertEquals(receipt, waiting.path("receipt"));
        clearInvocations(listings);
        var items = groupResponse(signed(HttpMethod.GET, tasks, "", "42", REVIEW_OPS));
        verifyNoInteractions(listings);
        assertEquals(1, items.size());
        assertEquals(receipt.path("submissionId"), items.get(0).path("submissionId"));
        assertEquals(group.path("groupHash"), items.get(0).path("groupHash"));
        assertFalse(items.get(0).has("previewSha256"));
        mvc.perform(signed(HttpMethod.GET, tasks, "", "43", REVIEW_OPS)).andExpect(status().isForbidden());

        var groupCut = TradeMarketingDraftRecoveryService.readHandoffDrafts(jdbc, 42, 10);
        assertEquals(1, groupCut.size());
        assertEquals(id, groupCut.get(0).draftId());
        assertEquals(new TradeMarketingDraftRecoveryService.HandoffReview("TRADE_IMAGE_GROUP",
                receipt.path("submissionId").asText(), 1, group.path("groupHash").asText()), groupCut.get(0).pending());

        String readiness = read + "/review-readiness";
        String exact = "submissionId=" + receipt.path("submissionId").asText()
                + "&groupHash=" + group.path("groupHash").asText();
        var ready = groupResponse(signed(HttpMethod.GET, readiness, "", "42", REVIEW_OPS, exact));
        verify(listings).checkMarketingCandidate(any(), any());
        assertEquals("READY_FOR_OWNER_INTERNAL_REVIEW", ready.path("state").asText());
        assertEquals(items.get(0), ready.path("task"));
        assertFalse(ready.path("publishable").asBoolean(true));
        assertEquals(json.valueToTree(selected.stream().map(TradeMarketingImageCandidateService.GroupImage::previewSha256)
                .toList()), ready.path("previewSha256"));
        mvc.perform(signed(HttpMethod.GET, readiness, "", "42", OPS, exact)).andExpect(status().isForbidden());
        mvc.perform(signed(HttpMethod.GET, readiness, "", "43", REVIEW_OPS, exact)).andExpect(status().isForbidden());
        mvc.perform(signed(HttpMethod.GET, readiness, "", "42", REVIEW_OPS, exact + "&groupHash=" + "f".repeat(64)))
                .andExpect(status().isBadRequest());
        mvc.perform(signed(HttpMethod.GET, readiness, "", "42", REVIEW_OPS,
                exact.replace(group.path("groupHash").asText(), "a".repeat(64)))).andExpect(status().isConflict());

        jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=2 WHERE image_uuid=?",
                selected.get(1).imageUuid());
        assertEquals(0, groupResponse(signed(HttpMethod.GET, tasks, "", "42", REVIEW_OPS)).size());
        var staleGroupWork = TradeMarketingDraftRecoveryService.readHandoffDrafts(jdbc, 42, 10);
        assertEquals(1, staleGroupWork.size());
        assertEquals("SOURCE_RECHECK_REQUIRED", staleGroupWork.get(0).state());
        assertNull(staleGroupWork.get(0).pending());
        mvc.perform(signed(HttpMethod.GET, readiness, "", "42", REVIEW_OPS, exact)).andExpect(status().isConflict());
        jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=1 WHERE image_uuid=?",
                selected.get(1).imageUuid());
        assertEquals(1, count("marketing_trade_image_group_submission"));
        assertEquals(0, count("marketing_trade_image_internal_confirmation"));
        mvc.perform(signed(HttpMethod.POST, submission, command.deepCopy().put("requestId", "group-http-new-key").toString(),
                "42", OPS)).andExpect(status().isConflict());
        mvc.perform(packet(id, packetBody("single-after-dual-submission", first, selected.get(0).previewSha256()), "42"))
                .andExpect(status().isConflict());
        var text = json.createObjectNode().put("requestId", "text-after-dual-submission").put("revision", 1)
                .put("contentDigest", input.contentDigest());
        mvc.perform(signed(HttpMethod.POST, PATH + "/" + id + "/reviews", text.toString(), "42", OPS))
                .andExpect(status().isConflict());
        assertEquals(1, count("marketing_trade_image_group_submission"));
        assertEquals(0, count("marketing_trade_image_review_packet"));
        assertEquals(0, count("marketing_trade_draft_review"));

        String confirmation = read + "/internal-confirmation";
        assertEquals("NO_INTERNAL_CONFIRMATION", groupResponse(signed(HttpMethod.GET, confirmation, "", "42", REVIEW_OPS))
                .path("state").asText());
        var internal = json.createObjectNode().put("requestId", "confirm-full-group")
                .put("submissionId", receipt.path("submissionId").asText())
                .put("revision", 1).put("contentDigest", group.path("contentDigest").asText())
                .put("groupHash", group.path("groupHash").asText()).put("humanReviewedDeidentification", true);
        internal.set("previewSha256", ready.path("previewSha256"));
        String confirmedBody = internal.toString();
        mvc.perform(signed(HttpMethod.POST, confirmation, internal.deepCopy().put("humanReviewedDeidentification", "true").toString(),
                "42", REVIEW_OPS)).andExpect(status().isBadRequest());
        mvc.perform(signed(HttpMethod.POST, confirmation, internal.deepCopy().put("humanReviewedDeidentification", false).toString(),
                "42", REVIEW_OPS)).andExpect(status().isBadRequest());
        mvc.perform(signed(HttpMethod.POST, confirmation, confirmedBody.replace("\"groupHash\":",
                "\"groupHash\":\"" + "a".repeat(64) + "\",\"groupHash\":"), "42", REVIEW_OPS)).andExpect(status().isBadRequest());
        mvc.perform(signed(HttpMethod.POST, confirmation, confirmedBody, "42", OPS)).andExpect(status().isForbidden());
        mvc.perform(signed(HttpMethod.POST, confirmation, confirmedBody, "43", REVIEW_OPS)).andExpect(status().isForbidden());
        var tampered = internal.deepCopy();
        ((com.fasterxml.jackson.databind.node.ArrayNode) tampered.path("previewSha256"))
                .set(0, com.fasterxml.jackson.databind.node.TextNode.valueOf("f".repeat(64)));
        mvc.perform(signed(HttpMethod.POST, confirmation, tampered.toString(), "42", REVIEW_OPS)).andExpect(status().isConflict());
        jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=2 WHERE image_uuid=?", selected.get(1).imageUuid());
        mvc.perform(signed(HttpMethod.POST, confirmation, confirmedBody, "42", REVIEW_OPS)).andExpect(status().isConflict());
        jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=1 WHERE image_uuid=?", selected.get(1).imageUuid());
        assertEquals(0, count("marketing_trade_image_group_confirmation"));

        var internalReceipt = groupResponse(signed(HttpMethod.POST, confirmation, confirmedBody, "42", REVIEW_OPS));
        assertEquals("INTERNAL_DEIDENTIFICATION_CONFIRMED", internalReceipt.path("status").asText());
        assertTrue(TradeMarketingDraftRecoveryService.readHandoffDrafts(jdbc, 42, 10).isEmpty());
        assertFalse(internalReceipt.path("publishable").asBoolean(true));
        assertEquals(ready.path("previewSha256"), internalReceipt.path("previewSha256"));
        assertEquals(receipt.path("submissionId"), internalReceipt.path("submissionId"));
        assertEquals(internalReceipt, groupResponse(signed(HttpMethod.POST, confirmation, confirmedBody, "42", REVIEW_OPS)));
        assertEquals(internalReceipt, groupResponse(signed(HttpMethod.GET, confirmation, "", "42", REVIEW_OPS)).path("receipt"));
        mvc.perform(signed(HttpMethod.GET, confirmation, "", "42", OPS)).andExpect(status().isForbidden());
        mvc.perform(signed(HttpMethod.POST, confirmation, internal.deepCopy().put("requestId", "second-internal-decision").toString(),
                "42", REVIEW_OPS)).andExpect(status().isConflict());
        assertEquals(0, groupResponse(signed(HttpMethod.GET, tasks, "", "42", REVIEW_OPS)).size());
        assertEquals(1, count("marketing_trade_image_group_confirmation"));
        assertEquals(0, count("marketing_trade_image_internal_confirmation"));
        assertEquals("INTERNAL_DEIDENTIFICATION_CONFIRMED",
                groupResponse(signed(HttpMethod.GET, submission, "", "42", OPS)).path("state").asText());

        var deniedReturn = internal.deepCopy().put("confirmReturn", true).put("reason", "FACE_OR_CONTACT");
        deniedReturn.remove("humanReviewedDeidentification");
        String oldFindings = read + "/findings";
        mvc.perform(signed(HttpMethod.POST, oldFindings, deniedReturn.toString(), "42", REVIEW_OPS)).andExpect(status().isConflict());
        mvc.perform(signed(HttpMethod.POST, oldFindings, deniedReturn.put("requestId", "return-after-confirm").toString(),
                "42", REVIEW_OPS)).andExpect(status().isConflict());

        // 模拟升级前只有既有确认回执；应用受管迁移两次，原决定号及请求键需保持唯一。
        if (!nativeGroupProbe) {
            jdbc.update("DELETE FROM marketing_trade_image_group_decision WHERE submission_id=?", receipt.path("submissionId").asText());
            Path pathToMigration = Path.of("sql/migrations/20261212_marketing_trade_image_group_decision.sql");
            if (!Files.isRegularFile(pathToMigration)) pathToMigration = Path.of("..").resolve(pathToMigration);
            var migrate = new ResourceDatabasePopulator(new FileSystemResource(pathToMigration));
            migrate.execute(database);
            migrate.execute(database);
        }
        assertEquals(internalReceipt.path("confirmationId").asText(), jdbc.queryForObject(
                "SELECT decision_id FROM marketing_trade_image_group_decision WHERE decision_kind='CONFIRM'", String.class));

        var useTarget = new TradeCaseGroupRightSubject.Target(id, 1, group.path("groupId").asText(),
                group.path("groupHash").asText(), receipt.path("submissionId").asText(), internalReceipt.path("confirmationId").asText());
        var sourceProbe = verifySignedGroupSource(read, useTarget, selected);
        var approvalProbe = verifyCaseGroupRights(useTarget, group.path("contentDigest").asText(), selected, sourceProbe.proofId());
        String independentPreview = approvalProbe.preview();


        var next = saved(post(body("group-sent-advance", id, 1, "COMPLETED_CASE", "listing-v6"), "42", OPS));
        var historicalQueue = PublicationHandoffCaseLedger.read(jdbc, 42, DEPARTMENT);
        assertEquals(1, historicalQueue.size());
        assertEquals(PublicationHandoffQueueLedger.State.QUEUE_OUTCOME_UNKNOWN, historicalQueue.get(0).state());
        assertEquals(1, historicalQueue.get(0).decisions().get(0).draftRevision());
        assertEquals(group.path("groupHash").asText(), historicalQueue.get(0).decisions().get(0).packageHash());

        clearInvocations(listings);
        mvc.perform(signed(HttpMethod.POST, read + "/source-proof", sourceProbe.command(), "42", OPS)).andExpect(status().isForbidden());
        verifyNoInteractions(listings);
        mvc.perform(caseSigned(HttpMethod.GET, independentPreview + "/images/2", "", "777", RIGHT_REVIEW, DEPARTMENT))
                .andExpect(status().isForbidden());
        mvc.perform(caseSigned(HttpMethod.POST, independentPreview + "/final-decision", approvalProbe.finalCommand(),
                "777", RIGHT_REVIEW, DEPARTMENT)).andExpect(status().isForbidden());
        assertEquals(1, count("marketing_trade_image_group_final_approval"));
        mvc.perform(caseSigned(HttpMethod.POST, GROUP_PREPARATION, approvalProbe.prepareCommand(), "42", GROUP_OWNER, DEPARTMENT))
                .andExpect(status().isForbidden());
        var history = groupResponse(signed(HttpMethod.GET, submission, "", "42", OPS));
        assertEquals("HISTORICAL_SUBMISSION", history.path("state").asText());
        assertFalse(history.path("currentRevision").asBoolean(true));
        assertEquals(receipt, history.path("receipt"));
        var oldConfirmation = groupResponse(signed(HttpMethod.GET, confirmation, "", "42", REVIEW_OPS));
        assertEquals("HISTORICAL_INTERNAL_CONFIRMATION", oldConfirmation.path("state").asText());
        assertEquals(internalReceipt, oldConfirmation.path("receipt"));
        assertEquals(internalReceipt, groupResponse(signed(HttpMethod.POST, confirmation, confirmedBody, "42", REVIEW_OPS)));
        assertEquals(0, groupResponse(signed(HttpMethod.GET, tasks, "", "42", REVIEW_OPS)).size());
        var newGroupHead = TradeMarketingDraftRecoveryService.readHandoffDrafts(jdbc, 42, 10);
        assertEquals(1, newGroupHead.size());
        assertEquals(2, newGroupHead.get(0).revision());
        assertEquals("UNSUBMITTED", newGroupHead.get(0).state());
        assertNull(newGroupHead.get(0).pending());
        mvc.perform(signed(HttpMethod.GET, readiness, "", "42", REVIEW_OPS, exact)).andExpect(status().isConflict());
        assertEquals(receipt, groupResponse(signed(HttpMethod.POST, submission, explicit, "42", OPS)));
        try (var signed = caseRightsScope("777", DEPARTMENT)) {
            assertThrows(CampaignDomainException.class, () -> groupRights.inspectCaseGroupParts(7, 1, useTarget));
            assertThrows(CampaignDomainException.class, () -> lockedGroupFinalEvidence(7, approvalProbe.exact()));
        }

        var nextFirst = groupSelection(groupPreview(id, candidateWithValidPng(next, "return-v2-a")).image());
        var nextSecond = groupSelection(groupPreview(id, candidateWithValidPng(next, "return-v2-b")).image());
        String selection = json.writeValueAsString(new TradeMarketingImageCandidateService.GroupRequest(
                "return-v2-group", 2, next.path("contentDigest").asText(), List.of(nextFirst, nextSecond)));
        var nextGroup = groupResponse(signed(HttpMethod.POST, path, selection, "42", OPS));
        String nextBase = path + "/" + nextGroup.path("groupId").asText();
        var nextSubmit = json.createObjectNode().put("requestId", "return-v2-submit").put("revision", 2)
                .put("contentDigest", next.path("contentDigest").asText()).put("groupHash", nextGroup.path("groupHash").asText())
                .put("confirmSubmit", true);
        var nextReceipt = groupResponse(signed(HttpMethod.POST, nextBase + "/review-submission", nextSubmit.toString(), "42", OPS));
        assertEquals(1, groupResponse(signed(HttpMethod.GET, tasks, "", "42", REVIEW_OPS)).size());
        String findings = nextBase + "/findings";
        var finding = json.createObjectNode().put("requestId", "finding-v2").put("revision", 2)
                .put("contentDigest", next.path("contentDigest").asText()).put("groupHash", nextGroup.path("groupHash").asText())
                .put("submissionId", nextReceipt.path("submissionId").asText()).put("confirmReturn", true)
                .put("reason", "COMBINED_IDENTIFICATION_RISK");
        finding.putArray("previewSha256").add(nextFirst.previewSha256()).add(nextSecond.previewSha256());
        String exactFinding = finding.toString();
        assertEquals("NO_INTERNAL_FINDING", groupResponse(signed(HttpMethod.GET, findings, "", "42", REVIEW_OPS))
                .path("state").asText());
        for (var malformedFinding : List.of(finding.deepCopy().put("confirmReturn", false),
                finding.deepCopy().put("reason", "UNRECOGNIZED"), finding.deepCopy().put("text", "不接收原件说明"))) {
            mvc.perform(signed(HttpMethod.POST, findings, malformedFinding.toString(), "42", REVIEW_OPS))
                    .andExpect(status().isBadRequest());
        }
        mvc.perform(signed(HttpMethod.POST, findings, exactFinding, "42", OPS)).andExpect(status().isForbidden());
        mvc.perform(signed(HttpMethod.POST, findings, exactFinding, "43", REVIEW_OPS)).andExpect(status().isForbidden());
        mvc.perform(signed(HttpMethod.POST, findings, finding.deepCopy().put("requestId", "confirm-full-group").toString(),
                "42", REVIEW_OPS)).andExpect(status().isConflict());
        jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=2 WHERE image_uuid=?", nextSecond.imageUuid());
        mvc.perform(signed(HttpMethod.POST, findings, exactFinding, "42", REVIEW_OPS)).andExpect(status().isConflict());
        jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=1 WHERE image_uuid=?", nextSecond.imageUuid());

        var returned = groupResponse(signed(HttpMethod.POST, findings, exactFinding, "42", REVIEW_OPS));
        assertEquals("INTERNAL_DEIDENTIFICATION_CHANGES_REQUESTED", returned.path("status").asText());
        assertEquals("COMBINED_IDENTIFICATION_RISK", returned.path("reason").asText());
        assertFalse(returned.path("publishable").asBoolean(true));
        assertEquals(returned, groupResponse(signed(HttpMethod.GET, findings, "", "42", REVIEW_OPS)).path("receipt"));
        assertEquals(returned, groupResponse(signed(HttpMethod.POST, findings, exactFinding, "42", REVIEW_OPS)));
        mvc.perform(signed(HttpMethod.POST, findings, finding.deepCopy().put("reason", "FACE_OR_CONTACT").toString(),
                "42", REVIEW_OPS)).andExpect(status().isConflict());
        var confirmReturned = finding.deepCopy().put("requestId", "approve-after-return").put("humanReviewedDeidentification", true);
        confirmReturned.remove(List.of("confirmReturn", "reason"));
        mvc.perform(signed(HttpMethod.POST, nextBase + "/internal-confirmation", confirmReturned.toString(),
                "42", REVIEW_OPS)).andExpect(status().isConflict());
        assertEquals(0, groupResponse(signed(HttpMethod.GET, tasks, "", "42", REVIEW_OPS)).size());
        assertEquals("INTERNAL_DEIDENTIFICATION_CHANGES_REQUESTED",
                groupResponse(signed(HttpMethod.GET, nextBase + "/review-submission", "", "42", OPS)).path("state").asText());
        var returnedGroupWork = TradeMarketingDraftRecoveryService.readHandoffDrafts(jdbc, 42, 10);
        assertEquals(1, returnedGroupWork.size());
        assertEquals("CHANGES_REQUESTED", returnedGroupWork.get(0).state());
        assertNull(returnedGroupWork.get(0).pending());
        assertEquals(2, count("marketing_trade_image_group_decision"));
        assertEquals(1, count("marketing_trade_image_group_confirmation"));
        assertEquals(0, count("marketing_trade_image_finding"));

        var corrected = saved(post(body("return-v2-corrected", id, 2, "COMPLETED_CASE", "listing-v6"), "42", OPS));
        assertEquals("HISTORICAL_INTERNAL_FINDING", groupResponse(signed(HttpMethod.GET, findings, "", "42", REVIEW_OPS))
                .path("state").asText());
        assertEquals(returned, groupResponse(signed(HttpMethod.POST, findings, exactFinding, "42", REVIEW_OPS)));
        mvc.perform(signed(HttpMethod.POST, findings, finding.deepCopy().put("requestId", "stale-new-finding").toString(),
                "42", REVIEW_OPS)).andExpect(status().isConflict());
        assertEquals(0, groupResponse(signed(HttpMethod.GET, tasks, "", "42", REVIEW_OPS)).size());

        var correctedFirst = groupSelection(groupPreview(id, candidateWithValidPng(corrected, "race-v3-a")).image());
        var correctedSecond = groupSelection(groupPreview(id, candidateWithValidPng(corrected, "race-v3-b")).image());
        String correctedSelection = json.writeValueAsString(new TradeMarketingImageCandidateService.GroupRequest(
                "race-v3-group", 3, corrected.path("contentDigest").asText(), List.of(correctedFirst, correctedSecond)));
        var correctedGroup = groupResponse(signed(HttpMethod.POST, path, correctedSelection, "42", OPS));
        String correctedBase = path + "/" + correctedGroup.path("groupId").asText();
        var correctedSend = nextSubmit.deepCopy().put("requestId", "race-v3-send").put("revision", 3)
                .put("contentDigest", corrected.path("contentDigest").asText())
                .put("groupHash", correctedGroup.path("groupHash").asText());
        var correctedReceipt = groupResponse(signed(HttpMethod.POST, correctedBase + "/review-submission",
                correctedSend.toString(), "42", OPS));
        String raceSubmission = correctedReceipt.path("submissionId").asText();
        var raceReturn = finding.deepCopy().put("requestId", "race-return").put("revision", 3).put("submissionId", raceSubmission)
                .put("contentDigest", corrected.path("contentDigest").asText()).put("groupHash", correctedGroup.path("groupHash").asText());
        raceReturn.putArray("previewSha256").add(correctedFirst.previewSha256()).add(correctedSecond.previewSha256());
        var raceConfirm = raceReturn.deepCopy().put("requestId", "race-confirm").put("humanReviewedDeidentification", true);
        raceConfirm.remove(List.of("confirmReturn", "reason"));
        // 不用休眠猜先后；两条真实签名请求同时竞争同一送审号。
        var barrier = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var returns = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return mvc.perform(signed(HttpMethod.POST, correctedBase + "/findings", raceReturn.toString(), "42", REVIEW_OPS))
                        .andReturn().getResponse().getStatus();
            });
            var confirms = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return mvc.perform(signed(HttpMethod.POST, correctedBase + "/internal-confirmation", raceConfirm.toString(), "42", REVIEW_OPS))
                        .andReturn().getResponse().getStatus();
            });
            assertEquals(Set.of(200, 409), Set.of(returns.get(10, TimeUnit.SECONDS), confirms.get(10, TimeUnit.SECONDS)));
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1L, jdbc.queryForObject("SELECT COUNT(*) FROM marketing_trade_image_group_decision WHERE submission_id=?",
                Long.class, raceSubmission));

        // 审核号、稿版、候选号都换了，甚至重新选序，原样退回的两份图文仍不能进入用权。
        var unchanged = saved(post(body("unchanged-v4", id, 3, "COMPLETED_CASE", "listing-v6"), "42", OPS));
        var sameOne = groupSelection(groupPreview(id, candidateWithValidPng(unchanged, "same-content-a")).image());
        var sameTwo = groupSelection(groupPreview(id, candidateWithValidPng(unchanged, "same-content-b")).image());
        assertEquals(nextFirst.imageHash(), sameTwo.imageHash());
        assertEquals(nextSecond.imageHash(), sameOne.imageHash());
        var repeatGroup = groupResponse(signed(HttpMethod.POST, path, json.writeValueAsString(
                new TradeMarketingImageCandidateService.GroupRequest("unchanged-v4-group", 4,
                    unchanged.path("contentDigest").asText(), List.of(sameTwo, sameOne))), "42", OPS));
        String repeatBase = path + "/" + repeatGroup.path("groupId").asText();
        String repeatHash = repeatGroup.path("groupHash").asText();
        var repeatSend = nextSubmit.deepCopy().put("requestId", "unchanged-v4-send").put("revision", 4)
                .put("contentDigest", unchanged.path("contentDigest").asText()).put("groupHash", repeatHash);
        var repeatSubmission = groupResponse(signed(HttpMethod.POST, repeatBase + "/review-submission",
                repeatSend.toString(), "42", OPS)).path("submissionId").asText();
        var repeatConfirm = raceConfirm.deepCopy().put("requestId", "unchanged-v4-confirm").put("revision", 4)
                .put("submissionId", repeatSubmission).put("contentDigest", unchanged.path("contentDigest").asText())
                .put("groupHash", repeatHash);
        repeatConfirm.putArray("previewSha256").add(sameTwo.previewSha256()).add(sameOne.previewSha256());
        var repeatDecision = groupResponse(signed(HttpMethod.POST, repeatBase + "/internal-confirmation",
                repeatConfirm.toString(), "42", REVIEW_OPS)).path("confirmationId").asText();
        var unchangedTarget = new TradeCaseGroupRightSubject.Target(id, 4, repeatGroup.path("groupId").asText(),
                repeatHash, repeatSubmission, repeatDecision);
        try (var signed = caseRightsScope("777", DEPARTMENT)) {
            assertThrows(CampaignDomainException.class, () -> groupRights.inspectCaseGroupParts(7, 1, unchangedTarget));
        }

        // 同一真实稿升级为单图后，同账号旧双图未知仍占用；其他账号、其他稿分别保留。
        var versionFive = saved(post(body("case-handoff-mode-v5", id, 4, "COMPLETED_CASE", "listing-v6"), "42", OPS));
        var singlePacket = freezeForFinding(versionFive, "case-handoff-mode-v5", "42");
        var primary = approveReplacementCase(singlePacket, "case-handoff-mode-primary", null);
        var independent = approveReplacementCase(singlePacket, "case-handoff-mode-other-account", null, 8, false);
        var unrelated = saved(post(body("case-handoff-other-content", null, 0, "COMPLETED_CASE", "listing-v6"), "42", OPS));
        var unrelatedCase = approveReplacementCase(freezeForFinding(unrelated, "case-handoff-other-content", "42"),
                "case-handoff-other-content", null);
        var merged = PublicationHandoffCaseLedger.read(jdbc, 42, DEPARTMENT);
        assertEquals(3, merged.size());
        var main = merged.stream().filter(row -> row.target().accountId() == 7 && row.target().contentId().equals(id))
                .findFirst().orElseThrow();
        assertEquals(historicalQueue.get(0), main);
        assertTrue(merged.stream().noneMatch(row -> row.decisions().stream()
                .anyMatch(d -> d.decisionId().equals(primary.send().path("decisionId").asText()))));
        for (var control : List.of(independent, unrelatedCase)) {
            var item = merged.stream().filter(row -> row.decisions().stream()
                    .anyMatch(d -> d.decisionId().equals(control.send().path("decisionId").asText())))
                    .findFirst().orElseThrow();
            assertEquals(PublicationHandoffQueueLedger.State.WAITING_RECHECK, item.state());
            assertEquals(PublicationHandoffCaseLedger.ImageMode.SINGLE, item.decisions().get(0).mode());
        }
        mvc.perform(caseSigned(HttpMethod.POST, CASE_MQ, primary.send().toString(), "42", GROUP_OWNER, DEPARTMENT))
                .andExpect(status().isConflict());
        assertEquals(1, count("marketing_publication_delivery_attempt"));
        if (nativeGroupProbe) System.out.println("HANDOFF_CASE_MODES_MYSQL_SHARED_TARGET_OK");

    }

    private GroupSourceProbe verifySignedGroupSource(String groupPath, TradeCaseGroupRightSubject.Target target,
                                           List<TradeMarketingImageCandidateService.GroupImage> images) throws Exception {
        String path = groupPath + "/source-proof";
        var payload = json.createObjectNode().put("requestId", "exact-group-source").put("revision", target.revision())
                .put("groupHash", target.groupHash()).put("submissionId", target.submissionId())
                .put("confirmationId", target.confirmationId()).put("confirmRefresh", true);
        String verified = payload.toString();
        clearInvocations(listings);
        for (var invalid : List.of(payload.deepCopy().put("confirmRefresh", false), payload.deepCopy().put("confirmRefresh", "true"),
                payload.deepCopy().put("sourceVerified", true))) {
            mvc.perform(signed(HttpMethod.POST, path, invalid.toString(), "42", OPS)).andExpect(status().isBadRequest());
        }
        mvc.perform(signed(HttpMethod.POST, path, verified, "43", REVIEW_OPS)).andExpect(status().isForbidden());
        mvc.perform(signed(HttpMethod.POST, path, verified, "777", RIGHT_REVIEW)).andExpect(status().isForbidden());
        var wrongGroup = payload.deepCopy().put("groupHash", "f".repeat(64));
        mvc.perform(signed(HttpMethod.POST, path, wrongGroup.toString(), "42", OPS)).andExpect(status().isForbidden());
        verifyNoInteractions(listings);

        var item = groupResponse(signed(HttpMethod.POST, path, verified, "42", OPS));
        verify(listings, times(1)).checkMarketingCandidate(any(), any());
        assertEquals(7, item.size());
        assertEquals(target.confirmationId(), item.path("confirmationId").asText());
        assertEquals("LISTING_TRANSFER_VERIFIED", item.path("status").asText());
        assertFalse(item.path("publishable").asBoolean(true));
        assertEquals(item, groupResponse(signed(HttpMethod.POST, path, verified, "42", OPS)));
        verify(listings, times(1)).checkMarketingCandidate(any(), any());
        assertEquals(1, count("marketing_trade_image_group_source_proof"));

        // Listing 拒绝与 RPC 返回前的图版变化都不能写来源回执。
        String retry = payload.deepCopy().put("requestId", "group-source-refresh-after-transfer").toString();
        doThrow(new RagException(RagErrorCode.SOURCE_VERSION_CONFLICT)).when(listings).checkMarketingCandidate(any(), any());
        mvc.perform(signed(HttpMethod.POST, path, retry, "42", OPS)).andExpect(status().isConflict());
        assertEquals(1, count("marketing_trade_image_group_source_proof"));
        doAnswer(call -> {
            var evidence = currentListingEvidence(call);
            jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=2 WHERE image_uuid=?", images.get(1).imageUuid());
            return evidence;
        }).when(listings).checkMarketingCandidate(any(), any());
        mvc.perform(signed(HttpMethod.POST, path, retry, "42", OPS)).andExpect(status().isForbidden());
        assertEquals(1, count("marketing_trade_image_group_source_proof"));
        jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=1 WHERE image_uuid=?", images.get(1).imageUuid());
        doAnswer(this::currentListingEvidence).when(listings).checkMarketingCandidate(any(), any());

        jdbc.update("UPDATE marketing_trade_image_group_source_proof SET checked_ms=1,expires_ms=2 WHERE proof_id=?",
                item.path("proofId").asText());
        clearInvocations(listings);
        mvc.perform(signed(HttpMethod.POST, path, verified, "42", OPS)).andExpect(status().isConflict());
        verifyNoInteractions(listings);
        var fresh = groupResponse(signed(HttpMethod.POST, path, retry, "42", OPS));
        assertNotEquals(item.path("proofId"), fresh.path("proofId"));
        assertEquals(2, count("marketing_trade_image_group_source_proof"));
        verify(listings, times(1)).checkMarketingCandidate(any(), any());
        return new GroupSourceProbe(retry, fresh.path("proofId").asText());
    }

    private record GroupSourceProbe(String command, String proofId) { }
    private record GroupApprovalProbe(DepartmentPublicationAuthority.LocalGroupFinalCheck exact, String preview,
                                      String finalCommand, String prepareCommand) { }
    private static final String GROUP_MQ = "/marketing/publication/channels/7/trade-cases/group-enqueue";
    private static final String GROUP_PREPARATION = "/marketing/publication/channels/7/trade-cases/group-preparation";
    private static final List<String> GROUP_OWNER = List.of("listing.read", "marketing.draft.write.own",
            CampaignAuthorizationService.PLAN_CONFIRM);

    private String verifyIndependentGroupPreview(TradeCaseGroupRightSubject.Target target,
                                                List<TradeMarketingImageCandidateService.GroupImage> images) throws Exception {
        String path = "/marketing/publication/channels/7/rights/trade-case-group/preview-handoffs";
        var ownerOps = List.of("listing.read", "marketing.draft.write.own", CampaignAuthorizationService.PLAN_CONFIRM);
        jdbc.update("""
                INSERT INTO marketing_department_channel_grant(account_id,actor_user_id,operation,binding_version,active,assigned_by)
                VALUES (7,780,'RIGHTS_REVIEW',1,1,1)
                """);
        var command = json.createObjectNode().put("expectedBindingVersion", 1).put("requestId", "group-share-review")
                .put("reviewerUserId", 777).put("confirmShareReviewedCombination", true);
        command.set("target", json.valueToTree(target));
        String exact = command.toString();
        mvc.perform(caseSigned(HttpMethod.POST, path, exact, "777", RIGHT_REVIEW, DEPARTMENT)).andExpect(status().isForbidden());
        mvc.perform(caseSigned(HttpMethod.POST, path, exact, "42", ownerOps, DEPARTMENT + 1)).andExpect(status().isForbidden());
        mvc.perform(caseSigned(HttpMethod.POST, path, command.deepCopy().put("reviewerUserId", 42).toString(),
                "42", ownerOps, DEPARTMENT)).andExpect(status().isForbidden());
        mvc.perform(caseSigned(HttpMethod.POST, path, command.deepCopy().put("reviewerUserId", 779).toString(),
                "42", ownerOps, DEPARTMENT)).andExpect(status().isForbidden());
        mvc.perform(caseSigned(HttpMethod.POST, path, command.deepCopy().put("confirmShareReviewedCombination", "true").toString(),
                "42", ownerOps, DEPARTMENT)).andExpect(status().isBadRequest());

        var receipt = groupResponse(caseSigned(HttpMethod.POST, path, exact, "42", ownerOps, DEPARTMENT));
        assertEquals("REVIEW_PREVIEW_SHARED", receipt.path("status").asText());
        assertFalse(receipt.path("publishable").asBoolean(true));
        assertEquals(receipt, groupResponse(caseSigned(HttpMethod.POST, path, exact, "42", ownerOps, DEPARTMENT)));
        mvc.perform(caseSigned(HttpMethod.POST, path, command.deepCopy().put("requestId", "try-second-reader")
                        .put("reviewerUserId", 780).toString(), "42", ownerOps, DEPARTMENT)).andExpect(status().isConflict());
        String result = path + "/" + receipt.path("handoffId").asText();
        for (String actor : List.of("42", "780", "779")) {
            mvc.perform(caseSigned(HttpMethod.GET, result, "", actor, RIGHT_REVIEW, DEPARTMENT)).andExpect(status().isForbidden());
            mvc.perform(caseSigned(HttpMethod.GET, result + "/images/1", "", actor, RIGHT_REVIEW, DEPARTMENT))
                    .andExpect(status().isForbidden());
        }
        mvc.perform(caseSigned(HttpMethod.GET, result, "", "777", RIGHT_REVIEW, DEPARTMENT + 1)).andExpect(status().isForbidden());
        mvc.perform(caseSigned(HttpMethod.GET, result, "", "777", OPS, DEPARTMENT)).andExpect(status().isForbidden());
        var shown = groupResponse(caseSigned(HttpMethod.GET, result, "", "777", RIGHT_REVIEW, DEPARTMENT));
        assertEquals(7, shown.size());
        assertEquals(target.groupHash(), shown.path("groupHash").asText());
        assertEquals("已成交案例·内部草稿", shown.path("title").asText());
        assertTrue(shown.path("body").asText().contains("已完成过户"));
        assertEquals(json.valueToTree(images.stream().map(TradeMarketingImageCandidateService.GroupImage::previewSha256).toList()),
                shown.path("orderedPreviewSha256"));
        assertFalse(shown.path("publishable").asBoolean(true));
        for (int p = 1; p <= 2; p++) {
            String sha = images.get(p - 1).previewSha256();
            var png = mvc.perform(caseSigned(HttpMethod.GET, result + "/images/" + p, "", "777", RIGHT_REVIEW, DEPARTMENT))
                    .andExpect(status().isOk()).andExpect(content().contentType(MediaType.IMAGE_PNG))
                    .andExpect(header().string("Cache-Control", "no-store, private"))
                    .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                    .andExpect(header().string("X-Marketing-Preview-SHA256", sha)).andReturn().getResponse().getContentAsByteArray();
            assertEquals(sha, AuthzCanonicalHash.bodyHash(png));
        }
        mvc.perform(caseSigned(HttpMethod.GET, result + "/images/3", "", "777", RIGHT_REVIEW, DEPARTMENT))
                .andExpect(status().isBadRequest());
        String ownPath = PATH + "/" + target.draftId() + "/image-group-evidence/" + target.groupId();
        mvc.perform(caseSigned(HttpMethod.GET, ownPath + "/previews/1", "", "777", RIGHT_REVIEW, DEPARTMENT))
                .andExpect(status().isForbidden());
        mvc.perform(caseSigned(HttpMethod.GET, PATH + "/" + target.draftId(), "", "777", RIGHT_REVIEW, DEPARTMENT))
                .andExpect(status().isForbidden());

        jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=2 WHERE image_uuid=?", images.get(1).imageUuid());
        mvc.perform(caseSigned(HttpMethod.GET, result + "/images/1", "", "777", RIGHT_REVIEW, DEPARTMENT))
                .andExpect(status().isForbidden());
        jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=1 WHERE image_uuid=?", images.get(1).imageUuid());
        jdbc.update("UPDATE marketing_department_channel_grant SET active=0 WHERE account_id=7 AND actor_user_id=777");
        mvc.perform(caseSigned(HttpMethod.GET, result, "", "777", RIGHT_REVIEW, DEPARTMENT)).andExpect(status().isForbidden());
        jdbc.update("UPDATE marketing_department_channel_grant SET active=1 WHERE account_id=7 AND actor_user_id=777");
        jdbc.update("UPDATE marketing_department_channel_grant SET active=0 WHERE account_id=7 AND actor_user_id=42 AND operation='PUBLISH'");
        mvc.perform(caseSigned(HttpMethod.GET, result, "", "777", RIGHT_REVIEW, DEPARTMENT)).andExpect(status().isForbidden());
        jdbc.update("UPDATE marketing_department_channel_grant SET active=1 WHERE account_id=7 AND actor_user_id=42 AND operation='PUBLISH'");
        String revoke = "{\"expectedBindingVersion\":1,\"confirmRevoke\":true}";
        mvc.perform(caseSigned(HttpMethod.POST, result + "/revoke", revoke, "777", RIGHT_REVIEW, DEPARTMENT))
                .andExpect(status().isForbidden());
        mvc.perform(caseSigned(HttpMethod.POST, result + "/revoke", revoke, "42", ownerOps, DEPARTMENT))
                .andExpect(status().isOk());
        mvc.perform(caseSigned(HttpMethod.GET, result, "", "777", RIGHT_REVIEW, DEPARTMENT)).andExpect(status().isForbidden());
        mvc.perform(caseSigned(HttpMethod.POST, path, exact, "42", ownerOps, DEPARTMENT)).andExpect(status().isConflict());
        var next = groupResponse(caseSigned(HttpMethod.POST, path, command.deepCopy().put("requestId", "new-review-share").toString(),
                "42", ownerOps, DEPARTMENT));
        assertEquals(2, count("marketing_trade_image_group_preview_handoff"));
        assertEquals(0, count("marketing_case_final_approval"));
        assertEquals(0, count("marketing_publication_delivery_attempt"));
        return path + "/" + next.path("handoffId").asText();
    }

    private void verifySignedGroupRightsWire(TradeCaseGroupRightSubject.Target target,
                                             DepartmentPublicationAuthority.GroupPartRequest body) throws Exception {
        final String path = "/marketing/publication/channels/7/rights/trade-case-group";
        String inspect = json.writeValueAsString(new DepartmentPublicationAuthority.GroupRightsInspection(1, target));
        String raw = json.writeValueAsString(body);
        mvc.perform(request(HttpMethod.POST, path + "/inspect").contentType(MediaType.APPLICATION_JSON).content(inspect))
                .andExpect(status().isUnauthorized());
        for (String invalid : List.of("null", raw + " {}", raw.replace("\"position\":0", "\"position\":\"0\""),
                raw.replace("\"position\":0", "\"position\":0.0"), raw.replace("\"position\":0,", ""),
                raw.replace("\"position\":0", "\"position\":null"),
                raw.replace("\"evidenceVerified\":true", "\"evidenceVerified\":\"true\""),
                raw.replace("\"evidenceVerified\":true", "\"evidenceVerified\":false"),
                raw.replace("\"evidenceRef\":\"fixture-verified-body\"", "\"evidenceRef\":123"),
                raw.replace("\"draftId\":", "\"draftId\":\"other\",\"draftId\":"),
                "{\"sourceDocument\":\"not-accepted\"," + raw.substring(1))) {
            mvc.perform(caseSigned(HttpMethod.POST, path + "/parts", invalid, "777", RIGHT_REVIEW, DEPARTMENT))
                    .andExpect(status().isBadRequest());
        }
        for (var actor : List.of("42", "778")) {
            mvc.perform(caseSigned(HttpMethod.POST, path + "/inspect", inspect, actor, RIGHT_REVIEW, DEPARTMENT))
                    .andExpect(status().isForbidden());
            mvc.perform(caseSigned(HttpMethod.POST, path + "/parts", raw, actor, RIGHT_REVIEW, DEPARTMENT))
                    .andExpect(status().isForbidden());
        }
        mvc.perform(caseSigned(HttpMethod.POST, path + "/inspect", inspect, "777", RIGHT_REVIEW, DEPARTMENT + 1))
                .andExpect(status().isForbidden());
        mvc.perform(caseSigned(HttpMethod.POST, path + "/inspect", inspect, "777", OPS, DEPARTMENT))
                .andExpect(status().isForbidden());
        var inspectResponse = mvc.perform(caseSigned(HttpMethod.POST, path + "/inspect", inspect, "777", RIGHT_REVIEW, DEPARTMENT))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store, private"))
                .andReturn().getResponse().getContentAsString();
        var review = json.readTree(inspectResponse).path("data");
        assertEquals(3, review.size());
        assertEquals("TRADE_COMPLETED_CASE", review.path("purpose").asText());
        assertEquals(3, review.path("partHashes").size());
        assertEquals(body.partHash(), review.at("/partHashes/0").asText());
        assertFalse(review.at("/coverage/allRecorded").asBoolean(true));
        assertFalse(review.at("/coverage/publishable").asBoolean(true));

        String response = mvc.perform(caseSigned(HttpMethod.POST, path + "/parts", raw, "777", RIGHT_REVIEW, DEPARTMENT))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store, private"))
                .andReturn().getResponse().getContentAsString();
        var stamped = json.readTree(response).path("data");
        assertEquals("RIGHT_RECORDED", stamped.path("status").asText());
        assertFalse(stamped.path("publishable").asBoolean(true));
        mvc.perform(caseSigned(HttpMethod.POST, path + "/parts", raw, "777", RIGHT_REVIEW, DEPARTMENT))
                .andExpect(content().json(response));
        var partial = mvc.perform(caseSigned(HttpMethod.POST, path + "/inspect", inspect, "777", RIGHT_REVIEW, DEPARTMENT))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertTrue(json.readTree(partial).at("/data/coverage/body").asBoolean());
        assertFalse(json.readTree(partial).at("/data/coverage/secondImage").asBoolean(true));
        assertFalse(json.readTree(partial).at("/data/coverage/allRecorded").asBoolean(true));
        String revoke = path + "/parts/" + stamped.path("rightId").asText() + "/revoke";
        mvc.perform(caseSigned(HttpMethod.POST, revoke, "{\"expectedBindingVersion\":1,\"confirmRevoke\":\"true\"}",
                "777", RIGHT_REVIEW, DEPARTMENT)).andExpect(status().isBadRequest());
        mvc.perform(caseSigned(HttpMethod.POST, revoke, "{\"expectedBindingVersion\":2,\"confirmRevoke\":true}",
                "777", RIGHT_REVIEW, DEPARTMENT)).andExpect(status().isConflict());
        // 此处保留同一登记供台账回归断言；撤回成功由下方第二项请求独立覆盖。
    }

    private GroupApprovalProbe verifyCaseGroupRights(
            TradeCaseGroupRightSubject.Target target, String bodyHash,
            List<TradeMarketingImageCandidateService.GroupImage> images, String sourceProofId) throws Exception {
        caseAccounts("42");
        String preview = verifyIndependentGroupPreview(target, images);
        var empty = new DepartmentPublicationAuthority.GroupRightsCoverage(false, false, false, false, false);
        long expiry = Instant.now().plusSeconds(1200).getEpochSecond();
        String purpose = "TRADE_COMPLETED_CASE";
        var body = new DepartmentPublicationAuthority.GroupPartRequest(1, target, "group-right-body", 0, bodyHash, purpose,
                "fixture-verified-body", expiry, true);
        var first = new DepartmentPublicationAuthority.GroupPartRequest(1, target, "group-right-image-one", 1,
                groupPartHash(target.groupHash(), 1, images.get(0)), purpose, "fixture-verified-first", expiry, true);
        var second = new DepartmentPublicationAuthority.GroupPartRequest(1, target, "group-right-image-two", 2,
                groupPartHash(target.groupHash(), 2, images.get(1)), purpose, "fixture-verified-second", expiry, true);
        verifySignedGroupRightsWire(target, body);
        assertThrows(CampaignDomainException.class, () -> groupRights.registerCaseGroupPart(7, body));
        for (var identity : List.of("42", "778")) {
            try (var signed = caseRightsScope(identity, DEPARTMENT)) {
                assertThrows(CampaignDomainException.class, () -> groupRights.registerCaseGroupPart(7, body));
            }
        }
        try (var signed = caseRightsScope("777", DEPARTMENT + 1)) {
            assertThrows(CampaignDomainException.class, () -> groupRights.registerCaseGroupPart(7, body));
        }
        DepartmentPublicationAuthority.LocalGroupFinalCheck exact;
        String finalCommand;
        String prepareCommand;
        String queueCommand;
        try (var signed = caseRightsScope("777", DEPARTMENT)) {
            assertEquals(new DepartmentPublicationAuthority.GroupRightsCoverage(true, false, false, false, false),
                    groupRights.inspectCaseGroupParts(7, 1, target));
            assertThrows(CampaignDomainException.class, () -> groupRights.inspectCaseGroupParts(7, 2, target));
            var wrongGroup = new TradeCaseGroupRightSubject.Target(target.draftId(), 1, target.groupId(),
                    "a".repeat(64), target.submissionId(), target.confirmationId());
            assertThrows(CampaignDomainException.class, () -> groupRights.inspectCaseGroupParts(7, 1, wrongGroup));
            assertThrows(CampaignDomainException.class, () -> groupRights.registerCaseGroupPart(7,
                    new DepartmentPublicationAuthority.GroupPartRequest(1, target, "no-verification", 0, bodyHash, purpose,
                            "fixture-not-verified", expiry, false)));
            assertThrows(CampaignDomainException.class, () -> groupRights.registerCaseGroupPart(7,
                    new DepartmentPublicationAuthority.GroupPartRequest(1, target, "wrong-placement", 2, first.partHash(),
                            purpose, "fixture-verified-first", expiry, true)));

            var recorded = groupRights.registerCaseGroupPart(7, body);
            assertFalse(recorded.publishable());
            assertEquals(recorded, groupRights.registerCaseGroupPart(7, body));
            assertThrows(CampaignDomainException.class, () -> groupRights.registerCaseGroupPart(7,
                    new DepartmentPublicationAuthority.GroupPartRequest(1, target, body.requestId(), 0, bodyHash, purpose,
                            "different-evidence", expiry, true)));
            var imageRight = groupRights.registerCaseGroupPart(7, first);
            assertEquals(new DepartmentPublicationAuthority.GroupRightsCoverage(true, true, false, false, false),
                    groupRights.inspectCaseGroupParts(7, 1, target));
            assertEquals(empty, groupRights.inspectCaseGroupParts(8, 1, target));
            assertThrows(CampaignDomainException.class, () -> groupRights.revokeCaseGroupPart(8, 1, imageRight.rightId()));
            assertEquals(2, count("marketing_trade_image_group_right"));
            jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=2 WHERE image_uuid=?", images.get(1).imageUuid());
            assertThrows(CampaignDomainException.class, () -> groupRights.registerCaseGroupPart(7, second));
            jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=1 WHERE image_uuid=?", images.get(1).imageUuid());

            var missing = new DepartmentPublicationAuthority.LocalGroupFinalCheck(1, target, recorded.rightId(),
                    imageRight.rightId(), UUID.randomUUID().toString(), true);
            assertThrows(CampaignDomainException.class, () -> lockedGroupFinalEvidence(7, missing));
            String terminal = preview + "/final-decision";
            var finalInput = json.createObjectNode().put("expectedBindingVersion", 1).put("requestId", "explicit-group-final-review")
                    .put("groupHash", target.groupHash()).put("contentDigest", bodyHash).put("sourceProofId", sourceProofId)
                    .put("bodyRightId", recorded.rightId()).put("firstImageRightId", imageRight.rightId())
                    .put("secondImageRightId", missing.secondImageRightId()).put("confirmDeidentifiedCombination", true);
            finalInput.set("orderedPreviewSha256", json.valueToTree(images.stream()
                    .map(TradeMarketingImageCandidateService.GroupImage::previewSha256).toList()));
            mvc.perform(caseSigned(HttpMethod.POST, terminal, finalInput.toString(), "777", RIGHT_REVIEW, DEPARTMENT))
                    .andExpect(status().isForbidden());
            assertEquals(0, count("marketing_trade_image_group_final_approval"));
            var secondRight = groupRights.registerCaseGroupPart(7, second);
            finalCommand = finalInput.put("secondImageRightId", secondRight.rightId()).toString();
            var decision = verifySignedGroupApproval(terminal, finalInput, finalCommand, sourceProofId, target);
            prepareCommand = verifySignedGroupPreparation(target, images, bodyHash, sourceProofId, decision, preview);
            queueCommand = assertGroupMqUnknown(prepareCommand, images, recorded.rightId());
            exact = new DepartmentPublicationAuthority.LocalGroupFinalCheck(1, target, recorded.rightId(),
                    imageRight.rightId(), secondRight.rightId(), true);
            var localEvidence = lockedGroupFinalEvidence(7, exact);
            assertEquals("LOCAL_EVIDENCE_VERIFIED", localEvidence.status());
            assertEquals(expiry, localEvidence.earliestExpiry());
            assertFalse(localEvidence.publishable());
            assertEquals(localEvidence, lockedGroupFinalEvidence(7, exact));
            var swapped = new DepartmentPublicationAuthority.LocalGroupFinalCheck(1, target, recorded.rightId(),
                    secondRight.rightId(), imageRight.rightId(), true);
            var reused = new DepartmentPublicationAuthority.LocalGroupFinalCheck(1, target, recorded.rightId(),
                    imageRight.rightId(), imageRight.rightId(), true);
            var unconfirmed = new DepartmentPublicationAuthority.LocalGroupFinalCheck(1, target, recorded.rightId(),
                    imageRight.rightId(), secondRight.rightId(), false);
            for (var invalid : List.of(swapped, reused, unconfirmed)) {
                assertThrows(CampaignDomainException.class, () -> lockedGroupFinalEvidence(7, invalid));
            }
            assertThrows(CampaignDomainException.class, () -> lockedGroupFinalEvidence(8, exact));
            jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=2 WHERE image_uuid=?", images.get(1).imageUuid());
            assertThrows(CampaignDomainException.class, () -> lockedGroupFinalEvidence(7, exact));
            jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=1 WHERE image_uuid=?", images.get(1).imageUuid());
            assertEquals(new DepartmentPublicationAuthority.GroupRightsCoverage(true, true, true, true, false),
                    groupRights.inspectCaseGroupParts(7, 1, target));
            // HTTP 入口与服务共用相同权利，不新增第二次撤回事实。
            String revoke = "/marketing/publication/channels/7/rights/trade-case-group/parts/" + imageRight.rightId() + "/revoke";
            mvc.perform(caseSigned(HttpMethod.POST, revoke, "{\"expectedBindingVersion\":1,\"confirmRevoke\":true}",
                    "777", RIGHT_REVIEW, DEPARTMENT + 1)).andExpect(status().isForbidden());
            mvc.perform(caseSigned(HttpMethod.POST, revoke, "{\"expectedBindingVersion\":1,\"confirmRevoke\":true}",
                    "777", RIGHT_REVIEW, DEPARTMENT)).andExpect(status().isOk())
                    .andExpect(header().string("Cache-Control", "no-store, private"));
            groupRights.revokeCaseGroupPart(7, 1, imageRight.rightId());
            assertEquals("RIGHT_REVOKED", groupRights.registerCaseGroupPart(7, first).status());
            mvc.perform(caseSigned(HttpMethod.POST, terminal, finalCommand, "777", RIGHT_REVIEW, DEPARTMENT))
                    .andExpect(status().isForbidden());
            mvc.perform(caseSigned(HttpMethod.POST, GROUP_PREPARATION, prepareCommand, "42", GROUP_OWNER, DEPARTMENT))
                    .andExpect(status().isForbidden());
            assertEquals(new DepartmentPublicationAuthority.GroupRightsCoverage(true, false, true, false, false),
                    groupRights.inspectCaseGroupParts(7, 1, target));
            assertThrows(CampaignDomainException.class, () -> lockedGroupFinalEvidence(7, exact));
            var replacedFirst = new DepartmentPublicationAuthority.GroupPartRequest(1, target, "group-right-image-one-new",
                    1, first.partHash(), purpose, "fixture-new-verification", expiry, true);
            var newerRight = groupRights.registerCaseGroupPart(7, replacedFirst);
            var refreshed = new DepartmentPublicationAuthority.LocalGroupFinalCheck(1, target, recorded.rightId(),
                    newerRight.rightId(), secondRight.rightId(), true);
            assertTrue(groupRights.inspectCaseGroupParts(7, 1, target).allRecorded());
            mvc.perform(caseSigned(HttpMethod.POST, GROUP_PREPARATION, prepareCommand, "42", GROUP_OWNER, DEPARTMENT))
                    .andExpect(status().isForbidden());
            mvc.perform(caseSigned(HttpMethod.POST, terminal, finalInput.deepCopy().put("firstImageRightId", newerRight.rightId()).toString(),
                    "777", RIGHT_REVIEW, DEPARTMENT)).andExpect(status().isConflict());
            assertThrows(CampaignDomainException.class, () -> lockedGroupFinalEvidence(7, exact));
            assertNotEquals(localEvidence.evidenceDigest(), lockedGroupFinalEvidence(7, refreshed).evidenceDigest());
            for (var identity : List.of("42", "778")) {
                try (var blocked = caseRightsScope(identity, DEPARTMENT)) {
                    assertThrows(CampaignDomainException.class, () -> lockedGroupFinalEvidence(7, refreshed));
                }
            }
            try (var blocked = caseRightsScope("777", DEPARTMENT + 1)) {
                assertThrows(CampaignDomainException.class, () -> lockedGroupFinalEvidence(7, refreshed));
            }
            jdbc.update("UPDATE marketing_department_channel_grant SET active=0 WHERE account_id=7 AND actor_user_id=777");
            assertThrows(CampaignDomainException.class, () -> lockedGroupFinalEvidence(7, refreshed));
            jdbc.update("UPDATE marketing_department_channel_grant SET active=1 WHERE account_id=7 AND actor_user_id=777");
            jdbc.update("UPDATE marketing_trade_image_group_right SET expires_epoch=0 WHERE right_id=?", recorded.rightId());
            assertThrows(CampaignDomainException.class, () -> lockedGroupFinalEvidence(7, refreshed));
            groupRights.revokeCaseGroupPart(7, 1, newerRight.rightId());
            assertEquals(new DepartmentPublicationAuthority.GroupRightsCoverage(false, false, true, false, false),
                    groupRights.inspectCaseGroupParts(7, 1, target));

            jdbc.update("UPDATE marketing_department_channel_grant SET active=0 WHERE account_id=7 AND actor_user_id=777");
            assertThrows(CampaignDomainException.class, () -> groupRights.registerCaseGroupPart(7, body));
            jdbc.update("UPDATE marketing_department_channel_grant SET active=1 WHERE account_id=7 AND actor_user_id=777");
        }
        assertThrows(org.springframework.transaction.IllegalTransactionStateException.class,
                () -> groupRights.verifyLocalGroupFinalEvidence(7, exact));
        assertEquals(4, count("marketing_trade_image_group_right"));
        assertEquals(0, count("marketing_case_body_right"));
        assertEquals(0, count("marketing_publication_right"));
        assertEquals(0, count("marketing_case_final_approval"));
        assertEquals(1, count("marketing_publication_delivery_attempt"));
        mvc.perform(caseSigned(HttpMethod.POST, GROUP_MQ, queueCommand, "42", GROUP_OWNER, DEPARTMENT))
                .andExpect(status().isForbidden());
        assertEquals(1, count("marketing_trade_image_group_final_approval"));
        return new GroupApprovalProbe(exact, preview, finalCommand, prepareCommand);
    }

    private JsonNode verifySignedGroupApproval(String terminal, com.fasterxml.jackson.databind.node.ObjectNode input,
                                           String valid, String sourceProofId, TradeCaseGroupRightSubject.Target target) throws Exception {
        for (String actor : List.of("42", "778", "780")) {
            mvc.perform(caseSigned(HttpMethod.POST, terminal, valid, actor, RIGHT_REVIEW, DEPARTMENT))
                    .andExpect(status().isForbidden());
        }
        mvc.perform(caseSigned(HttpMethod.POST, terminal, valid, "777", RIGHT_REVIEW, DEPARTMENT + 1))
                .andExpect(status().isForbidden());
        for (var bad : List.of(input.deepCopy().put("confirmDeidentifiedCombination", false),
                input.deepCopy().put("confirmDeidentifiedCombination", "true"), input.deepCopy().put("published", true))) {
            mvc.perform(caseSigned(HttpMethod.POST, terminal, bad.toString(), "777", RIGHT_REVIEW, DEPARTMENT))
                    .andExpect(status().isBadRequest());
        }
        var swap = input.deepCopy();
        swap.putArray("orderedPreviewSha256").add(input.at("/orderedPreviewSha256/1").asText()).add(input.at("/orderedPreviewSha256/0").asText());
        if (input.at("/orderedPreviewSha256/0").equals(input.at("/orderedPreviewSha256/1"))) {
            swap.putArray("orderedPreviewSha256").add(input.at("/orderedPreviewSha256/1").asText()).add("f".repeat(64));
        }
        for (var stale : List.of(swap, input.deepCopy().put("contentDigest", "a".repeat(64)),
                input.deepCopy().put("expectedBindingVersion", 2))) {
            mvc.perform(caseSigned(HttpMethod.POST, terminal, stale.toString(), "777", RIGHT_REVIEW, DEPARTMENT))
                    .andExpect(status().isConflict());
        }
        mvc.perform(caseSigned(HttpMethod.POST, terminal, input.deepCopy().put("sourceProofId", "mgl-" + UUID.randomUUID()).toString(),
                "777", RIGHT_REVIEW, DEPARTMENT)).andExpect(status().isForbidden());

        long originalExpires = jdbc.queryForObject(
                "SELECT expires_ms FROM marketing_trade_image_group_source_proof WHERE proof_id=?", Long.class, sourceProofId);
        jdbc.update("UPDATE marketing_trade_image_group_source_proof SET expires_ms=checked_ms+1 WHERE proof_id=?", sourceProofId);
        mvc.perform(caseSigned(HttpMethod.POST, terminal, valid, "777", RIGHT_REVIEW, DEPARTMENT))
                .andExpect(status().isForbidden());
        assertEquals(0, count("marketing_trade_image_group_final_approval"));
        jdbc.update("UPDATE marketing_trade_image_group_source_proof SET expires_ms=? WHERE proof_id=?", originalExpires, sourceProofId);

        var decision = groupResponse(caseSigned(HttpMethod.POST, terminal, valid, "777", RIGHT_REVIEW, DEPARTMENT));
        assertEquals("APPROVED_INTERNAL", decision.path("status").asText());
        assertTrue(decision.path("decisionId").asText().startsWith("mgd-"));
        assertFalse(decision.path("publishable").asBoolean(true));
        assertEquals(decision, groupResponse(caseSigned(HttpMethod.POST, terminal, valid, "777", RIGHT_REVIEW, DEPARTMENT)));
        String sourcePath = PATH + "/" + target.draftId() + "/image-group-evidence/" + target.groupId() + "/source-proof";
        var source = json.createObjectNode().put("requestId", "additional-signed-source-proof").put("revision", target.revision())
                .put("groupHash", target.groupHash()).put("submissionId", target.submissionId())
                .put("confirmationId", target.confirmationId()).put("confirmRefresh", true);
        var another = groupResponse(signed(HttpMethod.POST, sourcePath, source.toString(), "42", OPS));
        mvc.perform(caseSigned(HttpMethod.POST, terminal,
                input.deepCopy().put("sourceProofId", another.path("proofId").asText()).toString(), "777", RIGHT_REVIEW, DEPARTMENT))
                .andExpect(status().isConflict());
        mvc.perform(caseSigned(HttpMethod.POST, terminal, input.deepCopy().put("requestId", "group-try-duplicate-decision").toString(),
                "777", RIGHT_REVIEW, DEPARTMENT)).andExpect(status().isConflict());
        assertEquals(1, count("marketing_trade_image_group_final_approval"));
        assertEquals(0, count("marketing_publication_delivery_attempt"));
        return decision;
    }

    private String assertGroupMqUnknown(String preparation, List<TradeMarketingImageCandidateService.GroupImage> images,
                                        String bodyRight) throws Exception {
        var initial = PublicationHandoffCaseLedger.read(jdbc, 42, DEPARTMENT);
        assertEquals(1, initial.size());
        var candidate = initial.get(0);
        assertEquals(PublicationHandoffQueueLedger.State.WAITING_RECHECK, candidate.state());
        assertEquals(7, candidate.target().accountId());
        assertEquals(1, candidate.decisions().size());
        assertEquals(json.readTree(preparation).at("/decisionId").asText(), candidate.decisions().get(0).decisionId());
        assertEquals(json.readTree(preparation).at("/target/groupHash").asText(), candidate.decisions().get(0).packageHash());
        assertEquals(0, count("marketing_publication_delivery_attempt"));
        var claim = new java.util.concurrent.atomic.AtomicReference<PublicationHandoffCaseLedger.Item>();
        var sends = new AtomicInteger();
        var observed = new java.util.concurrent.atomic.AtomicReference<org.apache.rocketmq.common.message.Message>();
        caseProbes.addBean("groupLostAckMq", new RocketMqPublicationQueue(null, null, json, java.time.Clock.systemUTC(),
                "bk-marketing-publication-it-case-group-unknown", (message, timeout) -> {
                    assertTrue(timeout > 0 && timeout <= 3000);
                    sends.incrementAndGet();
                    observed.set(message);
                    // 真正的发送边界前，占用已提交；独立连接直接查原账读面。
                    var worker = java.util.concurrent.Executors.newSingleThreadExecutor();
                    try {
                        var live = worker.submit(() -> PublicationHandoffCaseLedger.read(
                                new JdbcTemplate(database), 42, DEPARTMENT)).get(3, java.util.concurrent.TimeUnit.SECONDS);
                        assertEquals(1, live.size());
                        claim.set(live.get(0));
                        assertEquals(PublicationHandoffQueueLedger.State.DISPATCH_IN_PROGRESS, live.get(0).state());
                        assertEquals(candidate.decisions(), live.get(0).decisions());
                        assertEquals(2, live.get(0).attempt().version());
                        assertEquals(message.getKeys(), live.get(0).attempt().messageKey());
                    } catch (Exception failed) {
                        throw new AssertionError(failed);
                    } finally {
                        worker.shutdownNow();
                    }
                    return null;
                }));
        var command = ((com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(preparation))
                .put("requestId", "group-mq-unknown-original").put("confirmFirstSend", true);
        for (var bad : List.of(command.deepCopy().put("confirmFirstSend", false),
                command.deepCopy().put("confirmFirstSend", "true"), command.deepCopy().put("receiptId", "not-a-permit"))) {
            mvc.perform(caseSigned(HttpMethod.POST, GROUP_MQ, bad.toString(), "42", GROUP_OWNER, DEPARTMENT))
                    .andExpect(status().isBadRequest());
        }
        long expiry = jdbc.queryForObject("SELECT expires_epoch FROM marketing_trade_image_group_right WHERE right_id=?",
                Long.class, bodyRight);
        jdbc.update("UPDATE marketing_trade_image_group_right SET expires_epoch=0 WHERE right_id=?", bodyRight);
        mvc.perform(caseSigned(HttpMethod.POST, GROUP_MQ, command.toString(), "42", GROUP_OWNER, DEPARTMENT))
                .andExpect(status().isForbidden());
        assertEquals(0, sends.get());
        assertEquals(0, count("marketing_publication_delivery_attempt"));
        jdbc.update("UPDATE marketing_trade_image_group_right SET expires_epoch=? WHERE right_id=?", expiry, bodyRight);
        String wire = command.toString();
        JsonNode original = null;
        for (int replay = 0; replay < 2; replay++) {
            var result = mvc.perform(caseSigned(HttpMethod.POST, GROUP_MQ, wire, "42", GROUP_OWNER, DEPARTMENT))
                    .andExpect(status().isConflict()).andReturn().getResponse();
            var reply = json.readTree(result.getContentAsByteArray());
            assertFalse(reply.path("success").asBoolean(true));
            assertEquals("QUEUE_OUTCOME_UNKNOWN", reply.path("code").asText());
            assertFalse(reply.at("/data/queueMessageKey").asText().isBlank());
            if (original != null) assertEquals(original, reply);
            original = reply;
        }
        mvc.perform(caseSigned(HttpMethod.POST, GROUP_MQ, command.put("requestId", "group-mq-new-request").toString(),
                "42", GROUP_OWNER, DEPARTMENT)).andExpect(status().isConflict());
        assertEquals(1, sends.get());
        var message = observed.get();
        assertEquals("CASE_GROUP_PUBLICATION_REQUESTED", message.getTags());
        assertEquals(original.at("/data/queueMessageKey").asText(), message.getKeys());
        var groupReceiptPath = caseRevisionReceiptPath(command.at("/target/draftId").asText(),
                command.at("/target/revision").asLong());
        mvc.perform(caseSigned(HttpMethod.GET, groupReceiptPath, "", "42", PUBLISH, DEPARTMENT + 1))
                .andExpect(status().isNotFound());
        var recovered = saved(caseSigned(HttpMethod.GET, groupReceiptPath, "", "42", PUBLISH, DEPARTMENT));
        assertEquals("QUEUE_OUTCOME_UNKNOWN", recovered.path("status").asText());
        assertEquals(original.at("/data/queueMessageKey"), recovered.path("queueMessageKey"));
        assertEquals(original.at("/data/receiptId"), recovered.path("receiptId"));
        assertEquals(1, sends.get());
        var unknown = PublicationHandoffCaseLedger.read(jdbc, 42, DEPARTMENT);
        assertEquals(1, unknown.size());
        assertEquals(PublicationHandoffQueueLedger.State.QUEUE_OUTCOME_UNKNOWN, unknown.get(0).state());
        assertEquals(candidate.decisions(), unknown.get(0).decisions());
        assertEquals(claim.get().attempt().receiptId(), unknown.get(0).attempt().receiptId());
        assertEquals(message.getKeys(), unknown.get(0).attempt().messageKey());
        assertEquals(3, unknown.get(0).attempt().version());
        assertTrue(PublicationHandoffCaseLedger.read(jdbc, 43, DEPARTMENT).isEmpty());
        assertTrue(PublicationHandoffCaseLedger.read(jdbc, 42, DEPARTMENT + 1).isEmpty());
        var recorded = jdbc.queryForObject("SELECT recorded_at FROM marketing_publication_delivery_attempt WHERE attempt_id=?",
                java.sql.Timestamp.class, message.getKeys());
        var originalLease = jdbc.queryForObject("SELECT lease_expires_at FROM marketing_publication_delivery_attempt WHERE attempt_id=?",
                java.sql.Timestamp.class, message.getKeys());
        jdbc.update("""
                UPDATE marketing_publication_delivery_attempt SET status='CLAIMED',attempt_version=2,lease_token=?,
                    lease_expires_at=?,recorded_at=NULL WHERE attempt_id=?
                """, UUID.randomUUID().toString(), java.sql.Timestamp.from(Instant.now().minusSeconds(5)), message.getKeys());
        try {
            var expired = PublicationHandoffCaseLedger.read(jdbc, 42, DEPARTMENT).get(0);
            assertEquals(PublicationHandoffQueueLedger.State.QUEUE_OUTCOME_UNKNOWN, expired.state());
            assertEquals(2, expired.attempt().version());
            assertEquals(unknown.get(0).attempt().receiptId(), expired.attempt().receiptId());
            assertEquals(unknown.get(0).attempt().messageKey(), expired.attempt().messageKey());
            assertEquals("CLAIMED", jdbc.queryForObject("SELECT status FROM marketing_publication_delivery_attempt WHERE attempt_id=?",
                    String.class, message.getKeys()));
        } finally {
            jdbc.update("""
                    UPDATE marketing_publication_delivery_attempt SET status='OUTCOME_UNKNOWN',attempt_version=3,
                        lease_token=NULL,lease_expires_at=?,recorded_at=? WHERE attempt_id=?
                    """, originalLease, recorded, message.getKeys());
        }
        if (nativeGroupProbe) System.out.println("HANDOFF_CASE_GROUP_MYSQL_TRANSITION_OK");
        String lossPath = "/marketing/publication/channels/7/trade-cases/group-queue/" + message.getKeys() + "/image-right-losses";
        // 回执未知不能被读取成已入队的失权记录；原消息也不会因这次查询重发。
        mvc.perform(caseSigned(HttpMethod.GET, lossPath, "", "42", GROUP_OWNER, DEPARTMENT))
                .andExpect(status().isNotFound());
        mvc.perform(caseSigned(HttpMethod.GET, lossPath, "", "777", RIGHT_REVIEW, DEPARTMENT))
                .andExpect(status().isForbidden());
        String lossPage = "/marketing/publication/group-queue-image-right-losses";
        String query = "accountId=7&limit=1";
        mvc.perform(makeSigned(HttpMethod.GET, lossPage, "", "42", GROUP_OWNER, query, DEPARTMENT))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.items").isEmpty()).andExpect(jsonPath("$.data.nextAfter").doesNotExist());
        mvc.perform(makeSigned(HttpMethod.GET, lossPage, "", "42", GROUP_OWNER, query + "&after=invalid", DEPARTMENT))
                .andExpect(status().isBadRequest());
        mvc.perform(makeSigned(HttpMethod.GET, lossPage, "", "777", RIGHT_REVIEW, query, DEPARTMENT))
                .andExpect(status().isForbidden());

        // 模拟 Broker 已确认的持久回执，用同一原图依赖验证默认 H2 数据库，不向 Broker 补投。
        String firstRight = jdbc.queryForObject("SELECT first_image_right_id FROM marketing_trade_image_group_final_approval",
                String.class);
        jdbc.update("UPDATE marketing_publication_delivery_attempt SET status='ENQUEUED' WHERE attempt_id=?", message.getKeys());
        assertTrue(PublicationHandoffCaseLedger.read(jdbc, 42, DEPARTMENT).isEmpty());

        Instant revokedAt = Instant.ofEpochSecond(Instant.now().getEpochSecond());
        var txManager = new DataSourceTransactionManager(database);
        var snapshot = new org.springframework.transaction.support.TransactionTemplate(txManager);
        snapshot.setReadOnly(true);
        snapshot.setIsolationLevel(nativeGroupProbe ? org.springframework.transaction.TransactionDefinition.ISOLATION_REPEATABLE_READ
                : org.springframework.transaction.TransactionDefinition.ISOLATION_SERIALIZABLE);
        var newWrite = new org.springframework.transaction.support.TransactionTemplate(txManager);
        newWrite.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        assertThrows(com.bkanent.common.authz.AuthzException.class,
                () -> PublicationVerificationQuery.readGroupQueueLossHandoff(jdbc, 42, DEPARTMENT, revokedAt));
        try {
            // 同一事务先读取旧版两图权利；另一连接提交撤权，旧读版本不混入新失权。
            snapshot.executeWithoutResult(tx -> {
                assertTrue(PublicationVerificationQuery.readGroupQueueLossHandoff(jdbc, 42, DEPARTMENT, revokedAt).isEmpty());
                newWrite.executeWithoutResult(write -> jdbc.update(
                        "UPDATE marketing_trade_image_group_right SET revoked_epoch=?,revoked_by=777 WHERE right_id=?",
                        revokedAt.getEpochSecond(), firstRight));
                assertTrue(PublicationVerificationQuery.readGroupQueueLossHandoff(jdbc, 42, DEPARTMENT, revokedAt).isEmpty());
            });
            var joint = readGroupLoss(snapshot, 42, DEPARTMENT, revokedAt);
            assertEquals(1, joint.size());
            var item = joint.get(0);
            assertEquals(message.getKeys(), item.queueMessageKey());
            assertEquals(unknown.get(0).attempt().receiptId(), item.receiptId());
            assertEquals(7, item.accountId());
            assertEquals(1, item.bindingVersion());
            assertEquals(json.readTree(preparation).at("/decisionId").asText(), item.decisionId());
            assertEquals(json.readTree(preparation).at("/target/revision").asLong(), item.revision());
            assertEquals("NOT_VERIFIED", item.externalStatus());
            assertEquals(1, item.affectedImages().size());
            var lost = item.affectedImages().get(0);
            assertEquals(1, lost.position());
            assertEquals(images.get(0).imageUuid(), lost.imageUuid());
            assertEquals(images.get(0).imageVersion(), lost.imageVersion());
            assertEquals(firstRight, lost.originalRightId());
            assertEquals(revokedAt, lost.originalRightEndedAt());
            assertEquals("NO_CURRENT_EXACT_RIGHT", lost.coverageStatus());
            assertTrue(readGroupLoss(snapshot, 43, DEPARTMENT, revokedAt).isEmpty());
            assertTrue(readGroupLoss(snapshot, 42, DEPARTMENT + 1, revokedAt).isEmpty());
            mvc.perform(makeSigned(HttpMethod.GET, lossPage, "", "42", GROUP_OWNER, query, DEPARTMENT))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].queueMessageKey").value(message.getKeys()))
                    .andExpect(jsonPath("$.data.items[0].affectedImages[0].originalRightId").value(firstRight))
                    .andExpect(jsonPath("$.data.items[0].affectedImages.length()").value(1))
                    .andExpect(jsonPath("$.data.nextAfter").doesNotExist());
            mvc.perform(makeSigned(HttpMethod.GET, lossPage, "", "42", GROUP_OWNER, query + "&after=" + message.getKeys(), DEPARTMENT))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.items").isEmpty());

            // 其他账号不能替原入队图补权；原账号的确切替代证据也只提示复核。
            String otherRight = standaloneGroupLossRight(firstRight, 8);
            assertEquals(joint, readGroupLoss(snapshot, 42, DEPARTMENT, revokedAt));
            String replacement = standaloneGroupLossRight(firstRight, 7);
            try {
                assertEquals("ALTERNATE_RIGHT_RECHECK_REQUIRED",
                        readGroupLoss(snapshot, 42, DEPARTMENT, revokedAt).get(0).affectedImages().get(0).coverageStatus());
                jdbc.update("DELETE FROM marketing_trade_image_group_right WHERE right_id=?", replacement);
                assertEquals(joint, readGroupLoss(snapshot, 42, DEPARTMENT, revokedAt));
            } finally {
                jdbc.update("DELETE FROM marketing_trade_image_group_right WHERE right_id IN (?,?)", otherRight, replacement);
            }

            // 缺少第二幅准确图版或现行绑定已更换时，不能把候选当成没有失权。
            String secondImage = images.get(1).imageUuid();
            long priorVersion = images.get(1).imageVersion();
            jdbc.update("UPDATE marketing_publication_delivery_use SET image_version=? WHERE attempt_id=? AND image_uuid=?",
                    priorVersion + 1, message.getKeys(), secondImage);
            try {
                assertEquals(com.bkanent.common.authz.AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,
                        assertThrows(com.bkanent.common.authz.AuthzException.class,
                                () -> readGroupLoss(snapshot, 42, DEPARTMENT, revokedAt)).code());
            } finally {
                jdbc.update("UPDATE marketing_publication_delivery_use SET image_version=? WHERE attempt_id=? AND image_uuid=?",
                        priorVersion, message.getKeys(), secondImage);
            }
            jdbc.update("UPDATE marketing_department_channel SET binding_version=2 WHERE account_id=7");
            try {
                assertEquals(com.bkanent.common.authz.AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,
                        assertThrows(com.bkanent.common.authz.AuthzException.class,
                                () -> readGroupLoss(snapshot, 42, DEPARTMENT, revokedAt)).code());
            } finally {
                jdbc.update("UPDATE marketing_department_channel SET binding_version=1 WHERE account_id=7");
            }
            assertEquals(joint, readGroupLoss(snapshot, 42, DEPARTMENT, revokedAt));
            if (nativeGroupProbe) System.out.println("HANDOFF_GROUP_QUEUE_LOSS_MYSQL_CONSISTENT_READ_OK");
        } finally {
            jdbc.update("UPDATE marketing_trade_image_group_right SET revoked_epoch=NULL,revoked_by=NULL WHERE right_id=?", firstRight);
            jdbc.update("UPDATE marketing_publication_delivery_attempt SET status='OUTCOME_UNKNOWN' WHERE attempt_id=?", message.getKeys());
        }
        assertEquals(1, sends.get());
        var payload = json.readTree(message.getBody());
        for (int i = 0; i < 2; i++) {
            assertEquals(i + 1, payload.path("images").get(i).path("position").asInt());
            assertEquals(images.get(i).imageUuid(), payload.path("images").get(i).path("assetId").asText());
            assertEquals(images.get(i).previewSha256(), payload.path("images").get(i).path("previewSha256").asText());
        }
        assertEquals(2, count("marketing_publication_delivery_use"));
        assertEquals("trade-case-mq:7:" + command.at("/target/draftId").asText(),
                jdbc.queryForObject("SELECT task_id FROM marketing_publication_delivery_attempt", String.class));
        return wire;
    }

    private List<PublicationVerificationQuery.GroupQueueLossView> readGroupLoss(
            org.springframework.transaction.support.TransactionTemplate snapshot, long owner, long department, Instant cutoff) {
        return snapshot.execute(tx -> PublicationVerificationQuery.readGroupQueueLossHandoff(jdbc, owner, department, cutoff));
    }

    private String standaloneGroupLossRight(String original, long account) {
        String id = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO marketing_trade_image_group_right(right_id,account_id,binding_version,confirmation_id,
                      part_position,purpose,part_hash,reviewer_user_id,evidence_ref,expires_epoch)
                SELECT ?,?,binding_version,confirmation_id,part_position,purpose,part_hash,reviewer_user_id,
                      'isolated-group-handoff-alternate',expires_epoch
                FROM marketing_trade_image_group_right WHERE right_id=?
                """, id, account, original);
        return id;
    }

    private String verifySignedGroupPreparation(TradeCaseGroupRightSubject.Target target,
                                                List<TradeMarketingImageCandidateService.GroupImage> images,
                                                String contentDigest, String sourceId, JsonNode decision,
                                                String previewPath) throws Exception {
        String decisionId = decision.path("decisionId").asText();
        String handoffId = previewPath.substring(previewPath.lastIndexOf('/') + 1);
        var command = json.createObjectNode().put("expectedBindingVersion", 1).put("decisionId", decisionId);
        command.set("target", json.valueToTree(target));
        String payload = command.toString();
        clearInvocations(listings);
        mvc.perform(caseSigned(HttpMethod.POST, GROUP_PREPARATION, payload, "777", RIGHT_REVIEW, DEPARTMENT))
                .andExpect(status().isForbidden());
        mvc.perform(caseSigned(HttpMethod.POST, GROUP_PREPARATION, payload, "43", GROUP_OWNER, DEPARTMENT))
                .andExpect(status().isForbidden());
        mvc.perform(caseSigned(HttpMethod.POST, GROUP_PREPARATION, payload, "42", GROUP_OWNER, DEPARTMENT + 1))
                .andExpect(status().isForbidden());
        mvc.perform(caseSigned(HttpMethod.POST, GROUP_PREPARATION.replace("/7/", "/8/"), payload, "42", GROUP_OWNER, DEPARTMENT))
                .andExpect(status().isForbidden());
        mvc.perform(caseSigned(HttpMethod.POST, GROUP_PREPARATION, command.deepCopy().put("expectedBindingVersion", 2).toString(),
                "42", GROUP_OWNER, DEPARTMENT)).andExpect(status().isConflict());
        mvc.perform(caseSigned(HttpMethod.POST, GROUP_PREPARATION, command.deepCopy().put("bodyRightId", "replacement").toString(),
                "42", GROUP_OWNER, DEPARTMENT)).andExpect(status().isBadRequest());
        var forged = command.deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode) forged.path("target")).put("groupHash", "a".repeat(64));
        mvc.perform(caseSigned(HttpMethod.POST, GROUP_PREPARATION, forged.toString(), "42", GROUP_OWNER, DEPARTMENT))
                .andExpect(status().isForbidden());
        var prepared = groupResponse(caseSigned(HttpMethod.POST, GROUP_PREPARATION, payload, "42", GROUP_OWNER, DEPARTMENT));
        assertEquals("PREPARATION_VERIFIED", prepared.path("status").asText());
        assertEquals(decision.path("decisionId"), prepared.path("decisionId"));
        assertEquals(target.groupHash(), prepared.path("groupHash").asText());
        assertEquals(contentDigest, prepared.path("contentDigest").asText());
        assertEquals(json.valueToTree(images.stream().map(TradeMarketingImageCandidateService.GroupImage::previewSha256).toList()),
                prepared.path("orderedPreviewSha256"));
        assertFalse(prepared.path("publishable").asBoolean(true));

        jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=2 WHERE image_uuid=?", images.get(1).imageUuid());
        mvc.perform(caseSigned(HttpMethod.POST, GROUP_PREPARATION, payload, "42", GROUP_OWNER, DEPARTMENT))
                .andExpect(status().isForbidden());
        jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=1 WHERE image_uuid=?", images.get(1).imageUuid());

        // 来源证明终审当时的真实事实；窗口过了不重查 Listing，也不让它变成发送票。
        long approved = jdbc.queryForObject("SELECT approved_ms FROM marketing_trade_image_group_final_approval WHERE decision_id=?",
                Long.class, decisionId);
        long expires = jdbc.queryForObject("SELECT expires_ms FROM marketing_trade_image_group_source_proof WHERE proof_id=?",
                Long.class, sourceId);
        jdbc.update("UPDATE marketing_trade_image_group_source_proof SET expires_ms=? WHERE proof_id=?", approved + 1, sourceId);
        assertEquals(prepared, groupResponse(caseSigned(HttpMethod.POST, GROUP_PREPARATION, payload, "42", GROUP_OWNER, DEPARTMENT)));
        jdbc.update("UPDATE marketing_trade_image_group_source_proof SET expires_ms=? WHERE proof_id=?", expires, sourceId);

        long rightsExpiry = jdbc.queryForObject("""
                SELECT r.expires_epoch FROM marketing_trade_image_group_right r
                JOIN marketing_trade_image_group_final_approval a ON r.right_id=a.body_right_id
                WHERE a.decision_id=?
                """, Long.class, decisionId);
        String bodyRight = jdbc.queryForObject("SELECT body_right_id FROM marketing_trade_image_group_final_approval WHERE decision_id=?",
                String.class, decisionId);
        jdbc.update("UPDATE marketing_trade_image_group_right SET expires_epoch=0 WHERE right_id=?", bodyRight);
        mvc.perform(caseSigned(HttpMethod.POST, GROUP_PREPARATION, payload, "42", GROUP_OWNER, DEPARTMENT))
                .andExpect(status().isForbidden());
        jdbc.update("UPDATE marketing_trade_image_group_right SET expires_epoch=? WHERE right_id=?", rightsExpiry, bodyRight);
        jdbc.update("UPDATE marketing_trade_image_group_preview_handoff SET revoked_ms=2 WHERE handoff_id=?", handoffId);
        mvc.perform(caseSigned(HttpMethod.POST, GROUP_PREPARATION, payload, "42", GROUP_OWNER, DEPARTMENT))
                .andExpect(status().isForbidden());
        jdbc.update("UPDATE marketing_trade_image_group_preview_handoff SET revoked_ms=NULL WHERE handoff_id=?", handoffId);
        verifyNoInteractions(listings);
        assertEquals(1, count("marketing_trade_image_group_final_approval"));
        assertEquals(0, count("marketing_publication_delivery_attempt"));
        return payload;
    }

    private DepartmentPublicationAuthority.LocalGroupFinalEvidence lockedGroupFinalEvidence(
            long accountId, DepartmentPublicationAuthority.LocalGroupFinalCheck candidate) {
        return java.util.Objects.requireNonNull(caseTransactions.execute(
                status -> groupRights.verifyLocalGroupFinalEvidence(accountId, candidate)));
    }

    private static String groupPartHash(String groupHash, int position, TradeMarketingImageCandidateService.GroupImage image) {
        return AuthzCanonicalHash.bodyHash(String.join("\n", "trade-case:group-image-right:v1", groupHash,
                Integer.toString(position), image.candidateId(), image.imageUuid(), Long.toString(image.imageVersion()),
                image.imageHash(), image.previewSha256()).getBytes(StandardCharsets.UTF_8));
    }

    private AuthzRequestScope.Scope caseRightsScope(String actor, long department) {
        final String path = "/marketing/_fixture/group-rights";
        var request = caseSigned(HttpMethod.POST, path, "", actor, RIGHT_REVIEW, department)
                .buildRequest(new org.springframework.mock.web.MockServletContext());
        var binding = AuthzWireCodec.decodeBinding(request.getHeader(AuthzTransportHeaders.REQUEST_BINDING_HEADER));
        var response = AuthzWireCodec.decodeResponse(request.getHeader(AuthzTransportHeaders.RESPONSE_HEADER));
        return AuthzRequestScope.verifyAndOpen(response, binding, TOKEN, "marketing-content-service", "POST",
                path, null, new byte[0], Map.of("issuer", authority.getPublic()), Instant.now());
    }

    private JsonNode groupResponse(MockHttpServletRequestBuilder request) throws Exception {
        return json.readTree(mvc.perform(request).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store, private"))
                .andReturn().getResponse().getContentAsString()).path("data");
    }

    @Test
    void proposedCaseImageGroupDigestMatchesCanonicalVector() throws Exception {
        var scope = new CaseImageGroupContract.Scope(42, "mtd-00000000-0000-0000-0000-000000000001", 12,
                "c".repeat(64), "listing-v6", "transfer-completion:" + "d".repeat(64));
        var a = new CaseImageGroupContract.Image("mti-00000000-0000-0000-0000-000000000001",
                "00000000-0000-0000-0001-000000000001", 1, "a".repeat(64), "1".repeat(64));
        var b = new CaseImageGroupContract.Image("mti-00000000-0000-0000-0000-000000000002",
                "00000000-0000-0000-0001-000000000002", 2, "a".repeat(64), "2".repeat(64));
        assertEquals("dfb2fd38fd9d204ef409931bc396dacc67a9b64d42e3629f58e9c43eb2314582",
                CaseImageGroupContract.digest(new CaseImageGroupContract.Manifest(scope, List.of(a, b))));
    }

    private static TradeMarketingImageCandidateService.GroupImage groupSelection(CaseImageGroupContract.Image image) {
        return new TradeMarketingImageCandidateService.GroupImage(image.candidateId(), image.imageUuid(),
                image.imageVersion(), image.imageHash(), image.previewSha256());
    }

    private TradeMarketingImageCandidateService.GroupReceipt freezeGroup(
            String id, TradeMarketingImageCandidateService.GroupRequest input) throws Exception {
        try (var signed = groupScope(HttpMethod.POST, json.writeValueAsString(input), "42", OPS)) {
            return ReflectionTestUtils.invokeMethod(groupService, "freezeImageGroup", id, input);
        }
    }

    private TradeMarketingImageCandidateService.GroupReceipt readGroup(String id, String group, String actor,
                                                                       List<String> ops) {
        try (var signed = groupScope(HttpMethod.GET, "", actor, ops)) {
            return ReflectionTestUtils.invokeMethod(groupService, "readImageGroup", id, group);
        }
    }

    private AuthzRequestScope.Scope groupScope(HttpMethod method, String body, String actor, List<String> ops) {
        // 验证真签名上下文，但夹具路径不暴露为 HTTP 接口。
        String path = "/marketing/_fixture/internal-case-image-group";
        var request = signed(method, path, body, actor, ops).buildRequest(new org.springframework.mock.web.MockServletContext());
        var binding = AuthzWireCodec.decodeBinding(request.getHeader(AuthzTransportHeaders.REQUEST_BINDING_HEADER));
        var response = AuthzWireCodec.decodeResponse(request.getHeader(AuthzTransportHeaders.RESPONSE_HEADER));
        return AuthzRequestScope.verifyAndOpen(response, binding, TOKEN, "marketing-content-service", method.name(),
                path, null, body.getBytes(StandardCharsets.UTF_8), Map.of("issuer", authority.getPublic()), Instant.now());
    }

    private CaseImageGroupContract.VerifiedImage groupPreview(String id, JsonNode receipt) throws Exception {
        var response = mvc.perform(signed(HttpMethod.GET, previewPath(id, receipt), "", "42", OPS))
                .andExpect(status().isOk()).andReturn().getResponse();
        assertEquals(id, receipt.path("draftId").asText());
        assertEquals("COMPLETED_CASE", receipt.path("marketingUse").asText());
        var scope = new CaseImageGroupContract.Scope(42, id, receipt.path("revision").asLong(),
                receipt.path("contentDigest").asText(), receipt.path("listingVersion").asText(),
                receipt.path("basisRef").asText());
        var image = new CaseImageGroupContract.Image(receipt.path("candidateId").asText(),
                receipt.path("imageUuid").asText(), receipt.path("imageVersion").asLong(),
                receipt.path("imageHash").asText(), response.getHeader("X-Marketing-Preview-SHA256"));
        return new CaseImageGroupContract.VerifiedImage(scope, image, response.getContentAsByteArray());
    }

    @Test
    void packetFailsClosedIfListingAccessOrImageEditionChangesAfterPreview() throws Exception {
        var draft = saved(post(body("packet-race", null, 0, "SHOWCASE", "listing-v5"), "42", OPS));
        String id = draft.path("draftId").asText();
        var image = candidateWithValidPng(draft, "packet-race-image");
        var shown = mvc.perform(signed(HttpMethod.GET, previewPath(id, image), "", "42", OPS))
                .andExpect(status().isOk()).andReturn().getResponse();
        String input = packetBody("freeze-race", image, shown.getHeader("X-Marketing-Preview-SHA256"));
        doThrow(new RagException(RagErrorCode.FORBIDDEN)).when(listings).checkMarketingCandidate(any(), any());
        mvc.perform(packet(id, input, "42")).andExpect(status().isForbidden());
        doAnswer(call -> {
            var exact = ((RagContextAuthorizedMarketingCandidateCheckRequest) call.getArgument(0)).input();
            return new ListingMarketingCandidatePage.Item(exact.listingRef(), "ON_SALE", exact.marketingUse(),
                    exact.expectedListingVersion(), Instant.EPOCH.toString(), exact.expectedBasisRef());
        }).when(listings).checkMarketingCandidate(any(), any());
        objectSource = key -> {
            jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=2,image_hash=? WHERE image_uuid=?",
                    "b".repeat(64), image.path("imageUuid").asText());
            return previewFixture.original();
        };
        mvc.perform(packet(id, input, "42")).andExpect(status().isConflict());
        assertEquals(0, count("marketing_trade_image_review_packet"));
    }

    @Test
    void parallelPacketSubmissionsCommitOneReceiptAndNeverApproveIt() throws Exception {
        var draft = saved(post(body("packet-dedup", null, 0, "SHOWCASE", "listing-v5"), "42", OPS));
        String id = draft.path("draftId").asText();
        var image = candidateWithValidPng(draft, "packet-dedup-image");
        var shown = mvc.perform(signed(HttpMethod.GET, previewPath(id, image), "", "42", OPS))
                .andExpect(status().isOk()).andReturn().getResponse();
        String input = packetBody("freeze-dedup", image, shown.getHeader("X-Marketing-Preview-SHA256"));
        var pool = Executors.newFixedThreadPool(2);
        var barrier = new CyclicBarrier(2);
        try {
            Callable<JsonNode> action = () -> {
                barrier.await(5, TimeUnit.SECONDS);
                return saved(packet(id, input, "42"));
            };
            var a = pool.submit(action);
            var b = pool.submit(action);
            assertEquals(a.get(12, TimeUnit.SECONDS), b.get(12, TimeUnit.SECONDS));
            mvc.perform(packet(id, packetBody("another-commit", image, shown.getHeader("X-Marketing-Preview-SHA256")), "42"))
                    .andExpect(status().isConflict());
            mvc.perform(submit(id, submitBody("cannot-dual-route", draft), "42", OPS)).andExpect(status().isConflict());
            assertEquals(1, count("marketing_trade_image_review_packet"));
            assertEquals(0, count("marketing_trade_draft_review"));
            assertEquals(0, count("marketing_trade_draft_decision"));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void exactImageUseIsBlockedAndActualFindingOnlyRequestsChanges() throws Exception {
        var draft = saved(post(body("finding-draft", null, 0, "SHOWCASE", "listing-v5"), "42", OPS));
        var frozen = freezeForFinding(draft, "finding");
        String id = draft.path("draftId").asText();
        String path = findingPath(frozen);
        var initial = saved(signed(HttpMethod.GET, path + "/use-status", "", "42", OPS));
        assertEquals("NO_APPLICABLE_PUBLICATION_RIGHT", initial.path("publicationStatus").asText());
        assertEquals("PENDING_DEIDENTIFICATION_REVIEW", initial.path("reviewStatus").asText());
        assertEquals(frozen.path("imageHash"), initial.path("imageHash"));
        assertEquals(frozen.path("previewSha256"), initial.path("previewSha256"));
        assertFalse(initial.path("publishable").asBoolean(true));
        var input = findingInput("record", frozen, "ADDRESS_OR_LOCATION");
        mvc.perform(signed(HttpMethod.GET, path + "/use-status", "", "43", REVIEW_OPS)).andExpect(status().isForbidden());
        mvc.perform(signed(HttpMethod.POST, path + "/findings", input, "42", OPS)).andExpect(status().isForbidden());
        mvc.perform(signed(HttpMethod.POST, path + "/findings", input, "43", REVIEW_OPS)).andExpect(status().isForbidden());
        mvc.perform(signed(HttpMethod.POST, path + "/findings", findingInput("fake", frozen, "APPROVE"), "42", REVIEW_OPS))
                .andExpect(status().isBadRequest());
        mvc.perform(signed(HttpMethod.POST, path + "/findings",
                input.replace(frozen.path("previewSha256").asText(), "a".repeat(64)), "42", REVIEW_OPS))
                .andExpect(status().isConflict());
        var receipt = saved(signed(HttpMethod.POST, path + "/findings", input, "42", REVIEW_OPS));
        assertEquals("ADDRESS_OR_LOCATION", receipt.path("reason").asText());
        assertTrue(receipt.path("remediation").asText().contains("门牌"));
        assertEquals("CHANGES_REQUESTED", receipt.path("reviewStatus").asText());
        assertFalse(receipt.path("publishable").asBoolean(true));
        var later = saved(signed(HttpMethod.GET, path + "/use-status", "", "42", OPS));
        assertEquals(receipt, later.path("finding"));
        assertEquals("NO_APPLICABLE_PUBLICATION_RIGHT", later.path("publicationStatus").asText());
        assertEquals("CHANGES_REQUESTED", later.path("reviewStatus").asText());
        saved(post(body("fix-finding", id, 1, "COMPLETED_CASE", "listing-v6"), "42", OPS));
        assertEquals(receipt, saved(signed(HttpMethod.POST, path + "/findings", input, "42", REVIEW_OPS)));
        mvc.perform(signed(HttpMethod.POST, path + "/findings", findingInput("other", frozen, "FACE_OR_CONTACT"),
                "42", REVIEW_OPS)).andExpect(status().isConflict());
        assertEquals(1, count("marketing_trade_image_finding"));
        assertEquals(0, count("marketing_trade_draft_decision"));
    }

    @Test
    void revokedListingAndEditionChangeBetweenChecksPreventAReportFromBecomingCurrent() throws Exception {
        var draft = saved(post(body("finding-race-draft", null, 0, "SHOWCASE", "listing-v5"), "42", OPS));
        var frozen = freezeForFinding(draft, "finding-race");
        String path = findingPath(frozen);
        String input = findingInput("inspect", frozen, "COMBINED_IDENTIFICATION_RISK");
        doThrow(new RagException(RagErrorCode.FORBIDDEN)).when(listings).checkMarketingCandidate(any(), any());
        mvc.perform(signed(HttpMethod.POST, path + "/findings", input, "42", REVIEW_OPS)).andExpect(status().isForbidden());
        doAnswer(call -> {
            jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=2,image_hash=? WHERE image_uuid=?",
                    "b".repeat(64), frozen.path("imageUuid").asText());
            var exact = ((RagContextAuthorizedMarketingCandidateCheckRequest) call.getArgument(0)).input();
            return new ListingMarketingCandidatePage.Item(exact.listingRef(), "ON_SALE", exact.marketingUse(),
                    exact.expectedListingVersion(), Instant.EPOCH.toString(), exact.expectedBasisRef());
        }).when(listings).checkMarketingCandidate(any(), any());
        mvc.perform(signed(HttpMethod.POST, path + "/findings", input, "42", REVIEW_OPS)).andExpect(status().isConflict());
        assertEquals(0, count("marketing_trade_image_finding"));
        assertFalse(saved(signed(HttpMethod.GET, path + "/use-status", "", "42", OPS))
                .path("publishable").asBoolean(true));
    }

    @Test
    void concurrentExactFindingReturnsOneOriginalReceiptWithoutApproval() throws Exception {
        var draft = saved(post(body("finding-concurrent-draft", null, 0, "SHOWCASE", "listing-v5"), "42", OPS));
        var frozen = freezeForFinding(draft, "finding-concurrent");
        String path = findingPath(frozen);
        String input = findingInput("inspect-concurrent", frozen, "USAGE_EVIDENCE_MISSING");
        var pool = Executors.newFixedThreadPool(2);
        var barrier = new CyclicBarrier(2);
        try {
            Callable<JsonNode> action = () -> {
                barrier.await(5, TimeUnit.SECONDS);
                return saved(signed(HttpMethod.POST, path + "/findings", input, "42", REVIEW_OPS));
            };
            var left = pool.submit(action);
            var right = pool.submit(action);
            assertEquals(left.get(12, TimeUnit.SECONDS), right.get(12, TimeUnit.SECONDS));
            assertEquals(1, count("marketing_trade_image_finding"));
            assertEquals(0, count("marketing_trade_draft_review"));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void exactManualImageConfirmationKeepsPublicationBlockedAndOldReceiptHistorical() throws Exception {
        var draft = saved(post(body("internal-draft", null, 0, "SHOWCASE", "listing-v5"), "42", OPS));
        var frozen = freezeForFinding(draft, "internal");
        String path = findingPath(frozen);
        String confirmed = internalInput("confirm-internal", frozen);
        mvc.perform(signed(HttpMethod.POST, path + "/internal-confirmation", confirmed, "42", OPS)).andExpect(status().isForbidden());
        mvc.perform(signed(HttpMethod.POST, path + "/internal-confirmation", confirmed, "43", REVIEW_OPS)).andExpect(status().isForbidden());
        mvc.perform(signed(HttpMethod.POST, path + "/internal-confirmation", confirmed.replace("true", "\"true\""), "42", REVIEW_OPS))
                .andExpect(status().isBadRequest());
        mvc.perform(signed(HttpMethod.POST, path + "/internal-confirmation", confirmed.replace("true", "false"), "42", REVIEW_OPS))
                .andExpect(status().isBadRequest());
        mvc.perform(signed(HttpMethod.POST, path + "/internal-confirmation",
                confirmed.replace(frozen.path("previewSha256").asText(), "a".repeat(64)), "42", REVIEW_OPS)).andExpect(status().isConflict());
        var entry = saved(signed(HttpMethod.POST, path + "/internal-confirmation", confirmed, "42", REVIEW_OPS));
        assertEquals("INTERNAL_DEIDENTIFICATION_CONFIRMED", entry.path("reviewStatus").asText());
        assertEquals(frozen.path("packetId"), entry.path("packetId"));
        assertEquals(frozen.path("previewSha256"), entry.path("previewSha256"));
        assertFalse(entry.path("publishable").asBoolean(true));
        var state = saved(signed(HttpMethod.GET, path + "/use-status", "", "42", OPS));
        assertEquals(entry, state.path("internalConfirmation"));
        assertEquals("NO_APPLICABLE_PUBLICATION_RIGHT", state.path("publicationStatus").asText());
        assertFalse(state.path("publishable").asBoolean(true));
        mvc.perform(signed(HttpMethod.POST, path + "/findings", findingInput("later", frozen, "FACE_OR_CONTACT"),
                "42", REVIEW_OPS)).andExpect(status().isConflict());
        var newDraft = saved(post(body("internal-next", draft.path("draftId").asText(), 1, "COMPLETED_CASE", "listing-v6"), "42", OPS));
        assertEquals(2, newDraft.path("revision").asInt());
        var cleanPacket = freezeForFinding(newDraft, "internal-replacement");
        var cleanState = saved(signed(HttpMethod.GET, findingPath(cleanPacket) + "/use-status", "", "42", OPS));
        assertEquals("PENDING_DEIDENTIFICATION_REVIEW", cleanState.path("reviewStatus").asText());
        assertFalse(cleanState.has("internalConfirmation"));
        assertEquals(entry, saved(signed(HttpMethod.POST, path + "/internal-confirmation", confirmed, "42", REVIEW_OPS)));
        mvc.perform(signed(HttpMethod.POST, path + "/internal-confirmation", internalInput("old-again", frozen),
                "42", REVIEW_OPS)).andExpect(status().isConflict());
        var caseReceipt = saved(signed(HttpMethod.POST, findingPath(cleanPacket) + "/internal-confirmation",
                internalInput("confirm-case-independently", cleanPacket), "42", REVIEW_OPS));
        assertEquals(2, caseReceipt.path("revision").asInt());
        assertNotEquals(entry.path("confirmationId"), caseReceipt.path("confirmationId"));
        assertFalse(caseReceipt.path("publishable").asBoolean(true));
        assertEquals(2, count("marketing_trade_image_internal_confirmation"));
        assertEquals(0, count("marketing_trade_image_finding"));
        assertTradeReviewWrites(0, 0);
    }

    @Test
    void internalConfirmationRefusesReturnedPacketInvalidSourceAndDamagedPreview() throws Exception {
        var draft = saved(post(body("internal-invalid", null, 0, "SHOWCASE", "listing-v5"), "42", OPS));
        var frozen = freezeForFinding(draft, "internal-validate");
        String path = findingPath(frozen);
        String input = internalInput("internal-refused", frozen);
        doThrow(new RagException(RagErrorCode.FORBIDDEN)).when(listings).checkMarketingCandidate(any(), any());
        mvc.perform(signed(HttpMethod.POST, path + "/internal-confirmation", input, "42", REVIEW_OPS)).andExpect(status().isForbidden());
        byte[] png = jdbc.queryForObject("SELECT preview_png FROM marketing_trade_image_review_packet WHERE packet_id=?",
                byte[].class, frozen.path("packetId").asText());
        jdbc.update("UPDATE marketing_trade_image_review_packet SET preview_png=? WHERE packet_id=?",
                new byte[png.length], frozen.path("packetId").asText());
        mvc.perform(signed(HttpMethod.POST, path + "/internal-confirmation", input, "42", REVIEW_OPS))
                .andExpect(status().isServiceUnavailable());
        jdbc.update("UPDATE marketing_trade_image_review_packet SET preview_png=? WHERE packet_id=?", png, frozen.path("packetId").asText());
        doAnswer(call -> {
            var exact = ((RagContextAuthorizedMarketingCandidateCheckRequest) call.getArgument(0)).input();
            return new ListingMarketingCandidatePage.Item(exact.listingRef(), "ON_SALE", exact.marketingUse(),
                    exact.expectedListingVersion(), Instant.EPOCH.toString(), exact.expectedBasisRef());
        }).when(listings).checkMarketingCandidate(any(), any());
        recordFinding(frozen, "returned-before-internal");
        mvc.perform(signed(HttpMethod.POST, path + "/internal-confirmation", input, "42", REVIEW_OPS)).andExpect(status().isConflict());
        assertEquals(0, count("marketing_trade_image_internal_confirmation"));
        assertEquals(1, count("marketing_trade_image_finding"));
        assertTradeReviewWrites(0, 0);
    }

    @Test
    void concurrentNegativeAndPositiveImageDecisionsCannotBothCommit() throws Exception {
        var draft = saved(post(body("internal-concurrent", null, 0, "SHOWCASE", "listing-v5"), "42", OPS));
        var frozen = freezeForFinding(draft, "internal-concurrent");
        String path = findingPath(frozen);
        var pool = Executors.newFixedThreadPool(2);
        var barrier = new CyclicBarrier(2);
        try {
            var positive = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return mvc.perform(signed(HttpMethod.POST, path + "/internal-confirmation", internalInput("confirm-race", frozen),
                        "42", REVIEW_OPS)).andReturn().getResponse().getStatus();
            });
            var negative = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return mvc.perform(signed(HttpMethod.POST, path + "/findings", findingInput("return-race", frozen, "FACE_OR_CONTACT"),
                        "42", REVIEW_OPS)).andReturn().getResponse().getStatus();
            });
            assertEquals(Set.of(200, 409), Set.of(positive.get(12, TimeUnit.SECONDS), negative.get(12, TimeUnit.SECONDS)));
            assertEquals(1, count("marketing_trade_image_finding") + count("marketing_trade_image_internal_confirmation"));
            assertTradeReviewWrites(0, 0);
        } finally {
            pool.shutdownNow();
        }
    }

    private String internalInput(String key, JsonNode packet) {
        return json.createObjectNode().put("requestId", key).put("previewSha256", packet.path("previewSha256").asText())
                .put("humanReviewedDeidentification", true).toString();
    }

    @Test
    void onlyOwnCurrentUnresolvedImagePacketsArePagedAndReloadWithoutWrites() throws Exception {
        var newest = queuePacket("queue-newest");
        var older = queuePacket("queue-older");
        var returned = queuePacket("queue-returned");
        var confirmed = queuePacket("queue-confirmed");
        var replacedDraft = queuePacket("queue-replaced-draft");
        var replacedImage = queuePacket("queue-replaced-image");
        long order = 8;
        for (var row : List.of(returned, confirmed, replacedDraft, replacedImage, newest, older)) {
            jdbc.update("UPDATE marketing_trade_image_review_packet SET saved_ms=? WHERE packet_id=?", order--,
                    row.path("packetId").asText());
        }
        recordFinding(returned, "queue-return");
        saved(signed(HttpMethod.POST, findingPath(confirmed) + "/internal-confirmation", internalInput("queue-confirm", confirmed),
                "42", REVIEW_OPS));
        saved(post(body("queue-new-revision", replacedDraft.path("draftId").asText(), 1, "COMPLETED_CASE", "listing-v6"), "42", OPS));
        jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=2,image_hash=? WHERE image_uuid=?",
                "b".repeat(64), replacedImage.path("imageUuid").asText());
        mvc.perform(pendingImages("42", OPS, 1, 1)).andExpect(status().isForbidden());
        mvc.perform(pendingImages("42", REVIEW_OPS, 1, 51)).andExpect(status().isBadRequest());
        assertTrue(saved(pendingImages("43", REVIEW_OPS, 1, 1)).path("items").isEmpty());
        var first = saved(pendingImages("42", REVIEW_OPS, 1, 1));
        var second = saved(pendingImages("42", REVIEW_OPS, 2, 1));
        assertEquals(1, first.path("items").size());
        assertTrue(first.path("hasMore").asBoolean());
        assertEquals(1, second.path("items").size());
        assertFalse(second.path("hasMore").asBoolean());
        var row = first.at("/items/0");
        assertEquals(newest.path("packetId"), row.path("packetId"));
        assertEquals(older.path("packetId"), second.at("/items/0/packetId"));
        assertEquals("TRADE_IMAGE_PACKET", row.path("kind").asText());
        assertFalse(row.has("imageUuid"));
        assertFalse(row.has("candidateId"));
        assertFalse(row.has("previewSha256"));
        assertFalse(row.path("publishable").asBoolean(true));
        assertEquals(first, saved(pendingImages("42", REVIEW_OPS, 1, 1)));

        var stored = saved(signed(HttpMethod.GET, row.path("packetPath").asText(), "", "42", OPS));
        assertEquals(newest.path("packetId"), stored.path("packetId"));
        var preview = mvc.perform(signed(HttpMethod.GET, row.path("previewPath").asText(), "", "42", OPS))
                .andExpect(status().isOk()).andReturn().getResponse();
        assertEquals(stored.path("previewSha256").asText(), preview.getHeader("X-Marketing-Preview-SHA256"));
        assertEquals("READY_FOR_INTERNAL_REVIEW",
                saved(signed(HttpMethod.GET, row.path("readinessPath").asText(), "", "42", REVIEW_OPS)).path("status").asText());
        mvc.perform(signed(HttpMethod.GET, row.path("readinessPath").asText(), "", "43", REVIEW_OPS)).andExpect(status().isForbidden());
        mvc.perform(signed(HttpMethod.GET, findingPath(confirmed) + "/readiness", "", "42", REVIEW_OPS)).andExpect(status().isConflict());
        assertEquals("INTERNAL_DEIDENTIFICATION_CONFIRMED",
                saved(signed(HttpMethod.GET, findingPath(confirmed) + "/use-status", "", "42", OPS)).path("reviewStatus").asText());
        assertEquals("CHANGES_REQUESTED",
                saved(signed(HttpMethod.GET, findingPath(returned) + "/use-status", "", "42", OPS)).path("reviewStatus").asText());
        assertEquals(6, count("marketing_trade_image_review_packet"));
        assertEquals(1, count("marketing_trade_image_finding"));
        assertEquals(1, count("marketing_trade_image_internal_confirmation"));
        assertTradeReviewWrites(0, 0);
    }

    @Test
    void handoffInventoryCombinesOnlyOwnCurrentPendingReviewsWithoutSkippingOnClose() throws Exception {
        var activeText = saved(post(body("inventory-active-text", null, 0, "SHOWCASE", "listing-v5"), "42", OPS));
        var activeReview = queued(activeText, "inventory-review-active", "42");
        var activeImage = queuePacket("inventory-active-image");
        var obsoleteText = saved(post(body("inventory-old-text", null, 0, "SHOWCASE", "listing-v5"), "42", OPS));
        queued(obsoleteText, "inventory-review-obsolete", "42");
        saved(post(body("inventory-update-text", obsoleteText.path("draftId").asText(), 1, "COMPLETED_CASE", "listing-v6"), "42", OPS));
        var closedText = saved(post(body("inventory-closed-text", null, 0, "SHOWCASE", "listing-v5"), "42", OPS));
        var closedReview = queued(closedText, "inventory-review-closed", "42");
        saved(decide(closedText.path("draftId").asText(), decisionBody("inventory-decision", closedReview,
                "REQUEST_CHANGES"), "42", REVIEW_OPS));
        var staleImage = queuePacket("inventory-stale-image");
        jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=2 WHERE image_uuid=?",
                staleImage.path("imageUuid").asText());
        var closedImage = queuePacket("inventory-closed-image");
        saved(signed(HttpMethod.POST, findingPath(closedImage) + "/internal-confirmation",
                internalInput("inventory-confirmed", closedImage), "42", REVIEW_OPS));
        var foreign = saved(post(body("inventory-other-owner", null, 0, "SHOWCASE", "listing-v5"), "43", OPS));
        var foreignReview = queued(foreign, "inventory-other-owner-review", "43");

        clearInvocations(listings);
        var first = saved(pendingInventory("42", REVIEW_OPS, null, 1));
        var row = first.at("/items/0");
        assertEquals(activeImage.path("packetId"), row.path("workRef"));
        assertEquals(activeImage.path("draftId"), row.path("draftId"));
        assertEquals("TRADE_IMAGE_PACKET", row.path("kind").asText());
        assertEquals("PENDING_DEIDENTIFICATION_REVIEW", row.path("state").asText());
        assertEquals(1, row.path("revision").asInt());
        var actualFields = new java.util.HashSet<String>();
        row.fieldNames().forEachRemaining(actualFields::add);
        assertEquals(Set.of("workRef", "draftId", "kind", "state", "revision"), actualFields);
        assertTrue(first.path("hasMore").asBoolean());
        String cursor = first.path("nextAfter").asText();
        assertEquals(row.path("workRef").asText(), cursor);
        assertEquals(first, saved(pendingInventory("42", REVIEW_OPS, null, 1)));
        var second = saved(pendingInventory("42", REVIEW_OPS, cursor, 1));
        assertEquals(activeReview.path("reviewId"), second.at("/items/0/workRef"));
        assertEquals("PENDING_REVIEW", second.at("/items/0/state").asText());
        assertFalse(second.path("hasMore").asBoolean(true));
        assertFalse(second.has("nextAfter"));
        assertEquals(0, saved(pendingInventory("42", REVIEW_OPS, activeReview.path("reviewId").asText(), 1)).path("items").size());
        assertEquals(foreignReview.path("reviewId"), saved(pendingInventory("43", REVIEW_OPS, null, 50)).at("/items/0/workRef"));
        mvc.perform(pendingInventory("42", OPS, null, 1)).andExpect(status().isForbidden());
        mvc.perform(pendingInventory("42", List.of("marketing.draft.write.own", "marketing.draft.review.own"), null, 1))
                .andExpect(status().isForbidden());
        mvc.perform(pendingInventory("42", REVIEW_OPS, "wrong", 1)).andExpect(status().isBadRequest());
        mvc.perform(pendingInventory("42", REVIEW_OPS, null, 51)).andExpect(status().isBadRequest());
        assertEquals(4, count("marketing_trade_draft_review"));
        assertEquals(1, count("marketing_trade_draft_decision"));
        assertEquals(3, count("marketing_trade_image_review_packet"));
        assertEquals(0, count("marketing_trade_image_finding"));
        verify(listings, never()).checkMarketingCandidate(any(), any());

        recordFinding(activeImage, "inventory-close-before-next-page");
        assertEquals(second, saved(pendingInventory("42", REVIEW_OPS, cursor, 1)));
        assertEquals(second, saved(pendingInventory("42", REVIEW_OPS, null, 1)));
    }

    @Test
    void openDraftInventoryKeepsAuthoringAndReturnsWithoutRecountingSupersededRevisions() throws Exception {
        var unsent = saved(post(body("open-unsent", null, 0, "SHOWCASE", "listing-v5"), "42", OPS));
        var reviewing = saved(post(body("open-reviewing", null, 0, "SHOWCASE", "listing-v5"), "42", OPS));
        var textPending = queued(reviewing, "open-submit", "42");
        var textReturned = saved(post(body("open-text-returned", null, 0, "SHOWCASE", "listing-v5"), "42", OPS));
        var returnedText = queued(textReturned, "open-text-submit", "42");
        saved(decide(textReturned.path("draftId").asText(), decisionBody("open-text-return", returnedText,
                "REQUEST_CHANGES"), "42", REVIEW_OPS));
        var closed = saved(post(body("open-approved", null, 0, "SHOWCASE", "listing-v5"), "42", OPS));
        var approved = queued(closed, "open-submit-approved", "42");
        saved(decide(closed.path("draftId").asText(), decisionBody("open-approve", approved,
                "APPROVE_INTERNAL"), "42", REVIEW_OPS));
        var graphicPending = queuePacket("open-image-pending");
        var graphicReturned = queuePacket("open-image-returned");
        var finding = recordFinding(graphicReturned, "open-image-finding");
        var graphicConfirmed = queuePacket("open-image-confirmed");
        saved(signed(HttpMethod.POST, findingPath(graphicConfirmed) + "/internal-confirmation",
                internalInput("open-internal", graphicConfirmed), "42", REVIEW_OPS));
        var staleImage = queuePacket("open-image-stale");
        jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=2 WHERE image_uuid=?",
                staleImage.path("imageUuid").asText());
        var foreign = saved(post(body("open-foreign", null, 0, "SHOWCASE", "listing-v5"), "43", OPS));

        clearInvocations(listings);
        var first = saved(openDrafts("42", REVIEW_OPS, null, 2));
        assertEquals("OWNED_TRADE_DRAFTS_CURRENT_VIEW", first.path("scope").asText());
        assertTrue(first.path("hasMore").asBoolean());
        var all = new java.util.ArrayList<JsonNode>();
        JsonNode page = first;
        for (int pages = 0; pages < 6; pages++) {
            page.path("items").forEach(all::add);
            if (!page.path("hasMore").asBoolean()) break;
            page = saved(openDrafts("42", REVIEW_OPS, page.path("nextAfter").asText(), 2));
        }
        assertFalse(page.path("hasMore").asBoolean());
        assertFalse(page.has("nextAfter"));
        assertEquals(6, all.size());
        var states = new java.util.HashMap<String, String>();
        for (var row : all) {
            var fields = new java.util.HashSet<String>();
            row.fieldNames().forEachRemaining(fields::add);
            assertEquals(Set.of("draftId", "revision", "kind", "state"), fields);
            assertEquals(1, row.path("revision").intValue());
            assertEquals("TRADE_MARKETING_DRAFT", row.path("kind").asText());
            assertNull(states.put(row.path("draftId").asText(), row.path("state").asText()));
        }
        assertEquals(Map.of(unsent.path("draftId").asText(), "UNSUBMITTED",
                reviewing.path("draftId").asText(), "PENDING_REVIEW",
                textReturned.path("draftId").asText(), "CHANGES_REQUESTED",
                graphicPending.path("draftId").asText(), "PENDING_REVIEW",
                graphicReturned.path("draftId").asText(), "CHANGES_REQUESTED",
                staleImage.path("draftId").asText(), "SOURCE_RECHECK_REQUIRED"), states);
        var cut = TradeMarketingDraftRecoveryService.readHandoffDrafts(jdbc, 42, 10);
        assertEquals(states.keySet(), cut.stream().map(TradeMarketingDraftRecoveryService.HandoffDraft::draftId)
                .collect(java.util.stream.Collectors.toSet()));
        assertEquals(6, cut.size());
        var receipts = cut.stream().filter(row -> row.pending() != null)
                .collect(java.util.stream.Collectors.toMap(TradeMarketingDraftRecoveryService.HandoffDraft::draftId,
                        TradeMarketingDraftRecoveryService.HandoffDraft::pending));
        assertEquals(Set.of(reviewing.path("draftId").asText(), graphicPending.path("draftId").asText()), receipts.keySet());
        assertEquals(new TradeMarketingDraftRecoveryService.HandoffReview("TRADE_DRAFT_TEXT_REVIEW",
                textPending.path("reviewId").asText(), 1, reviewing.path("contentDigest").asText()),
                receipts.get(reviewing.path("draftId").asText()));
        assertEquals(new TradeMarketingDraftRecoveryService.HandoffReview("TRADE_IMAGE_PACKET",
                graphicPending.path("packetId").asText(), 1, graphicPending.path("previewSha256").asText()),
                receipts.get(graphicPending.path("draftId").asText()));
        assertEquals(AuthzErrorCode.CONTEXT_CONFLICT, assertThrows(AuthzException.class,
                () -> TradeMarketingDraftRecoveryService.readHandoffDrafts(jdbc, 42, 5)).code());
        assertEquals(first, saved(openDrafts("42", REVIEW_OPS, null, 2)));
        assertEquals(foreign.path("draftId"), saved(openDrafts("43", REVIEW_OPS, null, 50)).at("/items/0/draftId"));
        mvc.perform(openDrafts("42", OPS, null, 1)).andExpect(status().isForbidden());
        mvc.perform(openDrafts("42", REVIEW_OPS, "mtr-123", 1)).andExpect(status().isBadRequest());
        mvc.perform(openDrafts("42", REVIEW_OPS, null, 51)).andExpect(status().isBadRequest());
        assertEquals(3, count("marketing_trade_draft_review"));
        assertEquals(2, count("marketing_trade_draft_decision"));
        assertEquals(4, count("marketing_trade_image_review_packet"));
        assertEquals(1, count("marketing_trade_image_finding"));
        assertEquals(1, count("marketing_trade_image_internal_confirmation"));
        verify(listings, never()).checkMarketingCandidate(any(), any());

        var corrected = saved(signed(HttpMethod.POST, findingPath(graphicReturned) + "/revisions",
                correctionBody("open-correct-image", finding.path("findingId").asText()), "42", OPS));
        var textCorrected = saved(post(body("open-correct-text", textReturned.path("draftId").asText(), 1,
                "SHOWCASE", "listing-v5"), "42", OPS));
        var after = saved(openDrafts("42", REVIEW_OPS, null, 50)).path("items");
        assertEquals(6, after.size());
        for (var active : List.of(corrected, textCorrected)) {
            var matches = after.valueStream().filter(row -> row.path("draftId").equals(active.path("draftId"))).toList();
            assertEquals(1, matches.size());
            assertEquals(2, matches.get(0).path("revision").intValue());
            assertEquals("UNSUBMITTED", matches.get(0).path("state").asText());
        }
        var revised = TradeMarketingDraftRecoveryService.readHandoffDrafts(jdbc, 42, 10);
        assertNotEquals(cut, revised);
        assertEquals(6, revised.size());
        for (var active : List.of(corrected, textCorrected)) {
            var row = revised.stream().filter(i -> i.draftId().equals(active.path("draftId").asText()))
                    .findFirst().orElseThrow();
            assertEquals(2, row.revision());
            assertNull(row.pending());
        }
        jdbc.update("UPDATE marketing_trade_draft SET current_revision=999 WHERE draft_id=?", unsent.path("draftId").asText());
        assertEquals(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE, assertThrows(AuthzException.class,
                () -> TradeMarketingDraftRecoveryService.readHandoffDrafts(jdbc, 42, 10)).code());
    }

    private MockHttpServletRequestBuilder openDrafts(String actor, List<String> operations, String after, int limit) {
        return signed(HttpMethod.GET, PATH + "/handoff-inventory/open-drafts", "", actor, operations,
                "limit=" + limit + (after == null ? "" : "&after=" + after));
    }

    @Test
    void unavailableInventoryCannotLookLikeNoOpenWork() throws Exception {
        jdbc.execute("ALTER TABLE marketing_trade_image_finding RENAME TO unavailable_trade_image_findings");
        mvc.perform(pendingInventory("42", REVIEW_OPS, null, 20)).andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.items").doesNotExist());
        mvc.perform(openDrafts("42", REVIEW_OPS, null, 20)).andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.items").doesNotExist());
    }

    private MockHttpServletRequestBuilder pendingInventory(String actor, List<String> operations, String after, int limit) {
        return signed(HttpMethod.GET, PATH + "/handoff-inventory/pending-reviews", "", actor, operations,
                "limit=" + limit + (after == null ? "" : "&after=" + after));
    }

    @Test
    void openingImageQueueItemRechecksSourceAndRejectsABasisOrImageThatChanges() throws Exception {
        var packet = queuePacket("queue-stale-live");
        var readiness = findingPath(packet) + "/readiness";
        doThrow(new RagException(RagErrorCode.SOURCE_VERSION_CONFLICT)).when(listings).checkMarketingCandidate(any(), any());
        assertEquals(packet.path("packetId"), saved(pendingImages("42", REVIEW_OPS, 1, 20)).at("/items/0/packetId"));
        mvc.perform(signed(HttpMethod.GET, readiness, "", "42", REVIEW_OPS)).andExpect(status().isConflict());
        doAnswer(call -> {
            jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=2,image_hash=? WHERE image_uuid=?",
                    "b".repeat(64), packet.path("imageUuid").asText());
            var exact = ((RagContextAuthorizedMarketingCandidateCheckRequest) call.getArgument(0)).input();
            return new ListingMarketingCandidatePage.Item(exact.listingRef(), "ON_SALE", exact.marketingUse(),
                    exact.expectedListingVersion(), Instant.EPOCH.toString(), exact.expectedBasisRef());
        }).when(listings).checkMarketingCandidate(any(), any());
        mvc.perform(signed(HttpMethod.GET, readiness, "", "42", REVIEW_OPS)).andExpect(status().isConflict());
        assertTrue(saved(pendingImages("42", REVIEW_OPS, 1, 20)).path("items").isEmpty());
        assertEquals(1, count("marketing_trade_image_review_packet"));
        assertEquals(0, count("marketing_trade_image_finding"));
        assertEquals(0, count("marketing_trade_image_internal_confirmation"));
        assertTradeReviewWrites(0, 0);
    }

    @Test
    void expiredImageCanBeReplacedByAnotherOwnTrustedImageWithoutInheritingApproval() throws Exception {
        var draft = saved(post(body("replace-draft", null, 0, "COMPLETED_CASE", "listing-v5"), "42", OPS));
        var packet = freezeForFinding(draft, "replace-old");
        String base = findingPath(packet);
        var oldDecision = saved(signed(HttpMethod.POST, base + "/internal-confirmation", internalInput("replace-old-ok", packet),
                "42", REVIEW_OPS));
        var oldPreview = mvc.perform(signed(HttpMethod.GET, base + "/preview", "", "42", OPS)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();

        var alternativePixels = new java.awt.image.BufferedImage(640, 400, java.awt.image.BufferedImage.TYPE_INT_RGB);
        var graphics = alternativePixels.createGraphics();
        try {
            graphics.setColor(java.awt.Color.ORANGE);
            graphics.fillRect(30, 40, 260, 200);
        } finally {
            graphics.dispose();
        }
        byte[] alternativeBytes;
        try (var out = new java.io.ByteArrayOutputStream()) {
            javax.imageio.ImageIO.write(alternativePixels, "png", out);
            alternativeBytes = out.toByteArray();
        }
        String hash = AuthzCanonicalHash.bodyHash(alternativeBytes);
        String replacement = admitWorkerImage(10, hash);
        objectSource = key -> key.contains("/" + replacement + "/") ? alternativeBytes : previewFixture.original();
        String optionsPath = base + "/replacement-options";
        var current = saved(signed(HttpMethod.GET, optionsPath, "", "42", OPS));
        assertEquals("CURRENT_IMAGE", current.path("status").asText());
        assertTrue(current.path("items").isEmpty());
        assertFalse(current.has("saveCandidate"));

        image(43, null, 10L, 1);
        image(42, null, 11L, 1);
        image(42, oldDraft(), 10L, 1);
        image(42, null, 10L, 0);
        image(42, null, 10L, 2);
        jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=2,image_hash=? WHERE image_uuid=?",
                "b".repeat(64), packet.path("imageUuid").asText());
        mvc.perform(signed(HttpMethod.GET, optionsPath, "", "43", OPS)).andExpect(status().isForbidden());
        mvc.perform(signed(HttpMethod.GET, optionsPath, "", "42", OPS, "page=1&pageSize=51")).andExpect(status().isBadRequest());
        var choices = saved(signed(HttpMethod.GET, optionsPath, "", "42", OPS, "page=1&pageSize=1"));
        assertEquals("RESELECT_IMAGE", choices.path("status").asText());
        assertEquals(packet.path("packetId"), choices.path("originalPacketId"));
        assertEquals(1, choices.path("expectedDraftRevision").asInt());
        assertFalse(choices.path("hasMore").asBoolean());
        assertEquals(1, choices.path("items").size());
        assertEquals(replacement, choices.at("/items/0/imageUuid").asText());
        assertEquals(hash, choices.at("/items/0/imageHash").asText());
        assertEquals(1, choices.at("/items/0/imageVersion").asInt());
        assertEquals("AI 示意图", choices.at("/items/0/label").asText());
        assertEquals(choices, saved(signed(HttpMethod.GET, optionsPath, "", "42", OPS, "page=1&pageSize=1")));
        assertEquals(1, count("marketing_trade_draft_revision"));
        assertEquals(1, count("marketing_trade_image_review_packet"));
        assertEquals(1, count("marketing_trade_image_internal_confirmation"));

        String id = draft.path("draftId").asText();
        String update = json.createObjectNode().put("requestId", "replace-clean-draft").put("draftId", id)
                .put("expectedRevision", 1).set("candidate", choices.path("saveCandidate")).toString();
        var next = saved(signed(HttpMethod.POST, choices.path("saveDraftPath").asText(), update, "42", OPS));
        assertEquals(next, saved(post(update, "42", OPS)));
        assertEquals(2, next.path("revision").asInt());
        assertFalse(next.has("imageUuid"));
        mvc.perform(signed(HttpMethod.GET, optionsPath, "", "42", OPS)).andExpect(status().isConflict());
        var item = saved(nominate(id, nomination("replace-new-image", next, replacement, "COMPLETED_CASE")
                .replace("a".repeat(64), hash), "42"));
        var newPreview = mvc.perform(signed(HttpMethod.GET, previewPath(id, item), "", "42", OPS))
                .andExpect(status().isOk()).andReturn().getResponse();
        assertNotEquals(packet.path("previewSha256").asText(), newPreview.getHeader("X-Marketing-Preview-SHA256"));
        String freeze = packetBody("replace-new-packet", item, newPreview.getHeader("X-Marketing-Preview-SHA256"));
        var nextPacket = saved(packet(id, freeze, "42"));
        assertEquals(nextPacket, saved(packet(id, freeze, "42")));
        assertNotEquals(packet.path("packetId"), nextPacket.path("packetId"));
        var nextStatus = saved(signed(HttpMethod.GET, findingPath(nextPacket) + "/use-status", "", "42", OPS));
        assertEquals("PENDING_DEIDENTIFICATION_REVIEW", nextStatus.path("reviewStatus").asText());
        assertFalse(nextStatus.has("internalConfirmation"));
        assertFalse(nextStatus.path("publishable").asBoolean(true));
        assertEquals(oldDecision, saved(signed(HttpMethod.GET, base + "/use-status", "", "42", OPS)).path("internalConfirmation"));
        assertArrayEquals(oldPreview, mvc.perform(signed(HttpMethod.GET, base + "/preview", "", "42", OPS))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
        assertEquals(2, count("marketing_trade_image_review_packet"));
        assertEquals(1, count("marketing_trade_image_internal_confirmation"));
        assertTradeReviewWrites(0, 0);
    }

    @Test
    void staleOrUnauthorizedTransactionSourceCannotReturnReplacementImages() throws Exception {
        var packet = queuePacket("replace-stale-source");
        admitWorkerImage(10, previewFixture.hash());
        jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=2,image_hash=? WHERE image_uuid=?",
                "b".repeat(64), packet.path("imageUuid").asText());
        String path = findingPath(packet) + "/replacement-options";
        doThrow(new RagException(RagErrorCode.SOURCE_VERSION_CONFLICT)).when(listings).checkMarketingCandidate(any(), any());
        mvc.perform(signed(HttpMethod.GET, path, "", "42", OPS)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.data.items").doesNotExist());
        doThrow(new RagException(RagErrorCode.FORBIDDEN)).when(listings).checkMarketingCandidate(any(), any());
        mvc.perform(signed(HttpMethod.GET, path, "", "42", OPS)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.data.items").doesNotExist());
        assertEquals(1, count("marketing_trade_draft_revision"));
        assertEquals(1, count("marketing_trade_image_review_packet"));
        assertTradeReviewWrites(0, 0);
    }

    private JsonNode queuePacket(String key) throws Exception {
        return freezeForFinding(saved(post(body(key + "-draft", null, 0, "SHOWCASE", "listing-v5"), "42", OPS)), key);
    }

    private MockHttpServletRequestBuilder pendingImages(String actor, List<String> operations, int page, int pageSize) {
        return signed(HttpMethod.GET, PATH + "/image-review-packets/pending", "", actor,
                operations, "page=" + page + "&pageSize=" + pageSize);
    }

    private JsonNode freezeForFinding(JsonNode draft, String key) throws Exception {
        return freezeForFinding(draft, key, "42");
    }

    private JsonNode freezeForFinding(JsonNode draft, String key, String actor) throws Exception {
        String id = draft.path("draftId").asText();
        var image = admitWorkerImage(draft.at("/listingRef/sourceId").asLong(), previewFixture.hash(), actor);
        var candidate = saved(nominate(id, nomination(key + "-candidate", draft, image, draft.path("marketingUse").asText())
                .replace("a".repeat(64), previewFixture.hash()), actor));
        var shown = mvc.perform(signed(HttpMethod.GET, previewPath(id, candidate), "", actor, OPS))
                .andExpect(status().isOk()).andReturn().getResponse();
        return saved(packet(id, packetBody(key + "-packet", candidate, shown.getHeader("X-Marketing-Preview-SHA256")), actor));
    }

    @Test
    void replacementCaseRequiresNewFrozenImageAndFinalReviewBeforeSingleBrokerAck() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(Boolean.getBoolean("replacementCaseMqRehearsal"));
        String namesrv = System.getProperty("publicationMqTestNamesrv", "");
        String topic = System.getProperty("publicationMqTestTopic", "");
        assertTrue(namesrv.matches("127[.]0[.]0[.]1:[0-9]{4,5}"));
        assertTrue(topic.matches("bk-marketing-publication-it-[A-Za-z0-9_-]{1,65}"));
        var count = new AtomicInteger();
        var producer = new RocketMqPublicationConfiguration().publicationMqProducer(namesrv, "test-case-replace-" + UUID.randomUUID());
        var consumer = new org.apache.rocketmq.client.consumer.DefaultMQPullConsumer("test-case-replace-read-" + UUID.randomUUID());
        consumer.setNamesrvAddr(namesrv);
        consumer.setVipChannelEnabled(false);
        consumer.setBrokerSuspendMaxTimeMillis(1000);
        consumer.setConsumerTimeoutMillisWhenSuspend(3000);
        producer.start();
        try {
            consumer.start();
            var queues = consumer.fetchSubscribeMessageQueues(topic);
            assertEquals(1, queues.size());
            var queue = queues.iterator().next();
            assertEquals(0L, consumer.maxOffset(queue));
            caseAccounts("42");
            caseProbes.addBean("replacementRealQueue", new RocketMqPublicationQueue(null, null, json,
                    java.time.Clock.systemUTC(), topic, (message, timeout) -> {
                        count.incrementAndGet();
                        return producer.send(message, timeout);
                    }));
            caseProbes.addBean("registeredCaseRightsVerifier", registeredCaseRights);
            var draft = saved(post(body("replace-send-original", null, 0, "COMPLETED_CASE", "listing-v6"), "42", OPS));
            String id = draft.path("draftId").asText();
            var old = freezeForFinding(draft, "replace-send-old");
            var original = approveReplacementCase(old, "replace-old", null);
            casePreparation(CASE_PREP, original.send().deepCopy().remove(List.of("requestId", "confirmFirstSend")), "42", 200);

            // 从同一已办结依据显式保存新修订，然后独立选择一张不同字节、不同 UUID 的本人图。
            var next = saved(post(body("replace-send-revise", id, 1, "COMPLETED_CASE", "listing-v6"), "42", OPS));
            assertEquals(2, next.path("revision").asInt());
            assertEquals(draft.path("basisRef"), next.path("basisRef"));
            var pixels = new java.awt.image.BufferedImage(600, 400, java.awt.image.BufferedImage.TYPE_INT_RGB);
            var painter = pixels.createGraphics();
            try {
                painter.setColor(java.awt.Color.CYAN);
                painter.fillRect(15, 20, 280, 220);
            } finally {
                painter.dispose();
            }
            var bytes = new java.io.ByteArrayOutputStream();
            assertTrue(javax.imageio.ImageIO.write(pixels, "png", bytes));
            byte[] replacement = bytes.toByteArray();
            String hash = AuthzCanonicalHash.bodyHash(replacement);
            String image = admitWorkerImage(next.at("/listingRef/sourceId").asLong(), hash, "42");
            objectSource = key -> key.contains("/" + image + "/") ? replacement : previewFixture.original();
            var candidate = saved(nominate(id, nomination("replace-send-new-pick", next, image, "COMPLETED_CASE")
                    .replace("a".repeat(64), hash), "42"));
            var preview = mvc.perform(signed(HttpMethod.GET, previewPath(id, candidate), "", "42", OPS))
                    .andExpect(status().isOk()).andReturn().getResponse();
            var current = saved(packet(id, packetBody("replace-send-new-package", candidate,
                    preview.getHeader("X-Marketing-Preview-SHA256")), "42"));
            assertNotEquals(old.path("imageUuid"), current.path("imageUuid"));
            assertNotEquals(old.path("previewSha256"), current.path("previewSha256"));

            // 用旧确认点原包或把旧终审套给新包，均不写尝试，也不触碰队列。
            casePreparation(CASE_MQ, original.send(), "42", 403);
            var switched = original.send().deepCopy();
            switched.set("target", replacementTarget(current));
            casePreparation(CASE_MQ, switched, "42", 403);
            var approved = approveReplacementCase(current, "replace-new", original);
            casePreparation(CASE_MQ, approved.send().deepCopy().put("confirmFirstSend", false), "42", 400);
            assertEquals(0, count.get());
            assertEquals(0, count("marketing_publication_delivery_attempt"));
            assertEquals(0L, consumer.maxOffset(queue));

            var receipt = saved(caseSigned(HttpMethod.POST, CASE_MQ, approved.send().toString(), "42", PUBLISH, DEPARTMENT));
            assertEquals("ENQUEUED", receipt.path("status").asText());
            assertFalse(receipt.path("externalPublished").asBoolean(true));
            assertEquals(receipt, saved(caseSigned(HttpMethod.POST, CASE_MQ, approved.send().toString(), "42", PUBLISH, DEPARTMENT)));
            casePreparation(CASE_MQ, approved.send().deepCopy().put("requestId", "replace-confirm-repeat-new-key"), "42", 409);
            assertEquals(1, count.get());
            assertEquals(1, count("marketing_publication_delivery_attempt"));
            assertEquals(1L, consumer.maxOffset(queue));
            var messages = consumer.pullBlockIfNotFound(queue, "*", 0, 10).getMsgFoundList();
            assertEquals(1, messages.size());
            var message = messages.get(0);
            assertEquals(receipt.path("queueMessageKey").asText(), message.getKeys());
            var event = json.readTree(message.getBody());
            assertEquals(approved.send().path("decisionId"), event.path("approvalId"));
            assertEquals(current.path("packetId"), event.at("/caseRef/packetId"));
            assertEquals(current.path("previewSha256"), event.at("/caseRef/previewSha256"));
            assertEquals(2, event.at("/caseRef/revision").asInt());
            assertEquals(image, event.at("/image/assetId").asText());
            assertEquals(hash, event.at("/image/contentHash").asText());
            assertEquals(2, count("marketing_case_final_approval"));
            assertEquals(old.path("previewSha256").asText(), jdbc.queryForObject(
                    "SELECT preview_hash FROM marketing_case_final_approval WHERE decision_id=?", String.class,
                    original.send().path("decisionId").asText()));
            System.out.println("REPLACEMENT_CASE_ROCKETMQ_ACK_READBACK_OK");
        } finally {
            consumer.shutdown();
            producer.shutdown();
        }
    }

    @Test
    void exportSyntheticCaseForPackagedGatewayAuthRehearsal() throws Exception {
        String raw = System.getProperty("packagedCaseFixtureDir", "");
        org.junit.jupiter.api.Assumptions.assumeFalse(raw.isBlank());
        var dir = Path.of(raw);
        assertTrue(dir.isAbsolute() && Files.isDirectory(dir));
        String owner = "103";
        caseAccounts(owner);
        jdbc.update("DELETE FROM marketing_department_channel_grant WHERE actor_user_id=777");
        // 同部门无分派、异部门有分派、仅有分派无审核角色，分别保留独立反例。
        for (long reviewer : new long[]{102, 104}) {
            jdbc.update("INSERT INTO marketing_department_channel_grant"
                    + "(account_id,actor_user_id,operation,binding_version,active,assigned_by)"
                    + " VALUES (7,?,'RIGHTS_REVIEW',1,1,1)", reviewer);
        }
        var draft = saved(post(body("packaged-case-rights", null, 0, "COMPLETED_CASE", "listing-v6"), owner, OPS));
        var packet = freezeForFinding(draft, "packaged-case-rights", owner);
        saved(signed(HttpMethod.POST, findingPath(packet) + "/internal-confirmation",
                internalInput("packaged-case-deidentified", packet), owner, REVIEW_OPS));
        assertEquals(0, count("marketing_case_body_right"));
        assertEquals(0, count("marketing_publication_right"));
        var target = replacementTarget(packet);
        // 只导出本测试刚创建的合成台账，不读取已运行的服务或环境数据。
        Files.writeString(dir.resolve("fixture.sql"), String.join("\n", jdbc.queryForList("SCRIPT", String.class)),
                java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE);
        Files.writeString(dir.resolve("target.json"), target.toString(),
                java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE);
    }

    private CaseApprovalFixture approveReplacementCase(JsonNode packet, String key, CaseApprovalFixture previous) throws Exception {
        return approveReplacementCase(packet, key, previous, 7, true);
    }

    private CaseApprovalFixture approveReplacementCase(JsonNode packet, String key, CaseApprovalFixture previous,
                                                       int account, boolean confirm) throws Exception {
        if (confirm) saved(signed(HttpMethod.POST, findingPath(packet) + "/internal-confirmation",
                internalInput(key + "-confirm-deidentification", packet), "42", REVIEW_OPS));
        String path = "/channels/" + account + "/";
        var target = replacementTarget(packet);
        var grant = json.createObjectNode().put("expectedBindingVersion", 1).put("requestId", key + "-image")
                .put("evidenceRef", "synthetic-isolated-" + key)
                .put("expiresAtEpochSecond", Instant.now().plusSeconds(600).getEpochSecond());
        grant.set("target", target);
        var image = saved(caseSigned(HttpMethod.POST, CASE_RIGHTS.replace("/channels/7/", path), grant.toString(), "777", RIGHT_REVIEW, DEPARTMENT));
        var bodyGrant = grant.deepCopy().put("requestId", key + "-body");
        var body = saved(caseSigned(HttpMethod.POST, CASE_BODY.replace("/channels/7/", path), bodyGrant.toString(), "777", RIGHT_REVIEW, DEPARTMENT));
        String imageRight = image.path("rightId").asText();
        String bodyRight = body.path("rightId").asText();
        var finalRequest = json.createObjectNode().put("expectedBindingVersion", 1).put("requestId", key + "-final")
                .put("imageRightId", imageRight).put("bodyRightId", bodyRight).put("confirmDeidentifiedCombination", true);
        finalRequest.set("target", target);
        if (previous != null) {
            rejectCaseFinal(CASE_FINAL, finalRequest.deepCopy().put("imageRightId", previous.imageRight()), 403);
            rejectCaseFinal(CASE_FINAL, finalRequest.deepCopy().put("bodyRightId", previous.bodyRight()), 403);
        }
        var approved = saved(caseSigned(HttpMethod.POST, CASE_FINAL.replace("/channels/7/", path), finalRequest.toString(), "777", RIGHT_REVIEW, DEPARTMENT));
        var send = json.createObjectNode().put("expectedBindingVersion", 1).put("requestId", key + "-send")
                .put("decisionId", approved.path("decisionId").asText()).put("confirmFirstSend", true);
        send.set("target", target);
        return new CaseApprovalFixture(send, imageRight, bodyRight);
    }

    private com.fasterxml.jackson.databind.node.ObjectNode replacementTarget(JsonNode packet) {
        return json.createObjectNode().put("draftId", packet.path("draftId").asText())
                .put("packetId", packet.path("packetId").asText()).put("revision", packet.path("revision").asLong())
                .put("previewSha256", packet.path("previewSha256").asText());
    }

    private record CaseApprovalFixture(com.fasterxml.jackson.databind.node.ObjectNode send, String imageRight, String bodyRight) { }

    @Test
    void caseRightsBindIndependentlyApprovedFrozenPreviewAndStopWhenRevoked() throws Exception {
        var draft = saved(post(body("case-right-draft", null, 0, "COMPLETED_CASE", "listing-v6"), "42", OPS));
        checkCaseRights(draft, "42", true, null, false, false);
    }

    private void bindManagedTradeOrigin() throws Exception{
        var env=new org.springframework.mock.env.MockEnvironment()
                .withProperty("marketing.hr-station-mq.origin-enabled","true")
                .withProperty("marketing.hr-station-mq.company-id","11");
        var type=Class.forName("com.bkanent.marketing.draft.MarketingHrTradeDraftOrigin");
        var ctor=type.getDeclaredConstructor(JdbcTemplate.class,org.springframework.core.env.Environment.class);
        ctor.setAccessible(true);
        ReflectionTestUtils.invokeMethod(tradeService,"bindHrDraftOrigin",ctor.newInstance(jdbc,env));
    }

    @Test
    void signedInternalCaseGroupMqReusesBothOrderedImagesAndOriginalListingProof() throws Exception {
        var station=isolatedInternalMq();
        var oldIds=Map.of("BROKER",41L,AuthzContract.COMPANY_IDENTITY,11L,AuthzContract.ORG_STORE_IDENTITY,111L);
        var draft=saved(hrTradePost(body("hr-double-case-draft",null,0,"COMPLETED_CASE","listing-v6"),"42",111,41));
        String id=draft.path("draftId").asText();
        var a=groupSelection(groupPreview(id,candidateWithValidPng(draft,"hr-double-case-a")).image());
        var b=groupSelection(groupPreview(id,candidateWithValidPng(draft,"hr-double-case-b")).image());
        String root=PATH+"/"+id+"/image-group-evidence";
        var freeze=new TradeMarketingImageCandidateService.GroupRequest("hr-double-case-group",1,draft.path("contentDigest").asText(),List.of(a,b));
        var group=groupResponse(signed(HttpMethod.POST,root,json.writeValueAsString(freeze),"42",OPS));
        String path=root+"/"+group.path("groupId").asText();
        var submit=json.createObjectNode().put("requestId","hr-double-case-submit").put("revision",1)
            .put("contentDigest",draft.path("contentDigest").asText()).put("groupHash",group.path("groupHash").asText()).put("confirmSubmit",true);
        var submitted=groupResponse(signed(HttpMethod.POST,path+"/review-submission",submit.toString(),"42",OPS));
        var cf=(com.fasterxml.jackson.databind.node.ObjectNode)submit.deepCopy();
        cf.remove("confirmSubmit");
        cf.put("requestId","hr-double-case-confirm").put("submissionId",submitted.path("submissionId").asText())
            .put("humanReviewedDeidentification",true);
        cf.putArray("previewSha256").add(a.previewSha256()).add(b.previewSha256());
        cf.putObject("internalMq").put("departmentId",DEPARTMENT).put("reviewerUserId",777).put("operatorUserId",4242);
        var receipt=groupResponse(signWithIdentities(HttpMethod.POST,path+"/internal-confirmation",cf.toString(),"42",REVIEW_OPS,null,null,oldIds));
        // 已具名确认的同版不能以新键冻结倒序原图；确切旧键仍只回原冻结回执。
        var reordered=new TradeMarketingImageCandidateService.GroupRequest("hr-double-case-group-reordered",
            freeze.revision(),freeze.contentDigest(),List.of(b,a));
        mvc.perform(signed(HttpMethod.POST,root,json.writeValueAsString(reordered),"42",OPS))
            .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CONTEXT_CONFLICT"));
        assertEquals(group,groupResponse(signed(HttpMethod.POST,root,json.writeValueAsString(freeze),"42",OPS)));
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM marketing_trade_image_group_evidence WHERE draft_id=?",
            Integer.class,id));
        var target=json.createObjectNode();
        for(String field:List.of("draftId","revision","groupId","groupHash","submissionId","confirmationId"))target.set(field,receipt.path(field));
        String channel="/marketing/publication/channels/"+DEPARTMENT+"/rights/trade-case-group";
        String review=channel+"/preview-handoffs/"+receipt.path("internalReviewRef").asText();
        mvc.perform(caseSigned(HttpMethod.GET,review,"","4242",PUBLISH,DEPARTMENT)).andExpect(status().isForbidden());
        var shown=groupResponse(caseSigned(HttpMethod.GET,review,"","777",RIGHT_REVIEW,DEPARTMENT));
        assertEquals(receipt.path("previewSha256"),shown.path("orderedPreviewSha256"));
        assertFalse(shown.path("publishable").asBoolean(true));
        var codes=json.createObjectNode().put("expectedBindingVersion",1);
        codes.set("target",target);
        var needs=groupResponse(caseSigned(HttpMethod.POST,channel+"/inspect",codes.toString(),"777",RIGHT_REVIEW,DEPARTMENT));
        var rights=new java.util.ArrayList<String>();
        for(int i=0;i<3;i++){
            var input=codes.deepCopy().put("requestId","hr-double-part-"+i).put("position",i)
                .put("partHash",needs.path("partHashes").path(i).asText()).put("purpose","TRADE_COMPLETED_CASE")
                .put("evidenceVerified",true).put("evidenceRef","hr-double-exact-"+i).put("expiresAtEpochSecond",Instant.now().plusSeconds(120).getEpochSecond());
            var written=groupResponse(caseSigned(HttpMethod.POST,channel+"/parts",input.toString(),"777",RIGHT_REVIEW,DEPARTMENT));
            rights.add(written.path("rightId").asText());
        }
        var verify=json.createObjectNode().put("requestId","hr-double-current-transfer").put("revision",1)
            .put("groupHash",target.path("groupHash").asText()).put("submissionId",target.path("submissionId").asText())
            .put("confirmationId",target.path("confirmationId").asText()).put("confirmRefresh",true);
        var proof=groupResponse(signWithIdentities(HttpMethod.POST,path+"/source-proof",verify.toString(),"42",OPS,null,null,oldIds));
        var independent=json.createObjectNode().put("expectedBindingVersion",1).put("requestId","hr-double-current-independent")
            .put("groupHash",target.path("groupHash").asText()).put("contentDigest",receipt.path("contentDigest").asText())
            .put("sourceProofId",proof.path("proofId").asText()).put("bodyRightId",rights.get(0))
            .put("firstImageRightId",rights.get(1)).put("secondImageRightId",rights.get(2)).put("confirmDeidentifiedCombination",true);
        independent.set("orderedPreviewSha256",shown.path("orderedPreviewSha256"));
        mvc.perform(caseSigned(HttpMethod.POST,review+"/final-decision",
            independent.deepCopy().put("secondImageRightId",rights.get(1)).toString(),"777",RIGHT_REVIEW,DEPARTMENT)).andExpect(status().isBadRequest());
        var approved=groupResponse(caseSigned(HttpMethod.POST,review+"/final-decision",independent.toString(),"777",RIGHT_REVIEW,DEPARTMENT));
        assertEquals("APPROVED_INTERNAL",approved.path("status").asText());
        var sends=new AtomicInteger();
        String topic="bk-marketing-publication-it-internal-group";
        caseProbes.addBean("internalGroupBrokerBoundary",new RocketMqPublicationQueue(null,null,json,java.time.Clock.systemUTC(),topic,
            (msg, budget)->{
                var got=json.readTree(msg.getBody());
                assertEquals("INTERNAL_CASE_GROUP_MQ_REQUESTED",got.path("type").asText());
                assertFalse(got.has("accountId")); assertFalse(got.has("body"));
                assertEquals(a.previewSha256(),got.path("images").path(0).path("previewSha256").asText());
                assertEquals(b.previewSha256(),got.path("images").path(1).path("previewSha256").asText());
                sends.incrementAndGet();
                return null; // 单测验证原确认和单次发送，不能冒充真实 ACK。
            }));
        var cmd=codes.deepCopy().put("decisionId",approved.path("decisionId").asText()).put("requestId","hr-double-one-send").put("confirmFirstSend",true);
        String queue=GROUP_MQ.replace("/channels/7/","/channels/"+DEPARTMENT+"/");
        mvc.perform(caseSigned(HttpMethod.POST,queue,cmd.toString(),"777",RIGHT_REVIEW,DEPARTMENT)).andExpect(status().isForbidden());
        var result=mvc.perform(caseSigned(HttpMethod.POST,queue,cmd.toString(),"4242",PUBLISH,DEPARTMENT))
            .andExpect(status().isConflict()).andReturn().getResponse();
        var original=json.readTree(result.getContentAsByteArray()).path("data");
        assertEquals("QUEUE_OUTCOME_UNKNOWN",original.path("status").asText());
        assertEquals(original.path("receiptId").asText(),station.readOriginal(11,111,42,original.path("queueMessageKey").asText()).orElseThrow().receiptId());
        mvc.perform(caseSigned(HttpMethod.POST,queue,cmd.toString(),"4242",PUBLISH,DEPARTMENT)).andExpect(status().isConflict());
        assertEquals(1,sends.get()); assertEquals(1,count("marketing_hr_internal_case_mq_attempt"));
        assertEquals(0,count("marketing_campaign_account"));
        System.out.println("HR_INTERNAL_MQ_GROUP_REAL_OWNER_LISTING_WITNESS_TWO_POSITIONS_AND_NAMED_DEPARTMENT_ONE_KEY_OK");
    }

    private MarketingHrInternalCaseMq isolatedInternalMq() throws Exception{
        if(!nativeGroupProbe){
            for(var m:List.of("20261026_marketing_campaign_lifecycle.sql","20261204_marketing_publication_delivery.sql",
                              "20261211_marketing_publication_mq.sql","20261222_marketing_hr_station_mq_origin.sql",
                              "20261222_marketing_hr_internal_case_mq.sql","20261222_marketing_hr_internal_case_group_mq.sql")){
                var file=Path.of("sql/migrations",m);
                if(!Files.isRegularFile(file))file=Path.of("..").resolve(file);
                new ResourceDatabasePopulator(new FileSystemResource(file)).execute(database);
            }
            // 仅测试结构，不预置任何审核、业务证据、接手人或原权限。原生使用受管表。
            jdbc.execute("CREATE TABLE marketing_hr_case_version(case_ref VARCHAR(36),version_no BIGINT,phase VARCHAR(24))");
            jdbc.execute("CREATE TABLE marketing_hr_private_scope_fence(actor_id BIGINT PRIMARY KEY,case_ref VARCHAR(36),version_no BIGINT)");
        }
        bindManagedTradeOrigin();
        var station=new MarketingHrInternalCaseMq(jdbc);
        ReflectionTestUtils.setField(findingService,"internalCaseMq",station);
        Object groupRightsTarget=org.springframework.test.util.AopTestUtils.getTargetObject(groupRights);
        ReflectionTestUtils.setField(groupRightsTarget,"internalCaseMq",station);
        ReflectionTestUtils.setField(caseQueueWorkflow,"internalCaseMq",station);
        ReflectionTestUtils.setField(publicationInventory,"internalCaseMq",station);
        ReflectionTestUtils.setField(groupService,"internalCaseMq",station);
        return station;
    }

    @Test
    void signedInternalCaseMqNamedDepartmentUsesSeparateRealActorsAndKeepsOriginalStatus() throws Exception {
        var station=isolatedInternalMq();
        var sends=new AtomicInteger();
        String topic="bk-marketing-publication-it-internal-case";
        caseProbes.addBean("internalCaseOnlyBrokerBoundary",new RocketMqPublicationQueue(null,null,json,java.time.Clock.systemUTC(),topic,
            (message,budget)->{
                var payload=json.readTree(message.getBody());
                assertEquals("INTERNAL_CASE_MQ_REQUESTED",payload.path("type").asText());
                assertEquals(Long.toString(DEPARTMENT),payload.path("departmentId").asText());
                assertFalse(payload.has("accountId"));assertFalse(payload.has("body"));assertFalse(payload.has("externalId"));
                // 只验证应用的真实发送调用及不明回执处理；此替身不能当成真实 Broker ACK。
                if(sends.incrementAndGet()==1)return null;
                return new org.apache.rocketmq.client.producer.SendResult(
                    org.apache.rocketmq.client.producer.SendStatus.SEND_OK,"synthetic-"+message.getKeys(),"synthetic-offset",
                    new org.apache.rocketmq.common.message.MessageQueue(topic,"isolated-broker",0),0);
            }));
        // 既有尝试表为空，不预植假审批或外部账号；实际由三个不同主体的签名 HTTP 写入。
        var authorIds=Map.of("BROKER",41L,AuthzContract.COMPANY_IDENTITY,11L,AuthzContract.ORG_STORE_IDENTITY,111L);
        String enqueue=CASE_MQ.replace("/channels/7/","/channels/"+DEPARTMENT+"/");
        String revoke=CASE_BODY.replace("/channels/7/","/channels/"+DEPARTMENT+"/");
        for(int i=0;i<4;i++){
            String key="role-split-case-"+i;
            var draft=saved(hrTradePost(body(key+"-save",null,0,"COMPLETED_CASE","listing-v6"),"42",111,41));
            var packet=freezeForFinding(draft,key);var target=replacementTarget(packet);
            String confirmPath=findingPath(packet)+"/internal-confirmation";
            var confirm=(com.fasterxml.jackson.databind.node.ObjectNode)json.readTree(internalInput(key+"-confirmation",packet));
            confirm.putObject("internalMq").put("departmentId",DEPARTMENT).put("operatorUserId",4242);
            var originalConfirmation=saved(signWithIdentities(HttpMethod.POST,confirmPath,confirm.toString(),"42",REVIEW_OPS,null,null,authorIds));
            assertEquals(originalConfirmation,saved(signWithIdentities(HttpMethod.POST,confirmPath,confirm.toString(),"42",REVIEW_OPS,null,null,authorIds)));
            var switched=confirm.deepCopy();((com.fasterxml.jackson.databind.node.ObjectNode)switched.path("internalMq")).put("operatorUserId",5252);
            mvc.perform(signWithIdentities(HttpMethod.POST,confirmPath,switched.toString(),"42",REVIEW_OPS,null,null,authorIds))
                .andExpect(status().isConflict());
            var right=json.createObjectNode().put("expectedBindingVersion",1).put("requestId",key+"-image")
                .put("internalDepartmentMq",true).put("evidenceRef","isolated-"+key)
                .put("expiresAtEpochSecond",Instant.now().plusSeconds(300).getEpochSecond());
            right.set("target",target);
            String imageRoute=CASE_RIGHTS.replace("/channels/7/","/channels/"+DEPARTMENT+"/");
            mvc.perform(caseSigned(HttpMethod.POST,imageRoute,right.toString(),"777",RIGHT_REVIEW,DEPARTMENT+1)).andExpect(status().isForbidden());
            var image=saved(caseSigned(HttpMethod.POST,imageRoute,right.toString(),"777",RIGHT_REVIEW,DEPARTMENT)).path("rightId").asText();
            var body=saved(caseSigned(HttpMethod.POST,revoke,right.deepCopy().put("requestId",key+"-body").toString(),"777",RIGHT_REVIEW,DEPARTMENT))
                    .path("rightId").asText();
            var fin=json.createObjectNode().put("expectedBindingVersion",1).put("requestId",key+"-final")
                .put("internalDepartmentMq",true).put("bodyRightId",body).put("imageRightId",image).put("confirmDeidentifiedCombination",true);
            fin.set("target",target);
            String decision=saved(caseSigned(HttpMethod.POST,CASE_FINAL.replace("/channels/7/","/channels/"+DEPARTMENT+"/"),
                fin.toString(),"777",RIGHT_REVIEW,DEPARTMENT)).path("decisionId").asText();
            var cmd=json.createObjectNode().put("expectedBindingVersion",1).put("requestId",key+"-enqueue")
                    .put("internalDepartmentMq",true).put("decisionId",decision).put("confirmFirstSend",true);
            cmd.set("target",target);
            mvc.perform(caseSigned(HttpMethod.POST,enqueue,cmd.toString(),"5252",PUBLISH,DEPARTMENT)).andExpect(status().isForbidden());
            mvc.perform(caseSigned(HttpMethod.POST,enqueue,cmd.toString(),"4242",PUBLISH,DEPARTMENT+1)).andExpect(status().isForbidden());
            mvc.perform(signWithIdentities(HttpMethod.POST,enqueue,cmd.toString(),"42",PUBLISH,null,null,authorIds)).andExpect(status().isForbidden());
            var wrongVersion=cmd.deepCopy();
            ((com.fasterxml.jackson.databind.node.ObjectNode)wrongVersion.path("target")).put("revision",2);
            mvc.perform(caseSigned(HttpMethod.POST,enqueue,wrongVersion.toString(),"4242",PUBLISH,DEPARTMENT)).andExpect(status().isForbidden());
            if(i==3){
                // 合法原部门及逐项终审已齐，但老 Provider 不支持确切成交状态：不领取、不入队。
                doThrow(new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE)).when(tradeStatusListings).tradeCaseStatus(any(),any());
                mvc.perform(caseSigned(HttpMethod.POST,enqueue,cmd.toString(),"4242",PUBLISH,DEPARTMENT))
                    .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("AUTHORIZATION_UNAVAILABLE"));
                continue;
            }
            if(i==2){
                mvc.perform(caseSigned(HttpMethod.POST,revoke+"/"+body+"/revoke","","777",RIGHT_REVIEW,DEPARTMENT))
                    .andExpect(status().isOk());
                mvc.perform(caseSigned(HttpMethod.POST,enqueue,cmd.toString(),"4242",PUBLISH,DEPARTMENT)).andExpect(status().isForbidden());
                continue;
            }
            var response=mvc.perform(caseSigned(HttpMethod.POST,enqueue,cmd.toString(),"4242",PUBLISH,DEPARTMENT))
                .andExpect(status().is(i==0?409:200)).andReturn().getResponse();
            var received=json.readTree(response.getContentAsByteArray()).path("data");
            assertEquals(i==0?"QUEUE_OUTCOME_UNKNOWN":"ENQUEUED",received.path("status").asText());
            assertFalse(received.path("externalPublished").asBoolean(true));
            var lease=station.readOriginal(11,111,42,received.path("queueMessageKey").asText()).orElseThrow();
            assertEquals(received.path("receiptId").asText(),lease.receiptId());
            assertEquals(i==0?"QUEUE_OUTCOME_UNKNOWN":"ENQUEUED",lease.status());
            assertTrue(station.readOriginal(11,111,43,lease.messageKey()).isEmpty());
            String read="/marketing/publication/trade-cases/"+draft.path("draftId").asText()+"/revisions/1/queue-receipt";
            var originalRead=saved(caseSigned(HttpMethod.GET,read,"","4242",PUBLISH,DEPARTMENT));
            assertEquals(lease.messageKey(),originalRead.path("queueMessageKey").asText());
            assertFalse(originalRead.path("originalDeadline").isMissingNode());
            mvc.perform(caseSigned(HttpMethod.GET,read,"","5252",PUBLISH,DEPARTMENT)).andExpect(status().isNotFound());
            doThrow(new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE)).when(tradeStatusListings).tradeCaseStatus(any(),any());
            var same=mvc.perform(caseSigned(HttpMethod.POST,enqueue,cmd.toString(),"4242",PUBLISH,DEPARTMENT))
                .andExpect(status().is(i==0?409:200)).andReturn().getResponse();
            doReturn(new com.bkanent.common.rag.ListingTradeCaseStatusCheck.Status("ACTIVE",null,System.currentTimeMillis()))
                .when(tradeStatusListings).tradeCaseStatus(any(),any());
            assertEquals(received,json.readTree(same.getContentAsByteArray()).path("data"));
            assertEquals(lease,station.readOriginal(11,111,42,lease.messageKey()).orElseThrow());
        }
        assertEquals(2,sends.get());
        assertEquals(2,count("marketing_hr_internal_case_mq_attempt"));
        assertEquals(0,count("marketing_campaign_account"));
        System.out.println("HR_INTERNAL_MQ_SIGNED_STORE_AUTHOR_NAMED_INDEPENDENT_DEPT_ORIGINAL_KEY_AND_NO_EXTERNAL_ACCOUNT_OK");
    }

    @Test
    void signedCaseQueueUsesOriginalStoreAndKeyWithoutSecondSendAfterUnknown() throws Exception {
        caseAccounts("42");
        if(!nativeGroupProbe){
            var migration=Path.of("sql/migrations/20261222_marketing_hr_station_mq_origin.sql");
            if(!Files.isRegularFile(migration))migration=Path.of("..").resolve(migration);
            new ResourceDatabasePopulator(new FileSystemResource(migration)).execute(database);
        }
        bindManagedTradeOrigin();
        var origin=new MarketingHrStationMqOrigin(jdbc,11);
        caseQueueWorkflow.bindStationOrigin(origin);
        var sends=new AtomicInteger();
        String topic="bk-marketing-publication-it-hr-origin";
        caseProbes.addBean("isolatedHrOriginQueue",new RocketMqPublicationQueue(null,null,json,java.time.Clock.systemUTC(),topic,(message,budget)->{
            sends.incrementAndGet(); // 仅故障替身；无任何实际外部或 Broker 访问。
            if(sends.get()==1)return null;
            return new org.apache.rocketmq.client.producer.SendResult(
                org.apache.rocketmq.client.producer.SendStatus.SEND_OK,"isolated-"+message.getKeys(),"isolated-offset",
                new org.apache.rocketmq.common.message.MessageQueue(topic,"isolated-broker",0),0);
        }));
        caseProbes.addBean("registeredCaseRightsVerifier",registeredCaseRights);
        var draft=saved(hrTradePost(body("hr-mq-genuine-original-store",null,0,"COMPLETED_CASE","listing-v6"),"42",111,41));
        String id=draft.path("draftId").asText();
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM marketing_hr_trade_draft_store_origin WHERE draft_id=? AND author_user_id=42 AND store_id=111",Integer.class,id));
        var packet=freezeForFinding(draft,"hr-mq-original-packet");
        var approved=approveReplacementCase(packet,"hr-mq-original-single",null);
        var independent=approveReplacementCase(packet,"hr-mq-original-second-target",null,8,false);
        var lost=mvc.perform(caseSigned(HttpMethod.POST,CASE_MQ,approved.send().toString(),"42",PUBLISH,DEPARTMENT))
                .andExpect(status().isConflict()).andExpect(header().string("Cache-Control","no-store")).andReturn().getResponse();
        var envelope=json.readTree(lost.getContentAsByteArray());
        assertFalse(envelope.path("success").asBoolean(true));
        assertEquals("QUEUE_OUTCOME_UNKNOWN",envelope.path("code").asText());
        var result=envelope.path("data");
        String key=result.path("queueMessageKey").asText();
        assertEquals("QUEUE_OUTCOME_UNKNOWN",result.path("status").asText());
        assertFalse(result.path("externalPublished").asBoolean(true));
        var before=jdbc.queryForList("SELECT * FROM marketing_publication_delivery_attempt");
        var waiting=origin.readOriginal(11,111,42,key,Instant.now()).orElseThrow();
        assertEquals(MarketingHrStationMqOrigin.State.QUEUE_OUTCOME_UNKNOWN,waiting.status());
        assertEquals(result.path("receiptId").asText(),waiting.originalReceipt());
        assertEquals(key,waiting.originalMessageKey());
        assertEquals(3,waiting.attemptVersion());
        assertNotNull(waiting.originalAuthorizationUntil());
        assertNotNull(waiting.originalLeaseUntil());
        assertTrue(origin.readOriginal(11,112,42,key,Instant.now()).isEmpty());
        assertTrue(origin.readOriginal(11,111,43,key,Instant.now()).isEmpty());
        assertThrows(AuthzException.class,()->origin.readOriginal(12,111,42,key,Instant.now()));
        assertEquals(waiting,new MarketingHrStationMqOrigin(jdbc,11).readOriginal(11,111,42,key,Instant.now()).orElseThrow());
        var repeated=mvc.perform(caseSigned(HttpMethod.POST,CASE_MQ,approved.send().toString(),"42",PUBLISH,DEPARTMENT))
                .andExpect(status().isConflict()).andExpect(header().string("Cache-Control","no-store")).andReturn().getResponse();
        assertEquals(envelope,json.readTree(repeated.getContentAsByteArray()));
        assertEquals(before,jdbc.queryForList("SELECT * FROM marketing_publication_delivery_attempt"));
        assertEquals(1,sends.get());
        assertEquals(1,count("marketing_hr_station_mq_origin"));

        // 第二个独立目标携真实站内鉴权和旧稿源；替身 ACK 只读历史，不证明外部发布。
        var ack=saved(caseSigned(HttpMethod.POST,CASE_MQ.replace("/7/","/8/"),independent.send().toString(),"42",PUBLISH,DEPARTMENT));
        assertEquals("ENQUEUED",ack.path("status").asText());
        assertFalse(ack.path("externalPublished").asBoolean(true));
        var history=origin.readOriginal(11,111,42,ack.path("queueMessageKey").asText(),Instant.now()).orElseThrow();
        assertEquals(MarketingHrStationMqOrigin.State.ENQUEUED_HISTORY,history.status());
        assertEquals(2,sends.get());
        assertEquals(2,count("marketing_hr_station_mq_origin"));
        System.out.println("HR_SIGNED_CASE_MQ_GENUINE_ORIGINAL_STORE_ORIGINAL_UNKNOWN_KEY_NO_RESEND_AND_ACK_HISTORY_OK");
    }

    @Test
    void singleCaseQueueHandoffUsesExactHistoricalImageAndOriginalRights() throws Exception {
        caseAccounts("42");
        String topic = "bk-marketing-publication-it-single-handoff";
        var sends = new AtomicInteger();
        caseProbes.addBean("isolatedSingleHandoffQueue", new RocketMqPublicationQueue(null, null, json,
                java.time.Clock.systemUTC(), topic, (message, timeout) -> {
                    sends.incrementAndGet();
                    return new org.apache.rocketmq.client.producer.SendResult(
                            org.apache.rocketmq.client.producer.SendStatus.SEND_OK,
                            "isolated-" + message.getKeys(), "isolated-offset",
                            new org.apache.rocketmq.common.message.MessageQueue(topic, "isolated-broker", 0), 0);
                }));
        caseProbes.addBean("registeredCaseRightsVerifier", registeredCaseRights);
        var draft = saved(caseSigned(HttpMethod.POST, PATH,
                body("single-loss-draft", null, 0, "COMPLETED_CASE", "listing-v6"), "42", OPS, DEPARTMENT));
        String lookup = caseRevisionReceiptPath(draft.path("draftId").asText(), 1);
        mvc.perform(caseSigned(HttpMethod.GET, lookup, "", "42", PUBLISH, DEPARTMENT)).andExpect(status().isNotFound());
        var packet = freezeForFinding(draft, "single-loss-old-package");
        var first = approveReplacementCase(packet, "single-loss-a", null);
        var other = approveReplacementCase(packet, "single-loss-b", null, 8, false);
        // 终审只说明候选可准备；仍没有任何 MQ 原尝试。
        mvc.perform(caseSigned(HttpMethod.GET, lookup, "", "42", PUBLISH, DEPARTMENT)).andExpect(status().isNotFound());
        var receipt = saved(caseSigned(HttpMethod.POST, CASE_MQ, first.send().toString(), "42", PUBLISH, DEPARTMENT));
        var beforeLocate = jdbc.queryForList("SELECT * FROM marketing_publication_delivery_attempt");
        var located = saved(caseSigned(HttpMethod.GET, lookup, "", "42", PUBLISH, DEPARTMENT));
        assertEquals(receipt, located);
        assertEquals(4, located.size());
        mvc.perform(caseSigned(HttpMethod.GET, lookup, "", "43", PUBLISH, DEPARTMENT)).andExpect(status().isNotFound());
        mvc.perform(caseSigned(HttpMethod.GET, lookup, "", "42", PUBLISH, DEPARTMENT + 1)).andExpect(status().isNotFound());
        mvc.perform(caseSigned(HttpMethod.GET, lookup, "", "42", OPS, DEPARTMENT)).andExpect(status().isForbidden());
        mvc.perform(caseSigned(HttpMethod.GET, caseRevisionReceiptPath(draft.path("draftId").asText(), 2), "",
                "42", PUBLISH, DEPARTMENT)).andExpect(status().isNotFound());

        // 旧稿无已证原组织或原渠道已撤权都不能通过新的定位投影。
        jdbc.update("UPDATE marketing_trade_draft_original_scope SET company_id=99 WHERE draft_id=?", draft.path("draftId").asText());
        mvc.perform(caseSigned(HttpMethod.GET, lookup, "", "42", PUBLISH, DEPARTMENT)).andExpect(status().isNotFound());
        jdbc.update("UPDATE marketing_trade_draft_original_scope SET company_id=11 WHERE draft_id=?", draft.path("draftId").asText());
        jdbc.update("UPDATE marketing_department_channel_grant SET active=0 WHERE account_id=7 AND actor_user_id=42 AND operation='PUBLISH'");
        mvc.perform(caseSigned(HttpMethod.GET, lookup, "", "42", PUBLISH, DEPARTMENT)).andExpect(status().isForbidden());
        jdbc.update("UPDATE marketing_department_channel_grant SET active=1 WHERE account_id=7 AND actor_user_id=42 AND operation='PUBLISH'");
        jdbc.update("UPDATE marketing_department_channel SET binding_version=2 WHERE account_id=7");
        mvc.perform(caseSigned(HttpMethod.GET, lookup, "", "42", PUBLISH, DEPARTMENT)).andExpect(status().isForbidden());
        jdbc.update("UPDATE marketing_department_channel SET binding_version=1 WHERE account_id=7");
        jdbc.update("UPDATE marketing_publication_delivery_attempt SET status='OUTCOME_UNKNOWN' WHERE attempt_id=?",
                receipt.path("queueMessageKey").asText());
        var unknown = saved(caseSigned(HttpMethod.GET, lookup, "", "42", PUBLISH, DEPARTMENT));
        assertEquals("QUEUE_OUTCOME_UNKNOWN", unknown.path("status").asText());
        assertEquals(receipt.path("queueMessageKey"), unknown.path("queueMessageKey"));
        assertFalse(unknown.path("externalPublished").asBoolean(true));
        jdbc.update("UPDATE marketing_publication_delivery_attempt SET status='ENQUEUED' WHERE attempt_id=?",
                receipt.path("queueMessageKey").asText());
        assertEquals(beforeLocate, jdbc.queryForList("SELECT * FROM marketing_publication_delivery_attempt"));
        assertEquals(1, sends.get());
        var control = saved(caseSigned(HttpMethod.POST, CASE_MQ.replace("/7/", "/8/"), other.send().toString(), "42", PUBLISH, DEPARTMENT));
        // 同一稿版的两个真实原尝试不允许任选一个，旧精确 GET 各自仍可查。
        mvc.perform(caseSigned(HttpMethod.GET, lookup, "", "42", PUBLISH, DEPARTMENT)).andExpect(status().isServiceUnavailable());
        assertEquals("ENQUEUED", receipt.path("status").asText());
        assertEquals("ENQUEUED", control.path("status").asText());
        assertFalse(receipt.path("externalPublished").asBoolean(true));
        assertEquals(receipt, saved(caseSigned(HttpMethod.POST, CASE_MQ, first.send().toString(), "42", PUBLISH, DEPARTMENT)));
        assertEquals(2, sends.get());

        var manager = new DataSourceTransactionManager(database);
        var snapshot = new org.springframework.transaction.support.TransactionTemplate(manager);
        snapshot.setReadOnly(true);
        snapshot.setIsolationLevel(nativeGroupProbe ? org.springframework.transaction.TransactionDefinition.ISOLATION_REPEATABLE_READ
                : org.springframework.transaction.TransactionDefinition.ISOLATION_SERIALIZABLE);
        var write = new org.springframework.transaction.support.TransactionTemplate(manager);
        write.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        var revokedAt = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        assertThrows(com.bkanent.common.authz.AuthzException.class,
                () -> PublicationHandoffSingleQueueLossLedger.read(jdbc, 42, DEPARTMENT, revokedAt));
        // 模拟原回执已落账后才发生撤权。另一连接提交，新旧两次读不能混到一个快照。
        snapshot.executeWithoutResult(tx -> {
            assertTrue(PublicationHandoffSingleQueueLossLedger.read(jdbc, 42, DEPARTMENT, revokedAt).isEmpty());
            write.executeWithoutResult(changed -> jdbc.update("""
                    UPDATE marketing_publication_right SET revoked_at=?,revoked_by=777 WHERE right_id=?
                    """, java.sql.Timestamp.from(revokedAt), first.imageRight()));
            assertTrue(PublicationHandoffSingleQueueLossLedger.read(jdbc, 42, DEPARTMENT, revokedAt).isEmpty());
        });
        var rows = readSingleQueueLoss(snapshot, 42, DEPARTMENT, revokedAt);
        assertEquals(1, rows.size());
        var one = rows.get(0);
        assertEquals(7, one.target().accountId());
        assertEquals(receipt.path("queueMessageKey").asText(), one.queueMessageKey());
        assertEquals(receipt.path("receiptId").asText(), one.receiptId());
        assertEquals(first.send().path("decisionId").asText(), one.decisionId());
        assertEquals(packet.path("packetId").asText(), one.packetId());
        assertEquals(packet.path("imageUuid").asText(), one.image().imageUuid());
        assertEquals(1, one.image().position());
        assertEquals(first.imageRight(), one.image().originalRightId());
        assertEquals(revokedAt, one.image().endedAt());
        assertEquals("REVOKED", one.image().lossReason());
        assertEquals("NOT_VERIFIED", one.externalStatus());
        assertEquals("NO_CURRENT_EXACT_RIGHT", one.image().coverageStatus());
        assertTrue(readSingleQueueLoss(snapshot, 43, DEPARTMENT, revokedAt).isEmpty());
        assertTrue(readSingleQueueLoss(snapshot, 42, DEPARTMENT + 1, revokedAt).isEmpty());

        var alternative = json.createObjectNode().put("expectedBindingVersion", 1).put("requestId", "single-loss-replacement")
                .put("evidenceRef", "isolated-single-new-right")
                .put("expiresAtEpochSecond", Instant.now().plusSeconds(3600).getEpochSecond());
        alternative.set("target", replacementTarget(packet));
        saved(caseSigned(HttpMethod.POST, CASE_RIGHTS, alternative.toString(), "777", RIGHT_REVIEW, DEPARTMENT));
        var afterGrant = readSingleQueueLoss(snapshot, 42, DEPARTMENT, Instant.now()).get(0);
        assertEquals("ALTERNATE_RIGHT_RECHECK_REQUIRED", afterGrant.image().coverageStatus());
        assertEquals(revokedAt, afterGrant.image().endedAt());
        assertEquals(one.receiptId(), afterGrant.receiptId());

        // 异账号原许可后撤回时仍按更早的原到期，不会被同稿另一账号的补授权覆盖。
        long expires = jdbc.queryForObject("SELECT expires_epoch FROM marketing_case_image_expiry WHERE right_id=?",
                Long.class, other.imageRight());
        var later = Instant.ofEpochSecond(expires + 5);
        jdbc.update("UPDATE marketing_publication_right SET revoked_at=?,revoked_by=777 WHERE right_id=?",
                java.sql.Timestamp.from(later), other.imageRight());
        var both = readSingleQueueLoss(snapshot, 42, DEPARTMENT, later);
        assertEquals(List.of(7L, 8L), both.stream().map(item -> item.target().accountId()).toList());
        assertEquals(control.path("receiptId").asText(), both.get(1).receiptId());
        assertEquals(Instant.ofEpochSecond(expires), both.get(1).image().endedAt());
        assertEquals("EXPIRED", both.get(1).image().lossReason());
        assertEquals("NO_CURRENT_EXACT_RIGHT", both.get(1).image().coverageStatus());

        // 改稿不换原入队图；原号仍能核实，错误账源或账号换绑则拒绝整个清单。
        var revised = saved(post(body("single-loss-new-head", draft.path("draftId").asText(), 1, "COMPLETED_CASE", "listing-v6"), "42", OPS));
        assertEquals(2, revised.path("revision").asInt());
        assertEquals(both, readSingleQueueLoss(snapshot, 42, DEPARTMENT, later));
        String originalDraft = draft.path("draftId").asText();
        String queueLookup = receiptPath(7, originalDraft);
        String decision = first.send().path("decisionId").asText();
        var recovered = saved(caseSigned(HttpMethod.GET, queueLookup, "", "42", PUBLISH, DEPARTMENT)
                .param("expectedBindingVersion", "1").param("decisionId", decision));
        assertEquals(receipt, recovered);
        assertEquals(4, recovered.size());
        jdbc.update("""
                INSERT INTO marketing_department_channel_grant(account_id,actor_user_id,operation,binding_version,active,assigned_by)
                VALUES (7,43,'PUBLISH',1,1,1)
                """);
        mvc.perform(caseSigned(HttpMethod.GET, queueLookup, "", "43", PUBLISH, DEPARTMENT)
                .param("expectedBindingVersion", "1").param("decisionId", decision)).andExpect(status().isNotFound());
        mvc.perform(caseSigned(HttpMethod.GET, receiptPath(8, originalDraft), "", "42", PUBLISH, DEPARTMENT)
                .param("expectedBindingVersion", "1").param("decisionId", decision)).andExpect(status().isNotFound());
        jdbc.update("UPDATE marketing_publication_delivery_use SET image_version=2 WHERE attempt_id=?", one.queueMessageKey());
        assertEquals(com.bkanent.common.authz.AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,
                assertThrows(com.bkanent.common.authz.AuthzException.class,
                        () -> readSingleQueueLoss(snapshot, 42, DEPARTMENT, later)).code());
        jdbc.update("UPDATE marketing_publication_delivery_use SET image_version=1 WHERE attempt_id=?", one.queueMessageKey());
        jdbc.update("UPDATE marketing_department_channel SET binding_version=2 WHERE account_id=7");
        assertEquals(com.bkanent.common.authz.AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,
                assertThrows(com.bkanent.common.authz.AuthzException.class,
                        () -> readSingleQueueLoss(snapshot, 42, DEPARTMENT, later)).code());
        mvc.perform(caseSigned(HttpMethod.GET, queueLookup, "", "42", PUBLISH, DEPARTMENT)
                .param("expectedBindingVersion", "1").param("decisionId", decision)).andExpect(status().isForbidden());
        assertEquals(2, sends.get());
        assertEquals(2, count("marketing_publication_delivery_attempt"));
        if (nativeGroupProbe) System.out.println("HANDOFF_SINGLE_QUEUE_LOSS_MYSQL_EXACT_RECEIPTS_OK");
    }

    private List<PublicationHandoffSingleQueueLossLedger.Item> readSingleQueueLoss(
            org.springframework.transaction.support.TransactionTemplate snapshot, long owner, long department, Instant cutoff) {
        return snapshot.execute(tx -> PublicationHandoffSingleQueueLossLedger.read(jdbc, owner, department, cutoff));
    }

    @Test
    void caseLoginResumeRequiresFreshRightsAndTheOriginalLoginWait() throws Exception {
        var draft = saved(post(body("case-login-draft", null, 0, "COMPLETED_CASE", "listing-v6"), "42", OPS));
        checkCaseRights(draft, "42", true, null, true, false);
    }

    @Test
    void caseResendRequiresIndependentFreshNotSentAndDoesNotOverwriteTheOriginal() throws Exception {
        var draft = saved(post(body("case-resend-draft", null, 0, "COMPLETED_CASE", "listing-v6"), "42", OPS));
        checkCaseRights(draft, "42", true, null, true, true);
    }

    private void caseAccounts(String owner) {
        if (!nativeGroupProbe) for (var file : List.of("20261026_marketing_campaign_lifecycle.sql", "20261204_campaign_department_authority.sql",
                "20261208_marketing_publication_pre_review_right.sql", "20261211_marketing_case_final_approval.sql",
                "20261211_marketing_case_first_send_simulation.sql", "20261211_marketing_case_sim_login_wait.sql",
                "20261211_marketing_case_sim_resend.sql", "20261204_marketing_publication_delivery.sql",
                "20261211_marketing_publication_mq.sql")) {
            Path path = Path.of("sql/migrations", file);
            if (!Files.isRegularFile(path)) path = Path.of("..").resolve(path);
            new ResourceDatabasePopulator(new FileSystemResource(path)).execute(database);
        }
        for (long account : new long[] {7, 8}) {
            jdbc.update("""
                    INSERT INTO marketing_campaign_account(id,platform,external_account_ref,permission_code,data_mode,active)
                    VALUES (?,'XIAOHONGSHU',?,'test-case-channel','REAL',1)
                    """, account, "isolated-case-" + account);
            jdbc.update("""
                    INSERT INTO marketing_department_channel(account_id,department_id,external_user_id,endpoint_key,bound_by)
                    VALUES (?,?,?,?,1)
                    """, account, DEPARTMENT, "isolated-case-" + account, "isolated-case-endpoint-" + account);
            for (var user : List.of(owner, "777")) {
                jdbc.update("""
                        INSERT INTO marketing_department_channel_grant(account_id,actor_user_id,operation,binding_version,active,assigned_by)
                        VALUES (?,?,?,1,1,1)
                        """, account, Long.parseLong(user), "RIGHTS_REVIEW");
            }
            jdbc.update("""
                    INSERT INTO marketing_department_channel_grant(account_id,actor_user_id,operation,binding_version,active,assigned_by)
                    VALUES (?,?,'PUBLISH',1,1,1)
                    """, account, Long.parseLong(owner));
        }
    }

    private void checkCaseRights(JsonNode draft, String owner, boolean extended, TradeGateway gateway, boolean useLogin, boolean useResend) throws Exception {
        caseAccounts(owner);
        var packet = freezeForFinding(draft, "case-authorization", owner);
        var command = json.createObjectNode().put("expectedBindingVersion", 1).put("requestId", "approve-case-exact")
                .put("evidenceRef", "verified-isolated-authorization")
                .put("expiresAtEpochSecond", java.time.Instant.now().plusSeconds(3600).getEpochSecond());
        var target = command.putObject("target").put("draftId", packet.path("draftId").asText())
                .put("packetId", packet.path("packetId").asText()).put("revision", packet.path("revision").longValue())
                .put("previewSha256", packet.path("previewSha256").asText());
        String raw = command.toString();
        // 内部去识别与公开用权是两笔独立授权，不能跳过任何一个。
        mvc.perform(caseSigned(HttpMethod.POST, CASE_RIGHTS, raw, "777", RIGHT_REVIEW, DEPARTMENT))
                .andExpect(status().isForbidden());
        var review = saved(signed(HttpMethod.POST, findingPath(packet) + "/internal-confirmation",
                internalInput("case-needs-human-confirmation", packet), owner, REVIEW_OPS));
        assertFalse(review.path("publishable").asBoolean(true));
        int listingCallsAtReview = mockingDetails(listings).getInvocations().size();
        if (extended) {
            mvc.perform(caseSigned(HttpMethod.POST, CASE_RIGHTS, raw, owner, RIGHT_REVIEW, DEPARTMENT))
                    .andExpect(status().isForbidden());
            mvc.perform(caseSigned(HttpMethod.POST, CASE_RIGHTS, raw, "777", RIGHT_REVIEW, 82))
                    .andExpect(status().isForbidden());
            mvc.perform(caseSigned(HttpMethod.POST, CASE_RIGHTS, raw, "777", PUBLISH, DEPARTMENT))
                    .andExpect(status().isForbidden());
            var wrongPreview = command.deepCopy();
            ((com.fasterxml.jackson.databind.node.ObjectNode) wrongPreview.path("target")).put("previewSha256", "f".repeat(64));
            mvc.perform(caseSigned(HttpMethod.POST, CASE_RIGHTS, wrongPreview.toString(), "777", RIGHT_REVIEW, DEPARTMENT))
                    .andExpect(status().isForbidden());
            mvc.perform(caseSigned(HttpMethod.POST, CASE_RIGHTS, command.deepCopy().put("transferOriginal", "untrusted").toString(),
                    "777", RIGHT_REVIEW, DEPARTMENT)).andExpect(status().isBadRequest());
            mvc.perform(caseSigned(HttpMethod.POST, CASE_RIGHTS, raw.replace("\"requestId\":", "\"requestId\":\"dup\",\"requestId\":"),
                    "777", RIGHT_REVIEW, DEPARTMENT)).andExpect(status().isBadRequest());
        }
        if (gateway != null) gateway.expect("POST", CASE_RIGHTS, raw, "owner-review", 403);
        var right = gateway == null ? saved(caseSigned(HttpMethod.POST, CASE_RIGHTS, raw, "777", RIGHT_REVIEW, DEPARTMENT))
                : gateway.ok("POST", CASE_RIGHTS, raw, "case-rights-reviewer");
        assertEquals("RIGHT_RECORDED", right.path("status").asText());
        assertFalse(right.path("publishable").asBoolean(true));
        assertEquals(right, saved(caseSigned(HttpMethod.POST, CASE_RIGHTS, raw, "777", RIGHT_REVIEW, DEPARTMENT)));
        assertEquals(1, count("marketing_publication_right"));
        String id = right.path("rightId").asText();
        assertEquals("TRADE_COMPLETED_CASE", jdbc.queryForObject("SELECT purpose FROM marketing_publication_right WHERE right_id=?",
                String.class, id));
        assertEquals("verified-isolated-authorization", jdbc.queryForObject(
                "SELECT evidence_ref FROM marketing_publication_right WHERE right_id=?", String.class, id));
        var admission = json.createObjectNode().put("accountId", 7).put("bindingVersion", 1).put("rightId", id);
        admission.set("target", target);
        mvc.perform(caseSigned(HttpMethod.POST, CASE_ADMISSION, admission.toString(), owner, PUBLISH, DEPARTMENT))
                .andExpect(status().isOk());
        mvc.perform(caseSigned(HttpMethod.POST, CASE_ADMISSION, admission.deepCopy().put("accountId", 8).toString(),
                owner, PUBLISH, DEPARTMENT)).andExpect(status().isForbidden());
        if (extended) {
            mvc.perform(caseSigned(HttpMethod.POST, CASE_RIGHTS, command.deepCopy().put("evidenceRef", "different-evidence").toString(),
                    "777", RIGHT_REVIEW, DEPARTMENT)).andExpect(status().isConflict());
            String saleRight = UUID.randomUUID().toString();
            jdbc.update("""
                    INSERT INTO marketing_publication_right(right_id,account_id,binding_version,content_id,content_revision,
                        content_hash,image_uuid,image_version,image_hash,purpose,approved_by,evidence_ref)
                    SELECT ?,account_id,binding_version,content_id,content_revision,content_hash,image_uuid,image_version,
                        image_hash,'SALES_PROMOTION',approved_by,evidence_ref FROM marketing_publication_right WHERE right_id=?
                    """, saleRight, id);
            mvc.perform(caseSigned(HttpMethod.POST, CASE_ADMISSION, admission.deepCopy().put("rightId", saleRight).toString(),
                    owner, PUBLISH, DEPARTMENT)).andExpect(status().isForbidden());
            mvc.perform(caseSigned(HttpMethod.POST, CASE_ADMISSION, admission.deepCopy().put("bindingVersion", 2).toString(),
                    owner, PUBLISH, DEPARTMENT)).andExpect(status().isConflict());
            jdbc.update("UPDATE marketing_department_channel_grant SET active=0 WHERE account_id=7 AND actor_user_id=? AND operation='PUBLISH'",
                    Long.parseLong(owner));
            mvc.perform(caseSigned(HttpMethod.POST, CASE_ADMISSION, admission.toString(), owner, PUBLISH, DEPARTMENT))
                    .andExpect(status().isForbidden());
            jdbc.update("UPDATE marketing_department_channel_grant SET active=1 WHERE account_id=7 AND actor_user_id=? AND operation='PUBLISH'",
                    Long.parseLong(owner));
            jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=2 WHERE image_uuid=?", packet.path("imageUuid").asText());
            mvc.perform(caseSigned(HttpMethod.POST, CASE_ADMISSION, admission.toString(), owner, PUBLISH, DEPARTMENT))
                    .andExpect(status().isForbidden());
            jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=1 WHERE image_uuid=?", packet.path("imageUuid").asText());
            // 相同图版或同房也不能借用另一个冻结包的权利。
            var changed = admission.deepCopy();
            ((com.fasterxml.jackson.databind.node.ObjectNode) changed.path("target")).put("packetId", "mtp-" + UUID.randomUUID());
            mvc.perform(caseSigned(HttpMethod.POST, CASE_ADMISSION, changed.toString(), owner, PUBLISH, DEPARTMENT))
                    .andExpect(status().isForbidden());
            jdbc.update("UPDATE marketing_trade_draft_revision SET body='该房仍可售可约' WHERE draft_id=? AND revision=?",
                    target.path("draftId").asText(), target.path("revision").longValue());
            mvc.perform(caseSigned(HttpMethod.POST, CASE_ADMISSION, admission.toString(), owner, PUBLISH, DEPARTMENT))
                    .andExpect(status().isForbidden());
            jdbc.update("UPDATE marketing_trade_draft_revision SET body=? WHERE draft_id=? AND revision=?",
                    draft.path("body").asText(), target.path("draftId").asText(), target.path("revision").longValue());
        }
        var body = command.deepCopy().put("requestId", "approve-case-body").put("evidenceRef", "verified-body-licence")
                .put("expiresAtEpochSecond", java.time.Instant.now().plusSeconds(3600).getEpochSecond());
        var finalRequest = json.createObjectNode().put("expectedBindingVersion", 1).put("requestId", "approve-final")
                .put("bodyRightId", UUID.randomUUID().toString()).put("imageRightId", id)
                .put("confirmDeidentifiedCombination", true);
        finalRequest.set("target", target);
        var preparation = json.createObjectNode().put("expectedBindingVersion", 1).put("decisionId", UUID.randomUUID().toString());
        preparation.set("target", target);
        casePreparation(CASE_PREP, preparation, owner, 403);
        rejectCaseFinal(CASE_FINAL, finalRequest, 403);
        mvc.perform(caseSigned(HttpMethod.POST, CASE_BODY, body.toString(), owner, RIGHT_REVIEW, DEPARTMENT))
                .andExpect(status().isForbidden());
        var bodyRight = gateway == null ? saved(caseSigned(HttpMethod.POST, CASE_BODY, body.toString(), "777", RIGHT_REVIEW, DEPARTMENT))
                : gateway.ok("POST", CASE_BODY, body.toString(), "case-rights-reviewer");
        assertEquals("RIGHT_RECORDED", bodyRight.path("status").asText());
        assertFalse(bodyRight.path("publishable").asBoolean(true));
        assertEquals(bodyRight, saved(caseSigned(HttpMethod.POST, CASE_BODY, body.toString(), "777", RIGHT_REVIEW, DEPARTMENT)));
        finalRequest.put("bodyRightId", bodyRight.path("rightId").asText());
        if (extended) {
            rejectCaseFinal(CASE_FINAL.replace("/7/", "/8/"), finalRequest, 403);
            rejectCaseFinal(CASE_FINAL, finalRequest.deepCopy().put("confirmDeidentifiedCombination", false), 400);
            rejectCaseFinal(CASE_FINAL, finalRequest.deepCopy().put("imageRightId", UUID.randomUUID().toString()), 403);
            var wrongPreview = finalRequest.deepCopy();
            ((com.fasterxml.jackson.databind.node.ObjectNode) wrongPreview.path("target")).put("previewSha256", "e".repeat(64));
            rejectCaseFinal(CASE_FINAL, wrongPreview, 403);
            var wrongVersion = finalRequest.deepCopy();
            ((com.fasterxml.jackson.databind.node.ObjectNode) wrongVersion.path("target")).put("revision", 2);
            rejectCaseFinal(CASE_FINAL, wrongVersion, 403);
            mvc.perform(caseSigned(HttpMethod.POST, CASE_FINAL, finalRequest.toString(), owner, RIGHT_REVIEW, DEPARTMENT))
                    .andExpect(status().isForbidden());
            var legacyImageRequest = command.deepCopy().put("requestId", "legacy-without-expiry");
            legacyImageRequest.remove("expiresAtEpochSecond");
            var legacyImage = saved(caseSigned(HttpMethod.POST, CASE_RIGHTS, legacyImageRequest.toString(), "777", RIGHT_REVIEW, DEPARTMENT));
            String legacyId = legacyImage.path("rightId").asText();
            rejectCaseFinal(CASE_FINAL, finalRequest.deepCopy().put("imageRightId", legacyId), 403);
            mvc.perform(caseSigned(HttpMethod.POST, CASE_RIGHTS, legacyImageRequest
                    .put("expiresAtEpochSecond", command.path("expiresAtEpochSecond").asLong()).toString(),
                    "777", RIGHT_REVIEW, DEPARTMENT)).andExpect(status().isConflict());
            mvc.perform(caseSigned(HttpMethod.POST, "/marketing/publication/channels/7/rights/" + legacyId + "/revoke",
                    "", "777", RIGHT_REVIEW, DEPARTMENT)).andExpect(status().isOk());
            assertEquals(0, count("marketing_case_final_approval"));
        }
        if (gateway != null) gateway.expect("POST", CASE_FINAL, finalRequest.toString(), "owner-review", 403);
        var decision = gateway == null ? saved(caseSigned(HttpMethod.POST, CASE_FINAL, finalRequest.toString(), "777", RIGHT_REVIEW, DEPARTMENT))
                : gateway.ok("POST", CASE_FINAL, finalRequest.toString(), "case-rights-reviewer");
        assertEquals("APPROVED_INTERNAL", decision.path("status").asText());
        assertFalse(decision.path("publishable").asBoolean(true));
        assertEquals(decision, saved(caseSigned(HttpMethod.POST, CASE_FINAL, finalRequest.toString(), "777", RIGHT_REVIEW, DEPARTMENT)));
        assertEquals(1, count("marketing_case_final_approval"));
        rejectCaseFinal(CASE_FINAL, finalRequest.deepCopy().put("requestId", "duplicate-with-new-id"), 409);
        preparation.put("decisionId", decision.path("decisionId").asText());
        boolean checkInventory = gateway == null && extended && !useLogin && !useResend;
        var originalInventory = checkInventory ? checkUnconfirmedCaseInventory(owner, packet, decision) : null;
        var prepared = gateway == null ? saved(caseSigned(HttpMethod.POST, CASE_PREP, preparation.toString(), owner, PUBLISH, DEPARTMENT))
                : gateway.ok("POST", CASE_PREP, preparation.toString(), "case-owner-publish");
        assertEquals("PREPARATION_VERIFIED", prepared.path("status").asText());
        assertEquals(decision.path("decisionId"), prepared.path("decisionId"));
        assertFalse(prepared.path("publishable").asBoolean(true));
        if (checkInventory) {
            try (var scope = caseInventoryScope(owner, DEPARTMENT)) {
                assertEquals(originalInventory, publicationInventory.unconfirmedCases(7, "", 10));
            }
            assertEquals(0, count("marketing_publication_delivery_attempt"));
        }
        String bodyId = bodyRight.path("rightId").asText();
        var first = preparation.deepCopy().put("requestId", "first-case-send").put("confirmFirstSend", true);
        var firstDeliveries = checkCaseFirstSend(first, owner, extended, gateway, useLogin, useResend);
        if (Boolean.getBoolean("tradeCaseMqRehearsal") && "123".equals(owner)) {
            checkCaseMq(first, owner, gateway, id);
        }
        if (extended && !useLogin && !useResend) {
            checkCaseMqUnknown(first, owner);
        }
        int tradeStatusReadsAfterSend=mockingDetails(tradeStatusListings).getInvocations().size();
        if (extended) {
            casePreparation(CASE_PREP.replace("/7/", "/8/"), preparation, owner, 403);
            casePreparation(CASE_PREP, preparation.deepCopy().put("expectedBindingVersion", 2), owner, 409);
            casePreparation(CASE_PREP, preparation.deepCopy().put("bodyRightId", bodyId), owner, 400);
            var oldPacket = preparation.deepCopy();
            ((com.fasterxml.jackson.databind.node.ObjectNode) oldPacket.path("target")).put("packetId", "mtp-" + UUID.randomUUID());
            casePreparation(CASE_PREP, oldPacket, owner, 403);
            mvc.perform(caseSigned(HttpMethod.POST, CASE_PREP, preparation.toString(), owner, RIGHT_REVIEW, DEPARTMENT))
                    .andExpect(status().isForbidden());
            jdbc.update("UPDATE marketing_trade_draft SET current_revision=2 WHERE draft_id=?", target.path("draftId").asText());
            casePreparation(CASE_PREP, preparation, owner, 403);
            jdbc.update("UPDATE marketing_trade_draft SET current_revision=1 WHERE draft_id=?", target.path("draftId").asText());
            jdbc.update("UPDATE marketing_case_body_right SET expires_epoch=1 WHERE right_id=?", bodyId);
            casePreparation(CASE_PREP, preparation, owner, 403);
            rejectCaseFinal(CASE_FINAL, finalRequest, 403);
            jdbc.update("UPDATE marketing_case_body_right SET expires_epoch=? WHERE right_id=?", body.path("expiresAtEpochSecond").longValue(), bodyId);
            jdbc.update("UPDATE marketing_case_image_expiry SET expires_epoch=1 WHERE right_id=?", id);
            casePreparation(CASE_PREP, preparation, owner, 403);
            rejectCaseFinal(CASE_FINAL, finalRequest, 403);
            assertEquals("RIGHT_EXPIRED", saved(caseSigned(HttpMethod.POST, CASE_RIGHTS,
                    command.deepCopy().put("expiresAtEpochSecond", 1).toString(), "777", RIGHT_REVIEW, DEPARTMENT))
                    .path("status").asText());
            jdbc.update("UPDATE marketing_case_image_expiry SET expires_epoch=? WHERE right_id=?", command.path("expiresAtEpochSecond").longValue(), id);
        }
        String revokePath = "/marketing/publication/channels/7/rights/" + id + "/revoke";
        if (gateway == null) mvc.perform(caseSigned(HttpMethod.POST, revokePath, "",
                "777", RIGHT_REVIEW, DEPARTMENT)).andExpect(status().isOk());
        else if (!Boolean.getBoolean("tradeCaseMqRehearsal") || !"123".equals(owner)) {
            gateway.expect("POST", revokePath, "", "case-rights-reviewer", 200);
        }
        mvc.perform(caseSigned(HttpMethod.POST, CASE_ADMISSION, admission.toString(), owner, PUBLISH, DEPARTMENT))
                .andExpect(status().isForbidden());
        rejectCaseFinal(CASE_FINAL, finalRequest, 403);
        if (gateway == null) {
            casePreparation(CASE_PREP, preparation, owner, 403);
            casePreparation(CASE_FIRST, first, owner, 403);
        } else {
            gateway.expect("POST", CASE_PREP, preparation.toString(), "case-owner-publish", 403);
            gateway.expect("POST", CASE_FIRST, first.toString(), "case-owner-publish", 403);
        }
        // 另授图片后，已撤回正文仍不得依附旧组合。
        var nextImage = saved(caseSigned(HttpMethod.POST, CASE_RIGHTS, command.deepCopy().put("requestId", "new-image-right").toString(),
                "777", RIGHT_REVIEW, DEPARTMENT));
        String newImageId = nextImage.path("rightId").asText();
        // 重获图权不能恢复旧终审，必须另审新凭据组合。
        casePreparation(CASE_PREP, preparation, owner, 403);
        var nextDecision = saved(caseSigned(HttpMethod.POST, CASE_FINAL,
                finalRequest.deepCopy().put("requestId", "next-final").put("imageRightId", newImageId).toString(),
                "777", RIGHT_REVIEW, DEPARTMENT));
        preparation.put("decisionId", nextDecision.path("decisionId").asText());
        casePreparation(CASE_PREP, preparation, owner, 200);
        String revokeBody = CASE_BODY + "/" + bodyId + "/revoke";
        if (gateway == null) mvc.perform(caseSigned(HttpMethod.POST, revokeBody, "", "777", RIGHT_REVIEW, DEPARTMENT))
                .andExpect(status().isOk());
        else gateway.expect("POST", revokeBody, "", "case-rights-reviewer", 200);
        assertEquals("RIGHT_REVOKED", saved(caseSigned(HttpMethod.POST, CASE_BODY, body.toString(), "777", RIGHT_REVIEW, DEPARTMENT))
                .path("status").asText());
        rejectCaseFinal(CASE_FINAL, finalRequest.deepCopy().put("requestId", "after-body-revocation").put("imageRightId", newImageId), 403);
        if (gateway == null) casePreparation(CASE_PREP, preparation, owner, 403);
        else gateway.expect("POST", CASE_PREP, preparation.toString(), "case-owner-publish", 403);
        var nextFirst = first.deepCopy().put("requestId", "after-case-right-revoked")
                .put("decisionId", nextDecision.path("decisionId").asText());
        if (gateway == null) casePreparation(CASE_FIRST, nextFirst, owner, 403);
        else gateway.expect("POST", CASE_FIRST, nextFirst.toString(), "case-owner-publish", 403);
        if (gateway != null && Boolean.getBoolean("tradeCaseMqRehearsal")) {
            gateway.expect("POST", CASE_MQ, nextFirst.toString(), "case-owner-publish", 403);
            assertEquals(1, count("marketing_publication_delivery_attempt"));
        }
        if (useResend) {
            String originalAttempt = jdbc.queryForObject("SELECT attempt_id FROM marketing_case_first_send_simulation",
                    String.class);
            var resend = makeCaseResend(first, originalAttempt);
            if (gateway == null) casePreparation(CASE_RESEND, resend, owner, 403);
            else gateway.expect("POST", CASE_RESEND, resend.toString(), "case-owner-publish", 403);
        }
        assertEquals(useResend ? 2 : 1, firstDeliveries.get());
        assertEquals(useResend ? 1 : 0, count("marketing_case_sim_resend"));
        assertEquals(1, count("marketing_case_first_send_simulation"));
        assertEquals(2, count("marketing_case_final_approval"));
        for (String table : List.of("marketing_campaign_plan", "marketing_campaign_publish_request",
                "marketing_campaign_publish_attempt", "marketing_campaign_outbox")) assertEquals(0, count(table));
        mvc.perform(caseSigned(HttpMethod.POST, "/marketing/publication/channels/7/rights/" + newImageId + "/revoke",
                "", "777", RIGHT_REVIEW, DEPARTMENT)).andExpect(status().isOk());
        var revoked = saved(caseSigned(HttpMethod.POST, CASE_RIGHTS, raw, "777", RIGHT_REVIEW, DEPARTMENT));
        assertEquals("RIGHT_REVOKED", revoked.path("status").asText());
        assertEquals(id, revoked.path("rightId").asText());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_right WHERE purpose='TRADE_COMPLETED_CASE' AND revoked_at IS NULL", Long.class));
        assertEquals(listingCallsAtReview, mockingDetails(listings).getInvocations().size(),
                "已冻结案例的渠道素材授权与撤回不再读取房源或过户材料");
        assertEquals(tradeStatusReadsAfterSend,mockingDetails(tradeStatusListings).getInvocations().size(),
                "撤回、被拒的后续动作不得再读取确切成交状态");
    }

    private PublicationVerificationQuery.CasePage checkUnconfirmedCaseInventory(String owner, JsonNode packet,
            JsonNode decision) {
        try (var scope = caseInventoryScope(owner, DEPARTMENT)) {
            var page = publicationInventory.unconfirmedCases(7, "", 10);
            assertEquals(1, page.items().size());
            var item = page.items().get(0);
            assertEquals(decision.path("decisionId").asText(), item.decisionId());
            assertEquals(packet.path("draftId").asText(), item.draftId());
            assertEquals(packet.path("packetId").asText(), item.packetId());
            assertEquals(packet.path("revision").asLong(), item.revision());
            assertEquals(packet.path("previewSha256").asText(), item.previewHash());
            assertEquals("FINAL_APPROVAL_RECHECK_REQUIRED", item.status());
            assertTrue(publicationInventory.unconfirmedCases(8, "", 10).items().isEmpty());
            assertTrue(publicationInventory.unconfirmedCases(7, item.decisionId(), 10).items().isEmpty());
            // 台账摘要损坏必须显式阻断盘点，不能静默漏掉这份案例。
            jdbc.update("UPDATE marketing_case_final_approval SET preview_hash=? WHERE decision_id=?",
                    "a".repeat(64), item.decisionId());
            assertEquals(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,
                    assertThrows(AuthzException.class, () -> publicationInventory.unconfirmedCases(7, "", 10)).code());
            jdbc.update("UPDATE marketing_case_final_approval SET preview_hash=? WHERE decision_id=?",
                    item.previewHash(), item.decisionId());
            assertEquals(page, publicationInventory.unconfirmedCases(7, "", 10));
            return page;
        }
    }

    private void checkCaseMqUnknown(com.fasterxml.jackson.databind.node.ObjectNode first, String owner) throws Exception {
        long actor = Long.parseLong(owner);
        var waiting = PublicationHandoffCaseLedger.read(jdbc, actor, DEPARTMENT);
        assertEquals(1, waiting.size());
        assertEquals(PublicationHandoffQueueLedger.State.WAITING_RECHECK, waiting.get(0).state());
        assertEquals(PublicationHandoffCaseLedger.ImageMode.SINGLE, waiting.get(0).decisions().get(0).mode());
        assertEquals(first.path("decisionId").asText(), waiting.get(0).decisions().get(0).decisionId());
        var invocations = new AtomicInteger();
        caseProbes.addBean("unknownCaseMq", new RocketMqPublicationQueue(null, null, json, java.time.Clock.systemUTC(),
                "bk-marketing-publication-it-case-unknown", (message, timeout) -> {
                    invocations.incrementAndGet();
                    var active = PublicationHandoffCaseLedger.read(jdbc, actor, DEPARTMENT);
                    assertEquals(1, active.size());
                    assertEquals(PublicationHandoffQueueLedger.State.DISPATCH_IN_PROGRESS, active.get(0).state());
                    assertEquals(waiting.get(0).decisions(), active.get(0).decisions());
                    assertEquals(message.getKeys(), active.get(0).attempt().messageKey());
                    return null;
                }));
        caseProbes.addBean("registeredCaseRightsVerifier", registeredCaseRights);
        var command = first.deepCopy().put("requestId", "case-mq-lost-ack");
        int priorStatusReads=mockingDetails(tradeStatusListings).getInvocations().size();
        JsonNode previous = null;
        for (int n = 0; n < 2; n++) {
            var response = mvc.perform(caseSigned(HttpMethod.POST, CASE_MQ, command.toString(), owner, PUBLISH, DEPARTMENT))
                    .andExpect(status().isConflict()).andReturn().getResponse();
            var view = json.readTree(response.getContentAsByteArray());
            assertFalse(view.path("success").asBoolean(true));
            assertEquals("QUEUE_OUTCOME_UNKNOWN", view.path("code").asText());
            assertFalse(view.at("/data/queueMessageKey").asText().isBlank());
            if (previous != null) assertEquals(previous, view);
            previous = view;
        }
        casePreparation(CASE_MQ, command.deepCopy().put("requestId", "attempt-to-bypass"), owner, 409);
        var done = PublicationHandoffCaseLedger.read(jdbc, actor, DEPARTMENT);
        assertEquals(1, done.size());
        assertEquals(PublicationHandoffQueueLedger.State.QUEUE_OUTCOME_UNKNOWN, done.get(0).state());
        assertEquals(previous.at("/data/receiptId").asText(), done.get(0).attempt().receiptId());
        assertEquals(waiting.get(0).decisions(), done.get(0).decisions());
        if (nativeGroupProbe) System.out.println("HANDOFF_CASE_SINGLE_MYSQL_TRANSITION_OK");
        var rowsBefore = jdbc.queryForList("SELECT * FROM marketing_publication_delivery_attempt");
        // Broker 未给确定 ACK：只读原号仍显示未知，不把 HTTP 200 当作已经入队。
        String path = receiptPath(7, command.at("/target/draftId").asText());
        String decision = command.path("decisionId").asText();
        var original = saved(caseSigned(HttpMethod.GET, path, "", owner, PUBLISH, DEPARTMENT)
                .param("expectedBindingVersion", "1").param("decisionId", decision));
        assertEquals(previous.path("data"), original);
        assertEquals("QUEUE_OUTCOME_UNKNOWN", original.path("status").asText());
        assertFalse(original.path("externalPublished").asBoolean(true));
        mvc.perform(caseSigned(HttpMethod.GET, path, "", owner, PUBLISH, DEPARTMENT)
                .param("expectedBindingVersion", "1").param("decisionId", UUID.randomUUID().toString()))
                .andExpect(status().isNotFound());
        try (var scope = caseInventoryScope(owner, DEPARTMENT)) {
            assertTrue(publicationInventory.unconfirmedCases(7, "", 10).items().isEmpty());
            var page = publicationInventory.unresolvedQueue(7, "", 10);
            assertEquals(1, page.items().size());
            var item = page.items().get(0);
            assertEquals(previous.at("/data/queueMessageKey").asText(), item.queueMessageKey());
            assertEquals(previous.at("/data/receiptId").asText(), item.receiptId());
            assertEquals(command.path("decisionId").asText(), item.planId());
            assertEquals(command.at("/target/draftId").asText(), item.contentId());
            assertEquals("QUEUE_OUTCOME_UNKNOWN", item.status());
            assertTrue(publicationInventory.unresolvedQueue(7, item.queueMessageKey(), 10).items().isEmpty());
            assertTrue(publicationInventory.unresolvedQueue(8, "", 10).items().isEmpty());
        }
        try (var scope = caseInventoryScope(owner, DEPARTMENT + 1)) {
            assertThrows(AuthzException.class, () -> publicationInventory.unresolvedQueue(7, "", 10));
        }
        // 同部门有独立发布权限，也不能读他人的未知尝试。
        jdbc.update("""
                INSERT INTO marketing_department_channel_grant(account_id,actor_user_id,operation,binding_version,active,assigned_by)
                VALUES (7,777,'PUBLISH',1,1,1)
                """);
        try (var scope = caseInventoryScope("777", DEPARTMENT)) {
            assertTrue(publicationInventory.unresolvedQueue(7, "", 10).items().isEmpty());
        }
        jdbc.update("UPDATE marketing_department_channel SET binding_version=2 WHERE account_id=7");
        jdbc.update("""
                UPDATE marketing_department_channel_grant SET binding_version=2
                WHERE account_id=7 AND actor_user_id=? AND operation='PUBLISH'
                """, Long.parseLong(owner));
        try (var scope = caseInventoryScope(owner, DEPARTMENT)) {
            assertTrue(publicationInventory.unresolvedQueue(7, "", 10).items().isEmpty());
        }
        jdbc.update("UPDATE marketing_department_channel SET binding_version=1 WHERE account_id=7");
        jdbc.update("""
                UPDATE marketing_department_channel_grant SET binding_version=1
                WHERE account_id=7 AND actor_user_id=? AND operation='PUBLISH'
                """, Long.parseLong(owner));
        assertEquals(rowsBefore, jdbc.queryForList("SELECT * FROM marketing_publication_delivery_attempt"));
        assertEquals(1, invocations.get());
        var calls=mockingDetails(tradeStatusListings).getInvocations().stream().skip(priorStatusReads).toList();
        assertEquals(2,calls.size(),"新占用和首发前各核一次；旧回执重放、换键和只读均不再核");
        var source=jdbc.queryForMap("""
            SELECT source_id,listing_version,basis_ref FROM marketing_trade_draft_revision
            WHERE draft_id=? AND revision=? AND actor_user_id=?
            """,command.at("/target/draftId").asText(),command.at("/target/revision").asLong(),actor);
        for(var call:calls){
            assertEquals("tradeCaseStatus",call.getMethod().getName());
            com.bkanent.common.rag.ListingTradeCaseStatusCheck exact=call.getArgument(0);
            assertEquals(11L,exact.company());
            assertEquals(actor,exact.author());
            assertEquals(Long.parseLong(source.get("source_id").toString()),exact.listing());
            assertEquals("listing-v"+exact.listingVersion(),source.get("listing_version"));
            assertEquals(source.get("basis_ref"),exact.basisRef());
        }
        assertEquals("OUTCOME_UNKNOWN", jdbc.queryForObject("SELECT status FROM marketing_publication_delivery_attempt", String.class));
    }

    private AuthzRequestScope.Scope caseInventoryScope(String actor, long department) {
        final String path = "/marketing/_fixture/internal-queue-inventory";
        var request = caseSigned(HttpMethod.GET, path, "", actor, PUBLISH, department)
                .buildRequest(new org.springframework.mock.web.MockServletContext());
        var binding = AuthzWireCodec.decodeBinding(request.getHeader(AuthzTransportHeaders.REQUEST_BINDING_HEADER));
        var response = AuthzWireCodec.decodeResponse(request.getHeader(AuthzTransportHeaders.RESPONSE_HEADER));
        return AuthzRequestScope.verifyAndOpen(response, binding, TOKEN, "marketing-content-service", "GET",
                path, null, new byte[0], Map.of("issuer", authority.getPublic()), Instant.now());
    }

    private static String caseRevisionReceiptPath(String draft, long revision) {
        return "/marketing/publication/trade-cases/" + draft + "/revisions/" + revision + "/queue-receipt";
    }

    private static String receiptPath(long account, String draft) {
        return "/marketing/publication/channels/" + account + "/trade-cases/" + draft + "/queue-receipt";
    }

    private void checkCaseMq(com.fasterxml.jackson.databind.node.ObjectNode first, String owner, TradeGateway gateway,
                             String originalImageRight) throws Exception {
        String namesrv = System.getProperty("publicationMqTestNamesrv", "");
        String topic = System.getProperty("publicationMqTestTopic", "");
        assertTrue(namesrv.matches("127[.]0[.]0[.]1:[0-9]{4,5}"));
        assertTrue(topic.matches("bk-marketing-publication-it-[A-Za-z0-9_-]{1,65}"));
        var producer = new RocketMqPublicationConfiguration().publicationMqProducer(namesrv, "test-case-mq-" + UUID.randomUUID());
        var consumer = new org.apache.rocketmq.client.consumer.DefaultMQPullConsumer("test-case-read-" + UUID.randomUUID());
        consumer.setNamesrvAddr(namesrv);
        consumer.setVipChannelEnabled(false);
        consumer.setBrokerSuspendMaxTimeMillis(1000);
        consumer.setConsumerTimeoutMillisWhenSuspend(3000);
        producer.start();
        try {
            consumer.start();
            var queues = consumer.fetchSubscribeMessageQueues(topic);
            assertEquals(1, queues.size());
            var queue = queues.iterator().next();
            assertEquals(0L, consumer.maxOffset(queue));
            var calls = new AtomicInteger();
            var mode = new java.util.concurrent.atomic.AtomicReference<>("ALLOW");
            caseProbes.addBean("realCaseMq", new RocketMqPublicationQueue(null, null, json, java.time.Clock.systemUTC(), topic, (message, timeout) -> {
                calls.incrementAndGet();
                return producer.send(message, timeout);
            }));
            var command = first.deepCopy().put("requestId", "case-mq-confirm");
            // 无核验器或关闭配置时仍禁止入队，不沿用隔离首发探针。
            casePreparation(CASE_MQ, command, owner, 503);
            caseProbes.addBean("registeredCaseRightsVerifier", (CasePublicationQueueWorkflow.RightsVerifier) identity -> {
                assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
                if ("DENY".equals(mode.get())) throw new IllegalStateException("test-only provider unavailable");
                if ("REVOKE".equals(mode.get())) {
                    jdbc.update("UPDATE marketing_case_body_right SET revoked_at=CURRENT_TIMESTAMP(6),revoked_by=777 WHERE right_id=?",
                            identity.bodyRightId());
                }
                return registeredCaseRights.verify(identity);
            });
            casePreparation(CASE_MQ, command.deepCopy().put("confirmFirstSend", false), owner, 400);
            casePreparation(CASE_MQ.replace("/7/", "/8/"), command, owner, 403);
            var wrong = command.deepCopy();
            ((com.fasterxml.jackson.databind.node.ObjectNode) wrong.path("target")).put("packetId", "mtp-" + UUID.randomUUID());
            casePreparation(CASE_MQ, wrong, owner, 403);
            casePreparation(CASE_MQ, command.deepCopy().put("transferDocument", "不得接收原件"), owner, 400);
            mode.set("DENY");
            casePreparation(CASE_MQ, command, owner, 503);
            mode.set("REVOKE");
            casePreparation(CASE_MQ, command, owner, 403);
            jdbc.update("UPDATE marketing_case_body_right SET revoked_at=NULL,revoked_by=NULL WHERE draft_id=?",
                    command.at("/target/draftId").asText());
            mode.set("ALLOW");
            String draft = command.at("/target/draftId").asText();
            Long expires = jdbc.queryForObject("SELECT expires_epoch FROM marketing_case_body_right WHERE draft_id=?", Long.class, draft);
            jdbc.update("UPDATE marketing_case_body_right SET expires_epoch=1 WHERE draft_id=?", draft);
            casePreparation(CASE_MQ, command, owner, 403);
            jdbc.update("UPDATE marketing_case_body_right SET expires_epoch=? WHERE draft_id=?", expires, draft);
            String packet = command.at("/target/packetId").asText();
            var signedPreview = mvc.perform(signed(HttpMethod.GET, PATH + "/" + draft + "/image-review-packets/" + packet + "/preview",
                    "", owner, OPS)).andExpect(status().isOk()).andReturn().getResponse();
            byte[] reviewedPng = signedPreview.getContentAsByteArray();
            String reviewedHash = AuthzCanonicalHash.bodyHash(reviewedPng);
            assertEquals(reviewedHash, signedPreview.getHeader("X-Marketing-Preview-SHA256"));
            assertFalse(java.util.Arrays.equals(reviewedPng, previewFixture.original()));
            String patchPreview = "UPDATE marketing_trade_image_review_packet SET preview_png=? WHERE packet_id=?";
            jdbc.update(patchPreview, previewFixture.original(), packet);
            casePreparation(CASE_MQ, command, owner, 403);
            jdbc.update(patchPreview, reviewedPng, packet);
            assertEquals(0, calls.get());
            assertEquals(0L, consumer.maxOffset(queue));

            JsonNode receipt = null;
            if (gateway == null) {
                receipt = saved(caseSigned(HttpMethod.POST, CASE_MQ, command.toString(), owner, PUBLISH, DEPARTMENT));
                assertEquals(receipt, saved(caseSigned(HttpMethod.POST, CASE_MQ, command.toString(), owner, PUBLISH, DEPARTMENT)));
                casePreparation(CASE_MQ, command.deepCopy().put("requestId", "case-mq-second-confirm"), owner, 409);
            } else {
                // 仅确认 HTTP 完成并丢弃正文，客户端不知道消息键或服务端回执。
                gateway.discardSuccess("POST", CASE_MQ, command.toString(), "case-owner-publish");
            }
            assertEquals(1, calls.get());
            var found = consumer.pullBlockIfNotFound(queue, "*", 0, 10).getMsgFoundList();
            assertEquals(1, found.size());
            var message = found.get(0);
            assertEquals("CASE_PUBLICATION_REQUESTED", message.getTags());
            var payload = json.readTree(message.getBody());
            assertEquals("MARKETING_CASE_PUBLICATION_REQUESTED", payload.path("type").asText());
            if (gateway != null) {
                gateway.expect("POST", "/marketing/publication/channels/7/rights/" + originalImageRight + "/revoke",
                        "", "case-rights-reviewer", 200);
                gateway.expect("POST", CASE_MQ, command.toString(), "case-owner-publish", 403);
                String read = receiptPath(7, draft);
                String decision = command.path("decisionId").asText();
                String lookup = read + "?expectedBindingVersion=1&decisionId=" + decision;
                receipt = gateway.ok("GET", lookup, "", "case-owner-publish");
                assertEquals(receipt, gateway.ok("GET", lookup, "", "case-owner-publish"));
                gateway.expect("GET", lookup, "", "case-rights-reviewer", 403);
                gateway.expect("GET", lookup, "", "owner-review", 403);
                gateway.expect("GET", lookup.replace("expectedBindingVersion=1", "expectedBindingVersion=2"),
                        "", "case-owner-publish", 403);
                gateway.expect("GET", read + "?expectedBindingVersion=1&decisionId=" + UUID.randomUUID(),
                        "", "case-owner-publish", 404);
                gateway.expect("GET", lookup.replace("/7/", "/8/"), "", "case-owner-publish", 404);
                assertEquals(4, receipt.size());
                assertEquals(1, calls.get());
                System.out.println("CASE_VIEW_LOST_HTTP_RESPONSE_AFTER_RIGHTS_REVOCATION_OK");
            }
            assertEquals("ENQUEUED", receipt.path("status").asText());
            assertFalse(receipt.path("externalPublished").asBoolean(true));
            assertEquals(receipt.path("queueMessageKey").asText(), message.getKeys());
            assertEquals(receipt.path("receiptId"), payload.path("receiptId"));
            assertEquals(command.path("decisionId"), payload.path("approvalId"));
            assertEquals(command.at("/target/draftId"), payload.at("/caseRef/draftId"));
            assertEquals(command.at("/target/packetId"), payload.at("/caseRef/packetId"));
            assertEquals(command.at("/target/previewSha256"), payload.at("/caseRef/previewSha256"));
            assertEquals(reviewedHash, payload.at("/caseRef/previewSha256").asText());
            assertNotEquals(reviewedHash, payload.at("/image/contentHash").asText());
            assertEquals(5, payload.path("caseRef").size());
            assertEquals(3, payload.path("image").size());
            assertEquals(11, payload.size());
            assertEquals(1L, consumer.maxOffset(queue));
            assertEquals(1, count("marketing_publication_delivery_attempt"));
            System.out.println("COMPLETED_CASE_ROCKETMQ_ACK_READBACK_OK");
        } finally {
            consumer.shutdown();
            producer.shutdown();
        }
    }

    private AtomicInteger checkCaseFirstSend(com.fasterxml.jackson.databind.node.ObjectNode first, String owner,
                                             boolean extended, TradeGateway gateway, boolean useLogin, boolean useResend) throws Exception {
        // 默认没有生产探针：即使真实终审和两份本地权利都存在，也仍禁止外发。
        if (gateway == null) casePreparation(CASE_FIRST, first, owner, 503);
        else gateway.expect("POST", CASE_FIRST, first.toString(), "case-owner-publish", 503);
        assertEquals(0, count("marketing_case_first_send_simulation"));
        var deliveries = new AtomicInteger();
        var mode = new java.util.concurrent.atomic.AtomicReference<>("ALLOW");
        caseProbes.addBean("isolatedCaseFirstSendProbe", new CaseFirstSendWorkflow.IsolatedProbe() {
            @Override
            public CaseFirstSendWorkflow.Verification verify(DepartmentPublicationAuthority.CaseDispatchIdentity candidate) {
                assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
                long now = Instant.now().getEpochSecond();
                switch (mode.get()) {
                    case "UNREACHABLE" -> throw new IllegalStateException("synthetic rights verifier unavailable");
                    case "REVOKE_DURING_VERIFY" -> jdbc.update(
                            "UPDATE marketing_case_body_right SET revoked_at=CURRENT_TIMESTAMP(6),revoked_by=777 WHERE right_id=?",
                            candidate.bodyRightId());
                    case "STALE" -> now -= 90;
                    default -> { }
                }
                return new CaseFirstSendWorkflow.Verification(candidate, !"DENY_BODY".equals(mode.get()),
                        !"DENY_IMAGE".equals(mode.get()), now, now + 20);
            }
            @Override
            public boolean requiresIsolatedLogin(DepartmentPublicationAuthority.CaseDispatchIdentity candidate, String attemptId) {
                return useLogin;
            }
            @Override
            public CaseFirstSendWorkflow.LoginVerification verifyIsolatedLogin(
                    DepartmentPublicationAuthority.CaseDispatchIdentity candidate, String attemptId) {
                assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
                long now = Instant.now().getEpochSecond();
                if ("REVOKE_DURING_LOGIN".equals(mode.get())) jdbc.update(
                        "UPDATE marketing_case_body_right SET revoked_at=CURRENT_TIMESTAMP(6),revoked_by=777 WHERE right_id=?",
                        candidate.bodyRightId());
                String targetAttempt = "OTHER_LOGIN".equals(mode.get()) ? UUID.randomUUID().toString() : attemptId;
                return new CaseFirstSendWorkflow.LoginVerification(candidate, targetAttempt, !"NOT_LOGGED_IN".equals(mode.get()),
                        now, now + 20);
            }
            @Override
            public CaseFirstSendWorkflow.NotSentVerification verifyNotSent(
                    DepartmentPublicationAuthority.CaseDispatchIdentity candidate, String attemptId) {
                assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
                long now = Instant.now().getEpochSecond();
                switch (mode.get()) {
                    case "LOOKUP_MISSING" -> throw new IllegalStateException("synthetic delivery lookup unavailable");
                    case "REVOKE_DURING_RESEND" -> jdbc.update(
                            "UPDATE marketing_case_body_right SET revoked_at=CURRENT_TIMESTAMP(6),revoked_by=777 WHERE right_id=?",
                            candidate.bodyRightId());
                    case "STALE_NOT_SENT" -> now -= 100;
                    default -> { }
                }
                String observedAttempt = "OTHER_DELIVERY".equals(mode.get()) ? UUID.randomUUID().toString() : attemptId;
                var outcome = switch (mode.get()) {
                    case "PROBE_NOT_SENT", "STALE_NOT_SENT", "OTHER_DELIVERY", "REVOKE_DURING_RESEND" ->
                            CaseFirstSendWorkflow.ObservedDelivery.NOT_SENT;
                    case "PROBE_SENT" -> CaseFirstSendWorkflow.ObservedDelivery.SENT;
                    default -> CaseFirstSendWorkflow.ObservedDelivery.UNKNOWN;
                };
                return new CaseFirstSendWorkflow.NotSentVerification(candidate, observedAttempt, outcome,
                        UUID.randomUUID().toString(), now, now + 20);
            }
            @Override
            public void recordIsolatedDelivery(DepartmentPublicationAuthority.CaseDispatchIdentity candidate, String attemptId) {
                assertTrue(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
                assertNotNull(UUID.fromString(attemptId));
                if (deliveries.incrementAndGet() == 1 && useResend) {
                    throw new IllegalStateException("synthetic first delivery lost its response");
                }
            }
        });
        if (extended) {
            casePreparation(CASE_FIRST, first.deepCopy().put("confirmFirstSend", false), owner, 400);
            casePreparation(CASE_FIRST, first.deepCopy().put("decisionId", UUID.randomUUID().toString()), owner, 403);
            casePreparation(CASE_FIRST.replace("/7/", "/8/"), first, owner, 403);
            mode.set("UNREACHABLE");
            casePreparation(CASE_FIRST, first, owner, 503);
            for (String invalid : List.of("DENY_BODY", "DENY_IMAGE", "STALE", "REVOKE_DURING_VERIFY")) {
                mode.set(invalid);
                casePreparation(CASE_FIRST, first, owner, 403);
            }
            // 只在隔离夹具复位，用以继续覆盖随后有效的请求。
            jdbc.update("UPDATE marketing_case_body_right SET revoked_at=NULL,revoked_by=NULL");
        }
        assertEquals(0, deliveries.get());
        assertEquals(0, count("marketing_case_first_send_simulation"));
        mode.set("ALLOW");
        var receipt = gateway == null ? saved(caseSigned(HttpMethod.POST, CASE_FIRST, first.toString(), owner, PUBLISH, DEPARTMENT))
                : gateway.ok("POST", CASE_FIRST, first.toString(), "case-owner-publish");
        assertEquals(useLogin ? "LOGIN_REQUIRED" : useResend ? "SIMULATION_UNKNOWN" : "SIMULATED",
                receipt.path("status").asText());
        assertFalse(receipt.path("published").asBoolean(true));
        assertEquals(receipt, saved(caseSigned(HttpMethod.POST, CASE_FIRST, first.toString(), owner, PUBLISH, DEPARTMENT)));
        casePreparation(CASE_FIRST, first.deepCopy().put("requestId", "another-first-send"), owner, 409);
        if (useLogin) {
            assertEquals(0, deliveries.get());
            String attemptId = receipt.path("attemptId").asText();
            mode.set("PROBE_NOT_SENT");
            casePreparation(CASE_RESEND, makeCaseResend(first, attemptId), owner, 403);
            var resume = first.deepCopy().put("originalRequestId", first.path("requestId").asText())
                    .put("attemptId", attemptId).put("confirmResume", true);
            resume.remove(List.of("requestId", "confirmFirstSend"));
            casePreparation(CASE_RESUME.replace("/7/", "/8/"), resume, owner, 403);
            casePreparation(CASE_RESUME, resume.deepCopy().put("originalRequestId", "different-first-send"), owner, 409);
            casePreparation(CASE_RESUME, resume.deepCopy().put("attemptId", UUID.randomUUID().toString()), owner, 403);
            casePreparation(CASE_RESUME, resume.deepCopy().put("loggedIn", true), owner, 400);
            mode.set("NOT_LOGGED_IN");
            casePreparation(CASE_RESUME, resume, owner, 403);
            mode.set("DENY_IMAGE");
            casePreparation(CASE_RESUME, resume, owner, 403);
            if (extended) {
                mode.set("OTHER_LOGIN");
                casePreparation(CASE_RESUME, resume, owner, 403);
                mode.set("REVOKE_DURING_LOGIN");
                casePreparation(CASE_RESUME, resume, owner, 403);
                // 合成夹具复位，继续检验该次等待到期和合法恢复；生产不存在该复位写法。
                jdbc.update("UPDATE marketing_case_body_right SET revoked_at=NULL,revoked_by=NULL");
                Long expiry = jdbc.queryForObject("SELECT expires_epoch FROM marketing_case_sim_login_wait WHERE attempt_id=?",
                        Long.class, attemptId);
                jdbc.update("UPDATE marketing_case_sim_login_wait SET expires_epoch=1 WHERE attempt_id=?", attemptId);
                mode.set("ALLOW");
                casePreparation(CASE_RESUME, resume, owner, 403);
                jdbc.update("UPDATE marketing_case_sim_login_wait SET expires_epoch=? WHERE attempt_id=?", expiry, attemptId);
            }
            assertEquals(0, deliveries.get());
            assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM marketing_case_sim_login_wait WHERE consumed_at IS NOT NULL",
                    Long.class));
            mode.set("ALLOW");
            var restored = gateway == null ? saved(caseSigned(HttpMethod.POST, CASE_RESUME, resume.toString(), owner, PUBLISH, DEPARTMENT))
                    : gateway.ok("POST", CASE_RESUME, resume.toString(), "case-owner-publish");
            assertEquals(useResend ? "SIMULATION_UNKNOWN" : "SIMULATED", restored.path("status").asText());
            assertFalse(restored.path("published").asBoolean(true));
            assertEquals(attemptId, restored.path("attemptId").asText());
            assertEquals(restored, saved(caseSigned(HttpMethod.POST, CASE_RESUME, resume.toString(), owner, PUBLISH, DEPARTMENT)));
            assertEquals(1L, jdbc.queryForObject("SELECT COUNT(*) FROM marketing_case_sim_login_wait WHERE consumed_at IS NOT NULL",
                    Long.class));
        }
        assertEquals(1, deliveries.get());
        String attemptId = receipt.path("attemptId").asText();
        var resend = makeCaseResend(first, attemptId);
        if (useResend) {
            if (extended) {
                casePreparation(CASE_RESEND.replace("/7/", "/8/"), resend, owner, 403);
                casePreparation(CASE_RESEND, resend.deepCopy().put("originalRequestId", "different-send"), owner, 409);
                casePreparation(CASE_RESEND, resend.deepCopy().put("notSent", true), owner, 400);
                casePreparation(CASE_RESEND, resend.deepCopy().put("confirmResend", false), owner, 400);
            }
            mode.set("ALLOW");
            casePreparation(CASE_RESEND, resend, owner, 403);
            if (extended) {
                mode.set("LOOKUP_MISSING");
                casePreparation(CASE_RESEND, resend, owner, 503);
                for (var invalid : List.of("PROBE_SENT", "STALE_NOT_SENT", "OTHER_DELIVERY", "REVOKE_DURING_RESEND")) {
                    mode.set(invalid);
                    casePreparation(CASE_RESEND, resend, owner, 403);
                }
                // 只在合成夹具复位，继续覆盖独立判为未发后可重发。
                jdbc.update("UPDATE marketing_case_body_right SET revoked_at=NULL,revoked_by=NULL");
            }
            assertEquals(1, deliveries.get());
            assertEquals(0, count("marketing_case_sim_resend"));
            mode.set("PROBE_NOT_SENT");
            var resent = gateway == null ? saved(caseSigned(HttpMethod.POST, CASE_RESEND, resend.toString(), owner, PUBLISH, DEPARTMENT))
                    : gateway.ok("POST", CASE_RESEND, resend.toString(), "case-owner-publish");
            assertEquals("SIMULATED", resent.path("status").asText());
            assertFalse(resent.path("published").asBoolean(true));
            assertNotEquals(attemptId, resent.path("attemptId").asText());
            assertEquals(resent, saved(caseSigned(HttpMethod.POST, CASE_RESEND, resend.toString(), owner, PUBLISH, DEPARTMENT)));
            casePreparation(CASE_RESEND, resend.deepCopy().put("requestId", "different-resend"), owner, 409);
            assertEquals("SIMULATION_UNKNOWN", jdbc.queryForObject(
                    "SELECT outcome FROM marketing_case_first_send_simulation WHERE attempt_id=?", String.class, attemptId));
            assertEquals(1, count("marketing_case_sim_resend"));
            assertEquals(2, deliveries.get());
        } else {
            mode.set("PROBE_NOT_SENT");
            casePreparation(CASE_RESEND, resend, owner, 403);
            assertEquals(1, deliveries.get());
        }
        return deliveries;
    }

    private com.fasterxml.jackson.databind.node.ObjectNode makeCaseResend(
            com.fasterxml.jackson.databind.node.ObjectNode first, String attemptId) {
        var resend = first.deepCopy().put("originalRequestId", first.path("requestId").asText())
                .put("originalAttemptId", attemptId).put("requestId", "resend-confirmed").put("confirmResend", true);
        resend.remove("confirmFirstSend");
        return resend;
    }

    private void casePreparation(String path, JsonNode request, String owner, int statusCode) throws Exception {
        mvc.perform(caseSigned(HttpMethod.POST, path, request.toString(), owner, PUBLISH, DEPARTMENT))
                .andExpect(status().is(statusCode));
    }

    private void rejectCaseFinal(String endpoint, JsonNode request, int code) throws Exception {
        mvc.perform(caseSigned(HttpMethod.POST, endpoint, request.toString(), "777", RIGHT_REVIEW, DEPARTMENT))
                .andExpect(status().is(code));
    }

    @org.springframework.web.bind.annotation.RestController
    static class CaseAdmissionProbe {
        private final DepartmentPublicationAuthority authority;
        private final org.springframework.transaction.support.TransactionTemplate tx;

        CaseAdmissionProbe(DepartmentPublicationAuthority authority, org.springframework.transaction.support.TransactionTemplate tx) {
            this.authority = authority;
            this.tx = tx;
        }

        @org.springframework.web.bind.annotation.PostMapping(CASE_ADMISSION)
        public com.bkanent.common.model.ApiResponse<Void> verify(
                @org.springframework.web.bind.annotation.RequestBody ProbeRequest request) {
            // 测试入口只调用事务内的授权闸门，不创建发布计划、不调用渠道。
            tx.executeWithoutResult(status -> authority.requireCaseImageRight(request.accountId(), request.bindingVersion(),
                    request.target(), request.rightId()));
            return com.bkanent.common.model.ApiResponse.ok(null);
        }
    }

    record ProbeRequest(long accountId, long bindingVersion, DepartmentPublicationAuthority.CaseImageTarget target, String rightId) { }

    @org.springframework.web.bind.annotation.RestControllerAdvice(assignableTypes = {
            com.bkanent.marketing.controller.DepartmentPublicationAdminController.class,
            com.bkanent.marketing.controller.CaseFirstSendController.class,
            com.bkanent.marketing.controller.PublicationVerificationController.class, CaseAdmissionProbe.class})
    static class CaseAuthorizationErrors {
        @org.springframework.web.bind.annotation.ExceptionHandler(AuthzException.class)
        public org.springframework.http.ResponseEntity<com.bkanent.common.model.ApiResponse<Void>> authorization(AuthzException failure) {
            return new AuthzRestExceptionHandler().handle(failure);
        }

        @org.springframework.web.bind.annotation.ExceptionHandler(CampaignDomainException.class)
        public org.springframework.http.ResponseEntity<com.bkanent.common.model.ApiResponse<Void>> domain(CampaignDomainException failure) {
            return new com.bkanent.marketing.controller.CampaignExceptionHandler().campaignFailure(failure);
        }
    }

    private String findingInput(String id, JsonNode receipt, String reason) {
        return json.createObjectNode().put("requestId", id).put("previewSha256", receipt.path("previewSha256").asText())
                .put("reason", reason).toString();
    }

    private String findingPath(JsonNode receipt) {
        return PATH + "/" + receipt.path("draftId").asText() + "/image-review-packets/" + receipt.path("packetId").asText();
    }

    @Test
    void exactFindingStartsANewCleanVersionAndRetainsTheOldPacket() throws Exception {
        var draft = saved(post(body("correct-image-draft", null, 0, "SHOWCASE", "listing-v5"), "42", OPS));
        var old = freezeForFinding(draft, "correct-old");
        var finding = recordFinding(old, "correct-finding");
        String path = findingPath(old);
        var request = correctionBody("restart", finding.path("findingId").asText());
        mvc.perform(signed(HttpMethod.POST, path + "/revisions", request, "43", OPS)).andExpect(status().isForbidden());
        mvc.perform(signed(HttpMethod.POST, path + "/revisions", correctionBody("wrong-finding", "mtf-" + UUID.randomUUID()), "42", OPS))
                .andExpect(status().isForbidden());
        var newDraft = saved(signed(HttpMethod.POST, path + "/revisions", request, "42", OPS));
        assertEquals(2, newDraft.path("revision").asInt());
        assertEquals("DRAFT", newDraft.path("status").asText());
        assertFalse(newDraft.path("publishable").asBoolean(true));
        assertEquals(finding.path("findingId"), newDraft.at("/correctionOrigin/findingId"));
        assertEquals(old.path("packetId"), newDraft.at("/correctionOrigin/packetId"));
        assertEquals(1, newDraft.at("/correctionOrigin/revision").asInt());
        assertFalse(newDraft.has("imageUuid"));
        assertFalse(newDraft.has("reviewId"));
        assertEquals(old, saved(signed(HttpMethod.GET, path, "", "42", OPS)));
        var oldStatus = saved(signed(HttpMethod.GET, path + "/use-status", "", "42", OPS));
        assertEquals(2, oldStatus.at("/correction/revision").asInt());
        assertEquals(finding, oldStatus.path("finding"));
        assertEquals(newDraft, saved(signed(HttpMethod.GET, oldStatus.at("/correction/draftPath").asText(), "", "42", OPS)));
        assertEquals(1, count("marketing_trade_image_candidate"));
        assertEquals(0, count("marketing_trade_draft_review"));
        var nextPacket = freezeForFinding(newDraft, "correct-replacement");
        assertNotEquals(old.path("imageUuid"), nextPacket.path("imageUuid"));
        assertEquals("PENDING_DEIDENTIFICATION_REVIEW", nextPacket.path("status").asText());
        assertFalse(nextPacket.path("publishable").asBoolean(true));
        assertEquals(2, count("marketing_trade_image_review_packet"));
        assertEquals(1, count("marketing_trade_draft_correction"));
        assertEquals(newDraft, saved(signed(HttpMethod.POST, path + "/revisions", request, "42", OPS)));
    }

    @Test
    void authorityLossAndCompetingEditCannotStartARemediationOnTheWrongHead() throws Exception {
        var draft = saved(post(body("correct-race-draft", null, 0, "SHOWCASE", "listing-v5"), "42", OPS));
        String id = draft.path("draftId").asText();
        var old = freezeForFinding(draft, "correct-race");
        var finding = recordFinding(old, "correct-race-finding");
        String path = findingPath(old) + "/revisions";
        var input = correctionBody("correct-race-request", finding.path("findingId").asText());
        doThrow(new RagException(RagErrorCode.FORBIDDEN)).when(listings).checkMarketingCandidate(any(), any());
        mvc.perform(signed(HttpMethod.POST, path, input, "42", OPS)).andExpect(status().isForbidden());
        var started = new CountDownLatch(1);
        var competing = new CountDownLatch(1);
        doAnswer(call -> {
            var exact = ((RagContextAuthorizedMarketingCandidateCheckRequest) call.getArgument(0)).input();
            boolean showcase = "SHOWCASE".equals(exact.marketingUse());
            if (showcase) {
                started.countDown();
                assertTrue(competing.await(5, TimeUnit.SECONDS));
            }
            return new ListingMarketingCandidatePage.Item(exact.listingRef(), showcase ? "ON_SALE" : "SOLD",
                    exact.marketingUse(), exact.expectedListingVersion(), Instant.EPOCH.toString(), exact.expectedBasisRef());
        }).when(listings).checkMarketingCandidate(any(), any());
        var pool = Executors.newSingleThreadExecutor();
        try {
            var outdated = pool.submit(() -> mvc.perform(signed(HttpMethod.POST, path, input, "42", OPS))
                    .andExpect(status().isConflict()).andReturn());
            assertTrue(started.await(5, TimeUnit.SECONDS));
            var newer = saved(post(body("correct-competing-save", id, 1, "COMPLETED_CASE", "listing-v6"), "42", OPS));
            competing.countDown();
            outdated.get(8, TimeUnit.SECONDS);
            assertFalse(newer.has("correctionOrigin"));
            assertEquals(0, count("marketing_trade_draft_correction"));
        } finally {
            competing.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void identicalConcurrentCorrectionWritesOneRevisionAndItCanGoToTextOnlyReview() throws Exception {
        var draft = saved(post(body("correct-parallel-draft", null, 0, "SHOWCASE", "listing-v5"), "42", OPS));
        var old = freezeForFinding(draft, "correct-parallel");
        var finding = recordFinding(old, "correct-parallel-finding");
        String path = findingPath(old) + "/revisions";
        var latest = exactJson(draft).put("expectedListingVersion", "listing-v6");
        var input = correctionBody("correct-same", finding.path("findingId").asText(), latest);
        var barrier = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            Callable<JsonNode> act = () -> {
                barrier.await(5, TimeUnit.SECONDS);
                return saved(signed(HttpMethod.POST, path, input, "42", OPS));
            };
            var a = pool.submit(act);
            var b = pool.submit(act);
            var revised = a.get(12, TimeUnit.SECONDS);
            assertEquals(revised, b.get(12, TimeUnit.SECONDS));
            assertEquals(2, count("marketing_trade_draft_revision"));
            assertEquals(1, count("marketing_trade_draft_correction"));
            assertEquals("listing-v6", revised.path("listingVersion").asText());
            var pending = queued(revised, "correct-submit-text", "42");
            assertEquals("PENDING_REVIEW", pending.path("status").asText());
            assertEquals(2, pending.path("revision").asInt());
            assertFalse(pending.has("imageUuid"));
        } finally {
            pool.shutdownNow();
        }
    }

    private JsonNode recordFinding(JsonNode packet, String key) throws Exception {
        return saved(signed(HttpMethod.POST, findingPath(packet) + "/findings",
                findingInput(key, packet, "USAGE_EVIDENCE_MISSING"), "42", REVIEW_OPS));
    }

    private String correctionBody(String requestId, String findingId) {
        return json.createObjectNode().put("requestId", requestId).put("findingId", findingId).toString();
    }

    private String correctionBody(String requestId, String findingId, JsonNode candidate) {
        return json.createObjectNode().put("requestId", requestId).put("findingId", findingId)
                .set("candidate", candidate).toString();
    }

    private JsonNode candidateWithValidPng(JsonNode draft, String request) throws Exception {
        String image = admitWorkerImage(10, previewFixture.hash());
        return saved(nominate(draft.path("draftId").asText(), nomination(request, draft, image, draft.path("marketingUse").asText())
                .replace("a".repeat(64), previewFixture.hash()), "42"));
    }

    private String packetBody(String request, JsonNode candidate, String hash) {
        return json.createObjectNode().put("requestId", request).put("candidateId", candidate.path("candidateId").asText())
                .put("revision", candidate.path("revision").asLong()).put("contentDigest", candidate.path("contentDigest").asText())
                .put("previewSha256", hash).toString();
    }

    private MockHttpServletRequestBuilder packet(String id, String body, String actor) {
        return signed(HttpMethod.POST, PATH + "/" + id + "/image-review-packets", body, actor, OPS);
    }

    private String previewPath(String id, JsonNode receipt) {
        return PATH + "/" + id + "/image-candidates/" + receipt.path("candidateId").asText() + "/preview";
    }

    private String image(long actor, String oldId, Long listingId, int publishedVersion) {
        String batch = UUID.randomUUID().toString();
        String uuid = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO marketing_draft_image_batch(batch_id,owner_user_id,listing_id,draft_content_id,draft_revision_no,draft_content_hash)
                VALUES (?,?,?,?,?,?)
                """, batch, actor, listingId, oldId, oldId == null ? null : 1, oldId == null ? null : "a".repeat(64));
        jdbc.update("""
                INSERT INTO marketing_draft_image_success(batch_id,item_id,image_uuid,image_revision,image_hash) VALUES (?,?,?,1,?)
                """, batch, UUID.randomUUID().toString(), uuid, "a".repeat(64));
        if (publishedVersion != 0) {
            jdbc.update("""
                    INSERT INTO marketing_draft_image_publication(image_uuid,image_revision,image_hash,owner_user_id) VALUES (?,?,?,?)
                    """, uuid, publishedVersion, (publishedVersion == 1 ? "a" : "b").repeat(64), actor);
        }
        return uuid;
    }

    private String nomination(String key, JsonNode draft, String uuid, String use) {
        return json.createObjectNode().put("requestId", key).put("revision", draft.path("revision").asLong())
                .put("contentDigest", draft.path("contentDigest").asText()).put("marketingUse", use)
                .put("imageUuid", uuid).put("imageVersion", 1).put("imageHash", "a".repeat(64)).toString();
    }

    private MockHttpServletRequestBuilder nominate(String id, String body, String actor) {
        return signed(HttpMethod.POST, PATH + "/" + id + "/image-candidates", body, actor, OPS);
    }

    @Test
    void workflowReadsOnlyCurrentFrozenTradeDraftSourceAndDoesNotCreateAReview() throws Exception {
        var first = saved(post(body("workflow-source-first",null,0,"SHOWCASE","listing-v1"),"123",OPS));
        String id=first.path("draftId").asText();
        var beanFactory=new org.springframework.beans.factory.support.StaticListableBeanFactory();
        beanFactory.addBean("tradeFixture",tradeService);
        var handler=new com.bkanent.marketing.draft.MarketingDraftWorkflowHandler(
                mock(com.bkanent.marketing.draft.MarketingDraftWorkflowService.class),json,
                beanFactory.getBeanProvider(DepartmentPublicationHandler.class),beanFactory.getBeanProvider(TradeMarketingDraftService.class));
        var result = tradeSourceResult(handler,first,"123","marketing.draft.write.own",false);
        assertEquals("SUCCEEDED",result.path("status").asText());
        assertEquals("SHOWCASE",result.at("/payload/source/marketingUse").asText());
        assertEquals(first.path("basisRef"),result.at("/payload/source/expectedBasisRef"));
        assertEquals(first.path("listingVersion"),result.at("/payload/source/expectedListingVersion"));
        assertEquals(5,result.at("/payload/source").size());
        assertFalse(result.toString().contains(first.path("body").asText()));
        assertEquals("PERMISSION_DENIED",tradeSourceResult(handler,first,"456","marketing.draft.write.own",false)
                .at("/payload/code").asText());
        assertEquals("PERMISSION_DENIED",tradeSourceResult(handler,first,"123","marketing.draft.review.own",false)
                .at("/payload/code").asText());
        assertEquals("PERMISSION_DENIED",tradeSourceResult(handler,first,"123","marketing.draft.write.own",true)
                .at("/payload/code").asText());
        var next = saved(post(body("workflow-source-next",id,1,"SHOWCASE","listing-v2"),"123",OPS));
        assertEquals("CONTEXT_CONFLICT",tradeSourceResult(handler,first,"123","marketing.draft.write.own",false)
                .at("/payload/code").asText());
        assertEquals("listing-v2",tradeSourceResult(handler,next,"123","marketing.draft.write.own",false)
                .at("/payload/source/expectedListingVersion").asText());
        assertEquals(0,count("marketing_trade_draft_review"));
        assertEquals(0,count("marketing_trade_draft_decision"));
    }

    @Test
    void workflowPendingReadOnlyReportsTheExactCurrentReviewWithoutLeakingReturnReason() throws Exception {
        String action = "marketing.trade-draft.pending-review.read";
        String reviewer = "marketing.draft.review.own";
        var draft = saved(post(body("workflow-pending-draft", null, 0, "SHOWCASE", "listing-v5"), "42", OPS));
        var id = draft.path("draftId").asText();
        var beans = new org.springframework.beans.factory.support.StaticListableBeanFactory();
        beans.addBean("tradeFixture", tradeService);
        var handler = new com.bkanent.marketing.draft.MarketingDraftWorkflowHandler(
                mock(com.bkanent.marketing.draft.MarketingDraftWorkflowService.class), json,
                beans.getBeanProvider(DepartmentPublicationHandler.class), beans.getBeanProvider(TradeMarketingDraftService.class));
        assertEquals("NO_PENDING_REVIEW", tradeWorkflowResult(handler, action, draft, "42", reviewer, false)
                .at("/payload/state").asText());
        var review = queued(draft, "workflow-pending-submit", "42");
        var view = tradeWorkflowResult(handler, action, draft, "42", reviewer, false).path("payload");
        assertEquals(review.path("reviewId"), view.path("reviewId"));
        assertEquals("PENDING_REVIEW", view.path("state").asText());
        assertEquals(view, tradeWorkflowResult(handler, action, draft, "42", reviewer, false).path("payload"));
        assertEquals(3, view.size());
        assertEquals("PERMISSION_DENIED", tradeWorkflowResult(handler, action, draft, "43", reviewer, false)
                .at("/payload/code").asText());
        assertEquals("PERMISSION_DENIED", tradeWorkflowResult(handler, action, draft, "42", reviewer, true)
                .at("/payload/code").asText());
        assertEquals("PERMISSION_DENIED", tradeWorkflowResult(handler, action, draft, "42", "marketing.draft.write.own", false)
                .at("/payload/code").asText());
        var returned = saved(decide(id, decisionBody("workflow-pending-return", review, "REQUEST_CHANGES"), "42", REVIEW_OPS));
        var closed = tradeWorkflowResult(handler, action, draft, "42", reviewer, false).path("payload");
        assertEquals("NO_PENDING_REVIEW", closed.path("state").asText());
        assertFalse(closed.has("reviewId"));
        assertFalse(closed.toString().contains(returned.path("reason").asText()));
        var newer = saved(post(body("workflow-pending-newer", id, 1, "SHOWCASE", "listing-v6"), "42", OPS));
        assertEquals("CONTEXT_CONFLICT", tradeWorkflowResult(handler, action, draft, "42", reviewer, false)
                .at("/payload/code").asText());
        assertEquals("NO_PENDING_REVIEW", tradeWorkflowResult(handler, action, newer, "42", reviewer, false)
                .at("/payload/state").asText());
        assertTradeReviewWrites(1, 1);
    }

    @Test
    void workflowImageReadChecksExactFrozenBytesAndSuppressesAllClosedOrSupersededPackets() throws Exception {
        String action = "marketing.trade-draft.pending-image-review.read", op = "marketing.draft.review.own";
        var beans = new org.springframework.beans.factory.support.StaticListableBeanFactory();
        beans.addBean("tradeFixture", tradeService);
        beans.addBean("findings", findingService);
        var handler = new com.bkanent.marketing.draft.MarketingDraftWorkflowHandler(
                mock(com.bkanent.marketing.draft.MarketingDraftWorkflowService.class), json,
                beans.getBeanProvider(DepartmentPublicationHandler.class), beans.getBeanProvider(TradeMarketingDraftService.class),
                beans.getBeanProvider(TradeMarketingImageFindingService.class));
        var draft = saved(post(body("workflow-image-read", null, 0, "SHOWCASE", "listing-v5"), "42", OPS));
        var packet = freezeForFinding(draft, "workflow-image-read");
        var initial = tradeWorkflowResult(handler, action, packet, "42", op, false).path("payload");
        assertEquals("PENDING_DEIDENTIFICATION_REVIEW", initial.path("state").asText());
        assertEquals(packet.path("packetId"), initial.path("packetId"));
        assertEquals(3, initial.size());
        assertEquals(initial, tradeWorkflowResult(handler, action, packet, "42", op, false).path("payload"));
        assertEquals("PERMISSION_DENIED", tradeWorkflowResult(handler, action, packet, "43", op, false).at("/payload/code").asText());
        assertEquals("PERMISSION_DENIED", tradeWorkflowResult(handler, action, packet, "42", op, true).at("/payload/code").asText());
        var wrong = ((com.fasterxml.jackson.databind.node.ObjectNode) packet.deepCopy()).put("previewSha256", "5".repeat(64));
        assertEquals("CONTEXT_CONFLICT", tradeWorkflowResult(handler, action, wrong, "42", op, false).at("/payload/code").asText());
        var wrongPacket = ((com.fasterxml.jackson.databind.node.ObjectNode) packet.deepCopy()).put("packetId", "mtp-" + UUID.randomUUID());
        assertEquals("NO_PENDING_IMAGE_REVIEW", tradeWorkflowResult(handler, action, wrongPacket, "42", op, false).at("/payload/state").asText());
        var otherDraft = saved(post(body("workflow-image-different", null, 0, "SHOWCASE", "listing-v5"), "42", OPS));
        var wrongDraft = ((com.fasterxml.jackson.databind.node.ObjectNode) packet.deepCopy())
                .put("draftId", otherDraft.path("draftId").asText());
        assertEquals("NO_PENDING_IMAGE_REVIEW", tradeWorkflowResult(handler, action, wrongDraft, "42", op, false).at("/payload/state").asText());

        var image = packet.path("imageUuid").asText();
        var id = packet.path("packetId").asText();
        byte[] before = jdbc.queryForObject("SELECT preview_png FROM marketing_trade_image_review_packet WHERE packet_id=?", byte[].class, id);
        jdbc.update("UPDATE marketing_trade_image_review_packet SET preview_png=? WHERE packet_id=?", previewFixture.original(), id);
        assertEquals("AUTHORIZATION_UNAVAILABLE", tradeWorkflowResult(handler, action, packet, "42", op, false).at("/payload/code").asText());
        jdbc.update("UPDATE marketing_trade_image_review_packet SET preview_png=? WHERE packet_id=?", before, id);
        jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=2,image_hash=? WHERE image_uuid=?", "f".repeat(64), image);
        assertEquals("NO_PENDING_IMAGE_REVIEW", tradeWorkflowResult(handler, action, packet, "42", op, false).at("/payload/state").asText());
        jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=1,image_hash=? WHERE image_uuid=?", packet.path("imageHash").asText(), image);
        recordFinding(packet, "workflow-image-return");
        var closed = tradeWorkflowResult(handler, action, packet, "42", op, false).path("payload");
        assertEquals("NO_PENDING_IMAGE_REVIEW", closed.path("state").asText());
        assertEquals(2, closed.size());
        assertEquals(1, count("marketing_trade_image_finding"));
        assertEquals(1, count("marketing_trade_image_review_packet"));
        var confirmedPacket = freezeForFinding(otherDraft, "workflow-image-confirmed");
        saved(signed(HttpMethod.POST, findingPath(confirmedPacket) + "/internal-confirmation",
                internalInput("workflow-image-confirm", confirmedPacket), "42", REVIEW_OPS));
        var confirmed = tradeWorkflowResult(handler, action, confirmedPacket, "42", op, false).path("payload");
        assertEquals("NO_PENDING_IMAGE_REVIEW", confirmed.path("state").asText());
        assertFalse(confirmed.has("packetId"));
        assertEquals(1, count("marketing_trade_image_internal_confirmation"));
        assertTradeReviewWrites(0, 0);
    }

    @Test
    void supervisorConversionReadDoesNotMixSameListingDraftsOrRestoreHistoricalReview() throws Exception {
        String origin = oldDraft();
        String unrelated = oldDraft();
        var first = saved(convert(fromSale("workflow-conversion-first", origin, 1, "SHOWCASE", "10"), "42"));
        var other = saved(convert(fromSale("workflow-conversion-other", unrelated, 1, "SHOWCASE", "10"), "42"));
        var approval = queued(first, "workflow-conversion-old-review", "42");
        saved(decide(first.path("draftId").asText(), decisionBody("workflow-conversion-approve", approval, "APPROVE_INTERNAL"), "42", REVIEW_OPS));
        saved(post(body("workflow-conversion-case", first.path("draftId").asText(), 1, "COMPLETED_CASE", "listing-v6"), "42", OPS));
        jdbc.update("INSERT INTO marketing_workflow_draft_revision VALUES (?,2,?,'{}','{}',CURRENT_TIMESTAMP)", origin, "b".repeat(64));
        jdbc.update("UPDATE marketing_workflow_draft SET current_revision=2 WHERE content_id=?", origin);
        var beans = new org.springframework.beans.factory.support.StaticListableBeanFactory();
        beans.addBean("tradeFixture", tradeService);
        beans.addBean("recovery", new TradeMarketingDraftRecoveryService(jdbc));
        var handler = new com.bkanent.marketing.draft.MarketingDraftWorkflowHandler(
                mock(com.bkanent.marketing.draft.MarketingDraftWorkflowService.class), json,
                beans.getBeanProvider(DepartmentPublicationHandler.class), beans.getBeanProvider(TradeMarketingDraftService.class),
                beans.getBeanProvider(TradeMarketingImageFindingService.class), beans.getBeanProvider(TradeMarketingDraftRecoveryService.class));
        String action = "marketing.trade-draft.sale-conversions.read", op = "marketing.draft.write.own";
        var input = json.createObjectNode().put("page", 1).put("pageSize", 1);
        input.putObject("origin").put("contentId", origin).put("revision", 1).put("contentHash", "a".repeat(64));
        var view = runTradeWorkflow(handler, action, input, "42", op, false).path("payload");
        assertFalse(view.path("sourceCurrent").asBoolean(true));
        assertEquals(1, view.path("items").size());
        assertEquals(first.path("draftId"), view.at("/items/0/draftId"));
        assertFalse(view.toString().contains(other.path("draftId").asText()));
        assertEquals("COMPLETED_CASE", view.at("/items/0/marketingUse").asText());
        assertEquals("DRAFT", view.at("/items/0/status").asText());
        assertEquals("APPROVE_INTERNAL", view.at("/items/0/previousReview/status").asText());
        assertFalse(view.at("/items/0").has("tradeReviewId"));
        assertFalse(view.toString().contains("decisionPath"));
        assertEquals(view, runTradeWorkflow(handler, action, input, "42", op, false).path("payload"));
        assertEquals("PERMISSION_DENIED", runTradeWorkflow(handler, action, input, "43", op, false).at("/payload/code").asText());
        ((com.fasterxml.jackson.databind.node.ObjectNode) input.path("origin")).put("contentHash", "0".repeat(64));
        assertEquals("CONTEXT_CONFLICT", runTradeWorkflow(handler, action, input, "42", op, false).at("/payload/code").asText());
        assertTradeReviewWrites(1, 1);
    }

    private JsonNode tradeSourceResult(com.bkanent.marketing.draft.MarketingDraftWorkflowHandler handler,
                                       JsonNode draft, String actor, String operation, boolean revoked) throws Exception {
        return tradeWorkflowResult(handler, "marketing.trade-draft.source.read", draft, actor, operation, revoked);
    }

    private JsonNode tradeWorkflowResult(com.bkanent.marketing.draft.MarketingDraftWorkflowHandler handler, String action,
                                         JsonNode draft, String actor, String operation, boolean revoked) throws Exception {
        var input = json.createObjectNode().put("draftId",draft.path("draftId").asText())
                .put("revision",draft.path("revision").asLong()).put("contentDigest",draft.path("contentDigest").asText());
        if ("marketing.trade-draft.pending-image-review.read".equals(action)) {
            input.put("packetId", draft.path("packetId").asText()).put("previewSha256", draft.path("previewSha256").asText());
        }
        return runTradeWorkflow(handler, action, input, actor, operation, revoked);
    }

    private JsonNode runTradeWorkflow(com.bkanent.marketing.draft.MarketingDraftWorkflowHandler handler, String action,
                                      JsonNode input, String actor, String operation, boolean revoked) throws Exception {
        var request=json.createObjectNode().put("schemaVersion","1.0").put("kind","REQUEST").put("messageId",UUID.randomUUID().toString())
                .put("workflowId","trade-run").put("sourceAgent","supervisor").put("targetAgent","marketing-agent")
                .put("action",action).put("contractVersion","1.0").put("sentAt",Instant.now().toString())
                .put("idempotencyKey",UUID.randomUUID().toString());
        request.set("payload", input);
        var auth = mock(AuthorizationContext.class);
        when(auth.actorId()).thenReturn(actor);
        when(auth.runId()).thenReturn("trade-run");
        var lease=mock(com.bkanent.common.a2a.A2aCredentialContext.Lease.class);
        when(lease.requireDelegatedOperation()).thenReturn(operation);
        when(lease.authorizationContext()).thenReturn(auth);
        if (revoked) doThrow(new AuthzException(AuthzErrorCode.PERMISSION_DENIED)).when(lease).requireOperation("listing.read");
        var part=new io.a2a.spec.DataPart(json.convertValue(request,new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){}));
        String task="sdk-"+UUID.randomUUID();
        var message = new io.a2a.spec.Message.Builder().role(io.a2a.spec.Message.Role.USER).taskId(task).contextId(task)
                .messageId(UUID.randomUUID().toString()).parts(List.of(part)).build();
        var context=new io.a2a.server.agentexecution.RequestContext.Builder()
                .setParams(new io.a2a.spec.MessageSendParams(message,null,Map.of())).setTaskId(task).setContextId(task).build();
        try (var ignored=com.bkanent.common.a2a.A2aCredentialContext.open(lease)) {
            return handler.handle(context);
        }
    }

    @Test
    void continuationDoesNotUseUntrustedProviderOutputOrReportFallbackOnProviderFailure() throws Exception {
        var draft = saved(post(body("continuation-draft", null, 0, "SHOWCASE", "listing-v5"), "42", OPS));
        var versionSwapped = new ListingMarketingCandidatePage.Item(
                new com.bkanent.common.listing.ListingRef("legacy-local", "11"), "ON_SALE", "SHOWCASE",
                "listing-v8", Instant.EPOCH.toString(), "signing-approval:" + "c".repeat(64));
        doReturn(new ListingMarketingCandidatePage(List.of(versionSwapped), null))
                .when(listings).marketingCandidates(any(), any());
        mvc.perform(continuation(draft, "42", OPS)).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.data.candidate").doesNotExist());
        verify(listings, times(1)).marketingCandidates(any(), any());
        assertEquals(1, count("marketing_trade_draft_revision"));
        assertTradeReviewWrites(0, 0);
    }

    @Test
    void continuationDoesNotReturnSourceWhenDraftChangesDuringLookup() throws Exception {
        var draft = saved(post(body("continuation-before-edit", null, 0, "SHOWCASE", "listing-v5"), "42", OPS));
        var observed = new CountDownLatch(1);
        var released = new CountDownLatch(1);
        doAnswer(call -> {
            observed.countDown();
            assertTrue(released.await(6, TimeUnit.SECONDS));
            var item = new ListingMarketingCandidatePage.Item(
                    new com.bkanent.common.listing.ListingRef("legacy-local", "10"), "ON_SALE", "SHOWCASE",
                    "listing-v6", Instant.EPOCH.toString(), "signing-approval:" + "c".repeat(64));
            return new ListingMarketingCandidatePage(List.of(item), null);
        }).when(listings).marketingCandidates(any(), any());
        var executor = Executors.newSingleThreadExecutor();
        try {
            var result = executor.submit(() -> mvc.perform(continuation(draft, "42", OPS))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.data.candidate").doesNotExist()).andReturn());
            assertTrue(observed.await(5, TimeUnit.SECONDS));
            saved(post(body("continuation-after-edit", draft.path("draftId").asText(), 1L, "SHOWCASE", "listing-v6"), "42", OPS));
            released.countDown();
            result.get(8, TimeUnit.SECONDS);
            assertEquals(2, count("marketing_trade_draft_revision"));
            assertTradeReviewWrites(0, 0);
        } finally {
            released.countDown();
            executor.shutdownNow();
        }
    }

    private MockHttpServletRequestBuilder continuation(JsonNode draft, String actor, List<String> operations) {
        return signed(HttpMethod.GET, PATH + "/" + draft.path("draftId").asText() + "/continuation", "", actor,
                operations, "revision=" + draft.path("revision").asLong() + "&contentDigest=" + draft.path("contentDigest").asText());
    }

    @Test
    @EnabledIfSystemProperty(named = "tradeMarketingRehearsal", matches = "true")
    void actualListingApprovalAndTransferDriveTheSameMarketingDraftAcrossProcesses(@TempDir Path work) throws Exception {
        Path module = Path.of("../listing-master-service").toRealPath();
        String rehearsalId = System.getProperty("localDraftRehearsalId", "trade-market-authority");
        assertTrue(rehearsalId.matches("[A-Za-z0-9_-]{1,50}"), "Invalid rehearsal fixture ID");
        Path classpath = module.resolve("target/local-draft-" + rehearsalId + ".classpath");
        assertTrue(Files.isRegularFile(classpath), "Missing Listing fixture classpath; run the trade marketing rehearsal script");
        String fence = UUID.randomUUID().toString();
        Path portFile = work.resolve("port");
        Path log = work.resolve("listing.log");
        String providerClasspath = Files.readString(classpath).trim();
        String agent = java.util.Arrays.stream(providerClasspath.split(java.util.regex.Pattern.quote(java.io.File.pathSeparator)))
                .filter(entry -> Path.of(entry).getFileName().toString().matches("mockito-core-[^/]+[.]jar"))
                .findFirst().orElseThrow();
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-javaagent:" + agent, "-cp", providerClasspath, "com.bkanent.listing.rag.LocalTradeMarketingAuthority",
                portFile.toString(), ServiceIdentityCrypto.encodePublicKey(authority.getPublic()), SECRET, fence)
                .directory(module.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        URI base = null;
        var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        try (var gateway = openTradeGateway(work, rehearsalId)) {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(35);
            while ((!Files.isRegularFile(portFile) || Files.size(portFile) == 0)
                    && process.isAlive() && System.nanoTime() < deadline) Thread.sleep(50);
            assertTrue(Files.isRegularFile(portFile), () -> "Listing fixture did not start: " + fixtureLog(log));
            base = URI.create("http://127.0.0.1:" + Integer.parseInt(Files.readString(portFile).trim()));
            URI fixture = base;
            var failCandidateRead = new java.util.concurrent.atomic.AtomicBoolean(false);
            doAnswer(call -> {
                if (failCandidateRead.getAndSet(false)) throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
                return loopback(client, fixture, "/candidates", fence,
                        Map.of("request", call.getArgument(0), "envelope", call.getArgument(1)), ListingMarketingCandidatePage.class);
            }).when(listings).marketingCandidates(any(), any());
            doAnswer(call -> loopback(client, fixture, "/case-alternatives", fence,
                    Map.of("request", call.getArgument(0), "envelope", call.getArgument(1)),
                    com.bkanent.common.listing.ListingMarketingCaseAlternatives.class))
                    .when(listings).marketingCaseAlternatives(any(), any());
            var rejectTestSignature = new java.util.concurrent.atomic.AtomicBoolean(false);
            var legacyCheckProjection = new java.util.concurrent.atomic.AtomicBoolean(false);
            doAnswer(call -> {
                Object envelope = call.getArgument(1);
                if (rejectTestSignature.getAndSet(false)) {
                    var invalid = (com.fasterxml.jackson.databind.node.ObjectNode) json.valueToTree(envelope);
                    invalid.put("signature", "invalid-synthetic-signature");
                    envelope = invalid;
                }
                var checked = loopback(client, fixture, "/check", fence,
                        Map.of("request", call.getArgument(0), "envelope", envelope), ListingMarketingCandidatePage.Item.class);
                if (!legacyCheckProjection.get()) return checked;
                return new ListingMarketingCandidatePage.Item(checked.listingRef(), checked.listingStatus(),
                        checked.marketingUse(), checked.listingVersion(), checked.observedAt(), checked.basisRef());
            }).when(listings).checkMarketingCandidate(any(), any());

            if (gateway != null) {
                String route = PATH + "/image-review-packets/pending?page=1&pageSize=20";
                assertTrue(gateway.ok("GET", route, "", "owner-review").path("items").isEmpty());
                gateway.expect("GET", route, "", "owner", 403);
            }
            loopback(client, fixture, "/seed-sale-page", fence, Map.of(), JsonNode.class);
            var salePage = candidatePage("FOR_SALE", "123", ",\"pageSize\":1");
            assertEquals("11", salePage.at("/items/0/listingRef/sourceId").asText());
            assertFalse(salePage.path("nextCursor").asText().isEmpty());
            String tail = ",\"pageSize\":1,\"cursor\":" + salePage.path("nextCursor");
            assertEquals("13", candidatePage("FOR_SALE", "123", tail).at("/items/0/listingRef/sourceId").asText());
            mvc.perform(signed(HttpMethod.POST, "/marketing/draft-listing-candidates", "{\"marketingUse\":\"FOR_SALE\"" + tail + "}",
                    "999", OPS)).andExpect(status().isBadRequest());
            loopback(client, fixture, "/clear-sale-page", fence, Map.of(), JsonNode.class);
            failCandidateRead.set(true);
            mvc.perform(signed(HttpMethod.POST, "/marketing/draft-listing-candidates", "{}", "123", OPS))
                    .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.data.items").doesNotExist());
            var sale = candidatePage("FOR_SALE", "123").at("/items/0");
            assertEquals("11", sale.at("/listingRef/sourceId").asText());
            assertCandidateStatusMatrix("FOR_SALE", sale);
            String exactRoute = "/marketing/draft-listing-candidates/exact";
            String alternativesRoute = "/marketing/draft-listing-candidates/case-alternatives";
            var exactSale = json.createObjectNode().put("marketingUse","FOR_SALE");
            exactSale.set("listingRef",sale.path("listingRef"));
            var ownExact = saved(signed(HttpMethod.POST,exactRoute,exactSale.toString(),"123",OPS));
            assertEquals(exactJson(sale), exactJson(ownExact.path("items").get(0)));
            assertTrue(saved(signed(HttpMethod.POST,exactRoute,exactSale.toString(),"999",OPS)).path("items").isEmpty());
            if (gateway != null) assertEquals(exactJson(sale),
                    exactJson(gateway.ok("POST",exactRoute,exactSale.toString(),"owner").path("items").get(0)));

            rejectTestSignature.set(true);
            mvc.perform(signed(HttpMethod.POST, "/marketing/draft-listing-candidates/check",
                    exactJson(sale).toString(), "123", OPS)).andExpect(status().isUnauthorized());
            var checkedSale = saved(signed(HttpMethod.POST, "/marketing/draft-listing-candidates/check",
                    exactJson(sale).toString(), "123", OPS));
            // Each fresh read has its own observedAt; the verified facts and basis must still match exactly.
            assertEquals(exactJson(sale), exactJson(checkedSale));
            assertEquals("ON_SALE", checkedSale.path("listingStatus").asText());
            assertEquals(0, candidatePage("SHOWCASE", "123").path("items").size());
            String saleCopy = "这套房仍在售，可以预约带看";
            String saleDraft = oldDraft(123, sale.at("/listingRef/sourceId").asText(), saleCopy);
            var approvedSigning = loopback(client, fixture, "/approve", fence, Map.of(), JsonNode.class);
            assertEquals("11", approvedSigning.path("listingId").asText());
            assertEquals(0, candidatePage("FOR_SALE", "123").path("items").size());
            mvc.perform(signed(HttpMethod.POST, "/marketing/draft-listing-candidates/check",
                    exactJson(sale).toString(), "123", OPS)).andExpect(status().isForbidden());
            var showcase = candidatePage("SHOWCASE", "123").at("/items/0");
            assertEquals(sale.path("listingRef"), showcase.path("listingRef"));
            assertReceiptBasis(showcase, "signing-approval:", approvedSigning.path("approvalId").asText());
            assertEquals(0, candidatePage("SHOWCASE", "999").path("items").size());
            assertEquals(0, candidatePage("SHOWCASE", "456").path("items").size());
            assertCandidateStatusMatrix("SHOWCASE", showcase);
            // 签约批准关掉在售用途，但同房的旧稿可另存样板；旧正文与审核不得继承。
            String conversionPath = PATH + "/from-sale";
            var conversion = json.createObjectNode().put("requestId", "live-sale-to-showcase");
            conversion.putObject("origin").put("contentId", saleDraft).put("revision", 1)
                    .put("contentHash", "a".repeat(64));
            conversion.set("candidate", exactJson(showcase));
            var unsafe = conversion.deepCopy().put("body", saleCopy);
            mvc.perform(convert(unsafe.toString(), "123")).andExpect(status().isBadRequest());
            if (gateway != null) gateway.expect("POST", conversionPath, unsafe.toString(), "owner", 400);
            assertEquals(0, count("marketing_trade_draft_sale_origin"));
            var converted = gateway == null ? saved(convert(conversion.toString(), "123"))
                    : gateway.ok("POST", conversionPath, conversion.toString(), "owner");
            assertEquals(converted, saved(convert(conversion.toString(), "123")));
            assertEquals(saleDraft, converted.at("/saleOrigin/contentId").asText());
            assertEquals("SHOWCASE", converted.path("marketingUse").asText());
            assertEquals("DRAFT", converted.path("status").asText());
            assertEquals(showcase.path("basisRef"), converted.path("basisRef"));
            assertTrue(converted.path("body").asText().contains("不接受购买咨询或带看预约"));
            assertFalse(converted.toString().contains(saleCopy));
            assertFalse(converted.has("reviewId"));
            assertEquals("legacy-review", jdbc.queryForObject(
                    "SELECT active_review_task_id FROM marketing_workflow_draft WHERE content_id=?",
                    String.class, saleDraft));
            assertTrue(jdbc.queryForObject(
                    "SELECT draft_json FROM marketing_workflow_draft_revision WHERE content_id=? AND revision_no=1",
                    String.class, saleDraft).contains(saleCopy));
            assertEquals(1, count("marketing_trade_draft_sale_origin"));
            var convertedReview = queued(converted, "live-sale-to-showcase-resubmit", "123");
            assertEquals("PENDING_REVIEW", convertedReview.path("status").asText());
            assertNotEquals("legacy-review", convertedReview.path("reviewId").asText());
            if (gateway != null) {
                String inventory = PATH + "/handoff-inventory/pending-reviews?limit=1";
                var ownInventory = gateway.ok("GET", inventory, "", "owner-review");
                assertEquals(convertedReview.path("reviewId"), ownInventory.at("/items/0/workRef"));
                assertFalse(ownInventory.path("hasMore").asBoolean(true));
                assertFalse(ownInventory.at("/items/0").has("title"));
                gateway.expect("GET", inventory, "", "owner", 403);
                gateway.expect("GET", inventory, "", "other-broker", 403);
                gateway.expect("GET", inventory, "", null, 401);
                System.out.println("TRADE_HANDOFF_INVENTORY_GATEWAY_OK");
            }
            assertEquals(converted.path("contentDigest"), convertedReview.path("contentDigest"));
            mvc.perform(decision(converted.path("draftId").asText(), 1, "123")).andExpect(status().isForbidden());

            String original = newTradeRequest("live-showcase", null, 0, showcase);
            var draft = saved(post(original, "123", OPS));
            var returnedPacket = freezeForFinding(draft, "live-returned-showcase", "123");
            String returnedPath = findingPath(returnedPacket);
            var returned = saved(signed(HttpMethod.POST, returnedPath + "/findings",
                    findingInput("live-showcase-image-finding", returnedPacket, "USAGE_EVIDENCE_MISSING"), "123", REVIEW_OPS));
            String findingId = returned.path("findingId").asText();
            String correctionPath = returnedPath + "/revisions";

            String id = draft.path("draftId").asText();
            // 图文稿和已送审纯文案是同房独立工作，禁止同修订双送审。
            mvc.perform(submit(id, submitBody("live-showcase-block-double-review", draft), "123", OPS))
                    .andExpect(status().isConflict());
            String showcaseTextId = converted.path("draftId").asText();
            String originalSubmission = submitBody("live-sale-to-showcase-resubmit", converted);
            var showcaseReview = convertedReview;
            var waitingDraft = saved(post(newTradeRequest("live-unsubmitted-showcase", null, 0, showcase), "123", OPS));
            String waitingId = waitingDraft.path("draftId").asText();
            if (gateway != null) {
                var inventory = gateway.ok("GET", PATH + "/handoff-inventory/open-drafts?limit=20", "", "owner-review");
                var rows = inventory.path("items").valueStream().collect(java.util.stream.Collectors.toMap(
                        row -> row.path("draftId").asText(), row -> row.path("state").asText()));
                assertEquals(Map.of(waitingId, "UNSUBMITTED", showcaseTextId, "PENDING_REVIEW", id, "CHANGES_REQUESTED"), rows);
                gateway.expect("GET", PATH + "/handoff-inventory/open-drafts", "", "owner", 403);
                gateway.expect("GET", PATH + "/handoff-inventory/open-drafts", "", "other-broker", 403);
                System.out.println("TRADE_OPEN_DRAFT_INVENTORY_GATEWAY_OK");
            }
            var checkedShowcase = saved(signed(HttpMethod.POST, "/marketing/draft-listing-candidates/check",
                    exactJson(showcase).toString(), "123", OPS));
            assertEquals(exactJson(showcase), exactJson(checkedShowcase));
            var currentGuidance = saved(continuation(waitingDraft, "123", OPS));
            assertEquals("CURRENT", currentGuidance.path("status").asText());
            assertFalse(currentGuidance.has("candidate"));
            mvc.perform(continuation(waitingDraft, "999", OPS)).andExpect(status().isForbidden());
            mvc.perform(continuation(waitingDraft, "123", List.of("listing.read.all", "marketing.draft.write.own")))
                    .andExpect(status().isForbidden());
            mvc.perform(signed(HttpMethod.POST, "/marketing/draft-listing-candidates",
                    "{\"marketingUse\":\"SHOWCASE\",\"ownListingRef\":{\"sourceSystem\":\"legacy-local\",\"sourceId\":\"11\"}}",
                    "123", OPS)).andExpect(status().isBadRequest());
            assertTradeReviewWrites(1, 0);

            loopback(client, fixture, "/return-evidence", fence, Map.of(), JsonNode.class);
            assertEquals(0, candidatePage("COMPLETED_CASE", "123").path("items").size());
            assertEquals(0, candidatePage("FOR_SALE", "123").path("items").size());
            var stillShowcase = candidatePage("SHOWCASE", "123").at("/items/0");
            assertEquals(showcase, stillShowcase);
            assertEquals(showcaseReview, saved(review(showcaseTextId, 1, "123")));

            loopback(client, fixture, "/supplement", fence, Map.of(), JsonNode.class);
            // 补交只增加材料版本；业务尚未确认办结，不能更换成成交案例或恢复在售。
            assertEquals(0, candidatePage("COMPLETED_CASE", "123").path("items").size());
            assertEquals(0, candidatePage("FOR_SALE", "123").path("items").size());
            assertEquals(showcase, candidatePage("SHOWCASE", "123").at("/items/0"));
            var guessedCase = exactJson(showcase).deepCopy();
            guessedCase.put("marketingUse", "COMPLETED_CASE");
            guessedCase.put("expectedBasisRef", "transfer-completion:" + "a".repeat(64));
            mvc.perform(signed(HttpMethod.POST, "/marketing/draft-listing-candidates/check",
                    guessedCase.toString(), "123", OPS)).andExpect(status().isForbidden());
            mvc.perform(signed(HttpMethod.POST, correctionPath,
                    correctionBody("live-early-case", findingId, guessedCase), "123", OPS)).andExpect(status().isForbidden());
            assertEquals(0, count("marketing_trade_draft_correction"));

            var completion = loopback(client, fixture, "/transfer", fence, Map.of(), JsonNode.class);
            assertEquals(approvedSigning.path("signingId"), completion.path("signingId"));
            assertEquals(2, completion.path("evidenceRevision").asLong());
            assertEquals(0, candidatePage("SHOWCASE", "123").path("items").size());
            mvc.perform(decide(showcaseTextId, decisionBody("stale-showcase-decision", showcaseReview, "APPROVE_INTERNAL"),
                    "123", REVIEW_OPS)).andExpect(status().isForbidden());
            assertEquals(showcaseReview, saved(review(showcaseTextId, 1, "123")));
            // 预先核验过但还未送审的样板，不能沿用已经失效的签约用途。
            mvc.perform(submit(waitingId, submitBody("late-showcase-review", waitingDraft), "123", OPS))
                    .andExpect(status().isForbidden());
            assertEquals(waitingDraft, saved(signed(HttpMethod.GET, PATH + "/" + waitingId, "", "123", OPS)));
            mvc.perform(review(waitingId, 1, "123")).andExpect(status().isForbidden());
            assertEquals(showcaseReview, saved(submit(showcaseTextId, originalSubmission, "123", OPS)));
            assertTradeReviewWrites(1, 0);
            assertEquals(0, candidatePage("FOR_SALE", "123").path("items").size());
            mvc.perform(post(newTradeRequest("stale-showcase", null, 0, showcase), "123", OPS)).andExpect(status().isForbidden());
            var completed = candidatePage("COMPLETED_CASE", "123").at("/items/0");
            assertEquals(sale.path("listingRef"), completed.path("listingRef"));
            assertEquals("ON_SALE", completed.path("actualListingStatus").asText());
            assertEquals("SOLD", completed.path("listingStatus").asText());
            assertCandidateStatusMatrix("COMPLETED_CASE", completed);
            assertEquals("2026-12-02T09:00:00Z", completed.path("observedAt").asText());
            assertReceiptBasis(completed, "transfer-completion:", completion.path("completionId").asText());
            assertFalse(completed.toString().contains("synthetic private transfer text"));
            assertEquals(0, candidatePage("COMPLETED_CASE", "999").path("items").size());
            assertEquals(0, candidatePage("COMPLETED_CASE", "456").path("items").size());
            var recovery = saved(continuation(draft, "123", OPS));
            if (gateway != null) {
                String route = continuationPath(draft);
                assertEquals(recovery, gateway.ok("GET", route, "", "owner"));
                assertEquals(recovery, gateway.ok("GET", route, "", "owner"));
                gateway.expect("GET", route, "", "other-broker", 403);
                gateway.expect("GET", route, "", "owner-read", 403);
                gateway.expect("GET", route, "", null, 401);
                gateway.expect("GET", route.replace(draft.path("contentDigest").asText(), "a".repeat(64)), "", "owner", 409);
            }
            assertEquals("CONVERT_TO_COMPLETED_CASE", recovery.path("status").asText());
            assertEquals(exactJson(completed), recovery.path("candidate"));
            assertEquals(3, count("marketing_trade_draft_revision"));
            assertTradeReviewWrites(1, 0);
            // 历史退回与当前可用的办结依据分别校验；不得靠原样板用途另存。
            mvc.perform(signed(HttpMethod.POST, correctionPath, correctionBody("live-stale-correction", findingId),
                    "123", OPS)).andExpect(status().isForbidden());
            var wrongHouse = exactJson(completed);
            wrongHouse.set("listingRef", json.createObjectNode().put("sourceSystem", "legacy-local").put("sourceId", "999"));
            mvc.perform(signed(HttpMethod.POST, correctionPath, correctionBody("live-wrong-house", findingId, wrongHouse),
                    "123", OPS)).andExpect(status().isConflict());
            String update = correctionBody("live-completed", findingId, recovery.path("candidate"));
            var current = gateway == null ? saved(signed(HttpMethod.POST, correctionPath, update, "123", OPS))
                    : gateway.ok("POST", correctionPath, update, "owner");
            if (gateway != null) {
                assertEquals(current, gateway.ok("POST", correctionPath, update, "owner"));
                gateway.expect("POST", correctionPath, update, "other-broker", 403);
                gateway.expect("POST", correctionPath, correctionBody("live-completed", findingId, guessedCase), "owner", 409);
            }
            assertEquals("COMPLETED_CASE", current.path("marketingUse").asText());
            assertEquals(returnedPacket.path("packetId"), current.at("/correctionOrigin/packetId"));
            assertEquals(returned.path("findingId"), current.at("/correctionOrigin/findingId"));
            assertFalse(current.path("publishable").asBoolean(true));
            assertFalse(current.has("imageUuid"));
            assertEquals(current, saved(signed(HttpMethod.POST, correctionPath, update, "123", OPS)));
            assertEquals(returnedPacket, saved(signed(HttpMethod.GET, returnedPath, "", "123", OPS)));
            var oldUse = saved(signed(HttpMethod.GET, returnedPath + "/use-status", "", "123", OPS));
            assertEquals(returned, oldUse.path("finding"));
            assertEquals(current, saved(signed(HttpMethod.GET, oldUse.at("/correction/draftPath").asText(), "", "123", OPS)));
            assertEquals(1, count("marketing_trade_draft_correction"));
            assertEquals(1, count("marketing_trade_image_review_packet"));
            assertEquals(draft, saved(post(original, "123", OPS)));
            assertEquals(draft, saved(signed(HttpMethod.GET, PATH + "/" + id + "/revisions/1", "", "123", OPS)));
            assertEquals(current, saved(signed(HttpMethod.GET, PATH + "/" + id, "", "123", OPS)));
            var checkedCase = saved(signed(HttpMethod.POST, "/marketing/draft-listing-candidates/check",
                    exactJson(completed).toString(), "123", OPS));
            assertEquals(exactJson(completed), exactJson(checkedCase));
            assertTrue(saved(signed(HttpMethod.POST,alternativesRoute,exactJson(completed).toString(),"123",OPS)).path("items").isEmpty());
            mvc.perform(signed(HttpMethod.POST,alternativesRoute,exactJson(completed).toString(),"999",OPS))
                    .andExpect(status().isForbidden());
            if (gateway != null) {
                assertTrue(gateway.ok("POST",alternativesRoute,exactJson(completed).toString(),"owner").path("items").isEmpty());
                gateway.expect("POST",alternativesRoute,exactJson(completed).toString(),"other-broker",403);
            }

            String oldCaseSubmission = submitBody("live-case-old-version", current);
            mvc.perform(submit(id, oldCaseSubmission, "999", OPS)).andExpect(status().isForbidden());
            mvc.perform(submit(id, oldCaseSubmission, "123", List.of("listing.read"))).andExpect(status().isForbidden());
            // 仍有成交资格时，挂牌换版也不能用先前读到的依据送审。
            loopback(client, fixture, "/advance-listing-version", fence, Map.of(), JsonNode.class);
            mvc.perform(signed(HttpMethod.POST,alternativesRoute,exactJson(completed).toString(),"123",OPS))
                    .andExpect(status().isConflict());

            mvc.perform(submit(id, oldCaseSubmission, "123", OPS)).andExpect(status().isConflict());
            mvc.perform(review(id, 2, "123")).andExpect(status().isForbidden());
            assertTradeReviewWrites(1, 0);
            var refreshed = candidatePage("COMPLETED_CASE", "123").at("/items/0");
            assertEquals(completed.path("listingRef"), refreshed.path("listingRef"));
            assertNotEquals(completed.path("listingVersion"), refreshed.path("listingVersion"));
            assertReceiptBasis(refreshed, "transfer-completion:", completion.path("completionId").asText());
            var refresh = saved(continuation(current, "123", OPS));
            assertEquals("REFRESH_LISTING_SOURCE", refresh.path("status").asText());
            assertEquals(exactJson(refreshed), refresh.path("candidate"));
            assertEquals(4, count("marketing_trade_draft_revision"));
            assertTradeReviewWrites(1, 0);
            String refreshDraft = json.createObjectNode().put("requestId", "live-refreshed-case").put("draftId", id)
                    .put("expectedRevision", 2).set("candidate", refresh.path("candidate")).toString();
            var newDraft = saved(post(refreshDraft, "123", OPS));
            mvc.perform(continuation(current, "123", OPS)).andExpect(status().isConflict());
            assertEquals(3, newDraft.path("revision").asInt());
            mvc.perform(submit(id, oldCaseSubmission, "123", OPS)).andExpect(status().isConflict());
            assertTradeReviewWrites(1, 0);

            // 旧房源提供方没有真实挂牌状态字段，兼容回执仍可在升级后核准。
            legacyCheckProjection.set(true);
            String newSubmission = submitBody("live-case-review", newDraft);
            String reviewPath = PATH + "/" + id + "/reviews";
            var caseReview = gateway == null ? saved(submit(id, newSubmission, "123", OPS))
                    : gateway.ok("POST", reviewPath, newSubmission, "owner");
            legacyCheckProjection.set(false);
            if (gateway != null) {
                String receiptPath = PATH + "/" + id + "/revisions/3/review";
                assertEquals(caseReview, gateway.ok("POST", reviewPath, newSubmission, "owner"));
                assertEquals(caseReview, gateway.ok("GET", receiptPath, "", "owner"));
                gateway.expect("GET", receiptPath, "", "other-broker", 403);
            }
            assertNotEquals(showcaseReview.path("reviewId"), caseReview.path("reviewId"));
            assertEquals(newDraft.path("contentDigest"), caseReview.path("contentDigest"));
            assertEquals("PENDING_REVIEW", caseReview.path("status").asText());
            assertTradeReviewWrites(2, 0);
            assertEquals(caseReview, saved(submit(id, newSubmission, "123", OPS)));
            String decisionInput = decisionBody("live-case-decision", caseReview, "APPROVE_INTERNAL");
            String decisionPath = reviewPath + "/decision";
            if (gateway != null) gateway.expect("POST", decisionPath, decisionInput, "owner", 403);
            var decision = gateway == null ? saved(decide(id, decisionInput, "123", REVIEW_OPS))
                    : gateway.ok("POST", decisionPath, decisionInput, "owner-review");
            assertEquals(refreshed.path("basisRef"), decision.path("basisRef"));
            assertEquals("APPROVE_INTERNAL", decision.path("decision").asText());
            assertFalse(decision.path("publishable").asBoolean(true));
            assertEquals(showcaseReview, saved(review(showcaseTextId, 1, "123")));
            assertEquals(caseReview, saved(review(id, 3, "123")));
            assertEquals(5, count("marketing_trade_draft_revision"));
            assertTradeReviewWrites(2, 1);
            var returnedTextDraft = saved(post(newTradeRequest("live-return-text-case", waitingId, 1, refreshed), "123", OPS));
            var returnedTextReview = queued(returnedTextDraft, "live-return-text-submit", "123");
            String textInput = decisionBody("live-return-text-reason", returnedTextReview, "REQUEST_CHANGES");
            String textDecisionPath = PATH + "/" + waitingId + "/reviews/decision";
            String textHistoryPath = PATH + "/" + waitingId + "/revisions/2/review/decision";
            var textReturn = gateway == null
                    ? saved(decide(waitingId, textInput, "123", REVIEW_OPS))
                    : gateway.ok("POST", textDecisionPath, textInput, "owner-review");
            assertEquals("案例表述需要去掉可定位细节", textReturn.path("reason").asText());
            if (gateway != null) {
                gateway.expect("POST", textDecisionPath, textInput, "owner", 403);
                gateway.expect("GET", textHistoryPath, "", "other-broker", 403);
                assertEquals(textReturn, gateway.ok("GET", textHistoryPath, "", "owner"));
                assertEquals(textReturn, gateway.ok("POST", textDecisionPath, textInput, "owner-review"));
            }
            var newText = saved(post(newTradeRequest("live-text-resaved", waitingId, 2, refreshed), "123", OPS));
            var newTextReview = queued(newText, "live-text-resubmitted", "123");
            assertNotEquals(returnedTextReview.path("reviewId"), newTextReview.path("reviewId"));
            assertEquals("PENDING_REVIEW", newTextReview.path("status").asText());
            mvc.perform(decision(waitingId, 3, "123")).andExpect(status().isForbidden());
            assertEquals(textReturn, saved(decision(waitingId, 2, "123")));
            assertEquals(1, count("marketing_trade_draft_return_reason"));
            // 已提交纯文案的旧版不能加图；同一办结来源为图文另开一份待确认的草稿。
            var caseImageDraft = saved(post(newTradeRequest("live-case-image-rights", null, 0, refreshed), "123", OPS));
            assertNotEquals(newDraft.path("draftId"), caseImageDraft.path("draftId"));
            assertEquals(newDraft.path("basisRef"), caseImageDraft.path("basisRef"));
            checkCaseRights(caseImageDraft, "123", false, gateway, true, true);
            // 转交给另一个合成账号，确认旧草稿历史仍可读，但不可重取当前房源依据。
            try {
                loopback(client, fixture, "/remove-current-owner", fence, Map.of(), JsonNode.class);
            } catch (AssertionError failure) {
                throw new AssertionError(fixtureLog(log), failure);
            }
            var noLongerOwned = saved(continuation(newDraft, "123", OPS));
            assertEquals("SOURCE_UNAVAILABLE", noLongerOwned.path("status").asText());
            assertFalse(noLongerOwned.has("candidate"));
            assertEquals(decision, saved(signed(HttpMethod.GET, PATH + "/" + id + "/revisions/3/review/decision",
                    "", "123", REVIEW_OPS)));
            assertEquals(8, count("marketing_trade_draft_revision"));
            assertTradeReviewWrites(4, 2);
            // 恢复合成权属反例后，正式作废必须从同笔真实完成记录独立双人确认。
            loopback(client, fixture, "/restore-test-owner", fence, Map.of(), JsonNode.class);
            assertEquals(exactJson(refreshed), exactJson(candidatePage("COMPLETED_CASE", "123").at("/items/0")));
            loopback(client, fixture, "/void-completion", fence, Map.of(), JsonNode.class);
            assertTrue(candidatePage("COMPLETED_CASE", "123").path("items").isEmpty());
            assertTrue(candidatePage("FOR_SALE", "123").path("items").isEmpty());
            assertTrue(candidatePage("SHOWCASE", "123").path("items").isEmpty());
            mvc.perform(signed(HttpMethod.POST, "/marketing/draft-listing-candidates/check",
                    exactJson(refreshed).toString(), "123", OPS)).andExpect(status().isForbidden());
            var voided = saved(continuation(newDraft, "123", OPS));
            assertEquals("SOURCE_UNAVAILABLE", voided.path("status").asText());
            assertFalse(voided.has("candidate"));
            if (gateway != null) {
                gateway.expect("POST", "/marketing/draft-listing-candidates/check", exactJson(refreshed).toString(), "owner", 403);
                assertEquals(decision, gateway.ok("GET", PATH + "/" + id + "/revisions/3/review/decision", "", "owner-review"));
            }
            assertEquals(8, count("marketing_trade_draft_revision"));
            assertTradeReviewWrites(4, 2);
            System.out.println("TRADE_REAL_INDEPENDENT_VOID_CURRENT_CASE_CLOSED_OK");
            if (gateway != null) System.out.println("TRADE_GATEWAY_REHEARSAL_OK");
            System.out.println("TRADE_MARKETING_REHEARSAL_OK");
        } finally {
            if (base != null && process.isAlive()) {
                try { loopback(client, base, "/stop", fence, Map.of(), JsonNode.class); } catch (Exception ignored) { }
            }
            if (!process.waitFor(6, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                process.waitFor(6, TimeUnit.SECONDS);
            }
        }
    }

    private String continuationPath(JsonNode draft) {
        return PATH + "/" + draft.path("draftId").asText() + "/continuation?revision=" + draft.path("revision").asLong()
                + "&contentDigest=" + draft.path("contentDigest").asText();
    }

    private TradeGateway openTradeGateway(Path work, String rehearsalId) throws Exception {
        if (!Boolean.getBoolean("tradeGatewayRehearsal")) return null;
        Path module = Path.of("../gateway").toRealPath();
        String classpath = Files.readString(module.resolve("target/local-draft-" + rehearsalId + ".classpath")).trim();
        String mockito = java.util.Arrays.stream(classpath.split(java.util.regex.Pattern.quote(java.io.File.pathSeparator)))
                .filter(entry -> Path.of(entry).getFileName().toString().matches("mockito-core-[^/]+[.]jar"))
                .findFirst().orElseThrow();
        Path control = Files.createDirectory(work.resolve("gateway"));
        Files.write(control.resolve("fixture-authority.pkcs8"), authority.getPrivate().getEncoded());
        Files.writeString(control.resolve("fixture-authority.public"), ServiceIdentityCrypto.encodePublicKey(authority.getPublic()));
        var upstream = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        com.sun.net.httpserver.HttpHandler isolatedMarketing = exchange -> {
            try (exchange) {
                // 测试适配只转交收到的请求；Marketing 的实际入口自行验证签名与当前身份。
                byte[] body = exchange.getRequestBody().readNBytes(65537);
                if (body.length > 65536) { exchange.sendResponseHeaders(413, -1); return; }
                var input = request(HttpMethod.valueOf(exchange.getRequestMethod()), exchange.getRequestURI().toString()).content(body);
                for (String header : List.of("Authorization", "Content-Type", AuthzTransportHeaders.REQUEST_BINDING_HEADER,
                        AuthzTransportHeaders.RESPONSE_HEADER)) {
                    var value = exchange.getRequestHeaders().getFirst(header);
                    if (value != null) input.header(header, value);
                }
                var result = mvc.perform(input).andReturn().getResponse();
                for (String header : List.of("Cache-Control", "Content-Type")) {
                    var value = result.getHeader(header);
                    if (value != null) exchange.getResponseHeaders().set(header, value);
                }
                byte[] output = result.getContentAsByteArray();
                exchange.sendResponseHeaders(result.getStatus(), output.length == 0 ? -1 : output.length);
                if (output.length > 0) exchange.getResponseBody().write(output);
            } catch (Exception failure) {
                throw new IOException("Marketing MVC fixture could not handle request", failure);
            }
        };
        upstream.createContext(PATH, isolatedMarketing);
        upstream.createContext("/marketing/draft-listing-candidates", isolatedMarketing);
        upstream.createContext("/marketing/publication/channels/", isolatedMarketing);
        Files.writeString(control.resolve("marketing.port"), Integer.toString(upstream.getAddress().getPort()));
        upstream.start();
        Process gateway = null;
        boolean ready = false;
        try {
            Path log = control.resolve("gateway.log");
            gateway = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-Dreactor.netty.ioWorkerCount=2", "-javaagent:" + mockito, "-cp", classpath,
                    "com.bkanent.gateway.filter.LocalTradeGatewayClasspathTest",
                    control.toString()).directory(module.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
            Path port = control.resolve("gateway.port");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while ((!Files.isRegularFile(port) || Files.size(port) == 0)
                    && gateway.isAlive() && System.nanoTime() < deadline) Thread.sleep(50);
            assertTrue(Files.isRegularFile(port) && Files.size(port) > 0, () -> "Gateway fixture did not start: " + fixtureLog(log));
            URI uri = URI.create("http://127.0.0.1:" + Integer.parseInt(Files.readString(port).trim()));
            ready = true;
            return new TradeGateway(gateway, upstream, uri, log);
        } finally {
            if (!ready) {
                upstream.stop(0);
                if (gateway != null) gateway.destroyForcibly();
            }
        }
    }

    private final class TradeGateway implements AutoCloseable {
        private final Process process;
        private final com.sun.net.httpserver.HttpServer upstream;
        private final URI base;
        private final Path log;
        private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

        private TradeGateway(Process process, com.sun.net.httpserver.HttpServer upstream, URI base, Path log) {
            this.process = process;
            this.upstream = upstream;
            this.base = base;
            this.log = log;
        }

        JsonNode ok(String method, String path, String body, String token) throws Exception {
            var response = expect(method, path, body, token, 200);
            assertEquals("no-store", response.headers().firstValue("Cache-Control").orElse(""));
            return json.readTree(response.body()).path("data");
        }

        void discardSuccess(String method, String path, String body, String token) throws Exception {
            var request = HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(8))
                    .method(method, HttpRequest.BodyPublishers.ofString(body))
                    .header("Authorization", "Bearer " + token).header("Content-Type", "application/json");
            var response = client.send(request.build(), HttpResponse.BodyHandlers.discarding());
            assertEquals(200, response.statusCode(), () -> "Gateway receipt-body-loss fixture: " + fixtureLog(log));
        }

        HttpResponse<String> expect(String method, String path, String body, String token, int status) throws Exception {
            var request = HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(8))
                    .method(method, body.isEmpty() ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
            if (token != null) request.header("Authorization", "Bearer " + token);
            if (!body.isEmpty()) request.header("Content-Type", "application/json");
            var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertEquals(status, response.statusCode(), () -> "Gateway rehearsal: " + method + " " + path + " " + response.body()
                    + "\n" + fixtureLog(log));
            return response;
        }

        @Override public void close() throws InterruptedException {
            try {
                process.destroy();
                if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
            } finally {
                upstream.stop(0);
            }
        }
    }

    private void assertTradeReviewWrites(long reviews, long decisions) {
        assertEquals(reviews, count("marketing_trade_draft_review"));
        assertEquals(decisions, count("marketing_trade_draft_decision"));
        assertEquals(0, count("marketing_workflow_draft_approval"));
    }

    private static void assertReceiptBasis(JsonNode item, String prefix, String receiptId) {
        assertFalse(receiptId.isBlank());
        String binding = String.join("\n", "listing-marketing-trade-candidate:v1",
                item.at("/listingRef/sourceSystem").asText(), item.at("/listingRef/sourceId").asText(),
                item.path("listingVersion").asText(), item.path("marketingUse").asText(), receiptId,
                Long.toString(Instant.parse(item.path("observedAt").asText()).toEpochMilli()));
        assertEquals(prefix + AuthzCanonicalHash.bodyHash(binding.getBytes(StandardCharsets.UTF_8)),
                item.path("basisRef").asText());
    }

    private static String fixtureLog(Path log) {
        try {
            String contents = Files.readString(log);
            return contents.substring(Math.max(0, contents.length() - 3500));
        } catch (IOException ignored) {
            return "no fixture output";
        }
    }

    private <T> T loopback(HttpClient client, URI base, String path, String fence, Object payload, Class<T> type) throws Exception {
        var request = HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(8))
                .header("X-Trade-Rehearsal", fence).POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload))).build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() == 422) {
            throw new RagException(RagErrorCode.valueOf(json.readTree(response.body()).path("error").asText()));
        }
        assertEquals(200, response.statusCode(), "Listing fixture failed at " + path);
        return json.readValue(response.body(), type);
    }

    private void assertCandidateStatusMatrix(String use, JsonNode expected) throws Exception {
        // 过滤依据是真实挂牌状态；案例的 SOLD 用途投影不能替代它。
        for (String filters : List.of("", ",\"includeStatuses\":[\"ON_SALE\"]", ",\"excludeStatuses\":[\"SOLD\"]",
                ",\"includeStatuses\":[\"ON_SALE\",\"SOLD\"],\"excludeStatuses\":[\"SOLD\"]")) {
            assertEquals(exactJson(expected), exactJson(candidatePage(use, "123", filters).at("/items/0")));
        }
        for (String filters : List.of(",\"includeStatuses\":[\"SOLD\"]", ",\"excludeStatuses\":[\"ON_SALE\"]",
                ",\"includeStatuses\":[\"ON_SALE\",\"SOLD\"],\"excludeStatuses\":[\"ON_SALE\"]")) {
            assertEquals(0, candidatePage(use, "123", filters).path("items").size());
        }
    }

    private JsonNode candidatePage(String use, String actor) throws Exception {
        return candidatePage(use, actor, "");
    }

    private JsonNode candidatePage(String use, String actor, String filters) throws Exception {
        return saved(signed(HttpMethod.POST, "/marketing/draft-listing-candidates",
                "{\"marketingUse\":\"" + use + "\"" + filters + "}", actor, OPS));
    }

    private com.fasterxml.jackson.databind.node.ObjectNode exactJson(JsonNode item) {
        var exact = json.createObjectNode().put("marketingUse", item.path("marketingUse").asText())
                .put("expectedListingVersion", item.path("listingVersion").asText())
                .put("expectedBasisRef", item.path("basisRef").asText());
        exact.set("listingRef", item.path("listingRef"));
        return exact;
    }

    private String newTradeRequest(String requestId, String id, long revision, JsonNode item) {
        var body = json.createObjectNode().put("requestId", requestId).put("expectedRevision", revision);
        if (id != null) body.put("draftId", id);
        body.set("candidate", exactJson(item));
        return body.toString();
    }

    private JsonNode saved(MockHttpServletRequestBuilder request) throws Exception {
        return json.readTree(mvc.perform(request).andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andReturn().getResponse().getContentAsString()).path("data");
    }

    private String body(String key, String draft, long revision, String use, String version) {
        var node = json.createObjectNode().put("requestId", key).put("expectedRevision", revision);
        if (draft != null) node.put("draftId", draft);
        var candidate = node.putObject("candidate").put("marketingUse", use).put("expectedListingVersion", version)
                .put("expectedBasisRef", (switch (use) {
                    case "SHOWCASE" -> "signing-approval:";
                    case "COMPLETED_CASE" -> "transfer-completion:";
                    default -> "listing-snapshot:";
                }) + "c".repeat(64));
        candidate.putObject("listingRef").put("sourceSystem", "legacy-local").put("sourceId", "10");
        return node.toString();
    }

    private long count(String table) { return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class); }

    private MockHttpServletRequestBuilder post(String body, String actor, List<String> ops) {
        return signed(HttpMethod.POST, PATH, body, actor, ops);
    }

    private MockHttpServletRequestBuilder signed(HttpMethod method, String path, String body, String actor, List<String> ops) {
        return signed(method, path, body, actor, ops, null);
    }

    private MockHttpServletRequestBuilder signed(HttpMethod method, String path, String body, String actor, List<String> ops,
                                                 String query) {
        return makeSigned(method, path, body, actor, ops, query, null);
    }

    private MockHttpServletRequestBuilder caseSigned(HttpMethod method, String path, String body, String actor,
                                                     List<String> ops, long department) {
        return makeSigned(method, path, body, actor, ops, null, department);
    }

    private MockHttpServletRequestBuilder makeSigned(HttpMethod method, String path, String body, String actor, List<String> ops,
                                                      String query, Long department) {
        return signWithIdentities(method,path,body,actor,ops,query,department,null);
    }

    private MockHttpServletRequestBuilder signWithIdentities(HttpMethod method,String path,String body,String actor,List<String> ops,
                                                            String query,Long department,Map<String,Long> scopedIds) {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        long now = Instant.now().getEpochSecond();
        byte[] random = new byte[32];
        new java.security.SecureRandom().nextBytes(random);
        String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        String digest = AuthzCanonicalHash.bodyHash(bytes);
        var binding = new RequestBinding("gateway", "marketing-content-service", method.name(), path, path,
                AuthzWireCodec.parseQuery(query), UUID.randomUUID().toString(), null, null, digest, digest, nonce, now, now + 60);
        var ids = scopedIds!=null ? scopedIds : department == null ? Map.of("BROKER", 41L) : Map.of("BROKER", 41L,
                AuthzContract.DEPARTMENT_IDENTITY, department, AuthzContract.COMPANY_IDENTITY, 11L);
        var permissions = department == null ? ops : AuthzOperationPolicy.requiredPermissions(ops);
        var operations = department == null ? ops : AuthzOperationPolicy.contextOperations(ops);
        var snap = AuthzSignature.sign(new AuthorizationSnapshot(actor, 1, 1, false, permissions, null, ids,
                AuthzContract.ALGORITHM, "issuer", null), authority.getPrivate());
        String hash = AuthzCanonicalHash.snapshotHash(snap);
        var context = AuthzSignature.sign(new AuthorizationContext(actor, 1, 0, hash, operations, "marketing-content-service",
                binding.requestId(), null, null, digest, AuthzCanonicalHash.resolveRequestHash(TOKEN, binding),
                nonce, now, now + 60, now + 300, ids, AuthzContract.ALGORITHM, "issuer", null), authority.getPrivate());
        var freshness = AuthzSignature.sign(new AuthzFreshness(actor, 1, 0, AuthorizationStatus.ACTIVE, hash,
                now, now + 20, nonce, AuthzContract.ALGORITHM, "issuer", null), authority.getPrivate());
        return request(method, query == null ? path : path + "?" + query).contentType(MediaType.APPLICATION_JSON).content(bytes).header("Authorization", "Bearer " + TOKEN)
                .header(AuthzTransportHeaders.REQUEST_BINDING_HEADER, AuthzWireCodec.encodeBinding(binding))
                .header(AuthzTransportHeaders.RESPONSE_HEADER, AuthzWireCodec.encodeResponse(new AuthzResponse(snap, context, freshness)));
    }
}
