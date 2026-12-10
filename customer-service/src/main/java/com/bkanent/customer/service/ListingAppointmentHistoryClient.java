package com.bkanent.customer.service;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.ListingAppointmentHistoryRpcService;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Component
public class ListingAppointmentHistoryClient {
    @DubboReference(check = false, retries = 0, timeout = 1500, parameters = {"serialization=fastjson2ctor"})
    private ListingAppointmentHistoryRpcService listings;
    private final String keyId;
    private final byte[] secret;

    public ListingAppointmentHistoryClient(
            @Value("${customer.listing-read.key-id:customer-read-current}") String keyId,
            @Value("${customer.listing-read.signing-secret:}") String secret) {
        this.keyId = keyId;
        this.secret = secret == null ? new byte[0] : secret.getBytes(StandardCharsets.UTF_8);
    }

    public Page history(UUID buyerRef, int limit, String after, String archiveDigest) {
        AuthzRequestScope.requireOperation(ListingAppointmentHistoryRequest.APPOINTMENT_READ);
        AuthzRequestScope.requireOperation(AuthzRequestScope.hasOperation("listing.read.all") ? "listing.read.all" : "listing.read");
        var authorization = AuthzRequestScope.requireCurrent();
        var context = authorization.context();
        if (!ListingAppointmentHistoryRequest.CUSTOMER.equals(context.audience())
                || context.runId() != null || context.sessionId() != null) {
            throw new AuthzException(AuthzErrorCode.AUTHENTICATION_FAILED);
        }
        ListingAppointmentHistoryRequest request;
        try {
            request = new ListingAppointmentHistoryRequest(1, UUID.randomUUID().toString(), buyerRef.toString(),
                    limit, after, archiveDigest, AuthzCanonicalHash.signedResponseHash(authorization));
        } catch (RagException invalid) {
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }
        if (listings == null || keyId == null || keyId.isBlank() || secret.length < 32) throw unavailable();
        long now = Instant.now().getEpochSecond();
        long expires = Math.min(now + 10, Math.min(context.expiresAtEpochSecond(),
                Math.min(context.runHardDeadlineEpochSecond(), authorization.freshness().notAfterEpochSecond())));
        if (authorization.snapshot().grantDeadlineEpochSecond() != null) {
            expires = Math.min(expires, authorization.snapshot().grantDeadlineEpochSecond());
        }
        if (expires <= now) throw new AuthzException(AuthzErrorCode.EXPIRED);
        String hash = RagCanonicalHash.requestHash(request);
        var envelope = RagRequestSigner.sign(new RagAuthEnvelope(1, keyId, ListingAppointmentHistoryRequest.LISTING,
                ListingAppointmentHistoryRequest.CUSTOMER, RagOperation.READ, request.requestId(),
                hash, RagActorMode.USER, context.actorId(), now, expires, null, null), secret);
        ListingAppointmentHistoryRpcService.Result result;
        try {
            result = listings.history(request, envelope, authorization);
        } catch (RagException failure) {
            throw new AuthzException(switch (failure.code()) {
                case INVALID_ARGUMENT -> AuthzErrorCode.INVALID_ARGUMENT;
                case FORBIDDEN -> AuthzErrorCode.PERMISSION_DENIED;
                case AUTHENTICATION_EXPIRED -> AuthzErrorCode.EXPIRED;
                default -> AuthzErrorCode.AUTHORIZATION_UNAVAILABLE;
            });
        } catch (RuntimeException failure) {
            throw unavailable();
        }
        if (Instant.now().getEpochSecond() >= expires) throw new AuthzException(AuthzErrorCode.EXPIRED);
        if (result == null || result.contractVersion() != request.contractVersion()
                || !request.requestId().equals(result.requestId()) || !hash.equals(result.requestHash())
                || result.items() == null || result.items().size() > limit) throw unavailable();
        var items = result.items();
        if (result.nextAfter() != null) {
            if (items.size() != limit) throw unavailable();
            var last = items.get(items.size() - 1);
            if (!(last.createdMs() + "~" + last.appointmentId()).equals(result.nextAfter())) throw unavailable();
        }
        return new Page(items, result.nextAfter());
    }

    private static AuthzException unavailable() { return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE); }

    public record Page(List<ListingAppointmentHistoryRpcService.Appointment> items, String nextAfter) {}
}
