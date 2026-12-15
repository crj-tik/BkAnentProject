package com.bkanent.listing.customer;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzDeadlines;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.rag.ListingViewingAppointmentRequest;
import com.bkanent.common.rag.ListingViewingAppointmentEligibilityRequest;
import com.bkanent.common.rag.RagActorMode;
import com.bkanent.common.rag.RagAuthEnvelope;
import com.bkanent.common.rag.RagCanonicalHash;
import com.bkanent.common.rag.RagException;
import com.bkanent.common.rag.RagOperation;
import com.bkanent.common.rag.RagRequestSigner;
import com.bkanent.common.rpc.ListingViewingAppointmentSource;
import com.bkanent.common.rpc.ListingViewingAppointmentRpcService;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;

@Component
public class ListingViewingAppointmentClient {
    private static final String CALLER = "listing-master-service";
    @DubboReference(check = false, parameters = {"serialization=fastjson2ctor"})
    private ListingViewingAppointmentRpcService customers;
    private final String keyId;
    private final byte[] key;

    public ListingViewingAppointmentClient(@Value("${listing.customer-verify.key-id:customer-verify-current}") String keyId,
            @Value("${listing.customer-verify.signing-secret:}") String secret) {
        this.keyId = keyId;
        this.key = secret.getBytes(StandardCharsets.UTF_8);
    }

    public ListingViewingAppointmentSource verify(String commandId, long listingId, long listingVersion, long inquiryId, long plannedMs) {
        AuthzRequestScope.requireOperation(ListingViewingAppointmentRequest.OPERATION);
        AuthzRequestScope.requireOperation(ListingViewingAppointmentRequest.CUSTOMER_OPERATION);
        var auth = AuthzRequestScope.requireCurrent();
        var context = auth.context();
        if (!CALLER.equals(context.audience()) || context.runId() != null || context.sessionId() != null) {
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        if (customers == null || keyId.isBlank() || key.length < 32) throw unavailable();
        long now = Instant.now().getEpochSecond();
        long expiry = Math.min(now + 20, AuthzDeadlines.effectiveDeadline(context, auth.snapshot(), auth.freshness()) - 1);
        if (expiry <= now) throw new AuthzException(AuthzErrorCode.EXPIRED);
        String id = UUID.randomUUID().toString();
        var request = new ListingViewingAppointmentRequest(ListingViewingAppointmentRequest.VERSION, id, commandId,
                listingId, listingVersion, inquiryId, plannedMs, AuthzCanonicalHash.signedResponseHash(auth));
        String digest = RagCanonicalHash.requestHash(request);
        var envelope = RagRequestSigner.sign(new RagAuthEnvelope(1, keyId, "customer-service", CALLER, RagOperation.READ,
                id, digest, RagActorMode.USER, context.actorId(), now, expiry, null, null), key);
        final ListingViewingAppointmentSource result;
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
        if (result == null || result.contractVersion() != ListingViewingAppointmentRequest.VERSION || !id.equals(result.requestId())
                || !digest.equals(result.requestHash()) || result.expiresAtEpochSecond() != expiry
                || result.buyerId() <= 0) throw unavailable();
        if (Instant.now().getEpochSecond() >= expiry) throw new AuthzException(AuthzErrorCode.EXPIRED);
        return result;
    }

    public ListingViewingAppointmentRpcService.Eligibility verifyEligibility(long listing,long inquiry) {
        AuthzRequestScope.requireOperation(ListingViewingAppointmentRequest.OPERATION);
        AuthzRequestScope.requireOperation(ListingViewingAppointmentRequest.CUSTOMER_OPERATION);
        var auth=AuthzRequestScope.requireCurrent();
        var context=auth.context();
        if (!CALLER.equals(context.audience()) || context.runId()!=null || context.sessionId()!=null) {
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        if (customers==null || keyId.isBlank() || key.length<32) throw unavailable();
        long now=Instant.now().getEpochSecond();
        long expires=Math.min(now+10,AuthzDeadlines.effectiveDeadline(context,auth.snapshot(),auth.freshness())-1);
        if (expires<=now) throw new AuthzException(AuthzErrorCode.EXPIRED);
        String requestId=UUID.randomUUID().toString();
        var request=new ListingViewingAppointmentEligibilityRequest(ListingViewingAppointmentEligibilityRequest.VERSION,requestId,
                listing,inquiry,AuthzCanonicalHash.signedResponseHash(auth));
        var digest=RagCanonicalHash.requestHash(request);
        var envelope=RagRequestSigner.sign(new RagAuthEnvelope(1,keyId,"customer-service",CALLER,RagOperation.READ,
                requestId,digest,RagActorMode.USER,context.actorId(),now,expires,null,null),key);
        final ListingViewingAppointmentRpcService.Eligibility reply;
        try { reply=customers.confirmEligibility(request,envelope,auth); }
        catch (RagException denied) {
            throw new AuthzException(switch (denied.code()) {
                case FORBIDDEN,NOT_FOUND -> AuthzErrorCode.PERMISSION_DENIED;
                case AUTHENTICATION_EXPIRED -> AuthzErrorCode.EXPIRED;
                default -> AuthzErrorCode.AUTHORIZATION_UNAVAILABLE;
            });
        } catch (RuntimeException unavailable) { throw unavailable(); }
        if (reply==null || reply.contractVersion()!=ListingViewingAppointmentEligibilityRequest.VERSION
                || !requestId.equals(reply.requestId()) || !digest.equals(reply.requestHash()) || expires!=reply.expiresAtEpochSecond()) {
            throw unavailable();
        }
        if (Instant.now().getEpochSecond()>=expires) throw new AuthzException(AuthzErrorCode.EXPIRED);
        return reply;
    }

    private static AuthzException unavailable() { return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE); }
}
