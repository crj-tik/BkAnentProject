package com.bkanent.listing.rag;

import com.bkanent.common.authz.*;
import com.bkanent.common.sales.SalesReportFacts;
import com.bkanent.common.authz.SalesReportScopeReceipt.Scope;
import com.bkanent.listing.service.ListingSalesFactsService;
import com.bkanent.listing.rpc.ListingSalesFactsRpcServiceImpl;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRestExceptionHandler;
import com.bkanent.common.authz.ListingSigningDraftDayStoreReceipt;
import com.bkanent.common.authz.ListingRegistrationDayStoreReceipt;
import com.bkanent.listing.service.ListingSigningDraftDayStoreProvenance;
import com.bkanent.common.rag.ListingSigningIdentityRequest;
import com.bkanent.common.rag.ListingViewingAppointmentRequest;
import com.bkanent.common.rpc.ListingViewingAppointmentSource;
import com.bkanent.common.rpc.ListingSigningIdentityReceipt;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.listing.config.ListingAuthorizationProperties;
import com.bkanent.listing.controller.ListingSigningRegistrationController;
import com.bkanent.listing.customer.ListingSigningIdentityClient;
import com.bkanent.listing.customer.ListingViewingAppointmentClient;
import com.bkanent.listing.service.ListingSigningPrecheckService;
import com.bkanent.listing.service.ListingSigningRegistrationService;
import com.bkanent.listing.config.ListingSigningCancellationScopeProperties;
import com.bkanent.listing.config.ListingSigningReturnScopeProperties;
import com.bkanent.listing.config.ListingSigningReviewScopeProperties;
import com.bkanent.listing.config.ListingTransferReviewScopeProperties;
import com.bkanent.listing.controller.ListingSigningCancellationController;
import com.bkanent.listing.controller.ListingSigningApprovalController;
import com.bkanent.listing.controller.ListingTransferEvidenceController;
import com.bkanent.listing.controller.ListingTransferCompletionController;
import com.bkanent.listing.controller.ListingTransferReviewQueueController;
import com.bkanent.listing.controller.ListingViewingAppointmentController;
import com.bkanent.listing.controller.ListingAppointmentLifecycleController;
import com.bkanent.listing.service.ListingAppointmentLifecycleService;
import com.bkanent.listing.controller.ListingSigningCurrentVersionController;
import com.bkanent.listing.controller.ListingSigningRevisionController;
import com.bkanent.listing.service.ListingSigningCancellationService;
import com.bkanent.listing.service.ListingSigningApprovalService;
import com.bkanent.listing.service.ListingTransferEvidenceService;
import com.bkanent.listing.service.ListingTransferCompletionService;
import com.bkanent.listing.service.ListingTransferReviewQueueService;
import com.bkanent.listing.service.ListingViewingAppointmentService;
import com.bkanent.listing.service.ListingSigningCurrentVersionService;
import com.bkanent.listing.service.ListingSigningReturnService;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ListingSigningRegistrationTest extends ListingRegistrationHttpFixture {
    private static final String DRAFT = "/listings/11/signing/drafts";
    private static final List<String> OPS = List.of(ListingSigningRegistrationService.WRITE,
            ListingSigningIdentityRequest.OPERATION, ListingSigningIdentityRequest.CUSTOMER_OPERATION);
    private final ListingSigningIdentityClient signingIdentities = mock(ListingSigningIdentityClient.class);
    private MockMvc signing;
    private ListingSigningRegistrationService registrationForDraftStore;
    private final ListingViewingAppointmentClient viewingSources = mock(ListingViewingAppointmentClient.class);
    private static final List<String> APPOINTMENT = List.of(ListingViewingAppointmentRequest.OPERATION,
            ListingViewingAppointmentRequest.CUSTOMER_OPERATION, "customer.read");
    private Instant approvalTime;
    private final Instant plannedAt = Instant.now().plusSeconds(86400).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
    private final ListingSigningCancellationScopeProperties cancelScope = new ListingSigningCancellationScopeProperties();
    private final ListingSigningReturnScopeProperties returnScope = new ListingSigningReturnScopeProperties();
    private final ListingSigningReviewScopeProperties reviewScope = new ListingSigningReviewScopeProperties();
    private static final List<String> REVIEW = List.of(ListingSigningCurrentVersionService.REVIEW_READ);
    private final ListingTransferReviewScopeProperties transferScope = new ListingTransferReviewScopeProperties();
    private static final List<String> TRANSFER_REVIEW = List.of(ListingTransferCompletionService.READ);
    private static final List<String> TERMINATE = List.of(ListingTransferCompletionService.READ, ListingTransferCompletionService.TERMINATE);
    private static final List<String> TRANSFER_RETURN = List.of(ListingTransferCompletionService.READ, ListingTransferCompletionService.RETURN);
    private static final List<String> TRANSFER_CONFIRM = List.of(ListingTransferCompletionService.READ, ListingTransferCompletionService.CONFIRM);
    private static final List<String> TRANSFER = List.of(ListingTransferEvidenceService.OPERATION);
    private static final List<String> APPROVE = List.of(ListingSigningCurrentVersionService.REVIEW_READ,
            ListingSigningApprovalService.OPERATION);
    private static final List<String> RETURN = List.of(ListingSigningReturnService.OPERATION);
    private static final List<String> CANCEL = List.of(ListingSigningCancellationService.OPERATION);
    private static final String WRONG = "00000000-0000-4000-8000-000000000001";

    private ListingTransferEvidenceService transferService;
    private ListingSigningCurrentVersionService signingVersionFixture;
    private com.bkanent.listing.service.ListingOwnSigningHistoryService signingHistoryFixture;
    private ListingTransferReviewQueueService transferQueueFixture;
    private ListingTransferCompletionService transferCompletionFixture;
    private ListingSigningCancellationService cancellationFixture;
    private com.bkanent.listing.service.ListingTransferVoidEffect voidEffectFixture;
    private com.bkanent.listing.service.ListingSalesEventOutbox salesEventFixture;

    @BeforeEach
    void setupSigning() {
        insert(11);
        for (String name : List.of("primary_signing", "signing_cancellation", "signing_revision", "viewing_appointment", "temporary_appointment", "appointment_cancellation", "signing_approval", "transfer_submission", "transfer_completion", "transfer_return", "transfer_termination", "signing_collaboration", "signing_collaboration_registration")) {
            var date = name.equals("transfer_return") || name.equals("transfer_termination") || name.startsWith("signing_collaboration")
                    ? "20261210" : "20261209";
            var migration = Path.of("sql/migrations/" + date + "_listing_" + name + ".sql");
            if (!Files.isRegularFile(migration)) migration = Path.of("..").resolve(migration);
            new ResourceDatabasePopulator(new FileSystemResource(migration)).execute(jdbc.getDataSource());
        }
        var disposition = Path.of("..", "sql", "migrations", "20261214_listing_signing_appointment_disposition.sql");
        new ResourceDatabasePopulator(new FileSystemResource(disposition)).execute(jdbc.getDataSource());
        jdbc.execute("ALTER TABLE listing_signing_registration ADD COLUMN registered_company_id BIGINT");
        cancelScope.setGrants(List.of(new ListingSigningCancellationScopeProperties.ScopeGrant(777, 11, 123L, null)));
        var props = new ListingAuthorizationProperties();
        props.setEnabled(true);
        props.setAuthorityPublicKeys(Map.of(KEY_ID, ServiceIdentityCrypto.encodePublicKey(authority.getPublic())));
        var precheck = new ListingSigningPrecheckService(domain, signingIdentities);
        var registration = new ListingSigningRegistrationService(jdbc, tx.getTransactionManager(), precheck);
        registrationForDraftStore = registration;
        var controller = new ListingSigningRegistrationController(registration);
        returnScope.setGrants(List.of(new ListingSigningReturnScopeProperties.ScopeGrant(776, 11, 123L, null)));
        var versions = new ListingSigningCurrentVersionService(jdbc, tx.getTransactionManager(), reviewScope, returnScope);
        cancellationFixture=new ListingSigningCancellationService(jdbc,tx.getTransactionManager(),cancelScope,versions);
        var cancellation = new ListingSigningCancellationController(cancellationFixture);
        var revisions = new ListingSigningRevisionController(
                new ListingSigningReturnService(jdbc, tx.getTransactionManager(), returnScope, versions), registration);
        reviewScope.setGrants(List.of(new ListingSigningReviewScopeProperties.ScopeGrant(775, 11, 123L, null)));
        signingVersionFixture=versions;
        var currentVersion = new ListingSigningCurrentVersionController(versions);
        var approval = new ListingSigningApprovalController(
                new ListingSigningApprovalService(jdbc, tx.getTransactionManager(), reviewScope, versions, new java.time.Clock() {
                    @Override public java.time.ZoneId getZone() { return java.time.ZoneOffset.UTC; }
                    @Override public java.time.Clock withZone(java.time.ZoneId zone) { return java.time.Clock.fixed(instant(), zone); }
                    @Override public Instant instant() { return approvalTime == null ? Instant.now() : approvalTime; }
                }));
        var appointments = new ListingViewingAppointmentController(
                new ListingViewingAppointmentService(jdbc, tx.getTransactionManager(), viewingSources));
        transferService = new ListingTransferEvidenceService(jdbc, tx.getTransactionManager(), versions);
        var transferEvidence = new ListingTransferEvidenceController(transferService);
        var transferQueue = new ListingTransferReviewQueueService(jdbc, transferScope);
        transferQueueFixture=transferQueue;
        transferCompletionFixture=new ListingTransferCompletionService(jdbc,tx.getTransactionManager(),versions,transferService,transferScope,transferQueue);
        var transferCompletion=new ListingTransferCompletionController(transferCompletionFixture);
        signingHistoryFixture=new com.bkanent.listing.service.ListingOwnSigningHistoryService(jdbc,tx.getTransactionManager(),versions,transferService);
        var history=new com.bkanent.listing.controller.ListingOwnSigningHistoryController(signingHistoryFixture);
        voidEffectFixture=new com.bkanent.listing.service.ListingTransferVoidEffect(jdbc,actualListings,this.history,outbox);
        signing = MockMvcBuilders.standaloneSetup(controller, cancellation, revisions, currentVersion, appointments,
                appointmentLifecycle(), approval, transferEvidence, transferCompletion, new ListingTransferReviewQueueController(transferQueue), history,
                new com.bkanent.listing.service.ListingCompletedTransferVoidController(jdbc,tx.getTransactionManager(),versions,json,
                    voidEffectFixture,transferQueue)).setControllerAdvice(new AuthzRestExceptionHandler())
                .addFilters(new ListingAuthorizationIngressFilter(props)).build();
        when(viewingSources.verify(anyString(), anyLong(), anyLong(), anyLong(), anyLong())).thenAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive(), "Customer proof must precede the listing lock");
            return new ListingViewingAppointmentSource(1, "synthetic-source", "b".repeat(64),
                    Instant.now().getEpochSecond() + 20, 9);
        });
        when(signingIdentities.verify(anyString(),anyLong(),anyLong(),anyLong(),anyLong(),
                any(com.bkanent.common.rpc.ListingProjectEvidence.class))).thenAnswer(call -> {
            assertEquals(com.bkanent.listing.model.ListingPhysicalAddress.project(domain.getById(call.<Long>getArgument(1))),call.getArgument(5));
            // 仅本测试的独立受控身份服务替身；保留原各用例的超时/冲突/变更检查。
            return signingIdentities.verify(call.getArgument(0),call.<Long>getArgument(1),call.<Long>getArgument(2),
                    call.<Long>getArgument(3),call.<Long>getArgument(4));
        });
        when(signingIdentities.verify(anyString(), anyLong(), anyLong(), anyLong(), anyLong())).thenAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive(), "Remote proof must precede the database lock");
            assertEquals(901L, (long) call.getArgument(4));
            return identityReceipt(call.getArgument(3), call.getArgument(4));
        });
    }

    @Test
    void privateTransferOriginalsAndIndependentVoidAreActualSignedVersionedWorkflow() throws Exception {
        var registration=submitForCompany("sales23-private");
        var approval=confirmSigning(registration,"sales23-signing");
        var broker=Map.of("BROKER",41L,"COMPANY",101L);
        var reviewer=Map.of("COMPANY",101L);
        var wrongCompany=Map.of("COMPANY",102L);
        transferScope.setQueueCompanyIds(java.util.Set.of(101L,102L));
        transferScope.setCompletionEnabled(true);transferScope.setReturnEnabled(true);transferScope.setTerminationEnabled(true);
        var fullReview=List.of(ListingTransferCompletionService.READ,ListingTransferCompletionService.CONFIRM,
                ListingTransferCompletionService.RETURN,ListingTransferCompletionService.TERMINATE);
        String ownerRoot=decisionPath(registration,"transfer-submissions"), reviewRoot=decisionPath(registration,"transfer-review");
        var noMaterial=accepted(signing.perform(signedAs(new byte[0],fullReview,reviewer,reviewRoot+"/current",false,"774",HttpMethod.GET))
            .andExpect(status().isOk()).andReturn());
        assertEquals("NOT_SUBMITTED",noMaterial.path("status").asText());assertTrue(noMaterial.path("canTerminate").asBoolean());
        assertFalse(noMaterial.path("canConfirm").asBoolean());
        byte[] pdf=new byte[512*1024+23];byte[] prefix="%PDF-1.7\n".getBytes(StandardCharsets.UTF_8);
        System.arraycopy(prefix,0,pdf,0,prefix.length);
        byte[] eof="\n%%EOF".getBytes(StandardCharsets.UTF_8);System.arraycopy(eof,0,pdf,pdf.length-eof.length,eof.length);
        String id=UUID.randomUUID().toString(),sha=com.bkanent.common.authz.AuthzCanonicalHash.bodyHash(pdf);
        String upload=ownerRoot+"/attachments/chunks";
        var first=Map.of("attachmentId",id,"fileName","合成依据.pdf","contentType","application/pdf","sha256",sha,
                "totalBytes",pdf.length,"chunkIndex",0,"chunkCount",2,"dataBase64",java.util.Base64.getEncoder().encodeToString(java.util.Arrays.copyOfRange(pdf,0,512*1024)));
        byte[] firstBytes=json.writeValueAsBytes(first);
        signing.perform(signedAs(firstBytes,TRANSFER,broker,upload,false,"124",HttpMethod.POST)).andExpect(status().isForbidden());
        var chunk=accepted(signing.perform(signedAs(firstBytes,TRANSFER,broker,upload,false,"123",HttpMethod.POST)).andExpect(status().isOk()).andReturn());
        assertFalse(chunk.path("complete").asBoolean());assertEquals(1,chunk.path("receivedChunks").asInt());
        assertEquals(chunk,accepted(signing.perform(signedAs(firstBytes,TRANSFER,broker,upload,false,"123",HttpMethod.POST)).andExpect(status().isOk()).andReturn()));
        var submit=json.createObjectNode().put("requestId","sales23-v1").put("approvalId",approval.path("approvalId").asText())
            .put("holdId",approval.path("holdId").asText()).put("expectedRegistrationRevision",approval.path("registrationRevision").asLong())
            .put("expectedEvidenceRevision",0).put("reportedTransferredAt","2026-12-02T09:00:00Z").put("evidenceNote","");
        submit.putArray("attachmentIds").add(id);
        byte[] material=json.writeValueAsBytes(submit);
        signing.perform(signedAs(material,TRANSFER,broker,ownerRoot,false,"123",HttpMethod.POST)).andExpect(status().isConflict());
        var last=new java.util.HashMap<String,Object>(first);last.put("chunkIndex",1);
        last.put("dataBase64",java.util.Base64.getEncoder().encodeToString(java.util.Arrays.copyOfRange(pdf,512*1024,pdf.length)));
        byte[] lastBytes=json.writeValueAsBytes(last);
        assertTrue(accepted(signing.perform(signedAs(lastBytes,TRANSFER,broker,upload,false,"123",HttpMethod.POST)).andExpect(status().isOk()).andReturn()).path("complete").asBoolean());
        var receipt=accepted(signing.perform(signedAs(material,TRANSFER,broker,ownerRoot,false,"123",HttpMethod.POST)).andExpect(status().isOk()).andReturn());
        assertEquals(receipt,accepted(signing.perform(signedAs(material,TRANSFER,broker,ownerRoot,false,"123",HttpMethod.POST)).andExpect(status().isOk()).andReturn()));
        String original=receipt.path("submissionId").asText();
        String file=ownerRoot+"/"+original+"/attachments/"+id,reviewFile=reviewRoot+"/submissions/"+original+"/attachments/"+id;
        signing.perform(signedAs(new byte[0],TRANSFER,broker,file,false,"123",HttpMethod.GET)).andExpect(status().isOk())
            .andExpect(header().string("Cache-Control","no-store")).andExpect(header().string("X-Content-Type-Options","nosniff"))
            .andExpect(content().bytes(pdf));
        signing.perform(signedAs(new byte[0],TRANSFER_REVIEW,reviewer,reviewFile,false,"774",HttpMethod.GET)).andExpect(status().isOk()).andExpect(content().bytes(pdf));
        signing.perform(signedAs(new byte[0],TRANSFER_REVIEW,wrongCompany,reviewFile,false,"774",HttpMethod.GET)).andExpect(status().isForbidden());
        signing.perform(signedAs(new byte[0],REVIEW,reviewer,reviewFile,true,"777",HttpMethod.GET)).andExpect(status().isForbidden());
        signing.perform(signedAs(new byte[0],TRANSFER,broker,file,false,"124",HttpMethod.GET)).andExpect(status().isForbidden());
        signing.perform(signedAs(new byte[0],TRANSFER,broker,ownerRoot+"/attachments/"+id+"/discard",false,"123",HttpMethod.POST)).andExpect(status().isConflict());
        var current=accepted(signing.perform(signedAs(new byte[0],fullReview,reviewer,reviewRoot+"/current",false,"774",HttpMethod.GET)).andExpect(status().isOk()).andReturn());
        assertTrue(current.path("canConfirm").asBoolean());assertTrue(current.path("canReturn").asBoolean());
        assertEquals(sha,current.at("/attachments/0/sha256").asText());assertTrue(current.path("canReadAttachments").asBoolean());
        var returned=accepted(signing.perform(companyTransferDecision(registration,current,"sales23-return",reviewer,"774",fullReview,"return")).andExpect(status().isOk()).andReturn());
        var returnedCurrent=accepted(signing.perform(signedAs(new byte[0],fullReview,reviewer,reviewRoot+"/current",false,"774",HttpMethod.GET)).andExpect(status().isOk()).andReturn());
        assertEquals("RETURNED",returnedCurrent.path("status").asText());assertTrue(returnedCurrent.path("canTerminate").asBoolean());
        assertEquals(1,count("primary_hold"));assertFalse(returnedCurrent.path("canConfirm").asBoolean());
        var correction=submit.deepCopy().put("requestId","sales23-v2").put("expectedEvidenceRevision",1)
            .put("revisionReason","合成补正").put("expectedReturnId",returned.path("returnId").asText()).put("evidenceNote","合成新正文");
        correction.putArray("attachmentIds");
        var second=accepted(signing.perform(signedAs(json.writeValueAsBytes(correction),TRANSFER,broker,ownerRoot+"/correct-returned",false,"123",HttpMethod.POST)).andExpect(status().isOk()).andReturn());
        signing.perform(companyTransferDecision(registration,current,"sales23-stale",reviewer,"774",fullReview,"confirm")).andExpect(status().isConflict());
        var latest=accepted(signing.perform(signedAs(new byte[0],fullReview,reviewer,reviewRoot+"/current",false,"774",HttpMethod.GET)).andExpect(status().isOk()).andReturn());
        assertEquals(second.path("submissionId"),latest.path("submissionId"));
        var completion=accepted(signing.perform(companyTransferDecision(registration,latest,"sales23-complete",reviewer,"774",fullReview,"confirm")).andExpect(status().isOk()).andReturn());
        assertEquals("ON_SALE",jdbc.queryForObject("SELECT status FROM listing_info WHERE id=11",String.class));
        assertEquals(5,value("SELECT version FROM listing_info WHERE id=11"));
        assertEquals(1,count("primary_hold"));
        var historical=accepted(signing.perform(signedAs(new byte[0],fullReview,reviewer,reviewRoot+"/history",false,"774",HttpMethod.GET)).andExpect(status().isOk()).andReturn());
        assertEquals("CONFIRMED",historical.at("/materials/0/status").asText());assertEquals("RETURNED",historical.at("/materials/1/status").asText());
        assertEquals(sha,historical.at("/materials/1/attachments/0/sha256").asText());
        assertEquals(774L,historical.at("/completion/confirmedByUserId").asLong());assertTrue(historical.path("canReadAttachments").asBoolean());
        assertEquals(4,historical.path("authorizationHistory").size());
        var completedAuthority=java.util.stream.StreamSupport.stream(historical.path("authorizationHistory").spliterator(),false)
            .filter(x->x.path("actionId").equals(completion.path("completionId"))).findFirst().orElseThrow();
        assertEquals("COMPLETE",completedAuthority.path("action").asText());
        assertEquals(774L,completedAuthority.path("actorUserId").asLong());
        assertEquals(101L,completedAuthority.path("companyId").asLong());
        assertEquals(1L,completedAuthority.path("permissionRevision").asLong());
        assertTrue(completedAuthority.path("permissionHash").asText().matches("[a-f0-9]{64}"));
        var before=jdbc.queryForMap("SELECT * FROM listing_transfer_completion");
        String vp=reviewRoot+"/completion/"+completion.path("completionId").asText()+"/void";
        var initiate=List.of("listing.transfer.void.initiate");var confirm=List.of("listing.transfer.void.confirm");
        var ready=accepted(signing.perform(signedAs(new byte[0],initiate,reviewer,vp,false,"777",HttpMethod.GET)).andExpect(status().isOk()).andReturn());
        assertTrue(ready.path("canInitiate").asBoolean());
        byte[] proposedBody=json.writeValueAsBytes(Map.of("requestId","sales23-void","completionDigest",ready.path("completionDigest").asText(),"reason","合成独立作废理由"));
        signing.perform(signedAs(proposedBody,List.of(),reviewer,vp,true,"777",HttpMethod.POST)).andExpect(status().isForbidden());
        var proposed=accepted(signing.perform(signedAs(proposedBody,initiate,reviewer,vp,false,"777",HttpMethod.POST)).andExpect(status().isOk()).andReturn());
        assertEquals(1,count("primary_hold"));assertEquals(0,value("SELECT COUNT(*) FROM listing_transfer_void_effect"));
        var inspect=accepted(signing.perform(signedAs(new byte[0],confirm,reviewer,vp,false,"776",HttpMethod.GET)).andExpect(status().isOk()).andReturn());
        assertEquals("合成独立作废理由",inspect.path("reason").asText());assertTrue(inspect.path("canConfirm").asBoolean());
        String verify=vp+"/"+proposed.path("proposalId").asText()+"/confirm";
        byte[] decision=json.writeValueAsBytes(Map.of("requestId","sales23-void-confirm","completionDigest",ready.path("completionDigest").asText(),"proposalDigest",proposed.path("proposalDigest").asText()));
        signing.perform(signedAs(decision,confirm,reviewer,verify,false,"777",HttpMethod.POST)).andExpect(status().isForbidden());
        signing.perform(signedAs(decision,confirm,wrongCompany,verify,false,"776",HttpMethod.POST)).andExpect(status().isForbidden());
        var done=accepted(signing.perform(signedAs(decision,confirm,reviewer,verify,false,"776",HttpMethod.POST)).andExpect(status().isOk()).andReturn());
        assertEquals(done,accepted(signing.perform(signedAs(decision,confirm,reviewer,verify,false,"776",HttpMethod.POST)).andExpect(status().isOk()).andReturn()));
        assertEquals(0,count("primary_hold"));assertEquals(1,value("SELECT COUNT(*) FROM listing_transfer_void_effect"));
        assertEquals("OFFLINE",jdbc.queryForObject("SELECT status FROM listing_info WHERE id=11",String.class));
        assertEquals(6,value("SELECT version FROM listing_info WHERE id=11"));
        long firstApproved=jdbc.queryForObject("SELECT approved_ms FROM listing_signing_approval",Long.class);
        long ended=jdbc.queryForObject("SELECT effected_ms FROM listing_transfer_void_effect",Long.class);
        var tempGrant=viewingEvidence("customer-service",List.of(VIEWING_WRITE,"listing.read"),Map.of("BROKER",41L),"123");
        assertEquals("SIGNING_APPROVAL_DAY",directCheck(11,6,firstApproved,tempGrant).disposition().name());
        assertEquals("BEFORE_SIGNING_APPROVAL",dualActualViewingAt(firstApproved-1).disposition().name());
        assertEquals("SIGNING_APPROVAL_DAY",dualActualViewingAt(firstApproved).disposition().name());
        assertEquals(com.bkanent.common.rag.RagErrorCode.SOURCE_VERSION_CONFLICT,
                assertThrows(com.bkanent.common.rag.RagException.class,()->dualActualViewingAt(ended)).code());
        var sourceGrants=List.of(VIEWING_WRITE,"customer.temporary-buyer.read.own","listing.read");
        var knownSource=accepted(registrationMvc.perform(signedAs(new byte[0],sourceGrants,Map.of("BROKER",41L),
                "/listings/11/temporary-actual-viewing-source/v1",false,"123",HttpMethod.GET)).andExpect(status().isOk()).andReturn());
        assertEquals("6",knownSource.path("listingVersion").asText());
        assertEquals(before.get("COMPLETION_ID"),jdbc.queryForObject("SELECT completion_id FROM listing_transfer_completion",String.class));
        assertEquals(before.get("CONFIRMED_MS"),jdbc.queryForObject("SELECT confirmed_ms FROM listing_transfer_completion",Long.class));
        var h=accepted(signing.perform(signedAs(new byte[0],TRANSFER,broker,ownerRoot+"/history",false,"123",HttpMethod.GET)).andExpect(status().isOk()).andReturn());
        assertEquals("CANCELLED",h.path("registrationStatus").asText());assertTrue(h.at("/void/effectApplied").asBoolean());
        signing.perform(signedAs(new byte[0],TRANSFER,broker,file,false,"123",HttpMethod.GET)).andExpect(status().isOk()).andExpect(content().bytes(pdf));
        var market = new com.bkanent.listing.source.ListingMarketingCandidateService(businessSource,"");
        var scope = new com.bkanent.listing.source.ListingAccessScope(123,null,false);
        var saleQuery = json.createObjectNode().put("marketingUse","FOR_SALE");
        saleQuery.putObject("ownListingRef").put("sourceSystem","legacy-local").put("sourceId","11");
        var caseQuery = saleQuery.deepCopy().put("marketingUse","COMPLETED_CASE");
        assertTrue(market.search(saleQuery,()->scope).items().isEmpty());
        assertTrue(market.search(caseQuery,()->scope).items().isEmpty());
        // 单改挂牌字段并非真实复挂牌，旧成交不能重新有效。
        jdbc.update("UPDATE listing_info SET status='ON_SALE' WHERE id=11");
        assertTrue(market.search(saleQuery,()->scope).items().isEmpty());
        assertTrue(buyerIds().isEmpty());
        assertEquals(com.bkanent.common.rag.RagErrorCode.SOURCE_VERSION_CONFLICT,
                assertThrows(com.bkanent.common.rag.RagException.class,()->dualActualViewingAt(ended)).code());
        jdbc.update("UPDATE listing_info SET status='OFFLINE' WHERE id=11");
        long anchor=jdbc.queryForObject("SELECT status_record_id FROM listing_transfer_void_effect",Long.class);
        var ids=Map.of("BROKER",41L,"STORE",8L,"COMPANY",100L);
        String apps="/listings/11/listing-applications";
        var app=accepted(registrationMvc.perform(signed(json.writeValueAsBytes(Map.of("requestId","sales23-relist","expectedVersion",6,
                "expectedDelistRecordId",anchor)),List.of(OWN,READ,"customer.read"),ids,apps,false)).andExpect(status().isOk()).andReturn());
        assertEquals("RELIST",app.path("type").asText());
        reviewScopes.setGrants(List.of(new com.bkanent.listing.config.ListingApplicationReviewScopeProperties.ScopeGrant(456,11,123L,null,true)));
        var reviewed=accepted(registrationMvc.perform(signedAs(json.writeValueAsBytes(Map.of("requestId","sales23-relist-review","expectedSubmittedVersion",6,"decision","APPROVE")),
                List.of("listing.application.review"),Map.of("COMPANY",100L),apps+"/"+app.path("applicationId").asText()+"/review",false,"456",HttpMethod.POST)).andExpect(status().isOk()).andReturn());
        assertEquals("APPROVED",reviewed.path("applicationStatus").asText());assertEquals("ON_SALE",jdbc.queryForObject("SELECT status FROM listing_info WHERE id=11",String.class));
        assertEquals(7,value("SELECT version FROM listing_info WHERE id=11"));
        var saleAfter = market.search(saleQuery,()->scope);
        assertFalse(saleAfter.items().isEmpty());
        assertEquals("listing-v7",saleAfter.items().get(0).listingVersion());
        assertTrue(market.search(caseQuery,()->scope).items().isEmpty());
        // 审核早于作废的异常历史不能替代本轮真实性审核。
        var reviewAt=jdbc.queryForObject("SELECT decided_at FROM listing_application_review",java.sql.Timestamp.class);
        jdbc.update("UPDATE listing_application_review SET decided_at=?",java.sql.Timestamp.from(Instant.now().minusSeconds(3600)));
        assertTrue(market.search(saleQuery,()->scope).items().isEmpty());
        jdbc.update("UPDATE listing_application_review SET decided_at=?",reviewAt);
        signing.perform(appointment(11,18,7,"sales23-after-real-relist",plannedAt,APPOINTMENT)).andExpect(status().isOk());
        assertEquals(List.of(11L),buyerIds());
        Thread.sleep(5);
        long newViewing=System.currentTimeMillis()-1;
        assertEquals("ON_SALE_AT_CHECK",dualActualViewingAt(newViewing).disposition().name());
        assertEquals("ON_SALE_AT_CHECK",directCheck(11,7,newViewing,tempGrant).disposition().name());
        assertEquals("RELISTED_GAP_VIEWING",dualActualViewingAt(ended).disposition().name());
        assertEquals("RELISTED_GAP_VIEWING",directCheck(11,7,ended,tempGrant).disposition().name());
        assertEquals("SIGNING_APPROVAL_DAY",dualActualViewingAt(firstApproved).disposition().name());
        assertEquals("SIGNING_APPROVAL_DAY",directCheck(11,7,firstApproved,tempGrant).disposition().name());
        assertEquals(completion,accepted(signing.perform(companyTransferDecision(registration,latest,"sales23-complete",reviewer,"774",fullReview,"confirm")).andExpect(status().isOk()).andReturn()));
        assertEquals(returned,accepted(signing.perform(companyTransferDecision(registration,current,"sales23-return",reviewer,"774",fullReview,"return")).andExpect(status().isOk()).andReturn()));
        assertEquals(1,value("SELECT COUNT(*) FROM listing_transfer_completion"));assertEquals(1,value("SELECT COUNT(*) FROM listing_transfer_submission_attachment"));
    }

    @Test
    void privateAttachmentValidationAndDiscardDoNotCreateBusinessMaterial() throws Exception {
        var r=submitForCompany("sales23-upload-guard");confirmSigning(r,"sales23-upload-guard-approve");
        var ids=Map.of("BROKER",41L,"COMPANY",101L);String path=decisionPath(r,"transfer-submissions/attachments/chunks");
        byte[] pdf="%PDF-1.7\n合成\n%%EOF".getBytes(StandardCharsets.UTF_8);
        String id=UUID.randomUUID().toString();
        var good=new java.util.HashMap<String,Object>(Map.of("attachmentId",id,"fileName","合成.pdf","contentType","application/pdf",
            "sha256",com.bkanent.common.authz.AuthzCanonicalHash.bodyHash(pdf),"totalBytes",pdf.length,"chunkIndex",0,"chunkCount",1,
            "dataBase64",java.util.Base64.getEncoder().encodeToString(pdf)));
        for(var bad:List.<Map<String,Object>>of(Map.of("fileName","../secret.pdf"),Map.of("contentType","text/html"),
                Map.of("totalBytes",5*1024*1024+1),Map.of("chunkIndex",1),Map.of("chunkCount",2),Map.of("dataBase64","invalid!"))){
            var req=new java.util.HashMap<>(good);req.putAll(bad);
            signing.perform(signedAs(json.writeValueAsBytes(req),TRANSFER,ids,path,false,"123",HttpMethod.POST)).andExpect(status().isBadRequest());
        }
        byte[] invalid="not a pdf".getBytes(StandardCharsets.UTF_8);
        var wrongFormat=new java.util.HashMap<>(good);wrongFormat.put("totalBytes",invalid.length);
        wrongFormat.put("sha256",com.bkanent.common.authz.AuthzCanonicalHash.bodyHash(invalid));
        wrongFormat.put("dataBase64",java.util.Base64.getEncoder().encodeToString(invalid));
        signing.perform(signedAs(json.writeValueAsBytes(wrongFormat),TRANSFER,ids,path,false,"123",HttpMethod.POST)).andExpect(status().isBadRequest());
        var wrongHash=new java.util.HashMap<>(good);wrongHash.put("sha256","0".repeat(64));
        signing.perform(signedAs(json.writeValueAsBytes(wrongHash),TRANSFER,ids,path,false,"123",HttpMethod.POST)).andExpect(status().isConflict());
        assertEquals(0,value("SELECT COUNT(*) FROM listing_transfer_attachment"));
        assertEquals(0,value("SELECT COUNT(*) FROM listing_transfer_attachment_chunk"));
        for(int i=0;i<5;i++){
            good.put("attachmentId",i==0?id:UUID.randomUUID().toString());
            signing.perform(signedAs(json.writeValueAsBytes(good),TRANSFER,ids,path,false,"123",HttpMethod.POST)).andExpect(status().isOk());
        }
        good.put("attachmentId",UUID.randomUUID().toString());
        signing.perform(signedAs(json.writeValueAsBytes(good),TRANSFER,ids,path,false,"123",HttpMethod.POST)).andExpect(status().isConflict());
        String discard=decisionPath(r,"transfer-submissions/attachments/"+id+"/discard");
        signing.perform(signedAs(new byte[0],TRANSFER,ids,discard,false,"124",HttpMethod.POST)).andExpect(status().isForbidden());
        signing.perform(signedAs(new byte[0],TRANSFER,ids,discard,false,"123",HttpMethod.POST)).andExpect(status().isNoContent());
        signing.perform(signedAs(new byte[0],TRANSFER,ids,discard,false,"123",HttpMethod.POST)).andExpect(status().isNoContent());
        signing.perform(signedAs(json.writeValueAsBytes(good),TRANSFER,ids,path,false,"123",HttpMethod.POST)).andExpect(status().isOk());
        assertEquals(5,value("SELECT COUNT(*) FROM listing_transfer_attachment"));
        assertEquals(0,value("SELECT COUNT(*) FROM listing_transfer_submission"));
        assertEquals(0,completionCount());assertEquals(1,count("primary_hold"));
    }

    @Test
    void independentTerminationBeforeMaterialKeepsExactHistoryAndNoVoid() throws Exception {
        var terms=installOldReportTables();installSalesEvents(terms);
        var registration=submitForCompany("sales23-termination");
        var approval=confirmSigning(registration,"sales23-termination-approve");
        var reviewer=Map.of("COMPANY",101L);transferScope.setQueueCompanyIds(java.util.Set.of(101L));transferScope.setTerminationEnabled(true);
        var detail=decisionPath(registration,"transfer-review/current");
        var current=accepted(signing.perform(signedAs(new byte[0],TERMINATE,reviewer,detail,false,"774",HttpMethod.GET)).andExpect(status().isOk()).andReturn());
        assertEquals("NOT_SUBMITTED",current.path("status").asText());assertTrue(current.path("canTerminate").asBoolean());
        var receipt=accepted(signing.perform(companyTermination(registration,approval,"sales23-terminate",reviewer,"774",TERMINATE)).andExpect(status().isOk()).andReturn());
        var history=accepted(signing.perform(signedAs(new byte[0],TRANSFER_REVIEW,reviewer,decisionPath(registration,"transfer-review/history"),false,"775",HttpMethod.GET)).andExpect(status().isOk()).andReturn());
        assertEquals(receipt.path("terminationId"),history.at("/termination/terminationId"));assertEquals("CANCELLED",history.path("registrationStatus").asText());
        assertEquals(0,history.path("materials").size());assertTrue(history.path("completion").isNull());assertEquals(0,count("primary_hold"));
        assertEquals(1,history.path("authorizationHistory").size());assertEquals("TERMINATE",history.at("/authorizationHistory/0/action").asText());
        var facts=reportFacts(terms,"2026-12",Scope.COMPANY,800,101,null,null,null,List.of());
        assertEquals(1,facts.facts().size());assertEquals("TERMINATED",facts.facts().get(0).endKind());
        assertEquals(receipt.path("terminationId").asText(),facts.facts().get(0).endRef());
        assertNull(facts.facts().get(0).completionRef());assertTrue(facts.facts().get(0).completionFactKnown());
        assertTrue(salesEvents().stream().anyMatch(e->e.kind()==com.bkanent.common.sales.SalesBusinessEvent.Kind.TERMINATED));
    }

    @Test
    void newOwnedSigningDraftFreezesItsOwnBusinessDayAndStoresThenOldKeyNeverReattributes() throws Exception {
        installDraftStoreTable();
        var clocks = java.time.Clock.systemUTC();
        var issued = new java.util.concurrent.atomic.AtomicInteger();
        var stale = new java.util.concurrent.atomic.AtomicReference<ListingSigningDraftDayStoreReceipt>();
        var keys = java.security.KeyPairGenerator.getInstance("Ed25519");
        var listingKey = keys.generateKeyPair();
        var receiptKey = keys.generateKeyPair();
        var provider = signedDraftProvider(issued, stale, receiptKey);
        attachDraftStore(clocks, provider, listingKey, receiptKey);
        var first = accepted(signing.perform(storeDraft("draft-store-one", 9L, 5L, "123")).andReturn());
        String draft = first.path("draftId").asText();
        var fact = jdbc.queryForMap("""
                SELECT company_id, actor_user_id, broker_id, listing_version, business_date,
                       attributed_store_business_id,current_store_business_id,operation_digest
                FROM listing_signing_draft_day_store_origin WHERE draft_id=?
                """, draft);
        assertEquals(100L, fact.get("company_id"));
        assertEquals(123L, fact.get("actor_user_id"));
        assertEquals(41L, fact.get("broker_id"));
        assertEquals(5L, fact.get("listing_version"));
        assertEquals(1881L, fact.get("attributed_store_business_id"));
        assertEquals(1882L, fact.get("current_store_business_id"));
        assertEquals(ListingRegistrationDayStoreReceipt.businessDate(Instant.now()).toString(), fact.get("business_date").toString());
        assertTrue(((String) fact.get("operation_digest")).matches("[a-f0-9]{64}"));

        attachDraftStore(java.time.Clock.offset(clocks, java.time.Duration.ofDays(1)), provider, listingKey, receiptKey);
        assertEquals(first, accepted(signing.perform(storeDraft("draft-store-one", 9L, 5L, "123")).andReturn()));
        assertEquals(1, issued.get(), "旧键不重新查归属");
        signing.perform(storeDraft("draft-store-one", 8L, 5L, "123")).andExpect(status().isConflict());
        signing.perform(storeDraft("draft-store-foreign", 9L, 5L, "321")).andExpect(status().isForbidden());
        assertEquals(1, count("draft"));
        assertEquals(0, count("registration"));
        assertEquals(0, count("primary_hold"));
        com.bkanent.listing.source.SigningDraftInventoryAssertions.check(jdbc, draft);
        signing.perform(signedSubmission(draft, declaration("draft-store-submit", "320.25"))).andExpect(status().isOk());
        com.bkanent.listing.source.SigningDraftInventoryAssertions.checkSubmitted(jdbc);
    }

    @Test
    void singleSubmissionFreezesItsOwnDayAndRollsBackRegistrationAndHoldIfProvenanceFails() throws Exception {
        installSingleSubmissionStore();
        org.mockito.Mockito.doAnswer(call->{
            long buyer=call.getArgument(3),seller=call.getArgument(4);
            var seeded=identityReceipt(buyer,seller);
            return new ListingSigningIdentityReceipt(seeded.contractVersion(),seeded.requestId(),seeded.requestHash(),seeded.expiresAtEpochSecond(),
                    new ListingSigningIdentityReceipt.Party(buyer,seeded.buyer().attestationId(),0),
                    new ListingSigningIdentityReceipt.Party(seller,seeded.seller().attestationId(),0));
        }).when(signingIdentities).verify(anyString(),anyLong(),anyLong(),anyLong(),anyLong());
        String draft = draft("submitted-draft", 9);
        var ids = Map.of("BROKER", 41L, "COMPANY", 101L, "STORE", 1882L);
        var path = DRAFT + "/" + draft + "/submit";
        var listingKeys = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var receiptKeys = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        registrationForDraftStore.setSingleSigningSubmissionDayStore(new com.bkanent.listing.service.ListingSingleSigningSubmissionDayStoreProvenance(jdbc,
                (target, original, digest, ingress, proof) -> {
                    assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                    assertEquals(draft, target.draft().toString());
                    assertEquals(5, target.version());
                    attempts.incrementAndGet();
                    var now = Instant.now();
                    return com.bkanent.common.authz.ListingSingleSigningSubmissionDayStoreReceipt.issue(target, ingress, original,
                            proof, 123, 101, 41, ListingRegistrationDayStoreReceipt.businessDate(now),
                            new ListingRegistrationDayStoreReceipt.Store(71, 881, 1881, 9),
                            new ListingRegistrationDayStoreReceipt.Store(72, 882, 1882, 4),
                            now, now.plusSeconds(5).getEpochSecond(), "receipt", receiptKeys.getPrivate());
                }, "listing", listingKeys.getPrivate(), Map.of("receipt", receiptKeys.getPublic()), java.time.Clock.systemUTC()));
        byte[] body = declaration("single-day-submit", "320.25").getBytes(StandardCharsets.UTF_8);
        signing.perform(signedAs(body, OPS, ids, path, false, "321", HttpMethod.POST)).andExpect(status().isForbidden());
        jdbc.update("UPDATE listing_info SET version=6 WHERE id=11");
        signing.perform(signedAs(body, OPS, ids, path, false, "123", HttpMethod.POST)).andExpect(status().isConflict());
        assertEquals(0, attempts.get());
        jdbc.update("UPDATE listing_info SET version=5 WHERE id=11");
        jdbc.execute("ALTER TABLE listing_signing_single_submission_day_store_origin ADD CONSTRAINT deny_single_day CHECK (company_id<>101)");
        assertThrows(Exception.class, () -> signing.perform(signedAs(body, OPS, ids, path, false, "123", HttpMethod.POST)));
        assertEquals(0, count("registration"));
        assertEquals(0, count("primary_hold"));
        jdbc.execute("ALTER TABLE listing_signing_single_submission_day_store_origin DROP CONSTRAINT deny_single_day");
        var registered = accepted(signing.perform(signedAs(body, OPS, ids, path, false, "123", HttpMethod.POST))
                .andExpect(status().isOk()).andReturn());
        assertEquals(registered, accepted(signing.perform(signedAs(body, OPS, ids, path, false, "123", HttpMethod.POST))
                .andExpect(status().isOk()).andReturn()));
        byte[] changed = declaration("single-day-submit", "322.25").getBytes(StandardCharsets.UTF_8);
        signing.perform(signedAs(changed, OPS, ids, path, false, "123", HttpMethod.POST)).andExpect(status().isConflict());
        assertEquals(2, attempts.get());
        var snapshot = jdbc.queryForMap("""
                SELECT o.attributed_store_business_id,o.current_store_business_id,o.party_proof_digest
                FROM listing_signing_single_submission_day_store_origin o
                JOIN listing_signing_registration r ON r.signing_id=o.signing_id AND r.initial_hold_id=o.hold_id
                    AND r.draft_id=o.draft_id AND LOWER(RAWTOHEX(r.request_hash))=o.declaration_digest
                JOIN listing_signing_primary_hold h ON h.signing_id=r.signing_id AND h.hold_id=o.hold_id AND h.listing_id=o.listing_id
                WHERE o.signing_id=? AND o.actor_user_id=123 AND o.broker_id=41 AND r.status='PENDING_REVIEW'
                """, registered.path("signingId").asText());
        assertEquals(1881L, snapshot.get("attributed_store_business_id"));
        assertEquals(1882L, snapshot.get("current_store_business_id"));
        assertTrue(((String) snapshot.get("party_proof_digest")).matches("[a-f0-9]{64}"));
        assertEquals(1, count("registration"));
        assertEquals(1, count("primary_hold"));
        assertEquals(0, count("approval"));
        assertEquals(0, completionCount());
        assertEquals(1,value("SELECT COUNT(*) FROM listing_signing_registration WHERE buyer_identity_revision=0 AND seller_identity_revision=0"));
        com.bkanent.listing.service.ListingHrInventoryFixture.assertRealPendingFollowUp(jdbc,signingVersionFixture,signing,registered.path("signingId").asText(),
                (actor,broker,shop,ops,where)->signedAs(new byte[0],ops,Map.of("BROKER",broker,"COMPANY",101L,"ORG_STORE",shop,"STORE",1882L),where,false,Long.toString(actor),HttpMethod.GET),
                ()->returnRequest(registered,"hr-native-pending-independent-return",1,"材料复核", "776",RETURN));

    }

    @Test
    void commissionTermsUseActualSameBrokerDayStoreAndFinalApprovedCorrectionOnly() throws Exception {
        installSingleSubmissionStore();
        new ResourceDatabasePopulator(new FileSystemResource(Path.of("../sql/migrations/20261228_listing_commission_terms.sql"))).execute(jdbc.getDataSource());
        var timing=new CommissionDayTicketTiming();
        var terms=new com.bkanent.listing.service.ListingCommissionTerms(timing.commissionJdbc(jdbc));
        installSalesEvents(terms);
        org.springframework.test.util.ReflectionTestUtils.setField(terms,"freezeEnabled",true);
        org.springframework.test.util.ReflectionTestUtils.setField(registrationForDraftStore,"commissionTerms",terms);
        var ids=Map.of("BROKER",41L,"COMPANY",101L,"STORE",1882L);
        String draft=draft("commission-single-terms-draft",9);
        var path=DRAFT+"/"+draft+"/submit";
        byte[] body=declaration("commission-single-terms","320.25",Instant.parse("2026-10-31T15:59:00Z")).getBytes(StandardCharsets.UTF_8);
        signing.perform(signedAs(body,OPS,ids,path,false,"123",HttpMethod.POST)).andExpect(status().isServiceUnavailable());
        assertEquals(0,count("registration"));
        assertEquals(0,count("primary_hold"));
        var keys=java.security.KeyPairGenerator.getInstance("Ed25519");
        var svc=keys.generateKeyPair();var auth=keys.generateKeyPair();
        registrationForDraftStore.setSingleSigningSubmissionDayStore(new com.bkanent.listing.service.ListingSingleSigningSubmissionDayStoreProvenance(jdbc,
            (t,b,d,c,pf)->{
                var now=Instant.now();
                return com.bkanent.common.authz.ListingSingleSigningSubmissionDayStoreReceipt.issue(t,c,b,pf,123,101,41,
                        ListingRegistrationDayStoreReceipt.businessDate(now),
                        new ListingRegistrationDayStoreReceipt.Store(71,881,1881,9),
                        new ListingRegistrationDayStoreReceipt.Store(72,882,1882,4),
                        now,now.plusSeconds(5).getEpochSecond(),"receipt",auth.getPrivate());
            },"listing",svc.getPrivate(),Map.of("receipt",auth.getPublic()),timing.clock));
        jdbc.execute("ALTER TABLE listing_commission_terms ADD CONSTRAINT deny_fee CHECK(company_id<>101)");
        assertThrows(Exception.class,()->signing.perform(signedAs(body,OPS,ids,path,false,"123",HttpMethod.POST)));
        assertEquals(0,count("registration"));assertEquals(0,count("primary_hold"));
        jdbc.execute("ALTER TABLE listing_commission_terms DROP CONSTRAINT deny_fee");
        timing.expireAfterNextWrite();
        signing.perform(signedAs(body,OPS,ids,path,false,"123",HttpMethod.POST)).andExpect(status().isUnauthorized());
        assertTrue(timing.advanced());
        assertEquals(0,count("registration"));assertEquals(0,count("primary_hold"));
        assertEquals(0,value("SELECT COUNT(*) FROM listing_commission_terms"));
        assertEquals(0,value("SELECT COUNT(*) FROM listing_signing_single_submission_day_store_origin"));
        assertEquals(0,value("SELECT COUNT(*) FROM listing_sales_event_outbox"));
        timing.reset();
        var original=accepted(signing.perform(signedAs(body,OPS,ids,path,false,"123",HttpMethod.POST)).andExpect(status().isOk()).andReturn());
        assertEquals(original,accepted(signing.perform(signedAs(body,OPS,ids,path,false,"123",HttpMethod.POST)).andExpect(status().isOk()).andReturn()));
        assertEquals(1,value("SELECT COUNT(*) FROM listing_commission_terms"));
        var first=jdbc.queryForMap("SELECT buyer_actor,seller_actor,buyer_store_business,seller_store_business,buyer_rate_bps,seller_rate_bps,terms_hash FROM listing_commission_terms");
        assertEquals(123L,first.get("buyer_actor"));assertEquals(123L,first.get("seller_actor"));
        assertEquals(1881L,first.get("buyer_store_business"));assertEquals(1881L,first.get("seller_store_business"));
        assertEquals(150,first.get("buyer_rate_bps"));assertEquals(150,first.get("seller_rate_bps"));
        // 退回本身不改冻结源；实际重提的新金额版本追加，保留原费率和店。
        signing.perform(returnRequest(original,"commission-terms-return",1,"核对合同金额","776",RETURN)).andExpect(status().isOk());
        byte[] correctedDeclaration=json.writeValueAsBytes(Map.of("holdId",original.path("holdId").asText(),"reason","updated declaration",
                "expectedRegistrationRevision",2,"declaration",json.readTree(declaration("commission-terms-correction","375.01",Instant.parse("2026-11-16T09:00:00Z")))));
        // 有独立重提日票时，金额实际追加后跨短票截止应整笔回滚，普通无该票补正仍合法。
        var correctionDDL=java.nio.file.Files.readString(java.nio.file.Path.of("../sql/migrations/20261215_listing_signing_single_resubmission_day_store_origin.sql"));
        jdbc.execute(correctionDDL.replace(" CHARACTER SET ascii COLLATE ascii_bin","").replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4",""));
        registrationForDraftStore.setSingleSigningResubmissionDayStore(new com.bkanent.listing.service.ListingSingleSigningResubmissionDayStoreProvenance(jdbc,
                (target,b,d,c,pf)->{
                    var now=Instant.now();
                    return com.bkanent.common.authz.ListingSingleSigningResubmissionDayStoreReceipt.issue(target,c,b,pf,123,101,41,
                            ListingRegistrationDayStoreReceipt.businessDate(now),
                            new ListingRegistrationDayStoreReceipt.Store(71,881,1881,9),
                            new ListingRegistrationDayStoreReceipt.Store(72,882,1882,4),now,now.plusSeconds(5).getEpochSecond(),
                            "receipt",auth.getPrivate());
                },"listing",svc.getPrivate(),Map.of("receipt",auth.getPublic()),timing.clock));
        timing.expireAfterNextWrite();
        signing.perform(signedAs(correctedDeclaration,OPS,ids,decisionPath(original,"resubmit"),false,"123",HttpMethod.POST)).andExpect(status().isUnauthorized());
        assertTrue(timing.advanced());assertEquals(1,value("SELECT COUNT(*) FROM listing_commission_terms"));
        assertEquals(0,value("SELECT COUNT(*) FROM listing_signing_single_resubmission_day_store_origin"));
        assertEquals(2,value("SELECT registration_revision FROM listing_signing_registration"));
        assertEquals(1,count("revision"));assertEquals(1,count("primary_hold"));
        timing.reset();
        registrationForDraftStore.setSingleSigningResubmissionDayStore(null);
        signing.perform(signedAs(correctedDeclaration,OPS,ids,decisionPath(original,"resubmit"),false,"123",HttpMethod.POST)).andExpect(status().isOk());
        assertEquals(2,value("SELECT COUNT(*) FROM listing_commission_terms"));
        assertEquals(first.get("terms_hash"),jdbc.queryForObject("SELECT terms_hash FROM listing_commission_terms WHERE terms_version=1",String.class));
        var approval=confirmSigning(original,"commission-terms-approve");
        String signingId=original.path("signingId").asText(),hold=original.path("holdId").asText();
        String approvalId=approval.path("approvalId").asText();
        var frozen=terms.forCompletion(11,signingId,approvalId,hold,4).orElseThrow();
        assertEquals(2,frozen.termsVersion());assertEquals(3,frozen.factsRevision());
        assertEquals(new java.math.BigDecimal("375.01"),frozen.baseAmountYuan());
        assertEquals(150,frozen.buyerRateBps());assertEquals(150,frozen.sellerRateBps());
        assertEquals(1881,frozen.buyerStoreBusiness());assertEquals(1881,frozen.sellerStoreBusiness());
        assertTrue(terms.forCompletion(11,signingId,approvalId,hold,1).isEmpty());
        assertTrue(terms.forCompletion(11,signingId,UUID.randomUUID().toString(),hold,4).isEmpty());
        org.springframework.test.util.ReflectionTestUtils.setField(terms,"freezeEnabled",false);
        assertEquals(frozen,terms.forCompletion(11,signingId,approvalId,hold,4).orElseThrow());
        // 真过户办理与审核入口；本案没有交接，当前经办替身仅提供原本已核的同侧身份。
        new ResourceDatabasePopulator(new FileSystemResource(Path.of("../sql/migrations/20261228_listing_commission_ledger.sql")),
                new FileSystemResource(Path.of("../sql/migrations/20261229_listing_commission_refunds.sql")),
                new FileSystemResource(Path.of("../sql/migrations/20261225_hr_local_partial_prepare.sql")),
                new FileSystemResource(Path.of("../sql/migrations/20261228_listing_hr_commission_handler.sql"))).execute(jdbc.getDataSource());
        var sameHandler=(com.bkanent.listing.service.ListingCommissionAuthority)t->
                new com.bkanent.listing.service.ListingCommissionAuthority.Handler(t.originalActor(),t.originalBroker());
        var factory=new org.springframework.beans.factory.support.StaticListableBeanFactory(Map.of("testOriginalHandler",sameHandler));
        var commission=new com.bkanent.listing.service.ListingCommissionService(jdbc,tx.getTransactionManager(),terms,
                factory.getBeanProvider(com.bkanent.listing.service.ListingCommissionAuthority.class),
                factory.getBeanProvider(com.bkanent.listing.service.ListingCommissionManagerAuthority.class));
        org.springframework.test.util.ReflectionTestUtils.setField(transferCompletionFixture,"commission",commission);
        org.springframework.test.util.ReflectionTestUtils.setField(commission,"salesEvents",salesEventFixture);
        var completed=completeTradeRehearsal(original,approval,"2026-11-30T09:00:00Z");
        assertEquals(1,value("SELECT COUNT(*) FROM listing_commission_generation"));
        assertEquals(2,value("SELECT COUNT(*) FROM listing_commission_side"));
        var props=new ListingAuthorizationProperties();
        props.setEnabled(true);props.setAuthorityPublicKeys(Map.of(KEY_ID,ServiceIdentityCrypto.encodePublicKey(authority.getPublic())));
        var fees=MockMvcBuilders.standaloneSetup(new com.bkanent.listing.controller.ListingCommissionController(commission))
                .setControllerAdvice(new AuthzRestExceptionHandler()).addFilters(new ListingAuthorizationIngressFilter(props)).build();
        var feeOps=List.of("listing.commission.read.own","listing.commission.confirm.own","listing.commission.issue.own");
        var items=accepted(fees.perform(signedAs(new byte[0],feeOps,ids,"/listings/commissions/mine/v1",false,"123",HttpMethod.GET)).andExpect(status().isOk()).andReturn()).path("items");
        assertEquals(2,items.size());
        String monthly="/listings/commissions/mine/months/2026-11/v1";
        var initialMonth=accepted(fees.perform(signedAs(new byte[0],feeOps,ids,monthly,false,"123",HttpMethod.GET)).andExpect(status().isOk()).andReturn());
        assertEquals("0.00",initialMonth.path("confirmedAmountYuan").asText());
        int side=0;
        for(var item:items){
            side++;
            assertEquals("5.63",item.path("amountYuan").asText());
            assertEquals("375.01",item.path("baseDealAmountYuan").asText());
            assertEquals(completed.path("completionId").asText(),item.path("completionRef").asText());
            String cid=item.path("commissionId").asText();
            String confirmPath="/listings/commissions/"+cid+"/confirm/v1";
            byte[] decision=json.writeValueAsBytes(Map.of("requestId","commission-real-confirm-"+side,
                    "expectedVersion",item.path("version").asLong(),"commissionDataHash",item.path("commissionDataHash").asText(),"confirmDecision",true));
            fees.perform(signedAs(decision,feeOps,ids,confirmPath,false,"324",HttpMethod.POST)).andExpect(status().isForbidden());
            var confirmed=accepted(fees.perform(signedAs(decision,feeOps,ids,confirmPath,false,"123",HttpMethod.POST)).andExpect(status().isOk()).andReturn());
            assertEquals(confirmed,accepted(fees.perform(signedAs(decision,feeOps,ids,confirmPath,false,"123",HttpMethod.POST)).andExpect(status().isOk()).andReturn()));
            assertTrue(jdbc.queryForObject("SELECT decided_ms FROM listing_commission_action WHERE decision_id=?",Long.class,
                    confirmed.path("decisionId").asText())>=Instant.parse("2026-12-01T00:00:00Z").toEpochMilli());
            var month=accepted(fees.perform(signedAs(new byte[0],feeOps,ids,monthly,false,"123",HttpMethod.GET)).andExpect(status().isOk()).andReturn());
            assertEquals(side,month.path("confirmedSideCount").asInt());
            assertEquals(side==1?"5.63":"11.26",month.path("confirmedAmountYuan").asText());
        }
        assertEquals(2,value("SELECT COUNT(*) FROM listing_commission_action"));
        var otherMonth=accepted(fees.perform(signedAs(new byte[0],feeOps,ids,"/listings/commissions/mine/months/2026-12/v1",false,"123",HttpMethod.GET)).andExpect(status().isOk()).andReturn());
        assertEquals("0.00",otherMonth.path("confirmedAmountYuan").asText());
        var report=reportFacts(terms,"2026-11",Scope.PERSONAL,123,101,41L,882L,1882L,List.of());
        assertEquals(1,report.facts().size());assertTrue(report.unknownReasons().isEmpty());
        var fact=report.facts().get(0);assertEquals(signingId,fact.dealId());assertEquals("375.01",fact.contractAmountYuan());
        assertEquals(Instant.parse("2026-11-16T09:00:00Z").toEpochMilli(),fact.signedAtMs());
        assertEquals(Instant.parse("2026-11-30T09:00:00Z").toEpochMilli(),fact.completedAtMs());
        assertEquals(2,fact.sides().size());
        for(var f:fact.sides()){assertEquals(123L,f.originalActor());assertEquals(1881L,f.storeBusinessId());assertEquals("5.63",f.confirmedAmountYuan());assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM listing_commission_action WHERE decision_id=? AND commission_id=?",Integer.class,f.confirmationRef(),f.commissionId()));}
        assertTrue(reportFacts(terms,"2026-12",Scope.PERSONAL,123,101,41L,882L,1882L,List.of()).facts().isEmpty());
        assertTrue(reportFacts(terms,"2026-11",Scope.STORE,700,101,null,882L,1882L,List.of()).facts().isEmpty());
        assertEquals(1,reportFacts(terms,"2026-11",Scope.STORE,700,101,null,881L,1881L,List.of()).facts().size());
        assertTrue(reportFacts(terms,"2026-11",Scope.COMPANY,700,102,null,null,null,List.of()).facts().isEmpty());
        // 发起作废不移除原成交；独立确认后原签约/完成标记作废，但已确认佣金保持。
        String root=decisionPath(original,"transfer-review")+"/completion/"+completed.path("completionId").asText()+"/void";
        var reviewer=Map.of("COMPANY",101L);var initiate=List.of("listing.transfer.void.initiate");var review=List.of("listing.transfer.void.confirm");
        var ready=accepted(signing.perform(signedAs(new byte[0],initiate,reviewer,root,false,"777",HttpMethod.GET)).andExpect(status().isOk()).andReturn());
        var proposed=accepted(signing.perform(signedAs(json.writeValueAsBytes(Map.of("requestId","report-void","completionDigest",
                ready.path("completionDigest").asText(),"reason","合成作废")),initiate,reviewer,root,false,"777",HttpMethod.POST)).andExpect(status().isOk()).andReturn());
        var originalReport=reportFacts(terms,"2026-11",Scope.COMPANY,700,101,null,null,null,List.of());
        var beforeVoid=originalReport.facts().get(0);
        assertEquals("NONE",beforeVoid.endKind());
        signing.perform(signedAs(json.writeValueAsBytes(Map.of("requestId","report-void-confirm","completionDigest",ready.path("completionDigest").asText(),
                "proposalDigest",proposed.path("proposalDigest").asText())),review,reviewer,root+"/"+proposed.path("proposalId").asText()+"/confirm",false,"776",HttpMethod.POST))
                .andExpect(status().isOk());
        var afterVoid=reportFacts(terms,"2026-11",Scope.COMPANY,700,101,null,null,null,List.of());
        assertEquals(1,afterVoid.facts().size());var ended=afterVoid.facts().get(0);assertEquals("VOIDED",ended.endKind());assertTrue(ended.completionVoided());
        assertEquals(beforeVoid.completedAtMs(),ended.completedAtMs());assertEquals(beforeVoid.signedAtMs(),ended.signedAtMs());
        assertEquals(beforeVoid.sides(),ended.sides());assertTrue(afterVoid.unknownReasons().isEmpty());
        assertEquals(originalReport.projectionRef(),afterVoid.projectionRef());assertNotEquals(originalReport.sourceWatermark(),afterVoid.sourceWatermark());
        var events=salesEvents();
        assertEquals(6,events.size());
        var kinds=events.stream().collect(java.util.stream.Collectors.groupingBy(com.bkanent.common.sales.SalesBusinessEvent.Event::kind));
        assertEquals(List.of("2026-10"),kinds.get(com.bkanent.common.sales.SalesBusinessEvent.Kind.SIGNED).get(0).months());
        assertEquals(List.of("2026-10","2026-11"),kinds.get(com.bkanent.common.sales.SalesBusinessEvent.Kind.SIGNING_CORRECTED).get(0).months());
        assertEquals(2,kinds.get(com.bkanent.common.sales.SalesBusinessEvent.Kind.COMMISSION_CONFIRMED).size());
        for(var event:events)assertTrue(event.routingKeys().contains(com.bkanent.common.sales.SalesBusinessEvent.storeRoute(101,881,1881)));
        testSalesEventDelivery(events.size());
        assertOriginalCompanyRecovery(signingId,events.size(),"SINGLE");
        System.out.println("SALES32_EVENT_ACTUAL_SINGLE_CORRECTION_VOID_COMMISSION_OUTBOX_ACK_RETRY_OK");
        System.out.println("SIGNED_SINGLE_COMMISSION_TERMS_FREEZE_CORRECTION_APPROVED_TRANSFER_AND_TWO_CONFIRMATIONS_OK");
    }

    @Test
    void actualDualCompletionGeneratesExactBothSidesAndEachBrokerConfirmsOnlyOwnSide() throws Exception {
        installSingleSubmissionStore();
        new ResourceDatabasePopulator(new FileSystemResource(Path.of("../sql/migrations/20261228_listing_commission_terms.sql")),
                new FileSystemResource(Path.of("../sql/migrations/20261228_listing_commission_ledger.sql")),
                new FileSystemResource(Path.of("../sql/migrations/20261229_listing_commission_refunds.sql")),
                new FileSystemResource(Path.of("../sql/migrations/20261225_hr_local_partial_prepare.sql")),
                new FileSystemResource(Path.of("../sql/migrations/20261228_listing_hr_commission_handler.sql"))).execute(jdbc.getDataSource());
        var terms=new com.bkanent.listing.service.ListingCommissionTerms(jdbc);
        org.springframework.test.util.ReflectionTestUtils.setField(terms,"freezeEnabled",true);
        installSalesEvents(terms);
        var sameHandler=(com.bkanent.listing.service.ListingCommissionAuthority)t->
                new com.bkanent.listing.service.ListingCommissionAuthority.Handler(t.originalActor(),t.originalBroker());
        var factory=new org.springframework.beans.factory.support.StaticListableBeanFactory(Map.of("testOriginalHandler",sameHandler));
        var commission=new com.bkanent.listing.service.ListingCommissionService(jdbc,tx.getTransactionManager(),terms,
                factory.getBeanProvider(com.bkanent.listing.service.ListingCommissionAuthority.class),
                factory.getBeanProvider(com.bkanent.listing.service.ListingCommissionManagerAuthority.class));
        org.springframework.test.util.ReflectionTestUtils.setField(transferCompletionFixture,"commission",commission);
        org.springframework.test.util.ReflectionTestUtils.setField(commission,"salesEvents",salesEventFixture);
        var registration=new ListingSigningCollaborationHttpTest().registerDualForTradeRehearsal(this,terms,salesEventFixture);
        var approval=approveTradeRehearsal(registration);
        var completed=completeTradeRehearsal(registration,approval);
        assertEquals(1,value("SELECT COUNT(*) FROM listing_commission_generation"));assertEquals(2,value("SELECT COUNT(*) FROM listing_commission_side"));
        var props=new ListingAuthorizationProperties();props.setEnabled(true);
        props.setAuthorityPublicKeys(Map.of(KEY_ID,ServiceIdentityCrypto.encodePublicKey(authority.getPublic())));
        var fees=MockMvcBuilders.standaloneSetup(new com.bkanent.listing.controller.ListingCommissionController(commission))
                .setControllerAdvice(new AuthzRestExceptionHandler()).addFilters(new ListingAuthorizationIngressFilter(props)).build();
        var ops=List.of("listing.commission.read.own","listing.commission.confirm.own","listing.commission.issue.own");
        var buyerIds=Map.of("BROKER",42L,"COMPANY",101L);var sellerIds=Map.of("BROKER",41L,"COMPANY",101L);
        var buyer=accepted(fees.perform(signedAs(new byte[0],ops,buyerIds,"/listings/commissions/mine/v1",false,"456",HttpMethod.GET)).andExpect(status().isOk()).andReturn()).path("items");
        var seller=accepted(fees.perform(signedAs(new byte[0],ops,sellerIds,"/listings/commissions/mine/v1",false,"123",HttpMethod.GET)).andExpect(status().isOk()).andReturn()).path("items");
        assertEquals(1,buyer.size());assertEquals(1,seller.size());
        assertEquals("BUYER",buyer.get(0).path("feeSide").asText());assertEquals("SELLER",seller.get(0).path("feeSide").asText());
        assertEquals("1983",buyer.get(0).path("attributedStoreId").asText());assertEquals("1881",seller.get(0).path("attributedStoreId").asText());
        for(var item:List.of(buyer.get(0),seller.get(0))){
            assertEquals("4.66",item.path("amountYuan").asText());assertEquals(completed.path("completionId").asText(),item.path("completionRef").asText());
            boolean buying="BUYER".equals(item.path("feeSide").asText());
            String confirm="/listings/commissions/"+item.path("commissionId").asText()+"/confirm/v1";
            byte[] body=json.writeValueAsBytes(Map.of("requestId","dual-actual-"+item.path("feeSide").asText(),"expectedVersion",item.path("version").asLong(),"commissionDataHash",item.path("commissionDataHash").asText(),"confirmDecision",true));
            fees.perform(signedAs(body,ops,buying?sellerIds:buyerIds,confirm,false,buying?"123":"456",HttpMethod.POST)).andExpect(status().isForbidden());
            fees.perform(signedAs(body,ops,buying?buyerIds:sellerIds,confirm,false,buying?"456":"123",HttpMethod.POST)).andExpect(status().isOk());
            assertEquals(buying?1:2,value("SELECT COUNT(*) FROM listing_commission_side WHERE status='CONFIRMED'"));
        }
        assertEquals(2,value("SELECT COUNT(*) FROM listing_commission_action"));
        var report=reportFacts(terms,"2026-12",Scope.COMPANY,700,101,null,null,null,List.of());
        assertEquals(1,report.facts().size());assertEquals(2,report.facts().get(0).sides().size());
        assertTrue(report.unknownReasons().isEmpty());
        var ownerSide=reportFacts(terms,"2026-12",Scope.PERSONAL,123,101,999L,882L,1882L,List.of()).facts().get(0).sides();
        assertEquals(1,ownerSide.size());assertEquals("SELLER",ownerSide.get(0).feeSide());assertEquals(41L,ownerSide.get(0).originalBroker());
        var branch=reportFacts(terms,"2026-12",Scope.STORE,700,101,null,983L,1983L,List.of()).facts().get(0);
        assertEquals(1,branch.sides().size());assertEquals("BUYER",branch.sides().get(0).feeSide());
        var rank=reportFacts(terms,"2026-12",Scope.RANKING_STORE,700,101,null,983L,1983L,
                List.of(new SalesReportScopeReceipt.Member(456L,777L,"合成经纪人")));
        assertEquals(1,rank.facts().size());assertEquals(456L,rank.facts().get(0).sides().get(0).originalActor());
        var events=salesEvents();assertEquals(4,events.size());
        var signedEvent=events.stream().filter(e->e.kind()==com.bkanent.common.sales.SalesBusinessEvent.Kind.SIGNED).findFirst().orElseThrow();
        assertTrue(signedEvent.routingKeys().containsAll(List.of(com.bkanent.common.sales.SalesBusinessEvent.storeRoute(101,881,1881),
            com.bkanent.common.sales.SalesBusinessEvent.storeRoute(101,983,1983))));
        assertTrue(events.stream().filter(e->e.kind()==com.bkanent.common.sales.SalesBusinessEvent.Kind.COMMISSION_CONFIRMED).allMatch(e->e.routingKeys().size()==3));
        assertOriginalCompanyRecovery(registration.path("signingId").asText(),events.size(),"DUAL");
        System.out.println("ACTUAL_SIGNED_DUAL_TRADE_COMPLETION_AND_INDEPENDENT_BUYER_SELLER_CONFIRMATIONS_OK");
    }

    private void applyCompanyRecoveryMigration(){
        jdbc.execute("CREATE ALIAS IF NOT EXISTS SHA2 FOR 'com.bkanent.listing.rag.ListingRecoverySqlTestFunctions.sha2'");
        new ResourceDatabasePopulator(new FileSystemResource(Path.of("../sql/migrations/20261215_listing_signing_collab_registration_day_store_origin.sql")),new FileSystemResource(Path.of("../sql/migrations/20261228_listing_sales_company_recovery.sql"))).execute(jdbc.getDataSource());
    }
    private void assertOriginalCompanyRecovery(String signingId,int originalEvents,String kind){
        var recovery=new com.bkanent.listing.service.ListingSalesCompanyRecovery(jdbc,tx.getTransactionManager(),salesEventFixture);
        applyCompanyRecoveryMigration();
        assertEquals(0,value("SELECT COUNT(*) FROM listing_sales_company_recovery"));
        assertEquals(101L,jdbc.queryForObject("SELECT registered_company_id FROM listing_signing_registration WHERE signing_id=?",Long.class,signingId));
        var before=jdbc.queryForMap("SELECT signing_id,draft_id,initial_hold_id,declared_price_yuan,signed_at_ms,registration_revision FROM listing_signing_registration WHERE signing_id=?",signingId);
        jdbc.update("UPDATE listing_signing_registration SET registered_company_id=NULL WHERE signing_id=?",signingId);
        applyCompanyRecoveryMigration();
        // 模拟实际出站持久写约束失败：公司更新和迁移回执一同回滚，耐久待办退避。
        jdbc.execute("ALTER TABLE listing_sales_event_outbox ADD CONSTRAINT fixture_block_recovery CHECK(event_kind<>'SOURCE_RECOVERED')");
        recovery.recoverPending();
        assertNull(jdbc.queryForObject("SELECT registered_company_id FROM listing_signing_registration WHERE signing_id=?",Long.class,signingId));
        assertEquals(1,value("SELECT COUNT(*) FROM listing_sales_company_recovery WHERE state='PENDING' AND attempts=1 AND next_attempt_ms>0 AND reason_code='RECOVERY_RETRY_PENDING'"));
        jdbc.execute("ALTER TABLE listing_sales_event_outbox DROP CONSTRAINT fixture_block_recovery");
        jdbc.update("UPDATE listing_sales_company_recovery SET next_attempt_ms=0 WHERE signing_id=?",signingId);
        recovery.recoverPending();recovery.recoverPending();applyCompanyRecoveryMigration();
        assertEquals(101L,jdbc.queryForObject("SELECT registered_company_id FROM listing_signing_registration WHERE signing_id=?",Long.class,signingId));
        assertEquals(before,jdbc.queryForMap("SELECT signing_id,draft_id,initial_hold_id,declared_price_yuan,signed_at_ms,registration_revision FROM listing_signing_registration WHERE signing_id=?",signingId));
        assertEquals(1,value("SELECT COUNT(*) FROM listing_sales_company_recovery WHERE state='RECOVERED' AND original_company_id IS NULL AND recovered_company_id=101 AND source_digest IS NOT NULL"));
        assertEquals(kind,jdbc.queryForObject("SELECT source_kind FROM listing_sales_company_recovery",String.class));
        var events=salesEvents();assertEquals(originalEvents+1,events.size());var event=events.stream().filter(e->e.kind()==com.bkanent.common.sales.SalesBusinessEvent.Kind.SOURCE_RECOVERED).findFirst().orElseThrow();
        assertEquals(signingId,event.factRef());assertEquals(101,event.companyId());
        System.out.println("SALES32_EVENT_TRUSTED_ORIGINAL_COMPANY_RECOVERED_"+kind+"_EXACT_ONCE_OK");
    }
    @Test
    void mismatchingOriginalDayProofRemainsBlockedInRecovery() throws Exception {
        var terms=installOldReportTables();installSalesEvents(terms);
        var keys=java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var svc=java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        registrationForDraftStore.setSingleSigningSubmissionDayStore(new com.bkanent.listing.service.ListingSingleSigningSubmissionDayStoreProvenance(jdbc,
                (target,b,d,c,pf)->{var now=Instant.now();return com.bkanent.common.authz.ListingSingleSigningSubmissionDayStoreReceipt.issue(target,c,b,pf,123,101,41,
                    ListingRegistrationDayStoreReceipt.businessDate(now),new ListingRegistrationDayStoreReceipt.Store(71,881,1881,9),
                    new ListingRegistrationDayStoreReceipt.Store(72,882,1882,4),now,now.plusSeconds(5).getEpochSecond(),"receipt",keys.getPrivate());},
                "listing",svc.getPrivate(),Map.of("receipt",keys.getPublic()),java.time.Clock.systemUTC()));
        var id=draft("event-recovery-conflict-draft",9);
        var original=accepted(signing.perform(signedAs(declaration("event-recovery-conflict","320.25").getBytes(StandardCharsets.UTF_8),OPS,
                Map.of("BROKER",41L,"COMPANY",101L,"STORE",1882L),DRAFT+"/"+id+"/submit",false,"123",HttpMethod.POST)).andExpect(status().isOk()).andReturn());
        String ref=original.path("signingId").asText();assertEquals(1,value("SELECT COUNT(*) FROM listing_signing_single_submission_day_store_origin"));
        jdbc.update("UPDATE listing_signing_registration SET registered_company_id=NULL WHERE signing_id=?",ref);
        applyCompanyRecoveryMigration();
        // 候选登记后原证明摘要不再匹配原声明，不能恢复也不能广播另一个公司。
        jdbc.update("UPDATE listing_signing_single_submission_day_store_origin SET company_id=?,receipt_digest=? WHERE signing_id=?",102,"0".repeat(64),ref);
        new com.bkanent.listing.service.ListingSalesCompanyRecovery(jdbc,tx.getTransactionManager(),salesEventFixture).recoverPending();
        assertEquals(1,value("SELECT COUNT(*) FROM listing_sales_company_recovery WHERE state='BLOCKED_SOURCE' AND recovered_company_id IS NULL AND reason_code='ORIGINAL_PROOF_CHANGED'"));
        assertNull(jdbc.queryForObject("SELECT registered_company_id FROM listing_signing_registration WHERE signing_id=?",Long.class,ref));
        assertEquals(0,value("SELECT COUNT(*) FROM listing_sales_event_outbox WHERE event_kind='SOURCE_RECOVERED'"));
    }

    @Test
    void unboundHistoricalCompanyIsRecordedBlockedWithoutBroadcast() throws Exception {
        var terms=installOldReportTables();
        // 真实登记先形成历史事实；合成旧库缺公司且没有冻结日店原证，不拿当前用户归属补造。
        var original=submitForCompany("event-unknown-company");
        String signingId=original.path("signingId").asText();
        jdbc.update("UPDATE listing_signing_registration SET registered_company_id=NULL WHERE signing_id=?",signingId);
        installSalesEvents(terms);
        long recorded=jdbc.queryForObject("SELECT registered_ms FROM listing_signing_registration WHERE signing_id=?",Long.class,signingId);
        // 当前业务入口不会为缺源旧单补发，因此直接在真实业务库事务验证最低出队边界。
        tx.executeWithoutResult(st->salesEventFixture.append(com.bkanent.common.sales.SalesBusinessEvent.Kind.SIGNED,signingId,signingId,recorded));
        assertEquals(1,value("SELECT COUNT(*) FROM listing_sales_event_outbox WHERE state='BLOCKED_SOURCE' AND payload IS NULL AND error_code='COMPANY_SOURCE_UNKNOWN'"));
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        var transport=(com.bkanent.listing.service.ListingSalesEventDispatcher.Transport)(id,body)->{calls.incrementAndGet();return true;};
        var beans=new org.springframework.beans.factory.support.StaticListableBeanFactory(Map.of("transport",transport));
        new com.bkanent.listing.service.ListingSalesEventDispatcher(jdbc,json,beans.getBeanProvider(com.bkanent.listing.service.ListingSalesEventDispatcher.Transport.class),
                "listing-master-service-current","").dispatch();
        assertEquals(0,calls.get());
        assertNull(jdbc.queryForObject("SELECT registered_company_id FROM listing_signing_registration WHERE signing_id=?",Long.class,signingId));
        assertEquals(0,value("SELECT COUNT(*) FROM listing_commission_terms"));
        applyCompanyRecoveryMigration();
        assertEquals(0,value("SELECT COUNT(*) FROM listing_sales_company_recovery"));
        System.out.println("SALES32_EVENT_UNKNOWN_ORIGINAL_COMPANY_BLOCKED_NO_BROADCAST_OK");
    }

    private void installSalesEvents(com.bkanent.listing.service.ListingCommissionTerms terms){
        new ResourceDatabasePopulator(new FileSystemResource(Path.of("../sql/migrations/20261228_listing_sales_event_outbox.sql"))).execute(jdbc.getDataSource());
        salesEventFixture=new com.bkanent.listing.service.ListingSalesEventOutbox(jdbc,json,
            new ListingSalesFactsService(jdbc,tx.getTransactionManager(),terms));
        for(Object service:List.of(registrationForDraftStore,cancellationFixture,transferCompletionFixture,voidEffectFixture))
            org.springframework.test.util.ReflectionTestUtils.setField(service,"salesEvents",salesEventFixture);
    }
    private List<com.bkanent.common.sales.SalesBusinessEvent.Event> salesEvents(){
        return jdbc.query("SELECT payload FROM listing_sales_event_outbox WHERE payload IS NOT NULL",
            (r,n)->{try{return json.readValue(r.getString(1),com.bkanent.common.sales.SalesBusinessEvent.Event.class);}
                catch(Exception bad){throw new IllegalStateException(bad);}});
    }
    private void testSalesEventDelivery(int expected)throws Exception{
        var keys=java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var key=Files.createTempFile("listing-sales-event-test-",".pem");
        try{
            Files.writeString(key,"-----BEGIN PRIVATE KEY-----\n"+java.util.Base64.getEncoder().encodeToString(keys.getPrivate().getEncoded())+"\n-----END PRIVATE KEY-----\n");
            var attempts=new java.util.HashMap<String,Integer>();
            var payloadHashes=new java.util.HashMap<String,String>();
            var transport=(com.bkanent.listing.service.ListingSalesEventDispatcher.Transport)(id,payload)->{
                assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                var event=json.readValue(payload,com.bkanent.common.sales.SalesBusinessEvent.Event.class);
                com.bkanent.common.sales.SalesBusinessEvent.verify(event,Map.of("listing-master-service-current",keys.getPublic()));
                assertEquals(id,event.eventId());
                var hash=com.bkanent.common.sales.SalesBusinessEvent.payloadHash(event);
                var prior=payloadHashes.putIfAbsent(id,hash);if(prior!=null)assertEquals(prior,hash);
                return attempts.merge(id,1,Integer::sum)>1;
            };
            var beans=new org.springframework.beans.factory.support.StaticListableBeanFactory(Map.of("eventTransport",transport));
            var dispatcher=new com.bkanent.listing.service.ListingSalesEventDispatcher(jdbc,json,beans.getBeanProvider(com.bkanent.listing.service.ListingSalesEventDispatcher.Transport.class),
                "listing-master-service-current",key.toString());
            dispatcher.dispatch();assertEquals(expected,value("SELECT COUNT(*) FROM listing_sales_event_outbox WHERE state='RETRY_PENDING'"));
            jdbc.update("UPDATE listing_sales_event_outbox SET next_attempt_ms=0");
            dispatcher.dispatch();assertEquals(expected,value("SELECT COUNT(*) FROM listing_sales_event_outbox WHERE state='SENT'"));
            dispatcher.dispatch();assertEquals(expected,attempts.size());assertTrue(attempts.values().stream().allMatch(i2->i2==2));
        }finally{Files.deleteIfExists(key);}
    }

    private SalesReportFacts.Reply reportFacts(com.bkanent.listing.service.ListingCommissionTerms terms,String month,Scope scope,long actor,
            long company,Long broker,Long org,Long store,List<SalesReportScopeReceipt.Member> members) throws Exception {
        var target=new SalesReportScopeReceipt.Target(month,scope);
        var identities=new java.util.HashMap<String,Long>();identities.put("COMPANY",company);
        if(broker!=null)identities.put("BROKER",broker);
        if(org!=null){identities.put("ORG_STORE",org);identities.put("STORE",store);}
        var wire=signedFor("platform-operations-service",new byte[0],List.of(target.operation()),identities,
                "/platform-operations/analytics/sales-reports/v1/months/"+month,false,Long.toString(actor),HttpMethod.GET)
                .buildRequest(new org.springframework.mock.web.MockServletContext());
        var original=AuthzWireCodec.decodeBinding(wire.getHeader(AuthzTransportHeaders.REQUEST_BINDING_HEADER));
        var auth=AuthzWireCodec.decodeResponse(wire.getHeader(AuthzTransportHeaders.RESPONSE_HEADER));
        var pair=java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var listingPair=java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var now=Instant.now();
        String platformKey="platform-sales-report-current";
        var proof=AuthzSignature.sign(new CallerProof("platform-operations-service","auth-service",AuthzRpcOperation.CHECK_SALES_REPORT_SCOPE,
                UUID.randomUUID().toString(),SalesReportScopeReceipt.callerHash(target,auth,original),original.nonce(),
                now.getEpochSecond(),now.plusSeconds(4).getEpochSecond(),AuthzContract.ALGORITHM,platformKey,null),pair.getPrivate());
        var receipt=SalesReportScopeReceipt.issue(target,auth,original,proof,actor,company,broker,org,store,members,1,0,now,
                proof.expiresAtEpochSecond(),KEY_ID,authority.getPrivate());
        var sourceProof=AuthzSignature.sign(new CallerProof("platform-operations-service","listing-master-service",AuthzRpcOperation.READ_LISTING_SALES_FACTS,
                UUID.randomUUID().toString(),receipt.digest(),original.nonce(),now.getEpochSecond(),receipt.expiresAtEpochSecond(),
                AuthzContract.ALGORITHM,platformKey,null),pair.getPrivate());
        var props=new ListingAuthorizationProperties();props.setAuthorityPublicKeys(Map.of(KEY_ID,ServiceIdentityCrypto.encodePublicKey(authority.getPublic())));
        var keyFile=Files.createTempFile("sales-report-listing-test-", ".key");
        try{
            Files.writeString(keyFile,"-----BEGIN PRIVATE KEY-----\n"+java.util.Base64.getEncoder().encodeToString(listingPair.getPrivate().getEncoded())+"\n-----END PRIVATE KEY-----\n");
            var factService=new ListingSalesFactsService(jdbc,tx.getTransactionManager(),terms);
            var provider=new ListingSalesFactsRpcServiceImpl(factService,props,
                    ServiceIdentityCrypto.encodePublicKey(pair.getPublic()),"listing-test",keyFile.toString());
            new ResourceDatabasePopulator(new FileSystemResource(Path.of("../sql/migrations/20261228_listing_sales_report_projection.sql"))).execute(jdbc.getDataSource());
            ReflectionTestUtils.setField(provider,"projectionEnabled",true);
            var r=provider.read(receipt,sourceProof);
            if(scope==Scope.RANKING_STORE)assertNull(r.projectionRef());
            else{
                assertNotNull(r.projectionRef());
                assertEquals(r.projectionRef(),provider.read(receipt,sourceProof).projectionRef());
                var at=Instant.now();
                var machine=AuthzSignature.sign(new CallerProof("platform-operations-service","listing-master-service",AuthzRpcOperation.READ_LISTING_SALES_REPORT_PROJECTION,
                        UUID.randomUUID().toString(),SalesReportFacts.projectionRequestHash(r.projectionRef()),original.nonce(),at.getEpochSecond(),at.plusSeconds(4).getEpochSecond(),
                        AuthzContract.ALGORITHM,platformKey,null),pair.getPrivate());
                var refreshed=provider.refreshRegistered(r.projectionRef(),machine);
                SalesReportFacts.verifyRegistered(refreshed,r.projectionRef(),r.scopeKey(),month,machine,Map.of("listing-test",listingPair.getPublic()),Instant.now());
                assertEquals(r.sourceWatermark(),refreshed.sourceWatermark());
                assertThrows(com.bkanent.common.rag.RagException.class,()->provider.refreshRegistered(UUID.randomUUID().toString(),machine));
                assertThrows(com.bkanent.common.rag.RagException.class,()->provider.refreshRegistered(r.projectionRef(),sourceProof));
                String absent=UUID.randomUUID().toString();
                var missing=AuthzSignature.sign(new CallerProof("platform-operations-service","listing-master-service",AuthzRpcOperation.READ_LISTING_SALES_REPORT_PROJECTION,
                        UUID.randomUUID().toString(),SalesReportFacts.projectionRequestHash(absent),original.nonce(),at.getEpochSecond(),at.plusSeconds(4).getEpochSecond(),
                        AuthzContract.ALGORITHM,platformKey,null),pair.getPrivate());
                assertThrows(com.bkanent.common.rag.RagException.class,()->provider.refreshRegistered(absent,missing));
                ReflectionTestUtils.setField(provider,"projectionEnabled",false);
                assertThrows(com.bkanent.common.rag.RagException.class,()->provider.refreshRegistered(r.projectionRef(),machine));
                ReflectionTestUtils.setField(provider,"projectionEnabled",true);
            }
            SalesReportFacts.verify(r,receipt,Map.of("listing-test",listingPair.getPublic()),Instant.now());
            assertThrows(com.bkanent.common.rag.RagException.class,()->provider.read(receipt,proof));
            assertThrows(RuntimeException.class,()->SalesReportFacts.verify(r,receipt,Map.of("listing-test",pair.getPublic()),Instant.now()));
            return r;
        }finally{Files.deleteIfExists(keyFile);}
    }

    @Test
    void oldFormalRegistrationReplayDoesNotCreateSingleSubmissionDayEvidence() throws Exception {
        installSingleSubmissionStore();
        var old = submitForCompany("legacy-single-day");
        var listingKeys = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var receiptKeys = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        registrationForDraftStore.setSingleSigningSubmissionDayStore(new com.bkanent.listing.service.ListingSingleSigningSubmissionDayStoreProvenance(jdbc,
                (target, binding, digest, ingress, proof) -> { throw new AssertionError("旧回执不取票"); },
                "listing", listingKeys.getPrivate(), Map.of("receipt", receiptKeys.getPublic()), java.time.Clock.systemUTC()));
        var replay = signedAs(declaration("legacy-single-day", "320.25").getBytes(StandardCharsets.UTF_8),
                OPS, Map.of("BROKER", 41L, "STORE", 1882L, "COMPANY", 101L),
                DRAFT + "/" + old.path("draftId").asText() + "/submit", false, "123", HttpMethod.POST);
        assertEquals(old, accepted(signing.perform(replay).andExpect(status().isOk()).andReturn()));
        assertEquals(0, value("SELECT COUNT(*) FROM listing_signing_single_submission_day_store_origin"));
        assertEquals(1, count("registration"));
        assertEquals(1, count("primary_hold"));
        new ResourceDatabasePopulator(new FileSystemResource(Path.of("../sql/migrations/20261228_listing_commission_terms.sql")),
                new FileSystemResource(Path.of("../sql/migrations/20261228_listing_commission_ledger.sql")),
                new FileSystemResource(Path.of("../sql/migrations/20261229_listing_commission_refunds.sql"))).execute(jdbc.getDataSource());
        var terms=new com.bkanent.listing.service.ListingCommissionTerms(jdbc);
        var legacy=reportFacts(terms,"2026-12",Scope.PERSONAL,123,101,41L,882L,1882L,List.of());
        assertEquals(1,legacy.facts().size());assertTrue(legacy.facts().get(0).signingFactKnown());
        assertNull(legacy.facts().get(0).sides().get(0).feeSide());assertNull(legacy.facts().get(0).sides().get(0).storeBusinessId());
        assertTrue(legacy.unknownReasons().contains("STORE_ATTRIBUTION_SOURCE_UNKNOWN"));
        var byStore=reportFacts(terms,"2026-12",Scope.STORE,800,101,null,881L,1881L,List.of());
        assertTrue(byStore.facts().isEmpty());assertTrue(byStore.unknownReasons().contains("SIGNED_COUNT_SOURCE_UNKNOWN"));
        assertTrue(byStore.unknownReasons().contains("SIGNED_AMOUNT_SOURCE_UNKNOWN"));
        var noCompany=reportFacts(terms,"2026-12",Scope.COMPANY,800,101,null,null,null,List.of());
        assertEquals(1,noCompany.facts().size());assertEquals("320.25",noCompany.facts().get(0).contractAmountYuan());
        // 合成无公司历史只能使覆盖未知，不能把明细重新推给今天的公司。
        jdbc.update("UPDATE listing_signing_registration SET registered_company_id=NULL");
        var unresolved=reportFacts(terms,"2026-12",Scope.COMPANY,800,101,null,null,null,List.of());
        assertTrue(unresolved.facts().isEmpty());assertTrue(unresolved.unknownReasons().contains("SIGNED_COUNT_SOURCE_UNKNOWN"));
        assertFalse(unresolved.unknownReasons().contains("COMPLETED_COUNT_SOURCE_UNKNOWN"));
    }

    private void installSingleSubmissionStore() throws Exception {
        jdbc.update("UPDATE listing_info SET owner_user_id=123 WHERE id=11");
        String ddl = java.nio.file.Files.readString(java.nio.file.Path.of("../sql/migrations/20261215_listing_signing_single_submission_day_store_origin.sql"));
        jdbc.execute(ddl.replace(" CHARACTER SET ascii COLLATE ascii_bin", "").replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4", ""));
    }

    @Test
    void draftStoreProofCannotBeBorrowedAndLedgerFailureDoesNotLeaveAnUntrackedNewDraft() throws Exception {
        installDraftStoreTable();
        var issued = new java.util.concurrent.atomic.AtomicInteger();
        var stale = new java.util.concurrent.atomic.AtomicReference<ListingSigningDraftDayStoreReceipt>();
        var keys = java.security.KeyPairGenerator.getInstance("Ed25519");
        var listingKey = keys.generateKeyPair();
        var receiptKey = keys.generateKeyPair();
        var provider = signedDraftProvider(issued, stale, receiptKey);
        var clock = java.time.Clock.systemUTC();
        attachDraftStore(clock, provider, listingKey, receiptKey);
        signing.perform(storeDraft("draft-trusted", 9L, 5L, "123")).andExpect(status().isOk());
        attachDraftStore(clock, (target, original, digest, ingress, proof) -> stale.get(), listingKey, receiptKey);
        signing.perform(storeDraft("draft-other-body", 10L, 5L, "123")).andExpect(status().isForbidden());
        jdbc.update("UPDATE listing_info SET version=6 WHERE id=11");
        signing.perform(storeDraft("draft-other-version", 9L, 6L, "123")).andExpect(status().isForbidden());
        attachDraftStore(clock, provider, listingKey, receiptKey);
        jdbc.execute("ALTER TABLE listing_signing_draft_day_store_origin ADD CONSTRAINT fixture_deny_draft_store CHECK (listing_version<>6)");
        assertThrows(Exception.class, () -> signing.perform(storeDraft("draft-evidence-write-error", 9L, 6L, "123")));
        assertEquals(1, count("draft"));
        assertEquals(1, value("SELECT COUNT(*) FROM listing_signing_draft_day_store_origin"));
        assertEquals(0, count("registration"));
        assertEquals(0, count("primary_hold"));
        jdbc.update("UPDATE listing_info SET owner_user_id=NULL WHERE id=11");
        signing.perform(storeDraft("draft-legacy-broker", 9L, 6L, "123")).andExpect(status().isOk());
        assertEquals(2, count("draft"));
        assertEquals(1, value("SELECT COUNT(*) FROM listing_signing_draft_day_store_origin"));
    }

    private void installDraftStoreTable() throws Exception {
        jdbc.update("UPDATE listing_info SET owner_user_id=123 WHERE id=11");
        String ddl = Files.readString(Path.of("../sql/migrations/20261215_listing_signing_draft_day_store_origin.sql"));
        jdbc.execute(ddl.replace(" CHARACTER SET ascii COLLATE ascii_bin", "").replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4", ""));
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder storeDraft(
            String key, long buyer, long version, String actor) throws Exception {
        return signedAs(json.writeValueAsBytes(Map.of("buyerProfileId", buyer, "expectedVersion", version, "requestId", key)),
                OPS, Map.of("BROKER", 41L, "COMPANY", 100L, "STORE", 1882L), DRAFT, false, actor, HttpMethod.POST);
    }

    private void attachDraftStore(java.time.Clock clock, ListingSigningDraftDayStoreProvenance.Source provider,
            java.security.KeyPair listing, java.security.KeyPair receipt) {
        registrationForDraftStore.setSigningDraftDayStore(new ListingSigningDraftDayStoreProvenance(jdbc, provider,
                "listing", listing.getPrivate(), Map.of("receipt", receipt.getPublic()), clock));
    }

    private ListingSigningDraftDayStoreProvenance.Source signedDraftProvider(java.util.concurrent.atomic.AtomicInteger issued,
            java.util.concurrent.atomic.AtomicReference<ListingSigningDraftDayStoreReceipt> previous, java.security.KeyPair keys) {
        return (target, original, digest, ingress, proof) -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            var now = Instant.ofEpochSecond(proof.issuedAtEpochSecond());
            ListingSigningDraftDayStoreReceipt.requireOriginal(target, ingress, original, digest, now);
            var receipt = ListingSigningDraftDayStoreReceipt.issue(target, ingress, original, proof, 123, 100, 41,
                    ListingRegistrationDayStoreReceipt.businessDate(Instant.ofEpochSecond(original.issuedAtEpochSecond())),
                    new ListingRegistrationDayStoreReceipt.Store(71, 881, 1881, 9),
                    new ListingRegistrationDayStoreReceipt.Store(72, 882, 1882, 4), now, now.plusSeconds(4).getEpochSecond(),
                    "receipt", keys.getPrivate());
            issued.incrementAndGet();
            previous.compareAndSet(null, receipt);
            return receipt;
        };
    }

    @Test
    void draftReservesNothingAndExplicitSignedDeclarationReplaysWithoutAnotherHold() throws Exception {
        String draftId = draft("draft-one", 9);
        assertEquals(draftId, draft("draft-one", 9));
        assertEquals(0, count("registration"));
        assertEquals(0, count("primary_hold"));
        var first = signedSubmission(draftId, declaration("submit-one", "320.25"));
        var response = accepted(signing.perform(first).andExpect(status().isOk()).andReturn());
        assertEquals("PENDING_REVIEW", response.path("originalStatus").asText());
        assertFalse(response.toString().contains("synthetic evidence"));
        assertEquals(response, accepted(signing.perform(signedSubmission(draftId, declaration("submit-one", "320.25"))).andReturn()));
        signing.perform(signedSubmission(draftId, declaration("submit-one", "321.25"))).andExpect(status().isConflict());
        signing.perform(signedSubmission(draftId, declaration("submit-other", "320.25"))).andExpect(status().isConflict());
        verify(signingIdentities, times(1)).verify(eq("submit-one"), eq(11L), eq(5L), eq(9L), eq(901L));
        assertEquals(1, count("registration"));
        assertEquals(1, count("primary_hold"));
        assertEquals(2, value("SELECT seller_identity_revision FROM listing_signing_registration"));
        assertEquals("ON_SALE", jdbc.queryForObject("SELECT status FROM listing_info WHERE id=11", String.class));
        assertEquals(0, value("SELECT COUNT(*) FROM listing_status_record"));
    }

    @Test
    void competingBuyersOnlyOnePrimaryAndNoPartialDeclaration() throws Exception {
        String a = draft("draft-a", 9);
        String b = draft("draft-b", 10);
        var pool = Executors.newFixedThreadPool(2);
        var barrier = new CyclicBarrier(2);
        try {
            var first = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return signing.perform(signedSubmission(a, declaration("submit-a", "320.25"))).andReturn().getResponse().getStatus();
            });
            var second = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return signing.perform(signedSubmission(b, declaration("submit-b", "230.25"))).andReturn().getResponse().getStatus();
            });
            assertEquals(java.util.Set.of(200, 409),
                    java.util.Set.of(first.get(12, TimeUnit.SECONDS), second.get(12, TimeUnit.SECONDS)));
        } finally {
            pool.shutdownNow();
        }
        assertEquals(2, count("draft"));
        assertEquals(1, count("registration"));
        assertEquals(1, count("primary_hold"));
    }

    @Test
    void missingEvidencePermissionOrCurrentPartyProofMakesNoRegistration() throws Exception {
        String draft = draft("draft-fail", 9);
        String path = DRAFT + "/" + draft + "/submit";
        signing.perform(signedSubmission(draft, declaration("no-evidence", "320.25").replace(":true", ":false")))
                .andExpect(status().isBadRequest());
        signing.perform(request(path, declaration("no-write", "320.25"), OPS.subList(1, 3), "123"))
                .andExpect(status().isForbidden());
        signing.perform(request(path, declaration("other-owner", "320.25"), OPS, "888")).andExpect(status().isForbidden());
        doThrow(new AuthzException(AuthzErrorCode.PERMISSION_DENIED)).when(signingIdentities)
                .verify("proof-superseded", 11, 5, 9, 901);
        signing.perform(signedSubmission(draft, declaration("proof-superseded", "320.25"))).andExpect(status().isForbidden());
        jdbc.update("UPDATE listing_info SET owner_customer_id=902,version=6 WHERE id=11");
        signing.perform(signedSubmission(draft, declaration("old-binding", "320.25"))).andExpect(status().isConflict());
        assertEquals(0, count("registration"));
        assertEquals(0, count("primary_hold"));
    }

    @Test
    void concurrentSameRequestReturnsTheSameDeclaration() throws Exception {
        String id = draft("draft-identical", 9);
        var barrier = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.Callable<com.fasterxml.jackson.databind.JsonNode> submit = () -> {
                barrier.await(5, TimeUnit.SECONDS);
                return accepted(signing.perform(signedSubmission(id, declaration("identical", "32"))).andReturn());
            };
            var a = pool.submit(submit);
            var b = pool.submit(submit);
            assertEquals(a.get(12, TimeUnit.SECONDS), b.get(12, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, count("registration"));
        assertEquals(1, count("primary_hold"));
    }

    @Test
    void cancellationPersistsReasonAndReplaysWithoutReleasingTheNextBuyer() throws Exception {
        var original = submit("first", 9);
        var decision = cancellationRequest(11, original, "cancel-original", 1, "synthetic cancellation", true, "777", CANCEL);
        var receipt = accepted(signing.perform(decision).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store")).andReturn());
        assertEquals("CANCELLED", receipt.path("status").asText());
        assertEquals(2, receipt.path("registrationRevision").asLong());
        assertEquals(original.path("holdId").asText(), receipt.path("releasedHoldId").asText());
        assertFalse(receipt.toString().contains("synthetic cancellation"));
        assertEquals(0, count("primary_hold"));
        assertEquals(1, count("registration"));
        assertEquals(777, value("SELECT actor_user_id FROM listing_signing_cancellation"));
        assertEquals("synthetic cancellation", jdbc.queryForObject("SELECT reason FROM listing_signing_cancellation", String.class));
        assertEquals("CANCELLED", jdbc.queryForObject("SELECT status FROM listing_signing_registration", String.class));

        var next = submit("next", 10);
        assertEquals(receipt, accepted(signing.perform(cancellationRequest(11, original, "cancel-original",
                1, "synthetic cancellation", true, "777", CANCEL)).andExpect(status().isOk()).andReturn()));
        signing.perform(cancellationRequest(11, original, "cancel-original", 1, "changed reason", true, "777", CANCEL))
                .andExpect(status().isConflict());
        signing.perform(cancellationRequest(11, original, "different-key", 1, "synthetic cancellation", true, "777", CANCEL))
                .andExpect(status().isConflict());
        assertEquals(next.path("holdId").asText(), jdbc.queryForObject("SELECT hold_id FROM listing_signing_primary_hold", String.class));
        assertEquals(1, count("cancellation"));
        assertEquals("ON_SALE", jdbc.queryForObject("SELECT status FROM listing_info WHERE id=11", String.class));
        assertEquals(0, value("SELECT COUNT(*) FROM listing_status_record"));
    }

    @Test
    void permissionAndScopeAreIndependentAndRecheckedEvenForReplay() throws Exception {
        var registration = submit("permissions", 9);
        signing.perform(cancellationRequest(11, registration, "not-admin", 1, "reason", false, "777", CANCEL))
                .andExpect(status().isForbidden());
        signing.perform(cancellationRequest(11, registration, "not-exact", 1, "reason", true, "777", List.of("listing.application.review","listing.write.all")))
                .andExpect(status().isForbidden());
        signing.perform(cancellationRequest(11, registration, "not-scoped", 1, "reason", true, "999", CANCEL))
                .andExpect(status().isForbidden());
        jdbc.update("UPDATE listing_info SET owner_user_id=124 WHERE id=11");
        signing.perform(cancellationRequest(11, registration, "transferred", 1, "reason", true, "777", CANCEL))
                .andExpect(status().isForbidden());
        assertEquals(1, count("primary_hold"));
        assertEquals(0, count("cancellation"));
        jdbc.update("UPDATE listing_info SET owner_user_id=123 WHERE id=11");
        signing.perform(cancellationRequest(11, registration, "valid", 1, "reason", true, "777", CANCEL))
                .andExpect(status().isOk());
        cancelScope.setGrants(List.of());
        signing.perform(cancellationRequest(11, registration, "valid", 1, "reason", true, "777", CANCEL))
                .andExpect(status().isForbidden());
        assertEquals(1, count("cancellation"));
    }

    @Test
    void wrongTargetsAndNonPendingLeaveEveryRowAlone() throws Exception {
        var original = submit("bound", 9);
        var wrongHold = original.deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode) wrongHold).put("holdId", WRONG);
        signing.perform(cancellationRequest(11, wrongHold, "wrong-hold", 1, "reason", true, "777", CANCEL))
                .andExpect(status().isConflict());
        var draft = original.deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode) draft).put("signingId", original.path("draftId").asText());
        signing.perform(cancellationRequest(11, draft, "draft-is-not-signing", 1, "reason", true, "777", CANCEL))
                .andExpect(status().isConflict());
        signing.perform(cancellationRequest(11, original, "outdated", 2, "reason", true, "777", CANCEL))
                .andExpect(status().isConflict());
        insert(12);
        cancelScope.setGrants(List.of(new ListingSigningCancellationScopeProperties.ScopeGrant(777, 11, 123L, null),
                new ListingSigningCancellationScopeProperties.ScopeGrant(777, 12, 123L, null)));
        signing.perform(cancellationRequest(12, original, "wrong-listing", 1, "reason", true, "777", CANCEL))
                .andExpect(status().isConflict());
        jdbc.update("UPDATE listing_signing_registration SET status='COMPLETED'");
        signing.perform(cancellationRequest(11, original, "already-completed", 1, "reason", true, "777", CANCEL))
                .andExpect(status().isConflict());
        assertEquals(1, count("primary_hold"));
        assertEquals(0, count("cancellation"));
        assertEquals(1, value("SELECT registration_revision FROM listing_signing_registration"));
    }

    @Test
    void missingExactActiveHoldRollsBackRegistrationUpdate() throws Exception {
        var original = submit("no-active", 9);
        jdbc.update("UPDATE listing_signing_primary_hold SET hold_id=?", WRONG);
        signing.perform(cancellationRequest(11, original, "no-active", 1, "reason", true, "777", CANCEL))
                .andExpect(status().isConflict());
        assertEquals("PENDING_REVIEW", jdbc.queryForObject("SELECT status FROM listing_signing_registration", String.class));
        assertEquals(1, value("SELECT registration_revision FROM listing_signing_registration"));
        assertEquals(WRONG, jdbc.queryForObject("SELECT hold_id FROM listing_signing_primary_hold", String.class));
        assertEquals(0, count("cancellation"));
    }

    @Test
    void twoConcurrentIdenticalDecisionsReturnExactlyOneStoredReceipt() throws Exception {
        var starting = submit("cancel-race", 9);
        var barrier = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.Callable<JsonNode> cancel = () -> {
                barrier.await(5, TimeUnit.SECONDS);
                return accepted(signing.perform(cancellationRequest(11, starting, "same-decision",
                        1, "reason", true, "777", CANCEL)).andExpect(status().isOk()).andReturn());
            };
            var a = pool.submit(cancel);
            var b = pool.submit(cancel);
            assertEquals(a.get(12, TimeUnit.SECONDS), b.get(12, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        assertEquals(0, count("primary_hold"));
        assertEquals(1, count("cancellation"));
        assertEquals(2, value("SELECT registration_revision FROM listing_signing_registration"));
    }

    @Test
    void hrUnsignedDraftRunsExistingFirstSubmitThenIndependentSigningAndTransferWithoutRewritingOriginalDraft() throws Exception {
        installDraftStoreTable();installSingleSubmissionStore();
        for(String file:List.of("../sql/migrations/20261215_listing_registration_store_origin.sql",
                "../scripts/verification/fixtures/listing-hr-effect-membership.sql","../scripts/verification/fixtures/listing-hr-unsigned-signing.sql")){
            var ddl=Files.readString(Path.of(file)).replace(" CHARACTER SET ascii COLLATE ascii_bin","")
                    .replace(" CHARACTER SET utf8mb4 COLLATE utf8mb4_bin","").replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4","").replace(" ENGINE=InnoDB","");
            for(var stmt:ddl.split(";\\s*\\n"))if(!stmt.isBlank())jdbc.execute(stmt);
        }
        jdbc.update("INSERT INTO listing_registration_store_origin VALUES(11,0,101,123,41,882,1882,'fixture-origin',?,?,?,?)",
                new byte[32],"8".repeat(64),"9".repeat(64),Instant.now().getEpochSecond());
        var l=java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var a=java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var store=new ListingRegistrationDayStoreReceipt.Store(72,882,1882,4);
        attachDraftStore(java.time.Clock.systemUTC(),(t,b,dig,ctx,p)->{
            var at=Instant.now();
            return ListingSigningDraftDayStoreReceipt.issue(t,ctx,b,p,123,101,41,
                    ListingRegistrationDayStoreReceipt.businessDate(at),store,store,at,at.plusSeconds(5).getEpochSecond(),"receipt",a.getPrivate());
        },l,a);
        byte[] body=json.writeValueAsBytes(Map.of("buyerProfileId",9L,"expectedVersion",5L,"requestId","hr-unsigned-actual-draft"));
        var original=Map.of("BROKER",41L,"COMPANY",101L,"STORE",1882L,"ORG_STORE",882L);
        var recipient=Map.of("BROKER",42L,"COMPANY",101L,"STORE",1882L,"ORG_STORE",882L);
        var draft=accepted(signing.perform(signedAs(body,OPS,original,DRAFT,false,"123",HttpMethod.POST)).andExpect(status().isOk()).andReturn()).path("draftId").asText();
        var complete=com.bkanent.listing.service.ListingHrUnsignedSigningFixture.attach(jdbc,registrationForDraftStore,signingVersionFixture,
                    transferService,transferQueueFixture,signingHistoryFixture,UUID.fromString(draft));
        var firstProof=new java.util.concurrent.atomic.AtomicInteger();
        org.mockito.Mockito.doAnswer(call->{
            assertEquals(124,com.bkanent.common.authz.AuthzRequestScope.actorId());assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            return identityReceipt(call.getArgument(3),call.getArgument(4));
        }).when(signingIdentities).verify(anyString(),anyLong(),anyLong(),anyLong(),anyLong());
        registrationForDraftStore.setSingleSigningSubmissionDayStore(new com.bkanent.listing.service.ListingSingleSigningSubmissionDayStoreProvenance(jdbc,
                (t,b,dig,ctx,p)->{
                    assertEquals("124",ctx.context().actorId());assertEquals(draft,t.draft().toString());
                    assertFalse(TransactionSynchronizationManager.isActualTransactionActive());firstProof.incrementAndGet();
                    var at=Instant.now();
                    return com.bkanent.common.authz.ListingSingleSigningSubmissionDayStoreReceipt.issue(t,ctx,b,p,124,101,42,
                        ListingRegistrationDayStoreReceipt.businessDate(at),store,store,at,at.plusSeconds(5).getEpochSecond(),"receipt",a.getPrivate());
                },"listing",l.getPrivate(),Map.of("receipt",a.getPublic()),java.time.Clock.systemUTC()));
        byte[] payload=declaration("hr-exact-new-first-sign","320.25").getBytes(StandardCharsets.UTF_8);
        String first=DRAFT+"/"+draft+"/submit";
        signing.perform(signedAs(payload,OPS,recipient,first,false,"124",HttpMethod.POST)).andExpect(status().isConflict());
        assertEquals(0,count("primary_hold"));
        complete.set(true);
        signing.perform(signedAs(payload,OPS,original,first,false,"123",HttpMethod.POST)).andExpect(status().isForbidden());
        var reg=accepted(signing.perform(signedAs(payload,OPS,recipient,first,false,"124",HttpMethod.POST)).andExpect(status().isOk()).andReturn());
        assertEquals(reg,accepted(signing.perform(signedAs(payload,OPS,recipient,first,false,"124",HttpMethod.POST)).andExpect(status().isOk()).andReturn()));
        assertEquals(1,firstProof.get());assertEquals(123,value("SELECT actor_user_id FROM listing_signing_draft"));
        assertEquals(123,value("SELECT owner_user_id FROM listing_info WHERE id=11"));assertEquals(124,value("SELECT actor_user_id FROM listing_signing_registration"));
        assertEquals(1,value("SELECT COUNT(*) FROM listing_hr_unsigned_signing_submission WHERE company_id=101 AND original_store=882"));
        assertEquals(1,count("primary_hold"));
        reviewScope.setQueueCompanyIds(java.util.Set.of(101L));
        assertEquals(1,companySigningQueue(Map.of("COMPANY",101L)).size());
        for(String self:List.of("123","124")) signing.perform(signedAs(new byte[0],REVIEW,Map.of("COMPANY",101L),"/listings/11/signing/registrations/"+reg.path("signingId").asText(),
                false,self,HttpMethod.GET)).andExpect(status().isForbidden());
        var approval=confirmSigning(reg,"hr-independent-signed-approval");
        var transferCommand=json.createObjectNode().put("requestId","hr-actual-transfer-submission").put("approvalId",approval.path("approvalId").asText())
            .put("holdId",approval.path("holdId").asText()).put("expectedRegistrationRevision",approval.path("registrationRevision").asLong())
            .put("expectedEvidenceRevision",0).put("reportedTransferredAt","2026-12-02T09:00:00Z").put("evidenceNote","实际新经办原店合成证明");
        var path=decisionPath(reg,"transfer-submissions");
        signing.perform(signedAs(json.writeValueAsBytes(transferCommand),TRANSFER,recipient,path,false,"124",HttpMethod.POST)).andExpect(status().isOk());
        transferScope.setQueueCompanyIds(java.util.Set.of(101L));authorizeTransferReviewer(reg);
        assertEquals(124,value("SELECT actor_user_id FROM listing_transfer_submission"));
        assertEquals(1,companyTransferQueue(Map.of("COMPANY",101L),"774").path("items").size());
        assertEquals(0,companyTransferQueue(Map.of("COMPANY",101L),"124").path("items").size());
        transferScope.setCompletionEnabled(true);
        var pending=transferReview(reg);
        signing.perform(completeTransfer(reg,pending,"hr-independent-transfer-confirm","合成独立确认","774",true,TRANSFER_CONFIRM)).andExpect(status().isOk());
        assertEquals(1,completionCount());assertEquals(774,value("SELECT actor_user_id FROM listing_transfer_completion"));assertEquals(1,count("primary_hold"));
        System.out.println("HR_UNSIGNED_REAL_SIGNED_DRAFT_AND_FIRST_SUBMIT_ACTUAL_HANDLER_APPROVE_TRANSFER_ORIGINAL_HISTORY_OK");
    }

    @Test
    void hrRealFirstReturnedSigningNewHandlerResubmitsByExistingSignedRouteAndOriginalReviewRemainsIndependent() throws Exception {
        installSingleSubmissionStore();
        for(String file:List.of("../sql/migrations/20261215_listing_registration_store_origin.sql",
                "../sql/migrations/20261215_listing_signing_single_resubmission_day_store_origin.sql",
                "../scripts/verification/fixtures/listing-hr-effect-membership.sql",
                "../scripts/verification/fixtures/listing-hr-returned-signing.sql")){
            var ddl=Files.readString(Path.of(file)).replace(" CHARACTER SET ascii COLLATE ascii_bin","")
                    .replace(" CHARACTER SET utf8mb4 COLLATE utf8mb4_bin","").replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4","").replace(" ENGINE=InnoDB","");
            for(var stmt:ddl.split(";\\s*\\n"))if(!stmt.isBlank())jdbc.execute(stmt);
        }
        jdbc.update("INSERT INTO listing_registration_store_origin VALUES(11,0,101,123,41,882,1882,'fixture-origin',?,?,?,?)",
                new byte[32],"8".repeat(64),"9".repeat(64),Instant.now().getEpochSecond());
        String d=draft("hr-exact-returned-original",9);
        var listingKeys=java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var receiptKeys=java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var atStore=new ListingRegistrationDayStoreReceipt.Store(72,882,1882,4);
        registrationForDraftStore.setSingleSigningSubmissionDayStore(new com.bkanent.listing.service.ListingSingleSigningSubmissionDayStoreProvenance(jdbc,
                (t,b,dig,ingress,proof)->{
                    var at=Instant.now();
                    return com.bkanent.common.authz.ListingSingleSigningSubmissionDayStoreReceipt.issue(t,ingress,b,proof,
                        123,101,41,ListingRegistrationDayStoreReceipt.businessDate(at),atStore,atStore,at,at.plusSeconds(5).getEpochSecond(),
                        "receipt",receiptKeys.getPrivate());
                },"listing",listingKeys.getPrivate(),Map.of("receipt",receiptKeys.getPublic()),java.time.Clock.systemUTC()));
        var original=accepted(signing.perform(signedAs(declaration("hr-before-return","320.25").getBytes(StandardCharsets.UTF_8),
                OPS,Map.of("BROKER",41L,"COMPANY",101L,"STORE",1882L,"ORG_STORE",882L),DRAFT+"/"+d+"/submit",
                false,"123",HttpMethod.POST)).andExpect(status().isOk()).andReturn());
        var returned=accepted(signing.perform(returnRequest(original,"hr-independent-return",1,"更正合成材料","776",RETURN))
                .andExpect(status().isOk()).andReturn());
        var signingId=UUID.fromString(original.path("signingId").asText());
        var effective=com.bkanent.listing.service.ListingHrReturnedSigningFixture.attach(jdbc,registrationForDraftStore,signingVersionFixture,signingId);
        var partyRechecks=new java.util.concurrent.atomic.AtomicInteger();
        org.mockito.Mockito.doAnswer(call->{
            assertEquals(124,com.bkanent.common.authz.AuthzRequestScope.actorId());
            assertEquals(42,com.bkanent.common.authz.AuthzRequestScope.requireBrokerIdentity());
            partyRechecks.incrementAndGet();
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            return identityReceipt(call.getArgument(3),call.getArgument(4));
        }).when(signingIdentities).verify(anyString(),anyLong(),anyLong(),anyLong(),anyLong());
        var signedDay=new java.util.concurrent.atomic.AtomicInteger();
        registrationForDraftStore.setSingleSigningResubmissionDayStore(new com.bkanent.listing.service.ListingSingleSigningResubmissionDayStoreProvenance(jdbc,
                (t,b,dig,ingress,proof)->{
                    assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                    assertEquals("124",ingress.context().actorId());assertEquals(returned.path("eventId").asText(),t.returnId().toString());
                    signedDay.incrementAndGet();
                    var at=Instant.now();
                    return com.bkanent.common.authz.ListingSingleSigningResubmissionDayStoreReceipt.issue(t,ingress,b,proof,124,101,42,
                        ListingRegistrationDayStoreReceipt.businessDate(at),atStore,atStore,at,at.plusSeconds(5).getEpochSecond(),"receipt",receiptKeys.getPrivate());
                },"listing",listingKeys.getPrivate(),Map.of("receipt",receiptKeys.getPublic()),java.time.Clock.systemUTC()));
        var item=decisionPath(original,"resubmit");
        var cmd=json.createObjectNode().put("holdId",original.path("holdId").asText()).put("reason","本人按确切版本重提").put("expectedRegistrationRevision",2);
        cmd.set("declaration",json.readTree(declaration("hr-receiver-real-resubmit","322.00")));
        byte[] body=json.writeValueAsBytes(cmd);
        var receiver=Map.of("BROKER",42L,"COMPANY",101L,"STORE",1882L,"ORG_STORE",882L);
        signing.perform(signedAs(body,OPS,receiver,item,false,"124",HttpMethod.POST)).andExpect(status().isConflict());
        effective.set(true);
        signing.perform(signedAs(body,OPS,Map.of("BROKER",42L,"COMPANY",101L,"STORE",1882L,"ORG_STORE",881L),item,false,"124",HttpMethod.POST))
                .andExpect(status().isForbidden());
        signing.perform(signedAs(body,OPS,receiver,item,false,"123",HttpMethod.POST)).andExpect(status().isForbidden());
        signing.perform(signedAs(json.writeValueAsBytes(cmd.deepCopy().put("expectedRegistrationRevision",1)),OPS,receiver,item,false,"124",HttpMethod.POST))
                .andExpect(status().isConflict());
        var ok=accepted(signing.perform(signedAs(body,OPS,receiver,item,false,"124",HttpMethod.POST)).andExpect(status().isOk()).andReturn());
        assertEquals(ok,accepted(signing.perform(signedAs(body,OPS,receiver,item,false,"124",HttpMethod.POST)).andExpect(status().isOk()).andReturn()));
        assertEquals(1,partyRechecks.get());assertEquals(1,signedDay.get());
        assertEquals(123,value("SELECT actor_user_id FROM listing_signing_registration"));
        assertEquals(123,value("SELECT actor_user_id FROM listing_signing_draft"));
        assertEquals(776,value("SELECT actor_user_id FROM listing_signing_revision WHERE revision_after=2"));
        assertEquals(124,value("SELECT actor_user_id FROM listing_signing_revision WHERE revision_after=3"));
        assertEquals(1,value("SELECT COUNT(*) FROM listing_hr_returned_signing_continuation"));
        assertEquals(1,count("primary_hold"));
        reviewScope.setQueueCompanyIds(java.util.Set.of(101L));
        assertTrue(accepted(signing.perform(signedAs(new byte[0],REVIEW,Map.of("COMPANY",101L),"/listings/signing-review/queue",
                  false,"124",HttpMethod.GET)).andExpect(status().isOk()).andReturn()).path("items").isEmpty());
        assertEquals(1,companySigningQueue(Map.of("COMPANY",101L)).size());
        System.out.println("HR_FIRST_RETURNED_SIGNING_EXISTING_HTTP_NEW_HANDLER_ACTUAL_AUTHORITY_ORIGINAL_HOLD_OK");
    }

    @Test
    void singleResubmissionFreezesExactIndependentReturnAndLatestPriorMaterialInTheSameTransaction() throws Exception {
        var ddl = java.nio.file.Files.readString(java.nio.file.Path.of("../sql/migrations/20261215_listing_signing_single_resubmission_day_store_origin.sql"));
        jdbc.execute(ddl.replace(" CHARACTER SET ascii COLLATE ascii_bin", "").replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4", ""));
        var original = submitForCompany("single-resubmit-day");
        var path = decisionPath(original, "resubmit");
        var ids = Map.of("BROKER", 41L, "COMPANY", 101L, "STORE", 1882L);
        var svc = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var auth = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        registrationForDraftStore.setSingleSigningResubmissionDayStore(
                new com.bkanent.listing.service.ListingSingleSigningResubmissionDayStoreProvenance(jdbc,
                        (target, binding, digest, context, proof) -> {
                            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                            assertEquals(original.path("signingId").asText(), target.signing().toString());
                            assertEquals(original.path("holdId").asText(), target.hold().toString());
                            attempts.incrementAndGet();
                            var now = Instant.now();
                            return com.bkanent.common.authz.ListingSingleSigningResubmissionDayStoreReceipt.issue(target,
                                    context, binding, proof, 123, 101, 41, ListingRegistrationDayStoreReceipt.businessDate(now),
                                    new ListingRegistrationDayStoreReceipt.Store(71, 881, 1881, 9),
                                    new ListingRegistrationDayStoreReceipt.Store(72, 882, 1882, 4),
                                    now, now.plusSeconds(5).getEpochSecond(), "receipt", auth.getPrivate());
                        }, "listing", svc.getPrivate(), Map.of("receipt", auth.getPublic()), java.time.Clock.systemUTC()));
        var cmd = json.createObjectNode().put("holdId", original.path("holdId").asText())
                .put("reason", "synthetic formal correction").put("expectedRegistrationRevision", 2);
        cmd.set("declaration", json.readTree(declaration("first-day-resubmit", "320.50")));
        byte[] first = json.writeValueAsBytes(cmd);
        signing.perform(signedAs(first, OPS, ids, path, false, "321", HttpMethod.POST)).andExpect(status().isForbidden());
        signing.perform(signedAs(first, OPS, ids, path, false, "123", HttpMethod.POST)).andExpect(status().isConflict());
        assertEquals(0, attempts.get());
        var returned = accepted(signing.perform(returnRequest(original, "day-review-return-1", 1, "please correct", "776", RETURN))
                .andExpect(status().isOk()).andReturn());
        jdbc.execute("ALTER TABLE listing_signing_single_resubmission_day_store_origin ADD CONSTRAINT no_test_origin CHECK(company_id<>101)");
        assertThrows(Exception.class, () -> signing.perform(signedAs(first, OPS, ids, path, false, "123", HttpMethod.POST)));
        assertEquals(1, count("revision"));
        assertEquals(2, value("SELECT registration_revision FROM listing_signing_registration"));
        jdbc.execute("ALTER TABLE listing_signing_single_resubmission_day_store_origin DROP CONSTRAINT no_test_origin");
        var corrected = accepted(signing.perform(signedAs(first, OPS, ids, path, false, "123", HttpMethod.POST))
                .andExpect(status().isOk()).andReturn());
        assertEquals(corrected, accepted(signing.perform(signedAs(first, OPS, ids, path, false, "123", HttpMethod.POST))
                .andExpect(status().isOk()).andReturn()));
        var changed = json.writeValueAsBytes(cmd.deepCopy().put("reason", "changed"));
        signing.perform(signedAs(changed, OPS, ids, path, false, "123", HttpMethod.POST)).andExpect(status().isConflict());
        var initial = jdbc.queryForMap("""
                SELECT o.attributed_store_business_id,o.current_store_business_id
                FROM listing_signing_single_resubmission_day_store_origin o
                JOIN listing_signing_revision r ON r.signing_id=o.signing_id AND r.event_id=o.event_id
                    AND r.revision_after=o.revision_after AND LOWER(RAWTOHEX(r.request_hash))=o.revision_digest
                JOIN listing_signing_revision b ON b.signing_id=o.signing_id AND b.event_id=o.return_id
                    AND b.revision_after=o.return_revision AND LOWER(RAWTOHEX(b.request_hash))=o.return_digest
                JOIN listing_signing_registration pending ON pending.signing_id=o.signing_id AND pending.initial_hold_id=o.hold_id
                    AND o.prior_revision=1 AND LOWER(RAWTOHEX(pending.request_hash))=o.prior_digest
                WHERE o.return_id=? AND o.event_id=?
                """, returned.path("eventId").asText(), corrected.path("eventId").asText());
        assertEquals(1881L, initial.get("attributed_store_business_id"));
        assertEquals(1882L, initial.get("current_store_business_id"));
        var returnedAgain = accepted(signing.perform(returnRequest(original, "day-review-return-2", 3, "second correction", "776", RETURN))
                .andExpect(status().isOk()).andReturn());
        cmd.put("expectedRegistrationRevision", 4);
        cmd.set("declaration", json.readTree(declaration("second-day-resubmit", "321.00")));
        var again = accepted(signing.perform(signedAs(json.writeValueAsBytes(cmd), OPS, ids, path, false, "123", HttpMethod.POST))
                .andExpect(status().isOk()).andReturn());
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM listing_signing_single_resubmission_day_store_origin o
                JOIN listing_signing_revision p ON p.signing_id=o.signing_id AND p.revision_after=o.prior_revision
                    AND p.event_id=? AND LOWER(RAWTOHEX(p.request_hash))=o.prior_digest
                WHERE o.event_id=? AND o.return_id=? AND o.return_revision=4 AND o.prior_revision=3
                """, Integer.class, corrected.path("eventId").asText(), again.path("eventId").asText(), returnedAgain.path("eventId").asText()));
        assertEquals(3, attempts.get(), "旧重放、改体和无退回均不签发");
        assertEquals(4, count("revision"));
        assertEquals(1, count("registration"));
        assertEquals(1, count("primary_hold"));
        assertEquals(0, count("approval"));
        assertEquals(0, completionCount());
    }

    @Test
    void returnedSigningKeepsSlotThenCorrectedVersionRetainsOriginalAndCanBeReplayed() throws Exception {
        var original = submit("correction", 9);
        var returned = accepted(signing.perform(returnRequest(original, "send-back", 1, "please correct", "776", RETURN))
                .andExpect(status().isOk()).andReturn());
        assertEquals("CORRECTION_REQUIRED", returned.path("status").asText());
        assertEquals(2, returned.path("registrationRevision").asInt());
        assertEquals(1, count("primary_hold"));
        var other = draft("competing-buyer", 10);
        signing.perform(signedSubmission(other, declaration("competing-while-returned", "300")))
                .andExpect(status().isConflict());
        signing.perform(resubmitRequest(original, "old-revision", 1, "320.50", "123"))
                .andExpect(status().isConflict());
        var corrected = accepted(signing.perform(resubmitRequest(original, "corrected", 2, "320.50", "123"))
                .andExpect(status().isOk()).andReturn());
        assertEquals("PENDING_REVIEW", corrected.path("status").asText());
        assertEquals(3, corrected.path("registrationRevision").asInt());
        assertEquals(original.path("signingId"), corrected.path("signingId"));
        assertEquals(original.path("holdId"), corrected.path("holdId"));
        assertEquals(returned, accepted(signing.perform(returnRequest(original, "send-back", 1, "please correct", "776", RETURN))
                .andExpect(status().isOk()).andReturn()));
        assertEquals(corrected, accepted(signing.perform(resubmitRequest(original, "corrected", 2, "320.50", "123"))
                .andExpect(status().isOk()).andReturn()));
        signing.perform(resubmitRequest(original, "corrected", 2, "321", "123")).andExpect(status().isConflict());
        assertEquals(2, count("revision"));
        assertEquals(1, count("primary_hold"));
        assertEquals(1, count("registration"));
        assertEquals(3, value("SELECT registration_revision FROM listing_signing_registration"));
        assertEquals("320.25", jdbc.queryForObject("SELECT declared_price_yuan FROM listing_signing_registration", java.math.BigDecimal.class).toPlainString());
        assertEquals("320.50", jdbc.queryForObject("SELECT declared_price_yuan FROM listing_signing_revision WHERE action='RESUBMIT'", java.math.BigDecimal.class).toPlainString());
        assertEquals(2, value("SELECT seller_identity_revision FROM listing_signing_revision WHERE action='RESUBMIT'"));
        verify(signingIdentities, times(1)).verify("corrected", 11L, 5L, 9L, 901L);
        assertEquals("ON_SALE", jdbc.queryForObject("SELECT status FROM listing_info WHERE id=11", String.class));
    }

    @Test
    void onlyIndependentlyScopedAdminCanReturnAndOnlyOriginalOwnerCanCorrect() throws Exception {
        var original = submit("correction-auth", 9);
        signing.perform(returnRequest(original, "wrong-role", 1, "reason", "777", CANCEL))
                .andExpect(status().isForbidden());
        signing.perform(returnRequest(original, "wrong-scope", 1, "reason", "777", RETURN))
                .andExpect(status().isForbidden());
        signing.perform(returnRequest(original, "no-reason", 1, "  ", "776", RETURN))
                .andExpect(status().isBadRequest());
        var wrong = original.deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode) wrong).put("holdId", WRONG);
        signing.perform(returnRequest(wrong, "wrong-slot", 1, "reason", "776", RETURN))
                .andExpect(status().isConflict());
        signing.perform(returnRequest(original, "send-back-auth", 1, "reason", "776", RETURN))
                .andExpect(status().isOk());
        signing.perform(resubmitRequest(original, "wrong-actor", 2, "320.50", "999"))
                .andExpect(status().isForbidden());
        doThrow(new AuthzException(AuthzErrorCode.PERMISSION_DENIED)).when(signingIdentities)
                .verify("stale-proof", 11, 5, 9, 901);
        signing.perform(resubmitRequest(original, "stale-proof", 2, "320.50", "123"))
                .andExpect(status().isForbidden());
        assertEquals("CORRECTION_REQUIRED", jdbc.queryForObject("SELECT status FROM listing_signing_registration", String.class));
        assertEquals(1, count("revision"));
        assertEquals(1, count("primary_hold"));
    }

    @Test
    void concurrentCancellationAndCorrectionCannotBothTakeTheSameRevision() throws Exception {
        var original = submit("cancel-correction", 9);
        signing.perform(returnRequest(original, "send-back-race", 1, "reason", "776", RETURN))
                .andExpect(status().isOk());
        var pool = Executors.newFixedThreadPool(2);
        var barrier = new CyclicBarrier(2);
        try {
            var correction = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return signing.perform(resubmitRequest(original, "correct-race", 2, "321", "123")).andReturn().getResponse().getStatus();
            });
            var cancellation = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return signing.perform(cancellationRequest(11, original, "cancel-race-correction",
                        2, "terminal reason", true, "777", CANCEL)).andReturn().getResponse().getStatus();
            });
            int result = correction.get(12, TimeUnit.SECONDS);
            assertEquals(java.util.Set.of(200, 409), java.util.Set.of(result, cancellation.get(12, TimeUnit.SECONDS)));
            assertEquals(result == 200 ? 1 : 0, count("primary_hold"));
            assertEquals(result == 200 ? 2 : 1, count("revision"));
            assertEquals(result == 200 ? 0 : 1, count("cancellation"));
            assertEquals(3, value("SELECT registration_revision FROM listing_signing_registration"));
        } finally {
            pool.shutdownNow();
        }
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder returnRequest(JsonNode registration,
            String requestId, long revision, String reason, String actor, List<String> operations) throws Exception {
        var body = json.writeValueAsBytes(Map.of("requestId", requestId, "holdId", registration.path("holdId").asText(),
                "expectedRegistrationRevision", revision, "reason", reason));
        return signedAs(body, operations, Map.of("BROKER", 41L), decisionPath(registration, "return"), true, actor, HttpMethod.POST);
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder resubmitRequest(JsonNode registration,
            String requestId, long revision, String price, String actor) throws Exception {
        var body = json.writeValueAsBytes(Map.of("holdId", registration.path("holdId").asText(), "reason", "updated declaration",
                "expectedRegistrationRevision", revision, "declaration", json.readTree(declaration(requestId, price))));
        return signedAs(body, OPS, Map.of("BROKER", 41L), decisionPath(registration, "resubmit"), false, actor, HttpMethod.POST);
    }

    @Test
    void signedOwnHistoryFindsCurrentAndOldSigningWithoutExposingTransferMaterial() throws Exception {
        var operations = java.util.stream.Stream.concat(OPS.stream(), TRANSFER.stream()).distinct().toList();
        assertEquals(0, signingHistory("123", operations, null).path("items").size());
        var old = submit("history-old", 9);
        signing.perform(cancellationRequest(11, old, "history-cancel", 1, "private cancel reason", true, "777", CANCEL))
                .andExpect(status().isOk());
        var active = submit("history-active", 10);
        String activeId = active.path("signingId").asText();
        // Ensure chronological ordering independently of JVM clock precision.
        jdbc.update("UPDATE listing_signing_registration SET registered_ms=registered_ms-60000 WHERE signing_id=?",
                old.path("signingId").asText());
        assertEquals("PENDING_REVIEW", signingHistory("123", operations, null).at("/items/0/signingStatus").asText());
        var approval = confirmSigning(active, "history-approve");
        assertEquals("NOT_SUBMITTED", signingHistory("123", operations, null).at("/items/0/transferProgress").asText());
        assertTrue(signingHistory("123", OPS, null).at("/items/0/transferProgress").isNull());
        signing.perform(transfer(active, approval, "history-evidence", 0, "sensitive transfer evidence", "",
                "2026-12-02T09:00:00Z", "123", TRANSFER)).andExpect(status().isOk());
        assertEquals("SUBMITTED", signingHistory("123", operations, null).at("/items/0/transferProgress").asText());
        authorizeTransferReviewer(active);
        transferScope.setReturnEnabled(true);
        transferScope.setCompletionEnabled(true);
        signing.perform(returnTransfer(active, transferReview(active), "history-return", "private return reason", "774", true,
                TRANSFER_RETURN)).andExpect(status().isOk());
        assertEquals("RETURNED", signingHistory("123", operations, null).at("/items/0/transferProgress").asText());
        signing.perform(transfer(active, approval, "history-supplement", 1, "sensitive improved evidence", "private amendment",
                "2026-12-02T09:00:00Z", "123", TRANSFER)).andExpect(status().isOk());
        signing.perform(completeTransfer(active, transferReview(active), "history-complete", "private confirmed", "774", true,
                TRANSFER_CONFIRM)).andExpect(status().isOk());
        var first = signingHistory("123", operations, null);
        assertEquals("CONFIRMED", first.at("/items/0/transferProgress").asText());
        assertEquals(activeId, first.at("/items/0/signingId").asText());
        assertEquals(activeId, first.path("nextAfter").asText());
        assertEquals(first, signingHistory("123", operations, null));
        var second = signingHistory("123", operations, activeId);
        assertEquals("CANCELLED", second.at("/items/0/signingStatus").asText());
        assertEquals(old.path("signingId"), second.at("/items/0/signingId"));
        assertTrue(second.path("nextAfter").isNull());
        assertFalse((first.toString() + second).matches("(?s).*?(private|evidenceNote|reason|attestation|declaredPriceYuan|holdId|submissionId).*"));
        signing.perform(historyRequest("999", operations, activeId, 1)).andExpect(status().isForbidden());
        signing.perform(historyRequest("775", REVIEW, null, 1)).andExpect(status().isForbidden());
        signing.perform(historyRequest("123", operations, WRONG, 1)).andExpect(status().isForbidden());
        signing.perform(historyRequest("123", operations, null, 51)).andExpect(status().isBadRequest());
        jdbc.update("UPDATE listing_info SET owner_user_id=999 WHERE id=11");
        signing.perform(historyRequest("123", operations, activeId, 1)).andExpect(status().isForbidden());
        assertEquals(0, signingHistory("999", operations, null).path("items").size());
    }

    private JsonNode signingHistory(String actor, List<String> ops, String after) throws Exception {
        return accepted(signing.perform(historyRequest(actor, ops, after, 1))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store")).andReturn());
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder historyRequest(
            String actor, List<String> ops, String after, int limit) {
        var query = new java.util.ArrayList<com.bkanent.common.authz.RequestBinding.QueryParameter>();
        if (after != null) query.add(new com.bkanent.common.authz.RequestBinding.QueryParameter("after", after));
        query.add(new com.bkanent.common.authz.RequestBinding.QueryParameter("limit", Integer.toString(limit)));
        return signedFor("listing-master-service", new byte[0], ops, Map.of("BROKER", 41L),
                "/listings/11/signing/registrations", false, actor, HttpMethod.GET, query);
    }

    private static String decisionPath(JsonNode registration, String action) {
        return "/listings/11/signing/registrations/" + registration.path("signingId").asText() + "/" + action;
    }

    @Test
    void currentReadDistinguishesDecisionRevisionAndEffectiveFactsAcrossReturnCorrectionAndCancellation() throws Exception {
        var original = submit("read-current", 9);
        var initial = current(original, OPS, false, "123");
        assertEquals(1, initial.path("registrationRevision").asInt());
        assertEquals(1, initial.path("factsRevision").asInt());
        assertTrue(initial.path("primaryHoldActive").asBoolean());
        assertEquals("synthetic evidence", initial.path("evidenceNote").asText());
        assertEquals(initial, current(original, REVIEW, true, "775"));
        assertTrue(initial.path("versionDigest").asText().matches("[a-f0-9]{64}"));
        assertFalse(initial.toString().contains("attestation"));
        assertFalse(initial.toString().contains("buyerProfileId"));

        signing.perform(returnRequest(original, "read-returned", 1, "please amend total", "776", RETURN))
                .andExpect(status().isOk());
        var returned = current(original, OPS, false, "123");
        assertEquals("CORRECTION_REQUIRED", returned.path("status").asText());
        assertEquals("please amend total", returned.path("returnReason").asText());
        assertEquals(2, returned.path("registrationRevision").asInt());
        assertEquals(1, returned.path("factsRevision").asInt());
        assertNotEquals(initial.path("versionDigest"), returned.path("versionDigest"));

        signing.perform(resubmitRequest(original, "read-corrected", 2, "400.75", "123")).andExpect(status().isOk());
        var corrected = current(original, REVIEW, true, "775");
        assertEquals(3, corrected.path("registrationRevision").asInt());
        assertEquals(3, corrected.path("factsRevision").asInt());
        assertEquals(400.75, corrected.path("declaredPriceYuan").asDouble());
        assertTrue(corrected.path("returnReason").isNull() || corrected.path("returnReason").isMissingNode());
        assertNotEquals(returned.path("versionDigest"), corrected.path("versionDigest"));

        signing.perform(returnRequest(original, "read-returned-again", 3, "confirm supporting note", "776", RETURN))
                .andExpect(status().isOk());
        var returnedAgain = current(original, REVIEW, true, "775");
        assertEquals(4, returnedAgain.path("registrationRevision").asInt());
        assertEquals(3, returnedAgain.path("factsRevision").asInt());
        var cancellationReceipt = accepted(signing.perform(cancellationRequest(11, original, "read-cancelled",
                4, "synthetic", true, "777", CANCEL)).andExpect(status().isOk()).andReturn());
        var next = submit("read-new-hold", 10);
        var cancelled = current(original, REVIEW, true, "775");
        assertEquals("CANCELLED", cancelled.path("status").asText());
        assertEquals(5, cancelled.path("registrationRevision").asInt());
        assertEquals(3, cancelled.path("factsRevision").asInt());
        assertEquals(original.path("holdId"), cancelled.path("originalHoldId"));
        assertFalse(cancelled.path("primaryHoldActive").asBoolean());
        assertEquals(cancellationReceipt.path("cancellationId"), cancelled.at("/cancellation/cancellationId"));
        assertEquals(cancellationReceipt.path("cancelledAt"), cancelled.at("/cancellation/cancelledAt"));
        assertEquals(777, cancelled.at("/cancellation/cancelledByUserId").asLong());
        assertEquals("synthetic", cancelled.at("/cancellation/reason").asText());
        assertFalse(cancelled.path("termination").isObject());
        assertEquals(cancelled, current(original, OPS, false, "123"));
        assertFalse(current(next, OPS, false, "123").path("cancellation").isObject());
        signing.perform(currentRequest(original, OPS, false, "999", 11, 41)).andExpect(status().isForbidden());
        signing.perform(currentRequest(original, CANCEL, true, "777", 11, 41)).andExpect(status().isForbidden());
        assertEquals(next.path("holdId").asText(), jdbc.queryForObject(
                "SELECT hold_id FROM listing_signing_primary_hold", String.class));
        jdbc.update("UPDATE listing_info SET owner_user_id=999 WHERE id=11");
        signing.perform(currentRequest(original, OPS, false, "123", 11, 41)).andExpect(status().isForbidden());
        signing.perform(currentRequest(original, REVIEW, true, "775", 11, 41)).andExpect(status().isForbidden());
        assertEquals(1, count("primary_hold"));
        assertEquals(2, count("registration"));
    }

    @Test
    void currentReadRequiresOriginalBrokerWithCurrentOwnershipOrExactScopeAndReviewPermission() throws Exception {
        var original = submit("read-boundary", 9);
        signing.perform(currentRequest(original, REVIEW, false, "775", 11, 41)).andExpect(status().isForbidden());
        signing.perform(currentRequest(original, RETURN, true, "776", 11, 41)).andExpect(status().isForbidden());
        signing.perform(currentRequest(original, REVIEW, true, "777", 11, 41)).andExpect(status().isForbidden());
        signing.perform(currentRequest(original, OPS, false, "999", 11, 41)).andExpect(status().isForbidden());
        signing.perform(currentRequest(original, OPS, false, "123", 11, 44)).andExpect(status().isForbidden());
        insert(12);
        signing.perform(currentRequest(original, OPS, false, "123", 12, 41)).andExpect(status().isForbidden());
        jdbc.update("UPDATE listing_info SET owner_user_id=999 WHERE id=11");
        signing.perform(currentRequest(original, OPS, false, "123", 11, 41)).andExpect(status().isForbidden());
        signing.perform(currentRequest(original, REVIEW, true, "775", 11, 41)).andExpect(status().isForbidden());
        assertEquals(1, count("registration"));
        assertEquals(1, count("primary_hold"));
    }

    private JsonNode current(JsonNode registration, List<String> operations, boolean admin, String actor) throws Exception {
        return accepted(signing.perform(currentRequest(registration, operations, admin, actor, 11, 41))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store")).andReturn());
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder currentRequest(JsonNode registration,
            List<String> operations, boolean admin, String actor, long listing, long broker) {
        String path = "/listings/" + listing + "/signing/registrations/" + registration.path("signingId").asText();
        return signedAs(new byte[0], operations, Map.of("BROKER", broker), path, admin, actor, HttpMethod.GET);
    }

    @Test
    void buyerHttpRechecksExactApprovedSlotWithoutChangingListingTruthOrOtherListings() throws Exception {
        insert(12);
        var original = submit("prospect-boundary", 9);
        assertTrue(buyerIds().contains(11L));
        assertEquals(11, buyerDetail(11).path("id").asInt());
        signing.perform(returnRequest(original, "prospect-returned", 1, "synthetic", "776", RETURN))
                .andExpect(status().isOk());
        assertTrue(buyerIds().contains(11L));
        assertEquals(11, buyerDetail(11).path("id").asInt());

        // Exercise the read gate directly: there is deliberately no approval command in this slice.
        jdbc.update("UPDATE listing_signing_registration SET status='APPROVED' WHERE signing_id=?",
                original.path("signingId").asText());
        assertEquals(List.of(12L), buyerIds());
        assertTrue(buyerDetail(11).isNull() || buyerDetail(11).isMissingNode());
        assertEquals(12, buyerDetail(12).path("id").asInt());
        assertEquals("ON_SALE", jdbc.queryForObject("SELECT status FROM listing_info WHERE id=11", String.class));
        assertTrue(domain.searchOnSalePage(null).rows().stream().anyMatch(row -> row.getId() == 11L));
        assertEquals(0, value("SELECT COUNT(*) FROM listing_status_record"));
    }

    @Test
    void hybridRecallCannotReturnAnApprovedStaleHintAsARecommendation() throws Exception {
        insert(12);
        var original = submit("rag-stale", 9);
        jdbc.update("UPDATE listing_info SET title='EXCLUDED OLD PROPERTY' WHERE id=11");
        jdbc.update("UPDATE listing_info SET title='ELIGIBLE SQL PROPERTY' WHERE id=12");
        var identity = mock(ListingRagIdentity.class);
        when(identity.requireReader(any())).thenReturn(new com.bkanent.common.rag.AuthRagPrincipal(
                123L, "BROKER", true, true, Long.MAX_VALUE));
        var recalled = List.of(ListingRagFacadeTest.candidate(11), ListingRagFacadeTest.candidate(12));
        var factory = new org.springframework.beans.factory.support.StaticListableBeanFactory();
        com.bkanent.common.rpc.RagRetrievalRpcService rpc = (request, auth, credentials, scope) -> {
            // The index's result was read while the signing was pending. The real DB changes before read-back.
            jdbc.update("UPDATE listing_signing_registration SET status='APPROVED' WHERE signing_id=?",
                    original.path("signingId").asText());
            return ListingRagFacadeTest.response(request, recalled);
        };
        factory.addBean("rpc", rpc);
        var facade = new ListingRagFacade(identity, mock(ListingRagGrantService.class),
                factory.getBeanProvider(com.bkanent.common.rpc.RagRetrievalRpcService.class), domain.getBaseMapper(),
                new com.bkanent.listing.converter.ListingConverter(),
                new com.bkanent.listing.search.ListingKnowledgeDocumentAssembler(), ListingRagFacadeTest.revisions());
        var result = facade.search(ListingRagFacadeTest.input(null, null, null),
                new com.bkanent.common.rag.RagCredentialContext("synthetic-token"), "123");
        assertEquals(List.of(12L), result.matches().stream().map(m -> m.listing().id()).toList());
        assertEquals(List.of("12"), result.retrieval().candidates().stream().map(it -> it.sourceId()).toList());
        assertFalse(result.context().contains("EXCLUDED"));
        assertFalse(result.context().contains("STALE"));
        assertTrue(result.context().contains("ELIGIBLE SQL PROPERTY"));
        assertTrue(result.retrieval().stageStats().isEmpty());
        assertEquals("ON_SALE", jdbc.queryForObject("SELECT status FROM listing_info WHERE id=11", String.class));
    }

    @Test
    void actualAgentToolsUseProspectRoutesButGeneralAndHistoricalReadsKeepTheirBusinessFacts() throws Exception {
        insert(12);
        var original = submit("agent-ordinary", 9);
        try (var ignored = ListingAuthzScopeFixture.open(false,
                List.of("listing.read"), List.of("listing.read"), Map.of("BROKER", 41L))) {
            var tools = new com.bkanent.listing.tool.ListingTools(management);
            assertEquals(11, tools.getListingSummary(11L).id());
            assertEquals(11, tools.getListingDetail(11L).id());
            assertTrue(tools.searchListingSummaries(null).stream().anyMatch(dto -> dto.id() == 11L));
            jdbc.update("UPDATE listing_signing_registration SET status='APPROVED' WHERE signing_id=?",
                    original.path("signingId").asText());
            assertNull(tools.getListingSummary(11L));
            assertNull(tools.getListingDetail(11L));
            assertEquals(List.of(12L), tools.searchListingSummaries(null).stream().map(dto -> dto.id()).toList());
            assertEquals(11, management.getListingSummary(11L).id());
            assertEquals(11, management.getListingDetail(11L).id());
            assertTrue(management.searchListingSummaries(null).stream().anyMatch(dto -> dto.id() == 11L));
        }
    }

    @Test
    void appointmentIsDistinctAndOldReceiptStillReplaysAfterApprovalWithoutWritingAnother() throws Exception {
        var original = submit("appointment-approval", 9);
        // The buying broker can differ from the current listing owner.
        var prior = accepted(signing.perform(appointment(11, 18, 5, "before-approval", plannedAt, APPOINTMENT))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store")).andReturn());
        assertEquals("SCHEDULED", prior.path("originalStatus").asText());
        assertEquals(444, value("SELECT actor_user_id FROM listing_viewing_appointment"));
        assertEquals(54, value("SELECT broker_id FROM listing_viewing_appointment"));
        assertEquals(9, value("SELECT buyer_id FROM listing_viewing_appointment"));
        assertEquals(1, value("SELECT COUNT(*) FROM listing_viewing_appointment"));
        jdbc.update("UPDATE listing_signing_registration SET status='APPROVED' WHERE signing_id=?",
                original.path("signingId").asText());
        assertEquals(prior, accepted(signing.perform(appointment(11, 18, 5, "before-approval", plannedAt, APPOINTMENT))
                .andExpect(status().isOk()).andReturn()));
        signing.perform(appointment(11, 18, 5, "new-after-approval", plannedAt, APPOINTMENT)).andExpect(status().isConflict());
        signing.perform(appointment(11, 18, 5, "before-approval", plannedAt.plusSeconds(1800), APPOINTMENT))
                .andExpect(status().isConflict());
        insert(12);
        signing.perform(appointment(12, 19, 5, "other-property", plannedAt, APPOINTMENT)).andExpect(status().isOk());
        assertEquals(2, value("SELECT COUNT(*) FROM listing_viewing_appointment WHERE status='SCHEDULED'"));
        assertEquals(0, value("SELECT COUNT(*) FROM listing_status_record"));
        assertEquals("ON_SALE", jdbc.queryForObject("SELECT status FROM listing_info WHERE id=11", String.class));
    }

    @Test
    void formalAppointmentDoesNotLoseApprovedEvidenceWithMissingPrimaryHold() throws Exception {
        var original = submit("sales12-sign", 9);
        var first = accepted(signing.perform(appointment(11,18,5,"original-plan",plannedAt,APPOINTMENT))
                .andExpect(status().isOk()).andReturn());
        confirmSigning(original,"sales12-approve");
        // 已有批准的历史房源可能缺少主位，不能据此把旧房源重新当成在售。
        jdbc.update("DELETE FROM listing_signing_primary_hold WHERE listing_id=11");
        signing.perform(appointment(11,18,5,"new-plan",plannedAt,APPOINTMENT)).andExpect(status().isConflict());
        assertEquals(first,accepted(signing.perform(appointment(11,18,5,"original-plan",plannedAt,APPOINTMENT))
                .andExpect(status().isOk()).andReturn()));
        assertEquals(1,value("SELECT COUNT(*) FROM listing_viewing_appointment"));
    }

    @Test
    void onlyAnApprovedRelistAfterExactTerminationReopensBothAppointmentKinds() throws Exception {
        var original = submit("sales12-ended-sign",9);
        var approval = confirmSigning(original,"sales12-ended-approve");
        // 合成测试把实际批准行的时点置于北京自然日边界；其后的终止与复挂牌仍走各真实接口。
        long cutoff=Instant.parse("2026-11-30T16:00:00Z").toEpochMilli();
        long oldApproved=cutoff-1000;
        jdbc.update("UPDATE listing_signing_approval SET approved_ms=? WHERE listing_id=11",oldApproved);
        var tempGrant=viewingEvidence("customer-service",List.of(VIEWING_WRITE,"listing.read"),Map.of("BROKER",41L),"123");
        authorizeTransferReviewer(original);
        transferScope.setTerminationEnabled(true);
        signing.perform(terminateTransfer(original,approval,"sales12-terminate","终止本次交易","774",true,TERMINATE))
                .andExpect(status().isOk());
        var tempClient = mock(com.bkanent.listing.customer.ListingTemporaryAppointmentClient.class);
        when(tempClient.verify(anyString(),anyLong(),anyLong(),any(),anyLong())).thenAnswer(i ->
                new com.bkanent.common.rpc.ListingTemporaryAppointmentRpcService.Proof(1,"synthetic","b".repeat(64),freshUntil()));
        var auth=viewingAuthority(); auth.setEnabled(true);
        var temporary=MockMvcBuilders.standaloneSetup(new com.bkanent.listing.controller.ListingTemporaryAppointmentController(
                new com.bkanent.listing.service.ListingTemporaryAppointmentService(jdbc,tx.getTransactionManager(),tempClient)))
                .setControllerAdvice(new AuthzRestExceptionHandler()).addFilters(new ListingAuthorizationIngressFilter(auth)).build();
        var tempRights=List.of(ListingViewingAppointmentRequest.OPERATION,
                com.bkanent.common.rag.ListingTemporaryAppointmentRequest.CUSTOMER_OPERATION,"listing.read");
        var buyer=UUID.randomUUID();
        var own=Map.of("BROKER",41L);
        var query=List.of(new com.bkanent.common.authz.RequestBinding.QueryParameter("inquiryId","18"));
        var sourceRights=List.of(ListingViewingAppointmentRequest.OPERATION,ListingViewingAppointmentRequest.CUSTOMER_OPERATION,
                ListingAppointmentLifecycleService.READ,"listing.read");
        var source="/listings/11/viewing-appointment-source/v1";
        var tempSource="/listings/11/temporary-viewing-appointment-source/v1";
        when(viewingSources.verifyEligibility(11,18)).thenAnswer(i ->
                new com.bkanent.common.rpc.ListingViewingAppointmentRpcService.Eligibility(1,"mock","e".repeat(64),freshUntil()));
        assertEquals("ON_SALE",jdbc.queryForObject("SELECT status FROM listing_info WHERE id=11",String.class));
        assertTrue(buyerIds().isEmpty());
        assertEquals("BEFORE_SIGNING_APPROVAL",dualActualViewingAt(oldApproved-1).disposition().name());
        assertEquals("SIGNING_APPROVAL_DAY",dualActualViewingAt(cutoff-1).disposition().name());
        assertEquals("AFTER_SIGNING_APPROVAL_DAY_ANOMALY",dualActualViewingAt(cutoff).disposition().name());
        assertEquals("AFTER_SIGNING_APPROVAL_DAY_ANOMALY",directCheck(11,5,cutoff,tempGrant).disposition().name());
        long termination=jdbc.queryForObject("SELECT terminated_ms FROM listing_transfer_termination",Long.class);
        assertEquals(com.bkanent.common.rag.RagErrorCode.SOURCE_VERSION_CONFLICT,
                assertThrows(com.bkanent.common.rag.RagException.class,()->dualActualViewingAt(termination)).code());
        assertEquals(com.bkanent.common.rag.RagErrorCode.SOURCE_VERSION_CONFLICT,
                assertThrows(com.bkanent.common.rag.RagException.class,()->directCheck(11,5,termination,tempGrant)).code());
        signing.perform(appointment(11,18,5,"before-relist",plannedAt,APPOINTMENT)).andExpect(status().isConflict());
        temporary.perform(temporaryAppointment(11,buyer,5,"temp-before-relist","123",tempRights)).andExpect(status().isConflict());
        signing.perform(signedFor("listing-master-service",new byte[0],sourceRights,own,source,false,"123",HttpMethod.GET,query))
                .andExpect(status().isConflict());
        temporary.perform(signedAs(new byte[0],tempRights,own,tempSource,false,"123",HttpMethod.GET))
                .andExpect(status().isConflict());
        var ids=Map.of("BROKER",41L,"STORE",8L,"COMPANY",100L);
        var delisted=accepted(registrationMvc.perform(signed(json.writeValueAsBytes(Map.of("expectedVersion",5,
                "requestId","sales12-offline","reason","重新挂牌核验")),List.of(OWN),ids,"/listings/11/delist",false))
                .andExpect(status().isOk()).andReturn());
        String apps="/listings/11/listing-applications";
        var application=accepted(registrationMvc.perform(signed(json.writeValueAsBytes(Map.of("requestId","sales12-relist",
                "expectedVersion",6,"expectedDelistRecordId",delisted.path("delistRecordId").asLong())),
                List.of(OWN,READ,"customer.read"),ids,apps,false)).andExpect(status().isOk()).andReturn());
        assertEquals("RELIST",application.path("type").asText());
        signing.perform(appointment(11,18,6,"submitted-only",plannedAt,APPOINTMENT)).andExpect(status().isConflict());
        reviewScopes.setGrants(List.of(new com.bkanent.listing.config.ListingApplicationReviewScopeProperties.ScopeGrant(
                456,11,123L,null,true)));
        String review=apps+"/"+application.path("applicationId").asText()+"/review";
        var reviewed=accepted(registrationMvc.perform(signedAs(json.writeValueAsBytes(Map.of("requestId","sales12-review",
                "expectedSubmittedVersion",6,"decision","APPROVE")),List.of("listing.application.review"),
                Map.of("COMPANY",100L),review,false,"456",HttpMethod.POST)).andExpect(status().isOk()).andReturn());
        assertEquals("APPROVED",reviewed.path("applicationStatus").asText());
        signing.perform(signedFor("listing-master-service",new byte[0],sourceRights,own,source,false,"123",HttpMethod.GET,query))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.listingVersion").value("7"));
        temporary.perform(signedAs(new byte[0],tempRights,own,tempSource,false,"123",HttpMethod.GET))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.listingVersion").value("7"));
        signing.perform(appointment(11,18,7,"formal-after-relist",plannedAt,APPOINTMENT)).andExpect(status().isOk());
        temporary.perform(temporaryAppointment(11,buyer,7,"temp-after-relist","123",tempRights)).andExpect(status().isOk());
        assertEquals(List.of(11L),buyerIds());
        Thread.sleep(5);
        long newAt=System.currentTimeMillis()-1;
        assertEquals("ON_SALE_AT_CHECK",dualActualViewingAt(newAt).disposition().name());
        assertEquals("ON_SALE_AT_CHECK",directCheck(11,7,newAt,tempGrant).disposition().name());
        assertEquals("RELISTED_GAP_VIEWING",dualActualViewingAt(termination).disposition().name());
        assertEquals("RELISTED_GAP_VIEWING",directCheck(11,7,termination,tempGrant).disposition().name());
        assertEquals("AFTER_SIGNING_APPROVAL_DAY_ANOMALY",dualActualViewingAt(cutoff).disposition().name());
        assertEquals("AFTER_SIGNING_APPROVAL_DAY_ANOMALY",directCheck(11,7,cutoff,tempGrant).disposition().name());
        assertEquals(1,value("SELECT COUNT(*) FROM listing_viewing_appointment"));
        assertEquals(1,value("SELECT COUNT(*) FROM listing_temporary_viewing_appointment"));
        // 相同挂牌但复挂牌审核早于终止时，旧批准不能证明当前可约。
        var genuineReviewAt=jdbc.queryForObject("SELECT decided_at FROM listing_application_review WHERE review_id=?",
                java.sql.Timestamp.class,reviewed.path("reviewId").asText());
        jdbc.update("UPDATE listing_application_review SET decided_at=? WHERE review_id=?",
                java.sql.Timestamp.from(Instant.now().minusSeconds(3600)),reviewed.path("reviewId").asText());
        signing.perform(appointment(11,18,7,"stale-relist",plannedAt,APPOINTMENT)).andExpect(status().isConflict());
        temporary.perform(temporaryAppointment(11,buyer,7,"stale-relist-temp","123",tempRights)).andExpect(status().isConflict());
        assertTrue(buyerIds().isEmpty());
        assertEquals(com.bkanent.common.rag.RagErrorCode.SOURCE_VERSION_CONFLICT,
                assertThrows(com.bkanent.common.rag.RagException.class,()->dualActualViewingAt(newAt)).code());
        assertEquals("AFTER_SIGNING_APPROVAL_DAY_ANOMALY",dualActualViewingAt(cutoff).disposition().name());
        assertEquals(1,value("SELECT COUNT(*) FROM listing_viewing_appointment"));
        assertEquals(1,value("SELECT COUNT(*) FROM listing_temporary_viewing_appointment"));
        // 恢复真实复挂牌证据后在同一物理ID完成第二次真实签约；旧间隙及旧次日分类始终独立。
        jdbc.update("UPDATE listing_application_review SET decided_at=? WHERE review_id=?",genuineReviewAt,reviewed.path("reviewId").asText());
        String nextDraft=accepted(signing.perform(request(DRAFT,
                "{\"buyerProfileId\":10,\"expectedVersion\":7,\"requestId\":\"sales25-next-cycle-draft\"}",OPS,"123"))
                .andExpect(status().isOk()).andReturn()).path("draftId").asText();
        var next=accepted(signing.perform(signedSubmission(nextDraft,declaration("sales25-next-cycle-submit","320.25")))
                .andExpect(status().isOk()).andReturn());
        confirmSigning(next,"sales25-next-cycle-approved");
        long secondApproved=jdbc.queryForObject("SELECT approved_ms FROM listing_signing_approval WHERE signing_id=?",Long.class,next.path("signingId").asText());
        assertEquals("RELISTED_GAP_VIEWING",dualActualViewingAt(termination).disposition().name());
        assertEquals("AFTER_SIGNING_APPROVAL_DAY_ANOMALY",dualActualViewingAt(cutoff).disposition().name());
        assertEquals("BEFORE_SIGNING_APPROVAL",dualActualViewingAt(newAt).disposition().name());
        assertEquals("SIGNING_APPROVAL_DAY",dualActualViewingAt(secondApproved).disposition().name());
        assertEquals(2,value("SELECT COUNT(*) FROM listing_signing_approval WHERE listing_id=11"));
        assertEquals(7,value("SELECT version FROM listing_info WHERE id=11"));
        assertTrue(buyerIds().isEmpty());
    }

    @Test
    void appointmentRequiresExactPermissionProofCurrentListingVersionAndFutureTime() throws Exception {
        signing.perform(appointment(11, 18, 5, "permission", plannedAt, List.of(ListingViewingAppointmentRequest.OPERATION)))
                .andExpect(status().isForbidden());
        doThrow(new AuthzException(AuthzErrorCode.PERMISSION_DENIED)).when(viewingSources)
                .verify("other-inquiry", 11, 5, 99, plannedAt.toEpochMilli());
        signing.perform(appointment(11, 99, 5, "other-inquiry", plannedAt, APPOINTMENT)).andExpect(status().isForbidden());
        when(viewingSources.verify("expired", 11, 5, 18, plannedAt.toEpochMilli())).thenReturn(
                new ListingViewingAppointmentSource(1, "bad", "b".repeat(64), Instant.now().getEpochSecond() - 1, 9));
        signing.perform(appointment(11, 18, 5, "expired", plannedAt, APPOINTMENT)).andExpect(status().isUnauthorized());
        signing.perform(appointment(11, 18, 4, "stale-version", plannedAt, APPOINTMENT)).andExpect(status().isConflict());
        signing.perform(appointment(11, 18, 5, "past", plannedAt.minusSeconds(172800), APPOINTMENT))
                .andExpect(status().isBadRequest());
        assertEquals(0, value("SELECT COUNT(*) FROM listing_viewing_appointment"));
    }

    @Test
    void newlyApprovedWhileAppointmentWaitsForListingLockCannotWrite() throws Exception {
        var original = submit("lock-appointment", 9);
        var proofIssued = new java.util.concurrent.CountDownLatch(1);
        when(viewingSources.verify("queue", 11, 5, 18, plannedAt.toEpochMilli())).thenAnswer(call -> {
            proofIssued.countDown();
            return new ListingViewingAppointmentSource(1, "synthetic", "b".repeat(64),
                    Instant.now().getEpochSecond() + 20, 9);
        });
        var executor = Executors.newSingleThreadExecutor();
        try {
            var future = tx.execute(ignored -> {
                jdbc.queryForObject("SELECT id FROM listing_info WHERE id=11 FOR UPDATE", Long.class);
                var pending = executor.submit(() -> signing.perform(appointment(11, 18, 5, "queue", plannedAt, APPOINTMENT))
                        .andReturn().getResponse().getStatus());
                try {
                    assertTrue(proofIssued.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(ex);
                }
                jdbc.update("UPDATE listing_signing_registration SET status='APPROVED' WHERE signing_id=?",
                        original.path("signingId").asText());
                return pending;
            });
            assertEquals(409, future.get(10, TimeUnit.SECONDS));
            assertEquals(0, value("SELECT COUNT(*) FROM listing_viewing_appointment"));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void concurrentIdenticalAppointmentsReturnOneScheduleReceipt() throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        var barrier = new CyclicBarrier(2);
        try {
            java.util.concurrent.Callable<JsonNode> request = () -> {
                barrier.await(5, TimeUnit.SECONDS);
                return accepted(signing.perform(appointment(11, 18, 5, "duplicate", plannedAt, APPOINTMENT))
                        .andExpect(status().isOk()).andReturn());
            };
            var a = pool.submit(request);
            var b = pool.submit(request);
            assertEquals(a.get(12, TimeUnit.SECONDS), b.get(12, TimeUnit.SECONDS));
            assertEquals(1, value("SELECT COUNT(*) FROM listing_viewing_appointment"));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void appointmentHttpUsesSignedCustomerRequestAndRejectsMismatchedReceipt() throws Exception {
        String secret = "test-only-customer-viewing-appointment-proof";
        var client = new ListingViewingAppointmentClient(KEY_ID, secret);
        var rpc = mock(com.bkanent.common.rpc.ListingViewingAppointmentRpcService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(client, "customers", rpc);
        when(rpc.confirmSource(any(), any(), any())).thenAnswer(call -> {
            ListingViewingAppointmentRequest req = call.getArgument(0);
            com.bkanent.common.rag.RagAuthEnvelope envelope = call.getArgument(1);
            com.bkanent.common.authz.AuthzResponse evidence = call.getArgument(2);
            var hash = com.bkanent.common.rag.RagCanonicalHash.requestHash(req);
            com.bkanent.common.rag.RagRequestSigner.verify(envelope, hash, "customer-service", com.bkanent.common.rag.RagOperation.READ,
                    req.requestId(), null, new com.bkanent.common.rag.RagSigningKey(KEY_ID, "listing-master-service", null,
                            java.util.Set.of(com.bkanent.common.rag.RagOperation.READ), secret.getBytes(StandardCharsets.UTF_8)), Instant.now());
            assertEquals("444", envelope.actorId());
            assertEquals(11, req.listingId());
            assertEquals(18, req.inquiryId());
            assertEquals(5, req.expectedListingVersion());
            assertEquals(plannedAt.toEpochMilli(), req.plannedMs());
            assertEquals(com.bkanent.common.authz.AuthzCanonicalHash.signedResponseHash(evidence), req.authorizationEvidenceHash());
            return new ListingViewingAppointmentSource(1, req.requestId(),
                    "wrong-receipt".equals(req.commandId()) ? "a".repeat(64) : hash, envelope.expiresAtEpochSecond(), 9);
        });
        var props = new ListingAuthorizationProperties();
        props.setEnabled(true);
        props.setAuthorityPublicKeys(Map.of(KEY_ID, ServiceIdentityCrypto.encodePublicKey(authority.getPublic())));
        var realHttp = MockMvcBuilders.standaloneSetup(new ListingViewingAppointmentController(
                        new ListingViewingAppointmentService(jdbc, tx.getTransactionManager(), client)))
                .setControllerAdvice(new AuthzRestExceptionHandler()).addFilters(new ListingAuthorizationIngressFilter(props)).build();
        realHttp.perform(appointment(11, 18, 5, "wrong-receipt", plannedAt, APPOINTMENT)).andExpect(status().isServiceUnavailable());
        assertEquals(0, value("SELECT COUNT(*) FROM listing_viewing_appointment"));
        realHttp.perform(appointment(11, 18, 5, "signed-request", plannedAt, APPOINTMENT)).andExpect(status().isOk());
        assertEquals(1, value("SELECT COUNT(*) FROM listing_viewing_appointment"));
    }

    @Test
    void formalAppointmentSourceReturnsExactCurrentVersionOnlyToAuthorizedBrokerAndNeverWrites() throws Exception {
        var rights=List.of(ListingViewingAppointmentRequest.OPERATION,ListingViewingAppointmentRequest.CUSTOMER_OPERATION,
                ListingAppointmentLifecycleService.READ,"listing.read");
        String path="/listings/11/viewing-appointment-source/v1";
        var q=List.of(new com.bkanent.common.authz.RequestBinding.QueryParameter("inquiryId","18"));
        var ids=Map.of("BROKER",41L);
        jdbc.update("UPDATE listing_info SET version=9007199254740993 WHERE id=11");
        signing.perform(signedFor("listing-master-service",new byte[0],rights.subList(0,2),ids,path,false,"123",HttpMethod.GET,q))
                .andExpect(status().isForbidden());
        signing.perform(signedFor("listing-master-service",new byte[0],rights,ids,path,false,"444",HttpMethod.GET,q))
                .andExpect(status().isForbidden());
        verify(viewingSources,never()).verifyEligibility(anyLong(),anyLong());
        when(viewingSources.verifyEligibility(11,18)).thenReturn(new com.bkanent.common.rpc.ListingViewingAppointmentRpcService.Eligibility(
                1,"mock","e".repeat(64),Instant.now().plusSeconds(10).getEpochSecond()));
        var good=signing.perform(signedFor("listing-master-service",new byte[0],rights,ids,path,false,"123",HttpMethod.GET,q))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store")).andReturn();
        var authorized=accepted(good);
        assertEquals("9007199254740993",authorized.path("listingVersion").asText());
        assertTrue(authorized.path("listingVersion").isTextual());
        assertEquals("11",authorized.path("listingId").asText());
        assertEquals("18",authorized.path("inquiryId").asText());
        assertEquals(3,authorized.size(),"不得泄露挂牌业主、客户或签约时间");
        when(viewingSources.verifyEligibility(11,18)).thenAnswer(req->{
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive(), "客户来源核验不占用房源锁");
            jdbc.update("UPDATE listing_info SET version=9007199254740994 WHERE id=11");
            return new com.bkanent.common.rpc.ListingViewingAppointmentRpcService.Eligibility(
                    1,"mock","f".repeat(64),Instant.now().plusSeconds(10).getEpochSecond());
        });
        signing.perform(signedFor("listing-master-service",new byte[0],rights,ids,path,false,"123",HttpMethod.GET,q))
                .andExpect(status().isConflict());
        jdbc.update("UPDATE listing_info SET status='SOLD' WHERE id=11");
        signing.perform(signedFor("listing-master-service",new byte[0],rights,ids,path,false,"123",HttpMethod.GET,q))
                .andExpect(status().isConflict());
        verify(viewingSources,times(2)).verifyEligibility(11,18);
        assertEquals(0,value("SELECT COUNT(*) FROM listing_viewing_appointment"));
        assertEquals(0,value("SELECT COUNT(*) FROM listing_viewing_appointment_cancellation"));
    }

    @Test
    void formalAppointmentOwnDayTicketRollsBackAndNeverBackfillsAnOriginalReplay() throws Exception {
        var migration=Path.of("..","sql","migrations","20261215_listing_viewing_appointment_day_store_origin.sql");
        jdbc.execute(Files.readString(migration).replace(" CHARACTER SET ascii COLLATE ascii_bin","")
                .replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci",""));
        var appointment=new ListingViewingAppointmentService(jdbc,tx.getTransactionManager(),viewingSources);
        var props=new ListingAuthorizationProperties();
        props.setEnabled(true);
        props.setAuthorityPublicKeys(Map.of(KEY_ID,ServiceIdentityCrypto.encodePublicKey(authority.getPublic())));
        var http=MockMvcBuilders.standaloneSetup(new ListingViewingAppointmentController(appointment))
                .setControllerAdvice(new AuthzRestExceptionHandler()).addFilters(new ListingAuthorizationIngressFilter(props)).build();
        var who=Map.of("BROKER",54L,"COMPANY",100L,"STORE",1882L,"ORG_STORE",882L);
        String path="/listings/11/viewing-appointments";
        var payload=Map.of("expectedListingVersion",5,"inquiryId",18,"plannedAt",plannedAt.toString(),"requestId","old-formal");
        byte[] original=json.writeValueAsBytes(payload);
        var legacy=accepted(http.perform(signedAs(original,APPOINTMENT,who,path,false,"444",HttpMethod.POST)).andReturn());

        var keygen=java.security.KeyPairGenerator.getInstance("Ed25519");
        var client=keygen.generateKeyPair();
        var signer=keygen.generateKeyPair();
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        appointment.setDayStore(new com.bkanent.listing.service.ListingViewingAppointmentDayStoreProvenance(jdbc,
                (target,binding,digest,ingress,proof) -> {
                    assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                    assertEquals(18,target.inquiry());
                    assertEquals(plannedAt.toEpochMilli(),target.plannedMs());
                    assertTrue(target.customerEvidenceHash().matches("[a-f0-9]{64}"));
                    var now=Instant.ofEpochSecond(proof.issuedAtEpochSecond());
                    calls.incrementAndGet();
                    return com.bkanent.common.authz.ListingViewingAppointmentDayStoreReceipt.issue(target,ingress,binding,proof,
                            444,100,54,ListingRegistrationDayStoreReceipt.businessDate(now),
                            new ListingRegistrationDayStoreReceipt.Store(71,881,1881,9),
                            new ListingRegistrationDayStoreReceipt.Store(72,882,1882,4),now,now.plusSeconds(5).getEpochSecond(),
                            "receipt",signer.getPrivate());
                },"listing",client.getPrivate(),Map.of("receipt",signer.getPublic()),java.time.Clock.systemUTC()));
        assertEquals(legacy,accepted(http.perform(signedAs(original,APPOINTMENT,who,path,false,"444",HttpMethod.POST)).andReturn()));
        assertEquals(0,calls.get());
        byte[] next=json.writeValueAsBytes(Map.of("expectedListingVersion",5,"inquiryId",18,
                "plannedAt",plannedAt.toString(),"requestId","new-formal"));
        jdbc.execute("ALTER TABLE listing_viewing_appointment_day_store_origin ADD CONSTRAINT fixture_no_day_origin CHECK (company_id<>100)");
        assertThrows(Exception.class,()->http.perform(signedAs(next,APPOINTMENT,who,path,false,"444",HttpMethod.POST)));
        assertEquals(1,value("SELECT COUNT(*) FROM listing_viewing_appointment"));
        assertEquals(0,value("SELECT COUNT(*) FROM listing_viewing_appointment_day_store_origin"));
        jdbc.execute("ALTER TABLE listing_viewing_appointment_day_store_origin DROP CONSTRAINT fixture_no_day_origin");
        var receipt=accepted(http.perform(signedAs(next,APPOINTMENT,who,path,false,"444",HttpMethod.POST)).andReturn());
        assertEquals(receipt,accepted(http.perform(signedAs(next,APPOINTMENT,who,path,false,"444",HttpMethod.POST)).andReturn()));
        assertEquals(2,calls.get());
        byte[] changed=json.writeValueAsBytes(Map.of("expectedListingVersion",5,"inquiryId",18,
                "plannedAt",plannedAt.plusSeconds(60).toString(),"requestId","new-formal"));
        http.perform(signedAs(changed,APPOINTMENT,who,path,false,"444",HttpMethod.POST)).andExpect(status().isConflict());
        http.perform(signedAs(next,List.of(ListingViewingAppointmentRequest.OPERATION),who,path,false,"444",HttpMethod.POST))
                .andExpect(status().isForbidden());
        assertEquals(2,calls.get());
        assertEquals(2,value("SELECT COUNT(*) FROM listing_viewing_appointment"));
        assertEquals(1,value("""
                SELECT COUNT(*) FROM listing_viewing_appointment_day_store_origin o
                JOIN listing_viewing_appointment a ON a.appointment_id=o.appointment_id AND a.inquiry_id=o.inquiry_id AND a.planned_ms=o.planned_ms
                WHERE o.listing_version=a.listing_version AND o.actor_user_id=a.actor_user_id
                    AND o.attributed_store_business_id=1881 AND o.current_store_business_id=1882 AND o.command_id='new-formal'
                """));
        assertEquals(0,value("SELECT COUNT(*) FROM listing_temporary_viewing_appointment"));
        assertEquals(0,count("registration"));
    }

    @Test
    void temporaryAppointmentUsesItsOwnSignedCustomerProofAndApprovalGate() throws Exception {
        insert(12);
        String secret = "synthetic-only-for-temporary-appointment-proofs";
        var client = new com.bkanent.listing.customer.ListingTemporaryAppointmentClient(KEY_ID, secret);
        var provider = mock(com.bkanent.common.rpc.ListingTemporaryAppointmentRpcService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(client, "customers", provider);
        var temporaryRef = java.util.UUID.fromString("12222222-2222-4222-8222-222222222222");
        when(provider.confirmSource(any(), any(), any())).thenAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            com.bkanent.common.rag.ListingTemporaryAppointmentRequest req = call.getArgument(0);
            com.bkanent.common.rag.RagAuthEnvelope envelope = call.getArgument(1);
            com.bkanent.common.authz.AuthzResponse evidence = call.getArgument(2);
            String hash = com.bkanent.common.rag.RagCanonicalHash.requestHash(req);
            com.bkanent.common.rag.RagRequestSigner.verify(envelope, hash, "customer-service",
                    com.bkanent.common.rag.RagOperation.READ, req.requestId(), null,
                    new com.bkanent.common.rag.RagSigningKey(KEY_ID, "listing-master-service", null,
                            java.util.Set.of(com.bkanent.common.rag.RagOperation.READ), secret.getBytes(StandardCharsets.UTF_8)), Instant.now());
            assertEquals(com.bkanent.common.authz.AuthzCanonicalHash.signedResponseHash(evidence), req.authorizationEvidenceHash());
            assertEquals(plannedAt.toEpochMilli(), req.plannedMs());
            assertEquals(temporaryRef.toString(), req.temporaryBuyerRef());
            return new com.bkanent.common.rpc.ListingTemporaryAppointmentRpcService.Proof(1, req.requestId(),
                    "wrong-receipt".equals(req.commandId()) ? "a".repeat(64) : hash, envelope.expiresAtEpochSecond());
        });
        var auth = viewingAuthority();
        auth.setEnabled(true);
        var http = MockMvcBuilders.standaloneSetup(new com.bkanent.listing.controller.ListingTemporaryAppointmentController(
                        new com.bkanent.listing.service.ListingTemporaryAppointmentService(jdbc, tx.getTransactionManager(), client)),
                        appointmentLifecycle())
                .setControllerAdvice(new AuthzRestExceptionHandler())
                .addFilters(new ListingAuthorizationIngressFilter(auth)).build();
        var ops = List.of(ListingViewingAppointmentRequest.OPERATION,
                com.bkanent.common.rag.ListingTemporaryAppointmentRequest.CUSTOMER_OPERATION, "customer.read", "listing.read");
        String source = "/listings/11/temporary-viewing-appointment-source/v1";
        var viewingOps = List.of(VIEWING_WRITE, "customer.temporary-buyer.read.own", "listing.read");
        var found = accepted(http.perform(signedAs(new byte[0], ops, Map.of("BROKER", 41L), source, false, "123", HttpMethod.GET))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store")).andReturn());
        assertEquals(json.readTree("{\"listingId\":\"11\",\"listingVersion\":\"5\"}"), found);
        http.perform(signedAs(new byte[0], ops, Map.of("BROKER", 41L), source, false, "444", HttpMethod.GET))
                .andExpect(status().isForbidden());
        http.perform(signedAs(new byte[0], APPOINTMENT, Map.of("BROKER", 41L), source, false, "123", HttpMethod.GET))
                .andExpect(status().isForbidden());
        http.perform(signedAs(new byte[0], viewingOps, Map.of("BROKER", 41L), source, false, "123", HttpMethod.GET))
                .andExpect(status().isForbidden());
        assertEquals(0, value("SELECT COUNT(*) FROM listing_temporary_viewing_appointment"));
        verifyNoInteractions(provider);

        var original = submit("temp-appointment-signing", 9);
        http.perform(temporaryAppointment(11, temporaryRef, 5, "no-temp-right", "123", APPOINTMENT))
                .andExpect(status().isForbidden());
        http.perform(temporaryAppointment(11, temporaryRef, 5, "listing-not-owned", "444", ops))
                .andExpect(status().isForbidden());
        http.perform(temporaryAppointment(11, temporaryRef, 5, "wrong-receipt", "123", ops))
                .andExpect(status().isServiceUnavailable());
        http.perform(temporaryAppointment(11, temporaryRef, 4, "stale", "123", ops))
                .andExpect(status().isConflict());
        assertEquals(0, value("SELECT COUNT(*) FROM listing_temporary_viewing_appointment"));
        var created = accepted(http.perform(temporaryAppointment(11, temporaryRef, 5, "temp-plan", "123", ops))
                .andExpect(status().isOk()).andReturn());
        assertEquals("SCHEDULED", created.path("originalStatus").asText());
        assertEquals(temporaryRef.toString(), created.path("temporaryBuyerRef").asText());

        approvalTime = plannedAt;
        confirmSigning(original, "temp-appointment-approval");
        http.perform(signedAs(new byte[0], ops, Map.of("BROKER", 41L), source, false, "123", HttpMethod.GET))
                .andExpect(status().isConflict());
        var actualSource = "/listings/11/temporary-actual-viewing-source/v1";
        registrationMvc.perform(signedAs(new byte[0], viewingOps, Map.of("BROKER", 41L), actualSource, false, "123", HttpMethod.GET))
                .andExpect(status().isOk());
        var recovered = accepted(http.perform(temporaryAppointment(11, temporaryRef, 5, "temp-plan", "123", ops))
                .andExpect(status().isOk()).andReturn());
        assertEquals(created, recovered);
        http.perform(temporaryAppointment(11, temporaryRef, 5, "new-after-approval", "123", ops))
                .andExpect(status().isConflict());
        http.perform(temporaryAppointment(12, temporaryRef, 5, "temp-plan", "123", ops))
                .andExpect(status().isConflict());
        http.perform(temporaryAppointment(12, temporaryRef, 5, "other-listing", "123", ops))
                .andExpect(status().isOk());
        jdbc.update("UPDATE listing_info SET status='SOLD' WHERE id=12");
        http.perform(signedAs(new byte[0], ops, Map.of("BROKER", 41L),
                "/listings/12/temporary-viewing-appointment-source/v1", false, "123", HttpMethod.GET))
                .andExpect(status().isConflict());
        jdbc.update("UPDATE listing_info SET status='ON_SALE' WHERE id=12");
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var gate = new java.util.concurrent.CyclicBarrier(2);
            java.util.concurrent.Callable<String> click = () -> {
                var request = temporaryAppointment(12, temporaryRef, 5, "temp-plan-race", "123", ops);
                gate.await(5, java.util.concurrent.TimeUnit.SECONDS);
                return accepted(http.perform(request).andExpect(status().isOk()).andReturn()).path("appointmentId").asText();
            };
            var first = pool.submit(click);
            var second = pool.submit(click);
            assertEquals(first.get(10, java.util.concurrent.TimeUnit.SECONDS), second.get(10, java.util.concurrent.TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        assertEquals(3, value("SELECT COUNT(*) FROM listing_temporary_viewing_appointment"));
        assertEquals(0, value("SELECT COUNT(*) FROM listing_viewing_appointment"));
        String id = created.path("appointmentId").asText();
        String path = "/listings/11/temporary-viewing-appointments/" + id;
        var rights = List.of("listing.read", ListingAppointmentLifecycleService.READ, ListingAppointmentLifecycleService.CANCEL);
        var state = accepted(http.perform(lifecycleRequest(path, null, null, "123", 41L, rights))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store")).andReturn());
        assertEquals("SCHEDULED", state.path("status").asText());
        http.perform(lifecycleRequest(path, "missing-permission", "changed plans", "123", 41L, ops))
                .andExpect(status().isForbidden());
        http.perform(lifecycleRequest(path, "wrong-broker", "changed plans", "123", 54L, rights))
                .andExpect(status().isForbidden());
        http.perform(lifecycleRequest(path, "wrong-user", "changed plans", "444", 41L,
                        List.of("listing.read.all", ListingAppointmentLifecycleService.CANCEL)))
                .andExpect(status().isForbidden());
        http.perform(lifecycleRequest(path.replace("/11/", "/12/"), null, null, "123", 41L, rights))
                .andExpect(status().isForbidden());
        http.perform(lifecycleRequest(path.replace("temporary-viewing", "viewing"), null, null, "123", 41L, rights))
                .andExpect(status().isForbidden());
        var cancelled = concurrentAppointmentCancellation(http, path, rights, "123", 41L);
        assertEquals("CANCELLED", cancelled.path("originalStatus").asText());
        assertEquals(created, accepted(http.perform(temporaryAppointment(11, temporaryRef, 5, "temp-plan", "123", ops))
                .andExpect(status().isOk()).andReturn()));
        var fresh = accepted(http.perform(lifecycleRequest(path, null, null, "123", 41L, rights))
                .andExpect(status().isOk()).andReturn());
        assertEquals("CANCELLED", fresh.path("status").asText());
        assertEquals(state.path("plannedAt"), fresh.path("plannedAt"));
        assertEquals(state.path("createdAt"), fresh.path("createdAt"));
        assertEquals(cancelled.path("cancelledAt"), fresh.path("cancelledAt"));
        http.perform(lifecycleRequest(path, "cancel-race", "different reason", "123", 41L, rights))
                .andExpect(status().isConflict());
        http.perform(lifecycleRequest(path, "new-request", "changed plans", "123", 41L, rights))
                .andExpect(status().isConflict());
        assertEquals(1, value("SELECT COUNT(*) FROM listing_viewing_appointment_cancellation WHERE reason='changed plans'"));
        assertEquals(2, value("SELECT COUNT(*) FROM listing_temporary_viewing_appointment WHERE status='SCHEDULED'"));
        assertEquals(1, count("primary_hold"));
        assertEquals(1, count("approval"));
        assertEquals(0, value("SELECT COUNT(*) FROM listing_transfer_completion"));
        // 主位缺失的旧审批仍是阻断事实，预约发现不能回退到公开在售。
        assertEquals(1, jdbc.update("DELETE FROM listing_signing_primary_hold WHERE listing_id=11"));
        http.perform(signedAs(new byte[0], ops, Map.of("BROKER", 41L), source, false, "123", HttpMethod.GET))
                .andExpect(status().isConflict());
        assertEquals(3, value("SELECT COUNT(*) FROM listing_temporary_viewing_appointment"));
    }

    @Test
    void formalCancellationDoesNotAffectAnotherSourceOrAppointmentAndCannotReuseRequestAcrossTargets() throws Exception {
        String a = java.util.UUID.randomUUID().toString();
        String b = java.util.UUID.randomUUID().toString();
        for (String id : List.of(a, b)) {
            jdbc.update("INSERT INTO listing_viewing_appointment VALUES (?,?,?,?,?,?,?,?,?,?,?,'SCHEDULED')",
                    id, 11, 5, 901, 9, 123, 41, "formal-" + id, new byte[32], 300, 100);
        }
        jdbc.update("INSERT INTO listing_temporary_viewing_appointment VALUES (?,?,?,?,?,?,?,?,?,?,'SCHEDULED')",
                a, 11, 5, b, 123, 41, "temp-" + a, new byte[32], 300, 100);
        var rights = List.of("listing.read", ListingAppointmentLifecycleService.READ, ListingAppointmentLifecycleService.CANCEL);
        String base = "/listings/11/viewing-appointments/";
        var first = accepted(signing.perform(lifecycleRequest(base + a, "formal-cancel", "changed plans", "123", 41L, rights))
                .andExpect(status().isOk()).andReturn());
        assertEquals("FORMAL", first.path("source").asText());
        assertEquals(first, accepted(signing.perform(lifecycleRequest(base + a, "formal-cancel", "changed plans", "123", 41L, rights))
                .andExpect(status().isOk()).andReturn()));
        signing.perform(lifecycleRequest(base + b, "formal-cancel", "changed plans", "123", 41L, rights))
                .andExpect(status().isConflict());
        signing.perform(lifecycleRequest("/listings/11/temporary-viewing-appointments/" + a,
                        "formal-cancel", "changed plans", "123", 41L, rights)).andExpect(status().isConflict());
        assertEquals(1, value("SELECT COUNT(*) FROM listing_temporary_viewing_appointment WHERE status='SCHEDULED'"));
        assertEquals(1, value("SELECT COUNT(*) FROM listing_viewing_appointment WHERE status='SCHEDULED'"));
        assertEquals(1, value("SELECT COUNT(*) FROM listing_viewing_appointment_cancellation"));
    }

    @Test
    void temporaryAppointmentHistoryFiltersBeforePagingAndKeepsOriginalCancellation() throws Exception {
        insert(12);
        insert(13);
        String buyer = "10000000-0000-4000-8000-000000000001";
        String latest = "90000000-0000-4000-8000-000000000001";
        String earlier = "80000000-0000-4000-8000-000000000001";
        historyAppointment(latest, buyer, 11, 123, 41, 100);
        historyAppointment(earlier, buyer, 12, 123, 41, 100);
        historyAppointment("a0000000-0000-4000-8000-000000000001", buyer, 13, 123, 41, 200);
        jdbc.update("UPDATE listing_info SET owner_user_id=444 WHERE id=13");
        historyAppointment("b0000000-0000-4000-8000-000000000001", buyer, 11, 555, 41, 200);
        historyAppointment("c0000000-0000-4000-8000-000000000001", buyer, 11, 123, 54, 200);
        var rights = List.of("listing.read", ListingAppointmentLifecycleService.READ);
        var write = List.of("listing.read", ListingAppointmentLifecycleService.CANCEL);
        var receipt = accepted(signing.perform(lifecycleRequest("/listings/11/temporary-viewing-appointments/" + latest,
                "history-cancel", "changed plan", "123", 41L, write)).andExpect(status().isOk()).andReturn());
        var first = accepted(signing.perform(historyQuery(buyer, "123", 41L, rights, "1", ""))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store")).andReturn());
        assertEquals(1, first.path("items").size());
        var item = first.path("items").get(0);
        assertEquals(latest, item.path("appointmentId").asText());
        assertEquals("CANCELLED", item.path("status").asText());
        assertEquals(receipt.path("cancelledAt"), item.path("cancelledAt"));
        assertFalse(first.toString().contains("changed plan"));
        assertEquals("100~" + latest, first.path("nextAfter").asText());
        var second = accepted(signing.perform(historyQuery(buyer, "123", 41L, rights, "1", first.path("nextAfter").asText()))
                .andExpect(status().isOk()).andReturn());
        assertEquals(earlier, second.path("items").get(0).path("appointmentId").asText());
        assertTrue(second.path("nextAfter").isMissingNode() || second.path("nextAfter").isNull());
        signing.perform(historyQuery(buyer, "123", 41L, write, "1", "")).andExpect(status().isForbidden());
        signing.perform(historyQuery(buyer, "123", 41L, rights, "26", "")).andExpect(status().isBadRequest());
        var wide = List.of("listing.read.all", ListingAppointmentLifecycleService.READ);
        var expanded = accepted(signing.perform(historyQuery(buyer, "123", 41L, wide, "10", ""))
                .andExpect(status().isOk()).andReturn());
        assertEquals(3, expanded.path("items").size()); // Explicit Listing-wide read is not appointment-wide read.
        jdbc.update("UPDATE listing_info SET owner_user_id=444 WHERE id=12");
        var revoked = accepted(signing.perform(historyQuery(buyer, "123", 41L, rights, "1", first.path("nextAfter").asText()))
                .andExpect(status().isOk()).andReturn());
        assertEquals(0, revoked.path("items").size());
    }

    void seedAppointmentHistoryForRehearsal(String buyerRef) throws Exception {
        jdbc.update("UPDATE listing_info SET owner_user_id=22,broker_id=42 WHERE id IN (11,12)");
        String latest = "90000000-0000-4000-8000-000000000001";
        historyAppointment(latest, buyerRef, 11, 22, 42, 100);
        historyAppointment("80000000-0000-4000-8000-000000000001", buyerRef, 12, 22, 42, 100);
        historyAppointment("70000000-0000-4000-8000-000000000001", buyerRef, 11, 21, 41, 200);
        signing.perform(lifecycleRequest("/listings/11/temporary-viewing-appointments/" + latest,
                "native-history-cancel", "changed plan", "22", 42L,
                List.of("listing.read", ListingAppointmentLifecycleService.CANCEL))).andExpect(status().isOk());
    }

    private void historyAppointment(String id, String buyer, long listing, long actor, long broker, long created) {
        jdbc.update("INSERT INTO listing_temporary_viewing_appointment VALUES (?,?,?,?,?,?,?,?,?,?,'SCHEDULED')",
                id, listing, 5, buyer, actor, broker, "history-" + id, new byte[32], 1000, created);
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder historyQuery(String ref,
            String actor, long broker, List<String> rights, String limit, String after) {
        return signedFor("listing-master-service", new byte[0], rights, Map.of("BROKER", broker),
                "/listings/temporary-buyers/" + ref + "/viewing-appointment-history/v1", false, actor, HttpMethod.GET,
                after.isEmpty() ? List.of(new com.bkanent.common.authz.RequestBinding.QueryParameter("limit", limit))
                        : List.of(new com.bkanent.common.authz.RequestBinding.QueryParameter("limit", limit),
                                  new com.bkanent.common.authz.RequestBinding.QueryParameter("after", after)));
    }

    private ListingAppointmentLifecycleController appointmentLifecycle() {
        return new ListingAppointmentLifecycleController(new ListingAppointmentLifecycleService(jdbc, tx.getTransactionManager()));
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder lifecycleRequest(String path,
            String request, String reason, String actor, long broker, List<String> rights) throws Exception {
        if (request == null) {
            return signedAs(new byte[0], rights, Map.of("BROKER", broker), path, false, actor, HttpMethod.GET);
        }
        return signedAs(json.writeValueAsBytes(Map.of("requestId", request, "reason", reason)),
                rights, Map.of("BROKER", broker), path + "/cancel", false, actor, HttpMethod.POST);
    }

    private JsonNode concurrentAppointmentCancellation(MockMvc http, String path, List<String> rights,
            String actor, long broker) throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        try {
            var gate = new CyclicBarrier(2);
            java.util.concurrent.Callable<JsonNode> click = () -> {
                var request = lifecycleRequest(path, "cancel-race", "changed plans", actor, broker, rights);
                gate.await(5, TimeUnit.SECONDS);
                return accepted(http.perform(request).andExpect(status().isOk()).andReturn());
            };
            var first = pool.submit(click);
            var second = pool.submit(click);
            var receipt = first.get(10, TimeUnit.SECONDS);
            assertEquals(receipt, second.get(10, TimeUnit.SECONDS));
            return receipt;
        } finally {
            pool.shutdownNow();
        }
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder temporaryAppointment(long listing,
            java.util.UUID ref, long version, String id, String actor, List<String> rights) throws Exception {
        byte[] body = json.writeValueAsBytes(Map.of("requestId", id, "temporaryBuyerRef", ref.toString(),
                "expectedListingVersion", version, "plannedAt", plannedAt.toString()));
        return signedAs(body, rights, Map.of("BROKER", 41L), "/listings/" + listing + "/temporary-viewing-appointments",
                false, actor, HttpMethod.POST);
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder appointment(long listing, long inquiry, long version,
            String requestId, Instant when, List<String> ops) throws Exception {
        byte[] body = json.writeValueAsBytes(Map.of("requestId", requestId, "inquiryId", inquiry,
                "expectedListingVersion", version, "plannedAt", when.toString()));
        return signedAs(body, ops, Map.of("BROKER", 54L), "/listings/" + listing + "/viewing-appointments", false, "444", HttpMethod.POST);
    }

    @Test
    void actualApprovalStopsNewRecommendationsAndAppointmentsButLeavesPriorPlansAndListingTruth() throws Exception {
        var original = submit("actual-approval", 9);
        var snapshot = current(original, REVIEW, true, "775");
        assertTrue(buyerIds().contains(11L));
        signing.perform(appointment(11, 18, 5, "planned-before", plannedAt, APPOINTMENT)).andExpect(status().isOk());
        assertFalse(reviewScope.isApprovalEnabled(), "approval starts disabled");
        signing.perform(approve(original, snapshot, "decision", "verified contract", "775", true, APPROVE))
                .andExpect(status().isForbidden());
        reviewScope.setApprovalEnabled(true);
        approvalTime = plannedAt;
        var receipt = accepted(signing.perform(approve(original, snapshot, "decision", "verified contract", "775", true, APPROVE))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store")).andReturn());
        assertEquals("APPROVED", receipt.path("originalStatus").asText());
        assertEquals(2, receipt.path("registrationRevision").asInt());
        assertEquals(1, receipt.path("factsRevision").asInt());
        assertEquals(receipt, accepted(signing.perform(approve(original, snapshot, "decision", "verified contract", "775", true, APPROVE))
                .andExpect(status().isOk()).andReturn()));
        signing.perform(approve(original, snapshot, "decision", "changed reason", "775", true, APPROVE))
                .andExpect(status().isConflict());
        assertEquals("APPROVED", current(original, REVIEW, true, "775").path("status").asText());
        assertTrue(buyerIds().isEmpty());
        try (var ignored = ListingAuthzScopeFixture.open(false,
                List.of("listing.read"), List.of("listing.read"), Map.of("BROKER", 41L))) {
            assertNull(new com.bkanent.listing.tool.ListingTools(management).getListingSummary(11L));
            assertNotNull(management.getListingSummary(11L));
        }
        signing.perform(appointment(11, 18, 5, "planned-after", plannedAt, APPOINTMENT)).andExpect(status().isConflict());
        assertEquals(1, value("SELECT COUNT(*) FROM listing_viewing_appointment WHERE status='SCHEDULED'"));
        assertEquals(1, count("primary_hold"));
        assertEquals(1, count("approval"));
        assertEquals(775, value("SELECT actor_user_id FROM listing_signing_approval"));
        assertEquals("verified contract", jdbc.queryForObject("SELECT reason FROM listing_signing_approval", String.class));
        assertEquals("ON_SALE", jdbc.queryForObject("SELECT status FROM listing_info WHERE id=11", String.class));
        assertEquals(0, value("SELECT COUNT(*) FROM listing_status_record"));
        reviewScope.setGrants(List.of());
        signing.perform(approve(original, snapshot, "decision", "verified contract", "775", true, APPROVE))
                .andExpect(status().isForbidden());
    }

    @Test
    void approvalRequiresExactScopeAndCurrentResubmittedFactsAndListingVersion() throws Exception {
        reviewScope.setApprovalEnabled(true);
        var original = submit("approval-mismatch", 9);
        var v1 = current(original, REVIEW, true, "775");
        signing.perform(approve(original, v1, "read-only", "reason", "775", true, REVIEW)).andExpect(status().isForbidden());
        signing.perform(approve(original, v1, "non-admin", "reason", "775", false, APPROVE)).andExpect(status().isForbidden());
        signing.perform(approve(original, v1, "wrong-scope", "reason", "777", true, APPROVE)).andExpect(status().isForbidden());
        var wrongDigest = (com.fasterxml.jackson.databind.node.ObjectNode) v1.deepCopy();
        wrongDigest.put("versionDigest", "c".repeat(64));
        signing.perform(approve(original, wrongDigest, "wrong-digest", "reason", "775", true, APPROVE)).andExpect(status().isConflict());
        jdbc.update("UPDATE listing_info SET version=6 WHERE id=11");
        var wrongVersion = current(original, REVIEW, true, "775");
        assertFalse(wrongVersion.path("sourceBindingCurrent").asBoolean());
        signing.perform(approve(original, wrongVersion, "out-of-date-listing", "reason", "775", true, APPROVE))
                .andExpect(status().isConflict());
        jdbc.update("UPDATE listing_info SET version=5 WHERE id=11");
        signing.perform(returnRequest(original, "approval-return", 1, "reason", "776", RETURN)).andExpect(status().isOk());
        var returned = current(original, REVIEW, true, "775");
        signing.perform(approve(original, returned, "still-returned", "reason", "775", true, APPROVE)).andExpect(status().isConflict());
        signing.perform(resubmitRequest(original, "approval-correction", 2, "375", "123")).andExpect(status().isOk());
        signing.perform(approve(original, v1, "old-approval", "reason", "775", true, APPROVE)).andExpect(status().isConflict());
        var v3 = current(original, REVIEW, true, "775");
        signing.perform(approve(original, v3, "new-approval", "reason", "775", true, APPROVE)).andExpect(status().isOk());
        assertEquals(3, value("SELECT facts_revision FROM listing_signing_approval"));
        assertEquals(4, value("SELECT registration_revision FROM listing_signing_registration"));
        assertEquals(1, count("primary_hold"));
    }

    @Test
    void approvalAndCancellationRaceAllowsOnlyOneTransitionOnTheOriginalSlot() throws Exception {
        reviewScope.setApprovalEnabled(true);
        var original = submit("approval-race", 9);
        var fresh = current(original, REVIEW, true, "775");
        var pool = Executors.newFixedThreadPool(2);
        var start = new CyclicBarrier(2);
        try {
            var approve = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return signing.perform(approve(original, fresh, "parallel-approve", "reason", "775", true, APPROVE))
                        .andReturn().getResponse().getStatus();
            });
            var cancel = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return signing.perform(cancellationRequest(11, original, "parallel-cancel", 1, "reason", true, "777", CANCEL))
                        .andReturn().getResponse().getStatus();
            });
            int got = approve.get(10, TimeUnit.SECONDS);
            assertEquals(java.util.Set.of(200, 409), java.util.Set.of(got, cancel.get(10, TimeUnit.SECONDS)));
            assertEquals(got == 200 ? 1 : 0, count("approval"));
            assertEquals(got == 200 ? 1 : 0, count("primary_hold"));
            assertEquals(got == 200 ? 0 : 1, count("cancellation"));
            assertEquals(2, value("SELECT registration_revision FROM listing_signing_registration"));
        } finally {
            pool.shutdownNow();
        }
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder approve(JsonNode registration,
            JsonNode snapshot, String id, String reason, String actor, boolean admin, List<String> ops) throws Exception {
        byte[] body = json.writeValueAsBytes(Map.of("requestId", id, "holdId", registration.path("holdId").asText(),
                "expectedRegistrationRevision", snapshot.path("registrationRevision").asLong(),
                "expectedFactsRevision", snapshot.path("factsRevision").asLong(),
                "versionDigest", snapshot.path("versionDigest").asText(), "reason", reason));
        return signedAs(body, ops, Map.of("BROKER", 41L), decisionPath(registration, "approve"), admin, actor, HttpMethod.POST);
    }

    @Test
    void signingApprovalCancelsFollowingShanghaiDayPlansInSameTransactionAndKeepsHistoricalState() throws Exception {
        insert(12);
        var registration = submitForCompany("day-boundary-signing");
        long cutoff = Instant.parse("2026-12-14T16:00:00Z").toEpochMilli();
        approvalTime = Instant.ofEpochMilli(cutoff - 1);
        var today = UUID.randomUUID();
        var exact = UUID.randomUUID();
        var futureTemp = UUID.randomUUID();
        var other = UUID.randomUUID();
        var manual = UUID.randomUUID();
        seedFormalPlan(today, 11, cutoff - 1);
        seedFormalPlan(exact, 11, cutoff);
        seedFormalPlan(manual, 11, cutoff + 2);
        seedFormalPlan(other, 12, cutoff);
        String buyerRef = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO listing_temporary_viewing_appointment VALUES (?,?,?,?,?,?,?,?,?,?,'SCHEDULED')
                """, futureTemp.toString(), 11, 5, buyerRef, 123, 41, "temp-" + futureTemp, new byte[32], cutoff + 1, cutoff - 5000);
        var read = List.of("listing.read", ListingAppointmentLifecycleService.READ);
        var cancel = List.of("listing.read", ListingAppointmentLifecycleService.CANCEL);
        String path = "/listings/11/viewing-appointments/";
        var oldCancel = accepted(signing.perform(lifecycleRequest(path + manual, "manual-before-approval", "合成手工取消",
                "123", 41L, cancel)).andExpect(status().isOk()).andReturn());
        assertEquals("SCHEDULED", accepted(signing.perform(lifecycleRequest(path + exact, null, null, "123", 41L, read))
                .andExpect(status().isOk()).andReturn()).path("status").asText());

        String approvalPath = decisionPath(registration, "approve");
        var current = accepted(signing.perform(signedAs(new byte[0], REVIEW, Map.of(), DRAFT.substring(0, DRAFT.lastIndexOf('/')) + "/registrations/" + registration.path("signingId").asText(),
                true, "775", HttpMethod.GET)).andExpect(status().isOk()).andReturn());
        byte[] decision = json.writeValueAsBytes(Map.of("requestId", "approval-at-shanghai-boundary",
                "holdId", registration.path("holdId").asText(), "expectedRegistrationRevision", 1,
                "expectedFactsRevision", current.path("factsRevision").asLong(), "versionDigest", current.path("versionDigest").asText(),
                "reason", "合成签约批准"));
        reviewScope.setApprovalEnabled(true);
        var approved = accepted(signing.perform(signedAs(decision, APPROVE, Map.of(), approvalPath,
                true, "775", HttpMethod.POST)).andExpect(status().isOk()).andReturn());
        assertEquals(approvalTime, appointmentReceiptTime(approved.path("approvedAt")));
        assertEquals(approved, accepted(signing.perform(signedAs(decision, APPROVE, Map.of(), approvalPath,
                true, "775", HttpMethod.POST)).andExpect(status().isOk()).andReturn()));

        String notices = "/listings/viewing-appointment-cancellation-notices/v1";
        var firstPage = accepted(signing.perform(signedAs(new byte[0], read, Map.of("BROKER", 41L),
                notices, false, "123", HttpMethod.GET).param("limit", "1"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store")).andReturn());
        var firstNotice = firstPage.path("items").get(0);
        assertEquals(futureTemp.toString(), firstNotice.path("appointmentId").asText());
        assertEquals("SIGNING_APPROVED_NEXT_DAY", firstNotice.path("reasonCode").asText());
        assertEquals(approvalTime, appointmentReceiptTime(firstNotice.path("cancelledAt")));
        assertFalse(firstNotice.has("approvalId"));
        assertFalse(firstNotice.has("recipientUserId"));
        var secondPage = accepted(signing.perform(signedAs(new byte[0], read, Map.of("BROKER", 41L),
                notices, false, "123", HttpMethod.GET).param("limit", "1").param("after", firstPage.path("nextAfter").asText()))
                .andExpect(status().isOk()).andReturn());
        assertEquals(exact.toString(), secondPage.path("items").get(0).path("appointmentId").asText());
        assertTrue(secondPage.path("nextAfter").isNull());
        var differentActor = accepted(signing.perform(signedAs(new byte[0], List.of("listing.read.all", ListingAppointmentLifecycleService.READ),
                Map.of("BROKER", 41L), notices, false, "456", HttpMethod.GET)).andExpect(status().isOk()).andReturn());
        assertEquals(0, differentActor.path("items").size());
        var differentBroker = accepted(signing.perform(signedAs(new byte[0], List.of("listing.read.all", ListingAppointmentLifecycleService.READ),
                Map.of("BROKER", 42L), notices, false, "123", HttpMethod.GET)).andExpect(status().isOk()).andReturn());
        assertEquals(0, differentBroker.path("items").size());
        signing.perform(signedAs(new byte[0], List.of("listing.read"), Map.of("BROKER", 41L),
                notices, false, "123", HttpMethod.GET)).andExpect(status().isForbidden());
        signing.perform(signedAs(new byte[0], read, Map.of("BROKER", 41L),
                notices, false, "123", HttpMethod.GET).param("after", "invalid"))
                .andExpect(status().isBadRequest());
        jdbc.update("UPDATE listing_info SET owner_user_id=456 WHERE id=11");
        var noLongerVisible = accepted(signing.perform(signedAs(new byte[0], read, Map.of("BROKER", 41L),
                notices, false, "123", HttpMethod.GET)).andExpect(status().isOk()).andReturn());
        assertEquals(0, noLongerVisible.path("items").size());
        jdbc.update("UPDATE listing_info SET owner_user_id=123 WHERE id=11");
        assertEquals(firstPage, accepted(signing.perform(signedAs(new byte[0], read, Map.of("BROKER", 41L),
                notices, false, "123", HttpMethod.GET).param("limit", "1"))
                .andExpect(status().isOk()).andReturn()));

        var preserved = accepted(signing.perform(lifecycleRequest(path + today, null, null, "123", 41L, read))
                .andExpect(status().isOk()).andReturn());
        assertEquals("SCHEDULED", preserved.path("status").asText());
        assertTrue(preserved.path("cancelledAt").isNull());
        var autoFormal = accepted(signing.perform(lifecycleRequest(path + exact, null, null, "123", 41L, read))
                .andExpect(status().isOk()).andReturn());
        assertEquals("CANCELLED", autoFormal.path("status").asText());
        assertEquals(approvalTime, appointmentReceiptTime(autoFormal.path("cancelledAt")));
        var autoTemp = accepted(signing.perform(lifecycleRequest("/listings/11/temporary-viewing-appointments/" + futureTemp,
                null, null, "123", 41L, read)).andExpect(status().isOk()).andReturn());
        assertEquals("CANCELLED", autoTemp.path("status").asText());
        assertEquals(approvalTime, appointmentReceiptTime(autoTemp.path("cancelledAt")));
        var otherPlan = accepted(signing.perform(lifecycleRequest("/listings/12/viewing-appointments/" + other,
                null, null, "123", 41L, read)).andExpect(status().isOk()).andReturn());
        assertEquals("SCHEDULED", otherPlan.path("status").asText());
        var manualPlan = accepted(signing.perform(lifecycleRequest(path + manual, null, null, "123", 41L, read))
                .andExpect(status().isOk()).andReturn());
        assertEquals(oldCancel.path("cancelledAt"), manualPlan.path("cancelledAt"));
        assertEquals(oldCancel, accepted(signing.perform(lifecycleRequest(path + manual, "manual-before-approval", "合成手工取消",
                "123", 41L, cancel)).andExpect(status().isOk()).andReturn()));
        assertEquals(2, jdbc.queryForObject("""
                SELECT COUNT(*) FROM listing_signing_appointment_cancellation
                WHERE approval_id=? AND listing_id=11 AND cutoff_ms=? AND appointment_actor_user_id=123 AND broker_id=41
                    AND notice_status='PENDING'
                """, Long.class, approved.path("approvalId").asText(), cutoff));
        var receiptMigration = Path.of("..", "sql", "migrations", "20261215_listing_appointment_notice_receipt.sql");
        var receiptDdl = Files.readString(receiptMigration).replace(",\n    ADD CONSTRAINT",
                ";\nALTER TABLE listing_signing_appointment_cancellation ADD CONSTRAINT");
        new ResourceDatabasePopulator(new org.springframework.core.io.ByteArrayResource(
                receiptDdl.getBytes(StandardCharsets.UTF_8))).execute(jdbc.getDataSource());
        var key = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var delivered = new java.util.HashMap<String, Long>();
        var calls = new java.util.ArrayList<String>();
        var worker = new com.bkanent.listing.service.ListingAppointmentNoticeDispatcher(jdbc, java.time.Clock.systemUTC(),
                "fixture-listing-notice", key.getPrivate(), permit -> {
                    assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
                    com.bkanent.common.rpc.AuthorizedNotificationPermitSignature.verify(permit, key.getPublic());
                    assertTrue(permit.matchesListingAppointmentCancellationScope());
                    assertEquals(123L, permit.recipientUserId());
                    calls.add(permit.idempotencyKey());
                    long inbox = delivered.computeIfAbsent(permit.idempotencyKey(), ignored -> 800L + delivered.size());
                    // 模拟收件箱已落账但首次回包丢失；不能提前标记，次轮用原键找回。
                    if (permit.idempotencyKey().contains(exact.toString()) && java.util.Collections.frequency(calls, permit.idempotencyKey()) == 1) {
                        throw new IllegalStateException("fixture lost receipt");
                    }
                    return inbox;
                });
        jdbc.update("UPDATE listing_temporary_viewing_appointment SET broker_id=999 WHERE appointment_id=?", futureTemp.toString());
        worker.dispatchPending();
        assertEquals(1, calls.size());
        assertEquals(0, value("SELECT COUNT(*) FROM listing_signing_appointment_cancellation WHERE notice_status='DELIVERED'"));
        jdbc.update("UPDATE listing_temporary_viewing_appointment SET broker_id=41 WHERE appointment_id=?", futureTemp.toString());
        worker.dispatchPending();
        worker.dispatchPending();
        assertEquals(3, calls.size());
        assertEquals(calls.get(0), calls.get(1));
        assertEquals(2, delivered.size());
        assertEquals(2, value("SELECT COUNT(*) FROM listing_signing_appointment_cancellation WHERE notice_status='DELIVERED' AND notice_receipt_id IS NOT NULL"));
        assertEquals(0, value("SELECT COUNT(*) FROM listing_signing_appointment_cancellation WHERE appointment_id='"+manual+"'"));
        assertEquals(1, value("SELECT COUNT(*) FROM listing_viewing_appointment_cancellation"));
        assertEquals(1, count("approval"));
        assertEquals(5, value("SELECT version FROM listing_info WHERE id=11"));
        assertEquals("ON_SALE", jdbc.queryForObject("SELECT status FROM listing_info WHERE id=11", String.class));
        assertEquals(0, value("SELECT COUNT(*) FROM listing_transfer_completion"));
    }

    @Test
    void appointmentEvidenceFailureRollsBackSigningApprovalAndLeavesPlanScheduled() throws Exception {
        var registration = submitForCompany("appointment-atomic-rollback");
        long cutoff = Instant.parse("2026-12-14T16:00:00Z").toEpochMilli();
        approvalTime = Instant.ofEpochMilli(cutoff - 1);
        UUID plan = UUID.randomUUID();
        seedFormalPlan(plan, 11, cutoff);
        jdbc.execute("ALTER TABLE listing_signing_appointment_cancellation ADD CONSTRAINT deny_pending_test CHECK (notice_status='DELIVERED')");
        assertThrows(jakarta.servlet.ServletException.class, () -> confirmSigning(registration, "appointment-rollback"));
        assertEquals(0, count("approval"));
        assertEquals("PENDING_REVIEW", jdbc.queryForObject("SELECT status FROM listing_signing_registration", String.class));
        assertEquals("SCHEDULED", jdbc.queryForObject("SELECT status FROM listing_viewing_appointment WHERE appointment_id=?",
                String.class, plan.toString()));
        assertEquals(0, value("SELECT COUNT(*) FROM listing_signing_appointment_cancellation"));
    }

    private static Instant appointmentReceiptTime(JsonNode time) {
        return time.isNumber() ? Instant.ofEpochMilli(time.decimalValue().movePointRight(3).longValueExact())
                : Instant.parse(time.asText());
    }

    private void seedFormalPlan(UUID id, long listing, long plannedMs) {
        jdbc.update("""
                INSERT INTO listing_viewing_appointment VALUES (?,?,?,?,?,?,?,?,?,?,?,'SCHEDULED')
                """, id.toString(), listing, 5, 901, 9, 123, 41, "formal-" + id,
                new byte[32], plannedMs, plannedMs - 5000);
    }

    @Test
    void companySigningQueueApprovesWithoutPerListingGrantAndRejectsOtherScopes() throws Exception {
        var ownerIdentity = Map.of("BROKER", 41L, "STORE", 81L, "COMPANY", 101L);
        String draftId = draft("company-signing-draft", 9);
        var registration = accepted(signing.perform(signedAs(
                declaration("company-signing", "320.25").getBytes(StandardCharsets.UTF_8), OPS,
                ownerIdentity, DRAFT + "/" + draftId + "/submit", false, "123", HttpMethod.POST))
                .andExpect(status().isOk()).andReturn());
        assertEquals(101, value("SELECT registered_company_id FROM listing_signing_registration"));
        String route = "/listings/signing-review/queue";
        var reviewer = Map.of("STORE", 82L, "COMPANY", 101L);
        var otherCompany = Map.of("STORE", 91L, "COMPANY", 102L);
        reviewScope.setGrants(List.of());
        signing.perform(signedAs(new byte[0], REVIEW, reviewer, route, false, "775", HttpMethod.GET))
                .andExpect(status().isForbidden());
        reviewScope.setQueueCompanyIds(java.util.Set.of(101L, 102L));
        var queue = accepted(signing.perform(signedAs(new byte[0], REVIEW, reviewer, route, false, "775", HttpMethod.GET))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store")).andReturn());
        assertEquals(registration.path("signingId"), queue.at("/items/0/signingId"));
        assertFalse(queue.toString().contains("evidenceNote"));
        signing.perform(signedAs(new byte[0], TRANSFER_REVIEW, reviewer, route, false, "774", HttpMethod.GET))
                .andExpect(status().isForbidden());
        for (var check : List.of(Map.entry("123", ownerIdentity), Map.entry("775", otherCompany))) {
            var empty = accepted(signing.perform(signedAs(new byte[0], REVIEW, check.getValue(), route, false, check.getKey(), HttpMethod.GET))
                    .andExpect(status().isOk()).andReturn());
            assertEquals(0, empty.path("items").size());
        }
        String detail = DRAFT.substring(0, DRAFT.lastIndexOf('/')) + "/registrations/" + registration.path("signingId").asText();
        signing.perform(signedAs(new byte[0], REVIEW, otherCompany, detail, false, "775", HttpMethod.GET)).andExpect(status().isForbidden());
        var snapshot = accepted(signing.perform(signedAs(new byte[0], REVIEW, reviewer, detail, false, "775", HttpMethod.GET))
                .andExpect(status().isOk()).andReturn());
        byte[] body = json.writeValueAsBytes(Map.of("requestId", "company-signing-approval", "holdId", registration.path("holdId").asText(),
                "expectedRegistrationRevision", snapshot.path("registrationRevision").asLong(),
                "expectedFactsRevision", snapshot.path("factsRevision").asLong(),
                "versionDigest", snapshot.path("versionDigest").asText(), "reason", "synthetic decision"));
        String approve = decisionPath(registration, "approve");
        signing.perform(signedAs(body, APPROVE, reviewer, approve, false, "775", HttpMethod.POST)).andExpect(status().isForbidden());
        reviewScope.setApprovalEnabled(true);
        signing.perform(signedAs(body, APPROVE, otherCompany, approve, false, "775", HttpMethod.POST)).andExpect(status().isForbidden());
        signing.perform(signedAs(body, APPROVE, ownerIdentity, approve, false, "123", HttpMethod.POST)).andExpect(status().isForbidden());
        signing.perform(signedAs(body, REVIEW, reviewer, approve, false, "775", HttpMethod.POST)).andExpect(status().isForbidden());
        var decision = accepted(signing.perform(signedAs(body, APPROVE, reviewer, approve, false, "775", HttpMethod.POST))
                .andExpect(status().isOk()).andReturn());
        assertEquals("APPROVED", decision.path("originalStatus").asText());
        assertEquals(decision, accepted(signing.perform(signedAs(body, APPROVE, reviewer, approve, false, "775", HttpMethod.POST))
                .andExpect(status().isOk()).andReturn()));
        assertEquals(0, accepted(signing.perform(signedAs(new byte[0], REVIEW, reviewer, route, false, "775", HttpMethod.GET))
                .andExpect(status().isOk()).andReturn()).path("items").size());
        reviewScope.setQueueCompanyIds(java.util.Set.of(102L));
        signing.perform(signedAs(body, APPROVE, reviewer, approve, false, "775", HttpMethod.POST)).andExpect(status().isForbidden());
        assertEquals(1, value("SELECT COUNT(*) FROM listing_signing_approval"));
    }

    @Test
    void companySigningReturnKeepsHoldAndOnlyCorrectedVersionReentersQueue() throws Exception {
        var original = submitForCompany("company-return");
        var reviewer = Map.of("COMPANY", 101L, "STORE", 82L);
        var ops = List.of(REVIEW.get(0), RETURN.get(0));
        returnScope.setGrants(List.of());
        signing.perform(companyDecision(original, "return", "blocked", 1, ops, reviewer, "775"))
                .andExpect(status().isForbidden());
        reviewScope.setQueueCompanyIds(java.util.Set.of(101L, 102L));
        String detail = decisionPath(original, "return").replaceFirst("/return$", "");
        for (var check : List.of(Map.entry(REVIEW, false), Map.entry(APPROVE, false), Map.entry(ops, true))) {
            var detailView = accepted(signing.perform(signedAs(new byte[0], check.getKey(), reviewer, detail,
                    false, "775", HttpMethod.GET)).andExpect(status().isOk())
                    .andExpect(header().string("Cache-Control", "no-store")).andReturn());
            assertEquals(check.getValue(), detailView.path("canReturn").booleanValue());
        }
        signing.perform(signedAs(new byte[0], ops, Map.of("COMPANY", 102L), detail, false, "775", HttpMethod.GET))
                .andExpect(status().isForbidden());
        var ownerView = accepted(signing.perform(signedAs(new byte[0], List.of(OPS.get(0), RETURN.get(0)),
                Map.of("COMPANY", 101L, "BROKER", 41L), detail, false, "123", HttpMethod.GET))
                .andExpect(status().isOk()).andReturn());
        assertFalse(ownerView.path("canReturn").booleanValue());
        assertEquals(0, value("SELECT COUNT(*) FROM listing_signing_revision"));

        signing.perform(companyDecision(original, "return", "wrong-company", 1, ops, Map.of("COMPANY", 102L), "775"))
                .andExpect(status().isForbidden());
        signing.perform(companyDecision(original, "return", "self", 1, ops, reviewer, "123"))
                .andExpect(status().isForbidden());
        signing.perform(companyDecision(original, "return", "missing-read", 1, RETURN, reviewer, "775"))
                .andExpect(status().isForbidden());
        signing.perform(companyDecision(original, "return", "wrong-action", 1, APPROVE, reviewer, "775"))
                .andExpect(status().isForbidden());
        var result = accepted(signing.perform(companyDecision(original, "return", "original-return", 1, ops, reviewer, "775"))
                .andExpect(status().isOk()).andReturn());
        assertEquals(2, result.path("registrationRevision").asInt());
        var returnedDetail = accepted(signing.perform(signedAs(new byte[0], ops, reviewer, detail, false, "775",
                HttpMethod.GET)).andExpect(status().isOk()).andReturn());
        assertFalse(returnedDetail.path("canReturn").booleanValue());
        assertEquals(original.path("holdId").asText(), jdbc.queryForObject("SELECT hold_id FROM listing_signing_primary_hold", String.class));
        assertEquals(0, companySigningQueue(reviewer).size());
        signing.perform(resubmitRequest(original, "corrected", 2, "330.25", "123")).andExpect(status().isOk());
        assertEquals(3, companySigningQueue(reviewer).get(0).path("registrationRevision").asInt());
        var correctedDetail = accepted(signing.perform(signedAs(new byte[0], ops, reviewer, detail, false, "775",
                HttpMethod.GET)).andExpect(status().isOk()).andReturn());
        assertEquals(3, correctedDetail.path("registrationRevision").asInt());
        assertTrue(correctedDetail.path("canReturn").booleanValue());
        signing.perform(companyDecision(original, "return", "stale", 1, ops, reviewer, "775")).andExpect(status().isConflict());
        assertEquals(result, accepted(signing.perform(companyDecision(original, "return", "original-return", 1, ops, reviewer, "775"))
                .andExpect(status().isOk()).andReturn()));
        reviewScope.setQueueCompanyIds(java.util.Set.of(102L));
        signing.perform(companyDecision(original, "return", "original-return", 1, ops, reviewer, "775"))
                .andExpect(status().isForbidden());
    }

    @Test
    void companySigningCancellationReleasesOnlyItsOwnHoldAndChecksReplayScope() throws Exception {
        var terms=installOldReportTables();installSalesEvents(terms);
        var original = submitForCompany("company-cancel");
        var reviewer = Map.of("COMPANY", 101L, "STORE", 82L);
        var ops = List.of(REVIEW.get(0), CANCEL.get(0));
        reviewScope.setQueueCompanyIds(java.util.Set.of(101L, 102L));
        cancelScope.setGrants(List.of());
        signing.perform(companyDecision(original, "cancel", "other-company", 1, ops, Map.of("COMPANY", 102L), "775"))
                .andExpect(status().isForbidden());
        signing.perform(companyDecision(original, "cancel", "self", 1, ops, reviewer, "123"))
                .andExpect(status().isForbidden());
        signing.perform(companyDecision(original, "cancel", "no-cancel", 1, APPROVE, reviewer, "775"))
                .andExpect(status().isForbidden());
        signing.perform(companyDecision(original, "cancel", "stale", 2, ops, reviewer, "775"))
                .andExpect(status().isConflict());
        var receipt = accepted(signing.perform(companyDecision(original, "cancel", "original-cancel", 1, ops, reviewer, "775"))
                .andExpect(status().isOk()).andReturn());
        assertEquals(original.path("holdId"), receipt.path("releasedHoldId"));
        assertEquals(0, count("primary_hold"));
        assertEquals(0, companySigningQueue(reviewer).size());
        var next = submitForCompany("company-next");
        assertEquals(next.path("signingId"), companySigningQueue(reviewer).get(0).path("signingId"));
        assertEquals(receipt, accepted(signing.perform(companyDecision(original, "cancel", "original-cancel", 1, ops, reviewer, "775"))
                .andExpect(status().isOk()).andReturn()));
        signing.perform(companyDecision(original, "cancel", "original-cancel", 1, REVIEW, reviewer, "775"))
                .andExpect(status().isForbidden());
        jdbc.update("UPDATE listing_info SET owner_customer_id=10001 WHERE id=11");
        signing.perform(companyDecision(original, "cancel", "original-cancel", 1, ops, reviewer, "775"))
                .andExpect(status().isForbidden());
        assertEquals(next.path("holdId").asText(), jdbc.queryForObject("SELECT hold_id FROM listing_signing_primary_hold", String.class));
        assertEquals(1, count("cancellation"));
        var facts=reportFacts(terms,"2026-12",Scope.COMPANY,800,101,null,null,null,List.of());
        assertEquals(2,facts.facts().size());
        var cancelled=facts.facts().stream().filter(f->f.dealId().equals(original.path("signingId").asText())).findFirst().orElseThrow();
        var current=facts.facts().stream().filter(f->f.dealId().equals(next.path("signingId").asText())).findFirst().orElseThrow();
        assertEquals("CANCELLED",cancelled.endKind());assertEquals(receipt.path("cancellationId").asText(),cancelled.endRef());
        assertEquals("NONE",current.endKind());assertTrue(current.signingFactKnown());assertTrue(current.completionFactKnown());
        assertEquals(1L,salesEvents().stream().filter(e->e.kind()==com.bkanent.common.sales.SalesBusinessEvent.Kind.CANCELLED).count());
    }

    private com.bkanent.listing.service.ListingCommissionTerms installOldReportTables() throws Exception {
        installSingleSubmissionStore();
        new ResourceDatabasePopulator(new FileSystemResource(Path.of("../sql/migrations/20261228_listing_commission_terms.sql")),
                new FileSystemResource(Path.of("../sql/migrations/20261228_listing_commission_ledger.sql")),
                new FileSystemResource(Path.of("../sql/migrations/20261229_listing_commission_refunds.sql"))).execute(jdbc.getDataSource());
        return new com.bkanent.listing.service.ListingCommissionTerms(jdbc);
    }

    private JsonNode submitForCompany(String seed) throws Exception {
        String id = draft(seed + "-draft", 9);
        var identity = Map.of("BROKER", 41L, "STORE", 81L, "COMPANY", 101L);
        return accepted(signing.perform(signedAs(declaration(seed, "320.25").getBytes(StandardCharsets.UTF_8),
                OPS, identity, DRAFT + "/" + id + "/submit", false, "123", HttpMethod.POST))
                .andExpect(status().isOk()).andReturn());
    }

    private JsonNode companySigningQueue(Map<String, Long> reviewer) throws Exception {
        return accepted(signing.perform(signedAs(new byte[0], REVIEW, reviewer, "/listings/signing-review/queue",
                false, "775", HttpMethod.GET)).andExpect(status().isOk()).andReturn()).path("items");
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder companyDecision(JsonNode registration,
            String action, String key, long revision, List<String> ops, Map<String, Long> identity, String actor) throws Exception {
        byte[] body = json.writeValueAsBytes(Map.of("requestId", key, "holdId", registration.path("holdId").asText(),
                "expectedRegistrationRevision", revision, "reason", "synthetic decision"));
        return signedAs(body, ops, identity, decisionPath(registration, action), false, actor, HttpMethod.POST);
    }

    @Test
    void companyTransferQueueReadsOnlyLatestPendingMaterialWithoutGrantingDecisions() throws Exception {
        var registration = submitForCompany("company-transfer");
        var reviewer = Map.of("COMPANY", 101L, "STORE", 82L);
        var other = Map.of("COMPANY", 102L, "STORE", 91L);
        var route = "/listings/transfer-review/queue";
        var detail = decisionPath(registration, "transfer-review/current");
        signing.perform(signedAs(new byte[0], TRANSFER_REVIEW, reviewer, route, false, "774", HttpMethod.GET))
                .andExpect(status().isForbidden());
        transferScope.setQueueCompanyIds(java.util.Set.of(101L, 102L));
        assertEquals(0, companyTransferQueue(reviewer, "774").path("items").size());
        var approval = confirmSigning(registration, "company-transfer-signing-approved");
        assertEquals(0, companyTransferQueue(reviewer, "774").path("items").size());
        var first = accepted(signing.perform(transfer(registration, approval, "company-transfer-v1", 0, "synthetic first", "",
                        "2026-12-02T09:00:00Z", "123", TRANSFER)).andExpect(status().isOk()).andReturn());
        var page = companyTransferQueue(reviewer, "774");
        assertEquals(first.path("submissionId"), page.at("/items/0/submissionId"));
        assertFalse(page.toString().contains("synthetic first"));
        assertEquals(0, companyTransferQueue(other, "774").path("items").size());
        assertEquals(0, companyTransferQueue(reviewer, "123").path("items").size());
        for (var operations : List.of(REVIEW, APPROVE, List.of("listing.application.review"), TRANSFER)) {
            signing.perform(signedAs(new byte[0], operations, reviewer, route, false, "774", HttpMethod.GET))
                    .andExpect(status().isForbidden());
        }
        signing.perform(signedAs(new byte[0], TRANSFER_REVIEW, other, detail, false, "774", HttpMethod.GET))
                .andExpect(status().isForbidden());
        signing.perform(signedAs(new byte[0], TRANSFER_REVIEW, reviewer, detail, false, "123", HttpMethod.GET))
                .andExpect(status().isForbidden());
        var current = accepted(signing.perform(signedAs(new byte[0], TRANSFER_REVIEW, reviewer, detail, false, "774", HttpMethod.GET))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store")).andReturn());
        assertEquals(first.path("submissionId"), current.path("submissionId"));
        assertEquals("synthetic first", current.path("evidenceNote").asText());
        transferScope.setCompletionEnabled(true);
        signing.perform(companyTransferDecision(registration, current, "not-authorized", reviewer, "774", TRANSFER_REVIEW, "confirm"))
                .andExpect(status().isForbidden());
        assertEquals(0, completionCount());
        transferScope.setGrants(List.of(new ListingTransferReviewScopeProperties.Grant(
                774, 11, java.util.UUID.fromString(registration.path("signingId").asText()), 123L, null)));
        transferScope.setReturnEnabled(true);
        signing.perform(transfer(registration, approval, "fake-correction", 1, "synthetic edit", "supplement",
                "2026-12-02T10:00:00Z", "123", TRANSFER, UUID.randomUUID().toString())).andExpect(status().isConflict());
        var returned = accepted(signing.perform(returnTransfer(registration, current, "company-transfer-return",
                "supplement", "774", true, TRANSFER_RETURN)).andExpect(status().isOk()).andReturn());
        String originalReturnId = returned.path("returnId").asText();
        var returnedCurrent = accepted(signing.perform(currentTransfer(registration, "123", TRANSFER))
                .andExpect(status().isOk()).andReturn());
        assertTrue(returnedCurrent.path("canCorrectReturnedMaterial").booleanValue());
        assertEquals(originalReturnId, returnedCurrent.at("/returnDetails/returnId").asText());
        signing.perform(transfer(registration, approval, "missing-return", 1, "synthetic replacement", "supplement",
                "2026-12-02T10:00:00Z", "123", TRANSFER, null, true)).andExpect(status().isBadRequest());
        signing.perform(transfer(registration, approval, "wrong-route", 1, "synthetic replacement", "supplement",
                "2026-12-02T10:00:00Z", "123", TRANSFER, originalReturnId, false)).andExpect(status().isBadRequest());

        assertEquals(0, companyTransferQueue(reviewer, "774").path("items").size());
        signing.perform(signedAs(new byte[0], TRANSFER_REVIEW, reviewer, detail, false, "774", HttpMethod.GET))
                .andExpect(status().isForbidden());
        signing.perform(transfer(registration, approval, "other-return", 1, "synthetic replacement", "supplement",
                "2026-12-02T10:00:00Z", "123", TRANSFER, UUID.randomUUID().toString())).andExpect(status().isConflict());
        var correction = "company-transfer-v2";
        var second = accepted(signing.perform(transfer(registration, approval, correction, 1, "synthetic replacement",
                        "supplement", "2026-12-02T10:00:00Z", "123", TRANSFER, originalReturnId))
                .andExpect(status().isOk()).andReturn());
        assertEquals(second, accepted(signing.perform(transfer(registration, approval, correction, 1,
                "synthetic replacement", "supplement", "2026-12-02T10:00:00Z", "123", TRANSFER, originalReturnId))
                .andExpect(status().isOk()).andReturn()));
        signing.perform(transfer(registration, approval, correction, 1, "synthetic replacement", "supplement",
                "2026-12-02T10:00:00Z", "123", TRANSFER)).andExpect(status().isConflict());
        signing.perform(transfer(registration, approval, correction, 1, "synthetic replacement", "supplement",
                "2026-12-02T10:00:00Z", "123", TRANSFER, UUID.randomUUID().toString())).andExpect(status().isConflict());
        signing.perform(transfer(registration, approval, "obsolete-return", 2, "synthetic replacement", "supplement",
                "2026-12-02T10:00:00Z", "123", TRANSFER, originalReturnId)).andExpect(status().isConflict());
        var correctedCurrent = accepted(signing.perform(currentTransfer(registration, "123", TRANSFER))
                .andExpect(status().isOk()).andReturn());
        assertTrue(correctedCurrent.path("canCorrectReturnedMaterial").isBoolean());
        assertFalse(correctedCurrent.path("canCorrectReturnedMaterial").booleanValue());
        assertEquals(2, value("SELECT COUNT(*) FROM listing_transfer_submission"));
        assertEquals(1, value("SELECT COUNT(*) FROM listing_transfer_return"));
        assertEquals(second.path("submissionId"), companyTransferQueue(reviewer, "774").at("/items/0/submissionId"));
        assertEquals(2, companyTransferQueue(reviewer, "774").at("/items/0/evidenceRevision").asInt());
        signing.perform(signedFor("listing-master-service", new byte[0], TRANSFER_REVIEW, reviewer, route, false, "774", HttpMethod.GET,
                        List.of(new com.bkanent.common.authz.RequestBinding.QueryParameter("after", first.path("submissionId").asText()))))
                .andExpect(status().isForbidden());
        signing.perform(completeTransfer(registration, transferReview(registration), "company-transfer-confirm",
                        "synthetic", "774", true, TRANSFER_CONFIRM)).andExpect(status().isOk());
        assertEquals(0, companyTransferQueue(reviewer, "774").path("items").size());
        assertEquals(1, completionCount());
        transferScope.setQueueCompanyIds(java.util.Set.of(102L));
        signing.perform(signedAs(new byte[0], TRANSFER_REVIEW, reviewer, route, false, "774", HttpMethod.GET))
                .andExpect(status().isForbidden());
    }

    @Test
    void companyTransferConfirmationReturnsOriginalReceiptAndRechecksScope() throws Exception {
        var registration = submitForCompany("company-transfer-confirmation");
        var company = Map.of("COMPANY", 101L);
        var other = Map.of("COMPANY", 102L);
        transferScope.setQueueCompanyIds(java.util.Set.of(101L, 102L));
        String detail = decisionPath(registration, "transfer-review/current");
        String receiptPath = decisionPath(registration, "transfer-review/completion");
        var approval = confirmSigning(registration, "company-confirm-signing");
        signing.perform(signedAs(new byte[0], TRANSFER_REVIEW, company, receiptPath, false, "774", HttpMethod.GET))
                .andExpect(status().isNotFound());
        signing.perform(transfer(registration, approval, "company-confirm-old", 0, "synthetic original", "",
                "2026-12-02T09:00:00Z", "123", TRANSFER)).andExpect(status().isOk());
        var old = accepted(signing.perform(signedAs(new byte[0], TRANSFER_REVIEW, company, detail, false, "774", HttpMethod.GET))
                .andExpect(status().isOk()).andReturn());
        signing.perform(transfer(registration, approval, "company-confirm-new", 1, "synthetic update", "new material",
                "2026-12-02T10:00:00Z", "123", TRANSFER)).andExpect(status().isOk());
        var current = accepted(signing.perform(signedAs(new byte[0], TRANSFER_REVIEW, company, detail, false, "774", HttpMethod.GET))
                .andExpect(status().isOk()).andReturn());
        signing.perform(companyTransferDecision(registration, current, "disabled", company, "774", TRANSFER_CONFIRM, "confirm"))
                .andExpect(status().isForbidden());
        transferScope.setCompletionEnabled(true);
        for (var operations : List.of(TRANSFER_REVIEW, APPROVE)) {
            signing.perform(companyTransferDecision(registration, current, "wrong-action", company, "774", operations, "confirm"))
                    .andExpect(status().isForbidden());
        }
        signing.perform(companyTransferDecision(registration, current, "wrong-company", other, "774", TRANSFER_CONFIRM, "confirm"))
                .andExpect(status().isForbidden());
        signing.perform(companyTransferDecision(registration, current, "self", company, "123", TRANSFER_CONFIRM, "confirm"))
                .andExpect(status().isForbidden());
        signing.perform(companyTransferDecision(registration, old, "stale", company, "774", TRANSFER_CONFIRM, "confirm"))
                .andExpect(status().isConflict());
        var wrongDigest = ((com.fasterxml.jackson.databind.node.ObjectNode) current.deepCopy()).put("contentDigest", "a".repeat(64));
        signing.perform(companyTransferDecision(registration, wrongDigest, "wrong-digest", company, "774", TRANSFER_CONFIRM, "confirm"))
                .andExpect(status().isConflict());
        transferScope.setReturnEnabled(true);
        signing.perform(companyTransferDecision(registration, current, "not-return", company, "774", TRANSFER_CONFIRM, "return"))
                .andExpect(status().isForbidden());

        var barrier = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        JsonNode receipt;
        try {
            java.util.concurrent.Callable<JsonNode> confirm = () -> {
                barrier.await(5, TimeUnit.SECONDS);
                return accepted(signing.perform(companyTransferDecision(registration, current, "finish-once", company, "774",
                        TRANSFER_CONFIRM, "confirm")).andExpect(status().isOk()).andReturn());
            };
            var a = pool.submit(confirm);
            var b = pool.submit(confirm);
            receipt = a.get(12, TimeUnit.SECONDS);
            assertEquals(receipt, b.get(12, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        assertEquals("TRANSFER_COMPLETED", receipt.path("originalStatus").asText());
        assertEquals(1, completionCount());
        transferScope.setTerminationEnabled(true);
        signing.perform(companyTermination(registration, approval, "already-completed", company, "774", TERMINATE))
                .andExpect(status().isConflict());
        assertEquals(1, count("primary_hold"));
        assertEquals("ON_SALE", jdbc.queryForObject("SELECT status FROM listing_info WHERE id=11", String.class));
        assertEquals(0, companyTransferQueue(company, "774").path("items").size());
        signing.perform(companyTransferDecision(registration, current, "different-request", company, "774", TRANSFER_CONFIRM, "confirm"))
                .andExpect(status().isConflict());
        transferScope.setCompletionEnabled(false);
        assertEquals(receipt, accepted(signing.perform(signedAs(new byte[0], TRANSFER_REVIEW, company, receiptPath, false, "774", HttpMethod.GET))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store")).andReturn()));
        signing.perform(signedAs(new byte[0], TRANSFER_REVIEW, other, receiptPath, false, "774", HttpMethod.GET))
                .andExpect(status().isForbidden());
        transferScope.setCompletionEnabled(true);
        transferScope.setQueueCompanyIds(java.util.Set.of(102L));
        signing.perform(companyTransferDecision(registration, current, "finish-once", company, "774", TRANSFER_CONFIRM, "confirm"))
                .andExpect(status().isForbidden());
        signing.perform(signedAs(new byte[0], TRANSFER_REVIEW, company, receiptPath, false, "774", HttpMethod.GET))
                .andExpect(status().isForbidden());
        assertEquals(1, completionCount());
    }

    @Test
    void companyTransferReturnKeepsPrimaryHoldAndDoesNotReturnLaterSupplementOnReplay() throws Exception {
        var registration = submitForCompany("company-transfer-return");
        var reviewer = Map.of("COMPANY", 101L, "STORE", 82L);
        var other = Map.of("COMPANY", 102L);
        transferScope.setQueueCompanyIds(java.util.Set.of(101L, 102L));
        String detail = decisionPath(registration, "transfer-review/current");
        var approval = confirmSigning(registration, "company-return-signing");
        signing.perform(transfer(registration, approval, "company-return-original", 0, "synthetic note", "",
                "2026-12-02T09:00:00Z", "123", TRANSFER)).andExpect(status().isOk());
        var current = accepted(signing.perform(signedAs(new byte[0], TRANSFER_REVIEW, reviewer, detail, false, "774", HttpMethod.GET))
                .andExpect(status().isOk()).andReturn());
        signing.perform(companyTransferDecision(registration, current, "disabled", reviewer, "774", TRANSFER_RETURN, "return"))
                .andExpect(status().isForbidden());
        var disabledDetail = accepted(signing.perform(signedAs(new byte[0], TRANSFER_RETURN,
                reviewer, detail, false, "774", HttpMethod.GET)).andExpect(status().isOk()).andReturn());
        assertTrue(disabledDetail.path("canReturn").isBoolean());
        assertFalse(disabledDetail.path("canReturn").booleanValue());
        transferScope.setReturnEnabled(true);
        for (var actions : List.of(TRANSFER_REVIEW, TRANSFER_CONFIRM, TRANSFER_RETURN)) {
            var capability = accepted(signing.perform(signedAs(new byte[0], actions, reviewer, detail,
                    false, "774", HttpMethod.GET)).andExpect(status().isOk()).andReturn());
            assertEquals(actions.equals(TRANSFER_RETURN), capability.path("canReturn").booleanValue());
        }
        signing.perform(signedAs(new byte[0], TRANSFER_RETURN, other, detail, false, "774", HttpMethod.GET))
                .andExpect(status().isForbidden());
        signing.perform(signedAs(new byte[0], TRANSFER_RETURN, reviewer, detail, false, "123", HttpMethod.GET))
                .andExpect(status().isForbidden());
        assertEquals(0, value("SELECT COUNT(*) FROM listing_transfer_return"));
        for (var actions : List.of(TRANSFER_CONFIRM, TRANSFER_REVIEW, APPROVE)) {
            signing.perform(companyTransferDecision(registration, current, "not-returner", reviewer, "774", actions, "return"))
                    .andExpect(status().isForbidden());
        }
        signing.perform(companyTransferDecision(registration, current, "other-company", other, "774", TRANSFER_RETURN, "return"))
                .andExpect(status().isForbidden());
        signing.perform(companyTransferDecision(registration, current, "self", reviewer, "123", TRANSFER_RETURN, "return"))
                .andExpect(status().isForbidden());
        var wrongDigest = ((com.fasterxml.jackson.databind.node.ObjectNode) current.deepCopy()).put("contentDigest", "a".repeat(64));
        signing.perform(companyTransferDecision(registration, wrongDigest, "wrong-digest", reviewer, "774", TRANSFER_RETURN, "return"))
                .andExpect(status().isConflict());
        var receipt = accepted(signing.perform(companyTransferDecision(registration, current, "send-back", reviewer, "774", TRANSFER_RETURN,
                "return")).andExpect(status().isOk()).andReturn());
        assertEquals("RETURNED", receipt.path("originalStatus").asText());
        assertEquals(current.path("submissionId"), receipt.path("submissionId"));
        assertEquals(0, companyTransferQueue(reviewer, "774").path("items").size());
        var brokerView = accepted(signing.perform(currentTransfer(registration, "123", TRANSFER)).andExpect(status().isOk()).andReturn());
        assertEquals("RETURNED", brokerView.path("status").asText());
        assertFalse(brokerView.path("canReturn").booleanValue());
        signing.perform(signedAs(new byte[0], TRANSFER_RETURN, reviewer, detail, false, "774", HttpMethod.GET))
                .andExpect(status().isForbidden());
        assertEquals(receipt.path("returnId"), brokerView.at("/returnDetails/returnId"));
        assertEquals(approval.path("holdId").asText(), jdbc.queryForObject("SELECT hold_id FROM listing_signing_primary_hold", String.class));
        var supplement = accepted(signing.perform(transfer(registration, approval, "company-return-supplement", 1, "synthetic supplement",
                "corrected", "2026-12-02T10:00:00Z", "123", TRANSFER)).andExpect(status().isOk()).andReturn());
        assertEquals(supplement.path("submissionId"), companyTransferQueue(reviewer, "774").at("/items/0/submissionId"));
        assertEquals(2, companyTransferQueue(reviewer, "774").at("/items/0/evidenceRevision").asInt());
        var revised = accepted(signing.perform(signedAs(new byte[0], TRANSFER_RETURN, reviewer, detail,
                false, "774", HttpMethod.GET)).andExpect(status().isOk()).andReturn());
        assertTrue(revised.path("canReturn").booleanValue());
        assertEquals(supplement.path("submissionId"), revised.path("submissionId"));
        signing.perform(companyTransferDecision(registration, current, "stale-new-key", reviewer, "774", TRANSFER_RETURN, "return"))
                .andExpect(status().isConflict());
        assertEquals(receipt, accepted(signing.perform(companyTransferDecision(registration, current, "send-back", reviewer, "774",
                TRANSFER_RETURN, "return")).andExpect(status().isOk()).andReturn()));
        assertEquals(supplement.path("submissionId"), companyTransferQueue(reviewer, "774").at("/items/0/submissionId"));
        transferScope.setQueueCompanyIds(java.util.Set.of(102L));
        signing.perform(companyTransferDecision(registration, current, "send-back", reviewer, "774", TRANSFER_RETURN, "return"))
                .andExpect(status().isForbidden());
        assertEquals(1, value("SELECT COUNT(*) FROM listing_transfer_return"));
        assertEquals(2, value("SELECT COUNT(*) FROM listing_transfer_submission"));
        assertEquals(0, completionCount());
    }

    @Test
    void companyTransferTerminationReplaysOnlyItsHistoryAndLeavesNewHoldIntact() throws Exception {
        var registration = submitForCompany("company-end");
        var company = Map.of("COMPANY", 101L, "STORE", 82L);
        var other = Map.of("COMPANY", 102L);
        transferScope.setQueueCompanyIds(java.util.Set.of(101L, 102L));
        var approval = confirmSigning(registration, "company-end-approval");
        signing.perform(transfer(registration, approval, "company-end-material", 0, "synthetic retained", "",
                "2026-12-02T09:00:00Z", "123", TRANSFER)).andExpect(status().isOk());
        signing.perform(companyTermination(registration, approval, "disabled", company, "774", TERMINATE))
                .andExpect(status().isForbidden());
        transferScope.setTerminationEnabled(true);
        for (var operations : List.of(TRANSFER_REVIEW, TRANSFER_CONFIRM, TRANSFER_RETURN, APPROVE)) {
            signing.perform(companyTermination(registration, approval, "wrong-action", company, "774", operations))
                    .andExpect(status().isForbidden());
        }
        signing.perform(companyTermination(registration, approval, "other-company", other, "774", TERMINATE))
                .andExpect(status().isForbidden());
        signing.perform(companyTermination(registration, approval, "self", company, "123", TERMINATE))
                .andExpect(status().isForbidden());
        var wrong = ((com.fasterxml.jackson.databind.node.ObjectNode) approval.deepCopy()).put("holdId", WRONG);
        signing.perform(companyTermination(registration, wrong, "wrong-hold", company, "774", TERMINATE))
                .andExpect(status().isConflict());
        var receipt = accepted(signing.perform(companyTermination(registration, approval, "end-original", company, "774", TERMINATE))
                .andExpect(status().isOk()).andReturn());
        assertEquals("TERMINATED_BEFORE_COMPLETION", receipt.path("originalStatus").asText());
        assertEquals(approval.path("holdId"), receipt.path("releasedHoldId"));
        assertEquals(0, count("primary_hold"));
        assertEquals(0, companyTransferQueue(company, "774").path("items").size());
        assertEquals(1, value("SELECT COUNT(*) FROM listing_signing_approval"));
        assertEquals(1, value("SELECT COUNT(*) FROM listing_transfer_submission"));
        assertEquals(0, completionCount());
        var next = submitForCompany("company-end-next");
        assertEquals(receipt, accepted(signing.perform(companyTermination(registration, approval, "end-original", company, "774", TERMINATE))
                .andExpect(status().isOk()).andReturn()));
        signing.perform(companyTermination(registration, approval, "end-original", company, "775", TERMINATE))
                .andExpect(status().isForbidden());
        signing.perform(companyTermination(registration, approval, "fresh-key", company, "774", TERMINATE))
                .andExpect(status().isConflict());
        signing.perform(companyTermination(next, approval, "end-original", company, "774", TERMINATE))
                .andExpect(status().isForbidden());
        assertEquals(next.path("holdId").asText(), jdbc.queryForObject("SELECT hold_id FROM listing_signing_primary_hold", String.class));
        assertEquals(1, value("SELECT COUNT(*) FROM listing_transfer_termination"));
        transferScope.setQueueCompanyIds(java.util.Set.of(102L));
        signing.perform(companyTermination(registration, approval, "end-original", company, "774", TERMINATE))
                .andExpect(status().isForbidden());
    }

    @Test
    void transferSpecialistScopeExcludesBothParticipantsEvenWithLegacyGrants() throws Exception {
        var registration=submitForCompany("transfer-independent-parties");
        var approval=confirmSigning(registration,"transfer-independent-approved");
        String signingId=registration.path("signingId").asText();
        String collaboration=java.util.UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO listing_signing_collaboration(collaboration_id,listing_id,listing_version,seller_profile_id,
                  seller_user_id,buyer_user_id,seller_broker_id,buyer_broker_id,company_id,request_id,created_ms,expires_ms)
                VALUES (?,11,5,901,123,456,41,42,101,'isolation-participants',100,200)
                """,collaboration);
        jdbc.update("INSERT INTO listing_signing_collaboration_registration VALUES (?,?,1)",collaboration,signingId);
        transferScope.setQueueCompanyIds(java.util.Set.of(101L));
        transferScope.setReturnEnabled(true);
        transferScope.setCompletionEnabled(true);
        transferScope.setTerminationEnabled(true);
        transferScope.setGrants(List.of(new ListingTransferReviewScopeProperties.Grant(123,11,java.util.UUID.fromString(signingId),123L,null),
                new ListingTransferReviewScopeProperties.Grant(456,11,java.util.UUID.fromString(signingId),123L,null)));
        var company=Map.of("COMPANY",101L);
        accepted(signing.perform(transfer(registration,approval,"independent-material",0,"合成材料","",
                "2026-12-02T09:00:00Z","123",TRANSFER)).andReturn());
        String detail=decisionPath(registration,"transfer-review/current");
        var material=accepted(signing.perform(signedAs(new byte[0],TRANSFER_REVIEW,company,detail,false,"774",HttpMethod.GET)).andReturn());
        for (String actor : List.of("123","456")) {
            assertTrue(companyTransferQueue(company,actor).path("items").isEmpty());
            for (boolean legacy : List.of(false,true)) {
                signing.perform(signedAs(new byte[0],TRANSFER_REVIEW,company,detail,legacy,actor,HttpMethod.GET))
                        .andExpect(status().isForbidden());
                signing.perform(signedAs(new byte[0],TRANSFER_REVIEW,company,decisionPath(registration,"transfer-review/completion"),
                        legacy,actor,HttpMethod.GET)).andExpect(status().isForbidden());
                signing.perform(companyTransferDecision(registration,material,"own-confirm",company,actor,TRANSFER_CONFIRM,"confirm",legacy))
                        .andExpect(status().isForbidden());
                signing.perform(companyTransferDecision(registration,material,"own-return",company,actor,TRANSFER_RETURN,"return",legacy))
                        .andExpect(status().isForbidden());
            }
            signing.perform(companyTermination(registration,approval,"own-end",company,actor,TERMINATE)).andExpect(status().isForbidden());
        }
        var receipt=accepted(signing.perform(companyTransferDecision(registration,material,"independent-confirm",company,"774",
                TRANSFER_CONFIRM,"confirm")).andReturn());
        assertEquals("TRANSFER_COMPLETED",receipt.path("originalStatus").asText());
        assertEquals(1,completionCount());
        assertEquals(1,count("primary_hold"));
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder companyTermination(JsonNode registration,
            JsonNode approval, String request, Map<String, Long> identities, String actor, List<String> operations) throws Exception {
        var body = json.writeValueAsBytes(Map.of("requestId", request, "approvalId", approval.path("approvalId").asText(),
                "holdId", approval.path("holdId").asText(), "registrationRevision", approval.path("registrationRevision").asLong(),
                "reason", "synthetic termination"));
        return signedAs(body, operations, identities, decisionPath(registration, "transfer-review/terminate"),
                false, actor, HttpMethod.POST);
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder companyTransferDecision(JsonNode registration,
            JsonNode proof, String request, Map<String, Long> identity, String actor, List<String> ops, String action) throws Exception {
        return companyTransferDecision(registration,proof,request,identity,actor,ops,action,false);
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder companyTransferDecision(JsonNode registration,
            JsonNode proof,String request,Map<String,Long> identity,String actor,List<String> ops,String action,boolean admin) throws Exception {
        byte[] body = json.writeValueAsBytes(Map.of("requestId", request, "approvalId", proof.path("approvalId").asText(),
                "holdId", proof.path("holdId").asText(), "registrationRevision", proof.path("registrationRevision").asLong(),
                "submissionId", proof.path("submissionId").asText(), "evidenceRevision", proof.path("evidenceRevision").asLong(),
                "contentDigest", proof.path("contentDigest").asText(), "reason", "synthetic decision"));
        return signedAs(body, ops, identity, decisionPath(registration, "transfer-review/" + action), admin, actor, HttpMethod.POST);
    }

    @Test
    void companyTransferQueueDoesNotGuessCompanyForOlderRegistration() throws Exception {
        var registration = submit("legacy-transfer-no-company", 9);
        var reviewer = Map.of("COMPANY", 101L);
        transferScope.setQueueCompanyIds(java.util.Set.of(101L));
        var approval = confirmSigning(registration, "legacy-transfer-approve");
        signing.perform(transfer(registration, approval, "legacy-transfer-submit", 0, "synthetic legacy", "",
                "2026-12-02T09:00:00Z", "123", TRANSFER)).andExpect(status().isOk());
        assertEquals(0, companyTransferQueue(reviewer, "774").path("items").size());
        signing.perform(signedAs(new byte[0], TRANSFER_REVIEW, reviewer, decisionPath(registration, "transfer-review/current"),
                false, "774", HttpMethod.GET)).andExpect(status().isForbidden());
    }

    private JsonNode companyTransferQueue(Map<String, Long> identities, String actor) throws Exception {
        return accepted(signing.perform(signedAs(new byte[0], TRANSFER_REVIEW, identities, "/listings/transfer-review/queue",
                false, actor, HttpMethod.GET)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store")).andReturn());
    }

    @Test
    void formalReturnedTransferDayStoreProofBindsOriginalReturnMaterialsAndDoesNotAffectOldReplay() throws Exception {
        installTransferOriginTables();
        var registration = submitForCompany("correction-day-store");
        var approval = confirmSigning(registration, "correction-day-store-approve");
        var signId = java.util.UUID.fromString(registration.path("signingId").asText());
        var listingKeys = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var receiptKeys = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        transferService.setTransferCorrectionDayStore(new com.bkanent.listing.service.ListingTransferCorrectionDayStoreProvenance(jdbc,
                (target, original, digest, ingress, proof) -> {
                    assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                    attempts.incrementAndGet();
                    var now = Instant.now();
                    return com.bkanent.common.authz.ListingTransferCorrectionDayStoreReceipt.issue(target, ingress, original,
                            proof, 123, 101, 41, ListingRegistrationDayStoreReceipt.businessDate(now),
                            new ListingRegistrationDayStoreReceipt.Store(71, 881, 1881, 9),
                            new ListingRegistrationDayStoreReceipt.Store(72, 882, 1882, 4),
                            now, now.plusSeconds(5).getEpochSecond(), "receipt", receiptKeys.getPrivate());
                }, "listing", listingKeys.getPrivate(), Map.of("receipt", receiptKeys.getPublic()), java.time.Clock.systemUTC()));

        signing.perform(transfer(registration, approval, "initial", 0, "synthetic initial", "",
                "2026-12-02T09:00:00Z", "123", TRANSFER)).andExpect(status().isOk());
        signing.perform(transfer(registration, approval, "active-supplement", 1, "synthetic supplement", "manual",
                "2026-12-02T09:00:00Z", "123", TRANSFER)).andExpect(status().isOk());
        assertEquals(0, attempts.get());
        var original = accepted(signing.perform(currentTransfer(registration, "123", TRANSFER)).andReturn());
        transferScope.setReturnEnabled(true);
        transferScope.setQueueCompanyIds(java.util.Set.of(101L));
        transferScope.setGrants(List.of(new ListingTransferReviewScopeProperties.Grant(774, 11, signId, 123L, null)));
        var returned = accepted(signing.perform(returnTransfer(registration, original, "exact-return",
                "synthetic return", "774", true, TRANSFER_RETURN)).andExpect(status().isOk()).andReturn());
        com.bkanent.listing.source.ReturnedTransferInventoryAssertions.blocked(jdbc);
        var body = json.createObjectNode().put("requestId", "exact-correction").put("approvalId", approval.path("approvalId").asText())
                .put("holdId", approval.path("holdId").asText()).put("expectedRegistrationRevision", approval.path("registrationRevision").asLong())
                .put("expectedEvidenceRevision", 2).put("reportedTransferredAt", "2026-12-02T10:00:00Z")
                .put("evidenceNote", "synthetic revised").put("revisionReason", "explicit")
                .put("expectedReturnId", returned.path("returnId").asText());
        var ids = Map.of("BROKER", 41L, "COMPANY", 101L, "STORE", 1882L);
        var path = decisionPath(registration, "transfer-submissions/correct-returned");
        byte[] exact = json.writeValueAsBytes(body);
        signing.perform(signedAs(exact, TRANSFER, ids, path, false, "321", HttpMethod.POST)).andExpect(status().isForbidden());
        signing.perform(signedAs(json.writeValueAsBytes(body.deepCopy().put("expectedReturnId", java.util.UUID.randomUUID().toString())),
                TRANSFER, ids, path, false, "123", HttpMethod.POST)).andExpect(status().isConflict());
        signing.perform(signedAs(json.writeValueAsBytes(body.deepCopy().put("expectedEvidenceRevision", 1)),
                TRANSFER, ids, path, false, "123", HttpMethod.POST)).andExpect(status().isConflict());
        assertEquals(0, attempts.get());
        jdbc.execute("ALTER TABLE listing_transfer_correction_day_store_origin ADD CONSTRAINT fixture_reject_correction CHECK (company_id<>101)");
        assertThrows(Exception.class, () -> signing.perform(signedAs(exact, TRANSFER, ids, path, false, "123", HttpMethod.POST)));
        assertEquals(2, value("SELECT COUNT(*) FROM listing_transfer_submission"));
        jdbc.execute("ALTER TABLE listing_transfer_correction_day_store_origin DROP CONSTRAINT fixture_reject_correction");
        var corrected = accepted(signing.perform(signedAs(exact, TRANSFER, ids, path, false, "123", HttpMethod.POST))
                .andExpect(status().isOk()).andReturn());
        assertEquals(corrected, accepted(signing.perform(signedAs(exact, TRANSFER, ids, path, false, "123", HttpMethod.POST))
                .andExpect(status().isOk()).andReturn()));
        signing.perform(signedAs(json.writeValueAsBytes(body.deepCopy().put("evidenceNote", "changed")),
                TRANSFER, ids, path, false, "123", HttpMethod.POST)).andExpect(status().isConflict());
        assertEquals(2, attempts.get(), "旧键和输入冲突不得重新取票");
        var ledger = jdbc.queryForMap("""
                SELECT o.attributed_store_business_id,o.current_store_business_id
                FROM listing_transfer_correction_day_store_origin o
                JOIN listing_transfer_submission s ON s.submission_id=o.submission_id AND s.evidence_revision=o.evidence_revision
                    AND s.signing_revision=o.signing_revision AND LOWER(RAWTOHEX(s.content_digest))=o.material_digest
                JOIN listing_transfer_submission prior ON prior.submission_id=o.returned_submission_id
                    AND prior.evidence_revision=o.returned_evidence_revision AND LOWER(RAWTOHEX(prior.content_digest))=o.returned_material_digest
                JOIN listing_transfer_return r ON r.return_id=o.return_id AND r.submission_id=prior.submission_id
                    AND r.evidence_revision=prior.evidence_revision
                WHERE s.submission_id=? AND o.return_id=? AND o.returned_submission_id=?
                """, corrected.path("submissionId").asText(), returned.path("returnId").asText(), original.path("submissionId").asText());
        assertEquals(1881L, ledger.get("attributed_store_business_id"));
        assertEquals(1882L, ledger.get("current_store_business_id"));
        assertEquals(1, value("SELECT COUNT(*) FROM listing_transfer_correction_day_store_origin"));
        assertEquals(3, value("SELECT COUNT(*) FROM listing_transfer_submission"));
        assertEquals(0, completionCount());
        com.bkanent.listing.source.ReturnedTransferInventoryAssertions.none(jdbc);
        com.bkanent.listing.source.ReturnedTransferInventoryAssertions.pending(jdbc, corrected.path("submissionId").asText(), 3);
        var replacement = accepted(signing.perform(currentTransfer(registration, "123", TRANSFER)).andReturn());
        var secondReturn = accepted(signing.perform(returnTransfer(registration, replacement, "corrected-returned",
                "synthetic second return", "774", true, TRANSFER_RETURN)).andExpect(status().isOk()).andReturn());
        var item = corrected.path("submissionId").asText();
        com.bkanent.listing.source.ReturnedTransferInventoryAssertions.exact(jdbc, secondReturn.path("returnId").asText(), item, 3);
        com.bkanent.listing.source.ReturnedTransferInventoryAssertions.pending(jdbc, null, 0);
        jdbc.update("UPDATE listing_transfer_correction_day_store_origin SET returned_material_digest=? WHERE submission_id=?", "0".repeat(64), item);
        com.bkanent.listing.source.ReturnedTransferInventoryAssertions.blocked(jdbc);
        jdbc.update("UPDATE listing_transfer_correction_day_store_origin SET returned_material_digest=? WHERE submission_id=?",
                original.path("contentDigest").asText(), item);
        jdbc.update("UPDATE listing_signing_registration SET registration_revision=registration_revision+1 WHERE signing_id=?", signId.toString());
        com.bkanent.listing.source.ReturnedTransferInventoryAssertions.blocked(jdbc);
        assertEquals(0, completionCount());
    }

    @Test
    void firstTransferDayStoreProofAndMaterialCommitTogetherWithoutReissuingOnReplay() throws Exception {
        installTransferOriginTables();
        var registration = submitForCompany("day-store-transfer");
        var approval = confirmSigning(registration, "day-store-transfer-approve");
        var listingKeys = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var receiptKeys = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        transferService.setTransferFirstDayStore(new com.bkanent.listing.service.ListingTransferFirstDayStoreProvenance(jdbc,
                (target, original, digest, ingress, proof) -> {
                    assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                    attempts.incrementAndGet();
                    var now = Instant.now();
                    return com.bkanent.common.authz.ListingTransferFirstDayStoreReceipt.issue(target, ingress, original,
                            proof, 123, 101, 41, ListingRegistrationDayStoreReceipt.businessDate(now),
                            new ListingRegistrationDayStoreReceipt.Store(71, 881, 1881, 9),
                            new ListingRegistrationDayStoreReceipt.Store(72, 882, 1882, 4),
                            now, now.plusSeconds(5).getEpochSecond(), "receipt", receiptKeys.getPrivate());
                }, "listing", listingKeys.getPrivate(), Map.of("receipt", receiptKeys.getPublic()), java.time.Clock.systemUTC()));

        var signedPayload = json.createObjectNode().put("requestId", "materials-first")
                .put("approvalId", approval.path("approvalId").asText()).put("holdId", approval.path("holdId").asText())
                .put("expectedRegistrationRevision", approval.path("registrationRevision").asLong())
                .put("expectedEvidenceRevision", 0).put("reportedTransferredAt", "2026-12-02T09:00:00Z")
                .put("evidenceNote", "synthetic materials");
        var ids = Map.of("BROKER", 41L, "COMPANY", 101L, "STORE", 1882L);
        var path = decisionPath(registration, "transfer-submissions");
        byte[] body = json.writeValueAsBytes(signedPayload);
        jdbc.execute("ALTER TABLE listing_transfer_first_day_store_origin ADD CONSTRAINT fixture_reject CHECK (company_id<>101)");
        assertThrows(Exception.class, () -> signing.perform(signedAs(body, TRANSFER, ids, path, false, "123", HttpMethod.POST)));
        assertEquals(0, value("SELECT COUNT(*) FROM listing_transfer_submission"));
        jdbc.execute("ALTER TABLE listing_transfer_first_day_store_origin DROP CONSTRAINT fixture_reject");
        var first = accepted(signing.perform(signedAs(body, TRANSFER, ids, path, false, "123", HttpMethod.POST))
                .andExpect(status().isOk()).andReturn());
        assertEquals(first, accepted(signing.perform(signedAs(body, TRANSFER, ids, path, false, "123", HttpMethod.POST))
                .andExpect(status().isOk()).andReturn()));
        signedPayload.put("evidenceNote", "changed content");
        signing.perform(signedAs(json.writeValueAsBytes(signedPayload), TRANSFER, ids, path, false, "123", HttpMethod.POST))
                .andExpect(status().isConflict());
        assertEquals(2, attempts.get(), "旧键与冲突不得重新签发门店凭据");
        assertEquals(1, value("SELECT COUNT(*) FROM listing_transfer_submission"));
        assertEquals(1, value("SELECT COUNT(*) FROM listing_transfer_first_day_store_origin"));
        var stores = jdbc.queryForMap("""
                SELECT o.attributed_store_business_id,o.current_store_business_id
                FROM listing_transfer_first_day_store_origin o JOIN listing_transfer_submission s
                    ON s.submission_id=o.submission_id AND s.listing_id=o.listing_id AND s.signing_id=o.signing_id
                    AND s.hold_id=o.hold_id AND s.approval_id=o.approval_id AND s.signing_revision=o.signing_revision
                    AND s.evidence_revision=o.evidence_revision AND LOWER(RAWTOHEX(s.content_digest))=o.material_digest
                WHERE s.submission_id=?
                """, first.path("submissionId").asText());
        assertEquals(1881L, stores.get("attributed_store_business_id"));
        assertEquals(1882L, stores.get("current_store_business_id"));
        assertEquals(0, completionCount());
        var detail = accepted(signing.perform(currentTransfer(registration, "123", TRANSFER)).andReturn());
        com.bkanent.listing.source.ReturnedTransferInventoryAssertions.pending(jdbc, first.path("submissionId").asText(), 1);
        transferScope.setReturnEnabled(true);
        var signId = java.util.UUID.fromString(registration.path("signingId").asText());
        transferScope.setQueueCompanyIds(java.util.Set.of(101L));
        transferScope.setGrants(List.of(new ListingTransferReviewScopeProperties.Grant(774, 11, signId, 123L, null)));
        var returnReceipt = accepted(signing.perform(returnTransfer(registration, detail, "first-returned",
                "synthetic first return", "774", true, TRANSFER_RETURN)).andExpect(status().isOk()).andReturn());
        com.bkanent.listing.source.ReturnedTransferInventoryAssertions.exact(jdbc, returnReceipt.path("returnId").asText(),
                first.path("submissionId").asText(), 1);
        for (String f:List.of("../sql/migrations/20261215_listing_registration_store_origin.sql","../scripts/verification/fixtures/listing-hr-returned-transfer.sql","../scripts/verification/fixtures/listing-hr-effect-membership.sql")) {
            var ddl=Files.readString(Path.of(f)).replace(" CHARACTER SET ascii COLLATE ascii_bin", "").replace(" CHARACTER SET utf8mb4 COLLATE utf8mb4_bin", "")
                    .replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4", "").replace(" ENGINE=InnoDB", "");
            for(var stmt:ddl.split(";\\s*\\n")) if(!stmt.isBlank()) jdbc.execute(stmt);
        }
        jdbc.update("INSERT INTO listing_registration_store_origin VALUES(11,0,101,123,41,882,1882,'fixture-origin',?,?,?,?)",
                new byte[32],"8".repeat(64),"9".repeat(64),Instant.now().getEpochSecond());
        var fence=com.bkanent.listing.service.ListingHrReturnedTransferFixture.attach(jdbc,transferService,transferQueueFixture,
                transferCompletionFixture,signId.toString(),returnReceipt.path("returnId").asText());
        transferService.setTransferCorrectionDayStore(new com.bkanent.listing.service.ListingTransferCorrectionDayStoreProvenance(jdbc,
                (target, original, digest, ingress, proof) -> {
                    assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                    assertEquals("124",ingress.context().actorId());
                    var at=Instant.now();
                    return com.bkanent.common.authz.ListingTransferCorrectionDayStoreReceipt.issue(target, ingress, original,proof,
                            124,101,42,ListingRegistrationDayStoreReceipt.businessDate(at),
                            new ListingRegistrationDayStoreReceipt.Store(71,881,1881,9),new ListingRegistrationDayStoreReceipt.Store(72,882,1882,4),
                            at,at.plusSeconds(5).getEpochSecond(),"receipt",receiptKeys.getPrivate());
                },"listing",listingKeys.getPrivate(),Map.of("receipt",receiptKeys.getPublic()),java.time.Clock.systemUTC()));
        var correction=json.createObjectNode().put("requestId","hr-new-broker-correction").put("approvalId",approval.path("approvalId").asText())
                .put("holdId",approval.path("holdId").asText()).put("expectedRegistrationRevision",approval.path("registrationRevision").asLong())
                .put("expectedEvidenceRevision",1).put("reportedTransferredAt","2026-12-02T10:00:00Z").put("evidenceNote","synthetic successor materials")
                .put("revisionReason","explicit returned correction").put("expectedReturnId",returnReceipt.path("returnId").asText());
        var bodyNew=json.writeValueAsBytes(correction); var where=decisionPath(registration,"transfer-submissions/correct-returned");
        var recipient=Map.of("BROKER",42L,"COMPANY",101L,"STORE",1882L,"ORG_STORE",882L);
        signing.perform(signedAs(bodyNew,TRANSFER,recipient,where,false,"124",HttpMethod.POST)).andExpect(status().isConflict());
        assertEquals(1,value("SELECT COUNT(*) FROM listing_transfer_submission"));
        fence.set(true);
        signing.perform(signedAs(bodyNew,TRANSFER,recipient,where,false,"123",HttpMethod.POST)).andExpect(status().isForbidden());
        signing.perform(signedAs(bodyNew,TRANSFER,Map.of("BROKER",42L,"COMPANY",101L,"STORE",1882L,"ORG_STORE",881L),where,false,"124",HttpMethod.POST)).andExpect(status().isForbidden());
        signing.perform(signedAs(json.writeValueAsBytes(correction.deepCopy().put("expectedReturnId",UUID.randomUUID().toString())),
                TRANSFER,recipient,where,false,"124",HttpMethod.POST)).andExpect(status().isConflict());
        var corrected=accepted(signing.perform(signedAs(bodyNew,TRANSFER,recipient,where,false,"124",HttpMethod.POST)).andExpect(status().isOk()).andReturn());
        assertEquals(corrected,accepted(signing.perform(signedAs(bodyNew,TRANSFER,recipient,where,false,"124",HttpMethod.POST)).andExpect(status().isOk()).andReturn()));
        assertEquals(123,value("SELECT actor_user_id FROM listing_signing_registration WHERE signing_id='"+signId+"'"));
        assertEquals(123,value("SELECT actor_user_id FROM listing_transfer_submission WHERE evidence_revision=1"));
        assertEquals(124,value("SELECT actor_user_id FROM listing_transfer_submission WHERE evidence_revision=2"));
        assertEquals(1,value("SELECT COUNT(*) FROM listing_hr_transfer_continuation"));
        var pending=companyTransferQueue(Map.of("COMPANY",101L),"774").path("items");
        assertEquals(1,pending.size()); assertEquals(corrected.path("submissionId"),pending.get(0).path("submissionId"));
        assertEquals(0,companyTransferQueue(Map.of("COMPANY",101L),"124").path("items").size());
        signing.perform(signedAs(new byte[0],TRANSFER_REVIEW,Map.of("COMPANY",101L),decisionPath(registration,"transfer-review/current"),false,"124",HttpMethod.GET)).andExpect(status().isForbidden());
        var after=accepted(signing.perform(signedAs(new byte[0],TRANSFER_REVIEW,Map.of("COMPANY",101L),decisionPath(registration,"transfer-review/current"),false,"774",HttpMethod.GET)).andExpect(status().isOk()).andReturn());
        assertEquals(corrected.path("submissionId"),after.path("submissionId"));
        fence.set(false);
        signing.perform(returnTransfer(registration,after,"review-new-actual-material","合成独立复核退回","774",true,TRANSFER_RETURN)).andExpect(status().isConflict());
        assertEquals(1,value("SELECT COUNT(*) FROM listing_transfer_return"));
        fence.set(true);
        signing.perform(returnTransfer(registration,after,"review-new-actual-material","合成独立复核退回","774",true,TRANSFER_RETURN)).andExpect(status().isOk());
        assertEquals(2,value("SELECT COUNT(*) FROM listing_transfer_return"));
        assertEquals(1,count("primary_hold")); assertEquals(0,completionCount());
        System.out.println("HR_RETURNED_TRANSFER_SIGNED_CORRECTION_REAL_QUEUE_INDEPENDENT_REVIEW_ORIGINAL_HOLD_OK");
        jdbc.update("UPDATE listing_info SET status='SOLD' WHERE id=11");
        com.bkanent.listing.source.ReturnedTransferInventoryAssertions.blocked(jdbc);
    }

    private void installTransferOriginTables() throws Exception {
        for (String key : List.of("first", "correction")) {
            var ddl = java.nio.file.Files.readString(java.nio.file.Path.of(
                    "../sql/migrations/20261215_listing_transfer_" + key + "_day_store_origin.sql"));
            jdbc.execute(ddl.replace(" CHARACTER SET ascii COLLATE ascii_bin", "").replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4", ""));
        }
    }

    @Test
    void transferSubmissionAndSupplementAreVersionedAndDoNotCompleteTheTransaction() throws Exception {
        var original = submit("transfer-evidence", 9);
        var approval = confirmSigning(original, "transfer-signing-approved");
        var empty = accepted(signing.perform(currentTransfer(original, "123", TRANSFER)).andExpect(status().isOk()).andReturn());
        assertEquals("NOT_SUBMITTED", empty.path("status").asText());
        assertEquals(0, empty.path("evidenceRevision").asInt());
        var prior = accepted(signing.perform(transfer(original, approval, "transfer-v1", 0, "synthetic registrar note", "",
                        "2026-12-02T09:00:00Z", "123", TRANSFER))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store")).andReturn());
        assertEquals("SUBMITTED", prior.path("originalStatus").asText());
        assertEquals(1, prior.path("evidenceRevision").asInt());
        assertFalse(prior.toString().contains("registrar note"));
        signing.perform(transfer(original, approval, "transfer-v2-no-reason", 1, "more", "", "2026-12-02T09:00:00Z", "123", TRANSFER))
                .andExpect(status().isBadRequest());
        signing.perform(transfer(original, approval, "transfer-stale", 0, "more", "", "2026-12-02T09:00:00Z", "123", TRANSFER))
                .andExpect(status().isConflict());
        signing.perform(transfer(original, approval, "transfer-v2", 1, "synthetic updated note", "supplement",
                "2026-12-04T09:00:00Z", "123", TRANSFER)).andExpect(status().isOk());
        assertEquals(prior, accepted(signing.perform(transfer(original, approval, "transfer-v1", 0, "synthetic registrar note", "",
                        "2026-12-02T09:00:00Z", "123", TRANSFER))
                .andExpect(status().isOk()).andReturn()));
        signing.perform(transfer(original, approval, "transfer-v1", 0, "changed content", "", "2026-12-02T09:00:00Z", "123", TRANSFER))
                .andExpect(status().isConflict());
        var latest = accepted(signing.perform(currentTransfer(original, "123", TRANSFER)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store")).andReturn());
        assertEquals(2, latest.path("evidenceRevision").asInt());
        assertEquals("synthetic updated note", latest.path("evidenceNote").asText());
        assertEquals("supplement", latest.path("revisionReason").asText());
        assertTrue(latest.path("contentDigest").asText().matches("[a-f0-9]{64}"));
        assertEquals(2, value("SELECT COUNT(*) FROM listing_transfer_submission"));
        assertEquals("synthetic registrar note", jdbc.queryForObject(
                "SELECT evidence_note FROM listing_transfer_submission WHERE evidence_revision=1", String.class));
        assertEquals("APPROVED", jdbc.queryForObject("SELECT status FROM listing_signing_registration", String.class));
        assertEquals(1, count("primary_hold"));
        assertEquals("ON_SALE", jdbc.queryForObject("SELECT status FROM listing_info WHERE id=11", String.class));
        assertEquals(0, value("SELECT COUNT(*) FROM listing_status_record"));
    }

    @Test
    void transferOnlyAcceptsBoundApprovedSigningOriginalBrokerAndSensibleEventTime() throws Exception {
        var original = submit("bound-transfer", 9);
        signing.perform(currentTransfer(original, "123", TRANSFER)).andExpect(status().isConflict());
        var approval = confirmSigning(original, "bound-transfer-approval");
        signing.perform(currentTransfer(original, "777", TRANSFER)).andExpect(status().isForbidden());
        signing.perform(currentTransfer(original, "123", OPS)).andExpect(status().isForbidden());
        signing.perform(transfer(original, approval, "wrong-actor", 0, "proof", "", "2026-12-02T09:00:00Z", "777", TRANSFER))
                .andExpect(status().isForbidden());
        var wrong = (com.fasterxml.jackson.databind.node.ObjectNode) approval.deepCopy();
        wrong.put("approvalId", WRONG);
        signing.perform(transfer(original, wrong, "wrong-approval", 0, "proof", "", "2026-12-02T09:00:00Z", "123", TRANSFER))
                .andExpect(status().isConflict());
        signing.perform(transfer(original, approval, "before-contract", 0, "proof", "", "2026-11-30T09:00:00Z", "123", TRANSFER))
                .andExpect(status().isBadRequest());
        signing.perform(transfer(original, approval, "future", 0, "proof", "", plannedAt.toString(), "123", TRANSFER))
                .andExpect(status().isBadRequest());
        jdbc.update("UPDATE listing_info SET owner_user_id=777 WHERE id=11");
        signing.perform(currentTransfer(original, "123", TRANSFER)).andExpect(status().isForbidden());
        assertEquals(0, value("SELECT COUNT(*) FROM listing_transfer_submission"));
    }

    @Test
    void simultaneousDifferentTransferSubmissionsCannotBothCreateTheFirstVersion() throws Exception {
        var original = submit("transfer-race", 9);
        var approval = confirmSigning(original, "transfer-race-approval");
        var pool = Executors.newFixedThreadPool(2);
        var start = new CyclicBarrier(2);
        try {
            java.util.function.Function<String, java.util.concurrent.Future<Integer>> submit = key -> pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return signing.perform(transfer(original, approval, key, 0, "proof", "", "2026-12-02T09:00:00Z", "123", TRANSFER))
                        .andReturn().getResponse().getStatus();
            });
            var first = submit.apply("transfer-first");
            var second = submit.apply("transfer-second");
            assertEquals(java.util.Set.of(200, 409), java.util.Set.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)));
            assertEquals(1, value("SELECT COUNT(*) FROM listing_transfer_submission"));
        } finally {
            pool.shutdownNow();
        }
    }

    private JsonNode confirmSigning(JsonNode original, String key) throws Exception {
        reviewScope.setApprovalEnabled(true);
        var snapshot = current(original, REVIEW, true, "775");
        return accepted(signing.perform(approve(original, snapshot, key, "synthetic approval", "775", true, APPROVE))
                .andExpect(status().isOk()).andReturn());
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder transfer(JsonNode registration,
            JsonNode approval, String requestId, long expected, String note, String reason, String at, String actor,
            List<String> ops) throws Exception {
        return transfer(registration, approval, requestId, expected, note, reason, at, actor, ops, null);
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder transfer(JsonNode registration,
            JsonNode approval, String requestId, long expected, String note, String reason, String at, String actor,
            List<String> ops, String returnId) throws Exception {
        return transfer(registration, approval, requestId, expected, note, reason, at, actor, ops, returnId, returnId != null);
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder transfer(JsonNode registration,
            JsonNode approval, String requestId, long expected, String note, String reason, String at, String actor,
            List<String> ops, String returnId, boolean exactReturn) throws Exception {
        var input = json.createObjectNode().put("requestId", requestId)
                .put("approvalId", approval.path("approvalId").asText()).put("holdId", approval.path("holdId").asText())
                .put("expectedRegistrationRevision", approval.path("registrationRevision").asLong())
                .put("expectedEvidenceRevision", expected).put("reportedTransferredAt", at).put("evidenceNote", note)
                .put("revisionReason", reason);
        if (returnId != null) input.put("expectedReturnId", returnId);
        byte[] body = json.writeValueAsBytes(input);
        String action = exactReturn ? "transfer-submissions/correct-returned" : "transfer-submissions";
        return signedAs(body, ops, Map.of("BROKER", 41L), decisionPath(registration, action), false, actor, HttpMethod.POST);
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder currentTransfer(JsonNode registration,
            String actor, List<String> operations) {
        return signedAs(new byte[0], operations, Map.of("BROKER", 41L), decisionPath(registration, "transfer-submissions/current"),
                false, actor, HttpMethod.GET);
    }

    @Test
    void confirmedCurrentTransferIsTheCompletionFactAndFreezesEvidenceWithoutOpeningBuyerEligibility() throws Exception {
        var original = submit("complete-transfer", 9);
        var approval = confirmSigning(original, "complete-transfer-approval");
        authorizeTransferReviewer(original);
        signing.perform(transfer(original, approval, "complete-v1", 0, "synthetic evidence", "", "2026-12-02T09:00:00Z", "123", TRANSFER))
                .andExpect(status().isOk());
        var current = transferReview(original);
        assertEquals(0, completionCount());
        signing.perform(completeTransfer(original, current, "complete-one", "verified", "774", true, TRANSFER_CONFIRM))
                .andExpect(status().isForbidden());
        transferScope.setCompletionEnabled(true);
        var receipt = accepted(signing.perform(completeTransfer(original, current, "complete-one", "verified", "774", true, TRANSFER_CONFIRM))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store")).andReturn());
        assertEquals("TRANSFER_COMPLETED", receipt.path("originalStatus").asText());
        assertEquals(current.path("reportedTransferredAt"), receipt.path("transferredAt"));
        assertEquals(current.path("submissionId"), receipt.path("submissionId"));
        assertEquals(1, completionCount());
        assertEquals(774, value("SELECT actor_user_id FROM listing_transfer_completion"));
        assertEquals(receipt, accepted(signing.perform(completeTransfer(original, current, "complete-one", "verified", "774", true, TRANSFER_CONFIRM))
                .andExpect(status().isOk()).andReturn()));
        signing.perform(completeTransfer(original, current, "complete-two", "verified", "774", true, TRANSFER_CONFIRM))
                .andExpect(status().isConflict());
        signing.perform(transfer(original, approval, "complete-frozen", 1, "synthetic updated evidence", "late note",
                "2026-12-03T09:00:00Z", "123", TRANSFER)).andExpect(status().isConflict());
        signing.perform(transfer(original, approval, "complete-v1", 0, "synthetic evidence", "", "2026-12-02T09:00:00Z", "123", TRANSFER))
                .andExpect(status().isOk());
        assertEquals("CONFIRMED", transferReview(original).path("status").asText());
        assertEquals("APPROVED", jdbc.queryForObject("SELECT status FROM listing_signing_registration", String.class));
        assertEquals("ON_SALE", jdbc.queryForObject("SELECT status FROM listing_info WHERE id=11", String.class));
        assertEquals(1, count("primary_hold"));
        assertTrue(buyerIds().isEmpty());
        signing.perform(appointment(11, 18, 5, "late-transfer-appointment", plannedAt, APPOINTMENT)).andExpect(status().isConflict());
        assertEquals(0, value("SELECT COUNT(*) FROM listing_status_record"));
    }

    @Test
    void completionReadReturnsOnlyTheExactAuthorizedReceiptAndNeedsNoWriteSwitch() throws Exception {
        var original = submit("read-receipt", 9);
        var approval = confirmSigning(original, "read-receipt-approval");
        authorizeTransferReviewer(original);
        signing.perform(completionRead(original, "774", true, TRANSFER_REVIEW))
                .andExpect(status().isNotFound()).andExpect(header().string("Cache-Control", "no-store"));
        signing.perform(transfer(original, approval, "read-receipt-v1", 0, "private evidence", "",
                "2026-12-02T09:00:00Z", "123", TRANSFER)).andExpect(status().isOk());
        signing.perform(completionRead(original, "774", true, TRANSFER_REVIEW)).andExpect(status().isNotFound());
        transferScope.setCompletionEnabled(true);
        var written = accepted(signing.perform(completeTransfer(original, transferReview(original), "write-receipt",
                "private verification reason", "774", true, TRANSFER_CONFIRM)).andExpect(status().isOk()).andReturn());
        transferScope.setCompletionEnabled(false);
        var read = accepted(signing.perform(completionRead(original, "774", true, TRANSFER_REVIEW))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store")).andReturn());
        assertEquals(written, read);
        assertFalse(read.toString().contains("private"));
        signing.perform(completionRead(original, "775", true, TRANSFER_REVIEW)).andExpect(status().isForbidden());
        signing.perform(completionRead(original, "774", false, TRANSFER_REVIEW)).andExpect(status().isForbidden());
        signing.perform(completionRead(original, "774", true, List.of())).andExpect(status().isForbidden());
        var differentSigning = json.createObjectNode().put("signingId", java.util.UUID.randomUUID().toString());
        signing.perform(completionRead(differentSigning, "774", true, TRANSFER_REVIEW)).andExpect(status().isForbidden());
        jdbc.update("UPDATE listing_info SET owner_user_id=444 WHERE id=11");
        signing.perform(completionRead(original, "774", true, TRANSFER_REVIEW)).andExpect(status().isForbidden());
        assertEquals(1, completionCount());
    }

    @Test
    void transferReviewIsScopedToTheExactSigningAndRejectsAnEarlierSubmissionOrDigest() throws Exception {
        var original = submit("complete-stale", 9);
        var approval = confirmSigning(original, "complete-stale-approval");
        authorizeTransferReviewer(original);
        transferScope.setCompletionEnabled(true);
        signing.perform(transfer(original, approval, "stale-v1", 0, "synthetic evidence", "", "2026-12-02T09:00:00Z", "123", TRANSFER))
                .andExpect(status().isOk());
        var first = transferReview(original);
        signing.perform(transferReviewRequest(original, "775", true, APPROVE)).andExpect(status().isForbidden());
        signing.perform(transferReviewRequest(original, "775", true, TRANSFER_REVIEW)).andExpect(status().isForbidden());
        signing.perform(completeTransfer(original, first, "wrong-transfer-admin", "reason", "774", false, TRANSFER_CONFIRM))
                .andExpect(status().isForbidden());
        signing.perform(completeTransfer(original, first, "transfer-read-only", "reason", "774", true, TRANSFER_REVIEW))
                .andExpect(status().isForbidden());
        signing.perform(transfer(original, approval, "stale-v2", 1, "new evidence", "supplement",
                "2026-12-04T09:00:00Z", "123", TRANSFER)).andExpect(status().isOk());
        signing.perform(completeTransfer(original, first, "old-v1", "reason", "774", true, TRANSFER_CONFIRM))
                .andExpect(status().isConflict());
        var second = transferReview(original);
        var wrongDigest = (com.fasterxml.jackson.databind.node.ObjectNode) second.deepCopy();
        wrongDigest.put("contentDigest", "a".repeat(64));
        signing.perform(completeTransfer(original, wrongDigest, "wrong-digest", "reason", "774", true, TRANSFER_CONFIRM))
                .andExpect(status().isConflict());
        assertEquals(0, completionCount());
        signing.perform(completeTransfer(original, second, "valid-v2", "reason", "774", true, TRANSFER_CONFIRM))
                .andExpect(status().isOk());
        assertEquals(2, value("SELECT evidence_revision FROM listing_transfer_completion"));
        transferScope.setGrants(List.of(new ListingTransferReviewScopeProperties.Grant(774, 11, java.util.UUID.fromString(WRONG), 123L, null)));
        signing.perform(completeTransfer(original, second, "valid-v2", "reason", "774", true, TRANSFER_CONFIRM))
                .andExpect(status().isForbidden());
        signing.perform(transferReviewRequest(original, "774", true, TRANSFER_REVIEW)).andExpect(status().isForbidden());
    }

    @Test
    void supplementAndTransferConfirmationRaceDoesNotConfirmAStaleMaterialVersion() throws Exception {
        var original = submit("complete-race", 9);
        var approval = confirmSigning(original, "complete-race-approval");
        authorizeTransferReviewer(original);
        transferScope.setCompletionEnabled(true);
        signing.perform(transfer(original, approval, "race-evidence-v1", 0, "synthetic evidence", "", "2026-12-02T09:00:00Z", "123", TRANSFER))
                .andExpect(status().isOk());
        var current = transferReview(original);
        var pool = Executors.newFixedThreadPool(2);
        var start = new CyclicBarrier(2);
        try {
            var confirm = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return signing.perform(completeTransfer(original, current, "race-confirm", "checked", "774", true, TRANSFER_CONFIRM))
                        .andReturn().getResponse().getStatus();
            });
            var revise = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return signing.perform(transfer(original, approval, "race-evidence-v2", 1, "new note", "supplement",
                        "2026-12-03T09:00:00Z", "123", TRANSFER)).andReturn().getResponse().getStatus();
            });
            int got = confirm.get(10, TimeUnit.SECONDS);
            assertEquals(java.util.Set.of(200, 409), java.util.Set.of(got, revise.get(10, TimeUnit.SECONDS)));
            assertEquals(got == 200 ? 1 : 0, completionCount());
            assertEquals(got == 200 ? 1 : 2, value("SELECT COUNT(*) FROM listing_transfer_submission"));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void returningCurrentTransferPreservesHoldAndOnlySupplementCanBeConfirmed() throws Exception {
        var registration = submit("returned-transfer", 9);
        var approval = confirmSigning(registration, "returned-transfer-approval");
        authorizeTransferReviewer(registration);
        signing.perform(transfer(registration, approval, "return-v1", 0, "synthetic initial evidence", "",
                "2026-12-02T09:00:00Z", "123", TRANSFER)).andExpect(status().isOk());
        var first = transferReview(registration);
        signing.perform(returnTransfer(registration, first, "return-one", "missing reference", "774", true, TRANSFER_RETURN))
                .andExpect(status().isForbidden());
        transferScope.setReturnEnabled(true);
        transferScope.setCompletionEnabled(true);
        signing.perform(returnTransfer(registration, first, "return-one", "missing reference", "775", true, TRANSFER_RETURN))
                .andExpect(status().isForbidden());
        signing.perform(returnTransfer(registration, first, "return-one", "missing reference", "774", true, TRANSFER_CONFIRM))
                .andExpect(status().isForbidden());
        signing.perform(returnTransfer(registration, first, "return-one", "   ", "774", true, TRANSFER_RETURN))
                .andExpect(status().isBadRequest());
        var receipt = accepted(signing.perform(returnTransfer(registration, first, "return-one", "missing reference", "774", true, TRANSFER_RETURN))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store")).andReturn());
        assertEquals("RETURNED", receipt.path("originalStatus").asText());
        assertEquals("missing reference", receipt.path("reason").asText());
        assertEquals(774, receipt.path("returnedByUserId").asLong());
        var returned = accepted(signing.perform(currentTransfer(registration, "123", TRANSFER))
                .andExpect(status().isOk()).andReturn());
        assertEquals("RETURNED", returned.path("status").asText());
        assertEquals(receipt.path("returnId"), returned.at("/returnDetails/returnId"));
        assertEquals(first.path("submissionId"), returned.path("submissionId"));
        // A rollout freeze leaves the persisted decision readable, not eligible for confirmation.
        transferScope.setReturnEnabled(false);
        transferScope.setCompletionEnabled(false);
        transferScope.setTerminationEnabled(false);
        signing.perform(completeTransfer(registration, first, "during-freeze", "checked", "774", true, TRANSFER_CONFIRM))
                .andExpect(status().isForbidden());
        signing.perform(returnTransfer(registration, first, "return-one", "missing reference", "774", true, TRANSFER_RETURN))
                .andExpect(status().isForbidden());
        signing.perform(terminateTransfer(registration, approval, "frozen-termination", "withdrawn", "774", true, TERMINATE))
                .andExpect(status().isForbidden());
        // 独立审核人只能查看原退回事实，不能继承经办补正按钮。
        var reviewerReturned=transferReview(registration);
        assertFalse(reviewerReturned.path("canCorrectReturnedMaterial").asBoolean());
        assertEquals(((com.fasterxml.jackson.databind.node.ObjectNode)returned.deepCopy()).put("canCorrectReturnedMaterial",false),reviewerReturned);
        assertEquals(0, completionCount());
        assertEquals(1, count("primary_hold"));
        transferScope.setReturnEnabled(true);
        transferScope.setCompletionEnabled(true);
        signing.perform(completeTransfer(registration, first, "too-late", "checked", "774", true, TRANSFER_CONFIRM))
                .andExpect(status().isConflict());
        signing.perform(appointment(11, 18, 5, "no-reopened-appointment", plannedAt, APPOINTMENT)).andExpect(status().isConflict());
        assertTrue(buyerIds().isEmpty());
        assertEquals(0, completionCount());
        assertEquals(1, count("primary_hold"));
        assertEquals("APPROVED", jdbc.queryForObject("SELECT status FROM listing_signing_registration", String.class));

        signing.perform(transfer(registration, approval, "return-v2", 1, "synthetic added reference", "supplement",
                "2026-12-03T09:00:00Z", "123", TRANSFER)).andExpect(status().isOk());
        var second = transferReview(registration);
        assertEquals("SUBMITTED", second.path("status").asText());
        assertEquals(2, second.path("evidenceRevision").asLong());
        signing.perform(returnTransfer(registration, first, "old-new-key", "old", "774", true, TRANSFER_RETURN))
                .andExpect(status().isConflict());
        assertEquals(receipt, accepted(signing.perform(returnTransfer(registration, first, "return-one", "missing reference", "774", true, TRANSFER_RETURN))
                .andExpect(status().isOk()).andReturn()));
        signing.perform(returnTransfer(registration, first, "return-one", "another reason", "774", true, TRANSFER_RETURN))
                .andExpect(status().isConflict());
        signing.perform(completeTransfer(registration, second, "confirm-v2", "checked", "774", true, TRANSFER_CONFIRM))
                .andExpect(status().isOk());
        assertEquals(1, completionCount());
        assertEquals(2, value("SELECT evidence_revision FROM listing_transfer_completion"));
        assertEquals(1, value("SELECT COUNT(*) FROM listing_transfer_return"));
        assertEquals(1, count("primary_hold"));
        assertEquals("ON_SALE", jdbc.queryForObject("SELECT status FROM listing_info WHERE id=11", String.class));
        transferScope.setGrants(List.of());
        signing.perform(returnTransfer(registration, first, "return-one", "missing reference", "774", true, TRANSFER_RETURN))
                .andExpect(status().isForbidden());
    }

    @Test
    void returnAndApprovalOnSameSubmissionCannotBothSucceed() throws Exception {
        var registration = submit("return-transfer-race", 9);
        var approval = confirmSigning(registration, "return-race-approval");
        authorizeTransferReviewer(registration);
        transferScope.setReturnEnabled(true);
        transferScope.setCompletionEnabled(true);
        signing.perform(transfer(registration, approval, "race-return-v1", 0, "synthetic proof", "",
                "2026-12-02T09:00:00Z", "123", TRANSFER)).andExpect(status().isOk());
        var first = transferReview(registration);
        var start = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var returned = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return signing.perform(returnTransfer(registration, first, "race-return", "missing ref", "774", true, TRANSFER_RETURN))
                        .andReturn().getResponse().getStatus();
            });
            var confirmed = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return signing.perform(completeTransfer(registration, first, "race-approve", "checked", "774", true, TRANSFER_CONFIRM))
                        .andReturn().getResponse().getStatus();
            });
            assertEquals(java.util.Set.of(200, 409), java.util.Set.of(returned.get(10, TimeUnit.SECONDS), confirmed.get(10, TimeUnit.SECONDS)));
            assertEquals(1, completionCount() + value("SELECT COUNT(*) FROM listing_transfer_return"));
            assertEquals(1, count("primary_hold"));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void terminationReleasesOnlyItsHoldAndPreservesApprovalIntervalAndEvidence() throws Exception {
        var registration = submit("terminate-first", 9);
        var approval = confirmSigning(registration, "terminate-first-approve");
        authorizeTransferReviewer(registration);
        signing.perform(transfer(registration, approval, "termination-proof", 0, "synthetic private material", "",
                "2026-12-02T09:00:00Z", "123", TRANSFER)).andExpect(status().isOk());
        var current = transferReview(registration);
        signing.perform(terminateTransfer(registration, approval, "terminate", "withdrawn", "774", true, TERMINATE))
                .andExpect(status().isForbidden());
        transferScope.setTerminationEnabled(true);
        transferScope.setCompletionEnabled(true);
        signing.perform(terminateTransfer(registration, approval, "terminate", "withdrawn", "775", true, TERMINATE))
                .andExpect(status().isForbidden());
        signing.perform(terminateTransfer(registration, approval, "terminate", "   ", "774", true, TERMINATE))
                .andExpect(status().isBadRequest());
        var wrong = (com.fasterxml.jackson.databind.node.ObjectNode) approval.deepCopy();
        wrong.put("holdId", WRONG);
        signing.perform(terminateTransfer(registration, wrong, "wrong-slot", "withdrawn", "774", true, TERMINATE))
                .andExpect(status().isConflict());
        long approvedMs = jdbc.queryForObject("SELECT approved_ms FROM listing_signing_approval", Long.class);
        var receipt = accepted(signing.perform(terminateTransfer(registration, approval, "terminate", "withdrawn", "774", true, TERMINATE))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store")).andReturn());
        assertEquals("TERMINATED_BEFORE_COMPLETION", receipt.path("originalStatus").asText());
        assertEquals(approval.path("holdId"), receipt.path("releasedHoldId"));
        var projection = current(registration, OPS, false, "123");
        assertEquals(receipt.path("terminationId"), projection.at("/termination/terminationId"));
        assertFalse(projection.path("cancellation").isObject());
        assertEquals("withdrawn", projection.at("/termination/reason").asText());
        assertFalse(projection.path("primaryHoldActive").asBoolean());
        signing.perform(currentRequest(registration, OPS, false, "444", 11L, 41L)).andExpect(status().isForbidden());
        assertEquals("CANCELLED", jdbc.queryForObject("SELECT status FROM listing_signing_registration", String.class));
        assertEquals(0, count("primary_hold"));
        assertEquals(1, value("SELECT COUNT(*) FROM listing_signing_approval"));
        assertEquals(1, value("SELECT COUNT(*) FROM listing_transfer_submission"));
        assertEquals(0, completionCount());
        signing.perform(completeTransfer(registration, current, "stale-complete", "checked", "774", true, TRANSFER_CONFIRM))
                .andExpect(status().isConflict());
        var eligibility = new com.bkanent.listing.service.ListingActualViewingEligibility(jdbc);
        assertEquals("SIGNING_APPROVAL_DAY", eligibility.check(11, approvedMs).disposition().name());
        assertEquals("BEFORE_SIGNING_APPROVAL", eligibility.check(11, approvedMs - 1).disposition().name());
        long terminatedMs = jdbc.queryForObject("SELECT terminated_ms FROM listing_transfer_termination", Long.class);
        assertEquals(com.bkanent.common.rag.RagErrorCode.SOURCE_VERSION_CONFLICT,
                assertThrows(com.bkanent.common.rag.RagException.class, () -> eligibility.check(11, terminatedMs)).code());
        assertTrue(buyerIds().isEmpty()); // 仍为 ON_SALE 不证明已实际复挂牌。
        signing.perform(appointment(11,18,5,"sales25-terminated-not-relisted",plannedAt,APPOINTMENT)).andExpect(status().isConflict());
        var next = submit("terminate-next", 10);
        assertNotEquals(registration.path("holdId"), next.path("holdId"));
        assertEquals(receipt, accepted(signing.perform(terminateTransfer(registration, approval, "terminate", "withdrawn",
                "774", true, TERMINATE)).andExpect(status().isOk()).andReturn()));
        signing.perform(terminateTransfer(registration, approval, "terminate", "different", "774", true, TERMINATE))
                .andExpect(status().isConflict());
        assertEquals(next.path("holdId").asText(), jdbc.queryForObject(
                "SELECT hold_id FROM listing_signing_primary_hold WHERE listing_id=11", String.class));
        assertEquals(1, value("SELECT COUNT(*) FROM listing_transfer_termination"));
        transferScope.setGrants(List.of());
        signing.perform(terminateTransfer(registration, approval, "terminate", "withdrawn", "774", true, TERMINATE))
                .andExpect(status().isForbidden());
    }

    @Test
    void approvedTransferAndTerminationCompeteUnderOneListingLock() throws Exception {
        var registration = submit("terminate-race", 9);
        var approval = confirmSigning(registration, "terminate-race-approval");
        authorizeTransferReviewer(registration);
        transferScope.setTerminationEnabled(true);
        transferScope.setCompletionEnabled(true);
        signing.perform(transfer(registration, approval, "terminate-race-proof", 0, "synthetic proof", "",
                "2026-12-02T09:00:00Z", "123", TRANSFER)).andExpect(status().isOk());
        var current = transferReview(registration);
        var gate = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var terminate = pool.submit(() -> {
                gate.await(5, TimeUnit.SECONDS);
                return signing.perform(terminateTransfer(registration, approval, "racing-terminal", "withdrawn", "774", true,
                        TERMINATE)).andReturn().getResponse().getStatus();
            });
            var approve = pool.submit(() -> {
                gate.await(5, TimeUnit.SECONDS);
                return signing.perform(completeTransfer(registration, current, "racing-complete", "approved", "774", true,
                        TRANSFER_CONFIRM)).andReturn().getResponse().getStatus();
            });
            assertEquals(java.util.Set.of(200, 409), java.util.Set.of(terminate.get(10, TimeUnit.SECONDS), approve.get(10, TimeUnit.SECONDS)));
            assertEquals(1, completionCount() + value("SELECT COUNT(*) FROM listing_transfer_termination"));
            assertEquals(completionCount(), count("primary_hold"));
        } finally {
            pool.shutdownNow();
        }
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder terminateTransfer(JsonNode registration,
            JsonNode approval, String request, String reason, String actor, boolean admin, List<String> operations) throws Exception {
        var body = json.writeValueAsBytes(Map.of("requestId", request, "approvalId", approval.path("approvalId").asText(),
                "holdId", approval.path("holdId").asText(), "registrationRevision", approval.path("registrationRevision").asLong(),
                "reason", reason));
        return signedAs(body, operations, Map.of("BROKER", 41L), decisionPath(registration, "transfer-review/terminate"),
                admin, actor, HttpMethod.POST);
    }

    private void authorizeTransferReviewer(JsonNode registration) {
        transferScope.setGrants(List.of(new ListingTransferReviewScopeProperties.Grant(774, 11,
                java.util.UUID.fromString(registration.path("signingId").asText()), 123L, null)));
    }

    private long completionCount() {
        return value("SELECT COUNT(*) FROM listing_transfer_completion");
    }

    private JsonNode transferReview(JsonNode registration) throws Exception {
        return accepted(signing.perform(transferReviewRequest(registration, "774", true, TRANSFER_REVIEW))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store")).andReturn());
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder completionRead(JsonNode registration,
            String actor, boolean admin, List<String> operations) {
        return signedAs(new byte[0], operations, Map.of("BROKER", 41L), decisionPath(registration, "transfer-review/completion"),
                admin, actor, HttpMethod.GET);
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder transferReviewRequest(JsonNode registration,
            String actor, boolean admin, List<String> operations) {
        return signedAs(new byte[0], operations, Map.of("BROKER", 41L), decisionPath(registration, "transfer-review/current"),
                admin, actor, HttpMethod.GET);
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder completeTransfer(JsonNode registration,
            JsonNode proof, String request, String reason, String actor, boolean admin, List<String> operations) throws Exception {
        return transferDecision(registration, proof, request, reason, actor, admin, operations, "confirm");
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder returnTransfer(JsonNode registration,
            JsonNode proof, String request, String reason, String actor, boolean admin, List<String> operations) throws Exception {
        return transferDecision(registration, proof, request, reason, actor, admin, operations, "return");
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder transferDecision(JsonNode registration,
            JsonNode proof, String request, String reason, String actor, boolean admin, List<String> operations,
            String action) throws Exception {
        byte[] body = json.writeValueAsBytes(Map.of("requestId", request, "approvalId", proof.path("approvalId").asText(),
                "holdId", proof.path("holdId").asText(), "registrationRevision", proof.path("registrationRevision").asLong(),
                "submissionId", proof.path("submissionId").asText(), "evidenceRevision", proof.path("evidenceRevision").asLong(),
                "contentDigest", proof.path("contentDigest").asText(), "reason", reason));
        return signedAs(body, operations, Map.of("BROKER", 41L), decisionPath(registration, "transfer-review/" + action),
                admin, actor, HttpMethod.POST);
    }

    @Test
    void marketingCandidateUsesAuthorityFromTheRealApprovalAndCompletionChainWithoutPrivateEvidence() throws Exception {
        String path = "/listings/business/v1/marketing-candidates";
        insert(12);
        jdbc.update("UPDATE listing_info SET status='SOLD' WHERE id=12"); // no transferred fact for the impostor
        var original = submit("case-chain", 9);
        assertEquals(List.of("11"), candidateRefs(marketingCandidates(path, "{\"marketingUse\":\"FOR_SALE\"}", "123", List.of("listing.read"))));
        assertTrue(candidateRefs(marketingCandidates(path, "{\"marketingUse\":\"COMPLETED_CASE\"}", "123", List.of("listing.read"))).isEmpty());
        var approval = confirmSigning(original, "case-chain-approval");
        assertTrue(candidateRefs(marketingCandidates(path, "{}", "123", List.of("listing.read"))).isEmpty());
        var showcase = marketingCandidates(path, "{\"marketingUse\":\"SHOWCASE\"}", "123", List.of("listing.read"));
        assertEquals(List.of("11"), candidateRefs(showcase));
        assertEquals("ON_SALE", showcase.at("/items/0/listingStatus").asText());
        assertTrue(showcase.at("/items/0/basisRef").asText().startsWith("signing-approval:"));

        authorizeTransferReviewer(original);
        transferScope.setCompletionEnabled(true);
        transferScope.setReturnEnabled(true);
        signing.perform(transfer(original, approval, "case-evidence-first", 0, "unique protected transfer material",
                "", "2026-12-02T09:00:00Z", "123", TRANSFER)).andExpect(status().isOk());
        var returning = transferReview(original);
        signing.perform(returnTransfer(original, returning, "old-case-return", "合成退回旧材料",
                "774", true, TRANSFER_RETURN)).andExpect(status().isOk());
        assertTrue(candidateRefs(marketingCandidates(path, "{\"marketingUse\":\"COMPLETED_CASE\"}", "123", List.of("listing.read"))).isEmpty());
        signing.perform(transfer(original, approval, "case-evidence-corrected", 1, "unique protected transfer material",
                "合成补齐", "2026-12-02T09:00:00Z", "123", TRANSFER)).andExpect(status().isOk());
        var completedProof = transferReview(original);
        var completed = accepted(signing.perform(completeTransfer(original, completedProof, "case-confirmed", "verified",
                "774", true, TRANSFER_CONFIRM)).andExpect(status().isOk()).andReturn());

        String claims = "{\"marketingUse\":\"COMPLETED_CASE\",\"includeStatuses\":[\"ON_SALE\"],\"excludeStatuses\":[\"SOLD\"],\"pageSize\":1}";
        var cases = marketingCandidates(path, claims, "123", List.of("listing.read"));
        assertEquals(List.of("11"), candidateRefs(cases));
        assertEquals("SOLD", cases.at("/items/0/listingStatus").asText());
        assertEquals("ON_SALE", cases.at("/items/0/actualListingStatus").asText());
        assertFalse(cases.has("nextCursor"));
        assertEquals("listing-v5", cases.at("/items/0/listingVersion").asText());
        assertTrue(cases.at("/items/0/basisRef").asText().matches("transfer-completion:[a-f0-9]{64}"));
        assertEquals("2026-12-02T09:00:00Z", cases.at("/items/0/observedAt").asText());
        assertEquals(cases, marketingCandidates(path, claims, "123", List.of("listing.read")));
        var check = marketingPointRequest(path, cases.path("items").get(0), "123");
        var checked = accepted(registrationMvc.perform(check).andExpect(status().isOk()).andReturn());
        assertEquals(cases.path("items").get(0), checked);
        registrationMvc.perform(marketingPointRequest(path, showcase.path("items").get(0), "123"))
                .andExpect(status().isForbidden());
        assertFalse(cases.toString().contains("protected transfer material"));
        assertFalse(cases.toString().contains(original.path("signingId").asText()));
        assertTrue(candidateRefs(marketingCandidates(path, "{\"marketingUse\":\"SHOWCASE\"}", "123", List.of("listing.read"))).isEmpty());
        for (String acceptedFilters : List.of("", ",\"includeStatuses\":[\"ON_SALE\"]", ",\"excludeStatuses\":[\"SOLD\"]")) {
            assertEquals(List.of("11"), candidateRefs(marketingCandidates(path,
                    "{\"marketingUse\":\"COMPLETED_CASE\"" + acceptedFilters + "}", "123", List.of("listing.read"))));
        }
        for (String rejectedFilters : List.of(",\"includeStatuses\":[\"SOLD\"]", ",\"excludeStatuses\":[\"ON_SALE\"]",
                ",\"includeStatuses\":[\"ON_SALE\",\"SOLD\"],\"excludeStatuses\":[\"ON_SALE\"]")) {
            assertTrue(candidateRefs(marketingCandidates(path,
                    "{\"marketingUse\":\"COMPLETED_CASE\"" + rejectedFilters + "}", "123", List.of("listing.read"))).isEmpty());
        }
        assertTrue(candidateRefs(marketingCandidates(path, claims, "999", List.of("listing.read.all"))).isEmpty());
        assertTrue(buyerIds().isEmpty());
        signing.perform(appointment(11, 18, 5, "case-not-available", plannedAt, APPOINTMENT)).andExpect(status().isConflict());

        jdbc.update("UPDATE listing_info SET status='SOLD' WHERE id=11");
        var actualSold = marketingCandidates(path,
                "{\"marketingUse\":\"COMPLETED_CASE\",\"includeStatuses\":[\"SOLD\"]}", "123", List.of("listing.read"));
        assertEquals(List.of("11"), candidateRefs(actualSold)); // listing 12 still lacks a completion.
        assertEquals("SOLD", actualSold.at("/items/0/actualListingStatus").asText());
        assertEquals(cases.at("/items/0/basisRef"), actualSold.at("/items/0/basisRef"));
        assertTrue(candidateRefs(marketingCandidates(path, claims, "123", List.of("listing.read"))).isEmpty());

        jdbc.update("UPDATE listing_info SET status='ON_SALE' WHERE id=11");
        // 只在夹具复现互相冲突的已存记录；真实接口不允许把办结材料退回为作废。
        jdbc.update("""
                INSERT INTO listing_transfer_return(return_id,listing_id,signing_id,submission_id,evidence_revision,
                    actor_user_id,request_id,request_hash,reason,returned_ms)
                SELECT ?,listing_id,signing_id,submission_id,evidence_revision,774,'fixture-same-evidence-return',?,
                       '合成冲突证据',confirmed_ms FROM listing_transfer_completion WHERE listing_id=11
                """, UUID.randomUUID().toString(), new byte[32]);
        assertTrue(candidateRefs(marketingCandidates(path, claims, "123", List.of("listing.read"))).isEmpty());
        registrationMvc.perform(marketingPointRequest(path, cases.path("items").get(0), "123"))
                .andExpect(status().isForbidden());
        assertEquals(completed, accepted(signing.perform(completeTransfer(original, completedProof, "case-confirmed", "verified",
                "774", true, TRANSFER_CONFIRM)).andExpect(status().isOk()).andReturn()));
        jdbc.update("DELETE FROM listing_transfer_return WHERE request_id='fixture-same-evidence-return'");
        jdbc.update("""
                INSERT INTO listing_transfer_termination(termination_id,listing_id,signing_id,approval_id,released_hold_id,
                    revision_before,revision_after,actor_user_id,request_id,request_hash,reason,terminated_ms)
                SELECT ?,listing_id,signing_id,approval_id,hold_id,signing_revision,signing_revision+1,
                       774,'fixture-terminated-evidence',?,'合成迁移冲突',confirmed_ms FROM listing_transfer_completion
                       WHERE listing_id=11
                """, UUID.randomUUID().toString(), new byte[32]);
        assertTrue(candidateRefs(marketingCandidates(path, claims, "123", List.of("listing.read"))).isEmpty());
        registrationMvc.perform(marketingPointRequest(path, cases.path("items").get(0), "123"))
                .andExpect(status().isForbidden());
        jdbc.update("DELETE FROM listing_transfer_termination WHERE request_id='fixture-terminated-evidence'");
        jdbc.update("""
                INSERT INTO listing_signing_cancellation(cancellation_id,listing_id,signing_id,released_hold_id,
                    actor_user_id,request_id,request_hash,reason,revision_before,revision_after,cancelled_ms)
                SELECT ?,listing_id,signing_id,hold_id,774,'fixture-cancelled-evidence',?,'合成迁移冲突',
                       signing_revision-1,signing_revision,confirmed_ms FROM listing_transfer_completion WHERE listing_id=11
                """, UUID.randomUUID().toString(), new byte[32]);
        assertTrue(candidateRefs(marketingCandidates(path, claims, "123", List.of("listing.read"))).isEmpty());
        registrationMvc.perform(marketingPointRequest(path, cases.path("items").get(0), "123"))
                .andExpect(status().isForbidden());
        jdbc.update("DELETE FROM listing_signing_cancellation WHERE request_id='fixture-cancelled-evidence'");
        assertEquals(cases, marketingCandidates(path, claims, "123", List.of("listing.read")));
        jdbc.update("UPDATE listing_transfer_completion SET content_digest=? WHERE listing_id=11", new byte[32]);
        assertTrue(candidateRefs(marketingCandidates(path, claims, "123", List.of("listing.read"))).isEmpty());
        assertTrue(candidateRefs(marketingCandidates(path, "{\"marketingUse\":\"SHOWCASE\"}", "123", List.of("listing.read"))).isEmpty());
    }

    private static final String VIEWING_SECRET = "synthetic-key-only-for-actual-viewing-provider";
    private static final String VIEWING_KEY = "customer-read-current";
    private static final String VIEWING_WRITE = com.bkanent.common.rag.ListingActualViewingCheckRequest.CUSTOMER_OPERATION;

    private ListingAuthorizationProperties viewingAuthority() {
        var props = new ListingAuthorizationProperties();
        props.setAuthorityPublicKeys(Map.of(KEY_ID, ServiceIdentityCrypto.encodePublicKey(authority.getPublic())));
        return props;
    }

    private com.bkanent.listing.rag.ListingRagIdentity viewingIdentity() {
        var callers = new com.bkanent.listing.config.ListingRagProperties();
        for (String name : List.of("customer-service", "agent-service")) {
            var caller = new com.bkanent.listing.config.ListingRagProperties.TrustedCaller();
            caller.setCallerService(name);
            caller.setSecret(VIEWING_SECRET);
            callers.getTrustedCallers().put("customer-service".equals(name) ? VIEWING_KEY : "agent-current", caller);
        }
        return new com.bkanent.listing.rag.ListingRagIdentity(callers,
                new org.springframework.beans.factory.support.StaticListableBeanFactory()
                        .getBeanProvider(com.bkanent.common.rpc.RagPrincipalRpcService.class));
    }

    private com.bkanent.listing.rpc.ListingActualViewingRpcServiceImpl actualViewingRpc() {
        return new com.bkanent.listing.rpc.ListingActualViewingRpcServiceImpl(viewingIdentity(), viewingAuthority(),
                new com.bkanent.listing.service.ListingActualViewingEligibility(jdbc), jdbc, tx.getTransactionManager());
    }

    private com.bkanent.common.authz.AuthzResponse viewingEvidence(String audience, List<String> grants, Map<String, Long> ids) {
        return viewingEvidence(audience, grants, ids, "444");
    }

    private com.bkanent.common.authz.AuthzResponse viewingEvidence(String audience, List<String> grants,
                                                                   Map<String, Long> ids, String actor) {
        var mockRequest = signedFor(audience, new byte[0], grants, ids,
                "/customers/9/actual-viewings", false, actor, HttpMethod.POST)
                .buildRequest(new org.springframework.mock.web.MockServletContext());
        return com.bkanent.common.authz.AuthzWireCodec.decodeResponse(mockRequest.getHeader(
                com.bkanent.common.authz.AuthzTransportHeaders.RESPONSE_HEADER));
    }

    private com.bkanent.common.rag.ListingActualViewingCheckRequest viewingCheck(long listing, long when,
            com.bkanent.common.authz.AuthzResponse evidence) {
        return new com.bkanent.common.rag.ListingActualViewingCheckRequest(1, java.util.UUID.randomUUID().toString(),
                listing, when, com.bkanent.common.authz.AuthzCanonicalHash.signedResponseHash(evidence));
    }

    private com.bkanent.common.rag.RagAuthEnvelope viewingProof(
            com.bkanent.common.rag.ListingActualViewingCheckRequest request, String caller, String actor) {
        return viewingProof(request, request.requestId(), caller, actor);
    }

    private com.bkanent.common.rag.RagAuthEnvelope viewingProof(Object request, String requestId, String caller, String actor) {
        long now = Instant.now().getEpochSecond();
        return com.bkanent.common.rag.RagRequestSigner.sign(new com.bkanent.common.rag.RagAuthEnvelope(1,
                "customer-service".equals(caller) ? VIEWING_KEY : "agent-current", "listing-master-service", caller,
                com.bkanent.common.rag.RagOperation.READ, requestId,
                com.bkanent.common.rag.RagCanonicalHash.requestHash(request), com.bkanent.common.rag.RagActorMode.USER,
                actor, now, now + 10, null, null), VIEWING_SECRET.getBytes(StandardCharsets.UTF_8));
    }

    // 跨域演练只替换既有合成身份服务的卖方证明，原签约、材料和审核仍走真实签名 HTTP。
    OwnerTradeListingRehearsal ownerTradeBridge(String authorityKeyId, java.security.PublicKey authorityKey, String secret,
            UUID sellerAttestation,long sellerRevision) throws Exception {
        doAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            assertEquals(901L, (long) call.getArgument(4));
            return new ListingSigningIdentityReceipt(1,"owner-trade-bridge","f".repeat(64),Instant.now().getEpochSecond()+20,
                new ListingSigningIdentityReceipt.Party(call.<Long>getArgument(3),"11111111-1111-4111-8111-111111111111",1),
                new ListingSigningIdentityReceipt.Party(901,sellerAttestation.toString(),sellerRevision));
        }).when(signingIdentities).verify(anyString(), anyLong(), anyLong(), anyLong(), anyLong());
        var registered=submitForCompany("owner-trade-bridge");
        var approved=confirmSigning(registered,"owner-trade-bridge-approval");
        transferScope.setQueueCompanyIds(java.util.Set.of(101L));transferScope.setCompletionEnabled(true);
        var broker=Map.of("BROKER",41L,"COMPANY",101L);var company=Map.of("COMPANY",101L);
        String submission=decisionPath(registered,"transfer-submissions");
        String review=decisionPath(registered,"transfer-review");
        var body=json.createObjectNode().put("requestId","owner-trade-bridge-material").put("approvalId",approved.path("approvalId").asText())
            .put("holdId",approved.path("holdId").asText()).put("expectedRegistrationRevision",approved.path("registrationRevision").asLong())
            .put("expectedEvidenceRevision",0).put("reportedTransferredAt","2026-12-02T09:00:00Z").put("evidenceNote","synthetic private source");
        body.putArray("attachmentIds");
        signing.perform(signedAs(json.writeValueAsBytes(body),TRANSFER,broker,submission,false,"123",HttpMethod.POST)).andExpect(status().isOk());
        var current=accepted(signing.perform(signedAs(new byte[0],TRANSFER_CONFIRM,company,review+"/current",false,"774",HttpMethod.GET)).andExpect(status().isOk()).andReturn());
        var completed=accepted(signing.perform(companyTransferDecision(registered,current,"owner-trade-bridge-complete",company,"774",TRANSFER_CONFIRM,"confirm")).andExpect(status().isOk()).andReturn());
        UUID completion=UUID.fromString(completed.path("completionId").asText());
        var config=new com.bkanent.listing.config.ListingRagProperties();
        config.setOwnerTradeInterviewSecret(secret);
        var identity=new ListingRagIdentity(config,new org.springframework.beans.factory.support.StaticListableBeanFactory()
                   .getBeanProvider(com.bkanent.common.rpc.RagPrincipalRpcService.class));
        var authorityConfig=new ListingAuthorizationProperties();authorityConfig.setEnabled(true);
        authorityConfig.setAuthorityPublicKeys(Map.of(authorityKeyId,ServiceIdentityCrypto.encodePublicKey(authorityKey)));
        var rpc=new com.bkanent.listing.rpc.ListingBusinessSourceRpcServiceImpl(identity,authorityConfig,businessSource,
                new com.bkanent.listing.source.ListingMarketingCandidateService(businessSource,""),json);
        org.springframework.test.util.ReflectionTestUtils.setField(rpc,"ownerTradeInterview",
                new com.bkanent.listing.service.ListingOwnerTradeInterviewSource(jdbc,tx.getTransactionManager(),transferService,transferQueueFixture));
        return new OwnerTradeListingRehearsal(this,rpc,UUID.fromString(registered.path("signingId").asText()),completion);
    }

    void voidOwnerTradeBridge(UUID signingId,UUID completionId) throws Exception {
        var company=Map.of("COMPANY",101L);
        String vp=decisionPath(json.createObjectNode().put("signingId",signingId.toString()),"transfer-review")+"/completion/"+completionId+"/void";
        var initiate=List.of("listing.transfer.void.initiate");var confirm=List.of("listing.transfer.void.confirm");
        var ready=accepted(signing.perform(signedAs(new byte[0],initiate,company,vp,false,"777",HttpMethod.GET)).andExpect(status().isOk()).andReturn());
        var proposed=accepted(signing.perform(signedAs(json.writeValueAsBytes(Map.of("requestId","owner-trade-bridge-void","completionDigest",ready.path("completionDigest").asText(),"reason","合成独立作废理由")),initiate,company,vp,false,"777",HttpMethod.POST)).andExpect(status().isOk()).andReturn());
        String verify=vp+"/"+proposed.path("proposalId").asText()+"/confirm";
        signing.perform(signedAs(json.writeValueAsBytes(Map.of("requestId","owner-trade-bridge-void-confirm","completionDigest",ready.path("completionDigest").asText(),"proposalDigest",proposed.path("proposalDigest").asText())),confirm,company,verify,false,"776",HttpMethod.POST)).andExpect(status().isOk());
    }

    private static final String OWNER_TRADE_INTERVIEW_SECRET="synthetic-interview-listing-proof-key-0123456789";
    private static final String OWNER_TRADE_INTERVIEW_KEY="interview-owner-trade-current";
    private com.bkanent.common.interview.OwnerTradeInterview.TradeReply ownerTradeRead(JsonNode registered,String completion,
              String actor,long company,List<String> ops,boolean tamper){
        var config=new com.bkanent.listing.config.ListingRagProperties();
        config.setOwnerTradeInterviewSecret(OWNER_TRADE_INTERVIEW_SECRET);
        var identity=new ListingRagIdentity(config,new org.springframework.beans.factory.support.StaticListableBeanFactory()
                   .getBeanProvider(com.bkanent.common.rpc.RagPrincipalRpcService.class));
        var authority=viewingAuthority();authority.setEnabled(true);
        var rpc=new com.bkanent.listing.rpc.ListingBusinessSourceRpcServiceImpl(identity,authority,null,null,json);
        org.springframework.test.util.ReflectionTestUtils.setField(rpc,"ownerTradeInterview",
                new com.bkanent.listing.service.ListingOwnerTradeInterviewSource(jdbc,tx.getTransactionManager(),transferService,transferQueueFixture));
        var signed=viewingEvidence("interview-service",ops,Map.of("BROKER",41L,"COMPANY",company),actor);
        var request=new com.bkanent.common.interview.OwnerTradeInterview.TradeRequest(UUID.randomUUID().toString(),11,
                UUID.fromString(registered.path("signingId").asText()),UUID.fromString(completion),
                com.bkanent.common.interview.OwnerTradeInterview.Purpose.OPEN,
                com.bkanent.common.authz.AuthzCanonicalHash.signedResponseHash(signed));
        long now=Instant.now().getEpochSecond();
        var wire=com.bkanent.common.rag.RagRequestSigner.sign(new com.bkanent.common.rag.RagAuthEnvelope(1,
            OWNER_TRADE_INTERVIEW_KEY,"listing-master-service","interview-service",com.bkanent.common.rag.RagOperation.READ,
            request.requestId(),tamper?"c".repeat(64):request.hash(),com.bkanent.common.rag.RagActorMode.USER,actor,now,now+8,null,null),
            OWNER_TRADE_INTERVIEW_SECRET.getBytes(StandardCharsets.UTF_8));
        var reply=rpc.ownerTradeInterview(request,wire,signed);
        com.bkanent.common.rag.RagRequestSigner.verify(reply.proof(),reply.facts().proofHash(request.hash()),"interview-service",
            com.bkanent.common.rag.RagOperation.READ,request.requestId(),null,new com.bkanent.common.rag.RagSigningKey(
            OWNER_TRADE_INTERVIEW_KEY,"listing-master-service",null,java.util.Set.of(com.bkanent.common.rag.RagOperation.READ),
            OWNER_TRADE_INTERVIEW_SECRET.getBytes(StandardCharsets.UTF_8)),Instant.now());
        return reply;
    }

    @Test
    void ownerTradeInterviewUsesOnlyTheExactRealCompletedAndIndependentlyVoidedSource() throws Exception {
        var ops=List.of("interview.initiate","customer.read",ListingTransferEvidenceService.OPERATION);
        var registration=submitForCompany("owner-trade-source");
        String none=UUID.randomUUID().toString();
        assertThrows(com.bkanent.common.rag.RagException.class,()->ownerTradeRead(registration,none,"123",101,ops,false));
        var approval=confirmSigning(registration,"owner-trade-approval");
        assertThrows(com.bkanent.common.rag.RagException.class,()->ownerTradeRead(registration,none,"123",101,ops,false));
        transferScope.setQueueCompanyIds(java.util.Set.of(101L));transferScope.setCompletionEnabled(true);
        var broker=Map.of("BROKER",41L,"COMPANY",101L);var company=Map.of("COMPANY",101L);
        String submission=decisionPath(registration,"transfer-submissions");
        String review=decisionPath(registration,"transfer-review");
        var body=json.createObjectNode().put("requestId","interview-source-material").put("approvalId",approval.path("approvalId").asText())
            .put("holdId",approval.path("holdId").asText()).put("expectedRegistrationRevision",approval.path("registrationRevision").asLong())
            .put("expectedEvidenceRevision",0).put("reportedTransferredAt","2026-12-02T09:00:00Z").put("evidenceNote","synthetic private source");
        body.putArray("attachmentIds");
        signing.perform(signedAs(json.writeValueAsBytes(body),TRANSFER,broker,submission,false,"123",HttpMethod.POST)).andExpect(status().isOk());
        var current=accepted(signing.perform(signedAs(new byte[0],TRANSFER_CONFIRM,company,review+"/current",false,"774",HttpMethod.GET)).andExpect(status().isOk()).andReturn());
        assertThrows(com.bkanent.common.rag.RagException.class,()->ownerTradeRead(registration,none,"123",101,ops,false));
        var completed=accepted(signing.perform(companyTransferDecision(registration,current,"interview-source-complete",company,"774",TRANSFER_CONFIRM,"confirm")).andExpect(status().isOk()).andReturn());
        String completion=completed.path("completionId").asText();
        var f=ownerTradeRead(registration,completion,"123",101,ops,false).facts();
        assertEquals(com.bkanent.common.interview.OwnerTradeInterview.Outcome.SUCCESS,f.outcome());
        assertEquals("22222222-2222-4222-8222-222222222222",f.attestationId());
        assertEquals(2,f.identityRevision());
        assertEquals(101,f.companyId());
        assertFalse(json.writeValueAsString(f).contains("synthetic private source"));
        assertThrows(com.bkanent.common.rag.RagException.class,()->ownerTradeRead(registration,completion,"124",101,ops,false));
        assertThrows(com.bkanent.common.rag.RagException.class,()->ownerTradeRead(registration,completion,"123",102,ops,false));
        assertThrows(com.bkanent.common.rag.RagException.class,()->ownerTradeRead(registration,completion,"123",101,List.of("customer.read","interview.initiate"),false));
        assertThrows(com.bkanent.common.rag.RagException.class,()->ownerTradeRead(registration,completion,"123",101,ops,true));
        String vp=review+"/completion/"+completion+"/void";
        var initiate=List.of("listing.transfer.void.initiate");var confirm=List.of("listing.transfer.void.confirm");
        var ready=accepted(signing.perform(signedAs(new byte[0],initiate,company,vp,false,"777",HttpMethod.GET)).andExpect(status().isOk()).andReturn());
        var proposed=accepted(signing.perform(signedAs(json.writeValueAsBytes(Map.of("requestId","interview-source-void","completionDigest",ready.path("completionDigest").asText(),"reason","合成独立作废理由")),initiate,company,vp,false,"777",HttpMethod.POST)).andExpect(status().isOk()).andReturn());
        assertEquals(f,ownerTradeRead(registration,completion,"123",101,ops,false).facts());
        String verify=vp+"/"+proposed.path("proposalId").asText()+"/confirm";
        signing.perform(signedAs(json.writeValueAsBytes(Map.of("requestId","interview-source-void-confirm","completionDigest",ready.path("completionDigest").asText(),"proposalDigest",proposed.path("proposalDigest").asText())),confirm,company,verify,false,"776",HttpMethod.POST)).andExpect(status().isOk());
        var voided=ownerTradeRead(registration,completion,"123",101,ops,false).facts();
        assertEquals(com.bkanent.common.interview.OwnerTradeInterview.Outcome.FAILURE,voided.outcome());
        assertNotEquals(f.sourceRef(),voided.sourceRef());assertEquals(f.completedMs(),voided.completedMs());
        assertEquals(f.sellerProfileId(),voided.sellerProfileId());assertNotNull(voided.voidConfirmationId());
    }

    @Test
    void actualViewingRpcRequiresExactCustomerAuthorityAndPayload() {
        var rpc = actualViewingRpc();
        long past = System.currentTimeMillis() - 1000;
        var evidence = viewingEvidence("customer-service", List.of(VIEWING_WRITE), Map.of("BROKER", 54L));
        var request = viewingCheck(11, past, evidence);
        var proof = viewingProof(request, "customer-service", "444");
        var result = rpc.check(request, proof, evidence);
        assertEquals("ON_SALE_AT_CHECK", result.disposition().name());
        assertEquals(request.requestId(), result.requestId());
        assertEquals(past, result.occurredMs());
        assertEquals(11, result.listingId());
        assertFalse(com.bkanent.common.authz.AuthzRequestScope.present());

        var edited = new com.bkanent.common.rag.ListingActualViewingCheckRequest(1, request.requestId(), 11,
                past - 1, request.authorizationEvidenceHash());
        assertThrows(com.bkanent.common.rag.RagException.class, () -> rpc.check(edited, proof, evidence));
        assertThrows(com.bkanent.common.rag.RagException.class,
                () -> rpc.check(request, viewingProof(request, "customer-service", "123"), evidence));

        var agent = viewingEvidence("agent-service", List.of(VIEWING_WRITE), Map.of("BROKER", 54L));
        var agentRequest = viewingCheck(11, past, agent);
        assertThrows(com.bkanent.common.rag.RagException.class,
                () -> rpc.check(agentRequest, viewingProof(agentRequest, "customer-service", "444"), agent));
        assertThrows(com.bkanent.common.rag.RagException.class,
                () -> rpc.check(agentRequest, viewingProof(agentRequest, "agent-service", "444"), agent));

        for (var forbidden : List.of(viewingEvidence("customer-service", List.of("customer.viewing.read.own"),
                            Map.of("BROKER", 54L)), viewingEvidence("customer-service", List.of(VIEWING_WRITE), Map.of()))) {
            var unknown = viewingCheck(11, past, forbidden);
            assertEquals(com.bkanent.common.rag.RagErrorCode.FORBIDDEN,
                    assertThrows(com.bkanent.common.rag.RagException.class,
                            () -> rpc.check(unknown, viewingProof(unknown, "customer-service", "444"), forbidden)).code());
            assertFalse(com.bkanent.common.authz.AuthzRequestScope.present());
        }
    }

    @Test
    void appointmentHistoryRpcBindsArchiveAndPageToSignedCustomerAndCurrentListingScope() {
        var rpc = new com.bkanent.listing.rpc.ListingAppointmentHistoryRpcServiceImpl(viewingIdentity(), viewingAuthority(),
                new com.bkanent.listing.service.ListingAppointmentLifecycleService(jdbc, tx.getTransactionManager()));
        String buyer = "10000000-0000-4000-8000-000000000001";
        String id = "90000000-0000-4000-8000-000000000001";
        historyAppointment(id, buyer, 11, 123, 41, 100);
        var grants = List.of("listing.read", ListingAppointmentLifecycleService.READ,
                "customer.temporary-buyer.read.own", "customer.viewing.read.own");
        var evidence = viewingEvidence("customer-service", grants, Map.of("BROKER", 41L), "123");
        String signed = com.bkanent.common.authz.AuthzCanonicalHash.signedResponseHash(evidence);
        String requestId = java.util.UUID.randomUUID().toString();
        var request = new com.bkanent.common.rag.ListingAppointmentHistoryRequest(1, requestId, buyer, 1, "", "a".repeat(64), signed);
        var proof = viewingProof(request, requestId, "customer-service", "123");
        assertEquals(id, rpc.history(request, proof, evidence).items().get(0).appointmentId());
        var altered = new com.bkanent.common.rag.ListingAppointmentHistoryRequest(1, requestId, buyer, 2, "", "b".repeat(64), signed);
        assertThrows(com.bkanent.common.rag.RagException.class, () -> rpc.history(altered, proof, evidence));
        var wrongActor = viewingProof(request, requestId, "customer-service", "555");
        assertThrows(com.bkanent.common.rag.RagException.class, () -> rpc.history(request, wrongActor, evidence));
        var wrongCaller = viewingProof(request, requestId, "agent-service", "123");
        assertThrows(com.bkanent.common.rag.RagException.class, () -> rpc.history(request, wrongCaller, evidence));
        var missing = viewingEvidence("customer-service", List.of("listing.read", ListingAppointmentLifecycleService.READ),
                Map.of("BROKER", 41L), "123");
        var limited = new com.bkanent.common.rag.ListingAppointmentHistoryRequest(1, requestId, buyer, 1, "", "a".repeat(64),
                com.bkanent.common.authz.AuthzCanonicalHash.signedResponseHash(missing));
        assertThrows(com.bkanent.common.rag.RagException.class,
                () -> rpc.history(limited, viewingProof(limited, requestId, "customer-service", "123"), missing));
        jdbc.update("UPDATE listing_info SET owner_user_id=444 WHERE id=11");
        assertTrue(rpc.history(request, proof, evidence).items().isEmpty());
        assertFalse(com.bkanent.common.authz.AuthzRequestScope.present());
    }

    private com.bkanent.listing.rpc.ListingDirectActualViewingRpcServiceImpl directViewingRpc() {
        return new com.bkanent.listing.rpc.ListingDirectActualViewingRpcServiceImpl(viewingIdentity(), viewingAuthority(),
                new com.bkanent.listing.service.ListingActualViewingEligibility(jdbc), jdbc, tx.getTransactionManager());
    }

    private com.bkanent.common.rag.ListingDirectActualViewingCheckRequest directViewing(long listing, long version, long when,
            com.bkanent.common.authz.AuthzResponse evidence) {
        return new com.bkanent.common.rag.ListingDirectActualViewingCheckRequest(1, java.util.UUID.randomUUID().toString(),
                listing, version, when, com.bkanent.common.authz.AuthzCanonicalHash.signedResponseHash(evidence));
    }

    private com.bkanent.common.rpc.ListingActualViewingRpcService.Result directCheck(long listing, long version, long when,
            com.bkanent.common.authz.AuthzResponse scope) {
        var request = directViewing(listing, version, when, scope);
        return directViewingRpc().check(request,
                viewingProof(request, request.requestId(), "customer-service", scope.context().actorId()), scope);
    }

    @Test
    void directViewingRequiresListingReadOwnershipAndExactVisibleVersion() {
        long past = System.currentTimeMillis() - 1000;
        var ownsBoth = viewingEvidence("customer-service", List.of(VIEWING_WRITE, "listing.read"), Map.of("BROKER", 54L), "123");
        var legacyBroker = viewingEvidence("customer-service", List.of(VIEWING_WRITE, "listing.read"), Map.of("BROKER", 41L));
        var writeOnly = viewingEvidence("customer-service", List.of(VIEWING_WRITE), Map.of("BROKER", 41L), "123");
        var listingOnly = viewingEvidence("customer-service", List.of("listing.read"), Map.of("BROKER", 41L), "123");
        for (var unauthorized : List.of(legacyBroker, writeOnly, listingOnly)) {
            assertEquals(com.bkanent.common.rag.RagErrorCode.FORBIDDEN, assertThrows(com.bkanent.common.rag.RagException.class,
                    () -> directCheck(11, 5, past, unauthorized)).code());
        }
        var result = directCheck(11, 5, past, ownsBoth);
        assertEquals(5, result.listingVersion());
        assertEquals(past, result.occurredMs());
        assertEquals(com.bkanent.common.rag.RagErrorCode.SOURCE_VERSION_CONFLICT,
                assertThrows(com.bkanent.common.rag.RagException.class, () -> directCheck(11, 4, past, ownsBoth)).code());

        var request = directViewing(11, 5, past, ownsBoth);
        var proof = viewingProof(request, request.requestId(), "customer-service", "123");
        var changed = new com.bkanent.common.rag.ListingDirectActualViewingCheckRequest(1, request.requestId(), 11,
                4, past, request.authorizationEvidenceHash());
        assertThrows(com.bkanent.common.rag.RagException.class, () -> directViewingRpc().check(changed, proof, ownsBoth));
        var wide = viewingEvidence("customer-service", List.of(VIEWING_WRITE, "listing.read.all"), Map.of("BROKER", 54L));
        assertEquals(11, directCheck(11, 5, past, wide).listingId());
        jdbc.update("UPDATE listing_info SET owner_user_id=NULL WHERE id=11");
        assertEquals(11, directCheck(11, 5, past, legacyBroker).listingId());
        jdbc.update("UPDATE listing_info SET status='SOLD' WHERE id=11");
        assertEquals(com.bkanent.common.rag.RagErrorCode.FORBIDDEN, assertThrows(com.bkanent.common.rag.RagException.class,
                () -> directCheck(11, 5, past, wide)).code());
        assertFalse(com.bkanent.common.authz.AuthzRequestScope.present());
    }

    @Test
    void actualViewingAuthoritySeparatesBeforeApprovalFromNewAppointmentsAndOtherListings() throws Exception {
        insert(12);
        var eligibility = new com.bkanent.listing.service.ListingActualViewingEligibility(jdbc);
        var original = submit("history-boundary", 9);
        var scheduled = signing.perform(appointment(11, 18, 5, "before-approval-appointment", plannedAt, APPOINTMENT))
                .andExpect(status().isOk()).andReturn();
        assertEquals("SCHEDULED", accepted(scheduled).path("originalStatus").asText());
        long past = System.currentTimeMillis() - 1000;
        assertEquals("ON_SALE_AT_CHECK", eligibility.check(11, past).disposition().name());

        var approval = confirmSigning(original, "history-boundary-approval");
        long approved = jdbc.queryForObject("SELECT approved_ms FROM listing_signing_approval WHERE listing_id=11", Long.class);
        assertTrue(approved > past);
        var historical = eligibility.check(11, past);
        var directEvidence = viewingEvidence("customer-service", List.of(VIEWING_WRITE, "listing.read"),
                Map.of("BROKER", 41L), "123");
        assertEquals("BEFORE_SIGNING_APPROVAL", directCheck(11, historical.listingVersion(), past, directEvidence).disposition().name());
        assertEquals("SIGNING_APPROVAL_DAY", directCheck(11, historical.listingVersion(), approved, directEvidence)
                .disposition().name());
        var rpc = actualViewingRpc();
        var evidence = viewingEvidence("customer-service", List.of(VIEWING_WRITE), Map.of("BROKER", 54L));
        var request = viewingCheck(11, past, evidence);
        var proof = viewingProof(request, "customer-service", "444");
        var originalTime = rpc.check(request, proof, evidence);
        assertEquals("BEFORE_SIGNING_APPROVAL", originalTime.disposition().name());
        var equalTime = viewingCheck(11, approved, evidence);
        assertEquals("SIGNING_APPROVAL_DAY", rpc.check(equalTime,
                viewingProof(equalTime, "customer-service", "444"), evidence).disposition().name());
        assertEquals(11, historical.listingId());
        assertEquals(past, historical.occurredMs());
        assertEquals(historical, eligibility.check(11, past));
        assertEquals("SIGNING_APPROVAL_DAY", eligibility.check(11, approved).disposition().name());
        for (int i = 0; i < 20 && System.currentTimeMillis() <= approved; i++) Thread.sleep(1);
        assertTrue(System.currentTimeMillis() > approved);
        var boundary = Instant.ofEpochMilli(approved).atZone(java.time.ZoneId.of("Asia/Shanghai")).toLocalDate()
                .plusDays(1).atStartOfDay(java.time.ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli();
        assertEquals(approved+1<boundary?"SIGNING_APPROVAL_DAY":"AFTER_SIGNING_APPROVAL_DAY_ANOMALY",
                eligibility.check(11,approved+1).disposition().name());
        assertEquals("ON_SALE_AT_CHECK", eligibility.check(12, approved).disposition().name());
        signing.perform(appointment(11, 18, 5, "after-approval-appointment", plannedAt, APPOINTMENT))
                .andExpect(status().isConflict());
        assertEquals(List.of(12L), buyerIds());

        authorizeTransferReviewer(original);
        transferScope.setCompletionEnabled(true);
        signing.perform(transfer(original, approval, "history-boundary-transfer", 0, "synthetic history boundary",
                "", "2026-12-02T09:00:00Z", "123", TRANSFER)).andExpect(status().isOk());
        signing.perform(completeTransfer(original, transferReview(original), "history-boundary-confirm", "verified", "774", true, TRANSFER_CONFIRM))
                .andExpect(status().isOk());
        assertEquals(historical, eligibility.check(11, past));
        assertEquals(originalTime, rpc.check(request, viewingProof(request, "customer-service", "444"), evidence));
        assertEquals(1, value("SELECT COUNT(*) FROM listing_viewing_appointment WHERE listing_id=11"));
        assertEquals("ON_SALE", jdbc.queryForObject("SELECT status FROM listing_info WHERE id=11", String.class));
    }

    @Test
    void temporaryViewingVersionDiscoveryUsesExactExistingListingScopeWithoutExposingPrivateDetail() throws Exception {
        var grants = List.of(VIEWING_WRITE, "customer.temporary-buyer.read.own", "listing.read");
        String path = "/listings/11/temporary-actual-viewing-source/v1";
        // 老的 BROKER 值不能盖过新行的明确属人；才有独立广读能力者允许点查。
        jdbc.update("UPDATE listing_info SET owner_user_id=123,broker_id=41,version=9007199254740993 WHERE id=11");
        var result = accepted(registrationMvc.perform(signedAs(new byte[0], grants, Map.of("BROKER", 41L), path,
                false, "123", HttpMethod.GET)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store")).andReturn());
        assertEquals(json.readTree("{\"listingId\":\"11\",\"listingVersion\":\"9007199254740993\"}"), result);
        registrationMvc.perform(signedAs(new byte[0], grants, Map.of("BROKER", 41L), path, false, "124", HttpMethod.GET))
                .andExpect(status().isForbidden());
        registrationMvc.perform(signedAs(new byte[0], List.of(VIEWING_WRITE, "listing.read"), Map.of("BROKER", 41L),
                path, false, "123", HttpMethod.GET)).andExpect(status().isForbidden());
        registrationMvc.perform(signedAs(new byte[0], List.of("customer.temporary-buyer.read.own", "listing.read"),
                Map.of("BROKER", 41L), path, false, "123", HttpMethod.GET)).andExpect(status().isForbidden());
        registrationMvc.perform(signedAs(new byte[0], List.of(VIEWING_WRITE, "customer.temporary-buyer.read.own",
                "listing.read.all"), Map.of("BROKER", 42L), path, false, "124", HttpMethod.GET)).andExpect(status().isOk());

        jdbc.update("UPDATE listing_info SET owner_user_id=NULL,version=17 WHERE id=11");
        var legacy = accepted(registrationMvc.perform(signedAs(new byte[0], grants, Map.of("BROKER", 41L), path,
                false, "124", HttpMethod.GET)).andExpect(status().isOk()).andReturn());
        assertEquals("17", legacy.path("listingVersion").asText());
        jdbc.update("UPDATE listing_info SET status='SOLD' WHERE id=11");
        registrationMvc.perform(signedAs(new byte[0], grants, Map.of("BROKER", 41L), path, false, "124", HttpMethod.GET))
                .andExpect(status().isForbidden());
        jdbc.update("UPDATE listing_info SET status='ON_SALE',deleted=1 WHERE id=11");
        registrationMvc.perform(signedAs(new byte[0], grants, Map.of("BROKER", 41L), path, false, "124", HttpMethod.GET))
                .andExpect(status().isForbidden());
        assertEquals(17L, jdbc.queryForObject("SELECT version FROM listing_info WHERE id=11", Long.class));
        assertEquals(0, value("SELECT COUNT(*) FROM listing_viewing_appointment"));
    }

    @Test
    void bothActualViewingSourcesUseBeijingMidnightAndOnlyTheAuthoritativeApproval() throws Exception {
        var original = submit("formal-viewing-signing-boundary", 9);
        confirmSigning(original, "formal-viewing-signing-boundary-decision");
        long cutoff = Instant.parse("2026-11-30T16:00:00Z").toEpochMilli();
        long approved = cutoff - 1000;
        jdbc.update("UPDATE listing_signing_approval SET approved_ms=? WHERE listing_id=11", approved);
        var evidence = viewingEvidence("customer-service", List.of(VIEWING_WRITE), Map.of("BROKER", 54L));
        long[] occurred = {approved - 1, approved, cutoff - 1, cutoff};
        var directEvidence = viewingEvidence("customer-service", List.of(VIEWING_WRITE, "listing.read"),
                Map.of("BROKER", 41L), "123");
        String[] expected = {"BEFORE_SIGNING_APPROVAL", "SIGNING_APPROVAL_DAY", "SIGNING_APPROVAL_DAY",
                "AFTER_SIGNING_APPROVAL_DAY_ANOMALY"};
        for (int i = 0; i < occurred.length; i++) {
            var request = viewingCheck(11, occurred[i], evidence);
            assertEquals(expected[i], actualViewingRpc().check(request,
                    viewingProof(request, "customer-service", "444"), evidence).disposition().name());
            assertEquals(expected[i], directCheck(11, 5, occurred[i], directEvidence).disposition().name());
        }
    }

    @Test
    void actualViewingAuthorityDoesNotTrustBareSoldOrMissingApproval() throws Exception {
        insert(12);
        jdbc.update("UPDATE listing_info SET status='SOLD' WHERE id=12");
        var eligibility = new com.bkanent.listing.service.ListingActualViewingEligibility(jdbc);
        long past = System.currentTimeMillis() - 1000;
        assertEquals(com.bkanent.common.rag.RagErrorCode.FORBIDDEN,
                assertThrows(com.bkanent.common.rag.RagException.class, () -> eligibility.check(12, past)).code());
        assertEquals(com.bkanent.common.rag.RagErrorCode.INVALID_ARGUMENT,
                assertThrows(com.bkanent.common.rag.RagException.class,
                        () -> eligibility.check(11, System.currentTimeMillis() + 30000)).code());
        var original = submit("missing-approval-history", 9);
        confirmSigning(original, "missing-approval-decision");
        jdbc.update("DELETE FROM listing_signing_approval WHERE listing_id=11");
        assertEquals(com.bkanent.common.rag.RagErrorCode.DEPENDENCY_UNAVAILABLE,
                assertThrows(com.bkanent.common.rag.RagException.class, () -> eligibility.check(11, past)).code());
    }

    record TradeProspectHistory(JsonNode appointment, long actualViewingMs) { }

    TradeProspectHistory openTradeProspectHistory() throws Exception {
        // 让买方经纪先对同一套房预约并核验早前实看；预约本身不等于发生实看。
        when(viewingSources.verify(anyString(), anyLong(), anyLong(), anyLong(), anyLong())).thenAnswer(call ->
                new ListingViewingAppointmentSource(1, "synthetic-dual-viewing", "b".repeat(64),
                        Instant.now().getEpochSecond() + 20, 902));
        assertEquals(11, buyerDetail(11).path("id").asInt());
        var appointment = accepted(signing.perform(dualTradeAppointment("dual-trade-before-approval"))
                .andExpect(status().isOk()).andReturn());
        assertEquals("SCHEDULED", appointment.path("originalStatus").asText());
        long earlier = Instant.parse("2026-11-30T09:00:00Z").toEpochMilli();
        assertEquals("ON_SALE_AT_CHECK", dualActualViewingAt(earlier).disposition().name());
        return new TradeProspectHistory(appointment, earlier);
    }

    void assertTradeProspectClosed(TradeProspectHistory original, String phase) throws Exception {
        assertFalse(buyerIds().contains(11L));
        assertTrue(buyerDetail(11).isNull() || buyerDetail(11).isMissingNode());
        try (var ignored = ListingAuthzScopeFixture.open(false,
                List.of("listing.read"), List.of("listing.read"), Map.of("BROKER", 41L))) {
            var tools = new com.bkanent.listing.tool.ListingTools(management);
            assertNull(tools.getListingSummary(11L));
            assertNull(tools.getListingDetail(11L));
        }
        // 即使检索索引仍返回旧在售提示，也要按当前 Listing 事实清掉这套房。
        var identity = mock(ListingRagIdentity.class);
        when(identity.requireReader(any())).thenReturn(new com.bkanent.common.rag.AuthRagPrincipal(
                456L, "BROKER", true, true, Long.MAX_VALUE));
        var providers = new org.springframework.beans.factory.support.StaticListableBeanFactory();
        com.bkanent.common.rpc.RagRetrievalRpcService retrieval = (request, auth, credentials, scope) ->
                ListingRagFacadeTest.response(request, List.of(ListingRagFacadeTest.candidate(11)));
        providers.addBean("retrieval", retrieval);
        var finder = new ListingRagFacade(identity, mock(ListingRagGrantService.class),
                providers.getBeanProvider(com.bkanent.common.rpc.RagRetrievalRpcService.class), domain.getBaseMapper(),
                new com.bkanent.listing.converter.ListingConverter(),
                new com.bkanent.listing.search.ListingKnowledgeDocumentAssembler(), ListingRagFacadeTest.revisions());
        var found = finder.search(ListingRagFacadeTest.input(null, null, null),
                new com.bkanent.common.rag.RagCredentialContext("synthetic-dual-buyer"), "456");
        assertTrue(found.matches().isEmpty());
        assertTrue(found.retrieval().candidates().isEmpty());
        signing.perform(dualTradeAppointment("dual-trade-denied-" + phase)).andExpect(status().isConflict());
        String appointmentId = original.appointment().path("appointmentId").asText();
        String historyPath = "/listings/11/viewing-appointments/" + appointmentId;
        // 原计划保留，但查看仍须满足房源范围与本人预约归属两道门槛。
        signing.perform(signedAs(new byte[0], List.of("listing.read", ListingAppointmentLifecycleService.READ),
                Map.of("BROKER", 42L), historyPath, false, "456", HttpMethod.GET)).andExpect(status().isForbidden());
        var history = accepted(signing.perform(signedAs(new byte[0], List.of("listing.read.all", ListingAppointmentLifecycleService.READ),
                Map.of("BROKER", 42L), historyPath, false, "456", HttpMethod.GET)).andExpect(status().isOk()).andReturn());
        signing.perform(signedAs(new byte[0], List.of("listing.read.all", ListingAppointmentLifecycleService.READ),
                Map.of("BROKER", 41L), historyPath, false, "123", HttpMethod.GET)).andExpect(status().isForbidden());
        assertEquals(appointmentId, history.path("appointmentId").asText());
        // 原预约行仍可读；隔日预约须按当前签约处分规则取消。
        assertEquals("CANCELLED", history.path("status").asText());
        assertEquals(1, value("SELECT COUNT(*) FROM listing_viewing_appointment"));
        assertEquals(902, value("SELECT buyer_id FROM listing_viewing_appointment WHERE listing_id=11"));
        long approvedAt = jdbc.queryForObject("SELECT approved_ms FROM listing_signing_approval WHERE listing_id=11", Long.class);
        assertEquals(Instant.ofEpochMilli(approvedAt), appointmentReceiptTime(history.path("cancelledAt")));
        assertEquals("SIGNING_APPROVAL_DAY", dualActualViewingAt(approvedAt).disposition().name());
        var past = dualActualViewingAt(original.actualViewingMs());
        assertEquals(original.actualViewingMs(), past.occurredMs());
        assertEquals("BEFORE_SIGNING_APPROVAL", past.disposition().name());
        assertEquals("ON_SALE", jdbc.queryForObject("SELECT status FROM listing_info WHERE id=11", String.class));
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder dualTradeAppointment(String request) throws Exception {
        var body = json.writeValueAsBytes(Map.of("requestId", request, "inquiryId", 18,
                "expectedListingVersion", 5, "plannedAt", plannedAt.toString()));
        return signedAs(body, APPOINTMENT, Map.of("BROKER", 42L), "/listings/11/viewing-appointments", false, "456", HttpMethod.POST);
    }

    private com.bkanent.common.rpc.ListingActualViewingRpcService.Result dualActualViewingAt(long at) {
        var evidence = viewingEvidence("customer-service", List.of(VIEWING_WRITE), Map.of("BROKER", 42L), "456");
        var request = viewingCheck(11, at, evidence);
        return actualViewingRpc().check(request, viewingProof(request, "customer-service", "456"), evidence);
    }

    JsonNode startTradeRehearsal() throws Exception {
        return submit("trade-marketing-jvm", 9);
    }

    void seedTradeCandidatePaging() {
        // 在主交易开始前另加两套隔离房源，用于验证分页不会被非本人房源占用。
        insert(12);
        insert(13);
        jdbc.update("UPDATE listing_info SET owner_user_id=999 WHERE id=12");
    }

    void seedOrdinaryDelistForTradeRehearsal() {
        // 单独一套普通下架的合成房，无签约或成交事实。
        insert(13);
        assertEquals(1, jdbc.update("UPDATE listing_info SET status='OFFLINE',version=version+1 WHERE id=13"));
    }

    void clearTradeCandidatePaging() {
        assertEquals(2, jdbc.update("DELETE FROM listing_info WHERE id IN (12,13)"));
    }

    void advanceMarketingListingVersionForRehearsal() {
        // 仅改变隔离库的挂牌版本，保留签约和办结事实，以单独覆盖版本冲突。
        assertEquals(1, jdbc.update("UPDATE listing_info SET version=version+1 WHERE id=11"));
    }

    void removeMarketingOwnerForRehearsal() {
        // 保留成交记录，单独模拟当前房源不再归原经纪的平台账号。
        assertEquals(1, jdbc.update("UPDATE listing_info SET owner_user_id=999 WHERE id=11"));
    }

    void restoreMarketingOwnerForRehearsal() {
        // 仅恢复上一条隔离权属反例的合成数据，不能代替正式成交作废。
        assertEquals(1, jdbc.update("UPDATE listing_info SET owner_user_id=123 WHERE id=11 AND owner_user_id=999"));
    }

    JsonNode startViewingTradeRehearsal(long buyer, long listing, Instant viewedAt) throws Exception {
        assertEquals(11, listing, "The signing fixture must refer to the listing actually viewed");
        assertEquals(0, count("registration"));
        assertEquals(0, count("primary_hold"));
        Instant signedAt = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        assertTrue(signedAt.isAfter(viewedAt));
        // 同一真实带看来源先完成一笔待审签约并正常取消，再重新登记；不是用 SQL 伪造取消。
        String firstDraft = draft("viewing-trade-first-draft", buyer);
        var original = accepted(signing.perform(signedSubmission(firstDraft,
                declaration("viewing-trade-first-submit", "320.25", signedAt)))
                .andExpect(status().isOk()).andReturn());
        var cancelled = accepted(signing.perform(cancellationRequest(listing, original, "viewing-trade-cancel",
                1, "合成原带看后签约取消", true, "777", CANCEL))
                .andExpect(status().isOk()).andReturn());
        assertEquals("CANCELLED", cancelled.path("status").asText());
        assertEquals(original.path("holdId"), cancelled.path("releasedHoldId"));
        assertEquals(0, count("primary_hold"));
        var cancelledHistory = current(original, OPS, false, "123");
        assertEquals("CANCELLED", cancelledHistory.path("status").asText());
        assertEquals(cancelled.path("cancellationId"), cancelledHistory.at("/cancellation/cancellationId"));
        signing.perform(currentRequest(original, OPS, false, "999", listing, 41)).andExpect(status().isForbidden());
        String draft = draft("viewing-trade-draft", buyer);
        var registration = accepted(signing.perform(signedSubmission(draft,
                declaration("viewing-trade-submit", "320.25", Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS))))
                .andExpect(status().isOk()).andReturn());
        assertNotEquals(original.path("signingId"), registration.path("signingId"));
        assertEquals(cancelled, accepted(signing.perform(cancellationRequest(listing, original, "viewing-trade-cancel",
                1, "合成原带看后签约取消", true, "777", CANCEL))
                .andExpect(status().isOk()).andReturn()));
        assertEquals(cancelledHistory, current(original, OPS, false, "123"));
        assertEquals(registration.path("holdId").asText(),
                jdbc.queryForObject("SELECT hold_id FROM listing_signing_primary_hold WHERE listing_id=?", String.class, listing));
        assertEquals(2, count("registration"));
        assertEquals(1, count("cancellation"));
        assertEquals(listing, registration.path("listingId").asLong());
        assertEquals("PENDING_REVIEW", registration.path("originalStatus").asText());
        assertEquals(buyer, jdbc.queryForObject("""
                SELECT d.buyer_profile_id FROM listing_signing_registration r
                JOIN listing_signing_draft d ON r.draft_id=d.draft_id
                WHERE r.signing_id=? AND d.listing_id=?
                """, Long.class, registration.path("signingId").asText(), listing));
        assertEquals(1, count("primary_hold"));
        return registration;
    }

    JsonNode approveTradeRehearsal(JsonNode registration) throws Exception {
        return confirmSigning(registration, "trade-marketing-jvm-approve");
    }

    long terminateTradeRehearsal(JsonNode registration,JsonNode approval) throws Exception {
        authorizeTransferReviewer(registration);
        transferScope.setTerminationEnabled(true);
        signing.perform(terminateTransfer(registration,approval,"sales25-native-ended","合成原交易终止","774",true,TERMINATE))
            .andExpect(status().isOk());
        return jdbc.queryForObject("SELECT terminated_ms FROM listing_transfer_termination WHERE listing_id=11",Long.class);
    }

    long relistTradeRehearsal() throws Exception {
        var ids=Map.of("BROKER",41L,"STORE",8L,"COMPANY",100L);
        var delisted=accepted(registrationMvc.perform(signed(json.writeValueAsBytes(Map.of("expectedVersion",5,
            "requestId","sales25-native-offline","reason","合成原房下架")),List.of(OWN),ids,"/listings/11/delist",false))
            .andExpect(status().isOk()).andReturn());
        String apps="/listings/11/listing-applications";
        var app=accepted(registrationMvc.perform(signed(json.writeValueAsBytes(Map.of("requestId","sales25-native-relist",
            "expectedVersion",6,"expectedDelistRecordId",delisted.path("delistRecordId").asLong())),
            List.of(OWN,READ,"customer.read"),ids,apps,false)).andExpect(status().isOk()).andReturn());
        reviewScopes.setGrants(List.of(new com.bkanent.listing.config.ListingApplicationReviewScopeProperties.ScopeGrant(456,11,123L,null,true)));
        registrationMvc.perform(signedAs(json.writeValueAsBytes(Map.of("requestId","sales25-native-relist-review",
            "expectedSubmittedVersion",6,"decision","APPROVE")),List.of("listing.application.review"),Map.of("COMPANY",100L),
            apps+"/"+app.path("applicationId").asText()+"/review",false,"456",HttpMethod.POST)).andExpect(status().isOk());
        return value("SELECT version FROM listing_info WHERE id=11");
    }

    JsonNode completeTradeRehearsal(JsonNode registration, JsonNode approval) throws Exception {
        return completeTradeRehearsal(registration, approval, "2026-12-02T09:00:00Z");
    }

    JsonNode completeTradeRehearsal(JsonNode registration, JsonNode approval, String transferredAt) throws Exception {
        return supplementAndCompleteTradeRehearsal(registration, approval, transferredAt,
                returnTradeEvidenceForRehearsal(registration, approval, transferredAt));
    }

    JsonNode returnTradeEvidenceForRehearsal(JsonNode registration, JsonNode approval, String transferredAt) throws Exception {
        authorizeTransferReviewer(registration);
        transferScope.setCompletionEnabled(true);
        transferScope.setReturnEnabled(true);
        signing.perform(transfer(registration, approval, "trade-marketing-jvm-evidence", 0, "synthetic private transfer text",
                "", transferredAt, "123", TRANSFER)).andExpect(status().isOk());
        var first = transferReview(registration);
        signing.perform(returnTransfer(registration, first, "trade-marketing-jvm-return", "supplement reference", "774", true,
                TRANSFER_RETURN)).andExpect(status().isOk());
        assertEquals(0, completionCount());
        signing.perform(completeTransfer(registration, first, "trade-marketing-jvm-stale", "old version", "774", true,
                TRANSFER_CONFIRM)).andExpect(status().isConflict());
        assertEquals("RETURNED", transferReview(registration).path("status").asText());
        return first;
    }

    JsonNode supplementAndCompleteTradeRehearsal(JsonNode registration, JsonNode approval, String transferredAt,
                                                JsonNode firstEvidence) throws Exception {
        return completeSupplementForTradeRehearsal(registration,
                submitSupplementForTradeRehearsal(registration, approval, transferredAt, firstEvidence));
    }

    JsonNode submitSupplementForTradeRehearsal(JsonNode registration, JsonNode approval, String transferredAt,
                                               JsonNode firstEvidence) throws Exception {
        signing.perform(transfer(registration, approval, "trade-marketing-jvm-evidence-v2", 1, "synthetic private transfer text; corrected",
                "synthetic supplement", transferredAt, "123", TRANSFER)).andExpect(status().isOk());
        var current = transferReview(registration);
        assertNotEquals(firstEvidence.path("submissionId"), current.path("submissionId"));
        assertEquals(2, current.path("evidenceRevision").asLong());
        assertEquals("SUBMITTED", current.path("status").asText());
        assertEquals(0, completionCount());
        return current;
    }

    JsonNode completeSupplementForTradeRehearsal(JsonNode registration, JsonNode current) throws Exception {
        var result = accepted(signing.perform(completeTransfer(registration, current,
                "trade-marketing-jvm-confirm", "synthetic verification", "774", true, TRANSFER_CONFIRM))
                .andExpect(status().isOk()).andReturn());
        assertEquals(1, completionCount());
        assertEquals(registration.path("listingId"), result.path("listingId"));
        assertEquals(registration.path("signingId"), result.path("signingId"));
        assertEquals(current.path("submissionId"), result.path("submissionId"));
        assertEquals(2, result.path("evidenceRevision").asLong());
        assertEquals("TRANSFER_COMPLETED", result.path("originalStatus").asText());
        assertEquals("CONFIRMED", transferReview(registration).path("status").asText());
        assertEquals(result.path("completionId").asText(), jdbc.queryForObject(
                "SELECT completion_id FROM listing_transfer_completion WHERE signing_id=?", String.class,
                registration.path("signingId").asText()));
        assertEquals("ON_SALE", jdbc.queryForObject("SELECT status FROM listing_info WHERE id=11", String.class));
        return result;
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder marketingPointRequest(
            String path, JsonNode candidate, String actor) throws Exception {
        var body = json.createObjectNode();
        body.set("listingRef", candidate.path("listingRef"));
        body.put("marketingUse", candidate.path("marketingUse").asText())
                .put("expectedListingVersion", candidate.path("listingVersion").asText())
                .put("expectedBasisRef", candidate.path("basisRef").asText());
        return signedAs(json.writeValueAsBytes(body), List.of("listing.read", "marketing.draft.write.own"),
                Map.of("BROKER", 41L), path + "/check", false, actor, HttpMethod.POST);
    }

    private JsonNode marketingCandidates(String path, String body, String actor, List<String> ops) throws Exception {
        return accepted(registrationMvc.perform(signedAs(body.getBytes(StandardCharsets.UTF_8), ops, Map.of("BROKER", 41L),
                path, false, actor, HttpMethod.POST)).andExpect(status().isOk()).andReturn());
    }

    private static List<String> candidateRefs(JsonNode result) {
        return result.path("items").valueStream().map(row -> row.at("/listingRef/sourceId").asText()).toList();
    }

    private List<Long> buyerIds() throws Exception {
        var result = registrationMvc.perform(signedAs(new byte[0], List.of("listing.read"), Map.of("BROKER", 41L),
                "/listings/buyer/search", false, "123", HttpMethod.GET)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store")).andReturn();
        var ids = new java.util.ArrayList<Long>();
        accepted(result).path("items").forEach(item -> ids.add(item.path("id").asLong()));
        return ids;
    }

    private JsonNode buyerDetail(long listing) throws Exception {
        return accepted(registrationMvc.perform(signedAs(new byte[0], List.of("listing.read"), Map.of("BROKER", 41L),
                "/listings/buyer/" + listing, false, "123", HttpMethod.GET)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store")).andReturn());
    }

    private JsonNode submit(String key, long buyer) throws Exception {
        var id = draft(key + "-draft", buyer);
        return accepted(signing.perform(signedSubmission(id, declaration(key + "-submit", "320.25")))
                .andExpect(status().isOk()).andReturn());
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder cancellationRequest(long listing,
            JsonNode registration, String requestId, long revision, String reason, boolean admin, String actor, List<String> ops) throws Exception {
        String path = "/listings/" + listing + "/signing/registrations/" + registration.path("signingId").asText() + "/cancel";
        byte[] body = json.writeValueAsBytes(Map.of("requestId", requestId, "holdId", registration.path("holdId").asText(),
                "expectedRegistrationRevision", revision, "reason", reason));
        return signedAs(body, ops, Map.of("BROKER", 41L, "STORE", 8L), path, admin, actor, HttpMethod.POST);
    }

    private String draft(String requestId, long buyer) throws Exception {
        String body = "{\"buyerProfileId\":" + buyer + ",\"expectedVersion\":5,\"requestId\":\"" + requestId + "\"}";
        return accepted(signing.perform(request(DRAFT, body, OPS, "123")).andReturn()).path("draftId").asText();
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder signedSubmission(String draft, String body) {
        return request(DRAFT + "/" + draft + "/submit", body, OPS, "123");
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request(String path, String body, List<String> ops, String actor) {
        return signedAs(body.getBytes(StandardCharsets.UTF_8), ops, Map.of("BROKER",41L), path, false, actor, HttpMethod.POST);
    }

    private static String declaration(String requestId, String price) {
        return declaration(requestId, price, Instant.parse("2026-12-01T09:00:00Z"));
    }

    private static String declaration(String requestId, String price, Instant signedAt) {
        return "{\"requestId\":\"" + requestId + "\",\"signedConfirmed\":true,\"signedAt\":\"" + signedAt + "\","
                + "\"declaredPriceYuan\":" + price + ",\"evidenceNote\":\"synthetic evidence\"}";
    }

    private static ListingSigningIdentityReceipt identityReceipt(long buyer, long seller) {
        return new ListingSigningIdentityReceipt(1, "synthetic-rpc", "f".repeat(64), Instant.now().getEpochSecond() + 20,
                new ListingSigningIdentityReceipt.Party(buyer, "11111111-1111-4111-8111-111111111111", 1),
                new ListingSigningIdentityReceipt.Party(seller, "22222222-2222-4222-8222-222222222222", 2));
    }

    private long count(String table) { return value("SELECT COUNT(*) FROM listing_signing_" + table); }
    /** V3 只读联合夹具：真实原签约登记、独立专项批准/原过户动作仍由原 HTTP 执行。 */
    JsonNode studioRegisterCurrent() throws Exception {
        reviewScope.setGrants(List.of());reviewScope.setQueueCompanyIds(java.util.Set.of(101L,102L));reviewScope.setApprovalEnabled(true);
        transferScope.setGrants(List.of());transferScope.setQueueCompanyIds(java.util.Set.of(101L,102L));
        transferScope.setTerminationEnabled(true);transferScope.setReturnEnabled(true);transferScope.setCompletionEnabled(true);
        return submitForCompany("studio-trade-current");
    }
    JsonNode studioApproveCurrent(JsonNode registration) throws Exception {
        var reviewer=Map.of("COMPANY",101L);
        String detail=decisionPath(registration,"approve").replaceFirst("/approve$","");
        var snapshot=accepted(signing.perform(signedAs(new byte[0],REVIEW,reviewer,detail,false,"775",HttpMethod.GET)).andExpect(status().isOk()).andReturn());
        byte[] body=json.writeValueAsBytes(Map.of("requestId","studio-trade-approved","holdId",registration.path("holdId").asText(),
                "expectedRegistrationRevision",snapshot.path("registrationRevision").asLong(),"expectedFactsRevision",snapshot.path("factsRevision").asLong(),
                "versionDigest",snapshot.path("versionDigest").asText(),"reason","studio-test-original-approval"));
        return accepted(signing.perform(signedAs(body,APPROVE,reviewer,decisionPath(registration,"approve"),false,"775",HttpMethod.POST))
                .andExpect(status().isOk()).andReturn());
    }
    JsonNode studioSubmitMaterial(JsonNode registration,JsonNode approval) throws Exception {
        return accepted(signing.perform(transfer(registration,approval,"studio-trade-material",0,"SYNTHETIC_PRIVATE_TRANSFER_TEXT","",
                "2026-12-02T09:00:00Z","123",TRANSFER)).andExpect(status().isOk()).andReturn());
    }
    JsonNode studioReturnMaterial(JsonNode registration) throws Exception {
        var identity=Map.of("COMPANY",101L);var detail=decisionPath(registration,"transfer-review/current");
        var material=accepted(signing.perform(signedAs(new byte[0],TRANSFER_RETURN,identity,detail,false,"774",HttpMethod.GET)).andExpect(status().isOk()).andReturn());
        return accepted(signing.perform(companyTransferDecision(registration,material,"studio-trade-return",identity,"774",TRANSFER_RETURN,"return"))
                .andExpect(status().isOk()).andReturn());
    }
    JsonNode studioTerminateCurrent(JsonNode registration,JsonNode approval) throws Exception {
        return accepted(signing.perform(companyTermination(registration,approval,"studio-trade-original-termination",Map.of("COMPANY",101L),"774",TERMINATE))
                .andExpect(status().isOk()).andReturn());
    }
    JsonNode studioOwnSigningCurrent(JsonNode registration) throws Exception {return current(registration,OPS,false,"123");}
    JsonNode studioOwnTransferCurrent(JsonNode registration) throws Exception {
        return accepted(signing.perform(currentTransfer(registration,"123",TRANSFER)).andExpect(status().isOk()).andReturn());
    }
    ListingSigningCurrentVersionService studioSigningSource(){return signingVersionFixture;}
    ListingTransferEvidenceService studioTransferSource(){return transferService;}
    ListingTransferCompletionService studioReviewSource(){return transferCompletionFixture;}
    MockMvc studioOriginalMvc(){return signing;}

}
