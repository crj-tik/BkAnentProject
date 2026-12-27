USE bk_agent;

-- 已完成原匹配的新一轮，仅保存本轮明确增量及原业务引用；不写入通用历史或工作成果。
CREATE TABLE IF NOT EXISTS agent_customer_match_revision_input (
    run_id VARCHAR(128) NOT NULL PRIMARY KEY,
    actor_id VARCHAR(64) NOT NULL,
    session_id VARCHAR(128) NOT NULL,
    work_id VARCHAR(128) NOT NULL,
    customer_id VARCHAR(19) NOT NULL,
    context_revision BIGINT NOT NULL,
    previous_run_id VARCHAR(128) NOT NULL,
    input_hash CHAR(64) NOT NULL,
    payload_json LONGTEXT NOT NULL,
    created_at_ms BIGINT NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
