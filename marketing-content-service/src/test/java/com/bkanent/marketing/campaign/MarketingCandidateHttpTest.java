package com.bkanent.marketing.campaign;

import com.bkanent.common.authz.*;
import com.bkanent.common.listing.ListingMarketingCandidatePage;
import com.bkanent.common.listing.ListingRef;
import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.ListingBusinessSourceRpcService;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.common.serialize.Fastjson2ConstructorSerialization;
import com.bkanent.marketing.controller.MarketingCandidateController;
import com.bkanent.marketing.service.MarketingCandidateReadClient;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class MarketingCandidateHttpTest {
    private static final String PATH = "/marketing/draft-listing-candidates";
    private static final String SECRET = "candidate-local-test-abcdef1234567890";
    private static final String TOKEN = "local-fixture-bearer";
    private static final String WRITE = "marketing.draft.write.own";

    @Test void marketingHttpForwardsOnlyUserSignedScopeAndWireRoundTripPreservesCandidateInputs() throws Exception {
        var authority = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var provider = mock(ListingBusinessSourceRpcService.class);
        var client = new MarketingCandidateReadClient("marketing-test", SECRET);
        ReflectionTestUtils.setField(client, "listings", provider);
        var mvc = MockMvcBuilders.standaloneSetup(new MarketingCandidateController(client))
                .addFilters(new AuthzIngressFilter("/marketing", "marketing-content-service", AuthzContract.MAX_BODY_BYTES,
                        Map.of("issuer", ServiceIdentityCrypto.encodePublicKey(authority.getPublic())))).build();

        String body = "{\"includeStatuses\":[\"ON_SALE\",\"SOLD\"],\"excludeStatuses\":[\"SOLD\"],\"pageSize\":1}";
        mvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isUnauthorized());
        mvc.perform(signed(authority, body, List.of(WRITE))).andExpect(status().isForbidden());
        mvc.perform(signed(authority, body, List.of("listing.read"))).andExpect(status().isForbidden());
        verifyNoInteractions(provider);

        when(provider.marketingCandidates(any(), any())).thenAnswer(call -> {
            var request = roundTrip(call.getArgument(0), RagContextAuthorizedMarketingCandidatesRequest.class);
            RagAuthEnvelope auth = call.getArgument(1);
            assertThat(request.queryJson()).isEqualTo(body);
            assertThat(request.authorizationContext().actorId()).isEqualTo("42");
            assertThat(request.authorizationContext().allowedOperations()).containsExactlyInAnyOrder(WRITE, "listing.read");
            assertThat(request.authorizationContext().businessIdentities()).containsEntry("BROKER", 41L);
            assertThat(auth.actorMode()).isEqualTo(RagActorMode.USER);
            assertThat(auth.actorId()).isEqualTo("42");
            RagRequestSigner.verify(auth, RagCanonicalHash.requestHash(request), "listing-master-service", RagOperation.READ,
                    request.requestId(), null, new RagSigningKey("marketing-test", "marketing-content-service", null,
                            Set.of(RagOperation.READ), SECRET.getBytes(StandardCharsets.UTF_8)), Instant.now());
            return roundTrip(new ListingMarketingCandidatePage(List.of(new ListingMarketingCandidatePage.Item(
                    new ListingRef("legacy-local", "10"), "ON_SALE", "FOR_SALE", "listing-v8",
                    Instant.EPOCH.toString(), "listing-snapshot:" + "c".repeat(64))), "header.signature"),
                    ListingMarketingCandidatePage.class);
        });
        mvc.perform(signed(authority, body, List.of(WRITE, "listing.read")))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.items[0].listingRef.sourceId").value("10"))
                .andExpect(jsonPath("$.data.items[0].listingStatus").value("ON_SALE"))
                .andExpect(jsonPath("$.data.items[0].address").doesNotExist())
                .andExpect(jsonPath("$.data.nextCursor").value("header.signature"));

        for (String use : List.of("SHOWCASE", "COMPLETED_CASE")) {
            var tradeQuery = "{\"marketingUse\":\"" + use + "\"}";
            boolean completed = "COMPLETED_CASE".equals(use);
            String effectiveStatus = completed ? "SOLD" : "ON_SALE";
            String basis = (completed ? "transfer-completion:" : "signing-approval:") + "d".repeat(64);
            doAnswer(call -> {
                RagContextAuthorizedMarketingCandidatesRequest forwarded = call.getArgument(0);
                assertThat(forwarded.queryJson()).isEqualTo(tradeQuery);
                return roundTrip(new ListingMarketingCandidatePage(List.of(new ListingMarketingCandidatePage.Item(
                        new ListingRef("legacy-local", "10"), effectiveStatus, use, "listing-v8", Instant.EPOCH.toString(), basis)), null),
                        ListingMarketingCandidatePage.class);
            }).when(provider).marketingCandidates(any(), any());
            mvc.perform(signed(authority, tradeQuery, List.of(WRITE, "listing.read")))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].marketingUse").value(use))
                    .andExpect(jsonPath("$.data.items[0].basisRef").value(basis))
                    .andExpect(jsonPath("$.data.items[0].listingStatus").value(effectiveStatus))
                    .andExpect(jsonPath("$.data.items[0].evidenceNote").doesNotExist());
        }

        doThrow(new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE)).when(provider).marketingCandidates(any(), any());
        mvc.perform(signed(authority, "{\"marketingUse\":\"COMPLETED_CASE\"}", List.of(WRITE, "listing.read")))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.data").doesNotExist());
    }

    @Test
    void pointCheckForwardsExactSignedVersionAndKeepsConflictSeparateFromUnavailable() throws Exception {
        var authority = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var provider = mock(ListingBusinessSourceRpcService.class);
        var client = new MarketingCandidateReadClient("marketing-test", SECRET);
        ReflectionTestUtils.setField(client, "listings", provider);
        var mvc = MockMvcBuilders.standaloneSetup(new MarketingCandidateController(client))
                .addFilters(new AuthzIngressFilter("/marketing", "marketing-content-service", AuthzContract.MAX_BODY_BYTES,
                        Map.of("issuer", ServiceIdentityCrypto.encodePublicKey(authority.getPublic())))).build();
        String path = PATH + "/check";
        String basis = "transfer-completion:" + "d".repeat(64);
        String body = "{\"listingRef\":{\"sourceSystem\":\"legacy-local\",\"sourceId\":\"10\"},"
                + "\"marketingUse\":\"COMPLETED_CASE\",\"expectedListingVersion\":\"listing-v8\",\"expectedBasisRef\":\"" + basis + "\"}";
        mvc.perform(signedTo(authority, path, body, List.of("listing.read"))).andExpect(status().isForbidden());
        verifyNoInteractions(provider);
        when(provider.checkMarketingCandidate(any(), any())).thenAnswer(call -> {
            var type = com.bkanent.common.rag.RagContextAuthorizedMarketingCandidateCheckRequest.class;
            var request = roundTrip(call.getArgument(0), type);
            RagAuthEnvelope envelope = call.getArgument(1);
            RagRequestSigner.verify(envelope, RagCanonicalHash.requestHash(request), "listing-master-service", RagOperation.READ,
                    request.requestId(), null, new RagSigningKey("marketing-test", "marketing-content-service", null,
                            Set.of(RagOperation.READ), SECRET.getBytes(StandardCharsets.UTF_8)), Instant.now());
            assertThat(request.input().expectedBasisRef()).isEqualTo(basis);
            assertThat(request.input().expectedListingVersion()).isEqualTo("listing-v8");
            return roundTrip(new ListingMarketingCandidatePage.Item(request.input().listingRef(), "SOLD", "COMPLETED_CASE",
                    "listing-v8", Instant.EPOCH.toString(), basis), ListingMarketingCandidatePage.Item.class);
        });
        mvc.perform(signedTo(authority, path, body, List.of(WRITE, "listing.read"))).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store")).andExpect(jsonPath("$.data.basisRef").value(basis));
        doThrow(new RagException(RagErrorCode.SOURCE_VERSION_CONFLICT)).when(provider).checkMarketingCandidate(any(), any());
        mvc.perform(signedTo(authority, path, body, List.of(WRITE, "listing.read"))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.data").doesNotExist());
        doReturn(new ListingMarketingCandidatePage.Item(new ListingRef("legacy-local", "11"), "SOLD", "COMPLETED_CASE",
                "listing-v8", Instant.EPOCH.toString(), basis)).when(provider).checkMarketingCandidate(any(), any());
        mvc.perform(signedTo(authority, path, body, List.of(WRITE, "listing.read"))).andExpect(status().isServiceUnavailable());
    }

    @Test void exactAndCaseAlternativesUseSeparateSignedRoutesAndOwnPermissions() throws Exception {
        var authority = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var provider = mock(ListingBusinessSourceRpcService.class);
        var client = new MarketingCandidateReadClient("marketing-test", SECRET);
        ReflectionTestUtils.setField(client, "listings", provider);
        var mvc = MockMvcBuilders.standaloneSetup(new MarketingCandidateController(client))
                .addFilters(new AuthzIngressFilter("/marketing", "marketing-content-service", AuthzContract.MAX_BODY_BYTES,
                        Map.of("issuer", ServiceIdentityCrypto.encodePublicKey(authority.getPublic())))).build();
        String ref = "{\"sourceSystem\":\"legacy-local\",\"sourceId\":\"10\"}";
        String exact = "{\"listingRef\":" + ref + ",\"marketingUse\":\"FOR_SALE\"}";
        String basis = "transfer-completion:" + "d".repeat(64);
        String alternatives = "{\"listingRef\":" + ref + ",\"marketingUse\":\"COMPLETED_CASE\",\"expectedListingVersion\":\"listing-v8\",\"expectedBasisRef\":\"" + basis + "\"}";
        var own = List.of(WRITE, "listing.read");
        var wide = List.of(WRITE, "listing.read.all");
        mvc.perform(signedTo(authority, PATH+"/exact",exact,wide)).andExpect(status().isForbidden());
        mvc.perform(signedTo(authority, PATH+"/case-alternatives",alternatives,wide)).andExpect(status().isForbidden());
        mvc.perform(signed(authority,"{\"ownListingRef\":"+ref+"}",own)).andExpect(status().isBadRequest());
        verifyNoInteractions(provider);
        when(provider.marketingCandidates(any(), any())).thenAnswer(call -> {
            RagContextAuthorizedMarketingCandidatesRequest request = call.getArgument(0);
            assertThat(request.queryJson()).isEqualTo("{\"marketingUse\":\"FOR_SALE\",\"ownListingRef\":" + ref + "}");
            RagRequestSigner.verify(call.getArgument(1), RagCanonicalHash.requestHash(request), "listing-master-service", RagOperation.READ,
                    request.requestId(), null, new RagSigningKey("marketing-test","marketing-content-service",null,
                            Set.of(RagOperation.READ),SECRET.getBytes(StandardCharsets.UTF_8)),Instant.now());
            return new ListingMarketingCandidatePage(List.of(new ListingMarketingCandidatePage.Item(
                    new ListingRef("legacy-local","10"),"ON_SALE","FOR_SALE","listing-v8",
                    Instant.EPOCH.toString(),"listing-snapshot:"+"a".repeat(64))),null);
        });
        mvc.perform(signedTo(authority,PATH+"/exact",exact,own)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].listingRef.sourceId").value("10"))
                .andExpect(header().string("Cache-Control","no-store"));
        when(provider.marketingCaseAlternatives(any(),any())).thenAnswer(call -> {
            var request = roundTrip(call.getArgument(0),RagContextAuthorizedMarketingCaseAlternativesRequest.class);
            assertThat(request.input().expectedBasisRef()).isEqualTo(basis);
            RagRequestSigner.verify(call.getArgument(1),RagCanonicalHash.requestHash(request),"listing-master-service",RagOperation.READ,
                    request.requestId(),null,new RagSigningKey("marketing-test","marketing-content-service",null,
                            Set.of(RagOperation.READ),SECRET.getBytes(StandardCharsets.UTF_8)),Instant.now());
            return roundTrip(new com.bkanent.common.listing.ListingMarketingCaseAlternatives(List.of(
                    new com.bkanent.common.listing.ListingSourceVersionRef(new ListingRef("legacy-local","16"),"listing-v5"))),
                    com.bkanent.common.listing.ListingMarketingCaseAlternatives.class);
        });
        mvc.perform(signedTo(authority, PATH+"/case-alternatives",alternatives,own)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].listingRef.sourceId").value("16"))
                .andExpect(jsonPath("$.data.items[0].expectedRevision").value("listing-v5"))
                .andExpect(jsonPath("$.data.items[0].evidenceNote").doesNotExist());
        doThrow(new RagException(RagErrorCode.SOURCE_VERSION_CONFLICT)).when(provider).marketingCaseAlternatives(any(),any());
        mvc.perform(signedTo(authority,PATH+"/case-alternatives",alternatives,own)).andExpect(status().isConflict());
    }

    private static <T> T roundTrip(Object original, Class<T> type) throws Exception {
        var serializer = new Fastjson2ConstructorSerialization();
        var bytes = new ByteArrayOutputStream();
        var output = serializer.serialize(null, bytes);
        output.writeObject(original);
        output.flushBuffer();
        return serializer.deserialize(null, new ByteArrayInputStream(bytes.toByteArray())).readObject(type);
    }

    private static MockHttpServletRequestBuilder signed(KeyPair key, String body, List<String> ops) {
        return signedTo(key, PATH, body, ops);
    }

    private static MockHttpServletRequestBuilder signedTo(KeyPair key, String path, String body, List<String> ops) {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        long now = Instant.now().getEpochSecond();
        byte[] random = new byte[32];
        new java.security.SecureRandom().nextBytes(random);
        String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        String digest = AuthzCanonicalHash.bodyHash(bytes);
        var binding = new RequestBinding("gateway", "marketing-content-service", "POST", path, path, List.of(),
                UUID.randomUUID().toString(), null, null, digest, digest, nonce, now, now + 60);
        var ids = Map.of("BROKER", 41L);
        var snap = AuthzSignature.sign(new AuthorizationSnapshot("42", 1, 1, false, ops, null, ids,
                AuthzContract.ALGORITHM, "issuer", null), key.getPrivate());
        String hash = AuthzCanonicalHash.snapshotHash(snap);
        var context = AuthzSignature.sign(new AuthorizationContext("42", 1, 0, hash, ops, "marketing-content-service",
                binding.requestId(), null, null, digest, AuthzCanonicalHash.resolveRequestHash(TOKEN, binding), nonce,
                now, now + 60, now + 300, ids, AuthzContract.ALGORITHM, "issuer", null), key.getPrivate());
        var freshness = AuthzSignature.sign(new AuthzFreshness("42", 1, 0, AuthorizationStatus.ACTIVE, hash,
                now, now + 30, nonce, AuthzContract.ALGORITHM, "issuer", null), key.getPrivate());
        return post(path).contentType(MediaType.APPLICATION_JSON).content(bytes).header("Authorization", "Bearer " + TOKEN)
                .header(AuthzTransportHeaders.REQUEST_BINDING_HEADER, AuthzWireCodec.encodeBinding(binding))
                .header(AuthzTransportHeaders.RESPONSE_HEADER, AuthzWireCodec.encodeResponse(new AuthzResponse(snap, context, freshness)));
    }
}
