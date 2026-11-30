package com.bkanent.listing.service;

/** The legacy status operation cannot grant approval to put a listing on sale. */
public final class ListingApprovalRequiredException extends RuntimeException {
    public ListingApprovalRequiredException() {
        super("LISTING_APPROVAL_REQUIRED");
    }
}
