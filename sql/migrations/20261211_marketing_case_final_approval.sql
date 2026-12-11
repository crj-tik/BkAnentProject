-- 正文许可和图文终审各自留据；旧纯文案审和在售许可不参与回填。
CREATE TABLE IF NOT EXISTS marketing_case_body_right (
    right_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    account_id BIGINT NOT NULL,
    binding_version BIGINT NOT NULL,
    owner_user_id BIGINT NOT NULL,
    draft_id VARCHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    revision BIGINT NOT NULL,
    body_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    reviewer_user_id BIGINT NOT NULL,
    evidence_ref VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    expires_epoch BIGINT NOT NULL,
    approved_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    revoked_by BIGINT NULL,
    revoked_at TIMESTAMP(6) NULL,
    CONSTRAINT fk_case_body_channel FOREIGN KEY (account_id) REFERENCES marketing_department_channel(account_id),
    CONSTRAINT ck_case_body_expiry CHECK (expires_epoch > 0)
);

CREATE TABLE IF NOT EXISTS marketing_case_image_expiry (
    right_id VARCHAR(36) NOT NULL PRIMARY KEY,
    expires_epoch BIGINT NOT NULL,
    CONSTRAINT fk_case_image_expiry_right FOREIGN KEY (right_id) REFERENCES marketing_publication_right(right_id),
    CONSTRAINT ck_case_image_expiry CHECK (expires_epoch > 0)
);

CREATE TABLE IF NOT EXISTS marketing_case_final_approval (
    decision_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    account_id BIGINT NOT NULL,
    binding_version BIGINT NOT NULL,
    owner_user_id BIGINT NOT NULL,
    reviewer_user_id BIGINT NOT NULL,
    draft_id VARCHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    packet_id VARCHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    revision BIGINT NOT NULL,
    preview_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    body_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    frozen_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    basis_ref VARCHAR(100) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    body_right_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    image_right_id VARCHAR(36) NOT NULL,
    approved_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT uk_case_final_combination UNIQUE (account_id,binding_version,frozen_hash,body_right_id,image_right_id),
    CONSTRAINT fk_case_final_body FOREIGN KEY (body_right_id) REFERENCES marketing_case_body_right(right_id),
    CONSTRAINT fk_case_final_channel FOREIGN KEY (account_id) REFERENCES marketing_department_channel(account_id)
);
