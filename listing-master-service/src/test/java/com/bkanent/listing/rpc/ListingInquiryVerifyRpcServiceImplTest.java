package com.bkanent.listing.rpc;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.authz.AuthorizationSnapshot;
import com.bkanent.common.authz.AuthzFreshness;
import com.bkanent.common.authz.AuthorizationContext;
import com.bkanent.common.authz.AuthorizationStatus;
import com.bkanent.common.authz.AuthzSignature;
import com.bkanent.common.rag.ListingDirectInquiryVerifyRequest;
import com.bkanent.common.rag.ListingOwnerEntrustCheck;
import com.bkanent.common.authz.RequestBinding;
import com.bkanent.common.rag.RagActorMode;
import com.bkanent.common.rag.RagAuthEnvelope;
import com.bkanent.common.rag.RagCanonicalHash;
import com.bkanent.common.rag.RagContextAuthorizedListingInquiryVerifyRequest;
import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.bkanent.common.rag.RagListingInquiryVerifyRequest;
import com.bkanent.common.rag.RagOperation;
import com.bkanent.common.rag.RagRequestSigner;
import com.bkanent.common.rpc.ListingInquiryVerifyResponse;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.listing.config.ListingAuthorizationProperties;
import com.bkanent.listing.config.ListingRagProperties;
import com.bkanent.listing.entity.ListingEntity;
import com.bkanent.listing.rag.ListingRagIdentity;
import com.bkanent.listing.rag.ListingVerifyContractHash;
import com.bkanent.listing.service.ListingDomainService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 咨询房源验证 RPC：在售可读返回状态与版本；不可访问统一 NOT_ACCESSIBLE；验签失败拒绝。 */
class ListingInquiryVerifyRpcServiceImplTest {

    private static final String SECRET = "customer-inquiry-verify-test-secret-0123456789";
    private static final String KEY_ID = "customer-inquiry-verify-current";
    private static final String AUTH_KEY_ID = "auth-inquiry-test";

    private ListingRagIdentity identity() {
        var properties = new ListingRagProperties();
        var caller = new ListingRagProperties.TrustedCaller();
        caller.setCallerService("customer-service");
        caller.setSecret(SECRET);
        properties.setTrustedCallers(Map.of(KEY_ID, caller));
        return new ListingRagIdentity(properties,
                new StaticListableBeanFactory().getBeanProvider(com.bkanent.common.rpc.RagPrincipalRpcService.class));
    }

    private record Execution(AuthorizationContext context, AuthzFreshness freshness) {
    }

    private Execution execution(KeyPair authority, List<String> operations) {
        return execution(authority, operations, "agent-service");
    }

    /** audience 可选：agent-service（A2A 运行）或 customer-service（网关入口绑定，双收）。 */
    private Execution execution(KeyPair authority, List<String> operations, String audience) {
        long now = Instant.now().getEpochSecond();
        String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        String hash = "d".repeat(64);
        var context = AuthzSignature.sign(new AuthorizationContext("42", 10, 1, hash, operations,
                audience, "parent-request", "run-1", "session-1", "e".repeat(64),
                "f".repeat(64), nonce, now, now + 60, now + 300, Map.of("BROKER", 84L),
                AuthzContract.ALGORITHM, AUTH_KEY_ID, null), authority.getPrivate());
        var freshness = AuthzSignature.sign(new AuthzFreshness("42", 10, 1, AuthorizationStatus.ACTIVE,
                hash, now, now + 30, nonce, AuthzContract.ALGORITHM, AUTH_KEY_ID, null), authority.getPrivate());
        return new Execution(context, freshness);
    }

    private RagAuthEnvelope sign(RagContextAuthorizedListingInquiryVerifyRequest request, String actorId) {
        long now = Instant.now().getEpochSecond();
        long expiry = Math.min(now + 30, request.freshness().notAfterEpochSecond());
        return RagRequestSigner.sign(new RagAuthEnvelope(1, KEY_ID, ListingRagIdentity.SERVICE,
                "customer-service", RagOperation.READ, request.request().requestId(),
                ListingVerifyContractHash.listingInquiryVerifyRequestHash(request), RagActorMode.USER, actorId, now, expiry, null, null),
                SECRET.getBytes(StandardCharsets.UTF_8));
    }

