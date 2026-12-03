CREATE TABLE IF NOT EXISTS agent_supervised_draft_workflow (
    run_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    actor_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    session_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    state_json MEDIUMTEXT NOT NULL,
    active_request_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
    approval_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
    approval_expires_ms BIGINT NULL,
    lease_token CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    lease_until_ms BIGINT NOT NULL DEFAULT 0,
    updated_ms BIGINT NOT NULL,
    UNIQUE KEY uk_supervised_draft_approval (approval_id),
    KEY idx_supervised_draft_owner (actor_id, approval_expires_ms, updated_ms)
);

CREATE TABLE IF NOT EXISTS agent_supervised_draft_command (
    run_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    input_hash CHAR(64) NOT NULL,
    required_operation VARCHAR(96) NOT NULL,
    result_json MEDIUMTEXT NULL,
    PRIMARY KEY (run_id, request_id),
    CONSTRAINT fk_supervised_draft_command_run FOREIGN KEY (run_id)
        REFERENCES agent_supervised_draft_workflow (run_id)
);

CREATE TABLE IF NOT EXISTS agent_supervised_draft_exchange (
    run_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    message_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    sdk_task_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_json MEDIUMTEXT NOT NULL,
    result_json MEDIUMTEXT NOT NULL,
    observed_ms BIGINT NOT NULL,
    PRIMARY KEY (run_id, message_id),
    CONSTRAINT fk_supervised_draft_exchange_command FOREIGN KEY (run_id, request_id)
        REFERENCES agent_supervised_draft_command (run_id, request_id)
);
