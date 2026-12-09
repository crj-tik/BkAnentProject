-- Submitted transfer material is not a transfer decision or a completed sale.
CREATE TABLE IF NOT EXISTS listing_transfer_submission (
    submission_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    listing_id BIGINT NOT NULL,
    signing_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    approval_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    hold_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    signing_revision BIGINT NOT NULL,
    evidence_revision BIGINT NOT NULL,
    actor_user_id BIGINT NOT NULL,
    broker_id BIGINT NOT NULL,
    request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_hash BINARY(32) NOT NULL,
    content_digest BINARY(32) NOT NULL,
    reported_transfer_ms BIGINT NOT NULL,
    evidence_note VARCHAR(1200) NOT NULL,
    revision_reason VARCHAR(600) NOT NULL,
    submitted_ms BIGINT NOT NULL,
    CONSTRAINT uq_listing_transfer_submission_req UNIQUE (actor_user_id,request_id),
    CONSTRAINT uq_listing_transfer_submission_rev UNIQUE (signing_id,evidence_revision),
    CONSTRAINT fk_listing_transfer_submission_approval FOREIGN KEY (approval_id) REFERENCES listing_signing_approval(approval_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
