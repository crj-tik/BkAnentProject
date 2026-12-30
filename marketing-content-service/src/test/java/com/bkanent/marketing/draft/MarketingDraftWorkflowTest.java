package com.bkanent.marketing.draft;

import com.bkanent.common.a2a.A2aCredentialContext;
import com.bkanent.common.a2a.A2aInputException;
import com.bkanent.common.a2a.workflow.MarketingSaveLineage;
import com.bkanent.common.a2a.workflow.MarketingReturnLineage;
import com.bkanent.common.a2a.VerifiedDomainAuthorization;
import com.bkanent.common.authz.AuthorizationContext;
import com.bkanent.common.authz.AuthorizationSnapshot;
import com.bkanent.common.authz.AuthorizationStatus;
import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzFreshness;
import com.bkanent.common.authz.AuthzIngressFilter;
import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.authz.AuthzRestExceptionHandler;
import com.bkanent.common.authz.AuthzSignature;
import com.bkanent.common.authz.AuthzTransportHeaders;
import com.bkanent.common.authz.AuthzWireCodec;
import com.bkanent.common.authz.RequestBinding;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.rag.A2aBeaconBinding;
import com.bkanent.common.rag.RagCredentialContext;
import com.bkanent.marketing.campaign.ApprovedPublicationContent;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority;
import com.bkanent.marketing.campaign.VerifiedPublicationPort;
import com.bkanent.marketing.campaign.xiaohongshu.LocalPublicationChannel;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.a2a.server.agentexecution.RequestContext;
import io.a2a.spec.DataPart;
import io.a2a.spec.Message;
import io.a2a.spec.MessageSendParams;
import io.a2a.spec.TextPart;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static com.bkanent.marketing.draft.DraftImageCandidateLedger.DraftRef;
import static com.bkanent.marketing.draft.DraftImageSelectionService.ImageRef;
import static com.bkanent.marketing.draft.MarketingDraftWorkflowHandler.REFRESH_IMAGES;
import static com.bkanent.marketing.draft.MarketingDraftWorkflowHandler.REVIEW;
import static com.bkanent.marketing.draft.MarketingDraftWorkflowHandler.SAVE;
import static com.bkanent.marketing.draft.MarketingDraftWorkflowHandler.SUBMIT;
import static com.bkanent.marketing.draft.MarketingDraftWorkflowHandler.SUBMIT_WITH_IMAGES;
import static com.bkanent.marketing.draft.MarketingDraftWorkflowHandler.SUBMIT_WITH_LICENSED_IMAGES;
import static com.bkanent.marketing.draft.MarketingDraftWorkflowHandler.WRITE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

public class MarketingDraftWorkflowTest {
    private static final String FACT_HASH = "0".repeat(64);
    private static final byte[] SOURCE_PNG = png();
    private static final String SOURCE_HASH = sha256Bytes(SOURCE_PNG);
    private final ObjectMapper json = new ObjectMapper();
    private final MutableClock clock = new MutableClock();
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private DraftImageSelectionService selection;
    private ReviewedImageArtifacts artifacts;
    private MarketingDraftWorkflowService service;
    private MarketingDraftWorkflowHandler handler;

    @BeforeEach
    void database() throws Exception {
        javax.sql.DataSource ds;
        String port = System.getenv("BK_SAVE_LINEAGE_MYSQL_PORT");
        if (port == null) {
            var h2 = new JdbcDataSource();
            h2.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
            var populator = new ResourceDatabasePopulator(migration("20261203_marketing_workflow_drafts.sql"),
                    migration("20261212_marketing_save_command_lineage.sql"),
                    migration("20261204_marketing_draft_image_candidates.sql"), migration("20261204_marketing_draft_image_selection.sql"),
                    migration("20261204_marketing_reviewed_image_artifacts.sql"), migration("20261204_marketing_publication_delivery.sql"));
            populator.execute(h2);
            populator.execute(h2);
            ds = h2;
        } else {
            int loopbackPort = Integer.parseInt(port);
            assertThat(loopbackPort).isBetween(1025, 65535);
            var mysql = new com.mysql.cj.jdbc.MysqlDataSource();
            mysql.setUrl("jdbc:mysql://127.0.0.1:" + loopbackPort + "/bk_marketing"
                    + "?sslMode=DISABLED&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true");
            mysql.setUser("bk_save_lineage_probe");
            mysql.setPassword(System.getenv("BK_SAVE_LINEAGE_MYSQL_SECRET"));
            ds = mysql;
            assertThat(new JdbcTemplate(ds).queryForObject("SELECT nonce FROM bk_save_lineage_probe", String.class))
                    .isEqualTo(System.getenv("BK_SAVE_LINEAGE_MYSQL_MARKER"));
        }
        jdbc = new JdbcTemplate(ds);
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        var store = new MarketingDraftJdbcStore(jdbc, json);
        selection = new DraftImageSelectionService(jdbc, store);
        var font = java.nio.file.Path.of(getClass().getResource("/imagelabel/MarketingLabelFixture.ttf").toURI());
        artifacts = new ReviewedImageArtifacts(jdbc, key -> SOURCE_PNG.clone(),
                new com.bkanent.marketing.imagelabel.AiImageLabelService(font));
        service = new MarketingDraftWorkflowService(store, selection, json, clock, artifacts);
        handler = new MarketingDraftWorkflowHandler(service, json);
    }

    @Test
    void saveLineageRejectsWrongOriginalScopeAndOldRevisionWithoutReplaying() {
        var initial = saveRequest(null);
        String run = initial.path("workflowId").textValue();
        var origin = new MarketingSaveLineage.Origin("41", 11, 8, run, initial.path("idempotencyKey").textValue(),
                initial.path("messageId").textValue());
        var store = new MarketingDraftJdbcStore(jdbc, json);
        var wait = sendForLineage(initial, 8);
        assertThat(store.readSaveLineage(origin)).contains(new MarketingSaveLineage.MarketingSave(origin, null, false));
        var continuation = source(initial, wait, available("21", "listing-v1", "3200000.00", "两居"));
        var success = sendForLineage(continuation, 8);
        assertThat(success.path("status").textValue()).isEqualTo("SUCCEEDED");
        var evidence = store.readSaveLineage(origin).orElseThrow();
        assertThat(evidence.current()).isTrue();
        assertThat(evidence.outcome().continuation()).isEqualTo(continuation.path("messageId").textValue());
        assertThat(evidence.outcome().receipt()).isEqualTo(success.path("messageId").textValue());
        assertThat(evidence.outcome().hash()).isEqualTo(success.at("/payload/ref/contentHash").textValue());
        assertThat(sendForLineage(continuation, 9)).isEqualTo(success);
        assertThat(store.readSaveLineage(new MarketingSaveLineage.Origin("41", 11, 9, run, origin.request(),
                origin.rootMessage()))).isEmpty();
        assertThat(store.readSaveLineage(new MarketingSaveLineage.Origin("41", 11, 8, run, "other-original-request",
                origin.rootMessage()))).isEmpty();
        assertThat(count("save_lineage")).isOne();
        var changed = saveRequest(success.at("/payload/ref"));
        var changedWait = sendForLineage(changed, 8);
        var newResult = sendForLineage(source(changed, changedWait, available("21", "listing-v1", "3200000.00", "两居")), 8);
        assertThat(newResult.at("/payload/ref/revision").asInt()).isEqualTo(2);
        assertThat(store.readSaveLineage(origin)).contains(new MarketingSaveLineage.MarketingSave(origin, evidence.outcome(), false));
        assertThat(count("revision")).isEqualTo(2);

        // 新命令原属缺失和在另一部门才完成均不能伪造原部门的成功回执。
        var legacy = saveRequest(null);
        var legacyWait = asWorkflowActor(WRITE, "41", run, "fixture-session", () -> handler.handle(context(legacy)));
        var legacyResume = source(legacy, legacyWait, available("21", "listing-v1", "3200000.00", "两居"));
        assertThat(sendForLineage(legacyResume, 8).path("status").textValue()).isEqualTo("SUCCEEDED");
        var missing = new MarketingSaveLineage.Origin("41", 11, 8, run, legacy.path("idempotencyKey").textValue(),
                legacy.path("messageId").textValue());
        assertThat(store.readSaveLineage(missing)).isEmpty();
        var moved = saveRequest(null);
        var movedWait = sendForLineage(moved, 8);
        assertThat(sendForLineage(source(moved, movedWait, available("21", "listing-v1", "3200000.00", "两居")), 9)
                .path("status").textValue()).isEqualTo("SUCCEEDED");
        var movedOrigin = new MarketingSaveLineage.Origin("41", 11, 8, run, moved.path("idempotencyKey").textValue(),
                moved.path("messageId").textValue());
        assertThat(store.readSaveLineage(movedOrigin)).contains(new MarketingSaveLineage.MarketingSave(movedOrigin, null, false));
    }

    @Test
    void nativeMarketingReceivesExactAgentCommandAndWritesTrustedSaveLineage() throws Exception {
        String bridge = System.getenv("BK_SAVE_LINEAGE_BRIDGE_DIR");
        org.junit.jupiter.api.Assumptions.assumeTrue(bridge != null && System.getenv("BK_SAVE_LINEAGE_MYSQL_PORT") != null);
        var dir = Path.of(bridge);
        clock.now = Instant.parse("2026-12-12T08:00:00Z");
        // 仅隔离联验同步启动，不延长任何请求或域凭据的有效期。
        writeBridge(dir.resolve("marketing-bridge-ready"), json.getNodeFactory().textNode("ready"));
        var initial = awaitBridge(dir.resolve("root.json"));
        var origin = new MarketingSaveLineage.Origin("41", 11, 8, initial.path("workflowId").textValue(),
                initial.path("idempotencyKey").textValue(), initial.path("messageId").textValue());
        var store = new MarketingDraftJdbcStore(jdbc, json);
        var wait = sendForLineage(initial, 8);
        assertThat(wait.path("status").textValue()).isEqualTo("WAITING_DOMAIN");
        assertThat(store.readSaveLineage(origin)).contains(new MarketingSaveLineage.MarketingSave(origin, null, false));
        writeBridge(dir.resolve("waiting.json"), wait);
        var continuation = awaitBridge(dir.resolve("resume.json"));
        var saved = sendForLineage(continuation, 8);
        assertThat(saved.path("status").textValue()).isEqualTo("SUCCEEDED");
        var lineage = store.readSaveLineage(origin).orElseThrow();
        assertThat(lineage.outcome().receipt()).isEqualTo(saved.path("messageId").textValue());
        assertThat(lineage.outcome().continuation()).isEqualTo(continuation.path("messageId").textValue());
        assertThat(count("revision")).isOne();
        writeBridge(dir.resolve("marketing-proof.json"), json.valueToTree(lineage));
        System.out.println("HANDOFF_MARKETING_EXACT_SAVE_LINEAGE_OK");
        if ("1".equals(System.getenv("BK_SIGNED_RECOVERY_INVENTORY_ONLY"))) {
            exerciseReturn(dir);
            exerciseApproval(dir);
            exerciseRetainedPrice(dir);
            com.bkanent.marketing.handoff.MarketingRecoveryBridgeChecks.exercise(jdbc, json, dir);
            prepareColdPendingReview(dir);
        }
    }

    /** 跨域组合只开放真实营销 JDBC/签名处理器与既有目标授权目录，不预置营销稿或申请成功。 */
    public static final class StudioProbe implements AutoCloseable {
        private final MarketingDraftWorkflowTest f=new MarketingDraftWorkflowTest();
        private final NativeSignedMarketingDispatch signed;
        private final String target=UUID.randomUUID().toString();
        public StudioProbe()throws Exception{
            f.database();f.clock.now=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
            new ResourceDatabasePopulator(migration("20261026_a2a_task_authorization.sql"),
                    migration("20261214_marketing_publication_work_grant.sql"),
                    new org.springframework.core.io.ClassPathResource("campaign/publication-application-ledger-fixture.sql"),
                    applicationV2TargetFixture(),migration("20261222_marketing_publication_work_grant_authority.sql"),
                    migration("20261222_marketing_application_body_origin.sql")).execute(f.jdbc.getDataSource());
            var app=new com.bkanent.marketing.campaign.PublicationApplicationV2(f.jdbc);
            f.service.bindPublicationApplication(app);f.service.bindPublicationBodyOrigin(new MarketingPublicationBodyOrigin(f.jdbc));
            f.jdbc.update("INSERT INTO marketing_independent_text_department_target VALUES(?,50,8,1,1)",target);
            f.jdbc.update("INSERT INTO marketing_independent_text_department_grant VALUES(?,52,1,1,1,1)",target);
            var controller=new com.bkanent.marketing.campaign.PublicationApplicationAuthorityController(app);
            var authority=java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            try(var ignored=f.publicationApplicationIngress(authority,52,8,"marketing.campaign.publish",
                    "/marketing/publication/channels/8/v2-application-targets/"+target+"/confirmation",50)){
                f.tx.executeWithoutResult(st->controller.confirmTarget(8,target,f.json.createObjectNode().put("confirm",true)));
            }
            signed=f.new NativeSignedMarketingDispatch();
        }
        public JsonNode exchange(JsonNode command,String operation,String session)throws Exception{
            return signed.routed(command,false,"123",operation,session,
                    Map.of("COMPANY",50L,"ORG_STORE",881L,"BROKER",41L),
                    actual->f.tx.execute(st->f.handler.handle(f.context(actual))));
        }
        public String target(){return target;}
        public MarketingDraftWorkflowHandler handler(){return f.handler;}
        public org.springframework.jdbc.core.JdbcTemplate jdbc(){return f.jdbc;}
        public long revisions(){return f.count("revision");}
        public long approvals(){return f.count("approval");}
        public long applications(){return f.jdbc.queryForObject("SELECT COUNT(*) FROM marketing_v2_publication_application WHERE state='ACCEPTED'",Long.class);}
        public long deliveries(){return f.jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_attempt",Long.class);}
        @Override public void close(){f.jdbc.execute("SHUTDOWN");}
    }

    private final class NativeSignedMarketingDispatch {
        private final java.security.KeyPair issuer;
        private final java.security.KeyPair caller;
        private final com.bkanent.common.a2a.A2aAuthenticatedRequestGuard guard;

        NativeSignedMarketingDispatch() throws Exception {
            var keys=java.security.KeyPairGenerator.getInstance("Ed25519");
            issuer=keys.generateKeyPair();
            caller=keys.generateKeyPair();
            var props=new com.bkanent.common.a2a.A2aAuthorizationProperties();
            props.setEnabled(true);
            props.setAuthorityPublicKeys(Map.of("fixture-authority",
                    com.bkanent.common.security.ServiceIdentityCrypto.encodePublicKey(issuer.getPublic())));
            props.setTrustedCallerPublicKeys(Map.of("fixture-agent",
                    com.bkanent.common.security.ServiceIdentityCrypto.encodePublicKey(caller.getPublic())));
            var store=new com.bkanent.common.a2a.JdbcA2aTaskAuthorizationStore(jdbc);
            store.verifySchema();
            var verifier=new com.bkanent.common.a2a.A2aAuthorizationVerifier("marketing-content-service",props,
                    Clock.systemUTC(),store);
            guard=new com.bkanent.common.a2a.A2aAuthenticatedRequestGuard(null,verifier);
        }

        JsonNode send(JsonNode command) throws Exception {
            return send(command,false);
        }

        JsonNode send(JsonNode command,boolean wrongBody) throws Exception {
            return routed(command,wrongBody,"51",WRITE,"fixture-session",
                    Map.of(AuthzContract.COMPANY_IDENTITY,11L,AuthzContract.DEPARTMENT_IDENTITY,8L),
                    actual->tx.execute(status->handler.handle(context(actual))));
        }

        JsonNode routed(JsonNode command,boolean wrongBody,String actor,String operation,String session,Map<String,Long> ids,
                        java.util.function.Function<JsonNode,JsonNode> execute) throws Exception {
            var now=Instant.now().getEpochSecond();
            var nonce=java.util.Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(new java.security.SecureRandom().generateSeed(32));
            var freshNonce=java.util.Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(new java.security.SecureRandom().generateSeed(32));
            var requestId=UUID.randomUUID().toString();
            var taskId=UUID.randomUUID().toString();
            var rpc=json.createObjectNode().put("jsonrpc","2.0").put("method","message/send").put("id",requestId);
            var message=rpc.putObject("params").putObject("message")
                    .put("taskId",taskId).put("contextId","native-img-origin").put("role","user");
            message.putArray("parts").addObject().put("kind","data").set("data",command);
            String bytes=rpc.toString();
            var c=com.bkanent.common.authz.AuthzSignature.sign(new AuthorizationContext(actor,1,0,FACT_HASH,List.of(operation),
                    "agent-service","synthetic-entry",command.path("workflowId").asText(),session,
                    FACT_HASH,FACT_HASH,nonce,now,now+120,now+120,ids,"Ed25519","fixture-authority",null),
                    issuer.getPrivate());
            var fresh=com.bkanent.common.authz.AuthzSignature.sign(new com.bkanent.common.authz.AuthzFreshness(actor,1,0,
                    com.bkanent.common.authz.AuthorizationStatus.ACTIVE,FACT_HASH,now,now+20,nonce,
                    "Ed25519","fixture-authority",null),issuer.getPrivate());
            var binding=new com.bkanent.common.authz.DelegationBinding("agent-service","marketing-content-service",actor,
                    List.of(operation),c.runId(),taskId,requestId,
                    com.bkanent.common.authz.AuthzCanonicalHash.bodyHash(bytes.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                    c.policyDigest(),freshNonce,now,now+14);
            var proof=com.bkanent.common.authz.AuthzSignature.sign(new com.bkanent.common.authz.CallerProof(
                    "agent-service","marketing-content-service",com.bkanent.common.authz.AuthzRpcOperation.VALIDATE_DELEGATION,
                    requestId,com.bkanent.common.authz.AuthzCanonicalHash.delegationRequestHash(c,binding),
                    freshNonce,now,now+14,"Ed25519","fixture-agent",null),caller.getPrivate());
            var signed=com.bkanent.common.authz.AuthzWireCodec.encodeDelegatedAuthorizationRequest(
                    new com.bkanent.common.authz.DelegatedAuthorizationRequest(c,fresh,binding,proof));
            var headers=mock(org.springframework.web.servlet.function.ServerRequest.Headers.class);
            when(headers.header(com.bkanent.common.a2a.BeaconA2aHttpClient.AUTHORIZATION_HEADER)).thenReturn(List.of(signed));
            // 只替身 Servlet 容器；由实际守卫验签、检验请求正文、消费持久 nonce 并锁真实任务所有权。
            String wire=wrongBody?bytes+" ":bytes;
            var actual=json.readTree(wire).at("/params/message/parts/0/data");
            return (JsonNode)guard.handle(wire,headers,()->execute.apply(actual));
        }
    }

    private void originalStoreReviewFixture() throws Exception {
        clock.now=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        new ResourceDatabasePopulator(migration("20261026_a2a_task_authorization.sql")).execute(jdbc.getDataSource());
        for(var name:List.of("marketing-hr-workflow-save-origin.sql","marketing-hr-workflow-review-origin.sql")){
            var path=Path.of("../scripts/verification/fixtures").resolve(name);
            if(!Files.isRegularFile(path))path=Path.of("scripts/verification/fixtures").resolve(name);
            var ddl=Files.readString(path);
            if(System.getenv("BK_SAVE_LINEAGE_MYSQL_PORT")==null)
                ddl=ddl.replace("KEY ix_hr_workflow_save_actor(author_user_id,task_id),","")
                        .replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin","");
            jdbc.execute(ddl);
        }
        var env=new org.springframework.mock.env.MockEnvironment().withProperty("server.address","127.0.0.1")
                .withProperty("handoff.hr-rehearsal.company-id","11");
        service.bindHrStoreSave(new MarketingHrWorkflowSaveOrigin(jdbc,env));
        service.bindHrStoreReview(new MarketingHrWorkflowReviewOrigin(jdbc,env));
    }

    @Test
    void signedFirstStoreImageReviewRecordsTheFrozenEditionAndNotTheSaveOrSelections() throws Exception {
        originalStoreReviewFixture();
        var signed=new NativeSignedMarketingDispatch();
        long actorId=51L;
        String actor=Long.toString(actorId),run="hr-store-first-exact-image-review";
        var save=saveRequest(null).put("workflowId",run);
        var started=signedStoreReviewStep(signed,save,actor,WRITE,881);
        var original=signedStoreReviewStep(signed,source(save,started,available("21","v1","100","2BR")).put("workflowId",run),
                actor,WRITE,881).path("payload");
        var ref=original.path("ref");
        var one=privatePublication(actorId);
        var two=privatePublication(actorId);
        try(var permission=mockStatic(AuthzRequestScope.class);var auth=mockStatic(VerifiedDomainAuthorization.class)){
            auth.when(VerifiedDomainAuthorization::requireActorId).thenReturn(actorId);
            tx.executeWithoutResult(st->{
                var draft=new DraftRef(ref.path("contentId").asText(),ref.path("revision").asLong(),ref.path("contentHash").asText());
                selection.select(draft,one);
                selection.select(draft,two);
            });
        }
        String query="SELECT COUNT(*) FROM marketing_hr_workflow_review_origin";
        assertThat(jdbc.queryForObject(query,Long.class)).isZero();
        var wrong=imageSubmit(ref,one,new ImageRef(two.imageUuid(),two.version(),"1".repeat(64))).put("workflowId",run);
        assertThat(signedStoreReviewStep(signed,wrong,actor,WRITE,881).path("status").asText()).isEqualTo("FAILED");
        assertThat(jdbc.queryForObject(query,Long.class)).isZero();
        var command=imageSubmit(ref,one,two).put("workflowId",run);
        var wait=signedStoreReviewStep(signed,command,actor,WRITE,881);
        assertThat(wait.path("status").asText()).isEqualTo("WAITING_HUMAN");
        var frozen=wait.at("/payload/view/draft");var edition=frozen.path("ref");
        assertThat(frozen.path("assetRefs")).isEqualTo(command.at("/payload/selectedAssets"));
        assertThat(frozen.path("listingSnapshot")).isEqualTo(original.path("listingSnapshot"));
        assertThat(frozen.path("body")).isEqualTo(original.path("body"));
        assertThat(edition.path("revision").asLong()).isEqualTo(2L);
        var task=command.path("messageId").asText();
        assertThat(jdbc.queryForObject("""
            SELECT COUNT(*) FROM marketing_hr_workflow_review_origin e
            JOIN marketing_hr_workflow_save_origin s ON s.task_id=e.save_task_id AND s.content_id=e.content_id
            JOIN marketing_workflow_draft_receipt r ON r.task_id=e.review_task_id AND r.request_message_id=e.request_message_id
              AND r.request_hash=e.request_digest
            WHERE e.review_task_id=? AND e.step_kind='OPEN' AND e.revision_no=2 AND s.revision_no=1
              AND e.content_hash=? AND e.original_store=881 AND e.original_actor=51
              AND e.original_deadline=? AND e.decision_approval_id IS NULL AND e.approval_id IS NULL
            """,Long.class,task,edition.path("contentHash").asText(),
                java.sql.Timestamp.from(Instant.parse(wait.at("/payload/expiresAt").asText())))).isOne();
        assertThat(signedStoreReviewStep(signed,command,actor,WRITE,881)).isEqualTo(wait);
        assertThat(jdbc.queryForObject(query,Long.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_reviewed_image_artifact WHERE content_id=? AND draft_revision=2",
                Long.class,edition.path("contentId").asText())).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_attempt",Long.class)).isZero();
        System.out.println("HR_SIGNED_STORE_FIRST_IMAGE_EXACT_V2_WITH_REAL_ORDERED_ASSET_LEDGER_OK");
    }

