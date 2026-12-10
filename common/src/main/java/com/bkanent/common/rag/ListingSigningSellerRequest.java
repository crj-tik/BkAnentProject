package com.bkanent.common.rag;

import java.io.Serializable;

/** 单侧核验只证明当前卖方本人经办的正式业主，不接受买方档案。 */
public record ListingSigningSellerRequest(int contractVersion, String requestId, String commandId, long listingId,
                                        long listingVersion, String collaborationId, long collaborationVersion,
                                        long sellerProfileId, String authorizationEvidenceHash) implements Serializable {
    public static final int VERSION = 1;
    public static final String OPERATION = "listing.signing.collaboration.seller.confirm.own";
    public static final String CUSTOMER_OPERATION = ListingSigningIdentityRequest.CUSTOMER_OPERATION;
    private static final long serialVersionUID = 1L;

    public ListingSigningSellerRequest {
        RagContract.require(contractVersion == VERSION, "contractVersion");
        RagContract.require(RagContract.text(requestId, "requestId").length() <= 128, "requestId");
        RagContract.require(commandId != null && commandId.matches("[A-Za-z0-9._:-]{1,96}"), "commandId");
        RagContract.require(listingId > 0 && listingVersion >= 0 && collaborationVersion > 0 && sellerProfileId > 0,
                "sellerCollaboration");
        RagContract.require(collaborationId != null && collaborationId.matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}"),
                "collaborationId");
        RagContract.require(authorizationEvidenceHash != null && authorizationEvidenceHash.matches("[0-9a-f]{64}"),
                "authorizationEvidenceHash");
    }
}
