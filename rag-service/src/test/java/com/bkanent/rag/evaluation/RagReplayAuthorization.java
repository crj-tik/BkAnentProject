package com.bkanent.rag.evaluation;

import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.RagRetrievalRpcService;
import com.bkanent.rag.storage.RagSpaceRegistry;
import com.bkanent.rag.config.RagSecurityProperties;
import com.bkanent.rag.retrieval.RagRetrievalService;
import com.bkanent.rag.rpc.MemoryRagRetrievalRpcServiceImpl;
import com.bkanent.rag.rpc.RagRetrievalRpcServiceImpl;
import com.bkanent.rag.security.RagAccessControl;

import java.time.Clock;
import java.time.ZoneOffset;
import java.util.*;

import static com.bkanent.rag.config.RagSecurityProperties.bytes;

/** 仅用于开发组的单次 RPC 调用，临时凭据及授权信息不进入回放记录。 */
final class RagReplayAuthorization {
    enum Scenario { VALID, TAMPER, EXPIRED, WITHDRAW }

    private static final long NOW = RagDataset.CLOCK.getEpochSecond();
    private static final int VERSION = AuthRagPrincipal.VERSIONED_AUTHORIZATION_VERSION;
    private final String issuer;
    private final long actor;
    private final RagCredentialContext credentials = new RagCredentialContext(UUID.randomUUID().toString(), null);
    private final boolean versioned;
    private final RagSecurityProperties security;
    private final String ownerKey = UUID.randomUUID().toString();
    private int resolutions;
    private boolean withdraw;

    RagReplayAuthorization(boolean versioned) {
        this(versioned, "listing-master-service", 7L, RagOperation.SEARCH);
    }

    static RagReplayAuthorization memory(boolean versioned, long actor, RagOperation operation) {
        return new RagReplayAuthorization(versioned, "memory-service", actor, operation);
    }

    private RagReplayAuthorization(boolean versioned, String issuer, long actor, RagOperation operation) {
        if (!versioned) throw new IllegalArgumentException("RAG only supports versioned authorization");
        this.versioned = versioned;
        this.issuer = issuer;
        this.actor = actor;
        var trusted = new RagSecurityProperties.TrustedKey(issuer, issuer, Set.of(operation), ownerKey);
        security = new RagSecurityProperties(Map.of("owner", trusted), "request", UUID.randomUUID().toString(),
                "response", UUID.randomUUID().toString());
    }

    int resolutions() {
        return resolutions;
    }

    private AuthRagPrincipal attest(AuthRagPrincipal principal, String audience, String requestId) {
        var response = new RagAuthEnvelope(1, "response", audience, "auth-service",
                RagOperation.RESOLVE_PRINCIPAL_RESPONSE, requestId, RagCanonicalHash.principalHash(principal),
                RagActorMode.USER, Long.toString(actor), NOW, NOW + 60, RagCanonicalHash.credentialDigest(credentials), null);
        return principal.withAttestation(RagRequestSigner.sign(response, bytes(security.authResponseSecret())));
    }

    private AuthRagPrincipal resolve(RagCredentialContext token, RagAuthEnvelope envelope) {
        resolutions++;
        RagRequestSigner.verify(envelope, RagCanonicalHash.credentialDigest(token), "auth-service",
                RagOperation.RESOLVE_PRINCIPAL, envelope.requestId(), token,
                new RagSigningKey("request", "rag-service", null, Set.of(RagOperation.RESOLVE_PRINCIPAL),
                        bytes(security.authRequestSecret())), RagDataset.CLOCK);
        // 模拟旧版复验时账号停用。版本授权直接核验随请求提供的证明，不调用该接口。
        boolean active = !withdraw || resolutions == 1;
        return attest(new AuthRagPrincipal(actor, "BROKER", active, true, NOW + 300), "rag-service", envelope.requestId());
    }

