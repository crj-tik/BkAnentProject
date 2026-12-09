package com.bkanent.common.rag;

import java.io.Serializable;

/** Signed point proof of a temporary buyer for an exact Listing appointment command. */
public record ListingTemporaryAppointmentRequest(int contractVersion, String requestId, String commandId, long listingId,
        long expectedListingVersion, String temporaryBuyerRef, long plannedMs,
        String authorizationEvidenceHash) implements Serializable {
    public static final int VERSION = 1;
    public static final String LISTING_OPERATION = ListingViewingAppointmentRequest.OPERATION;
    public static final String CUSTOMER_OPERATION = "customer.temporary-buyer.appointment.source.own";

    public ListingTemporaryAppointmentRequest {
        RagContract.require(contractVersion == VERSION, "contractVersion");
        RagContract.require(RagContract.text(requestId, "requestId").length() <= 128, "requestId");
        RagContract.require(commandId != null && commandId.matches("[A-Za-z0-9._:-]{1,96}"), "commandId");
        RagContract.require(temporaryBuyerRef != null
                && temporaryBuyerRef.matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}"), "temporaryBuyerRef");
        RagContract.require(listingId > 0 && expectedListingVersion >= 0 && plannedMs > 0, "appointment");
        RagContract.require(authorizationEvidenceHash != null && authorizationEvidenceHash.matches("[0-9a-f]{64}"),
                "authorizationEvidenceHash");
    }
}
