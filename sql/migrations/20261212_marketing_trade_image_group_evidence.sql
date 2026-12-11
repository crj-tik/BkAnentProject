-- 两个有序的带标预览只作为审前证据，不产生审核、用权或发布记录。
CREATE TABLE IF NOT EXISTS marketing_trade_image_group_evidence (
    group_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    draft_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    revision BIGINT NOT NULL,
    actor_user_id BIGINT NOT NULL,
    request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    group_hash BINARY(32) NOT NULL,
    candidate_a_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    preview_a_hash BINARY(32) NOT NULL,
    preview_a_png MEDIUMBLOB NOT NULL,
    candidate_b_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    preview_b_hash BINARY(32) NOT NULL,
    preview_b_png MEDIUMBLOB NOT NULL,
    saved_ms BIGINT NOT NULL,
    CONSTRAINT uq_trade_image_group_request UNIQUE (actor_user_id,request_id),
    CONSTRAINT uq_trade_image_group_digest UNIQUE (draft_id,revision,group_hash),
    CONSTRAINT fk_trade_image_group_a FOREIGN KEY (candidate_a_id) REFERENCES marketing_trade_image_candidate(candidate_id),
    CONSTRAINT fk_trade_image_group_b FOREIGN KEY (candidate_b_id) REFERENCES marketing_trade_image_candidate(candidate_id),
    CONSTRAINT fk_trade_image_group_revision FOREIGN KEY (draft_id,revision)
        REFERENCES marketing_trade_draft_revision(draft_id,revision),
    CONSTRAINT fk_trade_image_group_owner FOREIGN KEY (draft_id,actor_user_id)
        REFERENCES marketing_trade_draft(draft_id,actor_user_id),
    CONSTRAINT ck_trade_image_group_pair CHECK (candidate_a_id <> candidate_b_id),
    CONSTRAINT ck_trade_image_group_a_png CHECK (OCTET_LENGTH(preview_a_png) BETWEEN 45 AND 8388608),
    CONSTRAINT ck_trade_image_group_b_png CHECK (OCTET_LENGTH(preview_b_png) BETWEEN 45 AND 8388608)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
