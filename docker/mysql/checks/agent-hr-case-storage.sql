-- 只核已安装的受管表物理结构，不读业务行。
WITH expected AS (
  SELECT 'agent_hr_draft_original_scope' AS table_name, 'run_id,request_id,actor_id,company_id,original_store,original_broker,admission_hash,root_hash,listing_id' AS column_order, 0 AS fk_count, 0 AS unique_count, 1 AS check_count
  UNION ALL
  SELECT 'agent_hr_business_domain_state', 'case_ref,version_no,target_digest,source_digest,approved_digest,receiver_user,receiver_broker,original_store,prepared_receipt,prepared_at_ms,effect_receipt', 0, 1, 1
  UNION ALL
  SELECT 'agent_hr_business_domain_items', 'case_ref,version_no,family,original_run,original_request,item_ref,item_version,plan_deadline_ms,login_deadline_ms', 1, 1, 1
  UNION ALL
  SELECT 'agent_hr_scope_actor_lock', 'actor_id', 0, 0, 0
  UNION ALL
  SELECT 'agent_hr_scope_admission', 'kind,entry_id,actor_id,company_id,original_store,ingress_digest', 0, 0, 1
  UNION ALL
  SELECT 'agent_hr_scope_reservation', 'actor_id,company_id,original_store,case_ref,version_no,target_digest,prepared_digest', 1, 1, 0
  UNION ALL
  SELECT 'agent_hr_publication_follow_up', 'original_run,original_request,case_ref,case_version,target_digest,item_ref,item_version,agreement_digest,receiver_user,receiver_broker,original_store,original_department,follow_up_kind,plan_deadline_ms,old_login_deadline_ms', 1, 1, 2
), actual_columns AS (
  SELECT table_name,GROUP_CONCAT(column_name ORDER BY ordinal_position SEPARATOR ',') AS column_order
  FROM information_schema.columns WHERE table_schema=DATABASE() GROUP BY table_name
), actual_keys AS (
  SELECT table_name,SUM(constraint_type='PRIMARY KEY') AS primary_count,
    SUM(constraint_type='FOREIGN KEY') AS fk_count,SUM(constraint_type='UNIQUE') AS unique_count,
    SUM(constraint_type='CHECK' AND enforced='YES') AS check_count
  FROM information_schema.table_constraints WHERE table_schema=DATABASE() GROUP BY table_name
)
SELECT COUNT(*)=7 AND SUM(CASE WHEN t.engine='InnoDB'
  AND BINARY c.column_order=BINARY e.column_order AND k.primary_count=1 AND k.fk_count=e.fk_count
  AND k.unique_count=e.unique_count AND k.check_count=e.check_count THEN 1 ELSE 0 END)=7 AS migration_ok
FROM expected e
LEFT JOIN information_schema.tables t ON t.table_name=e.table_name AND t.table_schema=DATABASE()
LEFT JOIN actual_columns c ON c.table_name=e.table_name
LEFT JOIN actual_keys k ON k.table_name=e.table_name;
