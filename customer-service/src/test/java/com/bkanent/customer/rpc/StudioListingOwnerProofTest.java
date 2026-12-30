package com.bkanent.customer.rpc;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.bkanent.common.authz.*;
import com.bkanent.common.listing.StudioListingApplication.*;
import com.bkanent.common.rag.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.common.serialize.Fastjson2ConstructorSerialization;
import com.bkanent.customer.config.CustomerAuthorizationProperties;
import com.bkanent.customer.config.CustomerProfileVerifyProperties;
import com.bkanent.customer.entity.CustomerEntity;
import com.bkanent.customer.service.CustomerDomainService;
import com.bkanent.customer.service.CustomerHrCaseBusinessFence;
import com.bkanent.customer.service.CustomerIdentityAttestationService;
import org.junit.jupiter.api.Test;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.Instant;
import java.util.*;
import static com.bkanent.common.listing.StudioListingApplication.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 从 Listing 的 typed RPC 进入，用真实 Auth 签名与 Dubbo 编解码验证；只代替数据库源与现场交接围栏。 */
class StudioListingOwnerProofTest {
    private static final String AUTH = "auth-key", KEY = "listing-key", ACTOR = "27", OWN_READ = "customer.read", ALL_READ = "customer.read.all";
    private static final Map<String, Long> ORG = Map.of("COMPANY", 10L, "ORG_STORE", 29L, "BROKER", 41L);
    private static final byte[] SECRET = "isolated-test-fixture-unavailable-in-deployment".getBytes(StandardCharsets.UTF_8);
    private static final String POLICY = "a".repeat(64), REQUEST = "c".repeat(64);
    private final Instant start = Instant.now();
    private final long n = start.getEpochSecond();
    private final KeyPair keys = keys();
    private final CustomerDomainService db = mock(CustomerDomainService.class);
    private final CustomerIdentityAttestationService formal = mock(CustomerIdentityAttestationService.class);
    private final CustomerHrCaseBusinessFence fence = mock(CustomerHrCaseBusinessFence.class);

