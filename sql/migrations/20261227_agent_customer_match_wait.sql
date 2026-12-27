USE bk_agent;

CREATE TABLE IF NOT EXISTS agent_customer_match_wait (
    run_id VARCHAR(128) NOT NULL PRIMARY KEY,
    actor_id VARCHAR(64) NOT NULL,
    session_id VARCHAR(128) NOT NULL,
    original_task_id VARCHAR(128) NOT NULL,
    original_message_id VARCHAR(128) NOT NULL,
    wait_json LONGTEXT NOT NULL,
    input_id VARCHAR(128) NULL,
    input_request_id VARCHAR(128) NULL,
    input_message_hash CHAR(64) NULL,
    resume_json LONGTEXT NULL,
    resume_task_id VARCHAR(128) NULL,
    created_at_ms BIGINT NOT NULL,
    UNIQUE KEY uk_customer_match_wait_input(actor_id,input_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
