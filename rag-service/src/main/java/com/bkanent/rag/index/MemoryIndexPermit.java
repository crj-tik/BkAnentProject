package com.bkanent.rag.index;

import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.RagIndexAuthorizationRpcService;
import com.bkanent.rag.config.RagMemoryCandidateAuthorizationProperties;
import com.bkanent.rag.config.RagSecurityProperties;
import com.bkanent.rag.storage.RagSpaceDefinition;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.stereotype.Component;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;

/** 私有正文不随回调发出。每个后端写入和每次重试使用不同请求号，禁止复用旧许可。 */
@Component
public final class MemoryIndexPermit {
    private final RagMemoryCandidateAuthorizationProperties credentials;
    private final RagSecurityProperties security;
    @DubboReference(check = false, init = false, timeout = 3000, retries = 0)
    private RagIndexAuthorizationRpcService memory;

    public MemoryIndexPermit(RagMemoryCandidateAuthorizationProperties credentials, RagSecurityProperties security) {
        this.credentials = credentials;
        this.security = security;
    }

    public static void check(MemoryIndexPermit permit, RagSpaceDefinition space, IndexDocument doc, IndexSink.Backend target) {
        if (!space.spaceId().equals(doc.spaceId()) || doc.operation() != RagIndexOperation.UPSERT)
            throw new RagException(RagErrorCode.INVALID_ARGUMENT, "indexDocument");
        if (!space.candidateAuthorizationRequired() && !"memory.preference".equals(space.spaceId())
                && !space.spaceId().startsWith("memory.v2.")) return;
        if (permit == null) throw unavailable();
        if (!"memory-service".equals(space.ownerDomain()) || !doc.contentHash().equals(
                RagCanonicalHash.documentHash(doc.operation(), doc.document())))
            throw new RagException(RagErrorCode.FORBIDDEN, "indexDocument");
        permit.authorize(doc, target);
    }

    void authorize(IndexDocument doc, IndexSink.Backend target) {
        if (credentials.secret() == null || credentials.secret().getBytes(StandardCharsets.UTF_8).length < 32
                || credentials.keyId() == null || credentials.keyId().isBlank() || memory == null) throw unavailable();
        String id = UUID.randomUUID().toString();
        var reference = new RagCandidateReference(doc.documentId(), doc.document().sourceType(),
                doc.document().sourceId(), doc.revision(), doc.schemaVersion(), doc.contentHash());
        var request = new RagIndexAuthorizationRequest(1, id, doc.eventId(), doc.spaceId(), target.name(), reference);
        String hash = RagCanonicalHash.requestHash(request);
        long now = Instant.now().getEpochSecond();
        var auth = RagRequestSigner.sign(new RagAuthEnvelope(1, credentials.keyId(), "memory-service", "rag-service",
                RagOperation.AUTHORIZE_INDEX, id, hash, RagActorMode.SERVICE, "rag-service", now, now+10, null, null),
                credentials.secret().getBytes(StandardCharsets.UTF_8));
        RagAuthEnvelope receipt;
        try {
            receipt = memory.authorizeIndex(request, auth);
        } catch (RagException error) { throw error; }
        catch (RuntimeException error) { throw unavailable(); }
        if (receipt == null || receipt.actorMode() != RagActorMode.SERVICE || !"memory-service".equals(receipt.actorId())
                || receipt.expiresAtEpochSecond() > auth.expiresAtEpochSecond()
                || receipt.expiresAtEpochSecond() <= Instant.now().getEpochSecond()) throw unavailable();
        var owner = security.signingKeys().get(receipt.keyId());
        if (owner == null || !"memory-service".equals(owner.callerService()) || !"memory-service".equals(owner.ownerDomain())
                || !owner.allowedOperations().contains(RagOperation.SUBMIT)) throw unavailable();
        var responseKey = new RagSigningKey(owner.keyId(), owner.callerService(), owner.ownerDomain(),
                Set.of(RagOperation.AUTHORIZE_INDEX_RESPONSE), owner.secret());
        RagRequestSigner.verify(receipt, hash, "rag-service", RagOperation.AUTHORIZE_INDEX_RESPONSE,
                id, null, responseKey, Instant.now());
    }

    private static RagException unavailable() {
        return new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE, "memoryIndexPermit");
    }
}
