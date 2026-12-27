USE bk_customer;

CREATE TABLE IF NOT EXISTS customer_match_record (
    record_id VARCHAR(64) NOT NULL PRIMARY KEY,
    actor_id VARCHAR(64) NOT NULL,
    company_id BIGINT NOT NULL,
    run_id VARCHAR(128) NOT NULL,
    session_id VARCHAR(128) NOT NULL,
    task_id VARCHAR(128) NOT NULL,
    message_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    customer_id BIGINT NOT NULL,
    role_version BIGINT NOT NULL,
    request_hash CHAR(64) NOT NULL,
    result_json LONGTEXT NOT NULL,
    refs_json LONGTEXT NOT NULL,
    created_at_ms BIGINT NOT NULL,
    UNIQUE KEY uk_customer_match_original (actor_id,run_id,session_id),
    UNIQUE KEY uk_customer_match_task (actor_id,task_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
