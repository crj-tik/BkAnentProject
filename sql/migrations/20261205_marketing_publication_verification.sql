-- Positive verification is independent of the original channel receipt and never permits a resend.
CREATE TABLE IF NOT EXISTS marketing_publication_delivery_verification (
    verification_id CHAR(36) NOT NULL,
    attempt_id CHAR(36) NOT NULL,
    attempt_version BIGINT NOT NULL,
    previous_status VARCHAR(16) NOT NULL,
    operator_user_id BIGINT NOT NULL,
    task_id VARCHAR(128) NOT NULL,
    message_id VARCHAR(128) NOT NULL,
    reason VARCHAR(1000) CHARACTER SET utf8mb4 NOT NULL,
    external_publish_id VARCHAR(128) NOT NULL,
    recorded_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (verification_id),
    UNIQUE KEY uk_marketing_verification_attempt (attempt_id, attempt_version),
    UNIQUE KEY uk_marketing_verification_command (task_id, message_id),
    CONSTRAINT fk_marketing_verification_attempt FOREIGN KEY (attempt_id)
        REFERENCES marketing_publication_delivery_attempt (attempt_id),
    CONSTRAINT ck_marketing_verification_unknown CHECK (
        attempt_version > 0 AND previous_status = 'OUTCOME_UNKNOWN' AND operator_user_id > 0
        AND CHAR_LENGTH(TRIM(reason)) > 0 AND CHAR_LENGTH(TRIM(external_publish_id)) > 0
    )
) ENGINE=InnoDB DEFAULT CHARACTER SET ascii COLLATE ascii_bin;
