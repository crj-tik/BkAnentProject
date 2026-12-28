package com.bkanent.customer.rpc;

import com.bkanent.common.authz.*;
import com.bkanent.common.rag.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.customer.config.CustomerAuthorizationProperties;
import com.bkanent.customer.config.CustomerProfileVerifyProperties;
import com.bkanent.customer.service.CustomerIdentityAttestationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ListingSigningIdentityRpcTest {
    private static final String LISTING = "listing-master-service";
    private static final String KEY = "listing-fixture";
    private static final String AUTH = "authority-fixture";
    private static final byte[] SECRET = "fixture-listing-signing-proof-not-a-live-key".getBytes(StandardCharsets.UTF_8);
    private static final String DIGEST = "a".repeat(64);
    private final CustomerIdentityAttestationService identities = mock(CustomerIdentityAttestationService.class);
    private ListingSigningIdentityRpcServiceImpl rpc;
    private KeyPair keys;

    @BeforeEach
    void setup() throws Exception {
        keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var caller = new CustomerProfileVerifyProperties.TrustedCaller();
        caller.setCallerService(LISTING);
        caller.setSecret(new String(SECRET, StandardCharsets.UTF_8));
        var trusted = new CustomerProfileVerifyProperties();
        trusted.setTrustedCallers(Map.of(KEY, caller));
        var authorization = new CustomerAuthorizationProperties();
        authorization.setAuthorityPublicKeys(Map.of(AUTH, ServiceIdentityCrypto.encodePublicKey(keys.getPublic())));
        rpc = new ListingSigningIdentityRpcServiceImpl(new CustomerRpcIdentity(trusted, authorization), identities);
    }

    @Test
    void formalProjectRequiresCurrentExactSourceInquiryAfterOriginalIdentityCheck() {
        var auth=evidence(List.of(ListingSigningIdentityRequest.OPERATION,ListingSigningIdentityRequest.CUSTOMER_OPERATION, "customer.read"),LISTING);
        var old=query(auth,10,4);
        var project=com.bkanent.common.rpc.ListingProjectEvidence.fromCanonicalAddress("440106","合成项目","合成项目路1");
        var req=new ListingSigningIdentityRequest(old.contractVersion(),old.requestId(),old.commandId(),old.listingId(),
                old.listingVersion(),old.buyerProfileId(),old.sellerProfileId(),old.authorizationEvidenceHash(),project);
        var store=mock(com.bkanent.customer.service.BuyerProjectAttributionStore.class);
        rpc.bindProjectInquiries(store);
        when(identities.requirePairForVerifiedListing(9,10,21,41L,100L)).thenReturn(
                new CustomerIdentityAttestationService.SigningPair(new CustomerIdentityAttestationService.SigningParty(9,"buyer-test",1),
                    new CustomerIdentityAttestationService.SigningParty(10,"seller-test",2)));
        // Mockito 对 Long 的默认占位是 0；显式核对真实缺行 null 和无效占位均拒绝。
        when(store.qualifyingInquiry(9,21,41L,100L,project,1,"buyer-test")).thenReturn(null,0L);
        var failure=assertThrows(RagException.class,()->rpc.precheck(req,envelope(req,SECRET),auth));
        assertEquals(RagErrorCode.SOURCE_VERSION_CONFLICT,failure.code());
        assertEquals("buyerInquiry",failure.field());
        var invalid=assertThrows(RagException.class,()->rpc.precheck(req,envelope(req,SECRET),auth));
        assertEquals(RagErrorCode.SOURCE_VERSION_CONFLICT,invalid.code());
        assertEquals("buyerInquiry",invalid.field());
        verify(store,times(2)).qualifyingInquiry(9,21,41L,100L,project,1,"buyer-test");
        when(store.qualifyingInquiry(9,21,41L,100L,project,1,"buyer-test")).thenReturn(901L);
        var fresh=query(auth,10,4);
        var bound=new ListingSigningIdentityRequest(fresh.contractVersion(),fresh.requestId(),fresh.commandId(),fresh.listingId(),
                fresh.listingVersion(),fresh.buyerProfileId(),fresh.sellerProfileId(),fresh.authorizationEvidenceHash(),project);
        assertNotEquals(RagCanonicalHash.requestHash(fresh),RagCanonicalHash.requestHash(bound));
        assertEquals(RagCanonicalHash.requestHash(bound),rpc.precheck(bound,envelope(bound,SECRET),auth).requestHash());
    }

    @Test
    void signedListingCommandReturnsOnlyTheBoundCurrentPair() {
        var proof = evidence(List.of(ListingSigningIdentityRequest.OPERATION, ListingSigningIdentityRequest.CUSTOMER_OPERATION, "customer.read"), LISTING);
        var request = query(proof, 10, 4);
        var envelope = envelope(request, SECRET);
        when(identities.requirePairForVerifiedListing(9, 10, 21, 41L,100L)).thenReturn(
                new CustomerIdentityAttestationService.SigningPair(
                        new CustomerIdentityAttestationService.SigningParty(9, "buyer-test", 1),
                        new CustomerIdentityAttestationService.SigningParty(10, "seller-test", 2)));
        var receipt = rpc.precheck(request, envelope, proof);
        assertEquals(RagCanonicalHash.requestHash(request), receipt.requestHash());
        assertEquals(envelope.expiresAtEpochSecond(), receipt.expiresAtEpochSecond());
        assertEquals(9, receipt.buyer().profileId());
        assertEquals(2, receipt.seller().identityRevision());
        verify(identities).requirePairForVerifiedListing(9, 10, 21, 41L,100L);
    }

    @Test
    void proofCannotBeReusedForAnotherPartyVersionOrPermissions() {
        var signed = evidence(List.of(ListingSigningIdentityRequest.OPERATION, ListingSigningIdentityRequest.CUSTOMER_OPERATION, "customer.read"), LISTING);
        var request = query(signed, 10, 4);
        var good = envelope(request, SECRET);
        assertThrows(RagException.class, () -> rpc.precheck(query(signed, 11, 4), good, signed));
        assertThrows(RagException.class, () -> rpc.precheck(query(signed, 10, 5), good, signed));
        assertThrows(RagException.class, () -> rpc.precheck(request, envelope(request, new byte[32]), signed));
        for (var grants : List.of(List.of(ListingSigningIdentityRequest.OPERATION, "customer.read.all"),
                List.of(ListingSigningIdentityRequest.CUSTOMER_OPERATION,"customer.read"),
                List.of(ListingSigningIdentityRequest.OPERATION,ListingSigningIdentityRequest.CUSTOMER_OPERATION))) {
            var missing = evidence(grants, LISTING);
            var denied = query(missing, 10, 4);
            assertEquals(RagErrorCode.FORBIDDEN,
                    assertThrows(RagException.class, () -> rpc.precheck(denied, envelope(denied, SECRET), missing)).code());
        }
        var wrongAudience = evidence(List.of(ListingSigningIdentityRequest.OPERATION, ListingSigningIdentityRequest.CUSTOMER_OPERATION, "customer.read"),
                "agent-service");
        var wrong = query(wrongAudience, 10, 4);
        assertThrows(RagException.class, () -> rpc.precheck(wrong, envelope(wrong, SECRET), wrongAudience));
        verifyNoInteractions(identities);
    }

    @Test
    void unverifiablePairAndDependencyErrorNeverProduceAReceipt() {
        var signed = evidence(List.of(ListingSigningIdentityRequest.OPERATION, ListingSigningIdentityRequest.CUSTOMER_OPERATION, "customer.read"), LISTING);
        var request = query(signed, 10, 4);
        var envelope = envelope(request, SECRET);
        when(identities.requirePairForVerifiedListing(9, 10, 21, 41L,100L))
                .thenThrow(new AuthzException(AuthzErrorCode.PERMISSION_DENIED))
                .thenThrow(new IllegalStateException("synthetic private diagnostics"));
        assertEquals(RagErrorCode.FORBIDDEN, assertThrows(RagException.class,
                () -> rpc.precheck(request, envelope, signed)).code());
        var blocked = assertThrows(RagException.class, () -> rpc.precheck(request, envelope, signed));
        assertEquals(RagErrorCode.DEPENDENCY_UNAVAILABLE, blocked.code());
        assertFalse(blocked.getMessage().contains("private diagnostics"));
    }

    @Test
    void collaborationBuyerResponseCanOnlyProveTheSignedActorAndExactRequest() {
        var grants = List.of(ListingSigningBuyerRequest.OPERATION, ListingSigningBuyerRequest.CUSTOMER_OPERATION, "customer.read");
        var auth = evidence(grants, LISTING);
        var request = buyer(auth, 9, 1, "11111111-1111-4111-8111-111111111111");
        var envelope = envelope(request.requestId(), request, SECRET);
        when(identities.requireOwnBuyerForVerifiedCollaboration(9, 21, 41L,100L))
                .thenReturn(new CustomerIdentityAttestationService.SigningParty(9, "fixture-buyer-only", 3));
        var receipt = rpc.checkOwnBuyer(request, envelope, auth);
        assertEquals(9, receipt.buyer().profileId());
        assertEquals(3, receipt.buyer().identityRevision());
        assertEquals(RagCanonicalHash.requestHash(request), receipt.requestHash());
        assertEquals(envelope.expiresAtEpochSecond(), receipt.expiresAtEpochSecond());
        for (var altered : List.of(buyer(auth, 10, 1, request.collaborationId()),
                buyer(auth, 9, 2, request.collaborationId()),
                buyer(auth, 9, 1, "22222222-2222-4222-8222-222222222222"))) {
            assertThrows(RagException.class, () -> rpc.checkOwnBuyer(altered, envelope, auth));
        }
        verify(identities).requireOwnBuyerForVerifiedCollaboration(9, 21, 41L,100L);
        verifyNoMoreInteractions(identities);
    }

    @Test
    void legacyPairOrWideReadPermissionCannotSubstituteNewBuyerPermission() {
        var auth = evidence(List.of(ListingSigningIdentityRequest.OPERATION, ListingSigningBuyerRequest.CUSTOMER_OPERATION,
                "customer.read.all"), LISTING);
        var request = buyer(auth, 9, 1, "11111111-1111-4111-8111-111111111111");
        assertEquals(RagErrorCode.FORBIDDEN, assertThrows(RagException.class,
                () -> rpc.checkOwnBuyer(request, envelope(request.requestId(), request, SECRET), auth)).code());
        verifyNoInteractions(identities);
    }

    private static ListingSigningBuyerRequest buyer(AuthzResponse auth, long profile, long version, String collaboration) {
        return new ListingSigningBuyerRequest(1, "rpc-buyer-test", "command-1", 77, 4, collaboration, version, profile,
                AuthzCanonicalHash.signedResponseHash(auth));
    }

    @Test
    void onlyListingSellerPermissionProvesTheExactBoundOwner() {
        var auth = evidence(List.of(ListingSigningSellerRequest.OPERATION, ListingSigningSellerRequest.CUSTOMER_OPERATION, "customer.read"), LISTING);
        var request = new ListingSigningSellerRequest(1, "rpc-seller-test", "command-seller", 77, 4,
                "11111111-1111-4111-8111-111111111111", 1, 10, AuthzCanonicalHash.signedResponseHash(auth));
        var proof = envelope(request.requestId(), request, SECRET);
        when(identities.requireOwnSellerForVerifiedCollaboration(10, 21, 41L,100L))
                .thenReturn(new CustomerIdentityAttestationService.SigningParty(10, "owner-only", 8));
        var checked = rpc.checkOwnSeller(request, proof, auth);
        assertEquals(10, checked.seller().profileId());
        assertEquals(8, checked.seller().identityRevision());
        assertEquals(RagCanonicalHash.requestHash(request), checked.requestHash());
        var changed = new ListingSigningSellerRequest(1, request.requestId(), request.commandId(), 77, 4,
                request.collaborationId(), 1, 11, AuthzCanonicalHash.signedResponseHash(auth));
        assertThrows(RagException.class, () -> rpc.checkOwnSeller(changed, proof, auth));
        var buyer = evidence(List.of(ListingSigningBuyerRequest.OPERATION, ListingSigningSellerRequest.CUSTOMER_OPERATION,
                "customer.read.all"), LISTING);
        var invalid = new ListingSigningSellerRequest(1, request.requestId(), request.commandId(), 77, 4,
                request.collaborationId(), 1, 10, AuthzCanonicalHash.signedResponseHash(buyer));
        assertEquals(RagErrorCode.FORBIDDEN, assertThrows(RagException.class,
                () -> rpc.checkOwnSeller(invalid, envelope(invalid.requestId(), invalid, SECRET), buyer)).code());
        verify(identities).requireOwnSellerForVerifiedCollaboration(10, 21, 41L,100L);
        verifyNoMoreInteractions(identities);
    }

    @Test
    void registrationRequiresTheAuthGrantAndReturnsOnlyTheSignedSameRequestVerdict() {
        var auth = evidence(java.util.stream.Stream.concat(SigningRegistrationQualification.SELLER_OPERATIONS.stream(),java.util.stream.Stream.of("customer.read")).toList(), LISTING);
        var request = registration(4, 3);
        long now = Instant.now().getEpochSecond();
        String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        var authCall = new CallerProof(LISTING, SigningBrokerPair.AUTH, AuthzRpcOperation.CHECK_SIGNING_REGISTRATION_PAIR,
                auth.context().requestId(), SigningRegistrationQualification.authHash(request, auth), nonce,
                now, now + 12, AuthzContract.ALGORITHM, KEY, null);
        var grant = new SigningRegistrationQualification.Grant(authCall,
                SigningBrokerPair.sign(100, 41, 42, now + 10, AUTH, authCall, keys.getPrivate()));
        var envelope = qualificationEnvelope(request, grant, auth, now, now + 8);
        var result = rpc.checkRegistrationQualification(request, grant, envelope, auth);
        assertEquals(now + 8, result.expiresAtEpochSecond());
        RagRequestSigner.verify(result, SigningRegistrationQualification.checkedHash(envelope.requestHash()), LISTING,
                RagOperation.READ, envelope.requestId(), null,
                new RagSigningKey(KEY, "customer-service", null, Set.of(RagOperation.READ), SECRET), Instant.now());
        verify(identities).requireCurrentRegistrationQualification(request, 21, 41L, 42,100L);
        var revisionChanged = registration(4, 4);
        assertThrows(RagException.class, () -> rpc.checkRegistrationQualification(revisionChanged, grant,
                qualificationEnvelope(revisionChanged, grant, auth, now, now + 8), auth));
        assertThrows(RagException.class, () -> rpc.checkRegistrationQualification(request, grant,
                qualificationEnvelope(request, grant, auth, now, now + 11), auth));
        verifyNoMoreInteractions(identities);
    }

    @Test
    void correctionResubmitRequiresItsOwnGrantAndRejectsProofForDifferentSnapshot() {
        var auth = evidence(java.util.stream.Stream.concat(SigningRegistrationQualification.CORRECTION_SELLER_OPERATIONS.stream(),java.util.stream.Stream.of("customer.read")).toList(), LISTING);
        var request = correctionQualification("a".repeat(64));
        long now = Instant.now().getEpochSecond();
        String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        var proof = new CallerProof(LISTING, SigningBrokerPair.AUTH, AuthzRpcOperation.CHECK_SIGNING_CORRECTION_PAIR,
                auth.context().requestId(), SigningRegistrationQualification.authHash(request, auth), nonce,
                now, now+12, AuthzContract.ALGORITHM, KEY, null);
        var grant = new SigningRegistrationQualification.Grant(proof,
                SigningBrokerPair.sign(100, 41, 42, now+10, AUTH, proof, keys.getPrivate()));
        var envelope = correctionEnvelope(request, grant, auth, now);
        var result = rpc.checkCorrectionQualification(request,grant,envelope,auth);
        RagRequestSigner.verify(result, SigningRegistrationQualification.checkedHash(envelope.requestHash()), LISTING,
                RagOperation.READ, envelope.requestId(), null,
                new RagSigningKey(KEY, "customer-service", null, Set.of(RagOperation.READ), SECRET), Instant.now());
        verify(identities).requireCurrentCorrectionQualification(request,21,41L,42,100L);
        var changed = correctionQualification("b".repeat(64));
        assertThrows(RagException.class, () -> rpc.checkCorrectionQualification(changed,grant,correctionEnvelope(changed,grant,auth,now),auth));
        var initial = registration(4,3);
        assertThrows(RagException.class, () -> rpc.checkRegistrationQualification(initial,grant,qualificationEnvelope(initial,grant,auth,now,now+8),auth));
        verifyNoMoreInteractions(identities);
    }

    private static SigningRegistrationQualification.CorrectionRequest correctionQualification(String digest) {
        var r=registration(4,3);
        return new SigningRegistrationQualification.CorrectionRequest(77,4,r.collaborationId(),"44444444-4444-4444-8444-444444444444",
                2,"55555555-5555-4555-8555-555555555555","66666666-6666-4666-8666-666666666666",3,digest,r.buyerUserId(),r.seller(),r.buyer());
    }

    private static RagAuthEnvelope correctionEnvelope(SigningRegistrationQualification.CorrectionRequest request,
            SigningRegistrationQualification.Grant grant, AuthzResponse auth, long now) {
        return RagRequestSigner.sign(new RagAuthEnvelope(1, KEY, "customer-service", LISTING, RagOperation.READ, "rpc-current",
                SigningRegistrationQualification.customerHash(request, grant, auth), RagActorMode.USER, "21",
                now, now+8, null, null), SECRET);
    }

    private static RagAuthEnvelope qualificationEnvelope(SigningRegistrationQualification.Request request,
            SigningRegistrationQualification.Grant grant, AuthzResponse auth, long now, long expires) {
        return RagRequestSigner.sign(new RagAuthEnvelope(1, KEY, "customer-service", LISTING, RagOperation.READ, "rpc-current",
                SigningRegistrationQualification.customerHash(request, grant, auth), RagActorMode.USER, "21",
                now, expires, null, null), SECRET);
    }

    private static SigningRegistrationQualification.Request registration(long listingVersion, long buyerRevision) {
        return new SigningRegistrationQualification.Request(77, listingVersion, "11111111-1111-4111-8111-111111111111", 1, 22,
                new SigningRegistrationQualification.PartyFact(10, "22222222-2222-4222-8222-222222222222", 4),
                new SigningRegistrationQualification.PartyFact(9, "33333333-3333-4333-8333-333333333333", buyerRevision));
    }

    @Test
    void correctionProofIsPurposeAndSnapshotBoundAndReadsOnlyTheRequestedActorSide() {
        var auth = evidence(List.of(ListingSigningCorrectionIdentityRequest.OPERATION, ListingSigningCorrectionIdentityRequest.IDENTITY, "customer.read"), LISTING);
        var request = correction(auth, false, "b".repeat(64), 9);
        when(identities.requireOwnBuyerForVerifiedCollaboration(9,21,41L,100L))
                .thenReturn(new CustomerIdentityAttestationService.SigningParty(9,"own-buy-attestation",4));
        var envelope=envelope(request.requestId(),request,SECRET);
        var checked=rpc.checkOwnCorrectionParty(request,envelope,auth);
        assertEquals(9, checked.party().profileId());
        assertEquals(RagCanonicalHash.requestHash(request), checked.requestHash());
        assertThrows(RagException.class, () -> rpc.checkOwnCorrectionParty(correction(auth,false,"c".repeat(64),9),envelope,auth));
        assertThrows(RagException.class, () -> rpc.checkOwnCorrectionParty(correction(auth,true,"b".repeat(64),10),envelope,auth));
        var seller=correction(auth,true,"b".repeat(64),10);
        when(identities.requireOwnSellerForVerifiedCollaboration(10,21,41L,100L))
                .thenReturn(new CustomerIdentityAttestationService.SigningParty(10,"own-sell-attestation",5));
        assertEquals(10,rpc.checkOwnCorrectionParty(seller,envelope(seller.requestId(),seller,SECRET),auth).party().profileId());
        var onlyOld = evidence(List.of(ListingSigningBuyerRequest.OPERATION,ListingSigningCorrectionIdentityRequest.IDENTITY),LISTING);
        var no=correction(onlyOld,false,"b".repeat(64),9);
        assertEquals(RagErrorCode.FORBIDDEN,assertThrows(RagException.class,
                () -> rpc.checkOwnCorrectionParty(no,envelope(no.requestId(),no,SECRET),onlyOld)).code());
        verify(identities).requireOwnBuyerForVerifiedCollaboration(9,21,41L,100L);
        verify(identities).requireOwnSellerForVerifiedCollaboration(10,21,41L,100L);
        verifyNoMoreInteractions(identities);
    }

    private static ListingSigningCorrectionIdentityRequest correction(AuthzResponse actor,boolean seller,String hash,long profile) {
        return new ListingSigningCorrectionIdentityRequest(1,"rpc-correction-test",77,4,
                "11111111-1111-4111-8111-111111111111",2,"22222222-2222-4222-8222-222222222222",1,hash,seller,profile,
                AuthzCanonicalHash.signedResponseHash(actor));
    }

    private AuthzResponse evidence(List<String> grants, String audience) {
        long now = Instant.now().getEpochSecond();
        var identities = Map.of("BROKER", 41L, "COMPANY", 100L);
        String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot("21", 1, 1, true, grants, now + 30, identities,
                AuthzContract.ALGORITHM, AUTH, null), keys.getPrivate());
        String digest = AuthzCanonicalHash.snapshotHash(snapshot);
        var auth = AuthzSignature.sign(new AuthorizationContext("21", 1, 0, digest, AuthzOperationPolicy.contextOperations(grants),
                audience, "http-signing-test", null, null, DIGEST, DIGEST, nonce, now, now + 30, now + 80, identities,
                AuthzContract.ALGORITHM, AUTH, null), keys.getPrivate());
        var freshness = AuthzSignature.sign(new AuthzFreshness("21", 1, 0, AuthorizationStatus.ACTIVE, digest, now, now + 30,
                nonce, AuthzContract.ALGORITHM, AUTH, null), keys.getPrivate());
        return new AuthzResponse(snapshot, auth, freshness);
    }

    private static ListingSigningIdentityRequest query(AuthzResponse auth, long seller, long version) {
        return new ListingSigningIdentityRequest(1, "rpc-signing-test", "command-1", 77, version, 9, seller,
                AuthzCanonicalHash.signedResponseHash(auth));
    }

    private static RagAuthEnvelope envelope(ListingSigningIdentityRequest req, byte[] key) {
        return envelope(req.requestId(), req, key);
    }

    private static RagAuthEnvelope envelope(String requestId, Object request, byte[] key) {
        long now = Instant.now().getEpochSecond();
        return RagRequestSigner.sign(new RagAuthEnvelope(1, KEY, "customer-service", LISTING, RagOperation.READ, requestId,
                RagCanonicalHash.requestHash(request), RagActorMode.USER, "21", now, now + 15, null, null), key);
    }
}
