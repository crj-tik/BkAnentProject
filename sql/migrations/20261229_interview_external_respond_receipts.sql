USE bk_interview;
-- 外部受访主体是场次参与关系，不是平台用户。原回执及历史证据不改写。
SET @receipt_external_add = (SELECT COUNT(*)=0 FROM information_schema.COLUMNS
 WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='interview_turn_receipt' AND COLUMN_NAME='external_participant_id');
SET @receipt_external_ddl = IF(@receipt_external_add,
 'ALTER TABLE interview_turn_receipt
    DROP CHECK ck_interview_turn_origin_binding,
    ADD COLUMN external_participant_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD CONSTRAINT ck_interview_turn_origin_binding CHECK (
      (receipt_origin=''NATIVE'' AND external_participant_id IS NULL AND actor_id IS NOT NULL AND actor_id>0 AND input_hash IS NOT NULL
       AND CHAR_LENGTH(input_hash)=64 AND accepted_at_ms IS NOT NULL AND accepted_at_ms>0
       AND source_input_turn_id IS NULL AND source_reply_turn_id IS NULL AND source_reply_hash IS NULL)
      OR
      (receipt_origin=''MIGRATED_HISTORY'' AND external_participant_id IS NULL AND actor_id IS NULL AND input_hash IS NULL AND accepted_at_ms IS NULL
       AND (source_input_turn_id IS NOT NULL OR source_reply_turn_id IS NOT NULL)
       AND (source_reply_turn_id IS NOT NULL OR source_reply_hash IS NULL)
       AND (source_input_turn_id IS NULL OR source_input_turn_id>0)
       AND (source_reply_turn_id IS NULL OR source_reply_turn_id>0)
       AND (source_reply_hash IS NULL OR CHAR_LENGTH(source_reply_hash)=64)
       AND receipt_status IN (''COMPLETED'',''OUTCOME_UNKNOWN'') AND reply IS NULL
       AND ((receipt_status=''COMPLETED'' AND source_reply_hash IS NOT NULL AND closed IN (0,1) AND closed IS NOT NULL AND error_code IS NULL)
         OR (receipt_status=''OUTCOME_UNKNOWN'' AND closed IS NULL AND error_code IS NOT NULL AND error_code=''INTERVIEW_TURN_OUTCOME_UNKNOWN'')))
      OR
      (receipt_origin=''EXTERNAL_RESPOND'' AND actor_id IS NULL AND external_participant_id IS NOT NULL
       AND CHAR_LENGTH(external_participant_id)=36 AND BINARY external_participant_id=BINARY LOWER(external_participant_id)
       AND SUBSTRING(external_participant_id,9,1)=''-'' AND SUBSTRING(external_participant_id,14,1)=''-''
       AND SUBSTRING(external_participant_id,19,1)=''-'' AND SUBSTRING(external_participant_id,24,1)=''-''
       AND input_hash IS NOT NULL AND CHAR_LENGTH(input_hash)=64 AND accepted_at_ms IS NOT NULL AND accepted_at_ms>0
       AND source_input_turn_id IS NULL AND source_reply_turn_id IS NULL AND source_reply_hash IS NULL)
    )',
 'DO 0');
PREPARE receipt_external_stmt FROM @receipt_external_ddl;
EXECUTE receipt_external_stmt;
DEALLOCATE PREPARE receipt_external_stmt;
