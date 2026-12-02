package com.bkanent.listing.service;

/** Stable conflicts for versioned listing lifecycle commands. */
public enum ListingDelistConflict {
    DELIST_COMMAND_REQUIRED, REQUEST_ID_CONFLICT, LISTING_VERSION_CONFLICT, LISTING_NOT_ON_SALE,
    OWNER_ASSOCIATION_COMMAND_REQUIRED, OWNER_CHANGE_REQUIRES_DELIST, OWNER_CHANGE_NOT_ALLOWED,
    DELIST_CYCLE_CONFLICT, HISTORY_INSUFFICIENT, OWNER_VERIFICATION_EXPIRED;

    public Failure failure() { return new Failure(this); }

    public static final class Failure extends RuntimeException {
        private Failure(ListingDelistConflict conflict) { super(conflict.name()); }
    }
}
