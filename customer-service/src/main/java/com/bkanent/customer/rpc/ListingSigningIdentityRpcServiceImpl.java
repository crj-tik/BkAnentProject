package com.bkanent.customer.rpc;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.authz.SigningRegistrationQualification;
import com.bkanent.common.rag.ListingSigningIdentityRequest;
import com.bkanent.common.rag.ListingSigningBuyerRequest;
import com.bkanent.common.rag.ListingSigningSellerRequest;
import com.bkanent.common.rag.ListingSigningCorrectionIdentityRequest;
import com.bkanent.common.rag.RagAuthEnvelope;
import com.bkanent.common.rag.RagCanonicalHash;
import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.bkanent.common.rpc.ListingSigningIdentityReceipt;
import com.bkanent.common.rpc.ListingSigningBuyerReceipt;
import com.bkanent.common.rpc.ListingSigningSellerReceipt;
import com.bkanent.common.rpc.ListingSigningCorrectionIdentityReceipt;
import com.bkanent.common.rpc.ListingSigningIdentityRpcService;
import com.bkanent.customer.service.CustomerIdentityAttestationService;
import org.apache.dubbo.config.annotation.DubboService;

import java.time.Instant;

@DubboService(serialization = "fastjson2ctor", preferSerialization = "fastjson2ctor")
public class ListingSigningIdentityRpcServiceImpl implements ListingSigningIdentityRpcService {
    private final CustomerRpcIdentity identity;
    private final CustomerIdentityAttestationService attestations;

    public ListingSigningIdentityRpcServiceImpl(CustomerRpcIdentity identity, CustomerIdentityAttestationService attestations) {
        this.identity = identity;
        this.attestations = attestations;
    }

    private com.bkanent.common.authz.HrHandoffCompletionEvidence.Pin waitlistListing,waitlistCustomer;
    private java.security.PrivateKey waitlistSigner;

    @org.springframework.beans.factory.annotation.Autowired
    void configureWaitlistFacts(org.springframework.core.env.Environment env){
        String p="customer.signing-waitlist-current.";
        if(!env.getProperty(com.bkanent.common.authz.SigningWaitlistQualification.CUSTOMER_SWITCH,Boolean.class,false))return;
        var listing=new com.bkanent.common.authz.HrHandoffCompletionEvidence.Pin(env.getRequiredProperty(p+"listing-key-id"),
                com.bkanent.common.security.ServiceIdentityCrypto.decodePublicKey(env.getRequiredProperty(p+"listing-public-key")));
        var customer=new com.bkanent.common.authz.HrHandoffCompletionEvidence.Pin(env.getRequiredProperty(p+"key-id"),
                com.bkanent.common.security.ServiceIdentityCrypto.decodePublicKey(env.getRequiredProperty(p+"public-key")));
        if(listing.key().equals(customer.key()))throw new IllegalStateException("候补资格签名双方必须使用独立密钥");
        waitlistSigner=com.bkanent.common.security.ServiceIdentityCrypto.loadPrivateKey(java.nio.file.Path.of(
                env.getRequiredProperty(p+"private-key-file")));
        waitlistListing=listing;waitlistCustomer=customer;
    }

    @Override
    public com.bkanent.common.authz.SigningWaitlistQualification.SignedResult checkSigningWaitlistFacts(
            com.bkanent.common.authz.SigningWaitlistQualification.Target target,com.bkanent.common.authz.CallerProof proof){
        if(waitlistListing==null||target==null||proof==null)throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        var op=com.bkanent.common.authz.AuthzRpcOperation.CHECK_SIGNING_WAITLIST_CUSTOMER;
        String listing=com.bkanent.common.authz.SigningWaitlistQualification.LISTING, customer=com.bkanent.common.authz.SigningWaitlistQualification.CUSTOMER;
        // 只读证据 RPC 不创建或模拟经纪人的授权上下文。
        var pin=java.util.Map.of(waitlistListing.id(),waitlistListing.key());
        com.bkanent.common.authz.AuthzSignature.verifyCallerProof(proof,listing,customer,op,target.order().toString(),target.digest(),
                proof.nonce(),java.util.Set.of(op),pin,Instant.now());
        var verdict=attestations.currentWaitlistFacts(target);
        com.bkanent.common.authz.AuthzSignature.verifyCallerProof(proof,listing,customer,op,target.order().toString(),target.digest(),
                proof.nonce(),java.util.Set.of(op),pin,Instant.now());
        return com.bkanent.common.authz.SigningWaitlistQualification.SignedResult.sign(customer,target,proof,verdict,
                Instant.now(),waitlistCustomer.id(),waitlistSigner);
    }

