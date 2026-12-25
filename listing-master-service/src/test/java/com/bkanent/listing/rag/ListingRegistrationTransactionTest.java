package com.bkanent.listing.rag;

import com.bkanent.common.authz.*;
import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.bkanent.listing.config.ListingApplicationReviewScopeProperties.ScopeGrant;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.HttpMethod;
import com.bkanent.listing.customer.CustomerProfileVerifyClient;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** KI-318：真实签名 HTTP、Spring 事务、H2/MyBatis 与素材/加密实现，仅隔离 Customer RPC 返回边界。 */
class ListingRegistrationTransactionTest extends ListingRegistrationHttpFixture {
    @Test void ownerRepricesTheNewlyRegisteredAndApprovedListingThroughSignedHttp() throws Exception {
        var journey = new LocalListingMarketingJourney();
        journey.reprice();
        assertEquals(1, journey.evidence().path("corrections").asInt());
        assertEquals(3, journey.evidence().path("indexEvents").asInt());
    }

    @Test void mandatoryStructuredIdentityBeforeCreationAndNormalizedDuplicateConflicts() throws Exception {
        for(String field:List.of("districtCode","projectName","projectAddress","buildingNo","unitNo","roomNo")){
            var missing=(com.fasterxml.jackson.databind.node.ObjectNode)json.valueToTree(request("missing-"+field,null));
            missing.remove(field);
            rejected(registrationMvc.perform(signed(json.writeValueAsBytes(missing),List.of(CREATE,"customer.read"),
                    Map.of("BROKER",41L,"STORE",8L,"COMPANY",100L,"ORG_STORE",88L))).andReturn(),400,"INVALID_ARGUMENT");
        }
        verifyNoInteractions(customer);
        assertNothingPersisted();
        var first=request("physical-one",null);
        var original=accepted(registrationMvc.perform(signed(first)).andReturn());
        assertEquals("FORMAL",original.path("physicalIdentityStatus").asText());
        assertEquals("CONFIRMED",original.path("sellerAttributionStatus").asText());
        var duplicate=(com.fasterxml.jackson.databind.node.ObjectNode)json.valueToTree(first);
        duplicate.put("requestId","physical-two").put("buildingNo","１栋").put("title","另一个展示标题");
        rejected(registrationMvc.perform(signed(json.writeValueAsBytes(duplicate),List.of(CREATE,"customer.read"),
                Map.of("BROKER",41L,"STORE",8L,"COMPANY",100L,"ORG_STORE",88L))).andReturn(),409,"PHYSICAL_IDENTITY_CONFLICT");
        duplicate.put("requestId","physical-renamed-project").put("projectName","同一物理坐标的新项目名称");
        rejected(registrationMvc.perform(signed(json.writeValueAsBytes(duplicate),List.of(CREATE,"customer.read"),
                Map.of("BROKER",41L,"STORE",8L,"COMPANY",100L,"ORG_STORE",88L))).andReturn(),409,"PHYSICAL_IDENTITY_CONFLICT");
        assertCompleteRegistration(original.path("id").asLong(),"physical-one");
    }

