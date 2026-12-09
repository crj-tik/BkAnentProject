package com.bkanent.listing.rag;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.authz.AuthzRestExceptionHandler;
import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.ListingSigningIdentityReceipt;
import com.bkanent.common.rpc.ListingSigningIdentityRpcService;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.listing.config.ListingAuthorizationProperties;
import com.bkanent.listing.controller.ListingSigningPrecheckController;
import com.bkanent.listing.customer.ListingSigningIdentityClient;
import com.bkanent.listing.service.ListingSigningPrecheckService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ListingSigningPrecheckTest extends ListingRegistrationHttpFixture {
    private static final String ROUTE = "/listings/11/signing/precheck";
    private static final String KEY = "fictional-listing-current";
    private static final String SECRET = "list-signing-test-fixture-only-not-a-live-key";
    private static final List<String> GRANTS = List.of(ListingSigningIdentityRequest.OPERATION,
            ListingSigningIdentityRequest.CUSTOMER_OPERATION, "customer.read");
    private static final String BODY = "{\"buyerProfileId\":9,\"expectedVersion\":5,\"requestId\":\"check-1\"}";
    private final ListingSigningIdentityRpcService rpc = mock(ListingSigningIdentityRpcService.class);
    private MockMvc precheck;

    @BeforeEach
    void setupPrecheck() {
        insert(11);
        var client = new ListingSigningIdentityClient(KEY, SECRET);
        ReflectionTestUtils.setField(client, "customers", rpc);
        var properties = new ListingAuthorizationProperties();
        properties.setEnabled(true);
        properties.setAuthorityPublicKeys(Map.of(KEY_ID, ServiceIdentityCrypto.encodePublicKey(authority.getPublic())));
        precheck = MockMvcBuilders.standaloneSetup(new ListingSigningPrecheckController(new ListingSigningPrecheckService(domain, client)))
                .setControllerAdvice(new AuthzRestExceptionHandler())
                .addFilters(new ListingAuthorizationIngressFilter(properties)).build();
    }

    @Test
    void ordinarySignedHttpUsesStoredSellerAndReturnsNoPartyProof() throws Exception {
        when(rpc.precheck(any(), any(), any())).thenAnswer(call -> {
            ListingSigningIdentityRequest request = call.getArgument(0);
            RagAuthEnvelope envelope = call.getArgument(1);
            AuthzResponse auth = call.getArgument(2);
            assertEquals("check-1", request.commandId());
            assertEquals(11, request.listingId());
            assertEquals(5, request.listingVersion());
            assertEquals(9, request.buyerProfileId());
            assertEquals(901, request.sellerProfileId());
            assertEquals(AuthzCanonicalHash.signedResponseHash(auth), request.authorizationEvidenceHash());
            assertNull(auth.context().runId());
            RagRequestSigner.verify(envelope, RagCanonicalHash.requestHash(request), "customer-service", RagOperation.READ,
                    request.requestId(), null, new RagSigningKey(KEY, "listing-master-service", null, Set.of(RagOperation.READ),
                            SECRET.getBytes(StandardCharsets.UTF_8)), Instant.now());
            return receipt(request, envelope, false);
        });
        var response = precheck.perform(request(BODY, GRANTS, false, "123")).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.status").value("IDENTITIES_PRECHECKED"))
                .andExpect(jsonPath("$.data.listingVersion").value(5)).andReturn().getResponse().getContentAsString();
        assertFalse(response.contains("attestation"));
        assertFalse(response.contains("seller"));
        assertFalse(response.contains("private-cert"));
        assertEquals(901, value("SELECT owner_customer_id FROM listing_info WHERE id=11"));
        assertEquals(5, value("SELECT version FROM listing_info WHERE id=11"));
        assertEquals(0, value("SELECT COUNT(*) FROM listing_status_record"));
    }

    @Test
    void wrongVersionWrongOwnerOrOnlyOneOperationStopsBeforeRpc() throws Exception {
        precheck.perform(request(BODY.replace(":5", ":4"), GRANTS, false, "123")).andExpect(status().isConflict());
        precheck.perform(request(BODY, GRANTS, true, "345")).andExpect(status().isForbidden());
        precheck.perform(request(BODY, List.of(ListingSigningIdentityRequest.OPERATION), false, "123"))
                .andExpect(status().isForbidden());
        precheck.perform(request(BODY, List.of(ListingSigningIdentityRequest.CUSTOMER_OPERATION), false, "123"))
                .andExpect(status().isForbidden());
        verifyNoInteractions(rpc);
    }

    @Test
    void rebindDuringRpcAndMismatchedReceiptCannotLookLikeSuccess() throws Exception {
        when(rpc.precheck(any(), any(), any())).thenAnswer(call -> receipt(call.getArgument(0), call.getArgument(1), true));
        precheck.perform(request(BODY, GRANTS, false, "123")).andExpect(status().isServiceUnavailable());
        doAnswer(call -> {
            jdbc.update("UPDATE listing_info SET owner_customer_id=902,version=6 WHERE id=11");
            return receipt(call.getArgument(0), call.getArgument(1), false);
        }).when(rpc).precheck(any(), any(), any());
        precheck.perform(request(BODY, GRANTS, false, "123")).andExpect(status().isConflict());
        assertEquals(902, value("SELECT owner_customer_id FROM listing_info WHERE id=11"));
        assertEquals(0, value("SELECT COUNT(*) FROM listing_status_record"));
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request(
            String body, List<String> permissions, boolean admin, String actor) {
        return signedAs(body.getBytes(StandardCharsets.UTF_8), permissions, Map.of("BROKER", 41L),
                ROUTE, admin, actor, org.springframework.http.HttpMethod.POST);
    }

    private static ListingSigningIdentityReceipt receipt(ListingSigningIdentityRequest req, RagAuthEnvelope envelope, boolean wrong) {
        return new ListingSigningIdentityReceipt(1, req.requestId(), wrong ? "0".repeat(64) : envelope.requestHash(),
                envelope.expiresAtEpochSecond(),
                new ListingSigningIdentityReceipt.Party(req.buyerProfileId(), "11111111-1111-4111-8111-111111111111", 1),
                new ListingSigningIdentityReceipt.Party(req.sellerProfileId(), "22222222-2222-4222-8222-222222222222", 2));
    }
}
