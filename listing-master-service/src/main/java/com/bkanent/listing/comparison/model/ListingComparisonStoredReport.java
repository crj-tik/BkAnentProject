package com.bkanent.listing.comparison.model;

import java.time.Instant;

/** On-disk metadata; owner and immutable source fingerprint are mandatory for admission. */
public record ListingComparisonStoredReport(
        String ownerActorId,
        String cacheKey,
        String sourceVersionHash,
        ListingComparisonReportResponse report,
        Instant storedAt,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        String generationRequestId,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        String generationInputHash) {
    public ListingComparisonStoredReport(String ownerActorId,String cacheKey,String sourceVersionHash,
            ListingComparisonReportResponse report,Instant storedAt){
        this(ownerActorId,cacheKey,sourceVersionHash,report,storedAt,null,null);
    }
}
