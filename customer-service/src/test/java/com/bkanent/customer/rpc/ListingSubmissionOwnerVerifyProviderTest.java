package com.bkanent.customer.rpc;

import com.bkanent.common.authz.*;
import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.ListingSubmissionOwnerVerifyReceipt;
import com.bkanent.common.rpc.ListingApprovalOwnerCheckReceipt;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.common.serialize.Fastjson2ConstructorSerialization;
import com.bkanent.customer.config.CustomerAuthorizationProperties;
import com.bkanent.customer.config.CustomerProfileVerifyProperties;
import com.bkanent.customer.entity.CustomerEntity;
import com.bkanent.customer.service.CustomerDomainService;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static com.bkanent.common.rpc.ListingSubmissionOwnerVerifyReceipt.Result.UNAVAILABLE;
import static com.bkanent.common.rpc.ListingSubmissionOwnerVerifyReceipt.Result.VERIFIED;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Real ingress and forwarded Auth signatures, caller HMAC and production Dubbo codec; only Customer storage is stubbed. */
class ListingSubmissionOwnerVerifyProviderTest {
    private static final String LISTING = "listing-master-service", CUSTOMER = "customer-service";
    private static final String SUBMIT = "listing.status.update.own", READ = "customer.read", ALL = "customer.read.all";
    private static final String SECRET = "listing-submission-test-0123456789abcdef";
    private static final String KEY = "test-service", AUTH = "test-auth";
    private static final String PATH = "/listings/5/listing-applications", TOKEN = "unit-test-token";
    private static final byte[] BODY = "{\"requestId\":\"submit-1\",\"expectedVersion\":0}".getBytes(StandardCharsets.UTF_8);
    private static final String HASH = AuthzCanonicalHash.bodyHash(BODY);
    private static final String NONCE = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
    private static final Map<String, Long> BROKER = Map.of("BROKER", 41L);
    private final KeyPair keys = generateKeys();
    private final CustomerDomainService db = mock(CustomerDomainService.class);
    private final com.bkanent.customer.service.CustomerIdentityAttestationService formalOwners =
            mock(com.bkanent.customer.service.CustomerIdentityAttestationService.class);
    private final long now = Instant.now().getEpochSecond();

    private static KeyPair generateKeys() {
        try { return KeyPairGenerator.getInstance("Ed25519").generateKeyPair(); }
        catch (Exception failure) { throw new AssertionError(failure); }
    }

    private CustomerProfileVerifyRpcServiceImpl provider(String trustedService) {
        var caller = new CustomerProfileVerifyProperties.TrustedCaller();
        caller.setCallerService(trustedService);
        caller.setSecret(SECRET);
        var hmacKeys = new CustomerProfileVerifyProperties();
        hmacKeys.setTrustedCallers(Map.of(KEY, caller));
        var authKeys = new CustomerAuthorizationProperties();
        authKeys.setAuthorityPublicKeys(Map.of(AUTH, ServiceIdentityCrypto.encodePublicKey(keys.getPublic())));
        var provider=new CustomerProfileVerifyRpcServiceImpl(new CustomerRpcIdentity(hmacKeys, authKeys), db);
        provider.bindFormalOwners(formalOwners);
        return provider;
    }

    private record HttpEntry(RequestBinding binding, AuthzResponse auth) { }

    private HttpEntry entry(String audience, boolean admin, List<String> operations, Map<String, Long> identities,
                            long start) {
        return entry(audience, admin, operations, identities, start, PATH, BODY);
    }

