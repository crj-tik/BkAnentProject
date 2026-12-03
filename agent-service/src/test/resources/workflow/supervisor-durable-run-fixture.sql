-- H2 fixture for the durable projection. Columns and defaults mirror the three production tables
-- in 20261013_mysql_init_bootstrap.sql, 20261004_supervisor_orchestration.sql,
-- and 20261004_supervisor_run_control.sql. Secondary indexes and MySQL table options are omitted.
CREATE TABLE agent_workflow_checkpoint (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    task_id VARCHAR(64) NOT NULL,
    session_id VARCHAR(64) NOT NULL,
    trace_id VARCHAR(64) NOT NULL,
    workflow_status VARCHAR(32) NOT NULL,
    selected_agent_id VARCHAR(64),
    pending_approval_id VARCHAR(64),
    snapshot_json LONGTEXT NOT NULL,
    checkpoint_version INT NOT NULL DEFAULT 1,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    deleted TINYINT NOT NULL DEFAULT 0,
    UNIQUE (task_id, checkpoint_version)
);

CREATE TABLE agent_async_workflow (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    async_workflow_id VARCHAR(64) NOT NULL UNIQUE,
    session_id VARCHAR(64) NOT NULL,
    task_id VARCHAR(64) NOT NULL,
    trace_id VARCHAR(64) NOT NULL,
    user_id VARCHAR(64),
    status VARCHAR(32) NOT NULL,
    result_json LONGTEXT,
    error_message TEXT,
    original_request_json LONGTEXT NOT NULL,
    cancel_requested TINYINT NOT NULL DEFAULT 0,
    started_at_ms BIGINT,
    finished_at_ms BIGINT,
    attempt_count INT NOT NULL DEFAULT 0,
    lease_owner VARCHAR(128),
    lease_until_ms BIGINT,
    next_attempt_at_ms BIGINT,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    deleted TINYINT NOT NULL DEFAULT 0
);

CREATE TABLE agent_orchestration_run (
    run_id VARCHAR(128) PRIMARY KEY,
    user_id VARCHAR(128) NOT NULL,
    request_json LONGTEXT NOT NULL,
    lease_owner VARCHAR(128),
    lease_until_ms BIGINT NOT NULL DEFAULT 0,
    cancel_requested INTEGER NOT NULL DEFAULT 0
);