    private ListingInquiryVerifyRpcServiceImpl rpc(KeyPair authority, ListingDomainService domain,
                                                   boolean enabled) {
        var properties = new ListingAuthorizationProperties();
        properties.setEnabled(enabled);
        properties.setAuthorityPublicKeys(Map.of(AUTH_KEY_ID,
                ServiceIdentityCrypto.encodePublicKey(authority.getPublic())));
        return new ListingInquiryVerifyRpcServiceImpl(identity(), domain, properties);
    }

    private ListingEntity listing(String status, Long version) {
        var entity = new ListingEntity();
        entity.setId(11L);
        entity.setBrokerId(84L);
        entity.setDeleted(0);
        entity.setStatus(status);
        entity.setVersion(version);
        return entity;
    }

    @Test
    void directInquiryUsesProspectReadAndRejectsSwappedOrIncompleteAuthorization() throws Exception {
        var authority = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var readWrite = directAuthorization(authority, List.of("customer.inquiry.write.own", "listing.read"));
        var justRead = directAuthorization(authority, List.of("listing.read"));
        var domain = mock(ListingDomainService.class);
        var service = rpc(authority, domain, true);
        var request = new ListingDirectInquiryVerifyRequest(1, "direct-inquiry-ok", 11L,
                AuthzCanonicalHash.signedResponseHash(readWrite));
        var readOnlyRequest = new ListingDirectInquiryVerifyRequest(1, "direct-inquiry-no-write", 11L,
                AuthzCanonicalHash.signedResponseHash(justRead));
        assertEquals(RagErrorCode.AUTHENTICATION_FAILED, assertThrows(RagException.class,
                () -> service.verifyDirectInquiry(request, directSign(request), justRead)).code());
        assertEquals(RagErrorCode.FORBIDDEN, assertThrows(RagException.class,
                () -> service.verifyDirectInquiry(readOnlyRequest, directSign(readOnlyRequest), justRead)).code());
        assertFalse(AuthzRequestScope.present());
        verifyNoInteractions(domain);

        var formal=listing("ON_SALE",7L);
        new com.bkanent.listing.model.ListingPhysicalAddress("440106","合成项目","准确合成项目地址","1栋","无单元","101号").applyNew(formal,"NEW_REGISTRATION");
        var sameProject=listing("ON_SALE",8L);
        new com.bkanent.listing.model.ListingPhysicalAddress("440106","合成项目","准确合成项目地址","2栋","无单元","102号").applyNew(sameProject,"NEW_REGISTRATION");
        assertEquals(com.bkanent.listing.model.ListingPhysicalAddress.project(formal),com.bkanent.listing.model.ListingPhysicalAddress.project(sameProject));
        when(domain.findProspectListing(11L)).thenReturn(formal, (ListingEntity) null);
        var envelope=directSign(request);
        var available = service.verifyDirectInquiry(request, envelope, readWrite);
        assertEquals(ListingInquiryVerifyResponse.ACCESSIBLE, available.result());
        assertEquals("7", available.listingVersion());
        assertEquals("合成项目",available.project().projectName());
        assertEquals(envelope.requestId(),available.projectProof().requestId());
        assertEquals(envelope.expiresAtEpochSecond(),available.projectProof().expiresAtEpochSecond());
        assertEquals(available.project().proofHash(envelope.requestHash(),11L,"7"),available.projectProof().requestHash());
        var blocked = service.verifyDirectInquiry(request, directSign(request), readWrite);
        assertEquals(ListingInquiryVerifyResponse.NOT_ACCESSIBLE, blocked.result());
        assertNull(blocked.listingId());assertNull(blocked.project());assertNull(blocked.projectProof());
        verify(domain, never()).getById(11L);
        assertFalse(AuthzRequestScope.present());
    }

