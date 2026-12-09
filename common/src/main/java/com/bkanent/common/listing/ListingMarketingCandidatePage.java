package com.bkanent.common.listing;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.io.Serializable;
import java.util.List;

/** Narrow signed Listing projection. A candidate is not a publication permission. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ListingMarketingCandidatePage(List<Item> items, String nextCursor) implements Serializable {
    public ListingMarketingCandidatePage {
        if (items == null || items.size() > 50 || nextCursor != null && !nextCursor.matches("[A-Za-z0-9_-]+[.][A-Za-z0-9_-]+")) {
            throw new IllegalArgumentException("Invalid marketing candidate page");
        }
        items = List.copyOf(items);
    }

    public record Item(ListingRef listingRef, String listingStatus, String marketingUse, String listingVersion,
                       String observedAt, String basisRef) implements Serializable {
        public Item {
            if (listingRef == null || !"legacy-local".equals(listingRef.sourceSystem())
                    || !"ON_SALE".equals(listingStatus) || !"FOR_SALE".equals(marketingUse)
                    || listingVersion == null || listingVersion.isBlank() || observedAt == null || observedAt.isBlank()
                    || basisRef == null || !basisRef.matches("listing-snapshot:[a-f0-9]{64}")) {
                throw new IllegalArgumentException("Invalid in-sale candidate");
            }
        }
    }
}
