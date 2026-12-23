SELECT
  (SELECT COUNT(*) FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='agent_workflow_approval_claim'
      AND COLUMN_NAME IN ('approval_subject_hash','approval_decision_hash')
      AND DATA_TYPE='char' AND CHARACTER_MAXIMUM_LENGTH=64
      AND COLLATION_NAME='ascii_bin' AND IS_NULLABLE='YES' AND COLUMN_DEFAULT IS NULL)=2
  AND (SELECT COUNT(*) FROM information_schema.STATISTICS
    WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='agent_workflow_approval_claim'
      AND COLUMN_NAME='approval_id' AND NON_UNIQUE=0 AND SEQ_IN_INDEX=1)=1;