    @Test
    void entrustBindsOnlyTheLiveListingAndExactCustomerAndUcidUnderItsOwnSignedIngress() throws Exception {
        var keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var domain = mock(ListingDomainService.class);
        var provider = rpc(keys, domain, true);
        var valid = entrustProof(keys, List.of(ListingOwnerEntrustCheck.OWN), 15L, 42L);
        var row = listing("DRAFT", 3L);
        row.setOwnerCustomerId(15L);
        row.setOwnerUserId(42L);
        when(domain.getById(11L)).thenReturn(row);
        assertTrue(provider.checkOwnerEntrust(valid.check(), valid.envelope(), valid.auth(), valid.ingress()));
        row.setOwnerCustomerId(16L);
        assertFalse(provider.checkOwnerEntrust(valid.check(), valid.envelope(), valid.auth(), valid.ingress()));
        row.setOwnerCustomerId(15L);
        row.setOwnerUserId(null);
        assertFalse(provider.checkOwnerEntrust(valid.check(), valid.envelope(), valid.auth(), valid.ingress()));
        row.setOwnerUserId(99L);
        assertFalse(provider.checkOwnerEntrust(valid.check(), valid.envelope(), valid.auth(), valid.ingress()));
        row.setOwnerUserId(42L);
        row.setDeleted(1);
        assertFalse(provider.checkOwnerEntrust(valid.check(), valid.envelope(), valid.auth(), valid.ingress()));
        when(domain.getById(11L)).thenReturn(null);
        assertFalse(provider.checkOwnerEntrust(valid.check(), valid.envelope(), valid.auth(), valid.ingress()));
        assertFalse(AuthzRequestScope.present());
        verify(domain, never()).findProspectListing(anyLong());
    }

    @Test
    void wrongEntranceDifferentRequestAndInquiryPermissionCannotAuthorizeOwnerEntrust() throws Exception {
        var keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var domain = mock(ListingDomainService.class);
        var provider = rpc(keys, domain, true);
        var valid = entrustProof(keys, List.of(ListingOwnerEntrustCheck.OWN), 15L, 42L);
        var other = entrustProof(keys, List.of(ListingOwnerEntrustCheck.OWN), 16L, 42L);
        var inquiry = entrustProof(keys, List.of("customer.inquiry.write.own", "listing.read"), 15L, 42L);
        var notOwner = entrustProof(keys, List.of(ListingOwnerEntrustCheck.OWN), 15L, 99L);
        assertEquals(RagErrorCode.AUTHENTICATION_FAILED, assertThrows(RagException.class,
                () -> provider.checkOwnerEntrust(valid.check(), valid.envelope(), valid.auth(), other.ingress())).code());
        assertEquals(RagErrorCode.AUTHENTICATION_FAILED, assertThrows(RagException.class,
                () -> provider.checkOwnerEntrust(other.check(), valid.envelope(), other.auth(), other.ingress())).code());
        assertEquals(RagErrorCode.FORBIDDEN, assertThrows(RagException.class,
                () -> provider.checkOwnerEntrust(inquiry.check(), inquiry.envelope(), inquiry.auth(), inquiry.ingress())).code());
        assertEquals(RagErrorCode.FORBIDDEN, assertThrows(RagException.class,
                () -> provider.checkOwnerEntrust(notOwner.check(), notOwner.envelope(), notOwner.auth(), notOwner.ingress())).code());
        verifyNoInteractions(domain);
        assertFalse(AuthzRequestScope.present());
    }

    private record EntrustProof(ListingOwnerEntrustCheck check, AuthzResponse auth, RequestBinding ingress,
                                RagAuthEnvelope envelope) {}

