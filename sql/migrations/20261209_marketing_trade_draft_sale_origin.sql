-- Original in-sale revision is immutable provenance, never an approval or asset grant.
CREATE TABLE IF NOT EXISTS marketing_trade_draft_sale_origin (
    draft_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    actor_user_id BIGINT NOT NULL,
    legacy_content_id VARCHAR(40) NOT NULL,
    legacy_revision BIGINT NOT NULL,
    legacy_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    CONSTRAINT fk_trade_sale_origin_draft FOREIGN KEY (draft_id,actor_user_id)
        REFERENCES marketing_trade_draft(draft_id,actor_user_id),
    CONSTRAINT fk_trade_sale_origin_revision FOREIGN KEY (legacy_content_id,legacy_revision)
        REFERENCES marketing_workflow_draft_revision(content_id,revision_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
