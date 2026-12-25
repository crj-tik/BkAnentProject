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
    public static final String RESUBMIT_CORRECTION = "listing.signing.collaboration.correction.resubmit.own";
    public static final String IDENTITY = ListingSigningBuyerRequest.CUSTOMER_OPERATION;
    public static final List<String> SELLER_OPERATIONS = List.of(SigningBrokerPair.INVITE,
            ListingSigningSellerRequest.OPERATION, IDENTITY, OPERATION);
    public static final List<String> BUYER_OPERATIONS = List.of(SigningBrokerPair.RECEIVE,
            ListingSigningBuyerRequest.OPERATION, IDENTITY);
    public static final List<String> CORRECTION_SELLER_OPERATIONS = List.of(SigningBrokerPair.INVITE,
            READ_CORRECTION, CONFIRM_CORRECTION, IDENTITY, RESUBMIT_CORRECTION);
    public static final List<String> CORRECTION_BUYER_OPERATIONS = List.of(SigningBrokerPair.RECEIVE,
            READ_CORRECTION, CONFIRM_CORRECTION, IDENTITY);
    private static final String UUID = "[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}";

    private SigningRegistrationQualification() { }

    public record Request(long listingId, long listingVersion, String collaborationId, long collaborationVersion,
                          long buyerUserId, PartyFact seller, PartyFact buyer,
                          HrBuyerScope hrBuyerScope, com.bkanent.common.rpc.ListingProjectEvidence project) implements Serializable {
        public Request(long listingId,long listingVersion,String collaborationId,long collaborationVersion,
                       long buyerUserId,PartyFact seller,PartyFact buyer,HrBuyerScope hrBuyerScope) {
            this(listingId,listingVersion,collaborationId,collaborationVersion,buyerUserId,seller,buyer,hrBuyerScope,null);
        }
        public Request(long listingId,long listingVersion,String collaborationId,long collaborationVersion,
                       long buyerUserId,PartyFact seller,PartyFact buyer) {
            this(listingId,listingVersion,collaborationId,collaborationVersion,buyerUserId,seller,buyer,null);
        }
        public Request {
            AuthzContract.require(listingId > 0 && listingVersion >= 0 && collaborationId != null
                    && collaborationId.matches(UUID) && collaborationVersion > 0 && buyerUserId > 0
                    && seller != null && buyer != null && seller.profileId() != buyer.profileId()
                    && !seller.attestationId().equals(buyer.attestationId()));
        }
        @Override public String toString() { return "SigningRegistrationQualification.Request[REDACTED]"; }
    }

    /** 只做本次配对的附加限制；不作为交接、查人或用户授予凭证。 */
    public record HrBuyerScope(long originalStore,String caseTarget,String exactConfirmation) implements Serializable {
        public HrBuyerScope {
            AuthzContract.require(originalStore>0);
            AuthzContract.hash(caseTarget);
            AuthzContract.hash(exactConfirmation);
        }
    }

    public record PartyFact(long profileId, String attestationId, long identityRevision) implements Serializable {
        public PartyFact {
            AuthzContract.require(profileId > 0 && attestationId != null && attestationId.matches(UUID) && identityRevision >= 0);
        }
        @Override public String toString() { return "SigningRegistrationQualification.PartyFact[REDACTED]"; }
    }

    /** 本次复核只用于消费精确退回事件下、两侧均确认的冻结快照。 */
    public record CorrectionRequest(long listingId, long listingVersion, String signingId, String holdId,
                                    long registrationRevision, String returnEvent, String proposalId, long proposalVersion,
                                    String snapshotHash, long buyerUserId, PartyFact seller, PartyFact buyer) implements Serializable {
        public CorrectionRequest {
            AuthzContract.require(listingId > 0 && listingVersion >= 0 && validId(signingId) && validId(holdId)
                    && registrationRevision > 0 && validId(returnEvent) && validId(proposalId) && proposalVersion > 0
                    && snapshotHash != null && snapshotHash.matches("[a-f0-9]{64}") && buyerUserId > 0
                    && seller != null && buyer != null && seller.profileId() != buyer.profileId()
                    && !seller.attestationId().equals(buyer.attestationId()));
        }
        @Override public String toString() { return "SigningRegistrationQualification.CorrectionRequest[REDACTED]"; }

        private static boolean validId(String value) { return value != null && value.matches(UUID); }
    }

    public static String authHash(CorrectionRequest r, AuthzResponse actor) {
        return digest("bkanent:signing-correction-resubmit:v1\n" + r.listingId() + "\n" + r.listingVersion()
                + "\n" + r.signingId() + "\n" + r.holdId() + "\n" + r.registrationRevision() + "\n" + r.returnEvent()
                + "\n" + r.proposalId() + "\n" + r.proposalVersion() + "\n" + r.snapshotHash() + "\n" + r.buyerUserId()
                + "\n" + fields(r.seller()) + "\n" + fields(r.buyer()) + "\n" + AuthzCanonicalHash.signedResponseHash(actor));
    }

    public static SigningBrokerPair.Receipt verifyGrant(CorrectionRequest request, Grant grant, AuthzResponse actor,
                                                       Map<String, PublicKey> keys, Instant now) {
        return verifyPair(request.buyerUserId(), authHash(request, actor), AuthzRpcOperation.CHECK_SIGNING_CORRECTION_PAIR,
                grant, actor, keys, now);
    }

    public static String customerHash(CorrectionRequest request, Grant grant, AuthzResponse actor) {
        return digest("bkanent:signing-correction-resubmit-customer:v1\n" + authHash(request, actor)
                + "\n" + grant.proof().nonce() + "\n" + grant.receipt().signature());
    }

    public record Grant(CallerProof proof, SigningBrokerPair.Receipt receipt) implements Serializable {
        public Grant { AuthzContract.require(proof != null && receipt != null); }
    }

    public static String authHash(Request request, AuthzResponse actor) {
        String original = digest("bkanent:signing-registration-qualification:v1\n" + request.listingId() + "\n" + request.listingVersion()
                + "\n" + request.collaborationId() + "\n" + request.collaborationVersion() + "\n" + request.buyerUserId()
                + "\n" + fields(request.seller()) + "\n" + fields(request.buyer()) + "\n" + AuthzCanonicalHash.signedResponseHash(actor)
                + (request.hrBuyerScope()==null?"":"\nhr-buyer-v1\n"+request.hrBuyerScope().originalStore()+"\n"
                        +request.hrBuyerScope().caseTarget()+"\n"+request.hrBuyerScope().exactConfirmation()));
        return request.project()==null?original:request.project().proofHash(original,request.listingId(),Long.toString(request.listingVersion()));
    }

    public static SigningBrokerPair.Receipt verifyGrant(Request request, Grant grant, AuthzResponse actor,
                                                       Map<String, PublicKey> keys, Instant now) {
        return verifyPair(request.buyerUserId(), authHash(request, actor), AuthzRpcOperation.CHECK_SIGNING_REGISTRATION_PAIR,
                grant, actor, keys, now);
    }

    private static SigningBrokerPair.Receipt verifyPair(long buyerUser, String hash, AuthzRpcOperation operation,
                                                        Grant grant, AuthzResponse actor, Map<String, PublicKey> keys, Instant now) {
        var proof = grant.proof();
        var ctx = actor.context();
        AuthzContract.check(proof.operation() == operation
                && SigningBrokerPair.LISTING.equals(proof.callerService())
                && SigningBrokerPair.AUTH.equals(proof.audience())
                && proof.requestId().equals(ctx.requestId())
                && proof.requestHash().equals(hash)
                && buyerUser != Long.parseLong(ctx.actorId()), AuthzErrorCode.PERMISSION_DENIED);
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
