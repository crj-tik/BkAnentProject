package com.bkanent.listing.rag;

import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.listing.customer.CustomerProfileVerifyClient;
import com.bkanent.common.authz.AuthzRestExceptionHandler;
import com.bkanent.listing.controller.ListingApplicationController;
import com.bkanent.listing.controller.ListingRagExceptionHandler;
import com.bkanent.listing.service.ListingApplicationService;
import com.bkanent.listing.service.ListingApplicationReviewAuthorization;
import com.bkanent.listing.config.ListingApplicationReviewScopeProperties;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.time.Instant;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** All listing work uses the parent fixture's data source. Only the return boundary of Customer is isolated. */
abstract class ListingApplicationH2Fixture extends ListingDelistH2Fixture {
    static final String READ = "listing.read";
    static final String APPLICATIONS = "/listings/{id}/listing-applications";
    final CustomerProfileVerifyClient customer = mock(CustomerProfileVerifyClient.class);
    MockMvc mvc;
    ListingApplicationService applications;
    final ListingApplicationReviewScopeProperties reviewScopes = new ListingApplicationReviewScopeProperties();

    /** H2 equivalent of the managed listing_application migration, including both independent uniqueness guards. */
    @BeforeEach void createApplications() {
        jdbc.execute("""
                CREATE TABLE listing_application (
                  application_id CHAR(36) PRIMARY KEY, listing_id BIGINT NOT NULL, type VARCHAR(16) NOT NULL,
                  submitted_version BIGINT NOT NULL, delist_record_id BIGINT, snapshot_version BIGINT,
                  actor_user_id BIGINT NOT NULL, request_id VARCHAR(128) NOT NULL, request_hash BINARY(32) NOT NULL,
                  owner_customer_id BIGINT NOT NULL, title VARCHAR(128) NOT NULL, address VARCHAR(255) NOT NULL,
                  layout VARCHAR(32) NOT NULL, area DECIMAL(10,2) NOT NULL, asking_price_yuan DECIMAL(16,2) NOT NULL,
                  submitted_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP, status VARCHAR(24) NOT NULL,
                  submitted_owner_user_id BIGINT,submitted_broker_id BIGINT,submitted_company_id BIGINT,binding_recorded BOOLEAN NOT NULL DEFAULT FALSE,
                  history_incomparable BOOLEAN NOT NULL DEFAULT FALSE,
                  incomparable_delist_record_id BIGINT REFERENCES listing_status_record(id), owner_identity_revision BIGINT,
                  active_listing_id BIGINT GENERATED ALWAYS AS (CASE WHEN status='PENDING' THEN listing_id ELSE NULL END),
                  UNIQUE(actor_user_id, request_id), UNIQUE(active_listing_id),
                  FOREIGN KEY (listing_id) REFERENCES listing_info(id),
                  FOREIGN KEY (delist_record_id) REFERENCES listing_delist_snapshot(delist_record_id),
                  CHECK ((type='FIRST' AND NOT history_incomparable AND delist_record_id IS NULL AND snapshot_version IS NULL
                            AND incomparable_delist_record_id IS NULL) OR
                         (type='RELIST' AND NOT history_incomparable AND delist_record_id IS NOT NULL AND snapshot_version IS NOT NULL
                            AND incomparable_delist_record_id IS NULL) OR
                         (type='RELIST' AND history_incomparable AND delist_record_id IS NULL AND snapshot_version IS NULL
                            AND owner_identity_revision IS NOT NULL)),
                  CHECK (submitted_version>=0 AND owner_customer_id>0 AND area>0 AND asking_price_yuan>0))
                """);
        jdbc.execute("""
                CREATE TABLE listing_application_review (
                  review_id CHAR(36) PRIMARY KEY,application_id CHAR(36) NOT NULL UNIQUE REFERENCES listing_application(application_id),
                  listing_id BIGINT NOT NULL REFERENCES listing_info(id),reviewer_user_id BIGINT NOT NULL,request_id VARCHAR(128) NOT NULL,
                  request_hash BINARY(32) NOT NULL,reviewed_submitted_version BIGINT NOT NULL,decision VARCHAR(16) NOT NULL,
                  reason VARCHAR(255),decided_at TIMESTAMP(6) NOT NULL,application_status VARCHAR(24) NOT NULL,
                  listing_status VARCHAR(32) NOT NULL,resulting_version BIGINT NOT NULL,
                  status_record_id BIGINT REFERENCES listing_status_record(id),index_event_id VARCHAR(64),
                  UNIQUE(reviewer_user_id,request_id))
                """);
        applications = transactional(new ListingApplicationService(jdbc, tx.getTransactionManager(),
                service, outbox, receipts, customer, new ListingApplicationReviewAuthorization(reviewScopes), history));
        mvc = MockMvcBuilders.standaloneSetup(new ListingApplicationController(applications),
                new com.bkanent.listing.controller.ListingApplicationQueueController(applications))
                .setControllerAdvice(new ListingRagExceptionHandler(), new AuthzRestExceptionHandler()).build();
        when(customer.verifyForListingSubmissionEvidence(anyLong(), anyLong(), anyLong(), anyString()))
                .thenAnswer(call -> {
                    assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager
                            .isActualTransactionActive(), "Customer RPC must run outside the listing transaction");
                    return ownerEvidence(freshUntil());
                });
        when(customer.verifyForListingApprovalOwner(anyLong(), anyLong(), anyString(), anyLong(),
                anyString(), anyLong(), anyLong())).thenAnswer(call -> {
            assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
            return new CustomerProfileVerifyClient.ApprovalOwnerEvidence(true, freshUntil());
        });
    }

    static long freshUntil() { return Instant.now().plusSeconds(60).getEpochSecond(); }

    static CustomerProfileVerifyClient.SubmissionOwnerEvidence ownerEvidence(long expires) {
        return new CustomerProfileVerifyClient.SubmissionOwnerEvidence(expires, 42);
    }

    void assertApplications(int count) {
        assertEquals(count, value("SELECT COUNT(*) FROM listing_application"));
        assertEquals(count, value("SELECT COUNT(*) FROM listing_application WHERE status='PENDING'"));
    }

    void firstDraft() {
        jdbc.update("UPDATE listing_info SET status='PENDING_REVIEW' WHERE id=11");
    }

    long delist() {
        try (var ignored = scope(false, OWN)) {
            return service.delist(11, FIRST).delistRecordId();
        }
    }

    void assertListingUnchanged(String status, long version, int delistCount) {
        assertEquals(status, jdbc.queryForObject("SELECT status FROM listing_info WHERE id=11", String.class));
        assertEquals(version, value("SELECT version FROM listing_info WHERE id=11"));
        assertTrue(domain.searchOnSalePage(null).rows().stream().noneMatch(row -> row.getId() == 11L));
        for (String table : List.of("listing_status_record", "listing_delist_snapshot", "listing_rag_outbox")) {
            assertEquals(delistCount, value("SELECT COUNT(*) FROM " + table), table);
        }
        assertEquals(delistCount, value("SELECT COALESCE(SUM(revision),0) FROM listing_rag_revision"));
    }

    static AuthzRequestScope.Scope submitScope() {
        return scope(false, OWN, READ, "customer.read");
    }

    static MockHttpServletRequestBuilder submit(long listing, String requestId, long version) {
        return submit(listing, requestId, version, null);
    }

    static MockHttpServletRequestBuilder submit(long listing, String requestId, long version, Long baseline) {
        return post(APPLICATIONS, listing).contentType(MediaType.APPLICATION_JSON)
                .content("{\"requestId\":\"" + requestId + "\",\"expectedVersion\":" + version
                        + ",\"expectedDelistRecordId\":" + baseline + "}");
    }

    static MockHttpServletRequestBuilder read(long listing, String applicationId) {
        return get(APPLICATIONS + "/{applicationId}", listing, applicationId);
    }

    record Reply(int status, JsonNode envelope, byte[] body) {
        JsonNode accepted() {
            assertEquals(200, status, envelope::toString);
            assertKeys(envelope, "success", "code", "message", "data");
            assertTrue(envelope.get("success").isBoolean() && envelope.get("success").booleanValue());
            assertEquals("0", envelope.get("code").textValue());
            assertEquals("OK", envelope.get("message").textValue());
            assertTrue(envelope.get("data").isObject());
            return envelope.get("data");
        }

        void rejected(int expectedStatus, String code) {
            assertEquals(expectedStatus, status, envelope::toString);
            assertKeys(envelope, "success", "code", "message", "data");
            assertTrue(envelope.get("success").isBoolean() && !envelope.get("success").booleanValue());
            assertEquals(code, envelope.get("code").textValue());
            assertEquals(code, envelope.get("message").textValue());
            JsonNode details = envelope.get("data");
            if (expectedStatus == 409 && !details.isNull()) {
                assertKeys(details, "issues");
                assertTrue(details.get("issues").isArray() && !details.get("issues").isEmpty());
                for (var issue : details.get("issues")) assertKeys(issue, "field", "code");
            }
        }

        void export(String name) throws Exception {
            if (Boolean.getBoolean("listing.application.samples")) {
                var directory = Files.createDirectories(Path.of("target", "listing-application-samples"));
                Files.write(directory.resolve(name + ".json"), body);
            }
        }
    }

    Reply call(MockHttpServletRequestBuilder request) throws Exception {
        var response = mvc.perform(request).andReturn().getResponse();
        byte[] bytes = response.getContentAsByteArray();
        return new Reply(response.getStatus(), json.readTree(bytes), bytes);
    }

    static void assertKeys(JsonNode node, String... expected) {
        Set<String> actual = new HashSet<>();
        node.fieldNames().forEachRemaining(actual::add);
        assertEquals(Set.of(expected), actual);
    }

    static void await(CountDownLatch latch) throws InterruptedException {
        assertTrue(latch.await(8, TimeUnit.SECONDS), "Timed out waiting for the other transaction");
    }
}
