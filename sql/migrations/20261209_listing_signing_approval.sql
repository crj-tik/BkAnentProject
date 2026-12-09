-- Approval binds the reviewed registration, immutable facts digest, and occupied primary slot.
CREATE TABLE IF NOT EXISTS listing_signing_approval (
    approval_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    listing_id BIGINT NOT NULL,
    signing_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    hold_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    actor_user_id BIGINT NOT NULL,
    request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_hash BINARY(32) NOT NULL,
    revision_before BIGINT NOT NULL,
    revision_after BIGINT NOT NULL,
    facts_revision BIGINT NOT NULL,
    listing_version BIGINT NOT NULL,
    version_digest BINARY(32) NOT NULL,
    reason VARCHAR(600) NOT NULL,
    approved_ms BIGINT NOT NULL,
    CONSTRAINT uq_listing_signing_approval_req UNIQUE (actor_user_id,request_id),
    CONSTRAINT uq_listing_signing_approval_sign UNIQUE (signing_id),
    CONSTRAINT fk_listing_signing_approval_sign FOREIGN KEY (signing_id) REFERENCES listing_signing_registration(signing_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
