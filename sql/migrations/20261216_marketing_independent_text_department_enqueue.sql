-- 一份已受理内部申请只认一次人工确认；没有可重新认领的状态。
CREATE TABLE IF NOT EXISTS marketing_independent_text_department_enqueue (
    application_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    attempt_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    command_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    command_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    scope_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    company_id BIGINT NOT NULL,
    department_id BIGINT NOT NULL,
    actor_user_id BIGINT NOT NULL,
    target_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    target_version BIGINT NOT NULL,
    grant_version BIGINT NOT NULL,
    credential_epoch BIGINT NOT NULL,
    topic VARCHAR(100) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    claimed_ms BIGINT NOT NULL,
    expires_ms BIGINT NOT NULL,
    outcome VARCHAR(20) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    broker_name VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
    message_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
    queue_id INT NULL,
    queue_offset BIGINT NULL,
    recorded_ms BIGINT NULL,
    PRIMARY KEY(application_id),
    CONSTRAINT uq_independent_text_enqueue_attempt UNIQUE(attempt_id),
    CONSTRAINT uq_independent_text_enqueue_command UNIQUE(company_id,actor_user_id,command_id),
    CONSTRAINT fk_independent_text_enqueue_application FOREIGN KEY(application_id) REFERENCES marketing_independent_text_department_application(application_id),
    CONSTRAINT chk_independent_text_enqueue_scope CHECK(company_id>0 AND department_id>0 AND actor_user_id>0
        AND target_version>0 AND grant_version>0 AND credential_epoch>0 AND claimed_ms>0 AND expires_ms>claimed_ms),
    CONSTRAINT chk_independent_text_enqueue_state CHECK (
        (outcome='ENQUEUED' AND recorded_ms IS NOT NULL AND broker_name IS NOT NULL AND message_id IS NOT NULL
           AND queue_id IS NOT NULL AND queue_id>=0 AND queue_offset IS NOT NULL AND queue_offset>=0)
        OR (outcome IN ('CLAIMED','OUTCOME_UNKNOWN') AND broker_name IS NULL AND message_id IS NULL AND queue_id IS NULL
           AND queue_offset IS NULL AND ((outcome='CLAIMED' AND recorded_ms IS NULL)
           OR (outcome='OUTCOME_UNKNOWN' AND recorded_ms IS NOT NULL))))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
