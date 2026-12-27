USE bk_agent;

-- 原工作明确结束，先持久接受事件；未知响应保留完全相同的原键和原条件引用。
CREATE TABLE IF NOT EXISTS studio_customer_demand_closure (
    work_id VARCHAR(64) NOT NULL,
    closure_id VARCHAR(128) NOT NULL,
    owner_id VARCHAR(64) NOT NULL,
    session_id VARCHAR(64) NOT NULL,
    source_run_id VARCHAR(128) NOT NULL,
    context_revision BIGINT NOT NULL,
    accepted_message_sequence BIGINT NOT NULL,
    request_id VARCHAR(128) NOT NULL,
    request_hash CHAR(64) NOT NULL,
    payload_json LONGTEXT NOT NULL,
    state VARCHAR(32) NOT NULL,
    attempt_count BIGINT NOT NULL DEFAULT 0,
    committed_demand_version BIGINT NULL,
    created_at_ms BIGINT NOT NULL,
    updated_at_ms BIGINT NOT NULL,
    PRIMARY KEY(work_id,closure_id),
    UNIQUE KEY uk_studio_demand_closure_request(work_id,request_id),
    UNIQUE KEY uk_studio_demand_closure_sequence(work_id,accepted_message_sequence),
    KEY idx_studio_demand_closure_owner(owner_id,work_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
