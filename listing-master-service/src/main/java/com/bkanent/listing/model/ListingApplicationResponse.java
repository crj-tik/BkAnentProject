package com.bkanent.listing.model;

import com.fasterxml.jackson.annotation.JsonInclude;

/** Frozen submission, never a projection of the latest draft or a decision to list. */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record ListingApplicationResponse(String applicationId, String listingId, String type, String submittedVersion,
                                         String delistRecordId, String snapshotVersion, String actorUserId,
                                         String requestId, String submittedAt, String status, Facts facts) {
    public record Facts(String ownerCustomerId, String title, String address, String layout,
                        String areaSquareMetres, String askingPriceYuan) { }
}
