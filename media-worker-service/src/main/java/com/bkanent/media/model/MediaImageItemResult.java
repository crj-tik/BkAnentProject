package com.bkanent.media.model;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Internal snapshot. The reserved UUID/v1 is not a usable asset unless the item succeeds. */
public record MediaImageItemResult(int index, String angle, UUID itemId, UUID imageUuid, long version, Status status,
                                   String assetUrl, String sha256, List<Attempt> attempts) {
    public MediaImageItemResult {
        attempts = List.copyOf(attempts);
    }

    public enum Status {
        PENDING, RUNNING, FAILED_RETRYABLE, SUCCEEDED, FAILED_AWAITING_BROKER,
        UPLOAD_UNCONFIRMED, OUTCOME_UNCERTAIN, PERMIT_EXPIRED, ABORTED;

        public boolean canStartAttempt() {
            return this == PENDING || this == FAILED_RETRYABLE;
        }
    }

    public record Attempt(int number, Instant startedAt, Instant finishedAt, Outcome outcome) {
    }

    public enum Outcome {
        RUNNING, SUCCEEDED, PROVIDER_FAILURE, INVALID_PROVIDER_RESULT, UPLOAD_UNCONFIRMED, OUTCOME_UNCERTAIN,
        PERMIT_EXPIRED, ABORTED
    }
}
