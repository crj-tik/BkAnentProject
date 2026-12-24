SELECT
 (SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA='bk_agent' AND TABLE_NAME='agent_event_audit'
    AND DATA_TYPE='varchar' AND IS_NULLABLE='YES' AND COLUMN_DEFAULT IS NULL AND EXTRA=''
    AND ((COLUMN_NAME='task_id' AND CHARACTER_MAXIMUM_LENGTH>=128)
      OR (COLUMN_NAME='artifact_id' AND CHARACTER_MAXIMUM_LENGTH>=255)))=2
 AND (SELECT COUNT(*) FROM information_schema.STATISTICS
  WHERE TABLE_SCHEMA='bk_agent' AND TABLE_NAME='agent_event_audit' AND NON_UNIQUE=1
    AND SUB_PART IS NULL AND
    ((INDEX_NAME='idx_agent_event_audit_session_task_sequence' AND
      ((SEQ_IN_INDEX=1 AND COLUMN_NAME='session_id') OR (SEQ_IN_INDEX=2 AND COLUMN_NAME='task_id')
       OR (SEQ_IN_INDEX=3 AND COLUMN_NAME='id')))
     OR (INDEX_NAME='idx_agent_event_audit_task_id' AND SEQ_IN_INDEX=1 AND COLUMN_NAME='task_id')
     OR (INDEX_NAME='idx_agent_event_audit_artifact_id' AND SEQ_IN_INDEX=1 AND COLUMN_NAME='artifact_id')))=5;