    private EntrustProof entrustProof(KeyPair keys, List<String> operations, long customer, long owner) {
        var url = ListingOwnerEntrustCheck.path(customer);
        long now = Instant.now().getEpochSecond();
        String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        String id = java.util.UUID.randomUUID().toString();
        String body = "a".repeat(64);
        var ingress = new RequestBinding("gateway", "customer-service", "POST", url, url, List.of(),
                id, null, null, body, body, nonce, now, now + 30);
        var identities = Map.of("BROKER", 84L);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot("42", 10, 1, false,
                operations, null, identities, AuthzContract.ALGORITHM, AUTH_KEY_ID, null), keys.getPrivate());
        String hash = AuthzCanonicalHash.snapshotHash(snapshot);
        String credentialDigest = AuthzCanonicalHash.credentialDigest("synthetic-entrust-signed");
        var context = AuthzSignature.sign(new AuthorizationContext("42", 10, 1, hash, operations,
                "customer-service", id, null, null, body, AuthzCanonicalHash.resolveRequestHashFromDigest(credentialDigest, ingress),
                nonce, now, now + 30, now + 300, identities, AuthzContract.ALGORITHM, AUTH_KEY_ID, null), keys.getPrivate());
        var freshness = AuthzSignature.sign(new AuthzFreshness("42", 10, 1, AuthorizationStatus.ACTIVE,
                hash, now, now + 25, nonce, AuthzContract.ALGORITHM, AUTH_KEY_ID, null), keys.getPrivate());
        var auth = new AuthzResponse(snapshot, context, freshness);
        var check = new ListingOwnerEntrustCheck(1, java.util.UUID.randomUUID().toString(), customer, owner, 80L,
                11L, AuthzCanonicalHash.signedResponseHash(auth), AuthzCanonicalHash.requestBindingHash(ingress), credentialDigest);
        var envelope = RagRequestSigner.sign(new RagAuthEnvelope(1, KEY_ID, ListingRagIdentity.SERVICE,
                "customer-service", RagOperation.READ, check.requestId(), RagCanonicalHash.requestHash(check),
                RagActorMode.USER, "42", now, now + 10, null, null), SECRET.getBytes(StandardCharsets.UTF_8));
        return new EntrustProof(check, auth, ingress, envelope);
    }

    private AuthzResponse directAuthorization(KeyPair authority, List<String> operations) {
        long now = Instant.now().getEpochSecond();
        String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        var identities = Map.of("BROKER", 84L);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot("42", 10, 1, false,
                operations, null, identities, AuthzContract.ALGORITHM, AUTH_KEY_ID, null), authority.getPrivate());
        String hash = AuthzCanonicalHash.snapshotHash(snapshot);
        var context = AuthzSignature.sign(new AuthorizationContext("42", 10, 1, hash, operations,
                "customer-service", "http-inquiry", null, null, "e".repeat(64), "f".repeat(64), nonce,
                now, now + 60, now + 300, identities, AuthzContract.ALGORITHM, AUTH_KEY_ID, null), authority.getPrivate());
        var freshness = AuthzSignature.sign(new AuthzFreshness("42", 10, 1, AuthorizationStatus.ACTIVE,
                hash, now, now + 30, nonce, AuthzContract.ALGORITHM, AUTH_KEY_ID, null), authority.getPrivate());
        return new AuthzResponse(snapshot, context, freshness);
    }

    private RagAuthEnvelope directSign(ListingDirectInquiryVerifyRequest request) {
        long now = Instant.now().getEpochSecond();
        return RagRequestSigner.sign(new RagAuthEnvelope(1, KEY_ID, ListingRagIdentity.SERVICE,
                "customer-service", RagOperation.READ, request.requestId(), RagCanonicalHash.requestHash(request),
                RagActorMode.USER, "42", now, now + 10, null, null), SECRET.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void onSaleListingIsAccessibleWithStatusAndVersion() throws Exception {
        var authority = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var execution = execution(authority, List.of("listing.read"));
        var request = new RagContextAuthorizedListingInquiryVerifyRequest(1,
                new RagListingInquiryVerifyRequest(1, "inquiry-verify-11", 11L),
                execution.context(), execution.freshness());
        var domain = mock(ListingDomainService.class);
        when(domain.findProspectListing(11L)).thenReturn(listing("ON_SALE", 7L));
        var response = rpc(authority, domain, true)
                .verifyInquiryListingContext(request, sign(request, "42"));
        assertEquals(ListingInquiryVerifyResponse.ACCESSIBLE, response.result());
        assertEquals("inquiry-verify-11", response.requestId());
        assertEquals(11L, response.listingId());
        assertEquals("ON_SALE", response.status());
        assertEquals("7", response.listingVersion());
    }

    @Test
    void nullVersionIsReportedAsZero() throws Exception {
        var authority = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var execution = execution(authority, List.of("listing.read"));
        var request = new RagContextAuthorizedListingInquiryVerifyRequest(1,
                new RagListingInquiryVerifyRequest(1, "inquiry-verify-11", 11L),
                execution.context(), execution.freshness());
        var domain = mock(ListingDomainService.class);
        when(domain.findProspectListing(11L)).thenReturn(listing("ON_SALE", null));
        var response = rpc(authority, domain, true)
                .verifyInquiryListingContext(request, sign(request, "42"));
        assertEquals(ListingInquiryVerifyResponse.ACCESSIBLE, response.result());
        assertEquals("0", response.listingVersion());
    }

    @Test
    void offlineMissingOrDeletedListingsAreNotAccessibleWithoutReasonDetail() throws Exception {
        var authority = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var execution = execution(authority, List.of("listing.read"));
        var request = new RagContextAuthorizedListingInquiryVerifyRequest(1,
                new RagListingInquiryVerifyRequest(1, "inquiry-verify-11", 11L),
                execution.context(), execution.freshness());
        var domain = mock(ListingDomainService.class);
        var service = rpc(authority, domain, true);
        var offline = listing("OFFLINE", 3L);
        when(domain.findProspectListing(11L)).thenReturn(offline);
        var offlineResponse = service.verifyInquiryListingContext(request, sign(request, "42"));
        assertEquals(ListingInquiryVerifyResponse.NOT_ACCESSIBLE, offlineResponse.result());
        assertNull(offlineResponse.listingId());
        assertNull(offlineResponse.status());
        assertNull(offlineResponse.listingVersion());

        when(domain.findProspectListing(11L)).thenReturn(null);
        assertEquals(ListingInquiryVerifyResponse.NOT_ACCESSIBLE,
                service.verifyInquiryListingContext(request, sign(request, "42")).result());

        var deleted = listing("ON_SALE", 3L);
        deleted.setDeleted(1);
        when(domain.findProspectListing(11L)).thenReturn(deleted);
        assertEquals(ListingInquiryVerifyResponse.NOT_ACCESSIBLE,
                service.verifyInquiryListingContext(request, sign(request, "42")).result());
    }

    @Test
    void disabledAuthorizationOrTamperedProofRejectsBeforeSql() throws Exception {
        var authority = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var execution = execution(authority, List.of("listing.read"));
        var request = new RagContextAuthorizedListingInquiryVerifyRequest(1,
                new RagListingInquiryVerifyRequest(1, "inquiry-verify-11", 11L),
                execution.context(), execution.freshness());
        var domain = mock(ListingDomainService.class);
        assertEquals(RagErrorCode.AUTHENTICATION_FAILED, assertThrows(RagException.class,
                () -> rpc(authority, domain, false).verifyInquiryListingContext(request, sign(request, "42"))).code());
        assertEquals(RagErrorCode.AUTHENTICATION_FAILED, assertThrows(RagException.class,
                () -> rpc(authority, domain, true).verifyInquiryListingContext(request, sign(request, "43"))).code());
        var restricted = execution(authority, List.of("customer.match.own"));
        var noListingPermission = new RagContextAuthorizedListingInquiryVerifyRequest(1,
                new RagListingInquiryVerifyRequest(1, "inquiry-verify-11", 11L),
                restricted.context(), restricted.freshness());
        assertEquals(RagErrorCode.FORBIDDEN, assertThrows(RagException.class,
                () -> rpc(authority, domain, true).verifyInquiryListingContext(noListingPermission,
                        sign(noListingPermission, "42"))).code());
        verifyNoInteractions(domain);
    }

    @Test
    void gatewayBoundCustomerAudienceIsAlsoAccepted() throws Exception {
        var authority = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        // 网关入口绑定上下文（受众 customer-service）与 A2A 运行上下文（受众 agent-service）双收。
        var execution = execution(authority, List.of("listing.read"), "customer-service");
        var request = new RagContextAuthorizedListingInquiryVerifyRequest(1,
                new RagListingInquiryVerifyRequest(1, "inquiry-verify-11", 11L),
                execution.context(), execution.freshness());
        var domain = mock(ListingDomainService.class);
        when(domain.findProspectListing(11L)).thenReturn(listing("ON_SALE", 5L));
        var response = rpc(authority, domain, true)
                .verifyInquiryListingContext(request, sign(request, "42"));
        assertEquals(ListingInquiryVerifyResponse.ACCESSIBLE, response.result());
        assertEquals("5", response.listingVersion());
    }

    @Test
    void contractHashEncodingMatchesTheCustomerSideIndependentEncoding() throws Exception {
        var authority = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var execution = execution(authority, List.of("listing.read"));
        var inquiry = new RagContextAuthorizedListingInquiryVerifyRequest(1,
                new RagListingInquiryVerifyRequest(1, "inquiry-verify-11", 11L),
                execution.context(), execution.freshness());
        // 独立复刻 customer 侧 CustomerVerifyContractHash 编码（域分隔 + 长度前缀 + 类型标记），
        // 防止两侧实现漂移（KI-249）。
        assertEquals(independentInquiryHash(inquiry),
                ListingVerifyContractHash.listingInquiryVerifyRequestHash(inquiry));

        var profileAuthority = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var profileExecution = execution(profileAuthority, List.of("customer.read"));
        var profile = new com.bkanent.common.rag.RagContextAuthorizedCustomerProfileVerifyRequest(1,
                new com.bkanent.common.rag.RagCustomerProfileVerifyRequest(1, "owner-verify-55", 55L, "OWNER"),
                profileExecution.context(), profileExecution.freshness());
        assertEquals(independentProfileHash(profile),
                ListingVerifyContractHash.customerProfileVerifyRequestHash(profile));
    }

    private static String independentInquiryHash(RagContextAuthorizedListingInquiryVerifyRequest request)
            throws Exception {
        return independentDigest("rag.context-authorized-listing-inquiry-verify.v1",
                request.request().contractVersion(), request.request().requestId(),
                request.request().listingId(),
                com.bkanent.common.authz.AuthzCanonicalHash.signedContextHash(request.authorizationContext()),
                com.bkanent.common.authz.AuthzCanonicalHash.signedFreshnessHash(request.freshness()));
    }

    private static String independentProfileHash(
            com.bkanent.common.rag.RagContextAuthorizedCustomerProfileVerifyRequest request) throws Exception {
        return independentDigest("rag.context-authorized-customer-profile-verify.v1",
                request.request().contractVersion(), request.request().requestId(),
                request.request().customerId(), request.request().expectedProfileType(),
                com.bkanent.common.authz.AuthzCanonicalHash.signedContextHash(request.authorizationContext()),
                com.bkanent.common.authz.AuthzCanonicalHash.signedFreshnessHash(request.freshness()));
    }

    private static String independentDigest(String domain, Object... fields) throws Exception {
        var bytes = new java.io.ByteArrayOutputStream();
        try (var output = new java.io.DataOutputStream(bytes)) {
            byte[] encoded = domain.getBytes(StandardCharsets.UTF_8);
            output.writeInt(encoded.length);
            output.write(encoded);
            for (Object field : fields) {
                if (field instanceof Integer value) {
                    output.writeByte(2);
                    output.writeInt(value);
                } else if (field instanceof Long value) {
                    output.writeByte(3);
                    output.writeLong(value);
                } else {
                    output.writeByte(1);
                    byte[] text = ((String) field).getBytes(StandardCharsets.UTF_8);
                    output.writeInt(text.length);
                    output.write(text);
                }
            }
        }
        return java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()));
    }
}
