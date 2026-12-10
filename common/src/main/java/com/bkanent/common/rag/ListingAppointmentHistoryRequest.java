package com.bkanent.common.rag;

import java.io.Serializable;

/** One page for an already verified Customer archive. Never carries a formal buyer ID or identity data. */
public record ListingAppointmentHistoryRequest(int contractVersion, String requestId, String temporaryBuyerRef,
        int limit, String after, String archiveEvidenceHash, String authorizationEvidenceHash) implements Serializable {
    public static final int VERSION = 1;
    public static final String CUSTOMER = "customer-service";
    public static final String LISTING = "listing-master-service";
    public static final String APPOINTMENT_READ = "listing.viewing.appointment.read.own";
    public static final String TEMPORARY_READ = "customer.temporary-buyer.read.own";
    public static final String VIEWING_READ = "customer.viewing.read.own";
    private static final String UUID = "[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}";

    public ListingAppointmentHistoryRequest {
        RagContract.version(contractVersion);
        RagContract.require(requestId != null && requestId.matches(UUID), "requestId");
        RagContract.require(temporaryBuyerRef != null && temporaryBuyerRef.matches(UUID), "temporaryBuyerRef");
        RagContract.require(limit >= 1 && limit <= 25 && after != null
                && (after.isEmpty() || after.matches("[1-9][0-9]{0,17}~" + UUID)), "pagination");
        RagContract.require(archiveEvidenceHash != null && archiveEvidenceHash.matches("[0-9a-f]{64}"), "archiveEvidenceHash");
        RagContract.require(authorizationEvidenceHash != null && authorizationEvidenceHash.matches("[0-9a-f]{64}"),
                "authorizationEvidenceHash");
    }
}
