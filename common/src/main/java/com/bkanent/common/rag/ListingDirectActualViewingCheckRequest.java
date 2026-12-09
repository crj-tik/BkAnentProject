package com.bkanent.common.rag;

import java.io.Serializable;

/** Direct actual viewing requires a signed, visible Listing version, not a trusted Customer inquiry. */
public record ListingDirectActualViewingCheckRequest(int contractVersion, String requestId, long listingId,
                                                     long expectedListingVersion, long occurredMs,
                                                     String authorizationEvidenceHash) implements Serializable {
    public static final int VERSION = 1;

    public ListingDirectActualViewingCheckRequest {
        RagContract.require(contractVersion == VERSION, "contractVersion");
        RagContract.require(RagContract.text(requestId, "requestId").length() <= 128, "requestId");
        RagContract.require(listingId > 0 && expectedListingVersion >= 0 && occurredMs > 0, "viewing");
        RagContract.require(authorizationEvidenceHash != null && authorizationEvidenceHash.matches("[0-9a-f]{64}"),
                "authorizationEvidenceHash");
    }
}
