CREATE TABLE IF NOT EXISTS marketing_publication_workflow (
    task_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    actor_user_id BIGINT NOT NULL,
    department_id BIGINT NOT NULL,
    run_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    session_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    stage VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    frozen_state_json LONGTEXT NULL,
    wait_json LONGTEXT NULL,
    expires_ms BIGINT NULL,
    UNIQUE KEY uk_marketing_publication_run (actor_user_id, run_id)
);

CREATE TABLE IF NOT EXISTS marketing_publication_workflow_receipt (
    task_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    message_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    command_hash CHAR(64) NOT NULL,
    result_json LONGTEXT NOT NULL,
    PRIMARY KEY (task_id, message_id),
    CONSTRAINT fk_marketing_publication_receipt_task FOREIGN KEY (task_id) REFERENCES marketing_publication_workflow(task_id)
);
