package com.bkanent.common.rag;

import java.io.Serializable;

/** Single-purpose v2 selector. The separate AuthzResponse must hash to authorizationEvidenceHash. */
public record ListingSubmissionOwnerVerifyRequest(int contractVersion, String purpose, String requestId,
                                                  String submissionRequestId, long listingId, Long listingVersion,
                                                  long ownerCustomerId, String authorizationEvidenceHash)
        implements Serializable {
    private static final long serialVersionUID = 1L;
    public static final int VERSION = 2;
    public static final String PURPOSE = "listing.application.submit.owner.verify";
    public static final String SUBMIT_OPERATION = "listing.status.update.own";

    public ListingSubmissionOwnerVerifyRequest {
        RagContract.require(contractVersion == VERSION, "contractVersion");
        RagContract.require(PURPOSE.equals(purpose), "purpose");
        RagContract.require(RagContract.text(requestId, "requestId").length() <= 128, "requestId");
        RagContract.require(RagContract.text(submissionRequestId, "submissionRequestId").length() <= 128,
                "submissionRequestId");
        RagContract.require(listingId > 0 && listingVersion != null && listingVersion >= 0 && ownerCustomerId > 0,
                "target");
        RagContract.require(authorizationEvidenceHash != null && authorizationEvidenceHash.matches("[0-9a-f]{64}"),
                "authorizationEvidenceHash");
    }
}
