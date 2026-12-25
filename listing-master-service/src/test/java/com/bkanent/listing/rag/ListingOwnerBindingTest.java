package com.bkanent.listing.rag;

import com.bkanent.common.authz.AuthzRestExceptionHandler;
import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.bkanent.listing.config.ListingApplicationReviewScopeProperties.ScopeGrant;
import com.bkanent.listing.controller.ListingOwnerBindingController;
import com.bkanent.listing.controller.ListingRagExceptionHandler;
import com.bkanent.listing.controller.ListingRelistController;
import com.bkanent.listing.model.ListingDelistRequest;
import com.bkanent.listing.service.ListingOwnerBindingService;
import com.bkanent.listing.customer.CustomerProfileVerifyClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SchemaLocation;
import com.networknt.schema.SpecVersion;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

class ListingOwnerBindingTest extends ListingApplicationH2Fixture {
    private static final String UPDATE = "listing.update.own", REVIEW = "listing.application.review";
    private static final String OWNER = "/listings/{id}/owner";
    private MockMvc bindings;

    @BeforeEach void createOwnerCommands() {
        var service = new ListingOwnerBindingService(jdbc, tx.getTransactionManager(), this.service, outbox, customer);
        bindings = MockMvcBuilders.standaloneSetup(new ListingOwnerBindingController(service), new ListingRelistController(this.service))
                .setControllerAdvice(new ListingRagExceptionHandler(), new AuthzRestExceptionHandler()).build();
        when(customer.verifyFormalOwner(eq(UPDATE),anyString(),matches("[0-9a-f]{64}"),anyLong(),anyLong(),anyLong(),eq(100L)))
                .thenAnswer(call -> {
                    assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                    return new CustomerProfileVerifyClient.FormalOwnerEvidence(null,freshUntil());
                });
        reviewScopes.setGrants(List.of(new ScopeGrant(123, 11, 123L, null)));
    }

    @Test void legacyUnknownPhysicalIdentityKeepsOriginalOwnerAssociationWithoutFormalClaim() throws Exception {
        long cycle=delist();
        jdbc.update("UPDATE listing_info SET physical_identity_key=NULL,physical_address_guard_key=NULL WHERE id=11");
        when(customer.verifyForListingOwnerBinding(11,6,902,"legacy-ordinary-owner")).thenReturn(freshUntil());
        bind("legacy-ordinary-owner",6,cycle,902).accepted();
        verify(customer).verifyForListingOwnerBinding(11,6,902,"legacy-ordinary-owner");
        verify(customer,never()).verifyFormalOwner(anyString(),anyString(),anyString(),anyLong(),anyLong(),anyLong(),anyLong());
        assertNull(jdbc.queryForObject("SELECT seller_first_actor FROM listing_info WHERE id=11",Long.class));
    }

    @Test void newOwnerRequiresNewApplicationAndApprovalBeforeReturningToCandidates() throws Exception {
        firstDraft();
        var first = application("first", 5, null);
        String oldApplication = first.get("applicationId").asText();
        var oldReview = approve(oldApplication, "approve-first", 5).accepted();
        assertTrue(eligible());

        long cycle = delistVersion("delist-sold-owner", 6);
        assertFalse(eligible());
        var receipt = bind("new-owner", 7, cycle, 902).accepted();
        validateSchema("listing-owner-change.schema.json", "BindSuccess", wrap(receipt));
        assertEquals("OFFLINE", receipt.get("listingStatus").asText());
        assertEquals(Long.toString(cycle), receipt.get("delistRecordId").asText());
        assertEquals("901", receipt.get("previousOwnerCustomerId").asText());
        assertEquals("902", receipt.get("ownerCustomerId").asText());
        assertEquals("8", receipt.get("resultingVersion").asText());
        assertEquals(1, value("SELECT COUNT(*) FROM listing_application"));
        assertEquals(901, value("SELECT owner_customer_id FROM listing_delist_snapshot WHERE listing_id=11"));
        assertEquals(123, value("SELECT owner_user_id FROM listing_info WHERE id=11"));
        assertEquals("original address", jdbc.queryForObject("SELECT address FROM listing_info WHERE id=11", String.class));
        assertEquals(902, value("SELECT owner_customer_id FROM listing_info WHERE id=11"));
        assertFalse(eligible());

        try (var ignored = scope(false, READ)) {
            var preview = execute(get("/listings/11/relist/precheck"));
            var precheck = preview.accepted();
            assertEquals("OWNER_REBIND_VERIFIED", precheck.get("result").asText());
            assertTrue(precheck.get("issues").isEmpty());
            validateSchema("listing-relist-precheck.schema.json", null, preview.envelope());
        }
        assertEquals(oldReview, approve(oldApplication, "approve-first", 5).accepted());
        approve(oldApplication, "another-old-approval", 5).rejected(409, "APPLICATION_ALREADY_REVIEWED");
        assertFalse(eligible());

        var second = application("relist-new-owner", 8, cycle);
        assertEquals("902", second.get("facts").get("ownerCustomerId").asText());
        String newApplication = second.get("applicationId").asText();
        assertNotEquals(oldApplication, newApplication);
        assertFalse(eligible());
        assertEquals("ON_SALE", approve(newApplication, "approve-relist", 8).accepted().get("listingStatus").asText());
        assertTrue(eligible());
        assertEquals(receipt, bind("new-owner", 7, cycle, 902).accepted());
        assertEquals(1, value("SELECT COUNT(*) FROM listing_owner_binding_change"));
        verify(customer).verifyFormalOwner(eq(UPDATE),eq("new-owner"),matches("[0-9a-f]{64}"),eq(11L),eq(7L),eq(902L),eq(100L));
        verify(customer).verifyForListingSubmissionEvidence(11, 8, 902, "relist-new-owner");
    }

