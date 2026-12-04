CREATE TABLE IF NOT EXISTS marketing_campaign_manual_review (
    correction_id VARCHAR(36) NOT NULL PRIMARY KEY,
    attempt_id VARCHAR(36) NOT NULL,
    attempt_version BIGINT NOT NULL,
    operator_user_id BIGINT NOT NULL,
    request_id VARCHAR(128) NOT NULL,
    request_hash CHAR(64) NOT NULL,
    previous_status VARCHAR(32) NOT NULL,
    reason VARCHAR(1000) NOT NULL,
    recorded_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE KEY uk_campaign_manual_review_attempt (attempt_id),
    UNIQUE KEY uk_campaign_manual_review_operation (operator_user_id, request_id)
);

CREATE TABLE IF NOT EXISTS marketing_campaign_manual_resend (
    correction_id VARCHAR(36) NOT NULL PRIMARY KEY,
    previous_attempt_id VARCHAR(36) NOT NULL,
    attempt_id VARCHAR(36) NOT NULL,
    receipt_id VARCHAR(36) NOT NULL,
    operator_user_id BIGINT NOT NULL,
    request_id VARCHAR(128) NOT NULL,
    request_hash CHAR(64) NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE KEY uk_campaign_resend_previous (previous_attempt_id),
    UNIQUE KEY uk_campaign_resend_attempt (attempt_id),
    UNIQUE KEY uk_campaign_resend_request (operator_user_id, request_id)
);
