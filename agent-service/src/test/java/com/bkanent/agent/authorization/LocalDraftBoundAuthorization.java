package com.bkanent.agent.authorization;

import com.bkanent.common.authz.AuthorizationCache;
import com.bkanent.common.authz.AuthorizationContext;
import com.bkanent.common.authz.AuthorizationSession;
import com.bkanent.common.authz.AuthorizationSnapshot;
import com.bkanent.common.authz.AuthorizationStatus;
import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzFreshness;
import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.authz.AuthzSignature;
import com.bkanent.common.authz.ExecutionBinding;

import java.security.KeyPair;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/** Starts at the signed, already-bound command entry; no HTTP ingress or Auth RPC is exercised. */
public final class LocalDraftBoundAuthorization {
    public static final String CALLER = "agent-service";
    public static final String AUTH_KEY_ID = "fixture-auth";
    public static final String CALLER_KEY_ID = "fixture-agent";
    public static final String ACTOR = "42";
    public static final String SESSION = "draft-rehearsal-session";
    private static final List<String> OPERATIONS = List.of("listing.read", "marketing.draft.review.own", "marketing.draft.write.own");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String POLICY = AuthzCanonicalHash.bodyHash(new byte[0]);
    private static final Map<String, Long> IDENTITIES = Map.of("BROKER", 41L);

    private final KeyPair authority;
    private final String actor;
    private final String sessionId;
    private final List<String> permissions;
    private final Map<String, Long> identities;
    private final Clock clock = Clock.systemUTC();
    private final AuthorizationCache cache = new AuthorizationCache(4, 32 * 1024, Duration.ofMinutes(2), 1);

    public LocalDraftBoundAuthorization(KeyPair authority) {
        this(authority, ACTOR, SESSION, OPERATIONS, IDENTITIES);
    }

    public LocalDraftBoundAuthorization(KeyPair authority, String actor, String sessionId,
                                        List<String> permissions, Map<String, Long> identities) {
        this.authority = authority;
        this.actor = actor;
        this.sessionId = sessionId;
        this.permissions = List.copyOf(permissions);
        this.identities = Map.copyOf(identities);
    }

    public AutoCloseable open(String run, String requestId, String executionHash) {
        return open(run, requestId, executionHash, permissions);
    }

    public AutoCloseable open(String run, String requestId, String executionHash, List<String> operations) {
        byte[] nonceBytes = new byte[32];
        RANDOM.nextBytes(nonceBytes);
        String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(nonceBytes);
        long now = clock.instant().getEpochSecond();
        String algo = AuthzContract.ALGORITHM;
        var binding = new ExecutionBinding(CALLER, actor, run, sessionId, operations, POLICY,
                executionHash, POLICY, requestId, nonce, now, now + 25, algo);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot(actor, 1, 1, false, permissions,
                null, identities, algo, AUTH_KEY_ID, null), authority.getPrivate());
        String permissionHash = AuthzCanonicalHash.snapshotHash(snapshot);
        var context = AuthzSignature.sign(new AuthorizationContext(actor, 1, 0, permissionHash, operations,
                CALLER, requestId, run, sessionId, POLICY, executionHash, nonce, now, now + 300, now + 300,
                identities, algo, AUTH_KEY_ID, null), authority.getPrivate());
        var freshness = AuthzSignature.sign(new AuthzFreshness(actor, 1, 0, AuthorizationStatus.ACTIVE,
                permissionHash, now, now + 30, nonce, algo, AUTH_KEY_ID, null), authority.getPrivate());
        var signed = new AuthzResponse(snapshot, context, freshness);
        var session = AuthorizationSession.fromEntry(signed, CALLER,
                new AuthorizationSession.ResponseCorrelation(requestId, executionHash, nonce), cache,
                Map.of(AUTH_KEY_ID, authority.getPublic()), clock);
        var entry = new AgentAuthorizationScope.Entry(signed, null, session);
        entry.installBoundSession(session, binding, executionHash);
        return AgentAuthorizationScope.open(entry);
    }
}
