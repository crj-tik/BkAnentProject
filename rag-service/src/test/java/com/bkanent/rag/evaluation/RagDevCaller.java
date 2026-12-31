package com.bkanent.rag.evaluation;

import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.RagIndexRpcService;
import com.bkanent.common.rpc.RagPrincipalRpcService;
import com.bkanent.common.rpc.RagRetrievalRpcService;
import com.bkanent.common.serialize.Fastjson2ConstructorSerialization;
import com.bkanent.rag.config.RagSecurityProperties;
import com.bkanent.rag.index.RagIndexService;
import com.bkanent.rag.retrieval.RagRetrievalService;
import com.bkanent.rag.rpc.RagIndexRpcServiceImpl;
import com.bkanent.rag.rpc.RagRetrievalRpcServiceImpl;
import com.bkanent.rag.security.RagAccessControl;
import com.bkanent.rag.storage.RagSpaceRegistry;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.time.Clock;
import java.time.Instant;
import java.util.*;

import static com.bkanent.rag.config.RagSecurityProperties.bytes;

/** DEV 的业务端替身。凭据仅限本进程，原版提供者负责验签、授权及二次复核。 */
final class RagDevCaller {
    private static final String LISTING = "listing-master-service";
    final String key = UUID.randomUUID().toString();
    final String authSecret = UUID.randomUUID().toString();
    final String requestSecret = UUID.randomUUID().toString();
    private final RagSigningKey proof = new RagSigningKey("auth", "auth-service", null,
            Set.of(RagOperation.RESOLVE_PRINCIPAL_RESPONSE), bytes(authSecret));
    // 走生产 Dubbo 序列化扩展，按声明类型读回。此处不开放监听端口或连接外部服务。
    private static <T> T wire(T value, Class<T> type) {
        if (value == null) return null;
        try {
            var codec = new Fastjson2ConstructorSerialization();
            var bytes = new ByteArrayOutputStream();
            var out = codec.serialize(null, bytes);
            out.writeObject(value);
            out.flushBuffer();
            var in = codec.deserialize(null, new ByteArrayInputStream(bytes.toByteArray()));
            return in.readObject(type);
        } catch (Exception failure) {
            throw new AssertionError("契约编解码失败 " + type.getSimpleName(), failure);
        }
    }

    RagBaselineClient client(RagSpaceRegistry registry, RagIndexService ledger, RagRetrievalService retrieval,
                             boolean versioned, long actor) {
        if (!versioned) throw new IllegalArgumentException("RAG only supports versioned authorization");
        var token = new RagCredentialContext(UUID.randomUUID().toString());
        var trust = new RagSecurityProperties.TrustedKey(LISTING, LISTING, Set.of(RagOperation.SEARCH,
                RagOperation.SUBMIT, RagOperation.GET_STATUS), key);
        var config = new RagSecurityProperties(Map.of("listing-current", trust), "request", requestSecret,
                "auth", authSecret);
        RagPrincipalRpcService auth = (credentials, envelope) -> {
            if (!token.equals(credentials)) throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
            boolean domain = LISTING.equals(envelope.callerService());
            String issuer = domain ? LISTING : "rag-service";
            var signer = new RagSigningKey(domain ? "listing-current" : "request", issuer, null,
                    Set.of(RagOperation.RESOLVE_PRINCIPAL), bytes(domain ? key : requestSecret));
            RagRequestSigner.verify(envelope, RagCanonicalHash.credentialDigest(credentials), "auth-service",
                    RagOperation.RESOLVE_PRINCIPAL, envelope.requestId(), credentials, signer, Instant.now());
            long now = Instant.now().getEpochSecond();
            var principal = versioned
                    ? new AuthRagPrincipal(7L, "BROKER", true, true, now + 300,
                            AuthRagPrincipal.VERSIONED_AUTHORIZATION_VERSION, 4, 2, false,
                            List.of("BROKER"), List.of("listing.read"), null)
                    : new AuthRagPrincipal(7L, "BROKER", true, true, now + 300);
            var response = new RagAuthEnvelope(1, "auth", issuer, "auth-service",
                    RagOperation.RESOLVE_PRINCIPAL_RESPONSE, envelope.requestId(), RagCanonicalHash.principalHash(principal),
                    RagActorMode.USER, "7", now, now + 60, RagCanonicalHash.credentialDigest(credentials), null);
            return principal.withAttestation(RagRequestSigner.sign(response, proof.secret()));
        };
        var access = new RagAccessControl(registry, config, () -> auth, Clock.systemUTC());
        var provider = new RagRetrievalRpcServiceImpl(access, retrieval);
        RagRetrievalRpcService search = (request, envelope, credentials, scope) ->
                wire(provider.search(wire(request, RagSearchRequest.class), wire(envelope, RagAuthEnvelope.class),
                        wire(credentials, RagCredentialContext.class), wire(scope, RagAuthorizationScope.class)),
                        RagSearchResponse.class);
        var reader = new RagBaselineClient.Reader(auth, search, proof,
                token, actor, versioned);
        var index = new RagIndexRpcServiceImpl(access, ledger);
        var transport = new RagIndexRpcService() {
            @Override public RagIndexStatus submit(RagIndexEvent event, RagAuthEnvelope signature) {
                return wire(index.submit(wire(event, RagIndexEvent.class), wire(signature, RagAuthEnvelope.class)),
                        RagIndexStatus.class);
            }
            @Override public RagIndexStatus getStatus(RagStatusRequest request, RagAuthEnvelope signature) {
                return wire(index.getStatus(wire(request, RagStatusRequest.class), wire(signature, RagAuthEnvelope.class)),
                        RagIndexStatus.class);
            }
        };
        return new RagBaselineClient(transport, "listing-current", bytes(key), reader);
    }

}
