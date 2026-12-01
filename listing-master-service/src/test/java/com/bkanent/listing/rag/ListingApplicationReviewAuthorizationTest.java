package com.bkanent.listing.rag;

import com.bkanent.common.authz.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.listing.config.ListingApplicationReviewScopeProperties;
import com.bkanent.listing.config.ListingApplicationReviewScopeProperties.ScopeGrant;
import com.bkanent.listing.config.ListingAuthorizationProperties;
import com.bkanent.listing.service.ListingApplicationReviewAuthorization;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 真实 Authz ingress 验签后再执行范围检查；不 mock “已授权”。 */
class ListingApplicationReviewAuthorizationTest {
    private static final String REVIEW = ListingApplicationReviewAuthorization.OPERATION;
    private static final String PATH = "/listings/11/review-scope-test";
    private static final String TOKEN = "review-scope-test-access";
    private static final String KEY_ID = "review-scope-test-key";
    private static final String BODY = "{\"decision\":\"APPROVE\"}";
    private final ListingApplicationReviewScopeProperties scopes = new ListingApplicationReviewScopeProperties();
    private MockMvc mvc;
    private GuardEndpoint endpoint;
    private KeyPair authority;

    @BeforeEach void setUp() throws Exception {
        authority = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var ingress = new ListingAuthorizationProperties();
        ingress.setEnabled(true);
        ingress.setAuthorityPublicKeys(Map.of(KEY_ID, ServiceIdentityCrypto.encodePublicKey(authority.getPublic())));
        endpoint = new GuardEndpoint(new ListingApplicationReviewAuthorization(scopes));
        mvc = MockMvcBuilders.standaloneSetup(endpoint)
                .setControllerAdvice(new AuthzRestExceptionHandler())
                .addFilters(new ListingAuthorizationIngressFilter(ingress)).build();
    }

    @Test void validSignedNonOwnerAdministratorNeedsExactCurrentOwnerScope() throws Exception {
        configureOwner(); // actor=123, listing owner=456: this is deliberately a non-owner review.
        mvc.perform(signed(true, List.of(REVIEW), List.of(REVIEW), Map.of())).andExpect(status().isOk());
        assertFalse(AuthzRequestScope.present(), "verified request scope must be cleared after dispatch");
    }

