-- 独立人工终审记录只绑定合法的冻结组、交接、来源及三条许可；不代表入队。
CREATE TABLE IF NOT EXISTS marketing_trade_image_group_final_approval (
    decision_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    account_id BIGINT NOT NULL,
    binding_version BIGINT NOT NULL,
    owner_user_id BIGINT NOT NULL,
    reviewer_user_id BIGINT NOT NULL,
    confirmation_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    handoff_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    source_proof_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    evidence_hash BINARY(32) NOT NULL,
    body_right_id CHAR(36) NOT NULL,
    first_image_right_id CHAR(36) NOT NULL,
    second_image_right_id CHAR(36) NOT NULL,
    approved_ms BIGINT NOT NULL,
    CONSTRAINT uq_mtg_final_reviewer_request UNIQUE (account_id,reviewer_user_id,request_id),
    CONSTRAINT uq_mtg_final_combination UNIQUE (account_id,binding_version,confirmation_id,
                                                 body_right_id,first_image_right_id,second_image_right_id),
    CONSTRAINT fk_mtg_final_confirmation FOREIGN KEY (confirmation_id)
        REFERENCES marketing_trade_image_group_confirmation(confirmation_id),
    CONSTRAINT fk_mtg_final_handoff FOREIGN KEY (handoff_id)
        REFERENCES marketing_trade_image_group_preview_handoff(handoff_id),
    CONSTRAINT fk_mtg_final_source FOREIGN KEY (source_proof_id)
        REFERENCES marketing_trade_image_group_source_proof(proof_id),
    CONSTRAINT fk_mtg_final_body_right FOREIGN KEY (body_right_id)
        REFERENCES marketing_trade_image_group_right(right_id),
    CONSTRAINT fk_mtg_final_first_right FOREIGN KEY (first_image_right_id)
        REFERENCES marketing_trade_image_group_right(right_id),
    CONSTRAINT fk_mtg_final_second_right FOREIGN KEY (second_image_right_id)
        REFERENCES marketing_trade_image_group_right(right_id),
    CONSTRAINT ck_mtg_final_reviewer CHECK (owner_user_id<>reviewer_user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
