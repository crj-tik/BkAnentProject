CREATE TABLE IF NOT EXISTS listing_signing_cancellation (
    cancellation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    listing_id BIGINT NOT NULL,
    signing_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    released_hold_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    actor_user_id BIGINT NOT NULL,
    request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_hash BINARY(32) NOT NULL,
    reason VARCHAR(600) NOT NULL,
    revision_before BIGINT NOT NULL,
    revision_after BIGINT NOT NULL,
    cancelled_ms BIGINT NOT NULL,
    PRIMARY KEY (cancellation_id),
    CONSTRAINT uq_listing_sign_cancel_request UNIQUE (actor_user_id,request_id),
    CONSTRAINT uq_listing_sign_cancel_registration UNIQUE (signing_id),
    CONSTRAINT fk_listing_sign_cancel_registration FOREIGN KEY (signing_id) REFERENCES listing_signing_registration(signing_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
