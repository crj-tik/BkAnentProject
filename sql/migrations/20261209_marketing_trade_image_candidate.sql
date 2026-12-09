-- Private nomination references one immutable generated revision. Never used as approval or channel authority.
CREATE TABLE IF NOT EXISTS marketing_trade_image_candidate (
    candidate_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    draft_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    revision BIGINT NOT NULL,
    actor_user_id BIGINT NOT NULL,
    request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_hash BINARY(32) NOT NULL,
    content_digest BINARY(32) NOT NULL,
    image_uuid CHAR(36) NOT NULL,
    image_revision BIGINT NOT NULL,
    image_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    marketing_use VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    listing_version VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    basis_ref VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    saved_ms BIGINT NOT NULL,
    CONSTRAINT uq_trade_image_candidate_request UNIQUE (actor_user_id,request_id),
    CONSTRAINT uq_trade_image_candidate_version UNIQUE (draft_id,revision,image_uuid),
    CONSTRAINT fk_trade_image_candidate_revision FOREIGN KEY (draft_id,revision)
        REFERENCES marketing_trade_draft_revision(draft_id,revision),
    CONSTRAINT fk_trade_image_candidate_owner FOREIGN KEY (draft_id,actor_user_id)
        REFERENCES marketing_trade_draft(draft_id,actor_user_id),
    CONSTRAINT fk_trade_image_candidate_image FOREIGN KEY (image_uuid) REFERENCES marketing_draft_image_success(image_uuid)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
