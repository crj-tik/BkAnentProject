package com.bkanent.common.listing;

import com.bkanent.common.authz.AuthzCanonicalHash;
import java.nio.charset.StandardCharsets;

/** 只从 Listing 已核准的过户完成行派生同一业务依据，不承载原件或个人身份。 */
public final class ListingCompletedTransferBasis {
    private ListingCompletedTransferBasis() { }

    public static String of(long listing, long listingVersion, String completionId, long completedAtMillis) {
        if (listing < 1 || listingVersion < 0 || completionId == null
                || !completionId.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}") || completedAtMillis < 1) {
            throw new IllegalArgumentException("Invalid completed transfer basis");
        }
        // 沿用现行完成依据的定序字节；只要房源、版本、完成记录或完成时点变化就不能复用原据。
        String contents = String.join("\n", "listing-marketing-trade-candidate:v1", "legacy-local",
                Long.toString(listing), "listing-v" + listingVersion, "COMPLETED_CASE", completionId,
                Long.toString(completedAtMillis));
        return "transfer-completion:" + AuthzCanonicalHash.bodyHash(contents.getBytes(StandardCharsets.UTF_8));
    }
}
