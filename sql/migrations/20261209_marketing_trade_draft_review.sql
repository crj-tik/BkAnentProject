-- Immutable submission only: no decision, external authorization or publish-plan binding.
CREATE TABLE IF NOT EXISTS marketing_trade_draft_review (
    review_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    draft_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    revision BIGINT NOT NULL,
    actor_user_id BIGINT NOT NULL,
    request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_hash BINARY(32) NOT NULL,
    content_digest BINARY(32) NOT NULL,
    source_system VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    source_id VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    marketing_use VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    listing_version VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    basis_ref VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    listing_status VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    source_observed_ms BIGINT NOT NULL,
    submitted_ms BIGINT NOT NULL,
    CONSTRAINT uq_trade_review_revision UNIQUE (draft_id,revision),
    CONSTRAINT uq_trade_review_request UNIQUE (actor_user_id,request_id),
    CONSTRAINT fk_trade_review_revision FOREIGN KEY (draft_id,revision)
        REFERENCES marketing_trade_draft_revision(draft_id,revision),
    CONSTRAINT fk_trade_review_owner FOREIGN KEY (draft_id,actor_user_id)
        REFERENCES marketing_trade_draft(draft_id,actor_user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
