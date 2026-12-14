package com.bkanent.listing.rag;

import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.bkanent.listing.model.ListingDelistRequest;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

class ListingApplicationContractTest extends ListingApplicationH2Fixture {
    @Test void firstApplicationFreezesFactsAndReadsOnlyByListingAndApplicationId() throws Exception {
        firstDraft();
        // IDs beyond JavaScript's safe integer range and fractional values must round-trip as strings.
        long owner = 9_007_199_254_740_993L;
        jdbc.update("UPDATE listing_info SET owner_customer_id=? WHERE id=11", owner);
        insert(12);
        try (var ignored = submitScope()) {
            var reply = call(post(APPLICATIONS, 11).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"requestId\":\"first-01\",\"expectedVersion\":5}"));
            var data = reply.accepted();
            String id = assertSummary(data, "FIRST", 5, "first-01");
            assertTrue(data.get("delistRecordId").isNull());
            assertTrue(data.get("snapshotVersion").isNull());
            assertFacts(data, owner, "original title", "original address", "2BR", "88.50", "3202500.00");
            reply.export("first");
            verify(customer).verifyForListingSubmissionEvidence(11L, 5L, owner, "first-01");
            assertApplications(1);
            assertListingUnchanged("PENDING_REVIEW", 5, 0);
            jdbc.update("UPDATE listing_info SET title='edited',address='new',layout='4BR',area=44,"
                    + "asking_price_yuan=777777.77,owner_customer_id=902,version=6 WHERE id=11");
            assertEquals(data, call(read(11, id)).accepted());
            assertEquals(data, call(submit(11, "first-01", 5)).accepted());
            call(read(12, id)).rejected(404, "NOT_FOUND");
            call(read(11, UUID.randomUUID().toString())).rejected(404, "NOT_FOUND");
            verifyNoMoreInteractions(customer);
            assertListingUnchanged("PENDING_REVIEW", 6, 0);
            assertApplications(1);
        }
    }

    @Test void relistFreezesDraftAndReferencesTheRealDelistEvenAfterANewerCycle() throws Exception {
        long record = delist();
        jdbc.update("UPDATE listing_info SET title='submitted title',area=87.65,asking_price_yuan=3100022.22,version=7 WHERE id=11");
        try (var ignored = submitScope()) {
            assertEquals("BASIC_FACTS_CHANGED", service.relistPrecheck(11).result());
            var reply = call(submit(11, "relist-01", 7, record));
            var data = reply.accepted();
            String id = assertSummary(data, "RELIST", 7, "relist-01");
            assertEquals(Long.toString(record), data.get("delistRecordId").textValue());
            assertEquals("5", data.get("snapshotVersion").textValue());
            assertFacts(data, 901, "submitted title", "original address", "2BR", "87.65", "3100022.22");
            reply.export("relist");
            assertApplications(1);
            assertListingUnchanged("OFFLINE", 7, 1);
            var before = service.latestSnapshot(11);
            assertEquals("original title", before.facts().title());
            assertEquals(new BigDecimal("3202500.00"), before.facts().askingPriceYuan());
            jdbc.update("UPDATE listing_info SET status='ON_SALE',owner_customer_id=902,title='later cycle',version=8 WHERE id=11");
            long later = service.delist(11, new ListingDelistRequest("next-cycle", 8L, null)).delistRecordId();
            assertNotEquals(record, later);
            assertEquals(data, call(read(11, id)).accepted());
            assertEquals(data, call(submit(11, "relist-01", 7, record)).accepted());
            call(submit(11, "relist-01", 7, later)).rejected(409, "REQUEST_ID_CONFLICT");
            assertApplications(1);
            assertListingUnchanged("OFFLINE", 9, 2);
            verify(customer, times(1)).verifyForListingSubmissionEvidence(11L, 7L, 901L, "relist-01");
        }
    }

    @Test void unchangedRelistStillCreatesItsOwnPendingReview() throws Exception {
        long record = delist();
        try (var ignored = submitScope()) {
            assertEquals("UNCHANGED", service.relistPrecheck(11).result());
            var data = call(submit(11, "unchanged", 6, record)).accepted();
            String id = assertSummary(data, "RELIST", 6, "unchanged");
            assertEquals(Long.toString(record), data.get("delistRecordId").textValue());
            assertEquals("5", data.get("snapshotVersion").textValue());
            assertEquals(data, call(read(11, id)).accepted());
            verify(customer).verifyForListingSubmissionEvidence(11L, 6L, 901L, "unchanged");
            assertListingUnchanged("OFFLINE", 6, 1);
            assertApplications(1);
        }
    }

    @Test void exactReplayOnlyAndNewKeyCannotSupersedePendingApplication() throws Exception {
        firstDraft();
        insert(12);
        jdbc.update("UPDATE listing_info SET status='PENDING_REVIEW' WHERE id=12");
        try (var ignored = submitScope()) {
            var data = call(submit(11, "Request-a", 5)).accepted();
            call(submit(11, "Request-a", 6)).rejected(409, "REQUEST_ID_CONFLICT");
            call(submit(12, "Request-a", 5)).rejected(409, "REQUEST_ID_CONFLICT");
            call(submit(11, "Request-a", 5, 1L)).rejected(409, "REQUEST_ID_CONFLICT");
            call(submit(11, "request-a", 5)).rejected(409, "LISTING_APPLICATION_PENDING");
            assertEquals(data, call(submit(11, "Request-a", 5)).accepted());
            assertApplications(1);
            assertListingUnchanged("PENDING_REVIEW", 5, 0);
        }
    }

    @Test void readSubmitAndExactReplayRequirePresentPermissionAndCurrentOwnerEvenForAdmin() throws Exception {
        firstDraft();
        call(submit(11, "release", 5)).rejected(401, "AUTHENTICATION_REQUIRED");
        String id;
        try (var ignored = submitScope()) { id = call(submit(11, "release", 5)).accepted().get("applicationId").textValue(); }
        try (var ignored = scope(false, READ)) { call(submit(11, "release", 5)).rejected(403, "PERMISSION_DENIED"); }
        try (var ignored = scope(false, OWN)) { call(read(11, id)).rejected(403, "PERMISSION_DENIED"); }
        jdbc.update("UPDATE listing_info SET owner_user_id=124 WHERE id=11"); // signed broker still matches 41
        for (boolean admin : List.of(false, true)) {
            try (var ignored = scope(admin, OWN, ALL, READ, "listing.read.all", "customer.read")) {
                call(submit(11, "fresh", 5)).rejected(403, "PERMISSION_DENIED");
                call(submit(11, "release", 5)).rejected(403, "PERMISSION_DENIED");
                call(read(11, id)).rejected(403, "PERMISSION_DENIED");
            }
        }
        jdbc.update("UPDATE listing_info SET owner_user_id=NULL WHERE id=11");
        try (var ignored = ListingAuthzScopeFixture.open(true, List.of(READ, OWN), List.of(READ, OWN), Map.of("STORE", 41L))) {
            call(read(11, id)).rejected(403, "PERMISSION_DENIED");
        }
        try (var ignored = submitScope()) {
            assertEquals(id, call(read(11, id)).accepted().get("applicationId").textValue());
            jdbc.update("UPDATE listing_info SET deleted=1 WHERE id=11");
            call(submit(11, "release", 5)).rejected(404, "NOT_FOUND");
            call(read(11, id)).rejected(404, "NOT_FOUND");
        }
        assertApplications(1);
        verify(customer, times(1)).verifyForListingSubmissionEvidence(anyLong(), anyLong(), anyLong(), anyString());
    }

    @ParameterizedTest @ValueSource(strings = {
            "\"requestId\":\"input\",\"expectedVersion\":5,\"status\":\"PENDING\"",
            "\"requestId\":\"input\",\"expectedVersion\":5,\"facts\":{\"ownerCustomerId\":\"999\"}",
            "\"requestId\":\"input\",\"expectedVersion\":5,\"actorUserId\":\"999\"",
            "\"requestId\":\"input\",\"expectedVersion\":5,\"unknown\":null",
            "\"requestId\":42,\"expectedVersion\":5", "\"requestId\":\"input\",\"expectedVersion\":\"5\"",
            "\"requestId\":\"input\",\"expectedVersion\":5.7", "\"requestId\":\"input\",\"expectedVersion\":false",
            "\"requestId\":\"input\",\"expectedVersion\":9223372036854775808",
            "\"requestId\":\"input\",\"expectedVersion\":5,\"expectedDelistRecordId\":\"1\"",
            "\"requestId\":\"input\",\"expectedVersion\":5,\"expectedDelistRecordId\":1.2",
            "\"requestId\":\"\",\"expectedVersion\":5", "\"requestId\":\"input\",\"expectedVersion\":-1",
            "\"requestId\":\"input\"", "\"expectedVersion\":5"
    })
    void inputMustMatchCommandSchemaAndCannotSupplyServerFacts(String fields) throws Exception {
        firstDraft();
        try (var ignored = submitScope()) {
            call(post(APPLICATIONS, 11).contentType(MediaType.APPLICATION_JSON).content("{" + fields + "}"))
                    .rejected(400, "INVALID_ARGUMENT");
            assertApplications(0);
            assertListingUnchanged("PENDING_REVIEW", 5, 0);
            verifyNoInteractions(customer);
        }
    }

    @Test void currentDraftAndTrueHistoryMustBeEligibleBeforeAnyCustomerVerification() throws Exception {
        try (var ignored = submitScope()) {
            call(submit(11, "on-sale", 5)).rejected(409, "NOT_APPLICABLE");
            firstDraft();
            jdbc.update("UPDATE listing_info SET title=' ',area=0 WHERE id=11");
            call(submit(11, "invalid-first", 5)).rejected(409, "CURRENT_FACTS_INVALID");
            jdbc.update("UPDATE listing_info SET status='OFFLINE',title='valid title',area=12 WHERE id=11");
            jdbc.update("UPDATE listing_info SET owner_customer_id=NULL WHERE id=11");
            call(submit(11, "missing-current-owner", 5)).rejected(409, "CURRENT_FACTS_INVALID");
            jdbc.update("UPDATE listing_info SET status='ON_SALE',owner_customer_id=901 WHERE id=11");
            long record = service.delist(11, FIRST).delistRecordId();
            call(submit(11, "unbound", 6)).rejected(409, "DELIST_CYCLE_CONFLICT");
            call(submit(11, "wrong-cycle", 6, record + 9)).rejected(409, "DELIST_CYCLE_CONFLICT");
            jdbc.update("UPDATE listing_info SET owner_customer_id=902,version=7 WHERE id=11");
            call(submit(11, "unverified-rebinding", 7, record)).rejected(409, "OWNER_ADJUSTMENT_REQUIRED");
            jdbc.update("UPDATE listing_info SET owner_customer_id=901,asking_price_yuan=0,version=8 WHERE id=11");
            call(submit(11, "invalid-relist", 8, record)).rejected(409, "CURRENT_FACTS_INVALID");
            verifyNoInteractions(customer);
            assertApplications(0);
            assertListingUnchanged("OFFLINE", 8, 1);
        }
    }

    @ParameterizedTest @CsvSource({"NOT_FOUND,404", "FORBIDDEN,403", "INVALID_ARGUMENT,400", "DEPENDENCY_UNAVAILABLE,503"})
    void customerVerificationFailureCannotWriteAndDoesNotConsumeTheKey(RagErrorCode code, int status) throws Exception {
        firstDraft();
        doThrow(new RagException(code, "ownerProfile")).doReturn(ownerEvidence(freshUntil())).when(customer)
                .verifyForListingSubmissionEvidence(11L, 5L, 901L, "verify");
        try (var ignored = submitScope()) {
            call(submit(11, "verify", 5)).rejected(status, code.name());
            assertApplications(0);
            assertListingUnchanged("PENDING_REVIEW", 5, 0);
            call(submit(11, "verify", 5)).accepted();
            assertApplications(1);
        }
    }

    @Test void expiredOwnerVerificationCannotBeStoredAsPending() throws Exception {
        firstDraft();
        doReturn(ownerEvidence(Instant.now().minusSeconds(1).getEpochSecond())).when(customer)
                .verifyForListingSubmissionEvidence(11L, 5L, 901L, "expired");
        try (var ignored = submitScope()) {
            call(submit(11, "expired", 5)).rejected(409, "OWNER_VERIFICATION_EXPIRED");
            assertApplications(0);
            assertListingUnchanged("PENDING_REVIEW", 5, 0);
        }
    }

    private String assertSummary(JsonNode data, String type, long version, String key) {
        assertKeys(data, "applicationId", "listingId", "type", "submittedVersion", "delistRecordId", "snapshotVersion",
                "actorUserId", "requestId", "submittedAt", "status", "facts", "ownerIdentityRevision");
        assertEquals("11", data.get("listingId").textValue());
        assertEquals(type, data.get("type").textValue());
        assertEquals(Long.toString(version), data.get("submittedVersion").textValue());
        assertEquals("PENDING", data.get("status").textValue());
        assertEquals("123", data.get("actorUserId").textValue());
        assertEquals(key, data.get("requestId").textValue());
        String id = data.get("applicationId").textValue();
        assertEquals(id, UUID.fromString(id).toString());
        Instant stored = jdbc.queryForObject("SELECT submitted_at FROM listing_application WHERE application_id=?",
                (rs, n) -> rs.getTimestamp(1).toInstant(), id);
        assertEquals(stored, Instant.parse(data.get("submittedAt").textValue()));
        return id;
    }

    private void assertFacts(JsonNode data, long owner, String title, String address, String layout, String area, String price) {
        var facts = data.get("facts");
        assertKeys(facts, "ownerCustomerId", "title", "address", "layout", "areaSquareMetres", "askingPriceYuan");
        assertEquals(Long.toString(owner), facts.get("ownerCustomerId").textValue());
        assertEquals(title, facts.get("title").textValue());
        assertEquals(address, facts.get("address").textValue());
        assertEquals(layout, facts.get("layout").textValue());
        assertEquals(0, new BigDecimal(area).compareTo(new BigDecimal(facts.get("areaSquareMetres").textValue())));
        assertEquals(0, new BigDecimal(price).compareTo(new BigDecimal(facts.get("askingPriceYuan").textValue())));
    }
}
