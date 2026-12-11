-- 只保存原作者的人工内部确认；与终审、用权和发布台账分离。
CREATE TABLE IF NOT EXISTS marketing_trade_image_group_confirmation (
    confirmation_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    submission_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    group_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    draft_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    revision BIGINT NOT NULL,
    actor_user_id BIGINT NOT NULL,
    request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    group_hash BINARY(32) NOT NULL,
    content_digest BINARY(32) NOT NULL,
    preview_a_hash BINARY(32) NOT NULL,
    preview_b_hash BINARY(32) NOT NULL,
    confirmed_ms BIGINT NOT NULL,
    CONSTRAINT uq_trade_group_confirmation_request UNIQUE (actor_user_id,request_id),
    CONSTRAINT uq_trade_group_confirmation_submission UNIQUE (submission_id),
    CONSTRAINT fk_trade_group_confirmation_submission FOREIGN KEY (submission_id)
        REFERENCES marketing_trade_image_group_submission(submission_id),
    CONSTRAINT fk_trade_group_confirmation_group FOREIGN KEY (group_id)
        REFERENCES marketing_trade_image_group_evidence(group_id),
    CONSTRAINT fk_trade_group_confirmation_revision FOREIGN KEY (draft_id,revision)
        REFERENCES marketing_trade_draft_revision(draft_id,revision),
    CONSTRAINT fk_trade_group_confirmation_owner FOREIGN KEY (draft_id,actor_user_id)
        REFERENCES marketing_trade_draft(draft_id,actor_user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