    @Test void unverifiedNewOwnerCannotReservePhysicalHouseBeforeVerifiedRegistration() throws Exception {
        var unverified=request("unverified-would-be",null);
        doReturn(new CustomerProfileVerifyClient.FormalOwnerEvidence(null,freshUntil())).when(customer)
                .verifyFormalOwner(eq(CREATE),eq("unverified-would-be"),anyString(),isNull(),isNull(),eq(901L),eq(100L));
        rejected(registrationMvc.perform(signed(unverified)).andReturn(),409,"FORMAL_OWNER_REQUIRED");
        assertNothingPersisted();
        var verified=(com.fasterxml.jackson.databind.node.ObjectNode)json.valueToTree(unverified);
        verified.put("requestId","verified-formal").put("ownerCustomerId",902L).put("brokerId",42L);
        var accepted=accepted(registrationMvc.perform(signedAs(json.writeValueAsBytes(verified),List.of(CREATE,"customer.read"),
                Map.of("BROKER",42L,"STORE",8L,"COMPANY",100L,"ORG_STORE",88L),PATH,false,"456",HttpMethod.POST)).andReturn());
        assertEquals("FORMAL",accepted.path("physicalIdentityStatus").asText());
        assertEquals("CONFIRMED",accepted.path("sellerAttributionStatus").asText());
        long id=accepted.path("id").asLong();
        assertEquals(456L,jdbc.queryForObject("SELECT seller_first_actor FROM listing_info WHERE id=?",Long.class,id));
        assertEquals(902L,jdbc.queryForObject("SELECT seller_first_owner_source_id FROM listing_info WHERE id=?",Long.class,id));
        assertCompleteRegistration(id,"verified-formal",456L,42L,902L);
    }

    @Test void actualFormalOwnerBindingFirstFactAndUnverifiedConfirmationDoNotChangeListingVersion() throws Exception {
        var first=accepted(registrationMvc.perform(signed(request("formal-owner-now",null))).andReturn());
        long id=first.path("id").asLong();
        // 独占 H2 历史夹具：模拟新规则之前已登记、尚无首位证据的原记录，不通过新入口制造未核实房源。
        assertEquals(1,jdbc.update("UPDATE listing_info SET seller_first_actor=NULL,seller_first_broker=NULL,seller_first_company=NULL,seller_first_store=NULL,seller_first_owner_source_id=NULL,seller_first_attestation_ref=NULL,seller_first_source_revision=NULL,seller_first_bound_ms=NULL,seller_first_command_hash=NULL WHERE id=?",id));
        when(customer.verifyFormalOwner(eq("listing.update.own"),anyString(),anyString(),eq(id),eq(0L),eq(901L),eq(100L)))
                .thenReturn(new CustomerProfileVerifyClient.FormalOwnerEvidence(null,freshUntil()));
        String path="/listings/"+id;
        byte[] confirm=json.writeValueAsBytes(Map.of("expectedVersion",0,"confirmSellerAttribution",true));
        var identities=Map.of("BROKER",41L,"STORE",8L,"COMPANY",100L,"ORG_STORE",88L);
        rejected(registrationMvc.perform(signedAs(confirm,List.of("listing.update.own","listing.read","customer.read"),identities,path,false,"123",HttpMethod.PUT)).andReturn(),
                409,"FORMAL_OWNER_REQUIRED");
        String attestation=UUID.randomUUID().toString();
        when(customer.verifyFormalOwner(eq("listing.update.own"),anyString(),anyString(),eq(id),eq(0L),eq(901L),eq(100L)))
                .thenReturn(new CustomerProfileVerifyClient.FormalOwnerEvidence(attestation,freshUntil(),17L));
        var confirmed=accepted(registrationMvc.perform(signedAs(confirm,List.of("listing.update.own","listing.read","customer.read"),identities,path,false,"123",HttpMethod.PUT)).andReturn());
        assertEquals("CONFIRMED",confirmed.path("sellerAttributionStatus").asText());
        assertEquals(0,confirmed.path("version").asLong());
        assertEquals(attestation,jdbc.queryForObject("SELECT seller_first_attestation_ref FROM listing_info WHERE id=?",String.class,id));
        assertEquals(123L,jdbc.queryForObject("SELECT seller_first_actor FROM listing_info WHERE id=?",Long.class,id));
        assertEquals(17L,jdbc.queryForObject("SELECT seller_first_source_revision FROM listing_info WHERE id=?",Long.class,id));
        var frozen=jdbc.queryForMap("SELECT seller_first_actor,seller_first_attestation_ref,seller_first_source_revision,seller_first_bound_ms,seller_first_command_hash FROM listing_info WHERE id=?",id);
        var replay=accepted(registrationMvc.perform(signedAs(confirm,List.of("listing.update.own","listing.read","customer.read"),identities,path,false,"123",HttpMethod.PUT)).andReturn());
        assertEquals(confirmed,replay);
        assertEquals(frozen,jdbc.queryForMap("SELECT seller_first_actor,seller_first_attestation_ref,seller_first_source_revision,seller_first_bound_ms,seller_first_command_hash FROM listing_info WHERE id=?",id));
        verify(customer,times(2)).verifyFormalOwner(eq("listing.update.own"),anyString(),anyString(),eq(id),eq(0L),eq(901L),eq(100L));
        String firstKey=jdbc.queryForObject("SELECT physical_identity_key FROM listing_info WHERE id=?",String.class,id);
        var corrected=accepted(registrationMvc.perform(signedAs(json.writeValueAsBytes(Map.of("expectedVersion",0,"address","修改展示地址")),
                List.of("listing.update.own","listing.read"),identities,path,false,"123",HttpMethod.PUT)).andReturn());
        assertEquals(1,corrected.path("version").asLong());
        rejected(registrationMvc.perform(signedAs(json.writeValueAsBytes(Map.of("expectedVersion",1,"roomNo","不是真实原房号")),
                List.of("listing.update.own","listing.read"),identities,path,false,"123",HttpMethod.PUT)).andReturn(),409,"PHYSICAL_IDENTITY_IMMUTABLE");
        assertEquals(firstKey,jdbc.queryForObject("SELECT physical_identity_key FROM listing_info WHERE id=?",String.class,id));
        assertEquals(attestation,jdbc.queryForObject("SELECT seller_first_attestation_ref FROM listing_info WHERE id=?",String.class,id));
    }

