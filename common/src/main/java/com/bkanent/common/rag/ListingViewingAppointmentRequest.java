package com.bkanent.common.rag;

import java.io.Serializable;

/** Internal authorization for one planned viewing; neither a viewing record nor approval. */
public record ListingViewingAppointmentRequest(int contractVersion, String requestId, String commandId, long listingId,
        long expectedListingVersion, long inquiryId, long plannedMs, String authorizationEvidenceHash) implements Serializable {
    public static final int VERSION = 1;
    public static final String OPERATION = "listing.viewing.appointment.write.own";
    public static final String CUSTOMER_OPERATION = "customer.viewing.appointment.source.own";

    public ListingViewingAppointmentRequest {
        RagContract.require(contractVersion == VERSION, "contractVersion");
        RagContract.require(RagContract.text(requestId, "requestId").length() <= 128, "requestId");
        RagContract.require(commandId != null && commandId.matches("[A-Za-z0-9._:-]{1,96}"), "commandId");
        RagContract.require(listingId > 0 && expectedListingVersion >= 0 && inquiryId > 0 && plannedMs > 0, "appointment");
        RagContract.require(authorizationEvidenceHash != null && authorizationEvidenceHash.matches("[0-9a-f]{64}"),
                "authorizationEvidenceHash");
    }
}
