package com.bkanent.common.rpc;

import java.io.Serializable;

/** A short-lived attestation only for the digest of one signed precheck; it doesn't authorize a signing write. */
public record ListingSigningIdentityReceipt(int contractVersion, String requestId, String requestHash,
                                           long expiresAtEpochSecond, Party buyer, Party seller) implements Serializable {
    private static final long serialVersionUID = 1L;
    public record Party(long profileId, String attestationId, long identityRevision) implements Serializable {
        private static final long serialVersionUID = 1L;
    }
}
