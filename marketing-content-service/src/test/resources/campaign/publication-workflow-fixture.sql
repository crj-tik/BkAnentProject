CREATE TABLE marketing_publication_delivery_correction (
    correction_id CHAR(36) PRIMARY KEY,
    attempt_id CHAR(36) NOT NULL,
    attempt_version BIGINT NOT NULL,
    previous_status VARCHAR(16) NOT NULL,
    decision VARCHAR(16) NOT NULL
);

CREATE TABLE marketing_publication_delivery_verification (
    verification_id CHAR(36) PRIMARY KEY,
    attempt_id CHAR(36) NOT NULL,
    attempt_version BIGINT NOT NULL,
    previous_status VARCHAR(16) NOT NULL
);

CREATE TABLE marketing_draft_image_publication (
    image_uuid CHAR(36) PRIMARY KEY,
    image_revision BIGINT NOT NULL,
    image_hash CHAR(64) NOT NULL
);
CREATE TABLE marketing_publication_workflow (
    task_id VARCHAR(128) PRIMARY KEY,
    actor_user_id BIGINT NOT NULL,
    department_id BIGINT NOT NULL,
    run_id VARCHAR(128) NOT NULL,
    session_id VARCHAR(128) NOT NULL,
    stage VARCHAR(24) NOT NULL,
    frozen_state_json CLOB,
    wait_json CLOB,
    expires_ms BIGINT,
    UNIQUE (actor_user_id, run_id)
);
CREATE TABLE marketing_publication_workflow_receipt (
    task_id VARCHAR(128) REFERENCES marketing_publication_workflow(task_id),
    message_id VARCHAR(128) NOT NULL,
    command_hash CHAR(64) NOT NULL,
    result_json CLOB NOT NULL,
    PRIMARY KEY (task_id, message_id)
);
CREATE TABLE marketing_publication_plan_image_ref (
    task_id VARCHAR(128) NOT NULL,
    image_uuid CHAR(36) NOT NULL,
    image_revision BIGINT NOT NULL,
    image_hash CHAR(64) NOT NULL,
    content_id VARCHAR(40) NOT NULL,
    content_revision BIGINT NOT NULL,
    content_hash CHAR(64) NOT NULL,
    actor_user_id BIGINT NOT NULL,
    department_id BIGINT NOT NULL,
    platform VARCHAR(32) NOT NULL,
    account_id BIGINT NOT NULL,
    binding_version BIGINT NOT NULL,
    plan_id VARCHAR(128) NOT NULL,
    plan_version BIGINT NOT NULL,
    snapshot_hash CHAR(64) NOT NULL,
    PRIMARY KEY (task_id, image_uuid)
);