    @Test void signedOrdinaryHttpRegistersPendingDraftAndCommitsAllArtifactsTogether() throws Exception {
        var request = request("register-first", null);
        JsonNode detail = accepted(registrationMvc.perform(signed(request)).andReturn());
        long id = detail.path("id").asLong();
        assertTrue(id > 0);
        assertEquals("PENDING_REVIEW", detail.path("status").asText());
        assertEquals(0, detail.path("version").asLong());
        assertEquals(41, detail.path("brokerId").asLong());
        assertEquals("广州市天河区测试路1号", detail.path("address").asText());
        assertEquals("image://front", detail.path("imageUrls").path(0).asText());
        assertCompleteRegistration(id, "register-first");
        verify(customer).verifyFormalOwner(CREATE,"register-first",HexFormat.of().formatHex(tx.execute(ignored -> receipts.requestHash(request))),null,null,901L,100L);
        verify(customer, never()).verifyOwnerProfile(anyLong());
        assertFalse(AuthzRequestScope.present(), "入口完成后必须清理可信上下文");
    }

    @Test void absentClientIdUsesGeneratedCommandForProofAndHistoryButNoReplayReceipt() throws Exception {
        JsonNode detail = accepted(registrationMvc.perform(signed(request(null, null))).andReturn());
        assertEquals(1, count("listing_info"));
        assertEquals(0, count("listing_command_receipt"));
        assertEquals(1, count("listing_price_record"));
        assertEquals(1, count("listing_status_record"));
        String generated = jdbc.queryForObject("SELECT request_id FROM listing_status_record", String.class);
        assertDoesNotThrow(() -> UUID.fromString(generated));
        verify(customer).verifyFormalOwner(eq(CREATE),eq(generated),matches("[0-9a-f]{64}"),isNull(),isNull(),eq(901L),eq(100L));
        assertEquals(0, detail.path("version").asLong());
    }

