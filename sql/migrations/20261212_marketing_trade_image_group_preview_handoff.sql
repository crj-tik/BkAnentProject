-- 阅览交接只引用现有脱敏冻结组；不复制任何私稿、原图或许可。
CREATE TABLE IF NOT EXISTS marketing_trade_image_group_preview_handoff (
    handoff_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    account_id BIGINT NOT NULL,
    binding_version BIGINT NOT NULL,
    owner_user_id BIGINT NOT NULL,
    reviewer_user_id BIGINT NOT NULL,
    request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    confirmation_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    group_hash BINARY(32) NOT NULL,
    created_ms BIGINT NOT NULL,
    expires_ms BIGINT NOT NULL,
    revoked_ms BIGINT NULL,
    CONSTRAINT uq_mtg_preview_actor_request UNIQUE (account_id,owner_user_id,request_id),
    CONSTRAINT fk_mtg_preview_confirmation FOREIGN KEY (confirmation_id)
        REFERENCES marketing_trade_image_group_confirmation(confirmation_id),
    CONSTRAINT ck_mtg_preview_reviewer CHECK (owner_user_id<>reviewer_user_id),
    CONSTRAINT ck_mtg_preview_expiry CHECK (expires_ms > created_ms AND expires_ms-created_ms <= 1800000),
    KEY idx_mtg_preview_current (account_id,binding_version,confirmation_id,expires_ms)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
