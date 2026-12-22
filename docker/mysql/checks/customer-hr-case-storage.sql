-- 只核已安装的受管表物理结构，不读业务行。
WITH expected AS (
  SELECT 'customer_hr_creation_coverage' AS table_name, 'item_kind,resource_id,profile_id,inquiry_id,company_id,operation_actor_id,asset_owner_at_create,original_store_id,ingress_digest,source_primary_digest,source_secondary_digest,recorded_ms' AS column_order, 2 AS fk_count, 0 AS unique_count, 2 AS check_count
  UNION ALL
  SELECT 'customer_hr_lifecycle_event', 'event_id,item_kind,resource_id,edge,before_profile_id,before_owner,before_broker,before_deleted,before_status,after_profile_id,after_owner,after_broker,after_deleted,after_status', 0, 0, 1
  UNION ALL
  SELECT 'customer_hr_lifecycle_terminal', 'event_id,item_kind,resource_id,company_id,original_store_id,actor_user_id,broker_id,ingress_body_digest,signed_scope_digest', 1, 1, 1
  UNION ALL
  SELECT 'customer_hr_case_effect', 'case_ref,version_no,target_digest,decision_digest,source_digest,receipt_id,applied_seq', 0, 2, 1
  UNION ALL
  SELECT 'customer_hr_case_fence', 'case_ref,version_no,resource_kind,resource_id,original_owner,original_broker,next_owner,next_broker', 1, 0, 1
  UNION ALL
  SELECT 'customer_hr_case_prepared', 'case_ref,version_no,target_digest,approved_digest,source_digest,local_rows_digest,receipt_id', 0, 1, 1
  UNION ALL
  SELECT 'customer_hr_case_reservation', 'resource_kind,resource_id,case_ref,version_no', 1, 0, 1
  UNION ALL
  SELECT 'customer_hr_scope_actor', 'actor_id', 0, 0, 0
  UNION ALL
  SELECT 'customer_hr_scope_reservation', 'actor_id,original_store,case_ref,version_no', 2, 1, 1
), actual_columns AS (
  SELECT table_name,GROUP_CONCAT(column_name ORDER BY ordinal_position SEPARATOR ',') AS column_order
  FROM information_schema.columns WHERE table_schema=DATABASE() GROUP BY table_name
), actual_keys AS (
  SELECT table_name,SUM(constraint_type='PRIMARY KEY') AS primary_count,
    SUM(constraint_type='FOREIGN KEY') AS fk_count,SUM(constraint_type='UNIQUE') AS unique_count,
    SUM(constraint_type='CHECK' AND enforced='YES') AS check_count
  FROM information_schema.table_constraints WHERE table_schema=DATABASE() GROUP BY table_name
)
SELECT COUNT(*)=9 AND SUM(CASE WHEN t.engine='InnoDB'
  AND BINARY c.column_order=BINARY e.column_order AND k.primary_count=1 AND k.fk_count=e.fk_count
  AND k.unique_count=e.unique_count AND k.check_count=e.check_count THEN 1 ELSE 0 END)=9 AS migration_ok
FROM expected e
LEFT JOIN information_schema.tables t ON t.table_name=e.table_name AND t.table_schema=DATABASE()
LEFT JOIN actual_columns c ON c.table_name=e.table_name
LEFT JOIN actual_keys k ON k.table_name=e.table_name;
