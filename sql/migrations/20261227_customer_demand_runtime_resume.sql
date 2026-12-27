USE bk_customer;

-- 允许同一逻辑原运行的真实补充确认形成下一修订，原修订与物理任务唯一性保持。
SELECT COUNT(*) INTO @old_demand_runtime_run
FROM information_schema.statistics
WHERE table_schema=DATABASE() AND table_name='customer_demand_runtime_revision' AND index_name='uk_demand_runtime_run';
SET @demand_runtime_resume_sql=IF(@old_demand_runtime_run>0,
'ALTER TABLE customer_demand_runtime_revision
    DROP INDEX uk_demand_runtime_run,
    ADD UNIQUE KEY uk_demand_runtime_run_message (actor_id,session_id,run_id,message_id),
    ADD KEY idx_demand_runtime_run_revision (actor_id,session_id,run_id,runtime_revision),
    ADD COLUMN response_json LONGTEXT NULL,
    ADD COLUMN next_resume_message_id VARCHAR(128) NULL,
    ADD COLUMN resume_parent_message_id VARCHAR(128) NULL,
    ADD COLUMN resume_approval_id VARCHAR(128) NULL,
    ADD COLUMN resume_decision_id VARCHAR(128) NULL,
    ADD UNIQUE KEY uk_demand_runtime_approval(actor_id,resume_approval_id),
    ADD UNIQUE KEY uk_demand_runtime_decision(actor_id,resume_decision_id)', 'SELECT 1');
PREPARE demand_runtime_resume_stmt FROM @demand_runtime_resume_sql;
EXECUTE demand_runtime_resume_stmt;
DEALLOCATE PREPARE demand_runtime_resume_stmt;
