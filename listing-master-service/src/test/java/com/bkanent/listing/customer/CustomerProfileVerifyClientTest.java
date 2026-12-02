package com.bkanent.listing.customer;

import com.bkanent.common.authz.*;
import com.bkanent.common.rag.ListingOwnerBindingVerifyRequest;
import com.bkanent.common.rag.ListingRegistrationOwnerVerifyRequest;
import com.bkanent.common.rag.ListingSubmissionOwnerVerifyRequest;
import com.bkanent.common.rag.RagCanonicalHash;
import com.bkanent.common.rag.RagAuthEnvelope;
import com.bkanent.common.rpc.ListingSubmissionOwnerVerifyReceipt;
import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.bkanent.common.rag.RagOperation;
import com.bkanent.common.rag.RagRequestSigner;
import com.bkanent.common.rag.RagSigningKey;
import com.bkanent.common.rag.RagContextAuthorizedCustomerProfileVerifyRequest;
import com.bkanent.common.rpc.CustomerProfileVerifyResponse;
import com.bkanent.common.rpc.CustomerProfileVerifyRpcService;
import com.bkanent.listing.rag.ListingAuthzScopeFixture;
import com.bkanent.listing.rag.ListingVerifyContractHash;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 业主档案验证调用方：context-authorized 签名 RPC 与失败关闭语义。 */
class CustomerProfileVerifyClientTest {

    private static final String SECRET = "listing-customer-verify-test-secret-0123456789";
    private static final String KEY_ID = "customer-verify-current";

    private CustomerProfileVerifyClient client(CustomerProfileVerifyRpcService rpc, String secret) {
        var client = new CustomerProfileVerifyClient();
        ReflectionTestUtils.setField(client, "customerProfileVerify", rpc);
        ReflectionTestUtils.setField(client, "keyId", KEY_ID);
        ReflectionTestUtils.setField(client, "secret", secret);
        return client;
    }

    @Test
    void missingSecretOrDependencyFailsClosedWithoutRpc() {
        var rpc = mock(CustomerProfileVerifyRpcService.class);
        assertEquals(RagErrorCode.DEPENDENCY_UNAVAILABLE,
                assertThrows(RagException.class, () -> client(rpc, "").verifyOwnerProfile(55L)).code());
        assertEquals(RagErrorCode.DEPENDENCY_UNAVAILABLE,
                assertThrows(RagException.class, () -> client(rpc, "short-secret").verifyOwnerProfile(55L)).code());
        assertEquals(RagErrorCode.DEPENDENCY_UNAVAILABLE,
                assertThrows(RagException.class, () -> client(null, SECRET).verifyOwnerProfile(55L)).code());
        verifyNoInteractions(rpc);
    }

    @Test
    void missingVerifiedContextFailsClosed() {
        var rpc = mock(CustomerProfileVerifyRpcService.class);
        var client = client(rpc, SECRET);
        assertThrows(RagException.class, () -> client.verifyOwnerProfile(55L));
        verifyNoInteractions(rpc);
    }

    @Test
    void verifiedProfileReturnsSummaryAndSignsEnvelopeForCustomerService() {
        var rpc = mock(CustomerProfileVerifyRpcService.class);
        when(rpc.verifyOwnerProfileContext(any(), any())).thenAnswer(call -> {
            var request = (RagContextAuthorizedCustomerProfileVerifyRequest) call.getArgument(0);
            var envelope = (RagAuthEnvelope) call.getArgument(1);
            assertEquals(1, request.contractVersion());
            assertEquals(55L, request.request().customerId());
            assertEquals("OWNER", request.request().expectedProfileType());
            assertEquals("123", request.authorizationContext().actorId());
            assertEquals("run-1", request.authorizationContext().runId());
            assertEquals("session-1", request.authorizationContext().sessionId());
            RagRequestSigner.verify(envelope, ListingVerifyContractHash.customerProfileVerifyRequestHash(request), "customer-service",
                    RagOperation.READ, request.request().requestId(), null,
                    new RagSigningKey(KEY_ID, "listing-master-service", null,
                            Set.of(RagOperation.READ), SECRET.getBytes(StandardCharsets.UTF_8)), Instant.now());
            assertEquals(RagOperation.READ, envelope.operation());
            assertEquals("123", envelope.actorId());
            return new CustomerProfileVerifyResponse(request.request().requestId(),
                    CustomerProfileVerifyResponse.VERIFIED, 55L, "OWNER", 9L, 1_800_000_000L);
        });
        var client = client(rpc, SECRET);
        try (var ignored = ListingAuthzScopeFixture.openWithExecution(false,
                List.of("customer.read", "listing.create"), List.of("customer.read", "listing.create"),
                Map.of("BROKER", 9L), "run-1", "session-1")) {
            var profile = client.verifyOwnerProfile(55L);
            assertEquals(55L, profile.customerId());
            assertEquals("OWNER", profile.profileType());
            assertEquals(9L, profile.brokerId());
        }
        verify(rpc).verifyOwnerProfileContext(any(), any());
    }

