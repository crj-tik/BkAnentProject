package com.bkanent.listing.service;

/** Stable conflict codes shared by the command and the legacy status guard. */
public enum ListingDelistConflict {
    DELIST_COMMAND_REQUIRED, REQUEST_ID_CONFLICT, LISTING_VERSION_CONFLICT, LISTING_NOT_ON_SALE;

    public Failure failure() { return new Failure(this); }

    public static final class Failure extends RuntimeException {
        private Failure(ListingDelistConflict conflict) { super(conflict.name()); }
    }
}
