WITH observed AS (
 SELECT t.id,t.session_id,t.role,
   CASE WHEN BINARY t.role=BINARY 'RESPONDENT' AND BINARY RIGHT(t.idempotency_key,3)=BINARY ':in'
     THEN LEFT(t.idempotency_key,CHAR_LENGTH(t.idempotency_key)-3)
     WHEN BINARY t.role=BINARY 'INTERVIEWER' THEN t.idempotency_key ELSE NULL END AS fact_key
 FROM interview_turn t JOIN interview_session s ON s.id=t.session_id
 WHERE t.deleted=0 AND s.deleted=0 AND t.idempotency_key IS NOT NULL
), safe_keys AS (
 SELECT id,session_id,role,CONVERT(fact_key USING ascii) COLLATE ascii_bin AS canonical_key
 FROM observed WHERE REGEXP_LIKE(fact_key,'^[A-Za-z0-9][A-Za-z0-9._-]{0,60}$','c')
   AND NOT REGEXP_LIKE(fact_key,'(^|[^A-Za-z0-9_-])[A-Za-z0-9_-]{40,61}($|[^A-Za-z0-9_-])','c')
   AND NOT REGEXP_LIKE(fact_key,'(^|[^A-Za-z0-9_-])eyJ[A-Za-z0-9_-]{8,}[.][A-Za-z0-9_-]{8,}[.][A-Za-z0-9_-]{8,}($|[^A-Za-z0-9_-])','c')
), original AS (
 SELECT session_id,MIN(canonical_key) AS request_key,
    MAX(CASE WHEN BINARY role=BINARY 'RESPONDENT' THEN id END) AS input_id,
    MAX(CASE WHEN BINARY role=BINARY 'INTERVIEWER' THEN id END) AS reply_id
 FROM safe_keys GROUP BY session_id,canonical_key COLLATE ascii_general_ci
 HAVING COUNT(DISTINCT BINARY canonical_key)=1
)
SELECT
 (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
    AND TABLE_NAME='interview_turn_receipt')=13
 AND (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
    AND TABLE_NAME='interview_turn_receipt' AND (
      (COLUMN_NAME IN ('actor_id','accepted_at_ms','source_input_turn_id','source_reply_turn_id')
       AND DATA_TYPE='bigint' AND IS_NULLABLE='YES')
      OR (COLUMN_NAME IN ('input_hash','source_reply_hash') AND COLLATION_NAME='ascii_bin'
       AND CHARACTER_MAXIMUM_LENGTH=64 AND IS_NULLABLE='YES')
      OR (COLUMN_NAME='receipt_origin' AND COLLATION_NAME='ascii_bin' AND IS_NULLABLE='NO' AND COLUMN_DEFAULT='NATIVE')))=7
 AND (SELECT COUNT(*) FROM information_schema.TABLE_CONSTRAINTS WHERE TABLE_SCHEMA=DATABASE()
    AND TABLE_NAME='interview_turn_receipt' AND CONSTRAINT_NAME='ck_interview_turn_origin_binding'
    AND CONSTRAINT_TYPE='CHECK' AND ENFORCED='YES')=1
 AND NOT EXISTS (SELECT 1 FROM original o LEFT JOIN interview_turn_receipt r
    ON r.session_id=o.session_id AND r.request_key=o.request_key COLLATE ascii_general_ci
    WHERE r.session_id IS NULL)
 AND NOT EXISTS (SELECT 1 FROM interview_turn_receipt r
   LEFT JOIN original o ON o.session_id=r.session_id AND BINARY o.request_key=BINARY r.request_key
   LEFT JOIN interview_turn t ON t.id=o.reply_id
   WHERE r.receipt_origin='MIGRATED_HISTORY' AND (o.session_id IS NULL
      OR NOT (r.source_input_turn_id<=>o.input_id) OR NOT (r.source_reply_turn_id<=>o.reply_id)
      OR NOT (r.source_reply_hash<=>SHA2(t.sanitized_content,256))
      OR r.receipt_status<>IF(t.sanitized_content IS NOT NULL AND BINARY t.probe_move IN ('CLOSE','ACK_AND_SWITCH','ANGLE','OPEN_DRILL'),
                             'COMPLETED','OUTCOME_UNKNOWN')
      OR NOT (r.closed<=>IF(t.sanitized_content IS NOT NULL AND BINARY t.probe_move IN ('CLOSE','ACK_AND_SWITCH','ANGLE','OPEN_DRILL'),
                            IF(BINARY t.probe_move=BINARY 'CLOSE',1,0),NULL))));
