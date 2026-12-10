-- A material decision only: preserve the approved transaction and primary hold.
CREATE TABLE IF NOT EXISTS listing_transfer_return (
    return_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    listing_id BIGINT NOT NULL,
    signing_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    submission_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    evidence_revision BIGINT NOT NULL,
    actor_user_id BIGINT NOT NULL,
    request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_hash BINARY(32) NOT NULL,
    reason VARCHAR(600) NOT NULL,
    returned_ms BIGINT NOT NULL,
    CONSTRAINT uq_listing_transfer_return_sub UNIQUE (submission_id),
    CONSTRAINT uq_listing_transfer_return_req UNIQUE (actor_user_id,request_id),
    CONSTRAINT fk_listing_transfer_return_submission FOREIGN KEY (submission_id) REFERENCES listing_transfer_submission(submission_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
