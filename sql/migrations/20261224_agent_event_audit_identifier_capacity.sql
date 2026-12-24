USE bk_agent;
-- 仅扩容审计标识，保持原 SHA-256 子任务/原 artifact ID、历史、NULL、字符集、排序规则和索引；不重写业务键。
SET @audit_task_ddl = (SELECT IF(character_maximum_length < 128,
    CONCAT('ALTER TABLE agent_event_audit MODIFY COLUMN task_id VARCHAR(128) CHARACTER SET ',
           character_set_name,' COLLATE ',collation_name,' NULL DEFAULT NULL COMMENT ',QUOTE(column_comment)),
    'DO 0')
  FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='agent_event_audit' AND COLUMN_NAME='task_id'
    AND DATA_TYPE='varchar' AND IS_NULLABLE='YES' AND COLUMN_DEFAULT IS NULL AND EXTRA='');
PREPARE audit_task_stmt FROM @audit_task_ddl;
EXECUTE audit_task_stmt;
DEALLOCATE PREPARE audit_task_stmt;

SET @audit_artifact_ddl = (SELECT IF(character_maximum_length < 255,
    CONCAT('ALTER TABLE agent_event_audit MODIFY COLUMN artifact_id VARCHAR(255) CHARACTER SET ',
           character_set_name,' COLLATE ',collation_name,' NULL DEFAULT NULL COMMENT ',QUOTE(column_comment)),
    'DO 0')
  FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='agent_event_audit' AND COLUMN_NAME='artifact_id'
    AND DATA_TYPE='varchar' AND IS_NULLABLE='YES' AND COLUMN_DEFAULT IS NULL AND EXTRA='');
PREPARE audit_artifact_stmt FROM @audit_artifact_ddl;
EXECUTE audit_artifact_stmt;
DEALLOCATE PREPARE audit_artifact_stmt;
