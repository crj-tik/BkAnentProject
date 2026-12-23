SELECT
  (SELECT COUNT(*) FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='interview_turn_receipt')=9
  AND (SELECT COUNT(*) FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='interview_turn_receipt'
      AND ((COLUMN_NAME='request_key' AND COLLATION_NAME='ascii_general_ci'
             AND CHARACTER_MAXIMUM_LENGTH=61 AND IS_NULLABLE='NO')
        OR (COLUMN_NAME='input_hash' AND COLLATION_NAME='ascii_bin'
             AND CHARACTER_MAXIMUM_LENGTH=64 AND IS_NULLABLE='NO')
        OR (COLUMN_NAME IN ('session_id','actor_id','accepted_at_ms') AND DATA_TYPE='bigint' AND IS_NULLABLE='NO')))=5
  AND (SELECT GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX)
    FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE()
      AND TABLE_NAME='interview_turn_receipt' AND INDEX_NAME='PRIMARY')='session_id,request_key'
  AND (SELECT COUNT(*) FROM information_schema.KEY_COLUMN_USAGE
    WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='interview_turn_receipt'
      AND COLUMN_NAME='session_id' AND REFERENCED_TABLE_SCHEMA=DATABASE()
      AND REFERENCED_TABLE_NAME='interview_session' AND REFERENCED_COLUMN_NAME='id')=1;