    @Test void bothDirectAssociationWritesOnSaleFailWithoutDispatchOrMutation() throws Exception {
        bind("direct", 5, null, 902).rejected(409, "OWNER_CHANGE_REQUIRES_DELIST");
        unbind("remove", 5, null).rejected(409, "OWNER_CHANGE_REQUIRES_DELIST");
        assertEquals(901, value("SELECT owner_customer_id FROM listing_info WHERE id=11"));
        assertEquals(5, value("SELECT version FROM listing_info WHERE id=11"));
        assertEquals(0, value("SELECT COUNT(*) FROM listing_owner_binding_change"));
        assertEquals(0, value("SELECT COUNT(*) FROM listing_rag_outbox"));
        assertTrue(eligible());
        verifyNoInteractions(customer);
    }

    @Test void anUnbindInvalidatesLatestEvidenceEvenIfOldOwnerIdReappears() throws Exception {
        long cycle = delist();
        bind("bind-1", 6, cycle, 902).accepted();
        var cleared = unbind("unbind-1", 7, cycle).accepted();
        validateSchema("listing-owner-change.schema.json", "UnbindSuccess", wrap(cleared));
        assertTrue(cleared.get("ownerCustomerId").isNull());
        assertEquals("902", cleared.get("previousOwnerCustomerId").asText());
        try (var ignored = submitScope()) {
            call(submit(11, "cannot-submit", 8, cycle)).rejected(409, "OWNER_ADJUSTMENT_REQUIRED");
        }
        jdbc.update("UPDATE listing_info SET owner_customer_id=902 WHERE id=11");
        try (var ignored = submitScope()) {
            call(submit(11, "cannot-use-old-proof", 8, cycle)).rejected(409, "OWNER_ADJUSTMENT_REQUIRED");
        }
        bind("confirm-current", 8, cycle, 902).accepted();
        assertEquals("902", application("allowed-after-verification", 9, cycle).get("facts").get("ownerCustomerId").asText());
        verify(customer, times(2)).verifyFormalOwner(eq(UPDATE),anyString(),matches("[0-9a-f]{64}"),anyLong(),anyLong(),anyLong(),eq(100L));
    }

    @Test void anotherCycleNeverInheritsAnEarlierBindingDecision() throws Exception {
        long first = delist();
        bind("first-binding", 6, first, 902).accepted();
        var app = application("first-relist", 7, first);
        approve(app.get("applicationId").asText(), "approved-relist", 7).accepted();
        long second = delistVersion("second-cycle", 8);
        assertNotEquals(first, second);
        bind("stale-cycle", 9, first, 903).rejected(409, "DELIST_CYCLE_CONFLICT");
        // Simulate a historical inconsistent write. Positive ID by itself gives no new-cycle proof.
        jdbc.update("UPDATE listing_info SET owner_customer_id=901 WHERE id=11");
        try (var ignored = submitScope()) {
            call(submit(11, "no-proof-for-second", 9, second)).rejected(409, "OWNER_ADJUSTMENT_REQUIRED");
        }
        assertFalse(eligible());
        verify(customer, times(1)).verifyFormalOwner(eq(UPDATE),anyString(),matches("[0-9a-f]{64}"),anyLong(),anyLong(),anyLong(),eq(100L));
    }

