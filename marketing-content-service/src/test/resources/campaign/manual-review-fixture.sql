SET MODE MySQL;

CREATE TABLE marketing_campaign_outbox (
    attempt_id VARCHAR(36) PRIMARY KEY,
    event_id VARCHAR(36),
    state VARCHAR(16) NOT NULL,
    lease_token VARCHAR(36),
    lease_until TIMESTAMP(6),
    completed_at TIMESTAMP(6),
    updated_at TIMESTAMP(6)
);

CREATE TABLE marketing_campaign_publish_attempt (
    attempt_id VARCHAR(36) PRIMARY KEY,
    attempt_version BIGINT NOT NULL DEFAULT 1,
    status VARCHAR(32) NOT NULL,
    receipt_id VARCHAR(36),
    plan_id VARCHAR(36),
    target_index INT,
    platform VARCHAR(32),
    account_id BIGINT,
    data_mode VARCHAR(16),
    message VARCHAR(1024)
);

CREATE TABLE marketing_campaign_publish_request (
    receipt_id VARCHAR(36) PRIMARY KEY,
    plan_id VARCHAR(36) NOT NULL,
    owner_user_id BIGINT NOT NULL
);

CREATE TABLE marketing_campaign_manual_review (
    correction_id VARCHAR(36) NOT NULL PRIMARY KEY,
    attempt_id VARCHAR(36) NOT NULL UNIQUE,
    attempt_version BIGINT NOT NULL,
    operator_user_id BIGINT NOT NULL,
    request_id VARCHAR(128) NOT NULL,
    request_hash CHAR(64) NOT NULL,
    previous_status VARCHAR(32) NOT NULL,
    reason VARCHAR(1000) NOT NULL,
    recorded_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE (operator_user_id, request_id)
);

CREATE TABLE marketing_campaign_manual_resend (
    correction_id VARCHAR(36) PRIMARY KEY,
    previous_attempt_id VARCHAR(36) NOT NULL UNIQUE,
    attempt_id VARCHAR(36) NOT NULL UNIQUE,
    receipt_id VARCHAR(36) NOT NULL,
    operator_user_id BIGINT NOT NULL,
    request_id VARCHAR(128) NOT NULL,
    request_hash CHAR(64) NOT NULL,
    UNIQUE (operator_user_id, request_id)
);

CREATE TABLE marketing_campaign_publish_receipt (
    receipt_id VARCHAR(36) PRIMARY KEY,
    plan_id VARCHAR(36) NOT NULL,
    request_id VARCHAR(128) NOT NULL,
    status VARCHAR(32) NOT NULL,
    data_mode VARCHAR(16) NOT NULL,
    UNIQUE (plan_id, request_id)
);

CREATE TABLE marketing_campaign_event (
    event_id VARCHAR(36) PRIMARY KEY,
    attempt_id VARCHAR(36) NOT NULL,
    event_type VARCHAR(32) NOT NULL,
    data_mode VARCHAR(16) NOT NULL,
    payload_json TEXT NOT NULL
);