    @Test
    void signedOriginalStoreReviewOriginsAreAtomicAndCannotBeManufacturedByReplayOrStoreDrift() throws Exception {
        originalStoreReviewFixture();
        var signed=new NativeSignedMarketingDispatch();
        String archive="SELECT step_kind,content_id,revision_no,content_hash,original_actor,company_id,original_store,"
                +"original_broker,original_deadline,approval_id,decision_approval_id FROM marketing_hr_workflow_review_origin "
                +"WHERE review_task_id=? ORDER BY step_kind";
        java.util.function.BiFunction<String,String,JsonNode> savePlain=(actor,run)->{
            try {
                var save=saveRequest(null).put("workflowId",run);
                var wait=signedStoreReviewStep(signed,save,actor,WRITE,881);
                return signedStoreReviewStep(signed,source(save,wait,available("21","v1","100","2BR")).put("workflowId",run),
                        actor,WRITE,881).at("/payload/ref");
            } catch(Exception e) {throw new IllegalStateException(e);}
        };
        String run="hr-store-exact-original-review";
        var ref=savePlain.apply("51",run);
        var submission=submit(ref).put("workflowId",run);
        String task=submission.path("messageId").textValue();
        var waiting=signedStoreReviewStep(signed,submission,"51",WRITE,881);
        assertThat(waiting.path("status").asText()).isEqualTo("WAITING_HUMAN");
        var first=jdbc.queryForList(archive,task);
        assertThat(first).hasSize(1);
        var capture=jdbc.queryForObject("""
             SELECT CONCAT(step_kind,':',original_actor,':',company_id,':',original_store,':',original_broker,':',revision_no)
               FROM marketing_hr_workflow_review_origin WHERE review_task_id=? AND step_kind='OPEN'
             """,String.class,task);
        assertThat(capture).isEqualTo("OPEN:51:11:881:451:1");
        assertThat(jdbc.queryForObject("SELECT original_deadline FROM marketing_hr_workflow_review_origin WHERE review_task_id=?",
                java.sql.Timestamp.class,task).toInstant()).isEqualTo(Instant.parse(waiting.at("/payload/expiresAt").asText()));
        assertThat(signedStoreReviewStep(signed,submission,"51",WRITE,882)).isEqualTo(waiting);
        assertThat(jdbc.queryForList(archive,task)).isEqualTo(first);
        var decision=human(submission,waiting,"APPROVE",json.createObjectNode()).put("workflowId",run);
        assertThatThrownBy(()->signedStoreReviewStep(signed,decision,"52",REVIEW,881)).isInstanceOf(com.bkanent.common.rag.RagException.class);
        assertThat(jdbc.queryForList(archive,task)).isEqualTo(first);
        var recheck=signedStoreReviewStep(signed,decision,"51",REVIEW,881);
        assertThat(recheck.path("status").asText()).isEqualTo("WAITING_DOMAIN");
        var pre=jdbc.queryForList(archive,task);
        assertThat(pre).hasSize(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_workflow_draft_approval WHERE task_id=?",Long.class,task)).isZero();
        var last=source(submission,recheck,available("21","v1","100","2BR")).put("workflowId",run);
        jdbc.execute("ALTER TABLE marketing_hr_workflow_review_origin ADD CONSTRAINT hr_review_isolated_fail CHECK (step_kind<>'APPROVED')");
        try {
            assertThatThrownBy(()->signedStoreReviewStep(signed,last,"51",REVIEW,881)).isInstanceOf(com.bkanent.common.rag.RagException.class);
            assertThat(jdbc.queryForList(archive,task)).isEqualTo(pre);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_workflow_draft_receipt WHERE task_id=? AND request_message_id=?",
                    Long.class,task,last.path("messageId").asText())).isZero();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_workflow_draft_approval WHERE task_id=?",Long.class,task)).isZero();
        } finally {
            var drop=System.getenv("BK_SAVE_LINEAGE_MYSQL_PORT")==null?"DROP CONSTRAINT ":"DROP CHECK ";
            jdbc.execute("ALTER TABLE marketing_hr_workflow_review_origin "+drop+"hr_review_isolated_fail");
        }
        var approval=signedStoreReviewStep(signed,last,"51",REVIEW,881);
        assertThat(approval.path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(approval.at("/payload/draft/ref")).isEqualTo(ref);
        assertThat(jdbc.queryForObject("""
            SELECT e.approval_id FROM marketing_hr_workflow_review_origin e JOIN marketing_workflow_draft_approval a
             ON a.approval_id=e.approval_id AND a.content_id=e.content_id AND a.revision_no=e.revision_no
             AND a.owner_user_id=e.original_actor AND a.task_id=e.review_task_id WHERE e.review_task_id=? AND e.step_kind='APPROVED'
            """,String.class,task)).isEqualTo(approval.at("/payload/approvalId").asText());
        var completed=jdbc.queryForList(archive,task);
        assertThat(completed).hasSize(3);
        assertThat(signedStoreReviewStep(signed,last,"51",REVIEW,881)).isEqualTo(approval);
        assertThat(jdbc.queryForList(archive,task)).isEqualTo(completed);

        String second="hr-store-other-site-review";
        var negative=submit(savePlain.apply("53",second)).put("workflowId",second);
        var moved=signedStoreReviewStep(signed,negative,"53",WRITE,882);
        assertThat(moved.path("status").asText()).isEqualTo("WAITING_HUMAN");
        assertThat(signedStoreReviewStep(signed,negative,"53",WRITE,881)).isEqualTo(moved);
        assertThat(jdbc.queryForList(archive,negative.path("messageId").asText())).isEmpty();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_attempt",Long.class)).isZero();
        System.out.println("HR_SIGNED_STORE_PLAIN_REVIEW_APPROVAL_ORIGIN_ATOMIC_ROLLBACK_AND_NO_SCOPE_BACKFILL_OK");
    }

