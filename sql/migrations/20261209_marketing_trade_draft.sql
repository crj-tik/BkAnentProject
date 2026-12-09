-- Private v2 drafts intentionally have no submission, approval or publication binding.
CREATE TABLE IF NOT EXISTS marketing_trade_draft (
    draft_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    actor_user_id BIGINT NOT NULL,
    source_system VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    source_id VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    marketing_use VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    current_revision BIGINT NOT NULL,
    CONSTRAINT uq_marketing_trade_draft_actor UNIQUE (draft_id,actor_user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS marketing_trade_draft_revision (
    draft_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    revision BIGINT NOT NULL,
    actor_user_id BIGINT NOT NULL,
    request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_hash BINARY(32) NOT NULL,
    source_system VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    source_id VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    marketing_use VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    listing_version VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    basis_ref VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    title VARCHAR(128) NOT NULL,
    body VARCHAR(1024) NOT NULL,
    content_digest BINARY(32) NOT NULL,
    saved_ms BIGINT NOT NULL,
    PRIMARY KEY (draft_id,revision),
    CONSTRAINT uq_marketing_trade_draft_request UNIQUE (actor_user_id,request_id),
    CONSTRAINT fk_marketing_trade_draft_revision FOREIGN KEY (draft_id,actor_user_id)
        REFERENCES marketing_trade_draft(draft_id,actor_user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
