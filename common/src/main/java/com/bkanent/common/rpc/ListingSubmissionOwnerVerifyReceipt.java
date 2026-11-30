package com.bkanent.common.rpc;

import com.bkanent.common.rag.ListingSubmissionOwnerVerifyRequest;

import java.io.Serializable;

/** Correlated v2 result; no profile facts or reason for resource denial ever cross the boundary. */
public record ListingSubmissionOwnerVerifyReceipt(int contractVersion, String requestId, String requestHash,
                                                  Result result, long expiresAtEpochSecond) implements Serializable {
    private static final long serialVersionUID = 1L;

    public enum Result { VERIFIED, UNAVAILABLE }

    public ListingSubmissionOwnerVerifyReceipt {
        if (contractVersion != ListingSubmissionOwnerVerifyRequest.VERSION || requestId == null || requestId.isBlank()
                || requestId.length() > 128 || requestHash == null || !requestHash.matches("[0-9a-f]{64}")
                || result == null || (result == Result.VERIFIED ? expiresAtEpochSecond <= 0 : expiresAtEpochSecond != 0)) {
            throw new IllegalArgumentException("Invalid submission owner verification receipt");
        }
    }
}
