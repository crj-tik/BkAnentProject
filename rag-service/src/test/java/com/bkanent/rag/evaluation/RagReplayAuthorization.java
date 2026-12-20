package com.bkanent.rag.evaluation;

import com.bkanent.common.rag.*;
import com.bkanent.rag.config.RagSecurityProperties;
import com.bkanent.rag.retrieval.RagRetrievalService;
import com.bkanent.rag.rpc.RagRetrievalRpcServiceImpl;
import com.bkanent.rag.security.RagAccessControl;

import java.time.Clock;
import java.time.ZoneOffset;
import java.util.*;

import static com.bkanent.rag.config.RagSecurityProperties.bytes;

/** 仅用于开发组的单次 RPC 调用，临时凭据及授权信息不进入回放记录。 */
final class RagReplayAuthorization {
    enum Scenario { VALID, TAMPER, EXPIRED, WITHDRAW }

    private static final String OWNER = "listing-master-service";
    private static final long NOW = RagDataset.CLOCK.getEpochSecond();
    private static final int VERSION = AuthRagPrincipal.VERSIONED_AUTHORIZATION_VERSION;
    private final RagCredentialContext credentials = new RagCredentialContext(UUID.randomUUID().toString(), null);
    private final boolean versioned;
    private final RagSecurityProperties security;
    private final String ownerKey = UUID.randomUUID().toString();
    private int resolutions;
    private boolean withdraw;

    RagReplayAuthorization(boolean versioned) {
        this.versioned = versioned;
        var trusted = new RagSecurityProperties.TrustedKey(OWNER, OWNER, Set.of(RagOperation.SEARCH), ownerKey);
        security = new RagSecurityProperties(Map.of("owner", trusted), "request", UUID.randomUUID().toString(),
                "response", UUID.randomUUID().toString(), versioned);
    }

    int resolutions() {
        return resolutions;
    }

    private AuthRagPrincipal attest(AuthRagPrincipal principal, String audience, String requestId) {
        var response = new RagAuthEnvelope(1, "response", audience, "auth-service",
                RagOperation.RESOLVE_PRINCIPAL_RESPONSE, requestId, RagCanonicalHash.principalHash(principal),
                RagActorMode.USER, "7", NOW, NOW + 60, RagCanonicalHash.credentialDigest(credentials), null);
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
        return attest(new AuthRagPrincipal(7L, "BROKER", active, true, NOW + 300), "rag-service", envelope.requestId());
    }

    private RagAuthorizationScope scope(RagSearchRequest request) {
        String hash = RagCanonicalHash.requestHash(request);
        RagAuthorizationScope scope;
        if (versioned) {
            var user = new AuthRagPrincipal(7L, "BROKER", true, true, NOW + 300, VERSION, 17, 4,
                    false, List.of("BROKER"), List.of("listing.read"), null);
            scope = new RagAuthorizationScope(1, "owner", OWNER, OWNER, request.spaceId(), "7", RagOperation.SEARCH,
                    hash, "listing-v2", NOW, NOW + 60, null, List.of(), true, true, VERSION, 17, 4, false,
                    "listing.read", attest(user, OWNER, request.requestId()), null, null);
        } else {
            scope = new RagAuthorizationScope(1, "owner", OWNER, OWNER, request.spaceId(), "7", RagOperation.SEARCH,
                    hash, "listing-v2", NOW, NOW + 60, null, List.of(), true, true, null);
        }
        return RagScopeSigner.sign(scope, bytes(ownerKey));
    }

    RagSearchResponse search(RagReplayFixture fixture, RagRetrievalService retrieval,
                             RagSearchRequest request, Scenario scenario) {
        withdraw = scenario == Scenario.WITHDRAW;
        var access = new RagAccessControl(fixture, security, () -> this::resolve,
                Clock.fixed(RagDataset.CLOCK, ZoneOffset.UTC));
        var rpc = new RagRetrievalRpcServiceImpl(access, retrieval);
        var token = versioned ? null : credentials;
        long issued = scenario == Scenario.EXPIRED ? NOW - 120 : NOW;
        var envelope = new RagAuthEnvelope(1, "owner", "rag-service", OWNER, RagOperation.SEARCH,
                request.requestId(), RagCanonicalHash.requestHash(request), RagActorMode.USER, "7", issued,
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
