package com.bkanent.common.listing;

import java.io.Serializable;

/** Exact-purpose revalidation of a previously observed candidate; conveys no material rights. */
public record ListingMarketingCandidateCheckInput(ListingRef listingRef, String marketingUse,
                                                  String expectedListingVersion, String expectedBasisRef) implements Serializable {
    public ListingMarketingCandidateCheckInput {
        String prefix = switch (marketingUse == null ? "" : marketingUse) {
            case "FOR_SALE" -> "listing-snapshot:";
            case "SHOWCASE" -> "signing-approval:";
            case "COMPLETED_CASE" -> "transfer-completion:";
            default -> null;
        };
        if (listingRef == null || prefix == null || expectedListingVersion == null
                || !expectedListingVersion.matches("listing-v[0-9]{1,19}")
                || expectedBasisRef == null || !expectedBasisRef.matches(prefix + "[a-f0-9]{64}")) {
            throw new IllegalArgumentException("Invalid marketing candidate check");
        }
    }
}
