package com.bkanent.listing.rag;

import com.bkanent.common.authz.*;
import com.bkanent.listing.config.ListingApplicationReviewScopeProperties.ScopeGrant;
import com.bkanent.listing.config.ListingAuthorizationProperties;
import com.bkanent.listing.customer.CustomerProfileVerifyClient;

import static org.mockito.Mockito.*;
import com.bkanent.listing.controller.ListingApplicationController;
import com.bkanent.listing.controller.ListingRagExceptionHandler;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.listing.model.ListingDelistRequest;
import com.fasterxml.jackson.databind.JsonNode;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SchemaLocation;
import com.networknt.schema.SchemaValidatorsConfig;
import com.networknt.schema.SpecVersion;
import org.h2.api.Trigger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.KeyPair;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** Real Spring/H2 review transaction; only the existing Customer verification boundary is isolated. */
class ListingApplicationReviewTest extends ListingApplicationH2Fixture {
    private static final String REVIEW = "listing.application.review";
    private static final long REVIEWER = 456L; // Deliberately not listing owner 123 or legacy broker 41.
    private static final String TOKEN = "review-test-token";
    private static final String KEY = "review-test-key";

    @BeforeEach void configureExplicitReviewScope() {
        reviewScopes.setGrants(List.of(new ScopeGrant(REVIEWER, 11, 123L, null)));
    }

