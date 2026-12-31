package com.bkanent.listing.customer;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzDeadlines;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.authz.SigningRegistrationQualification;
import com.bkanent.common.rag.ListingSigningIdentityRequest;
import com.bkanent.common.rag.ListingSigningBuyerRequest;
import com.bkanent.common.rag.ListingSigningSellerRequest;
import com.bkanent.common.rag.ListingSigningCorrectionIdentityRequest;
import com.bkanent.common.rag.RagActorMode;
import com.bkanent.common.rag.RagAuthEnvelope;
import com.bkanent.common.rag.RagCanonicalHash;
import com.bkanent.common.rag.RagException;
import com.bkanent.common.rag.RagOperation;
import com.bkanent.common.rag.RagRequestSigner;
import com.bkanent.common.rag.RagSigningKey;
import com.bkanent.common.rpc.ListingSigningIdentityReceipt;
import com.bkanent.common.rpc.ListingSigningBuyerReceipt;
import com.bkanent.common.rpc.ListingSigningSellerReceipt;
import com.bkanent.common.rpc.ListingSigningCorrectionIdentityReceipt;
import com.bkanent.common.rpc.ListingSigningIdentityRpcService;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.bkanent.common.listing.StudioSigningPreparation;
import com.bkanent.common.listing.StudioSigningPreparation.*;
import com.bkanent.common.authz.StudioScopedAction;
import com.bkanent.common.rpc.StudioSigningIdentityRpc;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import java.util.Set;

@Component
public class ListingSigningIdentityClient {
    private static final String CALLER = "listing-master-service";
    @DubboReference(check = false, parameters = {"serialization=fastjson2ctor"})
    private ListingSigningIdentityRpcService customers;
    private final String keyId;
    private final byte[] key;

    public ListingSigningIdentityClient(@Value("${listing.customer-verify.key-id:customer-verify-current}") String keyId,
            @Value("${listing.customer-verify.signing-secret:}") String secret) {
        this.keyId = keyId;
        this.key = secret.getBytes(StandardCharsets.UTF_8);
    }

    @DubboReference(check=false,retries=0,parameters={"serialization=fastjson2ctor"})
    private StudioSigningIdentityRpc studioParties;
    public ListingSigningIdentityReceipt studioPair(Target t,long seller,StudioScopedAction.Command c,StudioScopedAction.Delegation d,Read read,AuthzResponse auth,long deadline){
        if(studioParties==null||key.length<32||keyId.isBlank())throw unavailable();
        long at=Instant.now().getEpochSecond(),until=Math.min(deadline,at+12);String actor=Long.toString(AuthzRequestScope.actorId());
        var p=new Parties(UUID.randomUUID().toString(),t,seller,c!=null?c.digest():read.digest());
        var env=StudioSigningPreparation.sign(keyId,key,"customer-service",CALLER,RagOperation.READ,p.requestId(),p.digest(),actor,until);
        var reply=c!=null?studioParties.check(p,c,d,env):studioParties.read(p,read,auth,env);
        if(reply==null||reply.receipt()==null||reply.receipt().expiresAtEpochSecond()!=until||
                reply.proof()==null||!keyId.equals(reply.proof().keyId()))throw unavailable();
        StudioSigningPreparation.verify(reply.proof(),key,CALLER,"customer-service",RagOperation.READ,p.requestId(),p.result(reply.receipt()),actor,at,until);
        return reply.receipt();
    }
    public ListingSigningIdentityReceipt verify(String commandId, long listingId, long listingVersion, long buyer, long seller) {
        return verify(commandId,listingId,listingVersion,buyer,seller,null);
    }

    public ListingSigningIdentityReceipt verify(String commandId, long listingId, long listingVersion, long buyer, long seller,com.bkanent.common.rpc.ListingProjectEvidence project) {
        AuthzRequestScope.requireOperation(ListingSigningIdentityRequest.OPERATION);
        AuthzRequestScope.requireOperation(ListingSigningIdentityRequest.CUSTOMER_OPERATION);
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
        var request = new ListingSigningIdentityRequest(ListingSigningIdentityRequest.VERSION, id, commandId,
                listingId, listingVersion, buyer, seller, AuthzCanonicalHash.signedResponseHash(auth),project);
        String digest = RagCanonicalHash.requestHash(request);
        var envelope = RagRequestSigner.sign(new RagAuthEnvelope(1, keyId, "customer-service", CALLER, RagOperation.READ,
                id, digest, RagActorMode.USER, context.actorId(), now, expiry, null, null), key);
        final ListingSigningIdentityReceipt result;
        try {
            result = customers.precheck(request, envelope, auth);
        } catch (RagException ex) {
            if(ex.code()==com.bkanent.common.rag.RagErrorCode.SOURCE_VERSION_CONFLICT && "buyerInquiry".equals(ex.field()))
                throw com.bkanent.listing.service.ListingDelistConflict.BUYER_INQUIRY_REQUIRED.failure();
            throw new AuthzException(switch (ex.code()) {
                case FORBIDDEN, NOT_FOUND -> AuthzErrorCode.PERMISSION_DENIED;
                case AUTHENTICATION_EXPIRED -> AuthzErrorCode.EXPIRED;
                default -> AuthzErrorCode.AUTHORIZATION_UNAVAILABLE;
            });
        } catch (RuntimeException ex) {
            throw unavailable();
        }
        if (result == null || result.contractVersion() != ListingSigningIdentityRequest.VERSION || !id.equals(result.requestId())
                || !digest.equals(result.requestHash()) || result.expiresAtEpochSecond() != expiry
                || !valid(result.buyer(), buyer) || !valid(result.seller(), seller)
                || result.buyer().attestationId().equals(result.seller().attestationId())) throw unavailable();
        if (Instant.now().getEpochSecond() >= expiry) throw new AuthzException(AuthzErrorCode.EXPIRED);
        return result;
    }