    @Test
    void businessAdminSelectsCustomerReadAllOperation() {
        var rpc = mock(CustomerProfileVerifyRpcService.class);
        when(rpc.verifyOwnerProfileContext(any(), any())).thenAnswer(call -> {
            var request = (RagContextAuthorizedCustomerProfileVerifyRequest) call.getArgument(0);
            assertTrue(request.authorizationContext().allowedOperations().contains("customer.read.all"));
            return new CustomerProfileVerifyResponse(request.request().requestId(),
                    CustomerProfileVerifyResponse.VERIFIED, 55L, "OWNER", null, 1_800_000_000L);
        });
        var client = client(rpc, SECRET);
        try (var ignored = ListingAuthzScopeFixture.openWithExecution(true,
                List.of("customer.read.all"), List.of("customer.read.all"), Map.of(),
                "run-1", "session-1")) {
            assertEquals(55L, client.verifyOwnerProfile(55L).customerId());
        }
    }

    @Test
    void nonVerifiedResultsAndDependencyFailuresFailClosed() {
        for (String result : List.of(CustomerProfileVerifyResponse.NOT_FOUND,
                CustomerProfileVerifyResponse.NOT_ACCESSIBLE,
                CustomerProfileVerifyResponse.INVALID_PROFILE_TYPE)) {
            var rpc = mock(CustomerProfileVerifyRpcService.class);
            when(rpc.verifyOwnerProfileContext(any(), any())).thenAnswer(call -> {
                var request = (RagContextAuthorizedCustomerProfileVerifyRequest) call.getArgument(0);
                return new CustomerProfileVerifyResponse(request.request().requestId(), result,
                        null, null, null, null);
            });
            var client = client(rpc, SECRET);
            try (var ignored = ListingAuthzScopeFixture.openWithExecution(false,
                    List.of("customer.read"), List.of("customer.read"), Map.of("BROKER", 9L),
                    "run-1", "session-1")) {
                assertThrows(RagException.class, () -> client.verifyOwnerProfile(55L));
            }
        }
        var rpcFailure = mock(CustomerProfileVerifyRpcService.class);
        when(rpcFailure.verifyOwnerProfileContext(any(), any()))
                .thenThrow(new RuntimeException("dependency down"));
        var client = client(rpcFailure, SECRET);
        try (var ignored = ListingAuthzScopeFixture.openWithExecution(false,
                List.of("customer.read"), List.of("customer.read"), Map.of("BROKER", 9L),
                "run-1", "session-1")) {
            assertEquals(RagErrorCode.DEPENDENCY_UNAVAILABLE,
                    assertThrows(RagException.class, () -> client.verifyOwnerProfile(55L)).code());
        }
    }

    @Test
    void requestIdMismatchOrMissingPermissionFailsClosed() {
        var rpc = mock(CustomerProfileVerifyRpcService.class);
        when(rpc.verifyOwnerProfileContext(any(), any())).thenAnswer(call -> {
            var request = (RagContextAuthorizedCustomerProfileVerifyRequest) call.getArgument(0);
            return new CustomerProfileVerifyResponse("different-request-id",
                    CustomerProfileVerifyResponse.VERIFIED, 55L, "OWNER", 9L, 1_800_000_000L);
        });
        var client = client(rpc, SECRET);
        try (var ignored = ListingAuthzScopeFixture.openWithExecution(false,
                List.of("customer.read"), List.of("customer.read"), Map.of("BROKER", 9L),
                "run-1", "session-1")) {
            assertEquals(RagErrorCode.DEPENDENCY_UNAVAILABLE,
                    assertThrows(RagException.class, () -> client.verifyOwnerProfile(55L)).code());
        }
        var noPermissionRpc = mock(CustomerProfileVerifyRpcService.class);
        var noPermission = client(noPermissionRpc, SECRET);
        try (var ignored = ListingAuthzScopeFixture.openWithExecution(false,
                List.of("listing.create"), List.of("listing.create"), Map.of("BROKER", 9L),
                "run-1", "session-1")) {
            // 缺少 customer.read 权限时失败关闭（AuthzException 被翻译为 RagException）。
            assertEquals(RagErrorCode.FORBIDDEN,
                    assertThrows(RagException.class, () -> noPermission.verifyOwnerProfile(55L)).code());
        }
        verifyNoInteractions(noPermissionRpc);
    }