    @Override
    public ListingSigningIdentityReceipt precheck(ListingSigningIdentityRequest request, RagAuthEnvelope envelope, AuthzResponse authorization) {
        if (request == null) throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        String hash = RagCanonicalHash.requestHash(request);
        var caller = identity.verifyListingCommandCaller(request.requestId(), hash, request.authorizationEvidenceHash(),
                ListingSigningIdentityRequest.OPERATION, ListingSigningIdentityRequest.CUSTOMER_OPERATION, envelope, authorization);
        final CustomerIdentityAttestationService.SigningPair pair;
        try {
            // Deliberately ignores businessWide. Both profiles must belong to the same verified handler.
            pair = attestations.requirePairForVerifiedListing(request.buyerProfileId(), request.sellerProfileId(),
                    caller.actorUserId(), caller.brokerId());
        } catch (AuthzException ex) {
            throw new RagException(ex.code() == AuthzErrorCode.AUTHORIZATION_UNAVAILABLE
                    ? RagErrorCode.DEPENDENCY_UNAVAILABLE : RagErrorCode.FORBIDDEN);
        } catch (RuntimeException ex) {
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        if (Instant.now().getEpochSecond() >= envelope.expiresAtEpochSecond()) {
            throw new RagException(RagErrorCode.AUTHENTICATION_EXPIRED);
        }
        return new ListingSigningIdentityReceipt(ListingSigningIdentityRequest.VERSION, request.requestId(), hash,
                envelope.expiresAtEpochSecond(), party(pair.buyer()), party(pair.seller()));
    }

    @Override
    public ListingSigningBuyerReceipt checkOwnBuyer(ListingSigningBuyerRequest request, RagAuthEnvelope envelope,
                                                    AuthzResponse authorization) {
        if (request == null) throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        String hash = RagCanonicalHash.requestHash(request);
        var caller = identity.verifyListingCommandCaller(request.requestId(), hash, request.authorizationEvidenceHash(),
                ListingSigningBuyerRequest.OPERATION, ListingSigningBuyerRequest.CUSTOMER_OPERATION, envelope, authorization);
        final CustomerIdentityAttestationService.SigningParty buyer;
        try {
            // 仅使用已验签的操作者，不接受从业务载荷传来的归属。
            buyer = attestations.requireOwnBuyerForVerifiedCollaboration(request.buyerProfileId(),
                    caller.actorUserId(), caller.brokerId());
        } catch (AuthzException ex) {
            throw new RagException(ex.code() == AuthzErrorCode.AUTHORIZATION_UNAVAILABLE
                    ? RagErrorCode.DEPENDENCY_UNAVAILABLE : RagErrorCode.FORBIDDEN);
        } catch (RuntimeException ex) {
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        if (Instant.now().getEpochSecond() >= envelope.expiresAtEpochSecond()) {
            throw new RagException(RagErrorCode.AUTHENTICATION_EXPIRED);
        }
        return new ListingSigningBuyerReceipt(ListingSigningBuyerRequest.VERSION, request.requestId(), hash,
                envelope.expiresAtEpochSecond(), party(buyer));
    }

    @Override
    public ListingSigningSellerReceipt checkOwnSeller(ListingSigningSellerRequest request, RagAuthEnvelope envelope,
                                                    AuthzResponse authorization) {
        if (request == null) throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        String hash = RagCanonicalHash.requestHash(request);
        var caller = identity.verifyListingCommandCaller(request.requestId(), hash, request.authorizationEvidenceHash(),
                ListingSigningSellerRequest.OPERATION, ListingSigningSellerRequest.CUSTOMER_OPERATION, envelope, authorization);
        final CustomerIdentityAttestationService.SigningParty seller;
        try {
            // 只查当前操作者经办的已核验业主，不返回买方资料。
            seller = attestations.requireOwnSellerForVerifiedCollaboration(request.sellerProfileId(),
                    caller.actorUserId(), caller.brokerId());
        } catch (AuthzException ex) {
            throw new RagException(ex.code() == AuthzErrorCode.AUTHORIZATION_UNAVAILABLE
                    ? RagErrorCode.DEPENDENCY_UNAVAILABLE : RagErrorCode.FORBIDDEN);
        } catch (RuntimeException ex) {
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        if (Instant.now().getEpochSecond() >= envelope.expiresAtEpochSecond()) {
            throw new RagException(RagErrorCode.AUTHENTICATION_EXPIRED);
        }
        return new ListingSigningSellerReceipt(ListingSigningSellerRequest.VERSION, request.requestId(), hash,
                envelope.expiresAtEpochSecond(), party(seller));
    }

    @Override
    public RagAuthEnvelope checkRegistrationQualification(SigningRegistrationQualification.Request request,
            SigningRegistrationQualification.Grant grant, RagAuthEnvelope envelope, AuthzResponse authorization) {
        var caller = identity.verifyRegistrationQualification(request, grant, envelope, authorization);
        try {
            attestations.requireCurrentRegistrationQualification(request, caller.actorUserId(), caller.brokerId(),
                    grant.receipt().buyerBrokerId());
        } catch (AuthzException ex) {
            throw new RagException(ex.code() == AuthzErrorCode.AUTHORIZATION_UNAVAILABLE
                    ? RagErrorCode.DEPENDENCY_UNAVAILABLE : RagErrorCode.FORBIDDEN);
        } catch (RuntimeException ex) {
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        return identity.signRegistrationChecked(envelope);
    }

    @Override
    public RagAuthEnvelope checkCorrectionQualification(SigningRegistrationQualification.CorrectionRequest request,
            SigningRegistrationQualification.Grant grant, RagAuthEnvelope envelope, AuthzResponse authorization) {
        var caller = identity.verifyCorrectionQualification(request, grant, envelope, authorization);
        try {
            attestations.requireCurrentCorrectionQualification(request, caller.actorUserId(), caller.brokerId(),
                    grant.receipt().buyerBrokerId());
        } catch (AuthzException ex) {
            throw new RagException(ex.code() == AuthzErrorCode.AUTHORIZATION_UNAVAILABLE
                    ? RagErrorCode.DEPENDENCY_UNAVAILABLE : RagErrorCode.FORBIDDEN);
        } catch (RuntimeException ex) {
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        return identity.signRegistrationChecked(envelope);
    }

    @Override
    public ListingSigningCorrectionIdentityReceipt checkOwnCorrectionParty(ListingSigningCorrectionIdentityRequest request,
                                                                          RagAuthEnvelope envelope, AuthzResponse authorization) {
        if (request == null) throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        String hash = RagCanonicalHash.requestHash(request);
        var caller = identity.verifyListingCommandCaller(request.requestId(), hash, request.authorizationEvidenceHash(),
                ListingSigningCorrectionIdentityRequest.OPERATION, ListingSigningCorrectionIdentityRequest.IDENTITY, envelope, authorization);
        final CustomerIdentityAttestationService.SigningParty party;
        try {
            // 补正只能核本人现时有效的角色档案，不接受对侧操作者和历史核验作为输入。
            party = request.sellerSide()
                    ? attestations.requireOwnSellerForVerifiedCollaboration(request.profileId(), caller.actorUserId(), caller.brokerId())
                    : attestations.requireOwnBuyerForVerifiedCollaboration(request.profileId(), caller.actorUserId(), caller.brokerId());
        } catch (AuthzException ex) {
            throw new RagException(ex.code() == AuthzErrorCode.AUTHORIZATION_UNAVAILABLE
                    ? RagErrorCode.DEPENDENCY_UNAVAILABLE : RagErrorCode.FORBIDDEN);
        } catch (RuntimeException ex) {
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        if (Instant.now().getEpochSecond() >= envelope.expiresAtEpochSecond()) {
            throw new RagException(RagErrorCode.AUTHENTICATION_EXPIRED);
        }
        return new ListingSigningCorrectionIdentityReceipt(ListingSigningCorrectionIdentityRequest.VERSION, request.requestId(),
                hash, envelope.expiresAtEpochSecond(), party(party));
    }

    private static ListingSigningIdentityReceipt.Party party(CustomerIdentityAttestationService.SigningParty proof) {
        return new ListingSigningIdentityReceipt.Party(proof.profileId(), proof.attestationId(), proof.identityRevision());
    }
}
