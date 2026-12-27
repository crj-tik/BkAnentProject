USE bk_customer;

-- 一次已认证结束的不可变真实回执；无变化也保留，不制造需求版本。
CREATE TABLE IF NOT EXISTS customer_demand_commit_receipt (
    customer_id BIGINT NOT NULL,
    closure_id VARCHAR(128) NOT NULL,
    actor_id VARCHAR(64) NOT NULL,
    company_id BIGINT NOT NULL,
    session_id VARCHAR(128) NOT NULL,
    source_run_id VARCHAR(128) NOT NULL,
    runtime_revision BIGINT NOT NULL,
    baseline_version BIGINT NOT NULL,
    role_version BIGINT NOT NULL,
    accepted_message_sequence BIGINT NOT NULL,
    end_event_ref VARCHAR(128) NOT NULL,
    request_hash CHAR(64) NOT NULL,
    result_json LONGTEXT NOT NULL,
    demand_version BIGINT NOT NULL,
    changed_fields_json LONGTEXT NOT NULL,
    source_refs_json LONGTEXT NOT NULL,
    recorded_at_ms BIGINT NOT NULL,
    PRIMARY KEY(customer_id,closure_id),
    UNIQUE KEY uk_demand_commit_runtime(actor_id,session_id,runtime_revision),
    CONSTRAINT fk_demand_commit_runtime FOREIGN KEY(actor_id,session_id,runtime_revision)
        REFERENCES customer_demand_runtime_revision(actor_id,session_id,runtime_revision),
    CONSTRAINT fk_demand_commit_revision FOREIGN KEY(customer_id,demand_version)
        REFERENCES customer_demand_revision(customer_id,demand_version)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