    private static AuthzRequestScope.Scope submissionScope(List<String> operations) throws Exception {
        return httpScope(operations, "/listings/5/listing-applications",
                "{\"requestId\":\"submission-1\",\"expectedVersion\":0}".getBytes(StandardCharsets.UTF_8));
    }

    private static AuthzRequestScope.Scope registrationScope(List<String> operations) throws Exception {
        return httpScope(operations, "/listings", "{\"ownerCustomerId\":9}".getBytes(StandardCharsets.UTF_8));
    }

    private static AuthzRequestScope.Scope httpScope(List<String> operations, String path, byte[] body) throws Exception {
        var keys = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        long now = Instant.now().getEpochSecond();
        String hash = AuthzCanonicalHash.bodyHash(body);
        String nonce = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        var binding = new RequestBinding("gateway", "listing-master-service", "POST", path, path, List.of(),
                "actual-http-id", null, null, hash, hash, nonce, now, now + 60);
        // Context/grant expire before freshness, so the proof cannot simply use freshness.notAfter.
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot("123", 9, 1, false,
                AuthzOperationPolicy.requiredPermissions(operations), now + 20, Map.of(), AuthzContract.ALGORITHM,
                "auth-test", null), keys.getPrivate());
        String permissions = AuthzCanonicalHash.snapshotHash(snapshot);
        var context = AuthzSignature.sign(new AuthorizationContext("123", 9, 3, permissions, operations,
                binding.audience(), binding.requestId(), null, null, hash, AuthzCanonicalHash.resolveRequestHash("token", binding),
                nonce, now, now + 20, now + 60, Map.of(), AuthzContract.ALGORITHM, "auth-test", null), keys.getPrivate());
        var freshness = AuthzSignature.sign(new AuthzFreshness("123", 9, 3, AuthorizationStatus.ACTIVE, permissions,
                now, now + 30, nonce, AuthzContract.ALGORITHM, "auth-test", null), keys.getPrivate());
        return AuthzRequestScope.verifyAndOpen(new AuthzResponse(snapshot, context, freshness), binding, "token",
                binding.audience(), "POST", path, null, body, Map.of("auth-test", keys.getPublic()), Instant.now());
    }

    @Test
    void submissionUsesActualHttpEvidenceAndReturnsOnlyBoundVerifiedExpiry() throws Exception {
        var rpc = mock(CustomerProfileVerifyRpcService.class);
        when(rpc.verifyForListingSubmission(any(), any(), any())).thenAnswer(call -> {
            ListingSubmissionOwnerVerifyRequest req = call.getArgument(0);
            RagAuthEnvelope proof = call.getArgument(1);
            AuthzResponse auth = call.getArgument(2);
            assertSame(AuthzRequestScope.requireCurrent(), auth);
            assertNull(auth.context().runId());
            assertNull(auth.context().sessionId());
            assertEquals("listing.application.submit.owner.verify", req.purpose());
            assertEquals("submission-1", req.submissionRequestId());
            assertEquals(5L, req.listingId());
            assertEquals(0L, req.listingVersion());
            assertEquals(9L, req.ownerCustomerId());
            assertEquals(AuthzCanonicalHash.signedResponseHash(auth), req.authorizationEvidenceHash());
            assertEquals(auth.context().actorId(), proof.actorId());
            assertEquals(1, proof.contractVersion());
            String hash = RagCanonicalHash.requestHash(req);
            RagRequestSigner.verify(proof, hash, "customer-service", RagOperation.READ, req.requestId(), null,
                    new RagSigningKey(KEY_ID, "listing-master-service", null, Set.of(RagOperation.READ),
                            SECRET.getBytes(StandardCharsets.UTF_8)), Instant.now());
            assertTrue(proof.expiresAtEpochSecond() < AuthzDeadlines.effectiveDeadline(auth.context(), auth.snapshot(), auth.freshness()));
            return new ListingSubmissionOwnerVerifyReceipt(req.contractVersion(), req.requestId(), hash,
                    ListingSubmissionOwnerVerifyReceipt.Result.VERIFIED, proof.expiresAtEpochSecond());
        });
        try (var ignored = submissionScope(List.of("customer.read", "listing.status.update.own"))) {
            long expires = client(rpc, SECRET).verifyForListingSubmission(5L, 0L, 9L, "submission-1");
            assertTrue(expires > Instant.now().getEpochSecond());
            assertEquals(AuthzRequestScope.requireCurrent().context().expiresAtEpochSecond() - 1, expires);
        }
        verify(rpc, never()).verifyOwnerProfileContext(any(), any());
    }

    @Test
    void ownerBindingDispatchesItsOwnSignedSelector() throws Exception {
        var rpc = mock(CustomerProfileVerifyRpcService.class);
        when(rpc.verifyForListingOwnerBinding(any(), any(), any())).thenAnswer(call -> {
            ListingOwnerBindingVerifyRequest req = call.getArgument(0);
            RagAuthEnvelope proof = call.getArgument(1);
            AuthzResponse auth = call.getArgument(2);
            assertSame(AuthzRequestScope.requireCurrent(), auth);
            assertEquals("binding-1", req.changeRequestId());
            assertEquals(11, req.listingId());
            assertEquals(6L, req.listingVersion());
            assertEquals(902, req.ownerCustomerId());
            assertEquals(AuthzCanonicalHash.signedResponseHash(auth), req.authorizationEvidenceHash());
            String hash = RagCanonicalHash.requestHash(req);
            RagRequestSigner.verify(proof, hash, "customer-service", RagOperation.READ, req.requestId(), null,
                    new RagSigningKey(KEY_ID, "listing-master-service", null, Set.of(RagOperation.READ),
                            SECRET.getBytes(StandardCharsets.UTF_8)), Instant.now());
            return new ListingSubmissionOwnerVerifyReceipt(2, req.requestId(), hash,
                    ListingSubmissionOwnerVerifyReceipt.Result.VERIFIED, proof.expiresAtEpochSecond());
        });
        try (var ignored = submissionScope(List.of("customer.read", "listing.update.own"))) {
            assertTrue(client(rpc, SECRET).verifyForListingOwnerBinding(11, 6, 902, "binding-1")
                    > Instant.now().getEpochSecond());
        }
        verify(rpc, never()).verifyForListingSubmission(any(), any(), any());
        verify(rpc, never()).verifyOwnerProfileContext(any(), any());
    }

    @Test
    void firstRegistrationDispatchesItsOwnSignedCommandAndFactsWithoutInventedExecutionOrListing() throws Exception {
        var rpc = mock(CustomerProfileVerifyRpcService.class);
        String facts = "a".repeat(64);
        when(rpc.verifyForListingRegistration(any(), any(), any())).thenAnswer(call -> {
            ListingRegistrationOwnerVerifyRequest req = call.getArgument(0);
            RagAuthEnvelope proof = call.getArgument(1);
            AuthzResponse auth = call.getArgument(2);
            assertSame(AuthzRequestScope.requireCurrent(), auth);
            assertNull(auth.context().runId());
            assertNull(auth.context().sessionId());
            assertEquals("register-1", req.registrationCommandId());
            assertEquals(facts, req.registrationFactsHash());
            assertEquals(9, req.ownerCustomerId());
            assertEquals(AuthzCanonicalHash.signedResponseHash(auth), req.authorizationEvidenceHash());
            String hash = RagCanonicalHash.requestHash(req);
            RagRequestSigner.verify(proof, hash, "customer-service", RagOperation.READ, req.requestId(), null,
                    new RagSigningKey(KEY_ID, "listing-master-service", null, Set.of(RagOperation.READ),
                            SECRET.getBytes(StandardCharsets.UTF_8)), Instant.now());
            assertTrue(proof.expiresAtEpochSecond() < AuthzDeadlines.effectiveDeadline(auth.context(), auth.snapshot(), auth.freshness()));
            return new ListingSubmissionOwnerVerifyReceipt(2, req.requestId(), hash,
                    ListingSubmissionOwnerVerifyReceipt.Result.VERIFIED, proof.expiresAtEpochSecond());
        });
        try (var ignored = registrationScope(List.of("customer.read", "listing.create"))) {
            long expiry = client(rpc, SECRET).verifyForListingRegistration(9, "register-1", facts);
            assertEquals(AuthzRequestScope.requireCurrent().context().expiresAtEpochSecond() - 1, expiry);
        }
        verify(rpc, never()).verifyForListingOwnerBinding(any(), any(), any());
        verify(rpc, never()).verifyForListingSubmission(any(), any(), any());
        verify(rpc, never()).verifyOwnerProfileContext(any(), any());
    }

    @Test
    void registrationRejectsUncorrelatedUnavailableAndFailedReceiptsWithoutFallback() throws Exception {
        try (var ignored = registrationScope(List.of("customer.read", "listing.create"))) {
            for (String fault : List.of("missing", "request", "hash", "expiry", "unavailable", "offline")) {
                var rpc = mock(CustomerProfileVerifyRpcService.class);
                when(rpc.verifyForListingRegistration(any(), any(), any())).thenAnswer(call -> {
                    ListingRegistrationOwnerVerifyRequest req = call.getArgument(0);
                    RagAuthEnvelope proof = call.getArgument(1);
                    if (fault.equals("missing")) return null;
                    if (fault.equals("offline")) throw new IllegalStateException();
                    boolean denied = fault.equals("unavailable");
                    return new ListingSubmissionOwnerVerifyReceipt(2, fault.equals("request") ? "other" : req.requestId(),
                            fault.equals("hash") ? "0".repeat(64) : proof.requestHash(), denied
                            ? ListingSubmissionOwnerVerifyReceipt.Result.UNAVAILABLE : ListingSubmissionOwnerVerifyReceipt.Result.VERIFIED,
                            denied ? 0 : proof.expiresAtEpochSecond() + (fault.equals("expiry") ? 1 : 0));
                });
                var failure = assertThrows(RagException.class,
                        () -> client(rpc, SECRET).verifyForListingRegistration(9, "register-1", "a".repeat(64)));
                assertEquals(fault.equals("unavailable") ? RagErrorCode.FORBIDDEN : RagErrorCode.DEPENDENCY_UNAVAILABLE,
                        failure.code(), fault);
                verify(rpc, never()).verifyForListingOwnerBinding(any(), any(), any());
                verify(rpc, never()).verifyForListingSubmission(any(), any(), any());
                verify(rpc, never()).verifyOwnerProfileContext(any(), any());
            }
        }
    }

    @Test
    void registrationRequiresExactCreateAndCustomerReadAndRejectsAnExecutionContext() throws Exception {
        var rpc = mock(CustomerProfileVerifyRpcService.class);
        for (var operations : List.of(List.of("customer.read", "listing.status.update.own"),
                List.of("customer.read", "listing.update.own"), List.of("listing.create"), List.of("customer.read.all"))) {
            try (var ignored = registrationScope(operations)) {
                assertEquals(RagErrorCode.FORBIDDEN, assertThrows(RagException.class,
                        () -> client(rpc, SECRET).verifyForListingRegistration(9, "register-1", "a".repeat(64))).code());
            }
        }
        var grants = List.of("customer.read", "listing.create");
        try (var ignored = ListingAuthzScopeFixture.openWithExecution(false, grants, grants, Map.of(), "run-1", "session-1")) {
            assertEquals(RagErrorCode.AUTHENTICATION_FAILED, assertThrows(RagException.class,
                    () -> client(rpc, SECRET).verifyForListingRegistration(9, "register-1", "a".repeat(64))).code());
        }
        verifyNoInteractions(rpc);
    }

    @Test
    void registrationReceiptExpiredDuringCallCannotBeUsedForPersistence() throws Exception {
        var rpc = mock(CustomerProfileVerifyRpcService.class);
        var wallClock = new java.util.concurrent.atomic.AtomicReference<>(Instant.now());
        when(rpc.verifyForListingRegistration(any(), any(), any())).thenAnswer(call -> {
            RagAuthEnvelope proof = call.getArgument(1);
            wallClock.set(Instant.ofEpochSecond(proof.expiresAtEpochSecond()));
            return new ListingSubmissionOwnerVerifyReceipt(2, proof.requestId(), proof.requestHash(),
                    ListingSubmissionOwnerVerifyReceipt.Result.VERIFIED, proof.expiresAtEpochSecond());
        });
        try (var ignored = registrationScope(List.of("customer.read", "listing.create"));
             var time = mockStatic(Instant.class, CALLS_REAL_METHODS)) {
            time.when(Instant::now).thenAnswer(call -> wallClock.get());
            assertEquals(RagErrorCode.AUTHENTICATION_EXPIRED, assertThrows(RagException.class,
                    () -> client(rpc, SECRET).verifyForListingRegistration(9, "register-1", "a".repeat(64))).code());
        }
    }

    @Test
    void submissionRejectsMismatchedRequestTargetOrExpiryAndUnavailableOwner() throws Exception {
        try (var ignored = submissionScope(List.of("customer.read", "listing.status.update.own"))) {
            for (String fault : List.of("missing", "request", "hash", "expiry", "unavailable", "offline")) {
                var rpc = mock(CustomerProfileVerifyRpcService.class);
                when(rpc.verifyForListingSubmission(any(), any(), any())).thenAnswer(call -> {
                    ListingSubmissionOwnerVerifyRequest req = call.getArgument(0);
                    RagAuthEnvelope proof = call.getArgument(1);
                    if (fault.equals("missing")) return null;
                    if (fault.equals("offline")) throw new IllegalStateException();
                    boolean denied = fault.equals("unavailable");
                    return new ListingSubmissionOwnerVerifyReceipt(2, fault.equals("request") ? "other" : req.requestId(),
                            fault.equals("hash") ? "0".repeat(64) : proof.requestHash(), denied
                            ? ListingSubmissionOwnerVerifyReceipt.Result.UNAVAILABLE : ListingSubmissionOwnerVerifyReceipt.Result.VERIFIED,
                            denied ? 0 : proof.expiresAtEpochSecond() + (fault.equals("expiry") ? 1 : 0));
                });
                var failure = assertThrows(RagException.class,
                        () -> client(rpc, SECRET).verifyForListingSubmission(5, 0, 9, "submission-1"));
                assertEquals(fault.equals("unavailable") ? RagErrorCode.FORBIDDEN : RagErrorCode.DEPENDENCY_UNAVAILABLE,
                        failure.code(), fault);
                verify(rpc, never()).verifyOwnerProfileContext(any(), any());
            }
        }
    }

    @Test
    void lateVerifiedResponseIsNotUsableForWriting() throws Exception {
        var rpc = mock(CustomerProfileVerifyRpcService.class);
        var wallClock = new java.util.concurrent.atomic.AtomicReference<>(Instant.now());
        when(rpc.verifyForListingSubmission(any(), any(), any())).thenAnswer(call -> {
            RagAuthEnvelope proof = call.getArgument(1);
            wallClock.set(Instant.ofEpochSecond(proof.expiresAtEpochSecond()));
            return new ListingSubmissionOwnerVerifyReceipt(2, proof.requestId(), proof.requestHash(),
                    ListingSubmissionOwnerVerifyReceipt.Result.VERIFIED, proof.expiresAtEpochSecond());
        });
        try (var ignored = submissionScope(List.of("customer.read", "listing.status.update.own"));
             var time = mockStatic(Instant.class, CALLS_REAL_METHODS)) {
            time.when(Instant::now).thenAnswer(call -> wallClock.get());
            assertEquals(RagErrorCode.AUTHENTICATION_EXPIRED, assertThrows(RagException.class,
                    () -> client(rpc, SECRET).verifyForListingSubmission(5, 0, 9, "submission-1")).code());
        }
    }

    @Test
    void submissionNeedsBothSignedOperationsAndUsableServiceKey() throws Exception {
        var rpc = mock(CustomerProfileVerifyRpcService.class);
        for (var onlyOne : List.of("listing.status.update.own", "customer.read", "customer.read.all")) {
            try (var ignored = submissionScope(List.of(onlyOne))) {
                assertEquals(RagErrorCode.FORBIDDEN, assertThrows(RagException.class,
                        () -> client(rpc, SECRET).verifyForListingSubmission(5, 0, 9, "submission-1")).code());
            }
        }
        assertEquals(RagErrorCode.DEPENDENCY_UNAVAILABLE, assertThrows(RagException.class,
                () -> client(rpc, "").verifyForListingSubmission(5, 0, 9, "submission-1")).code());
        assertEquals(RagErrorCode.AUTHENTICATION_FAILED, assertThrows(RagException.class,
                () -> client(rpc, SECRET).verifyForListingSubmission(5, 0, 9, "submission-1")).code());
        verifyNoInteractions(rpc);
    }

    @Test
    void contextWithoutExecutionBindingFailsClosed() {
        var rpc = mock(CustomerProfileVerifyRpcService.class);
        var client = client(rpc, SECRET);
        try (var ignored = ListingAuthzScopeFixture.open(false,
                List.of("customer.read"), List.of("customer.read"), Map.of("BROKER", 9L))) {
            // 契约要求 executionBinding（runId/sessionId）；普通 HTTP 上下文缺失绑定时失败关闭。
            assertThrows(RagException.class, () -> client.verifyOwnerProfile(55L));
        }
        verifyNoInteractions(rpc);
    }
}
