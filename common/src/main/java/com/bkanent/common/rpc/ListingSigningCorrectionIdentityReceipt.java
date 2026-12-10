package com.bkanent.common.rpc;

import java.io.Serializable;

/** 本次短时核验只供 Listing 写本侧确认，不对外给出档案和核验编号。 */
public record ListingSigningCorrectionIdentityReceipt(int contractVersion, String requestId, String requestHash,
        long expiresAtEpochSecond, ListingSigningIdentityReceipt.Party party) implements Serializable {
    @Override public String toString() { return "ListingSigningCorrectionIdentityReceipt[REDACTED]"; }
}
