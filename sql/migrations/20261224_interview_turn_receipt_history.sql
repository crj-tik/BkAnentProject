USE bk_interview;
-- 3040 原版本和校验不重写。先停止访谈写入，按同一回执标准保留能证明的历史事实。
SET @receipt_history_add = (SELECT COUNT(*)=0 FROM information_schema.COLUMNS
 WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='interview_turn_receipt' AND COLUMN_NAME='receipt_origin');
SET @receipt_history_ddl = IF(@receipt_history_add,
 'ALTER TABLE interview_turn_receipt
    MODIFY actor_id BIGINT NULL,
    MODIFY input_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    MODIFY accepted_at_ms BIGINT NULL,
    ADD COLUMN receipt_origin VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT ''NATIVE'',
    ADD COLUMN source_input_turn_id BIGINT NULL,
    ADD COLUMN source_reply_turn_id BIGINT NULL,
    ADD COLUMN source_reply_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD CONSTRAINT ck_interview_turn_origin_binding CHECK (
      (receipt_origin=''NATIVE'' AND actor_id IS NOT NULL AND actor_id>0 AND input_hash IS NOT NULL
       AND CHAR_LENGTH(input_hash)=64 AND accepted_at_ms IS NOT NULL AND accepted_at_ms>0
       AND source_input_turn_id IS NULL AND source_reply_turn_id IS NULL AND source_reply_hash IS NULL)
      OR
      (receipt_origin=''MIGRATED_HISTORY'' AND actor_id IS NULL AND input_hash IS NULL AND accepted_at_ms IS NULL
       AND (source_input_turn_id IS NOT NULL OR source_reply_turn_id IS NOT NULL)
       AND (source_reply_turn_id IS NOT NULL OR source_reply_hash IS NULL)
       AND (source_input_turn_id IS NULL OR source_input_turn_id>0)
       AND (source_reply_turn_id IS NULL OR source_reply_turn_id>0)
       AND (source_reply_hash IS NULL OR CHAR_LENGTH(source_reply_hash)=64)
       AND receipt_status IN (''COMPLETED'',''OUTCOME_UNKNOWN'') AND reply IS NULL
       AND ((receipt_status=''COMPLETED'' AND source_reply_hash IS NOT NULL AND closed IN (0,1) AND closed IS NOT NULL AND error_code IS NULL)
         OR (receipt_status=''OUTCOME_UNKNOWN'' AND closed IS NULL AND error_code IS NOT NULL AND error_code=''INTERVIEW_TURN_OUTCOME_UNKNOWN'')))
    )',
 'DO 0');
PREPARE receipt_history_stmt FROM @receipt_history_ddl;
EXECUTE receipt_history_stmt;
DEALLOCATE PREPARE receipt_history_stmt;

-- 只迁入能按新标准表示的确切原请求：内部导演键/非法或凭据形状键、大小写冲突不生成新请求。
-- 原记录仍留在访谈历史，迁移不修改原话轮，也不复制原正文、冒填 actor、输入摘要或受理时间。
INSERT INTO interview_turn_receipt
 (session_id,request_key,receipt_origin,actor_id,input_hash,accepted_at_ms,receipt_status,reply,closed,error_code,
  source_input_turn_id,source_reply_turn_id,source_reply_hash)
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
), facts AS (
 SELECT o.*,r.sanitized_content,r.probe_move,
    (r.sanitized_content IS NOT NULL AND BINARY r.probe_move IN ('CLOSE','ACK_AND_SWITCH','ANGLE','OPEN_DRILL')) AS confirmed
 FROM original o LEFT JOIN interview_turn r ON r.id=o.reply_id
)
SELECT f.session_id,f.request_key,'MIGRATED_HISTORY',NULL,NULL,NULL,
 IF(f.confirmed,'COMPLETED','OUTCOME_UNKNOWN'),NULL,
 IF(f.confirmed,IF(BINARY f.probe_move=BINARY 'CLOSE',1,0),NULL),
 IF(f.confirmed,NULL,'INTERVIEW_TURN_OUTCOME_UNKNOWN'),f.input_id,f.reply_id,SHA2(f.sanitized_content,256)
FROM facts f
WHERE NOT EXISTS (SELECT 1 FROM interview_turn_receipt r WHERE r.session_id=f.session_id
 AND r.request_key=f.request_key COLLATE ascii_general_ci);
