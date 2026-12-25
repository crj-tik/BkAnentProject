package com.bkanent.common.rag;

import java.io.Serializable;

/** 单侧核验只证明当前受邀人名下的正式买方，不接受卖方档案。 */
public record ListingSigningBuyerRequest(int contractVersion, String requestId, String commandId, long listingId,
                                        long listingVersion, String collaborationId, long collaborationVersion,
                                        long buyerProfileId, String authorizationEvidenceHash, com.bkanent.common.rpc.ListingProjectEvidence project) implements Serializable {
    public static final int VERSION = 1;
    public static final String OPERATION = "listing.signing.collaboration.buyer.confirm.own";
    public static final String CUSTOMER_OPERATION = ListingSigningIdentityRequest.CUSTOMER_OPERATION;
    private static final long serialVersionUID = 1L;

    public ListingSigningBuyerRequest(int contractVersion, String requestId, String commandId, long listingId, long listingVersion, String collaborationId, long collaborationVersion, long buyerProfileId, String authorizationEvidenceHash) {
        this(contractVersion,requestId,commandId,listingId,listingVersion,collaborationId,collaborationVersion,buyerProfileId,authorizationEvidenceHash,null);
    }

    public ListingSigningBuyerRequest {
        RagContract.require(contractVersion == VERSION, "contractVersion");
        RagContract.require(RagContract.text(requestId, "requestId").length() <= 128, "requestId");
        RagContract.require(commandId != null && commandId.matches("[A-Za-z0-9._:-]{1,96}"), "commandId");
        RagContract.require(listingId > 0 && listingVersion >= 0 && collaborationVersion > 0 && buyerProfileId > 0,
                "buyerCollaboration");
        RagContract.require(collaborationId != null && collaborationId.matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}"),
                "collaborationId");
        RagContract.require(authorizationEvidenceHash != null && authorizationEvidenceHash.matches("[0-9a-f]{64}"),
                "authorizationEvidenceHash");
    }
}