    private HttpEntry entry(String audience, boolean admin, List<String> operations, Map<String, Long> identities,
                            long start, String path, byte[] body) {
        String hash = AuthzCanonicalHash.bodyHash(body);
        var binding = new RequestBinding("gateway", audience, "POST", path, path, List.of(), "http-1", null, null,
                hash, hash, NONCE, start, start + 30);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot("123", 3, 1, admin,
                AuthzOperationPolicy.requiredPermissions(operations), start + 50, identities,
                AuthzContract.ALGORITHM, AUTH, null), keys.getPrivate());
        String permissionHash = AuthzCanonicalHash.snapshotHash(snapshot);
        var context = AuthzSignature.sign(new AuthorizationContext("123", 3, 1, permissionHash, operations, audience,
                binding.requestId(), null, null, hash, AuthzCanonicalHash.resolveRequestHash(TOKEN, binding), NONCE,
                start, start + 40, start + 60, identities, AuthzContract.ALGORITHM, AUTH, null), keys.getPrivate());
        var freshness = AuthzSignature.sign(new AuthzFreshness("123", 3, 1, AuthorizationStatus.ACTIVE,
                permissionHash, start, start + 30, NONCE, AuthzContract.ALGORITHM, AUTH, null), keys.getPrivate());
        return new HttpEntry(binding, new AuthzResponse(snapshot, context, freshness));
    }

    private AuthzResponse evidence(boolean admin, List<String> operations) {
        return entry(LISTING, admin, operations, BROKER, now).auth();
    }

    private ListingSubmissionOwnerVerifyRequest request(AuthzResponse auth) {
        return new ListingSubmissionOwnerVerifyRequest(2, ListingSubmissionOwnerVerifyRequest.PURPOSE,
                "rpc-1", "submit-1", 5, 0L, 9, AuthzCanonicalHash.signedResponseHash(auth));
    }

    private RagAuthEnvelope envelope(ListingSubmissionOwnerVerifyRequest request, String issuer, String aud,
                                     String actor, long issued, long expires) {
        return RagRequestSigner.sign(new RagAuthEnvelope(1, KEY, aud, issuer, RagOperation.READ, request.requestId(),
                RagCanonicalHash.requestHash(request), RagActorMode.USER, actor, issued, expires, null, null),
                SECRET.getBytes(StandardCharsets.UTF_8));
    }

    private RagAuthEnvelope envelope(ListingSubmissionOwnerVerifyRequest request) {
        return envelope(request, LISTING, CUSTOMER, "123", now, now + 20);
    }

    private ListingSubmissionOwnerVerifyReceipt check(AuthzResponse auth) {
        var request = request(auth);
        return provider(LISTING).verifyForListingSubmission(request, envelope(request), auth);
    }

    private CustomerEntity profile(Long owner, Long broker) {
        var row = new CustomerEntity();
        row.setId(9L);
        row.setDeleted(0);
        row.setProfileType("OWNER");
        row.setOwnerUserId(owner);
        row.setBrokerId(broker);
        row.setIdentityRevision(42L);
        when(db.getById(9L)).thenReturn(row);
        when(db.getOne(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class))).thenReturn(row);
        return row;
    }

    private static <T> T throughWire(T value, Class<T> type) throws Exception {
        var codec = new Fastjson2ConstructorSerialization();
        var buf = new ByteArrayOutputStream();
        var out = codec.serialize(null, buf);
        out.writeObject(value);
        out.flushBuffer();
        return codec.deserialize(null, new ByteArrayInputStream(buf.toByteArray())).readObject(type);
    }

    @Test
    void reviewerWithOnlyReviewPermissionGetsSignedMatchButWrongCompanyCannotRead() throws Exception {
        var auth = entry(LISTING, false, List.of(ListingApprovalOwnerCheckRequest.REVIEW_OPERATION),
                Map.of(AuthzContract.COMPANY_IDENTITY, 10L), now).auth();
        var req = approvalOwnerCheck(auth, 10);
        var bad = approvalOwnerCheck(auth, 11);
        assertEquals(RagErrorCode.FORBIDDEN, assertThrows(RagException.class, () -> provider(LISTING)
                .verifyForListingApprovalOwner(bad, approvalEnvelope(bad), auth)).code());
        var outsider = entry(LISTING, false, List.of(READ),
                Map.of(AuthzContract.COMPANY_IDENTITY, 10L), now).auth();
        var wrongOperation = approvalOwnerCheck(outsider, 10);
        assertEquals(RagErrorCode.FORBIDDEN, assertThrows(RagException.class, () -> provider(LISTING)
                .verifyForListingApprovalOwner(wrongOperation, approvalEnvelope(wrongOperation), outsider)).code());
        verifyNoInteractions(db);
        when(db.count(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class))).thenReturn(1L, 0L);
        var accepted = throughWire(provider(LISTING).verifyForListingApprovalOwner(throughWire(req, ListingApprovalOwnerCheckRequest.class),
                throughWire(approvalEnvelope(req), RagAuthEnvelope.class), throughWire(auth, AuthzResponse.class)),
                ListingApprovalOwnerCheckReceipt.class);
        assertTrue(accepted.matches());
        assertEquals(RagCanonicalHash.listingApprovalOwnerProofHash(RagCanonicalHash.requestHash(req), true),
                accepted.proof().requestHash());
        var stale = provider(LISTING).verifyForListingApprovalOwner(req, approvalEnvelope(req), auth);
        assertFalse(stale.matches());
        assertEquals(RagCanonicalHash.listingApprovalOwnerProofHash(RagCanonicalHash.requestHash(req), false),
                stale.proof().requestHash());
        assertNotEquals(accepted.proof().signature(), stale.proof().signature());
        verify(db, times(2)).count(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class));
        verifyNoMoreInteractions(db);
    }

    private ListingApprovalOwnerCheckRequest approvalOwnerCheck(AuthzResponse auth, long company) {
        return new ListingApprovalOwnerCheckRequest(1, "approval-rpc", company, 5,
                "08a6a607-ca59-4661-b761-29572dbc4f7c", 3, "approve-1", 9, 42,
                AuthzCanonicalHash.signedResponseHash(auth));
    }

    private RagAuthEnvelope approvalEnvelope(ListingApprovalOwnerCheckRequest req) {
        return RagRequestSigner.sign(new RagAuthEnvelope(1, KEY, CUSTOMER, LISTING, RagOperation.READ, req.requestId(),
                RagCanonicalHash.requestHash(req), RagActorMode.USER, "123", now, now + 5, null, null),
                SECRET.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void signedOrdinaryHttpEntrySurvivesFastjson2ctorAndActualProviderWithoutAnExecutionBinding() throws Exception {
        profile(123L, 999L);
        var entry = entry(LISTING, false, List.of(READ, SUBMIT), Map.of(), now);
        try (var ignored = AuthzRequestScope.verifyAndOpen(entry.auth(), entry.binding(), TOKEN, LISTING, "POST",
                PATH, null, BODY, Map.of(AUTH, keys.getPublic()), Instant.now())) {
            var original = AuthzRequestScope.requireCurrent();
            var request = request(original);
            var envelope = envelope(request);
            var transported = throughWire(original, AuthzResponse.class);
            assertNull(transported.context().runId());
            assertNull(transported.context().sessionId());
            var receipt = provider(LISTING).verifyForListingSubmission(throughWire(request, ListingSubmissionOwnerVerifyRequest.class),
                    throughWire(envelope, RagAuthEnvelope.class), transported);
            assertEquals(new ListingSubmissionOwnerVerifyReceipt(2, request.requestId(), RagCanonicalHash.requestHash(request),
                    VERIFIED, envelope.expiresAtEpochSecond(), 42L), throughWire(receipt, ListingSubmissionOwnerVerifyReceipt.class));
            assertSame(original, AuthzRequestScope.requireCurrent());
        }
        assertFalse(AuthzRequestScope.present());
    }

    @Test
    void currentActualRoleMismatchCannotBeVerifiedForListingSubmission() {
        var row=profile(123L,41L);
        doThrow(new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT)).when(db).assertCurrentProfileRole(row);
        var denied=check(evidence(false,List.of(READ,SUBMIT)));
        assertEquals(UNAVAILABLE,denied.result());
        assertNull(denied.ownerIdentityRevision());
        verify(db).assertCurrentProfileRole(row);
    }

    @Test
    void deletedMissingWrongTypeAndLostOwnershipHaveExactlyTheSameReceipt() {
        var auth = evidence(false, List.of(READ, SUBMIT));
        var unavailable = check(auth);
        assertEquals(UNAVAILABLE, unavailable.result());
        assertEquals(0, unavailable.expiresAtEpochSecond());
        var row = profile(null, 41L);
        assertEquals(VERIFIED, check(auth).result());
        row.setOwnerUserId(999L); // Matching legacy BROKER cannot override a current user owner.
        assertEquals(unavailable, check(auth));
        row.setOwnerUserId(123L);
        row.setDeleted(1);
        assertEquals(unavailable, check(auth));
        row.setDeleted(0);
        row.setProfileType("BUYER");
        assertEquals(unavailable, check(auth));
        row.setProfileType("OWNER");
        row.setOwnerUserId(null);
        assertEquals(UNAVAILABLE, check(entry(LISTING, false, List.of(READ, SUBMIT), Map.of(), now).auth()).result());
    }

    @Test
    void crossHandlerNeedsSignedListingActionAndWideReadAndFormalSameCompanyOwnerSource() {
        profile(777L, 41L);
        assertEquals(UNAVAILABLE, check(evidence(false, List.of(ALL, SUBMIT))).result());
        assertEquals(UNAVAILABLE, check(evidence(true, List.of(READ, SUBMIT))).result());
        assertEquals(UNAVAILABLE, check(evidence(true, List.of(ALL, SUBMIT))).result());
        var ids=Map.of("COMPANY",17L,"BROKER",41L);
        var signed=entry(LISTING,false,List.of(ALL,SUBMIT),ids,now).auth();
        assertEquals(UNAVAILABLE,check(signed).result());
        when(formalOwners.currentFormalOwnerSourceEvidence(9L,17L)).thenReturn(
                new com.bkanent.customer.service.CustomerIdentityAttestationService.FormalOwnerSourceEvidence("verified-source",42));
        assertEquals(VERIFIED,check(signed).result());
        assertEquals(UNAVAILABLE,check(entry(LISTING,true,List.of(READ,SUBMIT),ids,now).auth()).result());
        assertEquals(UNAVAILABLE,check(entry(LISTING,false,List.of(ALL,SUBMIT),Map.of("COMPANY",18L),now).auth()).result());
        when(formalOwners.currentFormalOwnerSourceEvidence(9L,17L)).thenReturn(
                new com.bkanent.customer.service.CustomerIdentityAttestationService.FormalOwnerSourceEvidence("previous-source",41));
        assertEquals(UNAVAILABLE,check(signed).result());
        for (var operations : List.of(List.of(ALL), List.of(SUBMIT), List.of(READ, "listing.status.update.all"))) {
            assertEquals(RagErrorCode.FORBIDDEN, assertThrows(RagException.class,
                    () -> check(evidence(true, operations))).code());
        }
    }

    @Test
    void wrongAudienceCallerActorEvidenceOrSignatureFailsBeforeStorage() {
        var auth = evidence(false, List.of(READ, SUBMIT));
        var req = request(auth);
        var provider = provider(LISTING);
        for (var proof : List.of(envelope(req, LISTING, "agent-service", "123", now, now + 20),
                envelope(req, LISTING, CUSTOMER, "456", now, now + 20),
                RagRequestSigner.sign(envelope(req), (SECRET + "-other").getBytes(StandardCharsets.UTF_8)))) {
            assertThrows(RagException.class, () -> provider.verifyForListingSubmission(req, proof, auth));
        }
        assertThrows(RagException.class, () -> provider("marketing-content-service").verifyForListingSubmission(req,
                envelope(req, "marketing-content-service", CUSTOMER, "123", now, now + 20), auth));
        assertThrows(RagException.class, () -> check(entry("agent-service", false, List.of(READ, SUBMIT), BROKER, now).auth()));
        assertThrows(RagException.class, () -> provider.verifyForListingSubmission(req, envelope(req),
                evidence(true, List.of(READ, SUBMIT))));
        var rogue = new AuthzResponse(AuthzSignature.sign(auth.snapshot(), generateKeys().getPrivate()),
                auth.context(), auth.freshness());
        assertThrows(RagException.class, () -> check(rogue)); // Even a correct HMAC cannot vouch for the Auth signature.
        verifyNoInteractions(db);
    }

    @Test
    void changedSubmissionOrTargetCannotReuseACorrectlySignedEnvelope() {
        var auth = evidence(false, List.of(READ, SUBMIT));
        var original = request(auth);
        var signed = envelope(original);
        for (var altered : List.of(
                new ListingSubmissionOwnerVerifyRequest(2, original.purpose(), "rpc-2", "submit-1", 5, 0L, 9, original.authorizationEvidenceHash()),
                new ListingSubmissionOwnerVerifyRequest(2, original.purpose(), "rpc-1", "submit-2", 5, 0L, 9, original.authorizationEvidenceHash()),
                new ListingSubmissionOwnerVerifyRequest(2, original.purpose(), "rpc-1", "submit-1", 6, 0L, 9, original.authorizationEvidenceHash()),
                new ListingSubmissionOwnerVerifyRequest(2, original.purpose(), "rpc-1", "submit-1", 5, 1L, 9, original.authorizationEvidenceHash()),
                new ListingSubmissionOwnerVerifyRequest(2, original.purpose(), "rpc-1", "submit-1", 5, 0L, 10, original.authorizationEvidenceHash()))) {
            assertEquals(RagErrorCode.AUTHENTICATION_FAILED, assertThrows(RagException.class,
                    () -> provider(LISTING).verifyForListingSubmission(altered, signed, auth)).code());
        }
        verifyNoInteractions(db);
    }

    @Test
    void expiredDuringCustomerLookupCannotProduceVerifiedReceipt() {
        var auth = evidence(false, List.of(READ, SUBMIT));
        var row = profile(123L, 41L);
        var wallClock = new java.util.concurrent.atomic.AtomicReference<>(Instant.ofEpochSecond(now));
        Instant cutoff = Instant.ofEpochSecond(now + 20);
        when(db.getOne(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class))).thenAnswer(call -> { wallClock.set(cutoff); return row; });
        try (var time = mockStatic(Instant.class, CALLS_REAL_METHODS)) {
            time.when(Instant::now).thenAnswer(call -> wallClock.get());
            assertEquals(RagErrorCode.AUTHENTICATION_EXPIRED, assertThrows(RagException.class, () -> check(auth)).code());
        }
    }

    @Test
    void expiryOfEnvelopeOrForwardedEvidenceAndOverlongProofFailBeforeStorage() {
        var auth = evidence(false, List.of(READ, SUBMIT));
        var req = request(auth);
        assertEquals(RagErrorCode.AUTHENTICATION_EXPIRED, assertThrows(RagException.class,
                () -> provider(LISTING).verifyForListingSubmission(req,
                        envelope(req, LISTING, CUSTOMER, "123", now - 20, now), auth)).code());
        assertEquals(RagErrorCode.AUTHENTICATION_EXPIRED, assertThrows(RagException.class,
                () -> check(entry(LISTING, false, List.of(READ, SUBMIT), BROKER, now - 31).auth())).code());
        for (long expiry : List.of(now + 30, now + 31)) {
            assertThrows(RagException.class, () -> provider(LISTING).verifyForListingSubmission(req,
                    envelope(req, LISTING, CUSTOMER, "123", now, expiry), auth));
        }
        verifyNoInteractions(db);
    }

    @Test
    void bindingProofUsesASeparateSignedTargetAndPreservesCustomerScope() throws Exception {
        String binding = ListingOwnerBindingVerifyRequest.OPERATION;
        var auth = evidence(false, List.of(READ, binding));
        var req = new ListingOwnerBindingVerifyRequest(2, "rpc-1", "bind-1", 5, 6L, 9,
                AuthzCanonicalHash.signedResponseHash(auth));
        var envelope = bindingEnvelope(req);
        var endpoint = provider(LISTING);
        var row = profile(123L, 999L);
        assertEquals(VERIFIED, endpoint.verifyForListingOwnerBinding(
                throughWire(req, ListingOwnerBindingVerifyRequest.class), throughWire(envelope, RagAuthEnvelope.class),
                throughWire(auth, AuthzResponse.class)).result());
        row.setOwnerUserId(999L);
        assertEquals(UNAVAILABLE, endpoint.verifyForListingOwnerBinding(req, envelope, auth).result());
        row.setOwnerUserId(123L);
        row.setProfileType("CUSTOMER");
        assertEquals(UNAVAILABLE, endpoint.verifyForListingOwnerBinding(req, envelope, auth).result());
    }

    @Test
    void aBindingSignatureCannotBecomeSubmissionProofAndEachOperationIsRequired() {
        String binding = ListingOwnerBindingVerifyRequest.OPERATION;
        var auth = evidence(false, List.of(READ, SUBMIT, binding));
        var req = new ListingOwnerBindingVerifyRequest(2, "rpc-1", "submit-1", 5, 0L, 9,
                AuthzCanonicalHash.signedResponseHash(auth));
        var bindingProof = bindingEnvelope(req);
        var submission = request(auth);
        var endpoint = provider(LISTING);
        assertEquals(RagErrorCode.AUTHENTICATION_FAILED, assertThrows(RagException.class,
                () -> endpoint.verifyForListingSubmission(submission, bindingProof, auth)).code());
        assertEquals(RagErrorCode.AUTHENTICATION_FAILED, assertThrows(RagException.class,
                () -> endpoint.verifyForListingOwnerBinding(req, envelope(submission), auth)).code());
        for (var operations : List.of(List.of(READ, SUBMIT), List.of(binding), List.of(READ, "listing.update.all"))) {
            var partial = evidence(false, operations);
            var target = new ListingOwnerBindingVerifyRequest(2, "rpc-1", "bind-1", 5, 6L, 9,
                    AuthzCanonicalHash.signedResponseHash(partial));
            assertEquals(RagErrorCode.FORBIDDEN, assertThrows(RagException.class,
                    () -> endpoint.verifyForListingOwnerBinding(target, bindingEnvelope(target), partial)).code());
        }
        verifyNoInteractions(db);
    }

    private RagAuthEnvelope bindingEnvelope(ListingOwnerBindingVerifyRequest request) {
        return RagRequestSigner.sign(new RagAuthEnvelope(1, KEY, CUSTOMER, LISTING, RagOperation.READ,
                request.requestId(), RagCanonicalHash.requestHash(request), RagActorMode.USER, "123",
                now, now + 20, null, null), SECRET.getBytes(StandardCharsets.UTF_8));
    }

    private ListingRegistrationOwnerVerifyRequest registration(AuthzResponse auth) {
        return new ListingRegistrationOwnerVerifyRequest(2, "rpc-1", "registration-1", "a".repeat(64), 9,
                AuthzCanonicalHash.signedResponseHash(auth));
    }

    private RagAuthEnvelope registrationEnvelope(ListingRegistrationOwnerVerifyRequest request) {
        return RagRequestSigner.sign(new RagAuthEnvelope(1, KEY, CUSTOMER, LISTING, RagOperation.READ,
                request.requestId(), RagCanonicalHash.requestHash(request), RagActorMode.USER, "123",
                now, now + 20, null, null), SECRET.getBytes(StandardCharsets.UTF_8));
    }

    private ListingSubmissionOwnerVerifyReceipt registrationCheck(AuthzResponse auth) {
        var request = registration(auth);
        return provider(LISTING).verifyForListingRegistration(request, registrationEnvelope(request), auth);
    }

    @Test
    void firstRegistrationUsesRealHttpEvidenceAndProductionCodecWithoutListingOrExecutionIdentity() throws Exception {
        profile(123L, 999L);
        byte[] body = "{\"ownerCustomerId\":9,\"communityName\":\"广州房源\"}".getBytes(StandardCharsets.UTF_8);
        var entry = entry(LISTING, false, List.of(READ, "listing.create"), Map.of(), now, "/listings", body);
        try (var ignored = AuthzRequestScope.verifyAndOpen(entry.auth(), entry.binding(), TOKEN, LISTING, "POST",
                "/listings", null, body, Map.of(AUTH, keys.getPublic()), Instant.now())) {
            var original = AuthzRequestScope.requireCurrent();
            var request = registration(original);
            var envelope = registrationEnvelope(request);
            var receipt = provider(LISTING).verifyForListingRegistration(
                    throughWire(request, ListingRegistrationOwnerVerifyRequest.class),
                    throughWire(envelope, RagAuthEnvelope.class), throughWire(original, AuthzResponse.class));
            assertEquals(new ListingSubmissionOwnerVerifyReceipt(2, request.requestId(), RagCanonicalHash.requestHash(request),
                    VERIFIED, envelope.expiresAtEpochSecond()), throughWire(receipt, ListingSubmissionOwnerVerifyReceipt.class));
            assertNull(original.context().runId());
            assertNull(original.context().sessionId());
            assertSame(original, AuthzRequestScope.requireCurrent());
        }
        assertFalse(AuthzRequestScope.present());
    }

    @Test
    void registrationRequiresExactCreateAndFormalSourceInsteadOfAdministratorFlag() {
        var row = profile(999L, 41L);
        assertEquals(UNAVAILABLE, registrationCheck(evidence(false, List.of(READ, "listing.create"))).result());
        assertEquals(UNAVAILABLE, registrationCheck(evidence(false, List.of(ALL, "listing.create"))).result());
        assertEquals(UNAVAILABLE, registrationCheck(evidence(true, List.of(READ, "listing.create"))).result());
        assertEquals(UNAVAILABLE, registrationCheck(evidence(true, List.of(ALL, "listing.create"))).result());
        when(formalOwners.currentFormalOwnerSourceEvidence(9L,17L)).thenReturn(
                new com.bkanent.customer.service.CustomerIdentityAttestationService.FormalOwnerSourceEvidence("verified-source",42));
        assertEquals(VERIFIED,registrationCheck(entry(LISTING,false,List.of(ALL,"listing.create"),Map.of("COMPANY",17L),now).auth()).result());
        row.setOwnerUserId(null);
        assertEquals(VERIFIED, registrationCheck(evidence(false, List.of(READ, "listing.create"))).result());
        for (var operations : List.of(List.of(READ, SUBMIT), List.of("listing.create"),
                List.of(ALL), List.of(READ, "listing.update.all"))) {
            clearInvocations(db);
            assertEquals(RagErrorCode.FORBIDDEN, assertThrows(RagException.class,
                    () -> registrationCheck(evidence(true, operations))).code());
            verifyNoInteractions(db);
        }
    }

    @Test
    void registrationHidesMissingDeletedWrongRoleAndForeignProfileBehindOneMinimalReceipt() {
        var auth = evidence(false, List.of(READ, "listing.create"));
        var unavailable = registrationCheck(auth);
        var row = profile(123L, 41L);
        assertEquals(VERIFIED, registrationCheck(auth).result());
        row.setOwnerUserId(456L);
        assertEquals(unavailable, registrationCheck(auth));
        row.setOwnerUserId(123L);
        row.setDeleted(1);
        assertEquals(unavailable, registrationCheck(auth));
        row.setDeleted(0);
        row.setProfileType("BUYER");
        assertEquals(unavailable, registrationCheck(auth));
    }

    @Test
    void registrationCommandFactsOwnerAndAuthorizationCannotChangeUnderAnExistingProof() {
        var auth = evidence(false, List.of(READ, "listing.create"));
        var original = registration(auth);
        var signed = registrationEnvelope(original);
        for (var changed : List.of(
                new ListingRegistrationOwnerVerifyRequest(2, "rpc-2", "registration-1", original.registrationFactsHash(), 9, original.authorizationEvidenceHash()),
                new ListingRegistrationOwnerVerifyRequest(2, "rpc-1", "registration-2", original.registrationFactsHash(), 9, original.authorizationEvidenceHash()),
                new ListingRegistrationOwnerVerifyRequest(2, "rpc-1", "registration-1", "b".repeat(64), 9, original.authorizationEvidenceHash()),
                new ListingRegistrationOwnerVerifyRequest(2, "rpc-1", "registration-1", original.registrationFactsHash(), 10, original.authorizationEvidenceHash()),
                new ListingRegistrationOwnerVerifyRequest(2, "rpc-1", "registration-1", original.registrationFactsHash(), 9, "c".repeat(64)))) {
            assertEquals(RagErrorCode.AUTHENTICATION_FAILED, assertThrows(RagException.class,
                    () -> provider(LISTING).verifyForListingRegistration(changed, signed, auth)).code());
        }
        verifyNoInteractions(db);
    }

    @Test
    void registrationSubmissionAndBindingProofsCannotBeSubstitutedEvenWhenAllOperationsAreGranted() {
        var auth = evidence(false, List.of(READ, "listing.create", SUBMIT, ListingOwnerBindingVerifyRequest.OPERATION));
        var registration = registration(auth);
        var submission = request(auth);
        var binding = new ListingOwnerBindingVerifyRequest(2, "rpc-1", "registration-1", 5, 0L, 9,
                AuthzCanonicalHash.signedResponseHash(auth));
        var endpoint = provider(LISTING);
        for (var foreign : List.of(envelope(submission), bindingEnvelope(binding))) {
            assertEquals(RagErrorCode.AUTHENTICATION_FAILED, assertThrows(RagException.class,
                    () -> endpoint.verifyForListingRegistration(registration, foreign, auth)).code());
        }
        var proof = registrationEnvelope(registration);
        assertEquals(RagErrorCode.AUTHENTICATION_FAILED, assertThrows(RagException.class,
                () -> endpoint.verifyForListingSubmission(submission, proof, auth)).code());
        assertEquals(RagErrorCode.AUTHENTICATION_FAILED, assertThrows(RagException.class,
                () -> endpoint.verifyForListingOwnerBinding(binding, proof, auth)).code());
        verifyNoInteractions(db);
    }

    @Test
    void registrationRechecksExpiryAfterCustomerLookupAndSanitizesStorageFailure() {
        var auth = evidence(false, List.of(READ, "listing.create"));
        var row = profile(123L, 41L);
        var wallClock = new java.util.concurrent.atomic.AtomicReference<>(Instant.ofEpochSecond(now));
        Instant cutoff = Instant.ofEpochSecond(now + 20);
        when(db.getById(9L)).thenAnswer(call -> { wallClock.set(cutoff); return row; });
        try (var time = mockStatic(Instant.class, CALLS_REAL_METHODS)) {
            time.when(Instant::now).thenAnswer(call -> wallClock.get());
            assertEquals(RagErrorCode.AUTHENTICATION_EXPIRED, assertThrows(RagException.class,
                    () -> registrationCheck(auth)).code());
        }
        when(db.getById(9L)).thenThrow(new IllegalStateException("private source diagnostics"));
        var error = assertThrows(RagException.class, () -> registrationCheck(auth));
        assertEquals(RagErrorCode.DEPENDENCY_UNAVAILABLE, error.code());
        assertFalse(error.toString().contains("private source diagnostics"));
    }
}
