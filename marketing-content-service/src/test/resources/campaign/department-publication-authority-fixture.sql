CREATE TABLE marketing_campaign_account (
    id BIGINT PRIMARY KEY,
    platform VARCHAR_IGNORECASE(32) NOT NULL,
    external_account_ref VARCHAR_IGNORECASE(128) NOT NULL,
    data_mode VARCHAR_IGNORECASE(16) NOT NULL,
    active TINYINT NOT NULL,
    UNIQUE (platform, external_account_ref)
);

CREATE TABLE marketing_department_channel (
    account_id BIGINT PRIMARY KEY,
    department_id BIGINT NOT NULL,
    external_user_id VARCHAR(128) NOT NULL UNIQUE,
    endpoint_key VARCHAR(64) NOT NULL UNIQUE,
    binding_version BIGINT NOT NULL DEFAULT 1,
    active TINYINT NOT NULL DEFAULT 1,
    bound_by BIGINT NOT NULL,
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
);

CREATE TABLE marketing_department_channel_grant (
    account_id BIGINT NOT NULL REFERENCES marketing_department_channel(account_id),
    actor_user_id BIGINT NOT NULL,
    operation VARCHAR(20) NOT NULL,
    binding_version BIGINT NOT NULL,
    active TINYINT NOT NULL DEFAULT 1,
    assigned_by BIGINT NOT NULL,
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (account_id, actor_user_id, operation)
);

-- The revision store has binary comparison; the rights migration inherits the database collation.
CREATE TABLE marketing_workflow_draft_revision (
    content_id VARCHAR(40) NOT NULL,
    revision_no BIGINT NOT NULL,
    content_hash CHAR(64) NOT NULL,
    draft_json CLOB NOT NULL,
    PRIMARY KEY (content_id, revision_no)
);

CREATE TABLE marketing_workflow_draft_approval (
    approval_id VARCHAR(128) PRIMARY KEY,
    content_id VARCHAR(40) NOT NULL,
    revision_no BIGINT NOT NULL,
    UNIQUE (content_id, revision_no),
    FOREIGN KEY (content_id, revision_no) REFERENCES marketing_workflow_draft_revision(content_id, revision_no)
);

CREATE TABLE marketing_publication_right (
    right_id VARCHAR_IGNORECASE(36) PRIMARY KEY,
    account_id BIGINT NOT NULL REFERENCES marketing_department_channel(account_id),
    binding_version BIGINT NOT NULL,
    content_id VARCHAR_IGNORECASE(40) NOT NULL,
    content_revision BIGINT NOT NULL,
    content_hash VARCHAR_IGNORECASE(64) NOT NULL,
    image_uuid VARCHAR_IGNORECASE(36) NOT NULL,
    image_version BIGINT NOT NULL,
    image_hash VARCHAR_IGNORECASE(64) NOT NULL,
    purpose VARCHAR(40) NOT NULL,
    approved_by BIGINT NOT NULL,
    evidence_ref VARCHAR(128) NOT NULL,
    approved_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    revoked_by BIGINT,
    revoked_at TIMESTAMP(6)
);

CREATE TABLE marketing_publication_pre_review_right (
    right_id VARCHAR(36) PRIMARY KEY,
    account_id BIGINT NOT NULL,
    binding_version BIGINT NOT NULL,
    content_id VARCHAR(40) NOT NULL,
    working_revision BIGINT NOT NULL,
    working_hash CHAR(64) NOT NULL,
    owner_user_id BIGINT NOT NULL,
    image_uuid VARCHAR(36) NOT NULL,
    image_version BIGINT NOT NULL,
    image_hash CHAR(64) NOT NULL,
    purpose VARCHAR(40) NOT NULL,
    approved_by BIGINT NOT NULL,
    evidence_ref VARCHAR(128) NOT NULL,
    approved_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    revoked_by BIGINT,
    revoked_at TIMESTAMP(6)
);
