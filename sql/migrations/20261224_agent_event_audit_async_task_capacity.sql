USE bk_agent;
-- 原官方异步任务沿用完整子调用 ID；只扩大事件审计的远端任务标识，不截断或改写历史。
SET @audit_async_task_ddl = (SELECT IF(character_maximum_length < 128,
    CONCAT('ALTER TABLE agent_event_audit MODIFY COLUMN async_task_id VARCHAR(128) CHARACTER SET ',
           character_set_name,' COLLATE ',collation_name,' NULL DEFAULT NULL COMMENT ',QUOTE(column_comment)),
    'DO 0')
  FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='agent_event_audit' AND COLUMN_NAME='async_task_id'
    AND DATA_TYPE='varchar' AND IS_NULLABLE='YES' AND COLUMN_DEFAULT IS NULL AND EXTRA='');
PREPARE audit_async_task_stmt FROM @audit_async_task_ddl;
EXECUTE audit_async_task_stmt;
DEALLOCATE PREPARE audit_async_task_stmt;