    @Test void registeredDraftBecomesUsableOnlyAfterItsOwnFirstApplicationAndAdministratorApproval() throws Exception {
        long id = accepted(registrationMvc.perform(signed(request("whole-flow", null))).andReturn()).path("id").asLong();
        assertTrue(domain.searchOnSalePage(null).rows().isEmpty(), "登记本身不进入候选池");
        assertEquals(0, count("listing_application"));
        String applicationPath = "/listings/" + id + "/listing-applications";
        byte[] submitBody = json.writeValueAsBytes(Map.of("requestId", "whole-flow-submit", "expectedVersion", 0));
        var application = accepted(registrationMvc.perform(signed(submitBody, List.of(OWN, READ, "customer.read"),
                Map.of("BROKER", 41L, "STORE", 8L, "COMPANY", 100L), applicationPath, false)).andReturn());
        assertEquals("FIRST", application.path("type").asText());
        assertEquals("PENDING", application.path("status").asText());
        assertTrue(domain.searchOnSalePage(null).rows().isEmpty(), "受理申请仍不进入候选池");
        assertEquals(1, count("listing_rag_outbox"), "受理申请不能额外发布在售索引");
        String applicationId = application.path("applicationId").asText();
        reviewScopes.setGrants(List.of(new ScopeGrant(123L, id, 123L, null)));
        byte[] reviewBody = json.writeValueAsBytes(Map.of("requestId", "whole-flow-approve",
                "expectedSubmittedVersion", 0, "decision", "APPROVE"));
        var approved = accepted(registrationMvc.perform(signed(reviewBody, List.of("listing.application.review"),
                Map.of("COMPANY", 100L), applicationPath + "/" + applicationId + "/review", true)).andReturn());
        assertEquals("APPROVED", approved.path("applicationStatus").asText());
        assertEquals("ON_SALE", approved.path("listingStatus").asText());
        assertEquals("1", approved.path("resultingVersion").asText());
        assertEquals(1, domain.searchOnSalePage(null).rows().size());
        assertEquals(id, domain.searchOnSalePage(null).rows().get(0).getId());
        assertEquals(1, count("listing_application_review"));
        assertEquals(2, count("listing_status_record"));
        assertEquals(2, count("listing_rag_outbox"));
        assertEquals(approved.path("indexEventId").asText(), jdbc.queryForObject(
                "SELECT latest_event_id FROM listing_rag_revision WHERE listing_id=?", String.class, id));
        verify(customer).verifyForListingSubmissionEvidence(id, 0L, 901L, "whole-flow-submit");
    }

    @Test void exactRetryReturnsOriginalWithoutReverificationOrAdditionalWrites() throws Exception {
        var request = request("register-replay", null);
        var first = accepted(registrationMvc.perform(signed(request)).andReturn());
        var second = accepted(registrationMvc.perform(signed(request)).andReturn());
        assertEquals(first, second);
        assertCompleteRegistration(first.path("id").asLong(), "register-replay");
        verify(customer, times(1)).verifyFormalOwner(eq(CREATE),anyString(),anyString(),isNull(),isNull(),anyLong(),anyLong());
    }

    @Test void reusedKeyWithChangedFactsFailsWithoutNewProofOrWrites() throws Exception {
        var original = request("register-collision", null);
        var first = accepted(registrationMvc.perform(signed(original)).andReturn());
        var changed = json.valueToTree(original);
        ((com.fasterxml.jackson.databind.node.ObjectNode) changed).put("address", "另一套房源");
        rejected(registrationMvc.perform(signed(json.writeValueAsBytes(changed), List.of(CREATE), Map.of("BROKER", 41L)))
                .andReturn(), 400, "INVALID_ARGUMENT");
        assertCompleteRegistration(first.path("id").asLong(), "register-collision");
        verify(customer, times(1)).verifyFormalOwner(eq(CREATE),anyString(),anyString(),isNull(),isNull(),anyLong(),anyLong());
    }

    @Test void replayRequiresCurrentListingOwnerDespiteAnExistingReceipt() throws Exception {
        var request = request("register-owner-change", null);
        long id = accepted(registrationMvc.perform(signed(request)).andReturn()).path("id").asLong();
        jdbc.update("UPDATE listing_info SET owner_user_id=456 WHERE id=?", id);
        rejected(registrationMvc.perform(signed(request)).andReturn(), 403, "PERMISSION_DENIED");
        assertEquals(1, count("listing_info"));
        assertEquals(1, count("listing_command_receipt"));
        verify(customer, times(1)).verifyFormalOwner(eq(CREATE),anyString(),anyString(),isNull(),isNull(),anyLong(),anyLong());
    }