    public ListingSigningBuyerReceipt verifyBuyer(String commandId, long listingId, long listingVersion,
                                                   UUID collaborationId, long collaborationVersion, long buyer) {
        return verifyBuyer(commandId,listingId,listingVersion,collaborationId,collaborationVersion,buyer,null);
    }

    public ListingSigningBuyerReceipt verifyBuyer(String commandId, long listingId, long listingVersion,
                                                   UUID collaborationId,long collaborationVersion,long buyer,com.bkanent.common.rpc.ListingProjectEvidence project) {
        AuthzRequestScope.requireOperation(ListingSigningBuyerRequest.OPERATION);
        AuthzRequestScope.requireOperation(ListingSigningBuyerRequest.CUSTOMER_OPERATION);
        var auth = AuthzRequestScope.requireCurrent();
        var context = auth.context();
        if (!CALLER.equals(context.audience()) || context.runId() != null || context.sessionId() != null) {
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        if (customers == null || keyId.isBlank() || key.length < 32) throw unavailable();
        long now = Instant.now().getEpochSecond();
        long expiry = Math.min(now + 12, AuthzDeadlines.effectiveDeadline(context, auth.snapshot(), auth.freshness()) - 1);
        if (expiry <= now) throw new AuthzException(AuthzErrorCode.EXPIRED);
        String id = UUID.randomUUID().toString();
        var request = new ListingSigningBuyerRequest(ListingSigningBuyerRequest.VERSION, id, commandId, listingId,
                listingVersion, collaborationId.toString(), collaborationVersion, buyer, AuthzCanonicalHash.signedResponseHash(auth),project);
        String digest = RagCanonicalHash.requestHash(request);
        var envelope = RagRequestSigner.sign(new RagAuthEnvelope(1, keyId, "customer-service", CALLER, RagOperation.READ,
                id, digest, RagActorMode.USER, context.actorId(), now, expiry, null, null), key);
        final ListingSigningBuyerReceipt result;
        try {
            result = customers.checkOwnBuyer(request, envelope, auth);
        } catch (RagException ex) {
            if(ex.code()==com.bkanent.common.rag.RagErrorCode.SOURCE_VERSION_CONFLICT && "buyerInquiry".equals(ex.field()))
                throw com.bkanent.listing.service.ListingDelistConflict.BUYER_INQUIRY_REQUIRED.failure();
            throw new AuthzException(switch (ex.code()) {
                case FORBIDDEN, NOT_FOUND -> AuthzErrorCode.PERMISSION_DENIED;
                case AUTHENTICATION_EXPIRED -> AuthzErrorCode.EXPIRED;
                default -> AuthzErrorCode.AUTHORIZATION_UNAVAILABLE;
            });
        } catch (RuntimeException ex) {
            throw unavailable();
        }
        // 防止旧核验响应或另一笔核验结果被当作本次本人证明。
        if (result == null || result.contractVersion() != ListingSigningBuyerRequest.VERSION || !id.equals(result.requestId())
                || !digest.equals(result.requestHash()) || result.expiresAtEpochSecond() != expiry
                || !valid(result.buyer(), buyer)) throw unavailable();
        if (Instant.now().getEpochSecond() >= expiry) throw new AuthzException(AuthzErrorCode.EXPIRED);
        return result;
    }

    public ListingSigningSellerReceipt verifySeller(String commandId, long listingId, long listingVersion,
                                                   UUID collaborationId, long collaborationVersion, long seller) {
        AuthzRequestScope.requireOperation(ListingSigningSellerRequest.OPERATION);
        AuthzRequestScope.requireOperation(ListingSigningSellerRequest.CUSTOMER_OPERATION);
        var auth = AuthzRequestScope.requireCurrent();
        var context = auth.context();
        if (!CALLER.equals(context.audience()) || context.runId() != null || context.sessionId() != null) {
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        if (customers == null || keyId.isBlank() || key.length < 32) throw unavailable();
        long now = Instant.now().getEpochSecond();
        long expiry = Math.min(now + 12, AuthzDeadlines.effectiveDeadline(context, auth.snapshot(), auth.freshness()) - 1);
        if (expiry <= now) throw new AuthzException(AuthzErrorCode.EXPIRED);
        String id = UUID.randomUUID().toString();
        var request = new ListingSigningSellerRequest(ListingSigningSellerRequest.VERSION, id, commandId, listingId,
                listingVersion, collaborationId.toString(), collaborationVersion, seller, AuthzCanonicalHash.signedResponseHash(auth));
        String digest = RagCanonicalHash.requestHash(request);
        var envelope = RagRequestSigner.sign(new RagAuthEnvelope(1, keyId, "customer-service", CALLER, RagOperation.READ,
                id, digest, RagActorMode.USER, context.actorId(), now, expiry, null, null), key);
        final ListingSigningSellerReceipt result;
        try {
            result = customers.checkOwnSeller(request, envelope, auth);
        } catch (RagException ex) {
            if(ex.code()==com.bkanent.common.rag.RagErrorCode.SOURCE_VERSION_CONFLICT && "buyerInquiry".equals(ex.field()))
                throw com.bkanent.listing.service.ListingDelistConflict.BUYER_INQUIRY_REQUIRED.failure();
            throw new AuthzException(switch (ex.code()) {
                case FORBIDDEN, NOT_FOUND -> AuthzErrorCode.PERMISSION_DENIED;
                case AUTHENTICATION_EXPIRED -> AuthzErrorCode.EXPIRED;
                default -> AuthzErrorCode.AUTHORIZATION_UNAVAILABLE;
            });
        } catch (RuntimeException ex) {
            throw unavailable();
        }
        // 验明本次核验绑定的正是 Listing 所取的当前业主。
        if (result == null || result.contractVersion() != ListingSigningSellerRequest.VERSION || !id.equals(result.requestId())
                || !digest.equals(result.requestHash()) || result.expiresAtEpochSecond() != expiry
                || !valid(result.seller(), seller)) throw unavailable();
        if (Instant.now().getEpochSecond() >= expiry) throw new AuthzException(AuthzErrorCode.EXPIRED);
        return result;
    }

    public long verifyRegistrationQualification(SigningRegistrationQualification.Request request,
                                               SigningRegistrationQualification.Grant grant) {
        return verifyQualification(grant, SigningRegistrationQualification.OPERATION,
                auth -> SigningRegistrationQualification.customerHash(request, grant, auth),
                (envelope, auth) -> customers.checkRegistrationQualification(request, grant, envelope, auth));
    }

    public long verifyCorrectionQualification(SigningRegistrationQualification.CorrectionRequest request,
                                               SigningRegistrationQualification.Grant grant) {
        return verifyQualification(grant, SigningRegistrationQualification.RESUBMIT_CORRECTION,
                auth -> SigningRegistrationQualification.customerHash(request, grant, auth),
                (envelope, auth) -> customers.checkCorrectionQualification(request, grant, envelope, auth));
    }

    private long verifyQualification(SigningRegistrationQualification.Grant grant, String operation,
            java.util.function.Function<AuthzResponse, String> hash,
            java.util.function.BiFunction<RagAuthEnvelope, AuthzResponse, RagAuthEnvelope> rpc) {
        AuthzRequestScope.requireOperation(operation);
        AuthzRequestScope.requireOperation(SigningRegistrationQualification.IDENTITY);
        var auth = AuthzRequestScope.requireCurrent();
        var context = auth.context();
        if (!CALLER.equals(context.audience()) || context.runId() != null || context.sessionId() != null) {
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        if (customers == null || keyId.isBlank() || key.length < 32) throw unavailable();
        long now = Instant.now().getEpochSecond();
        long expiry = Math.min(grant.receipt().expiresAtEpochSecond(),
                AuthzDeadlines.effectiveDeadline(context, auth.snapshot(), auth.freshness()) - 1);
        if (expiry <= now) throw new AuthzException(AuthzErrorCode.EXPIRED);
        String id = UUID.randomUUID().toString();
        String customerService = "customer-service";
        String digest = hash.apply(auth);
        var requestProof = RagRequestSigner.sign(new RagAuthEnvelope(1, keyId, customerService, CALLER, RagOperation.READ,
                id, digest, RagActorMode.USER, context.actorId(), now, expiry, null, null), key);
        final RagAuthEnvelope result;
        try {
            result = rpc.apply(requestProof, auth);
        } catch (RagException ex) {
            if(ex.code()==com.bkanent.common.rag.RagErrorCode.SOURCE_VERSION_CONFLICT && "buyerInquiry".equals(ex.field()))
                throw com.bkanent.listing.service.ListingDelistConflict.BUYER_INQUIRY_REQUIRED.failure();
            throw new AuthzException(switch (ex.code()) {
                case FORBIDDEN, NOT_FOUND -> AuthzErrorCode.PERMISSION_DENIED;
                case AUTHENTICATION_EXPIRED -> AuthzErrorCode.EXPIRED;
                default -> AuthzErrorCode.AUTHORIZATION_UNAVAILABLE;
            });
        } catch (RuntimeException ex) {
            throw unavailable();
        }
        // 只接受 Customer 对本次挑战签发的同笔结论，回执不给客户端。
        if (result == null || result.actorMode() != RagActorMode.USER || !context.actorId().equals(result.actorId())
                || result.expiresAtEpochSecond() != expiry || result.issuedAtEpochSecond() < now) throw unavailable();
        if (Instant.now().getEpochSecond() >= expiry) throw new AuthzException(AuthzErrorCode.EXPIRED);
        try {
            RagRequestSigner.verify(result, SigningRegistrationQualification.checkedHash(digest), CALLER,
                    RagOperation.READ, id, null, new RagSigningKey(keyId, customerService, null, Set.of(RagOperation.READ), key), Instant.now());
        } catch (RagException ex) {
            throw unavailable();
        }
        return expiry;
    }

    public ListingSigningCorrectionIdentityReceipt verifyCorrection(long listing, long listingVersion, UUID signing,
            long registrationRevision, UUID proposal, long proposalVersion, String snapshotHash, boolean seller, long profile) {
        AuthzRequestScope.requireOperation(ListingSigningCorrectionIdentityRequest.OPERATION);
        AuthzRequestScope.requireOperation(ListingSigningCorrectionIdentityRequest.IDENTITY);
        var auth = AuthzRequestScope.requireCurrent();
        var context = auth.context();
        if (!CALLER.equals(context.audience()) || context.runId() != null || context.sessionId() != null) {
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        if (customers == null || keyId.isBlank() || key.length < 32) throw unavailable();
        long now = Instant.now().getEpochSecond();
        long expiry = Math.min(now + 8, AuthzDeadlines.effectiveDeadline(context, auth.snapshot(), auth.freshness()) - 1);
        if (expiry <= now) throw new AuthzException(AuthzErrorCode.EXPIRED);
        var request = new ListingSigningCorrectionIdentityRequest(ListingSigningCorrectionIdentityRequest.VERSION,
                UUID.randomUUID().toString(), listing, listingVersion, signing.toString(), registrationRevision, proposal.toString(),
                proposalVersion, snapshotHash, seller, profile, AuthzCanonicalHash.signedResponseHash(auth));
        String digest = RagCanonicalHash.requestHash(request);
        var envelope = RagRequestSigner.sign(new RagAuthEnvelope(1, keyId, "customer-service", CALLER, RagOperation.READ,
                request.requestId(), digest, RagActorMode.USER, context.actorId(), now, expiry, null, null), key);
        final ListingSigningCorrectionIdentityReceipt result;
        try {
            result = customers.checkOwnCorrectionParty(request, envelope, auth);
        } catch (RagException ex) {
            if(ex.code()==com.bkanent.common.rag.RagErrorCode.SOURCE_VERSION_CONFLICT && "buyerInquiry".equals(ex.field()))
                throw com.bkanent.listing.service.ListingDelistConflict.BUYER_INQUIRY_REQUIRED.failure();
            throw new AuthzException(switch (ex.code()) {
                case FORBIDDEN, NOT_FOUND -> AuthzErrorCode.PERMISSION_DENIED;
                case AUTHENTICATION_EXPIRED -> AuthzErrorCode.EXPIRED;
                default -> AuthzErrorCode.AUTHORIZATION_UNAVAILABLE;
            });
        } catch (RuntimeException ex) {
            throw unavailable();
        }
        // 只接受匹配本次快照挑战和档案的短核验；不是可复用的对侧凭证。
        if (result == null || result.contractVersion() != ListingSigningCorrectionIdentityRequest.VERSION
                || !request.requestId().equals(result.requestId()) || !digest.equals(result.requestHash())
                || result.expiresAtEpochSecond() != expiry || !valid(result.party(), profile)) throw unavailable();
        if (Instant.now().getEpochSecond() >= expiry) throw new AuthzException(AuthzErrorCode.EXPIRED);
        return result;
    }

    private static boolean valid(ListingSigningIdentityReceipt.Party party, long profileId) {
        return party != null && party.profileId() == profileId && party.identityRevision() >= 0 && party.attestationId() != null
                && party.attestationId().matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}");
    }
    private static AuthzException unavailable() { return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE); }
}
