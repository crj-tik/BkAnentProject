-- 只保存本次真实 Listing 核验与确切组的绑定，不保存过户材料或权限凭据。
CREATE TABLE IF NOT EXISTS marketing_trade_image_group_source_proof (
    proof_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    confirmation_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    actor_user_id BIGINT NOT NULL,
    request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    evidence_hash BINARY(32) NOT NULL,
    checked_ms BIGINT NOT NULL,
    expires_ms BIGINT NOT NULL,
    CONSTRAINT uq_mtg_source_actor_request UNIQUE (actor_user_id,request_id),
    CONSTRAINT fk_mtg_source_confirmation FOREIGN KEY (confirmation_id)
        REFERENCES marketing_trade_image_group_confirmation(confirmation_id),
    CONSTRAINT ck_mtg_source_expiry CHECK (expires_ms > checked_ms AND expires_ms - checked_ms <= 30000)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
