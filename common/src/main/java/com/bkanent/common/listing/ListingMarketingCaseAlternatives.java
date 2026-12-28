package com.bkanent.common.listing;

import java.io.Serializable;
import java.util.List;

/** 同区在售候选仅含房源引用与权威版本。 */
public record ListingMarketingCaseAlternatives(List<ListingSourceVersionRef> items) implements Serializable {
    public ListingMarketingCaseAlternatives {
        items = List.copyOf(items);
        if (items.size() > 10 || items.stream().anyMatch(i -> i.expectedRevision() == null
                || !i.expectedRevision().matches("listing-v[0-9]{1,19}"))
                || items.stream().map(ListingSourceVersionRef::listingRef).distinct().count() != items.size()) {
            throw new IllegalArgumentException("Invalid case alternatives");
        }
    }
}
