package com.bkanent.common.rpc;

import java.io.Serializable;

/** 仅用于一次服务间核验和本次确认，不可作为对外回执。 */
public record ListingSigningBuyerReceipt(int contractVersion, String requestId, String requestHash,
                                        long expiresAtEpochSecond, ListingSigningIdentityReceipt.Party buyer)
        implements Serializable {
    private static final long serialVersionUID = 1L;
    @Override public String toString() { return "ListingSigningBuyerReceipt[REDACTED]"; }
}
