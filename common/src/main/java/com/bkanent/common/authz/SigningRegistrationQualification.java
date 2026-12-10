package com.bkanent.common.authz;

import com.bkanent.common.rag.ListingSigningBuyerRequest;
import com.bkanent.common.rag.ListingSigningSellerRequest;

import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/** 仅允许以同一协作为目的对照已冻结的两侧事实，不能用于通用查档或签约。 */
public final class SigningRegistrationQualification {
    public static final String OPERATION = "listing.signing.collaboration.registration.check.own";
    public static final String REGISTER = "listing.signing.collaboration.registration.write.own";
    public static final String PREPARE_CORRECTION = "listing.signing.collaboration.correction.prepare.own";
    public static final String READ_CORRECTION = "listing.signing.collaboration.correction.read.own";
    public static final String CONFIRM_CORRECTION = "listing.signing.collaboration.correction.confirm.own";
    public static final String IDENTITY = ListingSigningBuyerRequest.CUSTOMER_OPERATION;
    public static final List<String> SELLER_OPERATIONS = List.of(SigningBrokerPair.INVITE,
            ListingSigningSellerRequest.OPERATION, IDENTITY, OPERATION);
    public static final List<String> BUYER_OPERATIONS = List.of(SigningBrokerPair.RECEIVE,
            ListingSigningBuyerRequest.OPERATION, IDENTITY);
    private static final String UUID = "[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}";

    private SigningRegistrationQualification() { }

    public record Request(long listingId, long listingVersion, String collaborationId, long collaborationVersion,
                          long buyerUserId, PartyFact seller, PartyFact buyer) implements Serializable {
        public Request {
            AuthzContract.require(listingId > 0 && listingVersion >= 0 && collaborationId != null
                    && collaborationId.matches(UUID) && collaborationVersion > 0 && buyerUserId > 0
                    && seller != null && buyer != null && seller.profileId() != buyer.profileId()
                    && !seller.attestationId().equals(buyer.attestationId()));
        }
        @Override public String toString() { return "SigningRegistrationQualification.Request[REDACTED]"; }
    }

    public record PartyFact(long profileId, String attestationId, long identityRevision) implements Serializable {
        public PartyFact {
            AuthzContract.require(profileId > 0 && attestationId != null && attestationId.matches(UUID) && identityRevision >= 0);
        }
        @Override public String toString() { return "SigningRegistrationQualification.PartyFact[REDACTED]"; }
    }

    public record Grant(CallerProof proof, SigningBrokerPair.Receipt receipt) implements Serializable {
        public Grant { AuthzContract.require(proof != null && receipt != null); }
    }

    public static String authHash(Request request, AuthzResponse actor) {
        return digest("bkanent:signing-registration-qualification:v1\n" + request.listingId() + "\n" + request.listingVersion()
                + "\n" + request.collaborationId() + "\n" + request.collaborationVersion() + "\n" + request.buyerUserId()
                + "\n" + fields(request.seller()) + "\n" + fields(request.buyer()) + "\n" + AuthzCanonicalHash.signedResponseHash(actor));
    }

    public static SigningBrokerPair.Receipt verifyGrant(Request request, Grant grant, AuthzResponse actor,
                                                       Map<String, PublicKey> keys, Instant now) {
        var proof = grant.proof();
        var ctx = actor.context();
        AuthzContract.check(proof.operation() == AuthzRpcOperation.CHECK_SIGNING_REGISTRATION_PAIR
                && SigningBrokerPair.LISTING.equals(proof.callerService())
                && SigningBrokerPair.AUTH.equals(proof.audience())
                && proof.requestId().equals(ctx.requestId())
                && proof.requestHash().equals(authHash(request, actor))
                && request.buyerUserId() != Long.parseLong(ctx.actorId()), AuthzErrorCode.PERMISSION_DENIED);
        var receipt = SigningBrokerPair.verify(grant.receipt(), proof, keys, now);
        AuthzContract.check(java.util.Objects.equals(ctx.companyId(), receipt.companyId())
                && java.util.Objects.equals(ctx.businessIdentities().get("BROKER"), receipt.sellerBrokerId()),
                AuthzErrorCode.PERMISSION_DENIED);
        return receipt;
    }

    public static String customerHash(Request request, Grant grant, AuthzResponse actor) {
        // 请求域和回执域分离；回执无法作为新的核验请求。
        return digest("bkanent:signing-registration-customer:v1\n" + authHash(request, actor)
                + "\n" + grant.proof().nonce() + "\n" + grant.receipt().signature());
    }

    public static String checkedHash(String requestHash) {
        return digest("bkanent:signing-registration-customer-checked:v1\n" + requestHash);
    }

    private static String fields(PartyFact party) {
        return party.profileId() + "\n" + party.attestationId() + "\n" + party.identityRevision();
    }

    private static String digest(String value) {
        return AuthzCanonicalHash.bodyHash(value.getBytes(StandardCharsets.UTF_8));
    }
}
