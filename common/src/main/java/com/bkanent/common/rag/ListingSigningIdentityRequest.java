package com.bkanent.common.rag;

import java.io.Serializable;

/** Domain-specific signed preflight. The seller is supplied only by the trusted Listing service. */
public record ListingSigningIdentityRequest(int contractVersion, String requestId, String commandId,
                                            long listingId, long listingVersion, long buyerProfileId,
                                            long sellerProfileId, String authorizationEvidenceHash, com.bkanent.common.rpc.ListingProjectEvidence project) implements Serializable {
    private static final long serialVersionUID = 1L;
    public static final int VERSION = 1;
    public static final String OPERATION = "listing.signing.precheck.own";
    public static final String CUSTOMER_OPERATION = "customer.signing.identity.own";

    public ListingSigningIdentityRequest(int contractVersion, String requestId, String commandId, long listingId, long listingVersion, long buyerProfileId, long sellerProfileId, String authorizationEvidenceHash) {
        this(contractVersion,requestId,commandId,listingId,listingVersion,buyerProfileId,sellerProfileId,authorizationEvidenceHash,null);
    }

    public ListingSigningIdentityRequest {
        RagContract.require(contractVersion == VERSION, "contractVersion");
        RagContract.require(RagContract.text(requestId, "requestId").length() <= 128, "requestId");
        RagContract.require(commandId != null && commandId.matches("[A-Za-z0-9._:-]{1,96}"), "commandId");
        RagContract.require(listingId > 0 && listingVersion >= 0, "listing");
        RagContract.require(buyerProfileId > 0 && sellerProfileId > 0 && buyerProfileId != sellerProfileId, "parties");
        RagContract.require(authorizationEvidenceHash != null && authorizationEvidenceHash.matches("[0-9a-f]{64}"),
                "authorizationEvidenceHash");
    }
}
