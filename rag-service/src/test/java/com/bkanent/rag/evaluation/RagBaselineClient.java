package com.bkanent.rag.evaluation;

import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.RagIndexRpcService;
import com.bkanent.common.rpc.RagPrincipalRpcService;
import com.bkanent.common.rpc.RagRetrievalRpcService;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static com.bkanent.rag.evaluation.RagDataset.SPACE;

/** T05 专用客户端。服务端仍走原签名、授权及检索路径，测试身份只允许在售房源。 */
final class RagBaselineClient {
    private static final String LISTING = "listing-master-service";
    private final RagIndexRpcService index;
    private final String keyId;
    private final byte[] key;
    private final Reader reader;

    record Reader(RagPrincipalRpcService auth, RagRetrievalRpcService search, RagSigningKey authKey,
                  RagCredentialContext credentials, long actor, boolean versioned) {
        @Override public String toString() { return "Reader[REDACTED]"; }
    }

    RagBaselineClient(RagIndexRpcService index, String keyId, byte[] key, Reader reader) {
        this.index = index;
        this.keyId = keyId;
        this.key = key;
        this.reader = reader;
    }

    private RagAuthEnvelope sign(RagOperation operation, String id, String hash, RagCredentialContext credentials) {
        boolean search = operation == RagOperation.SEARCH;
        String audience = operation == RagOperation.RESOLVE_PRINCIPAL ? "auth-service" : "rag-service";
        long now = Instant.now().getEpochSecond();
        return RagRequestSigner.sign(new RagAuthEnvelope(1, keyId, audience, LISTING, operation, id, hash,
                search ? RagActorMode.USER : RagActorMode.SERVICE, search ? Long.toString(reader.actor) : LISTING,
                now, now + 60, RagCanonicalHash.credentialDigest(credentials), null), key);
    }

    RagIndexStatus status(String documentId) {
        var request = new RagStatusRequest(1, UUID.randomUUID().toString(), SPACE, null, documentId);
        try {
            var status = index.getStatus(request, sign(RagOperation.GET_STATUS, request.requestId(),
                    RagCanonicalHash.requestHash(request), null));
            checkIdentity(status, request.requestId(), documentId);
            return status;
        } catch (RagException failure) {
            if (failure.code() == RagErrorCode.NOT_FOUND) return null;
            throw failure;
        }
    }

    void submit(RagDataset.Listing listing, int revision) {
        var data = listing.history().get(revision - 1);
        var event = new RagIndexEvent(1, UUID.randomUUID().toString(), data.eventId(), SPACE, listing.documentId(),
                revision, "1", data.operation(), data.contentHash(), data.document(), Instant.parse(data.createdAt()));
        var status = index.submit(event, sign(RagOperation.SUBMIT, event.requestId(),
                RagCanonicalHash.requestHash(event), null));
        checkIdentity(status, event.requestId(), event.documentId());
        if (!event.eventId().equals(status.eventId()) || status.revision() != revision
                || !event.contentHash().equals(status.contentHash()) || status.latestAcceptedRevision() != revision
                || status.tombstone() != (data.document() == null) || status.state() != RagIndexState.ACCEPTED
                || status.errorCode() != null) {
            throw new IllegalStateException("事件未按预期首次接收，停止后续写入");
        }
    }

    private static void checkIdentity(RagIndexStatus status, String requestId, String id) {
        if (status == null || status.contractVersion() != 1 || !requestId.equals(status.requestId())
                || !SPACE.equals(status.spaceId()) || !id.equals(status.documentId())) {
            throw new IllegalStateException("账本响应与本次请求不一致");
        }
    }

    private AuthRagPrincipal principal() {
        String id = UUID.randomUUID().toString();
        String digest = RagCanonicalHash.credentialDigest(reader.credentials);
        var principal = reader.auth.resolveRagPrincipal(reader.credentials,
                sign(RagOperation.RESOLVE_PRINCIPAL, id, digest, reader.credentials));
        if (principal == null || principal.attestation() == null) throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        RagRequestSigner.verify(principal.attestation(), RagCanonicalHash.principalHash(principal), LISTING,
                RagOperation.RESOLVE_PRINCIPAL_RESPONSE, id, reader.credentials, reader.authKey, Instant.now());
        // 固定测试主体与权限模式，不能用全量读取权限替代在售过滤。
        if (!Long.valueOf(reader.actor).equals(principal.userId()) || !principal.accountActive()
                || !principal.roleActive() || principal.businessAdmin()
                || principal.attestation().actorMode() != RagActorMode.USER
                || !Long.toString(reader.actor).equals(principal.attestation().actorId())
                || principal.expiresAtEpochSecond() <= Instant.now().getEpochSecond()
                || reader.versioned != principal.versionedAuthorization()
                || (reader.versioned ? !principal.hasPermission("listing.read") || principal.hasPermission("listing.read.all")
                : !"BROKER".equals(principal.roleCode()))) throw new RagException(RagErrorCode.FORBIDDEN);
        return principal;
    }

    RagSearchResponse search(RagSearchRequest request) {
        if (!SPACE.equals(request.spaceId())) throw new RagException(RagErrorCode.FORBIDDEN);
        var p = principal();
        String hash = RagCanonicalHash.requestHash(request);
        String actor = Long.toString(reader.actor);
        long now = Instant.now().getEpochSecond();
        long expires = Math.min(now + 60, p.expiresAtEpochSecond());
        RagAuthorizationScope scope = reader.versioned
                ? new RagAuthorizationScope(1, keyId, LISTING, LISTING, SPACE, actor, RagOperation.SEARCH, hash,
                        "listing-v2", now, expires, null, List.of(), true, true, p.authorizationVersion(),
                        p.permissionRevision(), p.credentialEpoch(), false, "listing.read", p, null, null)
                : new RagAuthorizationScope(1, keyId, LISTING, LISTING, SPACE, actor, RagOperation.SEARCH, hash,
                        "listing-v2", now, expires, null, List.of(), true, true, null);
        var token = reader.versioned ? null : reader.credentials;
        var response = reader.search.search(request, sign(RagOperation.SEARCH, request.requestId(), hash, token),
                token, RagScopeSigner.sign(scope, key));
        var after = principal();
        if (p.permissionRevision() != after.permissionRevision() || p.credentialEpoch() != after.credentialEpoch()) {
            throw new RagException(RagErrorCode.FORBIDDEN);
        }
        return response;
    }
}
