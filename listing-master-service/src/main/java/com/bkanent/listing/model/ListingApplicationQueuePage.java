package com.bkanent.listing.model;

import java.time.Instant;
import java.util.List;

public record ListingApplicationQueuePage(List<Item> items, String nextAfter) {
    public record Item(String applicationId, String listingId, String type, String submittedVersion, Instant submittedAt) { }
}
