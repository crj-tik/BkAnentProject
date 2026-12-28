-- 事件账与任务只存原期间、范围路由摘要、有限进度及租约；不保存用户票据或客户资料。
CREATE TABLE IF NOT EXISTS business_sales_report_event_clock (
    company_id BIGINT NOT NULL,
    business_month CHAR(7) NOT NULL,
    generation BIGINT NOT NULL,
    PRIMARY KEY(company_id,business_month),
    CONSTRAINT ck_sales_event_generation CHECK(generation>=0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE IF NOT EXISTS business_sales_report_event_inbox (
    event_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    event_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    company_id BIGINT NOT NULL,
    periods_json TEXT NULL,
    routing_json TEXT NULL,
    period_cursor INT NOT NULL,
    scope_cursor CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    state VARCHAR(16) NOT NULL,
    received_ms BIGINT NOT NULL,
    completed_ms BIGINT NULL,
    CONSTRAINT ck_sales_event_state CHECK(state IN ('PENDING','DONE')),
    INDEX idx_sales_event_inbox(state,received_ms,event_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE IF NOT EXISTS business_sales_report_event_task (
    scope_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    requested_generation BIGINT NOT NULL,
    processed_generation BIGINT NOT NULL,
    next_due_ms BIGINT NOT NULL,
    lease_token CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    lease_until_ms BIGINT NULL,
    last_check_state VARCHAR(24) NOT NULL,
    CONSTRAINT fk_sales_event_task_head FOREIGN KEY(scope_key) REFERENCES business_sales_report_head(scope_key),
    CONSTRAINT ck_sales_event_task_progress CHECK(requested_generation>0 AND processed_generation>=0 AND requested_generation>=processed_generation),
    CONSTRAINT ck_sales_event_task_lease CHECK((lease_token IS NULL AND lease_until_ms IS NULL) OR
        (lease_token IS NOT NULL AND lease_until_ms IS NOT NULL)),
    INDEX idx_sales_event_task_due(next_due_ms,scope_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
-- mysql-index
-- 只按已发生事件的公司和原月有界游标读取登记范围；保留原报告键及历史记录。
SET @sales_event_index_sql = IF(
    EXISTS(SELECT 1 FROM information_schema.statistics WHERE table_schema=DATABASE()
        AND table_name='business_sales_report_head' AND index_name='idx_sales_event_registered_period'),
    'SELECT 1', 'ALTER TABLE business_sales_report_head ADD INDEX idx_sales_event_registered_period(company_id,business_month,scope_key)');
PREPARE sales_event_index_stmt FROM @sales_event_index_sql;
EXECUTE sales_event_index_stmt;
DEALLOCATE PREPARE sales_event_index_stmt;
