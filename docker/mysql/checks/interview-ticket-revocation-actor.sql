SELECT
 (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='bk_interview'
   AND TABLE_NAME='interview_participant_ticket' AND IS_NULLABLE='YES' AND COLUMN_DEFAULT IS NULL AND (
   (COLUMN_NAME IN ('revoked_by_user_id','revoked_by_permission_revision') AND DATA_TYPE='bigint')
   OR (COLUMN_NAME='revoked_operation' AND DATA_TYPE='varchar' AND CHARACTER_MAXIMUM_LENGTH=64
       AND CHARACTER_SET_NAME='ascii' AND COLLATION_NAME='ascii_bin')))=3
 AND (SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='bk_interview'
  AND TABLE_NAME='interview_participant_ticket' AND INDEX_NAME='PRIMARY' AND COLUMN_NAME='id'
  AND NON_UNIQUE=0 AND SEQ_IN_INDEX=1)=1;
