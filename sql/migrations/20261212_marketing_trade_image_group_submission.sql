-- 作者明确送审的独立回执；不含审核员分派、审核决定、用权或渠道许可。
CREATE TABLE IF NOT EXISTS marketing_trade_image_group_submission (
    submission_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    group_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    draft_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    revision BIGINT NOT NULL,
    actor_user_id BIGINT NOT NULL,
    request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    group_hash BINARY(32) NOT NULL,
    content_digest BINARY(32) NOT NULL,
    listing_version VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    basis_ref VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    submitted_ms BIGINT NOT NULL,
    CONSTRAINT uq_trade_image_group_submission_request UNIQUE (actor_user_id,request_id),
    CONSTRAINT uq_trade_image_group_submission_revision UNIQUE (draft_id,revision),
    CONSTRAINT fk_trade_image_group_submission_group FOREIGN KEY (group_id)
        REFERENCES marketing_trade_image_group_evidence(group_id),
    CONSTRAINT fk_trade_image_group_submission_revision FOREIGN KEY (draft_id,revision)
        REFERENCES marketing_trade_draft_revision(draft_id,revision),
    CONSTRAINT fk_trade_image_group_submission_owner FOREIGN KEY (draft_id,actor_user_id)
        REFERENCES marketing_trade_draft(draft_id,actor_user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
