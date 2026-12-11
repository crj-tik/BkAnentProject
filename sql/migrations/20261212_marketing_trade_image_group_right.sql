CREATE TABLE IF NOT EXISTS marketing_trade_image_group_right (
    right_id CHAR(36) NOT NULL,
    account_id BIGINT NOT NULL,
    binding_version BIGINT NOT NULL,
    confirmation_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    part_position SMALLINT NOT NULL,
    purpose VARCHAR(32) NOT NULL,
    part_hash CHAR(64) NOT NULL,
    reviewer_user_id BIGINT NOT NULL,
    evidence_ref VARCHAR(128) NOT NULL,
    expires_epoch BIGINT NOT NULL,
    revoked_epoch BIGINT NULL,
    revoked_by BIGINT NULL,
    PRIMARY KEY (right_id),
    KEY idx_mtg_right_scope (account_id, binding_version, confirmation_id, purpose, part_position),
    CONSTRAINT fk_mtg_right_confirmation FOREIGN KEY (confirmation_id)
        REFERENCES marketing_trade_image_group_confirmation (confirmation_id),
    CONSTRAINT ck_mtg_right_position CHECK (part_position BETWEEN 0 AND 2),
    CONSTRAINT ck_mtg_right_purpose CHECK (purpose = 'TRADE_COMPLETED_CASE')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
