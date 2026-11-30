package com.bkanent.listing.model;

/** The client keeps the same requestId and expectedVersion across transport retries. */
public record ListingDelistRequest(String requestId, Long expectedVersion, String reason) { }
