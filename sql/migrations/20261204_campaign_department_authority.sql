CREATE TABLE IF NOT EXISTS marketing_department_channel (
    account_id BIGINT NOT NULL PRIMARY KEY,
    department_id BIGINT NOT NULL,
    external_user_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    endpoint_key VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    binding_version BIGINT NOT NULL DEFAULT 1,
    active TINYINT NOT NULL DEFAULT 1,
    bound_by BIGINT NOT NULL,
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE KEY uk_marketing_department_external_user (external_user_id),
    UNIQUE KEY uk_marketing_department_endpoint (endpoint_key),
    KEY idx_marketing_department_channel_scope (department_id, active)
);

CREATE TABLE IF NOT EXISTS marketing_department_channel_grant (
    account_id BIGINT NOT NULL,
    actor_user_id BIGINT NOT NULL,
    operation VARCHAR(20) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    binding_version BIGINT NOT NULL,
    active TINYINT NOT NULL DEFAULT 1,
    assigned_by BIGINT NOT NULL,
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (account_id, actor_user_id, operation),
    CONSTRAINT fk_marketing_department_grant_channel FOREIGN KEY (account_id) REFERENCES marketing_department_channel(account_id)
);

CREATE TABLE IF NOT EXISTS marketing_publication_right (
    right_id VARCHAR(36) NOT NULL PRIMARY KEY,
    account_id BIGINT NOT NULL,
    binding_version BIGINT NOT NULL,
    content_id VARCHAR(40) NOT NULL,
    content_revision BIGINT NOT NULL,
    content_hash CHAR(64) NOT NULL,
    image_uuid CHAR(36) NOT NULL,
    image_version BIGINT NOT NULL,
    image_hash CHAR(64) NOT NULL,
    purpose VARCHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    approved_by BIGINT NOT NULL,
    evidence_ref VARCHAR(128) NOT NULL,
    approved_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    revoked_by BIGINT NULL,
    revoked_at TIMESTAMP(6) NULL,
    KEY idx_marketing_publication_right_use (account_id, content_id, content_revision, revoked_at),
    CONSTRAINT fk_marketing_publication_channel FOREIGN KEY (account_id) REFERENCES marketing_department_channel(account_id)
);
