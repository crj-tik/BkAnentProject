package com.bkanent.common.rpc;

import com.bkanent.common.rag.ListingSubmissionOwnerVerifyRequest;

import java.io.Serializable;

/** Correlated v2 result; no profile facts or reason for resource denial ever cross the boundary. */
public record ListingSubmissionOwnerVerifyReceipt(int contractVersion, String requestId, String requestHash,
                                                  Result result, long expiresAtEpochSecond, Long ownerIdentityRevision) implements Serializable {
    private static final long serialVersionUID = 1L;

    public enum Result { VERIFIED, UNAVAILABLE }

    // 旧消费者和非送审核验仍可读取原有回执，无版本不能用于新送审。
    public ListingSubmissionOwnerVerifyReceipt(int contractVersion, String requestId, String requestHash,
                                              Result result, long expiresAtEpochSecond) {
        this(contractVersion, requestId, requestHash, result, expiresAtEpochSecond, null);
    }

    public ListingSubmissionOwnerVerifyReceipt {
        if (contractVersion != ListingSubmissionOwnerVerifyRequest.VERSION || requestId == null || requestId.isBlank()
                || requestId.length() > 128 || requestHash == null || !requestHash.matches("[0-9a-f]{64}")
                || ownerIdentityRevision != null && (ownerIdentityRevision < 0 || result != Result.VERIFIED)
                || result == null || (result == Result.VERIFIED ? expiresAtEpochSecond <= 0 : expiresAtEpochSecond != 0)) {
            throw new IllegalArgumentException("Invalid submission owner verification receipt");
        }
    }
}