    private RagAuthorizationScope scope(RagSearchRequest request) {
        String hash = RagCanonicalHash.requestHash(request);
        boolean listing = RagDataset.SPACE.equals(request.spaceId());
        String policy = listing ? "listing-v2" : "memory-v1";
        // 固定样本属于用户 7。跨主体反例只改变真实调用人，不改变所申请的所有者。
        String owner = "memory.preference".equals(request.spaceId()) ? "7" : null;
        String permission = switch (request.spaceId()) {
            case RagDataset.SPACE -> "listing.read";
            case "memory.preference" -> "memory.search";
            case "memory.constraint" -> "memory.constraint.read";
            default -> throw new IllegalArgumentException("不支持的开发组空间");
        };
        RagAuthorizationScope scope;
        if (versioned) {
            var user = new AuthRagPrincipal(actor, "BROKER", true, true, NOW + 300, VERSION, 17, 4,
                    false, List.of("BROKER"), List.of(permission), null);
            scope = new RagAuthorizationScope(1, "owner", issuer, issuer, request.spaceId(), Long.toString(actor),
                    RagOperation.SEARCH, hash, policy, NOW, NOW + 60, owner, List.of(), true, listing,
                    VERSION, 17, 4, false, permission, attest(user, issuer, request.requestId()), null, null);
        } else {
            scope = new RagAuthorizationScope(1, "owner", issuer, issuer, request.spaceId(), Long.toString(actor),
                    RagOperation.SEARCH, hash, policy, NOW, NOW + 60, owner, List.of(), true, listing, null);
        }
        return RagScopeSigner.sign(scope, bytes(ownerKey));
    }

    RagAccessControl access(RagSpaceRegistry fixture) {
        return new RagAccessControl(fixture, security, () -> this::resolve,
                Clock.fixed(RagDataset.CLOCK, ZoneOffset.UTC));
    }

    void verifyPrivateScope(MemoryRagAuthorizationScope scope, RagSearchRequest request) {
        MemoryRagScopeSigner.verify(scope, "owner", bytes(ownerKey), request, Long.toString(actor),
                "marketing", "marketing-agent", RagDataset.CLOCK);
    }

    RagSearchResponse searchPrivate(RagSpaceRegistry fixture, RagRetrievalService retrieval, RagSearchRequest request) {
        String hash = RagCanonicalHash.requestHash(request);
        var scope = new MemoryRagAuthorizationScope(1, "owner", issuer, Long.toString(actor), "marketing",
                "marketing-agent", "dev-context", null, MemoryRagRecordType.PREFERENCE_HISTORY, request.spaceId(),
                request.requestId(), hash, List.of(), null, NOW, NOW + 30, null);
        var envelope = new RagAuthEnvelope(1, "owner", "rag-service", issuer, RagOperation.MEMORY_SEARCH,
                request.requestId(), hash, RagActorMode.SERVICE, issuer, NOW, NOW + 30, null, null);
        return new MemoryRagRetrievalRpcServiceImpl(access(fixture), retrieval).search(request,
                RagRequestSigner.sign(envelope, bytes(ownerKey)), MemoryRagScopeSigner.sign(scope, bytes(ownerKey)));
    }

    RagSearchResponse search(RagReplayFixture fixture, RagRetrievalService retrieval,
                             RagSearchRequest request, Scenario scenario) {
        return search(new RagRetrievalRpcServiceImpl(access(fixture), retrieval), request, scenario);
    }

    RagSearchResponse search(RagRetrievalRpcService rpc, RagSearchRequest request, Scenario scenario) {
        withdraw = scenario == Scenario.WITHDRAW;
        var token = versioned ? null : credentials;
        long issued = scenario == Scenario.EXPIRED ? NOW - 120 : NOW;
        var envelope = new RagAuthEnvelope(1, "owner", "rag-service", issuer, RagOperation.SEARCH,
                request.requestId(), RagCanonicalHash.requestHash(request), RagActorMode.USER, Long.toString(actor), issued,
                issued + 60, RagCanonicalHash.credentialDigest(token), null);
        var signature = RagRequestSigner.sign(envelope, bytes(ownerKey));
        var authorization = scope(request);
        var actual = scenario == Scenario.TAMPER
                ? new RagSearchRequest(1, request.requestId(), request.spaceId(), request.query() + "变更",
                        request.filters(), request.recall(), request.fusion(), request.semanticRerank(),
                        request.rerankCandidates(), request.candidateLimit(), request.failurePolicy())
                : request;
        return rpc.search(actual, signature, token, authorization);
    }
}
