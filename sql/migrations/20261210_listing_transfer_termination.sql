-- Termination before completion preserves the original approval, material and original slot identity.
CREATE TABLE IF NOT EXISTS listing_transfer_termination (
    termination_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    listing_id BIGINT NOT NULL,
    signing_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    approval_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    released_hold_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    revision_before BIGINT NOT NULL,
    revision_after BIGINT NOT NULL,
    actor_user_id BIGINT NOT NULL,
    request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_hash BINARY(32) NOT NULL,
    reason VARCHAR(600) NOT NULL,
    terminated_ms BIGINT NOT NULL,
    CONSTRAINT uq_listing_transfer_termination_signing UNIQUE (signing_id),
    CONSTRAINT uq_listing_transfer_termination_req UNIQUE (actor_user_id,request_id),
    CONSTRAINT fk_listing_transfer_termination_approval FOREIGN KEY (approval_id) REFERENCES listing_signing_approval(approval_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