    @Test void aNewBindingStalesThePendingApplicationButKeepsItsFrozenHistory() throws Exception {
        long cycle = delist();
        bind("first-new-owner", 6, cycle, 902).accepted();
        jdbc.update("UPDATE listing_info SET title='edited title',version=8 WHERE id=11");
        var first = application("waiting-for-review", 8, cycle);
        String oldId = first.get("applicationId").asText();
        assertEquals("edited title", first.get("facts").get("title").asText());
        bind("second-new-owner", 8, cycle, 903).accepted();
        approve(oldId, "stale-decision", 8).rejected(409, "LISTING_VERSION_CONFLICT");
        try (var ignored = submitScope()) {
            assertEquals(first, call(read(11, oldId)).accepted());
            call(submit(11, "while-pending", 9, cycle)).rejected(409, "LISTING_APPLICATION_PENDING");
        }
        assertEquals("RETURNED", review(oldId, "return-stale", 8, "RETURN", "业主关联已更新")
                .accepted().get("applicationStatus").asText());
        var second = application("replacement", 9, cycle);
        assertEquals("903", second.get("facts").get("ownerCustomerId").asText());
        assertFalse(eligible());
        approve(second.get("applicationId").asText(), "approve-replacement", 9).accepted();
        assertTrue(eligible());
    }

    @Test void currentScopeIsRequiredForMutationAndExactReplay() throws Exception {
        long cycle = delist();
        try (var ignored = scope(true, "listing.update.all")) {
            execute(putBinding("only-all", 6, cycle, 902)).rejected(403, "PERMISSION_DENIED");
        }
        bind("assigned", 6, cycle, 902).accepted();
        jdbc.update("UPDATE listing_info SET owner_user_id=999 WHERE id=11");
        try (var ignored = scope(true, UPDATE, "listing.update.all")) {
            execute(putBinding("assigned", 6, cycle, 902)).rejected(403, "PERMISSION_DENIED");
            execute(putBinding("wrong-owner", 7, cycle, 903)).rejected(403, "PERMISSION_DENIED");
        }
        verify(customer, times(1)).verifyFormalOwner(eq(UPDATE),anyString(),matches("[0-9a-f]{64}"),anyLong(),anyLong(),anyLong(),eq(100L));
    }

