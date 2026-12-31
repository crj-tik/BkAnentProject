package com.bkanent.rag.security;

import com.bkanent.common.rag.*;
import com.bkanent.common.authz.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.common.rpc.RagPrincipalRpcService;
import com.bkanent.rag.config.*;
import com.bkanent.rag.rerank.RerankProfile;
import com.bkanent.rag.storage.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class RagAccessControlTest {
    private static final Instant NOW = Instant.parse("2026-10-12T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final String CALLER_SECRET = "C".repeat(32), OWNER_SECRET = "O".repeat(32), LISTING_SECRET = "L".repeat(32), AUTH_SECRET = "A".repeat(32), RESPONSE_SECRET = "R".repeat(32);
    private static final KeyPair AUTHZ_KEY_PAIR = authzKeyPair();
    private static final Map<String, String> AUTHZ_PUBLIC_KEYS = Map.of("auth-service-current",
            ServiceIdentityCrypto.encodePublicKey(AUTHZ_KEY_PAIR.getPublic()));
    private final RagCredentialContext credentials = new RagCredentialContext("verified-access-token");
    private final AtomicInteger authCalls = new AtomicInteger();
    private String responseAudience = "rag-service";
    private String responseActor = "7";
    private String responseSecret = RESPONSE_SECRET;
    private boolean inactive = false;
    private boolean inactiveRole = false;
    private RagPrincipalRpcService principalResolver;
    private final RagSecurityProperties properties = new RagSecurityProperties(Map.of(
            "consumer-current", new RagSecurityProperties.TrustedKey("agent-service", null, EnumSet.allOf(RagOperation.class), CALLER_SECRET),
            "owner-current", new RagSecurityProperties.TrustedKey("memory-service", "memory", EnumSet.allOf(RagOperation.class), OWNER_SECRET)),
            "rag-current", AUTH_SECRET, "auth-response", RESPONSE_SECRET);

    private RagAccessControl access(String id, String role, boolean signedResponse) {
        return access(space(id), role, signedResponse);
    }
    private RagAccessControl access(RagSpaceDefinition definition, String role, boolean signedResponse) {
        boolean admin = "ADMIN".equals(role);
        List<String> roles = inactiveRole || "DISALLOWED".equals(role) ? List.of() : List.of(role);
        List<String> permissions = inactiveRole ? List.of() : rolePermissions(role);
        return versionedAccess(definition, role, admin, roles, permissions, signedResponse);
    }
    private RagAuthEnvelope envelope(Object request, RagOperation operation, String requestId, RagActorMode actorMode, String key) {
        return envelope(request, operation, requestId, actorMode, key, credentials);
    }
    private RagAuthEnvelope envelope(Object request, RagOperation operation, String requestId, RagActorMode actorMode,
                                    String key, RagCredentialContext requestCredentials) {
        boolean owner = key.equals("owner-current");
        boolean listing = key.equals("listing-current");
        String secret = owner ? OWNER_SECRET : listing ? LISTING_SECRET : CALLER_SECRET;
        return RagRequestSigner.sign(new RagAuthEnvelope(1, key, "rag-service", owner ? "memory-service" : "agent-service", operation,
                requestId, RagCanonicalHash.requestHash(request), actorMode, actorMode == RagActorMode.USER ? "7" : owner ? "memory-service" : "agent-service",
                NOW.getEpochSecond(), NOW.plusSeconds(60).getEpochSecond(), actorMode == RagActorMode.USER ? RagCanonicalHash.credentialDigest(requestCredentials) : null, null),
                RagSecurityProperties.bytes(secret));
    }
    private RagAuthorizationScope scope(RagSearchRequest request, String owner, List<String> resources, Boolean active, String key) {
        boolean ownerKey = key.equals("owner-current");
        String caller = ownerKey ? "memory-service" : key.equals("listing-current") ? "listing-master-service" : "agent-service";
        String ownerDomain = "listing.knowledge".equals(request.spaceId()) ? "listing"
                : "supervisor.knowledge".equals(request.spaceId()) ? "agent-service" : "memory";
        String permission = searchPermission(request.spaceId());
        List<String> granted = inactiveRole || permission == null ? List.of() : List.of(permission);
        return versionedScope(request, key, caller, ownerDomain, owner, active, false, false, permission,
                "BROKER", inactiveRole ? List.of() : List.of("BROKER"), granted, resources, !inactive, 60);
    }

    private RagAuthorizationScope legacyScope(RagSearchRequest request, String owner, List<String> resources,
            Boolean active, String key) {
        boolean ownerKey = key.equals("owner-current");
        String caller = ownerKey ? "memory-service" : "agent-service";
        String secret = ownerKey ? OWNER_SECRET : CALLER_SECRET;
        return RagScopeSigner.sign(new RagAuthorizationScope(1, key, caller, "memory", request.spaceId(), "7",
                RagOperation.SEARCH, RagCanonicalHash.requestHash(request), "policy-v1", NOW.getEpochSecond(),
                NOW.plusSeconds(60).getEpochSecond(), owner, resources, active, null), RagSecurityProperties.bytes(secret));
    }

    private static List<String> rolePermissions(String role) {
        if ("ADMIN".equals(role)) return List.of("listing.read", "listing.read.all", "memory.search",
                "memory.constraint.read", "memory.constraint.manage", "rag.space.manage");
        if ("BROKER".equals(role)) return List.of("listing.read", "memory.search", "memory.constraint.read");
        if ("MANAGER".equals(role)) return List.of("listing.read");
        return List.of();
    }

    private static String searchPermission(String spaceId) {
        return switch (spaceId) {
            case "listing.knowledge" -> "listing.read";
            case "memory.preference" -> "memory.search";
            case "memory.constraint" -> "memory.constraint.read";
            case "supervisor.knowledge" -> "agent.rag.search";
            default -> null;
        };
    }

    @Test void preferenceScopeGetsOwnerAndActiveFilters() {
        RagSearchRequest request = RagSearchRequest.defaults("req", "memory.preference", "deployment");
        List<RagFilter> mandatory = access(request.spaceId(), "BROKER", true).search(request,
                envelope(request, RagOperation.SEARCH, "req", RagActorMode.USER, "consumer-current"), credentials,
                scope(request, "7", List.of(), true, "owner-current"));
        assertThat(mandatory).containsExactly(new RagFilter("userId", RagFilterOperator.EQ, RagValue.string("7")),
                new RagFilter("active", RagFilterOperator.EQ, RagValue.bool(true)));
        assertThat(authCalls.get()).isZero();
    }
    @Test void preferenceCrossUserScopeFails() {
        RagSearchRequest request = RagSearchRequest.defaults("req", "memory.preference", "query");
        denied(() -> access(request.spaceId(), "BROKER", true).search(request,
                envelope(request, RagOperation.SEARCH, "req", RagActorMode.USER, "consumer-current"), credentials,
                scope(request, "8", List.of(), true, "owner-current")), RagErrorCode.FORBIDDEN);
    }
    @Test void consumerCannotSignOwnerAuthority() {
        RagSearchRequest request = RagSearchRequest.defaults("req", "memory.preference", "query");
        denied(() -> access(request.spaceId(), "BROKER", true).search(request,
                envelope(request, RagOperation.SEARCH, "req", RagActorMode.USER, "consumer-current"), credentials,
                scope(request, "7", List.of(), true, "consumer-current")), RagErrorCode.FORBIDDEN);
    }
    @Test void missingAuthAttestationFailsClosed() {
        var request = new RagInspectRequest(1, "req", "memory.preference");
        denied(() -> access(request.spaceId(), "ADMIN", false).admin(request, request.spaceId(), request.requestId(),
                RagOperation.INSPECT, envelope(request, RagOperation.INSPECT, "req", RagActorMode.USER,
                        "consumer-current"), credentials), RagErrorCode.AUTHENTICATION_FAILED);
    }
    @Test void forgedAuthResponseAudienceActorAndSignatureAreRejected() {
        RagSearchRequest request = RagSearchRequest.defaults("req", "memory.preference", "query");
        var access = access(request.spaceId(), "BROKER", true);
        var signed = envelope(request, RagOperation.SEARCH, "req", RagActorMode.USER, "consumer-current");
        responseAudience = "listing-master-service";
        denied(() -> access.search(request, signed, credentials, scope(request, "7", List.of(), true, "owner-current")), RagErrorCode.AUTHENTICATION_FAILED);
        responseAudience = "rag-service"; responseActor = "8";
        denied(() -> access.search(request, signed, credentials, scope(request, "7", List.of(), true, "owner-current")), RagErrorCode.AUTHENTICATION_FAILED);
        responseActor = "7"; responseSecret = "forged-secret".repeat(4);
        denied(() -> access.search(request, signed, credentials, scope(request, "7", List.of(), true, "owner-current")), RagErrorCode.AUTHENTICATION_FAILED);
    }
    @Test void inactiveAccountCannotAcquireRoleAuthority() {
        inactive = true;
        RagSearchRequest request = RagSearchRequest.defaults("req", "memory.preference", "query");
        denied(() -> access(request.spaceId(), "BROKER", true).search(request,
                envelope(request, RagOperation.SEARCH, "req", RagActorMode.USER, "consumer-current"), credentials,
                scope(request, "7", List.of(), true, "owner-current")), RagErrorCode.AUTHENTICATION_FAILED);
    }
    @Test void expiredRequestNeverCallsAuth() {
        RagSearchRequest request = RagSearchRequest.defaults("req", "memory.preference", "query");
        RagAuthEnvelope expired = RagRequestSigner.sign(new RagAuthEnvelope(1, "consumer-current", "rag-service", "agent-service", RagOperation.SEARCH,
                "req", RagCanonicalHash.requestHash(request), RagActorMode.USER, "7", NOW.minusSeconds(60).getEpochSecond(), NOW.getEpochSecond(),
                RagCanonicalHash.credentialDigest(credentials), null), RagSecurityProperties.bytes(CALLER_SECRET));
        denied(() -> access(request.spaceId(), "BROKER", true).search(request, expired, credentials, null), RagErrorCode.AUTHENTICATION_EXPIRED);
        assertThat(authCalls.get()).isZero();
    }
    @Test void versionedSearchRequiresExplicitPermission() {
        RagSearchRequest request = RagSearchRequest.defaults("req", "memory.constraint", "query");
        var noPermission = versionedScope(request, "owner-current", "memory-service", "memory", null,
                true, false, false, "memory.constraint.read", "BROKER", List.of("BROKER"), List.of());
        var noPermissionAccess = versionedAccess(space(request.spaceId()), "BROKER", false,
                List.of("BROKER"), List.of());
        denied(() -> noPermissionAccess.search(request,
                envelope(request, RagOperation.SEARCH, "req", RagActorMode.USER, "consumer-current", null), null,
                noPermission), RagErrorCode.FORBIDDEN);
    }
    @Test void serviceSearchRejectedBeforeAuthAndBackend() {
        RagSearchRequest request = RagSearchRequest.defaults("req", "memory.preference", "query");
        denied(() -> access(request.spaceId(), "BROKER", true).search(request,
                envelope(request, RagOperation.SEARCH, "req", RagActorMode.SERVICE, "owner-current"), null, null), RagErrorCode.FORBIDDEN);
        assertThat(authCalls.get()).isZero();
    }
    @Test void requestTamperAndCredentialTamperRejectedBeforeAuth() {
        RagSearchRequest request = RagSearchRequest.defaults("req", "memory.preference", "query");
        var access = access(request.spaceId(), "BROKER", true);
        var signed = envelope(request, RagOperation.SEARCH, "req", RagActorMode.USER, "consumer-current");
        denied(() -> access.search(RagSearchRequest.defaults("req", request.spaceId(), "tampered"), signed, credentials, null), RagErrorCode.AUTHENTICATION_FAILED);
        denied(() -> access.search(request, signed, new RagCredentialContext("another-token"), null), RagErrorCode.AUTHENTICATION_FAILED);
        assertThat(authCalls.get()).isZero();
    }
    @Test void emptyListingScopeNeverMeansUnrestricted() {
        RagSearchRequest request = RagSearchRequest.defaults("req", "listing.knowledge", "query");
        denied(() -> access(request.spaceId(), "BROKER", true).search(request,
                envelope(request, RagOperation.SEARCH, "req", RagActorMode.USER, "consumer-current"), credentials,
                scope(request, null, List.of(), true, "owner-current")), RagErrorCode.FORBIDDEN);
    }
    @Test void constraintRequiresExplicitActiveScope() {
        RagSearchRequest request = RagSearchRequest.defaults("req", "memory.constraint", "query");
        denied(() -> access(request.spaceId(), "BROKER", true).search(request,
                envelope(request, RagOperation.SEARCH, "req", RagActorMode.USER, "consumer-current"), credentials,
                scope(request, null, List.of(), false, "owner-current")), RagErrorCode.FORBIDDEN);
    }
    @Test void sharedConstraintNeedsActiveAuthorityAndRoleNotInventedUserIdField() {
        RagSearchRequest request = RagSearchRequest.defaults("req", "memory.constraint", "query");
        assertThat(access(request.spaceId(), "BROKER", true).search(request,
                envelope(request, RagOperation.SEARCH, "req", RagActorMode.USER, "consumer-current"), credentials,
                scope(request, null, List.of(), true, "owner-current")))
                .containsExactly(new RagFilter("active", RagFilterOperator.EQ, RagValue.bool(true)));
    }
    @Test void statusAndSubmitRequireOwnerDomainEvenWhenConsumerClaimsAllowedOperation() {
        var access = access("memory.preference", "BROKER", true);
        var status = new RagStatusRequest(1, "req", "memory.preference", "event", null);
        denied(() -> access.status(status, envelope(status, RagOperation.GET_STATUS, "req", RagActorMode.SERVICE, "consumer-current")), RagErrorCode.FORBIDDEN);
        access.status(status, envelope(status, RagOperation.GET_STATUS, "req", RagActorMode.SERVICE, "owner-current"));
    }
    @Test void adminUserNeedsResolvedAdminRole() {
        var request = new RagInspectRequest(1, "req", "memory.preference");
        denied(() -> access(request.spaceId(), "BROKER", true).admin(request, request.spaceId(), request.requestId(), RagOperation.INSPECT,
                envelope(request, RagOperation.INSPECT, "req", RagActorMode.USER, "consumer-current"), credentials), RagErrorCode.FORBIDDEN);
        access(request.spaceId(), "ADMIN", true).admin(request, request.spaceId(), request.requestId(), RagOperation.INSPECT,
                envelope(request, RagOperation.INSPECT, "req", RagActorMode.USER, "consumer-current"), credentials);
    }
    @Test void domainServiceWriterCannotUpgradeToAnyManagementOperation() {
        var inspect = new RagInspectRequest(1, "req", "memory.preference");
        var provision = new RagProvisionRequest(1, "req", "memory.preference", "schema-v1", 3);
        var replay = new RagReplayRequest(1, "req", "memory.preference", "event", null);
        var access = access(inspect.spaceId(), "ADMIN", true);
        Map<RagOperation, Object> requests = Map.of(RagOperation.INSPECT, inspect, RagOperation.PROVISION, provision, RagOperation.REPLAY, replay);
        requests.forEach((operation, request) -> denied(() -> access.admin(request, inspect.spaceId(), "req", operation,
                envelope(request, operation, "req", RagActorMode.SERVICE, "owner-current"), null), RagErrorCode.FORBIDDEN));
        assertThat(authCalls.get()).isZero();
        // 管理权限来自 Auth 的版本化授权，不由服务身份或旧角色名推导。
        requests.forEach((operation, request) -> access.admin(request, inspect.spaceId(), "req", operation,
                envelope(request, operation, "req", RagActorMode.USER, "owner-current"), credentials));
        assertThat(authCalls.get()).isEqualTo(3);
    }
    @Test void explicitManagementPermissionDoesNotDependOnLegacyRoleLists() {
        var original = space("memory.preference");
        var noAdmins = new RagSpaceDefinition(original.spaceId(), original.ownerDomain(), original.policyVersion(), original.schemaVersion(),
                original.elasticsearchIndex(), original.vectorSchema(), original.fields(), original.returnFields(), original.searchRoles(), Set.of(),
                original.allowedClients(), original.limits(), original.rerankProfile());
        var request = new RagInspectRequest(1, "req", original.spaceId());
        access(noAdmins, "ADMIN", true).admin(request, request.spaceId(), request.requestId(), RagOperation.INSPECT,
                envelope(request, RagOperation.INSPECT, "req", RagActorMode.USER, "owner-current"), credentials);
        assertThat(authCalls.get()).isEqualTo(1);
    }
    @Test void unknownKeyAndNoPoliciesCannotFallback() {
        var request = RagSearchRequest.defaults("req", "memory.preference", "query");
        var empty = new RagSecurityProperties(null, null, null, null, null);
        var access = new RagAccessControl(new ManagedRagSpaceRegistry(new RagProperties(Map.of(request.spaceId(), space(request.spaceId()))), List::of, CLOCK), empty, () -> null, CLOCK);
        denied(() -> access.search(request, envelope(request, RagOperation.SEARCH, "req", RagActorMode.USER, "consumer-current"), credentials, null), RagErrorCode.AUTHENTICATION_FAILED);
    }
    private RagAccessControl listingAccess(String role) {
        var original = space("listing.knowledge");
        var definition = new RagSpaceDefinition(original.spaceId(), "listing", "listing-v2", original.schemaVersion(),
                original.elasticsearchIndex(), original.vectorSchema(), original.fields(), original.returnFields(),
                Set.of("ADMIN", "BROKER", "MANAGER"), Set.of("ADMIN", "MANAGER"),
                Map.of("agent-service", EnumSet.allOf(RagOperation.class),
                        "listing-master-service", EnumSet.allOf(RagOperation.class)), original.limits(), original.rerankProfile());
        var listingKey = new RagSecurityProperties.TrustedKey("listing-master-service", "listing",
                EnumSet.allOf(RagOperation.class), LISTING_SECRET);
        var configured = new RagSecurityProperties(Map.of(
                "consumer-current", properties.trustedKeys().get("consumer-current"),
                "listing-current", listingKey), "rag-current", AUTH_SECRET, "auth-response", RESPONSE_SECRET);
        access(definition, role, true);
        RagPrincipalRpcService resolver = principalResolver;
        return new RagAccessControl(new ManagedRagSpaceRegistry(new RagProperties(Map.of(definition.spaceId(), definition)),
                List::of, CLOCK), configured, () -> resolver, CLOCK);
    }
    private RagAuthorizationScope listingScope(RagSearchRequest request, String role, boolean businessWide, Boolean active) {
        boolean admin = "ADMIN".equals(role);
        String permission = admin && businessWide ? "listing.read.all" : "listing.read";
        return versionedScope(request, "listing-current", "listing-master-service", "listing", null, active,
                businessWide, admin, permission, role, List.of(role), List.of(permission));
    }

    private RagAccessControl versionedAccess(RagSpaceDefinition definition, String roleCode, boolean admin,
            List<String> roles, List<String> permissions) {
        return versionedAccess(definition, roleCode, admin, roles, permissions, true);
    }

    private RagAccessControl versionedAccess(RagSpaceDefinition definition, String roleCode, boolean admin,
            List<String> roles, List<String> permissions, boolean signedResponse) {
        var configured = new RagSecurityProperties(Map.of(
                "consumer-current", new RagSecurityProperties.TrustedKey("agent-service", "agent-service",
                        EnumSet.allOf(RagOperation.class), CALLER_SECRET),
                "owner-current", new RagSecurityProperties.TrustedKey("memory-service", "memory",
                        EnumSet.allOf(RagOperation.class), OWNER_SECRET),
                "listing-current", new RagSecurityProperties.TrustedKey("listing-master-service", "listing-master-service",
                        EnumSet.allOf(RagOperation.class), LISTING_SECRET)),
                "rag-current", AUTH_SECRET, "auth-response", RESPONSE_SECRET, AUTHZ_PUBLIC_KEYS);
        var registry = new ManagedRagSpaceRegistry(new RagProperties(Map.of(definition.spaceId(), definition)), List::of, CLOCK);
        RagPrincipalRpcService auth = (credential, request) -> {
            authCalls.incrementAndGet();
            String digest = RagCanonicalHash.credentialDigest(credential);
            RagRequestSigner.verify(request, digest, "auth-service", RagOperation.RESOLVE_PRINCIPAL,
                    request.requestId(), credential, new RagSigningKey("rag-current", "rag-service", null,
                            Set.of(RagOperation.RESOLVE_PRINCIPAL), RagSecurityProperties.bytes(AUTH_SECRET)), NOW);
            var facts = new AuthRagPrincipal(7L, roleCode, !inactive, !roles.isEmpty(), NOW.plusSeconds(300).getEpochSecond(),
                    AuthRagPrincipal.VERSIONED_AUTHORIZATION_VERSION, 17, 4, admin, roles, permissions, null);
            var proof = RagRequestSigner.sign(new RagAuthEnvelope(1, "auth-response", "rag-service", "auth-service",
                    RagOperation.RESOLVE_PRINCIPAL_RESPONSE, request.requestId(), RagCanonicalHash.principalHash(facts),
                    RagActorMode.USER, "7", NOW.getEpochSecond(), NOW.plusSeconds(60).getEpochSecond(), digest, null),
                    RagSecurityProperties.bytes(RESPONSE_SECRET));
            return signedResponse ? facts.withAttestation(proof) : facts;
        };
        principalResolver = auth;
        return new RagAccessControl(registry, configured, () -> auth, CLOCK);
    }

    private RagAuthorizationScope versionedScope(RagSearchRequest request, String keyId, String caller, String ownerDomain,
            String owner, Boolean activeOnly, boolean businessWide, boolean businessAdmin, String operationCode,
            String roleCode, List<String> roles, List<String> permissions) {
        return versionedScope(request, keyId, caller, ownerDomain, owner, activeOnly, businessWide, businessAdmin,
                operationCode, roleCode, roles, permissions, List.of(), true, 60);
    }

    private RagAuthorizationScope versionedScope(RagSearchRequest request, String keyId, String caller, String ownerDomain,
            String owner, Boolean activeOnly, boolean businessWide, boolean businessAdmin, String operationCode,
            String roleCode, List<String> roles, List<String> permissions, List<String> resources,
            boolean accountActive, long ttlSeconds) {
        var facts = new AuthRagPrincipal(7L, roleCode, accountActive, !roles.isEmpty(), NOW.plusSeconds(300).getEpochSecond(),
                AuthRagPrincipal.VERSIONED_AUTHORIZATION_VERSION, 17, 4, businessAdmin, roles, permissions, null);
        String expectedAudience = "listing.knowledge".equals(request.spaceId()) ? "listing-master-service" : "memory-service";
        String attestationAudience = "rag-service".equals(responseAudience) ? expectedAudience : responseAudience;
        var attestation = RagRequestSigner.sign(new RagAuthEnvelope(1, "auth-response", attestationAudience,
                "auth-service", RagOperation.RESOLVE_PRINCIPAL_RESPONSE, request.requestId(),
                RagCanonicalHash.principalHash(facts), RagActorMode.USER, responseActor, NOW.getEpochSecond(),
                NOW.plusSeconds(60).getEpochSecond(), "test-credential-digest", null), RagSecurityProperties.bytes(responseSecret));
        facts = facts.withAttestation(attestation);
        String ownerSecret = "listing-current".equals(keyId) ? LISTING_SECRET
                : "owner-current".equals(keyId) ? OWNER_SECRET : CALLER_SECRET;
        String policyVersion = "listing.knowledge".equals(request.spaceId()) ? "listing-v2" : "policy-v1";
        return RagScopeSigner.sign(new RagAuthorizationScope(1, keyId, caller, ownerDomain, request.spaceId(), "7",
                RagOperation.SEARCH, RagCanonicalHash.requestHash(request), policyVersion, NOW.getEpochSecond(),
                NOW.plusSeconds(ttlSeconds).getEpochSecond(), owner, resources, activeOnly, businessWide,
                AuthRagPrincipal.VERSIONED_AUTHORIZATION_VERSION, 17, 4, businessAdmin, operationCode,
                facts, null, null), RagSecurityProperties.bytes(ownerSecret));
    }

    private RagAuthorizationScope contextScope(RagSearchRequest request, String actor, boolean admin,
            String operationCode, AuthzResponse response) {
        return RagScopeSigner.sign(new RagAuthorizationScope(1, "consumer-current", "agent-service", "agent-service",
                request.spaceId(), actor, RagOperation.SEARCH, RagCanonicalHash.requestHash(request), "policy-v1",
                NOW.getEpochSecond(), NOW.plusSeconds(60).getEpochSecond(), actor, List.of(), true, false,
                AuthRagPrincipal.VERSIONED_AUTHORIZATION_VERSION, response.context().permissionRevision(),
                response.context().credentialEpoch(), admin, operationCode, null, response, null),
                RagSecurityProperties.bytes(CALLER_SECRET));
    }

    private static AuthzResponse authzResponse(boolean admin, List<String> permissions, List<String> allowedOperations) {
        return authzResponse(admin, permissions, allowedOperations, "agent-service", "run-1", "session-1");
    }

    private static AuthzResponse authzResponse(boolean admin, List<String> permissions, List<String> allowedOperations,
                                               String audience, String runId, String sessionId) {
        var unsignedSnapshot = new AuthorizationSnapshot("7", 17, 1, admin, permissions, null,
                AuthzContract.ALGORITHM, "auth-service-current", null);
        var snapshot = AuthzSignature.sign(unsignedSnapshot, AUTHZ_KEY_PAIR.getPrivate());
        String hash = AuthzCanonicalHash.snapshotHash(snapshot);
        var context = AuthzSignature.sign(new AuthorizationContext("7", 17, 4, hash, allowedOperations,
                audience, "ingress-req", runId, sessionId, "b".repeat(64), "a".repeat(64),
                nonce((byte) 0), NOW.getEpochSecond(), NOW.plusSeconds(60).getEpochSecond(),
                NOW.plusSeconds(300).getEpochSecond(), AuthzContract.ALGORITHM, "auth-service-current", null),
                AUTHZ_KEY_PAIR.getPrivate());
        var freshness = AuthzSignature.sign(new AuthzFreshness("7", 17, 4, AuthorizationStatus.ACTIVE,
                hash, NOW.getEpochSecond(), NOW.plusSeconds(30).getEpochSecond(), nonce((byte) 1),
                AuthzContract.ALGORITHM, "auth-service-current", null), AUTHZ_KEY_PAIR.getPrivate());
        return new AuthzResponse(snapshot, context, freshness);
    }

    private static KeyPair authzKeyPair() {
        try { return KeyPairGenerator.getInstance("Ed25519").generateKeyPair(); }
        catch (java.security.GeneralSecurityException error) { throw new ExceptionInInitializerError(error); }
    }

    private static String nonce(byte value) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, value);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    @Test void versionedNoRoleAdministratorCanManageWithExactPermission() {
        var definition = space("memory.preference");
        var access = versionedAccess(definition, null, true, List.of(), List.of("rag.space.manage"));
        var request = new RagInspectRequest(1, "req", definition.spaceId());
        access.admin(request, request.spaceId(), request.requestId(), RagOperation.INSPECT,
                envelope(request, RagOperation.INSPECT, "req", RagActorMode.USER, "owner-current"), credentials);
        assertThat(authCalls.get()).isEqualTo(1);
    }

    @Test void versionedOrdinaryListingRequiresAndReceivesOnSaleScope() {
        var base = space("listing.knowledge");
        var listing = new RagSpaceDefinition(base.spaceId(), "listing-master-service", "listing-v2", base.schemaVersion(),
                base.elasticsearchIndex(), base.vectorSchema(), base.fields(), base.returnFields(), Set.of(), Set.of(),
                Map.of("agent-service", EnumSet.allOf(RagOperation.class),
                        "listing-master-service", EnumSet.allOf(RagOperation.class)), base.limits(), base.rerankProfile());
        var access = versionedAccess(listing, "BROKER", false, List.of("BROKER", "SALES"), List.of("listing.read"));
        var request = RagSearchRequest.defaults("req", "listing.knowledge", "query");
        var userScope = versionedScope(request, "listing-current", "listing-master-service", "listing-master-service",
                null, true, true, false, "listing.read", "BROKER", List.of("BROKER", "SALES"), List.of("listing.read"));
        assertThat(access.search(request, envelope(request, RagOperation.SEARCH, "req", RagActorMode.USER,
                "consumer-current", null), null, userScope))
                .containsExactly(new RagFilter("active", RagFilterOperator.EQ, RagValue.bool(true)));
        var inactiveListingScope = versionedScope(request, "listing-current", "listing-master-service", "listing-master-service",
                null, false, true, false, "listing.read", "BROKER", List.of("BROKER", "SALES"), List.of("listing.read"));
        denied(() -> access.search(request, envelope(request, RagOperation.SEARCH, "req", RagActorMode.USER,
                "consumer-current", null), null, inactiveListingScope), RagErrorCode.FORBIDDEN);
    }

    @Test void versionedBusinessAdministratorNeedsExplicitAllListingsPermission() {
        var base = space("listing.knowledge");
        var listing = new RagSpaceDefinition(base.spaceId(), "listing-master-service", "listing-v2", base.schemaVersion(),
                base.elasticsearchIndex(), base.vectorSchema(), base.fields(), base.returnFields(), Set.of(), Set.of(),
                Map.of("agent-service", EnumSet.allOf(RagOperation.class),
                        "listing-master-service", EnumSet.allOf(RagOperation.class)), base.limits(), base.rerankProfile());
        var access = versionedAccess(listing, null, true, List.of(), List.of("listing.read.all"));
        var request = RagSearchRequest.defaults("req", "listing.knowledge", "query");
        var adminScope = versionedScope(request, "listing-current", "listing-master-service", "listing-master-service",
                null, false, true, true, "listing.read.all", null, List.of(), List.of("listing.read.all"));
        assertThat(access.search(request, envelope(request, RagOperation.SEARCH, "req", RagActorMode.USER,
                "consumer-current", null), null, adminScope))
                .containsExactly(new RagFilter("active", RagFilterOperator.EQ, RagValue.bool(true)));

        var weakerScope = versionedScope(request, "listing-current", "listing-master-service", "listing-master-service",
                null, false, true, true, "listing.read", null, List.of(), List.of("listing.read.all"));
        denied(() -> access.search(request, envelope(request, RagOperation.SEARCH, "req", RagActorMode.USER,
                "consumer-current", null), null, weakerScope), RagErrorCode.FORBIDDEN);
    }

    @Test void directListingRequestContextIsVerifiedLocallyWithoutRunIdentifiers() {
        var base = space("listing.knowledge");
        var listing = new RagSpaceDefinition(base.spaceId(), "listing-master-service", "listing-v2", base.schemaVersion(),
                base.elasticsearchIndex(), base.vectorSchema(), base.fields(), base.returnFields(), Set.of(), Set.of(),
                Map.of("agent-service", EnumSet.allOf(RagOperation.class),
                        "listing-master-service", EnumSet.allOf(RagOperation.class)), base.limits(), base.rerankProfile());
        var access = versionedAccess(listing, "BROKER", false, List.of("BROKER"), List.of("listing.read"));
        var request = RagSearchRequest.defaults("req", "listing.knowledge", "query");
        var response = authzResponse(false, List.of("listing.read"), List.of("listing.read"),
                "listing-master-service", null, null);
        long now = NOW.getEpochSecond();
        var scope = RagScopeSigner.sign(new RagAuthorizationScope(1, "listing-current", "listing-master-service",
                "listing-master-service", "listing.knowledge", "7", RagOperation.SEARCH,
                RagCanonicalHash.requestHash(request), "listing-v2", now, now + 60, null, List.of(), true,
                true, AuthRagPrincipal.VERSIONED_AUTHORIZATION_VERSION, 17, 4, false, "listing.read",
                null, response, null), RagSecurityProperties.bytes(LISTING_SECRET));
        var envelope = RagRequestSigner.sign(new RagAuthEnvelope(1, "listing-current", "rag-service",
                "listing-master-service", RagOperation.SEARCH, request.requestId(), RagCanonicalHash.requestHash(request),
                RagActorMode.USER, "7", now, now + 60, null, null), RagSecurityProperties.bytes(LISTING_SECRET));

        assertThat(access.search(request, envelope, null, scope))
                .containsExactly(new RagFilter("active", RagFilterOperator.EQ, RagValue.bool(true)));
        assertThat(authCalls.get()).isZero();
    }

    @Test void versionedAdministratorStillCannotSearchAnotherUsersPersonalMemory() {
        var access = versionedAccess(space("memory.preference"), null, true, List.of(),
                List.of("memory.search", "rag.space.manage"));
        var request = RagSearchRequest.defaults("req", "memory.preference", "query");
        var crossOwner = versionedScope(request, "owner-current", "memory-service", "memory", "8",
                true, false, true, "memory.search", null, List.of(), List.of("memory.search", "rag.space.manage"));
        denied(() -> access.search(request, envelope(request, RagOperation.SEARCH, "req", RagActorMode.USER,
                "consumer-current", null), null, crossOwner), RagErrorCode.FORBIDDEN);
    }

    @Test void boundRunContextIsLocallyVerifiedWithoutAuthRpcOrBearerForwarding() {
        var base = space("supervisor.knowledge");
        var fields = Map.of("ownerId", new RagSpaceDefinition.FilterField(RagValueType.STRING,
                        Set.of(RagFilterOperator.EQ), true),
                "active", new RagSpaceDefinition.FilterField(RagValueType.BOOLEAN, Set.of(RagFilterOperator.EQ), true));
        var definition = new RagSpaceDefinition(base.spaceId(), "agent-service", "policy-v1", base.schemaVersion(),
                base.elasticsearchIndex(), base.vectorSchema(), fields, Set.of("ownerId", "active"), Set.of(), Set.of(),
                Map.of("agent-service", EnumSet.allOf(RagOperation.class)), base.limits(), base.rerankProfile());
        var access = versionedAccess(definition, null, false, List.of(), List.of("agent.rag.search"));
        var authz = authzResponse(false, List.of("agent.rag.search"), List.of("agent.rag.search"));
        for (int i = 0; i < 4; i++) {
            var request = RagSearchRequest.defaults("run-req-" + i, "supervisor.knowledge", "query");
            var envelope = envelope(request, RagOperation.SEARCH, request.requestId(), RagActorMode.USER,
                    "consumer-current", null);
            var scope = contextScope(request, "7", false, "agent.rag.search", authz);
            assertThat(access.search(request, envelope, null, scope))
                    .containsExactly(new RagFilter("ownerId", RagFilterOperator.EQ, RagValue.string("7")),
                            new RagFilter("active", RagFilterOperator.EQ, RagValue.bool(true)));
        }
        assertThat(authCalls.get()).isZero();
    }

    @Test void forgedBusinessAdminInSignedScopeCannotOverrideAuthSnapshot() {
        var base = space("supervisor.knowledge");
        var fields = Map.of("ownerId", new RagSpaceDefinition.FilterField(RagValueType.STRING,
                        Set.of(RagFilterOperator.EQ), true),
                "active", new RagSpaceDefinition.FilterField(RagValueType.BOOLEAN, Set.of(RagFilterOperator.EQ), true));
        var definition = new RagSpaceDefinition(base.spaceId(), "agent-service", "policy-v1", base.schemaVersion(),
                base.elasticsearchIndex(), base.vectorSchema(), fields, Set.of("ownerId", "active"), Set.of(), Set.of(),
                Map.of("agent-service", EnumSet.allOf(RagOperation.class)), base.limits(), base.rerankProfile());
        var access = versionedAccess(definition, null, false, List.of(), List.of("agent.rag.search"));
        var authz = authzResponse(false, List.of("agent.rag.search"), List.of("agent.rag.search"));
        var request = RagSearchRequest.defaults("forged-admin", "supervisor.knowledge", "query");
        var envelope = envelope(request, RagOperation.SEARCH, request.requestId(), RagActorMode.USER,
                "consumer-current", null);
        var forged = RagScopeSigner.sign(new RagAuthorizationScope(1, "consumer-current", "agent-service", "agent-service",
                request.spaceId(), "7", RagOperation.SEARCH, RagCanonicalHash.requestHash(request), "policy-v1",
                NOW.getEpochSecond(), NOW.plusSeconds(60).getEpochSecond(), "7", List.of(), true, false,
                AuthRagPrincipal.VERSIONED_AUTHORIZATION_VERSION, 17, 4, true, "agent.rag.search", null, authz, null),
                RagSecurityProperties.bytes(CALLER_SECRET));
        denied(() -> access.search(request, envelope, null, forged), RagErrorCode.AUTHENTICATION_FAILED);
        assertThat(authCalls.get()).isZero();
    }

    @Test void versionedModeRejectsLegacyScopeAndUnknownOperationSpace() {
        var request = RagSearchRequest.defaults("req", "memory.preference", "query");
        var access = versionedAccess(space(request.spaceId()), "BROKER", false, List.of("BROKER"), List.of("memory.search"));
        denied(() -> access.search(request, envelope(request, RagOperation.SEARCH, "req", RagActorMode.USER,
                "consumer-current", null), null, legacyScope(request, "7", List.of(), true, "owner-current")),
                RagErrorCode.AUTHENTICATION_FAILED);

        var unknown = new RagSpaceDefinition("unknown.space", "memory", "policy-v1", "schema-v1", "rag_unknown",
                space("memory.preference").vectorSchema(), space("memory.preference").fields(), Set.of("userId", "active"),
                Set.of(), Set.of(), Map.of("agent-service", EnumSet.allOf(RagOperation.class),
                        "memory-service", EnumSet.allOf(RagOperation.class)),
                space("memory.preference").limits(), space("memory.preference").rerankProfile());
        var unknownAccess = versionedAccess(unknown, "BROKER", false, List.of("BROKER"), List.of("memory.search"));
        var unknownRequest = RagSearchRequest.defaults("unknown-req", "unknown.space", "query");
        var unknownScope = versionedScope(unknownRequest, "owner-current", "memory-service", "memory", "7",
                true, false, false, "memory.search", "BROKER", List.of("BROKER"), List.of("memory.search"));
        denied(() -> unknownAccess.search(unknownRequest, envelope(unknownRequest, RagOperation.SEARCH,
                "unknown-req", RagActorMode.USER, "consumer-current", null), null, unknownScope), RagErrorCode.FORBIDDEN);
    }
    @Test void signedScopeCanShortenButNeverExtendTheSearchWindow() {
        var request = RagSearchRequest.defaults("req", "listing.knowledge", "query");
        var scope = versionedScope(request, "listing-current", "listing-master-service", "listing", null,
                true, true, false, "listing.read", "BROKER", List.of("BROKER"), List.of("listing.read"),
                List.of(), true, 2);
        var decision = listingAccess("BROKER").authorizeSearch(request,
                envelope(request, RagOperation.SEARCH, "req", RagActorMode.USER, "consumer-current"), credentials, scope);
        long duration = Duration.ofSeconds(2).toNanos();
        assertThat(decision.expiresNanos()).isBetween(decision.startedNanos() + duration, System.nanoTime() + duration);
        assertThat(decision.filters()).containsExactly(new RagFilter("active", RagFilterOperator.EQ, RagValue.bool(true)));
        assertThat(decision.toString()).doesNotContain("active", "listing.knowledge");
    }

    @Test void administratorBusinessScopeStillRestrictsCandidatesToActiveListings() {
        var request = RagSearchRequest.defaults("req", "listing.knowledge", "query");
        assertThat(listingAccess("ADMIN").search(request,
                envelope(request, RagOperation.SEARCH, "req", RagActorMode.USER, "consumer-current"), credentials,
                listingScope(request, "ADMIN", true, false)))
                .containsExactly(new RagFilter("active", RagFilterOperator.EQ, RagValue.bool(true)));
    }
    @Test void memberBusinessScopeAlwaysRestrictsBothRoutesToActiveListings() {
        var request = RagSearchRequest.defaults("req", "listing.knowledge", "query");
        assertThat(listingAccess("BROKER").search(request,
                envelope(request, RagOperation.SEARCH, "req", RagActorMode.USER, "consumer-current"), credentials,
                listingScope(request, "BROKER", true, true)))
                .containsExactly(new RagFilter("active", RagFilterOperator.EQ, RagValue.bool(true)));
        denied(() -> listingAccess("BROKER").search(request,
                envelope(request, RagOperation.SEARCH, "req", RagActorMode.USER, "consumer-current"), credentials,
                listingScope(request, "BROKER", true, false)), RagErrorCode.FORBIDDEN);
        denied(() -> listingAccess("ADMIN").search(request,
                envelope(request, RagOperation.SEARCH, "req", RagActorMode.USER, "consumer-current"), credentials,
                listingScope(request, "ADMIN", false, false)), RagErrorCode.FORBIDDEN);
    }
    @Test void managerWithoutAllListingsPermissionCannotGainBusinessReadOrManagement() {
        var request = RagSearchRequest.defaults("req", "listing.knowledge", "query");
        denied(() -> listingAccess("MANAGER").search(request,
                envelope(request, RagOperation.SEARCH, "req", RagActorMode.USER, "consumer-current"), credentials,
                listingScope(request, "MANAGER", true, false)), RagErrorCode.FORBIDDEN);
        var inspect = new RagInspectRequest(1, "req", request.spaceId());
        denied(() -> listingAccess("MANAGER").admin(inspect, inspect.spaceId(), "req", RagOperation.INSPECT,
                envelope(inspect, RagOperation.INSPECT, "req", RagActorMode.USER, "consumer-current"), credentials),
                RagErrorCode.FORBIDDEN);
    }
    @Test void administratorPersonalSearchStillRequiresOwnActiveScope() {
        var request = RagSearchRequest.defaults("req", "memory.preference", "query");
        denied(() -> access(request.spaceId(), "ADMIN", true).search(request,
                envelope(request, RagOperation.SEARCH, "req", RagActorMode.USER, "consumer-current"), credentials,
                scope(request, "8", List.of(), true, "owner-current")), RagErrorCode.FORBIDDEN);
        denied(() -> access(request.spaceId(), "ADMIN", true).search(request,
                envelope(request, RagOperation.SEARCH, "req", RagActorMode.USER, "consumer-current"), credentials,
                scope(request, "7", List.of(), false, "owner-current")), RagErrorCode.FORBIDDEN);
    }
    @Test void revokedPermissionCannotSearchOrAdministerEvenWithAdministratorAttestation() {
        inactiveRole = true;
        var request = RagSearchRequest.defaults("req", "memory.constraint", "query");
        denied(() -> access(request.spaceId(), "ADMIN", true).search(request,
                envelope(request, RagOperation.SEARCH, "req", RagActorMode.USER, "consumer-current"), credentials,
                scope(request, null, List.of(), true, "owner-current")), RagErrorCode.FORBIDDEN);
        var inspect = new RagInspectRequest(1, "req", request.spaceId());
        denied(() -> access(request.spaceId(), "ADMIN", true).admin(inspect, inspect.spaceId(), "req", RagOperation.INSPECT,
                envelope(inspect, RagOperation.INSPECT, "req", RagActorMode.USER, "consumer-current"), credentials),
                RagErrorCode.FORBIDDEN);
    }
    private static void denied(Runnable action, RagErrorCode code) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(RagException.class, e -> assertThat(e.code()).isEqualTo(code));
    }
    public static RagSpaceDefinition space(String id) {
        var field = new RagSpaceDefinition.FilterField(RagValueType.STRING, Set.of(RagFilterOperator.EQ, RagFilterOperator.IN), true);
        return new RagSpaceDefinition(id, "memory", "policy-v1", "schema-v1", "rag_" + id.replace('.', '_'),
                new RagSpaceDefinition.VectorSchema("default", "rag_" + id.replace('.', '_'), "model-v1", 3, "id", "content", "metadata", "embedding",
                        "source_type", "source_id", "COSINE", "IVF_FLAT", "{\"nlist\":1024}"),
                "memory.constraint".equals(id)
                        ? Map.of("active", new RagSpaceDefinition.FilterField(RagValueType.BOOLEAN, Set.of(RagFilterOperator.EQ), true))
                        : Map.of("userId", field, "listingId", field, "active", new RagSpaceDefinition.FilterField(RagValueType.BOOLEAN, Set.of(RagFilterOperator.EQ), true)),
                "memory.constraint".equals(id) ? Set.of("active") : Set.of("userId", "listingId", "active"), Set.of("BROKER", "ADMIN"), Set.of("ADMIN"),
                Map.of("agent-service", EnumSet.allOf(RagOperation.class), "memory-service", EnumSet.allOf(RagOperation.class)),
                new RagSpaceDefinition.Limits(500, 500, 200, 8192, 100000, 100000, 20000, 5000, 8000),
                new RerankProfile("native", "reranker", "scoring-v1", RerankProfile.Scale.BOUNDED_0_1));
    }
}