    private JsonNode signedStoreReviewStep(NativeSignedMarketingDispatch signer,JsonNode command,String actor,
                                            String operation,long store) throws Exception {
        return signer.routed(command,false,actor,operation,"hr-store-exact-session-"+actor,
                Map.of(AuthzContract.COMPANY_IDENTITY,11L,AuthzContract.ORG_STORE_IDENTITY,store,"BROKER",400L+Long.parseLong(actor)),
                actual->tx.execute(st->handler.handle(context(actual))));
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
    void signedPublicationApplicationCommitsAllOrReturnsEditableDraftWithoutInventingAuthority(boolean contract2) throws Exception {
        clock.now=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        boolean memory=System.getenv("BK_SAVE_LINEAGE_MYSQL_PORT")==null;
        if(memory) new ResourceDatabasePopulator(migration("20261026_a2a_task_authorization.sql"),
                migration("20261214_marketing_publication_work_grant.sql"),
                new org.springframework.core.io.ClassPathResource("campaign/publication-application-ledger-fixture.sql"),
                applicationV2TargetFixture(),
                migration("20261222_marketing_publication_work_grant_authority.sql"),
                migration("20261222_marketing_application_body_origin.sql")).execute(jdbc.getDataSource());
        var app=new com.bkanent.marketing.campaign.PublicationApplicationV2(jdbc);
        if (contract2) {
            org.springframework.test.util.ReflectionTestUtils.setField(handler,"publicationContract2",true);
            org.springframework.test.util.ReflectionTestUtils.setField(service,"publicationContract2",true);
            if (memory) jdbc.execute("CREATE TABLE bk_schema_migration(migration_id VARCHAR(128) PRIMARY KEY,file_sha256 CHAR(64),check_sha256 CHAR(64))");
        }
        service.bindPublicationApplication(app);
        service.bindPublicationBodyOrigin(new MarketingPublicationBodyOrigin(jdbc));
        var signed=new NativeSignedMarketingDispatch();
        String target=UUID.randomUUID().toString();
        // 只种现有授权目录；以真实签名原请求显式绑定新用途，不能用伪造申请成功行。
        jdbc.update("INSERT INTO marketing_independent_text_department_target VALUES(?,11,8,1,1)",target);
        jdbc.update("INSERT INTO marketing_independent_text_department_grant VALUES(?,52,1,1,1,1)",target);
        String targetPath="/marketing/publication/channels/8/v2-application-targets/"+target+"/confirmation";
        var authorityKey=java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var controller=new com.bkanent.marketing.campaign.PublicationApplicationAuthorityController(app);
        try(var ignored=publicationApplicationIngress(authorityKey,53,8,"marketing.campaign.publish",targetPath)) {
            assertThatThrownBy(()->tx.executeWithoutResult(st->controller.confirmTarget(8,target,json.createObjectNode().put("confirm",true))))
                    .isInstanceOf(com.bkanent.common.authz.AuthzException.class);
        }
        try(var ignored=publicationApplicationIngress(authorityKey,52,8,"marketing.campaign.publish",targetPath)) {
            tx.executeWithoutResult(st->controller.confirmTarget(8,target,json.createObjectNode().put("confirm",true)));
        }

        String run="workflow";
        var root=saveRequest(null).put("workflowId",run);
        ((ObjectNode)root.path("payload")).putObject("bodyProvenance").put("kind","OWN_WRITTEN")
                .put("bodySha256",MarketingPublicationBodyOrigin.hash(root.at("/payload/body").textValue()));
        var actual=available("21","listing-v1","100","2BR");
        var saved=signedStoreReviewStep(signed,source(root,signedStoreReviewStep(signed,root,"51",WRITE,881),actual),"51",WRITE,881);
        var exact=saved.at("/payload/ref");
        var submission=submit(exact).put("workflowId",run);
        var waiting=signedStoreReviewStep(signed,submission,"51",WRITE,881);
        var approval=human(submission,waiting,"APPROVE",json.createObjectNode());
        var verified=signedStoreReviewStep(signed,approval,"51",REVIEW,881);
        assertThat(signedStoreReviewStep(signed,source(submission,verified,actual),"51",REVIEW,881).path("status").textValue())
                .isEqualTo("SUCCEEDED");
        String action=MarketingDraftWorkflowHandler.APPLY_PUBLICATION;
        String contractVersion=contract2?"2.0":"1.0";
        var application=request(action).put("workflowId",run).put("contractVersion",contractVersion);
        application.putObject("payload").put("requestId",application.path("idempotencyKey").textValue())
                .put("channel","XIAOHONGSHU").put("targetRef",target).set(contract2?"reviewedDraft":"draft",exact);
        if (contract2) {
            // 真实签名也不能以旧版开启新任务；缺迁移时不写任务或申请。
            var legacy=application.deepCopy().put("contractVersion","1.0");
            var legacyInput=(ObjectNode)legacy.path("payload");
            legacyInput.set("draft",legacyInput.remove("reviewedDraft"));
            assertThatThrownBy(()->signedStoreReviewStep(signed,legacy,"51",WRITE,881))
                    .isInstanceOf(com.bkanent.common.rag.RagException.class);
            if (memory) {
                assertThatThrownBy(()->signedStoreReviewStep(signed,application,"51",WRITE,881))
                        .isInstanceOf(com.bkanent.common.rag.RagException.class);
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_workflow_draft_task WHERE task_id=?",
                        Long.class,application.path("messageId").textValue())).isZero();
                jdbc.execute("ALTER TABLE marketing_v2_publication_application ADD contract_version VARCHAR(8) CHECK (contract_version IS NULL OR contract_version='2.0')");
                jdbc.update("INSERT INTO bk_schema_migration VALUES(?,?,?)","marketing-publication-contract-2-20261223-v1","31ca8d62638f0cd94ff68e2a0d84289559e8b1ffbc3d55ecff005f0b56939af3","c0e3a1c51d0adbc01d14353e5b93ca7a0b08bbba67e9baa2e8f5a891ff7cbc4f");
            }
        }
        var check=signedStoreReviewStep(signed,application,"51",WRITE,881);
        assertThat(check.path("contractVersion").textValue()).isEqualTo(contractVersion);
        assertThat(check.at("/payload/contractVersion").textValue()).isEqualTo("1.0");
        var actualCommand=source(application,check,actual);
        if (contract2) assertThatThrownBy(()->signedStoreReviewStep(signed,actualCommand.deepCopy().put("contractVersion","1.0"),
                "51",WRITE,881)).isInstanceOf(com.bkanent.common.rag.RagException.class);
        var accepted=signedStoreReviewStep(signed,actualCommand,"51",WRITE,881);
        assertThat(accepted.path("contractVersion").textValue()).isEqualTo(contractVersion);
        if (contract2) assertThat(jdbc.queryForObject("SELECT contract_version FROM marketing_v2_publication_application WHERE application_id=?",
                String.class,accepted.at("/payload/accepted/applicationId").textValue())).isEqualTo("2.0");
        assertThat(accepted.at("/payload/state").textValue()).isEqualTo("ACCEPTED");
        assertThat(accepted.at("/payload/accepted/authorizations/0/kind").textValue()).isEqualTo("OWN_CREATION");
        assertThat(accepted.at("/payload/accepted/sourceEvidence/version").textValue()).isEqualTo("listing-v1");
        var played=signedStoreReviewStep(signed,actualCommand,"51",WRITE,881);
        assertThat(json.writeValueAsString(played)).isEqualTo(json.writeValueAsString(accepted));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_v2_publication_application WHERE company_id=11 AND applicant_user_id=51 AND state='ACCEPTED' AND application_id=?",Long.class,
                accepted.at("/payload/accepted/applicationId").textValue())).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_workflow_draft_audit WHERE task_id=? AND event_kind='LISTING_OBSERVATION'",Long.class,
                application.path("messageId").textValue())).isEqualTo(1L);

        var declared=saveRequest(null).put("workflowId","application-v2-tested-other-author");
        ((ObjectNode)declared.path("payload")).putObject("bodyProvenance").put("kind","OWN_WRITTEN")
                .put("bodySha256",MarketingPublicationBodyOrigin.hash(declared.at("/payload/body").textValue()));
        var offered=signedStoreReviewStep(signed,declared,"54",WRITE,881);
        var secondPass=source(declared,offered,actual).put("workflowId",declared.path("workflowId").textValue());
        var noAuthorship=signedStoreReviewStep(signed,secondPass,"54",WRITE,881).at("/payload/ref");
        assertThat(noAuthorship.isObject()).isTrue();
        assertThat(jdbc.queryForObject("""
           SELECT evidence_kind FROM marketing_application_body_link WHERE draft_id=? AND owner_user_id=54
           """,String.class,noAuthorship.path("contentId").textValue())).isEqualTo("UNKNOWN");
        assertThat(jdbc.queryForObject("""
           SELECT COUNT(*) FROM marketing_application_body_work WHERE company_id=11 AND body_sha256=? AND author_user_id=54
           """,Long.class,MarketingPublicationBodyOrigin.hash(declared.at("/payload/body").textValue()))).isZero();

        var drift=request(action).put("workflowId",run).put("contractVersion",contractVersion);
        drift.putObject("payload").put("requestId",drift.path("idempotencyKey").textValue()).put("channel","XIAOHONGSHU")
                .put("targetRef",target).set(contract2?"reviewedDraft":"draft",exact);
        var denied=signedStoreReviewStep(signed,source(drift,signedStoreReviewStep(signed,drift,"51",WRITE,881),
                available("21","listing-v2","110","2BR")),"51",WRITE,881);
        assertThat(denied.at("/payload/state").textValue()).isEqualTo("RETURNED_TO_DRAFT");
        assertThat(denied.at("/payload/accepted").isMissingNode()).isTrue();
        var working=denied.at("/payload/workingDraft/ref");
        assertThat(working.path("revision").longValue()).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_workflow_draft_approval WHERE content_id=?",Long.class,
                exact.path("contentId").textValue())).isEqualTo(1L);
        var clear=saveRequest(working).put("workflowId",run);
        ((ObjectNode)clear.path("payload")).put("clearImages",true);
        var reworked=signedStoreReviewStep(signed,source(clear,signedStoreReviewStep(signed,clear,"51",WRITE,881),actual),
                "51",WRITE,881);
        assertThat(reworked.at("/payload/ref/revision").longValue()).isEqualTo(3);
        assertThat(reworked.at("/payload/assetRefs").isEmpty()).isTrue();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_application_body_work WHERE confirmed_save_id=?",
                Long.class,root.path("messageId").textValue())).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_attempt",Long.class)).isZero();
        System.out.println("SIGNED_V2_APPLICATION_REAL_DRAFT_AND_APPROVAL_ATOMIC_RETURN_WITH_NO_DISPATCH_OK");
    }

    @Test
    void signedExistingReviewChecksDerivativeWithoutGrantingNewWritesOrSkippingLineage() throws Exception {
        jdbc.execute("CREATE TABLE marketing_root_derivative_draft(image_uuid VARCHAR(36) NOT NULL PRIMARY KEY)");
        UUID image=UUID.randomUUID();
        jdbc.update("INSERT INTO marketing_root_derivative_draft(image_uuid) VALUES(?)", image.toString());
        var key=java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var lineage=mock(RootDerivativeGrantService.class);
        var proof=new RootDerivativeGrantService.DistinctWorkAuthor(UUID.randomUUID(),SOURCE_HASH,17L,Instant.now());
        when(lineage.lockDistinctWorkAuthor(image,11L,true)).thenReturn(proof);
        var asset=new DerivativeMarketingAssets(jdbc,lineage);
        try(var ignored=publicationApplicationIngress(key,17,8,REVIEW,"/marketing/test-derivative-review")) {
            assertThat(asset.eligibleForReview(image,17,11L)).isEqualTo(proof);
            assertThatThrownBy(()->asset.eligibleForReview(image,18,11L))
                    .isInstanceOf(com.bkanent.common.authz.AuthzException.class)
                    .extracting(e->((com.bkanent.common.authz.AuthzException)e).code())
                    .isEqualTo(com.bkanent.common.authz.AuthzErrorCode.PERMISSION_DENIED);
            assertThatThrownBy(()->asset.eligible(image,17,11L))
                    .isInstanceOf(com.bkanent.common.authz.AuthzException.class)
                    .extracting(e->((com.bkanent.common.authz.AuthzException)e).code())
                    .isEqualTo(com.bkanent.common.authz.AuthzErrorCode.PERMISSION_DENIED);
            when(lineage.lockDistinctWorkAuthor(image,11L,true)).thenThrow(new com.bkanent.common.authz.AuthzException(
                    com.bkanent.common.authz.AuthzErrorCode.PERMISSION_DENIED));
            assertThat(asset.eligibleForReview(image,17,11L)).isNull();
        }
        try(var ignored=publicationApplicationIngress(key,17,8,WRITE,"/marketing/test-derivative-write")) {
            assertThatThrownBy(()->asset.eligibleForReview(image,17,11L))
                    .isInstanceOf(com.bkanent.common.authz.AuthzException.class)
                    .extracting(e->((com.bkanent.common.authz.AuthzException)e).code())
                    .isEqualTo(com.bkanent.common.authz.AuthzErrorCode.PERMISSION_DENIED);
        }
    }

    private com.bkanent.common.authz.AuthzRequestScope.Scope publicationApplicationIngress(
            java.security.KeyPair key,long actor,long department,String op,String path) {
        return publicationApplicationIngress(key,actor,department,op,path,11L);
    }
    private com.bkanent.common.authz.AuthzRequestScope.Scope publicationApplicationIngress(
            java.security.KeyPair key,long actor,long department,String op,String path,long company) {
        var now=Instant.now();
        long issued=now.getEpochSecond();
        String id=Long.toString(actor),audience="marketing-content-service",keyId="application-fixture",token="synthetic-application-token";
        String nonce=java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(new java.security.SecureRandom().generateSeed(32));
        byte[] body="{\"confirm\":true}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String hash=com.bkanent.common.authz.AuthzCanonicalHash.bodyHash(body);
        var ids=Map.of(AuthzContract.COMPANY_IDENTITY,company,AuthzContract.DEPARTMENT_IDENTITY,department);
        var binding=new com.bkanent.common.authz.RequestBinding("gateway",audience,"PUT",path,path,List.of(),
                UUID.randomUUID().toString(),null,null,hash,hash,nonce,issued,issued+60);
        var ops=List.of(op);
        var snapshot=com.bkanent.common.authz.AuthzSignature.sign(new com.bkanent.common.authz.AuthorizationSnapshot(
                id,1,1,false,com.bkanent.common.authz.AuthzOperationPolicy.requiredPermissions(ops),null,ids,"Ed25519",keyId,null),
                key.getPrivate());
        String policy=com.bkanent.common.authz.AuthzCanonicalHash.snapshotHash(snapshot);
        var context=com.bkanent.common.authz.AuthzSignature.sign(new AuthorizationContext(id,1,1,policy,ops,audience,binding.requestId(),
                null,null,hash,com.bkanent.common.authz.AuthzCanonicalHash.resolveRequestHash(token,binding),nonce,issued,issued+60,
                issued+120,ids,"Ed25519",keyId,null),key.getPrivate());
        var fresh=com.bkanent.common.authz.AuthzSignature.sign(new com.bkanent.common.authz.AuthzFreshness(id,1,1,
                com.bkanent.common.authz.AuthorizationStatus.ACTIVE,policy,issued,issued+30,nonce,"Ed25519",keyId,null),key.getPrivate());
        return com.bkanent.common.authz.AuthzRequestScope.verifyAndOpen(new com.bkanent.common.authz.AuthzResponse(snapshot,context,fresh),
                binding,token,audience,"PUT",path,null,body,Map.of(keyId,key.getPublic()),now);
    }

    private void preparePendingImageReview(Path dir) throws Exception {
        var signed=new NativeSignedMarketingDispatch();
        var root=saveRequest(null);
        var saved=signed.send(source(root,signed.send(root),available("21","v1","3200000.00","2BR")));
        assertThat(saved.path("status").textValue()).isEqualTo("SUCCEEDED");
        var original=saved.at("/payload/ref");
        var image=success(51,SOURCE_HASH); // 隔离样本：素材工人已验的合成 PNG，实际使用渲染器读取并验哈希。
        var keys=java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        try (var scope=com.bkanent.marketing.handoff.MarketingRecoveryBridgeChecks.signedFixtureImageWriter(keys,51,WRITE)) {
            tx.executeWithoutResult(status->{
                assertThat(selection.publishPrivate(image)).isEqualTo(image);
                assertThat(selection.select(new DraftRef(original.path("contentId").asText(),
                        original.path("revision").asLong(),original.path("contentHash").asText()),image)).isEqualTo(image);
            });
        }
        var wrong=imageSubmit(original,new ImageRef(image.imageUuid(),image.version(),FACT_HASH));
        assertThat(signed.send(wrong).at("/payload/code").textValue()).isEqualTo("DRAFT_IMAGE_SELECTION_CHANGED");
        var request=imageSubmit(original,image);
        assertThatThrownBy(()->signed.send(request,true)).isInstanceOf(com.bkanent.common.rag.RagException.class);
        var wait=signed.send(request);
        assertThat(wait.path("status").textValue()).isEqualTo("WAITING_HUMAN");
        var review=wait.at("/payload/view/draft");
        assertThat(review.at("/ref/revision").longValue()).isEqualTo(original.path("revision").longValue()+1);
        assertThat(review.at("/ref/contentHash").textValue()).isNotEqualTo(original.path("contentHash").textValue());
        assertThat(artifacts.verifiedRenderedHashes(original.path("contentId").asText(),review.at("/ref/revision").longValue(),review))
                .singleElement().isNotEqualTo(SOURCE_HASH);
        assertThat(signed.send(request)).isEqualTo(wait);
        writeBridge(dir.resolve("pending-image-submit.json"),request);
        writeBridge(dir.resolve("pending-image-wait.json"),wait);
        var read=MarketingPendingReviewReader.read(jdbc,json,51,11,8,clock.instant(),500);
        assertThat(read.blocked()).isFalse();
        assertThat(read.items()).hasSize(2);
        var hint="UPDATE marketing_workflow_draft SET current_revision=? WHERE content_id=?";
        assertThat(jdbc.update(hint,original.path("revision").longValue(),original.path("contentId").textValue())).isOne();
        try {
            var changed=MarketingPendingReviewReader.read(jdbc,json,51,11,8,clock.instant(),500);
            assertThat(changed.blocked()).isTrue();
            assertThat(changed.items()).noneMatch(item->item.content().equals(original.path("contentId").textValue()));
        } finally {
            jdbc.update(hint,review.at("/ref/revision").longValue(),original.path("contentId").textValue());
        }
        var archive="SELECT details_json FROM marketing_workflow_draft_audit WHERE task_id=? AND event_kind='AUTHENTICATED_REVIEW_OPENED'";
        var edit="UPDATE marketing_workflow_draft_audit SET details_json=? WHERE task_id=? AND event_kind='AUTHENTICATED_REVIEW_OPENED'";
        var task=request.path("messageId").textValue();
        var proof=jdbc.queryForObject(archive,String.class,task);
        assertThat(jdbc.update(edit,"{}",task)).isOne();
        try {
            assertThat(signed.send(request)).isEqualTo(wait);
            assertThat(jdbc.queryForObject(archive,String.class,task)).isEqualTo("{}");
            var legacy=MarketingPendingReviewReader.read(jdbc,json,51,11,8,clock.instant(),500);
            assertThat(legacy.blocked()).isTrue();
            assertThat(legacy.items()).noneMatch(item->item.content().equals(original.path("contentId").textValue()));
        } finally {
            jdbc.update(edit,proof,task);
        }
        System.out.println("HANDOFF_MARKETING_PENDING_IMAGE_SIGNED_SELECTION_AND_DERIVATION_OK");
    }

    private JsonNode sendForColdReview(JsonNode envelope) {
        var operation="RESUME_HUMAN".equals(envelope.path("kind").asText())?REVIEW:WRITE;
        return asWorkflowActor(operation,"51",envelope.path("workflowId").textValue(),"fixture-session",11L,8L,
                ()->handler.handle(context(envelope)));
    }

    private void prepareColdPendingReview(Path dir) throws Exception {
        clock.now=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        var root=saveRequest(null);
        var saved=sendForColdReview(source(root,sendForColdReview(root),available("21","v1","3200000.00","2BR")));
        assertThat(saved.path("status").textValue()).isEqualTo("SUCCEEDED");
        var start=submit(saved.at("/payload/ref"));
        var pending=sendForColdReview(start);
        assertThat(pending.path("status").textValue()).isEqualTo("WAITING_HUMAN");
        writeBridge(dir.resolve("pending-submit.json"),start);
        writeBridge(dir.resolve("pending-wait.json"),pending);
        preparePendingImageReview(dir);
        com.bkanent.marketing.handoff.MarketingRecoveryBridgeChecks.pendingCase(jdbc,json,dir,true);
    }

    @Test
    void nativePendingReviewCaseSurvivesColdRestartWithoutReceipt() throws Exception {
        String bridge=System.getenv("BK_SAVE_LINEAGE_BRIDGE_DIR");
        org.junit.jupiter.api.Assumptions.assumeTrue(bridge!=null && System.getenv("BK_SAVE_LINEAGE_MYSQL_PORT")!=null);
        var dir=Path.of(bridge);
        com.bkanent.marketing.handoff.MarketingRecoveryBridgeChecks.pendingCase(jdbc,json,dir,false);
        var request=awaitBridge(dir.resolve("pending-submit.json"));
        var wait=awaitBridge(dir.resolve("pending-wait.json"));
        var at=Instant.parse(wait.path("sentAt").textValue());
        assertThat(MarketingPendingReviewReader.read(jdbc,json,51,11,8,at,500).items())
                .filteredOn(item->item.waitMessage().equals(wait.path("messageId").textValue()))
                .singleElement().satisfies(item->{
                    assertThat(item.waitMessage()).isEqualTo(wait.path("messageId").textValue());
                    assertThat(item.challenge()).isEqualTo(wait.at("/payload/challengeId").textValue());
                    assertThat(item.hash()).isEqualTo(request.at("/payload/draft/contentHash").textValue());
                    assertThat(item.revision()).isEqualTo(request.at("/payload/draft/revision").longValue());
                });
        var imageWait=awaitBridge(dir.resolve("pending-image-wait.json"));
        var imageDraft=imageWait.at("/payload/view/draft");
        var imageRef=imageDraft.path("ref");
        var imageOpen=Instant.parse(imageWait.path("sentAt").textValue());
        assertThat(MarketingPendingReviewReader.read(jdbc,json,51,11,8,imageOpen,500).items())
                .filteredOn(item->item.waitMessage().equals(imageWait.path("messageId").textValue()))
                .singleElement().satisfies(item->{
                    assertThat(item.challenge()).isEqualTo(imageWait.at("/payload/challengeId").textValue());
                    assertThat(item.revision()).isEqualTo(imageRef.path("revision").longValue());
                    assertThat(item.hash()).isEqualTo(imageRef.path("contentHash").textValue());
                });
        assertThat(artifacts.verifiedRenderedHashes(imageRef.path("contentId").textValue(),imageRef.path("revision").longValue(),imageDraft))
                .singleElement().isNotEqualTo(SOURCE_HASH);
        assertThat(MarketingPendingReviewReader.read(jdbc,json,51,11,8,
                Instant.parse(imageWait.at("/payload/expiresAt").textValue()),500))
                .isEqualTo(new MarketingPendingReviewReader.Coverage(false,List.of()));
        System.out.println("HANDOFF_MARKETING_PENDING_IMAGE_ORIGINAL_DERIVATION_MYSQL_COLD_OK");
        System.out.println("HANDOFF_MARKETING_PENDING_REVIEW_TRUE_CASE_MYSQL_COLD_OK");
    }

    private void exerciseReturn(Path dir) throws Exception {
        JsonNode saved = null;
        for (int n : new int[]{1, 3, 4, 5}) {
            var request = awaitBridge(dir.resolve("return-in-" + n));
            var reply = n == 5 ? sendForLineage(request, 8, REVIEW) : sendForLineage(request, 8);
            if (n == 3) saved = reply;
            if (n == 4) {
                var live=MarketingPendingReviewReader.read(jdbc,json,41,11,8,clock.instant(),500);
                assertThat(live.blocked()).isFalse();
                assertThat(live.items()).containsExactly(new MarketingPendingReviewReader.Item(
                        saved.at("/payload/ref/contentId").textValue(), saved.at("/payload/ref/revision").longValue(),
                        saved.at("/payload/ref/contentHash").textValue(),reply.path("messageId").textValue(),
                        reply.at("/payload/challengeId").textValue()));
                assertThat(MarketingPendingReviewReader.read(jdbc,json,41,11,9,clock.instant(),500))
                        .isEqualTo(new MarketingPendingReviewReader.Coverage(false,List.of()));
                var requestId=request.path("messageId").textValue();
                var read="SELECT details_json FROM marketing_workflow_draft_audit WHERE task_id=? AND event_kind='AUTHENTICATED_REVIEW_OPENED'";
                var change="UPDATE marketing_workflow_draft_audit SET details_json=? WHERE task_id=? AND event_kind='AUTHENTICATED_REVIEW_OPENED'";
                var original=jdbc.queryForObject(read,String.class,requestId);
                assertThat(jdbc.update(change,"{}",requestId)).isOne();
                try {
                    assertThat(sendForLineage(request,8)).isEqualTo(reply);
                    assertThat(jdbc.queryForObject(read,String.class,requestId)).isEqualTo("{}");
                    assertThat(MarketingPendingReviewReader.read(jdbc,json,41,11,8,clock.instant(),500))
                            .isEqualTo(new MarketingPendingReviewReader.Coverage(true,List.of()));
                } finally {
                    jdbc.update(change,original,requestId);
                }
                assertThat(MarketingPendingReviewReader.read(jdbc,json,41,11,8,
                        Instant.parse(reply.at("/payload/expiresAt").textValue()),500))
                        .isEqualTo(new MarketingPendingReviewReader.Coverage(false,List.of()));
            }
            if (n == 5) {
                var lineage = MarketingReturnLineage.pending(
                        new MarketingSaveLineage.Origin("41", 11, 8, "handoff-return-bridge", "handoff-return-original",
                                request.at("/payload/agentTaskId").textValue()), request, saved.at("/payload/ref"));
                assertThat(MarketingReturnLineageReader.read(jdbc, json, lineage))
                        .contains(new MarketingReturnLineageReader.Receipt(reply.path("messageId").textValue(), true));
                var original = lineage.origin();
                var foreign = new MarketingSaveLineage.Origin("41", 11, 9, original.run(), original.request(), original.rootMessage());
                var reScoped = MarketingReturnLineage.pending(foreign, request, saved.at("/payload/ref"));
                assertThat(MarketingReturnLineageReader.read(jdbc, json, reScoped)).isEmpty();
                assertThat(countWhere("audit", "event_kind='HUMAN_DECISION'")).isOne();
                assertThat(count("approval")).isZero();
                assertThat(MarketingPendingReviewReader.read(jdbc,json,41,11,8,clock.instant(),500))
                        .isEqualTo(new MarketingPendingReviewReader.Coverage(false,List.of()));
                System.out.println("HANDOFF_MARKETING_PENDING_REVIEW_LIVE_SCOPE_LEGACY_EXPIRY_AND_RETURN_OK");
            }
            writeBridge(dir.resolve("return-out-" + n), reply);
        }
        System.out.println("HANDOFF_MARKETING_EXACT_RETURN_RECEIPT_OK");
    }

    private void exerciseApproval(Path dir) throws Exception {
        JsonNode saved = null, decision = null, waiting = null;
        for (int n : new int[]{1, 3, 4, 5, 7}) {
            var request = awaitBridge(dir.resolve("approve-in-" + n));
            MarketingReturnLineage.Pending lineage = null;
            if (n == 7) {
                var origin = new MarketingSaveLineage.Origin("41", 11, 8, "handoff-approve-bridge", "handoff-approve-original",
                        request.at("/payload/agentTaskId").textValue());
                lineage = MarketingReturnLineage.approval(origin, decision, saved.at("/payload/ref"), waiting, request);
                assertThat(MarketingReturnLineageReader.read(jdbc, json, lineage)).isEmpty();
            }
            var reply = sendForLineage(request, 8, n >= 5 ? REVIEW : WRITE);
            if (n == 3) saved = reply;
            if (n == 5) { decision = request; waiting = reply; }
            if (n == 7) {
                var expected = new MarketingReturnLineageReader.Receipt(reply.path("messageId").textValue(), true);
                assertThat(MarketingReturnLineageReader.read(jdbc, json, lineage)).contains(expected);
                var old = lineage.origin();
                var wrong = new MarketingSaveLineage.Origin("41", 11, 9, old.run(), old.request(), old.rootMessage());
                assertThat(MarketingReturnLineageReader.read(jdbc, json,
                        MarketingReturnLineage.approval(wrong, decision, saved.at("/payload/ref"), waiting, request))).isEmpty();
                var changed = request.deepCopy();
                ((ObjectNode) changed).put("messageId", "different-domain-request");
                assertThat(MarketingReturnLineageReader.read(jdbc, json,
                        MarketingReturnLineage.approval(old, decision, saved.at("/payload/ref"), waiting, changed))).isEmpty();
                assertThat(count("approval")).isOne();
                assertThat(countWhere("audit", "event_kind='APPROVAL_FINALIZED'")).isOne();
            }
            writeBridge(dir.resolve("approve-out-" + n), reply);
        }
        System.out.println("HANDOFF_MARKETING_EXACT_APPROVAL_RECEIPT_OK");
    }

    private void exerciseRetainedPrice(Path dir) throws Exception {
        JsonNode original = null, notice = null, choice = null, waiting = null, ref = null;
        for (int n : new int[]{1, 3, 4, 5, 7, 8, 10}) {
            var request = awaitBridge(dir.resolve("keep-in-" + n));
            MarketingReturnLineage.Pending candidate = null;
            if (n == 10) {
                var origin = new MarketingSaveLineage.Origin("41", 11, 8, "handoff-keep-bridge", "handoff-keep-original",
                        request.at("/payload/agentTaskId").textValue());
                candidate = MarketingReturnLineage.approval(origin, choice, ref, waiting, request,
                        new MarketingReturnLineage.PriceChoice(original.at("/payload/approvalId").textValue(),
                                MarketingReturnLineage.requestHash(notice)));
                assertThat(MarketingReturnLineageReader.read(jdbc, json, candidate)).isEmpty();
            }
            var reply = sendForLineage(request, 8, n >= 5 ? REVIEW : WRITE);
            if (n == 3) ref = reply.at("/payload/ref");
            if (n == 5) original = request;
            if (n == 7) notice = reply;
            if (n == 8) { choice = request; waiting = reply; }
            if (n == 10) {
                assertThat(reply.at("/payload/draft/ref")).isEqualTo(ref);
                assertThat(MarketingReturnLineageReader.read(jdbc, json, candidate))
                        .contains(new MarketingReturnLineageReader.Receipt(reply.path("messageId").textValue(), true));
            }
            writeBridge(dir.resolve("keep-out-" + n), reply);
        }
        System.out.println("HANDOFF_MARKETING_EXACT_KEEP_RECEIPT_OK");
    }

    private JsonNode sendForLineage(JsonNode envelope, long department) {
        return sendForLineage(envelope, department, WRITE);
    }

    private JsonNode sendForLineage(JsonNode envelope, long department, String operation) {
        return asWorkflowActor(operation, "41", envelope.path("workflowId").textValue(), "fixture-session", 11L,
                department, () -> handler.handle(context(envelope)));
    }

    private JsonNode awaitBridge(Path file) throws Exception {
        for (int attempt = 0; attempt < 350 && !Files.exists(file); attempt++) Thread.sleep(200);
        return json.readTree(file.toFile());
    }

    private void writeBridge(Path file, JsonNode content) throws Exception {
        var temp = Files.createTempFile(file.getParent(), "market-bridge-", ".tmp");
        Files.writeString(temp, content.toString());
        Files.move(temp, file, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    }

    @Test
    void originalApprovalRequiresFinalEvidenceAndBecomesHistoricalAfterRevisionChanges() {
        var listing = available("21", "v1", "3200000.00", "2BR");
        var initial = saveRequest(null);
        var saved = sendForLineage(source(initial, sendForLineage(initial, 8), listing), 8).at("/payload/ref");
        var submit = submit(saved);
        var decision = human(submit, sendForLineage(submit, 8), "APPROVE", json.createObjectNode());
        decision.withObjectProperty("payload").put("decisionId", decision.path("messageId").textValue());
        var waiting = sendForLineage(decision, 8, REVIEW);
        var resume = source(submit, waiting, listing);
        var origin = new MarketingSaveLineage.Origin("41", 11, 8, "workflow", "original-approve",
                submit.path("messageId").textValue());
        var pending = MarketingReturnLineage.approval(origin, decision, saved, waiting, resume);
        assertThat(MarketingReturnLineageReader.read(jdbc, json, pending)).isEmpty();
        var approved = sendForLineage(resume, 8, REVIEW);
        var receipt = approved.path("messageId").textValue();
        assertThat(MarketingReturnLineageReader.read(jdbc, json, pending))
                .contains(new MarketingReturnLineageReader.Receipt(receipt, true));
        assertThat(sendForLineage(resume, 8, REVIEW)).isEqualTo(approved);
        assertThat(count("approval")).isOne();
        assertThat(countWhere("audit", "event_kind='APPROVAL_FINALIZED'")).isOne();
        var update = saveRequest(saved);
        var revision = sendForLineage(source(update, sendForLineage(update, 8), listing), 8);
        assertThat(revision.at("/payload/ref/revision").asInt()).isEqualTo(2);
        assertThat(MarketingReturnLineageReader.read(jdbc, json, pending))
                .contains(new MarketingReturnLineageReader.Receipt(receipt, false));
    }

    @Test
    void retainedPriceUsesOnlyExactNoticeOriginalApprovalAndSuccessfulKeep() {
        var initial = saveRequest(null);
        var original = available("21", "v1", "100", "2BR");
        var second = available("21", "v2", "200", "2BR");
        var third = available("21", "v3", "300", "2BR");
        var saved = sendForLineage(source(initial, sendForLineage(initial, 8), original), 8).at("/payload/ref");
        var submit = submit(saved);
        var review = human(submit, sendForLineage(submit, 8), "APPROVE", json.createObjectNode());
        review.withObjectProperty("payload").put("decisionId", review.path("messageId").textValue());
        var firstNotice = sendForLineage(source(submit, sendForLineage(review, 8, REVIEW), second), 8, REVIEW);
        var firstKeep = human(submit, firstNotice, "KEEP_DRAFT_PRICE", json.createObjectNode());
        firstKeep.withObjectProperty("payload").put("decisionId", firstKeep.path("messageId").textValue());
        var firstWait = sendForLineage(firstKeep, 8, REVIEW);
        var changed = source(submit, firstWait, third);
        var origin = new MarketingSaveLineage.Origin("41", 11, 8, "workflow", "keep-first", submit.path("messageId").textValue());
        var approval = review.at("/payload/approvalId").textValue();
        var priorProof = new MarketingReturnLineage.PriceChoice(approval, MarketingReturnLineage.requestHash(firstNotice));
        var nextNotice = sendForLineage(changed, 8, REVIEW);
        assertThat(nextNotice.path("status").textValue()).isEqualTo("WAITING_HUMAN");
        assertThat(MarketingReturnLineageReader.read(jdbc, json, MarketingReturnLineage.approval(origin, firstKeep,
                saved, firstWait, changed, priorProof))).isEmpty();
        var lastKeep = human(submit, nextNotice, "KEEP_DRAFT_PRICE", json.createObjectNode());
        lastKeep.withObjectProperty("payload").put("decisionId", lastKeep.path("messageId").textValue());
        var wait = sendForLineage(lastKeep, 8, REVIEW);
        var resume = source(submit, wait, third);
        var link = new MarketingReturnLineage.PriceChoice(approval, MarketingReturnLineage.requestHash(nextNotice));
        var lastOrigin = new MarketingSaveLineage.Origin("41", 11, 8, "workflow", "keep-last", origin.rootMessage());
        var pending = MarketingReturnLineage.approval(lastOrigin, lastKeep, saved, wait, resume, link);
        assertThat(MarketingReturnLineageReader.read(jdbc, json, pending)).isEmpty();
        var approved = sendForLineage(resume, 8, REVIEW);
        assertThat(approved.at("/payload/approvalId").textValue()).isEqualTo(approval)
                .isNotEqualTo(lastKeep.at("/payload/approvalId").textValue());
        assertThat(MarketingReturnLineageReader.read(jdbc, json, pending))
                .contains(new MarketingReturnLineageReader.Receipt(approved.path("messageId").textValue(), true));
        assertThat(MarketingReturnLineageReader.read(jdbc, json, MarketingReturnLineage.approval(lastOrigin, lastKeep,
                saved, wait, resume, priorProof))).isEmpty();
        var wrongApproval = new MarketingReturnLineage.PriceChoice("other-original", link.noticeHash());
        assertThat(MarketingReturnLineageReader.read(jdbc, json, MarketingReturnLineage.approval(lastOrigin, lastKeep,
                saved, wait, resume, wrongApproval))).isEmpty();
        var foreign = new MarketingSaveLineage.Origin("41", 11, 9, "workflow", "keep-last", origin.rootMessage());
        assertThat(MarketingReturnLineageReader.read(jdbc, json, MarketingReturnLineage.approval(foreign, lastKeep,
                saved, wait, resume, link))).isEmpty();
        assertThat(sendForLineage(resume, 8, REVIEW)).isEqualTo(approved);
        assertThat(count("approval")).isOne();
        assertThat(countWhere("audit", "event_kind='PRICE_RETAINED'")).isOne();
    }

    @Test
    void originalReturnReceiptRequiresExactMessageScopeAndRevisionWithoutBackfill() {
        var initial = saveRequest(null);
        var saved = sendForLineage(source(initial, sendForLineage(initial, 8),
                available("21", "v1", "3200000.00", "2BR")), 8).at("/payload/ref");
        var submit = submit(saved);
        var waiting = sendForLineage(submit, 8);
        var decision = human(submit, waiting, "RETURN_FOR_CHANGES", json.createObjectNode().put("reason", "原决定"));
        decision.withObjectProperty("payload").put("decisionId", decision.path("messageId").textValue());
        var origin = new MarketingSaveLineage.Origin("41", 11, 8, "workflow", "original-return",
                submit.path("messageId").textValue());
        var pending = MarketingReturnLineage.pending(origin, decision, saved);
        assertThat(MarketingReturnLineageReader.read(jdbc, json, pending)).isEmpty();
        var returned = sendForLineage(decision, 8, REVIEW);
        var expected = new MarketingReturnLineageReader.Receipt(returned.path("messageId").textValue(), true);
        assertThat(MarketingReturnLineageReader.read(jdbc, json, pending)).contains(expected);
        var changed = decision.deepCopy();
        changed.withObjectProperty("payload").withObjectProperty("answers").put("reason", "改了原请求");
        assertThat(MarketingReturnLineageReader.read(jdbc, json, MarketingReturnLineage.pending(origin, changed, saved))).isEmpty();
        assertThat(sendForLineage(decision, 9, REVIEW)).isEqualTo(returned);
        var newDepartment = new MarketingSaveLineage.Origin("41", 11, 9, "workflow", "original-return", origin.rootMessage());
        assertThat(MarketingReturnLineageReader.read(jdbc, json, MarketingReturnLineage.pending(newDepartment, decision, saved))).isEmpty();
        assertThat(countWhere("audit", "event_kind='HUMAN_DECISION'")).isOne();
        var update = saveRequest(saved);
        var newDraft = sendForLineage(source(update, sendForLineage(update, 8),
                available("21", "v1", "3200000.00", "2BR")), 8);
        assertThat(newDraft.at("/payload/ref/revision").asInt()).isEqualTo(2);
        assertThat(MarketingReturnLineageReader.read(jdbc, json, pending))
                .contains(new MarketingReturnLineageReader.Receipt(expected.resultMessage(), false));
        var next = submit(newDraft.at("/payload/ref"));
        var legacy = human(next, sendForLineage(next, 8), "RETURN_FOR_CHANGES", json.createObjectNode().put("reason", "旧归属缺失"));
        legacy.withObjectProperty("payload").put("decisionId", legacy.path("messageId").textValue());
        var legacyReply = asWorkflowActor(REVIEW, "41", "workflow", "fixture-session", () -> handler.handle(context(legacy)));
        assertThat(sendForLineage(legacy, 8, REVIEW)).isEqualTo(legacyReply);
        var legacyOrigin = new MarketingSaveLineage.Origin("41", 11, 8, "workflow", "legacy-decision",
                next.path("messageId").textValue());
        assertThat(MarketingReturnLineageReader.read(jdbc, json,
                MarketingReturnLineage.pending(legacyOrigin, legacy, newDraft.at("/payload/ref")))).isEmpty();
        assertThat(count("approval")).isZero();
    }

    @Test
    void reviewReadsNoSourceUntilApprovedAndFreezesExactlyDisplayedRevision() {
        var saved = save("3200000.00");
        var logical = submit(saved.path("ref"));
        var waiting = send(logical, WRITE);
        assertThat(waiting.path("status").asText()).isEqualTo("WAITING_HUMAN");
        assertThat(waiting.at("/payload/view/draft")).isEqualTo(saved);
        assertThat(waiting.at("/payload/subject/resourceType").textValue()).isEqualTo("marketing-draft");
        assertThat(Instant.parse(waiting.at("/payload/expiresAt").textValue())).isEqualTo(clock.now.plusSeconds(1800));
        assertThat(countWhere("audit", "event_kind='LISTING_OBSERVATION'")).isEqualTo(1);

        var approve = human(logical, waiting, "APPROVE", json.createObjectNode());
        var recheck = send(approve, REVIEW);
        assertThat(recheck.at("/payload/request/purpose").textValue()).isEqualTo("MARKETING_DRAFT_CONFIRM");
        assertThat(count("approval")).isZero();
        var verified = source(logical, recheck, available("21", "v1", "3200000", "2BR"));
        var approved = send(verified, REVIEW);
        assertThat(approved.at("/payload/draft")).isEqualTo(saved);
        assertThat(approved.at("/payload/approvalId")).isEqualTo(approve.at("/payload/approvalId"));
        assertThat(approved.at("/payload/approvalId")).isNotEqualTo(waiting.at("/payload/challengeId"));
        assertThat(send(approve, REVIEW)).isEqualTo(recheck);
        assertThat(send(verified, REVIEW)).isEqualTo(approved);
        assertThat(send(logical, WRITE)).isEqualTo(waiting);
        assertThat(count("approval")).isOne();
        assertThat(count("revision")).isOne();
        assertThat(count("receipt")).isEqualTo(5);
        assertThat(send(submit(saved.path("ref")), WRITE).at("/payload/code").asText()).isEqualTo("DRAFT_NOT_AVAILABLE");
    }

    @Test
    void imageSubmitFreezesExactPrivateSelectionsInNewRevisionBeforeHumanApproval() {
        var saved = save("100");
        var first = privatePublication(17);
        var second = privatePublication(17);
        select(saved.path("ref"), first);
        select(saved.path("ref"), second);
        var logical = imageSubmit(saved.path("ref"), second, first);
        assertInvalid(() -> send(logical, REVIEW), "PERMISSION_DENIED");
        var waiting = send(logical, WRITE);
        var reviewed = waiting.at("/payload/view/draft");
        assertThat(waiting.path("status").textValue()).isEqualTo("WAITING_HUMAN");
        assertThat(waiting.at("/payload/humanAction").textValue()).isEqualTo("marketing.review-draft");
        assertThat(waiting.at("/payload/subject/revision").textValue()).isEqualTo("2");
        assertThat(reviewed.path("listingSnapshot")).isEqualTo(saved.path("listingSnapshot"));
        assertThat(reviewed.path("body")).isEqualTo(saved.path("body"));
        assertThat(reviewed.path("assetRefs")).isEqualTo(logical.at("/payload/selectedAssets"));
        assertThat(reviewed.path("assetHash")).isNotEqualTo(saved.path("assetHash"));
        assertThat(reviewed.path("ref").path("contentHash")).isNotEqualTo(saved.path("ref").path("contentHash"));
        assertThat(jdbc.queryForObject("SELECT draft_json FROM marketing_workflow_draft_revision WHERE revision_no=1", String.class))
                .isEqualTo(saved.toString());
        assertThat(send(logical, WRITE)).isEqualTo(waiting);
        assertThat(count("revision")).isEqualTo(2);
        assertThat(count("approval")).isZero();

        var approve = human(logical, waiting, "APPROVE", json.createObjectNode());
        assertInvalid(() -> send(approve, WRITE), "PERMISSION_DENIED");
        var recheck = send(approve, REVIEW);
        assertThat(recheck.at("/payload/request/purpose").textValue()).isEqualTo("MARKETING_DRAFT_CONFIRM");
        assertThat(count("approval")).isZero();
        var current = source(logical, recheck, available("21", "v1", "100", "2BR"));
        var approved = send(current, REVIEW);
        assertThat(approved.at("/payload/draft")).isEqualTo(reviewed);
        assertThat(countWhere("approval", "revision_no=2")).isOne();
        assertThat(send(current, REVIEW)).isEqualTo(approved);
    }

    @Test
    void mcpReceivesTheSameTwoDistinctLabeledImagesShownForReviewInOrder(@TempDir Path staging) throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.getFileStore(staging).supportsFileAttributeView("posix"));
        var initial = saveRequest(null);
        String copy = "第１张图是客厅构想，第２张图为 AI 示意，非实拍，不得作为实际户型证明。请以现场实际房况为准。";
        ((ObjectNode) initial.path("payload")).put("body", copy);
        var saved = send(source(initial, send(initial, WRITE), available("21", "v1", "100", "2BR")), WRITE).path("payload");
        var first = privatePublication(17);
        var secondSource = editedPng();
        var second = privatePublication(17, sha256Bytes(secondSource));
        var font = Path.of(getClass().getResource("/imagelabel/MarketingLabelFixture.ttf").toURI());
        var renderer = new com.bkanent.marketing.imagelabel.AiImageLabelService(font);
        var testArtifacts = new ReviewedImageArtifacts(jdbc, key -> key.endsWith("/" + second.imageUuid() + "/v1.png")
                ? secondSource.clone() : SOURCE_PNG.clone(), renderer);
        var workflow = new MarketingDraftWorkflowService(new MarketingDraftJdbcStore(jdbc, json), selection, json, clock, testArtifacts);
        handler = new MarketingDraftWorkflowHandler(workflow, json);

        select(saved.path("ref"), first);
        select(saved.path("ref"), second);
        var submit = imageSubmit(saved.path("ref"), second, first);
        var waiting = send(submit, WRITE);
        assertThat(waiting.path("status").asText()).isEqualTo("WAITING_HUMAN");
        var ref = waiting.at("/payload/view/draft/ref");
        var id = ref.path("contentId").asText();
        var version = ref.path("revision").longValue();
        var hash = ref.path("contentHash").asText();
        var authority = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var proxy = new org.springframework.aop.framework.ProxyFactory(workflow);
        proxy.addAdvice(new org.springframework.transaction.interceptor.TransactionInterceptor(
                new DataSourceTransactionManager(jdbc.getDataSource()),
                new org.springframework.transaction.annotation.AnnotationTransactionAttributeSource()));
        var ingress = new AuthzIngressFilter("/marketing", "marketing-content-service", AuthzContract.MAX_BODY_BYTES,
                Map.of("fixture-preview", ServiceIdentityCrypto.encodePublicKey(authority.getPublic())));
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(
                new DraftReviewImageController((MarketingDraftWorkflowService) proxy.getProxy()))
                .setControllerAdvice(new AuthzRestExceptionHandler()).addFilters(ingress).build();
        String reviewPath = "/marketing/draft-images/drafts/" + id + "/reviews/" + version + "/" + hash + "/images/";
        var firstResponse = signedPreview(mvc, authority, reviewPath + first.imageUuid(), "17", REVIEW);
        var secondResponse = signedPreview(mvc, authority, reviewPath + second.imageUuid(), "17", REVIEW);
        for (var response : List.of(firstResponse, secondResponse)) {
            assertThat(response.getStatus()).isEqualTo(200);
            assertThat(response.getContentType()).isEqualTo("image/png");
            assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
            assertThat(response.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
        }
        var altered = signedPreview(mvc, authority, reviewPath.replace(hash, "0".repeat(64)) + first.imageUuid(), "17", REVIEW);
        assertThat(altered.getStatus()).isEqualTo(404);
        assertThat(altered.getContentAsByteArray()).isEmpty();
        assertThat(signedPreview(mvc, authority, reviewPath + first.imageUuid(), "18", REVIEW).getStatus()).isEqualTo(404);
        assertThat(signedPreview(mvc, authority, reviewPath + first.imageUuid(), "17", WRITE).getStatus()).isEqualTo(403);
        byte[] previewFirst = firstResponse.getContentAsByteArray();
        byte[] previewSecond = secondResponse.getContentAsByteArray();
        assertThat(previewFirst).isEqualTo(renderer.label(SOURCE_PNG, first.contentHash()).bytes()).isNotEqualTo(SOURCE_PNG);
        assertThat(previewSecond).isEqualTo(renderer.label(secondSource, second.contentHash()).bytes()).isNotEqualTo(secondSource);
        assertThat(previewFirst).isNotEqualTo(previewSecond);
        // HTTP 预览字节必须命中这次审核随两张图分别冻结的摘要。
        String digestQuery = """
                SELECT rendered_hash FROM marketing_reviewed_image_artifact
                WHERE content_id=? AND draft_revision=? AND image_uuid=?
                """;
        assertThat(sha256Bytes(previewFirst)).isEqualTo(jdbc.queryForObject(digestQuery,
                String.class, id, version, first.imageUuid().toString()));
        assertThat(sha256Bytes(previewSecond)).isEqualTo(jdbc.queryForObject(digestQuery,
                String.class, id, version, second.imageUuid().toString()));

        var channel = new LocalPublicationChannel(staging, new ApprovedPublicationContent(jdbc, json), testArtifacts);
        var account = LocalPublicationChannel.ACCOUNT;
        var beforeApproval = tx.execute(status -> channel.port().resolveApprovedContent(ref, account));
        assertThat(beforeApproval).isNull();
        assertThat(channel.submissions()).isEmpty();
        var recheck = send(human(submit, waiting, "APPROVE", json.createObjectNode()), REVIEW);
        assertThat(send(source(submit, recheck, available("21", "v1", "100", "2BR")), REVIEW).path("status").asText())
                .isEqualTo("SUCCEEDED");
        var content = tx.execute(status -> channel.port().resolveApprovedContent(ref, account));
        assertThat(content).isNotNull();
        assertThat(content.uses()).extracting(DepartmentPublicationAuthority.Use::imageUuid)
                .containsExactly(second.imageUuid().toString(), first.imageUuid().toString());

        // Simulate an already-approved revision from before the new wording check.
        var priorDraft = content.approvedDraft().path("draft");
        var oldUnsafeDraft = (ObjectNode) priorDraft.deepCopy();
        oldUnsafeDraft.put("body", "图片仅供参考，但图二反映的是本房实际户型。");
        jdbc.update("UPDATE marketing_workflow_draft_revision SET draft_json=? WHERE content_id=? AND revision_no=?",
                oldUnsafeDraft.toString(), id, version);
        var historical = new ApprovedPublicationContent(jdbc, json).find(ref, account);
        assertThat(historical).isNotNull();
        var alreadyApproved = tx.execute(status -> channel.port().resolveApprovedContent(ref, account));
        assertThat(alreadyApproved).isNull();
        var rejected = tx.execute(status -> channel.port().publish(account, historical, Instant.now().plusSeconds(30)));
        assertThat(rejected.status()).isEqualTo(VerifiedPublicationPort.DeliveryStatus.FAILED);
        assertThat(channel.submissions()).isEmpty();
        assertThat(count("approval")).isOne();
        jdbc.update("UPDATE marketing_workflow_draft_revision SET draft_json=? WHERE content_id=? AND revision_no=?",
                priorDraft.toString(), id, version);

        // The stored commitment is unchanged, but the second image in channel order is now raw, unlabeled bytes.
        jdbc.update("UPDATE marketing_reviewed_image_artifact SET png_bytes=? WHERE content_id=? AND draft_revision=? AND image_uuid=?",
                SOURCE_PNG, id, version, first.imageUuid().toString());
        var failed = tx.execute(status -> channel.port().publish(account, content, Instant.now().plusSeconds(30)));
        assertThat(failed.status()).isEqualTo(VerifiedPublicationPort.DeliveryStatus.FAILED);
        assertThat(channel.submissions()).isEmpty();
        assertThat(staging.toFile().list()).isEmpty();

        jdbc.update("UPDATE marketing_reviewed_image_artifact SET png_bytes=? WHERE content_id=? AND draft_revision=? AND image_uuid=?",
                previewFirst, id, version, first.imageUuid().toString());
        var published = tx.execute(status -> channel.port().publish(account, content, Instant.now().plusSeconds(30)));
        assertThat(published.status()).isEqualTo(VerifiedPublicationPort.DeliveryStatus.SUCCEEDED);
        assertThat(channel.submissions()).hasSize(1);
        var actual = channel.submissions().get(0);
        assertThat(actual.title()).isEqualTo("Draft title");
        assertThat(actual.body()).isEqualTo(copy);
        assertThat(actual.images()).hasSize(2);
        assertThat(actual.images().get(0)).isEqualTo(previewSecond);
        assertThat(actual.images().get(1)).isEqualTo(previewFirst);
        assertThat(staging.toFile().list()).isEmpty();
        checkSameOrderedImagesAtMq(content, historical, testArtifacts, previewFirst, previewSecond, first, second);
    }

    private void checkSameOrderedImagesAtMq(VerifiedPublicationPort.PreparedContent content,
            VerifiedPublicationPort.PreparedContent historical, ReviewedImageArtifacts artifacts,
            byte[] previewFirst, byte[] previewSecond, ImageRef first, ImageRef second) throws Exception {
        if (!Boolean.getBoolean("publicationMqLabelRehearsal")) return;
        String namesrv = System.getProperty("publicationMqTestNamesrv", "");
        String topic = System.getProperty("publicationMqLabelTopic", "");
        assertThat(namesrv).matches("127[.]0[.]0[.]1:[0-9]{4,5}");
        assertThat(topic).matches("bk-marketing-publication-it-[A-Za-z0-9_-]{1,65}");
        var producer = new org.apache.rocketmq.client.producer.DefaultMQProducer("label-mq-" + java.util.UUID.randomUUID());
        producer.setNamesrvAddr(namesrv);
        producer.setVipChannelEnabled(false);
        producer.setRetryTimesWhenSendFailed(0);
        producer.setRetryAnotherBrokerWhenNotStoreOK(false);
        var puller = new org.apache.rocketmq.client.consumer.DefaultMQPullConsumer("label-read-" + java.util.UUID.randomUUID());
        puller.setNamesrvAddr(namesrv);
        puller.setVipChannelEnabled(false);
        puller.setBrokerSuspendMaxTimeMillis(1000);
        puller.setConsumerTimeoutMillisWhenSuspend(3000);
        producer.start();
        try {
            puller.start();
            var queues = puller.fetchSubscribeMessageQueues(topic);
            assertThat(queues).hasSize(1);
            var queue = queues.iterator().next();
            assertThat(puller.maxOffset(queue)).isZero();
            var port = com.bkanent.marketing.campaign.LocalPublicationMqFixture.queueForLabelTest(producer,
                    new ApprovedPublicationContent(jdbc, json), artifacts, json, topic);
            var original = content.approvedDraft().path("draft");
            var ref = original.path("ref");
            // 本探针只验证 MQ 适配器的出站字节证据，实际持久占用与权限由独立跨进程工作流验证。
            var types = List.of(new com.bkanent.marketing.campaign.DepartmentPublicationDeliveryLedger.RightUse(
                            "proof-first", first.imageUuid().toString(), first.version(), first.contentHash(), "SALES_PROMOTION"),
                    new com.bkanent.marketing.campaign.DepartmentPublicationDeliveryLedger.RightUse(
                            "proof-second", second.imageUuid().toString(), second.version(), second.contentHash(), "SALES_PROMOTION"));
            var facts = new com.bkanent.marketing.campaign.DepartmentPublicationDeliveryLedger.Facts(17, 24, 7, 1,
                    VerifiedPublicationPort.Queue.LEDGER_PLATFORM, "label-plan", 1, "a".repeat(64),
                    ref.path("contentId").asText(), ref.path("revision").asLong(), ref.path("contentHash").asText(), types);
            var key = new com.bkanent.marketing.campaign.DepartmentPublicationDeliveryLedger.Key("label-proof", "confirm");
            var attempt = new com.bkanent.marketing.campaign.DepartmentPublicationDeliveryLedger.Attempt(
                    "label-attempt", "label-receipt", 2,
                    com.bkanent.marketing.campaign.DepartmentPublicationDeliveryLedger.Status.CLAIMED, null, null,
                    Instant.now().plusSeconds(10), key, facts);

            assertThat(port.enqueue(attempt, historical, Instant.now().plusSeconds(5)))
                    .isEqualTo(VerifiedPublicationPort.DeliveryStatus.FAILED);
            var reversed = (ObjectNode) content.approvedDraft().deepCopy();
            ((ObjectNode) reversed.path("draft")).putArray("assetRefs")
                    .add(original.at("/assetRefs/1")).add(original.at("/assetRefs/0"));
            assertThat(port.enqueue(attempt, new VerifiedPublicationPort.PreparedContent(reversed, content.uses()),
                    Instant.now().plusSeconds(5))).isEqualTo(VerifiedPublicationPort.DeliveryStatus.FAILED);
            String replace = "UPDATE marketing_reviewed_image_artifact SET png_bytes=? WHERE content_id=? AND draft_revision=? AND image_uuid=?";
            jdbc.update(replace, SOURCE_PNG, facts.contentId(), facts.contentRevision(), first.imageUuid().toString());
            assertThat(port.enqueue(attempt, content, Instant.now().plusSeconds(5)))
                    .isEqualTo(VerifiedPublicationPort.DeliveryStatus.FAILED);
            assertThat(puller.maxOffset(queue)).isZero();
            jdbc.update(replace, previewFirst, facts.contentId(), facts.contentRevision(), first.imageUuid().toString());
            assertThat(port.enqueue(attempt, content, Instant.now().plusSeconds(5)))
                    .isEqualTo(VerifiedPublicationPort.DeliveryStatus.ENQUEUED);
            var actual = puller.pullBlockIfNotFound(queue, "*", 0, 10);
            assertThat(actual.getMsgFoundList()).singleElement().satisfies(message -> {
                assertThat(message.getKeys()).isEqualTo(attempt.attemptId());
                JsonNode body = json.readTree(message.getBody());
                assertThat(body.path("images")).isEqualTo(original.path("assetRefs"));
                assertThat(body.path("reviewedImageSha256s")).isEqualTo(json.valueToTree(
                        List.of(sha256Bytes(previewSecond), sha256Bytes(previewFirst))));
                assertThat(body.path("images").valueStream().toList()).allSatisfy(image -> assertThat(image.size()).isEqualTo(3));
            });
            assertThat(puller.maxOffset(queue)).isEqualTo(1);
            System.out.println("ORDERED_REVIEWED_AI_PNGS_ROCKETMQ_OK");
        } finally {
            puller.shutdown();
            producer.shutdown();
        }
    }

    private static org.springframework.mock.web.MockHttpServletResponse signedPreview(
            org.springframework.test.web.servlet.MockMvc mvc, java.security.KeyPair authority,
            String path, String actor, String operation) throws Exception {
        return signedDraftCall(mvc, authority, "GET", path, actor, operation,
                Map.of("BROKER", Long.parseLong(actor)), org.springframework.http.MediaType.APPLICATION_JSON, new byte[0]);
    }

    private static org.springframework.mock.web.MockHttpServletResponse signedDraftCall(
            org.springframework.test.web.servlet.MockMvc mvc, java.security.KeyPair authority,
            String method, String uri, String actor, String operation, Map<String, Long> identities,
            org.springframework.http.MediaType type, byte[] body) throws Exception {
        String service = "marketing-content-service";
        String key = "fixture-preview";
        String token = "fixture-preview-token";
        var salt = new byte[32];
        new java.security.SecureRandom().nextBytes(salt);
        String nonce = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(salt);
        String digest = AuthzCanonicalHash.bodyHash(body);
        long now = Instant.now().getEpochSecond();
        var permissions = List.of(operation);
        var target = java.net.URI.create(uri);
        var path = target.getPath();
        var binding = new RequestBinding("gateway", service, method, path, path, AuthzWireCodec.parseQuery(target.getRawQuery()),
                UUID.randomUUID().toString(), null, null, digest, digest, nonce, now, now + 60);
        var snap = AuthzSignature.sign(new AuthorizationSnapshot(actor, 1, 1, false, permissions, null, identities,
                AuthzContract.ALGORITHM, key, null), authority.getPrivate());
        String hash = AuthzCanonicalHash.snapshotHash(snap);
        var context = AuthzSignature.sign(new AuthorizationContext(actor, 1, 0, hash, permissions, service,
                binding.requestId(), null, null, digest, AuthzCanonicalHash.resolveRequestHash(token, binding),
                nonce, now, now + 60, now + 300, identities, AuthzContract.ALGORITHM, key, null), authority.getPrivate());
        var freshness = AuthzSignature.sign(new AuthzFreshness(actor, 1, 0, AuthorizationStatus.ACTIVE, hash,
                now, now + 30, nonce, AuthzContract.ALGORITHM, key, null), authority.getPrivate());
        return mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .request(org.springframework.http.HttpMethod.valueOf(method), target).contentType(type).content(body)
                .header("Authorization", "Bearer " + token)
                .header(AuthzTransportHeaders.REQUEST_BINDING_HEADER, AuthzWireCodec.encodeBinding(binding))
                .header(AuthzTransportHeaders.RESPONSE_HEADER, AuthzWireCodec.encodeResponse(new AuthzResponse(snap, context, freshness))))
                .andReturn().getResponse();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "装修实拍",
            "图片为 AI 示意，实际户型以图为准。",
            "非实拍；本房实际装修请以图片为准。",
            "实际房况详见上图。",
            "看图即可确认房屋真实现状。",
            "非实拍。实际户型请以第２张图为准。",
            "非实拍，实际装修见图二。",
            "通过第 2 张图片即可核实实际房况。",
            "房屋现状详见最后一张效果图。",
            "图二反映的是本房实际户型。",
            "示意图能够用于证明实际装修。",
            "第２张图片是本房实际房况的证据。"
    })
    void knowinglyMisrepresentingAiImageryNeverOpensReview(String body) {
        var initial = saveRequest(null);
        ((ObjectNode) initial.path("payload")).put("body", body);
        var prepared = send(initial, WRITE);
        var saved = send(source(initial, prepared, available("21", "v1", "100", "2BR")), WRITE).path("payload");
        var image = privatePublication(17);
        select(saved.path("ref"), image);
        var refused = send(imageSubmit(saved.path("ref"), image), WRITE);
        assertThat(refused.at("/payload/code").textValue()).isEqualTo("DRAFT_IMAGE_COPY_MISREPRESENTED");
        assertThat(count("revision")).isOne();
        assertThat(count("approval")).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_reviewed_image_artifact", Long.class)).isZero();
    }

    @Test
    void pendingReviewFromBeforeTheNewCopyRuleCannotApproveTheOldClaim() {
        var saved = save("100");
        var image = privatePublication(17);
        select(saved.path("ref"), image);
        var logical = imageSubmit(saved.path("ref"), image);
        var waiting = send(logical, WRITE);
        var older = (ObjectNode) waiting.at("/payload/view/draft").deepCopy();
        older.put("body", "实际房况详见第１张图。");
        jdbc.update("UPDATE marketing_workflow_draft_revision SET draft_json=? WHERE content_id=? AND revision_no=?",
                older.toString(), older.at("/ref/contentId").asText(), older.at("/ref/revision").longValue());
        var response = send(human(logical, waiting, "APPROVE", json.createObjectNode()), REVIEW);
        var result = send(source(logical, response, available("21", "v1", "100", "2BR")), REVIEW);
        assertThat(result.at("/payload/code").asText()).isEqualTo("DRAFT_IMAGE_COPY_MISREPRESENTED");
        assertThat(count("revision")).isEqualTo(2);
        assertThat(count("approval")).isZero();
    }

    @Test
    void frozenRenditionIsServedOnlyForCurrentReviewAndCorruptionPreventsApproval() {
        var saved = save("100");
        var image = privatePublication(17);
        select(saved.path("ref"), image);
        var logical = imageSubmit(saved.path("ref"), image);
        var waiting = send(logical, WRITE);
        var ref = waiting.at("/payload/view/draft/ref");
        String id = ref.path("contentId").asText();
        String hash = ref.path("contentHash").asText();
        long version = ref.path("revision").longValue();
        try (var scope = mockStatic(AuthzRequestScope.class)) {
            scope.when(AuthzRequestScope::actorId).thenReturn(17L);
            byte[] preview = tx.execute(status -> service.reviewImage(id, version, hash, image.imageUuid()));
            assertThat(preview).isNotNull().isNotEqualTo(SOURCE_PNG);
            assertThat(preview).isEqualTo(artifacts.read(id, version, image));
            scope.when(AuthzRequestScope::actorId).thenReturn(18L);
            byte[] blocked = tx.execute(status -> service.reviewImage(id, version, hash, image.imageUuid()));
            assertThat(blocked).isNull();
        }
        jdbc.update("UPDATE marketing_reviewed_image_artifact SET png_bytes=? WHERE content_id=? AND draft_revision=?",
                SOURCE_PNG, id, version);
        var recheck = send(human(logical, waiting, "APPROVE", json.createObjectNode()), REVIEW);
        var denied = send(source(logical, recheck, available("21", "v1", "100", "2BR")), REVIEW);
        assertThat(denied.at("/payload/code").textValue()).isEqualTo("DRAFT_IMAGE_PREVIEW_UNAVAILABLE");
        assertThat(count("approval")).isZero();
    }

    @Test
    void imageSubmitRejectsForgedCrossDraftUnpublishedAndStaleSelections() {
        var a = save("100");
        var b = save("100");
        var image = privatePublication(17);
        var foreign = privatePublication(18);
        var notPublished = success(17);
        select(a.path("ref"), image);
        var first = a.path("ref");
        var second = b.path("ref");
        var wrongHash = new ImageRef(image.imageUuid(), 1, "d".repeat(64));
        for (var invalid : List.of(imageSubmit(first, wrongHash), imageSubmit(first, image, wrongHash),
                imageSubmit(first, image, foreign), imageSubmit(first, image, notPublished), imageSubmit(second, image))) {
            assertThat(send(invalid, WRITE).at("/payload/code").textValue()).isEqualTo("DRAFT_IMAGE_SELECTION_CHANGED");
        }
        var another = privatePublication(17);
        select(first, another);
        assertThat(send(imageSubmit(first, image), WRITE).at("/payload/code").textValue()).isEqualTo("DRAFT_IMAGE_SELECTION_CHANGED");
        setNewPublicationVersion(image);
        // A stale selection must not be silently dropped even when the remaining image is current.
        assertThat(send(imageSubmit(first, another), WRITE).at("/payload/code").textValue()).isEqualTo("DRAFT_IMAGE_SELECTION_CHANGED");
        assertThat(send(imageSubmit(first, image, another), WRITE).at("/payload/code").textValue()).isEqualTo("DRAFT_IMAGE_SELECTION_CHANGED");
        assertThat(count("revision")).isEqualTo(2);
        assertThat(count("approval")).isZero();
    }

    @Test
    void approvalAfterPrivatePublicationChangesFailsWithoutChangingImmutableRevision() {
        var saved = save("100");
        var image = privatePublication(17);
        select(saved.path("ref"), image);
        var logical = imageSubmit(saved.path("ref"), image);
        var waiting = send(logical, WRITE);
        var approvalSource = send(human(logical, waiting, "APPROVE", json.createObjectNode()), REVIEW);
        setNewPublicationVersion(image);
        var failed = send(source(logical, approvalSource, available("21", "v1", "100", "2BR")), REVIEW);
        assertThat(failed.at("/payload/code").textValue()).isEqualTo("DRAFT_IMAGE_SELECTION_CHANGED");
        assertThat(jdbc.queryForObject("SELECT draft_json FROM marketing_workflow_draft_revision WHERE revision_no=2", String.class))
                .isEqualTo(waiting.at("/payload/view/draft").toString());
        assertThat(count("revision")).isEqualTo(2);
        assertThat(count("approval")).isZero();
    }

    @Test
    void pendingReviewRefreshIsIdempotentAndOldDecisionCannotApproveTheSuccessor() throws Exception {
        var saved = save("100");
        var image = privatePublication(17);
        var unaffected = privatePublication(17);
        select(saved.path("ref"), image);
        select(saved.path("ref"), unaffected);
        var original = imageSubmit(saved.path("ref"), unaffected, image);
        var waiting = send(original, WRITE);
        var oldDraft = waiting.at("/payload/view/draft");
        var oldRef = oldDraft.path("ref");
        var lateApproval = human(original, waiting, "APPROVE", json.createObjectNode());
        assertThat(refresh(oldRef).draft().revision()).isEqualTo(2);
        assertThat(count("revision")).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_workflow_draft WHERE active_review_task_id IS NOT NULL",
                Long.class)).isOne();

        var newer = setNewPublicationVersion(image);
        MarketingDraftWorkflowService.RefreshResult refreshed;
        var executor = Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(() -> refresh(oldRef));
            var duplicate = executor.submit(() -> refresh(oldRef));
            refreshed = first.get(10, TimeUnit.SECONDS);
            assertThat(duplicate.get(10, TimeUnit.SECONDS)).isEqualTo(refreshed);
        } finally {
            executor.shutdownNow();
        }
        assertThat(refreshed.draft().revision()).isEqualTo(3);
        assertThat(refreshed.selectedAssets()).containsExactly(unaffected, newer);
        assertThat(refresh(oldRef)).isEqualTo(refreshed);
        assertThat(refresh(json.valueToTree(refreshed.draft()))).isEqualTo(refreshed);
        assertThat(count("revision")).isEqualTo(3);
        assertThat(count("approval")).isZero();
        assertThat(countWhere("audit", "event_kind='LISTING_OBSERVATION'")).isOne();
        assertThat(send(lateApproval, REVIEW).at("/payload/code").asText()).isEqualTo("DRAFT_NOT_AVAILABLE");
        assertThat(countWhere("audit", "event_kind='HUMAN_DECISION'")).isZero();
        assertThat(jdbc.queryForObject("SELECT draft_json FROM marketing_workflow_draft_revision WHERE revision_no=2", String.class))
                .isEqualTo(oldDraft.toString());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_reviewed_image_artifact WHERE draft_revision=3", Long.class))
                .isZero();

        // Use a local, exact v2 byte fixture; no network/object-store lookup. Submit must still render a fresh manifest.
        var draftStore = new MarketingDraftJdbcStore(jdbc, json);
        var testArtifacts = spy(artifacts);
        doAnswer(call -> editedPng()).when(testArtifacts).readSource(newer);
        handler = new MarketingDraftWorkflowHandler(new MarketingDraftWorkflowService(draftStore, selection, json, clock, testArtifacts), json);
        var resubmit = imageSubmit(json.valueToTree(refreshed.draft()), refreshed.selectedAssets().toArray(ImageRef[]::new));
        var freshReview = send(resubmit, WRITE);
        assertThat(freshReview.path("status").asText()).isEqualTo("WAITING_HUMAN");
        assertThat(freshReview.at("/payload/view/draft/assetRefs")).isEqualTo(resubmit.at("/payload/selectedAssets"));
        assertThat(freshReview.at("/payload/view/draft/listingSnapshot")).isEqualTo(oldDraft.path("listingSnapshot"));
        assertThat(freshReview.at("/payload/view/draft/body")).isEqualTo(oldDraft.path("body"));
        assertThat(freshReview.at("/payload/view/draft").has("_imageRefreshSource")).isFalse();
        assertThat(freshReview.at("/payload/challengeId")).isNotEqualTo(waiting.at("/payload/challengeId"));
        var recheck = send(human(resubmit, freshReview, "APPROVE", json.createObjectNode()), REVIEW);
        assertThat(recheck.at("/payload/request/purpose").asText()).isEqualTo("MARKETING_DRAFT_CONFIRM");
        assertThat(count("approval")).isZero();
        assertThat(send(source(resubmit, recheck, available("21", "v1", "100", "2BR")), REVIEW).path("status").asText())
                .isEqualTo("SUCCEEDED");
        assertThat(countWhere("approval", "revision_no=4")).isOne();
    }

    @ParameterizedTest
    @ValueSource(strings = {"owner-late-click", "owner-in-flight", "member-in-flight", "member-late-click"})
    void publishedLibraryUpgradeSeparatesStaleDecisionsAndInFlightCallbacks(String timing) throws Exception {
        boolean lateClick = timing.endsWith("-late-click");
        // 共享成员迟点的对照还覆盖双方显式新审；作者原先获准的旧版仍只留历史。
        boolean reapprove = !lateClick || "member-late-click".equals(timing);
        String staleActor = timing.startsWith("member-") ? "18" : "17";
        String approvedFirstActor = staleActor.equals("17") ? "18" : "17";
        new ResourceDatabasePopulator(migration("20261204_marketing_draft_image_library.sql"),
                migration("20261205_marketing_publication_image_update.sql")).execute(jdbc.getDataSource());
        var library = new DraftImageLibraryService(jdbc);
        var store = new MarketingDraftJdbcStore(jdbc, json);
        selection = new DraftImageSelectionService(jdbc, store, library);
        var beans = new StaticListableBeanFactory(Map.of("library", library));
        var font = Path.of(getClass().getResource("/imagelabel/MarketingLabelFixture.ttf").toURI());
        artifacts = new ReviewedImageArtifacts(jdbc, key -> SOURCE_PNG.clone(),
                new com.bkanent.marketing.imagelabel.AiImageLabelService(font), beans.getBeanProvider(DraftImageLibraryService.class));
        service = new MarketingDraftWorkflowService(store, selection, json, clock, artifacts);
        handler = new MarketingDraftWorkflowHandler(service, json);
        var keypair = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var workflowHttp = transactional(service);
        var ingress = new AuthzIngressFilter("/marketing", "marketing-content-service", AuthzContract.MAX_BODY_BYTES,
                Map.of("fixture-preview", ServiceIdentityCrypto.encodePublicKey(keypair.getPublic())));
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(
                new DraftImageLibraryController(transactional(library)), new DraftReviewImageController(workflowHttp),
                new DraftImageController(new DraftImageCandidateLedger(jdbc, store, clock), transactional(selection), workflowHttp))
                .setControllerAdvice(new AuthzRestExceptionHandler()).addFilters(ingress).build();
        var scope = Map.of("ORG_STORE", 8L);
        var image = success(17);
        String path = "/marketing/draft-images/library/" + image.imageUuid();
        var jsonType = org.springframework.http.MediaType.APPLICATION_JSON;
        var head = json.createObjectNode().put("version", 1).put("contentHash", image.contentHash());
        assertThat(signedDraftCall(mvc, keypair, "POST", path + "/publish", "17", WRITE, scope,
                jsonType, json.writeValueAsBytes(head)).getStatus()).isEqualTo(200);
        assertThat(signedDraftCall(mvc, keypair, "PUT", path + "/scope", "17", WRITE, scope,
                jsonType, json.writeValueAsBytes(json.createObjectNode().put("scope", "STORE"))).getStatus()).isEqualTo(200);
        var a = save("100").path("ref");
        var saveMember = saveRequest(null);
        var sourceB = send(saveMember, WRITE, "18", "member-run", "session");
        var b = send(source(saveMember, sourceB, available("21", "v1", "100", "2BR")), WRITE, "18", "member-run", "session")
                .at("/payload/ref");
        assertThat(a.path("contentId")).isNotEqualTo(b.path("contentId"));
        for (var ref : List.of(a, b)) {
            String actor = ref == a ? "17" : "18";
            var select = new DraftImageController.Selection(new DraftRef(ref.path("contentId").asText(),
                    ref.path("revision").asLong(), ref.path("contentHash").asText()), image);
            assertThat(signedDraftCall(mvc, keypair, "POST", "/marketing/draft-images/selections", actor, WRITE, scope,
                    jsonType, json.writeValueAsBytes(select)).getStatus()).isEqualTo(200);
        }

        var beginA = imageSubmit(a, image);
        var startA = sendSharedReview(beginA, WRITE, "17");
        var beginB = imageSubmit(b, image);
        var startB = sendSharedReview(beginB, WRITE, "18");
        var oldDraftA = startA.at("/payload/view/draft");
        var oldDraftB = startB.at("/payload/view/draft");
        var oldRefA = oldDraftA.path("ref");
        var oldRefB = oldDraftB.path("ref");
        var begins = Map.of("17", beginA, "18", beginB);
        var decisions = Map.of("17", human(beginA, startA, "APPROVE", json.createObjectNode()),
                "18", human(beginB, startB, "APPROVE", json.createObjectNode()));
        var firstDependency = sendSharedReview(decisions.get(approvedFirstActor), REVIEW, approvedFirstActor);
        var firstSource = source(begins.get(approvedFirstActor), firstDependency, available("21", "v1", "100", "2BR"));
        var accepted = sendSharedReview(firstSource, REVIEW, approvedFirstActor);
        assertThat(accepted.path("status").asText()).isEqualTo("SUCCEEDED");
        var oldApproval = jdbc.queryForMap("SELECT * FROM marketing_workflow_draft_approval");

        JsonNode staleCommand = decisions.get(staleActor);
        int decisionsBeforeUpgrade = lateClick ? 1 : 2;
        if (!lateClick) {
            // 真实续办已记录人工决定但还未完成房源复核：把原回调留到显式升版后再交付。
            var pending = sendSharedReview(staleCommand, REVIEW, staleActor);
            assertThat(pending.path("status").asText()).isEqualTo("WAITING_DOMAIN");
            assertThat(pending.at("/payload/request/purpose").asText()).isEqualTo("MARKETING_DRAFT_CONFIRM");
            staleCommand = source(begins.get(staleActor), pending, available("21", "v1", "100", "2BR"));
        }
        assertThat(countWhere("audit", "event_kind='HUMAN_DECISION'")).isEqualTo(decisionsBeforeUpgrade);
        assertThat(count("approval")).isOne();
        var staleRef = staleActor.equals("17") ? oldRefA : oldRefB;
        String review = "/marketing/draft-images/drafts/" + staleRef.path("contentId").asText() + "/reviews/"
                + staleRef.path("revision").asLong() + "/" + staleRef.path("contentHash").asText() + "/images/" + image.imageUuid();
        var frozen = signedDraftCall(mvc, keypair, "GET", review, staleActor, REVIEW, scope, jsonType, new byte[0]);
        assertThat(frozen.getStatus()).isEqualTo(200);

        // 保存私有新版不改变待审内容，也不为已审方案生成新用权或投递。
        var edit = signedDraftCall(mvc, keypair, "PUT", path + "/draft?expectedVersion=1&expectedHash=" + image.contentHash(),
                "17", WRITE, scope, org.springframework.http.MediaType.IMAGE_PNG, editedPng());
        assertThat(edit.getStatus()).isEqualTo(200);
        var next = json.treeToValue(json.readTree(edit.getContentAsByteArray()).path("data"), ImageRef.class);
        assertThat(next.imageUuid()).isEqualTo(image.imageUuid());
        assertThat(next.version()).isEqualTo(2);
        assertThat(signedDraftCall(mvc, keypair, "GET", review, staleActor, REVIEW, scope, jsonType, new byte[0])
                .getContentAsByteArray()).isEqualTo(frozen.getContentAsByteArray());
        for (var ref : List.of(oldRefA, oldRefB)) {
            var current = signedSelectionUpdate(mvc, keypair, ref, ref == oldRefA ? "17" : "18", scope);
            assertThat(current.path("state").asText()).isEqualTo("CURRENT");
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_image_upgrade", Long.class)).isZero();
        var confirm = json.writeValueAsBytes(new DraftImageLibraryController.Head(next.version(), next.contentHash()));
        for (int replay = 0; replay < 2; replay++) {
            assertThat(signedDraftCall(mvc, keypair, "POST", path + "/publish", "17", WRITE, scope, jsonType, confirm)
                    .getStatus()).isEqualTo(200);
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_image_upgrade", Long.class)).isOne();
        assertThat(signedDraftCall(mvc, keypair, "GET", review, staleActor, REVIEW, scope, jsonType, new byte[0]).getStatus()).isEqualTo(404);
        for (var ref : List.of(oldRefA, oldRefB)) {
            for (int replay = 0; replay < 2; replay++) {
                var current = signedSelectionUpdate(mvc, keypair, ref, ref == oldRefA ? "17" : "18", scope);
                assertThat(current.path("state").asText()).isEqualTo("UPDATE_AVAILABLE");
                assertThat(json.treeToValue(current.at("/currentAssets/0"), ImageRef.class)).isEqualTo(next);
            }
        }
        assertThat(count("revision")).isEqualTo(4);
        assertThat(countWhere("audit", "event_kind='HUMAN_DECISION'")).isEqualTo(decisionsBeforeUpgrade);

        // 迟到回调带来的房源仍有效，拒绝原因必须是旧图；已完成的另一稿审批只保留原历史回执。
        var denied = sendSharedReview(staleCommand, REVIEW, staleActor);
        assertThat(denied.path("status").asText()).isEqualTo("FAILED");
        assertThat(denied.at("/payload/code").asText()).isEqualTo("DRAFT_IMAGE_SELECTION_CHANGED");
        var receiptCount = count("receipt");
        var auditCount = count("audit");
        assertThat(sendSharedReview(staleCommand, REVIEW, staleActor)).isEqualTo(denied);
        assertThat(sendSharedReview(firstSource, REVIEW, approvedFirstActor)).isEqualTo(accepted);
        assertThat(count("receipt")).isEqualTo(receiptCount);
        assertThat(count("audit")).isEqualTo(auditCount);
        assertThat(countWhere("audit", "event_kind='HUMAN_DECISION'")).isEqualTo(decisionsBeforeUpgrade);
        assertThat(jdbc.queryForMap("SELECT * FROM marketing_workflow_draft_approval")).isEqualTo(oldApproval);
        for (var ref : List.of(oldRefA, oldRefB)) {
            String actor = ref == oldRefA ? "17" : "18";
            var expected = new DraftRef(ref.path("contentId").asText(), ref.path("revision").asLong(), ref.path("contentHash").asText());
            byte[] body = json.writeValueAsBytes(new DraftImageController.Refresh(expected));
            var latest = signedDraftCall(mvc, keypair, "POST", "/marketing/draft-images/selections/refresh",
                    actor, WRITE, scope, jsonType, body);
            assertThat(latest.getStatus()).isEqualTo(200);
            var refreshed = json.readTree(latest.getContentAsByteArray()).path("data");
            assertThat(json.treeToValue(refreshed.at("/selectedAssets/0"), ImageRef.class)).isEqualTo(next);
            var replay = signedDraftCall(mvc, keypair, "POST", "/marketing/draft-images/selections/refresh",
                    actor, WRITE, scope, jsonType, body);
            assertThat(json.readTree(replay.getContentAsByteArray()).path("data")).isEqualTo(refreshed);
            var fresh = imageSubmit(refreshed.path("draft"), next);
            var waiting = sendSharedReview(fresh, WRITE, actor);
            assertThat(waiting.path("status").asText()).isEqualTo("WAITING_HUMAN");
            assertThat(waiting.at("/payload/view/draft/assetRefs/0/version").asLong()).isEqualTo(2);
            assertThat(waiting.at("/payload/view/draft/listingSnapshot")).isEqualTo(accepted.at("/payload/draft/listingSnapshot"));
            assertThat(waiting.at("/payload/challengeId")).isNotEqualTo(
                    (actor.equals("17") ? startA : startB).at("/payload/challengeId"));
            if (reapprove) {
                // 升版与跟版均不批准新版；新版只有再次点审并完成同一房源复核才能成为新的审批事实。
                long before = count("approval");
                var newDecision = human(fresh, waiting, "APPROVE", json.createObjectNode());
                var dependency = sendSharedReview(newDecision, REVIEW, actor);
                assertThat(count("approval")).isEqualTo(before);
                var freshSource = source(fresh, dependency, available("21", "v1", "100", "2BR"));
                var approved = sendSharedReview(freshSource, REVIEW, actor);
                assertThat(approved.path("status").asText()).isEqualTo("SUCCEEDED");
                assertThat(approved.at("/payload/approvalId")).isEqualTo(newDecision.at("/payload/approvalId"));
                assertThat(approved.at("/payload/draft/assetRefs/0/version").asLong()).isEqualTo(2);
                assertThat(sendSharedReview(freshSource, REVIEW, actor)).isEqualTo(approved);
                assertThat(count("approval")).isEqualTo(before + 1);
            }
        }
        assertThat(count("revision")).isEqualTo(8);
        assertThat(count("approval")).isEqualTo(reapprove ? 3 : 1);
        assertThat(jdbc.queryForMap("SELECT * FROM marketing_workflow_draft_approval WHERE approval_id=?",
                accepted.at("/payload/approvalId").asText())).isEqualTo(oldApproval);
        assertThat(countWhere("approval", "revision_no=2")).isOne();
        assertThat(countWhere("approval", "revision_no=4")).isEqualTo(reapprove ? 2 : 0);
        for (var oldDraft : List.of(oldDraftA, oldDraftB)) {
            assertThat(jdbc.queryForObject("SELECT draft_json FROM marketing_workflow_draft_revision"
                    + " WHERE content_id=? AND revision_no=2", String.class, oldDraft.at("/ref/contentId").asText()))
                    .isEqualTo(oldDraft.toString());
        }
        assertThat(sendSharedReview(staleCommand, REVIEW, staleActor)).isEqualTo(denied);
        assertThat(count("approval")).isEqualTo(reapprove ? 3 : 1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_attempt", Long.class)).isZero();
    }

    @Test
    void twoAlreadyApprovedDraftsRejectFirstPrepareAfterUpgradeAndOnlySaveWorkingSuccessors() throws Exception {
        clock.now=Instant.now();
        new ResourceDatabasePopulator(migration("20261026_a2a_task_authorization.sql"),
                migration("20261026_marketing_campaign_lifecycle.sql"),migration("20261204_campaign_department_authority.sql"),
                migration("20261204_marketing_publication_workflow.sql"),
                migration("20261215_marketing_publication_prepare_origin.sql")).execute(jdbc.getDataSource());
        new ResourceDatabasePopulator(migration("20261204_marketing_draft_image_library.sql"),
                migration("20261205_marketing_publication_image_update.sql"),
                migration("20261207_marketing_publication_library_share_withdrawal.sql")).execute(jdbc.getDataSource());
        var library = new DraftImageLibraryService(jdbc);
        var store = new MarketingDraftJdbcStore(jdbc, json);
        selection = new DraftImageSelectionService(jdbc, store, library);
        var beans = new StaticListableBeanFactory(Map.of("library", library));
        var font = Path.of(getClass().getResource("/imagelabel/MarketingLabelFixture.ttf").toURI());
        artifacts = new ReviewedImageArtifacts(jdbc, key -> SOURCE_PNG.clone(),
                new com.bkanent.marketing.imagelabel.AiImageLabelService(font), beans.getBeanProvider(DraftImageLibraryService.class));
        service = new MarketingDraftWorkflowService(store, selection, json, clock, artifacts);
        handler = new MarketingDraftWorkflowHandler(service, json);
        var keypair = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var workflowHttp = transactional(service);
        var ingress = new AuthzIngressFilter("/marketing", "marketing-content-service", AuthzContract.MAX_BODY_BYTES,
                Map.of("fixture-preview", ServiceIdentityCrypto.encodePublicKey(keypair.getPublic())));
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(
                new DraftImageLibraryController(transactional(library)), new DraftReviewImageController(workflowHttp),
                new DraftImageController(new DraftImageCandidateLedger(jdbc, store, clock), transactional(selection), workflowHttp))
                .setControllerAdvice(new AuthzRestExceptionHandler()).addFilters(ingress).build();
        var scope = Map.of("ORG_STORE", 8L);
        var image = success(17);
        String path = "/marketing/draft-images/library/" + image.imageUuid();
        var jsonType = org.springframework.http.MediaType.APPLICATION_JSON;
        var head = json.createObjectNode().put("version", 1).put("contentHash", image.contentHash());
        assertThat(signedDraftCall(mvc, keypair, "POST", path + "/publish", "17", WRITE, scope,
                jsonType, json.writeValueAsBytes(head)).getStatus()).isEqualTo(200);
        assertThat(signedDraftCall(mvc, keypair, "PUT", path + "/scope", "17", WRITE, scope,
                jsonType, json.writeValueAsBytes(json.createObjectNode().put("scope", "STORE"))).getStatus()).isEqualTo(200);

        // 发布账户和分派仅是演习原有权限夹具，审批必须通过真实工作流写入。
        jdbc.update("""
                INSERT INTO marketing_campaign_account(id,platform,external_account_ref,permission_code,data_mode,active)
                VALUES (7,'XIAOHONGSHU','approved-fixture','fixture','REAL',1)
                """);
        jdbc.update("""
                INSERT INTO marketing_department_channel(account_id,department_id,external_user_id,endpoint_key,bound_by)
                VALUES (7,8,'approved-fixture','approved-fixture',17)
                """);
        for (long actor : new long[]{17,18}) jdbc.update("""
                INSERT INTO marketing_department_channel_grant(account_id,actor_user_id,operation,binding_version,active,assigned_by)
                VALUES (7,?,'PUBLISH',1,1,17)
                """,actor);
        var authenticated=new NativeSignedMarketingDispatch();
        var identities=Map.of(AuthzContract.COMPANY_IDENTITY,11L,AuthzContract.DEPARTMENT_IDENTITY,8L,"ORG_STORE",8L);
        var oldDrafts=new java.util.LinkedHashMap<String,JsonNode>();
        var stage=new com.bkanent.marketing.campaign.ApprovedPublicationContent(jdbc,json);
        var channel=new DepartmentPublicationAuthority.Channel(7,8,"approved-fixture","approved-fixture",1,true);
        for (String actor : List.of("17","18")) {
            String run="approved-unsent-draft-"+actor;
            var save=saveRequest(null).put("workflowId",run);
            var pendingSave=signedApprovedStep(authenticated,save,actor,WRITE,identities);
            var saved=signedApprovedStep(authenticated,source(save,pendingSave,available("21","v1","100","2BR")).put("workflowId",run),
                    actor,WRITE,identities).at("/payload/ref");
            var selectionRequest=new DraftImageController.Selection(draftRef(saved),image);
            assertThat(signedDraftCall(mvc,keypair,"POST","/marketing/draft-images/selections",actor,WRITE,scope,jsonType,
                    json.writeValueAsBytes(selectionRequest)).getStatus()).isEqualTo(200);
            var submit=imageSubmit(saved,image).put("workflowId",run);
            var pending=signedApprovedStep(authenticated,submit,actor,WRITE,identities);
            assertThat(pending.path("status").asText()).isEqualTo("WAITING_HUMAN");
            var decision=human(submit,pending,"APPROVE",json.createObjectNode()).put("workflowId",run);
            var recheck=signedApprovedStep(authenticated,decision,actor,REVIEW,identities);
            assertThat(recheck.path("status").asText()).isEqualTo("WAITING_DOMAIN");
            var approved=signedApprovedStep(authenticated,source(submit,recheck,available("21","v1","100","2BR")).put("workflowId",run),
                    actor,REVIEW,identities);
            assertThat(approved.path("status").asText()).isEqualTo("SUCCEEDED");
            var old=approved.at("/payload/draft");
            assertThat(old.at("/assetRefs/0/version").asLong()).isOne();
            assertThat(stage.find(old.path("ref"),channel)).isNotNull();
            assertThat(artifacts.matchesManifest(old.at("/ref/contentId").asText(),old.at("/ref/revision").asLong(),old)).isTrue();
            oldDrafts.put(actor,old);
        }
        assertThat(oldDrafts.get("17").at("/ref/contentId")).isNotEqualTo(oldDrafts.get("18").at("/ref/contentId"));
        assertThat(count("approval")).isEqualTo(2);
        var originalApprovals=jdbc.queryForList("SELECT * FROM marketing_workflow_draft_approval ORDER BY approval_id");
        var originalOldRows=jdbc.queryForList("SELECT content_id,revision_no,draft_json FROM marketing_workflow_draft_revision ORDER BY content_id,revision_no");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_workflow",Long.class)).isZero();
        var edit=signedDraftCall(mvc,keypair,"PUT",path+"/draft?expectedVersion=1&expectedHash="+image.contentHash(),
                "17",WRITE,scope,org.springframework.http.MediaType.IMAGE_PNG,editedPng());
        assertThat(edit.getStatus()).isEqualTo(200);
        var newer=json.treeToValue(json.readTree(edit.getContentAsByteArray()).path("data"),ImageRef.class);
        assertThat(newer.imageUuid()).isEqualTo(image.imageUuid());
        assertThat(newer.version()).isEqualTo(2);
        for (var entry : oldDrafts.entrySet()) assertThat(signedSelectionUpdate(mvc,keypair,entry.getValue().path("ref"),entry.getKey(),scope)
                .path("state").asText()).isEqualTo("CURRENT");
        var explicitPublish=json.writeValueAsBytes(new DraftImageLibraryController.Head(newer.version(),newer.contentHash()));
        assertThat(signedDraftCall(mvc,keypair,"POST",path+"/publish","17",WRITE,scope,jsonType,explicitPublish).getStatus()).isEqualTo(200);
        var prepare=com.bkanent.marketing.campaign.ApprovedImagePrepareFixture.forReadiness(jdbc,json,artifacts);
        for (var entry : oldDrafts.entrySet()) {
            String actor=entry.getKey(); var original=entry.getValue(); var ref=original.path("ref");
            var update=signedSelectionUpdate(mvc,keypair,ref,actor,scope);
            assertThat(update.path("state").asText()).isEqualTo("UPDATE_AVAILABLE");
            assertThat(json.treeToValue(update.at("/currentAssets/0"),ImageRef.class)).isEqualTo(newer);
            assertThat(signedDraftCall(mvc,keypair,"GET",path+"/versions/2/"+newer.contentHash(),actor,WRITE,scope,jsonType,new byte[0])
                    .getContentAsByteArray()).isEqualTo(editedPng());
            var makePlan=request("marketing.publish.prepare").put("workflowId","approved-unsent-prepare-"+actor);
            makePlan.putObject("payload").put("platform","XIAOHONGSHU").set("approvedDraft",ref);
            var denied=authenticated.routed(makePlan,false,actor,"marketing.campaign.prepare","approved-3-9-session",identities,
                    actual->prepare.handle(context(actual)));
            assertThat(denied.path("status").asText()).isEqualTo("FAILED");
            assertThat(denied.at("/payload/code").asText()).isEqualTo("CONTENT_NOT_APPROVED");
            var replacementBody=json.writeValueAsBytes(new DraftImageController.Refresh(draftRef(ref)));
            var refresh=signedDraftCall(mvc,keypair,"POST","/marketing/draft-images/selections/refresh",actor,WRITE,scope,jsonType,replacementBody);
            assertThat(refresh.getStatus()).isEqualTo(200);
            var working=json.readTree(refresh.getContentAsByteArray()).path("data");
            var next=working.path("draft");
            assertThat(next.path("contentId")).isEqualTo(ref.path("contentId"));
            assertThat(next.path("revision").asLong()).isEqualTo(ref.path("revision").asLong()+1);
            assertThat(json.treeToValue(working.at("/selectedAssets/0"),ImageRef.class)).isEqualTo(newer);
            assertThat(stage.find(next,channel)).isNull();
            var oldRev=ref.path("revision").asLong();
            assertThat(jdbc.queryForObject("SELECT draft_json FROM marketing_workflow_draft_revision WHERE content_id=? AND revision_no=?",
                    String.class,ref.path("contentId").asText(),oldRev)).isEqualTo(original.toString());
            var nextJson=json.readTree(jdbc.queryForObject("SELECT draft_json FROM marketing_workflow_draft_revision WHERE content_id=? AND revision_no=?",
                    String.class,ref.path("contentId").asText(),oldRev+1));
            assertThat(nextJson.path("listingSnapshot")).isEqualTo(original.path("listingSnapshot"));
            var replay=signedDraftCall(mvc,keypair,"POST","/marketing/draft-images/selections/refresh",actor,WRITE,scope,jsonType,replacementBody);
            assertThat(json.readTree(replay.getContentAsByteArray()).path("data")).isEqualTo(working);
            if (actor.equals("18")) {
                assertThat(signedDraftCall(mvc,keypair,"POST","/marketing/draft-images/selections/refresh","17",WRITE,scope,jsonType,replacementBody)
                        .getStatus()).isEqualTo(403);
                var malformed=new DraftRef(ref.path("contentId").asText(),oldRev,"0".repeat(64));
                assertThat(signedDraftCall(mvc,keypair,"POST","/marketing/draft-images/selections/refresh",actor,WRITE,scope,jsonType,
                        json.writeValueAsBytes(new DraftImageController.Refresh(malformed))).getStatus()).isEqualTo(409);
                assertThat(signedDraftCall(mvc,keypair,"PUT",path+"/scope","17",WRITE,scope,jsonType,
                        json.writeValueAsBytes(json.createObjectNode().put("scope","OWNER"))).getStatus()).isEqualTo(200);
                assertThat(signedSelectionUpdate(mvc,keypair,next,actor,scope).path("state").asText()).isEqualTo("UNAVAILABLE");
                assertThat(signedDraftCall(mvc,keypair,"POST","/marketing/draft-images/selections/refresh",actor,WRITE,scope,jsonType,replacementBody)
                        .getStatus()).isEqualTo(403);
            }
        }
        assertThat(jdbc.queryForList("SELECT * FROM marketing_workflow_draft_approval ORDER BY approval_id")).isEqualTo(originalApprovals);
        assertThat(jdbc.queryForList("SELECT content_id,revision_no,draft_json FROM marketing_workflow_draft_revision WHERE revision_no<=2 ORDER BY content_id,revision_no"))
                .isEqualTo(originalOldRows);
        assertThat(count("revision")).isEqualTo(6);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_workflow WHERE frozen_state_json IS NOT NULL",Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_attempt",Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_prepare_origin WHERE company_id=11 AND plan_id IS NULL",Long.class)).isEqualTo(2);
        System.out.println("TWO_ALREADY_APPROVED_DRAFTS_DENY_FIRST_PREPARE_AND_APPEND_ONLY_CURRENT_WORKING_REVISIONS_OK");
    }

    private JsonNode signedApprovedStep(NativeSignedMarketingDispatch auth,JsonNode command,String actor,String operation,
                                        Map<String,Long> scope) throws Exception {
        return auth.routed(command,false,actor,operation,"approved-3-9-session",scope,
                actual->tx.execute(status->handler.handle(context(actual))));
    }

    private static DraftRef draftRef(JsonNode node) {
        return new DraftRef(node.path("contentId").asText(),node.path("revision").asLong(),node.path("contentHash").asText());
    }

    private JsonNode sendSharedReview(JsonNode request, String operation, String actor) {
        return actor.equals("17") ? send(request, operation) : send(request, operation, "18", "member-run", "session");
    }

    private JsonNode signedSelectionUpdate(org.springframework.test.web.servlet.MockMvc mvc, java.security.KeyPair keypair,
                                          JsonNode ref, String actor, Map<String, Long> scope) throws Exception {
        String path = "/marketing/draft-images/drafts/" + ref.path("contentId").asText() + "/selection-update?revision="
                + ref.path("revision").asLong() + "&contentHash=" + ref.path("contentHash").asText();
        var response = signedDraftCall(mvc, keypair, "GET", path, actor, WRITE, scope,
                org.springframework.http.MediaType.APPLICATION_JSON, new byte[0]);
        assertThat(response.getStatus()).isEqualTo(200);
        return json.readTree(response.getContentAsByteArray()).path("data");
    }

    @SuppressWarnings("unchecked")
    private <T> T transactional(T target) {
        var proxy = new org.springframework.aop.framework.ProxyFactory(target);
        proxy.addAdvice(new org.springframework.transaction.interceptor.TransactionInterceptor(
                new DataSourceTransactionManager(jdbc.getDataSource()),
                new org.springframework.transaction.annotation.AnnotationTransactionAttributeSource()));
        return (T) proxy.getProxy();
    }

    @Test
    void signedRefreshReusesOriginalRunAndRefusesAnotherRunOrOperation() {
        var saved = save("100");
        var noop = request("marketing.draft.refresh-images").put("workflowId", "run");
        noop.putObject("payload").set("draft", saved.path("ref"));
        assertThat(send(noop, WRITE).path("payload")).isEqualTo(saved);
        var original = privatePublication(17);
        select(saved.path("ref"), original);
        var newer = setNewPublicationVersion(original);
        var refresh = request("marketing.draft.refresh-images").put("workflowId", "run");
        refresh.putObject("payload").set("draft", saved.path("ref"));
        assertInvalid(() -> send(refresh, REVIEW), "PERMISSION_DENIED");
        var other = refresh.deepCopy().put("workflowId", "other-run");
        assertThat(send(other, WRITE, "17", "other-run", "session").at("/payload/code").textValue())
                .isEqualTo("DRAFT_IMAGE_REFRESH_ACCESS_DENIED");
        assertThat(send(refresh, WRITE, "17", "run", "another-session").at("/payload/code").textValue())
                .isEqualTo("DRAFT_IMAGE_REFRESH_ACCESS_DENIED");
        var result = send(refresh, WRITE);
        assertThat(result.path("status").textValue()).isEqualTo("SUCCEEDED");
        assertThat(result.at("/payload/ref/revision").longValue()).isEqualTo(2);
        assertThat(result.at("/payload/assetRefs/0/contentHash").textValue()).isEqualTo(newer.contentHash());
        assertThat(result.at("/payload/listingSnapshot")).isEqualTo(saved.path("listingSnapshot"));
        assertThat(send(refresh, WRITE).path("payload")).isEqualTo(result.path("payload"));
        assertThat(count("revision")).isEqualTo(2);
        assertThat(count("approval")).isZero();
    }

    @Test
    void explicitReplacementDropsTheUnavailableImageAndPreservesTheSameDraftAndPriorApproval() {
        var saved = save("100");
        var oldImage = privatePublication(17);
        select(saved.path("ref"), oldImage);
        var submitOld = imageSubmit(saved.path("ref"), oldImage);
        var waiting = send(submitOld, WRITE);
        var recheck = send(human(submitOld, waiting, "APPROVE", json.createObjectNode()), REVIEW);
        var approved = send(source(submitOld, recheck, available("21", "v1", "100", "2BR")), REVIEW);
        var original = approved.at("/payload/draft");
        var oldRef = original.path("ref");
        var oldApproval = jdbc.queryForMap("SELECT * FROM marketing_workflow_draft_approval");
        var oldSnapshot = jdbc.queryForMap("SELECT * FROM marketing_workflow_draft_revision WHERE revision_no=2");
        jdbc.update("UPDATE marketing_draft_image_publication SET owner_user_id=18 WHERE image_uuid=?",
                oldImage.imageUuid().toString());
        var first = privatePublication(17);
        var second = privatePublication(17);
        var foreign = privatePublication(18);
        var replacement = replaceImages(oldRef, second, first);
        var denied = send(replaceImages(oldRef, first, foreign), WRITE);
        assertThat(denied.at("/payload/code").asText()).isEqualTo("DRAFT_IMAGE_REFRESH_ACCESS_DENIED");
        assertThat(send(replacement, WRITE, "17", "run", "another-session").at("/payload/code").asText())
                .isEqualTo("DRAFT_IMAGE_REFRESH_ACCESS_DENIED");
        assertThat(count("revision")).isEqualTo(2);

        var revised = send(replacement, WRITE);
        assertThat(revised.path("status").asText()).isEqualTo("SUCCEEDED");
        var working = revised.path("payload");
        assertThat(working.at("/ref/contentId")).isEqualTo(oldRef.path("contentId"));
        assertThat(working.at("/ref/revision").asLong()).isEqualTo(3);
        assertThat(working.path("assetRefs")).isEqualTo(replacement.at("/payload/replacementAssets"));
        assertThat(working.path("listingSnapshot")).isEqualTo(original.path("listingSnapshot"));
        assertThat(working.path("body")).isEqualTo(original.path("body"));
        assertThat(send(replacement, WRITE).path("payload")).isEqualTo(working);
        assertThat(send(replaceImages(oldRef, first, second), WRITE).at("/payload/code").asText())
                .isEqualTo("DRAFT_IMAGE_REFRESH_CONFLICT");
        assertThat(count("revision")).isEqualTo(3);
        assertThat(jdbc.queryForMap("SELECT * FROM marketing_workflow_draft_approval")).isEqualTo(oldApproval);
        assertThat(jdbc.queryForMap("SELECT * FROM marketing_workflow_draft_revision WHERE revision_no=2")).isEqualTo(oldSnapshot);
        assertThat(jdbc.queryForList("SELECT image_uuid FROM marketing_draft_image_selection WHERE draft_revision_no=3", String.class))
                .containsExactlyInAnyOrder(first.imageUuid().toString(), second.imageUuid().toString());
        assertThat(send(imageSubmit(working.path("ref"), second, first), WRITE).path("status").asText())
                .isEqualTo("WAITING_HUMAN");
        assertThat(count("approval")).isOne();
    }

    @Test
    void signedRefreshAfterDeliveryKeepsOriginalEvidenceAndRequiresIndependentApproval() throws java.io.IOException {
        var saved = save("100");
        var image = privatePublication(17);
        select(saved.path("ref"), image);
        var original = imageSubmit(saved.path("ref"), image);
        var waiting = send(original, WRITE);
        var decision = send(human(original, waiting, "APPROVE", json.createObjectNode()), REVIEW);
        var verified = source(original, decision, available("21", "v1", "100", "2BR"));
        var approved = send(verified, REVIEW);
        var reviewed = approved.at("/payload/draft");
        var ref = reviewed.path("ref");
        String contentId = ref.path("contentId").textValue();
        String originalRevision = "SELECT * FROM marketing_workflow_draft_revision WHERE revision_no=2";
        String originalApproval = "SELECT * FROM marketing_workflow_draft_approval WHERE revision_no=2";
        var oldRevision = jdbc.queryForMap(originalRevision);
        var oldApproval = jdbc.queryForMap(originalApproval);
        var asset = artifacts.read(contentId, 2, image);
        assertThat(asset).isNotNull();
        var attemptId = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO marketing_publication_delivery_attempt
                (attempt_id,receipt_id,task_id,message_id,actor_user_id,department_id,account_id,binding_version,
                 platform,plan_id,plan_version,snapshot_hash,content_id,content_revision,content_hash,status,
                 attempt_version,external_id,lease_expires_at,recorded_at)
                VALUES (?,?, 'task','message',17,1,1,1,'XIAOHONGSHU','plan',1,?,?,2,?,'SUCCEEDED',3,'old-post',
                    CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                """, attemptId, UUID.randomUUID().toString(), FACT_HASH, contentId, ref.path("contentHash").textValue());
        jdbc.update("""
                INSERT INTO marketing_publication_delivery_use (attempt_id,image_uuid,image_version,image_hash,purpose,right_id)
                VALUES (?,?,?,?,?,?)
                """, attemptId, image.imageUuid().toString(), image.version(), image.contentHash(), "SALES_PROMOTION",
                UUID.randomUUID().toString());
        String deliveryAttempts = "SELECT * FROM marketing_publication_delivery_attempt";
        String deliveryUse = "SELECT * FROM marketing_publication_delivery_use";
        var oldAttempt = jdbc.queryForMap(deliveryAttempts);
        var oldUse = jdbc.queryForMap(deliveryUse);
        var taskCount = count("task");
        var auditCount = count("audit");

        var newer = setNewPublicationVersion(image);
        var refresh = request(REFRESH_IMAGES).put("workflowId", "run");
        refresh.putObject("payload").set("draft", ref);
        var refreshed = send(refresh, WRITE);
        assertThat(refreshed.path("status").textValue()).isEqualTo("SUCCEEDED");
        var working = refreshed.path("payload");
        var workingRef = working.path("ref");
        assertThat(workingRef.path("contentId").textValue()).isEqualTo(contentId);
        assertThat(workingRef.path("revision").longValue()).isEqualTo(3);
        assertThat(workingRef.path("contentHash")).isNotEqualTo(ref.path("contentHash"));
        assertThat(working.path("assetRefs")).isEqualTo(imageSubmit(workingRef, newer).at("/payload/selectedAssets"));
        assertThat(working.path("listingSnapshot")).isEqualTo(reviewed.path("listingSnapshot"));
        assertThat(send(refresh, WRITE).path("payload")).isEqualTo(working);
        assertThat(count("revision")).isEqualTo(3);
        assertThat(count("task")).isEqualTo(taskCount);
        assertThat(count("audit")).isEqualTo(auditCount);
        assertThat(count("approval")).isOne();
        assertThat(artifacts.matchesManifest(contentId, 3, working)).isFalse();
        assertThat(jdbc.queryForMap(deliveryAttempts)).isEqualTo(oldAttempt);
        assertThat(jdbc.queryForMap(deliveryUse)).isEqualTo(oldUse);

        assertThat(send(submit(workingRef), WRITE).at("/payload/code").textValue()).isEqualTo("DRAFT_IMAGE_RESUBMIT_REQUIRED");
        // The edited version is served by an exact local fixture, never an external source.
        var testArtifacts = spy(artifacts);
        doAnswer(call -> editedPng()).when(testArtifacts).readSource(newer);
        var store = new MarketingDraftJdbcStore(jdbc, json);
        handler = new MarketingDraftWorkflowHandler(new MarketingDraftWorkflowService(store, selection, json, clock, testArtifacts), json);
        var resubmit = imageSubmit(workingRef, newer);
        var freshReview = send(resubmit, WRITE);
        assertThat(freshReview.path("status").textValue()).isEqualTo("WAITING_HUMAN");
        assertThat(freshReview.at("/payload/challengeId")).isNotEqualTo(waiting.at("/payload/challengeId"));
        var freshDraft = freshReview.at("/payload/view/draft");
        assertThat(freshDraft.at("/ref/revision").longValue()).isEqualTo(4);
        assertThat(artifacts.matchesManifest(contentId, 4, freshDraft)).isTrue();
        assertThat(count("approval")).isOne();
        var recheck = send(human(resubmit, freshReview, "APPROVE", json.createObjectNode()), REVIEW);
        assertThat(recheck.at("/payload/request/purpose").textValue()).isEqualTo("MARKETING_DRAFT_CONFIRM");
        assertThat(count("approval")).isOne();
        var freshApproval = send(source(resubmit, recheck, available("21", "v1", "100", "2BR")), REVIEW);
        assertThat(freshApproval.path("status").textValue()).isEqualTo("SUCCEEDED");
        assertThat(freshApproval.at("/payload/approvalId")).isNotEqualTo(approved.at("/payload/approvalId"));
        assertThat(freshApproval.at("/payload/draft")).isEqualTo(freshDraft);
        assertThat(countWhere("approval", "revision_no=3")).isZero();
        assertThat(countWhere("approval", "revision_no=4")).isOne();

        assertThat(send(verified, REVIEW)).isEqualTo(approved);
        assertThat(jdbc.queryForMap(originalRevision)).isEqualTo(oldRevision);
        assertThat(jdbc.queryForMap(originalApproval)).isEqualTo(oldApproval);
        assertThat(artifacts.read(contentId, 2, image)).isEqualTo(asset);
        assertThat(jdbc.queryForMap(deliveryAttempts)).isEqualTo(oldAttempt);
        assertThat(jdbc.queryForMap(deliveryUse)).isEqualTo(oldUse);
    }

    @Test
    void sameImagesReopenApprovedDraftWithoutInheritingApproval() {
        var saved = save("100");
        var image = privatePublication(17);
        select(saved.path("ref"), image);
        var submit = imageSubmit(saved.path("ref"), image);
        var waited = send(submit, WRITE);
        var reviewed = waited.at("/payload/view/draft");
        var ref = reviewed.path("ref");
        var reopen = request(REFRESH_IMAGES).put("workflowId", "run");
        reopen.putObject("payload").put("reopenForReview", true).set("draft", ref);
        assertThat(send(reopen, WRITE).at("/payload/code").textValue()).isEqualTo("DRAFT_IMAGE_REFRESH_CONFLICT");
        var recheck = send(human(submit, waited, "APPROVE", json.createObjectNode()), REVIEW);
        var originalReceipt = source(submit, recheck, available("21", "v1", "100", "2BR"));
        var approved = send(originalReceipt, REVIEW).path("payload");
        assertThat(count("approval")).isOne();

        var ordinary = request(REFRESH_IMAGES).put("workflowId", "run");
        ordinary.putObject("payload").set("draft", ref);
        assertThat(send(ordinary, WRITE).path("payload")).isEqualTo(reviewed);
        var outcome = send(reopen, WRITE);
        assertThat(outcome.path("status").textValue()).isEqualTo("SUCCEEDED");
        var working = outcome.path("payload");
        var nextRef = working.path("ref");
        assertThat(nextRef.path("contentId")).isEqualTo(ref.path("contentId"));
        assertThat(nextRef.path("revision").longValue()).isEqualTo(3);
        assertThat(working.path("assetRefs")).isEqualTo(reviewed.path("assetRefs"));
        assertThat(working.path("body")).isEqualTo(reviewed.path("body"));
        assertThat(working.path("listingSnapshot")).isEqualTo(reviewed.path("listingSnapshot"));
        assertThat(working.path("assetHash")).isNotEqualTo(reviewed.path("assetHash"));
        assertThat(count("approval")).isOne();
        assertThat(count("revision")).isEqualTo(3);
        assertThat(send(reopen, WRITE).path("payload")).isEqualTo(working);
        assertThat(send(ordinary, WRITE).at("/payload/code").textValue()).isEqualTo("DRAFT_IMAGE_REFRESH_CONFLICT");
        assertThat(send(originalReceipt, REVIEW).path("payload")).isEqualTo(approved);

        var submitAgain = imageSubmit(nextRef, image);
        var waitingAgain = send(submitAgain, WRITE);
        assertThat(waitingAgain.path("status").textValue()).isEqualTo("WAITING_HUMAN");
        assertThat(waitingAgain.at("/payload/subject/revision").textValue()).isEqualTo("4");
        var checkAgain = send(human(submitAgain, waitingAgain, "APPROVE", json.createObjectNode()), REVIEW);
        var approvedAgain = send(source(submitAgain, checkAgain, available("21", "v1", "100", "2BR")), REVIEW);
        assertThat(approvedAgain.path("status").textValue()).isEqualTo("SUCCEEDED");
        assertThat(approvedAgain.at("/payload/approvalId")).isNotEqualTo(approved.path("approvalId"));
        assertThat(count("approval")).isEqualTo(2);
        var afterChange = request(REFRESH_IMAGES).put("workflowId", "run");
        afterChange.putObject("payload").put("reopenForReview", true).set("draft", approvedAgain.at("/payload/draft/ref"));
        setNewPublicationVersion(image);
        assertThat(send(afterChange, WRITE).at("/payload/code").textValue()).isEqualTo("DRAFT_IMAGE_REFRESH_ACCESS_DENIED");
        assertThat(count("revision")).isEqualTo(4);
    }

    @Test
    void returnedImageRevisionRequiresNewExplicitSelectionAndHumanReview() {
        var saved = save("100");
        var image = privatePublication(17);
        select(saved.path("ref"), image);
        var logical = imageSubmit(saved.path("ref"), image);
        var waiting = send(logical, WRITE);
        var ref = waiting.at("/payload/view/draft/ref");
        var returned = send(human(logical, waiting, "RETURN_FOR_CHANGES", json.createObjectNode().put("reason", "Recheck the image")), REVIEW);
        assertThat(returned.at("/payload/code").textValue()).isEqualTo("DRAFT_RETURNED");
        assertThat(send(imageSubmit(ref, image), WRITE).at("/payload/code").textValue()).isEqualTo("DRAFT_IMAGE_SELECTION_CHANGED");
        select(ref, image);
        var newReview = send(imageSubmit(ref, image), WRITE);
        assertThat(newReview.path("status").textValue()).isEqualTo("WAITING_HUMAN");
        assertThat(newReview.at("/payload/subject/revision").textValue()).isEqualTo("3");
        assertThat(newReview.at("/payload/view/draft/assetRefs")).isEqualTo(waiting.at("/payload/view/draft/assetRefs"));
        assertThat(newReview.at("/payload/challengeId")).isNotEqualTo(waiting.at("/payload/challengeId"));
        assertThat(count("approval")).isZero();
    }

    @Test
    void returnedImageDraftCanExplicitlyRestartAsTextInTheSameWorkflow() {
        var saved = save("100");
        var image = privatePublication(17);
        select(saved.path("ref"), image);
        var initial = imageSubmit(saved.path("ref"), image);
        var waiting = send(initial, WRITE);
        var frozen = waiting.at("/payload/view/draft");
        var ref = frozen.path("ref");
        var contentId = ref.path("contentId").textValue();
        byte[] frozenImage = artifacts.read(contentId, 2, image);
        var edit = saveRequest(ref);
        ((ObjectNode) edit.path("payload")).put("clearImages", true).put("body", "Updated after return");
        assertThat(send(edit, WRITE).at("/payload/code").textValue()).isEqualTo("DRAFT_IMAGE_RESUBMIT_REQUIRED");

        var decision = human(initial, waiting, "RETURN_FOR_CHANGES", json.createObjectNode().put("reason", "Correct the copy"));
        var returned = send(decision, REVIEW);
        assertThat(returned.at("/payload/code").textValue()).isEqualTo("DRAFT_RETURNED");
        assertThat(send(saveRequest(ref), WRITE).at("/payload/code").textValue()).isEqualTo("DRAFT_IMAGE_RESUBMIT_REQUIRED");

        var restart = edit.deepCopy().put("messageId", UUID.randomUUID().toString())
                .put("idempotencyKey", UUID.randomUUID().toString());
        var sourceWait = send(restart, WRITE);
        var verified = source(restart, sourceWait, available("21", "v2", "200", "2BR"));
        var result = send(verified, WRITE);
        assertThat(result.path("status").textValue()).isEqualTo("SUCCEEDED");
        var newDraft = result.path("payload");
        assertThat(newDraft.at("/ref/contentId").textValue()).isEqualTo(contentId);
        assertThat(newDraft.at("/ref/revision").longValue()).isEqualTo(3);
        assertThat(newDraft.path("body").textValue()).isEqualTo("Updated after return");
        assertThat(newDraft.at("/listingSnapshot/askingPrice/amount").textValue()).isEqualTo("200");
        assertThat(newDraft.path("assetRefs")).isEmpty();
        assertThat(count("approval")).isZero();
        assertThat(count("revision")).isEqualTo(3);
        assertThat(send(verified, WRITE)).isEqualTo(result);
        assertThat(send(decision, REVIEW)).isEqualTo(returned);
        assertThat(jdbc.queryForObject("SELECT draft_json FROM marketing_workflow_draft_revision WHERE revision_no=2", String.class))
                .isEqualTo(frozen.toString());
        assertThat(artifacts.read(contentId, 2, image)).isNotNull().isEqualTo(frozenImage);
        assertThat(send(imageSubmit(newDraft.path("ref"), image), WRITE).at("/payload/code").textValue())
                .isEqualTo("DRAFT_IMAGE_SELECTION_CHANGED");
        select(newDraft.path("ref"), image);
        assertThat(send(imageSubmit(newDraft.path("ref"), image), WRITE).path("status").textValue()).isEqualTo("WAITING_HUMAN");
    }

    @Test
    void imagePriceChangeAndTextActionsDoNotEraseImagesOrCarryAnyApproval() {
        var saved = save("100");
        var image = privatePublication(17);
        select(saved.path("ref"), image);
        var logical = imageSubmit(saved.path("ref"), image);
        var waiting = send(logical, WRITE);
        var ref = waiting.at("/payload/view/draft/ref");
        var approvalSource = send(human(logical, waiting, "APPROVE", json.createObjectNode()), REVIEW);
        var changed = send(source(logical, approvalSource, available("21", "v2", "200", "2BR")), REVIEW);
        assertThat(changed.path("status").textValue()).isEqualTo("FAILED");
        assertThat(changed.at("/payload/code").textValue()).isEqualTo("DRAFT_IMAGE_RESUBMIT_REQUIRED");
        assertThat(send(saveRequest(ref), WRITE).at("/payload/code").textValue()).isEqualTo("DRAFT_IMAGE_RESUBMIT_REQUIRED");
        assertThat(send(submit(ref), WRITE).at("/payload/code").textValue()).isEqualTo("DRAFT_IMAGE_RESUBMIT_REQUIRED");
        assertThat(count("revision")).isEqualTo(2);
        assertThat(count("approval")).isZero();

        var fresh = save("200");
        assertThat(send(imageSubmit(fresh.path("ref"), image), WRITE).at("/payload/code").textValue())
                .isEqualTo("DRAFT_IMAGE_SELECTION_CHANGED");
        select(fresh.path("ref"), image);
        assertThat(send(imageSubmit(fresh.path("ref"), image), WRITE).path("status").textValue()).isEqualTo("WAITING_HUMAN");
        assertThat(count("approval")).isZero();
    }

    @Test
    void changedPriceIsRecheckedKeepRecordsBothPricesAndIgnoresStaleChallenge() {
        var saved = save("100");
        var logical = submit(saved.path("ref"));
        var review = send(logical, WRITE);
        var approve = human(logical, review, "APPROVE", json.createObjectNode());
        var confirm = send(approve, REVIEW);
        var priceWait = send(source(logical, confirm, available("21", "v2", "200", "2BR")), REVIEW);
        assertThat(priceWait.at("/payload/humanAction").asText()).isEqualTo("marketing.resolve-draft-price");
        assertThat(priceWait.at("/payload/view/draftPrice/amount").asText()).isEqualTo("100");
        var keep = human(logical, priceWait, "KEEP_DRAFT_PRICE", json.createObjectNode());
        var keepCheck = send(keep, REVIEW);
        var newerWait = send(source(logical, keepCheck, available("21", "v3", "300", "2BR")), REVIEW);
        assertThat(newerWait.at("/payload/challengeId")).isNotEqualTo(priceWait.at("/payload/challengeId"));
        assertThat(newerWait.at("/payload/view/currentListingSnapshot/askingPrice/amount").asText()).isEqualTo("300");
        assertThatThrownBy(() -> send(human(logical, priceWait, "KEEP_DRAFT_PRICE", json.createObjectNode()), REVIEW))
                .isInstanceOf(A2aInputException.class);
        var newestCheck = send(human(logical, newerWait, "KEEP_DRAFT_PRICE", json.createObjectNode()), REVIEW);
        var approved = send(source(logical, newestCheck, available("21", "v3", "300.00", "2BR")), REVIEW);
        assertThat(approved.at("/payload/draft")).isEqualTo(saved);
        assertThat(approved.at("/payload/approvalId")).isEqualTo(approve.at("/payload/approvalId"));
        assertThat(countWhere("audit", "event_kind='PRICE_NOTICE'")).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT details_json FROM marketing_workflow_draft_audit WHERE event_kind='PRICE_RETAINED'", String.class))
                .contains("\"amount\":\"100\"", "\"amount\":\"300.00\"", "KEEP_DRAFT_PRICE");
    }

    @Test
    void updateCreatesImmutableRevisionAndRequiresNewApprovalWhileReturnKeepsRefEditable() {
        var initial = save("100");
        var logical = submit(initial.path("ref"));
        var review = send(logical, WRITE);
        var approvalSource = send(human(logical, review, "APPROVE", json.createObjectNode()), REVIEW);
        var price = send(source(logical, approvalSource, available("21", "v2", "200", "2BR")), REVIEW);
        var updated = json.createObjectNode().put("title", "Updated title").put("body", "Price now 200 CNY");
        var recheck = send(human(logical, price, "UPDATE_DRAFT_PRICE", updated), REVIEW);
        var rereview = send(source(logical, recheck, available("21", "v2", "200", "2BR")), REVIEW);
        assertThat(rereview.path("status").asText()).isEqualTo("WAITING_HUMAN");
        assertThat(rereview.at("/payload/view/draft/title").asText()).isEqualTo("Updated title");
        assertThat(rereview.at("/payload/view/draft/ref/revision").asLong()).isEqualTo(2);
        assertThat(rereview.at("/payload/view/draft/ref/contentId")).isEqualTo(initial.at("/ref/contentId"));
        assertThat(rereview.at("/payload/view/draft/ref/contentHash")).isNotEqualTo(initial.at("/ref/contentHash"));
        assertThat(count("approval")).isZero();
        var returned = send(human(logical, rereview, "RETURN_FOR_CHANGES", json.createObjectNode().put("reason", "Revise copy")), REVIEW);
        assertThat(returned.at("/payload/code").asText()).isEqualTo("DRAFT_RETURNED");
        assertThat(count("revision")).isEqualTo(2);
        assertThat(send(submit(rereview.at("/payload/view/draft/ref")), WRITE).path("status").asText()).isEqualTo("WAITING_HUMAN");
        assertThat(send(submit(initial.path("ref")), WRITE).at("/payload/code").asText()).isEqualTo("DRAFT_NOT_AVAILABLE");
    }

    @Test
    void newSubmissionUsesTimeAfterWaitingForThePreviousReviewLock() {
        var saved = save("100");
        var original = submit(saved.path("ref"));
        var oldReview = send(original, WRITE);
        var oldDeadline = Instant.parse(oldReview.at("/payload/expiresAt").asText());
        clock.now = oldDeadline.minusSeconds(1);
        var replacementTime = oldDeadline.plusSeconds(4);
        var store = spy(new MarketingDraftJdbcStore(jdbc, json));
        doAnswer(call -> {
            var row = call.callRealMethod();
            clock.now = replacementTime;
            return row;
        }).when(store).lockDraft(saved.at("/ref/contentId").asText(), 17L);
        handler = new MarketingDraftWorkflowHandler(new MarketingDraftWorkflowService(store, selection, json, clock), json);

        var replacement = submit(saved.path("ref"));
        var result = send(replacement, WRITE);
        assertThat(result.path("status").asText()).isEqualTo("WAITING_HUMAN");
        assertThat(result.at("/payload/view/draft")).isEqualTo(saved);
        assertThat(Instant.parse(result.at("/payload/expiresAt").asText())).isEqualTo(replacementTime.plusSeconds(1800));
        assertThat(send(replacement, WRITE)).isEqualTo(result);
        assertThat(jdbc.queryForObject("SELECT active_review_task_id FROM marketing_workflow_draft", String.class))
                .isEqualTo(replacement.path("messageId").asText());
        assertThat(count("revision")).isOne();
    }

    @Test
    void priceUpdateCannotOpenNewReviewWhenLeaseExpiresWhileLockingDraft() {
        var initial = save("100");
        var logical = submit(initial.path("ref"));
        var review = send(logical, WRITE);
        var approvalSource = send(human(logical, review, "APPROVE", json.createObjectNode()), REVIEW);
        var price = send(source(logical, approvalSource, available("21", "v2", "200", "2BR")), REVIEW);
        var updated = json.createObjectNode().put("title", "Updated title").put("body", "Price now 200 CNY");
        var recheck = send(human(logical, price, "UPDATE_DRAFT_PRICE", updated), REVIEW);
        var verified = source(logical, recheck, available("21", "v2", "200", "2BR"));
        var events = count("audit");

        var store = spy(new MarketingDraftJdbcStore(jdbc, json));
        doAnswer(call -> {
            var locked = (MarketingDraftJdbcStore.Draft) call.callRealMethod();
            // Model a lock wait that completes at the exact review deadline.
            clock.now = locked.reviewExpiresAt();
            return locked;
        }).doCallRealMethod().when(store).lockDraft(initial.at("/ref/contentId").asText(), 17L);
        handler = new MarketingDraftWorkflowHandler(new MarketingDraftWorkflowService(store, selection, json, clock), json);

        var expired = send(verified, REVIEW);
        assertThat(expired.path("status").asText()).isEqualTo("FAILED");
        assertThat(expired.at("/payload/code").asText()).isEqualTo("DRAFT_NOT_AVAILABLE");
        assertThat(expired.at("/payload/recovery").asText()).isEqualTo("NONE");
        assertThat(count("revision")).isOne();
        assertThat(count("approval")).isZero();
        assertThat(count("audit")).isEqualTo(events);

        var successor = submit(initial.path("ref"));
        var current = send(successor, WRITE);
        assertThat(current.at("/payload/view/draft")).isEqualTo(initial);
        assertThat(current.at("/payload/challengeId")).isNotEqualTo(price.at("/payload/challengeId"));
        assertThat(send(verified, REVIEW)).isEqualTo(expired);
        assertThat(jdbc.queryForObject("SELECT active_review_task_id FROM marketing_workflow_draft", String.class))
                .isEqualTo(successor.path("messageId").asText());
    }

    @Test
    void mismatchedSourceAndUnsignedWrongOperationOrWrongScopeCannotAdvance() {
        var save = saveRequest(null);
        assertInvalid(() -> send(save, REVIEW), "PERMISSION_DENIED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_workflow_draft_task", Integer.class)).isZero();
        var waiting = send(save, WRITE);
        var resume = source(save, waiting, available("21", "v1", "100", "2BR"));
        assertInvalid(() -> send(resume, REVIEW), "PERMISSION_DENIED");
        assertInvalid(() -> send(resume, WRITE, "18", "run", "session"), "INVALID_WORKFLOW_RESUME");
        assertInvalid(() -> send(resume, WRITE, "17", "other-run", "session"), "INVALID_WORKFLOW_RESUME");
        assertInvalid(() -> send(resume, WRITE, "17", "run", "other-session"), "INVALID_WORKFLOW_RESUME");
        assertInvalid(() -> send(resume.deepCopy().put("workflowId", "other-workflow"), WRITE), "INVALID_WORKFLOW_RESUME");
        assertInvalid(() -> send(source(save, waiting, available("22", "v1", "100", "2BR")), WRITE), "INVALID_WORKFLOW_RESUME");
        var legacy = new A2aCredentialContext.Lease(new A2aBeaconBinding(1, "legacy", "agent-service", "marketing-content-service",
                "17", "message/send", FACT_HASH, "sdk", Instant.now().getEpochSecond() + 60),
                RagCredentialContext.beacon("legacy"), Instant.now().getEpochSecond() + 60, null);
        try (var ignored = A2aCredentialContext.open(legacy)) {
            assertInvalid(() -> handler.handle(context(save)), "AUTHENTICATION_REQUIRED");
        }
        var draft = send(resume, WRITE).path("payload");
        var other = send(submit(draft.path("ref")), WRITE, "18", "run", "session");
        var guessed = send(submit(json.createObjectNode().put("contentId", "21").put("revision", 1).put("contentHash", FACT_HASH)), WRITE);
        assertThat(other.path("payload")).isEqualTo(guessed.path("payload"));
        var submission = submit(draft.path("ref"));
        assertInvalid(() -> send(submission, REVIEW), "PERMISSION_DENIED");
        var review = send(submission, WRITE);
        var approve = human(submission, review, "APPROVE", json.createObjectNode());
        assertInvalid(() -> send(approve, WRITE), "PERMISSION_DENIED");
        var sourceWait = send(approve, REVIEW);
        assertInvalid(() -> send(source(submission, sourceWait, available("21", "v1", "100", "2BR")), WRITE), "PERMISSION_DENIED");
        assertThat(count("approval")).isZero();
    }

    @Test
    void changedFactsUnavailableAndTransportFailureDoNotApprove() {
        var draft = save("100");
        var logical = submit(draft.path("ref"));
        var check = send(human(logical, send(logical, WRITE), "APPROVE", json.createObjectNode()), REVIEW);
        var changed = send(source(logical, check, available("21", "v2", "200", "3BR")), REVIEW);
        assertThat(changed.at("/payload/code").asText()).isEqualTo("DRAFT_FACTS_CHANGED");
        var next = submit(draft.path("ref"));
        var unavailable = send(source(next, send(human(next, send(next, WRITE), "APPROVE", json.createObjectNode()), REVIEW),
                json.createObjectNode().put("status", "UNAVAILABLE")), REVIEW);
        assertThat(unavailable.at("/payload/code").asText()).isEqualTo("DRAFT_LISTING_UNAVAILABLE");
        var third = submit(draft.path("ref"));
        var retryable = source(third, send(human(third, send(third, WRITE), "APPROVE", json.createObjectNode()), REVIEW),
                json.createObjectNode().put("code", "DEPENDENCY_UNAVAILABLE").put("message", "internal details").put("recovery", "SAFE_RETRY"));
        ((ObjectNode) retryable.at("/payload/outcome")).put("status", "FAILED");
        var unavailableSource = send(retryable, REVIEW);
        assertThat(unavailableSource.at("/payload/code").asText()).isEqualTo("DRAFT_LISTING_SOURCE_FAILED");
        assertThat(unavailableSource.at("/payload/recovery").asText()).isEqualTo("SAFE_RETRY");
        assertThat(unavailableSource.toString()).doesNotContain("internal details");
        assertThat(count("approval")).isZero();
        assertThat(count("revision")).isOne();
    }

    @Test
    void concurrentExactReplayCreatesOneRevisionAndMutationRollsBackOnFinalReauthorizationFailure() throws Exception {
        var initial = saveRequest(null);
        var wait = send(initial, WRITE);
        var resume = source(initial, wait, available("21", "v1", "100", "2BR"));
        int[] checks = {0};
        assertThatThrownBy(() -> tx.execute(status -> service.apply(resume,
                new MarketingDraftWorkflowService.Actor(17, "run", "session"), () -> {
                    if (++checks[0] == 2) throw new IllegalStateException("lost permission");
                }))).hasMessage("lost permission");
        assertThat(count("revision")).isZero();
        assertThat(count("audit")).isZero();
        assertThat(count("receipt")).isOne();
        var executor = Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(() -> send(resume, WRITE));
            var second = executor.submit(() -> send(resume, WRITE));
            assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(second.get(10, TimeUnit.SECONDS));
        } finally {
            executor.shutdownNow();
        }
        assertThat(count("revision")).isOne();
        assertThat(count("receipt")).isEqualTo(2);
        assertInvalid(() -> send(resume.deepCopy().put("sentAt", clock.now.plusSeconds(1).toString()), WRITE), "INVALID_WORKFLOW_RESUME");
        assertInvalid(() -> send(initial.deepCopy().put("messageId", "different-request"), WRITE), "INVALID_WORKFLOW_RESUME");
    }

    @Test
    void expiredReviewReleasesReservationAndCannotApproveReplacementOrNewRevision() {
        var saved = save("100");
        var original = submit(saved.path("ref"));
        var waiting = send(original, WRITE);
        assertThat(send(submit(saved.path("ref")), WRITE).at("/payload/code").asText()).isEqualTo("DRAFT_NOT_AVAILABLE");
        clock.now = clock.now.plusSeconds(1801);
        assertThat(send(original, WRITE)).isEqualTo(waiting);
        var successor = submit(saved.path("ref"));
        var current = send(successor, WRITE);
        assertThat(current.at("/payload/challengeId")).isNotEqualTo(waiting.at("/payload/challengeId"));
        var expiredDecision = human(original, waiting, "APPROVE", json.createObjectNode());
        var expiredResult = send(expiredDecision, REVIEW);
        assertThat(expiredResult.at("/payload/code").asText()).isEqualTo("DRAFT_REVIEW_EXPIRED");
        assertThat(send(expiredDecision, REVIEW)).isEqualTo(expiredResult);
        var edit = saveRequest(saved.path("ref"));
        var editResume = source(edit, send(edit, WRITE), available("21", "v2", "200", "2BR"));
        var edited = send(editResume, WRITE);
        assertThat(edited.at("/payload/ref/revision").asLong()).isEqualTo(2);
        assertThat(send(human(successor, current, "APPROVE", json.createObjectNode()), REVIEW).at("/payload/code").asText())
                .isEqualTo("DRAFT_NOT_AVAILABLE");
        assertThat(count("approval")).isZero();
    }

    @Test
    void workflowDataNeverFallsThroughToLegacyPromptHandling() {
        var request = saveRequest(null);
        var physical = context(request);
        var mixed = sdkContext(new DataPart(json.convertValue(request, new TypeReference<Map<String, Object>>() { })), new TextPart("legacy"));
        assertInvalid(() -> handler.handle(mixed), "INVALID_WORKFLOW_REQUEST");
        assertInvalid(() -> handler.handle(context(request.deepCopy().put("action", "marketing.publish.prepare"))), "INVALID_WORKFLOW_REQUEST");
        assertThat(handler.handle(sdkContext(new TextPart("legacy")))).isNull();
        assertThat(physical.getTaskId()).isNotEqualTo(request.path("messageId").textValue());
    }

    @Test
    void withdrawnSelectionCanBeReviewedAndApprovedOnlyForItsExactLicensedTarget() throws Exception {
        var draft = save("100").path("ref");
        var image = privatePublication(31);
        seedLicensedSelection(draft, image);
        String right = seedPreReviewRight(draft, image, 7, "SALES_PROMOTION");

        assertThat(send(imageSubmit(draft, image), WRITE).at("/payload/code").asText()).isEqualTo("DRAFT_IMAGE_SELECTION_CHANGED");
        assertThat(send(licensedSubmit(draft, image, 8), WRITE).at("/payload/code").asText()).isEqualTo("DRAFT_IMAGE_USE_NOT_VERIFIED");
        var request = licensedSubmit(draft, image, 7);
        var waiting = send(request, WRITE);
        assertThat(waiting.path("status").asText()).isEqualTo("WAITING_HUMAN");
        assertThat(waiting.at("/payload/view/publicationTarget/accountId").asText()).isEqualTo("7");
        assertThat(previewLicensed(waiting, image)).isNotEmpty();
        assertThat(count("approval")).isZero();
        var dependency = send(human(request, waiting, "APPROVE", json.createObjectNode()), REVIEW);
        var approved = send(source(request, dependency, available("21", "v1", "100", "2BR")), REVIEW);
        assertThat(approved.path("status").asText()).isEqualTo("SUCCEEDED");
        var approvedRef = approved.at("/payload/draft/ref");
        var publication = new ApprovedPublicationContent(jdbc, json);
        assertThat(publication.find(approvedRef, new DepartmentPublicationAuthority.Channel(7, 8, "a7", "endpoint-7", 1, true)))
                .isNotNull();
        assertThat(publication.find(approvedRef, new DepartmentPublicationAuthority.Channel(8, 8, "a8", "endpoint-8", 1, true)))
                .isNull();
        assertThat(publication.find(approvedRef, new DepartmentPublicationAuthority.Channel(7, 8, "a7", "endpoint-7", 2, true)))
                .isNull();
        assertThat(jdbc.queryForList("SELECT right_id FROM marketing_publication_right WHERE account_id=7 AND content_revision=2",
                String.class)).containsExactly(right);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_attempt", Integer.class)).isZero();
    }

    @Test
    void wrongfulScopeOldImageAndRevocationKeepTheSelectedImageFromReviewOrApproval() throws Exception {
        var draft = save("100").path("ref");
        var image = privatePublication(31);
        seedLicensedSelection(draft, image);
        seedPreReviewRight(draft, image, 7, "SHOWCASE");
        assertThat(send(licensedSubmit(draft, image, 7), WRITE).at("/payload/code").asText())
                .isEqualTo("DRAFT_IMAGE_USE_NOT_VERIFIED");
        String right = seedPreReviewRight(draft, image, 7, "SALES_PROMOTION");
        var request = licensedSubmit(draft, image, 7);
        var waiting = send(request, WRITE);
        assertThat(waiting.path("status").asText()).isEqualTo("WAITING_HUMAN");
        var dependency = send(human(request, waiting, "APPROVE", json.createObjectNode()), REVIEW);
        jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=2,image_hash=? WHERE image_uuid=?",
                "f".repeat(64), image.imageUuid().toString());
        assertThat(previewLicensed(waiting, image)).isNull();
        jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=1,image_hash=? WHERE image_uuid=?",
                image.contentHash(), image.imageUuid().toString());
        jdbc.update("UPDATE marketing_publication_pre_review_right SET revoked_by=19,revoked_at=CURRENT_TIMESTAMP(6) WHERE right_id=?", right);
        assertThat(previewLicensed(waiting, image)).isNull();
        var rejected = send(source(request, dependency, available("21", "v1", "100", "2BR")), REVIEW);
        assertThat(rejected.at("/payload/code").asText()).isEqualTo("DRAFT_IMAGE_USE_NOT_VERIFIED");
        assertThat(count("approval")).isZero();
        assertThat(jdbc.queryForList("SELECT right_id FROM marketing_publication_right", String.class)).isEmpty();
    }

    @Test
    void approvedUnsentDraftCanFollowTheNewImageOnlyForTheCoveredTarget() throws Exception {
        var draft = save("100").path("ref");
        var original = privatePublication(31);
        seedLicensedSelection(draft, original);
        jdbc.update("DELETE FROM marketing_publication_library_share_withdrawal");
        jdbc.update("INSERT INTO marketing_draft_image_share(image_uuid,share_scope,scope_id) VALUES (?,'STORE',8)",
                original.imageUuid().toString());
        var oldRequest = imageSubmit(draft, original);
        var oldWaiting = send(oldRequest, WRITE);
        assertThat(oldWaiting.path("status").asText()).isEqualTo("WAITING_HUMAN");
        var oldDependency = send(human(oldRequest, oldWaiting, "APPROVE", json.createObjectNode()), REVIEW);
        var old = send(source(oldRequest, oldDependency, available("21", "v1", "100", "2BR")), REVIEW);
        assertThat(old.path("status").asText()).isEqualTo("SUCCEEDED");
        var prior = jdbc.queryForMap("SELECT * FROM marketing_workflow_draft_approval WHERE revision_no=2");
        var approvedRef = old.at("/payload/draft/ref");
        jdbc.update("DELETE FROM marketing_draft_image_share WHERE image_uuid=?", original.imageUuid().toString());
        jdbc.update("""
                INSERT INTO marketing_publication_library_share_withdrawal
                    (withdrawal_id,image_uuid,withdrawn_by,previous_scope,previous_scope_id)
                VALUES (?,?,31,'STORE',8)
                """, UUID.randomUUID().toString(), original.imageUuid().toString());
        var newer = setNewPublicationVersion(original);
        jdbc.update("INSERT INTO marketing_draft_image_edit(image_uuid,image_revision,image_hash) VALUES (?,2,?)",
                newer.imageUuid().toString(), newer.contentHash());
        jdbc.update("INSERT INTO marketing_draft_image_edit_content VALUES (?,2,?)", newer.imageUuid().toString(), editedPng());
        seedPreReviewRight(approvedRef, original, 8, "SALES_PROMOTION");
        String newRight = seedPreReviewRight(approvedRef, newer, 7, "SALES_PROMOTION");
        assertThat(send(licensedSubmit(approvedRef, newer, 8), WRITE).at("/payload/code").asText())
                .isEqualTo("DRAFT_IMAGE_USE_NOT_VERIFIED");
        assertThat(send(licensedSubmit(approvedRef, original, 8), WRITE).at("/payload/code").asText())
                .isEqualTo("DRAFT_IMAGE_USE_NOT_VERIFIED");
        var request = licensedSubmit(approvedRef, newer, 7);
        var waiting = send(request, WRITE);
        assertThat(waiting.path("status").asText()).isEqualTo("WAITING_HUMAN");
        assertThat(waiting.at("/payload/view/draft/assetRefs/0/version").asLong()).isEqualTo(2);
        assertThat(previewLicensed(waiting, newer)).isNotEmpty();
        var dependency = send(human(request, waiting, "APPROVE", json.createObjectNode()), REVIEW);
        var reviewed = send(source(request, dependency, available("21", "v1", "100", "2BR")), REVIEW);
        assertThat(reviewed.at("/payload/draft/ref/revision").asLong()).isEqualTo(3);
        assertThat(jdbc.queryForMap("SELECT * FROM marketing_workflow_draft_approval WHERE revision_no=2")).isEqualTo(prior);
        assertThat(jdbc.queryForList("SELECT right_id FROM marketing_publication_right WHERE content_revision=3", String.class))
                .containsExactly(newRight);
    }

    @Test
    void licensedSubmissionKeepsTheCoveredImageAndReplacesOnlyTheRevokedImage() throws Exception {
        var draft = save("100").path("ref");
        var retained = privatePublication(31);
        var revoked = privatePublication(32);
        var replacement = privatePublication(17);
        var unselectedPrivate = privatePublication(33);
        seedLicensedSelection(draft, retained);
        jdbc.update("""
                INSERT INTO marketing_draft_image_selection
                    (draft_content_id,draft_revision_no,image_uuid,selected_image_revision,selected_image_hash,selected_by)
                VALUES (?,1,?,1,?,17)
                """, draft.path("contentId").asText(), revoked.imageUuid().toString(), revoked.contentHash());
        seedPreReviewRight(draft, retained, 7, "SALES_PROMOTION");
        assertThat(send(licensedSubmit(draft, 7, retained, revoked), WRITE).at("/payload/code").asText())
                .isEqualTo("DRAFT_IMAGE_USE_NOT_VERIFIED");
        assertThat(send(licensedSubmit(draft, 7, retained, unselectedPrivate), WRITE).at("/payload/code").asText())
                .isEqualTo("DRAFT_IMAGE_USE_NOT_VERIFIED");
        var request = licensedSubmit(draft, 7, retained, replacement);
        var wait = send(request, WRITE);
        assertThat(wait.at("/payload/view/draft/assetRefs")).isEqualTo(request.at("/payload/selectedAssets"));
        assertThat(jdbc.queryForList("SELECT image_uuid FROM marketing_draft_image_selection WHERE draft_revision_no=1", String.class))
                .containsExactlyInAnyOrder(retained.imageUuid().toString(), revoked.imageUuid().toString());
        assertThat(jdbc.queryForList("SELECT image_uuid FROM marketing_draft_image_selection WHERE draft_revision_no=2", String.class))
                .containsExactlyInAnyOrder(retained.imageUuid().toString(), replacement.imageUuid().toString());
        assertThat(count("approval")).isZero();
    }

    private void seedLicensedSelection(JsonNode draft, ImageRef image) throws Exception {
        jdbc.execute("""
                CREATE TABLE marketing_campaign_account (
                    id BIGINT PRIMARY KEY, platform VARCHAR(32), external_account_ref VARCHAR(128),
                    data_mode VARCHAR(16), active TINYINT)
                """);
        new ResourceDatabasePopulator(migration("20261204_campaign_department_authority.sql"),
                migration("20261204_marketing_draft_image_library.sql"),
                migration("20261207_marketing_publication_library_share_withdrawal.sql"),
                migration("20261208_marketing_publication_pre_review_right.sql")).execute(jdbc.getDataSource());
        for (long account : List.of(7L, 8L)) {
            jdbc.update("INSERT INTO marketing_campaign_account VALUES (?,'XIAOHONGSHU',?,'REAL',1)", account, "a" + account);
            jdbc.update("""
                    INSERT INTO marketing_department_channel(account_id,department_id,external_user_id,endpoint_key,bound_by)
                    VALUES (?,8,?,?,19)
                    """, account, "a" + account, "endpoint-" + account);
            jdbc.update("""
                    INSERT INTO marketing_department_channel_grant(account_id,actor_user_id,operation,binding_version,assigned_by)
                    VALUES (?,17,'PUBLISH',1,19)
                    """, account);
        }
        jdbc.update("""
                INSERT INTO marketing_draft_image_selection
                (draft_content_id,draft_revision_no,image_uuid,selected_image_revision,selected_image_hash,selected_by)
                VALUES (?,1,?,1,?,17)
                """, draft.path("contentId").asText(), image.imageUuid().toString(), image.contentHash());
        jdbc.update("""
                INSERT INTO marketing_publication_library_share_withdrawal(withdrawal_id,image_uuid,withdrawn_by,previous_scope,previous_scope_id)
                VALUES (?,?,31,'STORE',8)
                """, UUID.randomUUID().toString(), image.imageUuid().toString());
        var store = new MarketingDraftJdbcStore(jdbc, json);
        var library = new DraftImageLibraryService(jdbc);
        var beans = new StaticListableBeanFactory(Map.of("library", library));
        var font = Path.of(java.net.URI.create(getClass().getResource("/imagelabel/MarketingLabelFixture.ttf").toExternalForm()));
        artifacts = new ReviewedImageArtifacts(jdbc, key -> SOURCE_PNG.clone(),
                new com.bkanent.marketing.imagelabel.AiImageLabelService(font), beans.getBeanProvider(DraftImageLibraryService.class));
        selection = new DraftImageSelectionService(jdbc, store, library);
        service = new MarketingDraftWorkflowService(store, selection, json, clock, artifacts,
                new DepartmentPublicationAuthority(jdbc, json));
        handler = new MarketingDraftWorkflowHandler(service, json);
    }

    private String seedPreReviewRight(JsonNode draft, ImageRef image, long account, String purpose) {
        String right = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO marketing_publication_pre_review_right
                (right_id,account_id,binding_version,content_id,working_revision,working_hash,owner_user_id,
                 image_uuid,image_version,image_hash,purpose,approved_by,evidence_ref)
                VALUES (?,?,1,?,?,?,17,?,?,?,?,19,'verified-scope')
                """, right, account, draft.path("contentId").asText(), draft.path("revision").asLong(),
                draft.path("contentHash").asText(), image.imageUuid().toString(), image.version(), image.contentHash(), purpose);
        return right;
    }

    private ObjectNode licensedSubmit(JsonNode draft, ImageRef image, long account) {
        return licensedSubmit(draft, account, image);
    }

    private ObjectNode licensedSubmit(JsonNode draft, long account, ImageRef... images) {
        var body = imageSubmit(draft, images).put("action", SUBMIT_WITH_LICENSED_IMAGES);
        ((ObjectNode) body.path("payload")).putObject("publicationTarget").put("accountId", Long.toString(account))
                .put("bindingVersion", 1);
        return body;
    }

    private byte[] previewLicensed(JsonNode waiting, ImageRef image) {
        var draft = waiting.at("/payload/view/draft/ref");
        try (var auth = mockStatic(AuthzRequestScope.class)) {
            auth.when(AuthzRequestScope::actorId).thenReturn(17L);
            return asWorkflowActor(REVIEW, "17", "run", "session", () ->
                    service.reviewImage(draft.path("contentId").asText(), draft.path("revision").asLong(),
                            draft.path("contentHash").asText(), image.imageUuid()));
        }
    }

    private JsonNode save(String price) {
        var initial = saveRequest(null);
        var wait = send(initial, WRITE);
        assertThat(wait.at("/payload/request/purpose").textValue()).isEqualTo("MARKETING_DRAFT_CREATE");
        var saved = send(source(initial, wait, available("21", "v1", price, "2BR")), WRITE).path("payload");
        assertThat(saved.path("assetRefs")).isEmpty();
        assertThat(saved.at("/ref/contentId").asText()).startsWith("mwd-");
        return saved;
    }

    private ObjectNode saveRequest(JsonNode expected) {
        var envelope = request(SAVE);
        var payload = envelope.putObject("payload").put("title", "Draft title").put("body", "Draft body");
        payload.putObject("listingRef").put("sourceSystem", "legacy-local").put("sourceId", "21");
        if (expected != null) payload.set("expectedDraft", expected);
        return envelope;
    }

    private ObjectNode submit(JsonNode ref) {
        var envelope = request(SUBMIT);
        var payload = envelope.putObject("payload");
        payload.set("draft", ref);
        payload.putArray("selectedAssets");
        return envelope;
    }

    private ObjectNode imageSubmit(JsonNode ref, ImageRef... images) {
        var envelope = request(SUBMIT_WITH_IMAGES);
        var payload = envelope.putObject("payload");
        payload.set("draft", ref);
        var assets = payload.putArray("selectedAssets");
        for (var image : images) {
            assets.addObject().put("assetId", image.imageUuid().toString()).put("version", Math.toIntExact(image.version()))
                    .put("contentHash", image.contentHash());
        }
        return envelope;
    }

    private ObjectNode replaceImages(JsonNode ref, ImageRef... images) {
        var envelope = request(MarketingDraftWorkflowHandler.REPLACE_IMAGES).put("workflowId", "run");
        var payload = envelope.putObject("payload");
        payload.set("draft", ref);
        payload.set("replacementAssets", imageSubmit(ref, images).at("/payload/selectedAssets"));
        return envelope;
    }

    private ImageRef success(long owner) {
        return success(owner, SOURCE_HASH);
    }

    private ImageRef success(long owner, String hash) {
        var image = new ImageRef(UUID.randomUUID(), 1, hash);
        String batch = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO marketing_draft_image_batch(batch_id,owner_user_id,listing_id) VALUES (?,?,?)", batch, owner, 21);
        jdbc.update("""
                INSERT INTO marketing_draft_image_success(batch_id,item_id,image_uuid,image_revision,image_hash) VALUES (?,?,?,?,?)
                """, batch, UUID.randomUUID().toString(), image.imageUuid().toString(), image.version(), image.contentHash());
        return image;
    }

    private ImageRef privatePublication(long owner) {
        return privatePublication(owner, SOURCE_HASH);
    }

    private ImageRef privatePublication(long owner, String hash) {
        var image = success(owner, hash);
        try (var permission = mockStatic(AuthzRequestScope.class); var actor = mockStatic(VerifiedDomainAuthorization.class)) {
            actor.when(VerifiedDomainAuthorization::requireActorId).thenReturn(owner);
            return tx.execute(status -> selection.publishPrivate(image));
        }
    }

    private void select(JsonNode draft, ImageRef image) {
        var ref = new DraftRef(draft.path("contentId").textValue(), draft.path("revision").longValue(), draft.path("contentHash").textValue());
        try (var permission = mockStatic(AuthzRequestScope.class); var actor = mockStatic(VerifiedDomainAuthorization.class)) {
            actor.when(VerifiedDomainAuthorization::requireActorId).thenReturn(17L);
            tx.executeWithoutResult(status -> selection.select(ref, image));
        }
    }

    private MarketingDraftWorkflowService.RefreshResult refresh(JsonNode ref) {
        var expected = new DraftRef(ref.path("contentId").asText(), ref.path("revision").asLong(), ref.path("contentHash").asText());
        try (var permission = mockStatic(AuthzRequestScope.class); var actor = mockStatic(VerifiedDomainAuthorization.class)) {
            actor.when(VerifiedDomainAuthorization::requireActorId).thenReturn(17L);
            return tx.execute(status -> service.refreshImages(expected));
        }
    }

    private ImageRef setNewPublicationVersion(ImageRef image) {
        var newer = new ImageRef(image.imageUuid(), 2, sha256Bytes(editedPng()));
        jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=?,image_hash=? WHERE image_uuid=?",
                newer.version(), newer.contentHash(), newer.imageUuid().toString());
        return newer;
    }

    private static org.springframework.core.io.ByteArrayResource applicationV2TargetFixture() throws java.io.IOException {
        var sql=Files.readString(migration("20261216_marketing_independent_text_department_application.sql").getFile().toPath());
        var end=sql.indexOf("CREATE TABLE IF NOT EXISTS marketing_independent_text_department_application (");
        if(end<0)throw new IllegalStateException("找不到原目标目录 DDL 边界");
        return new org.springframework.core.io.ByteArrayResource(sql.substring(0,end).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static FileSystemResource migration(String name) {
        Path path = Path.of("sql", "migrations", name);
        return new FileSystemResource(Files.exists(path) ? path : Path.of("..").resolve(path));
    }

    private ObjectNode request(String action) {
        return envelope("REQUEST", action).put("idempotencyKey", UUID.randomUUID().toString());
    }

    private ObjectNode envelope(String kind, String action) {
        return json.createObjectNode().put("schemaVersion", "1.0").put("kind", kind).put("messageId", UUID.randomUUID().toString())
                .put("workflowId", "workflow").put("sourceAgent", "supervisor").put("targetAgent", "marketing-agent")
                .put("action", action).put("contractVersion", "1.0").put("sentAt", clock.now.toString());
    }

    private ObjectNode source(JsonNode original, JsonNode wait, JsonNode outcome) {
        var envelope = resume(original, wait, "RESUME_DOMAIN");
        envelope.withObjectProperty("payload").put("dependencyId", wait.at("/payload/dependencyId").textValue()).putObject("outcome")
                .put("messageId", UUID.randomUUID().toString()).put("status", "SUCCEEDED").set("payload", outcome);
        return envelope;
    }

    private ObjectNode human(JsonNode original, JsonNode wait, String choice, JsonNode answers) {
        var envelope = resume(original, wait, "RESUME_HUMAN");
        var payload = envelope.withObjectProperty("payload").put("challengeId", wait.at("/payload/challengeId").textValue())
                .put("approvalId", UUID.randomUUID().toString()).put("decisionId", UUID.randomUUID().toString())
                .put("humanAction", wait.at("/payload/humanAction").textValue()).put("decision", choice);
        payload.set("subject", wait.at("/payload/subject"));
        payload.set("answers", answers);
        return envelope;
    }

    private ObjectNode resume(JsonNode original, JsonNode wait, String kind) {
        var envelope = envelope(kind, original.path("action").textValue()).put("inReplyTo", wait.path("messageId").textValue())
                .put("contractVersion",original.path("contractVersion").textValue());
        envelope.putObject("payload").put("agentTaskId", original.path("messageId").textValue());
        return envelope;
    }

    private ObjectNode available(String listingId, String version, String price, String layout) {
        var result = json.createObjectNode().put("status", "AVAILABLE");
        result.putObject("snapshot").put("listingId", listingId).put("listingVersion", version).put("contentHash", FACT_HASH)
                .put("observedAt", clock.now.toString()).put("askingPriceYuan", price).put("listingStatus", "ON_SALE")
                .putObject("facts").put("title", "Listing").put("layout", layout).put("areaSquareMetres", "90.25");
        return result;
    }

    private JsonNode send(JsonNode request, String operation) {
        return send(request, operation, "17", "run", "session");
    }

    private JsonNode send(JsonNode request, String operation, String actor, String run, String session) {
        return asWorkflowActor(operation, actor, run, session, () -> handler.handle(context(request)));
    }

    private <T> T asWorkflowActor(String operation, String actor, String run, String session, Supplier<T> action) {
        return asWorkflowActor(operation, actor, run, session, null, 8L, action);
    }

    private <T> T asWorkflowActor(String operation, String actor, String run, String session, Long company,
            long department, Supplier<T> action) {
        var lease = mock(A2aCredentialContext.Lease.class);
        var auth = mock(AuthorizationContext.class);
        when(lease.requireDelegatedOperation()).thenReturn(operation);
        when(lease.versioned()).thenReturn(true);
        when(lease.authorizationContext()).thenReturn(auth);
        when(auth.actorId()).thenReturn(actor);
        when(auth.runId()).thenReturn(run);
        when(auth.sessionId()).thenReturn(session);
        when(auth.audience()).thenReturn("agent-service");
        when(auth.allowedOperations()).thenReturn(List.of(WRITE, REVIEW));
        when(auth.companyId()).thenReturn(company);
        when(auth.departmentId()).thenReturn(department);
        when(auth.businessIdentities()).thenReturn(Map.of("ORG_STORE", 8L));
        var freshness = mock(com.bkanent.common.authz.AuthzFreshness.class);
        when(lease.freshness()).thenReturn(freshness);
        when(freshness.userId()).thenReturn(actor);
        when(freshness.permissionHash()).thenReturn(FACT_HASH);
        when(freshness.status()).thenReturn(com.bkanent.common.authz.AuthorizationStatus.ACTIVE);
        when(freshness.notAfterEpochSecond()).thenReturn(Long.MAX_VALUE);
        when(auth.permissionHash()).thenReturn(FACT_HASH);
        when(auth.expiresAtEpochSecond()).thenReturn(Long.MAX_VALUE);
        when(auth.runHardDeadlineEpochSecond()).thenReturn(Long.MAX_VALUE);
        try (var ignored = A2aCredentialContext.open(lease)) {
            return tx.execute(status -> action.get());
        }
    }

    private RequestContext context(JsonNode request) {
        return sdkContext(new DataPart(json.convertValue(request, new TypeReference<Map<String, Object>>() { })));
    }

    private RequestContext sdkContext(io.a2a.spec.Part<?>... parts) {
        String taskId = "sdk-" + UUID.randomUUID();
        var message = new Message.Builder().role(Message.Role.USER).taskId(taskId).contextId(taskId)
                .messageId(UUID.randomUUID().toString()).parts(List.of(parts)).build();
        return new RequestContext.Builder().setParams(new MessageSendParams(message, null, Map.of())).setTaskId(taskId).setContextId(taskId).build();
    }

    private static byte[] png() {
        return png(0);
    }

    private static byte[] editedPng() {
        return png(0x123456);
    }

    private static byte[] png(int pixel) {
        try {
            var bytes = new java.io.ByteArrayOutputStream();
            var image = new java.awt.image.BufferedImage(640, 400, java.awt.image.BufferedImage.TYPE_INT_RGB);
            image.setRGB(0, 0, pixel);
            javax.imageio.ImageIO.write(image, "png", bytes);
            return bytes.toByteArray();
        } catch (java.io.IOException failure) {
            throw new AssertionError(failure);
        }
    }

    private static String sha256Bytes(byte[] bytes) {
        try { return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (java.security.NoSuchAlgorithmException failure) { throw new AssertionError(failure); }
    }

    private long count(String table) {
        return countWhere(table, "1=1");
    }

    private long countWhere(String table, String condition) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM marketing_workflow_draft_" + table + " WHERE " + condition, Long.class);
    }

    private static void assertInvalid(Runnable call, String code) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(A2aInputException.class, e -> assertThat(e.code()).isEqualTo(code));
    }

    private static final class MutableClock extends Clock {
        volatile Instant now = Instant.parse("2026-12-03T12:00:00Z");
        @Override public ZoneId getZone() { return ZoneId.of("UTC"); }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }
}
