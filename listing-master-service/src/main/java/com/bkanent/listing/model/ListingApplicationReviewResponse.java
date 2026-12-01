package com.bkanent.listing.model;

import com.fasterxml.jackson.annotation.JsonInclude;

/** 不可变审核回执，不拼接后来周期的状态。 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record ListingApplicationReviewResponse(String reviewId, String applicationId, String listingId,
        String decision, String reason, String reviewerUserId, String requestId, String reviewedSubmittedVersion,
        String decidedAt, String applicationStatus, String listingStatus, String resultingVersion,
        String statusRecordId, String indexEventId) { }
