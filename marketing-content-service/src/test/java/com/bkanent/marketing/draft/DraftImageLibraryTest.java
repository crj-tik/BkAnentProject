package com.bkanent.marketing.draft;

import com.bkanent.common.authz.AuthorizationContext;
import com.bkanent.common.authz.AuthorizationSnapshot;
import com.bkanent.common.authz.AuthorizationStatus;
import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzFreshness;
import com.bkanent.common.authz.AuthzIngressFilter;
import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.authz.AuthzSignature;
import com.bkanent.common.authz.AuthzTransportHeaders;
import com.bkanent.common.authz.AuthzWireCodec;
import com.bkanent.common.authz.RequestBinding;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.marketing.campaign.DepartmentPublicationDeliveryLedger;
import com.bkanent.marketing.campaign.PublicationOnSiteDisplay;
import com.bkanent.marketing.campaign.PublicationRightsDispositionLedger;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.bkanent.marketing.draft.DraftImageSelectionService.ImageRef;
import static com.bkanent.marketing.draft.MarketingDraftWorkflowHandler.WRITE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class DraftImageLibraryTest {
    private static final String BASE = "/marketing/draft-images/library";
    private static final String SERVICE = "marketing-content-service";
    private static final String KEY = "library-test-key";
    private static final String TOKEN = "library-test-token";
    private static final long OWNER = 7;
    private static final long MEMBER = 8;
    private static final Map<String, Long> STORE = Map.of("COMPANY", 11L, "ORG_STORE", 111L, "STORE", 311L);
    private static final Map<String, Long> OTHER_STORE = Map.of("COMPANY", 11L, "ORG_STORE", 222L);
    private static final Map<String, Long> LEGACY_ONLY = Map.of("BROKER", 7L, "STORE", 111L);
    private static final Map<String, Long> OTHER_COMPANY = Map.of("COMPANY", 22L, "ORG_STORE", 333L);
    private static final byte[] EMPTY = new byte[0];
    private final ObjectMapper json = new ObjectMapper();
    private EmbeddedDatabase source;
    private JdbcTemplate jdbc;
    private DraftImageLibraryService library;
    private ReviewedImageArtifacts generatedSource;
    private KeyPair authority;
    private MockMvc mvc;
    private ImageRef first;
    private byte[] generatedPng;
    private RootDerivativeGrantService grantService;
    private RootDerivativeGrantController derivativeApplications;
    private RootDerivativeDraftService derivativeFixture;
    private DraftImageCandidateLedger candidateFixture;
    private KeyPair workerFixture;

    @BeforeEach
    void setUp() throws Exception {
        source = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2)
                .addScripts("classpath:draft/image-selection-fixture.sql", "classpath:draft/image-library-fixture.sql").build();
        jdbc = new JdbcTemplate(source);
        jdbc.execute("SET MODE MySQL");
        Path migration = Path.of("sql/migrations/20261207_marketing_publication_library_share_withdrawal.sql");
        if (!Files.isRegularFile(migration)) migration = Path.of("..").resolve(migration);
        Path derivative = migration.resolveSibling("20261209_marketing_derivative_root_grant.sql");
        Path revoke = migration.resolveSibling("20261209_marketing_derivative_root_revocation.sql");
        new ResourceDatabasePopulator(new FileSystemResource(migration), new FileSystemResource(derivative),
                new FileSystemResource(revoke),
                new FileSystemResource(migration.resolveSibling("20261215_marketing_derivative_application_origin.sql")),
                new FileSystemResource(migration.resolveSibling("20261209_marketing_root_derivative_draft.sql")),
                new FileSystemResource(migration.resolveSibling("20261209_marketing_root_derivative_publication.sql")),
                new FileSystemResource(migration.resolveSibling("20261209_marketing_root_derivative_edit.sql")),
                new FileSystemResource(migration.resolveSibling("20261209_marketing_derivative_parent_binding.sql")),
                new FileSystemResource(migration.resolveSibling("20261209_marketing_derivative_withdrawal_notice.sql")),
                new FileSystemResource(migration.resolveSibling("20261209_marketing_derivative_notice_delivery.sql")),
                new FileSystemResource(migration.resolveSibling("20261209_marketing_derivative_draft_restoration.sql")),
                new FileSystemResource(migration.resolveSibling("20261212_marketing_private_image_import.sql"))).execute(source);
        generatedSource = mock(ReviewedImageArtifacts.class);
        var beans = new StaticListableBeanFactory(Map.of("generatedSource", generatedSource));
        var proxy = new ProxyFactory(new DraftImageLibraryService(jdbc, beans.getBeanProvider(ReviewedImageArtifacts.class)));
        proxy.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(source), new AnnotationTransactionAttributeSource()));
        library = (DraftImageLibraryService) proxy.getProxy();
        authority = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var ingress = new AuthzIngressFilter("/marketing", SERVICE, AuthzContract.MAX_BODY_BYTES,
                Map.of(KEY, ServiceIdentityCrypto.encodePublicKey(authority.getPublic())));
        var drafts = new MarketingDraftJdbcStore(jdbc, json);
        var selections = new DraftImageSelectionService(jdbc, drafts, library);
        var selectionProxy = new ProxyFactory(selections);
        selectionProxy.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(source), new AnnotationTransactionAttributeSource()));
        workerFixture=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var led=new ProxyFactory(new DraftImageCandidateLedger(jdbc,drafts,java.time.Clock.systemUTC(),"hr-media-test",workerFixture.getPublic()));
        led.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(source), new AnnotationTransactionAttributeSource()));
        var candidateLedger=(DraftImageCandidateLedger)led.getProxy();
        candidateFixture=candidateLedger;
        var workflowProxy = new ProxyFactory(new MarketingDraftWorkflowService(drafts, selections, json,
                java.time.Clock.systemUTC(), generatedSource));
        workflowProxy.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(source), new AnnotationTransactionAttributeSource()));
        var grants = new ProxyFactory(new RootDerivativeGrantService(jdbc, library));
        grants.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(source), new AnnotationTransactionAttributeSource()));
        grantService = (RootDerivativeGrantService) grants.getProxy();
        var derivatives = new ProxyFactory(new RootDerivativeDraftService(jdbc, grantService));
        derivatives.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(source), new AnnotationTransactionAttributeSource()));
        var derivativeDrafts = (RootDerivativeDraftService) derivatives.getProxy();
        derivativeFixture=derivativeDrafts;
        var publications = new ProxyFactory(new RootDerivativePublicationService(jdbc, grantService, derivativeDrafts));
        publications.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(source), new AnnotationTransactionAttributeSource()));
        derivativeApplications=new RootDerivativeGrantController(grantService);
        mvc = MockMvcBuilders.standaloneSetup(new DraftImageLibraryController(library),
                derivativeApplications,
                new RootDerivativeDraftController(derivativeDrafts),
                new RootDerivativePublicationController((RootDerivativePublicationService) publications.getProxy()),
                new DraftImageController(candidateLedger, (DraftImageSelectionService) selectionProxy.getProxy(),
                        (MarketingDraftWorkflowService) workflowProxy.getProxy()),
                new DraftReviewImageController((MarketingDraftWorkflowService) workflowProxy.getProxy()))
                .setControllerAdvice(new com.bkanent.common.authz.AuthzRestExceptionHandler()).addFilters(ingress).build();
        generatedPng = png(0xd4c391);
        first = seed(new ImageRef(UUID.randomUUID(), 1, hash(generatedPng)), OWNER);
        when(generatedSource.readSource(first)).thenReturn(generatedPng);
    }

    @AfterEach
    void close() {
        if (source != null) source.shutdown();
    }

    @Test
    void anEditedHeadDoesNotBecomeSelectableAndExplicitPublicationRetainsHistory() throws Exception {
        String path = BASE + "/" + first.imageUuid();
        byte[] edited = png(0x7a56bc);
        var second = new ImageRef(first.imageUuid(), 2, hash(edited));
        get(path, OWNER, STORE).andExpect(status().isNotFound());
        get(exact(path, first), OWNER, STORE).andExpect(status().isNotFound());
        get(path + "/draft", OWNER, STORE).andExpect(jsonPath("$.data.version").value(1));
        get(exact(path + "/draft", first), OWNER, STORE).andExpect(content().bytes(generatedPng));
        get(path + "/draft", MEMBER, STORE).andExpect(status().isForbidden());
        publish(path, first, OWNER).andExpect(status().isOk());
        get(path, MEMBER, STORE).andExpect(status().isNotFound());
        scope(path, "STORE", OWNER, STORE).andExpect(status().isOk());
        get(exact(path, first), MEMBER, STORE).andExpect(status().isOk()).andExpect(content().bytes(generatedPng));
        get(path, MEMBER, OTHER_STORE).andExpect(status().isNotFound());
        get(path, MEMBER, LEGACY_ONLY).andExpect(status().isNotFound());
        save(path, first, edited, MEMBER).andExpect(status().isForbidden());
        save(path, first, edited, OWNER).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.imageUuid").value(first.imageUuid().toString()))
                .andExpect(jsonPath("$.data.version").value(2)).andExpect(jsonPath("$.data.contentHash").value(second.contentHash()));
        publish(path, first, OWNER).andExpect(status().isConflict());
        save(path, first, png(0x112233), OWNER).andExpect(status().isConflict());
        save(path, new ImageRef(first.imageUuid(), 2, "a".repeat(64)), png(0x112233), OWNER).andExpect(status().isConflict());
        get(path, OWNER, STORE).andExpect(jsonPath("$.data.version").value(1));
        get(BASE, MEMBER, STORE).andExpect(jsonPath("$.data[0].version").value(1));
        get(exact(path, second), OWNER, STORE).andExpect(status().isNotFound());
        get(exact(path, second), MEMBER, STORE).andExpect(status().isNotFound());
        get(exact(path + "/draft", second), MEMBER, STORE).andExpect(status().isForbidden());
        get(exact(path + "/draft", second), OWNER, STORE).andExpect(content().bytes(edited));
        publish(path, second, MEMBER).andExpect(status().isForbidden());
        assertThat(count("marketing_publication_image_upgrade")).isZero();
        publish(path, second, OWNER).andExpect(status().isOk());
        publish(path, second, OWNER).andExpect(status().isOk());
        assertThat(jdbc.query("""
                SELECT image_uuid,image_revision,image_hash FROM marketing_publication_image_upgrade
                """, (rs, row) -> new ImageRef(UUID.fromString(rs.getString(1)), rs.getLong(2), rs.getString(3))))
                .containsExactly(second);
        get(path, OWNER, STORE).andExpect(jsonPath("$.data.version").value(2));
        get(BASE, MEMBER, STORE).andExpect(jsonPath("$.data[0].version").value(2));
        get(exact(path, second), MEMBER, STORE).andExpect(status().isOk()).andExpect(content().bytes(edited))
                .andExpect(content().contentType(MediaType.IMAGE_PNG)).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"));
        get(exact(path, first), OWNER, STORE).andExpect(status().isNotFound());
        get(exact(path, new ImageRef(first.imageUuid(), 2, "b".repeat(64))), OWNER, STORE).andExpect(status().isNotFound());
        assertThat(jdbc.queryForList("SELECT image_revision FROM marketing_draft_image_success", Long.class)).containsExactly(1L);
        assertThat(jdbc.queryForList("SELECT image_hash FROM marketing_draft_image_success", String.class)).containsExactly(first.contentHash());
        assertThat(jdbc.queryForList("SELECT image_revision FROM marketing_draft_image_publication_history", Long.class)).containsExactly(1L);
        assertThat(jdbc.queryForList("SELECT image_hash FROM marketing_draft_image_publication_history", String.class)).containsExactly(first.contentHash());
        assertThat(jdbc.queryForList("SELECT image_revision FROM marketing_draft_image_edit", Long.class)).containsExactly(2L);
        assertThat(count("marketing_draft_image_selection")).isZero();
        assertThat(count("marketing_workflow_draft_approval")).isZero();
    }

    @Test
    void sharedMemberCanSelectOnlyTheCurrentPublishedVersion() throws Exception {
        var drafts = new MarketingDraftJdbcStore(jdbc, json);
        String id = "mwd-" + UUID.randomUUID();
        String draftHash = "a".repeat(64);
        drafts.newDraft(id, MEMBER);
        drafts.revision(id, 1, draftHash, json.createObjectNode(), json.createObjectNode(), Instant.now());
        String path = BASE + "/" + first.imageUuid();
        byte[] edited = png(0x2aaabb);
        var second = new ImageRef(first.imageUuid(), 2, hash(edited));
        select(MEMBER, STORE, id, draftHash, first).andExpect(status().isForbidden());
        publish(path, first, OWNER).andExpect(status().isOk());
        scope(path, "STORE", OWNER, STORE).andExpect(status().isOk());
        save(path, first, edited, OWNER).andExpect(status().isOk());
        select(MEMBER, STORE, id, draftHash, first).andExpect(status().isOk());
        select(MEMBER, STORE, id, draftHash, second).andExpect(status().isForbidden());
        publish(path, second, OWNER).andExpect(status().isOk());
        select(MEMBER, STORE, id, draftHash, first).andExpect(status().isForbidden());
        select(MEMBER, OTHER_STORE, id, draftHash, second).andExpect(status().isForbidden());
        select(MEMBER, STORE, id, draftHash, second).andExpect(status().isOk());
        assertThat(jdbc.queryForList("SELECT selected_image_revision FROM marketing_draft_image_selection", Long.class))
                .containsExactly(2L);
        scope(path, "OWNER", OWNER, STORE).andExpect(status().isOk());
        select(MEMBER, STORE, id, draftHash, second).andExpect(status().isForbidden());
        var newDraft = "mwd-" + UUID.randomUUID();
        drafts.newDraft(newDraft, MEMBER);
        drafts.revision(newDraft, 1, draftHash, json.createObjectNode(), json.createObjectNode(), Instant.now());
        select(MEMBER, STORE, newDraft, draftHash, second).andExpect(status().isForbidden());
        assertThat(jdbc.queryForList("SELECT draft_content_id FROM marketing_draft_image_selection", String.class))
                .containsExactly(id);
        assertThat(jdbc.queryForList("SELECT selected_image_revision FROM marketing_draft_image_selection", Long.class))
                .containsExactly(2L);
        assertThat(count("marketing_workflow_draft_approval")).isZero();
    }

    @Test
    void onlyAnOwnerReturningAnExistingShareToPrivateRecordsAWithdrawal() throws Exception {
        String path = BASE + "/" + first.imageUuid();
        publish(path, first, OWNER).andExpect(status().isOk());
        scope(path, "OWNER", OWNER, Map.of()).andExpect(status().isOk());
        assertThat(withdrawals()).isEmpty();
        scope(path, "STORE", OWNER, STORE).andExpect(status().isOk());
        scope(path, "COMPANY", OWNER, STORE).andExpect(status().isOk());
        scope(path, "OWNER", MEMBER, STORE).andExpect(status().isForbidden());
        assertThat(withdrawals()).isEmpty();

        scope(path, "OWNER", OWNER, Map.of()).andExpect(status().isOk());
        scope(path, "OWNER", OWNER, Map.of()).andExpect(status().isOk());
        var firstEvent = withdrawals();
        assertThat(firstEvent).singleElement().satisfies(event -> {
            assertThat(event.image()).isEqualTo(first.imageUuid());
            assertThat(event.actor()).isEqualTo(OWNER);
            assertThat(event.previousScope()).isEqualTo("COMPANY");
            assertThat(event.previousScopeId()).isEqualTo(11L);
            assertThat(event.withdrawnAt()).isNotNull();
        });

        scope(path, "STORE", OWNER, STORE).andExpect(status().isOk());
        scope(path, "OWNER", OWNER, Map.of()).andExpect(status().isOk());
        assertThat(withdrawals()).containsAll(firstEvent).hasSize(2).anySatisfy(event -> {
            assertThat(event.id()).isNotEqualTo(firstEvent.get(0).id());
            assertThat(event.previousScope()).isEqualTo("STORE");
            assertThat(event.previousScopeId()).isEqualTo(111L);
        });
    }

    @Test
    void withdrawalJournalAndShareRemovalCommitInTheSameTransaction() throws Exception {
        String path = BASE + "/" + first.imageUuid();
        publish(path, first, OWNER).andExpect(status().isOk());
        scope(path, "STORE", OWNER, STORE).andExpect(status().isOk());
        jdbc.execute("ALTER TABLE marketing_publication_library_share_withdrawal ADD CONSTRAINT fixture_no_withdrawal "
                + "CHECK (withdrawn_by <> " + OWNER + ")");
        assertThatThrownBy(() -> scope(path, "OWNER", OWNER, STORE)).hasRootCauseInstanceOf(SQLException.class);
        get(path, MEMBER, STORE).andExpect(status().isOk());
        assertThat(withdrawals()).isEmpty();

        jdbc.execute("ALTER TABLE marketing_publication_library_share_withdrawal DROP CONSTRAINT fixture_no_withdrawal");
        jdbc.execute("CREATE TABLE fixture_no_removal(image_uuid CHAR(36) PRIMARY KEY "
                + "REFERENCES marketing_draft_image_share(image_uuid))");
        jdbc.update("INSERT INTO fixture_no_removal VALUES (?)", first.imageUuid().toString());
        assertThatThrownBy(() -> scope(path, "OWNER", OWNER, STORE)).hasRootCauseInstanceOf(SQLException.class);
        get(path, MEMBER, STORE).andExpect(status().isOk());
        assertThat(withdrawals()).isEmpty();

        jdbc.execute("DROP TABLE fixture_no_removal");
        scope(path, "OWNER", OWNER, STORE).andExpect(status().isOk());
        get(path, MEMBER, STORE).andExpect(status().isNotFound());
        assertThat(withdrawals()).hasSize(1);
    }

    private List<Withdrawal> withdrawals() {
        return jdbc.query("""
                SELECT withdrawal_id,image_uuid,withdrawn_by,previous_scope,previous_scope_id,withdrawn_at
                FROM marketing_publication_library_share_withdrawal
                """, (rs, row) -> new Withdrawal(UUID.fromString(rs.getString(1)), UUID.fromString(rs.getString(2)),
                rs.getLong(3), rs.getString(4), rs.getLong(5), rs.getTimestamp(6).toInstant()));
    }

    private record Withdrawal(UUID id, UUID image, long actor, String previousScope, long previousScopeId,
                              Instant withdrawnAt) { }

    @Test
    void derivativeRequestAndDecisionArePrivateVersionedAndIdempotent() throws Exception {
        String base = "/marketing/draft-images/derivative-applications";
        String imagePath = BASE + "/" + first.imageUuid();
        var application = json.createObjectNode().put("sourceImageUuid", first.imageUuid().toString())
                .put("requestedUse", "仅门店内部培训海报");
        var blank = application.deepCopy().put("requestedUse", "  ");
        derivativePut(base + "/requests/initial", MEMBER, STORE, blank).andExpect(status().isBadRequest());
        derivativePut(base + "/requests/initial", MEMBER, STORE, application).andExpect(status().isForbidden());
        publish(imagePath, first, OWNER).andExpect(status().isOk());
        scope(imagePath, "STORE", OWNER, STORE).andExpect(status().isOk());
        derivativePut(base + "/requests/initial", MEMBER, OTHER_STORE, application).andExpect(status().isForbidden());
        var created = derivativePut(base + "/requests/initial", MEMBER, STORE, application).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store")).andReturn().getResponse().getContentAsString();
        String id = json.readTree(created).at("/data/applicationId").textValue();
        derivativePut(base + "/requests/initial", MEMBER, STORE, application).andExpect(status().isOk())
                .andExpect(content().json(created));
        derivativePut(base + "/requests/initial", MEMBER, STORE, application.deepCopy().put("requestedUse", "公开广告"))
                .andExpect(status().isConflict());
        derivativePut(base + "/requests/expiry", MEMBER, STORE, application.deepCopy().put("expiresAt", "2000-01-01"))
                .andExpect(status().isBadRequest());
        get(base + "/sources/" + first.imageUuid() + "/pending", OWNER, STORE).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].applicationId").value(id));
        get(base + "/sources/" + first.imageUuid() + "/pending", MEMBER, STORE).andExpect(status().isForbidden());
        get(base + "/" + id, 9L, STORE).andExpect(status().isForbidden());

        var reject = json.createObjectNode().put("decision", "REJECT").put("reason", "需缩小使用范围");
        derivativePut(base + "/" + id + "/decision", MEMBER, STORE, reject).andExpect(status().isForbidden());
        derivativePut(base + "/" + id + "/decision", OWNER, STORE, reject.deepCopy().put("reason", "   "))
                .andExpect(status().isBadRequest());
        var refused = derivativePut(base + "/" + id + "/decision", OWNER, STORE, reject).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.grant").doesNotExist()).andReturn().getResponse().getContentAsString();
        String decisionId = json.readTree(refused).at("/data/decision/decisionId").textValue();
        derivativePut(base + "/" + id + "/decision", OWNER, STORE, reject).andExpect(status().isOk()).andExpect(content().json(refused));
        get(base + "/" + id, MEMBER, STORE).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.outcome.decision.answer.reason").value("需缩小使用范围"));
        derivativePut(base + "/requests/unlinked", MEMBER, STORE, application.deepCopy().put("requestedUse", "门店培训"))
                .andExpect(status().isConflict());
        var linked = application.deepCopy().put("previousDecisionId", decisionId);
        derivativePut(base + "/requests/unchanged", MEMBER, STORE, linked).andExpect(status().isConflict());
        linked.put("requestedUse", "本店新人培训");
        String retry = derivativePut(base + "/requests/retry", MEMBER, STORE, linked).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String retryId = json.readTree(retry).at("/data/applicationId").textValue();
        derivativePut(base + "/requests/retry", MEMBER, STORE, linked).andExpect(status().isOk()).andExpect(content().json(retry));
        derivativePut(base + "/requests/other-retry", MEMBER, STORE, linked).andExpect(status().isConflict());
        var approve = json.createObjectNode().put("decision", "APPROVE");
        derivativePut(base + "/" + id + "/decision", OWNER, STORE, approve).andExpect(status().isConflict());
        // 原决定在新申请出现后重放，也只能读回原拒绝，不能办理新待办。
        derivativePut(base + "/" + id + "/decision", OWNER, STORE, reject)
                .andExpect(status().isOk()).andExpect(content().json(refused));
        get(base + "/sources/" + first.imageUuid() + "/pending", OWNER, STORE)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].applicationId").value(retryId))
                .andExpect(jsonPath("$.data[0].previousDecisionId").value(decisionId));
        get(base + "/" + id, MEMBER, STORE).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.outcome.decision.answer.reason").value("需缩小使用范围"));
        get(base + "/" + retryId, 9L, STORE).andExpect(status().isForbidden());
        assertThat(count("marketing_derivative_decision")).isOne();
        assertThat(count("marketing_workflow_draft")).isZero();
        String granted = derivativePut(base + "/" + retryId + "/decision", OWNER, STORE, approve).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.grant.granteeUserId").value(Long.toString(MEMBER)))
                .andExpect(jsonPath("$.data.grant.approvedScopeRef").value(retryId))
                .andExpect(jsonPath("$.data.grant.upstreamGrants").isEmpty())
                .andExpect(jsonPath("$.data.grant.expiresAt").doesNotExist()).andReturn().getResponse().getContentAsString();
        derivativePut(base + "/" + retryId + "/decision", OWNER, STORE, approve).andExpect(status().isOk()).andExpect(content().json(granted));
        assertThat(count("marketing_derivative_application")).isEqualTo(2);
        assertThat(count("marketing_derivative_decision")).isEqualTo(2);
        assertThat(count("marketing_derivative_root_grant")).isOne();
        String grantId = json.readTree(granted).at("/data/grant/grantId").textValue();
        String revoke = base + "/grants/" + grantId + "/revocation";
        call("PUT", revoke, MEMBER, STORE, List.of(WRITE), MediaType.APPLICATION_JSON, EMPTY).andExpect(status().isForbidden());
        call("PUT", revoke, OWNER, STORE, List.of(), MediaType.APPLICATION_JSON, EMPTY).andExpect(status().isForbidden());
        call("PUT", revoke, 9L, STORE, List.of(WRITE), MediaType.APPLICATION_JSON, EMPTY).andExpect(status().isForbidden());
        String revocation = call("PUT", revoke, OWNER, STORE, List.of(WRITE), MediaType.APPLICATION_JSON, EMPTY)
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.grant.grantId").value(grantId))
                .andReturn().getResponse().getContentAsString();
        call("PUT", revoke, OWNER, STORE, List.of(WRITE), MediaType.APPLICATION_JSON, EMPTY)
                .andExpect(status().isOk()).andExpect(content().json(revocation));
        get(base + "/" + retryId, MEMBER, STORE).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.outcome.grant.grantId").value(grantId))
                .andExpect(jsonPath("$.data.revocation.grant.grantId").value(grantId));
        derivativePut(base + "/" + retryId + "/decision", OWNER, STORE, approve).andExpect(status().isOk()).andExpect(content().json(granted));
        assertThat(count("marketing_derivative_root_grant")).isOne();
        assertThat(count("marketing_derivative_root_revocation")).isOne();
        assertThat(count("marketing_workflow_draft")).isZero();
    }

    @Test
    void signedExternalImportWithTheSameBytesCannotInheritNativeOriginOrShareScope() throws Exception {
        var original = BASE + "/" + first.imageUuid();
        publish(original, first, OWNER).andExpect(status().isOk());
        scope(original, "STORE", OWNER, STORE).andExpect(status().isOk());
        get(exact(original, first), MEMBER, STORE).andExpect(status().isOk()).andExpect(content().bytes(generatedPng));
        var importedResponse = importImage("same-image", MEMBER, generatedPng).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.sourceKind").value("EXTERNAL_UPLOAD"))
                .andExpect(jsonPath("$.data.visibility").value("PRIVATE"))
                .andExpect(jsonPath("$.data.publishable").value(false))
                .andExpect(jsonPath("$.data.parentImageUuid").doesNotExist())
                .andExpect(jsonPath("$.data.grantId").doesNotExist()).andReturn().getResponse().getContentAsString();
        var ref = json.treeToValue(json.readTree(importedResponse).at("/data/image"), ImageRef.class);
        assertThat(ref.imageUuid()).isNotEqualTo(first.imageUuid());
        assertThat(ref.version()).isOne();
        assertThat(ref.contentHash()).isEqualTo(first.contentHash());
        importImage("same-image", MEMBER, generatedPng).andExpect(status().isOk()).andExpect(content().json(importedResponse));
        importImage("same-image", MEMBER, png(0x663399)).andExpect(status().isConflict());
        var copy = BASE + "/imports/" + ref.imageUuid();
        get(copy, MEMBER, STORE).andExpect(status().isOk()).andExpect(content().json(importedResponse));
        get(exact(copy, ref), MEMBER, STORE).andExpect(status().isOk()).andExpect(content().bytes(generatedPng))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"));
        get(copy, OWNER, STORE).andExpect(status().isNotFound());
        get(exact(copy, ref), OWNER, STORE).andExpect(status().isNotFound());
        get(exact(copy, new ImageRef(ref.imageUuid(), 1, "f".repeat(64))), MEMBER, STORE).andExpect(status().isNotFound());

        String ordinary = BASE + "/" + ref.imageUuid();
        get(ordinary, MEMBER, STORE).andExpect(status().isNotFound());
        get(ordinary + "/draft", MEMBER, STORE).andExpect(status().isForbidden());
        // 外部上传持有同摘要的私有字节，也不是平台原生草稿，不能借原生精确读或编辑历史。
        get(exact(ordinary + "/draft", ref), MEMBER, STORE).andExpect(status().isForbidden());
        save(ordinary, ref, png(0x778899), MEMBER).andExpect(status().isForbidden());
        assertThat(count("marketing_draft_image_edit")).isZero();
        publish(ordinary, ref, MEMBER).andExpect(status().isForbidden());
        scope(ordinary, "STORE", MEMBER, STORE).andExpect(status().isForbidden());
        derivativePut("/marketing/draft-images/derivative-applications/requests/imported-is-not-native",
                MEMBER, STORE, json.createObjectNode().put("sourceImageUuid", ref.imageUuid().toString())
                        .put("requestedUse", "合成培训图片")).andExpect(status().isForbidden());
        get(BASE + "/owned-originals", MEMBER, STORE).andExpect(jsonPath("$.data.items").isEmpty());
        var inventory = BASE + "/handoff-inventory";
        get(inventory, MEMBER, STORE).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].kind").value("EXTERNAL_UPLOAD"))
                .andExpect(jsonPath("$.data.items[0].imageUuid").value(ref.imageUuid().toString()))
                .andExpect(jsonPath("$.data.items[0].published").doesNotExist());
        get(inventory, OWNER, STORE).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].imageUuid").value(first.imageUuid().toString()));
        var separate = importImage("same-image", OWNER, generatedPng).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(json.readTree(separate).at("/data/image/imageUuid")).isNotEqualTo(json.readTree(importedResponse).at("/data/image/imageUuid"));
        var altered = png(0x663399);
        String alteredResponse = importImage("new-externally-edited", MEMBER, altered).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sourceKind").value("EXTERNAL_UPLOAD"))
                .andExpect(jsonPath("$.data.publishable").value(false))
                .andReturn().getResponse().getContentAsString();
        var alteredRef = json.treeToValue(json.readTree(alteredResponse).at("/data/image"), ImageRef.class);
        assertThat(alteredRef.imageUuid()).isNotEqualTo(ref.imageUuid());
        assertThat(alteredRef.contentHash()).isNotEqualTo(first.contentHash());
        get(exact(BASE + "/imports/" + alteredRef.imageUuid(), alteredRef), MEMBER, STORE).andExpect(status().isOk())
                .andExpect(content().bytes(altered));
        assertThat(count("marketing_private_image_import")).isEqualTo(3);
        assertThat(count("marketing_draft_image_success")).isOne();
        assertThat(count("marketing_draft_image_publication")).isOne();
        assertThat(count("marketing_derivative_root_grant")).isZero();
        assertThat(count("marketing_root_derivative_draft")).isZero();
    }

    @Test
    void externalImportStripsMetadataAndRejectsUnboundOrMalformedInputs() throws Exception {
        String base = BASE + "/imports?requestId=private-sample";
        call("POST", base, OWNER, STORE, List.of(), MediaType.IMAGE_PNG, generatedPng).andExpect(status().isForbidden());
        mvc.perform(request(HttpMethod.POST, URI.create(base)).contentType(MediaType.IMAGE_PNG).content(generatedPng))
                .andExpect(status().isUnauthorized());
        call("POST", base + "&sourceImageUuid=" + first.imageUuid(), OWNER, STORE, List.of(WRITE), MediaType.IMAGE_PNG,
                generatedPng).andExpect(status().isBadRequest());
        assertThatThrownBy(() -> AuthzWireCodec.parseQuery("requestId=private-sample&requestId=second"))
                .isInstanceOf(com.bkanent.common.authz.AuthzException.class);
        importImage("invalid", OWNER, new byte[60]).andExpect(status().isBadRequest());
        byte[] padded = Arrays.copyOf(generatedPng, generatedPng.length + 1);
        importImage("padded", OWNER, padded).andExpect(status().isBadRequest());
        importImage("over-limit", OWNER, new byte[AuthzContract.MAX_BODY_BYTES + 1]).andExpect(status().isBadRequest());

        // 带文本区块的重新上传只保存像素数据，请求摘要仍指向收到的原始字节。
        byte[] text = ("Comment" + (char) 0 + "isolated-metadata-marker").getBytes(StandardCharsets.UTF_8);
        byte[] kind = "tEXt".getBytes(StandardCharsets.US_ASCII);
        var crc = new java.util.zip.CRC32();
        crc.update(kind);
        crc.update(text);
        byte[] withMetadata = ByteBuffer.allocate(generatedPng.length + 12 + text.length)
                .put(generatedPng, 0, 33).putInt(text.length).put(kind).put(text).putInt((int) crc.getValue())
                .put(generatedPng, 33, generatedPng.length - 33).array();
        var reply = importImage("metadata", OWNER, withMetadata).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        var imported = json.treeToValue(json.readTree(reply).at("/data/image"), ImageRef.class);
        get(exact(BASE + "/imports/" + imported.imageUuid(), imported), OWNER, STORE).andExpect(status().isOk())
                .andExpect(content().bytes(generatedPng));
        importImage("metadata", OWNER, generatedPng).andExpect(status().isConflict());
        assertThat(count("marketing_private_image_import")).isOne();
    }

    @Test
    void sameExactCompletedCasePrivateImportNeverBecomesShared() throws Exception {
        var fixture=Path.of("scripts/verification/fixtures");
        if (!Files.isDirectory(fixture)) fixture=Path.of("../scripts/verification/fixtures");
        for (String file:List.of("marketing-hr-private-import-origin.sql","marketing-hr-private-import-manager.sql")) {
            var ddl=Files.readString(fixture.resolve(file));
            // 只在 H2 夹具去除独立的 MySQL 辅助索引，保留完整 FK / 唯一性和检查。
            jdbc.execute(ddl.replaceFirst("(?m),\\s*KEY ix_mhpio_author\\([^\\n]+\\)", ""));
        }
        var env=new org.springframework.mock.env.MockEnvironment().withProperty("server.address","127.0.0.1")
                .withProperty("handoff.hr-rehearsal.company-id","11");
        library.bindHrPrivateImportOrigin(new MarketingHrPrivateImportOrigin(jdbc,env));
        var sourceIds=Map.of("COMPANY",11L,"ORG_STORE",111L,"STORE",311L,"BROKER",71L);
        var receiverIds=Map.of("COMPANY",11L,"ORG_STORE",111L,"STORE",311L,"BROKER",81L);
        byte[] sample=png(0x285977);
        var reply=call("POST",BASE+"/imports?requestId=hr-private-native-source",OWNER,sourceIds,List.of(WRITE),MediaType.IMAGE_PNG,sample)
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        var image=json.treeToValue(json.readTree(reply).at("/data/image"),ImageRef.class);
        String path=BASE+"/imports/"+image.imageUuid();
        byte[] kept=jdbc.queryForObject("SELECT png_bytes FROM marketing_private_image_import WHERE image_uuid=?",byte[].class,image.imageUuid().toString());
        assertThat(kept).isNotEmpty();
        assertThat(count("marketing_hr_private_import_origin")).isOne();
        var ref=UUID.randomUUID(); String manifest="b".repeat(64),receipt="c".repeat(64);
        var scoped=new com.bkanent.common.authz.HrHandoffCompletionEvidence.Target(new com.bkanent.common.authz.HrHandoffCustomerOriginRpc.CaseSource(
                ref,11,OWNER,MEMBER,"a".repeat(64)),111,1,manifest);
        var complete=new java.util.concurrent.atomic.AtomicBoolean(false);
        var manager=new MarketingHrPrivateImportManager(jdbc,(r,v,t,e)->{
            if (!complete.get() || !ref.equals(r) || v!=1 || !scoped.binding().equals(t) || !receipt.equals(e))
                throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.PERMISSION_DENIED);
        });
        get(path,MEMBER,receiverIds).andExpect(status().isNotFound());
        library.bindCaseImportManager(manager);
        get(path,MEMBER,receiverIds).andExpect(status().isNotFound());
        new TransactionTemplate(new DataSourceTransactionManager(source)).executeWithoutResult(tx->
                manager.installVerified(scoped,image.imageUuid(),image.contentHash(),81,receipt));
        get(path,MEMBER,receiverIds).andExpect(status().isForbidden());
        complete.set(true);
        get(path,MEMBER,receiverIds).andExpect(status().isOk()).andExpect(jsonPath("$.data.visibility").value("PRIVATE"))
                .andExpect(jsonPath("$.data.publishable").value(false));
        get(exact(path,image),MEMBER,receiverIds).andExpect(status().isOk()).andExpect(content().bytes(kept))
                .andExpect(header().string("Cache-Control","no-store"));
        get(path,9,receiverIds).andExpect(status().isNotFound());
        get(path,MEMBER,Map.of("COMPANY",11L,"ORG_STORE",222L,"BROKER",81L)).andExpect(status().isNotFound());
        get(path,MEMBER,Map.of("COMPANY",11L,"ORG_STORE",111L,"BROKER",82L)).andExpect(status().isNotFound());
        get(exact(path,new ImageRef(image.imageUuid(),1,"d".repeat(64))),MEMBER,receiverIds).andExpect(status().isNotFound());
        get(BASE+"/"+image.imageUuid(),MEMBER,receiverIds).andExpect(status().isNotFound());
        assertThat(jdbc.queryForObject("SELECT owner_user_id FROM marketing_private_image_import WHERE image_uuid=?",Long.class,image.imageUuid().toString())).isEqualTo(OWNER);
        assertThat(count("marketing_draft_image_publication")).isZero();
        assertThat(count("marketing_draft_image_share")).isZero();
        complete.set(false);
        get(exact(path,image),MEMBER,receiverIds).andExpect(status().isForbidden());
        System.out.println("HR_PRIVATE_UNSHARED_SIGNED_EXACT_USE_NO_AUTHOR_OR_PUBLICATION_CHANGE_OK");
    }

    @Test
    void realPrivateImportWithCommittedPagesUsesOriginalOwnerReceiptAndCurrentReadBoundary() throws Exception {
        var paths=new java.util.ArrayList<String>();
        for(String file:List.of("marketing-hr-handoff-ingress.sql","marketing-hr-handoff-case-workflow.sql","marketing-hr-private-import-origin.sql",
                "marketing-hr-private-import-manager.sql","marketing-hr-private-import-prepare.sql","marketing-hr-bundle-claim.sql"))
            paths.add("../scripts/verification/fixtures/"+file);
        for(String file:List.of("20261223_marketing_hr_successor_responsibility.sql","20261225_marketing_hr_case_batch_progress.sql","20261225_marketing_hr_final_page_progress.sql","20261225_marketing_hr_review_pending.sql",
                "20261225_marketing_hr_committed_progress.sql","20261225_hr_local_source_index.sql","20261225_hr_local_partial_prepare.sql",
                "20261225_hr_final_prepare.sql","20261225_hr_committed_page.sql","20261225_marketing_hr_paged_receipt.sql"))
            paths.add("../sql/migrations/"+file);
        for(String file:paths)for(var stmt:Files.readString(Path.of(file)).replace(" CHARACTER SET ascii COLLATE ascii_bin","")
                .replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4","").replace(" ENGINE=InnoDB","")
                .replaceFirst("(?m),\\s*KEY ix_mhpio_author\\([^\\n]+\\)","").split(";\\s*\\n"))
            if(!stmt.isBlank())jdbc.execute(stmt);
        var env=new org.springframework.mock.env.MockEnvironment().withProperty("server.address","127.0.0.1").withProperty("handoff.hr-rehearsal.company-id","11");
        library.bindHrPrivateImportOrigin(new MarketingHrPrivateImportOrigin(jdbc,env));
        var owner=Map.of("COMPANY",11L,"ORG_STORE",111L,"STORE",311L,"BROKER",71L);
        var receiver=Map.of("COMPANY",11L,"ORG_STORE",111L,"STORE",311L,"BROKER",81L);
        byte[] sample=png(0x285977);
        var reply=call("POST",BASE+"/imports?requestId=hr-paged-private-real-source",OWNER,owner,List.of(WRITE),MediaType.IMAGE_PNG,sample)
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        var image=json.treeToValue(json.readTree(reply).at("/data/image"),ImageRef.class);
        String path=BASE+"/imports/"+image.imageUuid();
        byte[] original=jdbc.queryForObject("SELECT png_bytes FROM marketing_private_image_import WHERE image_uuid=?",byte[].class,image.imageUuid().toString());
        var handoff=new com.bkanent.marketing.handoff.MarketingHrPagedPrivateFixture(jdbc,image.imageUuid(),OWNER,MEMBER,81);
        com.bkanent.marketing.handoff.MarketingHrDirectSourceEffectFixture.installFixturePrivateOwnerFence(jdbc);
        jdbc.update("INSERT INTO marketing_hr_private_scope_fence(actor_id,case_ref,version_no,target_digest) VALUES(?,?,1,?)",OWNER,handoff.caseRef().toString(),handoff.targetDigest());
        var suspended=new TransactionTemplate(new DataSourceTransactionManager(source));
        suspended.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
        var manager=new MarketingHrPrivateImportManager(jdbc,(r,v,t,e)->suspended.executeWithoutResult(ignored->{
            if(!handoff.visible(r,v,t,e))throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.PERMISSION_DENIED);
        }),true,true);
        manager.bindSuccessor(new com.bkanent.marketing.handoff.MarketingHrSuccessorResponsibility(jdbc));
        library.bindCaseImportManager(manager);
        get(path,OWNER,owner).andExpect(status().isOk());
        get(path,MEMBER,receiver).andExpect(status().isNotFound());
        handoff.commit(()->org.junit.jupiter.api.Assertions.assertDoesNotThrow(()->{
            get(path,OWNER,owner).andExpect(status().isOk());
            get(path,MEMBER,receiver).andExpect(status().isConflict());
        }));
        get(path,OWNER,owner).andExpect(status().isForbidden());
        get(path,MEMBER,receiver).andExpect(status().isOk()).andExpect(jsonPath("$.data.visibility").value("PRIVATE")).andExpect(jsonPath("$.data.publishable").value(false));
        get(exact(path,image),MEMBER,receiver).andExpect(status().isOk()).andExpect(content().bytes(original));
        get(path,9,receiver).andExpect(status().isNotFound());
        assertThat(jdbc.queryForObject("SELECT owner_user_id FROM marketing_private_image_import WHERE image_uuid=?",Long.class,image.imageUuid().toString())).isEqualTo(OWNER);
        assertThat(count("marketing_draft_image_publication")).isZero();
        assertThat(count("marketing_draft_image_share")).isZero();
        System.out.println("HR_MARKETING_REAL_HTTP_PRIVATE_UNSHARED_COMMITTED_PAGES_CURRENT_RECEIVER_ONLY_ORIGINAL_AUTHOR_BYTES_OK");
        // B拥有自己的原图，同时持有A已真实交接的私图；在第二张同一B→C单提交两项。
        var ownReply=call("POST",BASE+"/imports?requestId=hr-paged-successor-own-source",MEMBER,receiver,List.of(WRITE),MediaType.IMAGE_PNG,png(0x675921))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        var own=json.treeToValue(json.readTree(ownReply).at("/data/image"),ImageRef.class);
        var ownPath=BASE+"/imports/"+own.imageUuid();
        byte[] ownBytes=jdbc.queryForObject("SELECT png_bytes FROM marketing_private_image_import WHERE image_uuid=?",byte[].class,own.imageUuid().toString());
        var firstHistory=jdbc.queryForMap("SELECT * FROM marketing_hr_private_import_manager WHERE image_uuid=?",image.imageUuid().toString());
        var c=Map.of("COMPANY",11L,"ORG_STORE",111L,"STORE",311L,"BROKER",91L);
        var second=new com.bkanent.marketing.handoff.MarketingHrPagedPrivateFixture(jdbc,List.of(image.imageUuid(),own.imageUuid()),MEMBER,9,91,handoff);
        assertThat(second.caseRef()).isNotEqualTo(handoff.caseRef());
        jdbc.update("INSERT INTO marketing_hr_private_scope_fence(actor_id,case_ref,version_no,target_digest) VALUES(?,?,1,?)",MEMBER,second.caseRef().toString(),second.targetDigest());
        var secondManager=new MarketingHrPrivateImportManager(jdbc,(r,v,t,e)->suspended.executeWithoutResult(ignored->{
            if(!handoff.visible(r,v,t,e)&&!second.visible(r,v,t,e))throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.PERMISSION_DENIED);
        }),true,true);
        secondManager.bindSuccessor(new com.bkanent.marketing.handoff.MarketingHrSuccessorResponsibility(jdbc));library.bindCaseImportManager(secondManager);
        get(exact(path,image),MEMBER,receiver).andExpect(status().isOk()).andExpect(content().bytes(original));
        get(exact(ownPath,own),MEMBER,receiver).andExpect(status().isOk()).andExpect(content().bytes(ownBytes));
        get(path,9,c).andExpect(status().isNotFound());get(ownPath,9,c).andExpect(status().isNotFound());
        second.commit(()->org.junit.jupiter.api.Assertions.assertDoesNotThrow(()->{
            get(path,9,c).andExpect(status().isConflict());get(ownPath,9,c).andExpect(status().isConflict());
        }));
        get(exact(path,image),9,c).andExpect(status().isOk()).andExpect(content().bytes(original));
        get(exact(ownPath,own),9,c).andExpect(status().isOk()).andExpect(content().bytes(ownBytes));
        get(path,MEMBER,receiver).andExpect(status().isNotFound());get(ownPath,MEMBER,receiver).andExpect(status().isForbidden());
        get(path,OWNER,owner).andExpect(status().isForbidden());
        assertThat(jdbc.queryForMap("SELECT * FROM marketing_hr_private_import_manager WHERE image_uuid=?",image.imageUuid().toString())).isEqualTo(firstHistory);
        assertThat(jdbc.queryForObject("SELECT owner_user_id FROM marketing_private_image_import WHERE image_uuid=?",Long.class,image.imageUuid().toString())).isEqualTo(OWNER);
        assertThat(jdbc.queryForObject("SELECT owner_user_id FROM marketing_private_image_import WHERE image_uuid=?",Long.class,own.imageUuid().toString())).isEqualTo(MEMBER);
        assertThat(count("marketing_hr_successor_transition")).isOne();assertThat(count("marketing_hr_successor_head")).isOne();
        assertThat(count("marketing_hr_paged_resource")).isEqualTo(3);
        assertThat(count("marketing_draft_image_publication")).isZero();assertThat(count("marketing_draft_image_share")).isZero();
        System.out.println("HR_MARKETING_REAL_PAGED_PRIVATE_A_B_C_INHERITED_AND_OWN_ACTUAL_HTTP_ORIGINAL_BYTES_AND_FIRST_HISTORY_OK");
    }

    @Test
    void privateImportActualPreparedReceiptAndManagerApplicationStayInvisibleUntilLedgerComplete() throws Exception {
        var fixture=Path.of("scripts/verification/fixtures");
        if (!Files.isDirectory(fixture)) fixture=Path.of("../scripts/verification/fixtures");
        for (String file:List.of("marketing-hr-handoff-ingress.sql","marketing-hr-handoff-case-workflow.sql","marketing-hr-private-import-origin.sql","marketing-hr-private-import-manager.sql","marketing-hr-private-import-prepare.sql","marketing-hr-bundle-claim.sql")) {
            var ddl=Files.readString(fixture.resolve(file));
            // 只在 H2 夹具去除独立的 MySQL 辅助索引，保留完整 FK / 唯一性和检查。
            for(var stmt:ddl.replace(" CHARACTER SET ascii COLLATE ascii_bin","").replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4","").replace(" ENGINE=InnoDB","")
                    .replaceFirst("(?m),\\s*KEY ix_mhpio_author\\([^\\n]+\\)", "").split(";\\s*\\n"))
                if(!stmt.isBlank())jdbc.execute(stmt);
        }
        var env=new org.springframework.mock.env.MockEnvironment().withProperty("server.address","127.0.0.1")
                .withProperty("handoff.hr-rehearsal.company-id","11");
        library.bindHrPrivateImportOrigin(new MarketingHrPrivateImportOrigin(jdbc,env));
        var sourceIds=Map.of("COMPANY",11L,"ORG_STORE",111L,"STORE",311L,"BROKER",71L);
        var receiverIds=Map.of("COMPANY",11L,"ORG_STORE",111L,"STORE",311L,"BROKER",81L);
        byte[] sample=png(0x285977);
        var reply=call("POST",BASE+"/imports?requestId=hr-private-native-source",OWNER,sourceIds,List.of(WRITE),MediaType.IMAGE_PNG,sample)
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        var image=json.treeToValue(json.readTree(reply).at("/data/image"),ImageRef.class);
        String path=BASE+"/imports/"+image.imageUuid();
        byte[] kept=jdbc.queryForObject("SELECT png_bytes FROM marketing_private_image_import WHERE image_uuid=?",byte[].class,image.imageUuid().toString());
        assertThat(kept).isNotEmpty();
        assertThat(count("marketing_hr_private_import_origin")).isOne();
        var handoff=new com.bkanent.marketing.handoff.MarketingHrDirectSourceEffectFixture(jdbc,image.imageUuid(),OWNER,MEMBER,81,true);
        com.bkanent.marketing.handoff.MarketingHrDirectSourceEffectFixture.installFixturePrivateOwnerFence(jdbc);
        jdbc.update("INSERT INTO marketing_hr_private_scope_fence(actor_id,case_ref,version_no,target_digest) VALUES(?,?,1,?)",
                OWNER,handoff.caseRef().toString(),handoff.targetDigest());
        var scopedDigest=jdbc.queryForObject("SELECT signed_scope_digest FROM marketing_hr_private_import_origin WHERE image_uuid=?",
                String.class,image.imageUuid().toString());
        jdbc.update("UPDATE marketing_hr_private_import_origin SET signed_scope_digest=? WHERE image_uuid=?","d".repeat(64),image.imageUuid().toString());
        handoff.prepareDeniesChangedSnapshot();
        assertThat(count("marketing_hr_private_import_prepare")).isZero();
        jdbc.update("UPDATE marketing_hr_private_import_origin SET signed_scope_digest=? WHERE image_uuid=?",scopedDigest,image.imageUuid().toString());
        var suspended=new TransactionTemplate(new DataSourceTransactionManager(source));
        suspended.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
        var manager=new MarketingHrPrivateImportManager(jdbc,(r,v,t,e)->suspended.executeWithoutResult(ignored->{
            if(!handoff.persistedVisible(r,v,t,e))throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.PERMISSION_DENIED);
        }),true,true);
        // 双向都走实际私图 GET，只有中央办结且同案成员保持原状才能切换现经办。
        library.bindCaseImportManager(manager);
        String prepared=handoff.prepare();
        get(path,OWNER,sourceIds).andExpect(status().isOk());
        assertThat(count("marketing_hr_private_import_prepare")).isOne();
        assertThat(count("marketing_hr_private_import_manager")).isZero();
        get(path,MEMBER,receiverIds).andExpect(status().isNotFound());
        String effect=handoff.apply();
        assertThat(count("marketing_hr_private_import_manager")).isOne();
        assertThat(handoff.replay()).isEqualTo(effect);
        get(path,OWNER,sourceIds).andExpect(status().isOk());
        var aggregate=handoff.useExactPrivateV2FixtureReceipt(jdbc,prepared,effect);
        get(path,OWNER,sourceIds).andExpect(status().isOk()); // 仅有本域 v2，不得提前改现经办。
        get(path,MEMBER,receiverIds).andExpect(status().isConflict());
        handoff.markAllFixtureEffects(aggregate);
        assertThat(handoff.replay()).isEqualTo(effect);
        get(path,OWNER,sourceIds).andExpect(status().isForbidden());
        get(exact(path,image),OWNER,sourceIds).andExpect(status().isForbidden());
        assertThat(count("marketing_hr_private_import_manager")).isOne();
        get(path,MEMBER,receiverIds).andExpect(status().isOk()).andExpect(jsonPath("$.data.visibility").value("PRIVATE"))
                .andExpect(jsonPath("$.data.publishable").value(false));
        get(exact(path,image),MEMBER,receiverIds).andExpect(status().isOk()).andExpect(content().bytes(kept))
                .andExpect(header().string("Cache-Control","no-store"));
        get(path,9,receiverIds).andExpect(status().isNotFound());
        get(path,MEMBER,Map.of("COMPANY",11L,"ORG_STORE",222L,"BROKER",81L)).andExpect(status().isNotFound());
        get(path,MEMBER,Map.of("COMPANY",11L,"ORG_STORE",111L,"BROKER",82L)).andExpect(status().isNotFound());
        get(exact(path,new ImageRef(image.imageUuid(),1,"d".repeat(64))),MEMBER,receiverIds).andExpect(status().isNotFound());
        get(BASE+"/"+image.imageUuid(),MEMBER,receiverIds).andExpect(status().isNotFound());
        assertThat(jdbc.queryForObject("SELECT owner_user_id FROM marketing_private_image_import WHERE image_uuid=?",Long.class,image.imageUuid().toString())).isEqualTo(OWNER);
        assertThat(count("marketing_draft_image_publication")).isZero();
        assertThat(count("marketing_draft_image_share")).isZero();
        var saved=jdbc.queryForMap("SELECT member_version,member_prepare,member_effect FROM marketing_hr_bundle_member WHERE member_id=?",image.imageUuid().toString());
        jdbc.update("UPDATE marketing_hr_bundle_member SET member_version=? WHERE member_id=?","8".repeat(64),image.imageUuid().toString());
        get(path,OWNER,sourceIds).andExpect(status().isConflict());
        get(path,MEMBER,receiverIds).andExpect(status().isConflict());
        jdbc.update("DELETE FROM marketing_hr_bundle_member WHERE member_id=?",image.imageUuid().toString());
        get(path,OWNER,sourceIds).andExpect(status().isConflict());
        get(path,MEMBER,receiverIds).andExpect(status().isConflict());
        jdbc.update("""
                INSERT INTO marketing_hr_bundle_member(case_ref,version_no,member_kind,member_id,member_version,member_prepare,member_effect)
                VALUES(?,1,'PRIVATE_PNG',?,?,?,?)
                """,handoff.caseRef().toString(),image.imageUuid().toString(),saved.get("member_version"),saved.get("member_prepare"),saved.get("member_effect"));
        get(exact(path,image),MEMBER,receiverIds).andExpect(status().isOk()).andExpect(content().bytes(kept));
        jdbc.update("DELETE FROM marketing_hr_case_domain_receipt WHERE case_ref=? AND domain_name='AGENT' AND effect_name='EFFECTIVE'",
                handoff.caseRef().toString());
        get(path,OWNER,sourceIds).andExpect(status().isForbidden());
        get(path,MEMBER,receiverIds).andExpect(status().isForbidden());
        System.out.println("HR_PRIVATE_IMPORT_REAL_PREPARE_APPLY_EFFECT_HIDDEN_UNTIL_LEDGER_COMPLETE_FIXTURE_ONLY_OK");
        System.out.println("HR_PRIVATE_IMPORT_V2_CUTOFF_EXACT_MEMBER_AND_ALL_FOUR_RECEIPTS_OK");
    }

    @Test
    void successorPrivateImageTwoDistinctCasesKeepsNativeBytesAndFirstEffect() throws Exception {
        var root=Path.of("scripts/verification/fixtures");
        if(!Files.isDirectory(root))root=Path.of("../scripts/verification/fixtures");
        for(String name:List.of("marketing-hr-handoff-ingress.sql","marketing-hr-handoff-case-workflow.sql",
            "marketing-hr-private-import-origin.sql","marketing-hr-private-import-manager.sql","marketing-hr-private-import-prepare.sql","marketing-hr-bundle-claim.sql")){
            for(var stmt:Files.readString(root.resolve(name)).replace(" CHARACTER SET ascii COLLATE ascii_bin","")
                .replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4","").replace(" ENGINE=InnoDB","")
                .replaceFirst("(?m),\\s*KEY ix_mhpio_author\\([^\\n]+\\)", "").split(";\\s*\\n"))
                if(!stmt.isBlank())jdbc.execute(stmt);
        }
        var delta=Path.of("sql/migrations/20261223_marketing_hr_successor_responsibility.sql");
        if(!Files.isRegularFile(delta))delta=Path.of("../sql/migrations/20261223_marketing_hr_successor_responsibility.sql");
        for(var stmt:Files.readString(delta).replace(" CHARACTER SET ascii COLLATE ascii_bin","").replace(" ENGINE=InnoDB","").split(";\\s*\\n"))
            if(!stmt.isBlank())jdbc.execute(stmt);
        var env=new org.springframework.mock.env.MockEnvironment().withProperty("server.address","127.0.0.1")
            .withProperty("handoff.hr-rehearsal.company-id","11");
        library.bindHrPrivateImportOrigin(new MarketingHrPrivateImportOrigin(jdbc,env));
        var a=Map.of("COMPANY",11L,"ORG_STORE",111L,"STORE",311L,"BROKER",71L);
        var b=Map.of("COMPANY",11L,"ORG_STORE",111L,"STORE",311L,"BROKER",81L);
        var c=Map.of("COMPANY",11L,"ORG_STORE",111L,"STORE",311L,"BROKER",91L);
        byte[] sample=png(0x285977);
        var reply=call("POST",BASE+"/imports?requestId=hr-private-successive-source",OWNER,a,List.of(WRITE),MediaType.IMAGE_PNG,sample)
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        var image=json.treeToValue(json.readTree(reply).at("/data/image"),ImageRef.class);
        var path=BASE+"/imports/"+image.imageUuid();
        var oldBytes=jdbc.queryForObject("SELECT png_bytes FROM marketing_private_image_import WHERE image_uuid=?",byte[].class,image.imageUuid().toString());
        var first=new com.bkanent.marketing.handoff.MarketingHrDirectSourceEffectFixture(jdbc,image.imageUuid(),OWNER,MEMBER,81,true);
        com.bkanent.marketing.handoff.MarketingHrDirectSourceEffectFixture.installFixturePrivateOwnerFence(jdbc);
        jdbc.update("INSERT INTO marketing_hr_private_scope_fence(actor_id,case_ref,version_no,target_digest) VALUES(?,?,1,?)",
             OWNER,first.caseRef().toString(),first.targetDigest());
        String p=first.prepare(),e=first.apply();
        var aggregated=first.useExactPrivateV2FixtureReceipt(jdbc,p,e);
        first.markAllFixtureEffects(aggregated);
        var oldRow=jdbc.queryForMap("SELECT * FROM marketing_hr_private_import_manager WHERE image_uuid=?",image.imageUuid().toString());
        var suspended=new TransactionTemplate(new DataSourceTransactionManager(source));
        suspended.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
        var manager=new MarketingHrPrivateImportManager(jdbc,(r,v,t,x)->suspended.executeWithoutResult(st->{
            if(!first.persistedVisible(r,v,t,x))throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.PERMISSION_DENIED);
        }),true,true);
        manager.bindSuccessor(new com.bkanent.marketing.handoff.MarketingHrSuccessorResponsibility(jdbc));
        library.bindCaseImportManager(manager);
        get(path,MEMBER,b).andExpect(status().isOk());
        get(path,9,c).andExpect(status().isNotFound());
        var second=new com.bkanent.marketing.handoff.MarketingHrDirectSourceEffectFixture(jdbc,image.imageUuid(),MEMBER,9,91,true,false,first);
        assertThat(second.caseRef()).isNotEqualTo(first.caseRef());
        // 即使现场保留 COMPLETE，失去一域原回执也不可准备新案。只在测试库拆装这一条确切原收据。
        String oldCase=first.caseRef().toString();
        var original=jdbc.queryForMap("""
                SELECT version_no,receipt_id FROM marketing_hr_case_domain_receipt
                 WHERE case_ref=? AND domain_name='AGENT' AND effect_name='EFFECTIVE'
                """,oldCase);
        assertThat(jdbc.update("""
                DELETE FROM marketing_hr_case_domain_receipt WHERE case_ref=? AND version_no=? AND domain_name='AGENT' AND effect_name='EFFECTIVE'
                """,oldCase,original.get("version_no"))).isOne();
        try { second.prepareDeniesChangedSnapshot(); }
        finally {
            assertThat(jdbc.update("""
                INSERT INTO marketing_hr_case_domain_receipt(case_ref,version_no,domain_name,effect_name,receipt_id)
                VALUES(?,?,'AGENT','EFFECTIVE',?)
                """,oldCase,original.get("version_no"),original.get("receipt_id"))).isOne();
        }
        String p2=second.prepare();
        get(path,MEMBER,b).andExpect(status().isOk());
        get(path,9,c).andExpect(status().isNotFound());
        String e2=second.apply();
        var aggregated2=second.useExactPrivateV2FixtureReceipt(jdbc,p2,e2);
        assertThat(e2).isNotEqualTo(e);
        get(path,9,c).andExpect(status().isConflict());
        second.markAllFixtureEffects(aggregated2);
        get(exact(path,image),9,c).andExpect(status().isOk()).andExpect(content().bytes(oldBytes)).andExpect(header().string("Cache-Control","no-store"));
        get(path,MEMBER,b).andExpect(status().isNotFound());
        get(path,OWNER,a).andExpect(status().isForbidden());
        get(path,9,Map.of("COMPANY",11L,"ORG_STORE",222L,"BROKER",91L)).andExpect(status().isNotFound());
        assertThat(first.replay()).isEqualTo(e);
        assertThat(second.replay()).isEqualTo(e2);
        assertThat(jdbc.queryForMap("SELECT * FROM marketing_hr_private_import_manager WHERE image_uuid=?",image.imageUuid().toString())).isEqualTo(oldRow);
        assertThat(count("marketing_hr_successor_transition")).isOne();
        assertThat(count("marketing_hr_successor_head")).isOne();
        assertThat(count("marketing_draft_image_share")).isZero();
        assertThat(count("marketing_draft_image_publication")).isZero();
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named="BK_HR_MARKETING_JDBC",matches="jdbc:mysql://127[.]0[.]0[.]1:[0-9]+/bk_marketing([?][^ ]*)?")
    void privateOnlyNativeScopeRequiresActualActorFenceAndKeepsOriginalBytesAfterRestart() throws Exception {
        // 必须是刚初始化且只在 127.0.0.1 的一次性原生库，不能以 H2 或无关库替代。
        var url=System.getenv("BK_HR_MARKETING_JDBC");
        var nativeSource=new org.springframework.jdbc.datasource.DriverManagerDataSource(url,
                System.getenv("BK_HR_MARKETING_DB_USER"),System.getenv("BK_HR_MARKETING_DB_PASSWORD"));
        jdbc=new JdbcTemplate(nativeSource);
        var installer=new JdbcTemplate(new org.springframework.jdbc.datasource.DriverManagerDataSource(url,
                System.getenv("BK_HR_MARKETING_INSTALL_USER"),System.getenv("BK_HR_MARKETING_INSTALL_PASSWORD")));
        assertThat(jdbc.queryForObject("SELECT marker FROM marketing_hr_private_scope_test_marker",String.class))
                .isEqualTo("DISPOSABLE_PRIVATE_HR_V1");
        assertThat(count("marketing_private_image_import")).isZero();
        assertThat(count("marketing_hr_case_version")).isZero();
        com.bkanent.marketing.handoff.MarketingHrDirectSourceEffectFixture.installNative(installer);
        // 实际 HTTP、签名 scope、业务事务、二进制 PNG 保持原测试入口；本处只有 Marketing 真域，其它域仍是明确夹具。
        var proxy=new ProxyFactory(new DraftImageLibraryService(jdbc));
        proxy.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(nativeSource),new AnnotationTransactionAttributeSource()));
        library=(DraftImageLibraryService)proxy.getProxy();
        var env=new org.springframework.mock.env.MockEnvironment().withProperty("server.address","127.0.0.1")
            .withProperty("handoff.hr-rehearsal.company-id","11");
        library.bindHrPrivateImportOrigin(new MarketingHrPrivateImportOrigin(jdbc,env));
        var ingress=new AuthzIngressFilter("/marketing",SERVICE,AuthzContract.MAX_BODY_BYTES,
            Map.of(KEY,ServiceIdentityCrypto.encodePublicKey(authority.getPublic())));
        mvc=MockMvcBuilders.standaloneSetup(new DraftImageLibraryController(library))
            .setControllerAdvice(new com.bkanent.common.authz.AuthzRestExceptionHandler()).addFilters(ingress).build();
        var author=Map.of("COMPANY",11L,"ORG_STORE",111L,"STORE",311L,"BROKER",71L);
        var successor=Map.of("COMPANY",11L,"ORG_STORE",111L,"STORE",311L,"BROKER",81L);
        var unrelated=Map.of("COMPANY",11L,"ORG_STORE",222L,"STORE",322L,"BROKER",91L);
        byte[] png=png(0x5755ab);
        var seed=call("POST",BASE+"/imports?requestId=hr-only-one",OWNER,author,List.of(WRITE),MediaType.IMAGE_PNG,png)
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        var image=json.treeToValue(json.readTree(seed).at("/data/image"),ImageRef.class);
        var origin=jdbc.queryForMap("SELECT company_id,original_store_id,original_author_id,sanitized_digest FROM marketing_hr_private_import_origin WHERE image_uuid=?",
            image.imageUuid().toString());
        byte[] sealed=jdbc.queryForObject("SELECT png_bytes FROM marketing_private_image_import WHERE image_uuid=?",byte[].class,image.imageUuid().toString());
        String path=BASE+"/imports/"+image.imageUuid();
        var handoff=new com.bkanent.marketing.handoff.MarketingHrDirectSourceEffectFixture(jdbc,image.imageUuid(),OWNER,MEMBER,81,true,true);
        handoff.requireActualNativeTriggerIntegrity(installer,jdbc);
        var backend=new TransactionTemplate(new DataSourceTransactionManager(nativeSource));
        backend.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
        library.bindCaseImportManager(new MarketingHrPrivateImportManager(jdbc,(r,v,t,e)->backend.executeWithoutResult(s->{
            if(!handoff.persistedVisible(r,v,t,e))throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.CONTEXT_CONFLICT);
        }),true));
        // 旧/非采集范围确实存在时不签发；不借演员无权限和联系人归属来冒充空。
        var block=UUID.randomUUID().toString();
        jdbc.update("INSERT INTO marketing_workflow_draft(content_id,owner_user_id,current_revision) VALUES (?,?,1)",block,OWNER);
        handoff.requireUnknownCurrentNativeCut();
        installer.update("DELETE FROM marketing_workflow_draft WHERE content_id=?",block);
        handoff.prepare();
        assertThat(count("marketing_hr_private_scope_fence")).isGreaterThanOrEqualTo(1);
        assertThat(count("marketing_hr_private_import_manager")).isZero();
        get(path,OWNER,author).andExpect(status().isOk());
        get(path,MEMBER,successor).andExpect(status().isNotFound());
        call("POST",BASE+"/imports?requestId=hr-only-second-denied",OWNER,author,List.of(WRITE),MediaType.IMAGE_PNG,png)
            .andExpect(status().isServiceUnavailable());
        call("POST",BASE+"/imports?requestId=hr-only-unrelated-allowed",9,unrelated,List.of(WRITE),MediaType.IMAGE_PNG,png)
            .andExpect(status().isOk());
        var receipt=handoff.apply();
        assertThat(handoff.replay()).isEqualTo(receipt);
        get(path,MEMBER,successor).andExpect(status().isConflict());
        handoff.markAllFixtureEffects(receipt);
        get(path,OWNER,author).andExpect(status().isForbidden());
        get(path,MEMBER,successor).andExpect(status().isOk()).andExpect(jsonPath("$.data.publishable").value(false));
        get(exact(path,image),MEMBER,successor).andExpect(content().bytes(sealed)).andExpect(header().string("Cache-Control","no-store"));
        get(path,MEMBER,unrelated).andExpect(status().isNotFound());
        get(BASE+"/"+image.imageUuid(),MEMBER,successor).andExpect(status().isNotFound());
        String restart=System.getenv("BK_HR_MARKETING_RESTART");
        assertThat(restart).isNotBlank(); assertThat(Path.of(restart).isAbsolute()).isTrue();
        var cold=new ProcessBuilder(restart).redirectErrorStream(true).start();
        assertThat(cold.waitFor(35,TimeUnit.SECONDS)).isTrue(); assertThat(cold.exitValue()).isZero();
        get(path,OWNER,author).andExpect(status().isForbidden());
        get(exact(path,image),MEMBER,successor).andExpect(status().isOk()).andExpect(content().bytes(sealed));
        assertThat(jdbc.queryForMap("SELECT company_id,original_store_id,original_author_id,sanitized_digest FROM marketing_hr_private_import_origin WHERE image_uuid=?",
             image.imageUuid().toString())).isEqualTo(origin);
        assertThat(count("marketing_hr_private_import_manager")).isOne();
        assertThat(count("marketing_draft_image_publication")).isZero();
        assertThat(count("marketing_draft_image_share")).isZero();
        System.out.println("HR_MARKETING_NATIVE_PRIVATE_ONLY_EXACT_SCOPE_FENCE_ACTUAL_IMPORT_COLD_COMPONENT_OK");
    }

    @Test
    void privateImportReplaysAndCapacityAreAtomicAcrossConcurrentSignedRequests() throws Exception {
        var pool = Executors.newFixedThreadPool(4);
        try {
            var duplicate = List.of(pool.submit(() -> importImage("one-receipt", MEMBER, generatedPng)
                            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()),
                    pool.submit(() -> importImage("one-receipt", MEMBER, generatedPng)
                            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()));
            assertThat(duplicate.get(0).get(10, TimeUnit.SECONDS)).isEqualTo(duplicate.get(1).get(10, TimeUnit.SECONDS));
            for (int slot = 2; slot < 32; slot++) {
                jdbc.update("""
                        INSERT INTO marketing_private_image_import
                            (image_uuid,owner_user_id,owner_slot,request_id,request_hash,content_hash,png_bytes)
                        VALUES (?,?,?,?,?,?,?)
                        """, UUID.randomUUID().toString(), MEMBER, slot, "fixture-" + slot, first.contentHash(),
                        first.contentHash(), generatedPng);
            }
            var competing = List.of(pool.submit(() -> importImage("quota-a", MEMBER, generatedPng)
                            .andReturn().getResponse().getStatus()),
                    pool.submit(() -> importImage("quota-b", MEMBER, generatedPng)
                            .andReturn().getResponse().getStatus()));
            assertThat(List.of(competing.get(0).get(10, TimeUnit.SECONDS), competing.get(1).get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 409);
            importImage("one-receipt", MEMBER, generatedPng).andExpect(status().isOk());
            assertThat(count("marketing_private_image_import")).isEqualTo(32);
        } finally {
            pool.shutdownNow();
        }
    }

    private ResultActions importImage(String requestId, long actor, byte[] png) throws Exception {
        return call("POST", BASE + "/imports?requestId=" + requestId, actor, STORE, List.of(WRITE), MediaType.IMAGE_PNG, png);
    }

    @Test
    void sameBytesWithoutExactNativeGenerationDoNotCreateDerivativeAuthority() throws Exception {
        String applications = "/marketing/draft-images/derivative-applications/requests/";
        String originalPath = BASE + "/" + first.imageUuid();
        publish(originalPath, first, OWNER).andExpect(status().isOk());
        scope(originalPath, "STORE", OWNER, STORE).andExpect(status().isOk());

        // 合成非原生 v1 的出版指针：内容摘要和管理人都相同，仍不能凭它补猜源作品。
        var copy = seed(new ImageRef(UUID.randomUUID(), 2, first.contentHash()), OWNER);
        jdbc.update("""
                INSERT INTO marketing_draft_image_publication(image_uuid,image_revision,image_hash,owner_user_id)
                VALUES (?,?,?,?)
                """, copy.imageUuid().toString(), copy.version(), copy.contentHash(), OWNER);
        jdbc.update("INSERT INTO marketing_draft_image_share(image_uuid,share_scope,scope_id) VALUES (?,'STORE',?)",
                copy.imageUuid().toString(), STORE.get("ORG_STORE"));
        get(BASE + "/" + copy.imageUuid(), MEMBER, STORE).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.contentHash").value(first.contentHash()));
        var request = json.createObjectNode().put("requestedUse", "站内合成培训样本");
        var supplied = request.deepCopy().put("sourceImageUuid", copy.imageUuid().toString());
        derivativePut(applications + "same-bytes", MEMBER, STORE, supplied).andExpect(status().isForbidden());
        derivativePut(applications + "assert-original", MEMBER, STORE,
                supplied.deepCopy().put("originalImageUuid", first.imageUuid().toString())
                        .put("contentHash", first.contentHash())).andExpect(status().isBadRequest());
        assertThat(count("marketing_derivative_application")).isZero();
        assertThat(count("marketing_derivative_decision")).isZero();
        assertThat(count("marketing_derivative_root_grant")).isZero();
        assertThat(count("marketing_root_derivative_draft")).isZero();

        // 用原 UUID 的真实平台来源走同一接口，有申请才留台账，申请本身不等于许可。
        derivativePut(applications + "native-source", MEMBER, STORE,
                request.put("sourceImageUuid", first.imageUuid().toString())).andExpect(status().isOk());
        assertThat(count("marketing_derivative_application")).isOne();
        assertThat(count("marketing_derivative_root_grant")).isZero();
    }

    @Test
    void derivativeStudioUsesSignedReadWithoutSendingPrivateReviewData() throws Exception {
        String applications="/marketing/draft-images/derivative-applications";
        String pending=applications+"/sources/"+first.imageUuid()+"/pending";
        String libraryPath=BASE+"/"+first.imageUuid();
        publish(libraryPath,first,OWNER).andExpect(status().isOk());
        scope(libraryPath,"STORE",OWNER,STORE).andExpect(status().isOk());
        call("GET",pending,OWNER,STORE,List.of(WRITE),MediaType.APPLICATION_JSON,EMPTY,MediaType.TEXT_EVENT_STREAM,null)
                .andExpect(status().isNotFound());
        org.springframework.test.util.ReflectionTestUtils.setField(derivativeApplications,"studioWatch",true);
        String empty=studioDerivativeCursor(pending,OWNER,null);
        var input=json.createObjectNode().put("sourceImageUuid",first.imageUuid().toString()).put("requestedUse","原培训用途")
                .put("expectedSourceVersion",first.version()).put("expectedSourceHash",first.contentHash());
        String app=responseText(derivativePut(applications+"/requests/studio-original/exact",MEMBER,STORE,input),"/data/applicationId");
        String own=studioDerivativeCursor(applications+"/"+app,MEMBER,null);
        String reviewed=studioDerivativeCursor(pending,OWNER,empty);
        assertThat(reviewed).isNotEqualTo(empty).isNotEqualTo(own);
        call("GET",pending,OWNER,STORE,List.of(WRITE),MediaType.APPLICATION_JSON,EMPTY,MediaType.TEXT_EVENT_STREAM,reviewed)
                .andExpect(status().isNoContent()).andExpect(content().string(""));
        call("GET",pending,MEMBER,STORE,List.of(WRITE),MediaType.APPLICATION_JSON,EMPTY,MediaType.TEXT_EVENT_STREAM,reviewed)
                .andExpect(status().isForbidden());
        call("GET",applications+"/"+app,9L,STORE,List.of(WRITE),MediaType.APPLICATION_JSON,EMPTY,MediaType.TEXT_EVENT_STREAM,own)
                .andExpect(status().isForbidden());
        call("GET",applications+"/"+app,MEMBER,STORE,List.of(),MediaType.APPLICATION_JSON,EMPTY,MediaType.TEXT_EVENT_STREAM,own)
                .andExpect(status().isForbidden());
        var rejection=json.createObjectNode().put("decision","REJECT").put("reason","仅申请人见原理由");
        String decided=responseText(derivativePut(applications+"/"+app+"/decision",OWNER,STORE,rejection),"/data/decision/decisionId");
        assertThat(studioDerivativeCursor(applications+"/"+app,MEMBER,own)).isNotEqualTo(own);
        get(applications+"/"+app,OWNER,STORE).andExpect(jsonPath("$.data.outcome.decision.answer.reason").doesNotExist());
        get(applications+"/"+app,MEMBER,STORE).andExpect(jsonPath("$.data.outcome.decision.answer.reason").value("仅申请人见原理由"))
                .andExpect(jsonPath("$.data.sourcePublicationRef").doesNotExist());
        String newer=responseText(derivativePut(applications+"/requests/studio-linked/exact",MEMBER,STORE,
                input.deepCopy().put("requestedUse","修改后的培训用途").put("previousDecisionId",decided)),"/data/applicationId");
        assertThat(newer).isNotEqualTo(app);
        derivativePut(applications+"/"+app+"/decision",OWNER,STORE,rejection).andExpect(status().isOk());
        get(pending,OWNER,STORE).andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].applicationId").value(newer))
                .andExpect(jsonPath("$.data[0].previousDecisionId").value(decided));
        assertThat(count("marketing_derivative_decision")).isOne();
        assertThat(count("marketing_root_derivative_draft")).isZero();
    }

    private String studioDerivativeCursor(String path,long actor,String after) throws Exception {
        String body=call("GET",path,actor,STORE,List.of(WRITE),MediaType.APPLICATION_JSON,EMPTY,MediaType.TEXT_EVENT_STREAM,after)
                .andExpect(status().isOk()).andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                .andExpect(header().string("Cache-Control","no-store")).andReturn().getResponse().getContentAsString();
        var shape=java.util.regex.Pattern.compile(
                "event: supervisor\\.derivative\\.refresh_required\\nid: ([a-f0-9]{64})\\ndata: \\{\"version\":1}\\n\\n").matcher(body);
        assertThat(shape.matches()).isTrue();
        return shape.group(1);
    }

    @Test
    void mineUsesOriginalSignedScopeBeforePagingAndNeverEnumeratesLegacyRows() throws Exception {
        String base = "/marketing/draft-images/derivative-applications";
        String path = BASE + "/" + first.imageUuid();
        publish(path, first, OWNER).andExpect(status().isOk());
        scope(path, "COMPANY", OWNER, STORE).andExpect(status().isOk());
        var legacy = json.createObjectNode().put("sourceImageUuid", first.imageUuid().toString())
                .put("requestedUse", "旧申请仍可凭原编号读取");
        String original = responseText(derivativePut(base + "/requests/legacy-mine", MEMBER, STORE, legacy), "/data/applicationId");
        var exact = legacy.deepCopy().put("expectedSourceVersion", 1).put("expectedSourceHash", first.contentHash());
        derivativePut(base + "/requests/legacy-mine/exact", MEMBER, STORE, exact).andExpect(status().isOk());
        assertThat(count("marketing_derivative_application_origin")).isZero();
        get(base + "/" + original, MEMBER, STORE).andExpect(status().isOk());
        get(base + "/mine", MEMBER, STORE).andExpect(jsonPath("$.data.items.length()").value(0));
        String one = responseText(derivativePut(base + "/requests/mine-a/exact", MEMBER, STORE, exact), "/data/applicationId");
        derivativePut(base + "/requests/mine-a/exact", MEMBER, STORE, exact).andExpect(status().isOk());
        derivativePut(base + "/requests/mine-a/exact", MEMBER, OTHER_STORE, exact).andExpect(status().isForbidden());
        String two = responseText(derivativePut(base + "/requests/mine-b/exact", MEMBER, STORE, exact), "/data/applicationId");
        derivativePut(base + "/requests/mine-other/exact", 9L, STORE, exact).andExpect(status().isOk());
        derivativePut(base + "/requests/mine-moved/exact", MEMBER, OTHER_STORE, exact).andExpect(status().isOk());
        derivativePut(base + "/" + one + "/decision", OWNER, STORE,
                json.createObjectNode().put("decision", "REJECT").put("reason", "仅本人详情才可读")).andExpect(status().isOk());
        assertThat(count("marketing_derivative_application_origin")).isEqualTo(4);
        var expected = java.util.stream.Stream.of(one, two).sorted().toList();
        get(base + "/mine?limit=1", MEMBER, STORE).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].applicationId").value(expected.get(0)))
                .andExpect(jsonPath("$.data.items[0].sourceRevision").value(1))
                .andExpect(jsonPath("$.data.items[0].sourceHash").value(first.contentHash()))
                .andExpect(jsonPath("$.data.items[0].status").value(expected.get(0).equals(one) ? "REJECTED" : "PENDING"))
                .andExpect(jsonPath("$.data.items[0].requestedUse").doesNotExist())
                .andExpect(jsonPath("$.data.items[0].reason").doesNotExist())
                .andExpect(jsonPath("$.data.items[0].decidedByUserId").doesNotExist())
                .andExpect(jsonPath("$.data.nextCursor").value(expected.get(0)));
        get(base + "/mine?limit=1&after=" + expected.get(0), MEMBER, STORE).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].applicationId").value(expected.get(1)))
                .andExpect(jsonPath("$.data.nextCursor").doesNotExist());
        get(base + "/mine", MEMBER, OTHER_STORE).andExpect(jsonPath("$.data.items.length()").value(1));
        get(base + "/" + one, MEMBER, OTHER_STORE).andExpect(status().isForbidden());
        get(base + "/mine", 9L, STORE).andExpect(jsonPath("$.data.items.length()").value(1));
        get(base + "/mine", OWNER, STORE).andExpect(jsonPath("$.data.items.length()").value(0));
        get(base + "/mine", MEMBER, Map.of("COMPANY", 12L, "ORG_STORE", 111L))
                .andExpect(jsonPath("$.data.items.length()").value(0));
        get(base + "/mine", MEMBER, Map.of()).andExpect(status().isForbidden());
        call("GET", base + "/mine", MEMBER, STORE, List.of(), MediaType.APPLICATION_JSON, EMPTY)
                .andExpect(status().isForbidden());
        get(base + "/mine?after=unknown", MEMBER, STORE).andExpect(status().isBadRequest());
        get(base + "/mine?limit=51", MEMBER, STORE).andExpect(status().isBadRequest());
        get(base + "/" + one, MEMBER, STORE)
                .andExpect(jsonPath("$.data.outcome.decision.answer.reason").value("仅本人详情才可读"));
        assertThat(count("marketing_derivative_application_origin")).isEqualTo(4);
    }

    @Test
    void exactDerivativeRequestRejectsStaleSourceWithoutChangingOriginalReceipt() throws Exception {
        String base = "/marketing/draft-images/derivative-applications/requests/";
        String imagePath = BASE + "/" + first.imageUuid();
        publish(imagePath, first, OWNER).andExpect(status().isOk());
        scope(imagePath, "STORE", OWNER, STORE).andExpect(status().isOk());
        var body = json.createObjectNode().put("sourceImageUuid", first.imageUuid().toString())
                .put("requestedUse", "内部示例").put("expectedSourceVersion", 1)
                .put("expectedSourceHash", first.contentHash());
        var half = body.deepCopy();
        half.remove("expectedSourceHash");
        derivativePut(base + "half/exact", MEMBER, STORE, half).andExpect(status().isBadRequest());
        derivativePut(base + "legacy", MEMBER, STORE, body).andExpect(status().isBadRequest());
        var original = derivativePut(base + "original/exact", MEMBER, STORE, body)
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.sourceRevision").value(1))
                .andReturn().getResponse().getContentAsString();
        byte[] edited = png(0x1a3232);
        save(imagePath, first, edited, OWNER).andExpect(status().isOk());
        publish(imagePath, new ImageRef(first.imageUuid(), 2, hash(edited)), OWNER).andExpect(status().isOk());
        derivativePut(base + "stale/exact", MEMBER, STORE, body).andExpect(status().isConflict());
        var current = body.deepCopy().put("expectedSourceVersion", 2).put("expectedSourceHash", hash(edited));
        derivativePut(base + "wrong-digest/exact", MEMBER, STORE,
                current.deepCopy().put("expectedSourceHash", first.contentHash())).andExpect(status().isConflict());
        derivativePut(base + "original/exact", MEMBER, STORE, current).andExpect(status().isConflict());
        var replay = derivativePut(base + "original/exact", MEMBER, STORE, body)
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(json.readTree(replay).path("data")).isEqualTo(json.readTree(original).path("data"));
        assertThat(count("marketing_derivative_application")).isOne();
        scope(imagePath, "OWNER", OWNER, STORE).andExpect(status().isOk());
        derivativePut(base + "revoked/exact", MEMBER, STORE, current).andExpect(status().isForbidden());
        assertThat(count("marketing_derivative_application")).isOne();
        assertThat(count("marketing_derivative_decision")).isZero();
        assertThat(count("marketing_derivative_root_grant")).isZero();
    }

    @Test
    void derivativeDecisionCannotUseAReplacedSourceOrAChangedManager() throws Exception {
        String base = "/marketing/draft-images/derivative-applications";
        String imagePath = BASE + "/" + first.imageUuid();
        publish(imagePath, first, OWNER).andExpect(status().isOk());
        scope(imagePath, "STORE", OWNER, STORE).andExpect(status().isOk());
        var application = json.createObjectNode().put("sourceImageUuid", first.imageUuid().toString()).put("requestedUse", "内部培训");
        String before = derivativePut(base + "/requests/before", MEMBER, STORE, application).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String id = json.readTree(before).at("/data/applicationId").textValue();
        byte[] edited = png(0x1a3232);
        save(imagePath, first, edited, OWNER).andExpect(status().isOk());
        publish(imagePath, new ImageRef(first.imageUuid(), 2, hash(edited)), OWNER).andExpect(status().isOk());
        var approve = json.createObjectNode().put("decision", "APPROVE");
        derivativePut(base + "/" + id + "/decision", OWNER, STORE, approve).andExpect(status().isConflict());

        String next = derivativePut(base + "/requests/after", MEMBER, STORE, application).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String nextId = json.readTree(next).at("/data/applicationId").textValue();
        jdbc.update("UPDATE marketing_draft_image_publication SET owner_user_id=9 WHERE image_uuid=?", first.imageUuid().toString());
        derivativePut(base + "/" + nextId + "/decision", OWNER, STORE, approve).andExpect(status().isForbidden());
        derivativePut(base + "/" + nextId + "/decision", 9L, STORE, approve).andExpect(status().isForbidden());
        assertThat(count("marketing_derivative_decision")).isZero();
    }

    @Test
    void oneLiveGrantCreatesTwoPrivateDraftsFromActualRootVersionsWithoutLeakingOrPublishing() throws Exception {
        String base = "/marketing/draft-images/derivative-applications";
        String drafts = "/marketing/draft-images/derivative-drafts";
        String imagePath = BASE + "/" + first.imageUuid();
        String use = "本店培训";
        publish(imagePath, first, OWNER).andExpect(status().isOk());
        scope(imagePath, "STORE", OWNER, STORE).andExpect(status().isOk());
        var application = json.createObjectNode().put("sourceImageUuid", first.imageUuid().toString()).put("requestedUse", use);
        var submitted = derivativePut(base + "/requests/source", MEMBER, STORE, application).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String applicationId = json.readTree(submitted).at("/data/applicationId").textValue();
        var approve = json.createObjectNode().put("decision", "APPROVE");
        derivativePut(base + "/" + applicationId + "/decision", OWNER, STORE,
                approve.deepCopy().putNull("expiresAt")).andExpect(status().isBadRequest());
        derivativePut(base + "/" + applicationId + "/decision", OWNER, STORE,
                approve.deepCopy().put("expiresAt", "2090-01-02T00:00:00Z")).andExpect(status().isBadRequest());
        assertThat(count("marketing_derivative_decision")).isZero();
        assertThat(count("marketing_derivative_root_grant")).isZero();
        var reply = derivativePut(base + "/" + applicationId + "/decision", OWNER, STORE,
                approve).andExpect(status().isOk()).andExpect(jsonPath("$.data.grant.expiresAt").doesNotExist())
                .andReturn().getResponse().getContentAsString();
        String grant = json.readTree(reply).at("/data/grant/grantId").textValue();

        byte[] one = png(0x112233);
        var v1 = derivativeCreate(drafts, "one", MEMBER, first, grant, use, one).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sourceImage.version").value(1))
                .andExpect(jsonPath("$.data.creatorUserId").value(Long.toString(MEMBER)))
                .andExpect(jsonPath("$.data.directGrant.grantId").value(grant)).andReturn().getResponse().getContentAsString();
        String id1 = json.readTree(v1).at("/data/image/imageUuid").textValue();
        assertThat(id1).isNotEqualTo(first.imageUuid().toString());
        derivativeCreate(drafts, "one", MEMBER, first, grant, use, one).andExpect(status().isOk()).andExpect(content().json(v1));
        derivativeCreate(drafts, "one", MEMBER, first, grant, use, png(0x223344)).andExpect(status().isConflict());
        derivativeCreate(drafts, "other-user", 9L, first, grant, use, one).andExpect(status().isForbidden());
        derivativeCreate(drafts, "wrong-purpose", MEMBER, first, grant, "公开广告", one).andExpect(status().isForbidden());
        var anotherSource = seed(new ImageRef(UUID.randomUUID(), 1, hash(generatedPng)), OWNER);
        publish(BASE + "/" + anotherSource.imageUuid(), anotherSource, OWNER).andExpect(status().isOk());
        derivativeCreate(drafts, "wrong-source", MEMBER, anotherSource, grant, use, one).andExpect(status().isForbidden());

        byte[] edited = png(0xccbbbb);
        var second = new ImageRef(first.imageUuid(), 2, hash(edited));
        save(imagePath, first, edited, OWNER).andExpect(status().isOk());
        publish(imagePath, second, OWNER).andExpect(status().isOk());
        derivativeCreate(drafts, "stale", MEMBER, first, grant, use, one).andExpect(status().isConflict());
        // 用已持久化的旧时间模拟多年后读取同一许可，授权仍以是否撤回为准。
        var old = java.sql.Timestamp.from(Instant.parse("2001-01-02T00:00:00Z"));
        jdbc.update("UPDATE marketing_derivative_application SET requested_at=? WHERE application_id=?", old, applicationId);
        jdbc.update("UPDATE marketing_derivative_decision SET decided_at=? WHERE application_id=?", old, applicationId);
        get(base + "/" + applicationId, MEMBER, STORE).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.effective").value(true))
                .andExpect(jsonPath("$.data.outcome.grant.grantId").value(grant));
        byte[] two = png(0x89abcd);
        var v2 = derivativeCreate(drafts, "two", MEMBER, second, grant, use, two).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sourceImage.version").value(2)).andReturn().getResponse().getContentAsString();
        String id2 = json.readTree(v2).at("/data/image/imageUuid").textValue();
        assertThat(id2).isNotIn(id1, first.imageUuid().toString());
        assertThat(count("marketing_derivative_application")).isOne();
        assertThat(count("marketing_derivative_root_grant")).isOne();

        var marketingDrafts = new MarketingDraftJdbcStore(jdbc, json);
        String marketingDraft = "mwd-" + UUID.randomUUID();
        String draftHash = "a".repeat(64);
        marketingDrafts.newDraft(marketingDraft, MEMBER);
        marketingDrafts.revision(marketingDraft, 1, draftHash, json.createObjectNode(), json.createObjectNode(), Instant.now());
        // 衍生许可只供创作，未发布私稿不得借共用的选图接口进入营销稿。
        select(MEMBER, STORE, marketingDraft, draftHash, new ImageRef(UUID.fromString(id2), 1, hash(two)))
                .andExpect(status().isForbidden());
        assertThat(count("marketing_draft_image_selection")).isZero();

        get(drafts + "/" + id1, MEMBER, STORE).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sourceImage.version").value(1)).andExpect(header().string("Cache-Control", "no-store"));
        get(drafts + "/" + id1, OWNER, STORE).andExpect(status().isNotFound());
        get(drafts + "/" + id2, 9L, STORE).andExpect(status().isNotFound());
        call("GET", drafts + "/" + id2 + "/image", OWNER, STORE, List.of(WRITE), MediaType.IMAGE_PNG, EMPTY)
                .andExpect(status().isNotFound());
        call("GET", drafts + "/" + id2 + "/image", MEMBER, STORE, List.of(WRITE), MediaType.IMAGE_PNG, EMPTY)
                .andExpect(status().isOk()).andExpect(content().bytes(two));
        get(BASE + "/" + id2, MEMBER, STORE).andExpect(status().isNotFound());
        assertThat(count("marketing_draft_image_publication")).isEqualTo(2);

        String publications = "/marketing/draft-images/derivative-publications";
        String shelf = publications + "/sources/" + first.imageUuid();
        get(shelf, OWNER, STORE).andExpect(status().isOk()).andExpect(jsonPath("$.data").isEmpty());
        get(shelf, 9L, STORE).andExpect(status().isForbidden());
        var confirm = json.createObjectNode().put("version", 1).put("contentHash", hash(one)).put("title", "培训海报一");
        derivativePut(publications + "/" + id1, OWNER, STORE, confirm).andExpect(status().isForbidden());
        derivativePut(publications + "/" + id1, MEMBER, STORE, confirm.deepCopy().put("contentHash", hash(two)))
                .andExpect(status().isConflict());
        // 根图已经升为 v2，首次成品仍核对实际采用的历史 v1。
        String publication = derivativePut(publications + "/" + id1, MEMBER, STORE, confirm).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sourceImage.version").value(1)).andExpect(jsonPath("$.data.status").value("PUBLISHED"))
                .andReturn().getResponse().getContentAsString();
        derivativePut(publications + "/" + id1, MEMBER, STORE, confirm).andExpect(status().isOk()).andExpect(content().json(publication));
        derivativePut(publications + "/" + id1, MEMBER, STORE, confirm.deepCopy().put("title", "另一个名称"))
                .andExpect(status().isConflict());
        String preview = json.readTree(publication).at("/data/publishedPreviewRef").textValue();
        get(shelf, OWNER, STORE).andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].image.imageUuid").value(id1))
                .andExpect(jsonPath("$.data[0].creatorUserId").value(Long.toString(MEMBER)))
                .andExpect(jsonPath("$.data[0].directGrant").doesNotExist()).andExpect(jsonPath("$.data[0].requestedUse").doesNotExist());
        get(shelf + "?after=" + id1 + "&limit=1", OWNER, STORE).andExpect(status().isOk()).andExpect(jsonPath("$.data").isEmpty());
        call("GET", shelf + "/previews/" + preview, OWNER, STORE, List.of(WRITE), MediaType.IMAGE_PNG, EMPTY)
                .andExpect(status().isOk()).andExpect(content().bytes(one));
        call("GET", shelf + "/previews/" + preview, 9L, STORE, List.of(WRITE), MediaType.IMAGE_PNG, EMPTY)
                .andExpect(status().isForbidden());
        call("GET", publications + "/sources/" + anotherSource.imageUuid() + "/previews/" + preview, OWNER, STORE,
                List.of(WRITE), MediaType.IMAGE_PNG, EMPTY).andExpect(status().isNotFound());
        get(drafts + "/" + id1, OWNER, STORE).andExpect(status().isNotFound());
        get(BASE + "/" + id1, MEMBER, STORE).andExpect(status().isNotFound());
        // 本人仍可选有权读取的原图；衍生站内成品及源作者只读货架不是同一营销授权。
        select(MEMBER, STORE, marketingDraft, draftHash, second).andExpect(status().isOk());
        select(MEMBER, STORE, marketingDraft, draftHash, new ImageRef(UUID.fromString(id1), 1, hash(one)))
                .andExpect(status().isForbidden());
        assertThat(jdbc.queryForList("SELECT image_uuid FROM marketing_draft_image_selection", String.class))
                .containsExactly(first.imageUuid().toString());

        byte[] privateEdit = png(0x6e3853);
        String editBase = drafts + "/" + id1 + "/edit-requests/";
        String editQuery = "?expectedVersion=1&expectedHash=" + hash(one);
        String editPath = editBase + "first-edit" + editQuery;
        call("PUT", editPath, OWNER, STORE, List.of(WRITE), MediaType.IMAGE_PNG, privateEdit).andExpect(status().isForbidden());
        String editedReceipt = call("PUT", editPath, MEMBER, STORE, List.of(WRITE), MediaType.IMAGE_PNG, privateEdit)
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.imageUuid").value(id1))
                .andExpect(jsonPath("$.data.version").value(2)).andReturn().getResponse().getContentAsString();
        call("PUT", editPath, MEMBER, STORE, List.of(WRITE), MediaType.IMAGE_PNG, privateEdit)
                .andExpect(status().isOk()).andExpect(content().json(editedReceipt));
        call("PUT", editPath, MEMBER, STORE, List.of(WRITE), MediaType.IMAGE_PNG, png(0x1fafff)).andExpect(status().isConflict());
        call("PUT", editBase + "stale" + editQuery, MEMBER, STORE, List.of(WRITE), MediaType.IMAGE_PNG, privateEdit)
                .andExpect(status().isConflict());
        get(drafts + "/" + id1 + "/edit-head", MEMBER, STORE).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.version").value(2));
        get(drafts + "/" + id1 + "/edit-head", OWNER, STORE).andExpect(status().isNotFound());
        String edition = drafts + "/" + id1 + "/editions/2/" + hash(privateEdit);
        call("GET", edition, MEMBER, STORE, List.of(WRITE), MediaType.IMAGE_PNG, EMPTY)
                .andExpect(status().isOk()).andExpect(content().bytes(privateEdit));
        call("GET", edition, OWNER, STORE, List.of(WRITE), MediaType.IMAGE_PNG, EMPTY).andExpect(status().isNotFound());
        get(shelf, OWNER, STORE).andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].image.version").value(1))
                .andExpect(jsonPath("$.data[0].image.contentHash").value(hash(one)));
        call("GET", shelf + "/previews/" + preview, OWNER, STORE, List.of(WRITE), MediaType.IMAGE_PNG, EMPTY)
                .andExpect(status().isOk()).andExpect(content().bytes(one));

        String inventory = drafts + "/published-inventory";
        String ownedPage = get(inventory + "?limit=1", MEMBER, STORE).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].publication.imageUuid").value(id1))
                .andExpect(jsonPath("$.data.items[0].publication.version").value(1))
                .andExpect(jsonPath("$.data.items[0].publication.contentHash").value(hash(one)))
                .andExpect(jsonPath("$.data.items[0].authoringHead.imageUuid").value(id1))
                .andExpect(jsonPath("$.data.items[0].authoringHead.version").value(2))
                .andExpect(jsonPath("$.data.items[0].authoringHead.contentHash").value(hash(privateEdit)))
                .andExpect(jsonPath("$.data.items[0].creatorUserId").value(Long.toString(MEMBER)))
                .andReturn().getResponse().getContentAsString();
        get(inventory + "?after=" + id1, MEMBER, STORE).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items").isEmpty());
        get(inventory, OWNER, STORE).andExpect(status().isOk()).andExpect(jsonPath("$.data.items").isEmpty());
        get(inventory, 9L, STORE).andExpect(status().isOk()).andExpect(jsonPath("$.data.items").isEmpty());
        call("GET", inventory, MEMBER, STORE, List.of(), MediaType.APPLICATION_JSON, EMPTY).andExpect(status().isForbidden());
        call("PUT", base + "/grants/" + grant + "/revocation", OWNER, STORE, List.of(WRITE), MediaType.APPLICATION_JSON, EMPTY)
                .andExpect(status().isOk());
        get(inventory, MEMBER, STORE).andExpect(status().isOk()).andExpect(content().json(ownedPage));
        derivativeCreate(drafts, "after-revoke", MEMBER, second, grant, use, two).andExpect(status().isForbidden());
        derivativePut(publications + "/" + id2, MEMBER, STORE,
                json.createObjectNode().put("version", 1).put("contentHash", hash(two)).put("title", "培训海报二"))
                .andExpect(status().isForbidden());
        get(drafts + "/" + id2, MEMBER, STORE).andExpect(status().isOk());
        call("PUT", editBase + "after-revoke?expectedVersion=2&expectedHash=" + hash(privateEdit),
                MEMBER, STORE, List.of(WRITE), MediaType.IMAGE_PNG, png(0xa04030)).andExpect(status().isForbidden());
        call("GET", edition, MEMBER, STORE, List.of(WRITE), MediaType.IMAGE_PNG, EMPTY)
                .andExpect(status().isOk()).andExpect(content().bytes(privateEdit));
        get(shelf, OWNER, STORE).andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(1));
        assertThat(count("marketing_root_derivative_edit")).isEqualTo(1);
        assertThat(count("marketing_root_derivative_draft")).isEqualTo(2);
        assertThat(count("marketing_root_derivative_publication")).isOne();
        assertThat(count("marketing_draft_image_publication")).isEqualTo(2);
    }

    @Test
    void withdrawingOneRootBranchDoesNotTurnCreationRightsIntoMarketingSelection() throws Exception {
        String applications = "/marketing/draft-images/derivative-applications";
        String drafts = "/marketing/draft-images/derivative-drafts";
        String publications = "/marketing/draft-images/derivative-publications";
        String use = "本店培训";
        long creator = 9L;
        String root = BASE + "/" + first.imageUuid();
        publish(root, first, OWNER).andExpect(status().isOk());
        scope(root, "STORE", OWNER, STORE).andExpect(status().isOk());
        var input = json.createObjectNode().put("sourceImageUuid", first.imageUuid().toString()).put("requestedUse", use);
        var approve = json.createObjectNode().put("decision", "APPROVE");
        String g1 = directGrant(applications, "marketing-boundary-g1", MEMBER, input, approve);
        String g2 = directGrant(applications, "marketing-boundary-g2", creator, input, approve);

        byte[] parentBytes = png(0x123654);
        String parentId = responseText(derivativeCreate(drafts, "marketing-boundary-parent", MEMBER, first, g1, use, parentBytes),
                "/data/image/imageUuid");
        var parent = new ImageRef(UUID.fromString(parentId), 1, hash(parentBytes));
        String publication = publishDerivative(publications, MEMBER, parent, "隔离父成品");
        var childInput = json.createObjectNode().put("sourceImageUuid", parentId)
                .put("sourcePublicationRef", publication).put("requestedUse", use);
        String childApp = responseText(derivativePut(applications + "/requests/marketing-boundary-child", creator, STORE, childInput),
                "/data/applicationId");
        String childGrant = responseText(derivativePut(applications + "/" + childApp + "/decision", MEMBER, STORE, approve),
                "/data/grant/grantId");
        var childBytes = png(0x89abc1);
        var siblingBytes = png(0x89abf1);
        String childId = responseText(derivativeCreate(drafts, "marketing-boundary-child", creator, parent, childGrant, use, childBytes),
                "/data/image/imageUuid");
        String siblingId = responseText(derivativeCreate(drafts, "marketing-boundary-sibling", creator, first, g2, use, siblingBytes),
                "/data/image/imageUuid");
        var child = new ImageRef(UUID.fromString(childId), 1, hash(childBytes));
        var sibling = new ImageRef(UUID.fromString(siblingId), 1, hash(siblingBytes));

        var store = new MarketingDraftJdbcStore(jdbc, json);
        String draft = "mwd-" + UUID.randomUUID(), draftHash = "e".repeat(64);
        store.newDraft(draft, creator);
        store.revision(draft, 1, draftHash, json.createObjectNode(), json.createObjectNode(), Instant.now());
        // 同一个作者、同一有效营销草稿：创作许可有效时也不能替代营销素材来源。
        for (var derived : List.of(child, sibling)) {
            select(creator, STORE, draft, draftHash, derived).andExpect(status().isForbidden());
        }
        select(creator, STORE, draft, draftHash, first).andExpect(status().isOk());

        String revokeUrl = applications + "/grants/" + g1 + "/revocation";
        String revoked = responseText(call("PUT", revokeUrl, OWNER, STORE, List.of(WRITE), MediaType.APPLICATION_JSON, EMPTY),
                "/data/revocationRef");
        assertThat(responseText(call("PUT", revokeUrl, OWNER, STORE, List.of(WRITE), MediaType.APPLICATION_JSON, EMPTY),
                "/data/revocationRef")).isEqualTo(revoked);
        get(drafts + "/" + childId, creator, STORE).andExpect(status().isOk());
        get(drafts + "/" + childId, OWNER, STORE).andExpect(status().isNotFound());
        derivativePut(publications + "/" + childId, creator, STORE, json.createObjectNode()
                .put("version", 1).put("contentHash", child.contentHash()).put("title", "隔离孙稿"))
                .andExpect(status().isForbidden());
        assertThat(publishDerivative(publications, creator, sibling, "隔离独立分支")).isNotBlank();

        // G2 仍可站内发布成品，但不会因此出现在营销选图；原图和原选图快照保持可用。
        for (var derived : List.of(child, sibling)) {
            select(creator, STORE, draft, draftHash, derived).andExpect(status().isForbidden());
        }
        select(creator, STORE, draft, draftHash, first).andExpect(status().isOk());
        assertThat(jdbc.queryForList("SELECT image_uuid FROM marketing_draft_image_selection", String.class))
                .containsExactly(first.imageUuid().toString());
        assertThat(count("marketing_workflow_draft_approval")).isZero();
        assertThat(count("marketing_derivative_root_revocation")).isOne();
    }

    @Test
    void hrDirectSourceDecisionMovesOnlyAfterExactEffectAndPreservesOriginalGrant() throws Exception {
        var folder=Path.of("../scripts/verification/fixtures");
        if(!Files.isDirectory(folder))folder=Path.of("scripts/verification/fixtures");
        for(var file:List.of("marketing-hr-handoff-ingress.sql","marketing-hr-handoff-case-workflow.sql",
                "marketing-hr-media-origin.sql","marketing-hr-direct-source-responsibility.sql")){
            var ddl=Files.readString(folder.resolve(file)).replaceAll("(?i) CHARACTER SET ascii COLLATE ascii_bin","")
                    .replaceAll("(?i) ENGINE=InnoDB(?: DEFAULT CHARSET=utf8mb4(?: COLLATE=utf8mb4_bin)?)?","");
            for(var stmt:ddl.split(";\\s*\\n"))if(!stmt.isBlank())jdbc.execute(stmt);
        }
        var env=new org.springframework.mock.env.MockEnvironment()
                .withProperty("server.address","127.0.0.1").withProperty("dubbo.protocol.host","::1")
                .withProperty("handoff.hr-rehearsal.company-id","11");
        derivativeFixture.bindHrMediaOrigin(new MarketingHrMediaOrigin(jdbc,env));
        var base="/marketing/draft-images/derivative-applications";var drafts="/marketing/draft-images/derivative-drafts";
        var pubs="/marketing/draft-images/derivative-publications";
        long receiver=9,receiverBroker=901, priorApplicant=14, nextApplicant=15;
        var origins=Map.of("COMPANY",11L,"ORG_STORE",111L,"STORE",311L,"BROKER",810L);
        var receives=Map.of("COMPANY",11L,"ORG_STORE",111L,"STORE",311L,"BROKER",receiverBroker);
        var different=Map.of("COMPANY",11L,"ORG_STORE",222L,"STORE",322L,"BROKER",receiverBroker);
        String use="本店内部培训";
        var approve=json.createObjectNode().put("decision","APPROVE");
        publish(BASE+"/"+first.imageUuid(),first,OWNER).andExpect(status().isOk());
        scope(BASE+"/"+first.imageUuid(),"STORE",OWNER,STORE).andExpect(status().isOk());
        var fromA=json.createObjectNode().put("sourceImageUuid",first.imageUuid().toString()).put("requestedUse",use);
        String rootGrant=directGrant(base,"hr-a",MEMBER,fromA,approve);
        byte[] bBytes=png(0x891d27);
        var create=org.springframework.web.util.UriComponentsBuilder.fromPath(drafts+"/requests/hr-b")
                .queryParam("sourceUuid",first.imageUuid()).queryParam("sourceRevision",first.version()).queryParam("sourceHash",first.contentHash())
                .queryParam("grantId",rootGrant).queryParam("requestedUse",use).build().encode().toUriString();
        UUID b=UUID.fromString(responseText(call("PUT",create,MEMBER,origins,List.of(WRITE),MediaType.IMAGE_PNG,bBytes),"/data/image/imageUuid"));
        var bRef=new ImageRef(b,1,hash(bBytes));
        String publication=publishDerivative(pubs,MEMBER,bRef,"原作者已登记的 B");
        String privateImage=responseText(derivativeCreate(drafts,"hr-untouched-private",MEMBER,first,rootGrant,use,png(0x5592a3)),"/data/image/imageUuid");
        assertThat(count("marketing_hr_image_origin")).isOne(); // B 原属来自真实签名准入，而非 SQL 指派。
        var fromB=json.createObjectNode().put("sourceImageUuid",b.toString()).put("sourcePublicationRef",publication).put("requestedUse",use);
        String oldApp=responseText(derivativePut(base+"/requests/hr-b-old-app",priorApplicant,STORE,fromB),"/data/applicationId");
        String oldGrant=responseText(derivativePut(base+"/"+oldApp+"/decision",MEMBER,STORE,approve),"/data/grant/grantId");
        String newApp=responseText(derivativePut(base+"/requests/hr-b-next-app",nextApplicant,STORE,fromB),"/data/applicationId");
        var pending=base+"/sources/"+b+"/pending";
        var decision=base+"/"+newApp+"/decision";
        var revocation=base+"/grants/"+oldGrant+"/revocation";
        var originBefore=jdbc.queryForList("SELECT * FROM marketing_hr_image_origin");
        var immutableBefore=jdbc.queryForList("""
                SELECT creator_id,source_uuid,source_revision,source_hash,direct_grant_id,content_hash
                  FROM marketing_root_derivative_draft WHERE image_uuid=?
                """,b.toString());
        var oldDecision=jdbc.queryForList("SELECT * FROM marketing_derivative_decision WHERE application_id=?",oldApp);
        var pubCount=count("marketing_root_derivative_publication");
        var handoff=new com.bkanent.marketing.handoff.MarketingHrDirectSourceEffectFixture(jdbc,b,MEMBER,receiver,receiverBroker);
        var visible=new java.util.concurrent.atomic.AtomicReference<String>();
        grantService.bindHrDirectSourceManagement(new MarketingHrDirectSourceManagement(jdbc,(ref,ver,target,effect)->{
            // 仅夹具驱动最终显示门，不制造另外三域的正式 EFFECTIVE。
            if(!ref.equals(handoff.caseRef())||ver!=1||!target.equals(handoff.targetDigest())||!effect.equals(visible.get()))
                throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.CONTEXT_CONFLICT);
        }));
        get(pending,MEMBER,STORE).andExpect(status().isOk()).andExpect(jsonPath("$.data[0].applicationId").value(newApp));
        derivativePut(decision,receiver,receives,approve).andExpect(status().isForbidden());

        // 同数原申请用途更改不能沿用旧清单；恢复精确原件仅为同一隔离夹具继续验收。
        jdbc.update("UPDATE marketing_derivative_application SET requested_use=? WHERE application_id=?","变化后用途",newApp);
        handoff.prepareDeniesChangedSnapshot();
        assertThat(count("marketing_hr_direct_source_responsibility")).isZero();
        jdbc.update("UPDATE marketing_derivative_application SET requested_use=? WHERE application_id=?",use,newApp);
        assertThat(handoff.prepare()).matches("[a-f0-9]{64}");
        get(pending,MEMBER,STORE).andExpect(status().isOk());
        derivativePut(decision,receiver,receives,approve).andExpect(status().isForbidden());
        derivativePut(decision,MEMBER,STORE,approve).andExpect(status().isConflict());
        derivativePut(base+"/requests/hr-b-fenced",16,STORE,fromB).andExpect(status().isConflict());
        String physical=handoff.apply();
        derivativePut(decision,receiver,receives,approve).andExpect(status().isConflict());
        derivativePut(decision,MEMBER,STORE,approve).andExpect(status().isConflict());
        assertThat(count("marketing_hr_direct_source_decision")).isZero();
        derivativePut(decision,OWNER,STORE,approve).andExpect(status().isForbidden());
        derivativePut(decision,receiver,different,approve).andExpect(status().isForbidden());
        visible.set(physical);

        get(pending,receiver,receives).andExpect(status().isOk()).andExpect(jsonPath("$.data[0].applicationId").value(newApp));
        get(pending,OWNER,STORE).andExpect(status().isForbidden());
        get(pending,MEMBER,STORE).andExpect(status().isForbidden());
        get(pending,receiver,different).andExpect(status().isForbidden());
        call("GET",pending,receiver,receives,List.of(),MediaType.APPLICATION_JSON,EMPTY).andExpect(status().isForbidden());
        derivativePut(decision,receiver,Map.of("COMPANY",11L,"ORG_STORE",111L,"BROKER",909L),approve).andExpect(status().isForbidden());
        derivativePut(decision,OWNER,STORE,approve).andExpect(status().isForbidden()); // A 的原作者不是 B 的现管理人。
        derivativePut(decision,MEMBER,STORE,approve).andExpect(status().isForbidden());
        get(drafts+"/"+privateImage,receiver,receives).andExpect(status().isNotFound());
        derivativePut(pubs+"/"+b,receiver,receives,json.createObjectNode().put("version",1).put("contentHash",bRef.contentHash())
                .put("title","接管不等于可发布")) .andExpect(result->{int actual=result.getResponse().getStatus();assertThat(actual).isIn(403,404);});

        // 老许可仍可用；本次新许可决定人是真实接手人，新许可仍只给原申请人及核准用途。
        get(base+"/"+oldApp,priorApplicant,STORE).andExpect(status().isOk()).andExpect(jsonPath("$.data.effective").value(true));
        derivativeCreate(drafts,"hr-old-right-still-live",priorApplicant,bRef,oldGrant,use,png(0xa14738)).andExpect(status().isOk());
        String receipt=derivativePut(decision,receiver,receives,approve).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.decision.decidedByUserId").value(Long.toString(receiver)))
                .andExpect(jsonPath("$.data.grant.upstreamGrants[0].grantId").value(rootGrant)).andReturn().getResponse().getContentAsString();
        derivativePut(decision,receiver,receives,approve).andExpect(status().isOk()).andExpect(content().json(receipt));
        String newGrant=json.readTree(receipt).at("/data/grant/grantId").textValue();
        derivativeCreate(drafts,"hr-new-right",nextApplicant,bRef,newGrant,use,png(0xb29128)).andExpect(status().isOk());
        derivativeCreate(drafts,"hr-no-right-inheritance",receiver,bRef,newGrant,use,png(0xd0379a)).andExpect(status().isForbidden());
        derivativeCreate(drafts,"hr-no-purpose-widening",nextApplicant,bRef,newGrant,"公司对外发布",png(0x81092a)).andExpect(status().isForbidden());
        assertThat(count("marketing_hr_direct_source_decision")).isOne();
        call("PUT",revocation,MEMBER,STORE,List.of(WRITE),MediaType.APPLICATION_JSON,EMPTY).andExpect(status().isForbidden());
        call("PUT",revocation,receiver,different,List.of(WRITE),MediaType.APPLICATION_JSON,EMPTY).andExpect(status().isForbidden());
        var revoked=call("PUT",revocation,receiver,receives,List.of(WRITE),MediaType.APPLICATION_JSON,EMPTY).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.revokedByUserId").value(Long.toString(receiver))).andReturn().getResponse().getContentAsString();
        call("PUT",revocation,receiver,receives,List.of(WRITE),MediaType.APPLICATION_JSON,EMPTY).andExpect(status().isOk()).andExpect(content().json(revoked));
        get(base+"/"+oldApp,priorApplicant,STORE).andExpect(status().isOk()).andExpect(jsonPath("$.data.effective").value(false));
        get(base+"/"+newApp,nextApplicant,STORE).andExpect(status().isOk()).andExpect(jsonPath("$.data.effective").value(true));
        assertThat(handoff.replay()).isEqualTo(physical);
        assertThat(jdbc.queryForList("SELECT * FROM marketing_hr_image_origin")).isEqualTo(originBefore);
        assertThat(jdbc.queryForList("SELECT * FROM marketing_derivative_decision WHERE application_id=?",oldApp)).isEqualTo(oldDecision);
        assertThat(jdbc.queryForList("""
                SELECT creator_id,source_uuid,source_revision,source_hash,direct_grant_id,content_hash
                  FROM marketing_root_derivative_draft WHERE image_uuid=?
                """,b.toString())).isEqualTo(immutableBefore);
        assertThat(count("marketing_root_derivative_publication")).isEqualTo(pubCount);
        assertThat(count("marketing_derivative_root_revocation")).isOne();
        System.out.println("HR_MARKETING_DIRECT_SOURCE_EXACT_LOCAL_PREPARE_EFFECT_SIGNED_DECIDE_REVOKE_OLD_GRANT_PRIVATE_OK");
    }

    @Test
    void publishedLineageTraversesEachParentAndOnlyItsActualDescendantsLoseUse() throws Exception {
        String base = "/marketing/draft-images/derivative-applications";
        String drafts = "/marketing/draft-images/derivative-drafts";
        String publications = "/marketing/draft-images/derivative-publications";
        String impacts = publications + "/withdrawal-impacts";
        long next = 9L;
        String use = "本店培训";
        String nativeId = first.imageUuid().toString();
        publish(BASE + "/" + nativeId, first, OWNER).andExpect(status().isOk());
        scope(BASE + "/" + nativeId, "STORE", OWNER, STORE).andExpect(status().isOk());
        var rootInput = json.createObjectNode().put("sourceImageUuid", nativeId).put("requestedUse", use);
        var approve = json.createObjectNode().put("decision", "APPROVE");
        String a = responseText(derivativePut(base + "/requests/root", MEMBER, STORE, rootInput), "/data/applicationId");
        String g1 = responseText(derivativePut(base + "/" + a + "/decision", OWNER, STORE, approve), "/data/grant/grantId");
        String siblingApp = responseText(derivativePut(base + "/requests/sibling", next, STORE, rootInput), "/data/applicationId");
        String g2 = responseText(derivativePut(base + "/" + siblingApp + "/decision", OWNER, STORE, approve), "/data/grant/grantId");
        byte[] siblingBytes = png(0xdead11);
        String sibling = responseText(derivativeCreate(drafts, "sibling", next, first, g2, use, siblingBytes), "/data/image/imageUuid");
        var siblingImage = new ImageRef(UUID.fromString(sibling), 1, hash(siblingBytes));
        String siblingPublished = responseText(derivativePut(publications + "/" + sibling, next, STORE, json.createObjectNode()
                .put("version", 1).put("contentHash", siblingImage.contentHash()).put("title", "独立分支")), "/data/publishedPreviewRef");
        String siblingChild = responseText(derivativePut(base + "/requests/sibling-child", MEMBER, STORE, json.createObjectNode()
                .put("sourceImageUuid", sibling).put("sourcePublicationRef", siblingPublished).put("requestedUse", use)), "/data/applicationId");
        String siblingChildGrant = responseText(derivativePut(base + "/" + siblingChild + "/decision", next, STORE, approve)
                .andExpect(jsonPath("$.data.grant.upstreamGrants[0].grantId").value(g2)), "/data/grant/grantId");
        byte[] bBytes = png(0x1234ab);
        String b = responseText(derivativeCreate(drafts, "b", MEMBER, first, g1, use, bBytes), "/data/image/imageUuid");
        var bImage = new ImageRef(UUID.fromString(b), 1, hash(bBytes));
        var childInput = json.createObjectNode().put("sourceImageUuid", b).put("requestedUse", use);
        derivativePut(base + "/requests/unknown", next, STORE,
                childInput.deepCopy().put("sourcePublicationRef", UUID.randomUUID().toString())).andExpect(status().isForbidden());
        var publishB = json.createObjectNode().put("version", 1).put("contentHash", bImage.contentHash()).put("title", "培训资料 B");
        String bPublished = responseText(derivativePut(publications + "/" + b, MEMBER, STORE, publishB), "/data/publishedPreviewRef");
        childInput.put("sourcePublicationRef", bPublished);
        derivativePut(base + "/requests/cycle", MEMBER, STORE, childInput).andExpect(status().isForbidden());
        derivativePut(base + "/requests/forged", next, STORE, childInput.deepCopy().put("parentGrantId", g2))
                .andExpect(status().isBadRequest());

        childInput.put("expectedSourceVersion", bImage.version()).put("expectedSourceHash", bImage.contentHash());
        String overlyBroad = responseText(derivativePut(base + "/requests/broad/exact", next, STORE,
                childInput.deepCopy().put("requestedUse", "对外营销")), "/data/applicationId");
        get(base + "/" + overlyBroad, next, STORE).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sourcePublicationRef").doesNotExist());
        derivativePut(base + "/" + overlyBroad + "/decision", OWNER, STORE, approve).andExpect(status().isForbidden());
        derivativePut(base + "/" + overlyBroad + "/decision", MEMBER, STORE, approve).andExpect(status().isForbidden());
        String rejected = responseText(derivativePut(base + "/" + overlyBroad + "/decision", MEMBER, STORE,
                json.createObjectNode().put("decision", "REJECT").put("reason", "上游只覆盖本店培训")), "/data/decision/decisionId");
        get(base + "/" + overlyBroad, next, OTHER_STORE).andExpect(status().isForbidden());
        get(base + "/" + overlyBroad, OWNER, STORE).andExpect(status().isForbidden());
        get(base + "/" + overlyBroad, MEMBER, STORE).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sourcePublicationRef").doesNotExist())
                .andExpect(jsonPath("$.data.outcome.decision.answer.reason").doesNotExist());
        var original = json.readTree(get(base + "/" + overlyBroad, next, STORE).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.outcome.decision.answer.reason").value("上游只覆盖本店培训"))
                .andReturn().getResponse().getContentAsString()).path("data");
        assertThat(original.path("sourcePublicationRef").asText()).isEqualTo(bPublished);
        var originalApplication = original.path("application");
        var exactRetry = json.createObjectNode().put("sourceImageUuid", originalApplication.path("sourceImageUuid").asText())
                .put("sourcePublicationRef", original.path("sourcePublicationRef").asText()).put("requestedUse", use)
                .put("expectedSourceVersion", originalApplication.path("sourceRevision").asLong())
                .put("expectedSourceHash", originalApplication.path("sourceHash").asText())
                .put("previousDecisionId", original.path("outcome").path("decision").path("decisionId").asText());
        assertThat(exactRetry.path("previousDecisionId").asText()).isEqualTo(rejected);
        derivativePut(base + "/requests/child-bad-version/exact", next, STORE,
                exactRetry.deepCopy().put("expectedSourceVersion", 2)).andExpect(status().isConflict());
        derivativePut(base + "/requests/child-bad-parent/exact", next, STORE,
                exactRetry.deepCopy().put("sourcePublicationRef", siblingPublished)).andExpect(status().isForbidden());
        derivativePut(base + "/requests/child-bad-scope/exact", next, OTHER_STORE, exactRetry)
                .andExpect(status().isForbidden());
        String childApplication = responseText(derivativePut(base + "/requests/child/exact", next, STORE, exactRetry)
                .andExpect(jsonPath("$.data.sourcePublicationRef").doesNotExist()), "/data/applicationId");
        assertThat(responseText(derivativePut(base + "/requests/child/exact", next, STORE, exactRetry), "/data/applicationId"))
                .isEqualTo(childApplication);
        get(base + "/" + childApplication, next, STORE).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sourcePublicationRef").doesNotExist());
        derivativePut(base + "/" + childApplication + "/decision", OWNER, STORE, approve).andExpect(status().isForbidden());
        var childDecision = derivativePut(base + "/" + childApplication + "/decision", MEMBER, STORE, approve)
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.grant.upstreamGrants[0].grantId").value(g1))
                .andExpect(jsonPath("$.data.grant.upstreamGrants[0].grantVersion").value(1));
        String childGrant = responseText(childDecision, "/data/grant/grantId");

        // An ancestor upgrade cannot rewrite B's actual v1 source or C's B/v1 reference.
        byte[] v2 = png(0x4a23ee);
        var second = new ImageRef(first.imageUuid(), 2, hash(v2));
        save(BASE + "/" + nativeId, first, v2, OWNER).andExpect(status().isOk());
        publish(BASE + "/" + nativeId, second, OWNER).andExpect(status().isOk());
        byte[] cBytes = png(0xabc123);
        derivativeCreate(drafts, "forged-parent", next, bImage, g2, use, cBytes).andExpect(status().isForbidden());
        derivativeCreate(drafts, "forged-child", OWNER, bImage, childGrant, use, cBytes).andExpect(status().isForbidden());
        String c = responseText(derivativeCreate(drafts, "child", next, bImage, childGrant, use, cBytes)
                .andExpect(jsonPath("$.data.sourceImage.imageUuid").value(b))
                .andExpect(jsonPath("$.data.sourceImage.version").value(1)), "/data/image/imageUuid");
        assertThat(c).isNotIn(b, nativeId);
        get(drafts + "/" + c, MEMBER, STORE).andExpect(status().isNotFound());
        get(publications + "/sources/" + b, MEMBER, STORE).andExpect(status().isOk()).andExpect(jsonPath("$.data").isEmpty());
        var publishC = json.createObjectNode().put("version", 1).put("contentHash", hash(cBytes)).put("title", "培训资料 C");
        String cPublication = responseText(derivativePut(publications + "/" + c, next, STORE, publishC)
                .andExpect(jsonPath("$.data.sourceImage.imageUuid").value(b)), "/data/publishedPreviewRef");
        var cImage = new ImageRef(UUID.fromString(c), 1, hash(cBytes));
        var comparisons = seedIndependentSiteTargets(cImage, next);
        long fourth = 15L;
        var dInput = json.createObjectNode().put("sourceImageUuid", c).put("sourcePublicationRef", cPublication)
                .put("requestedUse", use);
        String dApplication = responseText(derivativePut(base + "/requests/level-three", fourth, STORE, dInput), "/data/applicationId");
        derivativePut(base + "/" + dApplication + "/decision", MEMBER, STORE, approve).andExpect(status().isForbidden());
        String dGrant = responseText(derivativePut(base + "/" + dApplication + "/decision", next, STORE, approve)
                .andExpect(jsonPath("$.data.grant.upstreamGrants.length()").value(2))
                .andExpect(jsonPath("$.data.grant.upstreamGrants[0].grantId").value(g1))
                .andExpect(jsonPath("$.data.grant.upstreamGrants[1].grantId").value(childGrant)), "/data/grant/grantId");
        byte[] dBytes = png(0x987376);
        // A malformed persisted chain must fail closed, even when every identifier is well-formed.
        jdbc.update("UPDATE marketing_root_derivative_draft SET source_uuid=?,source_hash=? WHERE image_uuid=?",
                c, hash(cBytes), b);
        derivativeCreate(drafts, "cycle-corrupt", fourth, cImage, dGrant, use, dBytes).andExpect(status().isForbidden());
        jdbc.update("UPDATE marketing_root_derivative_draft SET source_uuid=?,source_hash=? WHERE image_uuid=?",
                nativeId, first.contentHash(), b);
        jdbc.update("DELETE FROM marketing_derivative_parent_binding WHERE application_id=?", childApplication);
        derivativeCreate(drafts, "missing-edge", fourth, cImage, dGrant, use, dBytes).andExpect(status().isForbidden());
        jdbc.update("INSERT INTO marketing_derivative_parent_binding VALUES (?,?,?)", childApplication, bPublished, g1);
        String d = responseText(derivativeCreate(drafts, "d", fourth, cImage, dGrant, use, dBytes)
                .andExpect(jsonPath("$.data.sourceImage.imageUuid").value(c)), "/data/image/imageUuid");
        get(drafts + "/" + d, next, STORE).andExpect(status().isNotFound());
        String dPrivate = responseText(derivativeCreate(drafts, "d-private", fourth, cImage, dGrant, use, dBytes), "/data/image/imageUuid");
        var publishD = json.createObjectNode().put("version", 1).put("contentHash", hash(dBytes)).put("title", "培训资料 D");
        derivativePut(publications + "/" + d, fourth, STORE, publishD).andExpect(status().isOk());
        get(publications + "/sources/" + c, next, STORE).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1)).andExpect(jsonPath("$.data[0].image.imageUuid").value(d));
        String unpublished = responseText(derivativeCreate(drafts, "child-unpublished", next, bImage, childGrant, use, cBytes),
                "/data/image/imageUuid");
        get(publications + "/sources/" + b, MEMBER, STORE).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1)).andExpect(jsonPath("$.data[0].image.imageUuid").value(c));
        get(base + "/" + childApplication, OWNER, STORE).andExpect(status().isForbidden());
        get(base + "/" + childApplication, next, STORE).andExpect(status().isOk()).andExpect(jsonPath("$.data.effective").value(true));

        get(impacts, next, STORE).andExpect(status().isOk()).andExpect(jsonPath("$.data.items").isEmpty());
        get(impacts, fourth, STORE).andExpect(status().isOk()).andExpect(jsonPath("$.data.items").isEmpty());
        get(impacts + "?limit=51", fourth, STORE).andExpect(status().isBadRequest());
        call("GET", impacts, fourth, STORE, List.of(MarketingDraftWorkflowHandler.REVIEW), MediaType.APPLICATION_JSON, EMPTY)
                .andExpect(status().isForbidden());
        String middleRevoke = base + "/grants/" + childGrant + "/revocation";
        call("PUT", middleRevoke, OWNER, STORE, List.of(WRITE), MediaType.APPLICATION_JSON, EMPTY).andExpect(status().isForbidden());
        String middleReceipt = responseText(call("PUT", middleRevoke, MEMBER, STORE, List.of(WRITE), MediaType.APPLICATION_JSON, EMPTY),
                "/data/revocationRef");
        assertThat(responseText(call("PUT", middleRevoke, MEMBER, STORE, List.of(WRITE), MediaType.APPLICATION_JSON, EMPTY),
                "/data/revocationRef")).isEqualTo(middleReceipt);
        get(base + "/" + dApplication, fourth, STORE).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.effective").value(false))
                .andExpect(jsonPath("$.data.outcome.grant.upstreamGrants[1].grantId").value(childGrant));
        derivativeCreate(drafts, "blocked-after-middle-revoke", fourth, cImage, dGrant, use, dBytes).andExpect(status().isForbidden());
        derivativePut(publications + "/" + dPrivate, fourth, STORE, publishD).andExpect(status().isForbidden());
        get(drafts + "/" + dPrivate, fourth, STORE).andExpect(status().isOk());
        get(publications + "/sources/" + c, next, STORE).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].image.imageUuid").value(d));
        derivativeCreate(drafts, "ancestor-still-active", MEMBER, second, g1, use, cBytes).andExpect(status().isOk());
        get(impacts, fourth, STORE).andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].image.imageUuid").value(d))
                .andExpect(jsonPath("$.data.items[0].revocationRef").value(middleReceipt))
                .andExpect(jsonPath("$.data.items[0].affectedSince").exists())
                .andExpect(jsonPath("$.data.items[0].creatorUserId").doesNotExist())
                .andExpect(jsonPath("$.data.items[0].sourceImage").doesNotExist())
                .andExpect(jsonPath("$.data.nextAfter").doesNotExist());
        get(impacts, MEMBER, STORE).andExpect(status().isOk()).andExpect(jsonPath("$.data.items").isEmpty());
        get(impacts, OWNER, STORE).andExpect(status().isOk()).andExpect(jsonPath("$.data.items").isEmpty());
        String firstPage = get(impacts + "?limit=1", next, STORE).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        var firstData = json.readTree(firstPage).path("data");
        String cursor = firstData.path("nextAfter").textValue();
        assertThat(cursor).isIn(c, sibling);
        String nextPage = get(impacts + "?limit=1&after=" + cursor, next, STORE).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.nextAfter").doesNotExist()).andReturn().getResponse().getContentAsString();
        get(impacts + "?limit=1&after=" + cursor, next, STORE).andExpect(status().isOk()).andExpect(content().json(nextPage));
        var items = new java.util.ArrayList<com.fasterxml.jackson.databind.JsonNode>();
        firstData.path("items").forEach(items::add);
        json.readTree(nextPage).at("/data/items").forEach(items::add);
        assertThat(items).hasSize(1);
        assertThat(items.get(0).at("/image/imageUuid").textValue()).isEqualTo(c);
        // Cursor contents cannot circumvent actor scope.
        get(impacts + "?after=" + cursor, OWNER, STORE).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items").isEmpty());

        String g1Revoke = base + "/grants/" + g1 + "/revocation";
        String rootReceipt = responseText(call("PUT", g1Revoke, OWNER, STORE, List.of(WRITE), MediaType.APPLICATION_JSON, EMPTY),
                "/data/revocationRef");
        call("PUT", g1Revoke, OWNER, STORE, List.of(WRITE), MediaType.APPLICATION_JSON, EMPTY).andExpect(status().isOk());
        get(impacts, MEMBER, STORE).andExpect(status().isOk()).andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].image.imageUuid").value(b))
                .andExpect(jsonPath("$.data.items[0].revocationRef").value(rootReceipt));
        get(impacts, fourth, STORE).andExpect(status().isOk()).andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].image.imageUuid").value(d))
                .andExpect(jsonPath("$.data.items[0].revocationRef").value(middleReceipt));
        get(base + "/" + childApplication, next, STORE).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.effective").value(false))
                .andExpect(jsonPath("$.data.outcome.grant.grantId").value(childGrant));
        derivativeCreate(drafts, "no-new-child", next, bImage, childGrant, use, cBytes).andExpect(status().isForbidden());
        derivativePut(publications + "/" + unpublished, next, STORE, publishC).andExpect(status().isForbidden());
        get(drafts + "/" + unpublished, next, STORE).andExpect(status().isOk());
        get(publications + "/sources/" + b, MEMBER, STORE).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1)).andExpect(jsonPath("$.data[0].image.imageUuid").value(c));
        derivativeCreate(drafts, "sibling-still-active", next, second, g2, use, cBytes).andExpect(status().isOk());
        derivativeCreate(drafts, "sibling-child-still-active", MEMBER, siblingImage, siblingChildGrant, use, cBytes)
                .andExpect(status().isOk());
        get(base + "/" + siblingChild, MEMBER, STORE).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.effective").value(true));
        assertThat(count("marketing_derivative_root_revocation")).isEqualTo(2);
        assertThat(count("marketing_derivative_parent_binding")).isEqualTo(4);
        assertThat(count("marketing_root_derivative_publication")).isEqualTo(4);

        var noticeQueue = noticeQueue();
        var rolledBack = new org.springframework.transaction.support.TransactionTemplate(new DataSourceTransactionManager(source))
                .execute(transaction -> {
                    var result = noticeQueue.scanPage(1);
                    transaction.setRollbackOnly();
                    return result;
                });
        assertThat(rolledBack).isNotNull();
        assertThat(rolledBack.eventId()).isEqualTo(middleReceipt);
        assertThat(count("marketing_derivative_notice_checkpoint")).isZero();
        assertThat(count("marketing_derivative_notice_pending")).isZero();
        assertThat(noticeQueue.scanPage(1).scanned()).isOne();
        var resumed = noticeQueue(); // No in-memory cursor is retained across workers.
        drainNoticeQueue(resumed);
        assertThat(count("marketing_derivative_notice_pending")).isEqualTo(3);
        assertThat(jdbc.queryForList("""
                SELECT image_uuid FROM marketing_derivative_notice_pending WHERE revocation_id=? ORDER BY image_uuid
                """, String.class, middleReceipt)).containsExactlyInAnyOrder(c, d);
        assertThat(jdbc.queryForList("SELECT image_uuid FROM marketing_derivative_notice_pending WHERE revocation_id=?",
                String.class, rootReceipt)).containsExactly(b);
        assertThat(jdbc.queryForObject("SELECT creator_user_id FROM marketing_derivative_notice_pending WHERE image_uuid=?",
                Long.class, d)).isEqualTo(fourth);
        assertThat(jdbc.queryForObject("SELECT image_hash FROM marketing_derivative_notice_pending WHERE image_uuid=?",
                String.class, c)).isEqualTo(hash(cBytes));

        // Even a deliberate checkpoint rewind is idempotent for its exact publication/evidence/recipient.
        jdbc.update("UPDATE marketing_derivative_notice_checkpoint SET after_image_uuid=NULL,completed=FALSE WHERE revocation_id=?",
                middleReceipt);
        drainNoticeQueue(noticeQueue());
        assertThat(count("marketing_derivative_notice_checkpoint")).isEqualTo(2);
        assertThat(count("marketing_derivative_notice_pending")).isEqualTo(3);
        assertWithdrawalDeliveryFencesAndPersistsReceipts();
        assertIndependentSiteCoverage(cImage, middleReceipt, comparisons);
    }

    private List<SiteTarget> seedIndependentSiteTargets(ImageRef image, long publisher) {
        jdbc.execute("""
                CREATE TABLE marketing_campaign_account (
                    id BIGINT PRIMARY KEY, platform VARCHAR(32) NOT NULL, external_account_ref VARCHAR(128) NOT NULL,
                    data_mode VARCHAR(16) NOT NULL, active TINYINT NOT NULL)
                """);
        Path migrations = Path.of("sql/migrations");
        if (!Files.isDirectory(migrations)) migrations = Path.of("..").resolve(migrations);
        var ddl = new ResourceDatabasePopulator();
        for (String name : List.of("campaign_department_authority", "marketing_publication_delivery", "marketing_publication_review",
                "marketing_publication_disposition", "marketing_publication_on_site_display")) {
            ddl.addScript(new FileSystemResource(migrations.resolve("20261204_" + name + ".sql")));
        }
        ddl.execute(source);

        var delivery = new DepartmentPublicationDeliveryLedger(jdbc);
        var site = new PublicationOnSiteDisplay(jdbc, delivery);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        String content = "mwd-" + UUID.randomUUID();
        String contentHash = "a".repeat(64);
        var targets = new java.util.ArrayList<SiteTarget>();
        for (long account : List.of(71L, 72L)) {
            String target = "isolated-derivative-target-" + account;
            String channel = "isolated-derivative-account-" + account;
            String right = UUID.randomUUID().toString();
            jdbc.update("INSERT INTO marketing_campaign_account VALUES (?,'ON_SITE',?,'REAL',1)", account, channel);
            jdbc.update("""
                    INSERT INTO marketing_department_channel(account_id,department_id,external_user_id,endpoint_key,bound_by)
                    VALUES (?,17,?,?,1)
                    """, account, channel, "endpoint-" + account);
            // 合成的独立营销许可与已发回执：不把衍生创作批准当成选图、发布或外发入口。
            jdbc.update("""
                    INSERT INTO marketing_publication_right(right_id,account_id,binding_version,content_id,content_revision,
                        content_hash,image_uuid,image_version,image_hash,purpose,approved_by,evidence_ref)
                    VALUES (?,?,1,?,1,?,?,?,?,'SALES_PROMOTION',1,'isolated-publication-evidence')
                    """, right, account, content, contentHash, image.imageUuid().toString(), image.version(), image.contentHash());
            var key = new DepartmentPublicationDeliveryLedger.Key("isolated-plan-" + account, "confirm");
            var use = new DepartmentPublicationDeliveryLedger.RightUse(right, image.imageUuid().toString(),
                    image.version(), image.contentHash(), "SALES_PROMOTION");
            var facts = new DepartmentPublicationDeliveryLedger.Facts(publisher, 17, account, 1, "ON_SITE",
                    key.taskId(), 1, contentHash, content, 1, contentHash, List.of(use));
            tx.executeWithoutResult(ignored -> {
                delivery.createOrRead(key, facts);
                var claim = delivery.claim(key, Duration.ofSeconds(30)).orElseThrow();
                assertThat(delivery.finalizeClaim(claim, DepartmentPublicationDeliveryLedger.Outcome.SUCCEEDED, target)).isTrue();
                var receipt = delivery.find(key).orElseThrow();
                var registration = new PublicationOnSiteDisplay.Registration(account, target, receipt.attemptId(),
                        receipt.receiptId(), PublicationOnSiteDisplay.Mode.INDIVISIBLE_VERSION);
                assertThat(site.register(registration, Optional.empty())).isPresent();
                targets.add(new SiteTarget(account, target, right, receipt));
            });
        }
        return List.copyOf(targets);
    }

    private void assertIndependentSiteCoverage(ImageRef image, String creationRevocation, List<SiteTarget> targets) {
        var delivery = new DepartmentPublicationDeliveryLedger(jdbc);
        var site = new PublicationOnSiteDisplay(jdbc, delivery);
        var losses = new PublicationRightsDispositionLedger(jdbc);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        var revokedAt = jdbc.queryForObject("SELECT revoked_at FROM marketing_derivative_root_revocation WHERE revocation_id=?",
                (rs, row) -> rs.getTimestamp(1).toInstant(), creationRevocation);
        var pastCreationDeadline = revokedAt.plus(Duration.ofDays(3)).plusSeconds(1);
        var imageId = image.imageUuid().toString();
        // 已登记成品收到创作撤权提醒，不等于两份独立展示许可失效。
        for (var destination : targets) {
            var noLoss = tx.execute(ignored -> losses.trackFromHistory(destination.receipt().attemptId(), imageId, pastCreationDeadline));
            assertThat(noLoss).isEmpty();
            assertThat(site.readCurrent(destination.account(), destination.target())).hasValueSatisfying(view ->
                    assertThat(view.images()).containsExactly(new PublicationOnSiteDisplay.VisibleImage(imageId, 1, image.contentHash())));
        }
        var unaffected = targets.get(0);
        var affected = targets.get(1);
        var initial = site.readCurrent(unaffected.account(), unaffected.target());
        var actualLossAt = revokedAt.plus(Duration.ofDays(1));
        // 真实失权前，仍然独立有效的展示许可不能触发处置。
        var beforeLoss = tx.execute(ignored -> losses.trackFromHistory(affected.receipt().attemptId(), imageId,
                actualLossAt.minusMillis(1)));
        assertThat(beforeLoss).isEmpty();
        assertThat(site.readCurrent(affected.account(), affected.target())).isPresent();
        jdbc.update("UPDATE marketing_publication_right SET revoked_at=?,revoked_by=1 WHERE right_id=?",
                Timestamp.from(actualLossAt), affected.right());
        var loss = tx.execute(ignored -> losses.trackFromHistory(affected.receipt().attemptId(), imageId, pastCreationDeadline))
                .orElseThrow();
        assertThat(loss.lossInstant()).isEqualTo(actualLossAt);
        assertThat(loss.deadline()).isEqualTo(actualLossAt.plus(Duration.ofDays(3)));
        assertThat(loss.use().accountId()).isEqualTo(affected.account());
        // 历史截止仍保留，站内在观察到真实失权后首次扫描即撤下，不等满72小时。
        assertThat(pastCreationDeadline).isAfter(actualLossAt).isBefore(loss.deadline());
        var hidden = tx.execute(ignored -> losses.disposeDue(loss.lossId(), pastCreationDeadline, site));
        assertThat(hidden).hasValueSatisfying(disposition ->
                assertThat(disposition.status()).isEqualTo(PublicationRightsDispositionLedger.Status.VERSION_RETAINED_HIDDEN));
        var replay = tx.execute(ignored -> losses.disposeDue(loss.lossId(), loss.deadline().plusSeconds(1), site));
        assertThat(replay).isEmpty();
        assertThat(site.readCurrent(affected.account(), affected.target())).isEmpty();
        assertThat(site.readCurrent(unaffected.account(), unaffected.target())).isEqualTo(initial);
        assertThat(count("marketing_publication_right_loss")).isOne();
        assertThat(count("marketing_derivative_notice_pending")).isEqualTo(3);
        for (var destination : targets) {
            assertThat(delivery.find(destination.receipt().key())).contains(destination.receipt());
        }
    }

    private record SiteTarget(long account, String target, String right, DepartmentPublicationDeliveryLedger.Attempt receipt) { }

    @Test
    void depthLimitRejectsNewApplicationWithoutChangingBoundaryWorks() throws Exception {
        String base = "/marketing/draft-images/derivative-applications";
        String drafts = "/marketing/draft-images/derivative-drafts";
        String publications = "/marketing/draft-images/derivative-publications";
        String use = "店内培训";
        var approve = json.createObjectNode().put("decision", "APPROVE");
        publish(BASE + "/" + first.imageUuid(), first, OWNER).andExpect(status().isOk());
        scope(BASE + "/" + first.imageUuid(), "STORE", OWNER, STORE).andExpect(status().isOk());
        var source = first;
        String publication = null;
        long manager = OWNER;
        String last = null;
        for (int depth = 1; depth <= 16; depth++) {
            long actor = depth % 2 == 1 ? MEMBER : 9L;
            var request = json.createObjectNode().put("sourceImageUuid", source.imageUuid().toString()).put("requestedUse", use);
            if (publication != null) request.put("sourcePublicationRef", publication);
            String application = responseText(derivativePut(base + "/requests/depth-" + depth, actor, STORE, request), "/data/applicationId");
            String grant = responseText(derivativePut(base + "/" + application + "/decision", manager, STORE, approve)
                    .andExpect(jsonPath("$.data.grant.upstreamGrants.length()").value(depth - 1)), "/data/grant/grantId");
            byte[] bytes = png(0xaacc00 + depth);
            String image = responseText(derivativeCreate(drafts, "depth-" + depth, actor, source, grant, use, bytes),
                    "/data/image/imageUuid");
            source = new ImageRef(UUID.fromString(image), 1, hash(bytes));
            publication = responseText(derivativePut(publications + "/" + image, actor, STORE, json.createObjectNode()
                    .put("version", 1).put("contentHash", source.contentHash()).put("title", "培训资料")), "/data/publishedPreviewRef");
            manager = actor;
            last = application;
        }
        derivativePut(base + "/requests/depth-17", MEMBER, STORE, json.createObjectNode()
                .put("sourceImageUuid", source.imageUuid().toString()).put("sourcePublicationRef", publication).put("requestedUse", use))
                .andExpect(status().isForbidden());
        get(base + "/" + last, manager, STORE).andExpect(status().isOk()).andExpect(jsonPath("$.data.effective").value(true));
        assertThat(count("marketing_derivative_application")).isEqualTo(16);
        assertThat(count("marketing_root_derivative_publication")).isEqualTo(16);
    }

    @Test
    void withdrawalWithoutAnAffectedPublicationCompletesScanWithoutNotices() throws Exception {
        String base = "/marketing/draft-images/derivative-applications";
        publish(BASE + "/" + first.imageUuid(), first, OWNER).andExpect(status().isOk());
        scope(BASE + "/" + first.imageUuid(), "STORE", OWNER, STORE).andExpect(status().isOk());
        String application = responseText(derivativePut(base + "/requests/no-work", MEMBER, STORE, json.createObjectNode()
                .put("sourceImageUuid", first.imageUuid().toString()).put("requestedUse", "本店培训")), "/data/applicationId");
        String grant = responseText(derivativePut(base + "/" + application + "/decision", OWNER, STORE,
                json.createObjectNode().put("decision", "APPROVE")), "/data/grant/grantId");
        derivativeCreate("/marketing/draft-images/derivative-drafts", "only-private", MEMBER, first, grant,
                "本店培训", png(0x341211)).andExpect(status().isOk());
        String event = responseText(call("PUT", base + "/grants/" + grant + "/revocation", OWNER, STORE,
                List.of(WRITE), MediaType.APPLICATION_JSON, EMPTY), "/data/revocationRef");
        var queued = noticeQueue().scanPage(1);
        assertThat(queued.eventId()).isEqualTo(event);
        assertThat(queued.completed()).isTrue();
        assertThat(queued.scanned()).isZero();
        assertThat(queued.queued()).isZero();
        assertThat(count("marketing_derivative_notice_pending")).isZero();
    }

    private void assertWithdrawalDeliveryFencesAndPersistsReceipts() throws Exception {
        var proxy = new ProxyFactory(new DerivativeWithdrawalNoticeDispatch(jdbc, grantService));
        proxy.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(source), new AnnotationTransactionAttributeSource()));
        var dispatch = (DerivativeWithdrawalNoticeDispatch) proxy.getProxy();
        var now = Instant.now();
        var beforeLostReply = dispatch.claim(now);
        assertThat(beforeLostReply).isNotNull();
        assertThat(dispatch.stillEligible(beforeLostReply, now)).isTrue();
        var key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var signedBefore = DerivativeWithdrawalNoticeSender.permit(beforeLostReply.publication(),
                beforeLostReply.candidate().recipient(), KEY, key.getPrivate(), now);
        assertThat(signedBefore.matchesDerivativeWithdrawalScope()).isTrue();
        assertThat(signedBefore.content()).doesNotContain("培训资料", beforeLostReply.candidate().hash());

        // A second instance can claim other notices, but not an in-flight one.
        var other = dispatch.claim(now);
        var third = dispatch.claim(now);
        assertThat(java.util.Set.of(beforeLostReply.publication(), other.publication(), third.publication())).hasSize(3);
        assertThat(dispatch.claim(now)).isNull();
        assertThat(dispatch.acknowledge(other, 102L, now)).isTrue();
        assertThat(dispatch.acknowledge(third, 103L, now)).isTrue();
        assertThat(dispatch.stillEligible(beforeLostReply, now.plusSeconds(60))).isFalse();
        var reclaimed = dispatch.claim(now.plusSeconds(61));
        assertThat(reclaimed.publication()).isEqualTo(beforeLostReply.publication());
        assertThat(reclaimed.token()).isNotEqualTo(beforeLostReply.token());
        assertThat(dispatch.acknowledge(beforeLostReply, 199L, now.plusSeconds(61))).isFalse();
        assertThat(dispatch.stillEligible(reclaimed, now.plusSeconds(61))).isTrue();
        var fresh = DerivativeWithdrawalNoticeSender.permit(reclaimed.publication(),
                reclaimed.candidate().recipient(), KEY, key.getPrivate(), now.plusSeconds(61));
        assertThat(fresh.idempotencyKey()).isEqualTo(signedBefore.idempotencyKey());
        assertThat(fresh.signature()).isNotEqualTo(signedBefore.signature());
        assertThat(dispatch.acknowledge(reclaimed, 101L, now.plusSeconds(62))).isTrue();
        assertThat(dispatch.claim(now.plusSeconds(120))).isNull();
        assertThat(jdbc.queryForList("SELECT notification_id FROM marketing_derivative_notice_delivery", Long.class))
                .containsExactlyInAnyOrder(101L, 102L, 103L);
    }

    private DerivativeWithdrawalNoticeQueue noticeQueue() {
        var proxy = new ProxyFactory(new DerivativeWithdrawalNoticeQueue(jdbc, grantService));
        proxy.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(source), new AnnotationTransactionAttributeSource()));
        return (DerivativeWithdrawalNoticeQueue) proxy.getProxy();
    }

    private void drainNoticeQueue(DerivativeWithdrawalNoticeQueue queue) {
        for (int i = 0; i < 12; i++) {
            var result = queue.scanPage(1);
            assertThat(result.scanned()).isBetween(0, 1);
            if (result.eventId() == null) return;
        }
        throw new AssertionError("Notice scan did not reach the end of the synthetic event ledger");
    }

    @Test
    void restoresNeverPublishedDraftWithFreshGrantWithoutRebindingOldVersion() throws Exception {
        String base = "/marketing/draft-images/derivative-applications";
        String drafts = "/marketing/draft-images/derivative-drafts";
        String publications = "/marketing/draft-images/derivative-publications";
        String src = first.imageUuid().toString();
        String use = "门店培训";
        publish(BASE + "/" + src, first, OWNER).andExpect(status().isOk());
        scope(BASE + "/" + src, "STORE", OWNER, STORE).andExpect(status().isOk());
        var application = json.createObjectNode().put("sourceImageUuid", src).put("requestedUse", use);
        var approve = json.createObjectNode().put("decision", "APPROVE");
        String initial = directGrant(base, "first-approval", MEMBER, application, approve);
        String preissued = directGrant(base, "preissued", MEMBER, application, approve);
        String sibling = directGrant(base, "sibling-approval", 9L, application, approve);
        byte[] originalBytes = png(0x4a0b26);
        String original = responseText(derivativeCreate(drafts, "first-private", MEMBER, first, initial, use, originalBytes),
                "/data/image/imageUuid");
        String other = responseText(derivativeCreate(drafts, "other-original", MEMBER, first, initial, use, png(0x6bab87)),
                "/data/image/imageUuid");
        String alreadyPublished = responseText(derivativeCreate(drafts, "old-publication", MEMBER, first, initial, use, originalBytes),
                "/data/image/imageUuid");
        var publish = json.createObjectNode().put("version", 1).put("contentHash", hash(originalBytes)).put("title", "冻结旧图");
        derivativePut(publications + "/" + alreadyPublished, MEMBER, STORE, publish).andExpect(status().isOk());
        String rootShelf = publications + "/sources/" + src;
        String existingCatalog = get(rootShelf, OWNER, STORE).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        String withdraw = base + "/grants/" + initial + "/revocation";
        String oldEvent = responseText(call("PUT", withdraw, OWNER, STORE, List.of(WRITE), MediaType.APPLICATION_JSON, EMPTY),
                "/data/revocationRef");
        restoreDraft(drafts, original, "no-old-approval", MEMBER, initial).andExpect(status().isForbidden());
        restoreDraft(drafts, original, "already-granted", MEMBER, preissued).andExpect(status().isForbidden());
        derivativeCreate(drafts, "sibling-still-works", 9L, first, sibling, use, originalBytes).andExpect(status().isOk());

        byte[] parentEdit = png(0x521052);
        var upgraded = new ImageRef(first.imageUuid(), 2, hash(parentEdit));
        save(BASE + "/" + src, first, parentEdit, OWNER).andExpect(status().isOk());
        publish(BASE + "/" + src, upgraded, OWNER).andExpect(status().isOk());
        String wrongUser = directGrant(base, "fresh-other", 9L, application, approve);
        String wrongUse = directGrant(base, "fresh-wrong-use", MEMBER, application.deepCopy().put("requestedUse", "对外营销"), approve);
        String fresh = directGrant(base, "fresh-renewal", MEMBER, application, approve);
        restoreDraft(drafts, original, "not-owner", OWNER, fresh).andExpect(status().isForbidden());
        restoreDraft(drafts, original, "wrong-user", MEMBER, wrongUser).andExpect(status().isForbidden());
        restoreDraft(drafts, original, "wrong-use", MEMBER, wrongUse).andExpect(status().isForbidden());
        restoreDraft(drafts, alreadyPublished, "keep-frozen", MEMBER, fresh).andExpect(status().isConflict());

        String receipt = restoreDraft(drafts, original, "restore", MEMBER, fresh).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.originalDraftUuid").value(original))
                .andExpect(jsonPath("$.data.originalGrantId").value(initial))
                .andExpect(jsonPath("$.data.priorRevocationRef").value(oldEvent))
                .andExpect(jsonPath("$.data.draft.creatorUserId").value(Long.toString(MEMBER)))
                .andExpect(jsonPath("$.data.draft.sourceImage.version").value(1))
                .andExpect(jsonPath("$.data.draft.directGrant.grantId").value(fresh))
                .andReturn().getResponse().getContentAsString();
        String restored = json.readTree(receipt).at("/data/draft/image/imageUuid").textValue();
        assertThat(restored).isNotIn(original, alreadyPublished, other);
        restoreDraft(drafts, original, "restore", MEMBER, fresh).andExpect(status().isOk()).andExpect(content().json(receipt));
        restoreDraft(drafts, other, "restore", MEMBER, fresh).andExpect(status().isConflict());
        get(drafts + "/" + restored + "/restoration", MEMBER, STORE).andExpect(status().isOk()).andExpect(content().json(receipt));
        get(drafts + "/" + restored + "/restoration", OWNER, STORE).andExpect(status().isNotFound());
        call("GET", drafts + "/" + restored + "/image", MEMBER, STORE, List.of(WRITE), MediaType.IMAGE_PNG, EMPTY)
                .andExpect(status().isOk()).andExpect(content().bytes(originalBytes));
        get(rootShelf, OWNER, STORE).andExpect(status().isOk()).andExpect(content().json(existingCatalog));
        assertThat(responseText(call("PUT", withdraw, OWNER, STORE, List.of(WRITE), MediaType.APPLICATION_JSON, EMPTY),
                "/data/revocationRef")).isEqualTo(oldEvent);

        byte[] revised = png(0x127bb8);
        String editQuery = "?expectedVersion=1&expectedHash=" + hash(originalBytes);
        call("PUT", drafts + "/" + original + "/edit-requests/stale" + editQuery,
                MEMBER, STORE, List.of(WRITE), MediaType.IMAGE_PNG, revised).andExpect(status().isForbidden());
        call("PUT", drafts + "/" + restored + "/edit-requests/resume" + editQuery,
                MEMBER, STORE, List.of(WRITE), MediaType.IMAGE_PNG, revised).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.version").value(2));
        get(drafts + "/" + original, MEMBER, STORE).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.directGrant.grantId").value(initial));
        assertThat(count("marketing_derivative_draft_restoration")).isOne();
        assertThat(count("marketing_root_derivative_publication")).isOne();

        String inventory = drafts + "/unpublished-inventory";
        long draftCount = count("marketing_root_derivative_draft");
        long editCount = count("marketing_root_derivative_edit");
        get(inventory, OWNER, STORE).andExpect(status().isOk()).andExpect(jsonPath("$.data.items").isEmpty());
        call("GET", inventory, MEMBER, STORE, List.of(), MediaType.APPLICATION_JSON, EMPTY).andExpect(status().isForbidden());
        get(inventory + "?limit=51", MEMBER, STORE).andExpect(status().isBadRequest());
        String firstPage = get(inventory + "?limit=1", MEMBER, STORE).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andReturn().getResponse().getContentAsString();
        var decoded = json.readTree(firstPage).path("data");
        assertThat(decoded.path("nextAfter").textValue()).isEqualTo(decoded.at("/items/0/image/imageUuid").textValue());
        var remainder = json.readTree(get(inventory + "?after=" + decoded.path("nextAfter").textValue(), MEMBER, STORE)
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items.length()").value(2))
                .andReturn().getResponse().getContentAsString()).path("data");
        var rows = java.util.stream.Stream.concat(decoded.path("items").valueStream(), remainder.path("items").valueStream()).toList();
        assertThat(rows).extracting(row -> row.at("/image/imageUuid").textValue())
                .containsExactlyInAnyOrder(original, other, restored);
        assertThat(rows).allSatisfy(row -> {
            assertThat(row.path("creatorUserId").textValue()).isEqualTo(Long.toString(MEMBER));
            assertThat(row.size()).isEqualTo(2);
        });
        assertThat(rows).filteredOn(row -> restored.equals(row.at("/image/imageUuid").textValue())).singleElement()
                .satisfies(row -> {
                    assertThat(row.at("/image/version").longValue()).isEqualTo(2);
                    assertThat(row.at("/image/contentHash").textValue()).isEqualTo(hash(revised));
                });
        get(inventory + "?limit=1", MEMBER, STORE).andExpect(status().isOk()).andExpect(content().json(firstPage));
        assertThat(count("marketing_root_derivative_draft")).isEqualTo(draftCount);
        assertThat(count("marketing_root_derivative_edit")).isEqualTo(editCount);
        assertThat(count("marketing_root_derivative_publication")).isOne();
    }

    @Test
    void ancestorRenewalPermitsOnlyNewParentLineageAndKeepsOldDraftAndNotices() throws Exception {
        String applications = "/marketing/draft-images/derivative-applications";
        String drafts = "/marketing/draft-images/derivative-drafts";
        String publications = "/marketing/draft-images/derivative-publications";
        long grandchildAuthor = 9L;
        String use = "门店培训";
        String rootId = first.imageUuid().toString();
        publish(BASE + "/" + rootId, first, OWNER).andExpect(status().isOk());
        scope(BASE + "/" + rootId, "STORE", OWNER, STORE).andExpect(status().isOk());
        var rootSource = json.createObjectNode().put("sourceImageUuid", rootId).put("requestedUse", use);
        var approve = json.createObjectNode().put("decision", "APPROVE");
        String originalRootGrant = directGrant(applications, "ancestor-original", MEMBER, rootSource, approve);
        byte[] oldParentBytes = png(0x114488);
        String oldParentId = responseText(derivativeCreate(drafts, "original-parent", MEMBER, first,
                originalRootGrant, use, oldParentBytes), "/data/image/imageUuid");
        var oldParent = new ImageRef(UUID.fromString(oldParentId), 1, hash(oldParentBytes));
        String oldParentReceipt = publishDerivative(publications, MEMBER, oldParent, "旧父成品");
        var oldSource = json.createObjectNode().put("sourceImageUuid", oldParentId).put("sourcePublicationRef", oldParentReceipt)
                .put("requestedUse", use);
        String oldApplication = responseText(derivativePut(applications + "/requests/original-child", grandchildAuthor,
                STORE, oldSource), "/data/applicationId");
        String oldGrant = responseText(derivativePut(applications + "/" + oldApplication + "/decision", MEMBER,
                STORE, approve).andExpect(jsonPath("$.data.grant.upstreamGrants[0].grantId").value(originalRootGrant)),
                "/data/grant/grantId");
        byte[] oldCopy = png(0x003399);
        String oldPrivate = responseText(derivativeCreate(drafts, "old-private", grandchildAuthor, oldParent, oldGrant, use, oldCopy),
                "/data/image/imageUuid");
        String oldChildId = responseText(derivativeCreate(drafts, "old-published", grandchildAuthor, oldParent, oldGrant, use, oldCopy),
                "/data/image/imageUuid");
        var oldChild = new ImageRef(UUID.fromString(oldChildId), 1, hash(oldCopy));
        String oldChildReceipt = publishDerivative(publications, grandchildAuthor, oldChild, "旧孙级成品");

        String revoke = applications + "/grants/" + originalRootGrant + "/revocation";
        String event = responseText(call("PUT", revoke, OWNER, STORE, List.of(WRITE), MediaType.APPLICATION_JSON, EMPTY),
                "/data/revocationRef");
        drainNoticeQueue(noticeQueue());
        assertThat(jdbc.queryForList("SELECT publication_id FROM marketing_derivative_notice_pending WHERE revocation_id=?",
                String.class, event)).containsExactlyInAnyOrder(oldParentReceipt, oldChildReceipt);

        String newRootGrant = directGrant(applications, "ancestor-renewed", MEMBER, rootSource, approve);
        assertThat(newRootGrant).isNotEqualTo(originalRootGrant);
        derivativeCreate(drafts, "old-edge-still-revoked", grandchildAuthor, oldParent, oldGrant, use, oldCopy)
                .andExpect(status().isForbidden());
        derivativePut(applications + "/requests/old-parent-still-revoked", grandchildAuthor, STORE, oldSource)
                .andExpect(status().isForbidden());
        get(applications + "/" + oldApplication, grandchildAuthor, STORE).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.effective").value(false));

        // 重授仅开启新的明确创作链；新父成品必须先由父作者实际发布。
        byte[] newParentBytes = png(0x665599);
        String newParentId = responseText(derivativeCreate(drafts, "renewed-parent", MEMBER, first,
                newRootGrant, use, newParentBytes), "/data/image/imageUuid");
        var newParent = new ImageRef(UUID.fromString(newParentId), 1, hash(newParentBytes));
        var newSource = json.createObjectNode().put("sourceImageUuid", newParentId).put("sourcePublicationRef", oldParentReceipt)
                .put("requestedUse", use);
        derivativePut(applications + "/requests/old-receipt-new-parent", grandchildAuthor, STORE, newSource)
                .andExpect(status().isForbidden());
        String newParentReceipt = publishDerivative(publications, MEMBER, newParent, "新父成品");
        newSource.put("sourcePublicationRef", newParentReceipt);
        String newApplication = responseText(derivativePut(applications + "/requests/renewed-child", grandchildAuthor, STORE, newSource),
                "/data/applicationId");
        derivativePut(applications + "/" + newApplication + "/decision", OWNER, STORE, approve).andExpect(status().isForbidden());
        String newGrant = responseText(derivativePut(applications + "/" + newApplication + "/decision", MEMBER, STORE, approve)
                .andExpect(jsonPath("$.data.grant.upstreamGrants[0].grantId").value(newRootGrant)), "/data/grant/grantId");
        assertThat(newGrant).isNotEqualTo(oldGrant);
        restoreDraft(drafts, oldPrivate, "no-reparenting-in-place", grandchildAuthor, newGrant).andExpect(status().isForbidden());
        derivativeCreate(drafts, "old-grant-new-parent", grandchildAuthor, newParent, oldGrant, use, oldCopy)
                .andExpect(status().isForbidden());
        derivativeCreate(drafts, "new-grant-old-parent", grandchildAuthor, oldParent, newGrant, use, oldCopy)
                .andExpect(status().isForbidden());
        assertThat(count("marketing_root_derivative_publication")).isEqualTo(3);

        byte[] newCopy = png(0x779944);
        String newChildId = responseText(derivativeCreate(drafts, "renewed-child", grandchildAuthor, newParent, newGrant, use, newCopy)
                .andExpect(jsonPath("$.data.sourceImage.imageUuid").value(newParentId))
                .andExpect(jsonPath("$.data.sourceImage.contentHash").value(newParent.contentHash())), "/data/image/imageUuid");
        assertThat(newChildId).isNotIn(oldPrivate, oldChildId);
        assertThat(responseText(call("PUT", revoke, OWNER, STORE, List.of(WRITE), MediaType.APPLICATION_JSON, EMPTY),
                "/data/revocationRef")).isEqualTo(event);
        assertThat(responseText(derivativeCreate(drafts, "renewed-child", grandchildAuthor, newParent, newGrant, use, newCopy),
                "/data/image/imageUuid")).isEqualTo(newChildId);
        get(applications + "/" + newApplication, grandchildAuthor, STORE).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.effective").value(true));
        var newChild = new ImageRef(UUID.fromString(newChildId), 1, hash(newCopy));
        assertThat(publishDerivative(publications, grandchildAuthor, newChild, "新孙级成品")).isNotEqualTo(oldChildReceipt);
        call("GET", drafts + "/" + oldPrivate + "/image", grandchildAuthor,
                STORE, List.of(WRITE), MediaType.IMAGE_PNG, EMPTY).andExpect(status().isOk()).andExpect(content().bytes(oldCopy));
        get(drafts + "/" + oldPrivate, OWNER, STORE).andExpect(status().isNotFound());
        get(publications + "/sources/" + oldParentId, MEMBER, STORE).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].publishedPreviewRef").value(oldChildReceipt));
        jdbc.update("UPDATE marketing_derivative_notice_checkpoint SET after_image_uuid=NULL,completed=FALSE WHERE revocation_id=?", event);
        drainNoticeQueue(noticeQueue());
        assertThat(jdbc.queryForList("SELECT publication_id FROM marketing_derivative_notice_pending", String.class))
                .containsExactlyInAnyOrder(oldParentReceipt, oldChildReceipt);
        assertThat(count("marketing_derivative_root_revocation")).isOne();
        assertThat(count("marketing_derivative_draft_restoration")).isZero();
        assertThat(count("marketing_root_derivative_draft")).isEqualTo(5);
        assertThat(count("marketing_root_derivative_publication")).isEqualTo(4);
    }

    private String publishDerivative(String path, long owner, ImageRef image, String title) throws Exception {
        return responseText(derivativePut(path + "/" + image.imageUuid(), owner, STORE, json.createObjectNode()
                .put("version", image.version()).put("contentHash", image.contentHash()).put("title", title)), "/data/publishedPreviewRef");
    }

    private String directGrant(String base, String name, long requester, com.fasterxml.jackson.databind.JsonNode application,
                               com.fasterxml.jackson.databind.JsonNode approval) throws Exception {
        String id = responseText(derivativePut(base + "/requests/" + name, requester, STORE, application), "/data/applicationId");
        return responseText(derivativePut(base + "/" + id + "/decision", OWNER, STORE, approval), "/data/grant/grantId");
    }

    private ResultActions restoreDraft(String base, String original, String key, long actor, String grant) throws Exception {
        return call("PUT", base + "/" + original + "/restore-requests/" + key + "?replacementGrantId=" + grant,
                actor, STORE, List.of(WRITE), MediaType.APPLICATION_JSON, EMPTY);
    }

    private String responseText(ResultActions call, String pointer) throws Exception {
        return json.readTree(call.andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray()).at(pointer).textValue();
    }

    private ResultActions derivativeCreate(String base, String requestId, long actor, ImageRef source, String grant, String use, byte[] png)
            throws Exception {
        var path = org.springframework.web.util.UriComponentsBuilder.fromPath(base + "/requests/" + requestId)
                .queryParam("sourceUuid", source.imageUuid()).queryParam("sourceRevision", source.version())
                .queryParam("sourceHash", source.contentHash()).queryParam("grantId", grant).queryParam("requestedUse", use)
                .build().encode().toUriString();
        return call("PUT", path, actor, STORE, List.of(WRITE), MediaType.IMAGE_PNG, png);
    }

    private ResultActions derivativePut(String path, long actor, Map<String, Long> scope, com.fasterxml.jackson.databind.JsonNode body)
            throws Exception {
        return call("PUT", path, actor, scope, List.of(WRITE), MediaType.APPLICATION_JSON, json.writeValueAsBytes(body));
    }

    @Test
    void signedReviewStatusDistinguishesAnUpgradeFromRevokedVisibilityWithoutWriting() throws Exception {
        jdbc.execute("""
                CREATE TABLE marketing_workflow_draft_task (task_id VARCHAR(128) PRIMARY KEY, owner_user_id BIGINT,
                    action_name VARCHAR(128), initial_request_json CLOB, state_json CLOB, stage VARCHAR(24) NOT NULL DEFAULT 'REVIEW')
                """);
        var draftStore = new MarketingDraftJdbcStore(jdbc, json);
        String id = "mwd-" + UUID.randomUUID();
        String draftHash = "a".repeat(64);
        var draft = json.createObjectNode();
        draft.putArray("assetRefs").addObject().put("assetId", first.imageUuid().toString())
                .put("version", 1).put("contentHash", first.contentHash());
        draftStore.newDraft(id, MEMBER);
        draftStore.revision(id, 1, draftHash, draft, json.createObjectNode(), Instant.now());
        String task = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO marketing_workflow_draft_task(task_id,owner_user_id,action_name,initial_request_json,state_json) VALUES (?,?,'marketing.draft.submit-with-images','{}','{}')", task, MEMBER);
        draftStore.activeReview(id, task, Instant.now().plusSeconds(600));
        when(generatedSource.matchesManifest(id, 1, draft)).thenReturn(true);
        when(generatedSource.read(id, 1, first)).thenReturn(generatedPng);

        String imagePath = BASE + "/" + first.imageUuid();
        String review = "/marketing/draft-images/drafts/" + id + "/reviews/1/" + draftHash;
        String state = review + "/image-state";
        String png = review + "/images/" + first.imageUuid();
        var reviewPermission = List.of(MarketingDraftWorkflowHandler.REVIEW);

        publish(imagePath, first, OWNER).andExpect(status().isOk());
        scope(imagePath, "STORE", OWNER, STORE).andExpect(status().isOk());
        call("GET", state, MEMBER, STORE, List.of(WRITE), MediaType.APPLICATION_JSON, EMPTY).andExpect(status().isForbidden());
        call("GET", state, OWNER, STORE, reviewPermission, MediaType.APPLICATION_JSON, EMPTY).andExpect(status().isNotFound());
        call("GET", state, MEMBER, STORE, reviewPermission, MediaType.APPLICATION_JSON, EMPTY)
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data").value("CURRENT"));
        call("GET", png, MEMBER, STORE, reviewPermission, MediaType.IMAGE_PNG, EMPTY)
                .andExpect(status().isOk()).andExpect(content().bytes(generatedPng));

        byte[] edited = png(0x3e5a78);
        var second = new ImageRef(first.imageUuid(), 2, hash(edited));
        save(imagePath, first, edited, OWNER).andExpect(status().isOk());
        call("GET", state, MEMBER, STORE, reviewPermission, MediaType.APPLICATION_JSON, EMPTY)
                .andExpect(jsonPath("$.data").value("CURRENT"));
        var pendingRef = new DraftImageCandidateLedger.DraftRef(id, 1, draftHash);
        selectionUpdate(MEMBER, STORE, pendingRef, List.of(WRITE)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.state").value("CURRENT"))
                .andExpect(jsonPath("$.data.canReplacePendingReview").doesNotExist());
        publish(imagePath, second, OWNER).andExpect(status().isOk());
        selectionUpdate(MEMBER, STORE, pendingRef, reviewPermission).andExpect(status().isForbidden());
        selectionUpdate(MEMBER, STORE, pendingRef, List.of(WRITE)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.state").value("UPDATE_AVAILABLE"))
                .andExpect(jsonPath("$.data.currentAssets[0].version").value(2))
                .andExpect(jsonPath("$.data.canReplacePendingReview").value(true));
        jdbc.update("UPDATE marketing_workflow_draft_task SET stage='REVIEW_SOURCE' WHERE task_id=?", task);
        selectionUpdate(MEMBER, STORE, pendingRef, List.of(WRITE)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.canReplacePendingReview").doesNotExist());
        jdbc.update("UPDATE marketing_workflow_draft_task SET stage='REVIEW',action_name='marketing.draft.submit-with-licensed-images' WHERE task_id=?", task);
        selectionUpdate(MEMBER, STORE, pendingRef, List.of(WRITE)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.canReplacePendingReview").doesNotExist());
        jdbc.update("UPDATE marketing_workflow_draft_task SET action_name='marketing.draft.submit-with-images' WHERE task_id=?", task);
        draftStore.activeReview(id, task, Instant.now().minusSeconds(1));
        selectionUpdate(MEMBER, STORE, pendingRef, List.of(WRITE)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.state").value("UPDATE_AVAILABLE"))
                .andExpect(jsonPath("$.data.canReplacePendingReview").doesNotExist());
        draftStore.activeReview(id, task, Instant.now().plusSeconds(600));
        for (int read = 0; read < 2; read++) {
            call("GET", state, MEMBER, STORE, reviewPermission, MediaType.APPLICATION_JSON, EMPTY)
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data").value("UPDATE_AVAILABLE"));
        }
        call("GET", png, MEMBER, STORE, reviewPermission, MediaType.IMAGE_PNG, EMPTY).andExpect(status().isNotFound());

        scope(imagePath, "OWNER", OWNER, STORE).andExpect(status().isOk());
        selectionUpdate(MEMBER, STORE, pendingRef, List.of(WRITE)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.state").value("UNAVAILABLE"))
                .andExpect(jsonPath("$.data.canReplacePendingReview").doesNotExist());
        call("GET", state, MEMBER, STORE, reviewPermission, MediaType.APPLICATION_JSON, EMPTY)
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").value("UNAVAILABLE"));
        assertThat(count("marketing_workflow_draft_revision")).isOne();
        assertThat(count("marketing_workflow_draft_approval")).isZero();
        assertThat(jdbc.queryForObject("SELECT active_review_task_id FROM marketing_workflow_draft WHERE content_id=?", String.class, id))
                .isEqualTo(task);

        draftStore.activeReview(id, task, Instant.now().minusSeconds(30));
        call("GET", state, MEMBER, STORE, reviewPermission, MediaType.APPLICATION_JSON, EMPTY).andExpect(status().isNotFound());
    }

    @Test
    void signedRefreshFollowsOnePublicationForOwnerAndSharedDraftWithoutLeakingRevokedSelections() throws Exception {
        jdbc.execute("""
                CREATE TABLE marketing_workflow_draft_task (task_id VARCHAR(128) PRIMARY KEY, owner_user_id BIGINT,
                    action_name VARCHAR(128), initial_request_json CLOB, state_json CLOB, stage VARCHAR(24) NOT NULL DEFAULT 'REVIEW')
                """);
        var draftStore = new MarketingDraftJdbcStore(jdbc, json);
        String hash = "a".repeat(64);
        var ownerDraft = new DraftImageCandidateLedger.DraftRef("mwd-" + UUID.randomUUID(), 1, hash);
        var memberDraft = new DraftImageCandidateLedger.DraftRef("mwd-" + UUID.randomUUID(), 1, hash);
        draftStore.newDraft(ownerDraft.contentId(), OWNER);
        draftStore.newDraft(memberDraft.contentId(), MEMBER);
        var listing = json.createObjectNode().put("sourceRevision", "listing-v4").put("status", "ON_SALE");
        var frozen = json.createObjectNode();
        frozen.set("listingSnapshot", listing);
        frozen.putArray("assetRefs").addObject().put("assetId", first.imageUuid().toString())
                .put("version", 1).put("contentHash", first.contentHash());
        var reviewPermission = List.of(MarketingDraftWorkflowHandler.REVIEW);
        String path = BASE + "/" + first.imageUuid();
        publish(path, first, OWNER).andExpect(status().isOk());
        scope(path, "STORE", OWNER, STORE).andExpect(status().isOk());
        for (var draft : List.of(ownerDraft, memberDraft)) {
            long owner = draft == ownerDraft ? OWNER : MEMBER;
            String task = "task-" + draft.contentId();
            draftStore.revision(draft.contentId(), 1, hash, frozen, listing, Instant.now());
            select(owner, STORE, draft.contentId(), hash, first).andExpect(status().isOk());
            jdbc.update("INSERT INTO marketing_workflow_draft_task(task_id,owner_user_id,action_name,initial_request_json,state_json) VALUES (?,?,'marketing.draft.submit-with-images','{}','{}')",
                    task, owner);
            draftStore.activeReview(draft.contentId(), task, Instant.now().plusSeconds(600));
            when(generatedSource.matchesManifest(draft.contentId(), 1, frozen)).thenReturn(true);
            when(generatedSource.read(draft.contentId(), 1, first)).thenReturn(generatedPng);
        }
        byte[] edited = png(0x2aaabb);
        var second = new ImageRef(first.imageUuid(), 2, hash(edited));
        save(path, first, edited, OWNER).andExpect(status().isOk());
        // 保存私版不会改变两条独立待审的旧图、可见性或快照。
        for (var draft : List.of(ownerDraft, memberDraft)) {
            long owner = draft == ownerDraft ? OWNER : MEMBER;
            String review = "/marketing/draft-images/drafts/" + draft.contentId() + "/reviews/1/" + hash;
            call("GET", review + "/image-state", owner, STORE, reviewPermission, MediaType.APPLICATION_JSON, EMPTY)
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data").value("CURRENT"));
            call("GET", review + "/images/" + first.imageUuid(), owner, STORE, reviewPermission, MediaType.IMAGE_PNG, EMPTY)
                    .andExpect(status().isOk()).andExpect(content().bytes(generatedPng));
        }
        selectionUpdate(MEMBER, STORE, memberDraft, List.of(WRITE)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.state").value("CURRENT"))
                .andExpect(jsonPath("$.data.currentAssets").isEmpty());
        refresh(MEMBER, STORE, memberDraft, List.of(WRITE)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.draft.revision").value(1))
                .andExpect(jsonPath("$.data.selectedAssets[0].version").value(1));
        assertThat(count("marketing_workflow_draft_revision")).isEqualTo(2);

        publish(path, second, OWNER).andExpect(status().isOk());
        for (var draft : List.of(ownerDraft, memberDraft)) {
            long owner = draft == ownerDraft ? OWNER : MEMBER;
            String review = "/marketing/draft-images/drafts/" + draft.contentId() + "/reviews/1/" + hash;
            call("GET", review + "/image-state", owner, STORE, reviewPermission, MediaType.APPLICATION_JSON, EMPTY)
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data").value("UPDATE_AVAILABLE"));
            call("GET", review + "/images/" + first.imageUuid(), owner, STORE, reviewPermission, MediaType.IMAGE_PNG, EMPTY)
                    .andExpect(status().isNotFound());
        }
        for (int read = 0; read < 2; read++) {
            for (var draft : List.of(ownerDraft, memberDraft)) {
                long reader = draft == ownerDraft ? OWNER : MEMBER;
                selectionUpdate(reader, STORE, draft, List.of(WRITE)).andExpect(status().isOk())
                        .andExpect(header().string("Cache-Control", "no-store"))
                        .andExpect(jsonPath("$.data.state").value("UPDATE_AVAILABLE"))
                        .andExpect(jsonPath("$.data.currentAssets.length()").value(1))
                        .andExpect(jsonPath("$.data.currentAssets[0].imageUuid").value(first.imageUuid().toString()))
                        .andExpect(jsonPath("$.data.currentAssets[0].version").value(2))
                        .andExpect(jsonPath("$.data.currentAssets[0].contentHash").value(second.contentHash()));
            }
        }
        selectionUpdate(MEMBER, STORE, ownerDraft, List.of(WRITE)).andExpect(status().isForbidden());
        selectionUpdate(MEMBER, STORE, memberDraft, List.of()).andExpect(status().isForbidden());
        selectionUpdate(MEMBER, OTHER_STORE, memberDraft, List.of(WRITE)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.state").value("UNAVAILABLE"))
                .andExpect(jsonPath("$.data.currentAssets").isEmpty());
        assertThat(count("marketing_workflow_draft_revision")).isEqualTo(2);
        assertThat(count("marketing_draft_image_selection")).isEqualTo(2);
        refresh(MEMBER, STORE, ownerDraft, List.of(WRITE)).andExpect(status().isForbidden());
        refresh(MEMBER, LEGACY_ONLY, memberDraft, List.of(WRITE)).andExpect(status().isForbidden());
        refresh(MEMBER, STORE, memberDraft, List.of()).andExpect(status().isForbidden());
        // 每份待审的两个真实签名请求一起发；旧审不继承，同稿只追加一份工作修订。
        var ready = new java.util.concurrent.CyclicBarrier(4);
        var pool = Executors.newFixedThreadPool(4);
        String response;
        try {
            java.util.concurrent.Callable<String> own = () -> {
                ready.await(5, TimeUnit.SECONDS);
                return refresh(OWNER, Map.of(), ownerDraft, List.of(WRITE)).andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.draft.revision").value(2))
                        .andExpect(jsonPath("$.data.selectedAssets[0].version").value(2))
                        .andReturn().getResponse().getContentAsString();
            };
            java.util.concurrent.Callable<String> shared = () -> {
                ready.await(5, TimeUnit.SECONDS);
                return refresh(MEMBER, STORE, memberDraft, List.of(WRITE)).andExpect(status().isOk())
                        .andExpect(header().string("Cache-Control", "no-store"))
                        .andExpect(jsonPath("$.data.draft.revision").value(2))
                        .andExpect(jsonPath("$.data.selectedAssets[0].imageUuid").value(first.imageUuid().toString()))
                        .andExpect(jsonPath("$.data.selectedAssets[0].contentHash").value(second.contentHash()))
                        .andReturn().getResponse().getContentAsString();
            };
            var result = pool.invokeAll(List.of(own, shared, own, shared), 15, TimeUnit.SECONDS);
            assertThat(json.readTree(result.get(0).get())).isEqualTo(json.readTree(result.get(2).get()));
            response = result.get(1).get();
            assertThat(json.readTree(response)).isEqualTo(json.readTree(result.get(3).get()));
        } finally {
            pool.shutdownNow();
        }
        refresh(MEMBER, STORE, memberDraft, List.of(WRITE)).andExpect(status().isOk()).andExpect(content().json(response));
        selectionUpdate(MEMBER, STORE, memberDraft, List.of(WRITE)).andExpect(status().isConflict());
        var newMemberRef = new DraftImageCandidateLedger.DraftRef(memberDraft.contentId(), 2,
                json.readTree(response).at("/data/draft/contentHash").asText());
        selectionUpdate(MEMBER, STORE, newMemberRef, List.of(WRITE)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.state").value("CURRENT"));
        assertThat(count("marketing_workflow_draft_revision")).isEqualTo(4);
        assertThat(count("marketing_workflow_draft_approval")).isZero();
        for (var draft : List.of(ownerDraft, memberDraft)) {
            // 跟版只追加自身工作稿；房源事实及旧素材摘要保持原值，不继承待审。
            var oldReview = "/marketing/draft-images/drafts/" + draft.contentId() + "/reviews/1/" + hash;
            long owner = draft == ownerDraft ? OWNER : MEMBER;
            call("GET", oldReview + "/image-state", owner, STORE, reviewPermission, MediaType.APPLICATION_JSON, EMPTY)
                    .andExpect(status().isNotFound());
        }
        var draftViews = jdbc.queryForList("SELECT draft_json FROM marketing_workflow_draft_revision", String.class);
        for (var view : draftViews) assertThat(json.readTree(view).path("listingSnapshot")).isEqualTo(listing);
        assertThat(jdbc.queryForList("SELECT selected_image_revision FROM marketing_draft_image_selection", Long.class))
                .containsExactlyInAnyOrder(1L, 1L, 2L, 2L);

        byte[] next = png(0x2aaaba);
        save(path, second, next, OWNER).andExpect(status().isOk());
        publish(path, new ImageRef(first.imageUuid(), 3, hash(next)), OWNER).andExpect(status().isOk());
        refresh(MEMBER, STORE, memberDraft, List.of(WRITE)).andExpect(status().isConflict());
        scope(path, "OWNER", OWNER, STORE).andExpect(status().isOk());
        selectionUpdate(MEMBER, STORE, newMemberRef, List.of(WRITE)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.state").value("UNAVAILABLE"))
                .andExpect(jsonPath("$.data.currentAssets").isEmpty());
        refresh(MEMBER, STORE, memberDraft, List.of(WRITE)).andExpect(status().isForbidden());
        assertThat(count("marketing_workflow_draft_revision")).isEqualTo(4);
        assertThat(count("marketing_draft_image_selection")).isEqualTo(4);
    }

    private ResultActions selectionUpdate(long actor, Map<String, Long> scope, DraftImageCandidateLedger.DraftRef draft,
                                          List<String> operations) throws Exception {
        String path = "/marketing/draft-images/drafts/" + draft.contentId() + "/selection-update?revision="
                + draft.revision() + "&contentHash=" + draft.contentHash();
        return call("GET", path, actor, scope, operations, MediaType.APPLICATION_JSON, EMPTY);
    }

    private ResultActions refresh(long actor, Map<String, Long> scope, DraftImageCandidateLedger.DraftRef draft,
                                  List<String> operations) throws Exception {
        return call("POST", "/marketing/draft-images/selections/refresh", actor, scope, operations, MediaType.APPLICATION_JSON,
                json.writeValueAsBytes(new DraftImageController.Refresh(draft)));
    }

    private ResultActions select(long actor, Map<String, Long> scope, String id, String hash, ImageRef image) throws Exception {
        var draft = new DraftImageCandidateLedger.DraftRef(id, 1, hash);
        var input = new DraftImageController.Selection(draft, image);
        return call("POST", "/marketing/draft-images/selections", actor, scope, List.of(WRITE), MediaType.APPLICATION_JSON,
                json.writeValueAsBytes(input));
    }

    @Test
    void permissionAndExactScopeAreCheckedForEveryUseWithoutLegacyFallback() throws Exception {
        var path = BASE + "/" + first.imageUuid();
        publish(path, first, OWNER).andExpect(status().isOk());
        scope(path, "STORE", OWNER, LEGACY_ONLY).andExpect(status().isForbidden());
        scope(path, "COMPANY", OWNER, LEGACY_ONLY).andExpect(status().isForbidden());
        scope(path, "COMPANY", OWNER, STORE).andExpect(status().isOk());
        scope(path, "STORE", MEMBER, STORE).andExpect(status().isForbidden());
        get(path, MEMBER, OTHER_STORE).andExpect(status().isOk());
        get(path, MEMBER, OTHER_COMPANY).andExpect(status().isNotFound());
        get(path, MEMBER, LEGACY_ONLY).andExpect(status().isNotFound());
        get(BASE + "?limit=1", MEMBER, OTHER_STORE).andExpect(jsonPath("$.data.length()").value(1));
        get(BASE + "?after=" + first.imageUuid(), MEMBER, OTHER_STORE).andExpect(jsonPath("$.data.length()").value(0));
        call("GET", exact(path, first), MEMBER, STORE, List.of(), MediaType.APPLICATION_JSON, EMPTY)
                .andExpect(status().isForbidden());
        mvc.perform(request(HttpMethod.GET, URI.create(exact(path, first))).header("X-User-Id", OWNER))
                .andExpect(status().isUnauthorized());
        scope(path, "STORE", OWNER, STORE).andExpect(status().isOk());
        get(path, MEMBER, OTHER_STORE).andExpect(status().isNotFound());
        get(path, MEMBER, STORE).andExpect(status().isOk());
        scope(path, "OWNER", OWNER, Map.of()).andExpect(status().isOk());
        get(path, MEMBER, STORE).andExpect(status().isNotFound());
        get(exact(path, first), MEMBER, STORE).andExpect(status().isNotFound());
        get(BASE, MEMBER, STORE).andExpect(jsonPath("$.data.length()").value(0));
        get(path, OWNER, Map.of()).andExpect(status().isOk());
        verifyNoInteractions(generatedSource);
    }

    @Test
    void originalInventoryIncludesUnusedUnpublishedAndUnsharedAssetsWithoutGrantingSharedUsersPrivateHead() throws Exception {
        var unpublished = seed(new ImageRef(UUID.randomUUID(), 1, hash(png(0x11c49e))), OWNER);
        var shared = seed(new ImageRef(UUID.randomUUID(), 1, hash(png(0x22c49e))), OWNER);
        var foreign = seed(new ImageRef(UUID.randomUUID(), 1, hash(png(0x33c49e))), MEMBER);
        jdbc.execute("ALTER TABLE marketing_draft_image_batch ADD COLUMN draft_revision_no BIGINT");
        jdbc.execute("ALTER TABLE marketing_draft_image_batch ADD COLUMN draft_content_hash CHAR(64)");
        var work = new MarketingDraftJdbcStore(jdbc, json);
        String draft = "mwd-" + UUID.randomUUID(), draftHash = "a".repeat(64);
        work.newDraft(draft, OWNER);
        work.revision(draft, 1, draftHash, json.createObjectNode(), json.createObjectNode(), Instant.now());
        jdbc.update("""
                UPDATE marketing_draft_image_batch SET draft_content_id=?,draft_revision_no=1,draft_content_hash=?
                WHERE batch_id=(SELECT batch_id FROM marketing_draft_image_success WHERE image_uuid=?)
                """, draft, draftHash, unpublished.imageUuid().toString());
        jdbc.update("INSERT INTO marketing_draft_image_batch(batch_id,owner_user_id,listing_id) VALUES (?,?,?)",
                UUID.randomUUID().toString(), OWNER, 21); // no success, so no original asset
        publish(BASE + "/" + first.imageUuid(), first, OWNER).andExpect(status().isOk()); // owner-only, unused
        var edited = png(0x55aaee);
        save(BASE + "/" + first.imageUuid(), first, edited, OWNER).andExpect(status().isOk());
        publish(BASE + "/" + shared.imageUuid(), shared, OWNER).andExpect(status().isOk());
        scope(BASE + "/" + shared.imageUuid(), "STORE", OWNER, STORE).andExpect(status().isOk());
        get(BASE + "/" + shared.imageUuid(), MEMBER, STORE).andExpect(status().isOk());

        String path = BASE + "/owned-originals";
        String counts = originalInventoryCounts();
        var firstPage = get(path + "?limit=1", OWNER, Map.of()).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store")).andExpect(jsonPath("$.data.items.length()").value(1))
                .andReturn().getResponse().getContentAsString();
        var data = json.readTree(firstPage).path("data");
        var tail = get(path + "?after=" + data.path("nextAfter").textValue(), OWNER, STORE).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(2)).andReturn().getResponse().getContentAsString();
        var rows = java.util.stream.Stream.concat(data.path("items").valueStream(),
                json.readTree(tail).at("/data/items").valueStream()).toList();
        assertThat(rows).extracting(row -> row.at("/authoringHead/imageUuid").textValue())
                .containsExactlyInAnyOrder(first.imageUuid().toString(), unpublished.imageUuid().toString(), shared.imageUuid().toString());
        assertThat(rows).filteredOn(row -> unpublished.imageUuid().toString().equals(row.at("/authoringHead/imageUuid").textValue()))
                .singleElement().satisfies(row -> {
                    assertThat(row.path("sourceKind").asText()).isEqualTo("DRAFT_BOUND");
                    assertThat(row.path("publication").isNull()).isTrue();
                });
        assertThat(rows).filteredOn(row -> first.imageUuid().toString().equals(row.at("/authoringHead/imageUuid").textValue()))
                .singleElement().satisfies(row -> {
                    assertThat(row.at("/publication/version").asLong()).isEqualTo(1);
                    assertThat(row.at("/authoringHead/version").asLong()).isEqualTo(2);
                    assertThat(row.at("/authoringHead/contentHash").asText()).isEqualTo(hash(edited));
                    assertThat(row.path("creatorUserId").asText()).isEqualTo(Long.toString(OWNER));
                });
        get(path, MEMBER, STORE).andExpect(status().isOk()).andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].authoringHead.imageUuid").value(foreign.imageUuid().toString()));
        call("GET", path, OWNER, STORE, List.of(), MediaType.APPLICATION_JSON, EMPTY).andExpect(status().isForbidden());
        get(path + "?limit=51", OWNER, STORE).andExpect(status().isBadRequest());
        get(path + "?limit=1", OWNER, Map.of()).andExpect(status().isOk()).andExpect(content().json(firstPage));
        assertThat(originalInventoryCounts()).isEqualTo(counts);
    }

    @Test
    void signedNativeThreeRegistryOriginsBindHrPrivateLibraryWithoutOldInference() throws Exception {
        jdbc.execute("ALTER TABLE marketing_draft_image_batch ADD COLUMN draft_revision_no BIGINT NULL");
        jdbc.execute("ALTER TABLE marketing_draft_image_batch ADD COLUMN draft_content_hash CHAR(64) NULL");
        jdbc.execute("ALTER TABLE marketing_draft_image_batch ADD COLUMN created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)");
        jdbc.execute("ALTER TABLE marketing_draft_image_success ADD COLUMN recorded_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)");
        var files=Path.of("../scripts/verification/fixtures");
        for(var name:List.of("marketing-hr-media-origin.sql","marketing-hr-handoff-ingress.sql","marketing-hr-private-import-origin.sql","marketing-hr-private-import-manager.sql")){
            String ddl=Files.readString(files.resolve(name)).replace(" CHARACTER SET ascii COLLATE ascii_bin","")
                    .replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin","").replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4","")
                    .replace(" ENGINE=InnoDB","").replaceFirst("(?m),\\s*KEY ix_mhpio_author\\([^\\n]+\\)","");
            for(var stmt:ddl.split(";\\s*\\n"))if(!stmt.isBlank())jdbc.execute(stmt);
        }
        var env=new org.springframework.mock.env.MockEnvironment().withProperty("server.address","127.0.0.1")
                .withProperty("handoff.hr-rehearsal.company-id","11");
        var sources=new MarketingHrMediaOrigin(jdbc,env);
        candidateFixture.bindHrMediaOrigin(sources);derivativeFixture.bindHrMediaOrigin(sources);
        library.bindHrPrivateImportOrigin(new MarketingHrPrivateImportOrigin(jdbc,env));
        var actor=Map.of("COMPANY",11L,"ORG_STORE",111L,"STORE",311L,"BROKER",81L);
        var batch=responseText(call("POST","/marketing/draft-images/batches",MEMBER,actor,List.of(WRITE),MediaType.APPLICATION_JSON,
                "{\"listingId\":21}".getBytes(StandardCharsets.UTF_8)),"/data/batchId");
        var workerImage=new com.bkanent.common.model.MediaImageFact(UUID.randomUUID().toString(),UUID.randomUUID().toString(),1,"6".repeat(64));
        var worker=new com.bkanent.common.model.MediaImageEvidence(batch,Long.toString(MEMBER),21,System.currentTimeMillis(),workerImage,"hr-media-test",null)
                .sign(workerFixture.getPrivate());
        var workerBody=json.writeValueAsBytes(worker);
        String evidencePath="/marketing/draft-images/evidence";
        call("POST",evidencePath,MEMBER,actor,List.of(WRITE),MediaType.APPLICATION_JSON,workerBody).andExpect(status().isOk());
        var moved=Map.of("COMPANY",11L,"ORG_STORE",222L,"STORE",322L,"BROKER",81L);
        call("POST",evidencePath,MEMBER,moved,List.of(WRITE),MediaType.APPLICATION_JSON,workerBody).andExpect(status().isOk());
        assertThat(count("marketing_hr_image_batch_origin")).isOne();
        assertThat(count("marketing_hr_image_origin")).isOne();
        var generatedActor=jdbc.queryForMap("SELECT author_user,original_store FROM marketing_hr_image_origin WHERE image_uuid=?",workerImage.imageUuid());
        assertThat(generatedActor.get("author_user")).isEqualTo(MEMBER);
        assertThat(generatedActor.get("original_store")).isEqualTo(111L);
        String imagePath=BASE+"/"+first.imageUuid();
        publish(imagePath,first,OWNER).andExpect(status().isOk());
        scope(imagePath,"STORE",OWNER,STORE).andExpect(status().isOk());
        String use="本店培训";
        String grant=directGrant("/marketing/draft-images/derivative-applications","hr-material-signed-grant",MEMBER,
                json.createObjectNode().put("sourceImageUuid",first.imageUuid().toString()).put("requestedUse",use),json.createObjectNode().put("decision","APPROVE"));
        String dp="/marketing/draft-images/derivative-drafts";
        var derivativePath=org.springframework.web.util.UriComponentsBuilder.fromPath(dp+"/requests/hr-material-derived")
                .queryParam("sourceUuid",first.imageUuid()).queryParam("sourceRevision",first.version()).queryParam("sourceHash",first.contentHash())
                .queryParam("grantId",grant).queryParam("requestedUse",use).build().encode().toUriString();
        byte[] derivativeBytes=png(0x135a81);
        String derivative=responseText(call("PUT",derivativePath,MEMBER,actor,List.of(WRITE),MediaType.IMAGE_PNG,derivativeBytes),"/data/image/imageUuid");
        call("PUT",derivativePath,MEMBER,actor,List.of(WRITE),MediaType.IMAGE_PNG,derivativeBytes).andExpect(status().isOk());
        call("POST",BASE+"/imports?requestId=hr-library-private",MEMBER,actor,List.of(WRITE),MediaType.IMAGE_PNG,png(0x025971))
                .andExpect(status().isOk());
        assertThat(count("marketing_hr_image_origin")).isEqualTo(2);
        assertThat(count("marketing_hr_private_import_origin")).isOne();
        var target=com.bkanent.marketing.handoff.MarketingHrNativeLibraryFixture.caseFixture(jdbc,MEMBER,9);
        var before=com.bkanent.marketing.handoff.MarketingHrNativeLibraryFixture.all(jdbc,target);
        save(BASE+"/"+workerImage.imageUuid(),new ImageRef(UUID.fromString(workerImage.imageUuid()),1,workerImage.sha256()),png(0x772241),MEMBER)
                .andExpect(status().isOk());
        var after=com.bkanent.marketing.handoff.MarketingHrNativeLibraryFixture.all(jdbc,target);
        assertThat(after.stream().map(x->x.opaqueRef()).toList()).isEqualTo(before.stream().map(x->x.opaqueRef()).toList());
        assertThat(after.stream().filter(x->!before.contains(x)).count()).isEqualTo(1);
        seed(new ImageRef(UUID.randomUUID(),1,hash(png(0xffcc52))),MEMBER);
        com.bkanent.marketing.handoff.MarketingHrNativeLibraryFixture.unknown(jdbc,target,1);
        assertThat(count("marketing_root_derivative_publication")).isZero();
        assertThat(count("marketing_hr_private_import_manager")).isZero();
        assertThat(count("marketing_derivative_root_grant")).isOne();
        System.out.println("HR_MARKETING_THREE_NATIVE_LIBRARY_SIGNED_WRITES_ORIGINAL_STORE_LEGACY_UNKNOWN_OK");
    }

    @Test
    void combinedHandoffInventoryCountsUnusedPrivateAssetsOnceAndRetainsSeparateVersions() throws Exception {
        String source = BASE + "/" + first.imageUuid();
        publish(source, first, OWNER).andExpect(status().isOk());
        scope(source, "STORE", OWNER, STORE).andExpect(status().isOk());
        var privateOriginal = seed(new ImageRef(UUID.randomUUID(), 1, hash(png(0x123141))), MEMBER);
        jdbc.update("INSERT INTO marketing_draft_image_batch(batch_id,owner_user_id,listing_id) VALUES (?,?,?)",
                UUID.randomUUID().toString(), MEMBER, 21);
        String applications = "/marketing/draft-images/derivative-applications";
        String drafts = "/marketing/draft-images/derivative-drafts";
        String use = "本店培训";
        String grant = directGrant(applications, "handoff-material-grant", MEMBER,
                json.createObjectNode().put("sourceImageUuid", first.imageUuid().toString()).put("requestedUse", use),
                json.createObjectNode().put("decision", "APPROVE"));
        byte[] original = png(0x123556);
        var firstDerivative = responseText(derivativeCreate(drafts, "inventory-derivative-one", MEMBER, first, grant, use, original),
                "/data/image/imageUuid");
        var secondDerivative = responseText(derivativeCreate(drafts, "inventory-derivative-two", MEMBER, first, grant, use, original),
                "/data/image/imageUuid");

        String endpoint = BASE + "/handoff-inventory";
        var page = ownedMaterials(endpoint + "?limit=1", MEMBER);
        assertThat(page.path("scope").asText()).isEqualTo("OWNED_IMAGE_REGISTRIES_CURRENT_VIEW");
        assertThat(page.path("hasMore").asBoolean()).isTrue();
        assertThat(page.path("items").size()).isEqualTo(1);
        var firstRow = page.at("/items/0");
        String item = firstRow.path("imageUuid").asText();
        String cursor = page.path("nextAfter").asText();
        assertThat(firstRow.path("kind").asText()).isEqualTo("DERIVATIVE");
        assertThat(cursor).isEqualTo("DERIVATIVE:" + item);
        assertThat(firstRow.has("published")).isFalse();

        // 上页的衍生图变为已发布并编辑，原游标身份不变，续页仍不重复。
        var confirm = json.createObjectNode().put("version", 1).put("contentHash", hash(original)).put("title", "内部培训");
        derivativePut("/marketing/draft-images/derivative-publications/" + item, MEMBER, STORE, confirm)
                .andExpect(status().isOk());
        byte[] edition = png(0x6632c1);
        call("PUT", drafts + "/" + item + "/edit-requests/correct?expectedVersion=1&expectedHash=" + hash(original),
                MEMBER, STORE, List.of(WRITE), MediaType.IMAGE_PNG, edition).andExpect(status().isOk());
        String state = originalInventoryCounts() + ":" + count("marketing_root_derivative_publication")
                + ":" + count("marketing_root_derivative_edit") + ":" + count("marketing_draft_image_share");
        var tail = ownedMaterials(endpoint + "?after=" + cursor + "&limit=2", MEMBER);
        assertThat(tail.path("items").size()).isEqualTo(2);
        assertThat(tail.path("hasMore").asBoolean()).isFalse();
        assertThat(tail.has("nextAfter")).isFalse();
        assertThat(tail.path("items").valueStream().map(row -> row.path("imageUuid").asText()).toList())
                .containsExactly(item.equals(firstDerivative) ? secondDerivative : firstDerivative, privateOriginal.imageUuid().toString());
        assertThat(tail.at("/items/1/authoringHead/version").asInt()).isEqualTo(1);
        assertThat(tail.at("/items/1").has("published")).isFalse();

        var refreshed = ownedMaterials(endpoint + "?limit=1", MEMBER);
        assertThat(refreshed.path("nextAfter").asText()).isEqualTo(cursor);
        assertThat(refreshed.at("/items/0/authoringHead/version").asInt()).isEqualTo(2);
        assertThat(refreshed.at("/items/0/authoringHead/contentHash").asText()).isEqualTo(hash(edition));
        assertThat(refreshed.at("/items/0/published/version").asInt()).isEqualTo(1);
        assertThat(refreshed.at("/items/0/published/contentHash").asText()).isEqualTo(hash(original));
        assertThat(refreshed.at("/items/0").size()).isEqualTo(5);
        assertThat(refreshed.toString()).doesNotContain("creator", "owner", "sourceUuid", "preview", "grant");
        assertThat(ownedMaterials(endpoint, OWNER).path("items").size()).isEqualTo(1);
        assertThat(ownedMaterials(endpoint, OWNER).at("/items/0/imageUuid").asText()).isEqualTo(first.imageUuid().toString());
        assertThat(ownedMaterials(endpoint, 9).path("items").isEmpty()).isTrue();
        assertThat(ownedMaterials(endpoint + "?after=" + tail.at("/items/1/inventoryRef").asText(), MEMBER).path("items").isEmpty()).isTrue();
        call("GET", endpoint, MEMBER, STORE, List.of(), MediaType.APPLICATION_JSON, EMPTY).andExpect(status().isForbidden());
        get(endpoint + "?after=" + item, MEMBER, STORE).andExpect(status().isBadRequest());
        get(endpoint + "?limit=51", MEMBER, STORE).andExpect(status().isBadRequest());
        assertThat(state).isEqualTo(originalInventoryCounts() + ":" + count("marketing_root_derivative_publication")
                + ":" + count("marketing_root_derivative_edit") + ":" + count("marketing_draft_image_share"));
    }

    @Test
    void combinedInventoryFailsClosedWhenDerivativeRegistryIsUnavailable() throws Exception {
        jdbc.execute("ALTER TABLE marketing_root_derivative_edit RENAME TO unavailable_root_derivative_edit");
        get(BASE + "/handoff-inventory", OWNER, STORE).andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Cache-Control", "no-store")).andExpect(jsonPath("$.data.items").doesNotExist());
        get(BASE + "/owned-originals", OWNER, STORE).andExpect(status().isOk()).andExpect(jsonPath("$.data.items.length()").value(1));
    }

    private com.fasterxml.jackson.databind.JsonNode ownedMaterials(String path, long actor) throws Exception {
        return json.readTree(get(path, actor, STORE).andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andReturn().getResponse().getContentAsString()).path("data");
    }

    private String originalInventoryCounts() {
        return count("marketing_draft_image_success") + ":" + count("marketing_draft_image_edit") + ":"
                + count("marketing_draft_image_publication") + ":" + count("marketing_draft_image_selection");
    }

    @Test
    void firstPublicationCanBeEditedButInvalidOrOversizedPngCannotAdvanceTheHead() throws Exception {
        var path = BASE + "/" + first.imageUuid();
        byte[] valid = png(0x220000);
        byte[] outOfBounds = valid.clone();
        ByteBuffer.wrap(outOfBounds).putInt(16, 4097);
        byte[][] invalid = {"not png".getBytes(StandardCharsets.UTF_8), Arrays.copyOf(valid, valid.length - 1),
                Arrays.copyOf(valid, valid.length + 1), outOfBounds, new byte[AuthzContract.MAX_BODY_BYTES + 1]};
        for (byte[] bytes : invalid) save(path, first, bytes, OWNER).andExpect(status().isBadRequest());
        assertThat(count("marketing_draft_image_edit")).isZero();
        scope(path, "STORE", OWNER, STORE).andExpect(status().isForbidden());
        save(path, first, valid, OWNER).andExpect(status().isOk());
        var second = new ImageRef(first.imageUuid(), 2, hash(valid));
        get(BASE, OWNER, STORE).andExpect(jsonPath("$.data.length()").value(0));
        get(exact(path, second), OWNER, STORE).andExpect(status().isNotFound());
        publish(path, second, OWNER).andExpect(status().isOk());
        get(exact(path, second), OWNER, STORE).andExpect(content().bytes(valid));
        assertThat(count("marketing_draft_image_publication_history")).isZero();
        assertThat(count("marketing_draft_image_edit_content")).isOne();
    }

    @Test
    void concurrentExactHeadEditsHaveOnlyOneWinnerAndRetainExactBytes() throws Exception {
        var path = BASE + "/" + first.imageUuid();
        var ready = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        var red = png(0xff0000);
        var yellow = png(0xffff00);
        try {
            var a = pool.submit(() -> {
                ready.await();
                return save(path, first, red, OWNER).andReturn().getResponse().getStatus();
            });
            var b = pool.submit(() -> {
                ready.await();
                return save(path, first, yellow, OWNER).andReturn().getResponse().getStatus();
            });
            ready.countDown();
            int aStatus = a.get(10, TimeUnit.SECONDS);
            assertThat(List.of(aStatus, b.get(10, TimeUnit.SECONDS))).containsExactlyInAnyOrder(200, 409);
            byte[] winner = aStatus == 200 ? red : yellow;
            var exact = new ImageRef(first.imageUuid(), 2, hash(winner));
            assertThat(count("marketing_draft_image_edit")).isOne();
            assertThat(count("marketing_draft_image_edit_content")).isOne();
            get(exact(path + "/draft", exact), OWNER, STORE).andExpect(content().bytes(winner));
            var third = new ImageRef(first.imageUuid(), 3, hash(red));
            save(path, exact, red, OWNER).andExpect(status().isOk());
            publish(path, exact, OWNER).andExpect(status().isConflict());
            publish(path, third, OWNER).andExpect(status().isOk());
            assertThat(jdbc.queryForObject("SELECT png_bytes FROM marketing_draft_image_edit_content WHERE image_revision=2", byte[].class))
                    .containsExactly(winner);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void signedForwardWorkGrantSurvivesRealSameUuidUpgradeAndRevocationDoesNotChangeHistory() throws Exception {
        installWorkGrantAuthoritySchema();
        var media = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var manager = new DataSourceTransactionManager(source);
        var attrs = new AnnotationTransactionAttributeSource();
        var grantProxy = new ProxyFactory(new com.bkanent.marketing.campaign.PublicationWorkGrantService(jdbc));
        grantProxy.addAdvice(new TransactionInterceptor(manager, attrs));
        var grants = (com.bkanent.marketing.campaign.PublicationWorkGrantService) grantProxy.getProxy();
        var drafts = new MarketingDraftJdbcStore(jdbc, json);
        var ledger = new DraftImageCandidateLedger(jdbc, drafts, java.time.Clock.systemUTC(), "media-work", media.getPublic());
        ledger.usePublicationWorkGrants(grants);
        var ledgerProxy = new ProxyFactory(ledger);
        ledgerProxy.addAdvice(new TransactionInterceptor(manager, attrs));
        var filters = new AuthzIngressFilter("/marketing", SERVICE, AuthzContract.MAX_BODY_BYTES,
                Map.of(KEY, ServiceIdentityCrypto.encodePublicKey(authority.getPublic())));
        mvc = MockMvcBuilders.standaloneSetup(new DraftImageLibraryController(library),
                new DraftImageController((DraftImageCandidateLedger) ledgerProxy.getProxy(), null, null),
                new com.bkanent.marketing.campaign.PublicationWorkGrantController(grants))
                .setControllerAdvice(new com.bkanent.common.authz.AuthzRestExceptionHandler()).addFilters(filters).build();
        String batch = responseText(call("POST", "/marketing/draft-images/batches", OWNER, STORE, List.of(WRITE),
                MediaType.APPLICATION_JSON, json.writeValueAsBytes(Map.of("listingId", 21))), "/data/batchId");
        byte[] original = png(0x8a8811);
        var image = new ImageRef(UUID.randomUUID(), 1, hash(original));
        var fact = new com.bkanent.common.model.MediaImageFact(UUID.randomUUID().toString(), image.imageUuid().toString(),
                1, image.contentHash());
        var worker = new com.bkanent.common.model.MediaImageEvidence(batch, Long.toString(OWNER), 21,
                Instant.now().toEpochMilli(), fact, "media-work", null).sign(media.getPrivate());
        byte[] workerWire = json.writeValueAsBytes(worker);
        for (int i = 0; i < 2; i++) call("POST", "/marketing/draft-images/evidence", OWNER, STORE, List.of(WRITE),
                MediaType.APPLICATION_JSON, workerWire).andExpect(status().isOk());
        assertThat(count("marketing_publication_original_authority")).isOne();
        when(generatedSource.readSource(image)).thenReturn(original);

        String imagePath = BASE + "/" + image.imageUuid();
        String root = imagePath + "/publication-grants";
        String request = root + "/requests/" + UUID.randomUUID();
        var input = json.createObjectNode().put("granteeUserId", Long.toString(MEMBER)).put("channel", "XIAOHONGSHU")
                .put("purposeNote", "仅留一段用途说明").putNull("expiresAt");
        grantRequest(request, OWNER, STORE, input).andExpect(status().isForbidden());
        publish(imagePath, image, OWNER).andExpect(status().isOk());
        grantRequest(request, MEMBER, STORE, input.deepCopy().put("granteeUserId", "9")).andExpect(status().isForbidden());
        grantRequest(request, OWNER, OTHER_COMPANY, input).andExpect(status().isForbidden());
        grantRequest(request, OWNER, LEGACY_ONLY, input).andExpect(status().isForbidden());
        call("PUT", request, OWNER, STORE, List.of(), MediaType.APPLICATION_JSON, json.writeValueAsBytes(input))
                .andExpect(status().isForbidden());
        grantRequest(request, OWNER, STORE, input.deepCopy().put("channel", "ON_SITE")).andExpect(status().isBadRequest());
        grantRequest(request, OWNER, STORE, input.deepCopy().put("granteeUserId", Long.toString(OWNER)))
                .andExpect(status().isBadRequest());
        String evergreen = responseText(grantRequest(request, OWNER, STORE, input), "/data/grantId");
        assertThat(responseText(grantRequest(request, OWNER, STORE, input), "/data/grantId")).isEqualTo(evergreen);
        grantRequest(request, OWNER, STORE, input.deepCopy().put("purposeNote", "不能覆盖既有请求"))
                .andExpect(status().isConflict());
        String read = root + "/" + evergreen + "?channel=XIAOHONGSHU";
        get(read, MEMBER, STORE).andExpect(status().isOk()).andExpect(jsonPath("$.data.grantId").value(evergreen))
                .andExpect(jsonPath("$.data.expiresAt").doesNotExist());
        get(read, 9L, STORE).andExpect(status().isForbidden());
        get(read, MEMBER, OTHER_COMPANY).andExpect(status().isForbidden());
        get(root + "/" + evergreen + "?channel=ON_SITE", MEMBER, STORE).andExpect(status().isForbidden());
        get(imagePath, MEMBER, STORE).andExpect(status().isNotFound()); // 营销授权不改变图库可见性。

        byte[] edited = png(0x3da991);
        var v2 = new ImageRef(image.imageUuid(), 2, hash(edited));
        save(imagePath, image, edited, OWNER).andExpect(status().isOk());
        publish(imagePath, v2, OWNER).andExpect(status().isOk());
        get(exact(imagePath, v2), OWNER, STORE).andExpect(content().bytes(edited));
        for (int i = 0; i < 2; i++) get(read, MEMBER, STORE).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.workUuid").value(image.imageUuid().toString()));
        assertThat(count("marketing_publication_work_grant")).isOne();
        assertThat(jdbc.queryForObject("""
                SELECT image_hash FROM marketing_draft_image_publication_history WHERE image_uuid=? AND image_revision=1
                """, String.class, image.imageUuid().toString())).isEqualTo(image.contentHash());

        var expiry = Instant.now().plusSeconds(120).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        String finite = responseText(grantRequest(root + "/requests/" + UUID.randomUUID(), OWNER, STORE,
                input.deepCopy().put("expiresAt", expiry.toString())), "/data/grantId");
        var workLedger = new com.bkanent.marketing.campaign.PublicationWorkGrantLedger(jdbc);
        assertThat(workLedger.findActive(UUID.fromString(finite), 11, MEMBER, image.imageUuid(),
                "XIAOHONGSHU", expiry.minusMillis(1))).isPresent();
        assertThat(workLedger.findActive(UUID.fromString(finite), 11, MEMBER, image.imageUuid(),
                "XIAOHONGSHU", expiry)).isEmpty();
        grantRequest(root + "/requests/" + UUID.randomUUID(), OWNER, STORE,
                input.deepCopy().put("expiresAt", "2000-01-01T00:00:00Z")).andExpect(status().isBadRequest());

        String legacyPath = BASE + "/" + first.imageUuid();
        publish(legacyPath, first, OWNER).andExpect(status().isOk());
        grantRequest(legacyPath + "/publication-grants/requests/" + UUID.randomUUID(), OWNER, STORE, input)
                .andExpect(status().isForbidden());
        var issued = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        UUID old = workLedger.recordApproval(new com.bkanent.marketing.campaign.PublicationWorkGrantLedger.Approval(
                11, OWNER, MEMBER, image.imageUuid(), "XIAOHONGSHU", issued, issued, null, "不可迁移的旧行"));
        get(root + "/" + old + "?channel=XIAOHONGSHU", MEMBER, STORE).andExpect(status().isForbidden());
        revokeWorkGrant(root + "/" + old + "/revocation", OWNER).andExpect(status().isForbidden());
        get(legacyPath + "/publication-grants/" + evergreen + "?channel=XIAOHONGSHU", MEMBER, STORE)
                .andExpect(status().isForbidden());

        String retract = root + "/" + evergreen + "/revocation";
        revokeWorkGrant(retract, MEMBER).andExpect(status().isForbidden());
        String receipt = revokeWorkGrant(retract, OWNER).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        revokeWorkGrant(retract, OWNER).andExpect(status().isOk()).andExpect(content().json(receipt));
        assertThat(responseText(grantRequest(request, OWNER, STORE, input), "/data/grantId")).isEqualTo(evergreen);
        get(read, MEMBER, STORE).andExpect(status().isForbidden());
        get(root + "/" + finite + "?channel=XIAOHONGSHU", MEMBER, STORE).andExpect(status().isOk());
        assertThat(count("marketing_publication_work_grant_proof")).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_work_grant WHERE grant_id=? AND revoked_at_ms IS NULL",
                Integer.class, old.toString())).isOne();
        assertThat(jdbc.queryForObject("SELECT revoked_by_user_id FROM marketing_publication_work_grant_proof WHERE grant_id=?",
                Long.class, evergreen)).isEqualTo(OWNER);
        System.out.println("SIGNED_FORWARD_WORK_GRANT_REAL_V2_REPEAT_USER_CHANNEL_REVOKE_LEGACY_UNCHANGED_OK");
    }

    private void installWorkGrantAuthoritySchema() throws Exception {
        jdbc.execute("ALTER TABLE marketing_draft_image_batch ADD COLUMN draft_revision_no BIGINT");
        jdbc.execute("ALTER TABLE marketing_draft_image_batch ADD COLUMN draft_content_hash CHAR(64)");
        jdbc.execute("ALTER TABLE marketing_draft_image_batch ADD COLUMN created_at TIMESTAMP");
        jdbc.execute("ALTER TABLE marketing_draft_image_success ADD COLUMN recorded_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)");
        new ResourceDatabasePopulator(new org.springframework.core.io.ClassPathResource(
                "campaign/publication-work-grant-fixture.sql")).execute(source);
        Path path = Path.of("sql/migrations/20261222_marketing_publication_work_grant_authority.sql");
        if (!Files.isRegularFile(path)) path = Path.of("..").resolve(path);
        // 仅转换 H2 不支持的字符集/引擎声明，保留正式表的键与约束。
        applyWorkGrantFixture(Files.readString(path));
        String managed = Files.readString(path.resolveSibling("20261222_marketing_hr_case_storage.sql"));
        for (String table : List.of("marketing_hr_handoff_request","marketing_hr_case_version",
                "marketing_hr_image_batch_origin","marketing_hr_image_origin","marketing_hr_direct_source_responsibility")) {
            var ddl = java.util.regex.Pattern.compile("(?s)CREATE TABLE IF NOT EXISTS "+table+" \\(.*?;").matcher(managed);
            assertThat(ddl.find()).isTrue();
            applyWorkGrantFixture(ddl.group());
        }
    }

    private void applyWorkGrantFixture(String sql) {
        String ddl = sql.replace(" CHARACTER SET ascii COLLATE ascii_bin","")
                .replaceAll(" ENGINE=InnoDB(?: DEFAULT CHARSET=utf8mb4(?: COLLATE=utf8mb4_bin)?)?","");
        new ResourceDatabasePopulator(new org.springframework.core.io.ByteArrayResource(
                ddl.getBytes(StandardCharsets.UTF_8))).execute(source);
    }

    @Test
    void signedHistoricalRootAndDerivativeGrantsUseOnlyExistingOwnershipSources() throws Exception {
        installWorkGrantAuthoritySchema();
        var env = new org.springframework.mock.env.MockEnvironment().withProperty("server.address","127.0.0.1")
                .withProperty("handoff.hr-rehearsal.company-id","11");
        // 原生成路径只开既有签名来源生产者，不开启 2800 权属回调或伪造 HR 完成。
        candidateFixture.bindHrMediaOrigin(new MarketingHrMediaOrigin(jdbc,env));
        var manager = new DataSourceTransactionManager(source);
        var attrs = new AnnotationTransactionAttributeSource();
        var workService = new com.bkanent.marketing.campaign.PublicationWorkGrantService(jdbc);
        workService.bindDerivativeLineage(grantService);
        var grantProxy = new ProxyFactory(workService);
        grantProxy.addAdvice(new TransactionInterceptor(manager,attrs));
        var workGrants = (com.bkanent.marketing.campaign.PublicationWorkGrantService)grantProxy.getProxy();
        var publications = new ProxyFactory(new RootDerivativePublicationService(jdbc,grantService,derivativeFixture));
        publications.addAdvice(new TransactionInterceptor(manager,attrs));
        var filters = new AuthzIngressFilter("/marketing",SERVICE,AuthzContract.MAX_BODY_BYTES,
                Map.of(KEY,ServiceIdentityCrypto.encodePublicKey(authority.getPublic())));
        mvc = MockMvcBuilders.standaloneSetup(new DraftImageLibraryController(library),
                new DraftImageController(candidateFixture,null,null),new RootDerivativeGrantController(grantService),
                new RootDerivativeDraftController(derivativeFixture),
                new RootDerivativePublicationController((RootDerivativePublicationService)publications.getProxy()),
                new com.bkanent.marketing.campaign.PublicationWorkGrantController(workGrants))
                .setControllerAdvice(new com.bkanent.common.authz.AuthzRestExceptionHandler()).addFilters(filters).build();

        var originalAuth = Map.of("COMPANY",11L,"ORG_STORE",111L,"STORE",311L,"BROKER",71L);
        var batch = responseText(call("POST","/marketing/draft-images/batches",OWNER,originalAuth,List.of(WRITE),
                MediaType.APPLICATION_JSON,json.writeValueAsBytes(Map.of("listingId",21))),"/data/batchId");
        byte[] generated = png(0x458711);
        var root = new ImageRef(UUID.randomUUID(),1,hash(generated));
        var fact = new com.bkanent.common.model.MediaImageFact(UUID.randomUUID().toString(),root.imageUuid().toString(),1,root.contentHash());
        var evidence = new com.bkanent.common.model.MediaImageEvidence(batch,Long.toString(OWNER),21,System.currentTimeMillis(),
                fact,"hr-media-test",null).sign(workerFixture.getPrivate());
        call("POST","/marketing/draft-images/evidence",OWNER,originalAuth,List.of(WRITE),MediaType.APPLICATION_JSON,
                json.writeValueAsBytes(evidence)).andExpect(status().isOk());
        when(generatedSource.readSource(root)).thenReturn(generated);

        String libraryRoot=BASE+"/"+root.imageUuid();
        String grantRoot=libraryRoot+"/publication-grants";
        var issue=json.createObjectNode().put("granteeUserId",Long.toString(MEMBER)).put("channel","XIAOHONGSHU")
                .put("purposeNote","留存说明，不参与核验").putNull("expiresAt");
        String request=grantRoot+"/requests/"+UUID.randomUUID();
        grantRequest(request,OWNER,originalAuth,issue).andExpect(status().isForbidden()); // 真实确权不能让未出版私稿可用。
        publish(libraryRoot,root,OWNER).andExpect(status().isOk());
        scope(libraryRoot,"STORE",OWNER,STORE).andExpect(status().isOk());
        grantRequest(request,OWNER,OTHER_COMPANY,issue).andExpect(status().isForbidden());
        String issued=responseText(grantRequest(request,OWNER,originalAuth,issue),"/data/grantId");
        assertThat(responseText(grantRequest(request,OWNER,originalAuth,issue),"/data/grantId")).isEqualTo(issued);
        String read=grantRoot+"/"+issued+"?channel=XIAOHONGSHU";
        byte[] upgraded=png(0x458712);
        var rootV2=new ImageRef(root.imageUuid(),2,hash(upgraded));
        save(libraryRoot,root,upgraded,OWNER).andExpect(status().isOk());
        publish(libraryRoot,rootV2,OWNER).andExpect(status().isOk());
        get(exact(libraryRoot,rootV2),OWNER,STORE).andExpect(content().bytes(upgraded));
        for(int i=0;i<2;i++)get(read,MEMBER,STORE).andExpect(status().isOk()).andExpect(jsonPath("$.data.workUuid").value(root.imageUuid().toString()));
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM marketing_draft_image_publication_history
                WHERE image_uuid=? AND image_revision=1 AND image_hash=? AND owner_user_id=?
                """,Integer.class,root.imageUuid().toString(),root.contentHash(),OWNER)).isOne();

        // 旧衍生以真正签名原申请建立公司归属，不借 4.7 的衍生登记或借父作品的发布许可。
        String apps="/marketing/draft-images/derivative-applications", drafts="/marketing/draft-images/derivative-drafts";
        String use="站内培训"; var application=json.createObjectNode().put("sourceImageUuid",root.imageUuid().toString())
                .put("expectedSourceVersion",2).put("expectedSourceHash",rootV2.contentHash()).put("requestedUse",use);
        String app=responseText(derivativePut(apps+"/requests/old-exact-author/exact",MEMBER,STORE,application),"/data/applicationId");
        String authority=responseText(derivativePut(apps+"/"+app+"/decision",OWNER,STORE,
                json.createObjectNode().put("decision","APPROVE")),"/data/grant/grantId");
        byte[] pixels=png(0x458713);
        String child=responseText(derivativeCreate(drafts,"old-derivative-v1",MEMBER,rootV2,authority,use,pixels),"/data/image/imageUuid");
        String own=BASE+"/"+child+"/publication-grants";
        String childReq=own+"/requests/"+UUID.randomUUID();
        var childIssue=issue.deepCopy().put("granteeUserId",Long.toString(OWNER));
        grantRequest(childReq,MEMBER,STORE,childIssue).andExpect(status().isForbidden());
        String released=publishDerivative("/marketing/draft-images/derivative-publications",MEMBER,
                new ImageRef(UUID.fromString(child),1,hash(pixels)),"旧路径真实另作");
        assertThat(released).isNotBlank();
        grantRequest(childReq,OWNER,STORE,childIssue.deepCopy().put("granteeUserId","9")).andExpect(status().isForbidden());
        grantRequest(childReq,MEMBER,OTHER_COMPANY,childIssue).andExpect(status().isForbidden());
        String granted=responseText(grantRequest(childReq,MEMBER,STORE,childIssue),"/data/grantId");
        assertThat(responseText(grantRequest(childReq,MEMBER,STORE,childIssue),"/data/grantId")).isEqualTo(granted);
        get(own+"/"+granted+"?channel=XIAOHONGSHU",OWNER,STORE).andExpect(status().isOk());
        get(own+"/"+issued+"?channel=XIAOHONGSHU",MEMBER,STORE).andExpect(status().isForbidden());
        call("PUT",apps+"/grants/"+authority+"/revocation",OWNER,STORE,List.of(WRITE),MediaType.APPLICATION_JSON,EMPTY)
                .andExpect(status().isOk());
        get(own+"/"+granted+"?channel=XIAOHONGSHU",OWNER,STORE).andExpect(status().isOk());
        revokeWorkGrant(own+"/"+granted+"/revocation",OWNER).andExpect(status().isForbidden());
        revokeWorkGrant(own+"/"+granted+"/revocation",MEMBER).andExpect(status().isOk());
        get(own+"/"+granted+"?channel=XIAOHONGSHU",OWNER,STORE).andExpect(status().isForbidden());
        revokeWorkGrant(grantRoot+"/"+issued+"/revocation",OWNER).andExpect(status().isOk());
        get(read,MEMBER,STORE).andExpect(status().isForbidden());
        // 旧链没有签名原申请的公司范围：真实创作与首次出版仍读历史，但不能用它推定新许可。
        String unproven=BASE+"/"+first.imageUuid();
        publish(unproven,first,OWNER).andExpect(status().isOk());
        scope(unproven,"STORE",OWNER,STORE).andExpect(status().isOk());
        grantRequest(unproven+"/publication-grants/requests/"+UUID.randomUUID(),OWNER,STORE,issue).andExpect(status().isForbidden());
        String oldOnly=directGrant(apps,"old-without-company-witness",MEMBER,
                json.createObjectNode().put("sourceImageUuid",first.imageUuid().toString()).put("requestedUse",use),
                json.createObjectNode().put("decision","APPROVE"));
        byte[] otherPixels=png(0x458714);
        String oldChild=responseText(derivativeCreate(drafts,"old-no-exact-author",MEMBER,first,oldOnly,use,otherPixels),"/data/image/imageUuid");
        publishDerivative("/marketing/draft-images/derivative-publications",MEMBER,
                new ImageRef(UUID.fromString(oldChild),1,hash(otherPixels)),"历史仍正常保留");
        grantRequest(BASE+"/"+oldChild+"/publication-grants/requests/"+UUID.randomUUID(),MEMBER,STORE,childIssue)
                .andExpect(status().isForbidden());
        assertThat(count("marketing_publication_original_authority")).isZero();
        assertThat(count("marketing_hr_direct_source_responsibility")).isZero();
        assertThat(count("marketing_hr_image_origin")).isOne();
        assertThat(count("marketing_publication_work_grant")).isEqualTo(2);
        assertThat(jdbc.queryForObject("""
                SELECT grant_source_ref FROM marketing_publication_work_grant_proof WHERE grant_id=?
                """,String.class,granted)).isEqualTo(released);
        System.out.println("SIGNED_LEGACY_ROOT_AND_DERIVATIVE_TRUSTED_ORIGINS_NO_BACKFILL_OR_RIGHT_INHERITANCE_OK");
    }

    private ResultActions grantRequest(String path, long actor, Map<String, Long> identities,
                                       com.fasterxml.jackson.databind.JsonNode input) throws Exception {
        return call("PUT", path, actor, identities, List.of(WRITE), MediaType.APPLICATION_JSON, json.writeValueAsBytes(input));
    }

    private ResultActions revokeWorkGrant(String path, long actor) throws Exception {
        return call("PUT", path, actor, STORE, List.of(WRITE), MediaType.APPLICATION_JSON, EMPTY);
    }

    private ImageRef seed(ImageRef ref, long owner) {
        var batch = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO marketing_draft_image_batch(batch_id,owner_user_id,listing_id) VALUES (?,?,?)", batch, owner, 21);
        jdbc.update("INSERT INTO marketing_draft_image_success(batch_id,item_id,image_uuid,image_revision,image_hash) VALUES (?,?,?,?,?)",
                batch, UUID.randomUUID().toString(), ref.imageUuid().toString(), ref.version(), ref.contentHash());
        return ref;
    }

    private int count(String table) { return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class); }

    private ResultActions get(String path, long actor, Map<String, Long> identities) throws Exception {
        return call("GET", path, actor, identities, List.of(WRITE), MediaType.APPLICATION_JSON, EMPTY);
    }

    private ResultActions scope(String base, String scope, long actor, Map<String, Long> identities) throws Exception {
        return call("PUT", base + "/scope", actor, identities, List.of(WRITE), MediaType.APPLICATION_JSON,
                json.writeValueAsBytes(Map.of("scope", scope)));
    }

    private ResultActions save(String base, ImageRef head, byte[] png, long actor) throws Exception {
        return call("PUT", base + "/draft?expectedVersion=" + head.version() + "&expectedHash=" + head.contentHash(),
                actor, STORE, List.of(WRITE), MediaType.IMAGE_PNG, png);
    }

    private ResultActions publish(String base, ImageRef ref, long actor) throws Exception {
        return call("POST", base + "/publish", actor, STORE, List.of(WRITE), MediaType.APPLICATION_JSON,
                json.writeValueAsBytes(Map.of("version", ref.version(), "contentHash", ref.contentHash())));
    }

    private ResultActions call(String method, String uri, long actor, Map<String, Long> identities, List<String> permissions,
                               MediaType type, byte[] body) throws Exception {
        return call(method,uri,actor,identities,permissions,type,body,null,null);
    }

    private ResultActions call(String method,String uri,long actor,Map<String,Long> identities,List<String> permissions,
                               MediaType type,byte[] body,MediaType accept,String cursor) throws Exception {
        var target = URI.create(uri);
        var builder = request(HttpMethod.valueOf(method), target).contentType(type).content(body);
        if (accept!=null) builder.accept(accept);
        if (cursor!=null) builder.header("Last-Event-ID",cursor);
        if (body.length > AuthzContract.MAX_BODY_BYTES) return mvc.perform(builder);
        long now = Instant.now().getEpochSecond();
        var actorId = Long.toString(actor);
        var digest = AuthzCanonicalHash.bodyHash(body);
        var nonceBytes = new byte[32];
        new SecureRandom().nextBytes(nonceBytes);
        var nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(nonceBytes);
        var path = target.getPath();
        var binding = new RequestBinding("gateway", SERVICE, method, path, path, AuthzWireCodec.parseQuery(target.getRawQuery()),
                UUID.randomUUID().toString(), null, null, digest, digest, nonce, now, now + 60);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot(actorId, 1, 1, false, permissions, null, identities,
                AuthzContract.ALGORITHM, KEY, null), authority.getPrivate());
        var hash = AuthzCanonicalHash.snapshotHash(snapshot);
        var context = AuthzSignature.sign(new AuthorizationContext(actorId, 1, 0, hash, permissions, SERVICE,
                binding.requestId(), null, null, digest, AuthzCanonicalHash.resolveRequestHash(TOKEN, binding), nonce,
                now, now + 60, now + 300, identities, AuthzContract.ALGORITHM, KEY, null), authority.getPrivate());
        var freshness = AuthzSignature.sign(new AuthzFreshness(actorId, 1, 0, AuthorizationStatus.ACTIVE, hash, now, now + 30,
                nonce, AuthzContract.ALGORITHM, KEY, null), authority.getPrivate());
        return mvc.perform(builder.header("Authorization", "Bearer " + TOKEN)
                .header(AuthzTransportHeaders.REQUEST_BINDING_HEADER, AuthzWireCodec.encodeBinding(binding))
                .header(AuthzTransportHeaders.RESPONSE_HEADER, AuthzWireCodec.encodeResponse(new AuthzResponse(snapshot, context, freshness))));
    }

    private static String exact(String base, ImageRef ref) {
        return base + "/versions/" + ref.version() + "/" + ref.contentHash();
    }

    private static byte[] png(int rgb) throws Exception {
        var image = new BufferedImage(16, 16, BufferedImage.TYPE_INT_RGB);
        image.setRGB(0, 0, rgb);
        var out = new ByteArrayOutputStream();
        assertThat(ImageIO.write(image, "PNG", out)).isTrue();
        return out.toByteArray();
    }

    private static String hash(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
