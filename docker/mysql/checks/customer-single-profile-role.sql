SELECT
 (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='bk_customer'
  AND TABLE_NAME='customer_profile_role' AND (
    (COLUMN_NAME='profile_id' AND DATA_TYPE='bigint' AND IS_NULLABLE='NO')
    OR (COLUMN_NAME='role_code' AND DATA_TYPE='varchar' AND CHARACTER_MAXIMUM_LENGTH=16 AND IS_NULLABLE='NO')
    OR (COLUMN_NAME IN ('owner_user_id','broker_id','created_by_user_id') AND DATA_TYPE='bigint' AND IS_NULLABLE='YES')
    OR (COLUMN_NAME='role_version' AND DATA_TYPE='bigint' AND IS_NULLABLE='NO')
    OR (COLUMN_NAME='source_kind' AND DATA_TYPE='varchar' AND CHARACTER_MAXIMUM_LENGTH=24 AND IS_NULLABLE='NO'))) = 7
 AND (SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='bk_customer'
  AND TABLE_NAME='customer_profile_role' AND INDEX_NAME='PRIMARY' AND NON_UNIQUE=0
  AND ((SEQ_IN_INDEX=1 AND COLUMN_NAME='profile_id') OR (SEQ_IN_INDEX=2 AND COLUMN_NAME='role_code'))) = 2
 AND (SELECT COUNT(*) FROM information_schema.KEY_COLUMN_USAGE WHERE TABLE_SCHEMA='bk_customer'
  AND TABLE_NAME='customer_profile_role' AND COLUMN_NAME='profile_id'
  AND REFERENCED_TABLE_NAME='customer_profile' AND REFERENCED_COLUMN_NAME='id')=1
 AND (SELECT COUNT(*) FROM information_schema.TRIGGERS WHERE TRIGGER_SCHEMA='bk_customer'
  AND EVENT_OBJECT_TABLE='customer_profile' AND ACTION_TIMING='AFTER'
  AND ((TRIGGER_NAME='customer_profile_role_insert' AND EVENT_MANIPULATION='INSERT')
    OR (TRIGGER_NAME='customer_profile_role_owner_compat' AND EVENT_MANIPULATION='UPDATE'))) =2
 AND NOT EXISTS (SELECT 1 FROM bk_customer.customer_profile p
 WHERE CAST(UPPER(p.profile_type) AS BINARY) IN (BINARY 'CUSTOMER',BINARY 'OWNER')
 AND ((SELECT COUNT(*) FROM bk_customer.customer_profile_role r WHERE r.profile_id=p.id)<>1
 OR NOT EXISTS (SELECT 1 FROM bk_customer.customer_profile_role r WHERE r.profile_id=p.id
 AND r.role_code=UPPER(p.profile_type) AND r.owner_user_id <=> p.owner_user_id
 AND r.broker_id <=> p.broker_id AND r.role_version>=1)));
