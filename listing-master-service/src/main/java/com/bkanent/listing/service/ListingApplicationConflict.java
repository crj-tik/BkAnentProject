package com.bkanent.listing.service;

import com.bkanent.listing.model.ListingRelistPrecheckResponse.Issue;

import java.util.List;

/** Public submission rejection. Only field names and issue codes, never draft values, cross the boundary. */
public final class ListingApplicationConflict extends RuntimeException {
    private final List<Issue> issues;

    ListingApplicationConflict(String code) { this(code, List.of()); }

    ListingApplicationConflict(String code, List<Issue> issues) {
        super(code);
        this.issues = List.copyOf(issues);
    }

    public List<Issue> issues() { return issues; }
}
