-- The durable boundary for one human publication confirmation. Workflow owns authorization and sending.
CREATE TABLE IF NOT EXISTS marketing_publication_delivery_attempt (
    attempt_id CHAR(36) NOT NULL,
    receipt_id CHAR(36) NOT NULL,
    task_id VARCHAR(128) NOT NULL,
    message_id VARCHAR(128) NOT NULL,
    actor_user_id BIGINT NOT NULL,
    department_id BIGINT NOT NULL,
    account_id BIGINT NOT NULL,
    binding_version BIGINT NOT NULL,
    platform VARCHAR(32) NOT NULL,
    plan_id VARCHAR(128) NOT NULL,
    plan_version BIGINT NOT NULL,
    snapshot_hash CHAR(64) NOT NULL,
    content_id VARCHAR(40) NOT NULL,
    content_revision BIGINT NOT NULL,
    content_hash CHAR(64) NOT NULL,
    status VARCHAR(16) NOT NULL,
    attempt_version BIGINT NOT NULL,
    lease_token CHAR(36) NULL,
    lease_expires_at TIMESTAMP(6) NULL,
    external_id VARCHAR(128) NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    recorded_at TIMESTAMP(6) NULL,
    PRIMARY KEY (attempt_id),
    UNIQUE KEY uk_marketing_delivery_message (task_id, message_id),
    UNIQUE KEY uk_marketing_delivery_receipt (receipt_id),
    KEY idx_marketing_delivery_expiry (status, lease_expires_at),
    CONSTRAINT ck_marketing_delivery_lifecycle CHECK (
        (status = 'PENDING' AND attempt_version = 1 AND lease_token IS NULL AND lease_expires_at IS NULL AND recorded_at IS NULL)
        OR (status = 'CLAIMED' AND attempt_version = 2 AND lease_token IS NOT NULL AND lease_expires_at IS NOT NULL AND recorded_at IS NULL)
        OR (status IN ('SUCCEEDED','FAILED','OUTCOME_UNKNOWN') AND attempt_version = 3 AND lease_token IS NULL
            AND lease_expires_at IS NOT NULL AND recorded_at IS NOT NULL)
    ),
    CONSTRAINT ck_marketing_delivery_external_id CHECK (external_id IS NULL OR status = 'SUCCEEDED')
) ENGINE=InnoDB DEFAULT CHARACTER SET ascii COLLATE ascii_bin;

-- No dependency on a mutable rights row: preserve the exact historical evidence after revocation.
CREATE TABLE IF NOT EXISTS marketing_publication_delivery_use (
    attempt_id CHAR(36) NOT NULL,
    image_uuid CHAR(36) NOT NULL,
    image_version BIGINT NOT NULL,
    image_hash CHAR(64) NOT NULL,
    purpose VARCHAR(40) NOT NULL,
    right_id VARCHAR(36) NOT NULL,
    PRIMARY KEY (attempt_id, image_uuid),
    UNIQUE KEY uk_marketing_delivery_right (right_id, attempt_id),
    CONSTRAINT fk_marketing_delivery_use_attempt FOREIGN KEY (attempt_id)
        REFERENCES marketing_publication_delivery_attempt (attempt_id)
) ENGINE=InnoDB DEFAULT CHARACTER SET ascii COLLATE ascii_bin;
