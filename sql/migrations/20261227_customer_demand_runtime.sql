USE bk_customer;

CREATE TABLE IF NOT EXISTS customer_demand_runtime (
    actor_id VARCHAR(64) NOT NULL,
    session_id VARCHAR(128) NOT NULL,
    company_id BIGINT NOT NULL,
    customer_id BIGINT NOT NULL,
    baseline_version BIGINT NOT NULL,
    role_version BIGINT NOT NULL,
    current_revision BIGINT NOT NULL,
    PRIMARY KEY (actor_id,session_id),
    CONSTRAINT fk_demand_runtime_baseline FOREIGN KEY(customer_id,baseline_version)
        REFERENCES customer_demand_revision(customer_id,demand_version)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS customer_demand_runtime_revision (
    actor_id VARCHAR(64) NOT NULL,
    session_id VARCHAR(128) NOT NULL,
    runtime_revision BIGINT NOT NULL,
    run_id VARCHAR(128) NOT NULL,
    task_id VARCHAR(128) NOT NULL,
    message_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    request_hash CHAR(64) NOT NULL,
    patch_json LONGTEXT NOT NULL,
    criteria_json LONGTEXT NOT NULL,
    observed_at_ms BIGINT NOT NULL,
    PRIMARY KEY (actor_id,session_id,runtime_revision),
    UNIQUE KEY uk_demand_runtime_run (actor_id,session_id,run_id),
    UNIQUE KEY uk_demand_runtime_task (actor_id,task_id),
    CONSTRAINT fk_demand_runtime_revision_session FOREIGN KEY(actor_id,session_id)
        REFERENCES customer_demand_runtime(actor_id,session_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
