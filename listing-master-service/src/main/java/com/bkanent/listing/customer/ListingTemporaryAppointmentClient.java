package com.bkanent.listing.customer;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzDeadlines;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.rag.ListingTemporaryAppointmentRequest;
import com.bkanent.common.rag.RagActorMode;
import com.bkanent.common.rag.RagAuthEnvelope;
import com.bkanent.common.rag.RagCanonicalHash;
import com.bkanent.common.rag.RagException;
import com.bkanent.common.rag.RagOperation;
import com.bkanent.common.rag.RagRequestSigner;
import com.bkanent.common.rpc.ListingTemporaryAppointmentRpcService;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;

@Component
public class ListingTemporaryAppointmentClient {
    private static final String CALLER = "listing-master-service";
    @DubboReference(check = false, retries = 0, timeout = 1500, parameters = {"serialization=fastjson2ctor"})
    private ListingTemporaryAppointmentRpcService customers;
    private final String keyId;
    private final byte[] key;

    public ListingTemporaryAppointmentClient(@Value("${listing.customer-verify.key-id:customer-verify-current}") String keyId,
            @Value("${listing.customer-verify.signing-secret:}") String secret) {
        this.keyId = keyId;
        this.key = secret == null ? new byte[0] : secret.getBytes(StandardCharsets.UTF_8);
    }

    public ListingTemporaryAppointmentRpcService.Proof verify(String commandId, long listingId, long listingVersion, UUID temporaryBuyerRef, long plannedMs) {
        AuthzRequestScope.requireOperation(ListingTemporaryAppointmentRequest.LISTING_OPERATION);
        AuthzRequestScope.requireOperation(ListingTemporaryAppointmentRequest.CUSTOMER_OPERATION);
        var auth = AuthzRequestScope.requireCurrent();
        var context = auth.context();
        if (!CALLER.equals(context.audience()) || context.runId() != null || context.sessionId() != null) {
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        if (customers == null || keyId == null || keyId.isBlank() || key.length < 32) throw unavailable();
        long now = Instant.now().getEpochSecond();
        long expiry = Math.min(now + 20, AuthzDeadlines.effectiveDeadline(context, auth.snapshot(), auth.freshness()) - 1);
        if (expiry <= now) throw new AuthzException(AuthzErrorCode.EXPIRED);
        String id = UUID.randomUUID().toString();
        var request = new ListingTemporaryAppointmentRequest(ListingTemporaryAppointmentRequest.VERSION, id, commandId,
                listingId, listingVersion, temporaryBuyerRef.toString(), plannedMs, AuthzCanonicalHash.signedResponseHash(auth));
        String digest = RagCanonicalHash.requestHash(request);
        var envelope = RagRequestSigner.sign(new RagAuthEnvelope(1, keyId, "customer-service", CALLER, RagOperation.READ,
                id, digest, RagActorMode.USER, context.actorId(), now, expiry, null, null), key);
        final ListingTemporaryAppointmentRpcService.Proof result;
        try {
            result = customers.confirmSource(request, envelope, auth);
        } catch (RagException ex) {
            throw new AuthzException(switch (ex.code()) {
                case FORBIDDEN, NOT_FOUND -> AuthzErrorCode.PERMISSION_DENIED;
                case AUTHENTICATION_EXPIRED -> AuthzErrorCode.EXPIRED;
                default -> AuthzErrorCode.AUTHORIZATION_UNAVAILABLE;
            });
        } catch (RuntimeException ex) {
            throw unavailable();
        }
        if (result == null || result.contractVersion() != ListingTemporaryAppointmentRequest.VERSION || !id.equals(result.requestId())
                || !digest.equals(result.requestHash()) || result.expiresAtEpochSecond() != expiry) throw unavailable();
        if (Instant.now().getEpochSecond() >= expiry) throw new AuthzException(AuthzErrorCode.EXPIRED);
        return result;
    }

    private static AuthzException unavailable() { return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE); }
}
