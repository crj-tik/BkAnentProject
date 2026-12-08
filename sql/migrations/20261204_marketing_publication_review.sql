-- Human review is a separate decision; the terminal delivery result is never overwritten.
CREATE TABLE IF NOT EXISTS marketing_publication_delivery_correction (
    correction_id CHAR(36) NOT NULL,
    attempt_id CHAR(36) NOT NULL,
    attempt_version BIGINT NOT NULL,
    previous_status VARCHAR(16) NOT NULL,
    decision VARCHAR(16) NOT NULL,
    operator_user_id BIGINT NOT NULL,
    task_id VARCHAR(128) NOT NULL,
    message_id VARCHAR(128) NOT NULL,
    reason VARCHAR(1000) CHARACTER SET utf8mb4 NOT NULL,
    recorded_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (correction_id),
    UNIQUE KEY uk_marketing_correction_attempt (attempt_id, attempt_version),
    UNIQUE KEY uk_marketing_correction_command (task_id, message_id),
    CONSTRAINT fk_marketing_correction_attempt FOREIGN KEY (attempt_id)
        REFERENCES marketing_publication_delivery_attempt (attempt_id),
    CONSTRAINT ck_marketing_correction_terminal CHECK (
        attempt_version > 0 AND previous_status IN ('SUCCEEDED','FAILED','OUTCOME_UNKNOWN')
        AND decision = 'NOT_PUBLISHED' AND operator_user_id > 0 AND CHAR_LENGTH(TRIM(reason)) > 0
    )
) ENGINE=InnoDB DEFAULT CHARACTER SET ascii COLLATE ascii_bin;

-- One separately confirmed resend per correction. The new attempt owns its own click and receipt in 980.
CREATE TABLE IF NOT EXISTS marketing_publication_delivery_resend (
    correction_id CHAR(36) NOT NULL,
    attempt_id CHAR(36) NOT NULL,
    confirmation_hash CHAR(64) NOT NULL,
    PRIMARY KEY (correction_id),
    UNIQUE KEY uk_marketing_resend_attempt (attempt_id),
    CONSTRAINT fk_marketing_resend_correction FOREIGN KEY (correction_id)
        REFERENCES marketing_publication_delivery_correction (correction_id),
    CONSTRAINT fk_marketing_resend_attempt FOREIGN KEY (attempt_id)
        REFERENCES marketing_publication_delivery_attempt (attempt_id)
) ENGINE=InnoDB DEFAULT CHARACTER SET ascii COLLATE ascii_bin;
