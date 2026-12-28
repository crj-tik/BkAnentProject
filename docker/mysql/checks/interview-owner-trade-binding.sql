SELECT
  (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
   AND TABLE_NAME='interview_owner_trade_binding')=21
  AND (SELECT GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) FROM information_schema.STATISTICS
      WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='interview_owner_trade_binding'
      AND INDEX_NAME='uq_owner_trade_interview_request')='creator_user_id,request_id'
  AND (SELECT COUNT(*) FROM information_schema.KEY_COLUMN_USAGE WHERE TABLE_SCHEMA=DATABASE()
      AND TABLE_NAME='interview_owner_trade_binding' AND REFERENCED_TABLE_SCHEMA=DATABASE()
      AND ((COLUMN_NAME='session_id' AND REFERENCED_TABLE_NAME='interview_session')
        OR (COLUMN_NAME='case_id' AND REFERENCED_TABLE_NAME='interview_case')))=2
  AND (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
      AND TABLE_NAME='interview_owner_trade_binding' AND COLLATION_NAME='ascii_bin'
      AND COLUMN_NAME IN ('request_id','request_hash','signing_id','completion_id','formal_attestation_id','original_source_ref','void_confirmation_id'))=7;