    @Test void administratorViewsFrozenFirstApplicationAndApprovesOneAtomicListing() throws Exception {
        firstDraft();
        var application = application("first", 5, null);
        String id = application.get("applicationId").textValue();
        try (var ignored = actorScope(REVIEWER, true, List.of(REVIEW), "GET", path(11, id), new byte[0])) {
            assertEquals(application, call(get(path(11, id))).accepted());
        }
        var result = approveThroughIngress(id, true).accepted();
        assertReview(result, id, "APPROVE", "APPROVED", "ON_SALE", 6);
        assertTrue(result.get("reason").isNull());
        long history = Long.parseLong(result.get("statusRecordId").textValue());
        assertEquals("LISTING_APPROVED", jdbc.queryForObject(
                "SELECT action FROM listing_status_record WHERE id=?", String.class, history));
        assertEquals(REVIEWER, jdbc.queryForObject(
                "SELECT operator_user_id FROM listing_status_record WHERE id=?", Long.class, history));
        assertEquals(result.get("reviewId").textValue(), jdbc.queryForObject(
                "SELECT request_id FROM listing_status_record WHERE id=?", String.class, history));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM listing_rag_outbox WHERE event_id=? AND listing_id=11",
                Long.class, result.get("indexEventId").textValue()));
        assertEquals(1, value("SELECT COUNT(*) FROM listing_application_review"));
        assertEquals(1, value("SELECT COUNT(*) FROM listing_status_record"));
        assertEquals(1, value("SELECT COUNT(*) FROM listing_rag_outbox"));
        assertTrue(domain.searchOnSalePage(null).rows().stream().anyMatch(row -> row.getId() == 11L));
        try (var ignored = submitScope()) {
            assertEquals("APPROVED", call(read(11, id)).accepted().get("status").textValue());
            assertEquals(application, call(submit(11, "first", 5)).accepted(), "the original acceptance receipt stays immutable");
        }
    }

    private Reply approveThroughIngress(String applicationId, boolean administrator) throws Exception {
        var authority = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var properties = new ListingAuthorizationProperties();
        properties.setEnabled(true);
        properties.setAuthorityPublicKeys(Map.of(KEY, ServiceIdentityCrypto.encodePublicKey(authority.getPublic())));
        var ingress = MockMvcBuilders.standaloneSetup(new ListingApplicationController(applications))
                .setControllerAdvice(new ListingRagExceptionHandler(), new AuthzRestExceptionHandler())
                .addFilters(new ListingAuthorizationIngressFilter(properties)).build();
        String route = path(11, applicationId) + "/review";
        byte[] body = "{\"requestId\":\"approve-first\",\"expectedSubmittedVersion\":5,\"decision\":\"APPROVE\"}"
                .getBytes(StandardCharsets.UTF_8);
        var signed = sign(authority, REVIEWER, administrator, List.of(REVIEW), "POST", route, body);
        var response = ingress.perform(post(route).contentType(MediaType.APPLICATION_JSON).content(body)
                .header("Authorization", "Bearer " + TOKEN)
                .header(AuthzTransportHeaders.REQUEST_BINDING_HEADER, AuthzWireCodec.encodeBinding(signed.binding()))
                .header(AuthzTransportHeaders.RESPONSE_HEADER, AuthzWireCodec.encodeResponse(signed.response())))
                .andReturn().getResponse();
        var reply = new Reply(response.getStatus(), json.readTree(response.getContentAsByteArray()),
                response.getContentAsByteArray());
        assertSchema(body, reply);
        return reply;
    }

    @Test void explicitlyDelegatedReviewerCanDecideOnlyForCurrentOwnerAndCannotReplayAfterRevocation() throws Exception {
        firstDraft();
        var application = application("delegated-application", 5, null);
        String id = application.get("applicationId").textValue();
        reviewScopes.setGrants(List.of(new ScopeGrant(REVIEWER, 11, 123L, null, true)));
        try (var ignored = actorScope(REVIEWER, false, List.of(REVIEW), "GET", path(11, id), new byte[0])) {
            assertEquals(application, call(get(path(11, id))).accepted());
        }
        reviewAs(REVIEWER + 1, false, List.of(REVIEW), id, "different-reviewer", 5, "APPROVE", null)
                .rejected(403, "PERMISSION_DENIED");
        reviewAs(REVIEWER, false, List.of("listing.signing.review.approve"), id, "wrong-action", 5, "APPROVE", null)
                .rejected(403, "PERMISSION_DENIED");
        reviewScopes.setGrants(List.of(new ScopeGrant(REVIEWER, 11, 124L, null, true)));
        reviewAs(REVIEWER, false, List.of(REVIEW), id, "stale-owner", 5, "APPROVE", null)
                .rejected(403, "PERMISSION_DENIED");
        assertPendingUnchanged(5);
        assertThrows(IllegalArgumentException.class,
                () -> reviewScopes.setGrants(List.of(new ScopeGrant(123, 11, 123L, null, true))));
        assertThrows(IllegalArgumentException.class,
                () -> reviewScopes.setGrants(List.of(new ScopeGrant(REVIEWER, 11, null, 41L, true))));
        reviewScopes.setGrants(List.of(new ScopeGrant(REVIEWER, 11, 123L, null, true)));
        var approved = approveThroughIngress(id, false).accepted();
        assertReview(approved, id, "APPROVE", "APPROVED", "ON_SALE", 6);
        assertEquals(approved, approveThroughIngress(id, false).accepted());
        reviewScopes.setGrants(List.of(new ScopeGrant(REVIEWER, 11, 123L, null)));
        reviewAs(REVIEWER, false, List.of(REVIEW), id, "approve-first", 5, "APPROVE", null)
                .rejected(403, "PERMISSION_DENIED");
        assertEquals(1, value("SELECT COUNT(*) FROM listing_application_review"));
    }

    @Test void companyQueueUsesSubmittedAuthorityAcrossListingsAndRejectsCrossCompanyAndSelf() throws Exception {
        reviewScopes.setGrants(List.of());
        reviewScopes.setQueueCompanyIds(java.util.Set.of(100L, 200L));
        firstDraft();
        insert(12); insert(13); insert(14);
        jdbc.update("UPDATE listing_info SET status='PENDING_REVIEW' WHERE id IN (12,13,14)");
        String route="/listings/application-review/queue";
        String first=queuedApplication(11, "queue-first", 100L, 8L);
        String second=queuedApplication(12, "queue-second", 100L, 9L);
        String foreign=queuedApplication(13, "queue-foreign", 200L, 10L);
        String legacy=queuedApplication(14, "queue-legacy", null, 8L);
        assertEquals(1, value("SELECT COUNT(*) FROM listing_application WHERE submitted_company_id IS NULL"));
        try (var ignored = companyScope(REVIEWER, List.of(REVIEW), 100L, 8L)) {
            var page=call(get(route).param("limit","1")).accepted();
            assertEquals(first,page.at("/items/0/applicationId").asText());
            assertEquals(first,page.path("nextAfter").asText());
            assertEquals(second,call(get(route).param("after",first).param("limit","1")).accepted().at("/items/0/applicationId").asText());
            call(get(route).param("after",foreign)).rejected(403,"PERMISSION_DENIED");
            call(get(path(13,foreign))).rejected(403,"PERMISSION_DENIED");
            call(get(path(14,legacy))).rejected(403,"PERMISSION_DENIED");
            var body="{\"requestId\":\"company-review\",\"expectedSubmittedVersion\":5,\"decision\":\"APPROVE\"}";
            call(post(path(13,foreign)+"/review").contentType(MediaType.APPLICATION_JSON).content(body))
                    .rejected(403,"PERMISSION_DENIED");
            var approve=call(post(path(11,first)+"/review").contentType(MediaType.APPLICATION_JSON).content(body)).accepted();
            assertEquals("ON_SALE", approve.path("listingStatus").asText());
            assertEquals(second,call(get(route)).accepted().at("/items/0/applicationId").asText());
            reviewScopes.setQueueCompanyIds(java.util.Set.of(200L));
            call(post(path(11,first)+"/review").contentType(MediaType.APPLICATION_JSON).content(body))
                    .rejected(403,"PERMISSION_DENIED");
        }
        try (var ignored = companyScope(123L, List.of(REVIEW), 200L, 10L)) {
            assertEquals(0,call(get(route)).accepted().path("items").size());
        }
        try (var ignored = companyScope(REVIEWER, List.of("listing.signing.review.approve"), 200L, 10L)) {
            call(get(route)).rejected(403,"PERMISSION_DENIED");
        }
        try (var ignored = companyScope(REVIEWER, List.of(REVIEW), 200L, 10L)) {
            jdbc.update("UPDATE listing_info SET owner_user_id=777 WHERE id=13");
            assertEquals(0,call(get(route)).accepted().path("items").size());
            call(get(path(13,foreign))).rejected(403,"PERMISSION_DENIED");
        }
    }

    private String queuedApplication(long id, String key, Long company, long store) throws Exception {
        try (var ignored = companyScope(123L, List.of(OWN, READ, "customer.read"), company, store)) {
            return call(submit(id,key,5)).accepted().path("applicationId").asText();
        }
    }

    private static AuthzRequestScope.Scope companyScope(long actor, List<String> operations, Long company, long store) throws Exception {
        var ids = new java.util.HashMap<>(Map.of("BROKER",41L,"STORE",store));
        if (company != null) ids.put("COMPANY",company);
        var pair=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        String route="/listings/testing";
        var signed=sign(pair,actor,false,operations,"GET",route,new byte[0],ids);
        return AuthzRequestScope.verifyAndOpen(signed.response(),signed.binding(),TOKEN,
                "listing-master-service","GET",route,null,new byte[0],Map.of(KEY,pair.getPublic()),Instant.now());
    }

    @Test void legacyMissingSnapshotStillRequiresFreshCompleteApplicationAndDirectReview() throws Exception {
        firstDraft();
        String oldId = application("old-application", 5, null).get("applicationId").asText();
        var old = review(oldId, "old-approval", 5, "APPROVE", null).accepted();
        long delistRecord;
        try (var ignored = scope(false, OWN)) {
            delistRecord = service.delist(11, new ListingDelistRequest("legacy-delist", 6L, null)).delistRecordId();
        }
        jdbc.update("DELETE FROM listing_delist_snapshot WHERE delist_record_id=?", delistRecord);

        try (var ignored = submitScope()) {
            call(submit(11, "wrong-cycle", 7)).rejected(409, "DELIST_CYCLE_CONFLICT");
        }
        var pending = application("legacy-relist", 7, delistRecord);
        String newId = pending.get("applicationId").asText();
        assertNotEquals(oldId, newId);
        assertEquals("RELIST", pending.get("type").asText());
        assertEquals("PENDING", pending.get("status").asText());
        assertEquals("42", pending.get("ownerIdentityRevision").asText());
        assertEquals(Long.toString(delistRecord), pending.get("delistRecordId").asText());
        assertTrue(pending.get("snapshotVersion").isNull());
        assertTrue(pending.get("historyIncomparable").asBoolean());
        assertEquals("OFFLINE", jdbc.queryForObject("SELECT status FROM listing_info WHERE id=11", String.class));
        assertEquals(old, review(oldId, "old-approval", 5, "APPROVE", null).accepted());
        assertEquals("OFFLINE", jdbc.queryForObject("SELECT status FROM listing_info WHERE id=11", String.class));

        var approved = review(newId, "legacy-approve", 7, "APPROVE", null).accepted();
        assertEquals("ON_SALE", approved.get("listingStatus").asText());
        assertEquals("8", approved.get("resultingVersion").asText());
        assertEquals(approved, review(newId, "legacy-approve", 7, "APPROVE", null).accepted());
        assertEquals(0, value("SELECT COUNT(*) FROM listing_delist_snapshot"));
        assertEquals(2, value("SELECT COUNT(*) FROM listing_application_review"));
        assertEquals(3, value("SELECT COUNT(*) FROM listing_status_record"));
    }

    @Test void legacyImportedOfflineWithoutAnyDelistRecordUsesCurrentFactsOnly() throws Exception {
        jdbc.update("UPDATE listing_info SET status='OFFLINE' WHERE id=11");
        var accepted = application("legacy-import", 5, null);
        assertEquals("RELIST", accepted.path("type").asText());
        assertTrue(accepted.path("historyIncomparable").asBoolean());
        assertTrue(accepted.path("delistRecordId").isNull());
        assertTrue(accepted.path("snapshotVersion").isNull());
        assertEquals("42", accepted.path("ownerIdentityRevision").asText());
        var decision = review(accepted.path("applicationId").asText(), "legacy-import-approve", 5, "APPROVE", null).accepted();
        assertEquals("ON_SALE", decision.path("listingStatus").asText());
        assertEquals(0, value("SELECT COUNT(*) FROM listing_delist_snapshot"));
        assertEquals(1, value("SELECT COUNT(*) FROM listing_status_record"));
    }

    @Test void staleCustomerIdentityCannotApproveAndReturnAllowsFreshEvidence() throws Exception {
        firstDraft();
        var stale = application("old-owner-revision", 5, null);
        String old = stale.path("applicationId").asText();
        when(customer.verifyForListingApprovalOwner(100, 11, old, 5, "stale-owner", 901, 42))
                .thenReturn(new CustomerProfileVerifyClient.ApprovalOwnerEvidence(false, freshUntil()));
        review(old, "stale-owner", 5, "APPROVE", null).rejected(409, "OWNER_IDENTITY_CHANGED");
        assertListingUnchanged("PENDING_REVIEW", 5, 0);
        assertEquals(0, value("SELECT COUNT(*) FROM listing_application_review"));

        review(old, "return-stale-owner", 5, "RETURN", "业主档案已更新").accepted();
        when(customer.verifyForListingSubmissionEvidence(11, 5, 901, "fresh-owner-revision"))
                .thenReturn(new CustomerProfileVerifyClient.SubmissionOwnerEvidence(freshUntil(), 43));
        var fresh = application("fresh-owner-revision", 5, null);
        assertEquals("43", fresh.path("ownerIdentityRevision").asText());
        String current = fresh.path("applicationId").asText();
        assertNotEquals(old, current);
        var success = review(current, "approve-owner-fresh", 5, "APPROVE", null).accepted();
        assertEquals(success, review(current, "approve-owner-fresh", 5, "APPROVE", null).accepted());
        verify(customer, times(1)).verifyForListingApprovalOwner(100, 11, current, 5, "approve-owner-fresh", 901, 43);
        assertEquals(2, value("SELECT COUNT(*) FROM listing_application_review"));
    }

    @Test void oldPendingWithoutOwnerRevisionCanReturnButCannotCreateNewApproval() throws Exception {
        firstDraft();
        String id = application("legacy-before-owner-version", 5, null).path("applicationId").asText();
        jdbc.update("UPDATE listing_application SET owner_identity_revision=NULL WHERE application_id=?", id);
        review(id, "legacy-no-proof", 5, "APPROVE", null).rejected(409, "OWNER_IDENTITY_EVIDENCE_UNAVAILABLE");
        verify(customer, never()).verifyForListingApprovalOwner(anyLong(), anyLong(), anyString(),
                anyLong(), anyString(), anyLong(), anyLong());
        review(id, "legacy-return", 5, "RETURN", "重新核验业主").accepted();
        assertListingUnchanged("PENDING_REVIEW", 5, 0);
    }

    @Test void expiredOrUnavailableOwnerProofCannotWriteNewApproval() throws Exception {
        firstDraft();
        String id = application("owner-proof-deadline", 5, null).path("applicationId").asText();
        when(customer.verifyForListingApprovalOwner(100, 11, id, 5, "deadline-owner", 901, 42))
                .thenReturn(new CustomerProfileVerifyClient.ApprovalOwnerEvidence(true, Instant.now().getEpochSecond()));
        review(id, "deadline-owner", 5, "APPROVE", null).rejected(409, "OWNER_VERIFICATION_EXPIRED");
        when(customer.verifyForListingApprovalOwner(100, 11, id, 5, "down-owner", 901, 42))
                .thenThrow(new com.bkanent.common.rag.RagException(com.bkanent.common.rag.RagErrorCode.DEPENDENCY_UNAVAILABLE));
        review(id, "down-owner", 5, "APPROVE", null).rejected(503, "DEPENDENCY_UNAVAILABLE");
        assertListingUnchanged("PENDING_REVIEW", 5, 0);
        assertEquals(0, value("SELECT COUNT(*) FROM listing_application_review"));
    }

    @Test void unchangedRelistStillNeedsNewApprovalAndKeepsDelistSnapshot() throws Exception {
        long cycle = delist();
        var accepted = application("relist", 6, cycle);
        var result = review(accepted.get("applicationId").textValue(), "approve-relist", 6, "APPROVE", null).accepted();
        assertEquals("7", result.get("resultingVersion").textValue());
        assertEquals(2, value("SELECT COUNT(*) FROM listing_status_record"));
        assertEquals(1, value("SELECT COUNT(*) FROM listing_delist_snapshot"));
        assertEquals(2, value("SELECT COUNT(*) FROM listing_rag_outbox"));
        assertEquals("original title", jdbc.queryForObject(
                "SELECT title FROM listing_delist_snapshot WHERE delist_record_id=?", String.class, cycle));
    }

    @ParameterizedTest @NullAndEmptySource @ValueSource(strings = {" ", "\t\n"})
    void returningRequiresAnActualReason(String reason) throws Exception {
        firstDraft();
        String id = application("return-reason", 5, null).get("applicationId").textValue();
        review(id, "return-empty", 5, "RETURN", reason).rejected(400, "INVALID_ARGUMENT");
        assertPendingUnchanged(5);
    }

    @Test void returnPreservesDecisionAndAllowsEditedNewApplicationButNeverOldApproval() throws Exception {
        firstDraft();
        var first = application("before-return", 5, null);
        String firstId = first.get("applicationId").textValue();
        try (var ignored = submitScope()) {
            call(get(path(11, firstId) + "/review")).rejected(404, "NOT_FOUND");
        }
        var returned = review(firstId, "return-01", 5, "RETURN", "地址需补充真实性说明").accepted();
        assertReview(returned, firstId, "RETURN", "RETURNED", "PENDING_REVIEW", 5);
        assertTrue(returned.get("statusRecordId").isNull());
        assertTrue(returned.get("indexEventId").isNull());
        assertEquals("地址需补充真实性说明", returned.get("reason").textValue());
        try (var ignored = submitScope()) {
            assertEquals(returned, call(get(path(11, firstId) + "/review")).accepted());
        }
        try (var ignored = actorScope(REVIEWER, true, List.of(REVIEW), "GET", path(11, firstId) + "/review", new byte[0])) {
            assertEquals(returned, call(get(path(11, firstId) + "/review")).accepted());
        }
        assertEquals(returned, review(firstId, "return-01", 5, "RETURN", "地址需补充真实性说明").accepted());
        assertListingUnchanged("PENDING_REVIEW", 5, 0);
        jdbc.update("UPDATE listing_info SET address='corrected address',version=6 WHERE id=11");
        var second = application("after-return", 6, null);
        String secondId = second.get("applicationId").textValue();
        assertNotEquals(firstId, secondId);
        review(firstId, "cannot-approve-returned", 5, "APPROVE", null)
                .rejected(409, "APPLICATION_ALREADY_REVIEWED");
        review(secondId, "return-01", 6, "APPROVE", null).rejected(409, "REQUEST_ID_CONFLICT");
        assertEquals("APPROVED", review(secondId, "approve-second", 6, "APPROVE", null)
                .accepted().get("applicationStatus").textValue());
        assertEquals(2, value("SELECT COUNT(*) FROM listing_application"));
        assertEquals(2, value("SELECT COUNT(*) FROM listing_application_review"));
        assertEquals(1, value("SELECT COUNT(*) FROM listing_status_record"));
    }

    @Test void identicalApprovalReplaysOnlyWhileCurrentScopeStillAllowsTheResource() throws Exception {
        firstDraft();
        String id = application("replay", 5, null).get("applicationId").textValue();
        var first = review(id, "approve-retry", 5, "APPROVE", null).accepted();
        assertEquals(first, review(id, "approve-retry", 5, "APPROVE", null).accepted());
        review(id, "approve-retry", 5, "RETURN", "changed decision").rejected(409, "REQUEST_ID_CONFLICT");
        review(id, "approve-retry", 6, "APPROVE", null).rejected(409, "REQUEST_ID_CONFLICT");
        assertEquals(1, value("SELECT COUNT(*) FROM listing_application_review"));
        assertEquals(1, value("SELECT COUNT(*) FROM listing_rag_outbox"));
        reviewScopes.setGrants(List.of());
        review(id, "approve-retry", 5, "APPROVE", null).rejected(403, "PERMISSION_DENIED");
    }

    @Test void requestMustNameTheFrozenApplicationVersion() throws Exception {
        firstDraft();
        String id = application("expected-version", 5, null).get("applicationId").textValue();
        review(id, "wrong-version", 4, "APPROVE", null).rejected(409, "APPLICATION_VERSION_CONFLICT");
        assertPendingUnchanged(5);
    }

    enum ChangedFact { TITLE, ADDRESS, LAYOUT, AREA, PRICE, LEGACY_PRICE, OWNER_PROFILE }

    @ParameterizedTest @EnumSource(ChangedFact.class)
    void sameVersionCannotHideChangedSubmissionFacts(ChangedFact fact) throws Exception {
        firstDraft();
        String id = application("same-version", 5, null).get("applicationId").textValue();
        String mutation = switch (fact) {
            case TITLE -> "title='later title'";
            case ADDRESS -> "address='later address'";
            case LAYOUT -> "layout='4BR'";
            case AREA -> "area=89.50";
            case PRICE -> "asking_price_yuan=3300000.00";
            case LEGACY_PRICE -> "total_price=330.25";
            case OWNER_PROFILE -> "owner_customer_id=902";
        };
        jdbc.update("UPDATE listing_info SET " + mutation + " WHERE id=11");
        review(id, "reject-hidden-edit", 5, "APPROVE", null).rejected(409, "SUBMITTED_FACTS_CHANGED");
        assertPendingUnchanged(5);
    }

    @Test void changedBusinessVersionCannotBeApproved() throws Exception {
        firstDraft();
        String id = application("version-change", 5, null).get("applicationId").textValue();
        jdbc.update("UPDATE listing_info SET version=6 WHERE id=11");
        review(id, "reject-new-version", 5, "APPROVE", null).rejected(409, "LISTING_VERSION_CONFLICT");
        assertPendingUnchanged(6);
    }

    @Test void evenNewlyAuthorizedReviewerCannotApproveThePriorResponsibleUserBinding() throws Exception {
        firstDraft();
        String id = application("owner-change", 5, null).get("applicationId").textValue();
        jdbc.update("UPDATE listing_info SET owner_user_id=124 WHERE id=11");
        reviewScopes.setGrants(List.of(new ScopeGrant(REVIEWER, 11, 124L, null)));
        review(id, "reject-old-owner", 5, "APPROVE", null).rejected(409, "LISTING_VERSION_CONFLICT");
        assertPendingUnchanged(5);
    }

    @Test void changedLegacyBrokerBindingCannotHideBehindAnUnchangedPlatformOwner() throws Exception {
        firstDraft();
        String id = application("broker-change", 5, null).get("applicationId").textValue();
        jdbc.update("UPDATE listing_info SET broker_id=42 WHERE id=11");
        review(id, "reject-old-broker", 5, "APPROVE", null).rejected(409, "LISTING_VERSION_CONFLICT");
        assertPendingUnchanged(5);
    }

    @Test void aNewDelistCycleCannotBeApprovedWithOldApplicationEvenIfVersionIsReused() throws Exception {
        long firstCycle = delist();
        String id = application("old-cycle", 6, firstCycle).get("applicationId").textValue();
        jdbc.update("UPDATE listing_info SET status='ON_SALE',version=7 WHERE id=11");
        try (var ignored = scope(false, OWN)) { service.delist(11, new ListingDelistRequest("second-cycle", 7L, null)); }
        jdbc.update("UPDATE listing_info SET version=6 WHERE id=11");
        review(id, "old-cycle-approval", 6, "APPROVE", null).rejected(409, "DELIST_CYCLE_CONFLICT");
        assertEquals(0, value("SELECT COUNT(*) FROM listing_application_review"));
        assertListingUnchanged("OFFLINE", 6, 2);
    }

    @Test void preMigrationApplicationWithoutBindingCanBeReturnedButNotApproved() throws Exception {
        firstDraft();
        String id = application("legacy-binding", 5, null).get("applicationId").textValue();
        jdbc.update("UPDATE listing_application SET binding_recorded=FALSE,submitted_owner_user_id=NULL,submitted_broker_id=NULL");
        review(id, "legacy-approve", 5, "APPROVE", null).rejected(409, "APPLICATION_BINDING_UNAVAILABLE");
        assertPendingUnchanged(5);
        review(id, "legacy-return", 5, "RETURN", "请按当前归属重新提交").accepted();
        assertListingUnchanged("PENDING_REVIEW", 5, 0);
    }

    enum Denial { NOT_ADMIN, ONLY_WIDE_OPERATION, NO_SCOPE, OTHER_LISTING, STALE_OWNER_SCOPE }

    @ParameterizedTest @EnumSource(Denial.class)
    void permissionNamesAndSameStoreDoNotReplaceAdministratorAndResourceProof(Denial denial) throws Exception {
        firstDraft();
        String id = application("authorization", 5, null).get("applicationId").textValue();
        boolean admin = denial != Denial.NOT_ADMIN;
        List<String> operations = denial == Denial.ONLY_WIDE_OPERATION ? List.of(ALL, "listing.read.all") : List.of(REVIEW);
        switch (denial) {
            case NO_SCOPE -> reviewScopes.setGrants(List.of());
            case OTHER_LISTING -> reviewScopes.setGrants(List.of(new ScopeGrant(REVIEWER, 12, 123L, null)));
            case STALE_OWNER_SCOPE -> reviewScopes.setGrants(List.of(new ScopeGrant(REVIEWER, 11, 124L, null)));
            default -> { }
        }
        reviewAs(REVIEWER, admin, operations, id, "denied", 5, "APPROVE", null).rejected(403, "PERMISSION_DENIED");
        assertPendingUnchanged(5);
    }

    @Test void authenticatedReviewerCannotReadAnApplicationUnderAnotherListing() throws Exception {
        firstDraft();
        String id = application("path", 5, null).get("applicationId").textValue();
        insert(12);
        reviewScopes.setGrants(List.of(new ScopeGrant(REVIEWER, 11, 123L, null), new ScopeGrant(REVIEWER, 12, 123L, null)));
        try (var ignored = actorScope(REVIEWER, true, List.of(REVIEW), "GET", path(12, id), new byte[0])) {
            call(get(path(12, id))).rejected(404, "NOT_FOUND");
        }
        assertPendingUnchanged(5);
    }

    @ParameterizedTest @ValueSource(strings = {
        "\"requestId\":\"invalid\",\"expectedSubmittedVersion\":\"5\",\"decision\":\"APPROVE\"",
        "\"requestId\":\"invalid\",\"expectedSubmittedVersion\":5.1,\"decision\":\"APPROVE\"",
        "\"requestId\":7,\"expectedSubmittedVersion\":5,\"decision\":\"APPROVE\"",
        "\"requestId\":\"invalid\",\"expectedSubmittedVersion\":5,\"decision\":\"APPROVE\",\"reviewerUserId\":\"456\"",
        "\"requestId\":\"invalid\",\"expectedSubmittedVersion\":5,\"decision\":\"APPROVE\",\"requestId\":\"again\"",
        "\"requestId\":\"invalid\",\"expectedSubmittedVersion\":5,\"decision\":\"INVALID\"",
        "\"requestId\":\"invalid\",\"expectedSubmittedVersion\":-1,\"decision\":\"APPROVE\"",
        "\"requestId\":\"invalid\",\"expectedSubmittedVersion\":9223372036854775808,\"decision\":\"APPROVE\""
    })
    void reviewHttpInputIsClosedAndDoesNotCoerceValues(String fields) throws Exception {
        firstDraft();
        String id = application("strict-input", 5, null).get("applicationId").textValue();
        byte[] bytes = ("{" + fields + "}").getBytes(StandardCharsets.UTF_8);
        try (var ignored = actorScope(REVIEWER, true, List.of(REVIEW), "POST", path(11, id) + "/review", bytes)) {
            call(post(path(11, id) + "/review").contentType(MediaType.APPLICATION_JSON).content(bytes))
                    .rejected(400, "INVALID_ARGUMENT");
        }
        assertPendingUnchanged(5);
    }

    @Test void approveAndReturnRacingOnOneApplicationHaveOneDurableWinner() throws Exception {
        firstDraft();
        String id = application("decision-race", 5, null).get("applicationId").textValue();
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var a = pool.submit(() -> { ready.countDown(); await(start); return review(id, "race-approve", 5, "APPROVE", null); });
            var b = pool.submit(() -> { ready.countDown(); await(start); return review(id, "race-return", 5, "RETURN", "请补正"); });
            await(ready); start.countDown();
            var results = List.of(a.get(8, TimeUnit.SECONDS), b.get(8, TimeUnit.SECONDS));
            assertEquals(List.of(200, 409), results.stream().map(Reply::status).sorted().toList());
            results.stream().filter(r -> r.status() == 409).findFirst().orElseThrow()
                    .rejected(409, "APPLICATION_ALREADY_REVIEWED");
            var winner = results.stream().filter(r -> r.status() == 200).findFirst().orElseThrow().accepted();
            assertEquals(1, value("SELECT COUNT(*) FROM listing_application_review"));
            long published = "APPROVE".equals(winner.get("decision").textValue()) ? 1 : 0;
            assertEquals(published, value("SELECT COUNT(*) FROM listing_status_record"));
            assertEquals(published, value("SELECT COUNT(*) FROM listing_rag_outbox"));
        } finally { start.countDown(); pool.shutdownNow(); }
    }

    @Test void twoIdenticalConcurrentApprovalsReturnOneImmutableReceipt() throws Exception {
        firstDraft();
        String id = application("identical-race", 5, null).get("applicationId").textValue();
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var a = pool.submit(() -> { ready.countDown(); await(start); return review(id, "same-review", 5, "APPROVE", null); });
            var b = pool.submit(() -> { ready.countDown(); await(start); return review(id, "same-review", 5, "APPROVE", null); });
            await(ready); start.countDown();
            assertEquals(a.get(8, TimeUnit.SECONDS).accepted(), b.get(8, TimeUnit.SECONDS).accepted());
            assertEquals(1, value("SELECT COUNT(*) FROM listing_application_review"));
            assertEquals(1, value("SELECT COUNT(*) FROM listing_status_record"));
            assertEquals(1, value("SELECT COUNT(*) FROM listing_rag_outbox"));
        } finally { start.countDown(); pool.shutdownNow(); }
    }

    @ParameterizedTest
    @ValueSource(strings = {"IDENTICAL", "OTHER_KEY", "ALTERED", "REVOKED"})
    void rechecksOnlyTheExactAuthorizedReceiptAfterAConcurrentHistoryPhantom(String kind) throws Exception {
        firstDraft();
        String id = application("history-race-" + kind, 5, null).get("applicationId").textValue();
        reviewScopes.setGrants(List.of(new ScopeGrant(REVIEWER, 11, 123L, null, true)));
        var readBeforeHistory = new CountDownLatch(1);
        var committed = new CountDownLatch(1);
        var loserThread = new AtomicReference<Thread>();
        var instrumented = spy(jdbc);
        // 只控制读旧待审后、查询历史前的时间点；SQL 仍由原 H2/同事务执行。
        doAnswer(call -> {
            boolean losingRead = Thread.currentThread() == loserThread.get();
            if (losingRead) {
                readBeforeHistory.countDown();
                await(committed);
            }
            var result = call.callRealMethod();
            // 旧查询已完成原权限核验，专门让随后回读原回执的新事务看到撤权。
            if (losingRead && "REVOKED".equals(kind)) reviewScopes.setGrants(List.of());
            return result;
        }).when(instrumented).query(contains("AS last_sale_id"), org.mockito.ArgumentMatchers.<RowMapper<Object>>any(), eq(11L));
        ReflectionTestUtils.setField(service, "jdbc", instrumented);

        var executor = Executors.newSingleThreadExecutor();
        try {
            var loser = executor.submit(() -> {
                loserThread.set(Thread.currentThread());
                return reviewAs(REVIEWER, false, List.of(REVIEW), id, "OTHER_KEY".equals(kind) ? "other" : "winner", 5,
                        "APPROVE", "ALTERED".equals(kind) ? "不同理由" : null);
            });
            await(readBeforeHistory);
            var winner = reviewAs(REVIEWER, false, List.of(REVIEW), id, "winner", 5, "APPROVE", null).accepted();
            committed.countDown();
            var reply = loser.get(8, TimeUnit.SECONDS);
            switch (kind) {
                case "IDENTICAL" -> assertEquals(winner, reply.accepted());
                case "OTHER_KEY" -> reply.rejected(409, "HISTORY_INSUFFICIENT");
                case "ALTERED" -> reply.rejected(409, "REQUEST_ID_CONFLICT");
                case "REVOKED" -> reply.rejected(403, "PERMISSION_DENIED");
                default -> throw new AssertionError(kind);
            }
            assertEquals(1, value("SELECT COUNT(*) FROM listing_application_review"));
            assertEquals(1, value("SELECT COUNT(*) FROM listing_status_record"));
            assertEquals(1, value("SELECT COUNT(*) FROM listing_rag_outbox"));
            verify(customer, times(1)).verifyForListingApprovalOwner(anyLong(), anyLong(), anyString(), anyLong(),
                    anyString(), anyLong(), anyLong());
        } finally {
            committed.countDown();
            executor.shutdownNow();
        }
    }

    @Test void realMissingHistoryWithoutAnOriginalReceiptKeepsTheConflict() throws Exception {
        firstDraft();
        String id = application("history-not-recoverable", 5, null).get("applicationId").textValue();
        // 真实缺下架档案：有历史上架但没有下架快照和原审批回执。
        jdbc.update("""
                INSERT INTO listing_status_record
                  (listing_id,from_status,to_status,action,operator_user_id,request_id)
                VALUES (11,'PENDING_REVIEW','ON_SALE','LISTING_APPROVED',456,'historic-listing-without-snapshot')
                """);
        review(id, "new-review-with-insufficient-history", 5, "APPROVE", null)
                .rejected(409, "HISTORY_INSUFFICIENT");
        assertEquals(0, value("SELECT COUNT(*) FROM listing_application_review"));
        assertEquals(0, value("SELECT COUNT(*) FROM listing_rag_outbox"));
        verify(customer, never()).verifyForListingApprovalOwner(anyLong(), anyLong(), anyString(), anyLong(),
                anyString(), anyLong(), anyLong());
    }

    @Test void outboxFailureRollsBackApplicationDecisionListingAndHistoryThenRetrySucceeds() throws Exception {
        firstDraft();
        String id = application("outbox-failure", 5, null).get("applicationId").textValue();
        jdbc.execute("CREATE TRIGGER fail_outbox BEFORE INSERT ON listing_rag_outbox CALL '" + FailOutbox.class.getName() + "'");
        assertThrows(Exception.class, () -> review(id, "retry-after-failure", 5, "APPROVE", null));
        assertPendingUnchanged(5);
        jdbc.execute("DROP TRIGGER fail_outbox");
        review(id, "retry-after-failure", 5, "APPROVE", null).accepted();
        assertEquals(1, value("SELECT COUNT(*) FROM listing_application_review"));
        assertEquals(1, value("SELECT COUNT(*) FROM listing_rag_outbox"));
    }

    @Test void commitFailureCannotLeaveApprovedApplicationOrAnIndexEvent() throws Exception {
        firstDraft();
        String id = application("commit-failure", 5, null).get("applicationId").textValue();
        jdbc.execute("CREATE TRIGGER fail_review_commit AFTER INSERT ON listing_application_review CALL '" + FailCommit.class.getName() + "'");
        var failure = assertThrows(Exception.class, () -> review(id, "commit-retry", 5, "APPROVE", null));
        Throwable cause = failure;
        while (cause.getCause() != null) cause = cause.getCause();
        assertInstanceOf(InjectedCommitFailure.class, cause);
        assertPendingUnchanged(5);
        jdbc.execute("DROP TRIGGER fail_review_commit");
        review(id, "commit-retry", 5, "APPROVE", null).accepted();
        assertEquals(1, value("SELECT COUNT(*) FROM listing_application_review"));
    }

    private JsonNode application(String key, long version, Long cycle) throws Exception {
        try (var ignored = submitScope()) { return call(submit(11, key, version, cycle)).accepted(); }
    }

    private Reply review(String application, String key, long expectedVersion, String decision, String reason) throws Exception {
        return reviewAs(REVIEWER, true, List.of(REVIEW), application, key, expectedVersion, decision, reason);
    }

    private Reply reviewAs(long actor, boolean admin, List<String> operations, String application,
                           String key, long expectedVersion, String decision, String reason) throws Exception {
        var body = json.createObjectNode().put("requestId", key).put("expectedSubmittedVersion", expectedVersion).put("decision", decision);
        if (reason != null) body.put("reason", reason);
        byte[] bytes = json.writeValueAsBytes(body);
        String route = path(11, application) + "/review";
        try (var ignored = actorScope(actor, admin, operations, "POST", route, bytes)) {
            var reply = call(post(route).contentType(MediaType.APPLICATION_JSON).content(bytes));
            if (reply.status() == 200) assertSchema(bytes, reply);
            return reply;
        }
    }

    private void assertSchema(byte[] body, Reply reply) throws Exception {
        var inputErrors = ReviewSchema.INPUT.validate(json.readTree(body));
        var outputErrors = ReviewSchema.OUTPUT.validate(reply.envelope());
        assertTrue(inputErrors.isEmpty(), inputErrors::toString);
        assertTrue(outputErrors.isEmpty(), outputErrors::toString);
    }

    private static class ReviewSchema {
        private static final JsonSchemaFactory FACTORY = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012);
        private static final SchemaValidatorsConfig CONFIG = SchemaValidatorsConfig.builder().formatAssertionsEnabled(true).build();
        private static final String URI = Path.of("..", "docs", "contracts", "listing-application.schema.json")
                .toAbsolutePath().normalize().toUri().toString();
        static final JsonSchema INPUT = FACTORY.getSchema(SchemaLocation.of(URI + "#/$defs/ReviewInput"), CONFIG);
        static final JsonSchema OUTPUT = FACTORY.getSchema(SchemaLocation.of(URI + "#/$defs/ReviewSuccess"), CONFIG);
    }

    private static String path(long listing, String application) { return "/listings/" + listing + "/listing-applications/" + application; }

    private void assertPendingUnchanged(long version) {
        assertEquals(1, value("SELECT COUNT(*) FROM listing_application WHERE status='PENDING'"));
        assertEquals(0, value("SELECT COUNT(*) FROM listing_application_review"));
        assertListingUnchanged("PENDING_REVIEW", version, 0);
    }

    private static void assertReview(JsonNode data, String application, String decision,
                                     String applicationStatus, String listingStatus, long version) {
        assertKeys(data, "reviewId", "applicationId", "listingId", "decision", "reason", "reviewerUserId", "requestId",
                "reviewedSubmittedVersion", "decidedAt", "applicationStatus", "listingStatus", "resultingVersion", "statusRecordId", "indexEventId");
        assertEquals(application, data.get("applicationId").textValue());
        assertEquals("11", data.get("listingId").textValue());
        assertEquals(Long.toString(REVIEWER), data.get("reviewerUserId").textValue());
        assertEquals(decision, data.get("decision").textValue());
        assertEquals(applicationStatus, data.get("applicationStatus").textValue());
        assertEquals(listingStatus, data.get("listingStatus").textValue());
        assertEquals(Long.toString(version), data.get("resultingVersion").textValue());
        UUID.fromString(data.get("reviewId").textValue());
        Instant.parse(data.get("decidedAt").textValue());
    }

    /** Auth has signed this actor and exact HTTP binding; resource grants remain real server properties. */
    private static AuthzRequestScope.Scope actorScope(long actor, boolean admin, List<String> operations,
                                                     String method, String path, byte[] body) throws Exception {
        var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var signed = sign(pair, actor, admin, operations, method, path, body);
        return AuthzRequestScope.verifyAndOpen(signed.response(), signed.binding(), TOKEN,
                "listing-master-service", method, path, null, body, Map.of(KEY, pair.getPublic()), Instant.now());
    }

    private static SignedRequest sign(KeyPair pair, long actor, boolean admin, List<String> operations,
                                      String method, String path, byte[] body) {
        return sign(pair, actor, admin, operations, method, path, body, Map.of("BROKER", 41L, "STORE", 8L, "COMPANY", 100L));
    }

    private static SignedRequest sign(KeyPair pair, long actor, boolean admin, List<String> operations,
                                      String method, String path, byte[] body, Map<String, Long> identities) {
        String actorId = Long.toString(actor);
        long now = Instant.now().getEpochSecond();
        String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        String bodyHash = AuthzCanonicalHash.bodyHash(body);
        var binding = new RequestBinding("gateway", "listing-master-service", method, path, path, List.of(),
                UUID.randomUUID().toString(), null, null, bodyHash, bodyHash, nonce, now, now + 60);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot(actorId, 1, 1, admin, operations, null,
                identities, AuthzContract.ALGORITHM, KEY, null), pair.getPrivate());
        String permissionsHash = AuthzCanonicalHash.snapshotHash(snapshot);
        var context = AuthzSignature.sign(new AuthorizationContext(actorId, 1, 0, permissionsHash, operations,
                "listing-master-service", binding.requestId(), null, null, bodyHash,
                AuthzCanonicalHash.resolveRequestHash(TOKEN, binding), nonce, now, now + 60, now + 300,
                snapshot.businessIdentities(), AuthzContract.ALGORITHM, KEY, null), pair.getPrivate());
        var freshness = AuthzSignature.sign(new AuthzFreshness(actorId, 1, 0, AuthorizationStatus.ACTIVE,
                permissionsHash, now, now + 30, nonce, AuthzContract.ALGORITHM, KEY, null), pair.getPrivate());
        return new SignedRequest(binding, new AuthzResponse(snapshot, context, freshness));
    }

    private record SignedRequest(RequestBinding binding, AuthzResponse response) { }

    public static class FailOutbox implements Trigger {
        @Override public void fire(Connection connection, Object[] before, Object[] after) throws SQLException {
            throw new SQLException("Injected outbox insert failure", "45000");
        }
    }

    public static class FailCommit implements Trigger {
        @Override public void fire(Connection connection, Object[] before, Object[] after) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void beforeCommit(boolean readOnly) { throw new InjectedCommitFailure(); }
            });
        }
    }

    private static class InjectedCommitFailure extends RuntimeException { }
}
