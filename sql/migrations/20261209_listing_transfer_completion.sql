-- Confirmed transfer is the only completion fact; neither approval nor listing SOLD implies it.
CREATE TABLE IF NOT EXISTS listing_transfer_completion (
    completion_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    listing_id BIGINT NOT NULL,
    signing_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    approval_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    hold_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    signing_revision BIGINT NOT NULL,
    submission_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    evidence_revision BIGINT NOT NULL,
    content_digest BINARY(32) NOT NULL,
    actor_user_id BIGINT NOT NULL,
    request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_hash BINARY(32) NOT NULL,
    reason VARCHAR(600) NOT NULL,
    transferred_ms BIGINT NOT NULL,
    confirmed_ms BIGINT NOT NULL,
    CONSTRAINT uq_listing_transfer_complete_signing UNIQUE (signing_id),
    CONSTRAINT uq_listing_transfer_complete_request UNIQUE (actor_user_id,request_id),
    CONSTRAINT fk_listing_transfer_complete_submission FOREIGN KEY (submission_id) REFERENCES listing_transfer_submission(submission_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
