-- 旧表的列和已有约束不变；仅验证新增按案主键及实际责任指针的完整外键。
SELECT (
  SELECT GROUP_CONCAT(column_name ORDER BY ordinal_position SEPARATOR ',')
    FROM information_schema.key_column_usage
   WHERE table_schema=DATABASE() AND table_name='agent_hr_business_domain_items' AND constraint_name='PRIMARY'
)='case_ref,version_no,original_run,family'
AND (
  SELECT GROUP_CONCAT(column_name ORDER BY ordinal_position SEPARATOR ',')
    FROM information_schema.key_column_usage
   WHERE table_schema=DATABASE() AND table_name='agent_hr_current_member' AND constraint_name='PRIMARY'
)='original_run,family'
AND (
  SELECT GROUP_CONCAT(CONCAT(column_name,':',referenced_table_name,':',referenced_column_name)
    ORDER BY ordinal_position SEPARATOR ',')
    FROM information_schema.key_column_usage
   WHERE table_schema=DATABASE() AND table_name='agent_hr_current_member' AND constraint_name='fk_agent_hr_current_member'
      AND referenced_table_schema=DATABASE()
)='case_ref:agent_hr_business_domain_items:case_ref,version_no:agent_hr_business_domain_items:version_no,original_run:agent_hr_business_domain_items:original_run,family:agent_hr_business_domain_items:family'
AND EXISTS (
  SELECT 1 FROM information_schema.table_constraints
  WHERE table_schema=DATABASE() AND table_name='agent_hr_current_member' AND constraint_name='ck_agent_hr_current_family'
     AND constraint_type='CHECK' AND enforced='YES'
) AS migration_ok;
