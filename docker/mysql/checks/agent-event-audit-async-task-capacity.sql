SELECT
 (SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA='bk_agent' AND TABLE_NAME='agent_event_audit' AND COLUMN_NAME='async_task_id'
    AND DATA_TYPE='varchar' AND IS_NULLABLE='YES' AND COLUMN_DEFAULT IS NULL AND EXTRA=''
    AND CHARACTER_MAXIMUM_LENGTH>=128)=1
 AND (SELECT COUNT(*) FROM information_schema.STATISTICS
  WHERE TABLE_SCHEMA='bk_agent' AND TABLE_NAME='agent_event_audit'
    AND INDEX_NAME='idx_agent_event_audit_async_task_id' AND SEQ_IN_INDEX=1
    AND COLUMN_NAME='async_task_id' AND NON_UNIQUE=1 AND SUB_PART IS NULL)=1;