    @Test void customerRejectionAndSameVersionDriftCannotSaveAnAssociation() throws Exception {
        long cycle = delist();
        when(customer.verifyFormalOwner(eq(UPDATE),eq("denied"),matches("[0-9a-f]{64}"),eq(11L),eq(6L),eq(902L),eq(100L)))
                .thenThrow(new RagException(RagErrorCode.FORBIDDEN, "ownerProfile"));
        bind("denied", 6, cycle, 902).rejected(403, "FORBIDDEN");
        when(customer.verifyFormalOwner(eq(UPDATE),eq("raced"),matches("[0-9a-f]{64}"),eq(11L),eq(6L),eq(902L),eq(100L))).thenAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            jdbc.update("UPDATE listing_info SET address='corrected while verifying' WHERE id=11");
            return new CustomerProfileVerifyClient.FormalOwnerEvidence(null,freshUntil());
        });
        bind("raced", 6, cycle, 902).rejected(409, "LISTING_VERSION_CONFLICT");
        assertListingUnchanged("OFFLINE", 6, 1);
        assertEquals(901, value("SELECT owner_customer_id FROM listing_info WHERE id=11"));
        assertEquals(0, value("SELECT COUNT(*) FROM listing_owner_binding_change"));
    }

    @Test void expiryOrFailedProjectionRollBackBothAssociationAndRecord() throws Exception {
        long cycle = delist();
        when(customer.verifyFormalOwner(eq(UPDATE),eq("expired"),matches("[0-9a-f]{64}"),eq(11L),eq(6L),eq(902L),eq(100L))).thenReturn(new CustomerProfileVerifyClient.FormalOwnerEvidence(null,1L));
        bind("expired", 6, cycle, 902).rejected(409, "OWNER_VERIFICATION_EXPIRED");
        jdbc.execute("ALTER TABLE listing_rag_outbox ADD CONSTRAINT no_second_revision CHECK (revision<2)");
        assertThrows(jakarta.servlet.ServletException.class, () -> bind("failed", 6, cycle, 902));
        assertEquals(0, value("SELECT COUNT(*) FROM listing_owner_binding_change"));
        assertEquals(901, value("SELECT owner_customer_id FROM listing_info WHERE id=11"));
        assertListingUnchanged("OFFLINE", 6, 1);
        jdbc.execute("ALTER TABLE listing_rag_outbox DROP CONSTRAINT no_second_revision");
        bind("failed", 6, cycle, 902).accepted();
        assertEquals(2, value("SELECT COUNT(*) FROM listing_rag_outbox"));
    }

    @Test void twoCommandsWithTheSameStartingVersionOnlyOneWins() throws Exception {
        long cycle = delist();
        var arrived = new CountDownLatch(2);
        when(customer.verifyFormalOwner(eq(UPDATE),anyString(),matches("[0-9a-f]{64}"),anyLong(),anyLong(),anyLong(),eq(100L))).thenAnswer(call -> {
            arrived.countDown();
            await(arrived);
            return new CustomerProfileVerifyClient.FormalOwnerEvidence(null,freshUntil());
        });
        var executor = Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(() -> bind("concurrent-one", 6, cycle, 902).status());
            var second = executor.submit(() -> bind("concurrent-two", 6, cycle, 903).status());
            assertEquals(List.of(200, 409), List.of(first.get(12, TimeUnit.SECONDS),
                    second.get(12, TimeUnit.SECONDS)).stream().sorted().toList());
        } finally {
            executor.shutdownNow();
        }
        assertEquals(1, value("SELECT COUNT(*) FROM listing_owner_binding_change"));
        assertEquals(7, value("SELECT version FROM listing_info WHERE id=11"));
        assertEquals(2, value("SELECT COUNT(*) FROM listing_rag_outbox"));
    }

    @Test void firstDraftChangesOnlyByVersionedCommandAndReusingKeyWithDifferentTargetFails() throws Exception {
        firstDraft();
        bind("first-draft", 4, null, 902).rejected(409, "LISTING_VERSION_CONFLICT");
        var receipt = bind("first-draft", 5, null, 902).accepted();
        assertTrue(receipt.get("delistRecordId").isNull());
        assertEquals("PENDING_REVIEW", receipt.get("listingStatus").asText());
        assertEquals(receipt, bind("first-draft", 5, null, 902).accepted());
        bind("first-draft", 5, null, 903).rejected(409, "REQUEST_ID_CONFLICT");
        unbind("first-draft", 5, null).rejected(409, "REQUEST_ID_CONFLICT");
        assertApplications(0);
    }

    @Test void canBindCurrentOwnerWithoutFabricatingHistoryButSoldStillRejectsWrites() throws Exception {
        jdbc.update("UPDATE listing_info SET status='OFFLINE',owner_customer_id=NULL WHERE id=11");
        var bound = bind("missing-history", 5, null, 902).accepted();
        assertTrue(bound.get("delistRecordId").isNull());
        assertEquals("902", bound.get("ownerCustomerId").asText());
        assertEquals("6", bound.get("resultingVersion").asText());
        assertEquals(bound, bind("missing-history", 5, null, 902).accepted());
        assertApplications(0);
        assertEquals(0, value("SELECT COUNT(*) FROM listing_delist_snapshot"));
        jdbc.update("UPDATE listing_info SET status='SOLD' WHERE id=11");
        unbind("sold", 6, null).rejected(409, "OWNER_CHANGE_NOT_ALLOWED");
        verify(customer, times(1)).verifyFormalOwner(eq(UPDATE),eq("missing-history"),matches("[0-9a-f]{64}"),eq(11L),eq(5L),eq(902L),eq(100L));
    }

    @ParameterizedTest @ValueSource(strings = {
            "{\"ownerCustomerId\":902}",
            "{\"requestId\":\"req\",\"expectedVersion\":5,\"ownerCustomerId\":\"902\"}",
            "{\"requestId\":\"req\",\"expectedVersion\":5.0,\"ownerCustomerId\":902}",
            "{\"requestId\":\"req\",\"expectedVersion\":5,\"ownerCustomerId\":902,\"ownerCustomerId\":903}",
            "{\"requestId\":\"req\",\"expectedVersion\":5,\"ownerCustomerId\":902,\"actorUserId\":123}",
            "{\"requestId\":\"req\",\"expectedVersion\":5,\"ownerCustomerId\":902}{}"
    })
    void invalidJsonDoesNotEnterDomain(String body) throws Exception {
        try (var ignored = scope(false, UPDATE)) {
            execute(put(OWNER, 11).contentType(MediaType.APPLICATION_JSON).content(body)).rejected(400, "INVALID_ARGUMENT");
        }
        verifyNoInteractions(customer);
    }

    @Test void unbindRejectsDuplicateUnknownNonDecimalOrBodyInput() throws Exception {
        try (var ignored = scope(false, UPDATE)) {
            for (var request : List.of(
                    delete(OWNER, 11).param("requestId", "key").param("expectedVersion", "5", "6"),
                    delete(OWNER, 11).param("requestId", "key").param("expectedVersion", "0x5"),
                    delete(OWNER, 11).param("requestId", "key").param("expectedVersion", "5").param("ownerCustomerId", "902"),
                    delete(OWNER, 11).param("requestId", "key").param("expectedVersion", "5")
                            .contentType(MediaType.APPLICATION_JSON).content("{}"))) {
                execute(request).rejected(400, "INVALID_ARGUMENT");
            }
        }
        assertEquals(5, value("SELECT version FROM listing_info WHERE id=11"));
        assertEquals(0, value("SELECT COUNT(*) FROM listing_owner_binding_change"));
        verifyNoInteractions(customer);
    }

    private JsonNode application(String key, long version, Long cycle) throws Exception {
        try (var ignored = submitScope()) {
            return call(submit(11, key, version, cycle)).accepted();
        }
    }

    private Reply approve(String applicationId, String requestId, long version) throws Exception {
        return review(applicationId, requestId, version, "APPROVE", null);
    }

    private Reply review(String applicationId, String requestId, long version, String decision, String reason) throws Exception {
        var body = json.createObjectNode().put("requestId", requestId).put("decision", decision).put("expectedSubmittedVersion", version);
        if (reason != null) body.put("reason", reason);
        try (var ignored = scope(true, REVIEW)) {
            return call(post(APPLICATIONS + "/{applicationId}/review", 11, applicationId)
                    .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body)));
        }
    }

    private long delistVersion(String key, long version) {
        try (var ignored = scope(false, OWN)) {
            return service.delist(11, new ListingDelistRequest(key, version, null)).delistRecordId();
        }
    }

    private boolean eligible() {
        return domain.searchOnSalePage(null).rows().stream().anyMatch(row -> row.getId() == 11L);
    }

    private Reply bind(String key, long version, Long cycle, long owner) throws Exception {
        try (var ignored = scope(false, UPDATE, "customer.read")) {
            return execute(putBinding(key, version, cycle, owner));
        }
    }

    private MockHttpServletRequestBuilder putBinding(String key, long version, Long cycle, long owner) throws Exception {
        var body = json.createObjectNode().put("requestId", key).put("expectedVersion", version).put("ownerCustomerId", owner);
        if (cycle != null) body.put("expectedDelistRecordId", cycle);
        return put(OWNER, 11).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body));
    }

    private Reply unbind(String key, long version, Long cycle) throws Exception {
        try (var ignored = scope(false, UPDATE)) {
            var request = delete(OWNER, 11).param("requestId", key).param("expectedVersion", Long.toString(version));
            if (cycle != null) request.param("expectedDelistRecordId", cycle.toString());
            return execute(request);
        }
    }

    private Reply execute(MockHttpServletRequestBuilder request) throws Exception {
        var response = bindings.perform(request).andReturn().getResponse();
        byte[] bytes = response.getContentAsByteArray();
        return new Reply(response.getStatus(), json.readTree(bytes), bytes);
    }

    private JsonNode wrap(JsonNode data) {
        return json.createObjectNode().put("success", true).put("code", "0").put("message", "OK").set("data", data);
    }

    private static void validateSchema(String file, String type, JsonNode node) {
        String uri = Path.of("..", "docs", "contracts", file).toAbsolutePath().toUri().toString();
        if (type != null) uri += "#/$defs/" + type;
        var schema = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(SchemaLocation.of(uri));
        var issues = schema.validate(node);
        assertTrue(issues.isEmpty(), issues::toString);
    }
}