    @Test void missingAuthenticationAndClientAdminClaimsAreRejected() throws Exception {
        configureOwner();
        mvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON).content(BODY)
                .header("X-Role", "ADMIN").header("X-User-Id", "123")).andExpect(status().isUnauthorized());
    }

    @Test void missingServerScopeDeniesEvenSignedAdministratorWithAllOperations() throws Exception {
        mvc.perform(signed(true, List.of(REVIEW, "listing.status.update.all", "listing.read.all"),
                List.of(REVIEW, "listing.status.update.all", "listing.read.all"), Map.of("STORE", 41L)))
                .andExpect(status().isForbidden());
    }

    @Test void clientCannotTurnOrdinaryReviewerIntoAdministrator() throws Exception {
        configureOwner();
        mvc.perform(signed(false, List.of(REVIEW), List.of(REVIEW), Map.of())
                .header("X-Role", "PLATFORM_ADMIN")).andExpect(status().isForbidden());
    }

    @Test void allGrantCannotSubstituteForExactReviewOperation() throws Exception {
        configureOwner();
        mvc.perform(signed(true, List.of("listing.status.update.all"),
                List.of("listing.status.update.all"), Map.of())).andExpect(status().isForbidden());
    }

    @Test void snapshotPermissionCannotSubstituteForNarrowRequestOperation() throws Exception {
        configureOwner();
        mvc.perform(signed(true, List.of(REVIEW, "listing.read"), List.of("listing.read"), Map.of()))
                .andExpect(status().isForbidden());
    }

    @Test void grantToDifferentReviewerDoesNotApply() throws Exception {
        scopes.setGrants(List.of(new ScopeGrant(124, 11, 456L, null)));
        mvc.perform(signed(true, List.of(REVIEW), List.of(REVIEW), Map.of())).andExpect(status().isForbidden());
    }

    @Test void grantToAnotherListingDoesNotApply() throws Exception {
        scopes.setGrants(List.of(new ScopeGrant(123, 12, 456L, null)));
        mvc.perform(signed(true, List.of(REVIEW), List.of(REVIEW), Map.of())).andExpect(status().isForbidden());
    }

    @Test void transferredListingAndRemovedConfigAreDeniedOnNextCheck() throws Exception {
        configureOwner();
        mvc.perform(signed(true, List.of(REVIEW), List.of(REVIEW), Map.of())).andExpect(status().isOk());
        endpoint.ownerUserId = 457L;
        mvc.perform(signed(true, List.of(REVIEW), List.of(REVIEW), Map.of())).andExpect(status().isForbidden());
        endpoint.ownerUserId = 456L;
        scopes.setGrants(List.of());
        mvc.perform(signed(true, List.of(REVIEW), List.of(REVIEW), Map.of())).andExpect(status().isForbidden());
    }

    @Test void explicitOwnerTakesPrecedenceOverMatchingLegacyBrokerAndStoreNumbers() throws Exception {
        scopes.setGrants(List.of(new ScopeGrant(123, 11, null, 41L)));
        mvc.perform(signed(true, List.of(REVIEW), List.of(REVIEW), Map.of("STORE", 41L, "BROKER", 41L)))
                .andExpect(status().isForbidden());
        endpoint.ownerUserId = null;
        mvc.perform(signed(true, List.of(REVIEW), List.of(REVIEW), Map.of())).andExpect(status().isOk());
        endpoint.brokerId = 42L;
        mvc.perform(signed(true, List.of(REVIEW), List.of(REVIEW), Map.of())).andExpect(status().isForbidden());
    }

    @Test void alteredSignedBodyOrUnknownSigningKeyIsRejected() throws Exception {
        configureOwner();
        mvc.perform(signed(true, List.of(REVIEW), List.of(REVIEW), Map.of()).content("{\"decision\":\"RETURN\"}"))
                .andExpect(status().isConflict());
        authority = KeyPairGenerator.getInstance("Ed25519").generateKeyPair(); // filter retains only original public key.
        mvc.perform(signed(true, List.of(REVIEW), List.of(REVIEW), Map.of())).andExpect(status().isUnauthorized());
    }

    @Test void configurationBindingHasNoImplicitScopeAndBindsExplicitIds() {
        var runner = new ApplicationContextRunner().withUserConfiguration(ScopeConfiguration.class);
        runner.run(context -> assertTrue(context.getBean(ListingApplicationReviewScopeProperties.class).getGrants().isEmpty()));
        runner.withPropertyValues("listing.application-review.grants[0].reviewer-user-id=123",
                "listing.application-review.grants[0].listing-id=11",
                "listing.application-review.grants[0].expected-owner-user-id=456")
                .run(context -> assertEquals(new ScopeGrant(123, 11, 456L, null),
                        context.getBean(ListingApplicationReviewScopeProperties.class).getGrants().get(0)));
    }

    @Test void malformedOrAmbiguousScopeIsRejectedAndDirectReplacementFailsClosed() {
        configureOwner();
        assertThrows(IllegalArgumentException.class, () -> scopes.setGrants(List.of(new ScopeGrant(123, 11, 456L, 41L))));
        assertTrue(scopes.getGrants().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> scopes.setGrants(List.of(new ScopeGrant(123, 11, null, null))));
        assertThrows(IllegalArgumentException.class, () -> scopes.setGrants(List.of(new ScopeGrant(0, 11, 456L, null))));
        assertThrows(IllegalArgumentException.class, () -> scopes.setGrants(List.of(new ScopeGrant(123, 11, 0L, null))));
        assertThrows(IllegalArgumentException.class, () -> scopes.setGrants(List.of(
                new ScopeGrant(123, 11, 456L, null), new ScopeGrant(123, 11, 457L, null))));
    }

    private void configureOwner() { scopes.setGrants(List.of(new ScopeGrant(123, 11, 456L, null))); }

    private MockHttpServletRequestBuilder signed(boolean admin, List<String> permissions,
                                                 List<String> operations, Map<String, Long> identities) {
        long now = Instant.now().getEpochSecond();
        byte[] bytes = BODY.getBytes(StandardCharsets.UTF_8);
        String hash = AuthzCanonicalHash.bodyHash(bytes);
        String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        var binding = new RequestBinding("gateway", "listing-master-service", "POST", PATH, PATH,
                List.of(), "review-http-request", null, null, hash, hash, nonce, now, now + 60);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot("123", 1, 1, admin, permissions, null,
                identities, AuthzContract.ALGORITHM, KEY_ID, null), authority.getPrivate());
        String permissionsHash = AuthzCanonicalHash.snapshotHash(snapshot);
        String requestHash = AuthzCanonicalHash.resolveRequestHash(TOKEN, binding);
        var context = AuthzSignature.sign(new AuthorizationContext("123", 1, 0, permissionsHash, operations,
                "listing-master-service", binding.requestId(), null, null, hash, requestHash, nonce,
                now, now + 60, now + 300, identities, AuthzContract.ALGORITHM, KEY_ID, null), authority.getPrivate());
        var freshness = AuthzSignature.sign(new AuthzFreshness("123", 1, 0, AuthorizationStatus.ACTIVE,
                permissionsHash, now, now + 30, nonce, AuthzContract.ALGORITHM, KEY_ID, null), authority.getPrivate());
        return post(PATH).contentType(MediaType.APPLICATION_JSON).content(BODY).header("Authorization", "Bearer " + TOKEN)
                .header(AuthzTransportHeaders.RESPONSE_HEADER, AuthzWireCodec.encodeResponse(new AuthzResponse(snapshot, context, freshness)))
                .header(AuthzTransportHeaders.REQUEST_BINDING_HEADER, AuthzWireCodec.encodeBinding(binding));
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(ListingApplicationReviewScopeProperties.class)
    static class ScopeConfiguration { }

    @RestController
    static class GuardEndpoint {
        private final ListingApplicationReviewAuthorization authorization;
        Long ownerUserId = 456L;
        Long brokerId = 41L;
        GuardEndpoint(ListingApplicationReviewAuthorization authorization) { this.authorization = authorization; }
        @PostMapping("/listings/{listingId}/review-scope-test")
        public Map<String, Boolean> check(@PathVariable(name = "listingId") long listingId) {
            authorization.require(listingId, ownerUserId, brokerId);
            return Map.of("allowed", true);
        }
    }
}