    @Test void unusableOwnerIsRejectedBeforeAnyWrite() throws Exception {
        doThrow(new RagException(RagErrorCode.FORBIDDEN)).when(customer)
                .verifyFormalOwner(eq(CREATE),anyString(),anyString(),isNull(),isNull(),anyLong(),anyLong());
        rejected(registrationMvc.perform(signed(request("owner-forbidden", null))).andReturn(), 403, "FORBIDDEN");
        assertNothingPersisted();
    }

    @Test void unavailableCustomerFailsClosedBeforeAnyWrite() throws Exception {
        doThrow(new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE)).when(customer)
                .verifyFormalOwner(eq(CREATE),anyString(),anyString(),isNull(),isNull(),anyLong(),anyLong());
        rejected(registrationMvc.perform(signed(request("owner-unavailable", null))).andReturn(), 503, "DEPENDENCY_UNAVAILABLE");
        assertNothingPersisted();
    }

    @Test void expiredCustomerEvidenceCannotCreateDraftOrReceipt() throws Exception {
        doReturn(new CustomerProfileVerifyClient.FormalOwnerEvidence(null,Instant.now().getEpochSecond()-1)).when(customer)
                .verifyFormalOwner(eq(CREATE),anyString(),anyString(),isNull(),isNull(),anyLong(),anyLong());
        rejected(registrationMvc.perform(signed(request("owner-expired", null))).andReturn(), 409, "OWNER_VERIFICATION_EXPIRED");
        assertNothingPersisted();
    }

    @Test void unsignedHttpCannotBorrowAClientClaimedBroker() throws Exception {
        var response = registrationMvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(request("unsigned", null)))).andReturn();
        assertEquals(401, response.getResponse().getStatus());
        verifyNoInteractions(customer);
        assertNothingPersisted();
    }

    @Test void signedReadPermissionCannotCreate() throws Exception {
        rejected(registrationMvc.perform(signed(json.writeValueAsBytes(request("missing-create", null)),
                List.of("listing.read"), Map.of("BROKER", 41L))).andReturn(), 403, "PERMISSION_DENIED");
        verifyNoInteractions(customer);
        assertNothingPersisted();
    }

    @Test void signedCreateWithoutTrustedBrokerIdentityCannotUseDtoBroker() throws Exception {
        rejected(registrationMvc.perform(signed(json.writeValueAsBytes(request("missing-broker", null)),
                List.of(CREATE), Map.of())).andReturn(), 403, "PERMISSION_DENIED");
        verifyNoInteractions(customer);
        assertNothingPersisted();
    }

    @Test void brokerAssertionCannotOverrideSignedIdentity() throws Exception {
        var body = (com.fasterxml.jackson.databind.node.ObjectNode) json.valueToTree(request("wrong-broker", null));
        body.put("brokerId", 99L);
        rejected(registrationMvc.perform(signed(json.writeValueAsBytes(body), List.of(CREATE), Map.of("BROKER", 41L)))
                .andReturn(), 403, "PERMISSION_DENIED");
        verifyNoInteractions(customer);
        assertNothingPersisted();
    }

    @Test void ownerIsMandatoryBeforeProofOrWrites() throws Exception {
        var body = (com.fasterxml.jackson.databind.node.ObjectNode) json.valueToTree(request("missing-owner", null));
        body.putNull("ownerCustomerId");
        rejected(registrationMvc.perform(signed(json.writeValueAsBytes(body), List.of(CREATE), Map.of("BROKER", 41L)))
                .andReturn(), 400, "INVALID_ARGUMENT");
        verifyNoInteractions(customer);
        assertNothingPersisted();
    }

    @Test void alteredBodyCannotReuseSignedPermissionEvidence() throws Exception {
        var signed = signed(request("tampered-original", null));
        signed.content(json.writeValueAsBytes(request("tampered-substitute", null)));
        rejected(registrationMvc.perform(signed).andReturn(), 409, "CONTEXT_CONFLICT");
        verifyNoInteractions(customer);
        assertNothingPersisted();
    }

    @Test void encryptedCertificateAndAssetsParticipateInRegistrationTransaction() throws Exception {
        encryption.setEncryptionKey(Base64.getEncoder().encodeToString(new byte[32]));
        var detail = accepted(registrationMvc.perform(signed(request("encrypted", "粤房证测试123"))).andReturn());
        long id = detail.path("id").asLong();
        assertEquals("粤房证测试123", detail.path("certificateNo").asText());
        assertNull(jdbc.queryForObject("SELECT certificate_no FROM listing_info WHERE id=?", String.class, id));
        byte[] ciphertext = jdbc.queryForObject("SELECT certificate_no_ciphertext FROM listing_private_info WHERE listing_id=?",
                byte[].class, id);
        assertNotNull(ciphertext);
        assertTrue(ciphertext.length > "粤房证测试123".getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
        assertEquals(1, count("listing_private_info"));
        assertCompleteRegistration(id, "encrypted");
        String projection = jdbc.queryForObject("SELECT payload FROM listing_rag_outbox", String.class);
        assertFalse(projection.contains("粤房证测试123"));
    }

    @Test void certificateWithoutEncryptionKeyFailsWithoutPlaintextOrPartialDraft() throws Exception {
        rejected(registrationMvc.perform(signed(request("no-key", "必须加密的证号"))).andReturn(), 400, "INVALID_ARGUMENT");
        assertNothingPersisted();
    }

    @Test void outboxFailureRollsBackListingPricesStatusReceiptAssetsAndEncryptedCertificate() throws Exception {
        encryption.setEncryptionKey(Base64.getEncoder().encodeToString(new byte[32]));
        jdbc.execute("ALTER TABLE listing_rag_outbox ADD CONSTRAINT forced_outbox_failure CHECK (listing_id < 0)");
        assertThrows(Exception.class, () -> registrationMvc.perform(signed(request("rollback", "回滚证号"))).andReturn());
        assertNothingPersisted();
        jdbc.execute("ALTER TABLE listing_rag_outbox DROP CONSTRAINT forced_outbox_failure");
        var detail = accepted(registrationMvc.perform(signed(request("rollback", "回滚证号"))).andReturn());
        assertCompleteRegistration(detail.path("id").asLong(), "rollback");
        assertEquals(1, count("listing_private_info"));
    }

    @Test void concurrentIdenticalCommandsReturnOneCommittedDraftAndNoOrphans() throws Exception {
        var bothVerified = new CountDownLatch(2);
        doAnswer(invocation -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            bothVerified.countDown();
            assertTrue(bothVerified.await(10, TimeUnit.SECONDS));
            return new CustomerProfileVerifyClient.FormalOwnerEvidence("00000000-0000-0000-0000-000000000017",Instant.now().getEpochSecond()+60,17L);
        }).when(customer).verifyFormalOwner(eq(CREATE),anyString(),anyString(),isNull(),isNull(),anyLong(),anyLong());
        var executor = Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(() -> accepted(registrationMvc.perform(signed(request("concurrent", null))).andReturn()));
            var second = executor.submit(() -> accepted(registrationMvc.perform(signed(request("concurrent", null))).andReturn()));
            JsonNode a = first.get(20, TimeUnit.SECONDS);
            JsonNode b = second.get(20, TimeUnit.SECONDS);
            assertEquals(a, b);
            assertCompleteRegistration(a.path("id").asLong(), "concurrent");
            assertFalse(AuthzRequestScope.present());
        } finally {
            executor.shutdownNow();
        }
    }

    private void rejected(MvcResult result, int status, String code) throws Exception {
        String body = result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(status, result.getResponse().getStatus(), body);
        JsonNode envelope = json.readTree(body);
        assertFalse(envelope.path("success").asBoolean(), body);
        assertEquals(code, envelope.path("code").asText(), body);
        assertFalse(AuthzRequestScope.present());
    }

    private long count(String table) { return value("SELECT COUNT(*) FROM " + table); }

    private void assertNothingPersisted() {
        for (String table : List.of("listing_info", "listing_price_record", "listing_status_record", "listing_command_receipt",
                "listing_asset", "listing_private_info", "listing_rag_revision", "listing_rag_outbox")) {
            assertEquals(0, count(table), table);
        }
    }

    private void assertCompleteRegistration(long id, String command) throws Exception {
        assertCompleteRegistration(id,command,123L,41L,901L);
    }

    private void assertCompleteRegistration(long id, String command,long actor,long broker,long owner) throws Exception {
        for (String table : List.of("listing_info", "listing_price_record", "listing_status_record", "listing_command_receipt",
                "listing_rag_revision", "listing_rag_outbox")) {
            assertEquals(1, count(table), table);
        }
        assertEquals(3, count("listing_asset"));
        var listing = jdbc.queryForMap("SELECT * FROM listing_info WHERE id=?", id);
        assertEquals(actor, ((Number) listing.get("OWNER_USER_ID")).longValue());
        assertEquals(broker, ((Number) listing.get("BROKER_ID")).longValue());
        assertEquals(owner, ((Number) listing.get("OWNER_CUSTOMER_ID")).longValue());
        assertEquals("PENDING_REVIEW", listing.get("STATUS"));
        assertEquals(0L, ((Number) listing.get("VERSION")).longValue());
        assertEquals(0, new BigDecimal("3202500.00").compareTo((BigDecimal) listing.get("ASKING_PRICE_YUAN")));
        assertEquals(0, new BigDecimal("320.25").compareTo((BigDecimal) listing.get("TOTAL_PRICE")));
        var price = jdbc.queryForMap("SELECT * FROM listing_price_record");
        assertEquals(id, ((Number) price.get("LISTING_ID")).longValue());
        assertNull(price.get("OLD_PRICE_YUAN"));
        assertEquals(0, new BigDecimal("3202500.00").compareTo((BigDecimal) price.get("NEW_PRICE_YUAN")));
        assertEquals(command, price.get("REQUEST_ID"));
        assertEquals(actor, ((Number) price.get("OPERATOR_USER_ID")).longValue());
        var status = jdbc.queryForMap("SELECT * FROM listing_status_record");
        assertEquals(id, ((Number) status.get("LISTING_ID")).longValue());
        assertNull(status.get("FROM_STATUS"));
        assertEquals("PENDING_REVIEW", status.get("TO_STATUS"));
        assertEquals("REGISTER", status.get("ACTION"));
        assertEquals(command, status.get("REQUEST_ID"));
        var receipt = jdbc.queryForMap("SELECT * FROM listing_command_receipt");
        assertEquals(id, ((Number) receipt.get("LISTING_ID")).longValue());
        assertEquals(CREATE, receipt.get("OPERATION"));
        assertEquals(command, receipt.get("REQUEST_ID"));
        assertEquals("COMPLETED", receipt.get("STATUS"));
        assertEquals(1, value("SELECT COUNT(*) FROM listing_rag_outbox o JOIN listing_rag_revision r "
                + "ON r.latest_event_id=o.event_id AND r.listing_id=o.listing_id AND r.revision=o.revision"));
        JsonNode event = json.readTree(jdbc.queryForObject("SELECT payload FROM listing_rag_outbox", String.class));
        assertEquals("false", event.path("document").path("attributes").path("active").path("scalar").asText());
        assertEquals("PENDING_REVIEW", event.path("document").path("attributes").path("status").path("scalar").asText());
    }
}