    private static KeyPair keys() {
        try { return KeyPairGenerator.getInstance("Ed25519").generateKeyPair(); }
        catch (GeneralSecurityException e) { throw new AssertionError(e); }
    }
    private static String nonce(byte fill) {
        byte[] b = new byte[32]; Arrays.fill(b, fill); return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }
    private CustomerProfileVerifyRpcServiceImpl provider(boolean v3, boolean authz) {
        var p = new CustomerProfileVerifyProperties();
        var peer = new CustomerProfileVerifyProperties.TrustedCaller();
        peer.setCallerService(LISTING); peer.setSecret(new String(SECRET, StandardCharsets.UTF_8));
        p.setTrustedCallers(Map.of(KEY, peer));
        var a = new CustomerAuthorizationProperties();
        a.setEnabled(authz); a.setAuthorityPublicKeys(Map.of(AUTH, ServiceIdentityCrypto.encodePublicKey(keys.getPublic())));
        var identity = new CustomerRpcIdentity(p, a); identity.setStudioV3(v3);
        var endpoint = new CustomerProfileVerifyRpcServiceImpl(identity, db);
        endpoint.bindFormalOwners(formal); endpoint.bindHrCaseFence(fence); return endpoint;
    }
    private record Request(OwnerCheck check, Delegation proof) {}
    private Request request(List<String> ingressOps, List<String> delegated, Map<String,Long> ids) {
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot(ACTOR, 1, 1, true, ingressOps, n+47,
                ids, AuthzContract.ALGORITHM, AUTH, null), keys.getPrivate());
        var perm = AuthzCanonicalHash.snapshotHash(snapshot);
        var freshness = AuthzSignature.sign(new AuthzFreshness(ACTOR, 1, 0, AuthorizationStatus.ACTIVE,
                perm, n, n+28, nonce((byte)1), AuthzContract.ALGORITHM, AUTH, null), keys.getPrivate());
        var ctx = AuthzSignature.sign(new AuthorizationContext(ACTOR, 1, 0, perm, ingressOps, AGENT, "entry-1", null,
                null, POLICY, REQUEST, nonce((byte)2), n, n+40, n+45, ids, AuthzContract.ALGORITHM, AUTH, null), keys.getPrivate());
        var ingress = new AuthzResponse(snapshot, ctx, freshness);
        var cmd = new Command("domain-1", "work-5", "run-7",19L, 0L, AuthzCanonicalHash.signedResponseHash(ingress));
        var exec = new ExecutionBinding(AGENT,ACTOR,cmd.runId(),"session-5",delegated,REQUEST,cmd.digest(),POLICY,
                "binding-1",nonce((byte)3),n,n+19,AuthzContract.ALGORITHM);
        var bound = AuthzSignature.sign(new AuthorizationContext(ACTOR,1,0,perm,delegated,AGENT,exec.requestId(),
                exec.runId(),exec.sessionId(),POLICY,AuthzCanonicalHash.executionBindingRequestHash(ingress,exec),exec.nonce(),
                n,n+35,n+45,ids,AuthzContract.ALGORITHM,AUTH,null),keys.getPrivate());
        var grant = issue(cmd,ingress,exec,new AuthzResponse(snapshot,bound,freshness),start,n+18,AUTH,keys.getPrivate());
        return new Request(new OwnerCheck("owner-1",cmd,9), new Delegation(ingress,exec,grant.bound(),grant.issuerProof()));
    }
    private Request own() { return request(List.of(OWN_READ,OPERATION), List.of(OPERATION), ORG); }
    private RagAuthEnvelope outer(OwnerCheck check) { return outer(check, LISTING, ACTOR, check.digest(), n+15); }
    private RagAuthEnvelope outer(OwnerCheck check, String service, String actor, String hash, long end) {
        return RagRequestSigner.sign(new RagAuthEnvelope(1,KEY,CUSTOMER,service,RagOperation.READ,check.requestId(),
                hash,RagActorMode.USER,actor,n,end,null,null),SECRET);
    }
    private OwnerReply run(Request r) { return provider(true,true).verifyStudioListingApplicationOwner(r.check,outer(r.check),r.proof); }
    private CustomerEntity profile(long owner) {
        var row = new CustomerEntity(); row.setId(9L); row.setOwnerUserId(owner); row.setBrokerId(41L);
        row.setDeleted(0); row.setProfileType("OWNER"); row.setIdentityRevision(42L);
        when(db.getOne(any(Wrapper.class))).thenReturn(row); return row;
    }
    private static <T> T wire(T value, Class<T> type) throws IOException, ClassNotFoundException {
        var codec = new Fastjson2ConstructorSerialization(); var buf = new ByteArrayOutputStream();
        var out = codec.serialize(null,buf); out.writeObject(value); out.flushBuffer();
        return codec.deserialize(null,new ByteArrayInputStream(buf.toByteArray())).readObject(type);
    }

    @Test void signedOwnerReplySurvivesActualCodecWithoutCustomerFacts() throws Exception {
        var r = own(); var row = profile(27);
        var result = wire(provider(true,true).verifyStudioListingApplicationOwner(wire(r.check,OwnerCheck.class),
                wire(outer(r.check),RagAuthEnvelope.class),wire(r.proof,Delegation.class)), OwnerReply.class);
        assertTrue(result.verified()); assertEquals(42L,result.ownerIdentityRevision());
        RagRequestSigner.verify(result.proof(),ownerResponseDigest(r.check,true,42L),LISTING,RagOperation.READ,r.check.requestId(),
                null,new RagSigningKey(KEY,CUSTOMER,null,Set.of(RagOperation.READ),SECRET),Instant.now());
        assertEquals(ACTOR,result.proof().actorId()); assertEquals(n+15,result.proof().expiresAtEpochSecond());
        verify(db).assertCurrentProfileRole(row); verify(fence).profile(9L,27L,41L);
        assertFalse(AuthzRequestScope.present());
    }

    @Test void exactBoundCommandCannotBeReplacedEvenWithListingSignature() {
        var r = own(); var c = r.check.command(); var end = provider(true,true);
        for (var changed : List.of(
                new Command("new",c.workId(),c.runId(),19,0,c.authHash()),
                new Command(c.requestId(),"other-work",c.runId(),19,0,c.authHash()),
                new Command(c.requestId(),c.workId(),"other-run",19,0,c.authHash()),
                new Command(c.requestId(),c.workId(),c.runId(),20,0,c.authHash()),
                new Command(c.requestId(),c.workId(),c.runId(),19,1,c.authHash()),
                new Command(c.requestId(),c.workId(),c.runId(),19,0,"f".repeat(64)))) {
            var swapped = new OwnerCheck(r.check.requestId(),changed,9);
            assertThrows(RagException.class,()->end.verifyStudioListingApplicationOwner(swapped,outer(swapped),r.proof));
        }
        assertThrows(RagException.class,()->end.verifyStudioListingApplicationOwner(r.check,outer(r.check),null));
        // 有效 Auth 但未获对本单的独立绑定，或将正确 HMAC 用于其他业主，均不可查档。
        var genericOnly = new Delegation(r.proof.ingress(),r.proof.execution(),r.proof.bound());
        assertThrows(RagException.class,()->end.verifyStudioListingApplicationOwner(r.check,outer(r.check),genericOnly));
        var wrong = new Delegation(r.proof.ingress(),r.proof.execution(),r.proof.ingress(),r.proof.issuerProof());
        assertThrows(RagException.class,()->end.verifyStudioListingApplicationOwner(r.check,outer(r.check),wrong));
        var differentOwner = new OwnerCheck(r.check.requestId(),c,10L);
        assertThrows(RagException.class,()->end.verifyStudioListingApplicationOwner(differentOwner,outer(r.check),r.proof));
        verifyNoInteractions(db,formal,fence);
    }

    @Test void bothTrustedListingAndLiveExactBrokerScopesAreRequiredBeforeStorage() {
        var r = own(); var c = r.check; var end = provider(true,true);
        for (var wrong : List.of(outer(c,AGENT,ACTOR,c.digest(),n+15),outer(c,LISTING,"28",c.digest(),n+15),
                outer(c,LISTING,ACTOR,c.command().digest(),n+15),outer(c,LISTING,ACTOR,c.digest(),n+19)))
            assertThrows(RagException.class,()->end.verifyStudioListingApplicationOwner(c,wrong,r.proof));
        for (var bad : List.of(request(List.of(OPERATION),List.of(OPERATION),ORG),
                request(List.of(OPERATION,OWN_READ),List.of(OWN_READ),ORG),
                request(List.of(OPERATION,OWN_READ),List.of(OPERATION,OWN_READ),ORG),
                request(List.of(OPERATION,OWN_READ),List.of(OPERATION),Map.of("COMPANY",10L,"ORG_STORE",29L)),
                request(List.of(OPERATION,OWN_READ),List.of(OPERATION),Map.of("COMPANY",10L,"BROKER",41L))))
            assertThrows(RagException.class,()->run(bad));
        assertThrows(RagException.class,()->provider(false,true).verifyStudioListingApplicationOwner(c,outer(c),r.proof));
        assertThrows(RagException.class,()->provider(true,false).verifyStudioListingApplicationOwner(c,outer(c),r.proof));
        verifyNoInteractions(db,formal,fence);
    }

    @Test void listingReadSignedBeforeTheSpecificGrantCannotAcquirePermissionRetroactively() {
        var r = own(); var c = r.check; var p = r.proof;
        var issued = start.plusSeconds(2); var current = start.plusSeconds(3);
        var grant = issue(c.command(),p.ingress(),p.execution(),p.bound(),issued,n+18,AUTH,keys.getPrivate());
        var late = new Delegation(p.ingress(),p.execution(),grant.bound(),grant.issuerProof());
        var earlierRead = outer(c);
        try (var wall = mockStatic(Instant.class,CALLS_REAL_METHODS)) {
            wall.when(Instant::now).thenReturn(current);
            assertEquals(RagErrorCode.AUTHENTICATION_FAILED,assertThrows(RagException.class,()->
                    provider(true,true).verifyStudioListingApplicationOwner(c,earlierRead,late)).code());
        }
        verifyNoInteractions(db,formal,fence);
    }

    @Test void crossHandlerRetainsFormalCompanyAndSourceRoleChecks() {
        var other = profile(222);
        assertFalse(run(own()).verified());
        var wide = request(List.of(ALL_READ,OPERATION),List.of(OPERATION),ORG);
        assertFalse(run(wide).verified());
        when(formal.currentFormalOwnerSourceEvidence(9,10)).thenReturn(new CustomerIdentityAttestationService.FormalOwnerSourceEvidence("source",41));
        assertFalse(run(wide).verified());
        when(formal.currentFormalOwnerSourceEvidence(9,10)).thenReturn(new CustomerIdentityAttestationService.FormalOwnerSourceEvidence("source",42));
        assertTrue(run(wide).verified());
        doThrow(new AuthzException(AuthzErrorCode.PERMISSION_DENIED)).when(db).assertCurrentProfileRole(other);
        var rejected = run(wide); assertFalse(rejected.verified()); assertNull(rejected.ownerIdentityRevision());
        assertEquals(ownerResponseDigest(wide.check,false,null),rejected.proof().requestHash());
    }

    @Test void currentManagedOwnerAndRoleAreReadFromH2ThroughTheProductionMapper() throws Exception {
        try (var source = StudioListingOwnerRehearsal.open(AUTH, keys.getPublic(), KEY,
                new String(SECRET,StandardCharsets.UTF_8),9,27,41,42)) {
            var r = own(); var rpc = source.rpc();
            var result = rpc.verifyStudioListingApplicationOwner(r.check,outer(r.check),r.proof);
            assertTrue(result.verified()); assertEquals(42L,result.ownerIdentityRevision());
            source.changeSourceRevision(43L);
            assertEquals(43L,rpc.verifyStudioListingApplicationOwner(r.check,outer(r.check),r.proof).ownerIdentityRevision());
            source.removeSourceRole();
            assertFalse(rpc.verifyStudioListingApplicationOwner(r.check,outer(r.check),r.proof).verified());
        }
    }

    @Test void pendingHandoffOrExpiryDuringReadNeverProducesAffirmativeReceipt() {
        profile(27); var r = own();
        doThrow(new AuthzException(AuthzErrorCode.PERMISSION_DENIED)).when(fence).profile(9L,27L,41L);
        assertEquals(RagErrorCode.DEPENDENCY_UNAVAILABLE,assertThrows(RagException.class,()->run(r)).code());
        reset(fence);
        var wall = new java.util.concurrent.atomic.AtomicReference<>(start);
        var expired = Instant.ofEpochSecond(n+15);
        doAnswer(invocation->{wall.set(expired);return false;}).when(fence).profile(9L,27L,41L);
        try (var mockTime = mockStatic(Instant.class,CALLS_REAL_METHODS)) {
            mockTime.when(Instant::now).thenAnswer(invocation->wall.get());
            assertEquals(RagErrorCode.AUTHENTICATION_EXPIRED,assertThrows(RagException.class,()->run(r)).code());
        }
    }
}
