package com.bkanent.listing.rag;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRestExceptionHandler;
import com.bkanent.common.rag.ListingSigningIdentityRequest;
import com.bkanent.common.rpc.ListingSigningIdentityReceipt;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.listing.config.ListingAuthorizationProperties;
import com.bkanent.listing.controller.ListingSigningRegistrationController;
import com.bkanent.listing.customer.ListingSigningIdentityClient;
import com.bkanent.listing.service.ListingSigningPrecheckService;
import com.bkanent.listing.service.ListingSigningRegistrationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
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

    @BeforeEach
    void setupSigning() {
        insert(11);
        var migration = Path.of("sql/migrations/20261209_listing_primary_signing.sql");
        if (!Files.isRegularFile(migration)) migration = Path.of("..").resolve(migration);
        new ResourceDatabasePopulator(new FileSystemResource(migration)).execute(jdbc.getDataSource());
        var props = new ListingAuthorizationProperties();
        props.setEnabled(true);
        props.setAuthorityPublicKeys(Map.of(KEY_ID, ServiceIdentityCrypto.encodePublicKey(authority.getPublic())));
        var precheck = new ListingSigningPrecheckService(domain, signingIdentities);
        var controller = new ListingSigningRegistrationController(new ListingSigningRegistrationService(jdbc, tx.getTransactionManager(), precheck));
        signing = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new AuthzRestExceptionHandler())
                .addFilters(new ListingAuthorizationIngressFilter(props)).build();
        when(signingIdentities.verify(anyString(), anyLong(), anyLong(), anyLong(), anyLong())).thenAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive(), "Remote proof must precede the database lock");
            assertEquals(901L, (long) call.getArgument(4));
            return identityReceipt(call.getArgument(3), call.getArgument(4));
        });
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
        return "{\"requestId\":\"" + requestId + "\",\"signedConfirmed\":true,\"signedAt\":\"2026-12-01T09:00:00Z\","
                + "\"declaredPriceYuan\":" + price + ",\"evidenceNote\":\"synthetic evidence\"}";
    }

    private static ListingSigningIdentityReceipt identityReceipt(long buyer, long seller) {
        return new ListingSigningIdentityReceipt(1, "synthetic-rpc", "f".repeat(64), Instant.now().getEpochSecond() + 20,
                new ListingSigningIdentityReceipt.Party(buyer, "11111111-1111-4111-8111-111111111111", 1),
                new ListingSigningIdentityReceipt.Party(seller, "22222222-2222-4222-8222-222222222222", 2));
    }

    private long count(String table) { return value("SELECT COUNT(*) FROM listing_signing_" + table); }
}
