package com.bkanent.common.rag;

import java.io.Serializable;

/** One private Customer request for a property and reported occurrence, not a viewing fact. */
public record ListingActualViewingCheckRequest(int contractVersion, String requestId, long listingId, long occurredMs,
                                               String authorizationEvidenceHash) implements Serializable {
    public static final int VERSION = 1;
    public static final String CUSTOMER_SERVICE = "customer-service";
    public static final String CUSTOMER_OPERATION = "customer.viewing.write.own";

    public ListingActualViewingCheckRequest {
        RagContract.require(contractVersion == VERSION, "contractVersion");
        RagContract.require(RagContract.text(requestId, "requestId").length() <= 128, "requestId");
        RagContract.require(listingId > 0 && occurredMs > 0, "viewing");
        RagContract.require(authorizationEvidenceHash != null && authorizationEvidenceHash.matches("[0-9a-f]{64}"),
                "authorizationEvidenceHash");
    }
}
