package com.bkanent.customer.service;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.ListingActualViewingRpcService;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;

/** Forwards only verified Customer authorization and exact source-derived property/time, never a bearer token. */
@Component
public class ListingActualViewingClient {
    @DubboReference(check = false, retries = 0, timeout = 1500, parameters = {"serialization=fastjson2ctor"})
    private ListingActualViewingRpcService listings;
    private final String keyId;
    private final byte[] secret;

    public ListingActualViewingClient(
            @Value("${customer.listing-read.key-id:customer-read-current}") String keyId,
            @Value("${customer.listing-read.signing-secret:}") String secret) {
        this.keyId = keyId;
        this.secret = secret == null ? new byte[0] : secret.getBytes(StandardCharsets.UTF_8);
    }

    public ListingActualViewingRpcService.Disposition requireEligible(long listingId, long occurredMs) {
        return evidence(listingId, occurredMs).disposition();
    }

    /** 既有验签和关联检查不变；隔离历史实看使用完整的原始 Listing 回执。 */
    ListingActualViewingRpcService.Result evidence(long listingId, long occurredMs) {
        AuthzRequestScope.requireOperation(ListingActualViewingCheckRequest.CUSTOMER_OPERATION);
        var authorization = AuthzRequestScope.requireCurrent();
        var context = authorization.context();
        if (!ListingActualViewingCheckRequest.CUSTOMER_SERVICE.equals(context.audience())) {
            throw new AuthzException(AuthzErrorCode.AUTHENTICATION_FAILED);
        }
        if (listings == null || keyId == null || keyId.isBlank() || secret.length < 32) throw unavailable();
        var request = new ListingActualViewingCheckRequest(ListingActualViewingCheckRequest.VERSION,
                UUID.randomUUID().toString(), listingId, occurredMs, AuthzCanonicalHash.signedResponseHash(authorization));
        long now = Instant.now().getEpochSecond();
        long expires = Math.min(now + 10, Math.min(context.expiresAtEpochSecond(),
                Math.min(context.runHardDeadlineEpochSecond(), authorization.freshness().notAfterEpochSecond())));
        if (authorization.snapshot().grantDeadlineEpochSecond() != null) {
            expires = Math.min(expires, authorization.snapshot().grantDeadlineEpochSecond());
        }
        if (expires <= now) throw new AuthzException(AuthzErrorCode.EXPIRED);
        var envelope = RagRequestSigner.sign(new RagAuthEnvelope(1, keyId, "listing-master-service",
                ListingActualViewingCheckRequest.CUSTOMER_SERVICE, RagOperation.READ, request.requestId(),
                RagCanonicalHash.requestHash(request), RagActorMode.USER, context.actorId(), now, expires, null, null), secret);
        ListingActualViewingRpcService.Result result;
        try {
            result = listings.check(request, envelope, authorization);
        } catch (RagException failure) {
            throw new AuthzException(switch (failure.code()) {
                case SOURCE_VERSION_CONFLICT -> AuthzErrorCode.CONTEXT_CONFLICT;
                case INVALID_ARGUMENT -> AuthzErrorCode.INVALID_ARGUMENT;
                case FORBIDDEN -> AuthzErrorCode.PERMISSION_DENIED;
                case AUTHENTICATION_EXPIRED -> AuthzErrorCode.EXPIRED;
                default -> AuthzErrorCode.AUTHORIZATION_UNAVAILABLE;
            });
        } catch (RuntimeException failure) {
            throw unavailable();
        }
        if (result == null || result.contractVersion() != request.contractVersion()
                || !request.requestId().equals(result.requestId()) || result.listingId() != listingId
                || result.occurredMs() != occurredMs || result.listingVersion() < 0 || result.disposition() == null
                || Instant.now().getEpochSecond() >= expires) throw unavailable();
        return result;
    }

    private static AuthzException unavailable() { return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE); }
}
