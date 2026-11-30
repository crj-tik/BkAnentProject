package com.bkanent.listing.model;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/** Owner management view of local facts, not an application, approval, or Customer authorization. */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record ListingRelistPrecheckResponse(String listingId, String listingStatus, String listingVersion,
                                           String delistRecordId, String snapshotVersion, String result,
                                           List<Difference> differences, List<Issue> issues) {
    public ListingRelistPrecheckResponse {
        differences = List.copyOf(differences);
        issues = List.copyOf(issues);
    }

    /** IDs and exact quantities use plain decimal strings; a missing current value stays null. */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Difference(String field, String before, String after) { }

    public record Issue(String field, String code) { }
}
